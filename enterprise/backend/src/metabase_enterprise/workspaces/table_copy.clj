(ns metabase-enterprise.workspaces.table-copy
  "The copy of a table that a transform run wrote into a workspace. The copy is a warehouse table with a Table and
  Fields of its own, which plain sync writes. The Table of a copy has the schema and the name of its target: its
  TableRemapping alone says where the copy is in the warehouse, on every driver, and sync and the query processor find
  it there as they find any remapped table. The run links the remapping of the target to that Table, and those who
  read in the worktree of the run, outside the stored-rows scope, then read the copy in the place of the target."
  (:require
   [java-time.api :as t]
   [metabase-enterprise.workspaces.db :as ws.db]
   [metabase-enterprise.workspaces.models.table-remapping :as table-remapping]
   [metabase-enterprise.workspaces.table-remapping :as ws.table-remapping]
   [metabase.app-db.core :as app-db]
   [metabase.database-routing.core :as database-routing]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.sync.core :as sync]
   [metabase.sync.util :as sync-util]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.warehouse-schema.models.field :as field]
   [metabase.warehouse-schema.schema :as warehouse-schema.schema]))

(defn- copy-place
  "The `{:db :schema :name}` of the copy of `target`, a map with the `:schema` and `:name` of a table of the Database
  with `database-id`, or nil when nothing is remapped from it."
  [database-id target]
  (ws.table-remapping/remap-table database-id {:schema (:schema target), :name (:name target)}))

(defn- remapping-of-copy
  "The TableRemapping of the Database with `database-id` whose copy is at `place`, or nil."
  [database-id place]
  (some (fn [{:keys [to_db to_schema to_table_name] :as remapping}]
          (when (and (= to_table_name (:name place))
                     (= (ws.table-remapping/denormalize-level to_schema) (:schema place))
                     (= (ws.table-remapping/denormalize-level to_db) (:db place)))
            remapping))
        (ws.db/table-remappings-of-database database-id)))

(defn- target-columns
  "The top-level Fields of `table`, active or not, as the column metadata of sync, ordered by position."
  [table]
  (vec (for [{:keys [name database_type base_type database_position]} (ws.db/stored-top-level-fields (:id table))]
         {:name              name
          :database-type     (not-empty database_type)
          :base-type         base_type
          :database-position (or database_position 0)})))

(defn- sync-copy-rows!
  "Sync the copy of `table`, a Table of `database`, in the worktree with `worktree-id` into a Table row and Field rows
  of its own, and return that Table row. Sync reads the warehouse table that the remapping of `table` in that worktree
  names."
  [database worktree-id table]
  (app-db/with-copy-rows-scope worktree-id
    (app-db/copies-written!)
    (let [copy (sync/ensure-table! database (select-keys table [:schema :name]))]
      (database-routing/with-anonymous-router-access
        (sync/sync-table! copy))
      copy)))

(mu/defn sync-copy! :- [:maybe ::warehouse-schema.schema/table]
  "Sync the copy of `target`, a table of `database`, that a transform run wrote into the workspace of the worktree that
  this thread works in, link the remapping of `target` to the Table of the copy, and return the Table row of `target`.
  That row is inserted inactive when `database` has none. `target` gets an inactive Field for each column of the copy
  that it has no Field of, and the copy an inactive Field for each top-level Field of `target` that it has no column
  of. `call-saving` gets a thunk that links the remapping in the app DB, and returns whether it called the thunk. Links
  nothing, and returns nil, when `target` has no remapping (for example, a schema change deleted it during the run),
  when the copy has no columns, or when `call-saving` returns false."
  [database    :- ::lib.schema.metadata/database
   target      :- [:map [:schema {:optional true} [:maybe :string]] [:name :string]]
   call-saving :- [:=> [:cat fn?] :boolean]]
  (let [worktree-id (or (app-db/worktree-id) app-db/default-worktree-id)
        place       (copy-place (:id database) target)
        remapping   (when place
                      (remapping-of-copy (:id database) place))]
    (if (nil? remapping)
      (log/warnf "%s.%s in Database %d has no remapping, so no copy is synced"
                 (:schema target) (:name target) (:id database))
      (let [table   (sync/ensure-table! database (select-keys target [:schema :name]))
            columns (sync/table-fields-metadata database table place)]
        (if (empty? columns)
          (log/warnf "The copy of %s.%s in Database %d has no columns, so it is not synced"
                     (:schema target) (:name target) (:id database))
          (let [copy (sync-copy-rows! database worktree-id table)]
            ;; a reader gets a column of the copy as the Field of `table` with its name, and a column that only the
            ;; copy has is inactive in the stored rows, which describe the warehouse table of `target`
            (sync/ensure-fields! table (sort-by :database-position columns))
            ;; and a column that only `target` has is an inactive Field of the copy, which stands in for it
            (when-let [target-columns (not-empty (target-columns table))]
              (app-db/with-copy-rows-scope worktree-id
                (sync/ensure-fields! copy target-columns)))
            (when (call-saving #(table-remapping/link-table-remappings! [{:id            (:id remapping)
                                                                          :from_table_id (:id table)
                                                                          :to_table_id   (:id copy)}]))
              table)))))))

(defn- copy-fields
  "A map from each of the Fields with `field-ids` that a reader in the worktree of this thread gets a Field of a copy
  in the place of to that Field of the copy, with its `:id` and link columns: the copies of that worktree
  ([[app-db/copies-worktree-id]])."
  [field-ids]
  (into {}
        (map (juxt :remapping_target_field_id identity))
        (ws.db/copy-fields field-ids (app-db/copies-worktree-id))))

(defn- refingerprint-copy-field!
  "Refingerprint `field`, as this thread reads it, from the copy that it shows a column of, save the fingerprint to
  `copy-field`, the Field of that column with its `:id` and link columns, and return the stats, or the Exception that
  it threw."
  [field copy-field]
  (sync-util/with-error-handling (format "Error refingerprinting the copy of field %s"
                                         (sync-util/name-for-logging field))
    (let [;; the sample reads the copy, which the remapping of the Table of `field` names
          {:keys [rows stats]} (database-routing/with-anonymous-router-access
                                 (sync/field-fingerprint field (field/table field)))]
      (app-db/with-copy-rows-scope (:remapping_worktree_id copy-field)
        (field/update-fields! (mapv #(assoc % :id (:id copy-field)) rows)))
      stats)))

(defenterprise call-refingerprinting-field
  "Refingerprints the column of the copy that `field` shows when a linked remapping shows one, with the types of
  `field` as this thread reads them, on the stored Field of that column, and calls `refingerprint!` otherwise. Not
  gated on premium features: a linked remapping must be respected whatever the current token."
  :feature :none
  [field refingerprint!]
  (if-let [copy-field (when (app-db/worktree-copies?)
                        (get (copy-fields #{(:id field)}) (:id field)))]
    (refingerprint-copy-field! field copy-field)
    (refingerprint!)))

(defenterprise linked-remappings-of-database
  "Enterprise impl. Not gated on premium features: a linked remapping must be respected whatever the current token."
  :feature :none
  [database-id]
  (if (app-db/worktree-copies?)
    (mapv (fn [{:keys [id synced_at]}]
            [id (some-> synced_at t/instant t/to-millis-from-epoch)])
          (app-db/with-worktree-scope (app-db/copies-worktree-id)
            (ws.db/linked-table-remappings-of-databases [database-id])))
    []))

(defenterprise linked-table-ids-of-database
  "Enterprise impl. Not gated on premium features: a linked remapping must be respected whatever the current token."
  :feature :none
  [database-id]
  ;; every worktree's, which no fact of the scope of this thread answers
  (into #{} (map :from_table_id)
        (app-db/with-all-worktrees-scope
          (ws.db/linked-table-remappings-of-databases [database-id]))))

(defenterprise copy-field-ids
  "Enterprise impl. Not gated on premium features: a linked remapping must be respected whatever the current token."
  :feature :none
  [field-ids]
  (if (and (seq field-ids) (app-db/worktree-copies?))
    (update-vals (copy-fields field-ids) :id)
    {}))

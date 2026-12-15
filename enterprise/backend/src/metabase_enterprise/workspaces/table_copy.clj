(ns metabase-enterprise.workspaces.table-copy
  "The copy of a table that a transform run wrote into a workspace. The copy is a warehouse table with a Table and
  Fields of its own, which plain sync writes. The Table of a copy has the schema and the name of its target: its
  TableRemapping alone says where the copy is in the warehouse, on every driver, and sync and the query processor find
  it there as they find any remapped table. The run links the remapping of the target to that Table, and those who
  read in the worktree of the run, outside the stored-rows scope, then read the copy in the place of the target."
  (:require
   [java-time.api :as t]
   [metabase-enterprise.workspaces.core :as ws]
   [metabase-enterprise.workspaces.db :as ws.db]
   [metabase-enterprise.workspaces.models.table-remapping :as table-remapping]
   [metabase-enterprise.workspaces.table-remapping :as ws.table-remapping]
   [metabase.app-db.core :as app-db]
   [metabase.database-routing.core :as database-routing]
   [metabase.driver.util :as driver.u]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.startup.core :as startup]
   [metabase.sync.core :as sync]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.quick-task :as quick-task]
   [metabase.warehouse-schema.models.table :as table]
   [metabase.warehouse-schema.schema :as warehouse-schema.schema]))

(set! *warn-on-reflection* true)

(defn- copy-place
  "The `{:db :schema :name}` of the copy of `target`, a map with the `:schema` and `:name` of a table of the Database
  with `database-id`, or nil when nothing is remapped from it."
  [database-id target]
  (ws.table-remapping/remap-table database-id {:schema (:schema target), :name (:name target)}))

(defn- remapping-of-copy
  "The TableRemapping of the Database with `database-id` whose copy is at `place`, or nil."
  [database-id place]
  (some (fn [{to-db :to_db, to-schema :to_schema, to-table-name :to_table_name, :as remapping}]
          (when (and (= to-table-name (:name place))
                     (= (ws.table-remapping/denormalize-level to-schema) (:schema place))
                     (= (ws.table-remapping/denormalize-level to-db) (:db place)))
            remapping))
        (ws.db/table-remappings-of-database database-id)))

(defn- target-columns
  "The top-level Fields of `table`, active or not, as the column metadata of sync: the active ones first, each group
  ordered by position."
  [table]
  ;; of two Fields whose names differ only in case, the active one is matched first, and gets the column of the copy
  (vec (for [{:keys [name], database-type :database_type, base-type :base_type, position :database_position}
             (sort-by (complement :active) (ws.db/stored-top-level-fields (:id table)))]
         {:name              name
          :database-type     (not-empty database-type)
          :base-type         base-type
          :database-position (or position 0)})))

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

(defn- link-copy!
  "Link `remapping`, a TableRemapping of the worktree with `worktree-id`, to `copy`, the synced Table of the copy of
  `table`, and return whether the copy is linked afterwards. It is not when the remapping was deleted since the sync
  of the copy started, which also deletes the rows of a copy that it was linked to."
  [worktree-id remapping table copy]
  (let [exists? #(contains? (% [(:id copy)]) (:id copy))]
    (when (exists? ws.db/copy-worktree-ids)
      ;; a column that only `table` has is an inactive Field of the copy, which stands in for it
      (when-let [target-columns (not-empty (target-columns table))]
        (app-db/with-copy-rows-scope worktree-id
          (sync/ensure-fields! copy target-columns)))
      (table-remapping/link-table-remappings! [{:id            (:id remapping)
                                                :from_table_id (:id table)
                                                :to_table_id   (:id copy)}])
      (exists? ws.db/linked-copy-table-ids))))

(defn- deactivate-linked-copy!
  "Mark the Table of the copy that `remapping`, a TableRemapping of the worktree that this thread works in, is linked
  to inactive, when it is active, so that readers that follow the copy stop listing its target. A later sync of the
  copy, once the warehouse has it again, makes it active. Nothing for a remapping that is not linked."
  [{:keys [to_table_id from_table_id]}]
  (when (and to_table_id from_table_id
             (ws.db/active-copy-table? to_table_id))
    (app-db/with-copy-rows-scope (or (app-db/worktree-id) app-db/default-worktree-id)
      (table/update-tables! [{:id to_table_id, :active false}]))
    (table/touch-tables! [from_table_id])))

(mu/defn sync-copy! :- [:maybe ::warehouse-schema.schema/table]
  "Sync the copy of `target`, a table of `database`, that a transform run wrote into the workspace of the worktree that
  this thread works in, link the remapping of `target` to the Table of the copy, and return the Table row of `target`.
  That row is inserted inactive when `database` has none, with the `:data_authority` and `:data_source` of `target`,
  if any. `target` gets an inactive Field for each column of the copy that it has no Field of, and the copy an
  inactive Field for each top-level Field of `target` that it has no column of. Links nothing, and returns nil, when
  `target` has no remapping (for example, a schema change deleted it during the run), when the copy has no columns,
  or when the remapping is gone at the link. When the copy has no columns, it also marks the Table of a linked copy
  inactive ([[deactivate-linked-copy!]]), so that readers of the worktree stop listing `target`. Rows of the copy
  that it synced and did not link stay, where no reader gets them, for the next sync of the copy, and it deletes
  them when the remapping is gone."
  [database :- ::lib.schema.metadata/database
   target   :- [:map
                [:schema         {:optional true} [:maybe :string]]
                [:name           :string]
                [:data_authority {:optional true} :keyword]
                [:data_source    {:optional true} :keyword]]]
  (let [worktree-id (or (app-db/worktree-id) app-db/default-worktree-id)
        place       (copy-place (:id database) target)
        remapping   (when place
                      (remapping-of-copy (:id database) place))]
    (if (nil? remapping)
      (log/warnf "%s.%s in Database %d has no remapping, so no copy is synced"
                 (:schema target) (:name target) (:id database))
      (let [table   (sync/ensure-table! database target)
            columns (sync/table-fields-metadata database table place)]
        (if (empty? columns)
          (do
            (log/warnf "The copy of %s.%s in Database %d is not in the warehouse, so readers stop listing it"
                       (:schema target) (:name target) (:id database))
            (deactivate-linked-copy! remapping))
          (if (try
                (let [copy (sync-copy-rows! database worktree-id table)]
                  ;; a reader gets a column of the copy as the Field of `table` with its name, and a column that only
                  ;; the copy has is inactive in the stored rows, which describe the warehouse table of `target`
                  (sync/ensure-fields! table (sort-by :database-position columns))
                  (link-copy! worktree-id remapping table copy))
                (finally
                  ;; the delete of a remapping deletes the rows of its copy, and not rows that this sync wrote
                  ;; after it
                  (table-remapping/delete-copies-of-deleted-remapping!
                   (:id remapping)
                   (ws.db/copy-table-ids-at (:id database) (:schema table) (:name table) worktree-id))))
            table
            (log/warnf "The copy of %s.%s in Database %d is not linked, so it has no rows"
                       (:schema target) (:name target) (:id database))))))))

(mu/defn sync-run-copy! :- [:maybe ::warehouse-schema.schema/table]
  "[[sync-copy!]] for the copy that a transform run wrote for `target`, the `:schema` and `:name` of a table of
  `database`, in the workspace of the worktree that this thread works in. A Table row that it inserts for `target`
  is marked as the output of a transform. Like the sync of the target of a run outside a workspace, it does not
  throw: a copy that cannot be synced is logged and stays unlinked until a later sync of it links it: the next run,
  [[sync-copies!]] (the Database's sync job and the manual sync routes, in a worktree with a workspace), or, for the
  default worktree, [[sync-unlinked-copies!]] at the next start of the instance."
  [database :- ::lib.schema.metadata/database
   target   :- [:map [:schema {:optional true} [:maybe :string]] [:name :string]]]
  (try
    (sync-copy! database
                (assoc (select-keys target [:schema :name])
                       :data_authority :computed
                       :data_source    :metabase-transform))
    (catch Throwable e
      ;; an interrupt is for the caller too, which this function does not throw to
      (when (some #(instance? InterruptedException %) (u/full-exception-chain e))
        (.interrupt (Thread/currentThread)))
      (log/warnf e "The copy of %s.%s in Database %d could not be synced"
                 (:schema target) (:name target) (:id database))
      nil)))

(defn- sync-copies-of-remappings!
  "[[sync-run-copy!]] for the copy of each of `remappings`, TableRemappings with their `:from_schema` and
  `:from_table_name`, on the Database that `database-of` gives for each. Syncs no further copy once its thread is
  interrupted."
  [remappings database-of]
  (doseq [{:keys [from_schema from_table_name], :as remapping} remappings
          :while (not (.isInterrupted (Thread/currentThread)))]
    (sync-run-copy! (database-of remapping)
                    {:schema (ws.table-remapping/denormalize-level from_schema), :name from_table_name})))

(mu/defn sync-unlinked-copies! :- :nil
  "Sync and link the copy of each TableRemapping of the default worktree that has no linked copy, as the run that
  wrote the copy does ([[sync-run-copy!]]). For an instance whose runs recorded remappings before runs described
  their copies: until this step, its readers get such a table as the stored rows describe it. A copy that cannot be
  synced now, because the warehouse lacks its table or does not answer, is logged and left for the next call. Changes
  nothing for a remapping that is linked. Syncs no further copy once its thread is interrupted."
  []
  (app-db/with-default-worktree-scope
    (sync-copies-of-remappings! (ws.db/unlinked-table-remappings) (comp driver.u/lib-database :database_id)))
  nil)

(mu/defn sync-copies! :- :nil
  "The sync unit of a worktree's copies: describe, as the run that wrote it does ([[sync-run-copy!]]), the copy of each
  TableRemapping of `database` in the worktree that this thread works in. Its connections are those of that worktree, with its workspace login. It writes
  rows only for tables that a remapping points to: a table of the workspace namespace that no transform made is not
  shown. A copy that the warehouse no longer has stops being listed ([[deactivate-linked-copy!]]); a copy that cannot
  be described is logged and left as it was. Describes no further copy once its thread is interrupted."
  [database :- ::lib.schema.metadata/database]
  (sync-copies-of-remappings! (ws.db/table-remappings-of-database (:id database)) (constantly database))
  nil)

(mu/defn start-syncing-unlinked-copies! :- :nil
  "Hand [[sync-unlinked-copies!]] to the thread of quick tasks. The caller, the start of the instance, does not wait
  for a warehouse."
  []
  (quick-task/submit-task! sync-unlinked-copies!)
  nil)

(mu/defmethod startup/def-startup-logic! ::SyncUnlinkedCopies :- :nil
  [_ :- :keyword]
  (start-syncing-unlinked-copies!))

(mu/defn deactivate-copy! :- :nil
  "Mark the Table of the copy at `place`, a `{:db :schema :name}` of the Database with `database-id`, inactive, in the
  worktree that this thread works in, after its warehouse table was dropped: readers that follow the copy stop
  listing its target. The remapping stays, and the stored rows of the target stay as they are."
  [database-id :- ::lib.schema.id/database
   place       :- [:map [:db [:maybe :string]] [:schema [:maybe :string]] [:name :string]]]
  (some-> (remapping-of-copy database-id place) deactivate-linked-copy!)
  nil)

(defn- copy-fields
  "A map from each of the Fields with `field-ids` that a reader in the worktree of this thread gets a Field of a copy
  in the place of to that Field of the copy, with its `:id` and link columns: the copies of that worktree
  ([[app-db/copies-worktree-id]])."
  [field-ids]
  (if-let [worktree-id (app-db/copies-worktree-id)]
    (into {}
          (map (juxt :remapping_target_field_id identity))
          (ws.db/copy-fields field-ids worktree-id))
    {}))

(defenterprise call-refingerprinting-field
  "When this thread reads `field` from a linked copy of its Table, samples the copy's column with the types of `field`
  as this thread reads them, and saves the fingerprint on the copy's Field. Otherwise calls `refingerprint!`. Not
  gated on premium features: a linked remapping must be respected whatever the current token."
  :feature :none
  [field refingerprint!]
  (if-let [copy-field (when (app-db/worktree-copies?)
                        (get (copy-fields #{(:id field)}) (:id field)))]
    (sync/refingerprint-field! field copy-field)
    (refingerprint!)))

(defenterprise linked-remappings-of-database
  "Enterprise impl. Not gated on premium features: a linked remapping must be respected whatever the current token."
  :feature :none
  [database-id]
  (if-let [worktree-id (when (app-db/worktree-copies?)
                         (app-db/copies-worktree-id))]
    (mapv (fn [{:keys [id], synced-at :synced_at}]
            [id (some-> synced-at t/instant t/to-millis-from-epoch)])
          (app-db/with-worktree-scope worktree-id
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

(defenterprise worktree-workspace?
  "Enterprise impl: whether [[ws/current-workspace-database]] has a workspace for the Database with `database-id`.
  Not gated on premium features, like the connections of [[ws/current-workspace-database]]: a worktree with a
  workspace must not be described with the sync of the warehouse."
  :feature :none
  [database-id]
  (some? (ws/current-workspace-database database-id)))

(defenterprise sync-worktree-copies!
  "Enterprise impl: [[sync-copies!]] of this thread's worktree, for every copy of the Database with
  `database-id`, or [[sync-run-copy!]] for the copy of `target` only. Not gated on premium features, like [[worktree-workspace?]]."
  :feature :none
  [database-id target]
  (let [database (driver.u/lib-database database-id)]
    (if target
      (sync-run-copy! database target)
      (sync-copies! database))))

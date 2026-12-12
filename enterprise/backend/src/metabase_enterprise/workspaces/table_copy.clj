(ns metabase-enterprise.workspaces.table-copy
  "The metadata of the copy of a table that a transform run wrote into a workspace. Sync describes the warehouse, so it
  never records that copy. The run describes it instead: it makes sure that the Table and its columns have stored rows,
  records which columns the copy has, with their names, types and flags, and then analyzes the copy, so that those who
  read the copy read its fingerprints and semantic types too."
  (:require
   [metabase-enterprise.workspaces.table-remapping :as ws.table-remapping]
   [metabase.app-db.core :as app-db]
   [metabase.app-db.sql-errors :as sql-errors]
   [metabase.database-routing.core :as database-routing]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.sync.core :as sync]
   [metabase.sync.util :as sync-util]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.warehouse-schema.models.field :as field]
   [metabase.warehouse-schema.models.table-workspace-copy :as table-workspace-copy]
   [metabase.warehouse-schema.schema :as warehouse-schema.schema]))

(defn- copy-place
  "The `{:db :schema :name}` of the copy of `table`, a Table of the Database with `database-id` or a map with its
  `:schema` and `:name`, or nil when nothing is remapped from it."
  [database-id table]
  (ws.table-remapping/remap-table database-id {:schema (:schema table), :name (:name table)}))

(defn- at-place
  "`table` with the schema and name of `place`, for a driver that samples a table by those."
  [table place]
  (merge table (select-keys place [:schema :name])))

(defn- field-copy
  "The copy record of the column `field-metadata` of `table`, whose Field row is `field`: what sync would store of the
  column if it were new."
  [table [field-metadata field]]
  (-> (first (sync/new-field-rows table [field-metadata]))
      (select-keys [:name :base_type :database_type :database_position :database_is_pk :database_is_nullable
                    :database_is_generated :database_is_auto_increment :database_required :database_partitioned
                    :database_default :semantic_type :has_field_values])
      (assoc :field_id (:id field))))

(defn- analyze-copy!
  "Analyze the copy of `table` at `place`, whose Table record has the id `copy-id`. The run has written the copy, so a
  failure is only logged: the records then lack what analysis finds."
  [table place copy-id]
  (try
    (table-workspace-copy/update-analysis! (database-routing/with-anonymous-router-access
                                             (sync/table-analysis (at-place table place)))
                                           copy-id)
    (catch Exception e
      (log/warnf e "Error analyzing the copy of %s.%s: %s" (:schema table) (:name table) (ex-message e)))))

(mu/defn record! :- [:maybe ::warehouse-schema.schema/table]
  "Record the copy of `target`, a table of `database`, that a transform run wrote into the workspace of the worktree
  this thread works in, analyze it, and return the Table row of `target`. `call-saving` gets a thunk that writes the
  records to the app DB, and returns whether it called the thunk. Records nothing, and returns nil, when `target` has
  no remapping (for example, a schema change deleted it during the run), when the copy has no columns, or when
  `call-saving` returns false."
  [database    :- ::lib.schema.metadata/database
   target      :- [:map [:schema {:optional true} [:maybe :string]] [:name :string]]
   call-saving :- [:=> [:cat fn?] :boolean]]
  (if-let [place (copy-place (:id database) target)]
    (let [table           (sync/ensure-table! database (select-keys target [:schema :name]))
          field-metadatas (sort-by :database-position (sync/table-fields-metadata database table place))]
      (if (empty? field-metadatas)
        (log/warnf "The copy of %s.%s in Database %d has no columns, so nothing is recorded"
                   (:schema target) (:name target) (:id database))
        (let [copies   (mapv (partial field-copy table) (sync/ensure-fields! table field-metadatas))
              ;; the id of the record this run writes, so that what analysis finds is not saved to that of a later run
              copy-ids (volatile! {})]
          (when (call-saving (fn []
                               (vreset! copy-ids (sql-errors/call-retrying-duplicate-keys
                                                  #(table-workspace-copy/replace-table-copies!
                                                    [{:table_id (:id table), :fields copies}])))))
            (analyze-copy! table place (get @copy-ids (:id table)))
            table))))
    (log/warnf "%s.%s in Database %d has no remapping, so no copy is recorded"
               (:schema target) (:name target) (:id database))))

(defn- refingerprint-copied-field!
  "Refingerprint `field`, as this thread reads it, from the copy of `table`, its Table, at `place`, on the record of the
  default worktree with `sampled-copy-id` only, and return the stats, or the Exception that it threw."
  [field table place sampled-copy-id]
  (sync-util/with-error-handling (format "Error refingerprinting the copy of field %s"
                                         (sync-util/name-for-logging field))
    (let [{:keys [rows stats]} (database-routing/with-anonymous-router-access
                                 (sync/field-fingerprint field (at-place table place)))]
      ;; every worktree reads the records of the default worktree
      (app-db/with-default-worktree-scope
        (table-workspace-copy/update-analysis! rows sampled-copy-id))
      stats)))

(defenterprise call-refingerprinting-field
  "Refingerprints the copy of the Table of `field` when the default worktree has one, which every worktree reads, on
  the records of the copy, and calls `refingerprint!` otherwise. Not gated on premium features: a copy record must be
  respected whatever the current token."
  :feature :none
  [field refingerprint!]
  (let [table           (field/table field)
        ;; read before the sample, so that what it finds is not saved to the record of a later run
        sampled-copy-id (get (table-workspace-copy/read-copy-ids [(:id table)]) (:id table))
        place           (when sampled-copy-id
                          (copy-place (:db_id table) table))]
    (if place
      (refingerprint-copied-field! field table place sampled-copy-id)
      (refingerprint!))))

(defenterprise table-copy-ids-in-database
  "Enterprise impl. Not gated on premium features: a copy record must be respected whatever the current token."
  :feature :none
  [database-id]
  (table-workspace-copy/read-copy-ids-in-database database-id))

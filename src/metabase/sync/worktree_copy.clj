(ns metabase.sync.worktree-copy
  "The metadata of the copy that a transform run in a remote sync worktree wrote into the worktree's own workspace.
  Sync, in the default worktree, never sees that copy. So the run describes it with the worktree's connection, makes
  sure the Table and its columns have shared rows (new ones inactive, so that no other worktree lists them), and
  records which columns the copy has, with their types, for the worktree only."
  (:require
   [metabase.app-db.core :as mdb]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.sync.db :as sync.db]
   [metabase.sync.fetch-metadata :as fetch-metadata]
   [metabase.sync.sync-metadata.fields.common :as common]
   [metabase.sync.sync-metadata.fields.sync-instances :as sync-instances]
   [metabase.sync.sync-metadata.tables :as sync-metadata.tables]
   [metabase.sync.updates :as sync.updates]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.warehouse-schema.core :as warehouse-schema]
   [metabase.warehouse-schema.models.table :as table]
   [metabase.warehouse-schema.schema :as warehouse-schema.schema]))

(set! *warn-on-reflection* true)

(defn- insert-or-read
  "Call `insert!`, and when it throws, call `read` and return what it returns if that is not empty, else throw.
  Another worktree's run can insert the same shared row at the same time; on H2 the second insert waits for the first
  to commit and then fails on the unique key, so the row is there to read."
  [insert! read]
  (try
    (insert!)
    (catch Exception e
      (or (not-empty (read))
          (throw e)))))

(defn- shared-table!
  "The Table row of `target` in `database`, inserted inactive when there is none."
  [database {:keys [schema name]}]
  (let [read #(sync.db/table-by-schema-and-name (:id database) schema name)]
    (or (read)
        (insert-or-read
         #(first (table/create-tables!
                  [(assoc (sync-metadata.tables/new-table-row database
                                                              {:schema         schema
                                                               :name           name
                                                               :data_authority :computed
                                                               :data_source    :metabase-transform
                                                               :is_writable    false}
                                                              {:sample? false})
                          :active false
                          :initial_sync_status "complete")]))
         read))))

(defn- shared-fields!
  "The top-level Field rows of `table` for the columns `field-metadatas`, by lower-cased name, inserting inactive the
  ones there are none of."
  [table field-metadatas]
  (let [read     #(into {}
                        (map (juxt common/canonical-name identity))
                        (sync.db/top-level-fields-by-lower-name (:id table) (map common/canonical-name field-metadatas)))
        existing (read)
        missing  (remove (comp existing common/canonical-name) field-metadatas)]
    (if (empty? missing)
      existing
      (let [insert! #(sync.updates/create-fields! (map (fn [row] (assoc row :active false))
                                                       (sync-instances/new-field-rows table missing nil)))]
        (insert-or-read insert! #(let [fields (read)]
                                   (when (every? (comp fields common/canonical-name) field-metadatas)
                                     fields)))
        (read)))))

(defn- field-copy
  "The copy record of the column `field-metadata`, whose shared Field row is `field`."
  [field {:keys [base-type effective-type coercion-strategy database-type database-position]}]
  {:field_id          (:id field)
   :base_type         base-type
   :effective_type    (if (and effective-type coercion-strategy) effective-type base-type)
   :database_type     (or database-type "NULL")
   :database_position database-position})

(mu/defn record-worktree-copy! :- [:maybe ::warehouse-schema.schema/table]
  "Record the copy of `target`, a table of `database`, that a transform run in the remote sync worktree this thread
  works in wrote into the worktree's own workspace, and return the shared Table row of `target`. Describes the copy
  with the worktree's connection and remappings. Returns nil, and records nothing, when the copy has no columns."
  [database :- ::lib.schema.metadata/database
   target   :- [:map [:schema {:optional true} [:maybe :string]] [:name :string]]]
  (let [table           (mdb/with-default-worktree-scope (shared-table! database target))
        field-metadatas (sort-by :database-position
                                 (fetch-metadata/table-fields-metadata database table (fetch-metadata/table-remapper database)))]
    (if (empty? field-metadatas)
      (log/warnf "The copy of %s.%s in Database %d has no columns, so nothing is recorded"
                 (:schema target) (:name target) (:id database))
      (let [fields (mdb/with-default-worktree-scope (shared-fields! table field-metadatas))]
        (warehouse-schema/replace-table-copy! (:id table)
                                              (mapv #(field-copy (fields (common/canonical-name %)) %) field-metadatas))
        table))))

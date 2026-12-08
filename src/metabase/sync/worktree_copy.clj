(ns metabase.sync.worktree-copy
  "The metadata of the copy that a transform run in a remote sync worktree wrote into the worktree's own workspace.
  Sync, in the default worktree, never sees that copy. So the run describes it with the worktree's connection, makes
  sure the Table and its columns have shared rows (new ones inactive, so that no other worktree lists them), and
  records which columns the copy has, with their names and types, for the worktree only."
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
   [metabase.warehouse-schema.models.table :as table]
   [metabase.warehouse-schema.models.table-workspace-copy :as table-workspace-copy]
   [metabase.warehouse-schema.schema :as warehouse-schema.schema]))

(set! *warn-on-reflection* true)

(def ^:private insert-attempts
  "How many times a run tries to insert the shared rows it is missing. Another worktree's run, or a sync, can insert
  some of the same rows at the same time: the insert then fails on the unique key, and the next attempt reads them."
  3)

(defn- insert-missing!
  "Call `read-and-insert!`, which reads the rows there are, inserts the ones missing, and returns what the caller
  needs, up to [[insert-attempts]] times while it throws."
  [read-and-insert!]
  (loop [attempt 1]
    (let [result (try
                   {:value (read-and-insert!)}
                   (catch Exception e
                     (when (>= attempt insert-attempts)
                       (throw e))
                     (log/debugf e "Another writer inserted a shared row first; reading again (attempt %d)" attempt)
                     nil))]
      (if result
        (:value result)
        (recur (inc attempt))))))

(defn- shared-table!
  "The Table row of `target` in `database`, inserted inactive when there is none."
  [database {:keys [schema name]}]
  (insert-missing!
   #(or (sync.db/table-by-schema-and-name (:id database) schema name)
        (first (table/create-tables!
                [(assoc (sync-metadata.tables/new-table-row database
                                                            {:schema         schema
                                                             :name           name
                                                             :data_authority :computed
                                                             :data_source    :metabase-transform
                                                             :is_writable    false}
                                                            {:sample? false})
                        :active false
                        :initial_sync_status "complete")])))))

(defn- match-fields
  "The Field of `fields` that each column of `field-metadatas` is, as sync matches them: by exact name first, then by
  lower-cased name, each Field at most once. A map of column metadata to Field, without the columns with no Field."
  [field-metadatas fields]
  (let [by-name  (into {} (map (juxt :name identity)) fields)
        by-lower (group-by common/canonical-name fields)
        exact    (into {} (keep (fn [m] (when-let [field (by-name (:name m))] [m field]))) field-metadatas)]
    (first (reduce (fn [[matched used] m]
                     (if (contains? matched m)
                       [matched used]
                       (if-let [field (some #(when-not (used (:id %)) %) (by-lower (common/canonical-name m)))]
                         [(assoc matched m field) (conj used (:id field))]
                         [matched used])))
                   [exact (into #{} (map :id) (vals exact))]
                   field-metadatas))))

(defn- shared-fields!
  "The top-level Field row of `table` that each column of `field-metadatas` is, as a map of column metadata to Field,
  inserting inactive the ones there are none of."
  [table field-metadatas]
  (insert-missing!
   #(let [matched (match-fields field-metadatas
                                (sync.db/top-level-fields-by-lower-name (:id table)
                                                                        (map common/canonical-name field-metadatas)))
          missing (remove (partial contains? matched) field-metadatas)]
      (if (empty? missing)
        matched
        (merge matched
               (match-fields missing
                             (sync.updates/create-fields! (map (fn [row] (assoc row :active false))
                                                               (sync-instances/new-field-rows table missing nil)))))))))

(defn- field-copy
  "The copy record of the column `field-metadata`, whose shared Field row is `field`."
  [[{:keys [base-type database-type database-position] column-name :name} field]]
  {:field_id          (:id field)
   :name              column-name
   :base_type         base-type
   :database_type     (or database-type "NULL")
   :database_position database-position})

(mu/defn record-worktree-copy! :- [:maybe ::warehouse-schema.schema/table]
  "Record the copy of `target`, a table of `database`, that a transform run in the remote sync worktree this thread
  works in wrote into the worktree's own workspace, and return the shared Table row of `target`. Describes the copy
  with the worktree's connection and remappings. Records nothing, and returns nil, when the worktree has no remapping
  of `target` (a schema change deleted it during the run, so the worktree reads the canonical table), or when the
  copy has no columns."
  [database :- ::lib.schema.metadata/database
   target   :- [:map [:schema {:optional true} [:maybe :string]] [:name :string]]]
  (let [remap-table (fetch-metadata/table-remapper database)]
    (if-not (remap-table {:schema (:schema target) :name (:name target)})
      (log/warnf "The worktree has no remapping of %s.%s in Database %d, so no copy is recorded"
                 (:schema target) (:name target) (:id database))
      (let [table           (mdb/with-default-worktree-scope (shared-table! database target))
            field-metadatas (sort-by :database-position
                                     (fetch-metadata/table-fields-metadata database table remap-table))]
        (if (empty? field-metadatas)
          (log/warnf "The copy of %s.%s in Database %d has no columns, so nothing is recorded"
                     (:schema target) (:name target) (:id database))
          (let [matched (mdb/with-default-worktree-scope (shared-fields! table field-metadatas))]
            (table-workspace-copy/replace-table-copy! (:id table) (mapv field-copy matched))
            table))))))

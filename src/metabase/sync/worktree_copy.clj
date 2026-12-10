(ns metabase.sync.worktree-copy
  "The metadata of the copy that a transform run in a remote sync worktree wrote into the worktree's own workspace.
  Sync, in the default worktree, never sees that copy. So the run describes it with the worktree's connection, makes
  sure the Table and its columns have shared rows (new ones inactive, so that no other worktree lists them), and
  records which columns the copy has, with their names, types and flags, for the worktree only. Then it analyzes the
  copy in the worktree, so that the worktree reads the copy's fingerprints and semantic types too."
  (:require
   [metabase.app-db.core :as mdb]
   [metabase.app-db.sql-errors :as sql-errors]
   [metabase.database-routing.core :as database-routing]
   [metabase.driver.util :as driver.u]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.sync.analyze :as analyze]
   [metabase.sync.analyze.fingerprint :as sync.fingerprint]
   [metabase.sync.db :as sync.db]
   [metabase.sync.fetch-metadata :as fetch-metadata]
   [metabase.sync.sync-metadata.fields.common :as common]
   [metabase.sync.sync-metadata.fields.sync-instances :as sync-instances]
   [metabase.sync.sync-metadata.tables :as sync-metadata.tables]
   [metabase.sync.updates :as sync.updates]
   [metabase.sync.util :as sync-util]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.warehouse-schema.models.field :as field]
   [metabase.warehouse-schema.models.table :as table]
   [metabase.warehouse-schema.models.table-workspace-copy :as table-workspace-copy]
   [metabase.warehouse-schema.schema :as warehouse-schema.schema]))

(set! *warn-on-reflection* true)

(def ^:private insert-attempts
  "How many times a run tries to insert rows. Another writer can insert some of the same rows at the same time, such as a
  sync or another worktree's run for the shared rows: the insert then fails on the unique key, and the next attempt
  reads or replaces them."
  3)

(defn- insert-with-retries!
  "Call `insert!`, which reads or deletes the rows there are, inserts the ones missing, and returns what the caller
  needs, up to [[insert-attempts]] times while an insert fails on a unique key."
  [insert!]
  (loop [attempt 1]
    (let [result (try
                   {:value (insert!)}
                   (catch Exception e
                     (when (or (>= attempt insert-attempts)
                               (not (sql-errors/duplicate-key? e)))
                       (throw e))
                     (log/debugf e "Another writer inserted a row first; trying again (attempt %d)" attempt)
                     nil))]
      (if result
        (:value result)
        (recur (inc attempt))))))

(defn- shared-table!
  "The Table row of `target` in `database`, inserted inactive when there is none."
  [database {:keys [schema name]}]
  (insert-with-retries!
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
  (insert-with-retries!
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
  "The copy record of the column `field-metadata` of `table`, whose shared Field row is `field`: what sync would store
  of the column if it were new."
  [table [field-metadata field]]
  (-> (first (sync-instances/new-field-rows table [field-metadata] nil))
      (select-keys [:name :base_type :database_type :database_position :database_is_pk :database_is_nullable
                    :database_is_generated :database_is_auto_increment :database_required :database_partitioned
                    :database_default :semantic_type :has_field_values])
      (assoc :field_id (:id field))))

(defn- copy-spec
  "The `:schema` and `:name` of the copy of `table`, or of a map with its `:schema` and `:name`, that `remap-table` gives,
  or nil when the worktree reads the table itself."
  [remap-table table]
  (some-> (remap-table {:schema (:schema table) :name (:name table)})
          (select-keys [:schema :name])))

(defn- call-analyzing-copy
  "Call `f`, which analyzes the worktree's copy of the Table with `table-id`, and return its value. What it finds is saved
  only while the record of the copy is the one there is now."
  [table-id f]
  (binding [sync.updates/*sampled-copy-id* (:copy_id (first (table-workspace-copy/tables-with-copy-ids [table-id])))]
    (database-routing/with-anonymous-router-access
      (f))))

(defn- analyze-copy!
  "Analyze the copy of `table` at `spec`, its [[copy-spec]]. The run has written the copy, so a failure is only logged:
  the worktree then lacks the results of the step that failed and of those after it."
  [table spec]
  (try
    (call-analyzing-copy (:id table) #(analyze/analyze-worktree-copy! (merge table spec)))
    (catch Exception e
      (log/warnf e "Error analyzing the copy of %s.%s: %s" (:schema table) (:name table) (ex-message e)))))

(mu/defn record-worktree-copy! :- [:maybe ::warehouse-schema.schema/table]
  "Record the copy of `target`, a table of `database`, that a transform run in the remote sync worktree this thread
  works in wrote into the worktree's own workspace, analyze it, and return the shared Table row of `target`. Describes
  and samples the copy with the worktree's connection and remappings. Records nothing, and returns nil, when the
  worktree has no remapping of `target` (a schema change deleted it during the run, so the worktree reads the canonical
  table), when the copy has no columns, or when `call-saving` returns false: it gets a function that writes the records
  to the app DB, and returns whether it called it."
  [database    :- ::lib.schema.metadata/database
   target      :- [:map [:schema {:optional true} [:maybe :string]] [:name :string]]
   call-saving :- [:=> [:cat fn?] :boolean]]
  (let [remap-table (fetch-metadata/table-remapper database)
        spec        (copy-spec remap-table target)]
    (if-not spec
      (log/warnf "The worktree has no remapping of %s.%s in Database %d, so no copy is recorded"
                 (:schema target) (:name target) (:id database))
      (let [table           (mdb/with-default-worktree-scope (shared-table! database target))
            field-metadatas (sort-by :database-position
                                     (fetch-metadata/table-fields-metadata database table remap-table))]
        (if (empty? field-metadatas)
          (log/warnf "The copy of %s.%s in Database %d has no columns, so nothing is recorded"
                     (:schema target) (:name target) (:id database))
          (let [matched (mdb/with-default-worktree-scope (shared-fields! table field-metadatas))
                copies  (mapv (partial field-copy table) matched)]
            (when (call-saving (fn []
                                 (insert-with-retries!
                                  #(table-workspace-copy/replace-table-copy! (:id table) copies))))
              (analyze-copy! table spec)
              table)))))))

(mu/defn refingerprint-copied-field!
  "Refingerprint `field`, as the remote sync worktree this thread works in types it, from the worktree's copy of its
  Table, for the worktree only, and return the stats, or the Exception that it threw. Does nothing, and returns nil,
  when the worktree has no copy of the Table: every worktree reads the fingerprint then, and it is the default
  worktree's to make."
  [field :- ::warehouse-schema.schema/field]
  (let [table (field/table field)]
    (when-let [spec (copy-spec (fetch-metadata/table-remapper (driver.u/lib-database (:db_id table))) table)]
      (sync-util/with-error-handling (format "Error refingerprinting the copy of field %s"
                                             (sync-util/name-for-logging field))
        (call-analyzing-copy (:id table) #(sync.fingerprint/refingerprint-field! field (merge table spec)))))))

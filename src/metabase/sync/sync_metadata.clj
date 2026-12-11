(ns metabase.sync.sync-metadata
  "Logic responsible for syncing the metadata for an entire database.
   Delegates to different subtasks:

   1.  Sync database properties (DBMS version, timezone, and default schema)
   2.  Sync tables (`metabase.sync.sync-metadata.tables`)
   3.  Sync fields (`metabase.sync.sync-metadata.fields`)
   4.  Sync FKs and indexes
   5.  Sync Metabase Metadata table (`metabase.sync.sync-metadata.metabase-metadata`)"
  (:require
   [metabase.database-routing.core :as database-routing]
   [metabase.driver.util :as driver.u]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.sync.fetch-metadata :as fetch-metadata]
   [metabase.sync.sync-metadata.constraints :as sync-constraints]
   [metabase.sync.sync-metadata.dbms-version :as sync-dbms-ver]
   [metabase.sync.sync-metadata.default-schema :as sync-default-schema]
   [metabase.sync.sync-metadata.fields :as sync-fields]
   [metabase.sync.sync-metadata.fks :as sync-fks]
   [metabase.sync.sync-metadata.indexes :as sync-indexes]
   [metabase.sync.sync-metadata.metabase-metadata :as metabase-metadata]
   [metabase.sync.sync-metadata.sync-timezone :as sync-tz]
   [metabase.sync.sync-metadata.tables :as sync-tables]
   [metabase.sync.util :as sync-util]
   [metabase.tracing.core :as tracing]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.warehouse-schema.schema :as warehouse-schema.schema]))

(defn- sync-dbms-version-summary [{:keys [version] :as _step-info}]
  (if version
    (format "Found DBMS version %s" version)
    "Could not determine DBMS version"))

(defn- sync-fields-summary [{:keys [total-fields updated-fields] :as _step-info}]
  (format "Total number of fields sync''d %d, number of fields updated %d"
          total-fields updated-fields))

(defn- sync-tables-summary [{:keys [total-tables updated-tables] :as _step-info}]
  (format "Total number of tables sync''d %d, number of tables updated %d"
          total-tables updated-tables))

(defn- sync-timezone-summary [{:keys [timezone-id]}]
  (format "Found timezone id %s" timezone-id))

(defn- sync-default-schema-summary [{:keys [default-schema]}]
  (format "Found default schema %s" default-schema))

(defn- sync-fks-summary [{:keys [total-fks updated-fks total-failed]}]
  (format "Total number of foreign keys sync''d %d, %d updated and %d tables failed to update"
          total-fks updated-fks total-failed))

(defn- sync-indexes-summary [{:keys [total-indexes added-indexes removed-indexes]}]
  (format "Total number of indexes sync''d %d, %d added and %d removed"
          total-indexes added-indexes removed-indexes))

(defn- sync-constraints-summary [{:keys [total-constraints updated-constraints]}]
  (format "Total number of table constraints sync''d %d, %d updated"
          (or total-constraints 0) (or updated-constraints 0)))

(defn- make-sync-steps [db-metadata]
  [(sync-util/create-sync-step "sync-dbms-version" sync-dbms-ver/sync-dbms-version! sync-dbms-version-summary)
   (sync-util/create-sync-step "sync-timezone" sync-tz/sync-timezone! sync-timezone-summary)
   (sync-util/create-sync-step "sync-default-schema" sync-default-schema/sync-default-schema! sync-default-schema-summary)
   ;; Make sure the relevant table models are up-to-date
   (sync-util/create-sync-step "sync-tables" #(sync-tables/sync-tables-and-database! % db-metadata) sync-tables-summary true)
   ;; Now for each table, sync the fields
   (sync-util/create-sync-step "sync-fields" sync-fields/sync-fields! sync-fields-summary true)
   ;; Now for each table, sync the FKS. This has to be done after syncing all the fields to make sure target fields exist
   (sync-util/create-sync-step "sync-fks" sync-fks/sync-fks! sync-fks-summary)
   ;; Sync table-level PK/unique/FK/check constraints if the driver supports them
   (sync-util/create-sync-step "sync-constraints" sync-constraints/sync-constraints! sync-constraints-summary)
   ;; Sync index info if the database supports it
   (sync-util/create-sync-step "sync-indexes" sync-indexes/maybe-sync-indexes! sync-indexes-summary)
   ;; Sync the metabase metadata table if it exists.
   (sync-util/create-sync-step "sync-metabase-metadata" #(metabase-metadata/sync-metabase-metadata! % db-metadata))])

(mu/defn- sync-db-metadata!*
  "Shared core of [[sync-db-metadata!]] and [[sync-db-metadata-explicit!]]: the metadata sync work,
  without the surrounding `*-sync-operation` wrapper (which is what applies the eligibility gating)."
  [database :- ::lib.schema.metadata/database]
  (let [db-metadata     (try
                          (tracing/with-span :sync "sync.metadata.fetch-metadata" {:db/id (:id database)}
                            (fetch-metadata/db-metadata database))
                          (catch Throwable e
                            ;; `log-if-error` logs a transient failure only at DEBUG, and the sync operation rethrows
                            ;; it without logging, so a caller that drops the exception (e.g. a `future`) leaves no
                            ;; other trace
                            (when (sync-util/transient-exception? e)
                              (log/warnf "Could not fetch metadata for %s: %s"
                                         (sync-util/name-for-logging database) (ex-message e)))
                            (sync-util/set-initial-database-sync-aborted! database e)
                            (throw e)))
        ;; holder the `sync-tables` step fills with any `_metabase_metadata` table(s) as it streams
        ;; `:tables`, so the later `sync-metabase-metadata` step doesn't have to re-scan them
        db-metadata     (assoc db-metadata :metabase-metadata-tables (volatile! []))
        steps           (make-sync-steps db-metadata)
        essential-steps (into #{} (comp (filter :essential?) (map :step-name)) steps)
        results         (sync-util/run-sync-operation "sync" database steps)
        abort-cause     (or (some (fn [[_ step-results]]
                                    (when (sync-util/abandon-sync? step-results)
                                      (:throwable step-results)))
                                  (:steps results))
                            (some (fn [[step-name step-results]]
                                    (when (and (contains? essential-steps step-name)
                                               (sync-util/step-failed? step-results))
                                      (:throwable step-results)))
                                  (:steps results)))]
    (if abort-cause
      (sync-util/set-initial-database-sync-aborted! database abort-cause)
      (sync-util/set-initial-database-sync-complete! database))
    results))

(mu/defn sync-db-metadata!
  "Sync the metadata for a Metabase `database`. This makes sure child Table & Field objects are synchronized.
  Subject to the `disable-auto-sync` setting; for an explicit user-requested sync use
  [[sync-db-metadata-explicit!]]."
  [database-id :- ::lib.schema.id/database]
  (let [database (driver.u/lib-database database-id)]
    (sync-util/sync-operation :sync-metadata database (format "Sync metadata for %s" (sync-util/name-for-logging database))
      (sync-db-metadata!* database))))

(mu/defn sync-db-metadata-explicit!
  "Like [[sync-db-metadata!]], but for an explicit, user-requested sync (e.g. the Sync-now button):
  runs even when the `disable-auto-sync` setting is enabled."
  [database-id :- ::lib.schema.id/database]
  (let [database (driver.u/lib-database database-id)]
    (sync-util/explicit-sync-operation :sync-metadata database (format "Sync metadata for %s" (sync-util/name-for-logging database))
                                       (sync-db-metadata!* database))))

(mu/defn sync-table-metadata!
  "Sync the metadata for an individual `table` -- make sure Fields and FKs are up-to-date."
  ([table :- ::warehouse-schema.schema/table]
   (sync-table-metadata! (driver.u/lib-database (:db_id table)) table))

  ([database :- ::lib.schema.metadata/database
    table    :- ::warehouse-schema.schema/table]
   (database-routing/with-anonymous-router-access
     (let [remap-table (fetch-metadata/table-remapper database)]
       (sync-fields/sync-fields-for-table! database table remap-table)
       (sync-fks/sync-fks-for-table! database table)
       (sync-constraints/sync-constraints-for-table! database table)
       (sync-indexes/maybe-sync-indexes-for-table! database table remap-table)))))

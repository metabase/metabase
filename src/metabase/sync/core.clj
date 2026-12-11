(ns metabase.sync.core
  "API namespace for the `sync` module. Sync is in charge of taking a connected Database and recording metadata about it
  -- Tables and Fields. Each of its functions runs in the default remote sync worktree, the main app, whatever
  worktree its caller works in, since the metadata it records belongs to every worktree."
  (:require
   [metabase.app-db.core :as mdb]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.sync.analyze :as analyze]
   [metabase.sync.analyze.data-sensitivity :as data-sensitivity]
   [metabase.sync.field-values :as sync.field-values]
   [metabase.sync.schema :as sync.schema]
   [metabase.sync.sync :as sync.sync]
   [metabase.sync.sync-metadata :as sync-metadata]
   [metabase.sync.sync-metadata.fields :as sync-metadata.fields]
   [metabase.sync.sync-metadata.tables :as sync-metadata.tables]
   [metabase.sync.task.sync-database :as task.sync-database]
   [metabase.util.malli :as mu]
   [metabase.warehouse-schema.schema :as warehouse-schema.schema]
   [metabase.warehouses.schema :as warehouses.schema]))

(mu/defn analyze-db!
  "Perform in-depth analysis on the data for all Tables in the Database with `database-id`."
  [database-id :- ::lib.schema.id/database]
  (mdb/with-default-worktree-scope
    (analyze/analyze-db! database-id)))

(mu/defn analyze-db-explicit!
  "Perform explicit user-requested analysis on the data for all Tables in the Database with `database-id`."
  [database-id :- ::lib.schema.id/database]
  (mdb/with-default-worktree-scope
    (analyze/analyze-db-explicit! database-id)))

(mu/defn analyze-internals-db!
  "Collect Stage 1B zero-data-scan engine internals for the Database with `database-id`."
  [database-id :- ::lib.schema.id/database]
  (mdb/with-default-worktree-scope
    (analyze/analyze-internals-db! database-id)))

(mu/defn analyze-internals-db-explicit!
  "Explicit user-requested Stage 1B zero-data-scan engine internals collection for the Database with `database-id`."
  [database-id :- ::lib.schema.id/database]
  (mdb/with-default-worktree-scope
    (analyze/analyze-internals-db-explicit! database-id)))

(mu/defn reset-data-sensitivity!
  "Clear every classifier-written `data_sensitivity` in the Database with `database-id` so the next scan recomputes
  them."
  [database-id :- ::lib.schema.id/database]
  (mdb/with-default-worktree-scope
    (data-sensitivity/reset-data-sensitivity! database-id)))

(mu/defn scan-data-sensitivity!
  "Scan the Database with `database-id` for data sensitivity regardless of the setting, with `options`."
  [database-id   :- ::lib.schema.id/database
   & {:as options} :- ::sync.schema/scan-data-sensitivity-options]
  (mdb/with-default-worktree-scope
    (data-sensitivity/scan-data-sensitivity! database-id options)))

(mu/defn sync-fields-grouped-by-table!
  "Sync FieldValues for `fields`, grouping by `:table_id`."
  [fields :- [:maybe [:sequential ::warehouse-schema.schema/field]]]
  (mdb/with-default-worktree-scope
    (sync.field-values/sync-fields-grouped-by-table! fields)))

(mu/defn update-field-values!
  "Update the advanced FieldValues for the Tables in the Database with `database-id` (as needed)."
  [database-id :- ::lib.schema.id/database]
  (mdb/with-default-worktree-scope
    (sync.field-values/update-field-values! database-id)))

(mu/defn update-field-values-for-on-demand-dbs!
  "Update the FieldValues for any Fields with `field-ids` if the Field should have FieldValues and it belongs to a
  Database that is set to do 'On-Demand' syncing."
  [field-ids :- [:set ::lib.schema.id/field]]
  (mdb/with-default-worktree-scope
    (sync.field-values/update-field-values-for-on-demand-dbs! field-ids)))

(mu/defn update-field-values-for-table!
  "Update the FieldValues for all Fields (as needed) for `table`."
  [table :- ::warehouse-schema.schema/table]
  (mdb/with-default-worktree-scope
    (sync.field-values/update-field-values-for-table! table)))

(mu/defn refingerprint-field!
  "Refingerprint a field, usually after its type changes."
  [field :- ::warehouse-schema.schema/field]
  (mdb/with-default-worktree-scope
    (sync.sync/refingerprint-field! field)))

(mu/defn start-initial-sync!
  "Start the first sync of `database`, which a user created through the API when `previous-database` is nil, or
  connected when `previous-database` was a stub."
  [database          :- ::warehouses.schema/database
   previous-database :- [:maybe ::warehouses.schema/database]]
  (mdb/with-default-worktree-scope
    (sync.sync/start-initial-sync! database previous-database)))

(mu/defn sync-database!
  "Perform all the different sync operations synchronously for the Database with `database-id`, with `options`."
  ([database-id :- ::lib.schema.id/database]
   (mdb/with-default-worktree-scope
     (sync.sync/sync-database! database-id)))
  ([database-id :- ::lib.schema.id/database
    options     :- ::sync.schema/sync-database-options]
   (mdb/with-default-worktree-scope
     (sync.sync/sync-database! database-id options))))

(mu/defn sync-table!
  "Perform all the different sync operations synchronously for a given `table`."
  [table :- ::warehouse-schema.schema/table]
  (mdb/with-default-worktree-scope
    (sync.sync/sync-table! table)))

(mu/defn sync-tables-in-background!
  "Syncs `tables` on a background thread, Database by Database, skipping the Databases it cannot connect to."
  [tables :- [:maybe [:sequential ::warehouse-schema.schema/table]]]
  (mdb/with-default-worktree-scope
    (sync.sync/sync-tables-in-background! tables)))

(mu/defn sync-db-metadata!
  "Sync the metadata for the Database with `database-id`."
  [database-id :- ::lib.schema.id/database]
  (mdb/with-default-worktree-scope
    (sync-metadata/sync-db-metadata! database-id)))

(mu/defn sync-fields-for-table!
  "Sync the Fields of `table` into the application database."
  [table :- ::warehouse-schema.schema/table]
  (mdb/with-default-worktree-scope
    (sync-metadata.fields/sync-fields-for-table! table)))

(mu/defn create-table!
  "Creates a new table in the database, ready to be synced."
  [database :- ::lib.schema.metadata/database
   table    :- ::sync.schema/table-metadata]
  (mdb/with-default-worktree-scope
    (sync-metadata.tables/create-table! database table)))

(mu/defn schedule-database-sync!
  "Request a sync and optional analysis of the Database with `database-id`."
  ([database-id :- ::lib.schema.id/database]
   (mdb/with-default-worktree-scope
     (task.sync-database/schedule-database-sync! database-id)))
  ([database-id :- ::lib.schema.id/database
    options     :- ::sync.schema/sync-database-options]
   (mdb/with-default-worktree-scope
     (task.sync-database/schedule-database-sync! database-id options))))

(mu/defn schedule-database-analyze!
  "Request an asynchronous Stage 1B analysis of the Database with `database-id`."
  ([database-id :- ::lib.schema.id/database]
   (mdb/with-default-worktree-scope
     (task.sync-database/schedule-database-analyze! database-id)))
  ([database-id :- ::lib.schema.id/database
    options     :- ::sync.schema/analyze-database-options]
   (mdb/with-default-worktree-scope
     (task.sync-database/schedule-database-analyze! database-id options))))

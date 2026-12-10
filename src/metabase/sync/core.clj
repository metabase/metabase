(ns metabase.sync.core
  "API namespace for the `sync` module. Sync is in charge of taking a connected Database and recording metadata about it
  -- Tables and Fields. That metadata belongs to every remote sync worktree, so a function here runs in the default
  worktree, whatever worktree its caller works in. The exceptions say so: they record the metadata of a worktree's own
  copies of tables."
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
   [metabase.sync.worktree-copy :as worktree-copy]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.warehouse-schema.schema :as warehouse-schema.schema]
   [metabase.warehouses.schema :as warehouses.schema]))

(defn check-default-worktree
  "Throws a 400 in a remote sync worktree other than the default one, for a request to sync a Database or scan its field
  values. Sync records metadata that belongs to every worktree, so it runs only for a request in the default one."
  []
  (mdb/check-default-worktree (tru "Syncs and field value scans can only be run in the default worktree.")))

(mu/defn analyze-db!
  "Perform in-depth analysis on the data for all Tables in the Database with `database-id`."
  [database-id :- ::lib.schema.id/database]
  (mdb/with-default-worktree-scope
    (analyze/analyze-db! database-id)))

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
  "Refingerprint a field, usually after its type changes. In a remote sync worktree other than the default one, whose
  users can give the field a type of its own, it refingerprints only the worktree's copy of the field's Table, for that
  worktree, and returns nil when there is none."
  [field :- ::warehouse-schema.schema/field]
  (if (mdb/non-default-worktree?)
    (worktree-copy/refingerprint-copied-field! field)
    (mdb/with-default-worktree-scope
      (sync.sync/refingerprint-field! field))))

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
  "Syncs `tables`, which an edit made visible, on a background thread, Database by Database, skipping the Databases it
  cannot connect to. Does nothing in a remote sync worktree other than the default one, whose edits are its own."
  [tables :- [:maybe [:sequential ::warehouse-schema.schema/table]]]
  (when-not (mdb/non-default-worktree?)
    (mdb/with-default-worktree-scope
      (sync.sync/sync-tables-in-background! tables))))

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

(mu/defn record-worktree-copy! :- [:maybe ::warehouse-schema.schema/table]
  "Record and analyze the copy of `target`, a table of `database`, that a transform run in the remote sync worktree this
  thread works in wrote into the worktree's own workspace, so that only that worktree sees the copy's columns. Returns
  the shared Table row of `target`, or nil when the worktree has no remapping of `target`, the copy has no columns, or
  `call-saving` returns false. `call-saving` takes a function that writes the records to the app DB, and returns whether
  it called it, so that the caller can refuse to have them written. Runs in the worktree of its caller."
  [database    :- ::lib.schema.metadata/database
   target      :- [:map [:schema {:optional true} [:maybe :string]] [:name :string]]
   call-saving :- [:=> [:cat fn?] :boolean]]
  (worktree-copy/record-worktree-copy! database target call-saving))

(mu/defn schedule-database-sync!
  "Request a sync and analysis of the Database with `database-id`."
  [database-id :- ::lib.schema.id/database]
  (mdb/with-default-worktree-scope
    (task.sync-database/schedule-database-sync! database-id)))

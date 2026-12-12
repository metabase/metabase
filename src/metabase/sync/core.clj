(ns metabase.sync.core
  "API namespace for the `sync` module. Sync is in charge of taking a connected Database and recording metadata about it
  -- Tables and Fields. The stored Table and Field rows describe the warehouse for every remote sync worktree, so a
  function here reads and writes the stored rows, whatever worktree its caller works in, unless its docstring says that
  it reads what its caller reads."
  (:require
   [metabase.app-db.core :as mdb]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.sync.analyze :as analyze]
   [metabase.sync.analyze.data-sensitivity :as data-sensitivity]
   [metabase.sync.analyze.fingerprint :as sync.fingerprint]
   [metabase.sync.fetch-metadata :as fetch-metadata]
   [metabase.sync.field-values :as sync.field-values]
   [metabase.sync.schema :as sync.schema]
   [metabase.sync.sync :as sync.sync]
   [metabase.sync.sync-metadata :as sync-metadata]
   [metabase.sync.sync-metadata.fields :as sync-metadata.fields]
   [metabase.sync.sync-metadata.fields.sync-instances :as sync-metadata.fields.sync-instances]
   [metabase.sync.sync-metadata.tables :as sync-metadata.tables]
   [metabase.sync.task.sync-database :as task.sync-database]
   [metabase.util.malli :as mu]
   [metabase.warehouse-schema.schema :as warehouse-schema.schema]
   [metabase.warehouses.schema :as warehouses.schema]))

(mu/defn analyze-db!
  "Perform in-depth analysis on the data for all Tables in the Database with `database-id`."
  [database-id :- ::lib.schema.id/database]
  (mdb/with-stored-rows-scope
    (analyze/analyze-db! database-id)))

(mu/defn reset-data-sensitivity!
  "Clear every classifier-written `data_sensitivity` in the Database with `database-id` so the next scan recomputes
  them."
  [database-id :- ::lib.schema.id/database]
  (mdb/with-stored-rows-scope
    (data-sensitivity/reset-data-sensitivity! database-id)))

(mu/defn scan-data-sensitivity!
  "Scan the Database with `database-id` for data sensitivity regardless of the setting, with `options`."
  [database-id   :- ::lib.schema.id/database
   & {:as options} :- ::sync.schema/scan-data-sensitivity-options]
  (mdb/with-stored-rows-scope
    (data-sensitivity/scan-data-sensitivity! database-id options)))

(mu/defn sync-fields-grouped-by-table!
  "Sync FieldValues for `fields`, grouping by `:table_id`."
  [fields :- [:maybe [:sequential ::warehouse-schema.schema/field]]]
  (mdb/with-stored-rows-scope
    (sync.field-values/sync-fields-grouped-by-table! fields)))

(mu/defn update-field-values!
  "Update the advanced FieldValues for the Tables in the Database with `database-id` (as needed)."
  [database-id :- ::lib.schema.id/database]
  (mdb/with-stored-rows-scope
    (sync.field-values/update-field-values! database-id)))

(mu/defn update-field-values-for-on-demand-dbs!
  "Update the FieldValues for any Fields with `field-ids` if the Field should have FieldValues and it belongs to a
  Database that is set to do 'On-Demand' syncing."
  [field-ids :- [:set ::lib.schema.id/field]]
  (mdb/with-stored-rows-scope
    (sync.field-values/update-field-values-for-on-demand-dbs! field-ids)))

(mu/defn update-field-values-for-table!
  "Update the FieldValues for all Fields (as needed) for `table`."
  [table :- ::warehouse-schema.schema/table]
  (mdb/with-stored-rows-scope
    (sync.field-values/update-field-values-for-table! table)))

(mu/defn refingerprint-field!
  "Refingerprint a field, usually after its type changes."
  [field :- ::warehouse-schema.schema/field]
  (mdb/with-stored-rows-scope
    (sync.sync/refingerprint-field! field)))

(mu/defn start-initial-sync!
  "Start the first sync of `database`, which a user created through the API when `previous-database` is nil, or
  connected when `previous-database` was a stub."
  [database          :- ::warehouses.schema/database
   previous-database :- [:maybe ::warehouses.schema/database]]
  (mdb/with-stored-rows-scope
    (sync.sync/start-initial-sync! database previous-database)))

(mu/defn sync-database!
  "Perform all the different sync operations synchronously for the Database with `database-id`, with `options`."
  ([database-id :- ::lib.schema.id/database]
   (mdb/with-stored-rows-scope
     (sync.sync/sync-database! database-id)))
  ([database-id :- ::lib.schema.id/database
    options     :- ::sync.schema/sync-database-options]
   (mdb/with-stored-rows-scope
     (sync.sync/sync-database! database-id options))))

(mu/defn sync-table!
  "Perform all the different sync operations synchronously for a given `table`."
  [table :- ::warehouse-schema.schema/table]
  (mdb/with-stored-rows-scope
    (sync.sync/sync-table! table)))

(mu/defn sync-tables-in-background!
  "Syncs `tables`, which an edit made visible, on a background thread, Database by Database, skipping the Databases it
  cannot connect to. Does nothing in a remote sync worktree other than the default one, whose edits are its own."
  [tables :- [:maybe [:sequential ::warehouse-schema.schema/table]]]
  (when-not (mdb/non-default-worktree?)
    (mdb/with-stored-rows-scope
      (sync.sync/sync-tables-in-background! tables))))

(mu/defn sync-db-metadata!
  "Sync the metadata for the Database with `database-id`."
  [database-id :- ::lib.schema.id/database]
  (mdb/with-stored-rows-scope
    (sync-metadata/sync-db-metadata! database-id)))

(mu/defn sync-fields-for-table!
  "Sync the Fields of `table` into the application database."
  [table :- ::warehouse-schema.schema/table]
  (mdb/with-stored-rows-scope
    (sync-metadata.fields/sync-fields-for-table! table)))

(mu/defn create-table!
  "Creates a new table in the database, ready to be synced."
  [database :- ::lib.schema.metadata/database
   table    :- ::sync.schema/table-metadata]
  (mdb/with-stored-rows-scope
    (sync-metadata.tables/create-table! database table)))

(mu/defn table-fields-metadata :- [:set ::sync.schema/table-metadata-field]
  "The columns of the warehouse table at `place` in `database`, as sync would read those of `table`."
  [database :- ::lib.schema.metadata/database
   table    :- ::warehouse-schema.schema/table
   place    :- [:map [:db [:maybe :string]] [:schema [:maybe :string]] [:name :string]]]
  (fetch-metadata/table-fields-metadata database table (constantly place)))

(mu/defn ensure-table! :- ::warehouse-schema.schema/table
  "The Table row of `target` in `database`, active or not, inserted inactive when there is none."
  [database :- ::lib.schema.metadata/database
   target   :- [:map [:schema {:optional true} [:maybe :string]] [:name :string]]]
  (mdb/with-stored-rows-scope
    (sync-metadata.tables/ensure-table! database target)))

(mu/defn ensure-fields! :- [:map-of ::sync.schema/table-metadata-field ::warehouse-schema.schema/field]
  "The top-level Field row of `table`, active or not, that each column of `field-metadatas` is, by its metadata,
  inserting the missing ones inactive."
  [table           :- ::warehouse-schema.schema/table
   field-metadatas :- [:sequential ::sync.schema/table-metadata-field]]
  (mdb/with-stored-rows-scope
    (sync-metadata.fields.sync-instances/ensure-fields! table field-metadatas)))

(mu/defn new-field-rows :- [:sequential :map]
  "The rows that sync would insert for the columns `field-metadatas` of `table` if they were new, in database position
  order. Writes nothing."
  [table           :- ::warehouse-schema.schema/table
   field-metadatas :- [:sequential ::sync.schema/table-metadata-field]]
  (sync-metadata.fields.sync-instances/new-field-rows table field-metadatas nil))

(mu/defn table-analysis :- [:sequential [:map [:id ::lib.schema.id/field]]]
  "The Field update rows with what analysis finds in a sample of `table`, whose schema and name can be those of another
  table with its columns. Saves nothing, and reads the Fields and the warehouse as its caller does."
  [table :- ::warehouse-schema.schema/table]
  (analyze/table-analysis table))

(mu/defn field-fingerprint :- [:map [:rows [:sequential :map]] [:stats :map]]
  "The fingerprint of `field` from a sample of `table`, its Table, whose schema and name can be those of another table
  with the column: `:rows`, the Field update rows that save it, and `:stats`, what [[refingerprint-field!]] returns.
  Saves nothing, and reads the warehouse as its caller does."
  [field :- ::warehouse-schema.schema/field
   table :- ::warehouse-schema.schema/table]
  (sync.fingerprint/sample-fingerprints table [field]))

(mu/defn schedule-database-sync!
  "Request a sync and analysis of the Database with `database-id`."
  [database-id :- ::lib.schema.id/database]
  (mdb/with-stored-rows-scope
    (task.sync-database/schedule-database-sync! database-id)))

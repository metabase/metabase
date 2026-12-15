(ns metabase.sync.core
  "API namespace for the `sync` module. Sync is in charge of taking a connected Database and recording metadata about it
  -- Tables and Fields. The stored Table and Field rows describe the warehouse for every remote sync worktree, so a
  function here reads and writes the stored rows, whatever worktree its caller works in, unless its docstring says that
  it reads what its caller reads. A caller that syncs the copy of a table in a workspace calls these functions inside
  [[mdb/with-copy-rows-scope]]: they then read and write the rows of the copies of that worktree, and find the warehouse
  table of a copy through its remapping."
  (:require
   [metabase.app-db.core :as mdb]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.sync.analyze :as analyze]
   [metabase.sync.analyze.data-sensitivity :as data-sensitivity]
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
   [metabase.util.malli.registry :as mr]
   [metabase.util.quick-task :as quick-task]
   [metabase.warehouse-schema.schema :as warehouse-schema.schema]
   [metabase.warehouses.schema :as warehouses.schema]
   [metabase.workspaces.core :as workspaces]))

(defmacro ^:private with-sync-rows
  "Runs `body` reading and writing the rows that a sync describes: the stored Table and Field rows of the default
  worktree ([[mdb/with-stored-rows-scope]]), or the rows of the copies of a worktree when the caller already reads
  those, to sync a copy."
  [& body]
  `(let [thunk# (^:once fn* [] ~@body)]
     (if (mdb/copy-rows-scope?)
       (thunk#)
       (mdb/with-stored-rows-scope (thunk#)))))

(mu/defn analyze-db!
  "Perform in-depth analysis on the data for all Tables in the Database with `database-id`."
  [database-id :- ::lib.schema.id/database]
  (with-sync-rows
    (analyze/analyze-db! database-id)))

(mu/defn reset-data-sensitivity!
  "Clear every classifier-written `data_sensitivity` in the Database with `database-id` so the next scan recomputes
  them."
  [database-id :- ::lib.schema.id/database]
  (with-sync-rows
    (data-sensitivity/reset-data-sensitivity! database-id)))

(mu/defn scan-data-sensitivity!
  "Scan the Database with `database-id` for data sensitivity regardless of the setting, with `options`."
  [database-id   :- ::lib.schema.id/database
   & {:as options} :- ::sync.schema/scan-data-sensitivity-options]
  (with-sync-rows
    (data-sensitivity/scan-data-sensitivity! database-id options)))

(mu/defn sync-fields-grouped-by-table!
  "Sync FieldValues for `fields`, grouping by `:table_id`."
  [fields :- [:maybe [:sequential ::warehouse-schema.schema/field]]]
  (with-sync-rows
    (sync.field-values/sync-fields-grouped-by-table! fields)))

(mu/defn update-field-values!
  "Update the advanced FieldValues for the Tables in the Database with `database-id` (as needed)."
  [database-id :- ::lib.schema.id/database]
  (with-sync-rows
    (sync.field-values/update-field-values! database-id)))

(mu/defn update-field-values-for-on-demand-dbs!
  "Update the FieldValues for any Fields with `field-ids` if the Field should have FieldValues and it belongs to a
  Database that is set to do 'On-Demand' syncing."
  [field-ids :- [:set ::lib.schema.id/field]]
  (with-sync-rows
    (sync.field-values/update-field-values-for-on-demand-dbs! field-ids)))

(mu/defn update-field-values-for-table!
  "Update the FieldValues for all Fields (as needed) for `table`."
  [table :- ::warehouse-schema.schema/table]
  (with-sync-rows
    (sync.field-values/update-field-values-for-table! table)))

(mu/defn refingerprint-field!
  "Refingerprint a field, usually after its type changes, from its table in the warehouse, on its stored row. With
  `copy-field`, the Field of a copy of the table in a workspace that stores the column that `field` shows to this
  thread: sample as this thread reads, which is the copy, and save the fingerprint on that Field. Returns the stats,
  the Exception of a failure, or `:sync/no-connection`."
  ([field :- ::warehouse-schema.schema/field]
   (with-sync-rows
     (sync.sync/refingerprint-field! field nil)))
  ([field      :- ::warehouse-schema.schema/field
    copy-field :- [:map [:id ::lib.schema.id/field] [:remapping_worktree_id pos-int?]]]
   (sync.sync/refingerprint-field! field copy-field)))

(mu/defn start-initial-sync!
  "Start the first sync of `database`, which a user created through the API when `previous-database` is nil, or
  connected when `previous-database` was a stub."
  [database          :- ::warehouses.schema/database
   previous-database :- [:maybe ::warehouses.schema/database]]
  (with-sync-rows
    (sync.sync/start-initial-sync! database previous-database)))

(mu/defn sync-database!
  "Perform all the different sync operations synchronously for the Database with `database-id`, with `options`."
  ([database-id :- ::lib.schema.id/database]
   (with-sync-rows
     (sync.sync/sync-database! database-id)))
  ([database-id :- ::lib.schema.id/database
    options     :- ::sync.schema/sync-database-options]
   (with-sync-rows
     (sync.sync/sync-database! database-id options))))

(mu/defn sync-table!
  "Perform all the different sync operations synchronously for a given `table`."
  [table :- ::warehouse-schema.schema/table]
  (with-sync-rows
    (sync.sync/sync-table! table)))

(mu/defn sync-tables-in-background!
  "Syncs `tables` on a background thread, Database by Database, skipping the Databases it cannot connect to."
  [tables :- [:maybe [:sequential ::warehouse-schema.schema/table]]]
  (with-sync-rows
    (sync.sync/sync-tables-in-background! tables)))

(mu/defn sync-db-metadata!
  "Sync the metadata for the Database with `database-id`."
  [database-id :- ::lib.schema.id/database]
  (with-sync-rows
    (sync-metadata/sync-db-metadata! database-id)))

(mu/defn sync-fields-for-table!
  "Sync the Fields of `table` into the application database."
  [table :- ::warehouse-schema.schema/table]
  (with-sync-rows
    (sync-metadata.fields/sync-fields-for-table! table)))

(mu/defn create-table!
  "Creates a new table in the database, ready to be synced."
  [database :- ::lib.schema.metadata/database
   table    :- ::sync.schema/table-metadata]
  (with-sync-rows
    (sync-metadata.tables/create-table! database table)))

(mu/defn table-fields-metadata :- [:set ::sync.schema/table-metadata-field]
  "The columns of the warehouse table at `place` in `database`, as sync would read those of `table`."
  [database :- ::lib.schema.metadata/database
   table    :- ::warehouse-schema.schema/table
   place    :- [:map [:db [:maybe :string]] [:schema [:maybe :string]] [:name :string]]]
  (fetch-metadata/table-fields-metadata database table (constantly place)))

(mu/defn ensure-table! :- ::warehouse-schema.schema/table
  "The Table row of `target` in `database`, active or not, inserted inactive when there is none, with the
  `:data_authority` and `:data_source` of `target`, if any."
  [database :- ::lib.schema.metadata/database
   target   :- ::sync-metadata.tables/ensured-table]
  (with-sync-rows
    (sync-metadata.tables/ensure-table! database target)))

(mu/defn ensure-fields! :- [:map-of ::sync.schema/table-metadata-field ::warehouse-schema.schema/field]
  "The top-level Field row of `table`, active or not, that each column of `field-metadatas` is, by its metadata,
  inserting the missing ones inactive."
  [table           :- ::warehouse-schema.schema/table
   field-metadatas :- [:sequential ::sync.schema/table-metadata-field]]
  (with-sync-rows
    (sync-metadata.fields.sync-instances/ensure-fields! table field-metadatas)))

(mr/def ::match-column
  [:map {:closed true}
   [:id {:optional true} ::lib.schema.id/field]
   [:name :string]])

(mr/def ::match-field
  [:map {:closed true}
   [:id     ::lib.schema.id/field]
   [:name   :string]
   [:active :boolean]])

(mu/defn match-fields :- [:map-of ::match-column ::match-field]
  "The Field of `fields` that each column of `columns` is, as sync matches a column to a Field by name: by exact name
  first, then by lower-cased name, where of several Fields it is the active one, or else the newest. Each Field is at
  most one column, and the columns choose in their order. A column may carry the `:id` of a Field of its own, which
  keeps two columns of one name apart. A map of column to Field, without the columns with no Field. Reads nothing."
  [columns :- [:sequential ::match-column]
   fields  :- [:sequential ::match-field]]
  (sync-metadata.fields.sync-instances/match-fields columns fields))

(mu/defn sync-worktree-copies-in-background! :- :boolean
  "When this thread works in a remote sync worktree other than the default one that has a workspace for the Database
  with `database-id`, describe the worktree's copies of tables of that Database on a background thread, or with
  `table`, a map with the `:schema` and `:name` of a table, only the copy of that table, and return true: the sync of
  the warehouse is not for such a worktree. Returns false, and starts nothing, otherwise."
  [database-id :- ::lib.schema.id/database
   table       :- [:maybe [:map [:schema {:optional true} [:maybe :string]] [:name :string]]]]
  (if (and (mdb/non-default-worktree?) (workspaces/worktree-workspace? database-id))
    (let [worktree-id (mdb/worktree-id)]
      (quick-task/submit-task! #(mdb/with-worktree-scope worktree-id
                                  (workspaces/sync-worktree-copies! database-id table)))
      true)
    false))

(mu/defn sync-worktree-copies! :- :nil
  "Describe the copies of tables that the worktree of this thread has in its workspace for the Database with
  `database-id`, when it has a workspace for it, as the Database's sync job does: every copy, or with `table`, a map
  with the `:schema` and `:name` of a table, only the copy of that table."
  [database-id :- ::lib.schema.id/database
   table       :- [:maybe [:map [:schema {:optional true} [:maybe :string]] [:name :string]]]]
  (task.sync-database/sync-worktree-copies! database-id table))

(mu/defn schedule-database-sync!
  "Request a sync and analysis of the Database with `database-id`, and then the description of the copies that the
  default worktree has of its tables ([[sync-worktree-copies!]])."
  [database-id :- ::lib.schema.id/database]
  (with-sync-rows
    (task.sync-database/schedule-database-sync! database-id)))

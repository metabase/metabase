(ns metabase.sync.fetch-metadata
  "Fetch metadata functions fetch 'snapshots' of the schema for a data warehouse database, including information about
  tables, schemas, and fields, and their types. For example, with SQL databases, these functions use the JDBC
  DatabaseMetaData to get this information."
  (:require
   [clojure.set :as set]
   [metabase.analytics-interface.core :as analytics]
   [metabase.driver :as driver]
   [metabase.driver.connection :as driver.conn]
   [metabase.driver.sql-jdbc.sync :as sql-jdbc.sync]
   [metabase.driver.util :as driver.u]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.sync.db :as sync.db]
   [metabase.sync.schema :as sync.schema]
   [metabase.sync.util :as sync-util]
   [metabase.tracing.core :as tracing]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.fn :as mu.fn]
   [metabase.warehouse-schema.schema :as warehouse-schema.schema]
   [metabase.workspaces.table-remapping :as ws.table-remapping]))

(defn table-remapper
  "The function of a Table's `{:schema :name}` to its workspace remap on `database`, read once for all its Tables, which
  throws on each call what that read threw."
  [database]
  (try
    (ws.table-remapping/workspace-table-remapper (:id database))
    (catch Throwable e
      (fn [_from-spec]
        (throw e)))))

(defn- effective-table-spec
  "The `{:db :schema :name}` that `remap-table` gives for `schema` and `table-name`, or the canonical coordinates with
  a nil `:db` when there is no remap."
  [remap-table schema table-name]
  (let [from-spec {:schema schema :name table-name}]
    (or (remap-table from-spec)
        {:db nil :schema schema :name table-name})))

(defn- do-with-effective-table
  "Resolve the workspace remap for `table` on `database` with `remap-table`, then call `f` with an
  `{:db :schema :name}` map of effective coordinates.

  When the resolved `:db` differs from the canonical bound DB (true for engines like
  MySQL whose iso namespace is a *different* database, not just a different schema),
  installs a `:db` swap via [[driver.conn/with-swapped-connection-details]] so the
  driver-side `describe-fields`/`describe-table`/`describe-indexes` SQL filters and
  connects to the iso DB. Schema-having drivers (Postgres etc.) keep `:db` at the
  canonical value and skip the swap."
  [database remap-table table f]
  (let [{effective-db :db :as spec} (effective-table-spec remap-table (:schema table) (:name table))
        canonical-db (-> database :details :db)]
    (if (and effective-db (not= effective-db canonical-db))
      (driver.conn/with-swapped-connection-details (:id database) {:db effective-db}
        (f spec))
      (f spec))))

(defmacro log-if-error
  "Logs an error message if an exception is thrown while executing the body. The sync step that catches the exception
  logs it too, so failures that aren't Metabase bugs (an unreachable warehouse, a missing grant) only log at DEBUG
  here."
  {:style/indent 1}
  [function-name & body]
  `(try
     ~@body
     (catch Throwable e#
       (if (or (sync-util/transient-exception? e#) (sync-util/customer-environment-exception? e#))
         (log/debugf "Error while fetching metadata with '%s': %s" ~function-name (ex-message e#))
         (log/errorf "Error while fetching metadata with '%s': %s" ~function-name (ex-message e#)))
       (throw e#))))

(defn- do-catalog-read
  "Call `thunk`, a catalog read named `read-name` on `driver`, in a tracing span `sync.catalog.<read-name>` with
  `span-attrs`, and add it to the Prometheus metrics `metabase-sync/catalog-reads` and
  `metabase-sync/catalog-read-ms`, whether it succeeds or throws."
  [driver read-name span-attrs thunk]
  (let [timer (u/start-timer)]
    (try
      (tracing/with-span :sync (str "sync.catalog." read-name) span-attrs
        (thunk))
      (finally
        (let [labels {:driver (name driver) :read read-name}]
          (analytics/inc! :metabase-sync/catalog-reads labels)
          (analytics/inc! :metabase-sync/catalog-read-ms labels (u/since-ms timer)))))))

(mu/defn db-metadata :- ::sync.schema/database-metadata
  "Get basic Metadata about a `database` and its Tables. Doesn't include information about the Fields.

  Not a [[do-catalog-read]]: `:tables` can be a reducible that the sync-tables step reads while it writes, so the time
  of this call is not the time of the read."
  [database :- ::lib.schema.metadata/database]
  (log-if-error "db-metadata"
    (let [driver (driver.u/database->driver database)]
      (driver/describe-database driver database))))

(defn searches-nested-fields?
  "Whether [[include-nested-fields-for-table]] searches a table of `database` whose columns are `fields` for nested
  field columns. Callers that count the searches use this, so that the count and the searches agree."
  [database fields]
  (and (some sql-jdbc.sync/nested-field-source? fields)
       (driver.u/supports? (driver.u/database->driver database) :nested-field-columns database)))

(defn include-nested-fields-for-table
  "`fields` with the nested field columns of `table`, read from the warehouse location that `remap-table` gives. When
  no field in `fields` has a `:type/JSON` base type, or the driver does not support `:nested-field-columns`, returns
  `fields` without querying the warehouse."
  [fields database table remap-table]
  (let [driver (driver.u/database->driver database)]
    (if-not (searches-nested-fields? database fields)
      fields
      (do-with-effective-table
       database remap-table table
       (fn [{effective-schema :schema effective-name :name}]
         (let [effective-table (assoc table :schema effective-schema :name effective-name)]
           (set/union fields (do-catalog-read driver "nested-field-columns" {:sync/table (:name table)}
                                              #(sql-jdbc.sync/describe-nested-field-columns driver database effective-table)))))))))

(mu/defn table-fields-metadata :- [:set ::sync.schema/table-metadata-field]
  "The Fields of `table`, read from the warehouse with [[driver/describe-fields]] or [[driver/describe-table]] at the
  location that `remap-table`, the [[table-remapper]] of `database`, gives."
  [database    :- ::lib.schema.metadata/database
   table       :- ::warehouse-schema.schema/table
   remap-table :- ifn?]
  (log-if-error "table-fields-metadata"
    (let [driver (driver.u/database->driver database)]
      (do-with-effective-table
       database remap-table table
       (fn [{effective-schema :schema effective-name :name}]
         (let [effective-table (assoc table :schema effective-schema :name effective-name)]
           (do-catalog-read driver "describe-table-fields" {:sync/table effective-name}
                            #(if (driver.u/supports? driver :describe-fields database)
                               (set (driver/describe-fields driver
                                                            database
                                                            :table-names [effective-name]
                                                            :schema-names [effective-schema]))
                               (:fields (driver/describe-table driver database effective-table))))))))))

(def ^:private describe-table-batch-size
  "How many Tables [[describe-fields-using-describe-table]] reads from the app DB at a time."
  1000)

(defn- describe-fields-using-describe-table
  "Replaces [[metabase.driver/describe-fields]] for drivers that haven't implemented it. Uses [[driver/describe-table]]
  instead. Also includes nested field column metadata."
  [_driver database & {:keys [schema-names table-names]}]
  ;; Realize everything in a vector to close the connection. But only keep the ids because the maps can hog memory.
  (let [table-ids   (mapv :id (sync-util/reducible-sync-tables database :schema-names schema-names :table-names table-names))
        remap-table (table-remapper database)]
    (eduction
     (comp
      (partition-all describe-table-batch-size)
      (mapcat #(sync.db/tables-by-schema-and-name (vec %)))
      (mapcat (fn [table]
                (try
                  (let [table-fields (table-fields-metadata database table remap-table)]
                    ;; Realize the fields from this table (from `table-fields-metadata`) immediately to ensure the
                    ;; connection is closed before moving to the next table.
                    (mapv #(assoc % :table-schema (:schema table) :table-name (:name table))
                          table-fields))
                  (catch Throwable e
                    ;; an unreachable warehouse fails every table the same way; abort so sync can retry later
                    (when (sync-util/transient-exception? e)
                      (throw e))
                    (log/warn (str "Could not fetch fields from table " (:id table) ": " (ex-message e)))
                    nil)))))
     table-ids)))

(mu/defn fields-metadata
  "Effectively a wrapper for [[metabase.driver/describe-fields]] that also validates the output against the schema.
  If the driver doesn't support [[metabase.driver/describe-fields]] it uses [[driver/describe-table]] instead.
  This will be deprecated in "
  [database :- ::lib.schema.metadata/database & {:as args} :- [:maybe ::driver/describe-fks.options]]
  (log-if-error "fields-metadata"
    (let [driver             (driver.u/database->driver database)
          describe-fields-fn (if (driver.u/supports? driver :describe-fields database)
                               (do (log/debug "Using `describe-fields` (fast sync) to fetch fields metadata.")
                                   driver/describe-fields)
                               ;; In a future version we may remove [[driver/describe-table]]
                               ;; and we'll just use [[driver/describe-fields]] here
                               (do (log/debug "Using `describe-table` (legacy sync) to fetch fields metadata.")
                                   describe-fields-using-describe-table))]
      (cond->> (describe-fields-fn driver database args)
        ;; This is a workaround for the fact that [[mu/defn]] can't check reducible collections yet
        (mu.fn/instrument-ns? *ns*)
        (eduction (map #(mu.fn/validate-output {} ::sync.schema/field-metadata-entry %)))))))

(defn- workspace-fk-metadata
  "[[driver/describe-fks]] on a database with table remappings. Expands `:schema-names` to include
  workspace-isolation schemas so the driver finds FKs on the physical tables that back canonical Tables, then
  back-translates workspace-side identifiers in the result so the rows match canonical Table rows in app-db."
  [driver database args]
  (let [db-id          (:id database)
        expanded-args  (cond-> args
                         (:schema-names args)
                         (update :schema-names ws.table-remapping/expand-schema-names-with-workspace db-id))
        ;; Workspace cross-DB swaps (today: MySQL whose iso table lives in a
        ;; *different* bound database than the canonical) need describe-fks to
        ;; run with the JDBC connection pointed at the iso DB. Loop per iso-DB
        ;; via the workspace hook and concatenate row results.
        row-batches    (ws.table-remapping/call-with-fk-probe-iso-dbs
                        db-id
                        (fn []
                          (into [] (driver/describe-fks driver
                                                        database
                                                        expanded-args))))
        raw-rows       (vec (mapcat identity row-batches))]
    (ws.table-remapping/rewrite-fk-result-canonical raw-rows db-id)))

(mu/defn fk-metadata
  "Effectively a wrapper for [[metabase.driver/describe-fks]] that also validates the output against the schema.

  On a database with table remappings, see [[workspace-fk-metadata]]. Otherwise the driver's reducible is returned
  as is, so it streams."
  [database     :- ::lib.schema.metadata/database
   & {:as args} :- [:maybe ::driver/describe-fks.options]]
  (log-if-error "fk-metadata"
    (let [driver (driver.u/database->driver database)]
      (when (driver.u/supports? driver :metadata/key-constraints database)
        (cond->> (if (ws.table-remapping/table-remappings-exist? (:id database))
                   (workspace-fk-metadata driver database args)
                   (driver/describe-fks driver database args))
          ;; This is a workaround for the fact that [[mu/defn]] can't check reducible collections yet
          (mu.fn/instrument-ns? *ns*)
          (eduction (map #(mu.fn/validate-output {} ::sync.schema/fk-metadata-entry %))))))))

(mu/defn index-metadata :- [:maybe ::sync.schema/table-index-metadata]
  "The indexes of `table`, read from the warehouse table that `remap-table`, the [[table-remapper]] of
  `database`, gives."
  [database    :- ::lib.schema.metadata/database
   table       :- ::warehouse-schema.schema/table
   remap-table :- ifn?]
  (log-if-error "index-metadata"
    (do-with-effective-table
     database remap-table table
     (fn [{effective-schema :schema effective-name :name}]
       (let [effective-table (assoc table :schema effective-schema :name effective-name)
             driver          (driver.u/database->driver database)]
         (do-catalog-read driver "describe-table-indexes" {:sync/table effective-name}
                          #(driver/describe-table-indexes driver database effective-table)))))))

(mu/defn table-constraints-metadata
  "Wrapper for [[metabase.driver/describe-table-constraints]] returning constraint entries or `nil` when unsupported."
  [database     :- ::lib.schema.metadata/database
   & {:as args} :- [:maybe ::driver/describe-fks.options]]
  (log-if-error "table-constraints-metadata"
    (let [driver (driver.u/database->driver database)]
      (do-catalog-read driver "describe-table-constraints" {}
                       #(when-let [entries (driver/describe-table-constraints driver database args)]
                          (cond->> entries
                            (mu.fn/instrument-ns? *ns*)
                            (eduction (map (fn [entry] (mu.fn/validate-output {} ::sync.schema/table-constraint-entry entry))))))))))

(mu/defn column-stats-metadata :- ::sync.schema/describe-column-stats-result
  "Wrapper for [[metabase.driver/describe-column-stats]] returning Stage 1B precomputed column and table stats, or
  `nil` when unsupported."
  [database     :- ::lib.schema.metadata/database
   & {:as args} :- [:maybe ::driver/describe-fks.options]]
  (let [driver (driver.u/database->driver database)]
    (do-catalog-read driver "describe-column-stats" {}
                     #(driver/describe-column-stats driver database args))))

(mu/defn usage-and-lineage-metadata :- ::sync.schema/describe-usage-and-lineage-result
  "Wrapper for [[metabase.driver/describe-usage-and-lineage]] returning Stage 1B 30-day usage, query digest, and native
  lineage metadata, or `nil` when unsupported."
  [database     :- ::lib.schema.metadata/database
   & {:as args} :- [:maybe ::driver/describe-fks.options]]
  (let [driver (driver.u/database->driver database)]
    (do-catalog-read driver "describe-usage-and-lineage" {}
                     #(driver/describe-usage-and-lineage driver database args))))

(mu/defn governance-metadata :- ::sync.schema/describe-governance-result
  "Wrapper for [[metabase.driver/describe-governance]] returning Stage 1B governance tags, dynamic masking policies,
  and row-level security policies, or `nil` when unsupported."
  [database     :- ::lib.schema.metadata/database
   & {:as args} :- [:maybe ::driver/describe-fks.options]]
  (let [driver (driver.u/database->driver database)]
    (do-catalog-read driver "describe-governance" {}
                     #(driver/describe-governance driver database args))))

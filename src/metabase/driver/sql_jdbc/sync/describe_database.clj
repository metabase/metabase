(ns metabase.driver.sql-jdbc.sync.describe-database
  "SQL JDBC impl for `describe-database`."
  (:refer-clojure :exclude [get-in])
  (:require
   [clojure.string :as str]
   [metabase.driver :as driver]
   [metabase.driver-api.core :as driver-api]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.driver.sql-jdbc.sync.common :as sql-jdbc.sync.common]
   [metabase.driver.sql-jdbc.sync.interface :as sql-jdbc.sync.interface]
   [metabase.driver.sql.query-processor :as sql.qp]
   [metabase.driver.sync :as driver.s]
   [metabase.driver.util :as driver.u]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.util.connection :as u.connection]
   [metabase.util.honey-sql-2 :as h2x]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.performance :refer [get-in]])
  (:import
   (java.sql Connection DatabaseMetaData ResultSet SQLException)))

(set! *warn-on-reflection* true)

(defmethod sql-jdbc.sync.interface/excluded-schemas :sql-jdbc [_] nil)

(defn all-schemas
  "Get a *reducible* sequence of all string schema names for the current database from its JDBC database metadata."
  [^DatabaseMetaData metadata]
  {:added "0.39.0", :pre [(instance? DatabaseMetaData metadata)]}
  (sql-jdbc.sync.common/reducible-results
   #(.getSchemas metadata)
   (fn [^ResultSet rs]
     #(.getString rs "TABLE_SCHEM"))))

(defn include-schema-logging-exclusion
  "Wrapper for [[metabase.driver.sync/include-schema?]] which logs an info message in case of exclusion"
  [schema-inclusion-filters schema-exclusion-filters table-schema]
  (or (driver.s/include-schema? schema-inclusion-filters schema-exclusion-filters table-schema)
      (log/infof "Skipping schema '%s' because it does not match the current schema filtering settings" table-schema)))

(defmethod sql-jdbc.sync.interface/filtered-syncable-schemas :sql-jdbc
  [driver _ metadata schema-inclusion-filters schema-exclusion-filters]
  (eduction (remove (set (sql-jdbc.sync.interface/excluded-schemas driver)))
            ;; remove the persisted_model schemas
            (remove (fn [schema] (re-find #"^metabase_cache.*" schema)))
            (filter #(include-schema-logging-exclusion schema-inclusion-filters schema-exclusion-filters %))
            (all-schemas metadata)))

(mu/defn simple-select-probe-query :- [:cat driver-api/schema.common.non-blank-string [:* :any]]
  "Simple (ie. cheap) SELECT on a given table to test for access and get column metadata. Doesn't return
  anything useful (only used to check whether we can execute a SELECT query)

    (simple-select-probe-query :postgres \"public\" \"my_table\")
    ;; -> [\"SELECT TRUE FROM public.my_table WHERE 1 <> 1 LIMIT 0\"]"
  [driver :- :keyword
   schema :- [:maybe :string]        ; I think technically some DBs like SQL Server support empty schema and table names
   table  :- :string]
  ;; Using our SQL compiler here to get portable LIMIT (e.g. `SELECT TOP n ...` for SQL Server/Oracle)
  (let [tru      (sql.qp/->honeysql driver true)
        table    (sql.qp/->honeysql driver (h2x/identifier :table schema table))
        honeysql {:select [[tru :_]]
                  :from   [[table]]
                  :where  [:inline [:not= 1 1]]}
        honeysql (sql.qp/apply-top-level-clause driver :limit honeysql {:limit 0})]
    (sql.qp/format-honeysql driver honeysql)))

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *select-probe-query-timeout-seconds*
  "time to wait on the select probe query"
  15)

(defn- with-probe-resource
  "Close the resource without losing an exception from the probe body."
  [^java.lang.AutoCloseable resource f]
  (let [result (try
                 (f resource)
                 (catch Throwable e
                   (try
                     (.close resource)
                     (catch Throwable close-error
                       (let [primary (if (::probe-cleanup-failed (ex-data e)) (ex-cause e) e)]
                         (when-not (identical? primary close-error)
                           (.addSuppressed ^Throwable primary close-error)))))
                   (throw e)))]
    (try
      (.close resource)
      (catch SQLException e
        (throw (ex-info (str "Failed to clean up the SELECT probe: " (ex-message e))
                        {::probe-cleanup-failed true}
                        e))))
    result))

(defn- execute-select-probe-query
  "Execute the simple SELECT query defined above. The main goal here is to check whether we're able to execute a SELECT
  query against the Table in question -- we don't care about the results themselves -- so the query and the logic
  around executing it should be as simple as possible. We need to highly optimize this logic because it's executed for
  every Table on every sync."
  [driver ^Connection conn [sql & params]]
  (with-probe-resource
    (sql-jdbc.sync.common/prepare-statement driver conn sql params)
    (fn [^java.sql.PreparedStatement stmt]
      (u.connection/set-query-timeout! stmt *select-probe-query-timeout-seconds*)
      ;; Drain the empty result so closing it does not cancel the query and abort the open Presto transaction.
      (when (.execute stmt)
        (with-probe-resource (.getResultSet stmt) (fn [^ResultSet rs] (.next rs)))))))

(defn- pr-table [table-schema table-name]
  (str (when table-schema
         (str (pr-str table-schema) \.))
       (pr-str table-name)))

(defn- database-reachable?
  "Whether a valid connection to the database opens now that `conn` is closed."
  [driver conn]
  (sql-jdbc.execute/is-conn-open? (sql-jdbc.execute/try-ensure-open-conn! driver conn) :check-valid? true))

(defn- probe-error-or-abort!
  [e probe-abort-error]
  (let [cleanup? (boolean (::probe-cleanup-failed (ex-data e)))]
    (when-let [abort (when probe-abort-error (probe-abort-error e cleanup?))]
      (throw abort))
    (if cleanup? (ex-cause e) e)))

(defn- recovery-probe-allows-table?
  "Whether the probe completes or is canceled on the connection that replaced the closed `conn`."
  [driver conn sql-args probe-abort-error]
  (try
    (execute-select-probe-query driver (sql-jdbc.execute/try-ensure-open-conn! driver conn) sql-args)
    true
    (catch Throwable e
      (driver/query-canceled? driver (probe-error-or-abort! e probe-abort-error)))))

(defmethod sql-jdbc.sync.interface/have-select-privilege? :sql-jdbc
  [driver ^Connection outer-conn table-schema table-name
   & {:keys [retry? reuse-connection? probe-abort-error], :as options}]
  ;; Query completes = we have SELECT privileges
  ;; Query throws some sort of no permissions exception = no SELECT privileges
  (let [sql-args (simple-select-probe-query driver table-schema table-name)
        ;; An open listing result set must survive even if the probe connection closes.
        conn (sql-jdbc.execute/try-ensure-open-conn! driver outer-conn :force-context-local? (not reuse-connection?))]
    (log/debugf "have-select-privilege? sql-jdbc: Checking for SELECT privileges for %s"
                (pr-table table-schema table-name))
    (try
      (log/debug "have-select-privilege? sql-jdbc: Attempt to execute probe query")
      (execute-select-probe-query driver conn sql-args)
      (log/debugf "%s: SELECT privileges confirmed" (pr-table table-schema table-name))
      true
      (catch Throwable e
        (let [;; Let's try to ensure the connection is not just open but also valid.
              ;; Snowflake closes the connection but doesn't set it as  closed in the object,
              ;; so we must explicitly check if it's valid so that subsequent calls to [[sql-jdbc.execute/try-ensure-open-conn!]]
              ;; will obtain a new connection
              is-open (sql-jdbc.execute/is-conn-open? conn :check-valid? true)]
          ;; A failed probe can leave an open transaction in a failed state.
          (try (when-not (.getAutoCommit conn)
                 (.rollback conn))
               (catch Throwable _))
          (let [error  (probe-error-or-abort! e probe-abort-error)
                allow? (driver/query-canceled? driver error)]
            (if allow?
              (log/infof "%s: Assuming SELECT privileges: query was canceled" (pr-table table-schema table-name))
              (log/debugf "%s: Assuming no SELECT privileges: %s"
                          (pr-table table-schema table-name) (ex-message error)))
            (cond
              (or allow? is-open)
              allow?

              (not retry?)
              (sql-jdbc.sync.interface/have-select-privilege? driver conn table-schema table-name
                                                              (assoc options :retry? true))

              (database-reachable? driver conn)
              (recovery-probe-allows-table? driver conn sql-args probe-abort-error)

              :else
              (throw error))))))))

(defn- jdbc-get-tables
  [driver ^DatabaseMetaData metadata catalog schema-pattern tablename-pattern types]
  (sql-jdbc.sync.common/reducible-results
   #(do (log/debugf "jdbc-get-tables: Calling .getTables for catalog `%s`" catalog)
        (.getTables metadata catalog
                    (some->> schema-pattern (driver/escape-entity-name-for-metadata driver))
                    (some->> tablename-pattern (driver/escape-entity-name-for-metadata driver))
                    (when (seq types) (into-array String types))))
   (fn [^ResultSet rset]
     (fn []
       (let [name (.getString rset "TABLE_NAME")
             schema (.getString rset "TABLE_SCHEM")
             ttype (.getString rset "TABLE_TYPE")]
         (log/debugf "jdbc-get-tables: Fetched object: schema `%s` name `%s` type `%s`" schema name ttype)
         {:name        name
          :schema      schema
          :description (when-let [remarks (.getString rset "REMARKS")]
                         (when-not (str/blank? remarks)
                           remarks))
          :type        ttype})))))

(defmethod sql-jdbc.sync.interface/db-tables :sql-jdbc
  [driver ^DatabaseMetaData metadata ^String schema-or-nil ^String db-name-or-nil]
  ;; seems like some JDBC drivers like Snowflake are dumb and still narrow the search results by the current session
  ;; schema if you pass in `nil` for `schema-or-nil`, which means not to narrow results at all... For Snowflake, I fixed
  ;; this by passing in `"%"` instead -- consider making this the default behavior. See this Slack thread
  ;; https://metaboat.slack.com/archives/C04DN5VRQM6/p1706220295862639?thread_ts=1706156558.940489&cid=C04DN5VRQM6 for
  ;; more info.
  (jdbc-get-tables driver metadata db-name-or-nil schema-or-nil "%"
                   ["TABLE" "PARTITIONED TABLE" "VIEW" "FOREIGN TABLE" "MATERIALIZED VIEW"
                    "EXTERNAL TABLE" "DYNAMIC_TABLE"]))

(defn db-tables
  "Compatibility wrapper for drivers calling `sql-jdbc.describe-database/db-tables` directly."
  [driver ^DatabaseMetaData metadata ^String schema-or-nil ^String db-name-or-nil]
  (sql-jdbc.sync.interface/db-tables driver metadata schema-or-nil db-name-or-nil))

(defn- build-privilege-map
  "Build a nested map of schema -> table -> set of permissions from current user table privileges.
  There are 2 permissions:
  - :select - self-explained
  - :write - must have insert, update, and delete permissions. used for table data editing"
  [driver conn]
  (->> (sql-jdbc.sync.interface/current-user-table-privileges driver {:connection conn})
       (reduce (fn [acc {:keys [schema table select insert update delete]}]
                 (assoc-in acc [schema table]
                           (cond-> #{}
                             select (conj :select)
                             (and insert update delete) (conj :write))))
               {})))

(defn- privilege-fn-from-map
  "Given a privilege map (schema -> table -> #{:select :write}), return a privilege-checking function.
   Falls back to N+1 probe for Postgres FOREIGN TABLEs which aren't covered by current-user-table-privileges."
  [driver conn privilege-map]
  (fn [{schema :schema table :name ttype :type} privilege]
    (assert (#{:select :write} privilege))
    ;; driver/current-user-table-privileges does not return privileges for foreign
    ;; table on postgres, so we need to use the select method on them
    ;;
    ;; TODO FIXME What the hecc!!! We should NOT be hardcoding driver-specific hacks in functions like this!!!!
    ;; (^ original author: Cam)
    (if (#{[:postgres "FOREIGN TABLE"]}
         [driver ttype])
      (case privilege
        :select (sql-jdbc.sync.interface/have-select-privilege? driver conn schema table)
        :write  nil) ; Foreign tables typically don't support write operations
      (contains? (get-in privilege-map [schema table] #{}) privilege))))

(defn- probe-privilege-fn
  "Fallback privilege-checking function that probes each table individually (N+1)."
  [driver conn]
  (fn [{schema :schema table :name} privilege]
    (assert (#{:select :write} privilege))
    (case privilege
      :select (sql-jdbc.sync.interface/have-select-privilege? driver conn schema table)
      :write  nil)))

(defn have-privilege-fn
  "Returns a function that takes a map with 3 keys [:schema, :name, :type] and a privilege type,
   returns true if the table has the specified privilege.

   Privilege types:
   - :select - Can read from the table
   - :write - if table has insert, update, delete permissions

  This function shouldn't be called with `map` or anything alike, instead use it as a cache function like so:

    (let [privilege-fn (have-privilege-fn driver conn)
          tables       ...]
      (filter #(privilege-fn % :select) tables))"
  [driver conn]
  ;; `sql-jdbc.sync.interface/have-select-privilege?` is slow because we're doing a SELECT query on each table
  ;; It's basically a N+1 operation where N is the number of tables in the database
  (let [supports-table-privs? (driver/database-supports? driver :table-privileges nil)
        privilege-map          (when supports-table-privs?
                                 (build-privilege-map driver conn))]
    (cond
      ;; Default fast, bulk query that returns all privs in one query
      (seq privilege-map)
      (privilege-fn-from-map driver conn privilege-map)

      supports-table-privs?
      ;; Safety net: if current-user-table-privileges returned nothing, fall back to the N+1 probe approach
      ;; rather than filtering out all tables (which would retire every table on next sync).
      (do (log/warn "current-user-table-privileges returned empty results for driver" driver
                    "- falling back to per-table privilege checks")
          (probe-privilege-fn driver conn))

      :else
      (let [can-check-writable?          (driver/database-supports? driver :metadata/table-writable-check {:connection conn})
            check-writable-privilege-map (when can-check-writable?
                                           (try
                                             (build-privilege-map driver conn)
                                             (catch Exception e
                                               (log/warnf "Could not read table privileges for %s, leaving table writability unknown: %s"
                                                          driver (ex-message e))
                                               nil)))]
        (fn [{schema :schema table :name} privilege]
          (assert (#{:select :write} privilege))
          (case privilege
            :select (sql-jdbc.sync.interface/have-select-privilege? driver conn schema table)
            :write  (when check-writable-privilege-map
                      (contains? (get-in check-writable-privilege-map [schema table] #{}) privilege))))))))

(defn fast-active-tables
  "Default, fast implementation of `active-tables` best suited for DBs with lots of system tables (like Oracle). Fetch
  list of schemas, then for each one not in `excluded-schemas`, fetch its Tables, and combine the results.

  This is as much as 15x faster for Databases with lots of system tables than `post-filtered-active-tables` (4 seconds
  vs 60)."
  [driver ^Connection conn & [db-name-or-nil schema-inclusion-filters schema-exclusion-filters]]
  {:pre [(instance? Connection conn)]}
  (let [metadata         (.getMetaData conn)
        syncable-schemas (sql-jdbc.sync.interface/filtered-syncable-schemas driver conn metadata
                                                                            schema-inclusion-filters schema-exclusion-filters)
        privilege-fn     (have-privilege-fn driver conn)]
    (eduction (mapcat (fn [schema]
                        (eduction
                         (comp (filter #(privilege-fn % :select))
                               (map (fn [table]
                                      (-> table
                                          (dissoc :type)
                                          (assoc :is_writable (privilege-fn table :write))))))
                         (sql-jdbc.sync.interface/db-tables driver metadata schema db-name-or-nil))))
              syncable-schemas)))

(defmethod sql-jdbc.sync.interface/active-tables :sql-jdbc
  [driver connection schema-inclusion-filters schema-exclusion-filters]
  (fast-active-tables driver connection nil schema-inclusion-filters schema-exclusion-filters))

(defn post-filtered-active-tables
  "Alternative implementation of `active-tables` best suited for DBs with little or no support for schemas. Fetch *all*
  Tables, then filter out ones whose schema is in `excluded-schemas` Clojure-side."
  [driver ^Connection conn & [db-name-or-nil schema-inclusion-filters schema-exclusion-filters]]
  {:pre [(instance? Connection conn)]}
  (let [privilege-fn (have-privilege-fn driver conn)]
    (eduction
     (comp
      (filter (let [excluded (sql-jdbc.sync.interface/excluded-schemas driver)]
                (fn [{table-schema :schema :as table}]
                  (and (not (contains? excluded table-schema))
                       (include-schema-logging-exclusion schema-inclusion-filters schema-exclusion-filters table-schema)
                       (privilege-fn table :select)))))
      (map (fn [table]
             (-> table
                 (dissoc :type)
                 (assoc :is_writable (privilege-fn table :write))))))
     (sql-jdbc.sync.interface/db-tables driver (.getMetaData conn) nil db-name-or-nil))))

(mu/defn describe-database
  "Default implementation of [[metabase.driver/describe-database]] for SQL JDBC drivers. Uses JDBC DatabaseMetaData.

  `:tables` is a reducible that opens its own connection when reduced (the same pattern used by
  [[metabase.driver.sql-jdbc.sync.describe-table]]'s `describe-fields`/`describe-fks`), so a large table
  list streams a batch at a time instead of being realized into a set up front. Building the reducible is
  eager -- satisfying [[metabase.driver/do-with-resilient-connection]], which requires an eager `f` -- while
  the connection is opened lazily at reduction time, inside a resilient scope of its own."
  [driver   :- :keyword
   database :- ::lib.schema.metadata/database]
  {:tables
   (reify clojure.lang.IReduceInit
     (reduce [_this rf init]
       (driver/do-with-resilient-connection
        driver
        database
        (fn [driver database]
          (sql-jdbc.execute/do-with-connection-with-options
           driver
           database
           nil
           (fn [^Connection conn]
             (let [schema-filter-prop   (driver.u/find-schema-filters-prop driver)
                   [inclusion-patterns
                    exclusion-patterns] (when (some? schema-filter-prop)
                                          (driver.s/db-details->schema-filter-patterns (:name schema-filter-prop) database))]
               (reduce rf init (sql-jdbc.sync.interface/active-tables driver conn inclusion-patterns exclusion-patterns)))))))))})

(def row-count-estimates-timeout-seconds
  "The time limit, in seconds, of a driver's row count estimate query."
  15)

(mu/defn row-count-estimates :- [:map-of [:or :string [:sequential [:maybe :string]]] pos-int?]
  "A map of `(row-key row)` to the count `(row-count row)` of each of `rows`, without the rows whose count is nil or 0.
  An estimate of 0 counts as none, as on Postgres."
  [row-key   :- ifn?
   row-count :- ifn?
   rows      :- [:sequential :map]]
  (into {}
        (keep (fn [row]
                (let [n (row-count row)]
                  (when (some-> n pos?)
                    [(row-key row) (long n)]))))
        rows))

(mu/defn with-row-count-estimates
  "`tables` with the `:estimated_row_count` of each table: its value under `(table-key table)` in the map that
  `(read-estimates)` returns, or nil. When `driver` does not support `:metadata/table-row-count-estimates`, returns
  `tables` unchanged without calling `read-estimates`. When the read fails, logs the failure with `where`, which names
  the owner of the tables, such as `database sales`, and returns `tables` without the key, so that sync keeps the
  stored estimates."
  [driver         :- :keyword
   where          :- [:maybe :string]
   read-estimates :- ifn?
   table-key      :- ifn?
   tables         :- [:fn {:error/message "a collection or reducible of table maps"}
                      #(or (coll? %) (instance? clojure.lang.IReduceInit %))]]
  (if-let [estimates (when (driver/database-supports? driver :metadata/table-row-count-estimates nil)
                       (try
                         (read-estimates)
                         (catch Exception e
                           (log/warnf e "Could not read the row count estimates of the tables of %s" where)
                           nil)))]
    (eduction (map #(assoc % :estimated_row_count (get estimates (table-key %)))) tables)
    tables))

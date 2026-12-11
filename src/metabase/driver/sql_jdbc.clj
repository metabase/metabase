(ns metabase.driver.sql-jdbc
  "Shared code for drivers for SQL databases using their respective JDBC drivers under the hood."
  (:refer-clojure :exclude [mapv not-empty select-keys])
  (:require
   [clojure.core.memoize :as memoize]
   [clojure.java.jdbc :as jdbc]
   [honey.sql :as sql]
   [medley.core :as m]
   [metabase.driver :as driver]
   [metabase.driver-api.core :as driver-api]
   [metabase.driver.sql :as driver.sql]
   [metabase.driver.sql-jdbc.actions :as sql-jdbc.actions]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.driver.sql-jdbc.metadata :as sql-jdbc.metadata]
   [metabase.driver.sql-jdbc.quoting :refer [dot-qualified quote-columns quote-identifier
                                             quote-table with-quoting]]
   [metabase.driver.sql-jdbc.sync :as sql-jdbc.sync]
   [metabase.driver.sql-jdbc.sync.describe-database :as sql-jdbc.describe-database]
   [metabase.driver.sql.query-processor :as sql.qp]
   [metabase.driver.sync :as driver.s]
   [metabase.driver.util :as driver.u]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.util :as u]
   [metabase.util.honey-sql-2 :as h2x]
   [metabase.util.malli :as mu]
   [metabase.util.performance :refer [mapv not-empty select-keys]]
   [next.jdbc])
  (:import
   (java.sql Connection SQLException SQLTimeoutException)))

(set! *warn-on-reflection* true)

(comment sql-jdbc.actions/keep-me)

(driver/register! :sql-jdbc, :parent :sql, :abstract? true)

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                  Run a Query                                                   |
;;; +----------------------------------------------------------------------------------------------------------------+

;; TODO - Seems like this is only used in a handful of places, consider moving to util namespace
(defn query
  "Execute a `honeysql-form` query against `database`, `driver`, and optionally `table`."
  ([driver database honeysql-form]
   (jdbc/query (sql-jdbc.conn/db->pooled-connection-spec database)
               (sql.qp/format-honeysql driver honeysql-form)))

  ([driver database table honeysql-form]
   (let [table-identifier (sql.qp/->honeysql driver (h2x/identifier :table (:schema table) (:name table)))]
     (query driver database (merge {:from [[table-identifier]]}
                                   honeysql-form)))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                     Default SQL JDBC metabase.driver impls                                     |
;;; +----------------------------------------------------------------------------------------------------------------+

;; JDBC connection properties that are not needed to connect to a warehouse and are rejected for every SQL-JDBC driver.
;; Matched as substrings, so a token here also catches its longer spellings (`socketFactory` covers
;; `socketFactoryClass`, `socketfactoryname`, `sslsocketfactoryname`; `hostnameverifier` covers `sslhostnameverifier`).
(defmethod driver/disallowed-connection-parameters :sql-jdbc
  [_driver]
  [;; Instantiates an arbitrary class
   "socketFactory"
   ;; Instantiates an arbitrary class
   "sslfactory"
   ;; Instantiates an arbitrary class
   "hostnameverifier"
   ;; Instantiates an arbitrary class
   "sslpasswordcallback"
   ;; Instantiates an arbitrary class
   "xmlFactoryFactory"
   ;; Writes the driver log to a chosen local file (older pgjdbc; current versions ignore it)
   "loggerFile"
   ;; Instantiates an arbitrary class
   "queryInterceptors"
   ;; Instantiates an arbitrary class
   "dnsResolver"])

(defmethod driver/validate-db-details! :sql-jdbc
  [driver details]
  (driver.u/validate-connection-parameters! driver details))

(defmethod driver/can-connect? :sql-jdbc
  [driver details]
  (driver/validate-db-details! driver details)
  (sql-jdbc.conn/can-connect? driver details))

(defmethod driver/table-rows-seq :sql-jdbc
  [driver database table]
  (query driver database table {:select [:*]}))

(defn- has-method? [driver multifn]
  {:pre [(keyword? driver)]}
  (when-let [driver-method (get-method multifn driver)]
    (and driver-method
         (not (identical? driver-method (get-method multifn :sql-jdbc)))
         (not (identical? driver-method (get-method multifn :default))))))

;; TODO - this implementation should itself be deprecated! And have drivers implement it directly instead.
(defmethod driver/database-supports? [:sql-jdbc :set-timezone]
  [driver _feature _db]
  (boolean (seq (sql-jdbc.execute/set-timezone-sql driver))))

(doseq [feature [:jdbc/statements
                 :jdbc/set-query-timeout
                 :jdbc/set-max-rows
                 :mbql-5-native-query-execution]]
  (defmethod driver/database-supports? [:sql-jdbc feature]
    [_driver _feature _db]
    true))

(defmethod driver/db-default-timezone :sql-jdbc
  [driver database]
  ;; if the driver has a non-default implementation of [[sql-jdbc.sync/db-default-timezone]], use that.
  #_{:clj-kondo/ignore [:deprecated-var]}
  (if (has-method? driver sql-jdbc.sync/db-default-timezone)
    (sql-jdbc.sync/db-default-timezone driver (sql-jdbc.conn/db->pooled-connection-spec database))
    ;; otherwise fall back to the default implementation.
    ((get-method driver/db-default-timezone :metabase.driver/driver) driver database)))

(defmethod driver/execute-reducible-query :sql-jdbc
  [driver query context respond]
  (sql-jdbc.execute/execute-reducible-query driver query context respond))

(defmethod driver/notify-database-updated :sql-jdbc
  [_ database]
  (sql-jdbc.conn/invalidate-pool-for-db! (u/the-id database))
  (memoize/memo-clear! driver-api/secret-value-as-file!))

(defmethod driver/dbms-version :sql-jdbc
  [driver database]
  (sql-jdbc.sync/dbms-version driver (sql-jdbc.conn/db->pooled-connection-spec database)))

(defmethod driver.sql/default-schema :sql-jdbc
  [driver database]
  (sql-jdbc.execute/do-with-connection-with-options
   driver database nil
   (fn [^Connection conn]
     (not-empty (.getSchema conn)))))

(defmethod driver/describe-database* :sql-jdbc
  [driver database]
  (sql-jdbc.sync/describe-database driver database))

(defmethod driver/describe-table :sql-jdbc
  [driver database table]
  (sql-jdbc.sync/describe-table driver database table))

(defmethod driver/describe-fields :sql-jdbc
  [driver database & {:as args}]
  (sql-jdbc.sync/describe-fields driver database args))

(defmethod driver/describe-indexes :sql-jdbc
  [driver database & {:as args}]
  (sql-jdbc.sync/describe-indexes driver database args))

(mu/defmethod driver/describe-fks :sql-jdbc :- ::driver/describe-fks.result
  [driver          :- :keyword
   database        :- ::lib.schema.metadata/database
   & {:as options} :- ::driver/describe-fks.options]
  (sql-jdbc.sync/describe-fks driver database options))

(defmethod driver/describe-table-indexes :sql-jdbc
  [driver database table]
  (sql-jdbc.sync/describe-table-indexes driver database table))

(defmethod driver/describe-table-constraints :sql-jdbc
  [driver database & {:as options}]
  (sql-jdbc.sync/describe-table-constraints driver database options))

(defmethod sql.qp/cast-temporal-string [:sql-jdbc :Coercion/ISO8601->DateTime]
  [_driver _semantic_type expr]
  (h2x/->timestamp expr))

(defmethod sql.qp/cast-temporal-string [:sql-jdbc :Coercion/ISO8601->Date]
  [_driver _semantic_type expr]
  (h2x/->date expr))

(defmethod sql.qp/cast-temporal-string [:sql-jdbc :Coercion/ISO8601->Time]
  [_driver _semantic_type expr]
  (h2x/->time expr))

(defmethod sql.qp/cast-temporal-string [:sql-jdbc :Coercion/YYYYMMDDHHMMSSString->Temporal]
  [_driver _semantic_type expr]
  (h2x/->timestamp expr))

(defn- create-table!-sql
  [driver table-name column-definitions & {:keys [primary-key]}]
  (with-quoting driver
    (first (sql/format {:create-table (quote-table table-name)
                        :with-columns (cond-> (mapv (fn [[col-name type-spec]]
                                                      (vec (cons (quote-identifier col-name)
                                                                 (if (string? type-spec)
                                                                   [[:raw type-spec]]
                                                                   type-spec))))
                                                    column-definitions)
                                        primary-key (conj [(into [:primary-key] primary-key)]))}
                       :quoted true
                       :dialect (sql.qp/quote-style driver)))))

(defmethod driver/create-table! :sql-jdbc
  [driver database-id table-name column-definitions & {:keys [primary-key]}]
  (let [sql (create-table!-sql driver table-name column-definitions :primary-key primary-key)]
    (jdbc/with-db-transaction [conn (sql-jdbc.conn/db->pooled-connection-spec (driver.u/lib-database database-id))]
      (jdbc/execute! conn sql))))

(defn- drop-table-sql [driver table-name]
  (first (sql/format {:drop-table [:if-exists (dot-qualified table-name)]}
                     :quoted true
                     :dialect (sql.qp/quote-style driver))))

(defmethod driver/drop-table! :sql-jdbc
  [driver db-id table-name]
  (let [sql (drop-table-sql driver table-name)]
    (jdbc/with-db-transaction [conn (sql-jdbc.conn/db->pooled-connection-spec (driver.u/lib-database db-id))]
      (jdbc/execute! conn sql))))

(defmulti create-index-sql
  "Implementing method to produce the SQL (string) that will create the secondary index."
  {:added "0.58.0", :arglists '([driver schema table-name index-name column-names & opts])}
  driver/dispatch-on-initialized-driver
  :hierarchy #'driver/hierarchy)

(defmethod create-index-sql :default
  [driver schema table-name index-name column-names & {:keys [unique if-not-exists]}]
  (let [index-spec (into [(keyword (if schema (str (name schema) "." (name table-name)) table-name))]
                         (map keyword)
                         column-names)
        index-ref  (cond-> (if unique
                             [:unique (keyword index-name)]
                             [(keyword index-name)])
                     if-not-exists (conj :if-not-exists))]
    (first (sql.qp/format-honeysql driver {:create-index [index-ref index-spec]}))))

(defmethod driver/compile-create-index :sql-jdbc
  [driver schema table {index-name :name, :keys [columns] :as structured}]
  [[(create-index-sql driver schema table index-name (map :name columns)
                      (select-keys structured [:kind :unique :if-not-exists]))]])

(defmethod driver/create-index! :sql-jdbc
  [driver database-id schema table-name index-name column-names & {:as opts}]
  (let [sql (create-index-sql driver schema table-name index-name column-names opts)]
    (jdbc/with-db-transaction [conn (sql-jdbc.conn/db->pooled-connection-spec (driver.u/lib-database database-id))]
      (jdbc/execute! conn sql))
    nil))

(defmulti drop-index-sql
  "Implementing method to produce the SQL (string) that will drop the index."
  {:added "0.58.0" :arglists '([driver schema table-name index-name])}
  driver/dispatch-on-initialized-driver
  :hierarchy #'driver/hierarchy)

(defmethod drop-index-sql :default
  [driver schema _table-name index-name]
  (first (sql.qp/format-honeysql driver {:drop-index [(keyword (if schema
                                                                 (str (name schema) "." (name index-name))
                                                                 (name index-name)))]})))

(defmethod driver/drop-index! :sql-jdbc
  [driver database-id schema table-name index-name & _]
  (let [sql (drop-index-sql driver schema table-name index-name)]
    (jdbc/with-db-transaction [conn (sql-jdbc.conn/db->pooled-connection-spec (driver.u/lib-database database-id))]
      (jdbc/execute! conn sql))
    nil))

(defmethod driver/truncate! :sql-jdbc
  [driver db-id table-name]
  (let [table-name (keyword table-name)
        sql        (sql/format {:truncate table-name}
                               :quoted true
                               :dialect (sql.qp/quote-style driver))]
    (jdbc/with-db-transaction [conn (sql-jdbc.conn/db->pooled-connection-spec (driver.u/lib-database db-id))]
      (jdbc/execute! conn sql))))

(defn- lift-boolean [v] (if (boolean? v) [:lift v] v))
(defn- lift-booleans
  "Wraps all boolean in `[:lift v]` for HoneySQL to bind it as a parameter."
  [row]
  (mapv lift-boolean row))

(defn- insert-into!-sqls [driver table-name column-names values inline?]
  ;; We need to partition the insert into multiple statements for both performance and correctness.
  ;;
  ;; Tim Macdonald (April 2023) -- On Postgres with a large file:
  ;; tested 1000 (3.63m), 100 (3.76m), 50 (4.03m), and 25 (4.27m).
  ;; 10,000 threw an error: `PreparedStatement can have at most 65,535 parameters`
  ;; `(long (/ 65535 (count columns)))` might be best, but the 65K limit may not apply on all drivers.
  ;; There's nothing magic about 100, but it felt good in testing. There could well be a better number.
  (let [dialect        (sql.qp/quote-style driver)
        columns-quoted (quote-columns driver column-names)
        table-name-k   (keyword table-name)
        chunk-size     (or driver/*insert-chunk-rows* 100)]
    (->> values
         (sequence (comp
                    (partition-all chunk-size)
                    (map (fn chunk-sql [row-chunk]
                           (sql/format {:insert-into table-name-k
                                        :columns     columns-quoted
                                        ;; HoneySQL inlines true/false unless we do this, even when
                                        ;; the rest of the query is parameterized.
                                        :values      (mapv lift-booleans row-chunk)}
                                       :inline inline?
                                       :quoted true
                                       :dialect dialect))))))))

(defmethod driver/insert-into! :sql-jdbc
  [driver db-id table-name column-names values]
  (jdbc/with-db-transaction [conn (sql-jdbc.conn/db->pooled-connection-spec (driver.u/lib-database db-id))]
    (doseq [sql (insert-into!-sqls driver table-name column-names values false)]
      (jdbc/execute! conn sql))))

(defmethod driver/insert-from-source! [:sql-jdbc :rows]
  [driver db-id {table-name :name :keys [columns]} {:keys [data]}]
  (driver/insert-into! driver db-id table-name (mapv :name columns) data))

(defmethod driver/add-columns! :sql-jdbc
  [driver db-id table-name column-definitions & {:keys [primary-key]}]
  (mu/validate-throw [:maybe [:cat :keyword]] primary-key) ; we only support adding a single primary key column for now
  (with-quoting driver
    (let [primary-key-column (first primary-key)
          sql                (first (sql/format {:alter-table (keyword table-name)
                                                 :add-column  (map (fn [[column-name type-and-constraints]]
                                                                     (cond-> (vec (cons (quote-identifier column-name)
                                                                                        (if (string? type-and-constraints)
                                                                                          [[:raw type-and-constraints]]
                                                                                          type-and-constraints)))
                                                                       (= primary-key-column column-name)
                                                                       (conj :primary-key)))
                                                                   column-definitions)}
                                                :quoted true
                                                :dialect (sql.qp/quote-style driver)))]
      (jdbc/with-db-transaction [conn (sql-jdbc.conn/db->pooled-connection-spec (driver.u/lib-database db-id))]
        (jdbc/execute! conn sql)))))

;; kept for get-method driver compatibility
#_{:clj-kondo/ignore [:deprecated-var]}
(defmethod driver/alter-columns! :sql-jdbc
  [driver db-id table-name column-definitions]
  (driver-api/execute-write-sql! db-id (sql-jdbc.sync/alter-columns-sql driver table-name column-definitions)))

;; back-compat: honors driver overrides of the old alter-columns! method until drivers migrate
#_{:clj-kondo/ignore [:deprecated-var]}
(defmethod driver/alter-table-columns! :sql-jdbc
  [driver db-id table-name column-definitions & opts]
  (let [deprecated-default-method      (get-method driver/alter-columns! :sql-jdbc)
        deprecated-driver-method       (get-method driver/alter-columns! driver)
        deprecated-method-specialised? (not (identical? deprecated-default-method deprecated-driver-method))]
    ;; compatibility: continue to use the old method if it has been overridden
    (if deprecated-method-specialised?
      (deprecated-driver-method driver db-id table-name column-definitions)
      (->> (apply sql-jdbc.sync/alter-table-columns-sql driver table-name column-definitions opts)
           (driver-api/execute-write-sql! db-id)))))

(defmethod driver/syncable-schemas :sql-jdbc
  [driver database]
  (sql-jdbc.execute/do-with-connection-with-options
   driver
   database
   nil
   (fn [^java.sql.Connection conn]
     (let [[inclusion-patterns
            exclusion-patterns] (driver.s/db-details->schema-filter-patterns database)]
       (into #{} (sql-jdbc.sync/filtered-syncable-schemas driver conn (.getMetaData conn) inclusion-patterns exclusion-patterns))))))

(defmulti set-role-statement
  "SQL for setting the active role for a Connection, such as USE ROLE or equivalent, for the given driver.

  The currently open `java.sql.Connection` is provided so we can use things like

  ```sql
  SELECT quote_ident(?)
  ```

  to quote identifiers as needed.

  This may either return a raw SQL string, or `[sql & args]` to be passed in to a parameterized statement. It is
  preferable to pass the role separately whenever possible to prevent possible SQL injection issues."
  {:added "0.61.0" :arglists '([driver ^java.sql.Connection connection ^String role])}
  driver/dispatch-on-initialized-driver
  :hierarchy #'driver/hierarchy)

(defmethod set-role-statement :default
  [driver _connection role]
  ;; fall back to implementations of the deprecated `:sql` driver method
  #_{:clj-kondo/ignore [:deprecated-var]}
  (driver.sql/set-role-statement driver role))

(defmethod driver/set-role! :sql-jdbc
  [driver ^Connection conn role]
  (let [sql-args (set-role-statement driver conn role)
        sql-args (if (string? sql-args)
                   [sql-args]
                   sql-args)]
    (next.jdbc/execute! conn sql-args)))

(defmethod driver/current-user-table-privileges :sql-jdbc
  [driver database & {:as args}]
  (sql-jdbc.sync/current-user-table-privileges
   driver
   (sql-jdbc.conn/db->pooled-connection-spec database)
   args))

(defn do-with-unpooled-default-connection
  "Calls `f` with a new `java.sql.Connection` opened from the primary `:details` of `database`, outside the connection
  pools, and returns what `f` returns. `database` needs `:engine` and `:details`. Ignores the connection type and
  workspace swaps, and skips routing: a router connects to itself, and a destination passes with no
  [[driver-api/check-allowed-access!]]. Throws before it connects when the network policy does not allow a host of the
  details. `f` must realize its result: the connection closes when `f` returns."
  [{driver :engine, :keys [details], :as database} f]
  ;; a pooled connection gets this check when its pool is created, and a connection test before it connects; the
  ;; details of a stored database can come from an import, or be older than the policy
  (driver.u/with-database-network-policy database
    (driver.u/validate-connection-hosts! driver details))
  (sql-jdbc.conn/do-with-unpooled-connection-spec
   driver details
   (fn [spec]
     (sql-jdbc.execute/do-with-connection-with-options driver spec nil f))))

(defmethod driver/query-result-metadata :sql-jdbc
  [driver query]
  (sql-jdbc.metadata/query-result-metadata driver query))

(defn get-sql-state
  "Extract the first non-nil SQLState from a chain of sql exceptions. Return nil if SQLState is not set."
  [^SQLException e]
  (loop [exception e]
    (if-let [sql-state (.getSQLState exception)]
      sql-state
      (when-let [next-ex (.getNextException exception)]
        (recur next-ex)))))

(defn- extract-sql-exception
  "Examines the chain of exceptions to find the first SQLException error. Returns nil if no SQLException is found"
  ^SQLException [e]
  (loop [exception e]
    (if (instance? SQLException exception)
      exception
      (when-let [cause (ex-cause exception)]
        (recur cause)))))

(defmulti impl-query-canceled?
  "Implementing multimethod for is query canceled. Notes when a query is canceled due to user action,
  which can include using the `.setQueryTimeout` on a `PreparedStatement.` Use this instead of implementing
  driver/query-canceled so extracting the SQLException from an exception chain can happen once for jdbc-
  based drivers."
  {:added "0.53.12" :arglists '([driver ^SQLException e])}
  driver/dispatch-on-initialized-driver
  :hierarchy #'driver/hierarchy)

;; For Dialects that do return a SQLTimeoutException
(defmethod impl-query-canceled? :sql-jdbc [_ e]
  (instance? SQLTimeoutException e))

(defmethod driver/query-canceled? :sql-jdbc [driver e]
  (if-let [sql-exception (extract-sql-exception e)]
    (impl-query-canceled? driver sql-exception)
    false))

(defmulti impl-table-known-to-not-exist?
  "Implementing multimethod for is table known to not exist. Use this instead of implementing
  driver/query-canceled so extracting the SQLException from an exception chain can happen once for jdbc-
  based drivers."
  {:added "0.54.10" :arglists '([driver ^SQLException e])}
  driver/dispatch-on-initialized-driver
  :hierarchy #'driver/hierarchy)

(defmethod impl-table-known-to-not-exist? ::driver/driver [_ _] false)

(defmethod driver/table-known-to-not-exist? :sql-jdbc [driver e]
  (if-let [sql-exception (extract-sql-exception e)]
    (impl-table-known-to-not-exist? driver sql-exception)
    false))

(defmethod driver/schema-exists? :sql-jdbc
  [driver db-id schema]
  (sql-jdbc.execute/do-with-connection-with-options
   driver db-id {}
   (fn [^Connection conn]
     (->> (.getMetaData conn)
          sql-jdbc.describe-database/all-schemas
          (m/find-first #(= % schema))))))

(defmethod driver/workspace-isolation-details :sql-jdbc
  [_driver _database workspace]
  {:schema           (driver.u/workspace-isolation-namespace-name workspace)
   :database_details {:user     (driver.u/workspace-isolation-user-name workspace)
                      :password (driver.u/random-workspace-password)}})

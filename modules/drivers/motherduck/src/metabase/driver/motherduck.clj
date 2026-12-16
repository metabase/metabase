(ns metabase.driver.motherduck
  "MotherDuck driver that connects to the MotherDuck Postgres endpoint to run DuckDB SQL.

  Inherit the Postgres JDBC connection, query execution, and compatible SQL generation. Override the methods where
  DuckDB SQL or the MotherDuck Postgres endpoint differs from Postgres.

  Prefer DuckDB's `duckdb_*()` metadata functions for table discovery and primary keys. DuckDB's Postgres catalogs are
  compatibility views over these functions. Querying the functions directly avoids catalog joins and dependence on the
  structure of those views. Scope each query to `current_database()` because a connection can access multiple
  databases."
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.string :as str]
   [honey.sql :as sql]
   [metabase.driver :as driver]
   ;; Register the parent before registering :motherduck.
   [metabase.driver.postgres]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.driver.sql-jdbc.quoting :as sql-jdbc.quoting]
   [metabase.driver.sql-jdbc.sync :as sql-jdbc.sync]
   [metabase.driver.sql-jdbc.sync.common :as sql-jdbc.sync.common]
   [metabase.driver.sql-jdbc.sync.describe-database :as sql-jdbc.describe-database]
   [metabase.driver.sql-jdbc.sync.describe-table :as sql-jdbc.describe-table]
   [metabase.driver.sql.query-processor :as sql.qp]
   [metabase.driver.sql.query-processor.util :as sql.qp.u]
   [metabase.driver.sql.util :as sql.u]
   [metabase.driver.sync :as driver.s]
   [metabase.driver.util :as driver.u]
   [metabase.util.connection :as u.connection]
   [metabase.util.date-2 :as u.date]
   [metabase.util.honey-sql-2 :as h2x]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.util.performance :as perf])
  (:import
   (com.mchange.v2.c3p0 ConnectionTester UnifiedConnectionTester)
   (com.mchange.v2.c3p0.impl DefaultConnectionTester)
   (java.sql Connection ResultSet ResultSetMetaData SQLException Statement Types)
   (java.time LocalDateTime LocalTime OffsetDateTime OffsetTime ZoneOffset)
   (org.postgresql.core BaseConnection TypeInfo)))

(set! *warn-on-reflection* true)

(driver/register! :motherduck, :parent :postgres)

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                  Connection                                                    |
;;; +----------------------------------------------------------------------------------------------------------------+

(defmethod sql-jdbc.conn/connection-details->spec :motherduck
  [_driver {:keys [tunnel-enabled] :as details}]
  ;; The MotherDuck Postgres endpoint requires TLS, and the password is a MotherDuck token, so verify the server.
  ;; `DefaultJavaSSLFactory` checks the certificate chain against the JVM's trust store; pgjdbc's default factory
  ;; expects a root certificate file in ~/.postgresql instead. `verify-full` also checks the hostname. Through an SSH
  ;; tunnel, pgjdbc would check it against localhost, so check only the chain there.
  ;; The startup options enable Metabase compatibility, including Postgres-style array serialization. They also turn
  ;; on Postgres command tags for every statement: without them, the endpoint answers UPDATE, DELETE, ALTER, DROP and
  ;; SET, among others, with a result set, which pgjdbc's `executeUpdate` rejects. Single attach mode attaches only the
  ;; connected database instead of the whole MotherDuck workspace, which avoids a background attach fan-out of every
  ;; database in the account. See https://motherduck.com/docs/sql-reference/postgres-endpoint/
  ;; The endpoint ignores the user name and the form has no field for it; send the one MotherDuck's docs use.
  (-> (sql-jdbc.conn/connection-details->spec :postgres (assoc details :ssl true, :user "postgres"))
      (assoc :sslmode    (if tunnel-enabled "verify-ca" "verify-full")
             :sslfactory "org.postgresql.ssl.DefaultJavaSSLFactory"
             :options    "--compatibility-mode=metabase --return_pg_command_tags=true --attach_mode=single")))

;;; Resetting the current database at checkout
;;;
;;; SQL on a connection can switch its current database, with `USE`, `SET search_path` or `SET schema`, and the switch
;;; lasts for the session. A MotherDuck connection starts with only its own database attached, but SQL can `ATTACH`
;;; any database in the account for the rest of the session, and `ATTACH` plus `USE` is idiomatic
;;; DuckDB, so analysts will write it in native queries. Metabase qualifies tables with only the schema, so later
;;; queries and syncs that reuse the pooled connection would read the other database: queries fail, or silently return
;;; another database's data, and sync can deactivate every table.
;;;
;;; So every checkout from the pool switches back to the connection's own database. Three ways to do that were tried:
;;;
;;; 1. `USE` in `do-with-connection-with-options`, before each use. This works, but it adds a round trip to every
;;;    query and sync step. A per-query `USE` is what cost Snowflake users in #63040.
;;;
;;; 2. `USE` as c3p0's `preferredTestQuery`. c3p0 already makes one round trip at each checkout to test the connection,
;;;    so the reset would come free. But c3p0's `DefaultConnectionTester` runs the test query with `executeQuery`, which
;;;    pgjdbc rejects unless the statement returns exactly one result set. With `return_pg_command_tags`, `USE` returns
;;;    a command tag and no result set, so every checkout test would fail, c3p0 would discard every connection, and the
;;;    database would be unusable. Batching `USE ...; SELECT 1` doesn't help: `executeQuery` rejects a statement whose
;;;    first result isn't a result set.
;;;
;;; 3. A custom connection tester, below. It runs the `USE` with `Statement.execute`, which accepts any result, as the
;;;    checkout test. The reset costs no round trip beyond the test c3p0 makes anyway, and it doesn't depend on what the
;;;    endpoint returns for `USE`.

(def ^:private ^DefaultConnectionTester default-connection-tester
  "c3p0's own tester, which decides whether an exception during use means the connection is broken."
  (DefaultConnectionTester.))

(defn- reset-current-database!
  "Switch `conn` back to the database it opened with, and report to c3p0 whether that worked. `getCatalog` is pgjdbc's
  startup database, unchanged by any SQL since. Any failure means the connection can't be used safely, so c3p0 should
  discard it and open another."
  [^Connection conn]
  (try
    (with-open [stmt (.createStatement conn)]
      (.execute stmt (str "USE " (sql.u/quote-name :motherduck :database (.getCatalog conn)))))
    ConnectionTester/CONNECTION_IS_OKAY
    (catch Throwable _
      ConnectionTester/CONNECTION_IS_INVALID)))

;; c3p0 calls the `activeCheckConnection` overloads to test a connection at checkout; the query and the array for
;; reporting the cause are ignored, since the check always runs the `USE`. It calls the `statusOnException` overloads
;; when SQL fails during use, and those keep c3p0's default behavior.
(deftype ResetDatabaseConnectionTester []
  UnifiedConnectionTester
  (^int activeCheckConnection [_ ^Connection conn]
    (reset-current-database! conn))
  (^int activeCheckConnection [_ ^Connection conn ^"[Ljava.lang.Throwable;" _root-cause-out]
    (reset-current-database! conn))
  (^int activeCheckConnection [_ ^Connection conn ^String _query]
    (reset-current-database! conn))
  (^int activeCheckConnection [_ ^Connection conn ^String _query ^"[Ljava.lang.Throwable;" _root-cause-out]
    (reset-current-database! conn))
  (^int statusOnException [_ ^Connection conn ^Throwable t]
    (.statusOnException default-connection-tester conn t))
  (^int statusOnException [_ ^Connection conn ^Throwable t ^"[Ljava.lang.Throwable;" root-cause-out]
    (.statusOnException default-connection-tester conn t root-cause-out))
  (^int statusOnException [_ ^Connection conn ^Throwable t ^String query]
    (.statusOnException default-connection-tester conn t query))
  (^int statusOnException [_ ^Connection conn ^Throwable t ^String query ^"[Ljava.lang.Throwable;" root-cause-out]
    (.statusOnException default-connection-tester conn t query root-cause-out)))

;; If c3p0 can't find a tester class, it logs a warning and falls back to `isValid()`, which brings the leak back
;; without an error. `switched-database-does-not-leak-into-pooled-connections-test` fails if that happens.
(u.connection/register-c3p0-connection-tester! ResetDatabaseConnectionTester)

;; Tests normally skip the checkout test, and check idle connections in the background instead. The checkout test is
;; what resets the database here, so turn it on for tests too, and the idle test off, as in production.
(defmethod sql-jdbc.conn/data-warehouse-connection-pool-properties :motherduck
  [driver database]
  (merge
   ((get-method sql-jdbc.conn/data-warehouse-connection-pool-properties :postgres) driver database)
   {"connectionTesterClassName" (.getName ResetDatabaseConnectionTester)
    "testConnectionOnCheckout"  true
    "idleConnectionTestPeriod"  0}))

;;; pgjdbc's type lookups
;;;
;;; To name a result column's type, pgjdbc looks up any type OID it doesn't know in `pg_catalog.pg_type`, once per
;;; connection. From pgjdbc 42.7.15 those lookups compare with `OPERATOR(pg_catalog.=)`, which the endpoint can't bind
;;; ("Referenced column \"pg_catalog\" not found"). So any result with such a column failed: INTERVAL, the DuckDB-only
;;; types the endpoint sends as `duckdb_*` (TIMESTAMP_NS, STRUCT, MAP, nested lists and so on), and arrays of them.
;;;
;;; The endpoint's `pg_type` is fixed: DuckDB's own types, all in `pg_catalog`, with no user-defined ones (an ENUM column
;;; is `duckdb_enum`). So register the ones pgjdbc doesn't know on every connection before use, with the answers the
;;; lookup would have given, and pgjdbc never runs it. `pgjdbc-knows-every-endpoint-type-test` fails if the endpoint
;;; gains a type that's missing here.

(def ^:private endpoint-types
  "The endpoint's types that pgjdbc doesn't know, as `[name oid array-oid jdbc-type]`. `array-oid` is 0 when the type
  has no array type. `jdbc-type` is what pgjdbc's lookup reports: DISTINCT for the `duckdb_*` domains and OTHER for the
  rest."
  [["regproc"               24    1008  Types/OTHER]
   ["interval"              1186  1187  Types/OTHER]
   ["regclass"              2205  2210  Types/OTHER]
   ["record"                2249  2287  Types/OTHER]
   ["duckdb_nested_list"    17000 0     Types/DISTINCT]
   ["duckdb_struct"         17001 17002 Types/DISTINCT]
   ["duckdb_map"            17003 17004 Types/DISTINCT]
   ["duckdb_enum"           17005 17006 Types/DISTINCT]
   ["duckdb_union"          17007 17008 Types/DISTINCT]
   ["duckdb_timestamp_ns"   17009 17010 Types/DISTINCT]
   ["duckdb_variant"        17011 17012 Types/DISTINCT]
   ["duckdb_time_ns"        17013 17014 Types/DISTINCT]
   ["duckdb_geometry"       17015 17016 Types/DISTINCT]
   ["duckdb_type"           17017 17018 Types/DISTINCT]
   ["duckdb_timestamptz_ns" 17019 17020 Types/DISTINCT]])

(defn- register-endpoint-types!
  "Add [[endpoint-types]] to the type cache of `conn`'s pgjdbc connection. `addCoreType` is how pgjdbc registers the
  types it adds at connection time, such as `uuid`, and it also registers the array type as `_<name>`, the endpoint's
  name for it. The Java class is the one pgjdbc reports for the type without the lookup: the class it reads the type
  into when it has one (`PGInterval` for `interval`), and otherwise a string. `addCoreType` also maps that class's Java
  arrays to the type's array type, but pgjdbc only consults that map for arrays it has no encoder for, and `String[]`
  has one. Registering is a few map writes, with no round trip, and repeating it changes nothing. A connection that
  isn't pgjdbc's underneath, such as a test's stub, has no type cache and is left alone."
  [^Connection conn]
  (when (.isWrapperFor conn BaseConnection)
    (let [^TypeInfo type-info (.getTypeInfo ^BaseConnection (.unwrap conn BaseConnection))]
      (doseq [[^String type-name oid array-oid jdbc-type] endpoint-types]
        (.addCoreType type-info
                      type-name
                      (int oid)
                      (int jdbc-type)
                      (or (some-> (.getPGobject type-info type-name) .getName)
                          "java.lang.String")
                      (int array-oid))))))

(defmethod sql-jdbc.execute/do-with-connection-with-options :motherduck
  [driver db-or-id-or-spec options f]
  ((get-method sql-jdbc.execute/do-with-connection-with-options :postgres)
   driver
   db-or-id-or-spec
   options
   (fn [conn]
     (register-endpoint-types! conn)
     (f conn))))

;; The endpoint's messages for a bad token or database name don't match Postgres's, so map them here to highlight the
;; field in the connection form.
(defmethod driver/humanize-connection-error-message :motherduck
  [driver messages]
  (condp re-matches (str (first messages))
    #"^FATAL: invalid username/password$"
    :password-incorrect

    #"^FATAL: could not connect to database: .*no database/share named .* found$"
    :database-name-incorrect

    ((get-method driver/humanize-connection-error-message :postgres) driver messages)))

;; pgjdbc sets the session time zone to the JVM's at connection time. The endpoint's `SHOW TIMEZONE` always answers
;; UTC regardless, but `current_setting` reports the session's actual time zone.
(defmethod driver/db-default-timezone :motherduck
  [driver database]
  (sql-jdbc.execute/do-with-connection-with-options
   driver database nil
   (fn [^Connection conn]
     (with-open [stmt (.prepareStatement conn "SELECT current_setting('TimeZone')")
                 ^ResultSet rset (sql-jdbc.execute/execute-prepared-statement! driver stmt)]
       (when (.next rset)
         (.getString rset 1))))))

;; Postgres lists hosting providers to recognize from the host name; none of them host MotherDuck.
(defmethod driver/extra-info :motherduck
  [driver]
  (assoc ((get-method driver/extra-info :postgres) driver) :providers []))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                              Feature flags                                                      |
;;; +----------------------------------------------------------------------------------------------------------------+

;; Inherit supported features from Postgres and disable those without a MotherDuck implementation
;; or reliable metadata. The Postgres driver already restricts actions, table privileges, and
;; database replication to :postgres itself.
(doseq [feature [:describe-indexes            ; The inherited index query requires Postgres catalog functions.
                 ;; The endpoint's information_schema reports virtual generated columns as not
                 ;; generated. The field preprocessor below removes this unreliable value.
                 :describe-is-generated
                 :persist-models
                 ;; Before enabling: the inherited SET ROLE quotes role names on the server with Postgres's
                 ;; `quote_ident(?)`. Check that DuckDB's quote_ident escapes identically, or SET ROLE is injectable.
                 :connection-impersonation
                 ;; MotherDuck uses token authentication rather than Postgres roles and row-level security.
                 :test/rls-impersonation
                 :test/column-impersonation
                 ;; The inherited fetch-table-indexes reads pg_index, which is empty on the endpoint, and calls
                 ;; a pg_get_indexdef arity it doesn't provide. Only transform index management uses these.
                 :transforms/index-ddl
                 :index/fetch
                 :index/standalone-create
                 ;; Workspace isolation creates Postgres users and schema grants (pg_user, CREATE USER, GRANT).
                 ;; MotherDuck authenticates with tokens and has no such users.
                 :workspace
                 ;; DuckDB uses RE2, which does not support lookahead or lookbehind assertions.
                 ;; This disables some fancy MBQL expressions, like extracting email domains and URL hostnames.
                 :regex/lookaheads-and-lookbehinds]]
  (defmethod driver/database-supports? [:motherduck feature]
    [_driver _feature _db]
    false))

;; `CREATE OR REPLACE TABLE ... AS` swaps a transform's target in one atomic statement, inside or outside a
;; transaction, and reports the rows it inserted.
(defmethod driver/database-supports? [:motherduck :create-or-replace-table]
  [_driver _feature _db]
  true)

;; DuckDB has the standard `PERCENTILE_DISC(p) WITHIN GROUP (ORDER BY x)`, so the SQL the Postgres driver compiles for
;; a discrete percentile runs as it is. Declared here so that the support does not depend on what the parent declares.
(defmethod driver/database-supports? [:motherduck :percentile-aggregations/discrete]
  [_driver _feature _db]
  true)

;; `:atomic-renames` and `:rename` are inherited from Postgres. SQL transforms don't need them, since they check
;; `:create-or-replace-table` first, but Python transforms do: they load into a new table and swap it in with
;; [[driver/rename-tables!*]]. Without renames they drop the target and recreate it, so readers find it missing and
;; then half-filled, and a failed run loses the old data.

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                             Metadata / sync                                                    |
;;; +----------------------------------------------------------------------------------------------------------------+

(def ^:private describe-database-tables-sql
  ;; Restrict discovery to the connected database, excluding system, temp, and other attached
  ;; databases. Also exclude internal views within the connected database.
  ;; `estimated_size` counts inserted rows but not deletes. Like the Postgres query, report 0 as unknown.
  [(str/join
    "\n"
    ["SELECT schema_name AS \"schema\", table_name AS \"name\", comment AS \"description\","
     "  NULLIF(estimated_size, 0) AS \"estimated_row_count\""
     "FROM duckdb_tables()"
     "WHERE database_name = current_database()"
     "UNION ALL"
     "SELECT schema_name, view_name, comment, NULL"
     "FROM duckdb_views()"
     "WHERE database_name = current_database() AND internal = false"])])

(defmethod driver/describe-database* :motherduck
  [_driver database]
  (let [[inclusion-patterns exclusion-patterns] (driver.s/db-details->schema-filter-patterns database)]
    {:tables (into #{}
                   (filter #(sql-jdbc.describe-database/include-schema-logging-exclusion
                             inclusion-patterns exclusion-patterns (:schema %)))
                   (sql-jdbc.execute/reducible-query database describe-database-tables-sql))}))

;; JDBC's `getSchemas()` lists the schemas of every database the connection can see, so `main` appears once for each.
;; List only the current database's. `duckdb_schemas()` has no system schemas for it, and marks `main` as internal, so
;; don't filter on that.
(defmethod sql-jdbc.sync/filtered-syncable-schemas :motherduck
  [driver ^Connection conn _metadata inclusion-patterns exclusion-patterns]
  (with-open [stmt (sql-jdbc.sync.common/prepare-statement
                    driver conn "SELECT schema_name FROM duckdb_schemas() WHERE database_name = current_database()" [])
              ^ResultSet rs (sql-jdbc.execute/execute-prepared-statement! driver stmt)]
    (loop [schemas (transient [])]
      (if (.next rs)
        (let [schema (.getString rs 1)]
          (recur (cond-> schemas
                   (sql-jdbc.describe-database/include-schema-logging-exclusion
                    inclusion-patterns exclusion-patterns schema)
                   (conj! schema))))
        (persistent! schemas)))))

;; The inherited check reads the same `getSchemas()`, so it finds a schema that exists only in another attached
;; database. Transforms then skip `CREATE SCHEMA`, and the table creation that follows fails.
(defmethod driver/schema-exists? :motherduck
  [driver db-id schema]
  (sql-jdbc.execute/do-with-connection-with-options
   driver db-id nil
   (fn [^Connection conn]
     (with-open [stmt (sql-jdbc.sync.common/prepare-statement
                       driver conn
                       "SELECT 1 FROM duckdb_schemas() WHERE database_name = current_database() AND schema_name = ?"
                       [schema])
                 ^ResultSet rs (sql-jdbc.execute/execute-prepared-statement! driver stmt)]
       (.next rs)))))

;; Based on the Postgres query, with three changes:
;; - Primary keys come from duckdb_constraints(), scoped to the current database. The endpoint's
;;   information_schema.table_constraints and key_column_usage list every database the connection can see, so the
;;   Postgres join, which has no catalog, takes keys from same-named tables in other databases and repeats rows.
;; - Comments come from duckdb_columns(). The Postgres query finds them with `format('%I.%I')::regclass`, and the
;;   endpoint's regclass doesn't undo the `""` that %I writes for a `"` in a table name, so the lookup fails.
;; - There's no materialized-view branch, since DuckDB has no materialized views. The generated-column flag is left
;;   out because the endpoint reports it unreliably.
;; Columns and their types still come from information_schema.columns. The endpoint gives Postgres type names in
;; udt_name, where duckdb_columns() has DuckDB's own, so sync and query results share the Postgres type mapping, and
;; JSON columns are still detected during sync.
(defmethod sql-jdbc.sync/describe-fields-sql :motherduck
  [driver & {:keys [schema-names table-names]}]
  (sql/format
   {:select    [[:c.column_name :name]
                [[:case
                  [:in :c.udt_schema [[:inline "public"] [:inline "pg_catalog"]]]
                  [:format [:inline "%s"] :c.udt_name]
                  :else
                  [:format [:inline "\"%s\".\"%s\""] :c.udt_schema :c.udt_name]]
                 :database-type]
                [[:- :c.ordinal_position [:inline 1]] :database-position]
                [:c.table_schema :table-schema]
                [:c.table_name :table-name]
                [[:not= :pk.column_name nil] :pk?]
                [:dc.comment :field-comment]
                [[:and
                  [:or [:= :c.column_default nil] [:= [:lower :c.column_default] [:inline "null"]]]
                  [:= :c.is_nullable [:inline "NO"]]
                  [:not [:or
                         [:and [:!= :c.column_default nil] [:like :c.column_default [:inline "%nextval(%"]]]
                         [:!= :c.is_identity [:inline "NO"]]]]]
                 :database-required]
                [:c.column_default :database-default]
                [[:or
                  [:and [:!= :c.column_default nil] [:like :c.column_default [:inline "%nextval(%"]]]
                  [:!= :c.is_identity [:inline "NO"]]]
                 :database-is-auto-increment]
                [[:= :c.is_nullable [:inline "YES"]] :database-is-nullable]]
    :from      [[:information_schema.columns :c]]
    :left-join [[{:select [:schema_name :table_name [[:unnest :constraint_column_names] :column_name]]
                  :from   [[[:duckdb_constraints]]]
                  :where  [:and
                           [:= :database_name [:current_database]]
                           [:= :constraint_type [:inline "PRIMARY KEY"]]]}
                 :pk]
                [:and
                 [:= :c.table_schema :pk.schema_name]
                 [:= :c.table_name :pk.table_name]
                 [:= :c.column_name :pk.column_name]]
                [[:duckdb_columns] :dc]
                [:and
                 [:= :dc.database_name [:current_database]]
                 [:= :c.table_schema :dc.schema_name]
                 [:= :c.table_name :dc.table_name]
                 [:= :c.column_name :dc.column_name]]]
    :where     [:and
                [:= :c.table_catalog [:current_database]]
                [:raw "c.table_schema !~ '^information_schema|catalog_history|pg_'"]
                (when (seq schema-names)
                  [:in :c.table_schema schema-names])
                (when (seq table-names)
                  [:in :c.table_name table-names])]
    :order-by  [:table-schema :table-name :database-position]}
   :dialect (sql.qp/quote-style driver)))

;; Skip the Postgres enum tagging, which queries pg_enum.
(defmethod sql-jdbc.sync/describe-fields-pre-process-xf :motherduck
  [driver database & args]
  (apply (get-method sql-jdbc.sync/describe-fields-pre-process-xf :sql-jdbc) driver database args))

;; Use the static Postgres type mapping without querying pg_enum for unknown result types.
(defmethod driver/dynamic-database-types-lookup :motherduck
  [_driver _database _database-types]
  nil)

;; The endpoint names DuckDB-only types `duckdb_*`, which Postgres doesn't know. Enums compare with text and read as
;; strings. TIMESTAMP_NS works with the same SQL as TIMESTAMP, and its values are read below.
(defmethod sql-jdbc.sync/database-type->base-type :motherduck
  [driver database-type]
  (case database-type
    :duckdb_enum         :type/Text
    :duckdb_timestamp_ns :type/DateTime
    ((get-method sql-jdbc.sync/database-type->base-type :postgres) driver database-type)))

;; Read primary key columns directly from duckdb_constraints() instead of pgjdbc's joins across
;; Postgres catalog views. The column list preserves the key's declaration order.
;; This serves the JDBC `describe-table` path. Regular field sync reads primary keys in
;; `describe-fields-sql` above.
(def ^:private table-pks-sql
  (str "SELECT unnest(constraint_column_names) FROM duckdb_constraints()"
       " WHERE database_name = current_database() AND constraint_type = 'PRIMARY KEY'"
       " AND schema_name = ? AND table_name = ?"))

(defmethod sql-jdbc.describe-table/get-table-pks :motherduck
  [driver ^Connection conn _db-name-or-nil table]
  (with-open [stmt          (sql-jdbc.sync.common/prepare-statement driver conn table-pks-sql [(:schema table) (:name table)])
              ^ResultSet rs (sql-jdbc.execute/execute-prepared-statement! driver stmt)]
    (loop [pks (transient [])]
      (if (.next rs)
        (recur (conj! pks (.getString rs 1)))
        (persistent! pks)))))

;; The inherited method reads pgjdbc's `getColumns()`. From pgjdbc 42.7.15 its query compares with
;; `OPERATOR(pg_catalog.=)`, which the endpoint can't bind, so `describe-table` failed (transforms call it on their
;; targets). Read the fields with the `describe-fields-sql` query above instead, for just this table. Primary keys are
;; added afterwards from `get-table-pks`, as for the inherited method, so drop the query's `:pk?`.
(defmethod sql-jdbc.describe-table/describe-table-fields :motherduck
  [driver ^Connection conn table _db-name-or-nil]
  (let [[sql & params] (sql-jdbc.sync/describe-fields-sql driver
                                                          :schema-names (some-> (:schema table) vector)
                                                          :table-names  [(:name table)])]
    (with-open [stmt          (sql-jdbc.sync.common/prepare-statement driver conn sql params)
                ^ResultSet rs (sql-jdbc.execute/execute-prepared-statement! driver stmt)]
      (into #{}
            (comp (map #(dissoc % :pk?))
                  (sql-jdbc.describe-table/describe-table-fields-xf driver table)
                  (map #(dissoc % :table-name)))
            (jdbc/result-set-seq rs)))))

;; The inherited query reads pg_constraint, matching key columns with ANY(conkey). Read
;; duckdb_constraints() instead. Its column lists are ordered, and unnesting both in one SELECT
;; pairs them by position, so each column of a composite key maps to its referenced column. DuckDB
;; only allows foreign keys within a schema, so the referenced table shares the referencing
;; table's schema.
(defmethod sql-jdbc.sync/describe-fks-sql :motherduck
  [driver & {:keys [schema-names table-names]}]
  (sql/format {:select   [[:schema_name "fk-table-schema"]
                          [:table_name "fk-table-name"]
                          [[:unnest :constraint_column_names] "fk-column-name"]
                          [:schema_name "pk-table-schema"]
                          [:referenced_table "pk-table-name"]
                          [[:unnest :referenced_column_names] "pk-column-name"]]
               :from     [[[:duckdb_constraints]]]
               :where    [:and
                          [:= :database_name [:current_database]]
                          [:= :constraint_type [:inline "FOREIGN KEY"]]
                          (when (seq schema-names)
                            [:in :schema_name schema-names])
                          (when (seq table-names)
                            [:in :table_name table-names])]
               :order-by [:fk-table-schema :fk-table-name]}
              :dialect (sql.qp/quote-style driver)))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                              Query processing                                                  |
;;; +----------------------------------------------------------------------------------------------------------------+

;; The formatter has no DuckDB dialect, and the standard one splits Postgres operators like `->>` and parameters like
;; `$1`, which DuckDB shares. Format as Postgres.
(defmethod driver/prettify-native-form :motherduck
  [_driver native-form]
  (sql.u/format-sql-and-fix-params :postgres native-form))

;; Native SQL is DuckDB's, which differs from Postgres's in ways that matter to Metabot, such as `/`, `~` and dates.
(defmethod driver/llm-sql-dialect-resource :motherduck [_]
  "metabot/prompts/dialects/duckdb.md")

;; Give string parameters an explicit type so the endpoint can determine result types at prepare
;; time. Casting only expression-literal-text-value misses strings in CASE branches and function
;; arguments, which also reach this method.
(defmethod sql.qp/->honeysql [:motherduck String]
  [_driver s]
  (h2x/cast :text s))

;; The default `:sql` behaviour for escaping LIKE patterns is to use backslashes with an explicit `ESCAPE` clause.
;; However, Postgres has backslashes built in and so it inherits from the shared
;; `:metabase.driver.sql.query-processor.like-escape-char-built-in/like-escape-char-built-in` pseudo-driver.
;; A child driver like `:motherduck` can't remove that parent from `:postgres`, so we have to explicitly override
;; the escaping of LIKE patterns here. Delegates to the core `:sql` behaviour to stick close to the baseline.
(defmethod sql.qp/transform-literal-like-pattern-honeysql :motherduck
  [driver like-rhs-honeysql]
  ((get-method sql.qp/transform-literal-like-pattern-honeysql :sql) driver like-rhs-honeysql))

;; DuckDB reads nested JSON with json_extract_string rather than the Postgres #>> operator.
;; Both return unquoted scalar text and JSON text for objects and arrays. Inline the path
;; so the endpoint can resolve the function's parameter types at prepare time.
;;
;; The path is a JSON Pointer (RFC 6901), not a JSONPath. The keys come from the warehouse's JSON data, and JSONPath
;; can't express every key: a `"` or `\` breaks the path, `x"."y` reaches a different nested key, and `"*"` is still a
;; wildcard when quoted. JSON Pointer escapes only `~` and `/`, and matches keys exactly, like Postgres's #>>.
(def ^:private json-cast-types
  "Cast types for unfolded JSON fields that differ from the inherited Postgres types.

  DuckDB defaults `DECIMAL` to `DECIMAL(18,3)`, which rounds JSON numbers to three decimal places.
  Use `DOUBLE` to preserve the precision of the floating-point values parsed by Jackson."
  {"decimal" "double"})

(defn- json-pointer
  "Return the RFC 6901 JSON Pointer for the keys in `path`, e.g. `[\"a/b\" \"c\"]` -> `\"/a~1b/c\"`."
  [path]
  (apply str (for [k path]
               (-> (if (number? k) (str k) (name k))
                   (str/replace "~" "~0")
                   (str/replace "/" "~1")
                   (->> (str "/"))))))

(defmethod sql.qp/json-query :motherduck
  [_driver unwrapped-identifier {:keys [database-type nfc-path] :as nfc-field}]
  {:pre [(h2x/identifier? unwrapped-identifier)]}
  (h2x/cast (get json-cast-types database-type database-type)
            [:json_extract_string
             (sql.qp.u/nfc-field->parent-identifier unwrapped-identifier nfc-field)
             [:inline (json-pointer (rest nfc-path))]]))

(defn- capturing-group-count
  "Count the capturing groups in regex `pattern`. Java's syntax covers the RE2 syntax DuckDB accepts, except
  RE2's `(?P<name>...)` named groups, whose syntax and names (`_` is allowed) Java rejects. Names don't affect the
  count, so named groups are rewritten to plain `(...)` first.

  Return 0 when the pattern still doesn't compile in Java; DuckDB reports any real syntax error when the query runs."
  [pattern]
  (try
    (-> (str/replace pattern #"\(\?P<\w+>" "(")
        java.util.regex.Pattern/compile
        (.matcher "")
        (.groupCount))
    (catch java.util.regex.PatternSyntaxException _
      0)))

;; DuckDB's substring accepts a position, not the regex pattern used by Postgres. Match Postgres
;; substring(x FROM pattern) semantics with regexp_extract: return the first capturing group if the pattern
;; has one, otherwise the whole match, and NULL rather than DuckDB's empty string when nothing matches.
(defmethod sql.qp/->honeysql [:motherduck :regex-match-first]
  [driver [_ _opts arg pattern]]
  (let [arg-hsql     (sql.qp/->honeysql driver arg)
        pattern-hsql (sql.qp/->honeysql driver pattern)
        group        (if (and (string? pattern)
                              (pos? (capturing-group-count pattern)))
                       1
                       0)]
    [:case
     [:regexp_matches arg-hsql pattern-hsql]
     [:regexp_extract arg-hsql pattern-hsql [:inline group]]]))

;; DuckDB parses formatted timestamps with strptime rather than Postgres to_timestamp(text, text).
;; Cast the result to TIMESTAMPTZ to interpret it in the session time zone, matching Postgres.
(defmethod sql.qp/cast-temporal-string [:motherduck :Coercion/YYYYMMDDHHMMSSString->Temporal]
  [_driver _coercion-strategy expr]
  (h2x/cast "timestamptz" [:strptime expr (h2x/literal "%Y%m%d%H%M%S")]))

;; DuckDB's `decode` converts UTF-8 bytes to text, like Postgres convert_from(expr, 'UTF8').
;; Delegate the parsed text to the driver's string coercion method.
(defmethod sql.qp/cast-temporal-byte [:motherduck :Coercion/YYYYMMDDHHMMSSBytes->Temporal]
  [driver _coercion-strategy expr]
  (sql.qp/cast-temporal-string driver :Coercion/YYYYMMDDHHMMSSString->Temporal [:decode expr]))

(defmethod sql.qp/cast-temporal-byte [:motherduck :Coercion/ISO8601Bytes->Temporal]
  [driver _coercion-strategy expr]
  (sql.qp/cast-temporal-string driver :Coercion/ISO8601->DateTime [:decode expr]))

;; Postgres computes these units by dividing a coarser diff, relying on integer division to truncate. DuckDB's `/`
;; always returns a DOUBLE, so truncate the result. TRUNC comes first because DuckDB's cast to an integer rounds.
(doseq [unit [:quarter :week :hour :minute]]
  (defmethod sql.qp/datetime-diff [:motherduck unit]
    [driver unit x y]
    (h2x/->integer [:trunc ((get-method sql.qp/datetime-diff [:postgres unit]) driver unit x y)])))

;; These HoneySQL helpers do not use the driver hierarchy. Pass :postgres explicitly because
;; DuckDB accepts the same current-time and interval SQL.
(defmethod sql.qp/current-datetime-honeysql-form :motherduck
  [_driver]
  (h2x/current-datetime-honeysql-form :postgres))

(defmethod sql.qp/add-interval-honeysql-form :motherduck
  [_driver hsql-form amount unit]
  (h2x/add-interval-honeysql-form :postgres hsql-form amount unit))

;; The endpoint has to know TIMEZONE's argument types at prepare time. The Postgres method passes the zones, and literal
;; datetimes, as untyped parameters. So inline the zones, and cast arguments that compile without a type, as in
;;   TIMEZONE('America/Los_Angeles', TIMEZONE('UTC', CAST(? AS timestamp)))
;; Everything else, such as the #80155 tag, is left to Postgres.
(defmethod sql.qp/->honeysql [:motherduck :convert-timezone]
  [driver [tag opts arg target-timezone source-timezone]]
  (let [expr (sql.qp/->honeysql driver (cond-> arg (string? arg) u.date/parse))
        arg  (if (or (h2x/database-type expr) (sql.qp.u/field-with-tz? arg))
               arg
               (sql.qp/compiled (h2x/->pg-timestamp expr)))]
    ((get-method sql.qp/->honeysql [:postgres :convert-timezone])
     driver [tag opts arg (h2x/literal target-timezone) (some-> source-timezone h2x/literal)])))

;; DuckDB reads text after a space in a TIMESTAMPTZ literal as a zone name, so the inherited
;; `'2020-06-07 12:00:00.000 +00:00'` fails with "Unknown TimeZone '+00:00'". Attach the offset to the time.
(defmethod sql.qp/inline-value [:motherduck OffsetDateTime]
  [_driver t]
  (format "timestamp with time zone '%s'" (u.date/format "yyyy-MM-dd HH:mm:ss.SSSxxx" t)))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                              Executing queries                                                 |
;;; +----------------------------------------------------------------------------------------------------------------+

;;; A connection plans each query against its snapshot of the account's catalog. When another session changes the
;;; catalog, by creating or dropping a database, table or view, a query planned on the stale snapshot fails with
;;; "Catalog Error: Remote catalog has changed. Please rerun query.", and the endpoint refreshes the snapshot for the
;;; next query on the connection. So the same statement succeeds when it's run again, as the message says to do.
;;;
;;; Catalog changes also cause a vaguer error: "IO Error: You've encountered an internal MotherDuck error. ... error
;;; ID: ...". In CI, `duckdb_constraints()` raised it while another session was loading a database. A connection sees
;;; every database in the account, and that function reads them all before filtering on `current_database()`. That
;;; error doesn't say whether a rerun will succeed, but rerunning a read is harmless.
;;;
;;; Only the two read-side execute methods retry. Write queries, transforms, actions and uploads use `executeUpdate` or
;;; `executeBatch` directly, so a retry can never apply a write twice. Sync reads go through
;;; `execute-prepared-statement!`, so they retry too, except where they read JDBC's `DatabaseMetaData`.

(def ^:private retryable-error-message
  ;; The endpoint reports every error with SQLState `XXUUU` and no error code, so the message is the only way to tell
  ;; these from the rest.
  #"Remote catalog has changed|internal MotherDuck error")

(def ^:private max-retries
  "How many times to rerun a statement that keeps failing with a [[retryable-error-message]]. Each rerun plans against
  a fresh snapshot, so one is normally enough; the rest cover a catalog that is changing continuously, as it does in
  CI."
  2)

(defn- roll-back-aborted-transaction!
  "Roll back the transaction a retryable error aborted, so that the rerun isn't rejected with \"current transaction is
  aborted\" instead. With autoCommit on there is no transaction to roll back. Reads turn autoCommit off to stream
  their results through a cursor: downloads, `:table-rows-sample` and `describe-database-tables` do. Those transactions
  only read, so rolling one back loses nothing that wasn't lost with the error. Should the rollback itself fail, the
  original error is thrown, with the rollback's attached."
  [^Statement stmt ^SQLException e]
  (try
    (let [conn (.getConnection stmt)]
      (when-not (.getAutoCommit conn)
        (.rollback conn)))
    (catch Throwable rollback-error
      (.addSuppressed e rollback-error)
      (throw e))))

(defn- execute-with-retry
  "Call `execute!`, a thunk that runs `stmt`, and return its result. If the endpoint rejects the statement with a
  [[retryable-error-message]], roll back the transaction that aborted, if any, and call `execute!` again, up to
  [[max-retries]] times. Any other `SQLException`, and the last retryable error, are thrown as they are."
  [^Statement stmt execute!]
  (loop [retries-left max-retries]
    (let [result (try
                   (execute!)
                   (catch SQLException e
                     (if (and (pos? retries-left)
                              (some->> (ex-message e) (re-find retryable-error-message)))
                       (do (log/debugf "MotherDuck rejected a statement with a retryable error, rerunning it (%d retries left): %s"
                                       (dec retries-left)
                                       (ex-message e))
                           (roll-back-aborted-transaction! stmt e)
                           ::retry)
                       (throw e))))]
      (if (= result ::retry)
        (recur (dec retries-left))
        result))))

(defmethod sql-jdbc.execute/execute-prepared-statement! :motherduck
  [driver stmt]
  (let [postgres-method (get-method sql-jdbc.execute/execute-prepared-statement! :postgres)]
    (execute-with-retry stmt #(postgres-method driver stmt))))

(defmethod sql-jdbc.execute/execute-statement! :motherduck
  [driver stmt sql]
  (let [postgres-method (get-method sql-jdbc.execute/execute-statement! :postgres)]
    (execute-with-retry stmt #(postgres-method driver stmt sql))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                  Transforms                                                    |
;;; +----------------------------------------------------------------------------------------------------------------+

;; `CREATE OR REPLACE TABLE ... AS` replaces the target atomically, so a failed run leaves the old table in place and a
;; successful one never leaves readers without a table. HoneySQL's `:or-replace` modifier puts the words after the
;; table name, so build the statement from the quoted name, as the SQL Server driver does.
(defmethod driver/compile-transform :motherduck
  [driver {:keys [query output-table]}]
  (let [{sql-query :query sql-params :params} query
        table-name (first (sql.qp/format-honeysql driver (keyword output-table)))]
    [(str "CREATE OR REPLACE TABLE " table-name " AS " sql-query) sql-params]))

(defmethod driver/supported-index-methods :motherduck
  [_driver _database]
  {})

;; Python transforms create their target table from Metabase types. Three of the inherited Postgres type names mean
;; something else on the endpoint, or don't exist there: Postgres's `float` is double precision, but DuckDB's FLOAT
;; is 4 bytes; `jsonb` doesn't exist; and `inet` needs an extension the endpoint doesn't load. Everything else maps
;; as it does on Postgres, including `decimal`, which becomes DECIMAL(18,3), as the other drivers' bare `decimal`
;; does. `:type/Decimal` derives from `:type/Float`, so it's checked first to keep the inherited `decimal`.
(defmethod driver/type->database-type :motherduck
  [driver base-type]
  (condp #(isa? %2 %1) base-type
    :type/Decimal        ((get-method driver/type->database-type :postgres) driver base-type)
    :type/Float          [:double-precision]
    :type/JSON           [:json]
    :type/SerializedJSON [:json]
    :type/IPAddress      [:text]
    ((get-method driver/type->database-type :postgres) driver base-type)))

;; Not the Postgres method, which turns on pgjdbc's autosave so that a failed statement doesn't abort the rest of a
;; transform test. Autosave sets a savepoint before each statement, and the endpoint has no savepoints. As on Redshift,
;; a failed statement in a transform test therefore aborts the transaction for every statement after it. That includes
;; a Binder Error, such as a reference to a missing column, since the endpoint moved to DuckDB 2.0.
(defmethod driver/do-with-test-connection :motherduck
  [driver database f]
  ((get-method driver/do-with-test-connection :sql-jdbc) driver database f))

;; The endpoint refuses `CREATE TEMPORARY TABLE` ("Creating temp tables is not allowed"), and MotherDuck has said temp
;; tables aren't coming. Transform tests run on one connection inside a transaction that is always rolled back, and
;; DDL is transactional here, so an ordinary table does the job: it's visible on that connection alone, dropped by the
;; test's own cleanup, and gone after the rollback in any case. The inherited drop is a plain `DROP TABLE IF EXISTS`.
(defmethod driver/compile-create-temp-table :motherduck
  [driver {:keys [table query]}]
  (let [{sql-query :query sql-params :params} query]
    [(first (sql.qp/format-honeysql driver [:raw ["CREATE TABLE " [:inline (keyword table)] " AS " sql-query]]))
     sql-params]))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                Reading results                                                 |
;;; +----------------------------------------------------------------------------------------------------------------+

(def ^:private postgres-timetz-pattern
  "A TIMETZ value in Postgres's text format, such as `12:34:56.789+05:30`."
  #"\d{2}:\d{2}:\d{2}(?:\.\d+)?[+-]\d{2}(?::\d{2}){0,2}")

(def ^:private endpoint-timetz-pattern
  "A TIMETZ value as the endpoint sends it: the UTC time in year 1. The date says which way converting to UTC wrapped
  past midnight. `12:34:56+05` arrives as `0001-01-01 07:34:56Z`, `20:00:00-05` as `0001-01-02 01:00:00Z`, and
  `00:00:00+15:59` as `0001-12-31 08:01:00Z BC`."
  #"0001-(?:01-0[12] (\d{2}:\d{2}:\d{2}(?:\.\d+)?)Z|12-31 (\d{2}:\d{2}:\d{2}(?:\.\d+)?)Z BC)")

;; The endpoint sends TIMETZ values in the format above, which pgjdbc can't parse. The inherited reader then falls back
;; to a generic parser and returns a year-1 ZonedDateTime. Read them as the UTC OffsetTime they represent instead. That
;; loses the original offset, but Metabase converts every OffsetTime to the results time zone before showing or exporting
;; it, so the output is the same as Postgres gives for the original value. Values in Postgres's format go to the
;; inherited reader, so this keeps working if the endpoint is fixed. Fail on any other format rather than guess.
(defmethod sql-jdbc.execute/read-column-thunk [:motherduck Types/TIME]
  [driver ^ResultSet rs ^ResultSetMetaData rsmeta ^Integer i]
  (let [parent-thunk ((get-method sql-jdbc.execute/read-column-thunk [:postgres Types/TIME]) driver rs rsmeta i)]
    (if-not (= "timetz" (.getColumnTypeName rsmeta i))
      parent-thunk
      (fn []
        (when-let [s (.getString rs i)]
          (if (re-matches postgres-timetz-pattern s)
            (parent-thunk)
            (if-let [[_ same-or-next-day previous-day] (re-matches endpoint-timetz-pattern s)]
              (OffsetTime/of (LocalTime/parse (or same-or-next-day previous-day)) ZoneOffset/UTC)
              (throw (ex-info (tru "Cannot read the TIMETZ value {0} in column {1}. Cast the column to VARCHAR to read it."
                                   (pr-str s) (.getColumnLabel rsmeta i))
                              {:value s, :column (.getColumnLabel rsmeta i)})))))))))

;; The endpoint sends floating-point infinities as `+Inf` and `-Inf`, which pgjdbc can't parse, so any result containing
;; one fails. Postgres sends `Infinity`, which it can. When pgjdbc fails, read exactly these two strings as the
;; infinities and rethrow on anything else. NaN already reads correctly.
(defn- endpoint-infinity [s]
  (case s
    "+Inf" Double/POSITIVE_INFINITY
    "-Inf" Double/NEGATIVE_INFINITY
    nil))

(defn- read-float-thunk
  "Wrap the `jdbc-type` reader inherited from Postgres to read the endpoint's infinities, made into the right type by
  `coerce`."
  [driver ^ResultSet rs rsmeta ^Integer i jdbc-type coerce]
  (let [parent-thunk ((get-method sql-jdbc.execute/read-column-thunk [:postgres jdbc-type]) driver rs rsmeta i)]
    (fn []
      (try
        (parent-thunk)
        (catch SQLException e
          (if-let [infinity (endpoint-infinity (.getString rs i))]
            (coerce infinity)
            (throw e)))))))

(defmethod sql-jdbc.execute/read-column-thunk [:motherduck Types/DOUBLE]
  [driver rs rsmeta i]
  (read-float-thunk driver rs rsmeta i Types/DOUBLE double))

(defmethod sql-jdbc.execute/read-column-thunk [:motherduck Types/REAL]
  [driver rs rsmeta i]
  (read-float-thunk driver rs rsmeta i Types/REAL unchecked-float))

(defn- parse-float-array
  "Parse the endpoint's text for a one-dimensional float array, such as `{+Inf,NULL,1.5}`, into a vector of `coerce`d
  elements. Return nil for anything else, including nested arrays."
  [s coerce]
  (when-let [[_ elements] (re-matches #"\{([^{}\"]*)\}" (str s))]
    (let [parsed (for [element (str/split elements #",")]
                   (if (= element "NULL")
                     ::null
                     (some-> (or (endpoint-infinity element) (parse-double element)) coerce)))]
      (when (perf/every? some? parsed)
        (perf/mapv #(when-not (= % ::null) %) parsed)))))

;; A float array containing an infinity fails the same way. Postgres returns it as a vector of floats.
(defmethod sql-jdbc.execute/read-column-thunk [:motherduck Types/ARRAY]
  [driver ^ResultSet rs ^ResultSetMetaData rsmeta ^Integer i]
  (let [parent-thunk ((get-method sql-jdbc.execute/read-column-thunk [:postgres Types/ARRAY]) driver rs rsmeta i)]
    (if-let [coerce ({"_float4" unchecked-float, "_float8" double} (.getColumnTypeName rsmeta i))]
      (fn []
        (try
          (parent-thunk)
          (catch SQLException e
            (or (parse-float-array (.getString rs i) coerce)
                (throw e)))))
      parent-thunk)))

;; The endpoint sends DuckDB-only types as JDBC DISTINCT, which the inherited reader returns as the endpoint's text.
;; Parse TIMESTAMP_NS text to keep it a timestamp, reading infinities the way pgjdbc reads them for TIMESTAMP.
(defn- parse-timestamp-ns [^String s]
  (case s
    "infinity"  LocalDateTime/MAX
    "-infinity" LocalDateTime/MIN
    (LocalDateTime/parse (str/replace s " " "T"))))

(defmethod sql-jdbc.execute/read-column-thunk [:motherduck Types/DISTINCT]
  [driver ^ResultSet rs ^ResultSetMetaData rsmeta ^Integer i]
  (let [parent-thunk ((get-method sql-jdbc.execute/read-column-thunk :postgres) driver rs rsmeta i)]
    (if (= "duckdb_timestamp_ns" (.getColumnTypeName rsmeta i))
      (fn []
        (some-> (.getString rs i) parse-timestamp-ns))
      parent-thunk)))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                          Driver-managed table DDL                                              |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- connection-spec
  "The pooled connection spec for `db-id`, as the inherited `:sql-jdbc` DDL methods use it."
  [db-id]
  (sql-jdbc.conn/db->pooled-connection-spec (driver.u/lib-database db-id)))

(defn- execute-ddl!
  "Run `sqls` in order on `db-id`, in one transaction. DDL is transactional on MotherDuck's Postgres endpoint."
  [db-id sqls]
  (jdbc/with-db-transaction [conn (connection-spec db-id)]
    (doseq [sql sqls]
      (jdbc/execute! conn sql))))

(defn- schema+table
  "Split a `schema.table` string or a `:schema/table` keyword into `[schema table]`. `schema` is nil when absent."
  [table-name]
  (let [kw (keyword table-name)]
    (if-let [schema (namespace kw)]
      [schema (name kw)]
      (let [[a b] (str/split (name kw) #"\." 2)]
        (if b
          [a b]
          [nil a])))))

(defn- pk-sequence-name
  "The quoted, schema-qualified name of the sequence that feeds `column` of `table-name`: `schema.table_column_seq`.
  The test data loader names its sequences the same way."
  [driver table-name column]
  (let [[schema table] (schema+table table-name)
        sequence       (str table "_" (name column) "_seq")]
    (if schema
      (sql.u/quote-name driver :table schema sequence)
      (sql.u/quote-name driver :table sequence))))

(defn- owned-sequences
  "The sequences `create-table!` made for `table-name`: those a column of the table defaults to, named as
  [[pk-sequence-name]] names them. A sequence with another name belongs to someone else."
  [driver conn table-name]
  (let [[schema table] (schema+table table-name)
        sql            (str "SELECT column_name, column_default FROM duckdb_columns()"
                            " WHERE database_name = current_database()"
                            " AND schema_name = " (if schema "?" "current_schema()")
                            " AND table_name = ? AND column_default LIKE 'nextval(%'")
        params         (if schema
                         [schema table]
                         [table])]
    (into []
          (keep (fn [{:keys [column_name column_default]}]
                  (let [sequence (pk-sequence-name driver table-name column_name)]
                    (when (str/includes? column_default sequence)
                      sequence))))
          (jdbc/query conn (into [sql] params)))))

;; Drop the sequences the table's key columns were fed from as well, since DROP TABLE leaves them behind. They go
;; after the table, not with CASCADE: a cascading DROP SEQUENCE drops the table that depends on it.
(defmethod driver/drop-table! :motherduck
  [driver db-id table-name]
  (let [[drop-table-sql] (sql/format {:drop-table [:if-exists (sql-jdbc.quoting/dot-qualified table-name)]}
                                     :quoted  true
                                     :dialect (sql.qp/quote-style driver))]
    (jdbc/with-db-transaction [conn (connection-spec db-id)]
      (let [sequences (owned-sequences driver conn table-name)]
        (jdbc/execute! conn drop-table-sql)
        (doseq [sequence sequences]
          (jdbc/execute! conn (str "DROP SEQUENCE IF EXISTS " sequence)))))))

;; The endpoint does not support Postgres COPY FROM STDIN. Use SQL-JDBC's batched INSERTs.
(defmethod driver/insert-into! :motherduck
  [driver db-id table-name column-names values]
  ((get-method driver/insert-into! :sql-jdbc) driver db-id table-name column-names values))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                    Uploads                                                     |
;;; +----------------------------------------------------------------------------------------------------------------+

(def ^:private auto-incrementing-pk-type
  "The column type an upload's auto-incrementing primary key gets from `upload-type->database-type`. DuckDB has no
  `BIGSERIAL`, and MotherDuck's Postgres endpoint doesn't implement `GENERATED ... AS IDENTITY`, so `create-table!`
  turns the column into a `BIGINT` that defaults to a sequence of its own, as MotherDuck recommends."
  [::auto-incrementing-pk])

(defmethod driver/upload-type->database-type :motherduck
  [driver upload-type]
  (case upload-type
    :metabase.upload/auto-incrementing-int-pk auto-incrementing-pk-type
    ;; Postgres's `float` is `double precision`; through MotherDuck's Postgres endpoint it's DuckDB's 4-byte FLOAT.
    :metabase.upload/float                    [:double-precision]
    ;; DuckDB's VARCHAR(255) is plain VARCHAR; the length isn't enforced. Say so, rather than promise a limit that
    ;; an upload longer than 255 characters would show to be hollow.
    :metabase.upload/varchar-255              [:text]
    ((get-method driver/upload-type->database-type :postgres) driver upload-type)))

(defn- with-pk-sequences
  "Replace each [[auto-incrementing-pk-type]] column of `column-definitions` with a `BIGINT` that defaults to a
  sequence named for it. Returns `[sequence-names column-definitions]`, the latter as ordered pairs."
  [driver table-name column-definitions]
  (let [*sequences  (volatile! (transient []))
        coltype-for (fn [column]
                      (let [seq-name (pk-sequence-name driver table-name column)]
                        (vswap! *sequences conj! seq-name)
                        (str "BIGINT DEFAULT nextval('" (str/replace seq-name "'" "''") "')")))
        columns     (perf/mapv (fn [[column type]]
                                 (if (= type auto-incrementing-pk-type)
                                   [column (coltype-for column)]
                                   [column type]))
                               column-definitions)]
    [(persistent! @*sequences)
     columns]))

(defn- drop-sequences!
  "Drop `sequences` after `create-table!` failed to make the table that would use them. A failure to drop them is
  added to `e` as suppressed, so `e` stays the error the caller sees."
  [db-id sequences ^Throwable e]
  (try
    (execute-ddl! db-id (map #(str "DROP SEQUENCE IF EXISTS " %) sequences))
    (catch Throwable drop-error
      (.addSuppressed e drop-error))))

;; The sequences are made in a transaction of their own, before the table, since the inherited method opens its own
;; transaction for the table. If the table can't be made, drop them again rather than leave them behind: upload
;; table names carry a timestamp, so nothing retries under the same name.
(defmethod driver/create-table! :motherduck
  [driver db-id table-name column-definitions & {:as opts}]
  (let [[sequences column-definitions] (with-pk-sequences driver table-name column-definitions)
        create-table!                  (get-method driver/create-table! :sql-jdbc)]
    (when (seq sequences)
      (execute-ddl! db-id (map #(str "CREATE SEQUENCE " %) sequences)))
    (try
      (apply create-table! driver db-id table-name column-definitions (mapcat identity opts))
      (catch Throwable e
        (when (seq sequences)
          (drop-sequences! db-id sequences e))
        (throw e)))))

;; MotherDuck's Postgres endpoint takes one ALTER command per statement, so the inherited methods, which put every
;; column in one statement, fail for two or more columns.
(defmethod driver/add-columns! :motherduck
  ;; No `:primary-key`: uploads only add a key column for drivers whose `create-auto-pk-with-append-csv?` is true,
  ;; which is for tables made before 0.49. MotherDuck inherits `false`.
  [driver db-id table-name column-definitions & _opts]
  (->> column-definitions
       (perf/mapv (fn [[column type]]
                    (-> {:alter-table (sql-jdbc.quoting/dot-qualified table-name)
                         :add-column  [(into [(sql-jdbc.quoting/quote-identifier column)]
                                             (if (string? type)
                                               [[:raw type]]
                                               type))]}
                        (sql/format :quoted  true
                                    :dialect (sql.qp/quote-style driver))
                        first)))
       (sql-jdbc.quoting/with-quoting driver)
       (execute-ddl! db-id)))

(defmethod driver/alter-table-columns! :motherduck
  [driver db-id table-name column-definitions & opts]
  (->> column-definitions
       (perf/mapv (fn [[column type]]
                    (apply sql-jdbc.sync/alter-table-columns-sql driver table-name {column type} opts)))
       (execute-ddl! db-id)))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                     Stage 1B Zero-Data-Scan Engine Internals                                   |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- parse-duckdb-enum-labels
  [raw]
  (cond
    (sequential? raw)
    (into [] (map str) raw)

    (instance? java.sql.Array raw)
    (into [] (map str) (.getArray ^java.sql.Array raw))

    (and (string? raw) (str/starts-with? (str/trim raw) "[") (str/ends-with? (str/trim raw) "]"))
    (let [inner (subs (str/trim raw) 1 (dec (count (str/trim raw))))]
      (if (str/blank? inner)
        []
        (->> (str/split inner #",\s*")
             (map #(-> % str/trim (str/replace #"^'+|'+$" "") (str/replace "''" "'")))
             vec)))

    (and (string? raw) (str/starts-with? (str/trim raw) "{"))
    (metabase.driver.postgres/parse-pg-array-literal (str/trim raw) "S")

    :else nil))

(defn motherduck-columns-and-enums->entries
  "Pure helper converting DuckDB `duckdb_columns()` and `duckdb_types()` rows into Stage 1B column stats entries."
  [col-rows enum-type-rows]
  (let [enums-by-type (into {}
                            (keep (fn [{:keys [schema_name type_name labels]}]
                                    (let [parsed (parse-duckdb-enum-labels labels)]
                                      (when (and (not (str/blank? type_name)) (seq parsed))
                                        [[schema_name type_name] parsed]))))
                            enum-type-rows)
        enums-by-bare (into {}
                            (keep (fn [[[_ tname] parsed]]
                                    [tname parsed]))
                            enums-by-type)]
    (->> col-rows
         (keep (fn [{:keys [schema_name table_name column_name data_type column_default]}]
                 (when (and (not (str/blank? table_name)) (not (str/blank? column_name)))
                   (let [inline-enum (when (and (string? data_type)
                                                (re-find #"(?i)^ENUM\s*\(" (str/trim data_type)))
                                       (let [inner (second (re-find #"(?is)^ENUM\s*\((.*)\)$" (str/trim data_type)))]
                                         (when-not (str/blank? inner)
                                           (->> (re-seq #"'(?:''|[^'])*'" inner)
                                                (map #(-> % (subs 1 (dec (count %))) (str/replace "''" "'")))
                                                vec))))
                         enum-vals   (or (not-empty inline-enum)
                                         (get enums-by-type [schema_name data_type])
                                         (get enums-by-bare data_type))
                         default-exp (not-empty (some-> column_default str str/trim))]
                     (when (or (seq enum-vals) default-exp)
                       (cond-> {:table-schema (not-empty schema_name)
                                :table-name   table_name
                                :column-name  column_name}
                         (seq enum-vals) (assoc :native-enum-values (vec enum-vals))
                         default-exp     (assoc :default-expression default-exp)))))))
         vec)))

(defmethod driver/describe-column-stats :motherduck
  [driver database & {:keys [schema-names table-names]}]
  (let [schema-allow (when (seq (remove nil? schema-names)) (set (remove nil? schema-names)))
        table-allow  (when (seq (remove nil? table-names)) (set (remove nil? table-names)))]
    (sql-jdbc.execute/do-with-connection-with-options
     driver database nil
     (fn [^Connection conn]
       (let [cols  (driver.s/collect-capability
                    "duckdb_columns"
                    #(jdbc/query
                      {:connection conn}
                      [(str "SELECT schema_name, table_name, column_name, data_type, column_default"
                            " FROM duckdb_columns()"
                            " WHERE database_name = current_database()")]))
             enums (driver.s/collect-capability
                    "duckdb_types"
                    #(jdbc/query
                      {:connection conn}
                      [(str "SELECT schema_name, type_name, labels"
                            " FROM duckdb_types()"
                            " WHERE database_name = current_database() AND logical_type = 'ENUM'")]))
             filtered-cols (filter (fn [{:keys [schema_name table_name]}]
                                     (and (or (nil? schema-allow) (contains? schema-allow schema_name))
                                          (or (nil? table-allow) (contains? table-allow table_name))))
                                   (:rows cols))]
         {:capabilities {"column_defaults" (:capability cols)
                         "native_enums"    (:capability enums)}
          :columns      (motherduck-columns-and-enums->entries filtered-cols (:rows enums))})))))

;; Override inherited :postgres usage and governance hooks so MotherDuck/DuckDB does not query pg_stat_user_tables or
;; pg_policy compatibility views.
(defmethod driver/describe-usage-and-lineage :motherduck
  [_driver _database & _options]
  {:capabilities {"table_usage" {:status "unsupported"}}
   :tables       []})

(defmethod driver/describe-governance :motherduck
  [_driver _database & _options]
  {:capabilities {"row_access_policies" {:status "unsupported"}}
   :tables       []
   :columns      []})

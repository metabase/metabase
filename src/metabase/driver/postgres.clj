(ns metabase.driver.postgres
  "Database driver for PostgreSQL databases. Builds on top of the SQL JDBC driver, which implements most functionality
  for JDBC-based drivers."
  (:refer-clojure :exclude [some select-keys mapv not-empty])
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.set :as set]
   [clojure.string :as str]
   [honey.sql :as sql]
   [honey.sql.helpers :as sql.helpers]
   [honey.sql.pg-ops :as sql.pg-ops]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase.driver :as driver]
   [metabase.driver-api.core :as driver-api]
   [metabase.driver.common :as driver.common]
   [metabase.driver.connection :as driver.conn]
   [metabase.driver.postgres.actions :as postgres.actions]
   [metabase.driver.postgres.ddl :as postgres.ddl]
   [metabase.driver.sql :as driver.sql]
   [metabase.driver.sql-jdbc :as sql-jdbc]
   [metabase.driver.sql-jdbc.common :as sql-jdbc.common]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.driver.sql-jdbc.quoting :as sql-jdbc.quoting :refer [quote-columns quote-identifier with-quoting]]
   [metabase.driver.sql-jdbc.sync :as sql-jdbc.sync]
   [metabase.driver.sql-jdbc.sync.describe-database :as sql-jdbc.describe-database]
   [metabase.driver.sql.query-processor :as sql.qp]
   [metabase.driver.sql.query-processor.like-escape-char-built-in :as like-escape-char-built-in]
   [metabase.driver.sql.query-processor.util :as sql.qp.u]
   [metabase.driver.sql.util :as sql.u]
   [metabase.driver.sync :as driver.s]
   [metabase.driver.util :as driver.u]
   [metabase.util :as u]
   [metabase.util.date-2 :as u.date]
   [metabase.util.honey-sql-2 :as h2x]
   [metabase.util.i18n :refer [deferred-tru trs tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.match :as match]
   [metabase.util.memoize :as memoize]
   [metabase.util.performance :refer [mapv not-empty select-keys some]]
   [next.jdbc :as next.jdbc]
   [taoensso.nippy :as nippy])
  (:import
   (java.io DataInput DataOutput StringReader)
   (java.sql Array Connection ResultSet ResultSetMetaData Types)
   (java.time LocalDateTime OffsetDateTime OffsetTime)
   (org.apache.commons.codec.binary Hex)
   (org.postgresql PGConnection)
   (org.postgresql.copy CopyManager)
   (org.postgresql.jdbc AutoSave PgConnection)
   (org.postgresql.util PGobject)))

(set! *warn-on-reflection* true)

(comment
  ;; method impls live in these namespaces.
  postgres.actions/keep-me
  postgres.ddl/keep-me
  sql.pg-ops/keep-me)

;; Inherit from `::like-escape-char-built-in/like-escape-char-built-in` because Postgres's
;; default `LIKE` escape character is already `\`, so an explicit `ESCAPE '\'` clause is
;; redundant *and* the literal `'\'` is unparseable by the PG JDBC driver when the server has
;; `standard_conforming_strings = off` (#73721).
(driver/register! :postgres, :parent #{:sql-jdbc ::like-escape-char-built-in/like-escape-char-built-in})

(defmethod driver/host-carrying-parameters :postgres [_driver] ["host" "PGHOST"])

(defmethod driver/non-host-parameters :postgres
  [_driver]
  ["assumeMinServerVersion" "hostRecheckSeconds" "loadBalanceHosts" "logServerErrorDetail" "tcpNoDelay"
   "targetServerType" "localSocketAddress" "kerberosServerName" "sslhostnameverifier"])

(defmethod driver/disallowed-connection-parameters :postgres
  [driver]
  (into ((get-method driver/disallowed-connection-parameters :sql-jdbc) driver)
        [;; Instantiates an arbitrary class
         "authenticationPluginClassName"
         ;; Instantiates an arbitrary class
         "connectExecutor"
         ;; `datatype.<type>` loads the class it names, and instantiates it when a column of that type is read
         "datatype"]))

(defmethod driver/display-name :postgres [_] "PostgreSQL")

;; Features that are supported by Postgres and all of its child drivers like Redshift
(doseq [[feature supported?] {:atomic-renames                 true
                              :connection-impersonation       true
                              :convert-timezone               true
                              :database-routing               true
                              :datetime-diff                  true
                              :describe-default-expr          true
                              :describe-fields                true
                              :describe-indexes               true
                              :describe-is-generated          true
                              :describe-is-nullable           true
                              :expression-literals            true
                              :expressions/date               true
                              :expressions/float              true
                              :expressions/integer            true
                              :expressions/text               true
                              :identifiers-with-spaces        true
                              :index/fetch                    true
                              :index/standalone-create        true
                              :metadata/table-existence-check true
                              :native-pivot-tables            true
                              :now                            true
                              :percentile-aggregations/discrete true
                              :persist-models                 true
                              :rename                         true
                              :schemas                        true
                              :split-part                     true
                              :stage-ctes                     true
                              :transforms/index-ddl           true
                              :transforms/python              true
                              :transforms/table               true
                              :transforms/testing             true
                              :uploads                        true
                              :uuid-type                      true
                              :workspace                      true}]
  (defmethod driver/database-supports? [:postgres feature] [_driver _feature _db] supported?))

(defmethod driver/database-supports? [:postgres :nested-field-columns]
  [_driver _feat db]
  (driver.common/json-unfolding-default db))

;; Features that are supported by postgres only
(doseq [feature [:actions
                 :actions/custom
                 :actions/data-editing
                 :table-privileges
                 ;; Index sync is turned off across the application as it is not used ATM.
                 #_:index-info
                 :database-replication
                 :stage-ctes/nest-single-row-aggregation]]
  (defmethod driver/database-supports? [:postgres feature]
    [driver _feat _db]
    (= driver :postgres)))

(defmethod driver/escape-entity-name-for-metadata :postgres [_driver entity-name]
  (when entity-name
    ;; these entities names are used as a pattern for LIKE queries in jdbc
    ;; so we need to double escape it, first for java, then for sql
    (str/replace entity-name "\\" "\\\\")))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                             metabase.driver impls                                              |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- quote-schema [s] (sql.u/quote-name :postgres :schema s))
(defn- quote-field  [s] (sql.u/quote-name :postgres :field s))
(defn- quote-table  [s] (sql.u/quote-name :postgres :table s))

(defmethod driver/display-name :postgres [_] "PostgreSQL")

(defmethod driver/humanize-connection-error-message :postgres
  [_ messages]
  (let [message (first messages)]
    (condp re-matches message
      #"^FATAL: database \".*\" does not exist$"
      :database-name-incorrect

      #"^No suitable driver found for.*$"
      :invalid-hostname

      #"^Connection refused. Check that the hostname and port are correct and that the postmaster is accepting TCP/IP connections.$"
      :cannot-connect-check-host-and-port

      #"^FATAL: role \".*\" does not exist$"
      :username-incorrect

      #"^FATAL: password authentication failed for user.*$"
      :password-incorrect

      #"^FATAL: .*$" ; all other FATAL messages: strip off the 'FATAL' part, capitalize, and add a period
      (let [[_ message] (re-matches #"^FATAL: (.*$)" message)]
        (str (str/capitalize message) \.))

      message)))

(defmethod driver/db-default-timezone :postgres
  [driver database]
  (sql-jdbc.execute/do-with-connection-with-options
   driver database nil
   (fn [^java.sql.Connection conn]
     (with-open [stmt (.prepareStatement conn "show timezone;")
                 rset (.executeQuery stmt)]
       (when (.next rset)
         (.getString rset 1))))))

(defmethod driver/connection-properties :postgres
  [_]
  (->>
   [{:type :group
     :container-style ["grid" "3fr 1fr"]
     :fields [driver.common/default-host-details
              (assoc driver.common/default-port-details :placeholder 5432)]}
    driver.common/default-dbname-details
    driver.common/default-user-details
    (driver.common/auth-provider-options)
    (assoc driver.common/default-password-details
           :visible-if {"use-auth-provider" false})
    driver.common/cloud-ip-address-info
    {:name "schema-filters"
     :type :schema-filters
     :display-name "Schemas"
     :visible-if {"destination-database" false}}
    {:type :group
     :container-style ["component" "backdrop"]
     :fields [driver.common/default-ssl-details
              {:name         "ssl-mode"
               :display-name (trs "SSL Mode")
               :type         :select
               :options [{:name  "allow"
                          :value "allow"}
                         {:name  "prefer"
                          :value "prefer"}
                         {:name  "require"
                          :value "require"}
                         {:name  "verify-ca"
                          :value "verify-ca"}
                         {:name  "verify-full"
                          :value "verify-full"}]
               :default "require"
               :visible-if {"ssl" true}}
              {:name         "ssl-root-cert"
               :display-name (trs "SSL Root Certificate (PEM)")
               :type         :secret
               :secret-kind  :pem-cert
               ;; only need to specify the root CA if we are doing one of the verify modes
               :visible-if   {"ssl-mode" ["verify-ca" "verify-full"]}}
              {:name         "ssl-use-client-auth"
               :display-name (trs "Authenticate client certificate?")
               :type         :boolean
               ;; TODO: does this somehow depend on any of the ssl-mode vals?  it seems not (and is in fact orthogonal)
               :visible-if   {"ssl" true}}
              {:name         "ssl-client-cert"
               :display-name (trs "SSL Client Certificate (PEM)")
               :type         :secret
               :secret-kind  :pem-cert
               :visible-if   {"ssl-use-client-auth" true}}
              {:name         "ssl-key"
               :display-name (trs "SSL Client Key (PKCS-8/DER)")
               :type         :secret
               ;; since this can be either PKCS-8 or PKCS-12, we can't model it as a :keystore
               :secret-kind  :binary-blob
               :visible-if   {"ssl-use-client-auth" true}}
              {:name         "ssl-key-password"
               :display-name (trs "SSL Client Key Password")
               :type         :secret
               :secret-kind  :password
               :visible-if   {"ssl-use-client-auth" true}}
              driver.common/ssh-tunnel-preferences]}
    driver.common/advanced-options-start
    driver.common/json-unfolding
    (assoc driver.common/additional-options
           :placeholder "prepareThreshold=0")
    driver.common/default-advanced-options]
   (into [] (mapcat u/one-or-many))))

(defmethod driver/db-start-of-week :postgres
  [_]
  :monday)

(defn- get-typenames [{:keys [nspname typname]}]
  (cond-> [typname]
    (not= nspname "public") (conj (format "\"%s\".\"%s\"" nspname typname))))

(defn- enum-types
  [database]
  (into #{}
        (mapcat get-typenames)
        (jdbc/query (sql-jdbc.conn/db->pooled-connection-spec database)
                    [(str "SELECT nspname, typname "
                          "FROM pg_type t JOIN pg_namespace n ON n.oid = t.typnamespace "
                          "WHERE t.oid IN (SELECT DISTINCT enumtypid FROM pg_enum e)")])))

(defn- get-tables-sql
  [schemas table-names]
  ;; Ref: https://github.com/davecramer/pgjdbc/blob/a714bfd/pgjdbc/src/main/java/org/postgresql/jdbc/PgDatabaseMetaData.java#L1272
  (sql/format
   (cond->  {:select    [[:n.nspname :schema]
                         [:c.relname :name]
                         [[:case-expr :c.relkind
                           [:inline "r"] [:inline "TABLE"]
                           [:inline "p"] [:inline "PARTITIONED TABLE"]
                           [:inline "v"] [:inline "VIEW"]
                           [:inline "f"] [:inline "FOREIGN TABLE"]
                           [:inline "m"] [:inline "MATERIALIZED VIEW"]
                           :else nil]
                          :type]
                         [:d.description :description]
                         ;; In many cases tables will yield 0 as they have not been analyzed (recently).
                         ;; if they actually have 0 rows, showing they have 0 is mostly uninteresting.
                         ;; so we 'hide' 0, as on balance it seems to cause _less_ confusion.
                         ;; Also considered: analyze during sync, doing a bounded count or limited scan.
                         ;; we might change our mind on this when we explore estimates with more drivers.
                         [[:nullif :stat.n_live_tup 0] :estimated_row_count]]
             :from      [[:pg_catalog.pg_class :c]]
             :join      [[:pg_catalog.pg_namespace :n]   [:= :c.relnamespace :n.oid]]
             :left-join [[:pg_catalog.pg_description :d] [:and [:= :c.oid :d.objoid] [:= :d.objsubid 0] [:= :d.classoid [:raw "'pg_class'::regclass"]]]
                         [:pg_stat_user_tables :stat]    [:and [:= :n.nspname :stat.schemaname] [:= :c.relname :stat.relname]]]
             :where     [:and [:= :c.relnamespace :n.oid]
                         ;; filter out system tables
                         [(keyword "!~") :n.nspname "^pg_"] [:<> :n.nspname "information_schema"]
                         ;; only get tables of type: TABLE, PARTITIONED TABLE, VIEW, FOREIGN TABLE, MATERIALIZED VIEW
                         [:raw "c.relkind in ('r', 'p', 'v', 'f', 'm')"]]
             :order-by  [:type :schema :name]}
     (seq schemas)
     (sql.helpers/where [:in :n.nspname schemas])

     (seq table-names)
     (sql.helpers/where [:in :c.relname table-names]))
   {:dialect :ansi}))

(defn- get-tables
  ;; have it as its own method for ease of testing
  [database schemas tables]
  (sql-jdbc.execute/reducible-query database (get-tables-sql schemas tables)))

(defn- enrich-postgres-tables
  [^Connection conn syncable-schemas tables]
  (if (or (empty? tables) (empty? syncable-schemas))
    tables
    (let [placeholders (str/join ", " (repeat (count syncable-schemas) "?"))
          sql-str      (str "SELECT n.nspname AS schema,"
                            " c.relname AS name,"
                            " COALESCE(pv.definition, pmv.definition) AS view_definition,"
                            " CASE WHEN c.relkind IN ('r', 'p', 'm') THEN pg_catalog.pg_total_relation_size(c.oid) END AS estimated_bytes,"
                            " CASE WHEN c.relkind = 'p' THEN pg_catalog.pg_get_partkeydef(c.oid) END AS partition_by"
                            " FROM pg_catalog.pg_class c"
                            " JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace"
                            " LEFT JOIN pg_catalog.pg_views pv ON pv.schemaname = n.nspname AND pv.viewname = c.relname"
                            " LEFT JOIN pg_catalog.pg_matviews pmv ON pmv.schemaname = n.nspname AND pmv.matviewname = c.relname"
                            " WHERE c.relkind IN ('r', 'p', 'v', 'f', 'm')"
                            " AND n.nspname IN (" placeholders ")")
          extra-by-key (try
                         (into {}
                               (map (fn [{:keys [schema name view_definition estimated_bytes partition_by]}]
                                      [[schema name]
                                       (cond-> {}
                                         (not (str/blank? view_definition)) (assoc :view_definition (str/trim view_definition))
                                         (some? estimated_bytes)            (assoc :estimated_bytes (long estimated_bytes))
                                         (not (str/blank? partition_by))    (assoc :partition_by partition_by))]))
                               (jdbc/query {:connection conn} (into [sql-str] syncable-schemas)))
                         (catch Throwable e
                           (log/debugf e "Optional Postgres Stage 1A table catalog enrichment skipped: %s" (ex-message e))
                           {}))]
      (mapv (fn [{:keys [schema name] :as table}]
              (merge table (get extra-by-key [schema name])))
            tables))))

(defn- describe-syncable-tables
  [{driver :engine :as database}]
  (reify clojure.lang.IReduceInit
    (reduce [_ rf init]
      (driver/do-with-resilient-connection
       driver
       database
       (fn [driver database]
         (sql-jdbc.execute/do-with-connection-with-options
          driver
          database
          nil
          (fn [^Connection conn]
            (reduce
             rf
             init
             (when-let [syncable-schemas (seq (driver/syncable-schemas driver database))]
               (let [have-privilege-fn (sql-jdbc.describe-database/have-privilege-fn driver conn)
                     active            (into []
                                             (comp (filter #(have-privilege-fn % :select))
                                                   (map (fn [table]
                                                          (-> table
                                                              driver.s/with-normalized-table-type
                                                              (assoc :is_writable (have-privilege-fn table :write))))))
                                             ;; read the listing in full first: the privilege probes run only after its result set closes
                                             (into [] (get-tables {:engine driver :connection conn} syncable-schemas nil)))]
                 (enrich-postgres-tables conn syncable-schemas active)))))))))))

(defmethod driver/describe-database* :postgres
  [_driver database]
  {:tables (describe-syncable-tables database)})

(defn- nullable-in
  "Build a HoneySQL clause that handles nil values in `xs` correctly.
  SQL `IN (NULL)` never matches NULL rows, so when `xs` contains nil we need an explicit `IS NULL` check."
  [column xs]
  (when xs
    (let [non-nil (seq (remove nil? xs))
          has-nil? (some nil? xs)]
      (cond
        (and non-nil has-nil?) [:or [:in column non-nil] [:= column nil]]
        non-nil                [:in column non-nil]
        has-nil?               [:= column nil]))))

(defmethod sql-jdbc.sync/describe-fields-sql :postgres
  ;; The implementation is based on `getColumns` in https://github.com/pgjdbc/pgjdbc/blob/fcc13e70e6b6bb64b848df4b4ba6b3566b5e95a3/pgjdbc/src/main/java/org/postgresql/jdbc/PgDatabaseMetaData.java
  [driver & {:keys [schema-names table-names]}]
  (sql/format
   {:union-all
    [{:select [[:c.column_name :name]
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
               [[:col_description
                 [:cast [:cast [:format [:inline "%I.%I"] [:cast :c.table_schema :text] [:cast :c.table_name :text]] :regclass] :oid]
                 :c.ordinal_position]
                :field-comment]
               [[:and
                 [:or [:= :column_default nil] [:= [:lower :column_default] [:inline "null"]]]
                 [:= :is_nullable [:inline "NO"]]
                 ;;_ IS_AUTOINCREMENT from: https://github.com/pgjdbc/pgjdbc/blob/fcc13e70e6b6bb64b848df4b4ba6b3566b5e95a3/pgjdbc/src/main/java/org/postgresql/jdbc/PgDatabaseMetaData.java#L1852-L1856
                 [:not [:or
                        [:and [:!= :column_default nil] [:like :column_default [:inline "%nextval(%"]]]
                        [:!= :is_identity [:inline "NO"]]]]]
                :database-required]
               [:column_default :database-default]
               [[:or
                 [:and [:!= :column_default nil] [:like :column_default [:inline "%nextval(%"]]]
                 [:!= :is_identity [:inline "NO"]]]
                :database-is-auto-increment]
               [[:= :is_generated "ALWAYS"]
                :database-is-generated]
               [[:= :is_nullable [:inline "YES"]]
                :database-is-nullable]]
      :from [[:information_schema.columns :c]]
      :left-join [[{:select [:tc.table_schema
                             :tc.table_name
                             :kc.column_name]
                    :from [[:information_schema.table_constraints :tc]]
                    :join [[:information_schema.key_column_usage :kc]
                           [:and
                            [:= :tc.constraint_name :kc.constraint_name]
                            [:= :tc.table_schema :kc.table_schema]
                            [:= :tc.table_name :kc.table_name]]]
                    :where [:= :tc.constraint_type [:inline "PRIMARY KEY"]]}
                   :pk]
                  [:and
                   [:= :c.table_schema :pk.table_schema]
                   [:= :c.table_name :pk.table_name]
                   [:= :c.column_name :pk.column_name]]]
      :where [:and
              [:raw "c.table_schema !~ '^information_schema|catalog_history|pg_'"]
              (nullable-in :c.table_schema schema-names)
              (when table-names [:in :c.table_name table-names])]}
     {:select [[:pa.attname :name]
               [[:case
                 [:in :ptn.nspname [[:inline "public"] [:inline "pg_catalog"]]]
                 [:format [:inline "%s"] :pt.typname]
                 :else
                 [:format [:inline "\"%s\".\"%s\""] :ptn.nspname :pt.typname]]
                :database-type]
               [[:- :pa.attnum [:inline 1]] :database-position]
               [:pn.nspname :table-schema]
               [:pc.relname :table-name]
               [false :pk?]
               [[:col_description :pc.oid :pa.attnum] :field-comment]
               [false :database-required]
               [nil   :database-default]
               [false :database-is-auto-increment]
               [false :database-is-generated]
               [false :database-is-nullable]]
      :from [[:pg_catalog.pg_class :pc]]
      :join [[:pg_catalog.pg_namespace :pn] [:= :pn.oid :pc.relnamespace]
             [:pg_catalog.pg_attribute :pa] [:= :pa.attrelid :pc.oid]
             [:pg_catalog.pg_type :pt] [:= :pt.oid :pa.atttypid]
             [:pg_catalog.pg_namespace :ptn] [:= :ptn.oid :pt.typnamespace]]
      :where [:and
              [:= :pc.relkind [:inline "m"]]
              [:>= :pa.attnum [:inline 1]]
              (nullable-in :pn.nspname schema-names)
              (when table-names [:in :pc.relname table-names])]}]
    :order-by [:table-schema :table-name :database-position]}
   :dialect (sql.qp/quote-style driver)))

(defmethod sql-jdbc.sync/describe-fks-sql :postgres
  [driver & {:keys [schema-names table-names]}]
  (sql/format {:select (vec
                        {:fk_ns.nspname       "fk-table-schema"
                         :fk_table.relname    "fk-table-name"
                         :fk_column.attname   "fk-column-name"
                         :pk_ns.nspname       "pk-table-schema"
                         :pk_table.relname    "pk-table-name"
                         :pk_column.attname   "pk-column-name"})
               :from   [[:pg_constraint :c]]
               :join   [[:pg_class     :fk_table]  [:= :c.conrelid :fk_table.oid]
                        [:pg_namespace :fk_ns]     [:= :c.connamespace :fk_ns.oid]
                        [:pg_attribute :fk_column] [:= :c.conrelid :fk_column.attrelid]
                        [:pg_class     :pk_table]  [:= :c.confrelid :pk_table.oid]
                        [:pg_namespace :pk_ns]     [:= :pk_table.relnamespace :pk_ns.oid]
                        [:pg_attribute :pk_column] [:= :c.confrelid :pk_column.attrelid]]
               :where  [:and
                        [:raw "fk_ns.nspname !~ '^information_schema|catalog_history|pg_'"]
                        [:= :c.contype [:raw "'f'::char"]]
                        [:= :fk_column.attnum [:raw "ANY(c.conkey)"]]
                        [:= :pk_column.attnum [:raw "ANY(c.confkey)"]]
                        (when table-names [:in :fk_table.relname table-names])
                        (when schema-names [:in :fk_ns.nspname schema-names])]
               :order-by [:fk-table-schema :fk-table-name]}
              :dialect (sql.qp/quote-style driver)))

(defn- split-unit-sep
  [s]
  (if (str/blank? s)
    []
    (str/split s #"\u001f")))

(defn postgres-constraint-rows->entries
  "Convert `pg_constraint` query rows into `:metabase.sync.schema/table-constraint-entry` maps."
  [rows]
  (into []
        (keep (fn [{:keys [table_schema table_name name contype convalidated
                           columns_str target_schema target_table target_columns_str check_clause]}]
                (let [cols  (split-unit-sep columns_str)
                      tcols (split-unit-sep target_columns_str)]
                  (case contype
                    "p" (when (seq cols)
                          {:table-schema    table_schema
                           :table-name      table_name
                           :name            name
                           :constraint-type "primary_key"
                           :columns         cols
                           :is-enforced     true})
                    "u" (when (seq cols)
                          {:table-schema    table_schema
                           :table-name      table_name
                           :name            name
                           :constraint-type "unique"
                           :columns         cols
                           :is-enforced     true})
                    "f" (when (and (seq cols) (seq tcols) (some? target_table))
                          {:table-schema    table_schema
                           :table-name      table_name
                           :name            name
                           :constraint-type "foreign_key"
                           :columns         cols
                           :target-schema   target_schema
                           :target-table    target_table
                           :target-columns  tcols
                           :is-enforced     true})
                    "c" (when-not (str/blank? check_clause)
                          {:table-schema    table_schema
                           :table-name      table_name
                           :name            name
                           :constraint-type "check"
                           :columns         cols
                           :check-clause    check_clause
                           :is-enforced     (boolean (if (nil? convalidated) true convalidated))})
                    nil))))
        rows))

(defmethod driver/describe-table-constraints :postgres
  [driver database & {:keys [schema-names table-names]}]
  (let [non-nil-schemas (seq (remove nil? schema-names))
        non-nil-tables  (seq (remove nil? table-names))]
    (if (or (and (some? schema-names) (empty? non-nil-schemas))
            (and (some? table-names) (empty? non-nil-tables)))
      []
      (sql-jdbc.execute/do-with-connection-with-options
       driver
       database
       nil
       (fn [^Connection conn]
         (try
           (let [schema-clause (when non-nil-schemas
                                 (str " AND ns.nspname IN (" (str/join ", " (repeat (count non-nil-schemas) "?")) ")"))
                 table-clause  (when non-nil-tables
                                 (str " AND rel.relname IN (" (str/join ", " (repeat (count non-nil-tables) "?")) ")"))
                 sql-str       (str "SELECT ns.nspname AS table_schema,"
                                    " rel.relname AS table_name,"
                                    " c.conname AS name,"
                                    " c.contype::text AS contype,"
                                    " c.convalidated AS convalidated,"
                                    " (SELECT COALESCE(string_agg(a.attname, chr(31) ORDER BY k.ord), '')"
                                    "    FROM unnest(c.conkey) WITH ORDINALITY AS k(attnum, ord)"
                                    "    JOIN pg_catalog.pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = k.attnum) AS columns_str,"
                                    " pk_ns.nspname AS target_schema,"
                                    " pk_rel.relname AS target_table,"
                                    " (SELECT COALESCE(string_agg(a.attname, chr(31) ORDER BY k.ord), '')"
                                    "    FROM unnest(c.confkey) WITH ORDINALITY AS k(attnum, ord)"
                                    "    JOIN pg_catalog.pg_attribute a ON a.attrelid = c.confrelid AND a.attnum = k.attnum) AS target_columns_str,"
                                    " CASE WHEN c.contype = 'c' THEN pg_catalog.pg_get_constraintdef(c.oid, true) END AS check_clause"
                                    " FROM pg_catalog.pg_constraint c"
                                    " JOIN pg_catalog.pg_class rel ON rel.oid = c.conrelid"
                                    " JOIN pg_catalog.pg_namespace ns ON ns.oid = rel.relnamespace"
                                    " LEFT JOIN pg_catalog.pg_class pk_rel ON pk_rel.oid = c.confrelid"
                                    " LEFT JOIN pg_catalog.pg_namespace pk_ns ON pk_ns.oid = pk_rel.relnamespace"
                                    " WHERE c.contype IN ('p', 'u', 'f', 'c')"
                                    "   AND ns.nspname !~ '^information_schema|catalog_history|pg_'"
                                    schema-clause
                                    table-clause
                                    " ORDER BY ns.nspname, rel.relname, c.conname")
                 params        (vec (concat non-nil-schemas non-nil-tables))]
             (postgres-constraint-rows->entries (jdbc/query {:connection conn} (into [sql-str] params))))
           (catch Throwable e
             (log/warnf e "Could not describe Postgres table constraints: %s" (ex-message e))
             nil)))))))

(defmethod sql-jdbc.sync/describe-indexes-sql :postgres
  [driver & {:keys [schema-names table-names]}]
  ;; From https://github.com/pgjdbc/pgjdbc/blob/master/pgjdbc/src/main/java/org/postgresql/jdbc/PgDatabaseMetaData.java#L2662
  (sql/format {:select [:tmp.table-schema
                        :tmp.table-name
                        [[:trim :!both [:inline "\""] :!from [:pg_catalog.pg_get_indexdef :tmp.ci_oid :tmp.pos false]] :field-name]]
               :from [[{:select [[:n.nspname :table-schema]
                                 [:ct.relname :table-name]
                                 [:ci.oid :ci_oid]
                                 [[:. [:composite [:information_schema._pg_expandarray :i.indkey]] :n] :pos]]
                        :from [[:pg_catalog.pg_class :ct]]
                        :join [[:pg_catalog.pg_namespace :n] [:= :ct.relnamespace :n.oid]
                               [:pg_catalog.pg_index :i] [:= :ct.oid :i.indrelid]
                               [:pg_catalog.pg_class :ci] [:= :ci.oid :i.indexrelid]]
                        :where [:and
                                ;; No filtered indexes
                                [:= [:pg_catalog.pg_get_expr :i.indpred :i.indrelid] nil]
                                [:raw "n.nspname !~ '^information_schema|catalog_history|pg_'"]
                                (when (seq schema-names) [:in :n.nspname schema-names])
                                (when (seq table-names) [:in :ct.relname table-names])]}
                       :tmp]]
               ;; The only column or the first column in a composite index
               :where [:= :tmp.pos 1]}
              :dialect (sql.qp/quote-style driver)))

;; Describe the Fields present in a `table`. This just hands off to the normal SQL driver implementation of the same
;; name, but first fetches database enum types so we have access to them.
(defmethod sql-jdbc.sync/describe-fields-pre-process-xf :postgres
  [_driver database & _args]
  (let [enums (enum-types database)]
    (map (fn [{:keys [database-type] :as col}]
           (cond-> col
             (contains? enums database-type)
             (assoc :base-type :type/PostgresEnum))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                           metabase.driver.sql impls                                            |
;;; +----------------------------------------------------------------------------------------------------------------+

(defmethod driver.sql/json-field-length :postgres
  [_ json-field-identifier]
  [:length [:cast json-field-identifier :text]])

(defmethod sql.qp/add-interval-honeysql-form :postgres
  [driver hsql-form amount unit]
  (h2x/add-interval-honeysql-form driver hsql-form amount unit))

(defmethod sql.qp/current-datetime-honeysql-form :postgres
  [driver]
  (h2x/current-datetime-honeysql-form driver))

(defmethod sql.qp/unix-timestamp->honeysql [:postgres :seconds]
  [_ _ expr]
  ;; without tagging the expression, other code will want to add a type
  (h2x/with-database-type-info [:to_timestamp expr] "timestamptz"))

(defmethod sql.qp/cast-temporal-string [:postgres :Coercion/YYYYMMDDHHMMSSString->Temporal]
  [_driver _coercion-strategy expr]
  (h2x/with-database-type-info [:to_timestamp expr (h2x/literal "YYYYMMDDHH24MISS")] "timestamptz"))

(defmethod sql.qp/cast-temporal-byte [:postgres :Coercion/YYYYMMDDHHMMSSBytes->Temporal]
  [driver _coercion-strategy expr]
  (sql.qp/cast-temporal-string driver :Coercion/YYYYMMDDHHMMSSString->Temporal
                               [:convert_from expr (h2x/literal "UTF8")]))

(defmethod sql.qp/cast-temporal-byte [:postgres :Coercion/ISO8601Bytes->Temporal]
  [driver _coercion-strategy expr]
  (sql.qp/cast-temporal-string driver :Coercion/ISO8601->DateTime
                               [:convert_from expr (h2x/literal "UTF8")]))

(defn- extract [unit expr]
  [::h2x/extract unit expr])

(defn- make-time [hour minute second]
  (h2x/with-database-type-info [:make_time hour minute second] "time"))

(defn- time-trunc [unit expr]
  (let [hour   [::pg-conversion (extract :hour expr) :integer]
        minute (if (#{:minute :second} unit)
                 [::pg-conversion (extract :minute expr) :integer]
                 [:inline 0])
        second (if (= unit :second)
                 [::pg-conversion (extract :second expr) ::double]
                 [:inline 0.0])]
    (make-time hour minute second)))

(mu/defn- date-trunc
  [unit :- driver-api/schema.temporal-bucketing.unit.date-time.truncate
   expr :- [:maybe [:or :keyword :string number? :boolean sequential? inst? [:fn #(instance? java.time.temporal.Temporal %)]]]]
  ;; Branches are ordered most-specific-first because `database-or-effective-type-isa?` checks `isa?` on the effective
  ;; type fallback: `:type/TimeWithTZ` is a descendant of `:type/Time`, so the timetz branch must run first to avoid a
  ;; nested-source-query `timetz` column being routed to the plain-time path (#75193, #68065).
  (cond
    (h2x/database-or-effective-type-isa? expr "timetz" :type/TimeWithTZ)
    (h2x/cast "timetz" (time-trunc unit expr))

    ;; apparently there is no convenient way to truncate a TIME column in Postgres, you can try to use `date_trunc`
    ;; but it returns an interval (??) and other insane things. This seems to be slightly less insane.
    (h2x/database-or-effective-type-isa? expr "time" :type/Time)
    (time-trunc unit expr)

    ;; postgres returns timestamp or timestamptz from `date_trunc`, so cast back if we've got a date column
    (h2x/database-or-effective-type-isa? expr "date" :type/Date)
    (h2x/cast "date" [:date_trunc (h2x/literal unit) expr])

    :else
    (let [expr' (h2x/->pg-timestamp expr)]
      (cond-> [:date_trunc (h2x/literal unit) expr']
        (h2x/type-info expr') (h2x/with-type-info (h2x/type-info expr'))))))

(defn- extract-from-timestamp [unit expr]
  (extract unit (h2x/->pg-timestamp expr)))

(defn- extract-integer [unit expr]
  (h2x/->integer (extract-from-timestamp unit expr)))

(defmethod sql.qp/date [:postgres :default]          [_ _ expr] expr)
(defmethod sql.qp/date [:postgres :second-of-minute] [_ _ expr] (extract-integer :second expr))
(defmethod sql.qp/date [:postgres :minute]           [_ _ expr] (date-trunc :minute expr))
(defmethod sql.qp/date [:postgres :minute-of-hour]   [_ _ expr] (extract-integer :minute expr))
(defmethod sql.qp/date [:postgres :hour]             [_ _ expr] (date-trunc :hour expr))
(defmethod sql.qp/date [:postgres :hour-of-day]      [_ _ expr] (extract-integer :hour expr))
(defmethod sql.qp/date [:postgres :day-of-month]     [_ _ expr] (extract-integer :day expr))
(defmethod sql.qp/date [:postgres :day-of-year]      [_ _ expr] (extract-integer :doy expr))
(defmethod sql.qp/date [:postgres :month]            [_ _ expr] (date-trunc :month expr))
(defmethod sql.qp/date [:postgres :month-of-year]    [_ _ expr] (extract-integer :month expr))
(defmethod sql.qp/date [:postgres :quarter]          [_ _ expr] (date-trunc :quarter expr))
(defmethod sql.qp/date [:postgres :quarter-of-year]  [_ _ expr] (extract-integer :quarter expr))
(defmethod sql.qp/date [:postgres :year]             [_ _ expr] (date-trunc :year expr))
(defmethod sql.qp/date [:postgres :year-of-era]      [_ _ expr] (extract-integer :year expr))

(defmethod sql.qp/date [:postgres :week-of-year-iso] [_driver _ expr] (extract-integer :week expr))

(defmethod sql.qp/date [:postgres :day-of-week]
  [driver _unit expr]
  ;; Postgres extract(dow ...) returns Sunday(0)...Saturday(6)
  ;;
  ;; Since that's different than what we normally consider the [[metabase.driver/db-start-of-week]] for Postgres
  ;; (Monday) we need to pass in a custom offset here
  (sql.qp/adjust-day-of-week driver
                             (h2x/+ (extract-integer :dow expr) 1)
                             (driver.common/start-of-week-offset-for-day :sunday)))

(defmethod sql.qp/date [:postgres :week]
  [_ _ expr]
  (sql.qp/adjust-start-of-week :postgres (partial date-trunc :week) expr))

(mu/defn- quoted? [database-type :- driver-api/schema.common.non-blank-string]
  (and (>= (count database-type) 2)
       (str/starts-with? database-type "\"")
       (str/ends-with? database-type "\"")))

(mu/defn- enum-type-components :- [:sequential {:min 1} :string]
  [database-type :- driver-api/schema.common.non-blank-string]
  (if (quoted? database-type)
    (str/split (subs database-type 1 (dec (count database-type))) #"\"\.\"" -1)
    [database-type]))

(mu/defn- enum-cast
  [database-type :- driver-api/schema.common.non-blank-string
   raw-value      :- [:maybe [:or :keyword :string number? :boolean sequential? inst? [:fn #(instance? java.time.temporal.Temporal %)]]]]
  (-> [:cast raw-value (apply h2x/identifier :type-name (enum-type-components database-type))]
      (h2x/with-database-type-info database-type)))

(defmethod sql.qp/date [:postgres :day]
  [_ _ expr]
  (h2x/maybe-cast (h2x/database-type expr) (h2x/->date expr)))

(defmethod sql.qp/->honeysql [:postgres :convert-timezone]
  [driver [_ _opts arg target-timezone source-timezone]]
  (let [expr         (sql.qp/->honeysql driver (cond-> arg
                                                 (string? arg) u.date/parse))
        timestamptz? (or (sql.qp.u/field-with-tz? arg)
                         (h2x/is-of-type? expr "timestamptz")
                         (h2x/is-of-type? expr "timestamp with time zone"))
        _            (sql.u/validate-convert-timezone-args timestamptz? target-timezone source-timezone)
        ;; `TIMEZONE(zone, date)` implicitly promotes a `DATE` to `TIMESTAMPTZ` using the session (report) time zone
        ;; before converting. Cast dates to a plain `TIMESTAMP` first so the source timezone gets applied (#27186).
        expr (cond-> expr
               (or (instance? java.time.LocalDate expr)
                   (h2x/is-of-type? expr "date"))
               h2x/->timestamp)
        expr         [:timezone target-timezone (if (not timestamptz?)
                                                  [:timezone source-timezone expr]
                                                  expr)]]
    (h2x/with-type-info expr {:database-type "timestamp"
                              ::target-timezone target-timezone})))

(defn- current-datetime-in-parent-lhs-timezone
  "Return a HoneySQL form for the current datetime that shares the wall-clock frame of the enclosing filter's LHS.
  When the LHS is a convertTimezone expression targeting `target-tz`, wrap the driver's default NOW() with
  `TIMEZONE(target-tz, ...)` so both sides compare as plain timestamps in the same zone (#80155). Otherwise
  return the driver's default unchanged."
  [driver]
  (let [now (sql.qp/current-datetime-honeysql-form driver)]
    (if-let [target-tz (::target-timezone sql.qp/*parent-honeysql-col-type-info*)]
      (h2x/with-database-type-info [:timezone target-tz now] "timestamp")
      now)))

(defmethod sql.qp/->honeysql [:postgres :relative-datetime]
  [driver [_ _opts amount unit]]
  (let [now (current-datetime-in-parent-lhs-timezone driver)]
    (sql.qp/date driver unit (if (zero? amount)
                               now
                               (sql.qp/add-interval-honeysql-form driver now amount unit)))))

(defmethod sql.qp/->honeysql [:postgres :now]
  [driver _clause]
  (current-datetime-in-parent-lhs-timezone driver))

(defmethod sql.qp/->honeysql [:postgres :value]
  [driver [_ {:keys [base-type database-type] :as opts} raw-value]]
  (when (some? raw-value)
    (sql.qp/check-value-literal driver raw-value)
    (condp #(isa? %2 %1) base-type
      :type/PostgresBitString (h2x/cast :varbit raw-value)
      :type/IPAddress    (h2x/cast :inet raw-value)
      :type/PostgresEnum (enum-cast database-type raw-value)
      ((get-method sql.qp/->honeysql [:sql :value])
       driver [:value opts raw-value]))))

(defmethod sql.qp/->honeysql [:postgres :median]
  [driver [_ opts arg]]
  (sql.qp/->honeysql driver [:percentile opts arg 0.5]))

(defmethod sql.qp/datetime-diff [:postgres :year]
  [_driver _unit x y]
  (let [interval [:age (date-trunc :day y) (date-trunc :day x)]]
    (h2x/->integer (extract :year interval))))

(defmethod sql.qp/datetime-diff [:postgres :quarter]
  [driver _unit x y]
  (h2x// (sql.qp/datetime-diff driver :month x y) 3))

(defmethod sql.qp/datetime-diff [:postgres :month]
  [_driver _unit x y]
  (let [interval           [:age (date-trunc :day y) (date-trunc :day x)]
        year-diff          (extract :year interval)
        month-of-year-diff (extract :month interval)]
    (h2x/->integer (h2x/+ month-of-year-diff (h2x/* year-diff 12)))))

(defmethod sql.qp/datetime-diff [:postgres :week]
  [driver _unit x y]
  (h2x// (sql.qp/datetime-diff driver :day x y) 7))

(defmethod sql.qp/datetime-diff [:postgres :day]
  [_driver _unit x y]
  (h2x/- (h2x/cast :DATE y) (h2x/cast :DATE x)))

(defmethod sql.qp/datetime-diff [:postgres :hour]
  [driver _unit x y]
  (h2x// (sql.qp/datetime-diff driver :second x y) 3600))

(defmethod sql.qp/datetime-diff [:postgres :minute]
  [driver _unit x y]
  (h2x// (sql.qp/datetime-diff driver :second x y) 60))

(defmethod sql.qp/datetime-diff [:postgres :second]
  [_driver _unit x y]
  (let [seconds (h2x/- (extract-from-timestamp :epoch y) (extract-from-timestamp :epoch x))]
    (h2x/->integer [:trunc seconds])))

(defmethod sql.qp/float-dbtype :postgres
  [_]
  "DOUBLE PRECISION")

(defn- format-regex-match-first [_fn [identifier pattern]]
  (let [[identifier-sql & identifier-args] (sql/format-expr identifier {:nested true})
        [pattern-sql & pattern-args]       (sql/format-expr pattern {:nested true})]
    (into [(format "substring(%s FROM %s)" identifier-sql pattern-sql)]
          cat
          [identifier-args
           pattern-args])))

(sql/register-fn! ::regex-match-first #'format-regex-match-first)

(defmethod sql.qp/->honeysql [:postgres :regex-match-first]
  [driver [_ _opts arg pattern]]
  (let [identifier (sql.qp/->honeysql driver arg)]
    [::regex-match-first identifier (sql.qp/->honeysql driver pattern)]))

(defmethod sql.qp/->honeysql [:postgres :split-part]
  [driver [_ _opts text divider position]]
  (let [position (sql.qp/->honeysql driver position)]
    [:case
     [:< position 1]
     ""
     :else
     [:split_part (sql.qp/->honeysql driver text) (sql.qp/->honeysql driver divider) position]]))

(defmethod sql.qp/->honeysql [:postgres :text]
  [driver [_ _opts value]]
  (h2x/maybe-cast "TEXT" (sql.qp/->honeysql driver value)))

(defn- format-pg-conversion [_fn [expr psql-type]]
  (let [[expr-sql & expr-args] (sql/format-expr expr {:nested true})]
    (into [(format "%s::%s" expr-sql (name psql-type))]
          expr-args)))

(sql/register-fn! ::pg-conversion #'format-pg-conversion)

(defn- pg-conversion
  "HoneySQL form that adds a Postgres-style `::` cast e.g. `expr::type`.

    (pg-conversion :my_field ::integer) -> HoneySQL -[Compile]-> \"my_field\"::integer"
  [expr psql-type]
  [::pg-conversion expr psql-type])

(defn- format-text-array
  "Create a Postgres text array literal from a sequence of elements. Used for the `::json-query` stuff
  below.

    (sql/format-expr [::text-array \"A\" 1 \"B\" 2])
    =>
    [\"array[?, 1, ?, 2]::text[]\" \"A\" \"B\"]"
  [_fn [& elements]]
  (let [elements (for [element elements]
                   (if (number? element)
                     [:inline element]
                     (name element)))
        sql-args (map #(sql/format-expr % {:nested true}) elements)
        sqls     (map first sql-args)
        args     (mapcat rest sql-args)]
    (into [(format "array[%s]::text[]" (str/join ", " sqls))]
          args)))

(sql/register-fn! ::text-array #'format-text-array)

(defn- format-json-query
  "e.g.

  ```clj
  [::json-query [::h2x/identifier :field [\"boop\" \"bleh\"]] \"bigint\" [\"meh\"]]
  =>
  [\"(boop.bleh#>> (array[?]::text[]))::bigint\" \"meh\"]
  ```

  The path argument is wrapped in an extra pair of parentheses so the `::text[]`
  cast is unambiguously bound to `array[...]` rather than to the result of `#>>`.
  Postgres' grammar gives `::` higher precedence than `#>>` so the parens are
  redundant for Postgres itself, but `sqlglot` (used by
  [[metabase.driver.sql/validate-impersonated-query*]] to canonicalize impersonated
  native SQL) parses `parent #>> array[?]::text[]` as `(parent #>> array[?])::text[]`
  and re-emits it with the cast wrapping the wrong expression — which then makes
  Postgres reject the query at execution. See #73776."
  [_fn [parent-identifier field-type names]]
  (let [names-text-array                 (into [::text-array] names)
        [parent-id-sql & parent-id-args] (sql/format-expr parent-identifier {:nested true})
        [path-sql & path-args]           (sql/format-expr names-text-array {:nested true})
        ;; same rule as [[h2x/cast]]: a plain type name is spliced as-is, anything else (the field's synced
        ;; `database-type`, which we can't trust to be a plain type name) is quoted as an identifier
        [type-sql]                       (if (h2x/raw-type-name? field-type)
                                           [field-type]
                                           (sql/format-expr (h2x/identifier :type-name field-type) {:nested true}))]
    (into [(format "(%s#>> (%s))::%s" parent-id-sql path-sql type-sql)]
          cat
          [parent-id-args path-args])))

(sql/register-fn! ::json-query #'format-json-query)

(defmethod sql.qp/json-query :postgres
  [_driver unwrapped-identifier nfc-field]
  (assert (h2x/identifier? unwrapped-identifier)
          (format "Invalid identifier: %s" (pr-str unwrapped-identifier)))
  (let [field-type        (:database-type nfc-field)
        nfc-path          (:nfc-path nfc-field)
        parent-identifier (sql.qp.u/nfc-field->parent-identifier unwrapped-identifier nfc-field)]
    [::json-query parent-identifier field-type (rest nfc-path)]))

(defmethod sql.qp/->honeysql [:postgres :field]
  [driver [_ opts id-or-name :as clause]]
  (let [stored-field  (when (integer? id-or-name)
                        (driver-api/field (driver-api/metadata-provider) id-or-name))
        parent-method (get-method sql.qp/->honeysql [:sql :field])
        identifier    (parent-method driver clause)]
    (cond
      (= (:database-type stored-field) "money")
      (pg-conversion identifier :numeric)

      (driver-api/json-field? stored-field)
      (cond
        (or (::sql.qp/forced-alias opts)
            (= (driver-api/qp.add.source-table opts) driver-api/qp.add.source))
        (h2x/identifier :field-alias (driver-api/qp.add.source-alias opts))

        ;; The field is referenced through a join (source-table is a join-alias
        ;; string). The join target is compiled as a subquery that already
        ;; projects this nfc column with JSON extraction applied — reference
        ;; the projected column directly instead of re-applying extraction,
        ;; which would derive the wrong column name through nested
        ;; projections. (#73198)
        (string? (driver-api/qp.add.source-table opts))
        identifier

        :else
        (match/replace-all identifier
          #'h2x/identifier? (sql.qp/json-query driver &match stored-field)))

      :else
      identifier)))

;; Postgres is not happy with JSON fields which are in group-bys or order-bys
;; being described twice instead of using the alias.
;; Therefore, force the alias, but only for JSON fields to avoid ambiguity.
;; The alias names in JSON fields are unique wrt nfc path
(defmethod sql.qp/apply-top-level-clause
  [:postgres :breakout]
  [driver clause honeysql-form {breakout-fields :breakout, _fields-fields :fields :as query}]
  (let [stored-field-ids (map last breakout-fields)
        stored-fields    (map #(when (integer? %)
                                 (driver-api/field (driver-api/metadata-provider) %))
                              stored-field-ids)
        parent-method    (partial (get-method sql.qp/apply-top-level-clause [:sql :breakout])
                                  driver clause honeysql-form)
        qualified        (parent-method query)
        unqualified      (parent-method (update query
                                                :breakout
                                                #(sql.qp/rewrite-fields-to-force-using-column-aliases % {:is-breakout true})))]
    (if (some driver-api/json-field? stored-fields)
      (merge qualified
             (select-keys unqualified #{:group-by}))
      qualified)))

(defn- order-by-is-json-field?
  [clause n]
  (let [is-aggregation? (= (-> clause (nth n) (first)) :aggregation)
        stored-field-id (-> clause (nth n) (nth n))
        stored-field    (when (and (not is-aggregation?) (integer? stored-field-id))
                          (driver-api/field (driver-api/metadata-provider) stored-field-id))]
    (and
     (some? stored-field)
     (driver-api/json-field? stored-field))))

(defmethod sql.qp/->honeysql [:postgres :desc]
  [driver clause]
  (let [new-clause (if (order-by-is-json-field? clause 2)
                     (sql.qp/rewrite-fields-to-force-using-column-aliases clause)
                     clause)
        [_ opts ordered-clause] new-clause]
    ((get-method sql.qp/->honeysql [:sql :desc]) driver [:desc opts ordered-clause])))

(defmethod sql.qp/->honeysql [:postgres :asc]
  [driver clause]
  (let [new-clause (if (order-by-is-json-field? clause 2)
                     (sql.qp/rewrite-fields-to-force-using-column-aliases clause)
                     clause)
        [_ opts ordered-clause] new-clause]
    ((get-method sql.qp/->honeysql [:sql :asc]) driver [:asc opts ordered-clause])))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                         metabase.driver.sql-jdbc impls                                         |
;;; +----------------------------------------------------------------------------------------------------------------+

(def ^:private default-base-types
  "Map of default Postgres column types -> Field base types.
   Add more mappings here as you come across them."
  {:array         :type/*
   :bigint        :type/BigInteger
   :bigserial     :type/BigInteger
   :bit           :type/PostgresBitString
   :bool          :type/Boolean
   :boolean       :type/Boolean
   :box           :type/*
   :bpchar        :type/Text ; "blank-padded char" is the internal name of "character"
   :bytea         :type/*    ; byte array
   :cidr          :type/Structured ; IPv4/IPv6 network address
   :circle        :type/*
   :citext        :type/Text ; case-insensitive text
   :char          :type/Text
   :character     :type/Text
   :date          :type/Date
   :decimal       :type/Decimal
   :float4        :type/Float
   :float8        :type/Float
   :geometry      :type/*
   :inet          :type/IPAddress
   :int           :type/Integer
   :int2          :type/Integer
   :int4          :type/Integer
   :integer       :type/Integer
   :int8          :type/BigInteger
   :interval      :type/*               ; time span
   :json          :type/JSON
   :jsonb         :type/JSON
   :line          :type/*
   :lseg          :type/*
   :macaddr       :type/Structured
   :money         :type/Decimal
   :numeric       :type/Decimal
   :path          :type/*
   :pg_lsn        :type/Integer         ; PG Log Sequence #
   :point         :type/*
   :real          :type/Float
   :serial        :type/Integer
   :serial2       :type/Integer
   :serial4       :type/Integer
   :serial8       :type/BigInteger
   :smallint      :type/Integer
   :smallserial   :type/Integer
   :text          :type/Text
   :time          :type/Time
   :timetz        :type/TimeWithLocalTZ
   :timestamp     :type/DateTime
   :timestamptz   :type/DateTimeWithLocalTZ
   :tsquery       :type/*
   :tsvector      :type/*
   :txid_snapshot :type/*
   :uuid          :type/UUID
   :varbit        :type/PostgresBitString
   :varchar       :type/Text
   :xml           :type/Structured
   (keyword "bit varying")                :type/PostgresBitString
   (keyword "character varying")          :type/Text
   (keyword "double precision")           :type/Float
   (keyword "time with time zone")        :type/Time
   (keyword "time without time zone")     :type/Time
   ;; TODO postgres also supports `timestamp(p) with time zone` where p is the precision
   ;; maybe we should switch this to use `sql-jdbc.sync/pattern-based-database-type->base-type`
   (keyword "timestamp with time zone")    :type/DateTimeWithLocalTZ
   (keyword "timestamp without time zone") :type/DateTime})

(defmethod driver/dynamic-database-types-lookup :postgres
  [_driver database database-types]
  (when (seq database-types)
    (let [ts (enum-types database)]
      (not-empty
       (into {}
             (comp
              (filter ts)
              (map #(vector % :type/PostgresEnum)))
             database-types)))))

(defmethod sql-jdbc.sync/database-type->base-type :postgres
  [_driver database-type]
  (default-base-types database-type))

(defmethod sql-jdbc.sync/column->semantic-type :postgres
  [_driver database-type _column-name]
  ;; this is really, really simple right now.  if its postgres :json type then it's :type/SerializedJSON semantic-type
  (case database-type
    "json"  :type/SerializedJSON
    "jsonb" :type/SerializedJSON
    "xml"   :type/XML
    "inet"  :type/IPAddress
    nil))

(defn- pkcs-12-key-value?
  "If a value was uploaded for the SSL key, return whether it's using the PKCS-12 format."
  [ssl-key-value]
  (when ssl-key-value
    (= (second (re-find driver-api/uploaded-base-64-prefix-pattern ssl-key-value))
       "x-pkcs12")))

(defn- ssl-params
  "Builds the params to include in the JDBC connection spec for an SSL connection."
  [{:keys [ssl-key-value] :as db-details}]
  (-> (set/rename-keys db-details {:ssl-mode :sslmode})
      ;; if somehow there was no ssl-mode set, just make it required (preserves existing behavior)
      (cond-> (nil? (:ssl-mode db-details)) (assoc :sslmode "require"))
      (m/assoc-some :sslrootcert (driver-api/secret-value-as-file! :postgres db-details "ssl-root-cert"))
      (m/assoc-some :sslkey (driver-api/secret-value-as-file! :postgres db-details "ssl-key" (when (pkcs-12-key-value? ssl-key-value) ".p12")))
      (m/assoc-some :sslcert (driver-api/secret-value-as-file! :postgres db-details "ssl-client-cert"))
      ;; Pass an empty string as password if none is provided; otherwise the driver will prompt for one
      (assoc :sslpassword (or (driver-api/secret-value-as-string :postgres db-details "ssl-key-password") ""))
      (as-> params ;; from outer cond->
            (dissoc params :ssl-root-cert :ssl-root-cert-options :ssl-client-key :ssl-client-cert :ssl-key-password
                    :ssl-use-client-auth)
        (driver-api/clean-secret-properties-from-details params :postgres))))

(def ^:private disable-ssl-params
  "Params to include in the JDBC connection spec to disable SSL."
  {:sslmode "disable"})

(defmethod sql-jdbc.conn/connection-details->spec :postgres
  [_ {ssl? :ssl, :keys [auth-provider], :as details-map}]
  (let [use-iam? (= (some-> auth-provider keyword) :aws-iam)
        props (-> details-map
                  (update :port (fn [port]
                                  (if (string? port)
                                    (Integer/parseInt port)
                                    port)))
                  ;; remove :ssl in case it's false; DB will still try (& fail) to connect if the key is there
                  (dissoc :ssl))
        props (if ssl?
                (let [ssl-prms (ssl-params details-map)]
                  ;; if the user happened to specify any of the SSL options directly, allow those to take
                  ;; precedence, but only if they match a key from our own
                  ;; our `ssl-params` function is also removing various internal properties, ex: for secret resolution,
                  ;; so we can't just merge the entire `props` map back in here because it will bring all those
                  ;; internal property values back; only merge in the ones the driver might recognize
                  (merge ssl-prms (select-keys props (keys ssl-prms))))
                (merge disable-ssl-params props))
        props (if use-iam?
                (-> props
                    (assoc :subprotocol "aws-wrapper:postgresql"
                           :classname "software.amazon.jdbc.ds.AwsWrapperDataSource"
                           :wrapperPlugins "iam")
                    (dissoc :auth-provider :use-auth-provider))
                props)
        props (as-> props it
                (set/rename-keys it {:dbname :db})
                (driver-api/spec :postgres it)
                (sql-jdbc.common/handle-additional-options it details-map))]
    (when (and use-iam? (not ssl?))
      (throw (ex-info "You must enable SSL in order to use AWS IAM authentication" {})))
    props))

(defmethod sql-jdbc.sync/excluded-schemas :postgres [_driver] #{"information_schema" "pg_catalog"})

(defmethod sql-jdbc.execute/set-timezone-sql :postgres
  [_]
  "SET SESSION TIMEZONE TO %s;")

;; for some reason postgres `TIMESTAMP WITH TIME ZONE` columns still come back as `Type/TIMESTAMP`, which seems like a
;; bug with the JDBC driver?
(defmethod sql-jdbc.execute/read-column-thunk [:postgres Types/TIMESTAMP]
  [_ ^ResultSet rs ^ResultSetMetaData rsmeta ^Integer i]
  (let [^Class klass (if (= (u/lower-case-en (.getColumnTypeName rsmeta i)) "timestamptz")
                       OffsetDateTime
                       LocalDateTime)]
    (fn []
      (.getObject rs i klass))))

;; Sometimes Postgres times come back as strings like `07:23:18.331+00` (no minute in offset) and there's a bug in the
;; JDBC driver where it can't parse those correctly. We can do it ourselves in that case.
(defmethod sql-jdbc.execute/read-column-thunk [:postgres Types/TIME]
  [driver ^ResultSet rs rsmeta ^Integer i]
  (let [parent-thunk ((get-method sql-jdbc.execute/read-column-thunk [:sql-jdbc Types/TIME]) driver rs rsmeta i)]
    (fn []
      (try
        (parent-thunk)
        (catch Throwable e
          (let [s (.getString rs i)]
            (log/tracef "Error in Postgres JDBC driver reading TIME value, fetching as string: %s" (ex-message e))
            (u.date/parse s)))))))

;; The postgres JDBC driver cannot properly read MONEY columns — see https://github.com/pgjdbc/pgjdbc/issues/425. Work
;; around this by checking whether the column type name is `money`, and reading it out as a String and parsing to a
;; BigDecimal if so; otherwise, proceeding as normal
(defmethod sql-jdbc.execute/read-column-thunk [:postgres Types/DOUBLE]
  [_driver ^ResultSet rs ^ResultSetMetaData rsmeta ^Integer i]
  (if (= (.getColumnTypeName rsmeta i) "money")
    (fn []
      (some-> (.getString rs i) u/parse-currency))
    (fn []
      (.getObject rs i))))

(defmethod sql-jdbc.execute/read-column-thunk [:postgres Types/SQLXML]
  [_driver ^ResultSet rs ^ResultSetMetaData _rsmeta ^Integer i]
  (fn [] (.getString rs i)))

;; Handle bytea columns to avoid truncation (#30671)
(defmethod sql-jdbc.execute/read-column-thunk [:postgres Types/BINARY]
  [_driver ^ResultSet rs ^ResultSetMetaData _rsmeta ^Integer i]
  (fn []
    (when-let [bytes (.getBytes rs i)]
      (str "\\x" (String. (Hex/encodeHex bytes))))))

(defmethod sql-jdbc.execute/read-column-thunk [:postgres Types/BIT]
  [_driver ^ResultSet rs ^ResultSetMetaData rsmeta ^Integer i]
  ;; convert bit strings to strings, leave booleans as objects
  (if (= "bit" (.getColumnTypeName rsmeta i))
    (fn []
      (.getString rs i))
    (fn []
      (.getObject rs i))))

;; de-CLOB any CLOB values that come back
(defmethod sql-jdbc.execute/read-column-thunk :postgres
  [_ ^ResultSet rs _ ^Integer i]
  (fn []
    (let [obj (.getObject rs i)]
      (cond (instance? PGobject obj)
            (.getValue ^PGobject obj)

            :else
            obj))))

;; Postgres doesn't support OffsetTime
(defmethod sql-jdbc.execute/set-parameter [:postgres OffsetTime]
  [driver prepared-statement i t]
  (let [local-time (t/local-time (t/with-offset-same-instant t (t/zone-offset 0)))]
    (sql-jdbc.execute/set-parameter driver prepared-statement i local-time)))

(defmethod sql-jdbc.execute/execute-prepared-statement! :postgres
  [driver stmt]
  (let [orig-method (get-method sql-jdbc.execute/execute-prepared-statement! :sql-jdbc)]
    (try
      (orig-method driver stmt)
      (catch Throwable e
        (if (re-find #"No value specified for parameter" (ex-message e))
          (throw (ex-info (tru "It looks like you have a ''?'' in your code which Postgres''s JDBC driver interprets as a parameter. You might need to escape it like ''??''.")
                          {:driver driver
                           :sql    (str stmt)
                           :type   driver-api/qp.error-type.invalid-query}))
          (throw e))))))

(defn- standard-conforming-strings-on!
  "Turns `standard_conforming_strings` on until the current transaction of `conn` ends.

  A data test finds the tables its SQL reads with a parser that reads string literals as Postgres does with the
  setting on, its default. With it off, a backslash escapes a quote, so a literal can end where the parser did not see
  it end, and a table named in text the parser took for a literal is read as it is, not replaced by the test's table."
  [^Connection conn]
  (with-open [stmt (.createStatement conn)]
    (.execute stmt "SET LOCAL standard_conforming_strings = on")))

(defmethod driver/do-with-test-connection :postgres
  [driver database f]
  ((get-method driver/do-with-test-connection :sql-jdbc)
   driver
   database
   (fn [^Connection conn]
     ;; A failed statement aborts a Postgres transaction, and every later statement then fails with "current
     ;; transaction is aborted". With autosave, pgjdbc sets a savepoint before each statement and rolls back to it when
     ;; the statement fails, so the statements after it run, and the temp tables created before it remain.
     (let [^PgConnection pg-conn (.unwrap conn PgConnection)
           autosave              (.getAutosave pg-conn)]
       (standard-conforming-strings-on! conn)
       (.setAutosave pg-conn AutoSave/ALWAYS)
       (try
         (f conn)
         (finally
           (.setAutosave pg-conn autosave)))))))

;; The test's own SQL can turn `standard_conforming_strings` off, or end the transaction that `SET LOCAL` lasts for,
;; so each statement of a data test sets it again.
(defmethod driver/execute-on-connection! :postgres
  [driver conn query]
  (standard-conforming-strings-on! conn)
  ((get-method driver/execute-on-connection! :sql-jdbc) driver conn query))

(defmethod driver/query-on-connection :postgres
  [driver conn query opts]
  (standard-conforming-strings-on! conn)
  ((get-method driver/query-on-connection :sql-jdbc) driver conn query opts))

(defmulti ^:private type->database-type
  "Internal type->database-type multimethod for Postgres that dispatches on type."
  {:arglists '([type])}
  identity)

(defmethod type->database-type :type/TextLike [_] [:text])
(defmethod type->database-type :type/Text [_] [:text])
(defmethod type->database-type :type/Number [_] [:bigint])
(defmethod type->database-type :type/BigInteger [_] [:bigint])
(defmethod type->database-type :type/Integer [_] [:int])
(defmethod type->database-type :type/Float [_] [:float])
(defmethod type->database-type :type/Decimal [_] [:decimal])
(defmethod type->database-type :type/Boolean [_] [:boolean])
(defmethod type->database-type :type/Date [_] [:date])
(defmethod type->database-type :type/DateTime [_] [:timestamp])
(defmethod type->database-type :type/DateTimeWithTZ [_] [:timestamp-with-time-zone])
(defmethod type->database-type :type/Time [_] [:time])
(defmethod type->database-type :type/TimeWithTZ [_] [:time-with-time-zone])
(defmethod type->database-type :type/UUID [_] [:uuid])
(defmethod type->database-type :type/JSON [_] [:jsonb])
(defmethod type->database-type :type/SerializedJSON [_] [:jsonb])
(defmethod type->database-type :type/IPAddress [_] [:inet])

(defmethod driver/type->database-type :postgres
  [_driver base-type]
  (type->database-type base-type))

(defmethod driver/upload-type->database-type :postgres
  [_driver upload-type]
  (case upload-type
    :metabase.upload/varchar-255              [[:varchar 255]]
    :metabase.upload/text                     [:text]
    :metabase.upload/int                      [:bigint]
    :metabase.upload/auto-incrementing-int-pk [:bigserial]
    :metabase.upload/float                    [:float]
    :metabase.upload/boolean                  [:boolean]
    :metabase.upload/date                     [:date]
    :metabase.upload/datetime                 [:timestamp]
    :metabase.upload/offset-datetime          [:timestamp-with-time-zone]))

(defmethod driver/allowed-promotions :postgres
  [_driver]
  {:metabase.upload/int     #{:metabase.upload/float}
   :metabase.upload/boolean #{:metabase.upload/int
                              :metabase.upload/float}})

(defmethod driver/create-auto-pk-with-append-csv? :postgres
  [driver]
  (= driver :postgres))

(defmethod driver/rename-tables!* :postgres
  [driver db-id sorted-rename-map]
  (let [sqls (mapv (fn [[from-table to-table]]
                     ;; `dot-qualified`: a plain keyword would rewrite `-` to `_` in the schema.
                     (first (sql/format {:alter-table (sql-jdbc.quoting/dot-qualified from-table)
                                         :rename-table (keyword (name to-table))}
                                        :quoted true
                                        :dialect (sql.qp/quote-style driver))))
                   sorted-rename-map)]
    (jdbc/with-db-transaction [t-conn (sql-jdbc.conn/db->pooled-connection-spec (driver.u/lib-database db-id))]
      (with-open [stmt (.createStatement ^java.sql.Connection (:connection t-conn))]
        (doseq [sql sqls]
          (.addBatch ^java.sql.Statement stmt ^String sql))
        (.executeBatch ^java.sql.Statement stmt)))))

(defn- alter-column-using-hsql-expr
  "In postgres some ALTER COLUMN statements generated by replacing or appending csv files
  will result in an error, e.g. boolean columns cannot be changed to bigint.

  This function returns a honey expr suitable for use with the USING keyword to tell postgres how to transform
  values of the old type to the new, to avoid an error.

  It returns nil if no such expression has been defined for the pair of types. In this case, the caller should
  generate the ALTER COLUMN statement without a USING."
  [column old-type new-type]
  (case [old-type new-type]

    [[:boolean] [:bigint]]
    [:case
     (quote-identifier column) 1
     :else 0]

    [[:boolean] [:float]]
    [:case
     (quote-identifier column) 1.0
     :else 0.0]

    nil))

(defmethod sql-jdbc.sync/alter-table-columns-sql :postgres
  [driver table-name column-definitions & {:keys [old-types]}]
  (with-quoting driver
    (-> {:alter-table  (keyword table-name)
         :alter-column (for [[column column-type] column-definitions
                             :let [old-type (get old-types column)]]
                         (let [base (list* (quote-identifier column)
                                           :type
                                           (if (string? column-type)
                                             [[:raw column-type]]
                                             column-type))]
                           (if-some [using (alter-column-using-hsql-expr column old-type column-type)]
                             (vec (concat base [:using using]))
                             (vec base))))}
        (sql/format
         :quoted  true
         :dialect (sql.qp/quote-style driver))
        first)))

(defmethod driver/table-name-length-limit :postgres
  [_driver]
  ;; https://www.postgresql.org/docs/current/sql-syntax-lexical.html#SQL-SYNTAX-IDENTIFIERS
  ;; This could be incorrect if Postgres has been compiled with a value for NAMEDATALEN other than the default (64), but
  ;; that seems unlikely and there's not an easy way to find out.
  63)

(defn- format-copy
  [_clause table]
  [(str "COPY " (sql/format-entity table))])

(sql/register-clause! ::copy format-copy :insert-into)

(defn- format-from-stdin
  [_clause delimiter]
  [(str "FROM STDIN NULL " delimiter)])

(sql/register-clause! ::from-stdin format-from-stdin :from)

(defn- sanitize-value
  ;; Per https://www.postgresql.org/docs/current/sql-copy.html#id-1.9.3.55.9.2
  ;; "Backslash characters (\) can be used in the COPY data to quote data characters that might otherwise be taken as
  ;; row or column delimiters. In particular, the following characters must be preceded by a backslash if they appear
  ;; as part of a column value: backslash itself, newline, carriage return, and the current delimiter character."
  [v]
  (if (string? v)
    (str/replace v #"\\|\n|\r|\t" {"\\" "\\\\"
                                   "\n" "\\n"
                                   "\r" "\\r"
                                   "\t" "\\t"})
    v))

(defn- row->tsv
  [row]
  (->> row
       (map sanitize-value)
       (str/join "\t")))

(defmethod driver/insert-into! :postgres
  [driver db-id table-name column-names values]
  (jdbc/with-db-transaction [conn (sql-jdbc.conn/db->pooled-connection-spec (driver.u/lib-database db-id))]
    (let [copy-manager (CopyManager. (.unwrap ^Connection (:connection conn) PgConnection))
          dialect      (sql.qp/quote-style driver)
          [sql & _] (sql/format {::copy       (keyword table-name)
                                 :columns     (quote-columns driver column-names)
                                 ::from-stdin "''"}
                                :quoted true
                                :dialect dialect)
          ;; On Postgres with a large file, 100 (3.76m) was significantly faster than 50 (4.03m) and 25 (4.27m). 1,000 was a
          ;; little faster but not by much (3.63m), and 10,000 threw an error:
          ;;     PreparedStatement can have at most 65,535 parameters
          chunks (partition-all (or driver/*insert-chunk-rows* 1000) values)]
      (doseq [chunk chunks]
        (let [tsvs (->> chunk
                        (map row->tsv)
                        (str/join "\n")
                        (StringReader.))]
          (.copyIn copy-manager ^String sql tsvs))))))

(defmethod sql-jdbc.sync/current-user-table-privileges :postgres
  [_driver conn-spec & {:keys [timeout-seconds]}]
  ;; KNOWN LIMITATION: this won't return privileges for foreign tables, calling has_table_privilege on a foreign table
  ;; result in a operation not supported error
  (->> (jdbc/query
        conn-spec
        (str/join
         "\n"
         ["with table_privileges as ("
          " select"
          "   NULL as role,"
          "   t.schemaname as schema,"
          "   t.objectname as table,"
          "   pg_catalog.has_any_column_privilege(current_user, '\"' || replace(t.schemaname, '\"', '\"\"') || '\"' || '.' || '\"' || replace(t.objectname, '\"', '\"\"') || '\"',  'update') as update,"
          "   pg_catalog.has_any_column_privilege(current_user, '\"' || replace(t.schemaname, '\"', '\"\"') || '\"' || '.' || '\"' || replace(t.objectname, '\"', '\"\"') || '\"',  'select') as select,"
          "   pg_catalog.has_any_column_privilege(current_user, '\"' || replace(t.schemaname, '\"', '\"\"') || '\"' || '.' || '\"' || replace(t.objectname, '\"', '\"\"') || '\"',  'insert') as insert,"
          "   pg_catalog.has_table_privilege(     current_user, '\"' || replace(t.schemaname, '\"', '\"\"') || '\"' || '.' || '\"' || replace(t.objectname, '\"', '\"\"') || '\"',  'delete') as delete"
          " from ("
          "   select schemaname, tablename as objectname from pg_catalog.pg_tables"
          "   union"
          "   select schemaname, viewname as objectname from pg_catalog.pg_views"
          "   union"
          "   select schemaname, matviewname as objectname from pg_catalog.pg_matviews"
          " ) t"
          " where t.schemaname !~ '^pg_'"
          "   and t.schemaname <> 'information_schema'"
          "   and pg_catalog.has_schema_privilege(current_user, t.schemaname, 'usage')"
          ")"
          "select t.*"
          "from table_privileges t"])
        (cond-> {} timeout-seconds (assoc :timeout timeout-seconds)))
       (filter #(or (:select %) (:update %) (:delete %) (:insert %)))))

;;; ------------------------------------------------- User Impersonation --------------------------------------------------

(def ^{:arglists '([driver conn role])} memoized-quote-identifier
  "Call `quote_ident(?) on Postgres to quote an identifier; presumably this should never change so use a bounded cache
  to avoid the overhead of calling this on every query.

  Takes `driver` as a parameter so this function can also be used by Redshift without sharing the same cache."
  (memoize/bounded
   (-> (fn [_driver conn role]
         (:quote_ident (next.jdbc/execute-one! conn ["SELECT quote_ident(?);" role])))
       (vary-meta assoc :clojure.core.memoize/args-fn (fn [[driver _conn role]] [driver role])))))

(defmethod sql-jdbc/set-role-statement :postgres
  [driver conn role]
  (let [special-chars-pattern #"[^a-zA-Z0-9_]"
        needs-quote?          (re-find special-chars-pattern role)
        quoted-role           (cond->> role
                                needs-quote? (memoized-quote-identifier driver conn))]
    (format "SET ROLE %s;" quoted-role)))

(defmethod driver.sql/default-database-role :postgres
  [_ _]
  "NONE")

(defmethod sql-jdbc/impl-query-canceled? :postgres [_ e]
  ;; ok to hardcode driver name here because this function only supports app DB types
  (driver-api/query-canceled-exception? :postgres e))

(defmethod sql-jdbc/impl-table-known-to-not-exist? :postgres
  [_ e]
  (= (sql-jdbc/get-sql-state e) "42P01"))

(defmethod driver/create-schema-if-needed! :postgres
  [driver conn-spec schema]
  ;; Without the blank check, `format` stringifies nil to "null" and creates a schema
  ;; literally named "null" on the target DB.
  (when-not (str/blank? schema)
    (let [sql [[(format "CREATE SCHEMA IF NOT EXISTS %s;" (quote-schema schema))]]]
      (driver/execute-raw-queries! driver conn-spec sql))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                          Indexes (Index Manager)                                               |
;;; +----------------------------------------------------------------------------------------------------------------+

(defmethod driver/supported-index-methods :postgres
  [_driver _database]
  ;; btree is the only method that supports UNIQUE; gin/gist/brin are containment/range methods. The niche methods
  ;; (hash, spgist) and partial/expression indexes are intentionally left out.
  (let [name+cols [driver.common/index-name-field driver.common/index-columns-field]]
    ;; btree is the only method where column order direction matters, so it opts into the asc/desc picker.
    {:btree {:lifecycle    :standalone
             :display-name (deferred-tru "B-Tree")
             :description  (deferred-tru "Default. Best for equality and range queries on sortable data; use it for most columns you filter, sort, or join by.")
             :fields       [driver.common/index-name-field
                            driver.common/index-unique-field
                            (assoc driver.common/index-columns-field :directions true)]}
     :gin   {:lifecycle    :standalone
             :display-name (deferred-tru "GIN")
             :description  (deferred-tru "For values with multiple components. Best for full-text search, JSONB, and arrays—when you''re searching inside a value.")
             :fields       name+cols}
     :gist  {:lifecycle    :standalone
             :display-name (deferred-tru "GiST")
             :description  (deferred-tru "For geometric, spatial, and range data. Best for \"nearest neighbor\" and overlap queries, like geographic data (PostGIS) or range types.")
             :fields       name+cols}
     :brin  {:lifecycle    :standalone
             :display-name (deferred-tru "BRIN")
             :description  (deferred-tru "Tiny and low-overhead. Best for large tables where values correlate with physical row order, like timestamps in an append-only log.")
             :fields       name+cols}}))

(defn- pg-index-column-sql
  "Quote one indexed column; append its `ASC`/`DESC` direction only for btree, the one method where ordering matters."
  [driver btree? {col-name :name :keys [direction]}]
  (cond-> (sql.u/quote-name driver :field col-name)
    (and btree? direction) (str " " (u/upper-case-en (name direction)))))

(defmethod driver/compile-create-index :postgres
  [driver schema table {index-name :name, :keys [kind columns unique if-not-exists]}]
  (let [btree? (= kind :btree)
        target (apply sql.u/quote-name driver :table (if (not-empty schema) [schema table] [table]))
        cols   (str/join ", " (map #(pg-index-column-sql driver btree? %) columns))]
    ;; btree is the default access method, so we omit `USING btree` and emit `USING <method>` only for the others.
    ;; UNIQUE is btree-only.
    [[(format "CREATE %sINDEX %s%s ON %s %s(%s)"
              (if (and btree? unique) "UNIQUE " "")
              (if if-not-exists "IF NOT EXISTS " "")
              (sql.u/quote-name driver :field index-name)
              target
              (if btree? "" (format "USING %s " (name kind)))
              cols)]]))

(defmethod driver/refresh-table-stats! :postgres
  [driver database schema table _transform-type]
  (let [qtable (apply sql.u/quote-name driver :table (if (not-empty schema) [schema table] [table]))]
    (driver/execute-raw-queries! driver
                                 (driver/connection-spec driver database)
                                 [[(format "ANALYZE %s" qtable)]])))

(defn- index-array->vec
  [^Array a]
  (when a (vec (.getArray a))))

(defn- pg-index-row->index
  [{:keys [index_name access_method is_unique is_primary is_valid
           key_columns include_columns partial_predicate definition]}]
  {:name              index_name
   ;; On Postgres the access method is the kind: a btree index is kind :btree.
   :kind              (keyword access_method)
   :access-method     access_method
   :is-unique         is_unique
   :is-primary        is_primary
   :is-valid          is_valid
   :key-columns       (index-array->vec key_columns)
   :include-columns   (index-array->vec include_columns)
   :partial-predicate partial_predicate
   :definition        definition})

;; `indkey` is a 0-based `int2vector`; `indnkeyatts` (PG 11+) splits the key columns from the trailing INCLUDE
;; columns. A blank schema falls back to the connection's `current_schema()`. The arrays are read into Clojure vectors
;; via `:row-fn` while the result set is still open, so we never touch a `PgArray` after the connection closes.
(defmethod driver/fetch-table-indexes :postgres
  [_driver database schema table]
  (jdbc/query
   (sql-jdbc.conn/db->pooled-connection-spec database)
   ["SELECT i.relname                              AS index_name,
                 am.amname                              AS access_method,
                 ix.indisunique                         AS is_unique,
                 ix.indisprimary                        AS is_primary,
                 ix.indisvalid                          AS is_valid,
                 pg_get_expr(ix.indpred, ix.indrelid)   AS partial_predicate,
                 pg_get_indexdef(ix.indexrelid)         AS definition,
                 ARRAY(SELECT COALESCE(a.attname, pg_get_indexdef(ix.indexrelid, k.ord::int, true))
                       FROM unnest(ix.indkey[0:ix.indnkeyatts - 1]) WITH ORDINALITY AS k(attnum, ord)
                       LEFT JOIN pg_attribute a ON a.attrelid = ix.indrelid AND a.attnum = k.attnum
                       ORDER BY k.ord)                  AS key_columns,
                 ARRAY(SELECT a.attname
                       FROM unnest(ix.indkey[ix.indnkeyatts : ix.indnatts - 1]) WITH ORDINALITY AS k(attnum, ord)
                       LEFT JOIN pg_attribute a ON a.attrelid = ix.indrelid AND a.attnum = k.attnum
                       ORDER BY k.ord)                  AS include_columns
          FROM pg_index ix
          JOIN pg_class     c  ON c.oid  = ix.indrelid
          JOIN pg_class     i  ON i.oid  = ix.indexrelid
          JOIN pg_namespace n  ON n.oid  = c.relnamespace
          JOIN pg_am        am ON am.oid = i.relam
          WHERE n.nspname = COALESCE(?, current_schema()) AND c.relname = ?
          ORDER BY i.relname"
    (not-empty schema) table]
   {:row-fn pg-index-row->index}))

(defmethod driver/extra-info :postgres
  [_driver]
  {:providers [{:name "Aiven" :pattern "\\.aivencloud\\.com$"}
               {:name "Amazon RDS" :pattern "\\.rds\\.amazonaws\\.com$"}
               {:name "Azure" :pattern "\\.postgres\\.database\\.azure\\.com$"}
               {:name "Crunchy Data" :pattern "\\.db\\.postgresbridge\\.com$"}
               {:name "DigitalOcean" :pattern "db\\.ondigitalocean\\.com$"}
               {:name "Fly.io" :pattern "\\.fly\\.dev$"}
               {:name "Neon" :pattern "\\.neon\\.tech$"}
               {:name "PlanetScale" :pattern "\\.psdb\\.cloud$"}
               {:name "Railway" :pattern "\\.railway\\.app$"}
               {:name "Render" :pattern "\\.render\\.com$"}
               {:name "Scaleway" :pattern "\\.scw\\.cloud$"}
               {:name "Supabase" :pattern "(pooler\\.supabase\\.com|\\.supabase\\.co)$"}
               {:name "Timescale" :pattern "(\\.tsdb\\.cloud|\\.timescale\\.com)$"}]
   :field-groups [{:id "host-and-port"
                   :container-style "host-and-port-section"}]})

;; Custom nippy handling for PGobject to enable proper caching of postgres domains in arrays (#55301)

(nippy/extend-freeze PGobject :postgres/PGobject
  [^PGobject obj ^DataOutput data-output]
  (nippy/freeze-to-out! data-output (.getType obj))
  (nippy/freeze-to-out! data-output (.getValue obj)))

(nippy/extend-thaw :postgres/PGobject
  [^DataInput data-input]
  (let [type  (nippy/thaw-from-in! data-input)
        value (nippy/thaw-from-in! data-input)]
    (doto (PGobject.) (.setType type) (.setValue value))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                         Workspace Isolation                                                    |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- current-login [conn]
  (:current_user (first (jdbc/query conn ["SELECT current_user"]))))

(defn- public-create-grant?
  "True if `schema-name` grants CREATE to the PUBLIC pseudo-role on PostgreSQL.

   When this is the case, REVOKE-ing CREATE from the workspace user is a no-op:
   the user still inherits CREATE through PUBLIC, can create tables in input
   schemas, and the resulting orphaned objects make `DROP USER` fail at
   deprovisioning time. Workspace isolation can't enforce read-only on input
   schemas in this state.

   Historical default on PostgreSQL ≤14; PostgreSQL 15 changed the default to
   drop CREATE for PUBLIC on `public`. Redshift uses a different check (see
   the redshift driver)."
  [conn schema-name]
  (boolean (seq (jdbc/query conn [(str "SELECT 1 FROM pg_catalog.pg_namespace n "
                                       "CROSS JOIN LATERAL pg_catalog.aclexplode(n.nspacl) a "
                                       "WHERE n.nspname = ?::text AND a.grantee = 0 AND a.privilege_type = 'CREATE'")
                                  schema-name]))))

(defn raise-public-create-grant!
  "Throw the standard ex-info for the public-CREATE-grant pre-condition. Shared
   between drivers (Postgres uses [[public-create-grant?]]; Redshift uses its
   own check via `SVV_SCHEMA_PRIVILEGES`)."
  [schema-name]
  (let [quoted-schema (quote-schema schema-name)]
    (throw (ex-info (format (str "Schema %s grants CREATE to PUBLIC. This breaks workspace "
                                 "isolation. Run `REVOKE CREATE ON SCHEMA %s FROM PUBLIC` and retry.")
                            quoted-schema quoted-schema)
                    {:status-code 412
                     :schema schema-name}))))

(defn assert-no-public-create-grant!
  "Throws when `schema-name` has CREATE granted to PUBLIC on PostgreSQL. Called
   from `grant-workspace-read-access!` for each input schema being granted."
  [conn schema-name]
  (when (public-create-grant? conn schema-name)
    (raise-public-create-grant! schema-name)))

(defn schema-missing-usage-grant-option?
  "True when the current PostgreSQL user does not hold `USAGE WITH GRANT OPTION`
   on `schema-name`. Without it, our `GRANT USAGE ON SCHEMA … TO <user>` silently
   no-ops and the workspace user can't resolve table names at all."
  [conn schema-name]
  (let [row (first (jdbc/query
                    conn
                    [(str "SELECT pg_catalog.has_schema_privilege(current_user, ?::text, 'USAGE WITH GRANT OPTION') "
                          "AS can_grant")
                     schema-name]))]
    (not (:can_grant row))))

(defn raise-missing-usage-grant-option!
  "Throw the standard ex-info for the schema-USAGE-grant-option pre-condition, naming the fix for `login`."
  [login schema-name]
  (let [quoted-schema (quote-schema schema-name)]
    (throw (ex-info (format (str "The admin connection's login %s lacks USAGE WITH GRANT OPTION on schema %s. "
                                 "Cannot grant USAGE to the workspace user. Have the schema owner "
                                 "run `GRANT USAGE ON SCHEMA %s TO %s WITH GRANT OPTION` "
                                 "and retry.")
                            (quote-field login) quoted-schema quoted-schema (quote-field login))
                    {:status-code 412
                     :schema      schema-name}))))

(defn assert-has-usage-grant-option!
  "Throws when the current PostgreSQL user lacks `USAGE WITH GRANT OPTION` on
   `schema-name`. Called from `grant-workspace-read-access!` per input schema."
  [conn schema-name]
  (when (schema-missing-usage-grant-option? conn schema-name)
    (raise-missing-usage-grant-option! (current-login conn) schema-name)))

(defn tables-missing-grant-option
  "Return objects in `schema-name` for which the current PostgreSQL user does
   *not* hold `SELECT WITH GRANT OPTION`. Probes tables, partitioned tables,
   views, materialized views, and foreign tables — the same `relkind`s touched
   by `GRANT SELECT ON ALL TABLES IN SCHEMA`. `GRANT` silently no-ops on objects
   the connection user can't re-grant, so we check up front to fail fast."
  [conn schema-name]
  (jdbc/query
   conn
   [(str "SELECT n.nspname AS schema, c.relname AS object "
         "FROM pg_catalog.pg_class c "
         "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace "
         "WHERE n.nspname = ?::text "
         "  AND c.relkind IN ('r','p','v','m','f') "
         "  AND NOT pg_catalog.has_table_privilege(current_user, c.oid, 'SELECT WITH GRANT OPTION') "
         "ORDER BY c.relname")
    schema-name]))

(defn raise-missing-grant-option!
  "Throw the standard ex-info for the SELECT-WITH-GRANT-OPTION pre-condition,
   naming the objects `login` cannot re-grant SELECT on."
  [login schema-name objects]
  (let [qualified     (map #(str (quote-schema (:schema %)) "." (quote-table (:object %)))
                           objects)
        quoted-schema (quote-schema schema-name)]
    (throw (ex-info (format (str "The admin connection's login %s lacks SELECT WITH GRANT OPTION on %d object(s) in "
                                 "schema %s: %s. Cannot grant SELECT to the workspace user. "
                                 "Have the object owner run `GRANT SELECT ON ALL TABLES IN SCHEMA "
                                 "%s TO %s WITH GRANT OPTION` and retry.")
                            (quote-field login)
                            (count objects)
                            quoted-schema
                            (str/join ", " qualified)
                            quoted-schema
                            (quote-field login))
                    {:status-code 412
                     :schema      schema-name
                     :objects     (vec qualified)}))))

(defn assert-has-grant-option!
  "Throws when the current PostgreSQL user lacks `SELECT WITH GRANT OPTION` on
   any table/view in `schema-name`. Called from `grant-workspace-read-access!`
   per input schema alongside [[assert-no-public-create-grant!]] — without the
   grant option, our `GRANT SELECT ON ALL TABLES IN SCHEMA` silently skips the
   objects and the workspace user can't read them."
  [conn schema-name]
  (when-let [missing (seq (tables-missing-grant-option conn schema-name))]
    (raise-missing-grant-option! (current-login conn) schema-name missing)))

(defn unmemberable-owners-in-schema
  "Return distinct roles owning objects in `schema-name` whose privileges the
   current PostgreSQL user does not inherit. Grant issues
   `ALTER DEFAULT PRIVILEGES FOR ROLE <owner>` for each owner, and Postgres
   refuses that for a role whose privileges the current user lacks: from
   Postgres 16 a membership `WITH INHERIT FALSE` is not enough, hence `'USAGE'`
   rather than `'MEMBER'`.

   PostgreSQL-only: the query relies on `pg_has_role`'s implicit overload
   resolution (`name, oid, text`), which Redshift's planner rejects."
  [conn schema-name]
  (jdbc/query
   conn
   [(str "SELECT DISTINCT pg_catalog.pg_get_userbyid(c.relowner) AS owner "
         "FROM pg_catalog.pg_class c "
         "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace "
         "WHERE n.nspname = ?::text "
         "  AND c.relkind IN ('r','p','v','m','f') "
         "  AND NOT pg_catalog.pg_has_role(current_user, c.relowner, 'USAGE') "
         "ORDER BY owner")
    schema-name]))

(defn- other-owners-in-schema
  "Distinct roles other than the current user that own a relation in `schema-name`: the owners
  [[unmemberable-owners-in-schema]] checks."
  [conn schema-name]
  (map :owner (jdbc/query
               conn
               [(str "SELECT DISTINCT pg_catalog.pg_get_userbyid(c.relowner) AS owner "
                     "FROM pg_catalog.pg_class c "
                     "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace "
                     "WHERE n.nspname = ?::text "
                     "  AND c.relkind IN ('r','p','v','m','f') "
                     "  AND c.relowner <> (SELECT oid FROM pg_catalog.pg_roles WHERE rolname = current_user) "
                     "ORDER BY owner")
                schema-name])))

(defn- server-version-num [conn]
  (:v (first (jdbc/query conn ["SELECT pg_catalog.current_setting('server_version_num')::int AS v"]))))

(defn raise-unmemberable-default-priv-owners!
  "Throw the standard ex-info for the ALTER-DEFAULT-PRIVILEGES pre-condition,
   naming the owner roles that `login`, the admin connection's login, cannot
   target with `FOR ROLE`. The message names `login` rather than CURRENT_USER,
   which would be whoever runs the fix."
  [login schema-name owners server-version]
  (let [owner-names   (map :owner owners)
        quoted-schema (quote-schema schema-name)
        ;; from Postgres 16 a membership may not inherit, and granting it again without the option changes nothing
        grant-format  (if (<= 160000 server-version) "GRANT %s TO %s WITH INHERIT TRUE;" "GRANT %s TO %s;")
        grants        (str/join " "
                                (map #(format grant-format (quote-field %) (quote-field login))
                                     owner-names))]
    (throw (ex-info (format (str "The admin connection's login %s lacks the privileges of %d role(s) owning objects in "
                                 "schema %s: %s. The workspace user would lose access to "
                                 "future tables created by these roles. As a superuser, or a role with ADMIN "
                                 "OPTION on those roles, run `%s` and retry.")
                            (quote-field login) (count owners) quoted-schema (str/join ", " owner-names) grants)
                    {:status-code 412
                     :schema      schema-name
                     :owners      (vec owner-names)}))))

(defn assert-can-alter-default-privileges!
  "Throws when objects in `schema-name` are owned by roles whose privileges the
   current user does not inherit, since grant's
   `ALTER DEFAULT PRIVILEGES FOR ROLE <owner> IN SCHEMA …` for each owner would
   fail. Default privileges cover only tables their target role creates, so a
   role that owns no relation in the schema at grant time, or a member of an
   owner role creating a table as itself, is not covered."
  [conn schema-name]
  (when-let [missing (seq (unmemberable-owners-in-schema conn schema-name))]
    (raise-unmemberable-default-priv-owners! (current-login conn) schema-name missing (server-version-num conn))))

(defn- table-creators
  "The roles that own a relation in `schema`, own `schema`, or hold CREATE on it directly. Their database-wide default
  privileges apply to tables they create there. Members of these roles can create tables there too, and are not
  included."
  [conn schema]
  (map :owner (jdbc/query conn [(str "WITH n AS (SELECT oid, nspowner, nspacl FROM pg_catalog.pg_namespace "
                                     "           WHERE nspname = ?::text), "
                                     "r AS (SELECT c.relowner AS role FROM pg_catalog.pg_class c, n "
                                     "      WHERE c.relnamespace = n.oid AND c.relkind IN ('r','p','v','m','f') "
                                     "      UNION SELECT nspowner FROM n "
                                     "      UNION SELECT a.grantee FROM n, pg_catalog.aclexplode(n.nspacl) a "
                                     "      WHERE a.privilege_type = 'CREATE' AND a.grantee <> 0) "
                                     "SELECT pg_catalog.pg_get_userbyid(role) AS owner FROM r ORDER BY 1")
                                schema])))

(def ^:private public-write-privileges
  "Privileges that let a grantee change a table or act through its owner: TRIGGER runs the grantee's function as
  whoever writes the table, and REFERENCES can block the owner's writes. MAINTAIN exists from Postgres 17."
  "('INSERT', 'UPDATE', 'DELETE', 'TRUNCATE', 'TRIGGER', 'REFERENCES', 'MAINTAIN')")

(defn- public-writes
  "Every grant to PUBLIC that lets the workspace user write to a table in `schema`, now or once it is created: on a
  table, on a sequence, on a column, or in the default privileges of the schema or, for one of `creators`, of the
  whole database."
  [conn schema creators]
  (let [privileges      "string_agg(DISTINCT a.privilege_type, ', ' ORDER BY a.privilege_type) AS privileges "
        public          (str "a.grantee = 0 AND a.privilege_type IN " public-write-privileges " ")
        public-sequence "a.grantee = 0 AND a.privilege_type IN ('UPDATE', 'USAGE') "]
    (->> (jdbc/query
          conn
          [(str "SELECT 'table' AS kind, c.relname AS object, NULL AS col, NULL AS for_role, " privileges
                "FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace "
                "CROSS JOIN LATERAL pg_catalog.aclexplode(c.relacl) a "
                "WHERE n.nspname = ?::text AND c.relkind <> 'S' AND " public "GROUP BY c.relname "
                "UNION ALL "
                ;; nextval and setval change a sequence
                "SELECT 'sequence', c.relname, NULL, NULL, " privileges
                "FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace "
                "CROSS JOIN LATERAL pg_catalog.aclexplode(c.relacl) a "
                "WHERE n.nspname = ?::text AND c.relkind = 'S' AND " public-sequence "GROUP BY c.relname "
                "UNION ALL "
                "SELECT 'column', c.relname, att.attname, NULL, " privileges
                "FROM pg_catalog.pg_attribute att JOIN pg_catalog.pg_class c ON c.oid = att.attrelid "
                "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace "
                "CROSS JOIN LATERAL pg_catalog.aclexplode(att.attacl) a "
                "WHERE n.nspname = ?::text AND NOT att.attisdropped AND " public "GROUP BY c.relname, att.attname "
                "UNION ALL "
                "SELECT CASE WHEN d.defaclnamespace = 0 THEN 'database default' ELSE 'schema default' END "
                "       || CASE WHEN d.defaclobjtype = 'S' THEN ' sequences' ELSE '' END, "
                "       NULL, NULL, pg_catalog.pg_get_userbyid(d.defaclrole), " privileges
                "FROM pg_catalog.pg_default_acl d CROSS JOIN LATERAL pg_catalog.aclexplode(d.defaclacl) a "
                "WHERE ((d.defaclobjtype = 'r' AND " public ") OR (d.defaclobjtype = 'S' AND " public-sequence ")) "
                "  AND d.defaclnamespace IN (0, (SELECT oid FROM pg_catalog.pg_namespace WHERE nspname = ?::text)) "
                "GROUP BY d.defaclrole, d.defaclnamespace, d.defaclobjtype "
                "ORDER BY 1, 2, 3, 4")
           schema schema schema schema])
         (filter #(or (not (str/starts-with? (:kind %) "database default"))
                      (contains? (set creators) (:for_role %)))))))

(defn- public-write-label [{:keys [kind object col for_role]}]
  (case kind
    "table"                      object
    "sequence"                   (str "sequence " object)
    "column"                     (str object "." col)
    "schema default"             (str "default privileges for " for_role)
    "schema default sequences"   (str "default sequence privileges for " for_role)
    "database default"           (str "database-wide default privileges for " for_role)
    "database default sequences" (str "database-wide default sequence privileges for " for_role)))

(defn- public-write-revoke [schema {:keys [kind object col for_role privileges]}]
  (let [table #(str (quote-schema schema) "." (quote-table object))]
    (case kind
      "table"                      (format "REVOKE %s ON TABLE %s FROM PUBLIC;" privileges (table))
      "sequence"                   (format "REVOKE %s ON SEQUENCE %s FROM PUBLIC;" privileges (table))
      "column"                     (format "REVOKE %s (%s) ON TABLE %s FROM PUBLIC;" privileges (quote-field col) (table))
      "schema default"             (format "ALTER DEFAULT PRIVILEGES FOR ROLE %s IN SCHEMA %s REVOKE %s ON TABLES FROM PUBLIC;"
                                           (quote-field for_role) (quote-schema schema) privileges)
      "schema default sequences"   (format (str "ALTER DEFAULT PRIVILEGES FOR ROLE %s IN SCHEMA %s REVOKE %s ON SEQUENCES "
                                                "FROM PUBLIC;")
                                           (quote-field for_role) (quote-schema schema) privileges)
      "database default"           (format "ALTER DEFAULT PRIVILEGES FOR ROLE %s REVOKE %s ON TABLES FROM PUBLIC;"
                                           (quote-field for_role) privileges)
      "database default sequences" (format "ALTER DEFAULT PRIVILEGES FOR ROLE %s REVOKE %s ON SEQUENCES FROM PUBLIC;"
                                           (quote-field for_role) privileges))))

(defn- check-no-public-writes!
  "The workspace user can write to an input table that grants a write privilege to PUBLIC, and no REVOKE from the
  workspace user takes that back. Throws a 412 naming each such grant in `schema`, with the REVOKE that removes it."
  [conn schema]
  (when-let [grants (seq (public-writes conn schema (table-creators conn schema)))]
    (throw (ex-info (format (str "%d grant(s) let PUBLIC write to tables in schema %s: %s. As the owner of each table "
                                 "and the role of each default privilege named, or a superuser, run `%s` and retry.")
                            (count grants) (quote-schema schema) (str/join ", " (map public-write-label grants))
                            (str/join " " (map #(public-write-revoke schema %) grants)))
                    {:status-code 412, :schema schema, :objects (mapv public-write-label grants)}))))

;;; Isolation limit: PostgreSQL's permission model lets a user receive privileges
;;; either directly or through PUBLIC (the implicit pseudo-role every login is a
;;; member of). REVOKE-ing a privilege from a specific user only removes their
;;; *direct* grant — it can't override a PUBLIC grant. So a schema that grants
;;; CREATE to PUBLIC (most commonly `public` itself, on PostgreSQL ≤14 where that
;;; was the default), or a table that grants a write to PUBLIC, leaks through
;;; any grant this code makes. init refuses (412) a cluster where PUBLIC can
;;; create objects in any database the workspace user may connect to, and
;;; [[grant-workspace-read-access!]] refuses input schemas PUBLIC can write to.

(def ^:private workspace-lock-timeout
  "How long workspace DDL waits for a lock: a session holding one, such as a workspace user's, cannot hang it."
  "30s")

(defn- start-workspace-transaction!
  "Runs first in every transaction of the workspace methods. Pins search_path to `pg_catalog, pg_temp`: a function or
  operator that a workspace user planted in a schema on the default search_path (`public`, in a cluster created before
  Postgres 15 or upgraded from one) would otherwise run with this login's privileges (CVE-2018-1058). Catalog
  functions are also schema-qualified where it matters. Sets `lock_timeout` to [[workspace-lock-timeout]], so that a
  lock another session holds, such as a workspace user's, fails a statement with 55P03 instead of hanging it."
  [conn]
  (jdbc/execute! conn ["SET LOCAL search_path = pg_catalog, pg_temp"])
  (jdbc/execute! conn [(format "SET LOCAL lock_timeout = '%s'" workspace-lock-timeout)]))

(defn- sql-state [t]
  (when (instance? java.sql.SQLException t)
    (.getSQLState ^java.sql.SQLException t)))

(defn- workspace-error
  "`t` as the error to rethrow: the server's own message, scrubbed of `secrets`, and a lock timeout as a 409 to retry."
  [t secrets]
  (let [t (driver.u/scrub-exceptions (driver.u/batch-exception t) secrets)]
    (if (= "55P03" (sql-state t))
      (ex-info (str "Another session holds a lock this workspace operation needs, such as a session of a workspace "
                    "user on one of its tables. The operation runs in one transaction, so nothing it ran stays. Retry "
                    "once that session ends.")
               {:status-code 409} t)
      t)))

(defn- do-in-workspace-transaction
  "Calls `(f conn)` in one transaction on `database`, in the caller's connection scope, and returns what it returns.
  Errors are rethrown through [[workspace-error]]."
  [database secrets f]
  (try
    (jdbc/with-db-transaction [conn (sql-jdbc.conn/db->pooled-connection-spec (driver.u/lib-database (:id database)))]
      (start-workspace-transaction! conn)
      (f conn))
    (catch Throwable t
      (throw (workspace-error t secrets)))))

(defn- run-workspace-ddl!
  "In a [[do-in-workspace-transaction]], call `(statements-fn conn)` for the statements to run, then run them as one
  batch. `after-fn` runs in the same transaction once the batch has, and may throw to roll it back."
  [database secrets statements-fn after-fn]
  (do-in-workspace-transaction
   database secrets
   (fn [conn]
     (let [statements (statements-fn conn)]
       (with-open [stmt (.createStatement ^Connection (jdbc/db-connection conn))]
         (doseq [^String sql statements]
           (.addBatch stmt sql))
         (.executeBatch stmt))
       (after-fn conn))))
  nil)

(defn- role-exists? [conn role]
  (boolean (seq (jdbc/query conn ["SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = ?::text" role]))))

(defn- set-password!
  "pgjdbc turns the password into a SCRAM verifier on the client, so the password itself never reaches the server,
  where a failed statement, or any DDL under log_statement=ddl, is written to the log in full."
  [conn user password]
  (.alterUserPassword ^PGConnection (.unwrap ^Connection (jdbc/db-connection conn) PGConnection)
                      ^String user (char-array password) "scram-sha-256"))

(defn- grant-membership-statement
  "Makes this login a member of the workspace user, with its privileges: so that teardown can end the user's sessions
  and drop what it owns, wherever it made it. This login gains the workspace user's privileges, never the reverse.
  Before Postgres 16, a CREATEROLE login may grant any role; from 16, the login holds ADMIN on the roles it creates,
  and memberships take INHERIT and SET options."
  [conn user]
  (if (<= 160000 (server-version-num conn))
    (format "GRANT %s TO CURRENT_USER WITH INHERIT TRUE, SET TRUE" (quote-field user))
    (format "GRANT %s TO CURRENT_USER" (quote-field user))))

(defn- role-exists-error [user cause]
  (ex-info (format (str "The warehouse already has a role named %s. It may belong to another workspace, so it was "
                        "left unchanged.")
                   (quote-field user))
           {:status-code 409, :workspace/cleanup? false, :user user}
           cause))

(defn- schema-exists? [conn schema-name]
  (boolean (seq (jdbc/query conn ["SELECT 1 FROM pg_catalog.pg_namespace WHERE nspname = ?::text" schema-name]))))

(defn- schema-exists-error [user schema-name cause]
  (ex-info (format (str "The warehouse already has a schema named %s, the name this workspace's output schema would "
                        "take. Removing a workspace drops its output schema with every table in it, and this schema "
                        "may hold tables that are not the workspace's, so it was left unchanged.")
                   (quote-schema schema-name))
           {:status-code 409, :workspace/cleanup? false, :user user, :schema schema-name}
           cause))

(defn- concurrent-init-error [user schema-name cause]
  (ex-info (format (str "Another session created a role named %s or a schema named %s at the same time. It may "
                        "belong to another workspace, so it was left unchanged.")
                   (quote-field user) (quote-schema schema-name))
           {:status-code 409, :workspace/cleanup? false, :user user, :schema schema-name}
           cause))

(defn- connectable-databases
  "The databases of the cluster that any login, the workspace user included, may connect to: those that allow
  connections and grant CONNECT to PUBLIC. template0 never allows them."
  [conn]
  (map :datname (jdbc/query conn [(str "SELECT d.datname FROM pg_catalog.pg_database d WHERE d.datallowconn "
                                       "AND d.datname <> 'template0' AND EXISTS (SELECT 1 FROM pg_catalog.aclexplode("
                                       "  COALESCE(d.datacl, pg_catalog.acldefault('d', d.datdba))) a "
                                       "  WHERE a.grantee = 0 AND a.privilege_type = 'CONNECT') "
                                       "ORDER BY d.datname")])))

(defn- current-database [conn]
  (:db (first (jdbc/query conn ["SELECT pg_catalog.current_database() AS db"]))))

(def ^:private other-database-timeouts
  "pgjdbc connection properties, in seconds, for a connection to another database of the cluster. The workspace methods
  open one per database while the caller holds the workspace database's lock, and pgjdbc sets no socket timeout by
  default, so a stalled connection would hold that lock with no bound. Longer than [[workspace-lock-timeout]], so a
  statement that waits on a lock times out first."
  {:connectTimeout 10, :socketTimeout 60})

(defn- do-in-other-database
  "Calls `(f conn)` in a transaction on database `db` of the same cluster, as the login of the caller's connection
  scope, and returns what it returns. The connection is bounded by [[other-database-timeouts]]."
  [database db f]
  (sql-jdbc.conn/do-with-connection-spec-for-testing-connection
   :postgres
   (assoc (driver.conn/effective-details (driver.u/lib-database (:id database))) :dbname db)
   (fn [spec]
     (jdbc/with-db-transaction [conn (merge spec other-database-timeouts)]
       (start-workspace-transaction! conn)
       (f conn)))))

(defn- public-create-schemas
  "The schemas of the connected database that grant CREATE to PUBLIC."
  [conn]
  (map :nspname (jdbc/query conn [(str "SELECT n.nspname FROM pg_catalog.pg_namespace n "
                                       "CROSS JOIN LATERAL pg_catalog.aclexplode(n.nspacl) a "
                                       "WHERE a.grantee = 0 AND a.privilege_type = 'CREATE' "
                                       "AND n.nspname NOT IN ('pg_catalog', 'information_schema') "
                                       "AND n.nspname NOT LIKE 'pg\\_toast%' "
                                       "ORDER BY n.nspname")])))

(defn- public-create-findings
  "`[database-name schemas]` for each of `databases`: the schemas there that grant CREATE to PUBLIC, or `:unverifiable`
  when this login cannot connect to check."
  [database conn databases]
  (let [current (current-database conn)]
    (for [db databases]
      [db (if (= db current)
            (public-create-schemas conn)
            (try
              (do-in-other-database database db #(doall (public-create-schemas %)))
              ;; any failure to check, including a name the connection guard refuses, leaves the database unverified,
              ;; and init refuses it
              (catch Exception _
                :unverifiable)))])))

(defn- public-create-databases
  "The databases of the cluster that grant CREATE to PUBLIC, where any login may create a schema."
  [conn]
  (set (map :datname (jdbc/query conn [(str "SELECT d.datname FROM pg_catalog.pg_database d "
                                            "CROSS JOIN LATERAL pg_catalog.aclexplode("
                                            "  COALESCE(d.datacl, pg_catalog.acldefault('d', d.datdba))) a "
                                            "WHERE a.grantee = 0 AND a.privilege_type = 'CREATE'")]))))

(defn- check-no-public-create-anywhere!
  "Every login, the workspace user included, can create objects in a schema that grants CREATE to PUBLIC, and can
  create a schema in a database that grants CREATE to PUBLIC, in any database it may connect to: writes outside its
  output schema, objects that keep it from being dropped, and functions or tables that shadow others for whoever runs
  with that schema on its search_path, such as a schema named after another login. In a cluster created before
  Postgres 15, or upgraded from one by pg_upgrade or a dump and restore, `public` grants CREATE to PUBLIC in every
  database. Throws a 412 naming each such database and schema, and each database this login cannot connect to check,
  with the statements that fix them."
  [database conn]
  ;; the warehouse's own database too, even when CONNECT comes from a grant to the workspace user rather than PUBLIC
  (let [current      (current-database conn)
        checked      (distinct (cons current (connectable-databases conn)))
        databases    (filter (public-create-databases conn) checked)
        findings     (doall (public-create-findings database conn checked))
        schemas      (for [[db found] findings :when (sequential? found), schema found] [db schema])
        unverifiable (for [[db found] findings :when (= :unverifiable found)] db)]
    (when (or (seq databases) (seq schemas) (seq unverifiable))
      (throw (ex-info
              (str "The workspace user could create objects outside its output schema."
                   (when (seq databases)
                     (format " These databases grant CREATE to PUBLIC, so it could create schemas there: %s."
                             (str/join ", " databases)))
                   (when (seq schemas)
                     (format " These schemas grant CREATE to PUBLIC: %s."
                             (str/join ", " (for [[db schema] schemas] (str db "." schema)))))
                   (when (some (fn [[_db schema]] (= "public" schema)) schemas)
                     (str " `public` grants it by default in a cluster created before Postgres 15, or upgraded from"
                          " one by pg_upgrade or a dump and restore."))
                   (when (seq unverifiable)
                     (format " The admin connection's login cannot connect to check these databases: %s."
                             (str/join ", " unverifiable)))
                   ;; only the grantor of a grant to PUBLIC can revoke it, and from another role REVOKE changes nothing
                   " As the owner of each database and schema named, or a superuser, run "
                   (str/join ", " (concat
                                   (for [db databases]
                                     (format "`REVOKE CREATE ON DATABASE %s FROM PUBLIC;`" (quote-field db)))
                                   (for [[db schema] schemas]
                                     (format "`REVOKE CREATE ON SCHEMA %s FROM PUBLIC;` in database %s"
                                             (quote-schema schema) (quote-field db)))
                                   (for [db unverifiable]
                                     (format "`REVOKE CONNECT ON DATABASE %s FROM PUBLIC;`" (quote-field db)))))
                   ;; init checks this database whatever its CONNECT grants, so only another database can be fixed by
                   ;; keeping the workspace user out
                   (when (some #(not= % current) (concat databases (map first schemas)))
                     (str ", or keep the workspace user out of a database other than " (quote-field current)
                          " with `REVOKE CONNECT ON DATABASE <db> FROM PUBLIC;`"))
                   ", and retry.")
              {:status-code  412
               :databases    (vec databases)
               :schemas      (vec (for [[db schema] schemas] (str db "." schema)))
               :unverifiable (vec unverifiable)})))))

(defn- check-admin-login-privileges!
  "init creates a role and a schema: without CREATEROLE or CREATE on the database, it would fail on the statement
  itself. Throws a 412 naming what to grant."
  [conn user]
  (let [login (current-login conn)
        db    (current-database conn)
        {:keys [createrole create]}
        (first (jdbc/query conn [(str "SELECT (r.rolcreaterole OR r.rolsuper) AS createrole, "
                                      "pg_catalog.has_database_privilege(current_user, pg_catalog.current_database(), "
                                      "'CREATE') AS \"create\" "
                                      "FROM pg_catalog.pg_roles r WHERE r.rolname = current_user")]))
        fixes (cond-> []
                (not createrole) (conj (format "ALTER ROLE %s CREATEROLE;" (quote-field login)))
                (not create)     (conj (format "GRANT CREATE ON DATABASE %s TO %s;" (quote-field db) (quote-field login))))]
    (when (seq fixes)
      (throw (ex-info (format (str "The admin connection's login %s lacks the privileges to create the workspace user and its "
                                   "output schema. Have a superuser run `%s` and retry.")
                              (quote-field login) (str/join " " fixes))
                      {:status-code 412, :user user})))))

(defn- check-holds-workspace-user-privileges!
  "Before Postgres 16, an admin connection login with NOINHERIT is a member of the workspace user without its
  privileges, and teardown, which needs them, would fail for good. From 16 init grants the membership WITH INHERIT
  TRUE, so the check passes there. Throws a 412, rolling back init."
  [conn user]
  (when-not (:usage (first (jdbc/query conn [(str "SELECT pg_catalog.pg_has_role(current_user, ?::text, 'USAGE') "
                                                  "AS usage")
                                             user])))
    (let [login (current-login conn)]
      (throw (ex-info (format (str "The admin connection's login %s does not inherit the privileges of the roles it is a member "
                                   "of, which removing a workspace needs. Run `ALTER ROLE %s INHERIT` and retry.")
                              (quote-field login) (quote-field login))
                      {:status-code 412, :user user})))))

(defn- grant-connect!
  "The workspace user can connect to this database: through PUBLIC, or through a grant made here, which teardown
  revokes. Throws a 412 when neither is possible."
  [conn user]
  (let [db (current-database conn)]
    (when-not (:connect (first (jdbc/query conn [(str "SELECT pg_catalog.has_database_privilege(?::text, "
                                                      "pg_catalog.current_database(), 'CONNECT') AS connect")
                                                 user])))
      (if (:grantable (first (jdbc/query conn [(str "SELECT pg_catalog.has_database_privilege(current_user, "
                                                    "pg_catalog.current_database(), 'CONNECT WITH GRANT OPTION') "
                                                    "AS grantable")])))
        (jdbc/execute! conn [(format "GRANT CONNECT ON DATABASE %s TO %s" (quote-field db) (quote-field user))])
        (let [login (current-login conn)]
          (throw (ex-info (format (str "Database %s does not grant CONNECT to PUBLIC, and the admin connection's login cannot "
                                       "grant it to the workspace user. Have the database owner run `GRANT CONNECT ON "
                                       "DATABASE %s TO %s WITH GRANT OPTION` and retry.")
                                  (quote-field db) (quote-field db) (quote-field login))
                          {:status-code 412, :user user})))))))

(defn- connection-failure?
  "Whether `t`, or a cause of it, is the connection failing. When that happens during COMMIT, the server may have
  committed. The check reads SQLStates only: [[workspace-error]] has already scrubbed any other cause to a plain
  `Exception`, and pgjdbc reports an I/O error as `08006`."
  [t]
  (some #(some-> (sql-state %) (str/starts-with? "08"))
        (take-while some? (iterate ex-cause t))))

(defn- init-error
  "`t`, from a failed init, marked so the caller does not tear the workspace down: init runs in one transaction, so
  it leaves nothing behind, and a role of the workspace user's name may be one another session has just committed. A
  connection failure once the transaction is `committing?` stays unmarked: the transaction may have committed, and its
  objects then need the teardown. A connection failure before that point committed nothing."
  [t committing?]
  (if (or (contains? (ex-data t) :workspace/cleanup?) (and committing? (connection-failure? t)))
    t
    (ex-info (ex-message t) (assoc (ex-data t) :workspace/cleanup? false) t)))

(defmethod driver/init-workspace-isolation! :postgres
  [_driver database workspace]
  (let [schema-name   (:schema workspace)
        {:keys [user password]} (:database_details workspace)
        quoted-schema (quote-schema schema-name)
        quoted-user   (quote-field user)
        ;; set once the transaction's last statement has run, so that the only step left is COMMIT
        committing?   (volatile! false)]
    (try
      (run-workspace-ddl!
       database [password]
       (fn [conn]
         (check-no-public-create-anywhere! database conn)
         ;; a role of this name may be another workspace's: taking it over would hand that workspace's grants to this
         ;; one, and cleaning up after this init would drop it
         (when (role-exists? conn user)
           (throw (role-exists-error user nil)))
         ;; a schema of this name may hold tables that are not this workspace's: teardown drops the output schema
         ;; with everything in it
         (when (schema-exists? conn schema-name)
           (throw (schema-exists-error user schema-name nil)))
         (check-admin-login-privileges! conn user)
         [(format "CREATE SCHEMA %s" quoted-schema)
          (format "CREATE USER %s" quoted-user)
          ;; Schema-level grant only (Postgres' two schema privileges):
          ;;   USAGE  - access the schema
          ;;   CREATE - create tables in it
          ;; Table DML comes from ownership (the user owns the tables it creates).
          (format "GRANT USAGE, CREATE ON SCHEMA %s TO %s" quoted-schema quoted-user)])
       (fn [conn]
         (set-password! conn user password)
         (jdbc/execute! conn [(grant-membership-statement conn user)])
         (check-holds-workspace-user-privileges! conn user)
         (grant-connect! conn user)
         (vreset! committing? true)))
      (catch java.sql.SQLException e
        ;; another session created the role or the schema between the check and the CREATE: a duplicate role or
        ;; schema, or a duplicate key in pg_authid or pg_namespace when both inserted the role or the schema at once
        (case (sql-state e)
          "42710" (throw (role-exists-error user e))
          "42P06" (throw (schema-exists-error user schema-name e))
          "23505" (throw (concurrent-init-error user schema-name e))
          (throw (init-error e @committing?))))
      (catch Throwable t
        (throw (init-error t @committing?))))))

(defn- grants-to-role
  "Every privilege `role` holds on a relation, a schema or this database, or through a schema's default privileges, as
  `{:kind :schema :object :privilege :for_role :grantor}` maps, where `:for_role` is the role whose future tables a
  default privilege covers."
  [conn role]
  (jdbc/query
   conn
   [(str "WITH r AS (SELECT oid FROM pg_catalog.pg_roles WHERE rolname = ?::text) "
         "SELECT CASE WHEN c.relkind = 'S' THEN 'sequence' ELSE 'relation' END AS kind, n.nspname AS schema, "
         "       c.relname AS object, a.privilege_type AS privilege, NULL AS for_role, "
         "       pg_catalog.pg_get_userbyid(a.grantor) AS grantor "
         "FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace "
         "CROSS JOIN LATERAL pg_catalog.aclexplode(c.relacl) a "
         "WHERE a.grantee = (SELECT oid FROM r) "
         "UNION ALL "
         "SELECT 'schema', n.nspname, NULL, a.privilege_type, NULL, pg_catalog.pg_get_userbyid(a.grantor) "
         "FROM pg_catalog.pg_namespace n CROSS JOIN LATERAL pg_catalog.aclexplode(n.nspacl) a "
         "WHERE a.grantee = (SELECT oid FROM r) "
         "UNION ALL "
         "SELECT 'default', n.nspname, NULL, a.privilege_type, pg_catalog.pg_get_userbyid(d.defaclrole), "
         "       pg_catalog.pg_get_userbyid(a.grantor) "
         "FROM pg_catalog.pg_default_acl d JOIN pg_catalog.pg_namespace n ON n.oid = d.defaclnamespace "
         "CROSS JOIN LATERAL pg_catalog.aclexplode(d.defaclacl) a "
         "WHERE a.grantee = (SELECT oid FROM r) AND d.defaclobjtype = 'r' "
         "UNION ALL "
         "SELECT 'database', NULL, d.datname, a.privilege_type, NULL, pg_catalog.pg_get_userbyid(a.grantor) "
         "FROM pg_catalog.pg_database d CROSS JOIN LATERAL pg_catalog.aclexplode(d.datacl) a "
         "WHERE d.datname = pg_catalog.current_database() AND a.grantee = (SELECT oid FROM r) "
         "ORDER BY 1, 2, 3, 4")
    role]))

(defn- revoke-statement
  "The REVOKE undoing one grant from [[grants-to-role]]. It names the privilege granted rather than ALL: Postgres
  picks the grantor of a REVOKE by its best-grantor rule, and `REVOKE ALL` can act as a different role than the GRANT
  did and miss it."
  [user {:keys [kind schema object column privilege for_role]}]
  ;; every name in double quotes, `*` included, which [[quote-table]] leaves bare
  (let [quote-always #(str \" (str/replace % "\"" "\"\"") \")]
    (case kind
      "relation" (format "REVOKE %s ON TABLE %s.%s FROM %s" privilege (quote-always schema) (quote-always object)
                         (quote-always user))
      "column"   (format "REVOKE %s (%s) ON TABLE %s.%s FROM %s" privilege (quote-always column) (quote-always schema)
                         (quote-always object) (quote-always user))
      "sequence" (format "REVOKE %s ON SEQUENCE %s.%s FROM %s" privilege (quote-always schema) (quote-always object)
                         (quote-always user))
      "database" (format "REVOKE %s ON DATABASE %s FROM %s" privilege (quote-always object) (quote-always user))
      "schema"   (format "REVOKE %s ON SCHEMA %s FROM %s" privilege (quote-always schema) (quote-always user))
      "default"  (format "ALTER DEFAULT PRIVILEGES FOR ROLE %s IN SCHEMA %s REVOKE %s ON TABLES FROM %s"
                         (quote-always for_role) (quote-always schema) privilege (quote-always user)))))

(defn- end-sessions!
  "Ends every session of `user` that this login may end: all of them, since it holds the user's privileges."
  [conn user]
  (jdbc/query conn [(str "SELECT pg_catalog.pg_terminate_backend(pid) AS ended FROM pg_catalog.pg_stat_activity "
                         "WHERE usename = ?::text AND pg_catalog.pg_has_role(current_user, usesysid, 'USAGE')")
                    user]))

(defn- other-members
  "The roles other than this login that are members of `user`."
  [conn user]
  (map :member (jdbc/query conn [(str "SELECT m.rolname AS member FROM pg_catalog.pg_auth_members am "
                                      "JOIN pg_catalog.pg_roles r ON r.oid = am.roleid "
                                      "JOIN pg_catalog.pg_roles m ON m.oid = am.member "
                                      "WHERE r.rolname = ?::text AND m.rolname <> current_user ORDER BY 1")
                                 user])))

(defn- reclaim-membership!
  "This login is a member of the user again, and no other role is. Before Postgres 16 a role administers its own
  membership, so the user may have revoked this login's membership, which teardown needs, or granted itself to another
  role, which could then act as it."
  [conn user]
  (jdbc/execute! conn [(grant-membership-statement conn user)])
  (when (> 160000 (server-version-num conn))
    (doseq [member (other-members conn user)]
      (jdbc/execute! conn [(format "REVOKE %s FROM %s" (quote-field user) (quote-field member))]))))

(def ^:private lock-out-attempts 3)

(defn- lock-timeout? [e]
  (= "55P03" (sql-state (ex-cause e))))

(defn- lock-out-workspace-user!
  "The user can no longer log in. A session of the user that holds its own role row, such as an uncommitted
  `ALTER ROLE` on itself, would make NOLOGIN wait out the lock timeout: its sessions are ended first, and again after
  each timeout."
  [step user]
  (step #(end-sessions! % user))
  (loop [attempt 1]
    (let [locked-out? (try
                        (step #(jdbc/execute! % [(format "ALTER ROLE %s NOLOGIN" (quote-field user))]))
                        true
                        (catch clojure.lang.ExceptionInfo e
                          (if (and (lock-timeout? e) (< attempt lock-out-attempts))
                            false
                            (throw e))))]
      (when-not locked-out?
        (step #(end-sessions! % user))
        (recur (inc attempt))))))

(def ^:private session-exit-wait-ms
  "How long teardown waits for the workspace user's sessions to exit once they are told to."
  5000)

(defn- check-no-sessions-left!
  "Throws a 409 while any session of `user` is still open: teardown must not leave one holding what it is about to
  revoke or drop."
  [database user]
  (loop [waited 0]
    (let [sessions (do-in-workspace-transaction
                    database []
                    (fn [conn]
                      ;; NOLOGIN has committed, so a session ended here cannot come back
                      (end-sessions! conn user)
                      (:n (first (jdbc/query conn [(str "SELECT count(*) AS n FROM pg_catalog.pg_stat_activity "
                                                        "WHERE usename = ?::text AND pid <> pg_catalog.pg_backend_pid()")
                                                   user])))))]
      (cond
        (zero? sessions)                nil
        (< waited session-exit-wait-ms) (do (Thread/sleep 250) (recur (+ waited 250)))
        :else
        (throw (ex-info (format (str "%d session(s) of workspace user %s are still open, and this login could not end "
                                     "them. The user can no longer log in and has lost its grants outside its output "
                                     "schema. As a superuser, end them with `SELECT pg_terminate_backend(pid) FROM "
                                     "pg_stat_activity WHERE usename = '%s'`, then retry.")
                                sessions (quote-field user) user)
                        {:status-code 409, :user user, :sessions sessions}))))))

(defn- revoke-grants!
  "Revokes every grant to `user` outside its output schema, each REVOKE under its own savepoint: one this login cannot
  make (a grant from a role it cannot act for) leaves the rest revoked, and `DROP USER` then fails naming it."
  [conn user output-schema]
  (doseq [grant (remove #(= output-schema (:schema %)) (grants-to-role conn user))]
    (jdbc/execute! conn ["SAVEPOINT workspace_revoke"])
    (try
      (jdbc/execute! conn [(revoke-statement user grant)])
      (jdbc/execute! conn ["RELEASE SAVEPOINT workspace_revoke"])
      (catch java.sql.SQLException e
        (log/warnf "Could not revoke %s from workspace user %s: %s" (pr-str grant) user (ex-message e))
        (jdbc/execute! conn ["ROLLBACK TO SAVEPOINT workspace_revoke"])))))

(defn- drop-user-error
  "`DROP USER` failing on objects the user still owns or privileges it still holds, often in another database, as a 409
  naming them."
  [user ^Throwable e]
  (let [e        (driver.u/batch-exception e)
        template (case (sql-state e)
                   "2BP01" (str "Workspace user %1$s cannot be dropped yet: %2$s. It can no longer log in and holds no "
                                "grant from this login, which has run `DROP OWNED BY %1$s` in every database it may "
                                "connect to. As a superuser, run `DROP OWNED BY %1$s` in each database named, then "
                                "retry.")
                   "42501" (str "This login may not drop workspace user %1$s: %2$s. It can no longer log in and holds "
                                "no grant from this login. This login needs the privileges of the workspace user. As a "
                                "superuser, make it a member that inherits them: from Postgres 16 `GRANT %1$s TO "
                                "<login> WITH INHERIT TRUE`, before 16 `GRANT %1$s TO <login>` and `ALTER ROLE <login> "
                                "INHERIT`. Then retry.")
                   nil)]
    (if template
      (ex-info (format template (quote-field user) (str/replace (str/trim (ex-message e)) #"\.$" ""))
               {:status-code 409, :user user}
               e)
      e)))

(defmethod driver/destroy-workspace-isolation! :postgres
  [_driver database workspace]
  (let [schema-name (:schema workspace)
        user        (-> workspace :database_details :user)
        step        (fn [f] (do-in-workspace-transaction database [] (fn [conn] (when (role-exists? conn user) (f conn)))))]
    ;; each step commits on its own, so a later failure leaves the user locked out and without access outside its
    ;; output schema
    (step #(reclaim-membership! % user))
    (lock-out-workspace-user! step user)
    ;; before waiting on sessions, so that one that stays open has lost its access to input schemas
    (step #(revoke-grants! % user schema-name))
    (when (step (constantly true))
      (check-no-sessions-left! database user))
    (do-in-workspace-transaction
     database []
     #(jdbc/execute! % [(format "DROP SCHEMA IF EXISTS %s CASCADE" (quote-schema schema-name))]))
    ;; what it made in another database it may connect to, such as a large object, would keep DROP USER from succeeding
    (when (step (constantly true))
      (doseq [db (do-in-workspace-transaction database [] #(remove #{(current-database %)} (connectable-databases %)))]
        (try
          (do-in-other-database database db #(jdbc/execute! % [(format "DROP OWNED BY %s" (quote-field user))]))
          (catch Exception e
            (log/warnf "Could not run DROP OWNED BY %s in database %s: %s" user db (ex-message e))))))
    (try
      ;; this login holds the user's privileges, so DROP OWNED reaches everything it made in this database
      (step (fn [conn]
              (jdbc/execute! conn [(format "DROP OWNED BY %s" (quote-field user))])
              (jdbc/execute! conn [(format "DROP USER %s" (quote-field user))])))
      (catch java.sql.SQLException e
        (throw (drop-user-error user e))))
    nil))

(defn- grant-workspace-read-access-sqls
  "Build the sequence of SQL statements that grant `username` read access to every
  table in each schema of `owners-by-schema`, a map of input schema to the roles
  other than the granting role that own a relation in it. Per schema we emit:
  USAGE on the schema, SELECT on all existing tables in the schema, and an
  ALTER DEFAULT PRIVILEGES covering future tables created by the granting role
  and, with FOR ROLE, by each of those owners. Default privileges apply only to
  tables their target role creates."
  [username owners-by-schema]
  (let [quoted-user (quote-field username)]
    (mapcat (fn [[s owners]]
              (let [quoted-schema (quote-schema s)]
                (concat
                 [(format "GRANT USAGE ON SCHEMA %s TO %s" quoted-schema quoted-user)
                  (format "GRANT SELECT ON ALL TABLES IN SCHEMA %s TO %s" quoted-schema quoted-user)
                  (format "ALTER DEFAULT PRIVILEGES IN SCHEMA %s GRANT SELECT ON TABLES TO %s"
                          quoted-schema quoted-user)]
                 (for [owner owners]
                   (format "ALTER DEFAULT PRIVILEGES FOR ROLE %s IN SCHEMA %s GRANT SELECT ON TABLES TO %s"
                           (quote-field owner) quoted-schema quoted-user)))))
            owners-by-schema)))

(defmethod driver/grant-workspace-read-access! :postgres
  [_driver database workspace schemas]
  (let [username (-> workspace :database_details :user)]
    ;; the preconditions run in the same transaction as the grants, with its pinned search_path, and throw before any
    ;; change. Probed per input schema, so only the schemas a workspace reads need to be locked down.
    (run-workspace-ddl!
     database [(-> workspace :database_details :password)]
     (fn [conn]
       (doseq [s (set schemas)]
         (assert-no-public-create-grant!       conn s)
         (check-no-public-writes!              conn s)
         (assert-has-usage-grant-option!       conn s)
         (assert-has-grant-option!             conn s)
         (assert-can-alter-default-privileges! conn s))
       (grant-workspace-read-access-sqls username (into {} (map (juxt identity #(other-owners-in-schema conn %)))
                                                        (set schemas))))
     (constantly nil))))

(defn- column-grants-to-role
  "Every column privilege `role` holds, as `{:kind \"column\" :schema :object :column :privilege :grantor}` maps for
  [[revoke-statement]]. A REVOKE on a table reaches only the column privileges the same grantor made."
  [conn role]
  (jdbc/query
   conn
   [(str "SELECT 'column' AS kind, n.nspname AS schema, c.relname AS object, att.attname AS column, "
         "       a.privilege_type AS privilege, pg_catalog.pg_get_userbyid(a.grantor) AS grantor "
         "FROM pg_catalog.pg_attribute att "
         "JOIN pg_catalog.pg_class c ON c.oid = att.attrelid "
         "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace "
         "CROSS JOIN LATERAL pg_catalog.aclexplode(att.attacl) a "
         "WHERE a.grantee = (SELECT oid FROM pg_catalog.pg_roles WHERE rolname = ?::text) AND NOT att.attisdropped "
         "ORDER BY 2, 3, 4, 5")
    role]))

(defmethod driver/revoke-workspace-read-access! :postgres
  [_driver database workspace schemas]
  (let [user      (-> workspace :database_details :user)
        schemas   (set schemas)
        grants-in (fn [conn]
                    (for [grant (concat (grants-to-role conn user) (column-grants-to-role conn user))
                          :when (contains? schemas (:schema grant))]
                      grant))]
    ;; revokes only what the user holds, so a schema already revoked or dropped issues nothing
    (run-workspace-ddl!
     database []
     (fn [conn] (map #(revoke-statement user %) (grants-in conn)))
     ;; a REVOKE of a grant another role made is a warning, not an error, and leaves the grant; roll back rather than
     ;; report a schema removed that the user can still read
     (fn [conn]
       (when-let [left (seq (grants-in conn))]
         (throw (ex-info (format (str "Workspace user %s holds privileges that other roles granted, and this login cannot "
                                      "revoke them, so nothing was revoked. Have each grantor run its statement, then "
                                      "retry: %s")
                                 (quote-field user)
                                 (str/join "; " (map #(str "as " (quote-field (:grantor %)) ": " (revoke-statement user %))
                                                     left)))
                         {:status-code 412, :user user})))))))

(defmethod driver/llm-sql-dialect-resource :postgres [_]
  "metabot/prompts/dialects/postgresql.md")

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                     Stage 1B Zero-Data-Scan Engine Internals                                   |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- coerce-pg-stat-token
  [tok typcategory]
  (case typcategory
    "N" (or (parse-long tok)
            (when-let [d (parse-double tok)]
              (when (Double/isFinite d) d))
            tok)
    "B" (case (u/lower-case-en tok)
          ("t" "true" "1")  true
          ("f" "false" "0") false
          tok)
    tok))

(defn parse-pg-array-literal
  "Parse a 1D PostgreSQL array literal string (such as `pg_stats.most_common_vals::text` or `histogram_bounds::text`)
  into a vector of values coerced according to `typcategory` (`\"N\"` numeric, `\"B\"` boolean, or string)."
  [raw typcategory]
  (when (and (string? raw)
             (>= (count raw) 2)
             (str/starts-with? raw "{")
             (str/ends-with? raw "}")
             (not (str/starts-with? raw "{{")))
    (let [inner (subs raw 1 (dec (count raw)))]
      (if (str/blank? inner)
        []
        (loop [chars   (seq inner)
               in-q?   false
               was-q?  false
               escaped false
               cur     (StringBuilder.)
               acc     []]
          (if-not chars
            (let [tok (.toString cur)
                  v   (if (and (not was-q?) (= "NULL" tok))
                        nil
                        (coerce-pg-stat-token tok typcategory))]
              (conj acc v))
            (let [ch (first chars)]
              (cond
                escaped
                (recur (next chars) in-q? was-q? false (.append cur ch) acc)

                (and in-q? (= ch \\))
                (recur (next chars) in-q? was-q? true cur acc)

                (= ch \")
                (recur (next chars) (not in-q?) true false cur acc)

                (and (not in-q?) (= ch \,))
                (let [tok (.toString cur)
                      v   (if (and (not was-q?) (= "NULL" tok))
                            nil
                            (coerce-pg-stat-token tok typcategory))]
                  (recur (next chars) false false false (StringBuilder.) (conj acc v)))

                :else
                (recur (next chars) in-q? was-q? false (.append cur ch) acc)))))))))

(defn- compute-pg-ndv
  [n-distinct reltuples mcvs]
  (when (some? n-distinct)
    (let [nd (double n-distinct)
          rt (double (or reltuples 0.0))]
      (cond
        (>= nd 0.0) nd
        (pos? rt)   (double (max 1 (Math/round (* (- nd) rt))))
        (seq mcvs)  (double (count mcvs))
        :else       nil))))

(defn- compute-pg-min-max
  [typcategory null-frac mcvs mcfs hbs]
  (cond
    (and (= "N" typcategory) (or (seq hbs) (seq mcvs)))
    (let [nums (filter number? (concat mcvs hbs))]
      (when (seq nums)
        [(apply min nums) (apply max nums)]))

    (seq hbs)
    (let [hb-min (first hbs)
          hb-max (peek hbs)]
      (if (and (seq mcvs) (every? string? (concat mcvs [hb-min hb-max])))
        (let [sorted (sort (concat mcvs [hb-min hb-max]))]
          [(first sorted) (last sorted)])
        [hb-min hb-max]))

    (and (seq mcvs)
         (every? string? mcvs)
         (>= (+ (double (or null-frac 0.0)) (reduce + 0.0 (map double mcfs))) 0.999))
    (let [sorted (sort mcvs)]
      [(first sorted) (last sorted)])

    :else
    nil))

(defn postgres-column-stats-rows->entries
  "Pure helper combining `pg_stats` rows and `pg_enum`/`pg_attrdef` rows into Stage 1B `::column-stats-entry` maps."
  [pg-stats-rows enum-default-rows]
  (let [stats-by-col (into {}
                           (keep (fn [{:keys [table_schema table_name column_name null_frac n_distinct reltuples
                                              typcategory mcv_text mcf_text hb_text]}]
                                   (when (and (not (str/blank? table_name)) (not (str/blank? column_name)))
                                     (let [mcvs          (vec (remove nil? (parse-pg-array-literal mcv_text typcategory)))
                                           mcfs          (vec (filter number? (parse-pg-array-literal mcf_text "N")))
                                           hbs           (vec (remove nil? (parse-pg-array-literal hb_text typcategory)))
                                           mcv-entries   (when (and (seq mcvs) (= (count mcvs) (count mcfs)))
                                                           (clojure.core/mapv (fn [v f] {:value v, :frequency (double f)})
                                                                              mcvs mcfs))
                                           ndv           (compute-pg-ndv n_distinct reltuples mcvs)
                                           [min-v max-v] (compute-pg-min-max typcategory null_frac mcvs mcfs hbs)]
                                       [[table_schema table_name column_name]
                                        (cond-> {:table-schema (not-empty table_schema)
                                                 :table-name   table_name
                                                 :column-name  column_name}
                                          (some? null_frac) (assoc :null-fraction (double null_frac))
                                          (some? ndv)       (assoc :distinct-count-estimate ndv)
                                          (seq mcv-entries) (assoc :most-common-values mcv-entries)
                                          (some? min-v)     (assoc :min-value min-v)
                                          (some? max-v)     (assoc :max-value max-v)
                                          (seq hbs)         (assoc :histogram-bounds hbs))]))))
                           pg-stats-rows)
        merged       (reduce (fn [acc {:keys [table_schema table_name column_name default_expression enum_labels_str]}]
                               (if (or (str/blank? table_name) (str/blank? column_name))
                                 acc
                                 (let [k      [table_schema table_name column_name]
                                       labels (when-not (str/blank? enum_labels_str)
                                                (str/split enum_labels_str (re-pattern (str (char 31)))))
                                       base   (get acc k {:table-schema (not-empty table_schema)
                                                          :table-name   table_name
                                                          :column-name  column_name})]
                                   (assoc acc k (cond-> base
                                                  (seq labels)
                                                  (assoc :native-enum-values (vec labels))

                                                  (not (str/blank? default_expression))
                                                  (assoc :default-expression (str/trim default_expression)))))))
                             stats-by-col
                             enum-default-rows)]
    (->> (vals merged)
         (sort-by (juxt #(or (:table-schema %) "") :table-name :column-name))
         vec)))

(defmethod driver/describe-column-stats :postgres
  [driver database & {:keys [schema-names table-names]}]
  (let [non-nil-schemas (seq (remove nil? schema-names))
        non-nil-tables  (seq (remove nil? table-names))]
    (sql-jdbc.execute/do-with-connection-with-options
     driver database nil
     (fn [^Connection conn]
       (let [s-clause  (when non-nil-schemas
                         (str " AND s.schemaname IN (" (str/join ", " (repeat (count non-nil-schemas) "?")) ")"))
             t-clause  (when non-nil-tables
                         (str " AND s.tablename IN (" (str/join ", " (repeat (count non-nil-tables) "?")) ")"))
             ns-clause (when non-nil-schemas
                         (str " AND n.nspname IN (" (str/join ", " (repeat (count non-nil-schemas) "?")) ")"))
             c-clause  (when non-nil-tables
                         (str " AND c.relname IN (" (str/join ", " (repeat (count non-nil-tables) "?")) ")"))
             params    (vec (concat non-nil-schemas non-nil-tables))
             pg-stats  (driver.s/collect-capability
                        "pg_stats"
                        #(jdbc/query
                          {:connection conn}
                          (into [(str "SELECT s.schemaname AS table_schema,"
                                      " s.tablename AS table_name,"
                                      " s.attname AS column_name,"
                                      " s.null_frac AS null_frac,"
                                      " s.n_distinct AS n_distinct,"
                                      " c.reltuples AS reltuples,"
                                      " t.typcategory::text AS typcategory,"
                                      " s.most_common_vals::text AS mcv_text,"
                                      " s.most_common_freqs::text AS mcf_text,"
                                      " s.histogram_bounds::text AS hb_text"
                                      " FROM pg_catalog.pg_stats s"
                                      " JOIN pg_catalog.pg_namespace n ON n.nspname = s.schemaname"
                                      " JOIN pg_catalog.pg_class c ON c.relnamespace = n.oid AND c.relname = s.tablename"
                                      " LEFT JOIN pg_catalog.pg_attribute a"
                                      "   ON a.attrelid = c.oid AND a.attname = s.attname AND NOT a.attisdropped"
                                      " LEFT JOIN pg_catalog.pg_type t ON t.oid = a.atttypid"
                                      " WHERE NOT s.inherited"
                                      "   AND s.schemaname !~ '^information_schema|catalog_history|pg_'"
                                      s-clause
                                      t-clause)]
                                params)))
             pg-enums  (driver.s/collect-capability
                        "pg_enum_and_attrdef"
                        #(jdbc/query
                          {:connection conn}
                          (into [(str "SELECT n.nspname AS table_schema,"
                                      " c.relname AS table_name,"
                                      " a.attname AS column_name,"
                                      " pg_catalog.pg_get_expr(ad.adbin, ad.adrelid) AS default_expression,"
                                      " (SELECT string_agg(e.enumlabel, chr(31) ORDER BY e.enumsortorder)"
                                      "    FROM pg_catalog.pg_enum e"
                                      "   WHERE e.enumtypid = COALESCE(NULLIF(t.typbasetype, 0), NULLIF(t.typelem, 0), t.oid)) AS enum_labels_str"
                                      " FROM pg_catalog.pg_attribute a"
                                      " JOIN pg_catalog.pg_class c ON c.oid = a.attrelid"
                                      " JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace"
                                      " JOIN pg_catalog.pg_type t ON t.oid = a.atttypid"
                                      " LEFT JOIN pg_catalog.pg_attrdef ad ON ad.adrelid = c.oid AND ad.adnum = a.attnum"
                                      " WHERE a.attnum > 0"
                                      "   AND NOT a.attisdropped"
                                      "   AND c.relkind IN ('r', 'p', 'v', 'm', 'f')"
                                      "   AND n.nspname !~ '^information_schema|catalog_history|pg_'"
                                      "   AND (ad.oid IS NOT NULL"
                                      "        OR EXISTS (SELECT 1 FROM pg_catalog.pg_enum e"
                                      "                    WHERE e.enumtypid = COALESCE(NULLIF(t.typbasetype, 0), NULLIF(t.typelem, 0), t.oid)))"
                                      ns-clause
                                      c-clause)]
                                params)))]
         {:capabilities {"column_stats" (:capability pg-stats)
                         "native_enums" (:capability pg-enums)}
          :columns      (postgres-column-stats-rows->entries (:rows pg-stats) (:rows pg-enums))})))))

(defn postgres-usage-rows->entries
  "Pure helper combining `pg_stat_user_tables` rows and optional `pg_stat_statements` normalized query digest rows into
  Stage 1B `::table-usage-and-lineage-entry` maps."
  [stat-table-rows statement-rows]
  (let [known-tables (->> stat-table-rows
                          (keep (fn [{:keys [table_schema table_name]}]
                                  (when-not (str/blank? table_name)
                                    {:schema table_schema, :name table_name})))
                          vec)
        digest-map   (driver.s/extract-query-digest-stats known-tables statement-rows)]
    (->> stat-table-rows
         (keep (fn [{:keys [table_schema table_name read_count n_live_tup last_analyzed_at]}]
                 (when-not (str/blank? table_name)
                   (let [tkey       [(some-> table_schema not-empty u/lower-case-en) (u/lower-case-en table_name)]
                         digest     (get digest-map tkey)
                         analyzed-t (driver.s/->offset-datetime last_analyzed_at)]
                     {:table-schema (not-empty table_schema)
                      :table-name   table_name
                      :usage        (cond-> {:external_read_count_30d (long (or read_count 0))}
                                      (some? n_live_tup)                   (assoc :live_tuple_estimate (long n_live_tup))
                                      analyzed-t                           (assoc :last_analyzed_at analyzed-t)
                                      (seq (:observed_joins digest))       (assoc :observed_joins (:observed_joins digest))
                                      (seq (:observed_filter_columns digest))
                                      (assoc :observed_filter_columns (:observed_filter_columns digest)))}))))
         (sort-by (juxt #(or (:table-schema %) "") :table-name))
         vec)))

(defmethod driver/describe-usage-and-lineage :postgres
  [driver database & {:keys [schema-names table-names]}]
  (let [non-nil-schemas (seq (remove nil? schema-names))
        non-nil-tables  (seq (remove nil? table-names))]
    (sql-jdbc.execute/do-with-connection-with-options
     driver database nil
     (fn [^Connection conn]
       (let [s-clause   (when non-nil-schemas
                          (str " AND schemaname IN (" (str/join ", " (repeat (count non-nil-schemas) "?")) ")"))
             t-clause   (when non-nil-tables
                          (str " AND relname IN (" (str/join ", " (repeat (count non-nil-tables) "?")) ")"))
             params     (vec (concat non-nil-schemas non-nil-tables))
             table-stat (driver.s/collect-capability
                         "pg_stat_user_tables"
                         #(jdbc/query
                           {:connection conn}
                           (into [(str "SELECT schemaname AS table_schema,"
                                       " relname AS table_name,"
                                       " (COALESCE(seq_scan, 0) + COALESCE(idx_scan, 0)) AS read_count,"
                                       " n_live_tup,"
                                       " GREATEST(last_analyze, last_autoanalyze) AS last_analyzed_at"
                                       " FROM pg_catalog.pg_stat_user_tables"
                                       " WHERE schemaname !~ '^information_schema|catalog_history|pg_'"
                                       s-clause
                                       t-clause)]
                                 params)))
             stmt-stat  (driver.s/collect-capability
                         "pg_stat_statements"
                         #(jdbc/query
                           {:connection conn}
                           ["SELECT query, calls FROM pg_stat_statements WHERE calls > 0 ORDER BY calls DESC LIMIT 500"]))]
         {:capabilities {"table_usage"  (:capability table-stat)
                         "query_digest" (:capability stmt-stat)}
          :tables       (postgres-usage-rows->entries (:rows table-stat) (:rows stmt-stat))})))))

(defn postgres-policy-rows->entries
  "Pure helper converting PostgreSQL `pg_policy`/`pg_class` rows into Stage 1B `::table-governance-entry` maps."
  [policy-rows]
  (->> policy-rows
       (filter #(not (str/blank? (:table_name %))))
       (group-by (juxt :table_schema :table_name))
       (keep (fn [[[schema table-name] rows]]
               (let [policies (->> rows (keep :policy_name) (remove str/blank?) distinct sort vec)
                     has-rls? (boolean (or (seq policies) (clojure.core/some :rls_enabled rows)))]
                 (when has-rls?
                   {:table-schema (not-empty schema)
                    :table-name   table-name
                    :governance   (cond-> {:has_row_access_policy true}
                                    (seq policies) (assoc :policy_names policies))}))))
       (sort-by (juxt #(or (:table-schema %) "") :table-name))
       vec))

(defmethod driver/describe-governance :postgres
  [driver database & {:keys [schema-names table-names]}]
  (let [non-nil-schemas (seq (remove nil? schema-names))
        non-nil-tables  (seq (remove nil? table-names))]
    (sql-jdbc.execute/do-with-connection-with-options
     driver database nil
     (fn [^Connection conn]
       (let [ns-clause (when non-nil-schemas
                         (str " AND n.nspname IN (" (str/join ", " (repeat (count non-nil-schemas) "?")) ")"))
             c-clause  (when non-nil-tables
                         (str " AND c.relname IN (" (str/join ", " (repeat (count non-nil-tables) "?")) ")"))
             params    (vec (concat non-nil-schemas non-nil-tables))
             pol-res   (driver.s/collect-capability
                        "pg_policy"
                        #(jdbc/query
                          {:connection conn}
                          (into [(str "SELECT n.nspname AS table_schema,"
                                      " c.relname AS table_name,"
                                      " c.relrowsecurity AS rls_enabled,"
                                      " p.polname AS policy_name"
                                      " FROM pg_catalog.pg_class c"
                                      " JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace"
                                      " LEFT JOIN pg_catalog.pg_policy p ON p.polrelid = c.oid"
                                      " WHERE c.relkind IN ('r', 'p')"
                                      "   AND n.nspname !~ '^information_schema|catalog_history|pg_'"
                                      "   AND (c.relrowsecurity OR p.oid IS NOT NULL)"
                                      ns-clause
                                      c-clause
                                      " ORDER BY n.nspname, c.relname, p.polname")]
                                params)))]
         {:capabilities {"row_access_policies" (:capability pol-res)}
          :tables       (postgres-policy-rows->entries (:rows pol-res))})))))

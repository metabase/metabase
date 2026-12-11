(ns metabase.driver.clickhouse-introspection
  (:refer-clojure :exclude [empty?])
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.string :as str]
   [instaparse.combinators :as insta.c]
   [instaparse.core :as insta]
   [metabase.driver :as driver]
   [metabase.driver.connection :as driver.conn]
   [metabase.driver.ddl.interface :as ddl.i]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.driver.sql-jdbc.sync :as sql-jdbc.sync]
   [metabase.driver.sql-jdbc.sync.describe-table :as sql-jdbc.describe-table]
   [metabase.driver.sync :as driver.s]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.performance :refer [empty?]])
  (:import
   (java.sql Connection DatabaseMetaData)))

(set! *warn-on-reflection* true)

(def ^:private database-type->base-type
  (sql-jdbc.sync/pattern-based-database-type->base-type
   [[#"array"       :type/Array]
    [#"bool"        :type/Boolean]
    [#"date"        :type/Date]
    [#"date32"      :type/Date]
    [#"decimal"     :type/Decimal]
    [#"enum8"       :type/Text]
    [#"enum16"      :type/Text]
    [#"fixedstring" :type/TextLike]
    [#"float32"     :type/Float]
    [#"float64"     :type/Float]
    [#"int8"        :type/Integer]
    [#"int16"       :type/Integer]
    [#"int32"       :type/Integer]
    [#"int64"       :type/BigInteger]
    [#"ipv4"        :type/IPAddress]
    [#"ipv6"        :type/IPAddress]
    [#"map"         :type/Dictionary]
    [#"string"      :type/Text]
    [#"tuple"       :type/*]
    [#"uint8"       :type/Integer]
    [#"uint16"      :type/Integer]
    [#"uint32"      :type/Integer]
    [#"uint64"      :type/BigInteger]
    [#"uuid"        :type/UUID]]))

(defn- normalize-db-type
  [db-type]
  (cond
    ;; LowCardinality
    (str/starts-with? db-type "lowcardinality")
    (normalize-db-type (subs db-type 15 (dec (count db-type))))
    ;; Nullable
    (str/starts-with? db-type "nullable")
    (normalize-db-type (subs db-type 9 (dec (count db-type))))
    ;; for test purposes only: GMT0 is a legacy timezone;
    ;; it maps to LocalDateTime instead of OffsetDateTime
    ;; (= db-type "datetime64(3, 'gmt0')")
    ;; :type/DateTime
    ;; DateTime64
    (str/starts-with? db-type "datetime64")
    (if (> (count db-type) 13) :type/DateTimeWithLocalTZ :type/DateTime)
    ;; DateTime
    (str/starts-with? db-type "datetime")
    (if (> (count db-type) 8) :type/DateTimeWithLocalTZ :type/DateTime)
    ;; Enum*
    (str/starts-with? db-type "enum")
    :type/Text
    ;; Map
    (str/starts-with? db-type "map")
    :type/Dictionary
    ;; Tuple
    (str/starts-with? db-type "tuple")
    :type/*
    ;; JSON, JSON(<typed paths>)
    (or (= db-type "json") (str/starts-with? db-type "json("))
    :type/JSON
    ;; SimpleAggregateFunction
    (str/starts-with? db-type "simpleaggregatefunction")
    (normalize-db-type (subs db-type (+ (str/index-of db-type ",") 2) (dec (count db-type))))
    ;; _
    :else (or (database-type->base-type (keyword db-type)) :type/*)))

;; Enum8(UInt8) -> :type/Text, DateTime64(Europe/Amsterdam) -> :type/DateTime,
;; Nullable(DateTime) -> :type/DateTime, SimpleAggregateFunction(sum, Int64) -> :type/BigInteger, etc
(defmethod sql-jdbc.sync/database-type->base-type :clickhouse
  [_ database-type]
  (let [db-type (if (keyword? database-type)
                  (subs (str database-type) 1)
                  database-type)]
    (normalize-db-type (u/lower-case-en db-type))))

(defmethod sql-jdbc.sync/excluded-schemas :clickhouse [_]
  #{"system" "information_schema" "INFORMATION_SCHEMA"})

(def ^:private allowed-table-types
  (into-array String
              ["TABLE" "VIEW" "FOREIGN TABLE" "REMOTE TABLE" "DICTIONARY"
               "MATERIALIZED VIEW" "MEMORY TABLE" "LOG TABLE"]))

(defn- tables-set
  [tables]
  (set
   (for [table tables]
     (let [remarks         (:remarks table)
           normalized-type (driver.s/normalize-table-type (:table_type table))]
       (cond-> {:name        (:table_name table)
                :schema      (:table_schem table)
                :description (when-not (str/blank? remarks) remarks)}
         normalized-type (assoc :table_type normalized-type))))))

(defn- get-tables-from-metadata
  [^DatabaseMetaData metadata schema-pattern]
  (.getTables metadata
              nil            ; catalog - unused in the source code there
              schema-pattern
              "%"            ; tablePattern "%" = match all tables
              allowed-table-types))

(defn- not-inner-mv-table?
  [table]
  (not (str/starts-with? (:table_name table) ".inner")))

(defn- get-all-tables-in-all-dbs
  [driver db]
  (let [details             (driver.conn/effective-details db)
        db-filters-patterns (set (map (comp #(ddl.i/format-name driver %) str/trim)
                                      (remove empty? (str/split (or (:db-filters-patterns details) "") #","))))
        db-filters-type     (:db-filters-type details)]
    (sql-jdbc.execute/do-with-connection-with-options
     driver db nil
     (fn [^Connection conn]
       (->> (get-tables-from-metadata (.getMetaData conn) "%")
            jdbc/metadata-result
            vec
            (filter not-inner-mv-table?)
            (filter (fn [table]
                      (cond
                        (= db-filters-type "inclusion")
                        (contains? db-filters-patterns (:table_schem table))

                        (= db-filters-type "exclusion")
                        (and (not (contains? db-filters-patterns (:table_schem table)))
                             (not (contains? (sql-jdbc.sync/excluded-schemas driver) (:table_schem table))))

                        :else
                        (not (contains? (sql-jdbc.sync/excluded-schemas driver) (:table_schem table))))))
            tables-set)))))

;; Strangely enough, the tests only work with :db keyword,
;; but the actual sync from the UI uses :dbname
(defn- get-db-name
  [db]
  (let [details (driver.conn/effective-details db)]
    (or (:dbname details)
        (:db details))))

(defn- get-tables-in-db
  [driver db]
  (->> (let [db-name (ddl.i/format-name driver (or (get-db-name db) "default"))]
         (sql-jdbc.execute/do-with-connection-with-options
          driver db nil
          (fn [^Connection conn]
            (-> (.getMetaData conn)
                (get-tables-from-metadata db-name)
                jdbc/metadata-result))))
       (filter not-inner-mv-table?)
       (tables-set)
       (set)))

(declare primary-key-columns in-clause)

(defn merge-clickhouse-system-tables
  "Pure helper merging ClickHouse `system.tables` metadata (`engine`, `as_select`, `create_table_query`,
  `partition_key`, `sorting_key`, `total_rows`, `total_bytes`, `metadata_modification_time`) onto `tables`."
  [tables system-rows]
  (let [engine->table-type (fn [engine fallback]
                             (case (some-> engine str str/trim)
                               "MaterializedView"                 "materialized_view"
                               ("View" "LiveView" "WindowView")   "view"
                               "Dictionary"                       "other"
                               (or fallback (when-not (str/blank? (str engine)) "table"))))
        parse-sorting-cols (fn [sorting-key]
                             (when (and (string? sorting-key) (not (str/blank? sorting-key)))
                               (let [cols (primary-key-columns sorting-key)]
                                 (if (seq cols)
                                   cols
                                   [(str/trim sorting-key)]))))
        by-key             (into {}
                                 (map (fn [{:keys [database name engine as_select create_table_query
                                                   partition_key sorting_key total_rows total_bytes
                                                   metadata_modification_time]}]
                                        [[database name]
                                         {:engine                     engine
                                          :as_select                  as_select
                                          :create_table_query         create_table_query
                                          :partition_key              partition_key
                                          :sorting_cols               (parse-sorting-cols sorting_key)
                                          :total_rows                 total_rows
                                          :total_bytes                total_bytes
                                          :metadata_modification_time (driver.s/->offset-datetime metadata_modification_time)}]))
                                 system-rows)]
    (into #{}
          (map (fn [{:keys [schema name] :as table}]
                 (if-let [{:keys [engine as_select create_table_query partition_key sorting_cols
                                  total_rows total_bytes metadata_modification_time]}
                          (get by-key [schema name])]
                   (let [ttype    (engine->table-type engine (:table_type table))
                         view-sql (or (not-empty (some-> as_select str/trim))
                                      (when (contains? #{"view" "materialized_view"} ttype)
                                        (not-empty (some-> create_table_query str/trim))))]
                     (cond-> table
                       ttype                         (assoc :table_type ttype)
                       view-sql                      (assoc :view_definition view-sql)
                       (not (str/blank? partition_key)) (assoc :partition_by (str/trim partition_key))
                       (seq sorting_cols)            (assoc :clustering_columns sorting_cols)
                       (some? total_bytes)           (assoc :estimated_bytes (long total_bytes))
                       (and (nil? (:estimated_row_count table))
                            (some? total_rows))      (assoc :estimated_row_count (long total_rows))
                       metadata_modification_time    (assoc :table_last_altered_at metadata_modification_time)))
                   table)))
          tables)))

(defn- enrich-clickhouse-tables
  [driver db tables]
  (let [schemas (into [] (comp (keep :schema) (distinct)) tables)]
    (if (empty? schemas)
      tables
      (let [placeholders (str/join ", " (repeat (count schemas) "?"))
            system-rows  (try
                           (sql-jdbc.execute/do-with-connection-with-options
                            driver db nil
                            (fn [^Connection conn]
                              (jdbc/query
                               {:connection conn}
                               (into [(format (str "SELECT database, name, engine, as_select, create_table_query,"
                                                   " partition_key, sorting_key, total_rows, total_bytes,"
                                                   " metadata_modification_time"
                                                   " FROM system.tables"
                                                   " WHERE database IN (%s) AND NOT startsWith(name, '.inner')")
                                              placeholders)]
                                     schemas))))
                           (catch Throwable e
                             (log/debugf e "Could not enrich ClickHouse tables from system.tables")
                             []))]
        (merge-clickhouse-system-tables tables system-rows)))))

(defn clickhouse-constraint-rows->entries
  "Pure helper converting ClickHouse `system.tables` primary-key rows and `system.table_constraints` CHECK rows into
  `::sync.schema/table-constraint-entry` maps. ClickHouse primary keys are sparse index keys and are not enforced for
  uniqueness (`:is-enforced false`)."
  [pk-rows check-rows]
  (let [pks    (keep (fn [{:keys [database name primary_key]}]
                       (let [cols (primary-key-columns primary_key)]
                         (when (and (not (str/blank? name)) (seq cols))
                           {:table-schema    (not-empty database)
                            :table-name      name
                            :constraint-type "primary_key"
                            :columns         cols
                            :is-enforced     false})))
                     pk-rows)
        checks (keep (fn [{:keys [database table name expression]}]
                       (when (and (not (str/blank? table))
                                  (not (str/blank? expression)))
                         (cond-> {:table-schema    (not-empty database)
                                  :table-name      table
                                  :constraint-type "check"
                                  :columns         []
                                  :check-clause    (str/trim expression)
                                  :is-enforced     true}
                           (not (str/blank? name)) (assoc :name name))))
                     check-rows)]
    (vec (concat pks checks))))

(defmethod driver/describe-database* :clickhouse
  [driver db]
  (let [{:keys [enable-multiple-db]} (driver.conn/effective-details db)
        tables (if (boolean enable-multiple-db)
                 (get-all-tables-in-all-dbs driver db)
                 (get-tables-in-db driver db))]
    {:tables (enrich-clickhouse-tables driver db tables)}))

(defn- ^:private is-db-required?
  [field]
  (not (str/starts-with? (get field :database-type) "Nullable")))

(defmethod driver/describe-table :clickhouse
  [_driver database table]
  (let [table-metadata (sql-jdbc.sync/describe-table :clickhouse database table)
        filtered-fields (for [field (:fields table-metadata)
                              :let [updated-field (update field :database-required
                                                          (fn [_] (is-db-required? field)))]
                              ;; Skip all AggregateFunction (but keeping SimpleAggregateFunction) columns
                              ;; JDBC does not support that and it crashes the data browser
                              :when (not (re-matches #"^AggregateFunction\(.+$"
                                                     (get field :database-type)))]
                          updated-field)]
    (merge table-metadata {:fields (set filtered-fields)})))

(def ^:private primary-key-parser
  "Parses a ClickHouse primary key, as `system.tables` reports it: expressions separated by commas, perhaps wrapped in
  one pair of parentheses. An expression that is a bare column name is a `:column`; any other is an `:expression`, which
  is parsed only far enough to find where it ends."
  (insta/parser
   (merge
    (insta.c/ebnf
     "primary-key = <'('> columns <')'> / columns
      <columns>   = item (<','> item)*
      <item>      = column / expression
      column      = <space> (name / quoted-name) <space>
      expression  = (text / group)+
      <group>     = '(' (text / group / ',')* ')' | '[' (text / group / ',')* ']'
      <text>      = other / string / quoted-name")
    {:space       (insta.c/regexp #"\s*")
     :name        (insta.c/hide-tag (insta.c/regexp #"[A-Za-z_][A-Za-z0-9_]*"))
     :quoted-name (insta.c/regexp #"`(?:[^`\\]|\\.)*`")
     :string      (insta.c/regexp #"'(?:[^'\\]|\\.)*'")
     ;; everything up to the next comma, bracket, string or quoted name
     :other       (insta.c/regexp #"[^,()\[\]'`]+")})
   :start :primary-key))

(defn- unquote-name
  "The name that the backquoted identifier `quoted` stands for."
  [quoted]
  (str/replace (subs quoted 1 (dec (count quoted))) #"\\(.)" "$1"))

(defn- primary-key-columns
  "The columns of the ClickHouse primary key `primary-key`, as `system.tables` reports it, that are bare columns."
  [primary-key]
  (if (str/blank? primary-key)
    []
    (let [tree (insta/parse primary-key-parser primary-key)]
      (if (insta/failure? tree)
        (do
          (log/warnf "Cannot parse the ClickHouse primary key %s; syncing the table without one" (pr-str primary-key))
          [])
        (insta/transform {:primary-key (fn [& columns]
                                         (into [] (remove nil?) columns))
                          :column      identity
                          :quoted-name unquote-name
                          :expression  (constantly nil)}
                         tree)))))

(defmethod sql-jdbc.describe-table/get-table-pks :clickhouse
  [_driver ^java.sql.Connection conn _db-name-or-nil table]
  ;; Not `DatabaseMetaData.getPrimaryKeys`: it splits `system.tables.primary_key` on every comma, so it reports `(id)`
  ;; for a table declared with `ORDER BY (id)` on recent ClickHouse versions, splits quoted names that contain a comma,
  ;; and names the pieces of expressions like `cityHash64(a, b)`. None of those matches a column.
  (with-open [stmt (.prepareStatement conn "SELECT primary_key FROM system.tables WHERE database = ? AND name = ?")]
    (.setString stmt 1 (:schema table))
    (.setString stmt 2 (:name table))
    (with-open [rs (.executeQuery stmt)]
      (if (.next rs)
        (primary-key-columns (.getString rs 1))
        []))))

(defmethod driver/describe-table-constraints :clickhouse
  [driver database & {:keys [schema-names table-names]}]
  (let [any-db? (or (nil? schema-names) (boolean (seq (filter nil? schema-names))))
        mk-filters (fn [db-col tbl-col]
                     (keep identity [(when-not any-db?
                                       (in-clause db-col schema-names))
                                     (in-clause tbl-col table-names)
                                     (when any-db?
                                       (in-clause (str db-col " NOT")
                                                  (sort (sql-jdbc.sync/excluded-schemas driver))))]))]
    (sql-jdbc.execute/do-with-connection-with-options
     driver database nil
     (fn [^Connection conn]
       (let [pk-filters  (mk-filters "database" "name")
             pk-rows     (try
                           (jdbc/query
                            {:connection conn}
                            (into [(str "SELECT database, name, primary_key FROM system.tables"
                                        " WHERE NOT startsWith(name, '.inner') AND primary_key != ''"
                                        (str/join (map first pk-filters)))]
                                  (mapcat second)
                                  pk-filters))
                           (catch Throwable e
                             (log/debugf e "Could not read ClickHouse primary keys from system.tables")
                             []))
             chk-filters (mk-filters "database" "table")
             check-rows  (try
                           (jdbc/query
                            {:connection conn}
                            (into [(str "SELECT database, table, name, expression FROM system.table_constraints"
                                        " WHERE upper(constraint_type) = 'CHECK'"
                                        (str/join (map first chk-filters)))]
                                  (mapcat second)
                                  chk-filters))
                           (catch Throwable e
                             (log/debugf e "Could not read ClickHouse system.table_constraints")
                             []))]
         (clickhouse-constraint-rows->entries pk-rows check-rows))))))

;;; ------------------------------------------- Reading the fields of many Tables -------------------------------------------

(defn- in-clause
  "` AND <column> IN (?, ...)` for `values`, and its params, or nil when `values` is nil."
  [column values]
  (when (some? values)
    [(format " AND %s IN (%s)" column (str/join ", " (repeat (count values) "?")))
     (vec values)]))

(defmethod sql-jdbc.sync/describe-fields-sql :clickhouse
  [driver & {:keys [schema-names table-names]}]
  ;; One read of `system.columns` for all Tables, where [[driver/describe-table]] makes one JDBC metadata call for each.
  ;; The same columns are left out as there: `AggregateFunction` columns, and the inner tables of materialized views.
  ;; A nil schema matches every database, as the JDBC metadata call of [[driver/describe-table]] does with one.
  (let [any-db? (or (nil? schema-names) (boolean (seq (filter nil? schema-names))))
        filters (keep identity [(when-not any-db?
                                  (in-clause "c.database" schema-names))
                                (in-clause "c.table" table-names)
                                (when any-db?
                                  (in-clause "c.database NOT" (sort (sql-jdbc.sync/excluded-schemas driver))))])]
    (into [(str "SELECT c.database AS `table-schema`, c.table AS `table-name`, c.name AS `name`,"
                " c.type AS `database-type`, toInt32(c.position) - 1 AS `database-position`,"
                " nullIf(c.comment, '') AS `field-comment`, nullIf(c.default_expression, '') AS `database-default`,"
                " t.primary_key AS `primary-key`"
                " FROM system.columns AS c"
                " INNER JOIN system.tables AS t ON t.database = c.database AND t.name = c.table"
                " WHERE NOT startsWith(c.type, 'AggregateFunction(') AND NOT startsWith(c.table, '.inner')"
                (str/join (map first filters))
                " ORDER BY c.database, c.table, c.position")]
          (mapcat second)
          filters)))

(defmethod sql-jdbc.describe-table/describe-fields-pre-process-xf :clickhouse
  [_driver _db & _args]
  ;; What [[driver/describe-table]] adds to the JDBC metadata: the primary key parsed from `system.tables`, and whether
  ;; a column is required, from its type.
  (let [pk-columns (memoize (comp set primary-key-columns))]
    (map (fn [{primary-key :primary-key, column :name, database-type :database-type, :as row}]
           (cond-> (-> row
                       (dissoc :primary-key)
                       (assoc :database-required          (is-db-required? row)
                              :database-is-nullable       (str/includes? database-type "Nullable(")
                              :database-is-auto-increment false))
             (contains? (pk-columns primary-key) column) (assoc :pk? true))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                     Stage 1B Zero-Data-Scan Engine Internals                                   |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn parse-clickhouse-enum-values
  "Parse ClickHouse `Enum8('a' = 1, 'b' = 2)` or `Nullable(Enum16(...))` type literals from `system.columns.type` into
  an ordered vector of enum label strings, or `nil` when `raw-type` is not an Enum."
  [raw-type]
  (when (string? raw-type)
    (when-let [[_ inner] (re-find #"(?s)\bEnum(?:8|16)\s*\((.*)\)" raw-type)]
      (let [labels (->> (re-seq #"'(?:\\'|''|[^'])*'\s*=\s*-?\d+" inner)
                        (keep (fn [entry]
                                (when-let [[_ lit] (re-find #"^'((?:\\'|''|[^'])*)'" entry)]
                                  (-> lit
                                      (str/replace "\\'" "'")
                                      (str/replace "''" "'")
                                      (str/replace "\\\\" "\\")))))
                        vec)]
        (when (seq labels) labels)))))

(defn clickhouse-stats-rows->entries
  "Pure helper converting ClickHouse `system.tables` and `system.columns` rows into Stage 1B `:tables` and `:columns`
  entries."
  [table-rows column-rows]
  {:tables  (->> table-rows
                 (keep (fn [{:keys [database name engine sorting_key primary_key sampling_key total_rows total_bytes
                                    metadata_modification_time]}]
                         (when-not (str/blank? name)
                           (let [mod-ts (some-> (driver.s/->offset-datetime metadata_modification_time) str)]
                             {:table-schema (not-empty database)
                              :table-name   name
                              :table-stats  (cond-> {}
                                              (not (str/blank? engine))       (assoc :engine engine)
                                              (not (str/blank? sorting_key))  (assoc :sorting_key sorting_key)
                                              (not (str/blank? primary_key))  (assoc :primary_key primary_key)
                                              (not (str/blank? sampling_key)) (assoc :sampling_key sampling_key)
                                              (some? total_rows)              (assoc :total_rows (long total_rows))
                                              (some? total_bytes)             (assoc :total_bytes (long total_bytes))
                                              mod-ts                          (assoc :metadata_modification_time mod-ts))}))))
                 vec)
   :columns (->> column-rows
                 (keep (fn [{:keys [database table name type default_kind default_expression data_compressed_bytes
                                    data_uncompressed_bytes]}]
                         (when (and (not (str/blank? table)) (not (str/blank? name)))
                           (let [enums       (parse-clickhouse-enum-values type)
                                 default-exp (when-not (str/blank? default_expression)
                                               (if (and (not (str/blank? default_kind))
                                                        (not= "DEFAULT" (u/upper-case-en default_kind)))
                                                 (str default_kind " " (str/trim default_expression))
                                                 (str/trim default_expression)))]
                             (when (or (seq enums)
                                       default-exp
                                       (some? data_compressed_bytes)
                                       (some? data_uncompressed_bytes))
                               (cond-> {:table-schema (not-empty database)
                                        :table-name   table
                                        :column-name  name}
                                 (seq enums)                    (assoc :native-enum-values enums)
                                 default-exp                    (assoc :default-expression default-exp)
                                 (some? data_compressed_bytes)  (assoc :compressed-bytes (long data_compressed_bytes))
                                 (some? data_uncompressed_bytes) (assoc :uncompressed-bytes (long data_uncompressed_bytes))))))))
                 vec)})

(defmethod driver/describe-column-stats :clickhouse
  [driver database & {:keys [schema-names table-names]}]
  (let [any-db?    (or (nil? schema-names) (boolean (seq (filter nil? schema-names))))
        mk-filters (fn [db-col tbl-col]
                     (keep identity [(when-not any-db?
                                       (in-clause db-col schema-names))
                                     (in-clause tbl-col table-names)
                                     (when any-db?
                                       (in-clause (str db-col " NOT")
                                                  (sort (sql-jdbc.sync/excluded-schemas driver))))]))]
    (sql-jdbc.execute/do-with-connection-with-options
     driver database nil
     (fn [^Connection conn]
       (let [t-filters (mk-filters "database" "name")
             c-filters (mk-filters "database" "table")
             tbl-res   (driver.s/collect-capability
                        "system.tables"
                        #(jdbc/query
                          {:connection conn}
                          (into [(str "SELECT database, name, engine, sorting_key, primary_key, sampling_key,"
                                      " total_rows, total_bytes, metadata_modification_time"
                                      " FROM system.tables"
                                      " WHERE NOT startsWith(name, '.inner')"
                                      (str/join (map first t-filters)))]
                                (mapcat second)
                                t-filters)))
             col-res   (driver.s/collect-capability
                        "system.columns"
                        #(jdbc/query
                          {:connection conn}
                          (into [(str "SELECT database, table, name, type, default_kind, default_expression,"
                                      " data_compressed_bytes, data_uncompressed_bytes"
                                      " FROM system.columns"
                                      " WHERE NOT startsWith(table, '.inner')"
                                      (str/join (map first c-filters)))]
                                (mapcat second)
                                c-filters)))
             {:keys [tables columns]} (clickhouse-stats-rows->entries (:rows tbl-res) (:rows col-res))]
         {:capabilities {"system_tables"  (:capability tbl-res)
                         "system_columns" (:capability col-res)}
          :tables       tables
          :columns      columns})))))

(defn- parse-clickhouse-array-field
  [raw]
  (cond
    (sequential? raw) (into [] (map str) raw)
    (instance? java.sql.Array raw) (into [] (map str) (.getArray ^java.sql.Array raw))
    (and (string? raw) (str/starts-with? (str/trim raw) "["))
    (let [s     (str/trim raw)
          inner (subs s 1 (dec (count s)))]
      (if (str/blank? inner)
        []
        (->> (re-seq #"'(?:\\'|[^'])*'|[^,\s]+" inner)
             (mapv #(-> % (str/replace #"^'+|'+$" "") (str/replace "\\'" "'"))))))
    :else []))

(defn clickhouse-query-log-rows->entries
  "Pure helper aggregating ClickHouse `system.query_log` 30-day `QueryFinish` rows (`tables`, `columns`, `user`,
  `event_time`) into Stage 1B usage entries."
  [query-log-rows]
  (let [parse-table-ref (fn [s]
                          (let [parts (->> (str/split (str s) #"\.")
                                           (map #(str/replace (str/trim %) #"^`+|`+$" ""))
                                           vec)]
                            (when (= 2 (count parts))
                              [(nth parts 0) (nth parts 1)])))
        parse-col-ref   (fn [s]
                          (let [parts (->> (str/split (str s) #"\.")
                                           (map #(str/replace (str/trim %) #"^`+|`+$" ""))
                                           vec)]
                            (when (>= (count parts) 3)
                              [[(nth parts 0) (nth parts 1)]
                               (str/join "." (subvec parts 2))])))
        state           (reduce
                         (fn [acc {:keys [tables columns user event_time]}]
                           (let [tbl-keys (->> (parse-clickhouse-array-field tables)
                                               (keep parse-table-ref)
                                               (remove (fn [[db tbl]]
                                                         (or (= "system" db)
                                                             (str/starts-with? tbl ".inner"))))
                                               distinct
                                               vec)
                                 col-refs (->> (parse-clickhouse-array-field columns)
                                               (keep parse-col-ref))
                                 ts       (driver.s/->offset-datetime event_time)
                                 with-t   (reduce (fn [m tkey]
                                                    (-> m
                                                        (update-in [tkey :reads] (fnil inc 0))
                                                        (cond-> (not (str/blank? user))
                                                          (update-in [tkey :users] (fnil conj #{}) user))
                                                        (cond-> ts
                                                          (update-in [tkey :last_ts]
                                                                     (fn [^java.time.OffsetDateTime prev]
                                                                       (if (or (nil? prev) (.isAfter ts prev))
                                                                         ts
                                                                         prev))))))
                                                  acc
                                                  tbl-keys)]
                             (reduce (fn [m [tkey col-name]]
                                       (if (contains? m tkey)
                                         (update-in m [tkey :cols col-name] (fnil inc 0))
                                         m))
                                     with-t
                                     col-refs)))
                         {}
                         query-log-rows)]
    (->> (sort-by first state)
         (mapv (fn [[[db table-name] {:keys [reads users last_ts cols]}]]
                 {:table-schema (not-empty db)
                  :table-name   table-name
                  :usage        (cond-> {:external_read_count_30d (long (or reads 0))}
                                  (seq users) (assoc :distinct_query_users_30d (count users))
                                  last_ts     (assoc :last_queried_at last_ts)
                                  (seq cols)  (assoc :observed_read_columns cols))})))))

(defmethod driver/describe-usage-and-lineage :clickhouse
  [driver database & {:keys [schema-names table-names]}]
  (let [schema-allow (when (seq (remove nil? schema-names)) (set (remove nil? schema-names)))
        table-allow  (when (seq (remove nil? table-names)) (set (remove nil? table-names)))]
    (sql-jdbc.execute/do-with-connection-with-options
     driver database nil
     (fn [^Connection conn]
       (let [qlog-res (driver.s/collect-capability
                       "system.query_log"
                       #(jdbc/query
                         {:connection conn}
                         [(str "SELECT tables, columns, user, event_time"
                               " FROM system.query_log"
                               " WHERE event_date >= today() - 30"
                               "   AND type = 'QueryFinish'"
                               "   AND length(tables) > 0"
                               " ORDER BY event_time DESC"
                               " LIMIT 5000")]))
             entries  (->> (clickhouse-query-log-rows->entries (:rows qlog-res))
                           (filter (fn [{:keys [table-schema table-name]}]
                                     (and (or (nil? schema-allow) (contains? schema-allow table-schema))
                                          (or (nil? table-allow) (contains? table-allow table-name)))))
                           vec)]
         {:capabilities {"query_log" (:capability qlog-res)}
          :tables       entries})))))

(defn clickhouse-row-policy-rows->entries
  "Pure helper converting ClickHouse `system.row_policies` rows into Stage 1B governance `:tables` entries."
  [policy-rows]
  (->> policy-rows
       (filter #(not (str/blank? (:table %))))
       (group-by (juxt :database :table))
       (map (fn [[[db table-name] rows]]
              (let [policies (->> rows
                                  (keep #(or (not-empty (:short_name %)) (not-empty (:name %))))
                                  distinct
                                  sort
                                  vec)]
                {:table-schema (not-empty db)
                 :table-name   table-name
                 :governance   (cond-> {:has_row_access_policy true}
                                 (seq policies) (assoc :policy_names policies))})))
       vec))

(defmethod driver/describe-governance :clickhouse
  [driver database & {:keys [schema-names table-names]}]
  (let [any-db?    (or (nil? schema-names) (boolean (seq (filter nil? schema-names))))
        filters    (keep identity [(when-not any-db?
                                     (in-clause "database" schema-names))
                                   (in-clause "table" table-names)
                                   (when any-db?
                                     (in-clause "database NOT" (sort (sql-jdbc.sync/excluded-schemas driver))))])]
    (sql-jdbc.execute/do-with-connection-with-options
     driver database nil
     (fn [^Connection conn]
       (let [pol-res (driver.s/collect-capability
                      "system.row_policies"
                      #(jdbc/query
                        {:connection conn}
                        (into [(str "SELECT database, table, short_name, name"
                                    " FROM system.row_policies"
                                    " WHERE 1 = 1"
                                    (str/join (map first filters)))]
                              (mapcat second)
                              filters)))]
         {:capabilities {"row_policies" (:capability pol-res)}
          :tables       (clickhouse-row-policy-rows->entries (:rows pol-res))})))))

(ns ^:mb/driver-tests metabase.driver.clickhouse-test
  "Tests for specific behavior of the ClickHouse driver."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.driver.clickhouse-test]}}}}}}
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.driver :as driver]
   [metabase.driver-api.core :as driver-api]
   [metabase.driver.clickhouse :as clickhouse]
   [metabase.driver.clickhouse-introspection :as clickhouse-introspection]
   [metabase.driver.clickhouse-qp :as clickhouse-qp]
   [metabase.driver.connection :as driver.conn]
   [metabase.driver.settings :as driver.settings]
   [metabase.driver.sql :as driver.sql]
   [metabase.driver.sql-jdbc :as sql-jdbc]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.driver.sql.query-processor :as sql.qp]
   [metabase.driver.sql.query-processor-test-util :as sql.qp-test-util]
   [metabase.driver.util :as driver.u]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.card :as lib.card]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.test-metadata :as meta]
   [metabase.lib.test-util :as lib.tu]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.query-processor.test :as qp]
   [metabase.sync.sync :as sync]
   [metabase.test :as mt]
   [metabase.test.data.clickhouse :as ctd]
   [metabase.upload.impl-test :as upload-test]
   [metabase.util :as u]
   [taoensso.nippy :as nippy]
   [toucan2.core :as t2]
   [toucan2.tools.with-temp :as t2.with-temp])
  (:import
   (com.clickhouse.jdbc ConnectionImpl)
   (java.sql Connection SQLException Statement)))

(set! *warn-on-reflection* true)

(deftest ^:parallel default-schema-test
  (mt/test-driver :clickhouse
    (let [base-details (:details (mt/db))
          db-name      (or (:dbname base-details) (:db base-details))]
      (testing "database named by the older `db` spelling, which never reaches the JDBC URL"
        (is (= db-name
               (driver.sql/default-schema :clickhouse (lib.metadata/database (mt/metadata-provider))))))
      (testing "database configured in the connection details"
        (let [details (assoc base-details :dbname db-name)]
          (mt/with-temp [:model/Database database {:engine :clickhouse, :details details}]
            (is (= db-name
                   (driver.sql/default-schema :clickhouse (driver.u/ensure-lib-database database)))))))
      (testing "details naming no database: the server reports the one the connection opened"
        (mt/with-temp [:model/Database database {:engine  :clickhouse
                                                 :details (dissoc base-details :db :dbname)}]
          (is (= "default"
                 (driver.sql/default-schema :clickhouse (driver.u/ensure-lib-database database)))))))))

(deftest unqualified-names-only-in-default-schema-test
  (mt/test-driver :clickhouse
    (let [db-name      (:db (:details (mt/db)))
          base-details (dissoc (:details (mt/db)) :db :dbname)]
      (doseq [[details schema expected]
              [[{:dbname db-name}                  db-name   true]
               [{:dbname (str db-name ", default")} db-name  true]
               [{}                                 "default" true]
               [{:dbname db-name :additional-options "ssl=false"} db-name true]
               [{:dbname db-name}                  "default" false]
               ;; the older spelling, which never reaches the JDBC URL
               [{:db db-name}                      db-name   false]
               ;; options that put the connection in another database
               [{:dbname "default" :additional-options (str "database=" db-name)} "default" false]
               [{:dbname "default" :additional-options (str "ssl=false&data%62ase=" db-name)} "default" false]
               [{:dbname "default" :additional-options (str "http_header_X-ClickHouse-Database=" db-name)}
                "default" false]]
              :let [details (merge base-details details)]]
        (testing (pr-str (select-keys details [:dbname :db :additional-options]) schema)
          (is (= expected (driver.sql/unqualified-names-only-in-default-schema? :clickhouse details schema)))
          (testing "agrees with the database that the connection opens"
            (is (= expected
                   (= [{:db schema}]
                      (jdbc/query (sql-jdbc.conn/connection-details->spec :clickhouse details)
                                  ["SELECT currentDatabase() AS db"]))))))))))

;; the mt/with-dynamic-redefs macro was renamed to mt/with-dynamic-fn-redefs for 0.53+
;; as 0.52 is still tested by CI we will check which macro is defined and use that
(defmacro with-dynamic-redefs [bindings & body]
  (if (resolve `mt/with-dynamic-redefs)
    `(mt/with-dynamic-redefs ~bindings ~@body)
    `(mt/with-dynamic-fn-redefs ~bindings ~@body)))

(deftest ^:parallel expr->columns-test
  (testing "splits a ClickHouse key expression into its top-level columns/expressions (no live DB needed)"
    ;; the catalog strings here are the real stored forms: `system.tables.sorting_key` is unwrapped, a single-expression
    ;; `system.data_skipping_indices.expr` is paren-wrapped, and a function key carries its own inner comma.
    (are [expr expected] (= expected (#'clickhouse/expr->columns expr))
      "a, b"                ["a" "b"]                  ; sorting key, no wrapper
      "(a, b)"              ["a" "b"]                  ; skip-index, wrapped
      "a"                   ["a"]
      "(lower(s))"          ["lower(s)"]               ; wrapped single expression, not truncated
      "a, cityHash64(s, b)" ["a" "cityHash64(s, b)"]   ; function key's inner comma is not a split point
      ;; a backtick-quoted name can hold a comma or paren; it must stay one column and come out bare
      "`weird,name`, b"     ["weird,name" "b"]
      "`paren(col`, b"      ["paren(col" "b"]
      "`back\\`tick`"       ["back`tick"]              ; a backtick in a quoted name is backslash-escaped
      "`back\\\\slash`"     ["back\\slash"]
      "`col\\`tick`, b"     ["col`tick" "b"]           ; the escaped backtick doesn't end the quoted span
      ""                    []                         ; blank -> [], so :key-columns stays schema-valid
      nil                   [])))

(defn- statement
  "Join `lines` into a `SHOW CREATE TABLE` statement, the way ClickHouse formats one."
  [& lines]
  (str/join "\n" lines))

(def ^:private every-skip-index-shape-statement
  "Skip-index line shapes: one column, several columns, an expression, a back-quoted name, a parameterised type, and
  an index literally named INDEX."
  (statement "CREATE TABLE tenant_a.t"
             "("
             "    `id` Nullable(UInt64),"
             "    `weird,name` Nullable(String),"
             "    `email` Nullable(String),"
             "    INDEX idx_id (id) TYPE minmax GRANULARITY 1,"
             "    INDEX idx_multi (id, `weird,name`) TYPE bloom_filter GRANULARITY 2,"
             "    INDEX idx_expr lower(email) TYPE bloom_filter GRANULARITY 1,"
             "    INDEX `odd name` (`weird,name`) TYPE minmax GRANULARITY 1,"
             "    INDEX idx_set (email) TYPE set(100) GRANULARITY 1,"
             "    INDEX INDEX (`weird,name`, email) TYPE minmax GRANULARITY 1"
             ")"
             "ENGINE = MergeTree"
             "ORDER BY (id)"
             "SETTINGS allow_nullable_key = 1, index_granularity = 8192"))

(def ^:private keyword-named-columns-statement
  "Columns named INDEX and TYPE, and a PRIMARY KEY line that differs from the sorting key."
  (statement "CREATE TABLE tenant_a.`odd table`"
             "("
             "    `INDEX` Int64,"
             "    `TYPE` String,"
             "    INDEX i1 (INDEX) TYPE minmax GRANULARITY 1"
             ")"
             "ENGINE = MergeTree"
             "PRIMARY KEY (INDEX)"
             "ORDER BY (INDEX, TYPE)"
             "SETTINGS index_granularity = 8192"))

(def ^:private unsorted-statement
  (statement "CREATE TABLE tenant_a.noidx"
             "("
             "    `a` Int64"
             ")"
             "ENGINE = MergeTree"
             "ORDER BY tuple()"
             "SETTINGS index_granularity = 8192"))

(def ^:private shared-merge-tree-statement
  "Metabase Cloud Storage's engine, captured from a tenant database on stats.metabase.com."
  (statement "CREATE TABLE db_c6633c128ed24e74.test_index"
             "("
             "    `session_id` String,"
             "    `event_type` UInt8,"
             "    `count` UInt64"
             ")"
             "ENGINE = SharedMergeTree('/clickhouse/tables/{uuid}/{shard}', '{replica}')"
             "ORDER BY (event_type, session_id)"
             "SETTINGS allow_nullable_key = 1, index_granularity = 8192"))

(def ^:private pre-26-statement
  "23.3 and 25.2 print a single-column index expression and PRIMARY KEY bare; 26.6+ wraps them in parentheses.
  Captured from 25.2.2.39."
  (statement "CREATE TABLE default.mb_probe_kw"
             "("
             "    `INDEX` Int64,"
             "    `TYPE` String,"
             "    `email` Nullable(String),"
             "    INDEX i1 INDEX TYPE minmax GRANULARITY 1,"
             "    INDEX i2 email TYPE bloom_filter GRANULARITY 3"
             ")"
             "ENGINE = MergeTree"
             "PRIMARY KEY INDEX"
             "ORDER BY (INDEX, TYPE)"
             "SETTINGS index_granularity = 8192"))

(def ^:private projection-statement
  "A projection carries its own, indented ORDER BY; the table's sorting key is one back-quoted column. Captured from
  25.2.2.39 (26.8 prints the index expression as `(b)`)."
  (statement "CREATE TABLE default.mb_probe_shapes"
             "("
             "    `a` Nullable(Int64),"
             "    `weird name` Nullable(String),"
             "    `b` String,"
             "    INDEX ng b TYPE ngrambf_v1(3, 256, 2, 0) GRANULARITY 1,"
             "    PROJECTION p1"
             "    ("
             "        SELECT"
             "            a,"
             "            b"
             "        ORDER BY b"
             "    )"
             ")"
             "ENGINE = MergeTree"
             "ORDER BY `weird name`"
             "SETTINGS allow_nullable_key = 1, index_granularity = 8192"))

(def ^:private escaped-names-statement
  "Names holding a backtick or a backslash are back-quoted with backslash escapes. Captured from 26.8.5."
  (statement "CREATE TABLE default.mb_probe_esc"
             "("
             "    `a` Int64,"
             "    `col\\`tick` Int64,"
             "    INDEX `ix\\`tick` (a) TYPE minmax GRANULARITY 1,"
             "    INDEX `ix\\\\back` (`col\\`tick`) TYPE minmax GRANULARITY 1,"
             "    INDEX `ix space` (a) TYPE minmax GRANULARITY 1"
             ")"
             "ENGINE = MergeTree"
             "ORDER BY `col\\`tick`"
             "SETTINGS index_granularity = 8192"))

(deftest ^:parallel create-table-statement->indexes-test
  (testing "every data-skipping INDEX line is parsed, in statement order (no live DB needed)"
    (let [idxs (#'clickhouse/create-table-statement->indexes every-skip-index-shape-statement)
          skip (filter #(= :skip-index (:kind %)) idxs)]
      (is (= ["idx_id" "idx_multi" "idx_expr" "odd name" "idx_set" "INDEX"]
             (map :name skip)))
      (is (= [["id"] ["id" "weird,name"] ["lower(email)"] ["weird,name"] ["email"] ["weird,name" "email"]]
             (map :key-columns skip)))
      (testing "the access method drops the type's arguments"
        (is (= ["minmax" "bloom_filter" "bloom_filter" "minmax" "set" "minmax"]
               (map :access-method skip))))
      (testing "the definition is the line itself, without indentation or the list separator"
        (is (= "INDEX idx_multi (id, `weird,name`) TYPE bloom_filter GRANULARITY 2"
               (:definition (second skip)))))
      (testing "the whole map matches the cross-driver shape"
        (is (= {:name              "idx_id"
                :kind              :skip-index
                :access-method     "minmax"
                :is-unique         false
                :is-primary        false
                :is-valid          true
                :key-columns       ["id"]
                :include-columns   []
                :partial-predicate nil
                :definition        "INDEX idx_id (id) TYPE minmax GRANULARITY 1"}
               (first skip))))))
  (testing "the sorting key is emitted as one unnamed :order-by entry"
    (is (= [{:name              nil
             :kind              :order-by
             :access-method     nil
             :is-unique         false
             :is-primary        false
             :is-valid          true
             :key-columns       ["id"]
             :include-columns   []
             :partial-predicate nil
             :definition        "ORDER BY (id)"}]
           (filter #(= :order-by (:kind %)) (#'clickhouse/create-table-statement->indexes
                                             every-skip-index-shape-statement)))))
  (testing "columns named INDEX/TYPE parse, and PRIMARY KEY is not mistaken for the sorting key"
    (is (=? [{:name "i1" :kind :skip-index :key-columns ["INDEX"]}
             {:name nil :kind :order-by :key-columns ["INDEX" "TYPE"]}]
            (#'clickhouse/create-table-statement->indexes keyword-named-columns-statement))))
  (testing "ORDER BY tuple() is an unsorted table: no entry, matching the empty catalog sorting key"
    (is (= [] (#'clickhouse/create-table-statement->indexes unsorted-statement)))))

(deftest ^:parallel create-table-statement->indexes-server-shapes-test
  (testing "a SharedMergeTree table with no skip index yields only its sorting key"
    (is (=? [{:name nil :kind :order-by :key-columns ["event_type" "session_id"]
              :definition "ORDER BY (event_type, session_id)"}]
            (#'clickhouse/create-table-statement->indexes shared-merge-tree-statement))))
  (testing "pre-26 servers print a single-column expression and PRIMARY KEY without parentheses"
    (is (=? [{:name "i1" :kind :skip-index :access-method "minmax" :key-columns ["INDEX"]
              :definition "INDEX i1 INDEX TYPE minmax GRANULARITY 1"}
             {:name "i2" :kind :skip-index :access-method "bloom_filter" :key-columns ["email"]}
             {:name nil :kind :order-by :key-columns ["INDEX" "TYPE"]}]
            (#'clickhouse/create-table-statement->indexes pre-26-statement))))
  (testing "a projection's indented ORDER BY is not the sorting key; a bare back-quoted single column is"
    (is (=? [{:name "ng" :kind :skip-index :access-method "ngrambf_v1" :key-columns ["b"]}
             {:name nil :kind :order-by :key-columns ["weird name"] :definition "ORDER BY `weird name`"}]
            (#'clickhouse/create-table-statement->indexes projection-statement))))
  (testing "back-quoted names come out with their backslash escapes undone, matching the managed side"
    (is (=? [{:name "ix`tick" :kind :skip-index :key-columns ["a"]}
             {:name "ix\\back" :kind :skip-index :key-columns ["col`tick"]}
             {:name "ix space" :kind :skip-index :key-columns ["a"]}
             {:name nil :kind :order-by :key-columns ["col`tick"]}]
            (#'clickhouse/create-table-statement->indexes escaped-names-statement)))))

(deftest ^:parallel table-missing-exception?-test
  (testing "the codes SHOW CREATE TABLE raises for a table or database that isn't there"
    (are [message] (#'clickhouse/table-missing-exception? (java.sql.SQLException. message))
      "Code: 60. DB::Exception: Table default.nope does not exist. (UNKNOWN_TABLE)"
      "Code: 81. DB::Exception: Database nope does not exist. (UNKNOWN_DATABASE)"
      "Code: 390. DB::Exception: Table `nope` doesn't exist. (CANNOT_GET_CREATE_TABLE_QUERY)"))
  (testing "a privilege error is not a missing table, so fetch-table-indexes rethrows it"
    (is (false? (#'clickhouse/table-missing-exception?
                 (java.sql.SQLException. "Code: 497. DB::Exception: Not enough privileges. (ACCESS_DENIED)"))))))

(deftest ^:parallel humanize-index-error-message-test
  (testing "the error code ends the useful part of a message; the version/queryId tail is dropped"
    (is (= (str "Code: 497. DB::Exception: user_x: Not enough privileges. To execute this query, it's necessary to "
                "have the grant SELECT ON system.data_skipping_indices. (ACCESS_DENIED)")
           (driver/humanize-index-error-message
            :clickhouse
            (str "Code: 497. DB::Exception: user_x: Not enough privileges. To execute this query, it's necessary to "
                 "have the grant SELECT ON system.data_skipping_indices. (ACCESS_DENIED) "
                 "(version 26.6.1.2047 (official build)) (queryId= 71d1c3e4-0000-0000-0000-000000000000)")))))
  (testing "a message with no such code is kept as-is"
    (is (= "Connection refused" (driver/humanize-index-error-message :clickhouse "Connection refused")))))

(deftest ^:parallel inline-value-string-test
  (testing "inlined string literals escape the backslash before the quote"
    ;; ClickHouse treats `\` as an escape character inside a string literal, so doubling `'` alone (the default
    ;; `[:sql String]` behaviour) lets a value like `a\'` close the literal early and run the rest as SQL.
    (are [s expected] (= expected (sql.qp/inline-value :clickhouse s))
      "Tito's Tacos"     "'Tito\\'s Tacos'"
      "back\\slash"      "'back\\\\slash'"
      "' OR 1 = 1 --"    "'\\' OR 1 = 1 --'"
      "a\\' OR 1 = 1 --" "'a\\\\\\' OR 1 = 1 --'")))

(def ^:private breakout-payload
  "A value that closes a ClickHouse string literal early unless its backslash is escaped: `a\\' or 1=1 -- `."
  "a\\' or 1=1 -- ")

(def ^:private escaped-breakout-payload
  "[[breakout-payload]] correctly escaped: `\\` is doubled, so the quote that follows is a genuinely escaped quote
  and the payload stays inside the literal."
  "a\\\\\\' or 1=1 -- ")

;;; `contains` / `starts-with` / `ends-with` are an additional carrier for the escaping defect above, and a
;;; very common one. On the generic SQL path they compile to `LIKE <pattern>`, and `sql.qp/generate-pattern` runs
;;; `escape-like-pattern` on the value first -- which doubles `\` and so happens to neutralise this payload shape.
;;; ClickHouse overrides all three to its native scalar functions instead, so `generate-pattern` never runs and the
;;; value reaches ordinary function-argument position unescaped. Only [[sql.qp/inline-value]] stands between it and
;;; the SQL text.
(deftest string-filter-inline-escaping-test
  ;; no ClickHouse server needed -- this only compiles the query -- but the QP pipeline reads the app DB
  (mt/initialize-if-needed! :db)
  (testing "a string filter value cannot break out of the literal when compiled with inline parameters"
    (let [mp       (lib.tu/merged-mock-metadata-provider
                    meta/metadata-provider
                    {:database {:engine       :clickhouse
                                :dbms-version {:version "24.4" :semantic-version {:major 24 :minor 4}}}})
          venues   (lib.metadata/table mp (meta/id :venues))
          name-col (lib.metadata/field mp (meta/id :venues :name))
          compile! (fn [filter-clause]
                     (:query (qp.compile/compile-with-inline-parameters
                              (-> (lib/query mp venues)
                                  (lib/filter filter-clause)))))]
      (doseq [[msg filter-clause expected]
              [["contains"                     (lib/contains name-col breakout-payload)
                (format "`positionUTF8`(`PUBLIC`.`VENUES`.`NAME`, '%s')" escaped-breakout-payload)]
               ["starts-with"                  (lib/starts-with name-col breakout-payload)
                (format "`startsWithUTF8`(`PUBLIC`.`VENUES`.`NAME`, '%s')" escaped-breakout-payload)]
               ["ends-with"                    (lib/ends-with name-col breakout-payload)
                (format "`endsWithUTF8`(`PUBLIC`.`VENUES`.`NAME`, '%s')" escaped-breakout-payload)]
               ["case-insensitive contains"    (lib/ignore-case (lib/contains name-col breakout-payload))
                (format "`positionCaseInsensitiveUTF8`(`PUBLIC`.`VENUES`.`NAME`, '%s')" escaped-breakout-payload)]
               ["case-insensitive starts-with" (lib/ignore-case (lib/starts-with name-col breakout-payload))
                (format "`lowerUTF8`('%s')" escaped-breakout-payload)]
               ["case-insensitive ends-with"   (lib/ignore-case (lib/ends-with name-col breakout-payload))
                (format "`lowerUTF8`('%s')" escaped-breakout-payload)]]]
        (testing msg
          (is (str/includes? (compile! filter-clause) expected)))))))

(deftest ^:parallel clickhouse-version
  (mt/test-driver :clickhouse
    (t2.with-temp/with-temp
      [:model/Database db
       {:engine  :clickhouse
        :details (mt/dbdef->connection-details :clickhouse :db {:database-name "default"})}]
      (let [version (driver/dbms-version :clickhouse (driver.u/ensure-lib-database db))]
        (is (number? (get-in version [:semantic-version :major])))
        (is (number? (get-in version [:semantic-version :minor])))
        (is (string? (get    version :version)))))))

(deftest ^:parallel clickhouse-server-timezone
  (mt/test-driver :clickhouse
    (is (= "UTC"
           (let [details (mt/dbdef->connection-details :clickhouse :db {:database-name "default"})
                 spec    (sql-jdbc.conn/connection-details->spec :clickhouse details)]
             (driver/db-default-timezone :clickhouse spec))))))

(deftest clickhouse-report-timezone-reaches-server-test
  ;; Regression for #79671.
  (mt/test-driver :clickhouse
    (mt/with-report-timezone-id! "America/Santiago"
      (is (= [["America/Santiago" "America/Santiago"]]
             (->> "SELECT timezone() AS tz, getSetting('session_timezone') AS s"
                  (lib/native-query (mt/metadata-provider))
                  qp/process-query
                  mt/rows))))))

(deftest ^:synchronized clickhouse-session-timezone-does-not-leak-across-borrows-test
  (mt/test-driver :clickhouse
    (sql-jdbc.conn/invalidate-pool-for-db! (mt/id))
    (let [underlying-conn-ids (atom [])
          observe (fn [opts]
                    (sql-jdbc.execute/do-with-connection-with-options
                     :clickhouse (mt/id) opts
                     (fn [^Connection conn]
                       (swap! underlying-conn-ids conj
                              (System/identityHashCode (.unwrap conn ConnectionImpl)))
                       (with-open [stmt (.createStatement conn)
                                   rs   (.executeQuery stmt "SELECT getSetting('session_timezone')")]
                         (.next rs)
                         (.getString rs 1)))))]
      (is (= "America/Santiago" (observe {:session-timezone "America/Santiago"})))
      (let [result (observe nil)]
        ;; Guard: the leak is only observable when the pool hands us the same underlying
        ;; ConnectionImpl. With a freshly invalidated pool and back-to-back borrows this holds;
        ;; if it stops holding, the test has to be fixed.
        (is (apply = @underlying-conn-ids)
            (str "expected both borrows to reuse the same underlying connection: " @underlying-conn-ids))
        (is (= "" result)
            "a borrow without :session-timezone must not inherit the previous borrow's timezone")))))

(deftest ^:parallel clickhouse-connection-string
  (testing "connection with no additional options"
    (is (= ctd/default-connection-params
           (sql-jdbc.conn/connection-details->spec
            :clickhouse
            {}))))
  (testing "custom connection with additional options"
    (is (= (merge
            ctd/default-connection-params
            {:subname "//myclickhouse:9999/foo?sessionTimeout=42"
             :user "bob"
             :password "qaz"
             :ssl true
             :custom_http_params "select_sequential_consistency=1,max_threads=42,allow_experimental_analyzer=0"})
           (sql-jdbc.conn/connection-details->spec
            :clickhouse
            {:host "myclickhouse"
             :port 9999
             :user "bob"
             :password "qaz"
             :dbname "foo"
             :additional-options "sessionTimeout=42"
             :ssl true
             :clickhouse-settings "max_threads=42,allow_experimental_analyzer=0"}))))
  (testing "nil dbname handling"
    (is (= ctd/default-connection-params
           (sql-jdbc.conn/connection-details->spec
            :clickhouse {:dbname nil}))))
  (testing "schema removal"
    (doall
     (for [host ["localhost" "http://localhost" "https://localhost"]]
       (testing (str "for host " host)
         (is (= ctd/default-connection-params
                (sql-jdbc.conn/connection-details->spec
                 :clickhouse {:host host}))))))
    (doall
     (for [host ["myhost" "http://myhost" "https://myhost"]]
       (testing (str "for host " host)
         (is (= (merge ctd/default-connection-params
                       {:subname "//myhost:8123/default"})
                (sql-jdbc.conn/connection-details->spec
                 :clickhouse {:host host}))))))
    (doall
     (for [host ["sub.example.com" "http://sub.example.com" "https://sub.example.com"]]
       (testing (str "for host " host " with some additional params")
         (is (= (merge ctd/default-connection-params
                       {:subname "//sub.example.com:8443/mydb" :ssl true})
                (sql-jdbc.conn/connection-details->spec
                 :clickhouse {:host host :dbname "mydb" :port 8443 :ssl true}))))))))

(deftest ^:parallel clickhouse-connection-string-select-sequential-consistency
  (testing "connection with no additional options"
    (is (= ctd/default-connection-params
           (sql-jdbc.conn/connection-details->spec
            :clickhouse
            {})))))

(deftest ^:parallel clickhouse-tls
  (mt/test-driver :clickhouse
    (let [working-dir        (System/getProperty "user.dir")
          cert-path          (str working-dir "/modules/drivers/clickhouse/.docker/clickhouse/single_node_tls/certificates/ca.crt")
          additional-options (str "sslrootcert=" cert-path)
          timezone           (fn [details]
                               (mt/with-temp [:model/Database {db-id :id} {:engine :clickhouse :details details}]
                                 (driver/db-default-timezone :clickhouse (driver.u/lib-database db-id))))]
      (testing "simple connection with a single database"
        (is (= "UTC"
               (timezone {:ssl                true
                          :host               "server.clickhouseconnect.test"
                          :port               8443
                          :additional-options additional-options}))))
      (testing "connection with multiple databases"
        (is (= "UTC"
               (timezone {:ssl                 true
                          :host                "server.clickhouseconnect.test"
                          :port                8443
                          :enable-multiple-db  true
                          :db-filters-patterns "default, system"
                          :db-filters-type     "inclusion"
                          :additional-options  additional-options})))))))

(deftest ^:parallel clickhouse-nippy
  (mt/test-driver :clickhouse
    (testing "UnsignedByte"
      (let [value (com.clickhouse.data.value.UnsignedByte/valueOf "214")]
        (is (= value (nippy/thaw (nippy/freeze value))))))
    (testing "UnsignedShort"
      (let [value (com.clickhouse.data.value.UnsignedShort/valueOf "62055")]
        (is (= value (nippy/thaw (nippy/freeze value))))))
    (testing "UnsignedInteger"
      (let [value (com.clickhouse.data.value.UnsignedInteger/valueOf "4748364")]
        (is (= value (nippy/thaw (nippy/freeze value))))))
    (testing "UnsignedLong"
      (let [value (com.clickhouse.data.value.UnsignedLong/valueOf "84467440737095")]
        (is (= value (nippy/thaw (nippy/freeze value))))))))

(deftest ^:parallel clickhouse-query-formatting
  (mt/test-driver :clickhouse
    (let [query             (mt/mbql-query venues {:fields [$id] :order-by [[:asc $id]] :limit 5})
          {compiled :query} (qp.compile/compile-with-inline-parameters query)
          pretty            (driver/prettify-native-form :clickhouse compiled)]
      (testing "compiled"
        (is (= "SELECT `test_data`.`venues`.`id` AS `id` FROM `test_data`.`venues` ORDER BY `test_data`.`venues`.`id` ASC LIMIT 5" compiled)))
      (testing "pretty"
        (is (= "SELECT\n  `test_data`.`venues`.`id` AS `id`\nFROM\n  `test_data`.`venues`\nORDER BY\n  `test_data`.`venues`.`id` ASC\nLIMIT\n  5" pretty))))))

(deftest pool-does-not-test-connections-on-checkout-test
  (with-redefs [driver-api/is-test? false]
    (is (false? (get (sql-jdbc.conn/data-warehouse-connection-pool-properties :clickhouse (lib.metadata/database (mt/metadata-provider))) "testConnectionOnCheckout")))))

(deftest ^:parallel clickhouse-can-connect
  (mt/test-driver :clickhouse
    (doall
     (for [[username password] [["default" ""] ["user_with_password" "foo@bar!"]]
           database            ["default" "Special@Characters~"]]
       (testing (format "User `%s` can connect to `%s` with `%s`" username database password)
         (let [details (merge {:user username :password password}
                              (mt/dbdef->connection-details :clickhouse :db {:database-name database}))]
           (is (true? (driver/can-connect? :clickhouse details)))))))))

(deftest ^:parallel clickhouse-additional-options-test
  (testing "additional options not prefixed with `clickhouse_setting_` are moved to custom_http_params (#70777)"
    (mt/test-driver :clickhouse
      (let [details (assoc (:details (mt/db))
                           :additional-options "clickhouse_setting_max_threads=5&max_block_size=50"
                           :clickhouse-settings "max_result_rows=10,max_columns_to_read=20")
            spec   (sql-jdbc.conn/connection-details->spec :clickhouse details)]
        (is (true? (driver/can-connect? :clickhouse details)))
        (is (= "//localhost:8123/default?clickhouse_setting_max_threads=5&max_block_size=50"
               (:subname spec)))
        (is (= "select_sequential_consistency=1,max_result_rows=10,max_columns_to_read=20"
               (:custom_http_params spec)))
        (is (= {:max_threads 5
                :max_block_size 65409 ;; unknown key is ignored
                :max_results_rows 10
                :max_columns_to_read 20}
               (->> ["SELECT getSetting('max_threads') as max_threads,
                             getSetting('max_block_size') as max_block_size,
                             getSetting('max_result_rows') as max_results_rows,
                             getSetting('max_columns_to_read') as max_columns_to_read;"]
                    (jdbc/query spec)
                    first)))))))

(deftest ^:parallel clickhouse-qp-extract-datetime-timezone
  (mt/test-driver :clickhouse
    (is (= "utc" (#'clickhouse-qp/extract-datetime-timezone "datetime('utc')")))
    (is (= "utc" (#'clickhouse-qp/extract-datetime-timezone "datetime64(3, 'utc')")))
    (is (= "europe/amsterdam" (#'clickhouse-qp/extract-datetime-timezone "datetime('europe/amsterdam')")))
    (is (= "europe/amsterdam" (#'clickhouse-qp/extract-datetime-timezone "datetime64(9, 'europe/amsterdam')")))
    (is (= nil (#'clickhouse-qp/extract-datetime-timezone "datetime")))
    (is (= nil (#'clickhouse-qp/extract-datetime-timezone "datetime64")))
    (is (= nil (#'clickhouse-qp/extract-datetime-timezone "datetime64(3)")))))

(deftest ^:synchronized clickhouse-insert
  (mt/test-driver :clickhouse
    (t2.with-temp/with-temp
      [:model/Database db
       {:engine  :clickhouse
        :details (mt/dbdef->connection-details :clickhouse :db {:database-name "default"})}]
      (let [table (keyword (format "insert_table_%s" (u/now-epoch-ms)))]
        (driver/create-table! :clickhouse (:id db) table {:id "Int64", :name "String"})
        (try
          (driver/insert-into! :clickhouse (:id db) table [:id :name] [[42 "Bob"] [43 "Alice"]])
          (is (= #{{:id 42, :name "Bob"}
                   {:id 43, :name "Alice"}}
                 (set (sql-jdbc/query :clickhouse (driver.u/ensure-lib-database db) {:select [:*] :from [table]}))))
          (finally
            (driver/drop-table! :clickhouse (:id db) table)))))))

(deftest ^:parallel percentile-test
  (mt/test-driver
    :clickhouse
    (testing "Percentile with expression arg works correctly (#56485)"
      (let [mp (mt/metadata-provider)
            q (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                  (lib/breakout (lib/with-temporal-bucket (lib.metadata/field mp (mt/id :orders :created_at)) :month))
                  (lib/aggregate (lib/percentile (lib/case [[(lib/< (lib.metadata/field mp (mt/id :orders :created_at))
                                                                    "2018-04-01")
                                                             (lib.metadata/field mp (mt/id :orders :total))]])
                                                 0.7))
                  (lib/limit 3))]
        (is (= [["2016-04-01T00:00:00Z" 52.76]
                ["2016-05-01T00:00:00Z" 81.892]
                ["2016-06-01T00:00:00Z" 71.954]]
               (mt/rows (qp/process-query q))))))))

(deftest ^:parallel discrete-percentile-test
  (sql.qp-test-util/test-percentile-sql
   {:engine       :clickhouse
    :dbms-version {:version "24.4" :semantic-version {:major 24 :minor 4}}}
   {:discrete-percentile   "quantileExactWeightedOrNull(0.9)(`PUBLIC`.`VENUES`.`PRICE`, 1)"
    :discrete-median       "quantileExactWeightedOrNull(0.5)(`PUBLIC`.`VENUES`.`PRICE`, 1)"
    :continuous-percentile "quantile(0.9)(`PUBLIC`.`VENUES`.`PRICE`)"
    :continuous-median     "`median`(`PUBLIC`.`VENUES`.`PRICE`)"}))

(deftest ^:parallel comment-question-mark-test
  (mt/test-driver :clickhouse
    (testing "a query with a question mark in the comment and has a variable should work correctly (#56690)"
      (let [query "SELECT *
                   -- ?
                   FROM test_data.categories
                   WHERE test_data.categories.name = {{category_name}};"]
        (is (= [[1 "African"]]
               (mt/rows
                (qp/process-query
                 {:database (mt/id)
                  :type :native
                  :native {:query query
                           :template-tags {"category_name" {:type         :text
                                                            :name         "category_name"
                                                            :display-name "Category Name"}}}
                  :parameters [{:type   :category
                                :target [:variable [:template-tag "category_name"]]
                                :value  "African"}]}))))))))

(deftest ^:parallel select-question-mark-test
  (mt/test-driver :clickhouse
    (testing "a query that selects a question mark and has a variable should work correctly (#56690)"
      (let [query "SELECT *, '?'
                   FROM test_data.categories
                   WHERE {{category_name}};"]
        (is (= [[1 "African" "?"]]
               (mt/rows
                (qp/process-query
                 {:database (mt/id)
                  :type :native
                  :native {:query query
                           :template-tags {"category_name" {:name         "category_name"
                                                            :display_name "Category Name"
                                                            :type         "dimension"
                                                            :widget-type  "string/contains"
                                                            :options {:case-sensitive false}
                                                            :dimension    [:field (mt/id :categories :name) nil]}}}
                  :parameters [{:options {:case-sensitive false}
                                :type   :string/contains
                                :target [:dimension [:template-tag "category_name"]]
                                :value  ["African"]}]}))))))))

(deftest ^:parallel ternary-with-variable-test
  (mt/test-driver :clickhouse
    (testing "a query with a ternary and a variable should work correctly (#56690)"
      (is (= [[1 "African" 1]]
             (mt/rows
              (qp/process-query
               {:database (mt/id)
                :type :native
                :native {:query "SELECT *, true ? 1 : 0 AS foo
                                 FROM test_data.categories
                                 WHERE name = {{category_name}};"
                         :template-tags {"category_name" {:type         :text
                                                          :name         "category_name"
                                                          :display-name "Category Name"}}}
                :parameters [{:type   :category
                              :target [:variable [:template-tag "category_name"]]
                              :value  "African"}]})))))))

(deftest ^:parallel line-comment-block-comment-test
  (mt/test-driver :clickhouse
    (testing "a query with a line comment followed by a block comment should work correctly (#57149, #62741)"
      (is (= [[1]]
             (mt/rows
              (qp/process-query
               (mt/native-query
                {:query "-- foo
                         /* comment */
                         select 1;"}))))))))

(deftest ^:parallel empty-line-comment-field-filter-test
  (mt/test-driver :clickhouse
    (testing "a query with an empty line comment runs with a field filter (#87105)"
      (let [query (-> (lib/native-query (mt/metadata-provider)
                                        "--\nSELECT count(*) FROM `test_data`.`checkins` WHERE 1 = 1 [[AND {{date}}]]")
                      (lib/with-template-tags {"date" {:name         "date"
                                                       :display-name "Date"
                                                       :type         :dimension
                                                       :field-id     (mt/id :checkins :date)
                                                       :widget-type  :date/all-options}})
                      (assoc :parameters [{:type   :date/all-options
                                           :target [:dimension [:template-tag "date"]]
                                           :value  "2015-04-01~2015-04-30"}]))]
        (is (= [[27]]
               (mt/formatted-rows [int] (qp/process-query query))))))))

(deftest ^:parallel subquery-with-cte-test
  (mt/test-driver :clickhouse
    (testing "a query with a CTE in a subquery should work correctly"
      (is (= [[9]]
             (mt/rows
              (qp/process-query
               (mt/native-query
                {:query "select * from ( with x as ( select 9 ) select * from x ) as y;"}))))))))

(deftest ^:parallel casted-params-test
  (mt/test-driver :clickhouse
    (testing "a query with a with multiple params and one of the casted should work correctly"
      (is (= [[1 "African"] [2 "American"]]
             (mt/rows
              (qp/process-query
               {:database   (mt/id)
                :type       :native
                :native     {:query         "SELECT *
                                             FROM `test_data`.`categories`
                                             WHERE id = {{category_id_1}}::String or id = {{category_id_2}}"
                             :template-tags {"category_id_1" {:type         :number
                                                              :name         "category_id_1"
                                                              :display-name "Category Id 1"}
                                             "category_id_2" {:type         :text
                                                              :name         "category_id_2"
                                                              :display-name "Category Id 2"}}}
                :parameters [{:type   :number/=
                              :target [:variable [:template-tag "category_id_1"]]
                              :value  ["1"]}
                             {:type   :category
                              :target [:variable [:template-tag "category_id_2"]]
                              :value  "2"}]
                :middleware {:format-rows? false}})))))))

(deftest ^:parallel compile-transform-test
  (mt/test-driver :clickhouse
    (testing "compile-transform for clickhouse with empty primary key column"
      (is (= ["CREATE TABLE `PRODUCTS_COPY` ORDER BY () AS SELECT * FROM products" nil]
             (driver/compile-transform :clickhouse {:query {:query "SELECT * FROM products"}
                                                    :output-table "PRODUCTS_COPY"}))))
    (testing "compile-insert generates INSERT INTO"
      (is (= ["INSERT INTO `PRODUCTS_COPY` SELECT * FROM products" nil]
             (driver/compile-insert :clickhouse {:query {:query "SELECT * FROM products"}
                                                 :output-table "PRODUCTS_COPY"}))))))

(deftest ^:parallel clickhouse-db-supports-schemas-test
  (doseq [details [{}
                   {:enable-multiple-db nil}
                   {:enable-multiple-db false}
                   {:enable-multiple-db true}]]
    ;; clickhouse will always use schemas after reversions in 65984 and 68517
    (is (true? (driver/database-supports? :clickhouse :schemas {:details details})))))

(deftest ^:parallel humanize-connection-error-message-test
  (is (= "random message" (driver/humanize-connection-error-message :clickhouse ["random message"])))
  (is (= :username-or-password-incorrect (driver/humanize-connection-error-message :clickhouse ["Failed to create connection"
                                                                                                "Failed to get server info"
                                                                                                "Code: 516. DB::Exception: asdf: Authentication failed: password is incorrect, or there is no user with such name. (AUTHENTICATION_FAILED) (version 25.7.4.11 (official build))"]))))

;; Dataset for testing reserved SQL keyword as table name (#68423)
;; The table name "transaction" is a SQL keyword that causes parsing issues with JDBC driver 0.9.5
(mt/defdataset reserved-keyword-table-name
  [["transaction"
    [{:field-name "event_id", :base-type :type/Integer}
     {:field-name "event_name", :base-type :type/Text}
     {:field-name "amount", :base-type :type/Float}]
    [[1 "purchase" 99.99]
     [2 "refund" -25.00]
     [3 "purchase" 149.50]]]])

(deftest ^:parallel reserved-keyword-table-name-native-query-test
  (mt/test-driver :clickhouse
    (testing "native query against a table named 'transaction' (SQL keyword) should work (#68423)"
      (mt/dataset reserved-keyword-table-name
        (let [db-name (-> (mt/db) :details :db)
              results (qp/process-query
                       (mt/native-query
                        {:query (format "SELECT * FROM %s.transaction" db-name)}))]
          (is (= [[1 1 "purchase" 99.99]
                  [2 2 "refund" -25.0]
                  [3 3 "purchase" 149.5]]
                 (mt/rows results))))))))

(deftest ^:parallel uploads-supported-test
  (mt/test-driver :clickhouse
    (is (true? (driver/database-supports? driver/*driver* :uploads (mt/db))))
    (is (true? (driver/database-supports? driver/*driver* :uploads (assoc-in (mt/db) [:dbms-version :cloud] true))))
    (is (true? (driver/database-supports? driver/*driver* :uploads (assoc-in (mt/db) [:dbms_version :cloud] true))))))

(deftest ^:synchronized csv-upload-and-sync-test
  (testing "ClickHouse CSV uploads work correctly"
    (mt/test-driver :clickhouse
      (let [details   (-> (mt/dbdef->connection-details :clickhouse :db {:database-name "uploads_schema"})
                          (assoc :enable-multiple-db false))
            dbms-version (driver/dbms-version :clickhouse (lib.metadata/database (mt/metadata-provider)))
            conn-spec (sql-jdbc.conn/connection-details->spec :clickhouse details)]
        (driver/create-schema-if-needed! :clickhouse conn-spec "uploads_schema")
        (try
          (mt/with-temp [:model/Database db {:engine  :clickhouse
                                             :details details
                                             :dbms_version dbms-version}]
            (is (true? (driver/database-supports? :clickhouse :uploads db)))
            (testing "an upload schema is required"
              (is (thrown-with-msg?
                   clojure.lang.ExceptionInfo
                   #"A schema has not been set."
                   (upload-test/do-with-uploaded-example-csv!
                    {:db-id (:id db)
                     :auxiliary-sync-steps :synchronous
                     :schema-name ""}
                    identity))))
            (testing "upload models work after sync"
              (upload-test/do-with-uploaded-example-csv!
               {:db-id (:id db)
                :auxiliary-sync-steps :synchronous
                :schema-name "uploads_schema"}
               (fn [model]
                 (let [query-model (fn []
                                     (let [mp   (lib-be/application-database-metadata-provider (:id db))
                                           card (lib.metadata/card mp (:id model))]
                                       (->> (lib/query mp card)
                                            (qp/process-query)
                                            (mt/formatted-rows [int str]))))]
                   (is (= [[1 " Luke Skywalker"]
                           [2 " Darth Vader"]]
                          (query-model)))
                   (sync/sync-database! (:id db) {:scan :schema})
                   (is (= [[1 " Luke Skywalker"]
                           [2 " Darth Vader"]]
                          (query-model))))))))
          (finally
            (jdbc/execute! conn-spec ["DROP DATABASE IF EXISTS `uploads_schema`"])))))))

(deftest ^:parallel type->database-type-test
  (testing "type->database-type multimethod returns correct ClickHouse types"
    (are [base-type expected] (= expected (driver/type->database-type :clickhouse base-type))
      :type/Boolean            [[:raw "Nullable(Boolean)"]]
      :type/Float              [[:raw "Nullable(Float64)"]]
      :type/Integer            [[:raw "Nullable(Int32)"]]
      :type/Number             [[:raw "Nullable(Int64)"]]
      :type/Text               [[:raw "Nullable(String)"]]
      :type/TextLike           [[:raw "Nullable(String)"]]
      :type/Date               [[:raw "Nullable(Date32)"]]
      :type/DateTime           [[:raw "Nullable(DateTime64(3))"]]
      :type/DateTimeWithTZ     [[:raw "Nullable(DateTime64(3, 'UTC'))"]])))

(deftest ^:parallel query-with-cte-subquery-and-param-test
  (mt/test-driver :clickhouse
    (testing "a query with a CTE in a subquery and a parameter should work correctly"
      (is (= [[1 "abc"]]
             (mt/rows
              (qp/process-query
               {:database (mt/id)
                :type :native
                :native {:query "SELECT id, val FROM ( WITH foo AS ( SELECT 1 id, 'abc' val ) SELECT * FROM foo ) WHERE val = {{val}} LIMIT 1048575"
                         :template-tags {"val" {:type :text
                                                :name "val"
                                                :display-name "Val"}}}
                :parameters [{:type "string/="
                              :target [:variable [:template-tag "val"]]
                              :value ["abc"]}]})))))))

(deftest ^:parallel native-query-cte-filtering-test
  (mt/test-driver :clickhouse
    (testing "can filter on a saved native query with a CTE (#63635)"
      (let [native-query (mt/native-query
                          {:query "with base as (select 1 id, 'abc' val) select * from base"})
            card-data    (mt/card-with-source-metadata-for-query native-query)]
        (mt/with-temp [:model/Card {card-id :id} card-data]
          (let [mp       (mt/metadata-provider)
                card-mp  (lib.metadata/card mp card-id)
                val-col  (some #(when (= "val" (:name %)) %)
                               (lib.card/card-returned-columns mp card-mp))]
            (is (= [[1 "abc"]]
                   (-> (lib/query mp card-mp)
                       (lib/filter (lib/= val-col "abc"))
                       (qp/process-query)
                       (mt/rows))))))))))

(deftest ^:parallel recursive-cte-native-query-test
  (mt/test-driver :clickhouse
    (testing "can execute a native query with a recursive CTE (#73161)"
      (is (= [[1] [2] [3]]
             (->> "WITH RECURSIVE t AS ( SELECT 1 AS n UNION ALL SELECT n + 1 FROM t WHERE n < 3 ) SELECT * FROM t;"
                  (lib/native-query (mt/metadata-provider))
                  (qp/process-query)
                  (mt/formatted-rows [int])))))))

(deftest ^:parallel query-with-boolean-setting-test
  (mt/test-driver :clickhouse
    (testing "can execute a query with settings set to a boolean (#73431)"
      (is (= [[2]]
             (->> "select 2 SETTINGS use_query_cache = true"
                  (lib/native-query (mt/metadata-provider))
                  (qp/process-query)
                  (mt/rows)))))))

(defn- check-legacy-dbname [dbname exp-name]
  (let [details (assoc (:details (mt/db)) :dbname dbname)
        spec    (sql-jdbc.conn/connection-details->spec :clickhouse details)]
    (is (true? (driver/can-connect? :clickhouse details)))
    (is (= (format "//localhost:8123/%s" exp-name)
           (:subname spec)))))

(deftest ^:parallel handle-db-names-with-spaces-test
  (mt/test-driver :clickhouse
    (are [dbname exp-name] (check-legacy-dbname dbname exp-name)
      "test_data default fake_db" "test_data"
      "test_data"                 "test_data"
      ""                          ""
      nil                         "default")))

(deftest ^:parallel handle-db-names-with-commas-test
  (mt/test-driver :clickhouse
    (are [dbname exp-name] (check-legacy-dbname dbname exp-name)
      "test_data, fake_db" "test_data"
      "test_data,fake_db"  "test_data"
      "test_data,"         "test_data")))

;; TODO (lbrdnk 2026-01-23): Excplicit exceptions from [[metabase.driver.util/parsed-query]] are shutdown
;;                           at the moment to avoid potential log flooding. We should revisit this during further
;;                           parsing work.
#_(deftest ^:parallel parse-final-identifier-test
    (mt/test-driver
      :clickhouse
      (testing "`final` is not allowed as identifier on Clickhouse, parsing fails with an exception"
        (mt/with-temp [:model/Database db {:engine "clickhouse"
                                           :name "final"
                                           :initial_sync_status "complete"}]
          (mt/with-db
            db
            (let [mp (mt/metadata-provider)
                  broken-query (lib/native-query mp "select final from final")]
              (is (thrown-with-msg? Exception #"SQL parsing failed."
                                    (driver/native-query-deps :clickhouse broken-query)))
              (is (thrown-with-msg? Exception #"SQL parsing failed."
                                    (driver/native-result-metadata :clickhouse broken-query)))
              (is (thrown-with-msg? Exception #"SQL parsing failed."
                                    (driver/validate-native-query-fields :clickhouse broken-query)))))))))

(deftest ^:parallel set-role-statement-quotes-role-test
  (are [role sql] (= sql
                     (sql-jdbc/set-role-statement :clickhouse nil role))
    ;; the whole role is quoted as a single identifier
    "x"                             "SET ROLE \"x\""
    ;; a comma is part of the role name, not a separator between roles
    "x,y"                           "SET ROLE \"x,y\""
    "a,b"                           "SET ROLE \"a,b\""
    ;; an already-quoted value is left as-is
    "\"x\""                         "SET ROLE \"x\""
    ;; default database role is emitted verbatim, not quoted
    "NONE"                          "SET ROLE NONE"
    ;; interior double-quotes are doubled
    "x\"; SELECT sleep(10); --"     "SET ROLE \"x\"\"; SELECT sleep(10); --\""
    "\"x\"; SELECT sleep(10); --\"" "SET ROLE \"x\"\"; SELECT sleep(10); --\""
    ;; a trailing backslash is escaped so it cannot close the quoted identifier
    "foo\\"                         "SET ROLE \"foo\\\\\""
    "a\\\"b"                        "SET ROLE \"a\\\\\"\"b\""
    ;; a lone double-quote is a one-character role name, not an already-quoted empty one -- it must still come
    ;; out as a terminated identifier
    "\""                            "SET ROLE \"\"\"\""))

(deftest ^:parallel clickhouse-server-errors-need-more-than-class-22-test
  (mt/test-driver :clickhouse
    (doseq [[message code] [["Memory limit exceeded" 241] ["Too many rows or bytes" 396]]]
      (let [e (SQLException. ^String message "22000" (int code))]
        (is (false? (#'sql-jdbc.execute/error-in-query? :clickhouse e)))
        (is (true? (#'sql-jdbc.execute/error-in-query? :h2 e)))))))

(deftest ^:synchronized cancel-slow-query-via-query-timeout-test
  (mt/test-driver :clickhouse
    (testing "Slow query is cancelled when *query-timeout-ms* elapses"
      (sql-jdbc.conn/invalidate-pool-for-db! (mt/id))
      ;; Make the pool before the binding. c3p0 sets `unreturnedConnectionTimeout` from `*query-timeout-ms*`.
      (qp/process-query (lib/native-query (mt/metadata-provider) "SELECT 1"))
      (binding [driver.settings/*query-timeout-ms* 5000]
        (let [timer   (u/start-timer)
              query   (lib/native-query (mt/metadata-provider)
                                        "SELECT sleepEachRow(1) FROM numbers(120) SETTINGS max_block_size = 1")
              result  (try
                        (qp/process-query query)
                        (catch Throwable e e))
              elapsed (u/since-ms timer)]
          (is (instance? Throwable result))
          (is (str/includes? (ex-message result) "QUERY_WAS_CANCELLED"))
          (is (<= driver.settings/*query-timeout-ms*
                  elapsed
                  (* 3 driver.settings/*query-timeout-ms*))))))))

(deftest ^:parallel url-building-details-reject-separators-test
  (doseq [details [{:host "https://a/b;c" :port 8443 :dbname "d"}
                   {:host "https://a/b?c" :port 8443 :dbname "d"}]]
    (testing (pr-str details)
      (is (=? {:status-code 400}
              (try (driver.u/validate-connection-parameters! :clickhouse details)
                   nil
                   (catch clojure.lang.ExceptionInfo e
                     (ex-data e)))))))
  (testing "a host written as a URL with a scheme and path is still allowed"
    (is (nil? (driver.u/validate-connection-parameters!
               :clickhouse {:host "https://ch.example.com/x" :port 8443 :dbname "d"})))))

(deftest readonly-user-test
  (mt/test-driver :clickhouse
    (testing "A user with `readonly = 1` can run queries"
      (try
        (ctd/exec-statements ["CREATE SETTINGS PROFILE OR REPLACE metabase_readonly_profile SETTINGS
                                 readonly = 1 READONLY,
                                 select_sequential_consistency CHANGEABLE_IN_READONLY,
                                 max_execution_time = 30 READONLY;"
                              "CREATE USER OR REPLACE metabase_readonly_user NOT IDENTIFIED
                                 SETTINGS PROFILE metabase_readonly_profile;"]
                             {})
        (mt/with-temp [:model/Database db {:engine  :clickhouse
                                           :details (-> (mt/dbdef->connection-details :clickhouse :db {:database-name "default"})
                                                        (dissoc :clickhouse-settings)
                                                        (assoc :user "metabase_readonly_user"))}]
          (mt/with-db db
            (is (= [[1 30]]
                   (->> (str "SELECT toInt64(getSetting('select_sequential_consistency')), "
                             "toInt64(getSetting('max_execution_time'))")
                        (lib/native-query (mt/metadata-provider))
                        qp/process-query
                        mt/rows)))
            (testing "and sync can read the row counts of the tables, with no time limit it cannot set"
              (is (map? (#'clickhouse-introspection/query-row-count-estimates
                         :clickhouse (driver.u/ensure-lib-database db) ["default"]))))))
        (finally
          (ctd/exec-statements ["DROP USER IF EXISTS metabase_readonly_user;"
                                "DROP SETTINGS PROFILE IF EXISTS metabase_readonly_profile;"]
                               {}))))))

(deftest init-workspace-isolation-uses-admin-overlay-test
  (mt/test-driver :clickhouse
    (mt/when-ee-evailable
     (mt/with-premium-features #{:workspaces}
       (testing "a Toucan Database row's admin overlay supplies the canonical database the workspace user may see"
         (let [database  (assoc (mt/db) :admin_details {:db "system"})
               workspace {:id (rand-int 1000000) :name "ws-admin-overlay"}
               workspace (merge workspace (driver/workspace-isolation-details :clickhouse database workspace))
               spec      (sql-jdbc.conn/connection-details->spec :clickhouse (:details (mt/db)))]
           (driver.conn/with-admin-connection
             (try
               (driver/init-workspace-isolation! :clickhouse database workspace)
               (is (some #(str/includes? % "GRANT SHOW DATABASES ON system.*")
                         (map (comp first vals)
                              (jdbc/query spec [(format "SHOW GRANTS FOR `%s`" (-> workspace :database_details :user))]))))
               (finally
                 (driver/destroy-workspace-isolation! :clickhouse database workspace))))))))))

(deftest ^:parallel workspace-sqls-test
  (testing "init creates the database and user with plain CREATEs, and never resets an existing user's password"
    (let [sqls (#'clickhouse/init-workspace-sqls "mb_iso_db" "mb_iso_user" "pw''d" "canon")]
      (is (= ["CREATE DATABASE `mb_iso_db`"
              "CREATE USER `mb_iso_user` IDENTIFIED BY 'pw''d'"
              "GRANT SELECT, INSERT, CREATE TABLE, DROP TABLE ON `mb_iso_db`.* TO `mb_iso_user`"
              "GRANT SHOW DATABASES ON `canon`.* TO `mb_iso_user`"]
             sqls))
      (is (not-any? #(re-find #"IF NOT EXISTS|ALTER USER" %) sqls))))
  (testing (str "teardown locks the user out, ends its running queries, drops the database, drops the user, then ends "
                "the queries that started before DROP USER")
    (is (= ["ALTER USER IF EXISTS `mb_iso_user` HOST NONE"
            "KILL QUERY WHERE user = 'mb_iso_user' SYNC"
            "DROP DATABASE IF EXISTS `mb_iso_db` SYNC"
            "DROP USER IF EXISTS `mb_iso_user`"
            "KILL QUERY WHERE user = 'mb_iso_user' SYNC"]
           (#'clickhouse/destroy-workspace-sqls "mb_iso_db" "mb_iso_user"))))
  (testing "string literals escape backslashes too: ClickHouse always reads \\ as an escape"
    (is (= "KILL QUERY WHERE user = 'a\\\\b''c' SYNC"
           (second (#'clickhouse/destroy-workspace-sqls "db" "a\\b'c"))))))

(defn- failing-statement
  "A Statement whose `execute` runs each SQL through `results`: a SQLException value is thrown, anything else returns."
  ^Statement [results]
  (reify Statement
    (^boolean execute [_ ^String sql]
      (let [r (get results sql)]
        (if (instance? SQLException r) (throw ^SQLException r) true)))))

(defn- statement-failing-at
  "A Statement whose `execute` throws `(errors n)` on its nth call, counting from 0, and returns on any other call.
  Teardown runs the same KILL QUERY twice, so only the call's position tells the two apart."
  ^Statement [errors]
  (let [calls (atom -1)]
    (reify Statement
      (^boolean execute [_ ^String _sql]
        (if-let [e (get errors (swap! calls inc))]
          (throw ^SQLException e)
          true)))))

(deftest create-workspace-object-failed-undo-test
  (testing "a late collision whose undo fails still throws the 409, and logs the undo error"
    (let [stmt (failing-statement {"CREATE USER u" (SQLException. "exists" "" 493)
                                   "DROP DATABASE d" (SQLException. "undo failed")})]
      (mt/with-log-messages-for-level [messages [metabase.driver.clickhouse :warn]]
        (let [e (is (thrown? clojure.lang.ExceptionInfo
                             (#'clickhouse/create-workspace-object! stmt "CREATE USER u" :user "u" ["DROP DATABASE d"])))]
          (is (=? {:status-code 409 :workspace/cleanup? false} (ex-data e))))
        (is (=? [{:level :warn :message "Refused the existing user `u` and left it unchanged. Could not undo what this init created: run DROP DATABASE d by hand."}]
                (messages)))
        (is (= "undo failed" (some-> (messages) first :e ex-message)))))))

(deftest destroy-workspace-keeps-kill-error-test
  (testing "when KILL QUERY and DROP DATABASE both fail, the KILL error is suppressed on the DROP DATABASE error"
    (let [kill-error (SQLException. "kill failed")
          stmt       (statement-failing-at {1 kill-error 2 (SQLException. "drop failed")})
          e          (is (thrown? SQLException (#'clickhouse/destroy-workspace! stmt "d" "u")))]
      (is (= "drop failed" (ex-message e)))
      (is (= [kill-error] (vec (.getSuppressed ^Throwable e))))))
  (testing "when DROP DATABASE fails, DROP USER does not run: a view in the database may have the user as its definer"
    (let [[_ _ drop-db drop-user] (#'clickhouse/destroy-workspace-sqls "d" "u")
          e                       (is (thrown? SQLException
                                               (#'clickhouse/destroy-workspace!
                                                (failing-statement {drop-db   (SQLException. "drop database failed")
                                                                    drop-user (SQLException. "drop user ran")})
                                                "d" "u")))]
      (is (= "drop database failed" (ex-message e)))
      (is (empty? (.getSuppressed ^Throwable e)))))
  (testing "when DROP USER fails, its error is thrown"
    (let [[_ _ _ drop-user] (#'clickhouse/destroy-workspace-sqls "d" "u")
          drop-user-error   (SQLException. "drop user failed")]
      (is (identical? drop-user-error
                      (try (#'clickhouse/destroy-workspace! (failing-statement {drop-user drop-user-error}) "d" "u")
                           nil
                           (catch Throwable t t))))))
  (testing "when only the first KILL QUERY fails, for lack of a grant, the error names both grants it may lack"
    (let [kill-error (SQLException. "Code: 497. DB::Exception: <Unreadable error message> (transport error: 403)" "" 497)
          e          (is (thrown? clojure.lang.ExceptionInfo
                                  (#'clickhouse/destroy-workspace! (statement-failing-at {1 kill-error}) "d" "u")))]
      (is (re-find #"lacks the KILL QUERY grant or SELECT on system\.processes" (ex-message e)))
      (is (identical? kill-error (ex-cause e)))))
  (testing "when only the first KILL QUERY fails for another reason, its error is rethrown as is"
    (let [kill-error (SQLException. "kill failed")]
      (is (identical? kill-error
                      (try (#'clickhouse/destroy-workspace! (statement-failing-at {1 kill-error}) "d" "u")
                           nil
                           (catch Throwable t t))))))
  (testing "when only the KILL QUERY after DROP USER fails, its error is thrown"
    (let [kill-error (SQLException. "kill failed")]
      (is (identical? kill-error
                      (try (#'clickhouse/destroy-workspace! (statement-failing-at {4 kill-error}) "d" "u")
                           nil
                           (catch Throwable t t))))))
  (testing "when both KILL QUERYs fail for lack of the grant, one error names the grant"
    (let [kill-error  (SQLException. "Code: 497. DB::Exception: Not enough privileges" "" 497)
          kill-error2 (SQLException. "Code: 497. DB::Exception: Not enough privileges" "" 497)
          e           (is (thrown? clojure.lang.ExceptionInfo
                                   (#'clickhouse/destroy-workspace!
                                    (statement-failing-at {1 kill-error 4 kill-error2}) "d" "u")))]
      (is (re-find #"lacks the KILL QUERY grant" (ex-message e)))
      (is (identical? kill-error (ex-cause e)))
      (is (empty? (.getSuppressed ^Throwable e))))))

(deftest destroy-workspace-alter-user-error-test
  (testing "when only ALTER USER fails, the other statements still run, and its error is logged, not thrown"
    (let [sqls       (#'clickhouse/destroy-workspace-sqls "d" "u")
          lock-error (SQLException. "Code: 497. DB::Exception: Not enough privileges" "" 497)
          ran        (atom [])
          stmt       (failing-statement {(first sqls) lock-error})
          recording  (reify Statement
                       (^boolean execute [_ ^String sql]
                         (swap! ran conj sql)
                         (.execute stmt sql)))]
      (mt/with-log-messages-for-level [messages [metabase.driver.clickhouse :warn]]
        (is (nil? (#'clickhouse/destroy-workspace! recording "d" "u")))
        (is (= sqls @ran))
        (is (=? [{:level :warn :message "Could not lock out the workspace user `u` before dropping it. Dropped the user and its database `d`."}]
                (messages)))
        (is (identical? lock-error (some-> (messages) first :e))))))
  (testing "when ALTER USER and KILL QUERY both fail for lack of grants, the error names the KILL QUERY grant"
    (let [kill-error (SQLException. "Code: 497. DB::Exception: <Unreadable error message> (transport error: 403)" "" 497)
          e          (is (thrown? clojure.lang.ExceptionInfo
                                  (#'clickhouse/destroy-workspace!
                                   (statement-failing-at {0 (SQLException. "lock failed" "" 497) 1 kill-error})
                                   "d" "u")))]
      (is (re-find #"lacks the KILL QUERY grant" (ex-message e)))
      (is (identical? kill-error (ex-cause e)))))
  (testing "when ALTER USER and DROP DATABASE fail, the DROP DATABASE error is thrown with the ALTER USER error suppressed"
    (let [[lock _ drop-db drop-user] (#'clickhouse/destroy-workspace-sqls "d" "u")
          lock-error                 (SQLException. "lock failed")
          e                          (is (thrown? SQLException
                                                  (#'clickhouse/destroy-workspace!
                                                   (failing-statement {lock      lock-error
                                                                       drop-db   (SQLException. "drop database failed")
                                                                       drop-user (SQLException. "drop user ran")})
                                                   "d" "u")))]
      (is (= "drop database failed" (ex-message e)))
      (is (= [lock-error] (vec (.getSuppressed ^Throwable e)))))))

(defn- workspace-for-test [label]
  (let [workspace {:id (rand-int 100000000) :name label}]
    (merge workspace (driver/workspace-isolation-details :clickhouse (mt/db) workspace))))

(defn- workspace-user-spec [workspace]
  (sql-jdbc.conn/connection-details->spec :clickhouse (merge (:details (mt/db)) (:database_details workspace))))

(deftest ^:synchronized init-workspace-isolation-refuses-existing-objects-test
  (mt/test-driver :clickhouse
    (mt/when-ee-evailable
     (mt/with-premium-features #{:workspaces}
       (let [first-ws  (workspace-for-test "ws-refuse")
             ;; same deterministic names, a new random password
             second-ws (merge first-ws (driver/workspace-isolation-details :clickhouse (mt/db) first-ws))
             other-ws  (workspace-for-test "ws-refuse-db")
             admin     (sql-jdbc.conn/connection-details->spec :clickhouse (:details (mt/db)))]
         (try
           (driver/init-workspace-isolation! :clickhouse (mt/db) first-ws)
           (testing "a second init for the same workspace refuses the existing user and leaves it unchanged"
             (let [e (is (thrown? clojure.lang.ExceptionInfo
                                  (driver/init-workspace-isolation! :clickhouse (mt/db) second-ws)))]
               (is (= {:status-code 409, :workspace/cleanup? false, :user (-> first-ws :database_details :user)}
                      (ex-data e))))
             (is (= [{:one 1}] (jdbc/query (workspace-user-spec first-ws) ["SELECT 1 AS one"]))
                 "the first init's password still authenticates"))
           (testing "init refuses a database that already has the workspace's name, before creating the user"
             (jdbc/execute! admin [(format "CREATE DATABASE `%s`" (:schema other-ws))])
             (let [e (is (thrown? clojure.lang.ExceptionInfo
                                  (driver/init-workspace-isolation! :clickhouse (mt/db) other-ws)))]
               (is (= {:status-code 409, :workspace/cleanup? false, :database (:schema other-ws)}
                      (ex-data e))))
             (is (empty? (jdbc/query admin ["SELECT 1 FROM system.users WHERE name = ?"
                                            (-> other-ws :database_details :user)]))))
           (finally
             (driver/destroy-workspace-isolation! :clickhouse (mt/db) first-ws)
             (driver/destroy-workspace-isolation! :clickhouse (mt/db) other-ws))))))))

(deftest ^:synchronized init-workspace-isolation-system-db-precondition-test
  (mt/test-driver :clickhouse
    (mt/when-ee-evailable
     (mt/with-premium-features #{:workspaces}
       (let [workspace (workspace-for-test "ws-system-db")
             probe     (workspace-for-test "ws-system-db-probe")
             admin     (sql-jdbc.conn/connection-details->spec :clickhouse (:details (mt/db)))
             ;; what this server does for a user with no grants: the answer init's precondition has to match
             readable? (try
                         (jdbc/execute! admin [(format "CREATE USER `%s` IDENTIFIED BY '%s'"
                                                       (-> probe :database_details :user)
                                                       (-> probe :database_details :password))])
                         (jdbc/query (workspace-user-spec probe) ["SELECT 1 FROM system.processes LIMIT 0"])
                         true
                         (catch SQLException e
                           (if (= 497 (.getErrorCode e)) false (throw e)))
                         (finally
                           (jdbc/execute! admin [(format "DROP USER IF EXISTS `%s`" (-> probe :database_details :user))])))]
         (try
           (if readable?
             (testing "init throws a 412 when every user can read the system database"
               (let [e (is (thrown-with-msg? clojure.lang.ExceptionInfo #"select_from_system_db_requires_grant"
                                             (driver/init-workspace-isolation! :clickhouse (mt/db) workspace)))]
                 (is (= {:status-code 412} (ex-data e)))))
             (testing "init succeeds, and the workspace user cannot read system.query_log"
               (driver/init-workspace-isolation! :clickhouse (mt/db) workspace)
               (is (= 497 ; ACCESS_DENIED
                      (try (jdbc/query (workspace-user-spec workspace) ["SELECT 1 FROM system.query_log LIMIT 0"])
                           nil
                           (catch SQLException e (.getErrorCode e)))))))
           (finally
             (driver/destroy-workspace-isolation! :clickhouse (mt/db) workspace))))))))

(deftest ^:synchronized init-workspace-isolation-system-db-412-test
  (mt/test-driver :clickhouse
    (mt/when-ee-evailable
     (mt/with-premium-features #{:workspaces}
       ;; the CI image already requires the grant, so [[init-workspace-isolation-system-db-precondition-test]] runs only
       ;; its success branch there; this fakes the server's answer to reach the 412
       (let [workspace (workspace-for-test "ws-system-db-412")]
         (try
           (mt/with-dynamic-fn-redefs [clickhouse/system-db-readable? (constantly true)]
             (testing "init throws a 412 when the workspace user can read the system database"
               (let [e (is (thrown-with-msg? clojure.lang.ExceptionInfo #"select_from_system_db_requires_grant"
                                             (driver/init-workspace-isolation! :clickhouse (mt/db) workspace)))]
                 (is (= {:status-code 412} (ex-data e))))))
           (finally
             (driver/destroy-workspace-isolation! :clickhouse (mt/db) workspace))))))))

(deftest ^:synchronized destroy-workspace-isolation-kills-running-queries-test
  (mt/test-driver :clickhouse
    (mt/when-ee-evailable
     (mt/with-premium-features #{:workspaces}
       (let [workspace (workspace-for-test "ws-kill")
             user      (-> workspace :database_details :user)
             admin     (sql-jdbc.conn/connection-details->spec :clickhouse (:details (mt/db)))
             running?  #(seq (jdbc/query admin ["SELECT 1 FROM system.processes WHERE user = ?" user]))]
         (try
           (driver/init-workspace-isolation! :clickhouse (mt/db) workspace)
           (let [slow (future
                        (try
                          (jdbc/query (workspace-user-spec workspace)
                                      [(str "SELECT sleepEachRow(1) FROM numbers(120) "
                                            "SETTINGS max_block_size = 1, function_sleep_max_microseconds_per_block = 1000000000")])
                          :finished
                          (catch Throwable t t)))]
             (is (u/poll {:thunk running? :done? some? :timeout-ms 10000 :interval-ms 100})
                 "the workspace user's query is running")
             (driver/destroy-workspace-isolation! :clickhouse (mt/db) workspace)
             (testing "teardown ended the query instead of leaving it to run"
               (is (not (running?)))
               (let [result (deref slow 10000 ::timeout)]
                 (is (instance? Throwable result))
                 (is (re-find #"(?i)cancel" (str (ex-message result) (some-> result ex-cause ex-message)))))))
           (finally
             (driver/destroy-workspace-isolation! :clickhouse (mt/db) workspace))))))))

(deftest ^:synchronized destroy-workspace-ends-a-query-that-starts-before-drop-user-test
  (mt/test-driver :clickhouse
    (mt/when-ee-evailable
     (mt/with-premium-features #{:workspaces}
       (let [workspace (workspace-for-test "ws-late-query")
             user      (-> workspace :database_details :user)
             admin     (sql-jdbc.conn/connection-details->spec :clickhouse (:details (mt/db)))
             running?  #(seq (jdbc/query admin ["SELECT 1 FROM system.processes WHERE user = ?" user]))
             slow      (atom nil)
             started?  (atom nil)]
         (try
           (driver/init-workspace-isolation! :clickhouse (mt/db) workspace)
           (sql-jdbc.execute/do-with-connection-with-options
            :clickhouse (mt/id) {:write? true}
            (fn [^Connection conn]
              (with-open [stmt (.createStatement conn)]
                (#'clickhouse/destroy-workspace!
                 (reify Statement
                   (^boolean execute [_ ^String sql]
                     (cond
                       ;; as for an admin login without ALTER USER: the user is not locked out
                       (str/starts-with? sql "ALTER USER")
                       (throw (SQLException. "Code: 497. DB::Exception: Not enough privileges" "" 497))

                       ;; the user starts a query after the first KILL QUERY, before DROP USER
                       (str/starts-with? sql "DROP USER")
                       (do (reset! slow (future
                                          (try
                                            (jdbc/query (workspace-user-spec workspace)
                                                        [(str "SELECT sleepEachRow(1) FROM numbers(120) "
                                                              "SETTINGS max_block_size = 1, "
                                                              "function_sleep_max_microseconds_per_block = 1000000000")])
                                            :finished
                                            (catch Throwable t t))))
                           (reset! started? (u/poll {:thunk running? :done? some? :timeout-ms 10000 :interval-ms 100}))
                           (.execute stmt sql))

                       :else
                       (.execute stmt sql))))
                 (:schema workspace) user))))
           (is (some? @started?) "the workspace user's query was running before DROP USER")
           (testing "teardown ended the query that started before DROP USER"
             (is (not (running?)))
             (let [result (deref @slow 10000 ::timeout)]
               (is (instance? Throwable result))
               (is (re-find #"(?i)cancel" (str (ex-message result) (some-> result ex-cause ex-message))))))
           (finally
             (driver/destroy-workspace-isolation! :clickhouse (mt/db) workspace))))))))

(deftest ^:synchronized init-workspace-isolation-refuses-objects-created-after-the-check-test
  (mt/test-driver :clickhouse
    (mt/when-ee-evailable
     (mt/with-premium-features #{:workspaces}
       (let [db-ws   (workspace-for-test "ws-race-db")
             user-ws (workspace-for-test "ws-race-user")
             user    (-> user-ws :database_details :user)
             other   {:user user :password "other-owner-pw"}
             admin   (sql-jdbc.conn/connection-details->spec :clickhouse (:details (mt/db)))
             exists? (fn [table object-name]
                       (boolean (seq (jdbc/query admin [(format "SELECT 1 FROM %s WHERE name = ?" table) object-name]))))]
         (try
           ;; the objects appear after the check: another init got there first, or the admin cannot see them
           (mt/with-dynamic-fn-redefs [clickhouse/check-workspace-names-free! (constantly nil)]
             (testing "a database that exists makes CREATE DATABASE fail with the 409 that skips teardown"
               (jdbc/execute! admin [(format "CREATE DATABASE `%s`" (:schema db-ws))])
               (let [e (is (thrown? clojure.lang.ExceptionInfo
                                    (driver/init-workspace-isolation! :clickhouse (mt/db) db-ws)))]
                 (is (= {:status-code 409, :workspace/cleanup? false, :database (:schema db-ws)}
                        (ex-data e))))
               (is (exists? "system.databases" (:schema db-ws)))
               (is (not (exists? "system.users" (-> db-ws :database_details :user)))))
             (testing "a user that exists makes CREATE USER fail with the same 409, after init drops its own database"
               (jdbc/execute! admin [(format "CREATE USER `%s` IDENTIFIED BY '%s'" user (:password other))])
               (let [e (is (thrown? clojure.lang.ExceptionInfo
                                    (driver/init-workspace-isolation! :clickhouse (mt/db) user-ws)))]
                 (is (= {:status-code 409, :workspace/cleanup? false, :user user}
                        (ex-data e))))
               (is (not (exists? "system.databases" (:schema user-ws)))
                   "the database this init created is gone")
               (is (= [{:one 1}] (jdbc/query (workspace-user-spec (assoc user-ws :database_details other))
                                             ["SELECT 1 AS one"]))
                   "the other owner's user is unchanged")))
           (finally
             (driver/destroy-workspace-isolation! :clickhouse (mt/db) db-ws)
             (driver/destroy-workspace-isolation! :clickhouse (mt/db) user-ws))))))))

(deftest ^:synchronized destroy-workspace-isolation-drops-database-when-kill-fails-test
  (mt/test-driver :clickhouse
    (mt/when-ee-evailable
     (mt/with-premium-features #{:workspaces}
       (let [workspace  (workspace-for-test "ws-no-kill")
             user       (-> workspace :database_details :user)
             ;; an admin login that can drop users and databases, and read system.processes, but lacks KILL QUERY
             no-kill    {:user (str "mb_test_no_kill_" (rand-int 100000000)) :password "no-kill-pw"}
             admin      (sql-jdbc.conn/connection-details->spec :clickhouse (:details (mt/db)))
             running?   #(seq (jdbc/query admin ["SELECT 1 FROM system.processes WHERE user = ?" user]))
             db-exists? #(seq (jdbc/query admin ["SELECT 1 FROM system.databases WHERE name = ?" (:schema workspace)]))]
         (try
           (jdbc/execute! admin [(format "CREATE USER `%s` IDENTIFIED BY '%s'" (:user no-kill) (:password no-kill))])
           (jdbc/execute! admin [(format "GRANT SHOW, DROP DATABASE, DROP USER ON *.* TO `%s`" (:user no-kill))])
           ;; without it, KILL QUERY is denied for lack of SELECT on system.processes, not of KILL QUERY
           (jdbc/execute! admin [(format "GRANT SELECT ON system.processes TO `%s`" (:user no-kill))])
           (driver/init-workspace-isolation! :clickhouse (mt/db) workspace)
           (future
             (try
               (jdbc/query (workspace-user-spec workspace)
                           [(str "SELECT sleepEachRow(1) FROM numbers(120) "
                                 "SETTINGS max_block_size = 1, function_sleep_max_microseconds_per_block = 1000000000")])
               (catch Throwable t t)))
           (is (u/poll {:thunk running? :done? some? :timeout-ms 10000 :interval-ms 100})
               "the workspace user's query is running")
           (testing "KILL QUERY fails without the grant, but teardown still drops the database, then reports the error"
             (let [e (is (thrown? clojure.lang.ExceptionInfo
                                  (driver.conn/with-swapped-connection-details (mt/id) no-kill
                                    (driver/destroy-workspace-isolation! :clickhouse (mt/db) workspace))))]
               (testing "with a message that names the missing grant and says what teardown dropped"
                 (is (= (format (str "Dropped the workspace user `%s` and its database `%s`, but could not check for "
                                     "and end the user's running queries: the admin connection's login lacks the KILL "
                                     "QUERY grant or SELECT on system.processes. Without SELECT on system.processes, "
                                     "teardown fails on every retry. Without KILL QUERY, the queries run until they "
                                     "finish, and teardown fails until then. Grant both to the login and retry.")
                                user (:schema workspace))
                        (ex-message e))))
               (is (= 497 (some-> ^SQLException (ex-cause e) .getErrorCode)))) ; ACCESS_DENIED
             (is (not (db-exists?))))
           (finally
             (driver/destroy-workspace-isolation! :clickhouse (mt/db) workspace)
             (jdbc/execute! admin [(format "DROP USER IF EXISTS `%s`" (:user no-kill))]))))))))

(deftest ^:synchronized destroy-workspace-isolation-without-alter-user-grant-test
  (mt/test-driver :clickhouse
    (mt/when-ee-evailable
     (mt/with-premium-features #{:workspaces}
       (let [workspace    (workspace-for-test "ws-no-alter")
             user         (-> workspace :database_details :user)
             ws-db        (:schema workspace)
             canonical-db (:db (:details (mt/db)))
             ;; an admin login with what init and teardown use, but no ALTER USER
             no-alter     {:user (str "mb_test_no_alter_" (rand-int 100000000)) :password "no-alter-pw"}
             admin        (sql-jdbc.conn/connection-details->spec :clickhouse (:details (mt/db)))
             user-exists? #(seq (jdbc/query admin ["SELECT 1 FROM system.users WHERE name = ?" user]))
             db-exists?   #(seq (jdbc/query admin ["SELECT 1 FROM system.databases WHERE name = ?" ws-db]))]
         (try
           (jdbc/execute! admin [(format "CREATE USER `%s` IDENTIFIED BY '%s'" (:user no-alter) (:password no-alter))])
           (doseq [sql [(format "GRANT SHOW, SHOW USERS, CREATE DATABASE, DROP DATABASE, CREATE USER, DROP USER, KILL QUERY ON *.* TO `%s`"
                                (:user no-alter))
                        (format "GRANT SELECT, INSERT, CREATE TABLE, DROP TABLE ON `%s`.* TO `%s` WITH GRANT OPTION"
                                ws-db (:user no-alter))
                        (format "GRANT SHOW DATABASES ON `%s`.* TO `%s` WITH GRANT OPTION" canonical-db (:user no-alter))
                        ;; KILL QUERY reads system.processes, which needs a grant when the system database requires one
                        (format "GRANT SELECT ON system.processes TO `%s`" (:user no-alter))]]
             (jdbc/execute! admin [sql]))
           (driver.conn/with-swapped-connection-details (mt/id) no-alter
             (testing "init succeeds without ALTER USER"
               (is (nil? (driver/init-workspace-isolation! :clickhouse (mt/db) workspace)))
               (is (user-exists?))
               (is (db-exists?)))
             (testing "teardown drops the database and the user without ALTER USER"
               (is (nil? (driver/destroy-workspace-isolation! :clickhouse (mt/db) workspace)))
               (is (not (db-exists?)))
               (is (not (user-exists?))))
             (testing "a second teardown also succeeds"
               (is (nil? (driver/destroy-workspace-isolation! :clickhouse (mt/db) workspace)))))
           (finally
             (driver/destroy-workspace-isolation! :clickhouse (mt/db) workspace)
             (jdbc/execute! admin [(format "DROP USER IF EXISTS `%s`" (:user no-alter))]))))))))

(defn- workspace-view-sqls
  "The SQL, run as the workspace user, that creates a materialized view of `kind` in database `ws-db` that reads
  `input`.src. ClickHouse runs a `:definer` or `:throwing` view inside every INSERT into `input`.src. A `:definer` or
  `:refreshable` view has the workspace user as its definer."
  [kind ws-db input]
  (case kind
    :definer     [(format "CREATE TABLE `%s`.copy (v String) ENGINE = MergeTree ORDER BY v" ws-db)
                  (format (str "CREATE MATERIALIZED VIEW `%s`.mv TO `%s`.copy DEFINER = CURRENT_USER SQL SECURITY DEFINER "
                               "AS SELECT v FROM `%s`.src")
                          ws-db ws-db input)]
    :refreshable [(format (str "CREATE MATERIALIZED VIEW `%s`.mv REFRESH EVERY 1 HOUR ENGINE = MergeTree ORDER BY v "
                               "AS SELECT v FROM `%s`.src SETTINGS allow_experimental_refreshable_materialized_view = 1")
                          ws-db input)]
    :throwing    [(format (str "CREATE MATERIALIZED VIEW `%s`.mv ENGINE = MergeTree ORDER BY x "
                               "AS SELECT throwIf(v = 'bad', 'refused by a workspace view') AS x FROM `%s`.src")
                          ws-db input)]))

(defn- create-workspace-view!
  "Creates the view of `kind` as the workspace user. Returns false when the server has no syntax for it (23.3 has
  neither DEFINER nor REFRESH)."
  [kind workspace input]
  (try
    (doseq [sql (workspace-view-sqls kind (:schema workspace) input)]
      (jdbc/execute! (workspace-user-spec workspace) [sql]))
    true
    (catch SQLException e
      ;; 62 is SYNTAX_ERROR
      (if (= 62 (.getErrorCode e)) false (throw e)))))

(defn- sql-error-code
  "Runs `thunk`; returns the error code of the SQLException it throws, or nil."
  [thunk]
  (try
    (thunk)
    nil
    (catch SQLException e
      (.getErrorCode e))))

(defn- drop-workspace-objects!
  "Drops the workspace database, then its user, as the test admin. Cleanup that does not depend on the code under test."
  [admin workspace]
  (jdbc/execute! admin [(format "DROP DATABASE IF EXISTS `%s` SYNC" (:schema workspace))])
  (jdbc/execute! admin [(format "DROP USER IF EXISTS `%s`" (-> workspace :database_details :user))]))

(deftest ^:synchronized destroy-workspace-isolation-with-a-view-on-an-input-table-test
  (mt/test-driver :clickhouse
    (mt/when-ee-evailable
     (mt/with-premium-features #{:workspaces}
       (let [admin (sql-jdbc.conn/connection-details->spec :clickhouse (:details (mt/db)))
             input (str "mb_test_ws_input_" (rand-int 100000000))]
         (try
           (jdbc/execute! admin [(format "CREATE DATABASE `%s`" input)])
           (jdbc/execute! admin [(format "CREATE TABLE `%s`.src (v String) ENGINE = MergeTree ORDER BY v" input)])
           (doseq [kind [:definer :refreshable :throwing]]
             (testing (str "with a " (name kind) " materialized view that the workspace user created on an input table")
               (let [workspace (workspace-for-test (str "ws-view-" (name kind)))
                     user      (-> workspace :database_details :user)]
                 (try
                   (driver/init-workspace-isolation! :clickhouse (mt/db) workspace)
                   (driver/grant-workspace-read-access! :clickhouse (mt/db) workspace [input])
                   (when (create-workspace-view! kind workspace input)
                     (testing "teardown completes"
                       (is (nil? (driver/destroy-workspace-isolation! :clickhouse (mt/db) workspace))))
                     (testing "the view, the workspace database and the user are gone"
                       (is (empty? (jdbc/query admin ["SELECT 1 FROM system.tables WHERE database = ?" (:schema workspace)])))
                       (is (empty? (jdbc/query admin ["SELECT 1 FROM system.databases WHERE name = ?" (:schema workspace)])))
                       (is (empty? (jdbc/query admin ["SELECT 1 FROM system.users WHERE name = ?" user]))))
                     (testing "the workspace user cannot open a new connection"
                       (is (= 516 ; AUTHENTICATION_FAILED
                              (sql-error-code #(jdbc/query (workspace-user-spec workspace) ["SELECT 1"])))))
                     (testing "an INSERT into the input table succeeds"
                       (is (nil? (sql-error-code
                                  #(jdbc/execute! admin [(format "INSERT INTO `%s`.src VALUES ('bad')" input)]))))))
                   (finally
                     (drop-workspace-objects! admin workspace))))))
           (finally
             (jdbc/execute! admin [(format "DROP DATABASE IF EXISTS `%s` SYNC" input)]))))))))

(deftest ^:synchronized revoke-workspace-read-access-with-a-view-on-an-input-table-test
  (mt/test-driver :clickhouse
    (mt/when-ee-evailable
     (mt/with-premium-features #{:workspaces}
       (let [admin     (sql-jdbc.conn/connection-details->spec :clickhouse (:details (mt/db)))
             input     (str "mb_test_ws_input_" (rand-int 100000000))
             workspace (workspace-for-test "ws-revoke-view")
             insert!   #(sql-error-code (fn [] (jdbc/execute! admin [(format "INSERT INTO `%s`.src VALUES ('%s')" input %)])))
             read-src  #(sql-error-code (fn [] (jdbc/query (workspace-user-spec workspace)
                                                           [(format "SELECT v FROM `%s`.src" input)])))]
         (try
           (jdbc/execute! admin [(format "CREATE DATABASE `%s`" input)])
           (jdbc/execute! admin [(format "CREATE TABLE `%s`.src (v String) ENGINE = MergeTree ORDER BY v" input)])
           (driver/init-workspace-isolation! :clickhouse (mt/db) workspace)
           (driver/grant-workspace-read-access! :clickhouse (mt/db) workspace [input])
           ;; 23.3 has no DEFINER syntax, so the view part runs on newer servers only
           (when (create-workspace-view! :definer workspace input)
             (testing "with a materialized view in the output database, the revoke refuses (409) and names it"
               (let [e (is (thrown? clojure.lang.ExceptionInfo
                                    (driver/revoke-workspace-read-access! :clickhouse (mt/db) workspace [input])))]
                 (is (=? {:status-code 409
                          :error-code  "workspace_schema_in_use"
                          :views       [(format "`%s`.`mv`" (:schema workspace))]}
                         (ex-data e)))))
             (testing "and revokes nothing: the user still reads the table, and an INSERT into it succeeds"
               (is (nil? (read-src)))
               (is (nil? (insert! "a"))))
             ;; a view made between the check and the REVOKE: see metabase.driver.clickhouse-workspace-revoke-test
             (jdbc/execute! admin [(format "DROP VIEW `%s`.mv SYNC" (:schema workspace))]))
           (testing "without such a view, the revoke succeeds, the user cannot read the table, and INSERTs succeed"
             (driver/revoke-workspace-read-access! :clickhouse (mt/db) workspace [input])
             (is (= 497 (read-src))) ; ACCESS_DENIED
             (is (nil? (insert! "b"))))
           (testing "a second revoke succeeds too"
             (driver/revoke-workspace-read-access! :clickhouse (mt/db) workspace [input])
             (is (= 497 (read-src))))
           (finally
             (drop-workspace-objects! admin workspace)
             (jdbc/execute! admin [(format "DROP DATABASE IF EXISTS `%s` SYNC" input)]))))))))

(defn- statement-failing-on
  "Wraps `stmt`: `execute` throws `error` for SQL that starts with `prefix`, and runs any other SQL on `stmt`."
  ^Statement [^Statement stmt ^String prefix ^SQLException error]
  (reify Statement
    (^boolean execute [_ ^String sql]
      (if (str/starts-with? sql prefix)
        (throw error)
        (.execute stmt sql)))))

(deftest ^:synchronized destroy-workspace-keeps-a-locked-user-when-drop-database-fails-test
  (mt/test-driver :clickhouse
    (mt/when-ee-evailable
     (mt/with-premium-features #{:workspaces}
       (let [admin     (sql-jdbc.conn/connection-details->spec :clickhouse (:details (mt/db)))
             input     (str "mb_test_ws_input_" (rand-int 100000000))
             workspace (workspace-for-test "ws-drop-db-fails")
             user      (-> workspace :database_details :user)]
         (try
           (jdbc/execute! admin [(format "CREATE DATABASE `%s`" input)])
           (jdbc/execute! admin [(format "CREATE TABLE `%s`.src (v String) ENGINE = MergeTree ORDER BY v" input)])
           (driver/init-workspace-isolation! :clickhouse (mt/db) workspace)
           (driver/grant-workspace-read-access! :clickhouse (mt/db) workspace [input])
           (when (create-workspace-view! :definer workspace input)
             (let [drop-db-error (SQLException. "drop database failed")]
               (testing "teardown throws the DROP DATABASE error"
                 (is (identical? drop-db-error
                                 (sql-jdbc.execute/do-with-connection-with-options
                                  :clickhouse (mt/id) {:write? true}
                                  (fn [^Connection conn]
                                    (with-open [stmt (.createStatement conn)]
                                      (try
                                        (#'clickhouse/destroy-workspace! (statement-failing-on stmt "DROP DATABASE" drop-db-error)
                                                                         (:schema workspace) user)
                                        nil
                                        (catch Throwable t t)))))))))
             (testing "the user that defines the view still exists, so INSERTs into the input table still succeed"
               (is (seq (jdbc/query admin ["SELECT 1 FROM system.users WHERE name = ?" user])))
               (is (nil? (sql-error-code
                          #(jdbc/execute! admin [(format "INSERT INTO `%s`.src VALUES ('a')" input)])))))
             (testing "the workspace user cannot open a new connection"
               (is (= 516 ; AUTHENTICATION_FAILED
                      (sql-error-code #(jdbc/query (workspace-user-spec workspace) ["SELECT 1"]))))))
           (finally
             (drop-workspace-objects! admin workspace)
             (jdbc/execute! admin [(format "DROP DATABASE IF EXISTS `%s` SYNC" input)]))))))))

(defn- workspace-init-error
  "Runs `init`; returns the exception it throws, or nil."
  [init]
  (try
    (init)
    nil
    (catch Exception e
      e)))

(defn- cleanup-unless-refused!
  "What provisioning does after a failed init: a teardown, unless the error says `:workspace/cleanup? false`."
  [workspace e]
  (when (and e (not (false? (:workspace/cleanup? (ex-data e)))))
    (try
      (driver/destroy-workspace-isolation! :clickhouse (mt/db) workspace)
      (catch Exception _))))

(defn- authenticates? [details]
  (try
    (= [{:one 1}] (jdbc/query (workspace-user-spec {:database_details details}) ["SELECT 1 AS one"]))
    (catch SQLException _
      false)))

(deftest ^:synchronized init-without-read-access-to-system-users-keeps-an-existing-user-test
  (mt/test-driver :clickhouse
    (mt/when-ee-evailable
     (mt/with-premium-features #{:workspaces}
       (let [workspace (workspace-for-test "ws-hidden-users")
             user      (-> workspace :database_details :user)
             other     {:user user :password "other-owner-pw"}
             ;; can create and drop users and databases, but cannot read system.users
             admin2    {:user (str "mb_test_no_users_" (rand-int 100000000)) :password "no-users-pw"}
             admin     (sql-jdbc.conn/connection-details->spec :clickhouse (:details (mt/db)))
             exists?   #(boolean (seq (jdbc/query admin ["SELECT 1 FROM system.users WHERE name = ?" user])))]
         (try
           (jdbc/execute! admin [(format "CREATE USER `%s` IDENTIFIED BY '%s'" (:user admin2) (:password admin2))])
           (jdbc/execute! admin [(format "GRANT CURRENT GRANTS ON *.* TO `%s` WITH GRANT OPTION" (:user admin2))])
           (jdbc/execute! admin [(format "REVOKE SELECT ON system.users FROM `%s`" (:user admin2))])
           (jdbc/execute! admin [(format "REVOKE SHOW USERS ON *.* FROM `%s`" (:user admin2))])
           (testing "precondition: the second admin cannot read system.users"
             (is (thrown? SQLException
                          (jdbc/query (workspace-user-spec {:database_details admin2}) ["SELECT 1 FROM system.users"]))))
           (jdbc/execute! admin [(format "CREATE USER `%s` IDENTIFIED BY '%s'" user (:password other))])
           (testing "control: with the full admin, init refuses the existing user with the 409 that forbids teardown"
             (is (=? {:status-code 409, :workspace/cleanup? false}
                     (ex-data (workspace-init-error #(driver/init-workspace-isolation! :clickhouse (mt/db) workspace))))))
           (let [e (driver.conn/with-swapped-connection-details (mt/id) admin2
                     (workspace-init-error #(driver/init-workspace-isolation! :clickhouse (mt/db) workspace)))]
             (testing "an admin that cannot read system.users gets an init error that forbids teardown"
               (is (some? e))
               (is (false? (:workspace/cleanup? (ex-data e)))
                   (ex-message e)))
             (driver.conn/with-swapped-connection-details (mt/id) admin2
               (cleanup-unless-refused! workspace e)))
           (testing "the other owner's user survives provisioning, with its password"
             (is (true? (exists?)))
             (is (true? (authenticates? other))))
           (finally
             (jdbc/execute! admin [(format "DROP USER IF EXISTS `%s`" user)])
             (jdbc/execute! admin [(format "DROP USER IF EXISTS `%s`" (:user admin2))])
             (jdbc/execute! admin [(format "DROP DATABASE IF EXISTS `%s`" (:schema workspace))]))))))))

(deftest ^:synchronized init-workspace-isolation-requires-the-admin-to-read-system-processes-test
  (mt/test-driver :clickhouse
    (mt/when-ee-evailable
     (mt/with-premium-features #{:workspaces}
       (let [workspace    (workspace-for-test "ws-no-processes")
             user         (-> workspace :database_details :user)
             ;; an admin login with every grant init and teardown use, KILL QUERY included, but no SELECT on the
             ;; system database: teardown's KILL QUERY reads system.processes
             no-processes {:user (str "mb_test_no_processes_" (rand-int 100000000)) :password "no-processes-pw"}
             admin        (sql-jdbc.conn/connection-details->spec :clickhouse (:details (mt/db)))
             user-exists? #(seq (jdbc/query admin ["SELECT 1 FROM system.users WHERE name = ?" user]))
             db-exists?   #(seq (jdbc/query admin ["SELECT 1 FROM system.databases WHERE name = ?" (:schema workspace)]))]
         (try
           (jdbc/execute! admin [(format "CREATE USER `%s` IDENTIFIED BY '%s'" (:user no-processes) (:password no-processes))])
           (jdbc/execute! admin [(format "GRANT CURRENT GRANTS ON *.* TO `%s` WITH GRANT OPTION" (:user no-processes))])
           (jdbc/execute! admin [(format "REVOKE SELECT ON system.* FROM `%s`" (:user no-processes))])
           (testing "precondition: the login cannot read system.processes"
             (is (= 497 ; ACCESS_DENIED
                    (sql-error-code #(jdbc/query (workspace-user-spec {:database_details no-processes})
                                                 ["SELECT query_id, user, query FROM system.processes LIMIT 0"])))))
           (driver.conn/with-swapped-connection-details (mt/id) no-processes
             (testing "init answers 412, names the grant, creates nothing, and forbids teardown"
               (let [e (is (thrown? clojure.lang.ExceptionInfo
                                    (driver/init-workspace-isolation! :clickhouse (mt/db) workspace)))]
                 (is (= {:status-code 412, :workspace/cleanup? false} (ex-data e)))
                 (is (str/includes? (str (ex-message e))
                                    (format "GRANT SELECT ON system.processes TO `%s`" (:user no-processes)))))
               (is (not (user-exists?)))
               (is (not (db-exists?)))))
           (finally
             (driver/destroy-workspace-isolation! :clickhouse (mt/db) workspace)
             (jdbc/execute! admin [(format "DROP USER IF EXISTS `%s`" (:user no-processes))]))))))))

(deftest check-admin-reads-system-processes-errors-forbid-teardown-test
  (testing "every error of the check says :workspace/cleanup? false: init runs it before any DDL"
    (let [denied (SQLException. "Code: 497. DB::Exception: access denied" "" 497)
          check  (fn [errors]
                   ;; `errors` maps a regex of the SQL to the exception that SQL throws
                   (mt/with-dynamic-fn-redefs [jdbc/query (fn [_ [sql]]
                                                            (if-let [e (some (fn [[re e]] (when (re-find re sql) e)) errors)]
                                                              (throw e)
                                                              [{:login "admin"}]))]
                     (try
                       (#'clickhouse/check-admin-reads-system-processes! nil)
                       nil
                       (catch Exception e
                         e))))]
      (testing "the 412 when the login cannot read system.processes"
        (is (= {:status-code 412, :workspace/cleanup? false}
               (ex-data (check {#"system\.processes" denied})))))
      (testing "another error reading system.processes"
        (let [e (check {#"system\.processes" (SQLException. "connection reset" "" 0)})]
          (is (false? (:workspace/cleanup? (ex-data e))))
          (is (str/includes? (str (ex-message e)) "connection reset"))))
      (testing "an error reading the login's name"
        (let [e (check {#"system\.processes" denied
                        #"currentUser"       (SQLException. "currentUser failed" "" 0)})]
          (is (false? (:workspace/cleanup? (ex-data e))))
          (is (str/includes? (str (ex-message e)) "currentUser failed")))))))

(deftest ^:synchronized provisioning-keeps-same-named-objects-when-the-admin-cannot-read-system-processes-test
  (mt/test-driver :clickhouse
    (mt/when-ee-evailable
     (mt/with-premium-features #{:workspaces}
       (let [provision!   (requiring-resolve 'metabase-enterprise.workspaces.provisioning/provision-workspace-database!)
             provisioner  @(requiring-resolve 'metabase-enterprise.workspaces.provisioning/dispatching-provisioner)
             details      (requiring-resolve 'metabase-enterprise.workspaces.provisioning/details)
             admin        (sql-jdbc.conn/connection-details->spec :clickhouse (:details (mt/db)))
             ;; an admin login with every grant init and teardown use, but no SELECT on the system database
             no-processes {:user (str "mb_test_no_processes_" (rand-int 100000000)) :password "no-processes-pw"}
             destroyed    (atom 0)
             destroy      driver/destroy-workspace-isolation!]
         (mt/with-temp [:model/Workspace {ws-id :id} {:name "ws-no-processes-provision" :creator_id (mt/user->id :crowberto)}
                        :model/WorkspaceDatabase {wsd-id :id} {:workspace_id     ws-id
                                                               :database_id      (mt/id)
                                                               :input_schemas    []
                                                               :database_details {}
                                                               :output_namespace ""
                                                               :status           :provisioning}]
           ;; the names provisioning derives for this row; another parent owns a database and a user with them
           (let [{db-name :schema {user :user} :database_details} (details provisioner :clickhouse (mt/db)
                                                                           {:id wsd-id :name (str "wsd-" wsd-id)})
                 other-db-rows #(try (jdbc/query admin [(format "SELECT x FROM `%s`.t" db-name)])
                                     (catch SQLException e (ex-message e)))
                 user-exists?  #(boolean (seq (jdbc/query admin ["SELECT 1 FROM system.users WHERE name = ?" user])))]
             (try
               (jdbc/execute! admin [(format "CREATE USER `%s` IDENTIFIED BY '%s'" (:user no-processes) (:password no-processes))])
               (jdbc/execute! admin [(format "GRANT CURRENT GRANTS ON *.* TO `%s` WITH GRANT OPTION" (:user no-processes))])
               (jdbc/execute! admin [(format "REVOKE SELECT ON system.* FROM `%s`" (:user no-processes))])
               (jdbc/execute! admin [(format "CREATE DATABASE `%s`" db-name)])
               (jdbc/execute! admin [(format "CREATE TABLE `%s`.t (x Int32) ENGINE = MergeTree ORDER BY x" db-name)])
               (jdbc/execute! admin [(format "INSERT INTO `%s`.t VALUES (1)" db-name)])
               (jdbc/execute! admin [(format "CREATE USER `%s` IDENTIFIED BY 'other-owner-pw'" user)])
               (testing "precondition: the other parent's database, its row, and its user exist"
                 (is (= [{:x 1}] (other-db-rows)))
                 (is (true? (user-exists?))))
               (let [e (with-redefs [driver/destroy-workspace-isolation! (fn [& args]
                                                                           (swap! destroyed inc)
                                                                           (apply destroy args))]
                         (driver.conn/with-swapped-connection-details (mt/id) no-processes
                           (try
                             (provision! wsd-id provisioner)
                             nil
                             (catch Exception e
                               e))))]
                 (testing "provisioning throws init's 412"
                   (is (=? {:status-code 412} (ex-data e)))
                   (is (str/includes? (str (ex-message e)) "cannot read system.processes")))
                 (testing "provisioning runs no teardown"
                   (is (zero? @destroyed)))
                 (testing "the other parent's database, its table and row, and its user survive"
                   (is (= [{:x 1}] (other-db-rows)))
                   (is (true? (user-exists?))))
                 (testing "the row is deleted: nothing in the warehouse is this workspace's"
                   (is (not (t2/exists? :model/WorkspaceDatabase :id wsd-id)))))
               (finally
                 (jdbc/execute! admin [(format "DROP DATABASE IF EXISTS `%s`" db-name)])
                 (jdbc/execute! admin [(format "DROP USER IF EXISTS `%s`" user)])
                 (jdbc/execute! admin [(format "DROP USER IF EXISTS `%s`" (:user no-processes))]))))))))))

(deftest ^:synchronized init-workspace-isolation-connection-error-forbids-teardown-test
  (mt/test-driver :clickhouse
    (mt/when-ee-evailable
     (mt/with-premium-features #{:workspaces}
       (let [workspace (workspace-for-test "ws-no-connection")]
         (testing "init that cannot connect created nothing, so its error says :workspace/cleanup? false"
           (driver.conn/with-swapped-connection-details (mt/id) {:password "not-the-password"}
             (let [e (workspace-init-error #(driver/init-workspace-isolation! :clickhouse (mt/db) workspace))]
               (is (some? e))
               (is (false? (:workspace/cleanup? (ex-data e)))
                   (ex-message e))))))))))

(deftest previous-month-filter-uses-report-timezone-boundaries-test
  (mt/test-driver :clickhouse
    (let [pacific        (java.time.ZoneId/of "US/Pacific")
          this-month     (-> (java.time.ZonedDateTime/now pacific)
                             (.withDayOfMonth 1)
                             .toLocalDate
                             (.atStartOfDay pacific))
          previous-month (.minusMonths this-month 1)
          utc-of         (fn [^java.time.ZonedDateTime zdt]
                           (.toLocalDateTime (.withZoneSameInstant zdt java.time.ZoneOffset/UTC)))
          hour-before    (fn [^java.time.ZonedDateTime zdt] (.minusHours zdt 1))
          hour-after     (fn [^java.time.ZonedDateTime zdt] (.plusHours zdt 1))]
      (mt/dataset (mt/dataset-definition
                   "previous_month_report_tz"
                   [["events"
                     [{:field-name "label",       :base-type :type/Text}
                      {:field-name "happened_at", :base-type {:native "DateTime('UTC')"}}]
                     [["before-previous-month" (utc-of (hour-before previous-month))]
                      ["start-of-previous-month" (utc-of (hour-after previous-month))]
                      ["end-of-previous-month" (utc-of (hour-before this-month))]
                      ["start-of-this-month" (utc-of (hour-after this-month))]]]])
        (mt/with-report-timezone-id! "US/Pacific"
          (let [mp     (mt/metadata-provider)
                column (lib.metadata/field mp (mt/id :events :happened_at))
                query  (-> (lib/query mp (lib.metadata/table mp (mt/id :events)))
                           (lib/filter (lib/time-interval column -1 :month))
                           (lib/with-fields [(lib.metadata/field mp (mt/id :events :label))]))]
            (is (= #{"start-of-previous-month" "end-of-previous-month"}
                   (into #{} (map first) (mt/rows (qp/process-query query)))))))))))

(deftest next-hundred-years-filter-with-report-timezone-test
  (mt/test-driver :clickhouse
    (let [next-year (-> (java.time.LocalDateTime/now java.time.ZoneOffset/UTC)
                        (.plusYears 1)
                        (.withDayOfYear 100)
                        (.truncatedTo java.time.temporal.ChronoUnit/DAYS))]
      (mt/dataset (mt/dataset-definition
                   "next_hundred_years_report_tz"
                   [["events"
                     [{:field-name "label",       :base-type :type/Text}
                      {:field-name "happened_at", :base-type {:native "DateTime('UTC')"}}]
                     [["next-year" next-year]]]])
        (mt/with-report-timezone-id! "US/Pacific"
          (let [mp     (mt/metadata-provider)
                column (lib.metadata/field mp (mt/id :events :happened_at))
                query  (-> (lib/query mp (lib.metadata/table mp (mt/id :events)))
                           (lib/filter (lib/time-interval column 100 :year))
                           (lib/with-fields [(lib.metadata/field mp (mt/id :events :label))]))]
            (is (= [["next-year"]]
                   (mt/rows (qp/process-query query))))))))))

(deftest ^:parallel features-of-unreachable-database-need-no-connection-test
  (testing "Checking the features of a ClickHouse database that cannot be reached does not wait on connections (#52188)"
    (let [database {:lib/type     :metadata/database
                    :id           1
                    :engine       :clickhouse
                    :details      {:host "192.0.2.1", :port 8123, :user "default", :password "", :dbname "default"}
                    :dbms-version {:cloud false, :single-node true, :semantic-version {:major 24, :minor 8}}}
          timer    (u/start-timer)
          features (driver.u/features :clickhouse database)]
      (is (contains? features :left-join))
      (is (< (u/since-ms timer) 2000)))))

(deftest ^:parallel stage-ctes-only-with-chained-ctes-test
  (testing "Stage CTEs only when sync recorded that a CTE can read an earlier CTE (QUE-1294)"
    (doseq [[chained-ctes expected] [[true  true]
                                     [false false]
                                     [nil   false]]]
      (testing (str ":chained-ctes " (pr-str chained-ctes))
        (is (= expected
               (driver/database-supports? :clickhouse :stage-ctes
                                          {:lib/type     :metadata/database
                                           :id           1
                                           :engine       :clickhouse
                                           :dbms-version (cond-> {:cloud false, :semantic-version {:major 24, :minor 8}}
                                                           (some? chained-ctes) (assoc :chained-ctes chained-ctes))})))))
    (mt/test-driver :clickhouse
      (testing "The test database keeps stage CTEs"
        (is (true? (driver/database-supports? :clickhouse :stage-ctes (lib.metadata/database (mt/metadata-provider))))))
      (testing "The DBMS version records whether chained CTEs work on the connection"
        (doseq [[settings expected] [[nil                              true]
                                     ["enable_global_with_statement=0" false]]]
          (testing (pr-str settings)
            (let [details (cond-> (:details (mt/db))
                            settings (update :clickhouse-settings #(str/join "," (remove str/blank? [% settings]))))]
              (t2.with-temp/with-temp [:model/Database db {:engine :clickhouse, :details details}]
                (let [db      (driver.u/ensure-lib-database db)
                      version (driver/dbms-version :clickhouse db)]
                  (is (= expected (:chained-ctes version)))
                  (is (= expected (driver/database-supports? :clickhouse :stage-ctes
                                                             (assoc db :dbms-version version)))))))))))))

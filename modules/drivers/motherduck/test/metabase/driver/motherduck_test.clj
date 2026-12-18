(ns ^:mb/driver-tests metabase.driver.motherduck-test
  "SQL compilation and connection tests for the MotherDuck driver."
  (:require
   [clojure.java.io :as io]
   [clojure.java.jdbc :as jdbc]
   [clojure.string :as str]
   [clojure.test :refer [are deftest is testing]]
   [honey.sql :as sql]
   [java-time.api :as t]
   [metabase.driver :as driver]
   ;; Register the driver before testing its methods.
   [metabase.driver.motherduck]
   [metabase.driver.sql :as driver.sql]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.driver.sql-jdbc.sync :as sql-jdbc.sync]
   [metabase.driver.sql.query-processor :as sql.qp]
   [metabase.driver.sql.query-processor-test-util :as sql.qp-test-util]
   [metabase.driver.sql.util :as sql.u]
   [metabase.driver.util :as driver.u]
   [metabase.lib.convert :as lib.convert]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.options :as lib.options]
   [metabase.lib.pivot :as lib.pivot]
   [metabase.lib.test-metadata :as meta]
   [metabase.lib.test-util :as lib.tu]
   [metabase.lib.test-util.metadata-providers.mock :as providers.mock]
   [metabase.query-processor :as qp]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.query-processor.middleware.nest-for-pivot :as nest-for-pivot]
   [metabase.query-processor.timezone :as qp.timezone]
   [metabase.sync.core :as sync]
   [metabase.sync.sync-metadata.tables :as sync-tables]
   [metabase.test :as mt]
   [metabase.test.data.interface :as tx]
   [metabase.util :as u]
   [metabase.util.honey-sql-2 :as h2x]
   [toucan2.core :as t2])
  (:import
   (com.mchange.v2.c3p0 ConnectionTester)
   (java.sql Connection PreparedStatement ResultSet ResultSetMetaData SQLException Statement Types)
   (java.time LocalDateTime OffsetDateTime OffsetTime ZoneId ZonedDateTime)
   (metabase.driver.motherduck ResetDatabaseConnectionTester)
   (org.postgresql.core BaseConnection)
   (org.postgresql.util PSQLException PSQLState)))

(set! *warn-on-reflection* true)

(deftest ^:parallel prettify-native-form-test
  (testing "operators and parameters that DuckDB shares with Postgres survive formatting"
    (is (= ["SELECT"
            "  y :: int,"
            "  z ->> 'a',"
            "  $1"
            "FROM"
            "  t"]
           (str/split-lines (driver/prettify-native-form :motherduck "SELECT y::int, z->>'a', $1 FROM t"))))))

(deftest ^:parallel llm-sql-dialect-resource-test
  (testing "Metabot gets DuckDB's dialect instructions rather than the inherited Postgres ones"
    (let [path (driver/llm-sql-dialect-resource :motherduck)]
      (is (= "metabot/prompts/dialects/duckdb.md" path))
      (is (some? (io/resource path))))))

;; Check DuckDB JSON extraction syntax without a database connection.
(deftest ^:parallel json-query-test
  (let [identifier (h2x/identifier :field "boop" "bleh -> meh")]
    (testing "a nested field reference compiles to json_extract_string with an inlined JSON Pointer"
      (are [field expected] (= [expected]
                               (sql.qp/format-honeysql :motherduck (sql.qp/json-query :motherduck identifier field)))
        {:nfc-path      [:bleh :meh]
         :database-type "text"}
        "CAST(JSON_EXTRACT_STRING(\"boop\".\"bleh\", '/meh') AS text)"

        ;; Avoid DuckDB's default DECIMAL(18,3) scale for JSON numbers.
        {:nfc-path      [:bleh :meh]
         :database-type "decimal"}
        "CAST(JSON_EXTRACT_STRING(\"boop\".\"bleh\", '/meh') AS double)"

        ;; JSON integers are synced as database type "decimal" and base type :type/Integer.
        ;; DOUBLE rounds integers above 2^53, so those cast to HUGEINT (#88588).
        {:nfc-path      [:bleh :meh]
         :database-type "decimal"
         :base-type     :type/Integer}
        "CAST(JSON_EXTRACT_STRING(\"boop\".\"bleh\", '/meh') AS hugeint)"

        ;; :type/BigInteger derives from :type/Integer and does not fit in a DOUBLE either.
        {:nfc-path      [:bleh :meh]
         :database-type "decimal"
         :base-type     :type/BigInteger}
        "CAST(JSON_EXTRACT_STRING(\"boop\".\"bleh\", '/meh') AS hugeint)"

        ;; A non-integer decimal, and a decimal with no base type, stay DOUBLE.
        {:nfc-path      [:bleh :meh]
         :database-type "decimal"
         :base-type     :type/Float}
        "CAST(JSON_EXTRACT_STRING(\"boop\".\"bleh\", '/meh') AS double)"

        {:nfc-path      [:bleh "boop" :foobar 1234]
         :database-type "boolean"}
        "CAST(JSON_EXTRACT_STRING(\"boop\".\"bleh\", '/boop/foobar/1234') AS boolean)"

        {:nfc-path      [:bleh "meh"]
         :database-type "timestamp"}
        "CAST(JSON_EXTRACT_STRING(\"boop\".\"bleh\", '/meh') AS timestamp)"))
    (testing "keys from the warehouse's JSON are escaped for JSON Pointer, and quotes are doubled for SQL"
      (are [k pointer] (= [(format "CAST(JSON_EXTRACT_STRING(\"boop\".\"bleh\", '%s') AS text)" pointer)]
                          (sql.qp/format-honeysql :motherduck
                                                  (sql.qp/json-query :motherduck identifier
                                                                     {:nfc-path ["bleh" k] :database-type "text"})))
        "a/b"      "/a~1b"
        "a~b"      "/a~0b"
        "~1"       "/~01"      ; escape ~ first, so a literal "~1" doesn't become "/"
        "a\"b"     "/a\"b"
        "a\\"      "/a\\"
        "it's"     "/it''s"
        "*"        "/*"))))

;; DuckDB's regexp_extract returns the whole match and '' on no match. regexExtract must return the first
;; capturing group, like Postgres substring(x FROM pattern), and NULL on no match.
(deftest ^:parallel regex-match-first-semantics-test
  (mt/test-driver :motherduck
    (let [mp         (mt/metadata-provider)
          venue-name (lib.metadata/field mp (mt/id :venues :name))
          cases      [["capture"       "^Red (\\w+)$"                    "Medicine"]
                      ["whole_match"   "^Red \\w+$"                      "Red Medicine"]
                      ["non_capturing" "^(?:Red) (\\w+)$"                "Medicine"]
                      ["named"         "(?P<w>Med\\w+)"                  "Medicine"]
                      ["re2_name"      "^(?P<first_word>\\w+) Medicine$" "Red"]
                      ["no_match"      "^Blue"                           nil]]
          query      (reduce (fn [q [alias pattern]]
                               (lib/expression q alias (lib/regex-match-first venue-name pattern)))
                             (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                             cases)
          result     (-> query
                         (lib/filter (lib/= venue-name "Red Medicine"))
                         (lib/with-fields (mapv #(lib/expression-ref query (first %)) cases))
                         qp/process-query)]
      (is (= [(mapv last cases)] (mt/rows result))))))

;; The inherited Postgres methods derive these units by dividing, and DuckDB's `/` returns a DOUBLE. The shared
;; datetime-diff tests read results through `int`, which hides fractions, so check for whole numbers here. Each
;; expected value would round the other way, so a cast that rounds instead of truncating fails too. QUE-1072 tracks
;; tightening the shared tests, which would make this one redundant.
(deftest ^:parallel datetime-diff-whole-units-test
  (mt/test-driver :motherduck
    (let [mp    (mt/metadata-provider)
          units [:quarter :week :hour :minute]
          diffs (fn [x y]
                  (let [query (reduce (fn [query unit]
                                        (lib/expression query (name unit)
                                                        (lib/expression-clause :datetime-diff [x y unit] nil)))
                                      (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                                          (lib/limit 1))
                                      units)]
                    (->> (lib/with-fields query (mapv #(lib/expression-ref query (name %)) units))
                         qp/process-query
                         mt/rows
                         first
                         (zipmap units))))]
      ;; 349 days, 10:31:45 apart: 3.67 quarters, 49.86 weeks, 8386.53 hours, 503191.75 minutes.
      (is (= {:quarter 3
              :week    49
              :hour    8386
              :minute  503191}
             (diffs "2020-01-01T00:00:00" "2020-12-15T10:31:45")))
      (testing "negative differences truncate toward zero"
        (is (= {:quarter -3
                :week    -49
                :hour    -8386
                :minute  -503191}
               (diffs "2020-12-15T10:31:45" "2020-01-01T00:00:00")))))))

(defn- stale-catalog-exception
  "The error the endpoint raises when the catalog changed under a statement. Like every error it raises, it carries no
  error code and the SQLState `XXUUU`."
  []
  (PSQLException. "ERROR: Catalog Error: Remote catalog has changed. Please rerun query." PSQLState/UNKNOWN_STATE))

(defn- stand-in-connection
  "A stand-in `Connection` with autoCommit set to `auto-commit?`. Counts every rollback in the `rollbacks` atom."
  [auto-commit? rollbacks]
  (reify Connection
    (getAutoCommit [_] auto-commit?)
    (rollback [_] (swap! rollbacks inc))))

(defn- internal-error-exception
  "The vaguer error the endpoint raises, among other times, when a function reads a database another session is
  creating."
  []
  (PSQLException. (str "ERROR: IO Error: You've encountered an internal MotherDuck error. You can help us diagnose and"
                       " fix the issue by contacting support via slack, in-app chat, or support@motherduck.com and"
                       " referencing error ID: 5da7b031.")
                  PSQLState/UNKNOWN_STATE))

(defn- failing-statement
  "A stand-in `PreparedStatement` on `conn` whose `executeQuery` throws each of `exceptions` in turn, then returns `rs`.
  Counts every call in the `attempts` atom."
  ([exceptions rs attempts]
   (failing-statement exceptions rs attempts (stand-in-connection true (atom 0))))
  ([exceptions rs attempts conn]
   (let [remaining (atom exceptions)]
     (reify PreparedStatement
       (getConnection [_] conn)
       (^ResultSet executeQuery [_]
         (swap! attempts inc)
         (let [[e & more] @remaining]
           (reset! remaining more)
           (if e
             (throw e)
             rs)))))))

;; Not ^:parallel: kondo counts `execute-statement!` as destructive, though these statements are stand-ins.
(deftest execute-reruns-on-retryable-error-test
  (let [rs (reify ResultSet)]
    (testing "a statement rejected because the catalog changed runs again, and the rerun's result is returned"
      (let [attempts (atom 0)]
        (is (identical? rs (sql-jdbc.execute/execute-prepared-statement!
                            :motherduck (failing-statement [(stale-catalog-exception)] rs attempts))))
        (is (= 2 @attempts))))
    (testing "an internal MotherDuck error runs again too"
      (let [attempts (atom 0)]
        (is (identical? rs (sql-jdbc.execute/execute-prepared-statement!
                            :motherduck (failing-statement [(internal-error-exception)] rs attempts))))
        (is (= 2 @attempts))))
    (testing "it keeps retrying while the catalog keeps changing, up to the limit"
      (let [attempts (atom 0)]
        (is (identical? rs (sql-jdbc.execute/execute-prepared-statement!
                            :motherduck (failing-statement (repeatedly 2 stale-catalog-exception) rs attempts))))
        (is (= 3 @attempts))))
    (testing "past the limit, the last error is thrown"
      (let [attempts (atom 0)]
        (is (thrown-with-msg? PSQLException #"Remote catalog has changed"
                              (sql-jdbc.execute/execute-prepared-statement!
                               :motherduck (failing-statement (repeatedly 3 stale-catalog-exception) rs attempts))))
        (is (= 3 @attempts))))
    (testing "with autoCommit off, the transaction the error aborted is rolled back before each rerun"
      (let [attempts  (atom 0)
            rollbacks (atom 0)
            conn      (stand-in-connection false rollbacks)]
        (is (identical? rs (sql-jdbc.execute/execute-prepared-statement!
                            :motherduck (failing-statement (repeatedly 2 stale-catalog-exception) rs attempts conn))))
        (is (= 3 @attempts))
        (is (= 2 @rollbacks))))
    (testing "with autoCommit on, there is no transaction to roll back"
      (let [attempts  (atom 0)
            rollbacks (atom 0)
            conn      (stand-in-connection true rollbacks)]
        (is (identical? rs (sql-jdbc.execute/execute-prepared-statement!
                            :motherduck (failing-statement [(stale-catalog-exception)] rs attempts conn))))
        (is (= 2 @attempts))
        (is (zero? @rollbacks))))
    (testing "any other error is thrown at once, without a rerun"
      (let [attempts (atom 0)
            e        (PSQLException. "ERROR: Parser Error: syntax error at or near \"DISABLE\"" PSQLState/UNKNOWN_STATE)]
        (is (thrown-with-msg? PSQLException #"Parser Error"
                              (sql-jdbc.execute/execute-prepared-statement!
                               :motherduck (failing-statement [e] rs attempts))))
        (is (= 1 @attempts))))
    (testing "a plain Statement, used for queries without parameters, reruns the same way"
      (let [attempts  (atom 0)
            remaining (atom [(stale-catalog-exception)])
            conn      (stand-in-connection true (atom 0))
            stmt      (reify Statement
                        (getConnection [_] conn)
                        (^boolean execute [_ ^String _sql]
                          (swap! attempts inc)
                          (let [[e & more] @remaining]
                            (reset! remaining more)
                            (if e (throw e) true)))
                        (^ResultSet getResultSet [_] rs))]
        (is (identical? rs (sql-jdbc.execute/execute-statement! :motherduck stmt "SELECT 1")))
        (is (= 2 @attempts))))))

(deftest ^:parallel compile-transform-test
  (is (= ["CREATE OR REPLACE TABLE \"main\".\"out\" AS SELECT x FROM src WHERE y = ?" [5]]
         (driver/compile-transform :motherduck {:query        {:query "SELECT x FROM src WHERE y = ?", :params [5]}
                                                :output-table :main/out}))))

(deftest ^:parallel supported-index-methods-test
  (testing "transforms offer no index methods, since the endpoint cannot create or read back the inherited Postgres ones"
    (is (= {} (driver/supported-index-methods :motherduck {:engine :motherduck})))))

(deftest ^:parallel type->database-type-test
  (testing "the Postgres names that mean something else on the endpoint, or don't exist there"
    (are [base-type database-type] (= database-type (driver/type->database-type :motherduck base-type))
      :type/Float          [:double-precision]
      :type/JSON           [:json]
      :type/SerializedJSON [:json]
      :type/IPAddress      [:text]))
  (testing "the rest is inherited from Postgres"
    (are [base-type database-type] (= database-type (driver/type->database-type :motherduck base-type))
      :type/Decimal        [:decimal]
      :type/Integer        [:int]
      :type/BigInteger     [:bigint]
      :type/Number         [:bigint]
      :type/Text           [:text]
      :type/Boolean        [:boolean]
      :type/Date           [:date]
      :type/DateTime       [:timestamp]
      :type/DateTimeWithTZ [:timestamp-with-time-zone]
      :type/Instant        [:timestamp-with-time-zone]
      :type/UUID           [:uuid])))

(deftest ^:parallel compile-create-temp-table-test
  (testing "transform tests use an ordinary table, since the endpoint refuses temp tables"
    (is (= ["CREATE TABLE \"mb_test_abc\" AS SELECT 1 AS x" []]
           (driver/compile-create-temp-table :motherduck {:table "mb_test_abc", :query {:query "SELECT 1 AS x", :params []}})))
    (is (= ["DROP TABLE IF EXISTS \"mb_test_abc\"" []]
           (driver/compile-drop-temp-table :motherduck "mb_test_abc")))))

(deftest ^:parallel upload-type->database-type-test
  (testing "floats are doubles: through the endpoint, Postgres's `float` is DuckDB's 4-byte FLOAT"
    (is (= [:double-precision]
           (driver/upload-type->database-type :motherduck :metabase.upload/float))))
  (testing "varchar-255 is text: DuckDB doesn't enforce a VARCHAR length"
    (is (= [:text]
           (driver/upload-type->database-type :motherduck :metabase.upload/varchar-255))))
  (testing "the rest is inherited from Postgres; `create-table!` handles the auto-incrementing key"
    (are [upload-type database-type] (= database-type (driver/upload-type->database-type :motherduck upload-type))
      :metabase.upload/text            [:text]
      :metabase.upload/int             [:bigint]
      :metabase.upload/boolean         [:boolean]
      :metabase.upload/date            [:date]
      :metabase.upload/datetime        [:timestamp]
      :metabase.upload/offset-datetime [:timestamp-with-time-zone])))

(deftest ^:parallel with-pk-sequences-test
  (let [auto-pk (driver/upload-type->database-type :motherduck :metabase.upload/auto-incrementing-int-pk)]
    (testing "the auto-incrementing key becomes a BIGINT fed by a sequence named for the table and column"
      (is (= [["\"main\".\"t__mb_row_id_seq\""]
              [[:_mb_row_id "BIGINT DEFAULT nextval('\"main\".\"t__mb_row_id_seq\"')"]
               [:n [:bigint]]]]
             (#'metabase.driver.motherduck/with-pk-sequences :motherduck "main.t"
                                                             {:_mb_row_id auto-pk
                                                              :n          [:bigint]}))))
    (testing "an unqualified table gets an unqualified sequence"
      (is (= [["\"t_id_seq\""]
              [[:id "BIGINT DEFAULT nextval('\"t_id_seq\"')"]]]
             (#'metabase.driver.motherduck/with-pk-sequences :motherduck "t" {:id auto-pk}))))
    (testing "other columns, including other primary keys, are left alone"
      (is (= [[]
              [[:id [:bigint]]
               [:n  [:text]]]]
             (#'metabase.driver.motherduck/with-pk-sequences :motherduck "main.t"
                                                             {:id [:bigint]
                                                              :n  [:text]}))))))

(defn- ddl-statements!
  "The SQL statements `f` would run, in order, instead of running them."
  [f]
  (let [statements (atom [])]
    (mt/with-dynamic-fn-redefs [metabase.driver.motherduck/execute-ddl! (fn [_db-id sqls]
                                                                          (swap! statements into sqls))]
      (f))
    @statements))

;; Not ^:parallel: `with-redefs`.
(deftest add-columns!-test
  (testing "one ALTER statement per column, since the endpoint takes one ALTER command per statement"
    (is (= ["ALTER TABLE \"main\".\"t\" ADD COLUMN \"a\" BIGINT"
            "ALTER TABLE \"main\".\"t\" ADD COLUMN \"b\" TEXT"]
           (ddl-statements! #(driver/add-columns! :motherduck 1 "main.t" {:a [:bigint]
                                                                          :b "TEXT"}))))))

(deftest alter-table-columns!-test
  (testing "one ALTER statement per column, keeping Postgres's USING expressions"
    (is (= ["ALTER TABLE \"main\".\"t\" ALTER COLUMN \"n\" TYPE DOUBLE PRECISION"
            "ALTER TABLE \"main\".\"t\" ALTER COLUMN \"b\" TYPE BIGINT USING CASE WHEN \"b\" THEN 1 ELSE 0 END"]
           (ddl-statements! #(driver/alter-table-columns! :motherduck 1 "main.t"
                                                          {:n [:double-precision]
                                                           :b [:bigint]}
                                                          :old-types {:n [:bigint]
                                                                      :b [:boolean]}))))))

(defn- read-unparseable
  "Read `s` with the driver's reader for a column of `jdbc-type` and `type-name`, through stand-in JDBC objects.

  Like pgjdbc on the endpoint's text, the stand-in can't read the value as an object, so the reader falls back to the
  string."
  [jdbc-type type-name s]
  (let [rs     (reify ResultSet
                 (^String getString [_ ^int _i] s)
                 (^Object getObject [_ ^int _i]
                   (throw (SQLException. (str "Bad value: " s))))
                 (^Object getObject [_ ^int _i ^Class _class]
                   (throw (SQLException. (str "Bad value: " s)))))
        rsmeta (reify ResultSetMetaData
                 (getColumnType     [_ _i] jdbc-type)
                 (getColumnTypeName [_ _i] type-name)
                 (getColumnLabel    [_ _i] "t"))]
    ((sql-jdbc.execute/read-column-thunk :motherduck rs rsmeta (int 1)))))

(defn- read-timetz [s]
  (read-unparseable Types/TIME "timetz" s))

;; `timetz-values-test` in `postgres-test` reads the endpoint's format live; these are the other branches.
(deftest ^:parallel read-timetz-test
  (testing "NULL"
    (is (nil? (read-timetz nil))))
  (testing "a value in Postgres's format goes to the inherited reader, so a fixed endpoint keeps the offset"
    (is (= (OffsetTime/parse "12:34:56+05:00")
           (read-timetz "12:34:56+05"))))
  (testing "any other format fails, naming the value and the column, rather than guessing"
    (doseq [s ["0001-01-03 07:34:56Z" "0001-12-31 07:34:56Z" "0001-01-01 07:34:56+05" "07:34:56"]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo
                            #"Cannot read the TIMETZ value .* in column t\. Cast the column to VARCHAR to read it\."
                            (read-timetz s))
          s))))

;; `float-special-values-test` in `postgres-test` reads the endpoint's infinities live; these are the other branches.
(deftest ^:parallel read-endpoint-infinities-test
  (testing "REAL infinities read as Floats, like Postgres"
    (is (= [Float "Infinity"]
           ((juxt class str) (read-unparseable Types/REAL "float4" "+Inf"))))
    (is (= [Float "-Infinity"]
           ((juxt class str) (read-unparseable Types/REAL "float4" "-Inf")))))
  (testing "a one-dimensional float array, with NULLs, reads as a vector of the element type"
    (is (= [Double/POSITIVE_INFINITY nil 1.5 Double/NEGATIVE_INFINITY]
           (read-unparseable Types/ARRAY "_float8" "{+Inf,NULL,1.5,-Inf}")))
    (is (= [Float Float]
           (map class (read-unparseable Types/ARRAY "_float4" "{+Inf,2.5}")))))
  (testing "anything else rethrows pgjdbc's error rather than guessing"
    (doseq [[jdbc-type type-name s] [[Types/DOUBLE "float8"  "Inf"]
                                     [Types/REAL   "float4"  "+Infinity"]
                                     [Types/ARRAY  "_float8" "{{+Inf,1},{2,3}}"]
                                     [Types/ARRAY  "_float8" "{+Inf,abc}"]
                                     [Types/ARRAY  "_int4"   "{1,2}"]]]
      (is (thrown-with-msg? SQLException #"Bad value"
                            (read-unparseable jdbc-type type-name s))
          s))))

(deftest ^:parallel inline-timestamptz-test
  (testing "the offset follows the time with no space, because DuckDB reads text after a space as a zone name"
    (are [t] (= "timestamp with time zone '2020-06-07 12:00:00.000+05:30'"
                (sql.qp/inline-value :motherduck t))
      (OffsetDateTime/parse "2020-06-07T12:00:00+05:30")
      (ZonedDateTime/of 2020 6 7 12 0 0 0 (ZoneId/of "Asia/Kolkata"))))
  (testing "a pinned clock writes the pinned moment as such a literal"
    (driver/with-driver :motherduck
      (mt/with-results-timezone-id "Asia/Kolkata"
        (qp.timezone/with-pinned-now (t/instant "2020-06-17T12:00:00Z")
          (is (str/includes? (first (sql.qp/format-honeysql :motherduck
                                                            (sql.qp/current-datetime-honeysql-form :motherduck)))
                             "timestamp with time zone '2020-06-17 17:30:00.000+05:30'")))))))

(deftest ^:parallel duckdb-only-base-types-test
  (are [database-type base-type] (= base-type (sql-jdbc.sync/database-type->base-type :motherduck database-type))
    :duckdb_enum         :type/Text
    :duckdb_timestamp_ns :type/DateTime
    :timestamp           :type/DateTime
    :duckdb_struct       nil))

(deftest ^:parallel read-timestamp-ns-test
  (are [s expected] (= expected (read-unparseable Types/DISTINCT "duckdb_timestamp_ns" s))
    nil                             nil
    "2024-03-05 12:34:56.123456789" (LocalDateTime/of 2024 3 5 12 34 56 123456789)
    "1999-12-31 23:59:59"           (LocalDateTime/of 1999 12 31 23 59 59)
    "1700-01-01 00:00:00.5"         (LocalDateTime/of 1700 1 1 0 0 0 500000000)
    "infinity"                      LocalDateTime/MAX
    "-infinity"                     LocalDateTime/MIN))

(deftest ^:parallel connection-spec-verifies-the-server-test
  (let [details {:host     "pg.us-east-1-aws.motherduck.com"
                 :port     5432
                 :dbname   "my_db"
                 :user     "metabase"
                 :password "placeholder"
                 :ssl      true}]
    (testing "the connection verifies the server's certificate and hostname against the JVM trust store"
      (is (=? {:user        "postgres" ; the endpoint ignores the user name, so a saved one is replaced
               :sslmode     "verify-full"
               :sslfactory  "org.postgresql.ssl.DefaultJavaSSLFactory"
               :classname   "org.postgresql.Driver"
               :subprotocol "postgresql"}
              (sql-jdbc.conn/connection-details->spec :motherduck details))))
    (testing "through an SSH tunnel, where the host is localhost, it verifies only the certificate"
      (is (=? {:sslmode    "verify-ca"
               :sslfactory "org.postgresql.ssl.DefaultJavaSSLFactory"}
              (sql-jdbc.conn/connection-details->spec :motherduck (assoc details :tunnel-enabled true)))))))

(deftest command-tags-test
  (mt/test-driver :motherduck
    (testing "every write statement returns a Postgres command tag, which `executeUpdate` needs, not a result set"
      (let [table (str "command_tags_" (mt/random-name))
            sql   (fn [fmt] (format fmt (str \" table \")))]
        (sql-jdbc.execute/do-with-connection-with-options
         :motherduck (mt/id) {:write? true}
         (fn [^Connection conn]
           (with-open [stmt (.createStatement conn)]
             (try
               (is (= [0 3 2 1 0 0]
                      (mapv #(.executeUpdate stmt ^String (sql %))
                            ["CREATE TABLE %s (id INTEGER, x INTEGER)"
                             "INSERT INTO %s VALUES (1, 1), (2, 2), (3, 3)"
                             "UPDATE %s SET x = 0 WHERE id < 3"
                             "DELETE FROM %s WHERE id = 3"
                             "ALTER TABLE %s ADD COLUMN y INTEGER"
                             "COMMENT ON TABLE %s IS 'command tags'"])))
               (finally
                 (is (= 0 (.executeUpdate stmt ^String (sql "DROP TABLE IF EXISTS %s")))))))))))))

(deftest ^:parallel connection-form-test
  (let [field-names (into #{}
                          (comp (mapcat #(:fields % [%])) ; host and port are in a group
                                (map :name))
                          (driver/connection-properties :motherduck))]
    (testing "the token field and its guidance are on the form"
      (is (every? field-names ["host" "port" "dbname" "token-info" "password"])))
    (testing "the ignored user name and the always-on SSL toggle aren't"
      (is (not-any? field-names ["user" "ssl"]))))
  (testing "Postgres's hosting providers aren't recognized, but its field groups are kept"
    (is (=? {:providers    []
             :field-groups [{:id "host-and-port"}]}
            (driver/extra-info :motherduck))))
  (testing "it's listed as an official driver, with no third-party contact"
    (is (= "official" (driver.u/driver-source "motherduck")))
    (is (nil? (driver/contact-info :motherduck)))))

;; Messages as the live endpoint sends them; `live-connection-errors-test` checks the endpoint still does.
(deftest ^:parallel humanize-connection-error-message-test
  (are [message expected] (= expected (driver/humanize-connection-error-message :motherduck [message]))
    "FATAL: invalid username/password"
    :password-incorrect

    "FATAL: could not connect to database: Invalid Input Error: Failed to attach 'x': no database/share named \"x\" found"
    :database-name-incorrect

    ;; anything else goes to the Postgres mapping
    "FATAL: something else"
    "Something else."))

(deftest ^:parallel live-connection-errors-test
  (mt/test-driver :motherduck
    (let [details (tx/dbdef->connection-details :motherduck :server nil)
          error   (fn [details]
                    (try (driver/can-connect? :motherduck details)
                         nil
                         (catch Exception e
                           (driver/humanize-connection-error-message :motherduck [(ex-message e)]))))]
      (testing "no user name is needed"
        (is (true? (driver/can-connect? :motherduck (dissoc details :user)))))
      (testing "a bad token"
        (is (= :password-incorrect
               (error (assoc details :password "not-a-token")))))
      (testing "a database that doesn't exist"
        (is (= :database-name-incorrect
               (error (assoc details :dbname "no_such_database_que_1021"))))))))

(deftest ^:parallel live-connection-test
  (mt/test-driver :motherduck
    (testing "can open an SSL connection to the live MotherDuck pg endpoint and query it"
      ;; The same details the test data loader uses; this throws if MB_MOTHERDUCK_TEST_TOKEN is not set.
      (let [details (tx/dbdef->connection-details :motherduck :server nil)
            spec    (sql-jdbc.conn/connection-details->spec :motherduck details)]
        (testing "SELECT 1 succeeds (proves the TLS handshake + auth completed)"
          (is (= [{:one 1}]
                 (jdbc/query spec ["SELECT 1 AS one"]))))
        (testing "the server's certificate also passes the chain-only check used through an SSH tunnel"
          (is (= [{:one 1}]
                 (jdbc/query (sql-jdbc.conn/connection-details->spec :motherduck (assoc details :tunnel-enabled true))
                             ["SELECT 1 AS one"]))))
        (testing "current_database() matches the requested dbname"
          (is (= [{:db (:dbname details)}]
                 (jdbc/query spec ["SELECT current_database() AS db"]))))))))

(deftest ^:parallel connection-attaches-only-its-own-database-test
  (mt/test-driver :motherduck
    (testing "a new connection attaches only its own database, not every database in the account"
      (let [details (:details (mt/db))]
        (is (= [{:database_name (:dbname details)}]
               (jdbc/query (sql-jdbc.conn/connection-details->spec :motherduck details)
                           ["SELECT database_name FROM duckdb_databases() WHERE type = 'motherduck'"])))))))

(defn- with-pooled-connection [f]
  (sql-jdbc.execute/do-with-connection-with-options :motherduck (mt/id) nil f))

(defn- pooled-current-database []
  (with-pooled-connection
    (fn [^Connection conn]
      (with-open [stmt (.createStatement conn)
                  rs   (.executeQuery stmt "SELECT current_database()")]
        (.next rs)
        (.getString rs 1)))))

;; A native query can switch its connection's database. That lasts for the session, and Metabase doesn't qualify
;; tables with the database, so later queries on the same pooled connection would read the other database.
(deftest switched-database-does-not-leak-into-pooled-connections-test
  (mt/test-driver :motherduck
    (let [test-db  (pooled-current-database)
          other-db (tx/db-test-env-var :motherduck :server-dbname "my_db")
          mp       (mt/metadata-provider)]
      (try
        (doseq [sql [(format "USE \"%s\"" other-db)
                     (format "SET search_path = '%s.main'" other-db)
                     (format "SET schema = '%s.main'" other-db)]]
          (testing sql
            (with-pooled-connection
              (fn [^Connection conn]
                (with-open [stmt (.createStatement conn)]
                  ;; A connection attaches only its own database, so attach the other one first, as a native query
                  ;; would. The attachment lasts for this pooled session.
                  (.execute stmt (format "ATTACH IF NOT EXISTS 'md:%s'" other-db))
                  (.execute stmt ^String sql))))
            (testing "later checkouts are back on the connection's own database"
              (is (= (repeat 5 test-db)
                     (repeatedly 5 pooled-current-database))))
            (testing "MBQL queries still find their tables"
              (is (= [[100]]
                     (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                         (lib/aggregate (lib/count))
                         qp/process-query
                         mt/rows))))))
        (finally
          (sql-jdbc.conn/invalidate-pool-for-db! (mt/id)))))))

;; The checkout tester must accept a `USE` whether or not the endpoint returns a result set for it. It returns none with
;; `return_pg_command_tags`, and an empty one without. A mock connection stands in for both behaviors.
(defn- mock-connection
  "A Connection opened on `catalog` whose statements record their SQL in `executed`, then return `result-set?` or
  throw `error`."
  ^Connection [catalog executed {:keys [result-set? error]}]
  (reify Connection
    (getCatalog [_] catalog)
    (createStatement [_]
      (reify Statement
        (^boolean execute [_ ^String sql]
          (clojure.core/swap! executed conj sql)
          (when error (throw error))
          (boolean result-set?))
        (close [_])))))

(deftest ^:parallel reset-database-connection-tester-test
  (let [tester  (ResetDatabaseConnectionTester.)
        check   (fn [opts]
                  (let [executed (atom [])
                        status   (.activeCheckConnection tester (mock-connection "my \"db\"" executed opts))]
                    {:status status :executed @executed}))
        use-sql "USE \"my \"\"db\"\"\""]
    (testing "the check switches to the connection's own database, quoted"
      (is (= {:status ConnectionTester/CONNECTION_IS_OKAY :executed [use-sql]}
             (check {:result-set? true}))))
    (testing "the check passes when `USE` returns no result set"
      (is (= {:status ConnectionTester/CONNECTION_IS_OKAY :executed [use-sql]}
             (check {:result-set? false}))))
    (testing "the check fails, so c3p0 discards the connection, when `USE` fails"
      (is (= {:status ConnectionTester/CONNECTION_IS_INVALID :executed [use-sql]}
             (check {:error (SQLException. "connection reset")}))))
    (testing "every overload c3p0 calls at checkout runs the same check"
      (doseq [run [#(.activeCheckConnection tester ^Connection %)
                   #(.activeCheckConnection tester ^Connection % "SELECT 1")
                   #(.activeCheckConnection tester ^Connection % ^"[Ljava.lang.Throwable;" (make-array Throwable 1))
                   #(.activeCheckConnection tester ^Connection % "SELECT 1" ^"[Ljava.lang.Throwable;" (make-array Throwable 1))]]
        (let [executed (atom [])]
          (is (= ConnectionTester/CONNECTION_IS_OKAY (run (mock-connection "db" executed {}))))
          (is (= ["USE \"db\""] @executed)))))))

(deftest ^:parallel pool-uses-reset-database-connection-tester-test
  (mt/test-driver :motherduck
    (testing "the pool tests every checkout with the tester, in tests as in production"
      (is (=? {"connectionTesterClassName" (.getName ResetDatabaseConnectionTester)
               "testConnectionOnCheckout"  true
               "idleConnectionTestPeriod"  0}
              (sql-jdbc.conn/data-warehouse-connection-pool-properties
               :motherduck (lib.metadata/database (mt/metadata-provider))))))))

;; pgjdbc sets the session time zone to the JVM's, but the endpoint's `SHOW TIMEZONE` always answers UTC. Tests run
;; on a UTC JVM, so use another zone to tell them apart.
(deftest db-default-timezone-test
  (mt/test-driver :motherduck
    (try
      (mt/with-system-timezone-id! "Asia/Tokyo"
        ;; A new pool opens its connections in the JVM's current time zone.
        (sql-jdbc.conn/invalidate-pool-for-db! (mt/id))
        (is (= "Asia/Tokyo"
               (driver/db-default-timezone :motherduck (lib.metadata/database (mt/metadata-provider))))))
      (finally
        (sql-jdbc.conn/invalidate-pool-for-db! (mt/id))))))

(def ^:private pk-leak-a
  (mt/dataset-definition
   "pk-leak-a"
   [["placeholder" [{:field-name "x", :base-type :type/Integer}] [[1]]]]
   {:static false}))

(def ^:private pk-leak-b
  (mt/dataset-definition
   "pk-leak-b"
   [["placeholder" [{:field-name "x", :base-type :type/Integer}] [[1]]]]
   {:static false}))

(defn- exec!
  "Execute `statements` against the database whose spec is passed as the first param."
  [spec statements]
  (sql-jdbc.execute/do-with-connection-with-options
   :motherduck spec {:write? true}
   (fn [^Connection conn]
     (with-open [stmt (.createStatement conn)]
       (doseq [^String statement statements]
         (.execute stmt statement))))))

;; The endpoint names DuckDB-only types `duckdb_*` and sends their values as text.
(deftest duckdb-only-types-test
  (mt/test-driver :motherduck
    (let [details (mt/dbdef->connection-details :motherduck :db {:database-name "duckdb_only_types_test"})]
      (tx/drop-if-exists-and-create-db! :motherduck "duckdb_only_types_test")
      (exec! (sql-jdbc.conn/connection-details->spec :motherduck details)
             ["CREATE TYPE mood AS ENUM ('sad', 'happy');"
              "CREATE TABLE duckdb_types (id INTEGER, m mood, ts TIMESTAMP_NS);"
              (str "INSERT INTO duckdb_types VALUES (1, 'happy', '2024-03-05 12:34:56.123456789'),"
                   " (2, 'sad', '1999-12-31 23:59:59'), (3, NULL, NULL);")])
      (mt/with-temp [:model/Database database {:engine  :motherduck
                                               :details details}]
        (mt/with-db database
          (sync/sync-database! (:id database))
          (testing "ENUM syncs as text and TIMESTAMP_NS as a timestamp"
            (is (= {"id" :type/Integer
                    "m"  :type/Text
                    "ts" :type/DateTime}
                   (t2/select-fn->fn :name :base_type :model/Field :table_id (mt/id :duckdb_types)))))
          (let [mp    (mt/metadata-provider)
                query (lib/query mp (lib.metadata/table mp (mt/id :duckdb_types)))
                m     (lib.metadata/field mp (mt/id :duckdb_types :m))
                ts    (lib.metadata/field mp (mt/id :duckdb_types :ts))
                run   (comp mt/rows qp/process-query)]
            (testing "values read as strings and timestamps, keeping nanoseconds"
              (is (= [[1 "happy" "2024-03-05T12:34:56.123456789Z"]
                      [2 "sad" "1999-12-31T23:59:59Z"]
                      [3 nil nil]]
                     (run (lib/order-by query (lib.metadata/field mp (mt/id :duckdb_types :id)))))))
            (testing "filters compare enums with text and TIMESTAMP_NS with timestamps"
              (is (= [[1]]
                     (-> query
                         (lib/filter (lib/= m "happy"))
                         (lib/aggregate (lib/count))
                         run)))
              (is (= [[1]]
                     (-> query
                         (lib/filter (lib/> ts "2000-01-01"))
                         (lib/aggregate (lib/count))
                         run))))
            (testing "TIMESTAMP_NS buckets by month"
              (is (= [["1999-12-01T00:00:00Z" 1]
                      ["2024-03-01T00:00:00Z" 1]
                      [nil 1]]
                     (-> query
                         (lib/aggregate (lib/count))
                         (lib/breakout (lib/with-temporal-bucket ts :month))
                         run))))))))))

;; pgjdbc looks up a result column's type in pg_type when it doesn't know the OID, and from 42.7.15 the endpoint
;; can't run that lookup. The driver registers the endpoint's types instead, so every one must be known without it.
;; When the endpoint gains a type, this fails on the lookup; add the type to `endpoint-types`.
(deftest pgjdbc-knows-every-endpoint-type-test
  (mt/test-driver :motherduck
    (sql-jdbc.execute/do-with-connection-with-options
     :motherduck (mt/id) nil
     (fn [^Connection conn]
       (let [type-info      (.getTypeInfo ^BaseConnection (.unwrap conn BaseConnection))
             endpoint-names (with-open [stmt (.createStatement conn)
                                        rs   (.executeQuery stmt "SELECT oid, typname FROM pg_catalog.pg_type")]
                              (into {}
                                    (map (juxt :oid :typname))
                                    (jdbc/result-set-seq rs)))]
         (is (< 60 (count endpoint-names)))
         (is (= endpoint-names
                (into {}
                      (for [oid (keys endpoint-names)]
                        [oid (.getPGType type-info (int oid))])))))))))

(deftest read-endpoint-only-types-test
  (mt/test-driver :motherduck
    (testing "results with types that pgjdbc doesn't know read without its type lookup"
      (is (= [["1 days" "{'a': 1}" "[[1, 2], [3]]"]]
             (mt/rows
              (qp/process-query
               (mt/native-query
                {:query "SELECT INTERVAL 1 DAY AS i, {'a': 1} AS s, [[1, 2], [3]] AS n"}))))))))

(defn- execute-statements! [& statements]
  (with-pooled-connection
    (fn [^Connection conn]
      (doseq [^String sql statements]
        (with-open [stmt (.createStatement conn)]
          (.execute stmt sql))))))

;; The endpoint's information_schema.table_constraints and key_column_usage list every database in the account. A
;; field sync that reads them without the database takes primary keys from same-named tables elsewhere.
(deftest describe-fields-reads-only-the-current-database-test
  (mt/test-driver :motherduck
    (mt/dataset pk-leak-b
      (execute-statements! "CREATE OR REPLACE TABLE only_b_pk (id INTEGER PRIMARY KEY, v INTEGER)"
                           "CREATE OR REPLACE TABLE diff_pk (id INTEGER, v INTEGER PRIMARY KEY)"
                           "CREATE OR REPLACE TABLE both_pk (id INTEGER PRIMARY KEY, v INTEGER)"
                           "COMMENT ON COLUMN both_pk.v IS 'from the other database'"))
    (mt/dataset pk-leak-a
      (execute-statements! "CREATE OR REPLACE TABLE only_b_pk (id INTEGER, v INTEGER)"
                           "CREATE OR REPLACE TABLE diff_pk (id INTEGER PRIMARY KEY, v INTEGER)"
                           "CREATE OR REPLACE TABLE both_pk (id INTEGER PRIMARY KEY, v INTEGER)"
                           "COMMENT ON COLUMN diff_pk.v IS 'from this database'")
      (testing "each column appears once, with its own database's primary key and comment"
        (is (= [["both_pk"   "id" true  nil]
                ["both_pk"   "v"  false nil]
                ["diff_pk"   "id" true  nil]
                ["diff_pk"   "v"  false "from this database"]
                ["only_b_pk" "id" false nil]
                ["only_b_pk" "v"  false nil]]
               (into []
                     (map (juxt :table-name :name :pk? :field-comment))
                     (driver/describe-fields :motherduck
                                             (lib.metadata/database (mt/metadata-provider))
                                             :table-names ["both_pk" "diff_pk" "only_b_pk"]))))))))

(deftest describe-table-reads-only-the-current-database-test
  (mt/test-driver :motherduck
    (mt/dataset pk-leak-b
      (execute-statements! "CREATE OR REPLACE TABLE diff_pk (id INTEGER, v INTEGER PRIMARY KEY, extra VARCHAR)"))
    (mt/dataset pk-leak-a
      (execute-statements! "CREATE OR REPLACE TABLE diff_pk (id INTEGER PRIMARY KEY, v INTEGER)"
                           "COMMENT ON COLUMN diff_pk.v IS 'from this database'")
      (let [table (driver/describe-table :motherduck
                                         (lib.metadata/database (mt/metadata-provider))
                                         {:name "diff_pk" :schema "main"})]
        (is (= {:name "diff_pk" :schema "main"}
               (select-keys table [:name :schema])))
        (is (= [["id" 0 :type/Integer true  nil]
                ["v"  1 :type/Integer nil   "from this database"]]
               (->> (:fields table)
                    (sort-by :database-position)
                    (map (juxt :name :database-position :base-type :pk? :field-comment)))))))))

(def ^:private estimated-row-counts
  (mt/dataset-definition
   "estimated-row-counts"
   [["placeholder" [{:field-name "x", :base-type :type/Integer}] [[1]]]]
   {:static false}))

(deftest describe-database-estimated-row-count-test
  (mt/test-driver :motherduck
    (mt/dataset estimated-row-counts
      (execute-statements! "CREATE OR REPLACE TABLE three_rows (x INTEGER)"
                           "INSERT INTO three_rows VALUES (1), (2), (3)"
                           "CREATE OR REPLACE TABLE no_rows (x INTEGER)"
                           "CREATE OR REPLACE VIEW three_rows_view AS SELECT * FROM three_rows")
      (testing "tables report their row count, except that 0 is reported as unknown; views have none"
        (is (= {"no_rows"         nil
                "three_rows"      3
                "three_rows_view" nil}
               (into {}
                     (comp (filter (comp #{"no_rows" "three_rows" "three_rows_view"} :name))
                           (map (juxt :name :estimated_row_count)))
                     (->> (lib.metadata/database (mt/metadata-provider))
                          (driver/describe-database :motherduck)
                          :tables))))))))

(deftest ^:parallel table-row-count-estimates-feature-test
  (testing "MotherDuck declares row count estimates, although its parent's declaration is for Postgres alone"
    (is (true? (driver/database-supports? :motherduck :metadata/table-row-count-estimates nil)))))

(def ^:private schema-filters
  (mt/dataset-definition
   "schema-filters"
   [["placeholder" [{:field-name "x", :base-type :type/Integer}] [[1]]]]
   {:static false}))

(deftest schema-filters-test
  (mt/test-driver :motherduck
    (mt/dataset schema-filters
      (execute-statements! "CREATE SCHEMA IF NOT EXISTS other"
                           "CREATE OR REPLACE TABLE other.other_table (x INTEGER)")
      (let [database      (lib.metadata/database (mt/metadata-provider))
            with-filter   (fn [filter-type patterns]
                            (update database :details assoc
                                    :schema-filters-type     filter-type
                                    :schema-filters-patterns patterns))
            table-schemas (fn [database]
                            (into #{} (map :schema) (:tables (driver/describe-database :motherduck database))))]
        (testing "without filters, only the connected database's schemas are listed, not other databases'"
          (is (= #{"main" "other"} (driver/syncable-schemas :motherduck database)))
          (is (= #{"main" "other"} (table-schemas database))))
        (testing "an inclusion filter limits schemas and tables"
          (let [database (with-filter "inclusion" "oth*")]
            (is (= #{"other"} (driver/syncable-schemas :motherduck database)))
            (is (= #{"other"} (table-schemas database)))))
        (testing "an exclusion filter removes schemas and tables"
          (let [database (with-filter "exclusion" "other")]
            (is (= #{"main"} (driver/syncable-schemas :motherduck database)))
            (is (= #{"main"} (table-schemas database)))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                MotherDuck copies of Postgres-only tests                                        |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest ^:parallel native-query-static-analysis-test
  (mt/test-driver :motherduck
    ;; `:dependencies/native`. SQLGlot parses with the DuckDB dialect, so DuckDB-only syntax, here FROM-first and
    ;; `* EXCLUDE`, must still resolve; unqualified names resolve against the `main` schema.
    (let [mp     (mt/metadata-provider)
          table  (lib.metadata/table mp (mt/id :venues))
          column (:name (lib.metadata/field mp (mt/id :venues :name)))
          query  #(lib/native-query mp (format % (:name table) column))]
      (testing "native-query-deps"
        (doseq [sql ["SELECT \"%2$s\" FROM \"%1$s\""
                     "SELECT \"%2$s\" FROM main.\"%1$s\""
                     "FROM \"%1$s\" SELECT \"%2$s\""
                     "SELECT * EXCLUDE (\"%2$s\") FROM \"%1$s\""]]
          (testing sql
            (is (= #{{:table (mt/id :venues)}}
                   (driver/native-query-deps :motherduck (query sql)))))))
      (testing "native-result-metadata"
        (is (=? [{:name column}]
                (driver/native-result-metadata :motherduck (query "FROM \"%1$s\" SELECT \"%2$s\"")))))
      (testing "validate-native-query-fields"
        (is (= #{}
               (driver/validate-native-query-fields :motherduck (query "SELECT \"%2$s\" FROM \"%1$s\""))))
        (is (=? [{:type :missing-column
                  :name "xix"}]
                (->> (query "SELECT \"%2$s\", xix FROM \"%1$s\"")
                     (driver/validate-native-query-fields :motherduck)
                     vec)))))))

;; MotherDuck inherits this behaviour from `:postgres`, but these tests need different SQL, setup or expectations
;; here, so they're copies of tests in `metabase.driver.postgres-test` rather than shared with it.

(deftest ^:parallel default-schema-test
  (mt/test-driver :motherduck
    ;; Unlike Postgres, `currentSchema` can't be set in the additional options: the endpoint refuses the startup
    ;; option with "FATAL: option is not allowed: search_path".
    (is (= "main"
           (driver.sql/default-schema :motherduck (lib.metadata/database (mt/metadata-provider)))))))

(deftest ^:parallel schema-exists?-test
  (mt/test-driver :motherduck
    (testing "a schema of the connected database"
      (is (true? (driver/schema-exists? :motherduck (mt/id) "main"))))
    ;; JDBC's getSchemas() lists these, and would answer yes for a schema of any attached database.
    (testing "a schema the endpoint only emulates for Postgres clients"
      (is (false? (driver/schema-exists? :motherduck (mt/id) "pg_catalog"))))
    (testing "a schema that doesn't exist"
      (is (false? (driver/schema-exists? :motherduck (mt/id) (str "no_such_schema_" (mt/random-name))))))))

(deftest create-table!-drops-its-sequences-on-failure-test
  (testing "when the table can't be made, create-table! drops the sequences it made for it"
    (mt/test-driver :motherduck
      (let [db-id     (mt/id)
            table     (str "upload_ddl_" (mt/random-name))
            sequence  (str table "__mb_row_id_seq")
            sequences (fn []
                        (jdbc/query (sql-jdbc.conn/db->pooled-connection-spec (driver.u/lib-database db-id))
                                    [(str "SELECT sequence_name FROM duckdb_sequences()"
                                          " WHERE database_name = current_database() AND schema_name = 'main'"
                                          " AND sequence_name = ?")
                                     sequence]))]
        (is (thrown? Exception
                     (driver/create-table! :motherduck db-id (str "main." table)
                                           {:_mb_row_id (driver/upload-type->database-type
                                                         :motherduck
                                                         :metabase.upload/auto-incrementing-int-pk)
                                            :n          "NOT_A_TYPE"}
                                           :primary-key [:_mb_row_id])))
        (is (= []
               (sequences)))))))

(deftest upload-ddl-test
  (testing "the table lifecycle an upload goes through, on the endpoint"
    (mt/test-driver :motherduck
      (let [db-id       (mt/id)
            table       (str "upload_ddl_" (mt/random-name))
            table-name  (str "main." table)
            sequence    (str table "__mb_row_id_seq")
            upload-type (partial driver/upload-type->database-type :motherduck)
            query       (fn [sql & params]
                          (jdbc/query (sql-jdbc.conn/db->pooled-connection-spec (driver.u/lib-database db-id))
                                      (into [sql] params)))
            columns     (fn []
                          (map (juxt :column_name :data_type)
                               (query (str "SELECT column_name, data_type FROM duckdb_columns()"
                                           " WHERE database_name = current_database() AND schema_name = 'main'"
                                           " AND table_name = ? ORDER BY column_index")
                                      table)))
            sequences   (fn []
                          (map :sequence_name
                               (query (str "SELECT sequence_name FROM duckdb_sequences()"
                                           " WHERE database_name = current_database() AND schema_name = 'main'"
                                           " AND sequence_name = ?")
                                      sequence)))
            rows        (fn []
                          (map (juxt :_mb_row_id :n :b :c)
                               (query (format "SELECT * FROM \"main\".\"%s\" ORDER BY 1" table))))]
        (try
          (testing "create-table! gives the auto-incrementing key a sequence of its own, and inserts fill it"
            (driver/create-table! :motherduck db-id table-name
                                  {:_mb_row_id (upload-type :metabase.upload/auto-incrementing-int-pk)
                                   :n          (upload-type :metabase.upload/int)
                                   :b          (upload-type :metabase.upload/boolean)
                                   :c          (upload-type :metabase.upload/boolean)}
                                  :primary-key [:_mb_row_id])
            (is (= [["_mb_row_id" "BIGINT"]
                    ["n"          "BIGINT"]
                    ["b"          "BOOLEAN"]
                    ["c"          "BOOLEAN"]]
                   (columns)))
            (is (= [sequence]
                   (sequences)))
            (driver/insert-into! :motherduck db-id table-name
                                 [:n :b :c]
                                 [[1 true false]
                                  [2 false true]])
            (is (= [[1 1 true false]
                    [2 2 false true]]
                   (rows))))
          (testing "truncate! empties the table, and the key keeps counting as a Postgres serial does"
            (driver/truncate! :motherduck db-id table-name)
            (is (= [] (rows)))
            (driver/insert-into! :motherduck db-id table-name
                                 [:n :b :c]
                                 [[3 true false]])
            (is (= [[3 3 true false]]
                   (rows))))
          (testing "add-columns! and alter-table-columns! take several columns at once"
            (driver/add-columns! :motherduck db-id table-name
                                 {:x (upload-type :metabase.upload/text)
                                  :y (upload-type :metabase.upload/float)})
            (driver/alter-table-columns! :motherduck db-id table-name
                                         {:n (upload-type :metabase.upload/float)
                                          :b (upload-type :metabase.upload/int)
                                          :c (upload-type :metabase.upload/float)}
                                         :old-types {:n (upload-type :metabase.upload/int)
                                                     :b (upload-type :metabase.upload/boolean)
                                                     :c (upload-type :metabase.upload/boolean)})
            (is (= [["_mb_row_id" "BIGINT"]
                    ["n" "DOUBLE"]
                    ["b" "BIGINT"]
                    ["c" "DOUBLE"]
                    ["x" "VARCHAR"]
                    ["y" "DOUBLE"]]
                   (columns)))
            (is (= [[3 3.0 1 0.0]]
                   (rows))))
          (testing "drop-table! takes the sequence with the table"
            (driver/drop-table! :motherduck db-id table-name)
            (is (= [] (columns)))
            (is (= [] (sequences))))
          (finally
            (driver/drop-table! :motherduck db-id table-name)))))))

(deftest recreated-views-test
  (mt/test-driver :motherduck
    (testing (str "make sure that if a view is dropped and recreated that the original Table object is marked active "
                  "rather than a new one being created (#3331)")
      (let [details (mt/dbdef->connection-details :motherduck :db {:database-name "dropped_views_test"})
            spec    (sql-jdbc.conn/connection-details->spec :motherduck details)]
        (tx/drop-if-exists-and-create-db! :motherduck "dropped_views_test")
        (mt/with-temp [:model/Database database {:engine  :motherduck
                                                 :details details}]
          (let [sync! #(sync/sync-database! (:id database))]
            (exec! spec ["CREATE table birds (name VARCHAR UNIQUE NOT NULL);"
                         "INSERT INTO birds (name) VALUES ('Rasta'), ('Lucky'), ('Parroty');"
                         "CREATE VIEW angry_birds AS SELECT upper(name) AS name FROM birds;"])
            (sync!)
            (exec! spec ["DROP VIEW angry_birds;"])
            (sync!)
            (exec! spec ["CREATE VIEW angry_birds AS SELECT upper(name) AS name FROM birds;"])
            (sync!)
            ;; there should be only one Table for the view
            (is (= [{:name   "angry_birds"
                     :active true}]
                   (t2/select-fn-vec #(select-keys % [:name :active]) [:model/Table :name :active]
                                     :db_id (u/the-id database)
                                     :name  "angry_birds")))))))))

(defn- describe-trivial-json-table!
  "Create `schema`.`table` with a JSON column in a new database, sync it, and describe its nested JSON fields."
  [db-name schema table]
  (tx/drop-if-exists-and-create-db! :motherduck db-name)
  (let [details (mt/dbdef->connection-details :motherduck :db {:database-name db-name, :json-unfolding true})
        quoted  (str (sql.u/quote-name :motherduck :schema schema) "." (sql.u/quote-name :motherduck :table table))]
    (exec! (sql-jdbc.conn/connection-details->spec :motherduck details)
           [(str "CREATE SCHEMA " (sql.u/quote-name :motherduck :schema schema) ";")
            (str "CREATE TABLE " quoted " (trivial_json JSON NOT NULL);")
            (str "INSERT INTO " quoted " (trivial_json) VALUES ('{\"a\": 1}');")])
    (mt/with-temp [:model/Database database {:engine :motherduck, :details details}]
      (mt/with-db database
        (sync-tables/sync-tables-and-database! (driver.u/lib-database (:id database)))
        (sql-jdbc.sync/describe-nested-field-columns
         :motherduck
         (driver.u/lib-database (:id database))
         {:schema schema :name table :id (mt/id table)})))))

(def ^:private trivial-json-nested-fields
  #{{:name              "trivial_json → a"
     :database-type     "decimal"
     :base-type         :type/Integer
     :database-position 0
     :json-unfolding    false
     :visibility-type   :normal
     :nfc-path          [:trivial_json "a"]}})

(deftest describe-nested-field-columns-identifier-test
  (mt/test-driver :motherduck
    (testing "sync goes and runs with identifier if there is a schema other than the default one"
      (is (= trivial-json-nested-fields
             (describe-trivial-json-table! "describe-json-with-schema-test" "bobdobbs" "describe_json_table"))))))

(deftest describe-funky-name-table-nested-field-columns-test
  (mt/test-driver :motherduck
    (testing "sync goes and still works with funky schema and table names, including caps and special chars (#23026, #23027)"
      (is (= trivial-json-nested-fields
             (describe-trivial-json-table! "describe-json-funky-names-test" "AAAH_#" "dESCribe_json_table_%"))))))

(deftest ^:parallel query-canceled?-test
  (mt/test-driver :motherduck
    (testing "Recognizes timeout exceptions"
      ;; DuckDB has no pg_sleep; counting 10^11 rows takes far longer than the timeout
      (sql-jdbc.execute/do-with-connection-with-options
       :motherduck (mt/id) nil
       (fn [^Connection conn]
         (with-open [stmt (.prepareStatement conn "SELECT count(*) FROM range(100000000000)")]
           (try (doto stmt
                  (.setQueryTimeout 1)
                  (.execute))
                (throw (ex-info "Query successfully executed. Should run for longer than the timeout of 1s" {}))
                (catch Throwable e
                  (is (driver/query-canceled? :motherduck e))))))))))

(deftest ^:synchronized reducible-query-streams-large-result-set-test
  (mt/test-driver :motherduck
    (testing "reducible-query streams large result sets via a server-side cursor (autoCommit=false)"
      ;; The range table function streams ~2.1 billion rows (DuckDB's generate_series in the SELECT list returns one
      ;; list instead). Pulling just the first few is fast only if reducible-query streams and stops early.
      (let [result (sql-jdbc.execute/reducible-query
                    (lib.metadata/database (mt/metadata-provider))
                    [(format "SELECT range AS i FROM range(1, %d)" Integer/MAX_VALUE)])]
        (testing "only the first rows are pulled, not all ~2 billion"
          (is (= [1 2 3]
                 (into [] (comp (take 3)
                                (map :i))
                       result))))))))

;;; JSON unfolding: MotherDuck extracts with `json_extract_string` and an inlined JSON Pointer, where Postgres uses
;;; `#>>` with the path keys as parameters.

(deftest ^:parallel json-field-test
  (mt/test-driver :motherduck
    (testing "Deal with complicated identifier (#22967)"
      (mt/with-metadata-provider (lib.tu/mock-metadata-provider
                                  {:database (assoc meta/database :engine :motherduck, :id 1)
                                   :tables   [(merge (meta/table-metadata :venues)
                                                     {:id     1
                                                      :db-id  1
                                                      :name   "complicated_identifiers"
                                                      :schema nil})]
                                   :fields   [(merge (meta/field-metadata :venues :id)
                                                     {:id            1
                                                      :table-id      1
                                                      :nfc-path      ["jsons" "values" "qty"]
                                                      :database-type "integer"})]})
        (let [field-clause [:field {:lib/uuid (str (random-uuid))
                                    :binning  {:strategy  :num-bins
                                               :num-bins  100
                                               :min-value 0.75
                                               :max-value 54.0
                                               :bin-width 0.75}}
                            1]]
          (is (= ["((FLOOR(((CAST(JSON_EXTRACT_STRING(complicated_identifiers.jsons, '/values/qty') AS integer) - 0.75) / 0.75)) * 0.75) + 0.75)"]
                 (sql/format-expr (sql.qp/->honeysql :motherduck field-clause) {:nested true}))))))))

(def ^:private json-alias-mock-metadata-provider
  (lib.tu/mock-metadata-provider
   {:database (assoc meta/database :engine :motherduck, :id 1)
    :tables   [(merge (meta/table-metadata :venues)
                      {:id     1
                       :db-id  1
                       :name   "json_alias_test"
                       :schema nil})]
    :fields   [(merge (meta/field-metadata :venues :id)
                      {:id            1
                       :table-id      1
                       :name          "json_alias_test"
                       :nfc-path      ["bob"
                                       "injection' OR 1=1--' AND released = 1"
                                       "injection' OR 1=1--' AND released = 1"]
                       :database-type "VARCHAR"})]}))

(defn- compile-lines [query]
  (let [{sql :query, params :params} (qp.compile/compile (lib.convert/->mbql5 query))]
    {:lines  (str/split-lines (driver/prettify-native-form :motherduck sql))
     :params params}))

(deftest ^:parallel json-alias-test
  (mt/test-driver :motherduck
    (testing "json breakouts and order bys have alias coercion"
      (mt/with-metadata-provider json-alias-mock-metadata-provider
        ;; a function, to avoid a duplicate `:lib/uuid`
        (let [field-bucketed-fn (fn []
                                  [:field
                                   {:temporal-unit                                              :month
                                    :metabase.query-processor.util.add-alias-info/source-table  1
                                    :metabase.query-processor.util.add-alias-info/source-alias  "dontwannaseethis"
                                    :metabase.query-processor.util.add-alias-info/desired-alias "dontwannaseethis"
                                    :metabase.query-processor.util.add-alias-info/position      1}
                                   1])]
          (is (= {:lines  ["SELECT"
                           "  DATE_TRUNC("
                           "    'month',"
                           "    CAST("
                           "      CAST("
                           "        JSON_EXTRACT_STRING("
                           "          \"json_alias_test\".\"bob\","
                           "          '/injection'' OR 1=1--'' AND released = 1/injection'' OR 1=1--'' AND released = 1'"
                           "        ) AS VARCHAR"
                           "      ) AS timestamp"
                           "    )"
                           "  ) AS \"json_alias_test\","
                           "  COUNT(*) AS \"count\""
                           "FROM"
                           "  \"json_alias_test\""
                           "GROUP BY"
                           "  \"json_alias_test\""
                           "ORDER BY"
                           "  \"json_alias_test\" ASC"]
                  ;; the path is an escaped literal, not parameters
                  :params nil}
                 (compile-lines {:database 1
                                 :type     :query
                                 :query    {:source-table 1
                                            :aggregation  [[:count]]
                                            :breakout     [(field-bucketed-fn)]
                                            :order-by     [[:asc (field-bucketed-fn)]]}}))))))))

(deftest ^:parallel json-alias-test-2
  (mt/test-driver :motherduck
    (testing "json breakouts and order bys have alias coercion"
      (mt/with-metadata-provider json-alias-mock-metadata-provider
        (is (= ["SELECT"
                "  CAST("
                "    JSON_EXTRACT_STRING("
                "      \"json_alias_test\".\"bob\","
                "      '/injection'' OR 1=1--'' AND released = 1/injection'' OR 1=1--'' AND released = 1'"
                "    ) AS VARCHAR"
                "  ) AS \"json_alias_test\""
                "FROM"
                "  \"json_alias_test\""
                "ORDER BY"
                "  \"json_alias_test\" ASC"
                "LIMIT"
                "  1048575"]
               (:lines (compile-lines {:database 1
                                       :type     :query
                                       :query    {:source-table 1
                                                  :order-by     [[:asc [:field {} 1]]]}}))))))))

(def ^:private json-alias-in-model-mock-metadata-provider
  (providers.mock/mock-metadata-provider
   json-alias-mock-metadata-provider
   {:cards [{:name          "Model with JSON"
             :id            123
             :database-id   1
             :dataset-query {:database 1
                             :type     :query
                             :query    {:source-table 1
                                        :aggregation  [[:count]]
                                        :breakout     [[:field 1 nil]]}}}]}))

(deftest ^:parallel json-breakout-in-model-test
  (mt/test-driver :motherduck
    (testing "JSON columns in inner queries are referenced properly in outer queries #34930"
      (mt/with-metadata-provider json-alias-in-model-mock-metadata-provider
        (is (= ["WITH \"__mb_stage_0\" AS ("
                "  SELECT"
                "    CAST("
                "      JSON_EXTRACT_STRING("
                "        \"json_alias_test\".\"bob\","
                "        '/injection'' OR 1=1--'' AND released = 1/injection'' OR 1=1--'' AND released = 1'"
                "      ) AS VARCHAR"
                "    ) AS \"json_alias_test\","
                "    COUNT(*) AS \"count\""
                "  FROM"
                "    \"json_alias_test\""
                "  GROUP BY"
                "    \"json_alias_test\""
                "  ORDER BY"
                "    \"json_alias_test\" ASC"
                ")"
                "SELECT"
                "  \"__mb_source\".\"json_alias_test\" AS \"json_alias_test\","
                "  \"__mb_source\".\"count\" AS \"count\""
                "FROM"
                "  \"__mb_stage_0\" AS \"__mb_source\""]
               (:lines (compile-lines {:database (meta/id)
                                       :type     :query
                                       :query    {:source-table "card__123"}}))))))))

(deftest ^:parallel nested-field-pivot-compile-test
  (mt/test-driver :motherduck
    (testing "Pivot with a nested-field (JSON-unfolded) breakout compiles to a derived table that pre-computes the JSON path expression and references plain identifiers in GROUPING SETS / GROUPING"
      (let [mp       (lib.tu/mock-metadata-provider
                      {:database (assoc meta/database :engine :motherduck :id 1)
                       :tables   [(merge (meta/table-metadata :venues)
                                         {:id 1 :db-id 1 :name "json_table" :schema nil})]
                       :fields   [(merge (meta/field-metadata :venues :id)
                                         {:id             1
                                          :table-id       1
                                          :name           "category"
                                          :nfc-path       ["payload" "category"]
                                          :base-type      :type/Text
                                          :effective-type :type/Text
                                          :database-type  "text"})
                                  (merge (meta/field-metadata :venues :name)
                                         {:id 2 :table-id 1 :name "region"})]})
            base     (-> (lib/query mp (lib.metadata/table mp 1))
                         (lib/breakout (lib.metadata/field mp 1))
                         (lib/breakout (lib.metadata/field mp 2))
                         (lib/aggregate (lib/count)))
            bks      (lib/breakouts base)
            pivot-q  (lib.pivot/with-pivot base
                       {:rows               [(lib.options/uuid (first bks))]
                        :columns            [(lib.options/uuid (second bks))]
                        :show-row-totals    true
                        :show-column-totals true})]
        (mt/with-metadata-provider mp
          (is (= ["WITH \"__mb_stage_0\" AS ("
                  "  SELECT"
                  "    CAST("
                  "      JSON_EXTRACT_STRING(\"json_table\".\"payload\", '/category') AS text"
                  "    ) AS \"category\","
                  "    \"json_table\".\"region\" AS \"region\","
                  "    CAST("
                  "      JSON_EXTRACT_STRING(\"json_table\".\"payload\", '/category') AS text"
                  "    ) AS \"__mb_pivot_nfc\""
                  "  FROM"
                  "    \"json_table\""
                  ")"
                  "SELECT"
                  "  \"__mb_source\".\"__mb_pivot_nfc\" AS \"__mb_pivot_nfc\","
                  "  \"__mb_source\".\"region\" AS \"region\","
                  "  GROUPING("
                  "    \"__mb_source\".\"region\","
                  "    \"__mb_source\".\"__mb_pivot_nfc\""
                  "  ) AS \"pivot-grouping\","
                  "  COUNT(*) AS \"count\""
                  "FROM"
                  "  \"__mb_stage_0\" AS \"__mb_source\""
                  "GROUP BY"
                  "  GROUPING SETS ("
                  "    ("
                  "      \"__mb_source\".\"__mb_pivot_nfc\","
                  "      \"__mb_source\".\"region\""
                  "    ),"
                  "    (\"__mb_source\".\"region\"),"
                  "    (\"__mb_source\".\"__mb_pivot_nfc\"),"
                  "    ()"
                  "  )"
                  "ORDER BY"
                  "  GROUPING("
                  "    \"__mb_source\".\"region\","
                  "    \"__mb_source\".\"__mb_pivot_nfc\""
                  "  ) DESC,"
                  "  \"__mb_source\".\"__mb_pivot_nfc\" ASC,"
                  "  \"__mb_source\".\"region\" ASC"]
                 (str/split-lines
                  (driver/prettify-native-form
                   :motherduck
                   (:query (qp.compile/compile (nest-for-pivot/wrap-nested-field-breakouts pivot-q))))))))))))

(deftest ^:parallel discrete-percentile-test
  (testing "MotherDuck declares :percentile-aggregations/discrete and compiles the same SQL as Postgres"
    (sql.qp-test-util/test-percentile-sql {:engine :motherduck} sql.qp-test-util/standard-percentile-sql)))

(ns ^:mb/driver-tests metabase.driver.h2-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.driver.h2-test]}}}}}}
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.actions.error :as actions.error]
   [metabase.app-db.core :as mdb]
   [metabase.config.core :as config]
   [metabase.core.core :as mbc]
   [metabase.driver :as driver]
   [metabase.driver.connection :as driver.conn]
   [metabase.driver.h2 :as h2]
   [metabase.driver.h2.actions :as h2.actions]
   [metabase.driver.settings :as driver.settings]
   [metabase.driver.sql :as driver.sql]
   [metabase.driver.sql-jdbc.actions :as sql-jdbc.actions]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.driver.sql.query-processor :as sql.qp]
   [metabase.driver.util :as driver.u]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.query-processor.preprocess :as qp.preprocess]
   [metabase.query-processor.test :as qp]
   [metabase.test :as mt]
   [metabase.util.honey-sql-2 :as h2x]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(deftest default-schema-test
  (mt/test-driver :h2
    (testing "default"
      (is (= "PUBLIC"
             (driver.sql/default-schema :h2 (lib.metadata/database (mt/metadata-provider))))))
    (testing "schema configured in the JDBC URL"
      (let [details (update (:details (mt/db)) :db str ";SCHEMA=INFORMATION_SCHEMA")]
        (mt/with-temp [:model/Database database {:engine :h2, :details details}]
          (is (= "INFORMATION_SCHEMA"
                 (driver.sql/default-schema :h2 (driver.u/lib-database (:id database))))))))))

(deftest database-error-while-reading-rows-is-invalid-query-test
  (mt/test-driver :h2
    (testing "An error that lazy execution raises while rows are read is :invalid-query, like one raised at the start"
      (let [details (update (:details (mt/db)) :db str ";LAZY_QUERY_EXECUTION=TRUE")
            sql     "SELECT X, 10 / (X - 4) AS Y FROM SYSTEM_RANGE(1, 10)"]
        (mt/with-temp [:model/Database database {:engine :h2, :details details}]
          (mt/with-db database
            (is (=? {:status     :failed
                     :error_type :invalid-query
                     :error      #"(?s)Division by zero.*"}
                    (qp/process-query (qp/userland-query (lib/native-query (mt/metadata-provider) sql)))))))))))

(deftest ^:parallel connection-hosts-test
  (testing "local H2 databases have no network host"
    (is (= [] (driver/connection-hosts :h2 {:db "file:./sample.db"})))
    (is (= [] (driver/connection-hosts :h2 {:db "mem:test"}))))
  (testing "remote H2 TCP and SSL connection strings expose their hosts"
    (are [db expected] (= expected (driver/connection-hosts :h2 {:db db}))
      "tcp://10.0.0.5:9092/sample"          ["10.0.0.5"]
      "jdbc:h2:tcp://db.example.com/sample" ["db.example.com"]
      "ssl://[::1]:9092/sample"             ["::1"])))

(deftest ^:parallel parse-connection-string-test
  (testing "Check that the functions for exploding a connection string's options work as expected"
    (is (= ["file:my-file" {"OPTION_1" "TRUE", "OPTION_2" "100", "LOOK_I_INCLUDED_AN_EXTRA_SEMICOLON" "NICE_TRY"}]
           (#'h2/connection-string->file+options "file:my-file;OPTION_1=TRUE;OPTION_2=100;;LOOK_I_INCLUDED_AN_EXTRA_SEMICOLON=NICE_TRY")))))

(deftest ^:parallel build-connection-string-test
  (testing "Check that we can build connection string out of parsed results"
    (is (= "file:my-file;OPTION_1=TRUE;OPTION_2=100;LOOK_I_INCLUDED_AN_EXTRA_SEMICOLON=NICE_TRY"
           (#'h2/file+options->connection-string "file:my-file" {"OPTION_1" "TRUE", "OPTION_2" "100", "LOOK_I_INCLUDED_AN_EXTRA_SEMICOLON" "NICE_TRY"})))))

(deftest ^:parallel set-safe-options-test
  (testing "Check that we add safe connection options to connection strings"
    (is (= "file:my-file;LOOK_I_INCLUDED_AN_EXTRA_SEMICOLON=NICE_TRY;IFEXISTS=TRUE"
           (#'h2/connection-string-set-safe-options "file:my-file;;LOOK_I_INCLUDED_AN_EXTRA_SEMICOLON=NICE_TRY"))))
  (testing "Check that we override shady connection string options set by shady admins with safe ones"
    (is (= "file:my-file;LOOK_I_INCLUDED_AN_EXTRA_SEMICOLON=NICE_TRY;IFEXISTS=TRUE"
           (#'h2/connection-string-set-safe-options "file:my-file;;LOOK_I_INCLUDED_AN_EXTRA_SEMICOLON=NICE_TRY;IFEXISTS=FALSE;"))))
  (testing "Check that we override the INIT connection string option"
    (is (= "file:my-file;IFEXISTS=TRUE"
           (#'h2/connection-string-set-safe-options "file:my-file;INIT=ANYTHING_HERE_WILL_BE_IGNORED")))))

(deftest ^:parallel db-details->user-test
  (testing "make sure we return the USER from db details if it is a keyword key in details..."
    (is (= "cam"
           (#'h2/db-details->user {:db "file:my_db.db", :USER "cam"}))))
  (testing "or a string key..."
    (is (= "cam"
           (#'h2/db-details->user {:db "file:my_db.db", "USER" "cam"}))))
  (testing "or part of the `db` connection string itself"
    (is (= "cam"
           (#'h2/db-details->user {:db "file:my_db.db;USER=cam"})))))

(deftest ^:parallel only-connect-to-existing-dbs-test
  (testing "Make sure we *cannot* connect to a non-existent database by default"
    (binding [driver.settings/*allow-testing-h2-connections* true]
      (is (thrown-with-msg?
           org.h2.jdbc.JdbcSQLNonTransientConnectionException
           #"Database .+ not found, .+"
           (driver/can-connect? :h2 {:db (str (System/getProperty "user.dir") "/toucan_sightings")}))))))

(deftest ^:parallel only-connect-when-non-malicious-properties
  (testing "Reject connection strings with malicious properties"
    (let [conn-str (str "jdbc:h2:file:"
                        (System/getProperty "user.dir")
                        "/toucan_sightings.db"
                        ";TRACE_LEVEL_SYSTEM_OUT=1\\;CREATE TRIGGER IAMPWNED BEFORE SELECT ON INFORMATION_SCHEMA.TABLES AS $$//javascript\nnew java.net.URL('http://localhost:3000/api/health').openConnection().getContentLength()\n$$--=x\\;")
          result (try (binding [driver.settings/*allow-testing-h2-connections* true]
                        (driver/can-connect? :h2 {:db conn-str}))
                      ::did-not-throw
                      (catch Exception e e))]
      (is (instance? clojure.lang.ExceptionInfo result))
      (is (partial= {:cause "Malicious keys detected"
                     :data {:keys ["TRACE_LEVEL_SYSTEM_OUT"]}}
                    (Throwable->map result))))))

(deftest ^:parallel only-connect-when-non-malicious-properties-2
  (testing "Reject connection details which lie about their driver"
    (let [conn "mem:fake-h2-db"
          f (fn f [details]
              (try (driver/can-connect? :postgres details)
                   ::did-not-throw
                   (catch Exception e e)))]
      (testing "connection-uri"
        (let [result (f {:connection-uri conn})]
          (is (= "Cannot specify connection-uri in details map"
                 (ex-message result)))
          (is (= {:invalid-keys #{"connection-uri"}} (ex-data result)))))
      (testing "subprotocol"
        (let [result (f {:db conn, :subprotocol "h2"})]
          (is (= "Cannot specify subprotocol in details map"
                 (ex-message result)))
          (is (= {:invalid-keys #{"subprotocol"}} (ex-data result)))))
      (testing "classname"
        (let [result (f {:db conn, :classname "org.h2.Driver"})]
          (is (= "Cannot specify classname in details map"
                 (ex-message result)))
          (is (= {:invalid-keys #{"classname"}} (ex-data result))))))))

(deftest ^:parallel db-default-timezone-test
  (mt/test-driver :h2
    (is (= (t/zone-id "Z")
           (-> (driver/db-default-timezone :h2 (lib.metadata/database (mt/metadata-provider)))
               t/zone-id
               .normalized)))))

(deftest disallow-admin-accounts-test
  (testing "Check that we're not allowed to run SQL against an H2 database with a non-admin account"
    (mt/with-temp [:model/Database db {:name "Fake-H2-DB", :engine "h2", :details {:db "mem:fake-h2-db"}}]
      (with-redefs [config/is-prod? true]
        (doseq [[query-type query] {"legacy MBQL query"
                                    {:database (:id db)
                                     :type     :native
                                     :native   {:query "SELECT 1"}}

                                    "MBQL 5 query"
                                    (lib/native-query (lib-be/application-database-metadata-provider (:id db)) "SELECT 1")}]
          (testing query-type
            (is (thrown-with-msg?
                 clojure.lang.ExceptionInfo
                 #"Running SQL queries against H2 databases using the default \(admin\) database user is forbidden\.$"
                 (qp/process-query query)))))))))

(deftest ^:parallel add-interval-honeysql-form-test
  (testing "Should convert fractional seconds to milliseconds"
    (is (= (h2x/with-database-type-info
            [:dateadd
             (h2x/literal "millisecond")
             [:inline 100500]
             (h2x/with-database-type-info :%now "timestamp")]
            "timestamp")
           (sql.qp/add-interval-honeysql-form :h2 (sql.qp/current-datetime-honeysql-form :h2) 100.5 :second)))))

(deftest ^:parallel add-interval-honeysql-form-test-2
  (testing "Non-fractional seconds should remain seconds, but be cast to longs"
    (is (= (h2x/with-database-type-info
            [:dateadd
             (h2x/literal "second")
             [:inline 100]
             (h2x/with-database-type-info :%now "timestamp")]
            "timestamp")
           (sql.qp/add-interval-honeysql-form :h2 (sql.qp/current-datetime-honeysql-form :h2) 100.0 :second)))))

(deftest ^:parallel clob-test
  (mt/test-driver :h2
    (testing "Make sure we properly handle rows that come back as `org.h2.jdbc.JdbcClob`"
      (let [results (qp/process-query (mt/native-query {:query "SELECT cast('Conchúr Tihomir' AS clob) AS name;"}))]
        (testing "rows"
          (is (= [["Conchúr Tihomir"]]
                 (mt/rows results))))
        (testing "cols"
          (is (=? [{:display_name "NAME"
                    :base_type    :type/Text
                    :effective_type :type/Text
                    :source       :native
                    :field_ref    [:field "NAME" {:base-type :type/Text}]
                    :name         "NAME"}]
                  (mt/cols results))))))))

(deftest ^:parallel native-query-date-trunc-test
  (mt/test-driver :h2
    (testing "A native query that doesn't return a column class name metadata should work correctly (#12150)"
      (is (=? [{:display_name "D"
                :base_type    :type/Date
                :effective_type :type/Date
                :source       :native
                :field_ref    [:field "D" {:base-type :type/Date}]
                :name         "D"}]
              (mt/cols (qp/process-query (mt/native-query {:query "SELECT date_trunc('day', DATE) AS D FROM CHECKINS LIMIT 5;"}))))))))

(deftest ^:parallel timestamp-with-timezone-test
  (testing "Make sure TIMESTAMP WITH TIME ZONEs come back as OffsetDateTimes."
    (is (= [{:t #t "2020-05-28T18:06-07:00"}]
           (jdbc/query (mdb/spec :h2 {:db "mem:test_db"})
                       "SELECT TIMESTAMP WITH TIME ZONE '2020-05-28 18:06:00.000 America/Los_Angeles' AS t")))))

(deftest ^:parallel native-query-parameters-test
  (testing "Native query parameters should work with filters."
    (is (= [[693 "2015-12-29T00:00:00Z" 10 90]]
           (mt/rows
            (qp/process-query
             {:database   (mt/id)
              :type       :native
              :native     {:query         "select * from checkins where {{date}} order by date desc limit 1;"
                           :template-tags {"date" {:name         "date"
                                                   :display-name "date"
                                                   :type         :dimension
                                                   :widget-type  :date/all-options
                                                   :field-id     (mt/id :checkins :date)}}}
              :parameters [{:type :date/all-options
                            :target [:dimension [:template-tag "date"]]
                            :value "past30years"}]}))))))

(defn- pretty-sql [s]
  (-> s
      (str/replace #"\"" "")
      (str/replace #"PUBLIC\." "")))

(deftest ^:parallel do-not-cast-to-date-if-column-is-already-a-date-test
  (mt/test-driver :h2
    (testing "Don't wrap Field in date() if it's already a DATE (#11502)"
      (mt/dataset attempted-murders
        (let [query (mt/mbql-query attempts
                      {:aggregation [[:count]]
                       :breakout    [!day.date]})]
          (is (= (str "SELECT ATTEMPTS.DATE AS DATE, COUNT(*) AS count "
                      "FROM ATTEMPTS "
                      "GROUP BY ATTEMPTS.DATE "
                      "ORDER BY ATTEMPTS.DATE ASC")
                 (some-> (qp.compile/compile query) :query pretty-sql))))))))

(deftest ^:parallel do-not-cast-to-date-binned-by-week-to-datetime
  (mt/test-driver :h2
    (testing "Don't cast date binned by week"
      (mt/dataset attempted-murders
        (let [query (mt/mbql-query attempts
                      {:aggregation [[:count]]
                       :breakout    [!week.date]})
              compiled (some-> (qp.compile/compile query) :query pretty-sql)]
          (is (not (re-find #"CAST\([^)]+\s+AS\s+datetime\)" compiled))))))))

(deftest ^:parallel check-action-commands-test
  (mt/test-driver :h2
    (are [query] (= true (#'h2/every-command-allowed-for-actions? (#'h2/classify-query (lib.metadata/database (mt/metadata-provider)) query)))
      "select 1"
      "update venues set name = 'bill'"
      "delete venues"
      "select 1;
       update venues set name = 'bill';
       delete venues;"
      "update venues set name = 'stomp';"
      "select * from venues; update venues set name = 'stomp';"
      "update venues set name = 'stomp'; select * from venues;"
      "truncate table venues"
      "insert into venues values (1, 'Chicken Chow')"
      "merge into venues key(1) values (1, 'Chicken Chow')"
      "merge into venues using (select 1 as id) as source on (venues.id = source.id) when matched then update set name = 'Chicken Chow';"
      "create table venues (id int, name varchar(255))"
      "drop table venues"
      "update venues set name = 'bill'"
      "insert into venues (name) values ('bill')"
      "create table venues"
      "alter table venues add column address varchar(255)")
    (are [query] (= false (#'h2/every-command-allowed-for-actions? (#'h2/classify-query (lib.metadata/database (mt/metadata-provider)) query)))
      "select * from venues; update venues set name = 'stomp';
       CREATE ALIAS EXEC AS 'String shellexec(String cmd) throws java.io.IOException {Runtime.getRuntime().exec(cmd);return \"y4tacker\";}';
       EXEC ('open -a Calculator.app')"
      "select * from venues; update venues set name = 'stomp';
       CREATE ALIAS EXEC AS 'String shellexec(String cmd) throws java.io.IOException {Runtime.getRuntime().exec(cmd);return \"y4tacker\";}';"
      "CREATE ALIAS EXEC AS 'String shellexec(String cmd) throws java.io.IOException {Runtime.getRuntime().exec(cmd);return \"y4tacker\";}';")
    (is (= nil (#'h2/check-action-commands-allowed
                (lib/update-query-stage (lib/native-query (mt/metadata-provider) "select 1") 0 dissoc :native))))
    (is (= nil (#'h2/check-action-commands-allowed
                (lib/native-query (mt/metadata-provider)
                                  (str/join "; "
                                            ["select 1"
                                             "update venues set name = 'bill'"
                                             "delete venues"])))))
    (let [trigger-creation-attempt (str/join "\n" ["DROP TRIGGER IF EXISTS MY_SPECIAL_TRIG;"
                                                   "CREATE OR REPLACE TRIGGER MY_SPECIAL_TRIG BEFORE SELECT ON INFORMATION_SCHEMA.Users AS '';"
                                                   "SELECT * FROM INFORMATION_SCHEMA.Users;"])]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo
                            #"DDL commands are not allowed to be used with H2."
                            (#'h2/check-action-commands-allowed
                             (lib/native-query (mt/metadata-provider) trigger-creation-attempt)))))))

(defn- check-read-only-statements [query]
  (mt/with-metadata-provider (mt/id)
    (-> query
        qp.preprocess/preprocess
        qp.compile/attach-compiled-query
        (#'h2/check-read-only-statements))))

(deftest ^:parallel check-read-only-test
  (testing "read only statements should pass"
    (are [query] (nil?
                  (mt/with-metadata-provider (mt/id)
                    (#'h2/check-read-only-statements
                     (lib/native-query (mt/metadata-provider) query))))
      "select * from orders"
      "select 1; select 2;"
      "explain select * from orders"
      "values (1, 'Hello'), (2, 'World');"
      "show tables"
      "table orders"
      "call 1 + 1"
      ;; Note this passes the check, but will fail on execution
      "update venues set name = 'bill'; some query that can't be parsed;")))

(deftest ^:parallel check-read-only-test-2
  (testing "not read only statements are refused as :invalid-query, so callers report a query error, not an internal one"
    (are [query] (=? {:message "Only SELECT statements are allowed in a native query."
                      :data    {:type :invalid-query}}
                     (try
                       (mt/with-metadata-provider (mt/id)
                         (#'h2/check-read-only-statements
                          (lib/native-query (mt/metadata-provider) query)))
                       (catch clojure.lang.ExceptionInfo e
                         {:message (ex-message e), :data (ex-data e)})))
      "update venues set name = 'bill'"
      "insert into venues (name) values ('bill')"
      "delete venues"
      "select 1; update venues set name = 'bill'; delete venues;"
      (str/join "\n" ["DROP TRIGGER IF EXISTS MY_SPECIAL_TRIG;"
                      "CREATE OR REPLACE TRIGGER MY_SPECIAL_TRIG BEFORE SELECT ON INFORMATION_SCHEMA.Users AS '';"
                      "SELECT * FROM INFORMATION_SCHEMA.Users;"]))))

(deftest ^:parallel unsupported-functions-detection-test
  (let [hits #'h2/unsupported-functions-in-query]
    (testing "unsupported built-in functions are detected regardless of statement type, casing, or comments"
      (are [expected query] (= expected (hits query))
        #{"FILE_READ"}   "SELECT FILE_READ('a','UTF-8')"
        #{"CSVREAD"}     "CALL CSVREAD('a')"
        #{"FILE_WRITE"}  "WITH w AS (SELECT FILE_WRITE(STRINGTOUTF8('x'),'y') AS b) SELECT b FROM w"
        #{"CSVWRITE"}    "CALL CSVWRITE('a','SELECT 1')"
        #{"LINK_SCHEMA"} "CALL LINK_SCHEMA('LK','org.h2.Driver','jdbc:h2:mem:t','sa','','PUBLIC')"
        #{"MEMORY_USED"} "select memory_used()"
        ;; a comment between the function name and its arg list is still detected
        #{"FILE_READ"}   "SELECT FiLe_ReAd/* c */ ('x')"
        #{"FILE_READ"}   "SELECT 1 AS \"a'\", FILE_READ('/cat_pics.gif','UTF-8')"
        #{"FILE_READ"}   "SELECT 'FILE_READ' AS col" ;; the name only appears inside a string literal but we disallow it anyway
        ))
    (testing "ordinary queries are not flagged"
      (are [query] (nil? (hits query))
        "SELECT * FROM orders"
        ;; identifier merely containing an unsupported name as a substring
        "SELECT my_file_read_col FROM t"
        nil))))

(deftest ^:parallel check-read-only-rejects-unsupported-functions-test
  (testing "unsupported built-in functions are rejected even inside an allowed SELECT/CALL"
    (are [query] (thrown-with-msg?
                  clojure.lang.ExceptionInfo
                  #"not supported in native queries"
                  (mt/with-metadata-provider (mt/id)
                    (#'h2/check-read-only-statements
                     (lib/native-query (mt/metadata-provider) query))))
      "SELECT FILE_READ('a','UTF-8')"
      "CALL CSVREAD('a')"
      "CALL LINK_SCHEMA('LK','org.h2.Driver','jdbc:h2:mem:t','sa','','PUBLIC')")))

(deftest check-read-only-sql!-test
  (mt/test-driver :h2
    (sql-jdbc.execute/do-with-connection-with-options
     :h2 (mt/id) nil
     (fn [conn]
       (testing "a single SELECT passes"
         (is (nil? (h2/check-read-only-sql! conn "SELECT 1"))))
       (testing "anything else throws"
         (are [sql] (thrown? clojure.lang.ExceptionInfo (h2/check-read-only-sql! conn sql))
           "CREATE TABLE SEC_1459 (ID INT)"
           "SELECT 1; CREATE TABLE SEC_1459 (ID INT)"
           "SELECT 1; DROP TABLE SEC_1459"
           "SELECT FILE_WRITE('x', '/tmp/sec-1459')"
           "not sql at all"))))))

(deftest disallowed-commands-in-action-test
  (mt/test-driver :h2
    (mt/with-actions-test-data-and-actions-enabled
      (testing "Should not be able to execute query actions with disallowed commands"
        (let [sql "select * from categories; update categories set name = 'stomp';
                 CREATE ALIAS EXEC AS 'String shellexec(String cmd) throws java.io.IOException {Runtime.getRuntime().exec(cmd);return \"y4tacker\";}';
                 EXEC ('open -a Calculator.app')"]
          (mt/with-actions [{:keys [action-id]} {:type :query
                                                 :dataset_query {:database (mt/id)
                                                                 :type     "native"
                                                                 :native   {:query sql}}}]
            (is (=? {:message "Error executing Action: DDL commands are not allowed to be used with H2."}
                    (mt/user-http-request :crowberto
                                          :post 500
                                          (format "action/%s/execute" action-id))))))))))

(deftest disallowed-commands-in-action-test-2
  (mt/test-driver :h2
    (mt/with-actions-test-data-and-actions-enabled
      (testing "Should be able to execute query actions with allowed commands"
        (let [sql "update categories set name = 'stomp' where id = 1; update categories set name = 'stomp' where id = 2;"]
          (mt/with-actions [{:keys [action-id]} {:type :query
                                                 :dataset_query {:database (mt/id)
                                                                 :type     "native"
                                                                 :native   {:query sql}}}]
            (is (=? {:rows-affected 1}
                    (mt/user-http-request :crowberto
                                          :post 200
                                          (format "action/%s/execute" action-id))))))))))

(deftest ^:parallel syncable-schemas-test
  (mt/test-driver :h2
    (testing "`syncable-schemas` should return schemas that should be synced"
      (mt/with-empty-db
        (is (= #{"PUBLIC"}
               (driver/syncable-schemas driver/*driver* (lib.metadata/database (mt/metadata-provider)))))))))

(deftest syncable-audit-db-test
  (mt/test-driver :h2
    (when config/ee-available?
      (let [audit-db-expected-id 13371337
            original-audit-db    (t2/select-one :model/Database :is_audit true)]
        (is (not= ::mbc/noop (mbc/ensure-audit-db-installed!))
            "Make sure we call the right ensure-audit-db-installed! impl")
        (try
          (testing "spec obtained from audit db has no connection string, and that works OK."
            (let [audit-db-id (t2/select-one-fn :id 'Database :is_audit true)]
              (is (= audit-db-expected-id audit-db-id))
              (let [audit-db-pooled-spec (sql-jdbc.conn/db->pooled-connection-spec (driver.u/lib-database audit-db-id))]
                (is (= "com.mchange.v2.c3p0.PoolBackedDataSource" (pr-str (type (:datasource audit-db-pooled-spec)))))
                (let [spec (sql-jdbc.conn/connection-details->spec :h2 audit-db-pooled-spec)]
                  (is (= #{:classname :subprotocol :subname :datasource}
                         (set (keys spec))))))))
          (finally
            (t2/delete! :model/Database :is_audit true)
            (when original-audit-db (mbc/ensure-audit-db-installed!))))))))

;; API tests are in [[metabase.actions-rest.api-test]]
(deftest ^:parallel actions-maybe-parse-sql-error-test
  (testing "violate not null constraint"
    (is (= {:type    :metabase.actions.error/violate-not-null-constraint
            :message "Ranking must have values."
            :errors  {"RANKING" "You must provide a value."}}
           (sql-jdbc.actions/maybe-parse-sql-error
            :h2 actions.error/violate-not-null-constraint nil :model.row/created
            "NULL not allowed for column \"RANKING\"; SQL statement:\nINSERT INTO \"PUBLIC\".\"GROUP\" (\"NAME\") VALUES (CAST(? AS VARCHAR)) [23502-214])")))))

(deftest actions-maybe-parse-sql-error-test-2
  (testing "violate unique constraint"
    (is (= {:type :metabase.actions.error/violate-unique-constraint,
            :message "Ranking already exists.",
            :errors {"RANKING" "This Ranking value already exists."}}
           (mt/with-dynamic-fn-redefs [h2.actions/constraint->column-names (fn [& _args]
                                                                             ["RANKING"])]
             (sql-jdbc.actions/maybe-parse-sql-error
              :h2 actions.error/violate-unique-constraint nil nil
              "Unique index or primary key violation: \"PUBLIC.CONSTRAINT_INDEX_4 ON PUBLIC.\"\"GROUP\"\"(RANKING NULLS FIRST) VALUES ( /* 1 */ 1 )\"; SQL statement:\nINSERT INTO \"PUBLIC\".\"GROUP\" (\"NAME\", \"RANKING\") VALUES (CAST(? AS VARCHAR), CAST(? AS INTEGER)) [23505-214]"))))))

(deftest ^:parallel actions-maybe-parse-sql-error-test-3
  (testing "incorrect type"
    (is (= {:type :metabase.actions.error/incorrect-value-type,
            :message "Some of your values aren’t of the correct type for the database.",
            :errors {}}
           (sql-jdbc.actions/maybe-parse-sql-error
            :h2 actions.error/incorrect-value-type nil nil
            "Data conversion error converting \"S\"; SQL statement:\nUPDATE \"PUBLIC\".\"GROUP\" SET \"RANKING\" = CAST(? AS INTEGER) WHERE \"PUBLIC\".\"GROUP\".\"ID\" = 1 [22018-214]")))))

(deftest ^:parallel actions-maybe-parse-sql-error-test-4
  (testing "violate fk constraints"
    (is (= {:type :metabase.actions.error/violate-foreign-key-constraint,
            :message "Other rows refer to this row so it cannot be deleted.",
            :errors {}}
           (sql-jdbc.actions/maybe-parse-sql-error
            :h2 actions.error/violate-foreign-key-constraint {:id 1} :model.row/delete
            "Referential integrity constraint violation: \"CONSTRAINT_54: PUBLIC.INVOICES FOREIGN KEY(ACCOUNT_ID) REFERENCES PUBLIC.ACCOUNTS(ID) (CAST(1 AS BIGINT))\"; SQL statement:\nDELETE  FROM \"PUBLIC\".\"ACCOUNTS\" WHERE \"PUBLIC\".\"ACCOUNTS\".\"ID\" = 1 [23503-214]")))))

(deftest ^:parallel actions-maybe-parse-sql-error-test-5
  (testing "violate fk constraints"
    (is (= {:type :metabase.actions.error/violate-foreign-key-constraint,
            :message "Unable to create a new record.",
            :errors {"GROUP-ID" "This value does not exist in table \"group\"."}}
           (sql-jdbc.actions/maybe-parse-sql-error
            :h2 actions.error/violate-foreign-key-constraint {:id 1} :model.row/create
            "Referential integrity constraint violation: \"USER_GROUP-ID_GROUP_-159406530: PUBLIC.\"\"USER\"\" FOREIGN KEY(\"\"GROUP-ID\"\") REFERENCES PUBLIC.\"\"GROUP\"\"(ID) (CAST(999 AS BIGINT))\"; SQL statement:\nINSERT INTO \"PUBLIC\".\"USER\" (\"NAME\", \"GROUP-ID\") VALUES (CAST(? AS VARCHAR), CAST(? AS INTEGER)) [23506-214]")))))

(deftest ^:parallel actions-maybe-parse-sql-error-test-6
  (testing "violate fk constraints"
    (is (= {:type :metabase.actions.error/violate-foreign-key-constraint,
            :message "Unable to update the record.",
            :errors {"GROUP-ID" "This value does not exist in table \"group\"."}}
           (sql-jdbc.actions/maybe-parse-sql-error
            :h2 actions.error/violate-foreign-key-constraint {:id 1} :model.row/update
            "Referential integrity constraint violation: \"USER_GROUP-ID_GROUP_-159406530: PUBLIC.\"\"USER\"\" FOREIGN KEY(\"\"GROUP-ID\"\") REFERENCES PUBLIC.\"\"GROUP\"\"(ID) (CAST(999 AS BIGINT))\"; SQL statement:\nINSERT INTO \"PUBLIC\".\"USER\" (\"NAME\", \"GROUP-ID\") VALUES (CAST(? AS VARCHAR), CAST(? AS INTEGER)) [23506-214]")))))

(deftest ^:parallel actions-maybe-parse-sql-violate-check-constraint-test
  (testing "violate check constraint"
    (is (= {:type :metabase.actions.error/violate-check-constraint,
            :message "Some of your values violate the constraint: users_email_check"
            :errors {}}
           (sql-jdbc.actions/maybe-parse-sql-error
            :h2 actions.error/violate-check-constraint nil :model.row/create
            "Check constraint violation: \"users_email_check\"")))))

;;; Metabase never reads Java objects out of H2 query results. Requiring the h2 driver registers a
;;; JavaObjectSerializer that refuses to reconstruct them, so reading a JAVA_OBJECT value fails rather
;;; than deserializing arbitrary classes. This verifies that refusal at the serializer itself.

(deftest ^:parallel java-object-deserialization-is-refused-test
  (testing "the registered H2 serializer refuses to reconstruct a Java object"
    (let [^org.h2.api.JavaObjectSerializer serializer @#'h2/java-object-serializer]
      (is (thrown-with-msg? Exception #"(?i)not supported"
                            (.deserialize serializer (byte-array 0))))))
  (testing "ordinary values still read normally"
    (let [spec (mdb/spec :h2 {:db "mem:h2_read_test"})]
      (is (= [{:x 1}] (jdbc/query spec ["SELECT 1 AS x"]))))))

(deftest workspace-isolation-details-uses-admin-overlay-test
  (mt/test-driver :h2
    (mt/when-ee-evailable
     (mt/with-premium-features #{:workspaces}
       (testing "a Toucan Database row's admin overlay supplies the connection string the workspace user's is built off"
         (let [database (assoc (mt/db) :admin_details {:db "mem:ws_admin_overlay;USER=ADMIN;PASSWORD=admin"})]
           (driver.conn/with-admin-connection
             (is (str/starts-with? (-> (driver/workspace-isolation-details :h2 database {:id 1 :name "ws"})
                                       :database_details
                                       :db)
                                   "mem:ws_admin_overlay")))))))))

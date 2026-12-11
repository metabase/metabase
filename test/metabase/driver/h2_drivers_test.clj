(ns ^:mb/driver-tests metabase.driver.h2-drivers-test
  "The tests from [[metabase.driver.h2-test]] that exercise database drivers."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.driver.h2-drivers-test]}}}}}}
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.config.core :as config]
   [metabase.core.core :as mbc]
   [metabase.driver :as driver]
   [metabase.driver.connection :as driver.conn]
   [metabase.driver.h2 :as h2]
   [metabase.driver.sql :as driver.sql]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.driver.util :as driver.u]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.query-processor.test :as qp]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(deftest ^:parallel default-schema-test
  (mt/test-driver :h2
    (testing "default"
      (is (= "PUBLIC"
             (driver.sql/default-schema :h2 (lib.metadata/database (mt/metadata-provider))))))
    (testing "schema configured in the JDBC URL"
      (let [details (update (:details (mt/db)) :db str ";SCHEMA=INFORMATION_SCHEMA")]
        (mt/with-temp [:model/Database database {:engine :h2, :details details}]
          (is (= "INFORMATION_SCHEMA"
                 (driver.sql/default-schema :h2 (driver.u/lib-database (:id database))))))))))

(deftest ^:parallel database-error-while-reading-rows-is-invalid-query-test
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

(deftest ^:parallel db-default-timezone-test
  (mt/test-driver :h2
    (is (= (t/zone-id "Z")
           (-> (driver/db-default-timezone :h2 (lib.metadata/database (mt/metadata-provider)))
               t/zone-id
               .normalized)))))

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

(deftest ^:parallel workspace-isolation-details-uses-admin-overlay-test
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

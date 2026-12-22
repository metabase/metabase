(ns metabase.driver.mysql-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.driver.mysql-test]}
                                                            metabase.test.data/run-mbql-query {:namespaces [metabase.driver.mysql-test]}}}}}}
  (:require
   [buddy.core.codecs :as codecs]
   [clojure.java.jdbc :as jdbc]
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [honey.sql :as sql]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase.actions.error :as actions.error]
   [metabase.actions.models :as action]
   [metabase.driver :as driver]
   [metabase.driver.common.table-rows-sample :as table-rows-sample]
   [metabase.driver.mysql :as mysql]
   [metabase.driver.mysql.actions :as mysql.actions]
   [metabase.driver.mysql.ddl :as mysql.ddl]
   [metabase.driver.settings :as driver.settings]
   [metabase.driver.sql :as driver.sql]
   [metabase.driver.sql-jdbc :as driver.sql-jdbc]
   [metabase.driver.sql-jdbc.actions :as sql-jdbc.actions]
   [metabase.driver.sql-jdbc.actions-test :as sql-jdbc.actions-test]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.driver.sql-jdbc.sync :as sql-jdbc.sync]
   [metabase.driver.sql-jdbc.sync.describe-database :as sql-jdbc.describe-database]
   [metabase.driver.sql-jdbc.sync.interface :as sql-jdbc.sync.interface]
   [metabase.driver.sql.query-processor :as sql.qp]
   [metabase.driver.util :as driver.u]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.card :as lib.card]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.test-metadata :as meta]
   [metabase.lib.test-util :as lib.tu]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.query-processor.pipeline :as qp.pipeline]
   ;; binds mock metadata providers via the ambient store, which the code under test reads
   ^{:clj-kondo/ignore [:deprecated-namespace]} [metabase.query-processor.store :as qp.store]
   [metabase.query-processor.string-extracts-test :as string-extracts-test]
   [metabase.query-processor.test :as qp]
   [metabase.sync.analyze.fingerprint :as sync.fingerprint]
   [metabase.sync.core :as sync]
   [metabase.sync.sync-metadata.tables :as sync-tables]
   [metabase.sync.util :as sync-util]
   [metabase.test :as mt]
   [metabase.test.data.interface :as tx]
   [metabase.util :as u]
   [metabase.util.honey-sql-2 :as h2x]
   [metabase.util.log :as log]
   [toucan2.core :as t2])
  (:import
   (java.io File)
   (java.sql Connection DatabaseMetaData PreparedStatement SQLException SQLTimeoutException SQLTransientConnectionException)
   (java.util Properties)
   (org.mariadb.jdbc UrlParser)))

(set! *warn-on-reflection* true)

(deftest ssl-cert-path-must-be-readable-test
  ;; the "Server SSL certificate chain" field takes inline PEM, a `classpath:` resource, or a path to a file on the
  ;; Metabase host -- and a path has to be somewhere `readable-paths` allows
  (mt/with-temp-env-var-value! [mb-readable-paths "/allowed-dir"]
    (let [details {:host "h" :port 3306 :dbname "db" :user "u" :ssl true}
          spec    #(sql-jdbc.conn/connection-details->spec :mysql (merge details %))]
      (testing "a certificate path outside the allowed directories is refused"
        (doseq [cert ["/etc/server-ca.pem" "/allowed-dir/../etc/server-ca.pem"]]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Reading from path is disallowed"
                                (spec {:ssl-cert cert}))
              cert)))
      (testing "inline PEM, a classpath resource, an allowed path, or a certificate SSL does not use, are accepted"
        (doseq [extra [{:ssl-cert "-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----"}
                       {:ssl-cert "classpath:server-ca.pem"}
                       {:ssl-cert "/allowed-dir/server-ca.pem"}
                       {:ssl false :ssl-cert "/etc/server-ca.pem"}]]
          (is (map? (spec extra)) (pr-str extra)))))))

(deftest ssl-cert-url-must-be-readable-test
  ;; the client opens the value as a URL before falling back to a file path, so `file:/etc/x` reads `/etc/x` -- not a
  ;; file named `file:/etc/x` under the working directory, which is allowed here
  (mt/with-temp-env-var-value! [mb-readable-paths (str "/allowed-dir," (System/getProperty "user.dir"))]
    (let [details {:host "h" :port 3306 :dbname "db" :user "u" :ssl true}
          spec    #(sql-jdbc.conn/connection-details->spec :mysql (merge details {:ssl-cert %}))]
      (testing "a URL the client would read from somewhere other than an allowed local file is refused"
        (doseq [cert ["file:/etc/server-ca.pem"
                      "file:///etc/server-ca.pem"
                      "file:/allowed-dir/%2E%2E/etc/server-ca.pem"
                      "file://other-host/allowed-dir/server-ca.pem"
                      "jar:file:/allowed-dir/certs.jar!/server-ca.pem"
                      "http://example.com/server-ca.pem"]]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Reading from path is disallowed"
                                (spec cert))
              cert)))
      (testing "a file URL for an allowed path is accepted"
        (doseq [cert ["file:/allowed-dir/server-ca.pem"
                      "file:///allowed-dir/server-ca.pem"
                      "file://localhost/allowed-dir/server-ca.pem"]]
          (is (map? (spec cert)) cert)))))
  (testing "any URL is accepted when every path is readable"
    (mt/with-temp-env-var-value! [mb-readable-paths "/"]
      (is (map? (sql-jdbc.conn/connection-details->spec
                 :mysql
                 {:host "h" :port 3306 :dbname "db" :user "u" :ssl true :ssl-cert "http://example.com/server-ca.pem"}))))))

(deftest ssl-cert-url-host-is-a-connection-parameter-host-test
  ;; a URL in the certificate field is fetched by the client, so the host it names is one the connection reaches and
  ;; has to pass the network policy like any other. Every path is readable here, which is the self-hosted default,
  ;; so the readable-paths check does not refuse the URL first.
  (mt/with-temp-env-var-value! [mb-readable-paths "/"]
    (let [details {:host "h" :port 3306 :dbname "db" :user "u" :ssl true}
          hosts   #(set (driver/connection-parameter-hosts :mysql (merge details %)))]
      (testing "the certificate field"
        (is (contains? (hosts {:ssl-cert "http://10.0.0.1/server-ca.pem"}) "10.0.0.1"))
        (is (contains? (hosts {:ssl-cert "file://10.0.0.2/server-ca.pem"}) "10.0.0.2")))
      (testing "serverSslCert in the additional options"
        ;; a name rather than an address: an undeclared parameter of the connection string is only read for an address
        (is (contains? (hosts {:additional-options "serverSslCert=http://certs.example/server-ca.pem"})
                       "certs.example"))))))

(deftest default-schema-test
  (mt/test-driver :mysql
    (is (nil? (driver.sql/default-schema :mysql (lib.metadata/database (mt/metadata-provider)))))))

(use-fixtures :each (fn [thunk]
                      ;; 1. If sync fails when loading a test dataset, don't swallow the error; throw an Exception so we
                      ;;    can debug it. This is much less confusing when trying to fix broken tests.
                      ;;
                      ;; 2. Make sure we're in Honey SQL 2 mode for all the little SQL snippets we're compiling in these
                      ;;    tests.
                      (binding [sync-util/*log-exceptions-and-continue?* false]
                        (mt/with-test-user :rasta (thunk)))))

(deftest ^:parallel inline-value-string-test
  (testing "inlined strings use a representation that is independent of the session's backslash-escaping mode"
    (let [expected (fn [^String s]
                     (format "_utf8mb4 X'%s'" (codecs/bytes->hex (.getBytes s "UTF-8"))))]
      (are [s] (= (expected s) (sql.qp/inline-value :mysql s))
        "Tito's Tacos"
        "back\\slash"
        "a\\' OR 1 = 1 --"
        ""
        "\u00e9\ud83c\udf63")))
  (testing "compiling a query with inline parameters"
    (binding [driver/*compile-with-inline-parameters* true]
      (is (= ["SELECT * FROM `venues` WHERE `venues`.`name` = _utf8mb4 X'615c27204f522031203d2031202d2d'"]
             (sql.qp/format-honeysql :mysql {:select [:*]
                                             :from   [[:venues]]
                                             :where  [:= :venues/name "a\\' OR 1 = 1 --"]}))))))

(deftest all-zero-dates-test
  (mt/test-driver :mysql
    (testing (str "MySQL allows 0000-00-00 dates, but JDBC does not; make sure that MySQL is converting them to NULL "
                  "when returning them like we asked")
      (tx/drop-if-exists-and-create-db! driver/*driver* "all_zero_dates")
      ;; Create Table & add data
      (let [details (tx/dbdef->connection-details :mysql :db {:database-name "all_zero_dates"})
            spec    (-> (sql-jdbc.conn/connection-details->spec :mysql details)
                        ;; allow inserting dates where value is '0000-00-00' -- this is disallowed by default on newer
                        ;; versions of MySQL, but we still want to test that we can handle it correctly for older ones
                        (assoc :sessionVariables "sql_mode='ALLOW_INVALID_DATES'"))]
        (doseq [sql ["CREATE TABLE `exciting-moments-in-history` (`id` integer, `moment` timestamp);"
                     "INSERT INTO `exciting-moments-in-history` (`id`, `moment`) VALUES (1, '0000-00-00');"]]
          (jdbc/execute! spec [sql]))
        ;; create & sync MB DB
        (mt/with-temp [:model/Database database {:engine "mysql", :details details}]
          (sync/sync-database! (:id database))
          (mt/with-db database
            ;; run the query
            (is (= [[1 nil]]
                   (mt/rows
                    (mt/run-mbql-query exciting-moments-in-history))))))))))

(deftest sync-fks-test
  (testing "Make sure we sync table FKs correctly for MySQL (#28060)"
    (mt/test-driver :mysql
      (tx/drop-if-exists-and-create-db! driver/*driver* "test_28060")
      (let [details (tx/dbdef->connection-details :mysql :db {:database-name "test_28060"})
            spec    (sql-jdbc.conn/connection-details->spec :mysql details)]
        ;; according to #28060 this synced incorrectly (nil column and table names) and triggered an exception; this
        ;; test is to prove that the issue is fixed
        (doseq [lines [["CREATE TABLE IF NOT EXISTS foo ("
                        "    id BIGINT(20) UNSIGNED,"
                        "    PRIMARY KEY (id)"
                        ");"]
                       ["CREATE TABLE IF NOT EXISTS bar ("
                        "    id BIGINT(20) UNSIGNED,"
                        "    foo_id BIGINT(20) UNSIGNED,"
                        "    FOREIGN KEY (foo_id) REFERENCES foo(id)"
                        ");"]]
                :let  [sql (str/join "\n" lines)]]
          (jdbc/execute! spec [sql]))
        (mt/with-temp [:model/Database database {:engine "mysql", :details details}]
          (sync/sync-database! (:id database))
          (is (= [{:pk-table-schema nil
                   :pk-table-name   "foo"
                   :pk-column-name  "id"
                   :fk-table-schema nil
                   :fk-table-name   "bar"
                   :fk-column-name  "foo_id"}]
                 (into []
                       (driver/describe-fks driver/*driver*
                                            (driver.u/ensure-lib-database (lib-be/instance->metadata database :metadata/database))
                                            {:table-names #{"foo" "bar"}})))))))))

(deftest multiple-schema-test
  (testing "Make sure that we filter databases (schema) with :db or :dbname (#50072)"
    (mt/test-driver :mysql
      (tx/drop-if-exists-and-create-db! driver/*driver* "dbone")
      (tx/drop-if-exists-and-create-db! driver/*driver* "dbtwo")
      (doseq [dbname ["dbone" "dbtwo"]
              :let [details (tx/dbdef->connection-details :mysql :db {:database-name dbname})
                    spec    (sql-jdbc.conn/connection-details->spec :mysql details)]]
        (jdbc/execute! spec [(format "CREATE TABLE same_table_name (%s_a integer, %s_b integer, %s_c integer);" dbname dbname dbname)]))
      (doseq [details [(tx/dbdef->connection-details :mysql :db {:database-name "dbone"})
                       (set/rename-keys (tx/dbdef->connection-details :mysql :db {:database-name "dbone"}) {:db :dbname})]]
        (mt/with-temp [:model/Database database {:engine "mysql", :details details}]
          (sync/sync-database! (:id database))
          (is (= #{"dbone_a" "dbone_b" "dbone_c"}
                 (into #{} (map :name) (driver/describe-fields :mysql (driver.u/ensure-lib-database database))))))))))

(deftest ^:parallel hour-bucketing-time-without-database-type-test
  (testing (str "Hour bucketing on a TIME-typed expression without `:database-type` (as happens for "
                "fields referenced by name from a source query, #75193) should use the TIME-only format "
                "string and not produce a DATETIME-with-date format")
    (let [expr (h2x/with-type-info :test_col {:effective-type :type/Time})]
      (is (= ["STR_TO_DATE(DATE_FORMAT(CAST(`test_col` AS datetime), '%H'), '%H')"]
             (sql.qp/format-honeysql :mysql (sql.qp/date :mysql :hour expr)))))))

(deftest date-test
  ;; make sure stuff at least compiles. Even if the result probably isn't as concise as it could be.
  ;; See [[metabase.query-processor.date-time-zone-functions-test/extract-week-tests]] for something that tests
  ;; that this actually returns correct results.
  (testing :week-of-year-instance
    (doseq [[start-of-week expected] {:sunday
                                      [["CAST("
                                        "  1 + CEIL("
                                        "    ("
                                        "      DAYOFYEAR(weeks.d) - (8 - DAYOFWEEK(MAKEDATE(YEAR(weeks.d), 1)))"
                                        "    ) / 7.0"
                                        "  ) AS signed"
                                        ")"]]

                                      :tuesday
                                      [["CAST("
                                        "  1 + CEIL("
                                        "    ("
                                        "      ("
                                        "        DAYOFYEAR(weeks.d) - ("
                                        "          8 - (((DAYOFWEEK(MAKEDATE(YEAR(weeks.d), 1)) + 4) % 7) + 1)"
                                        "        )"
                                        "      ) / 7.0"
                                        "    )"
                                        "  ) AS signed"
                                        ")"]]}]
      (mt/with-temporary-setting-values [start-of-week start-of-week]
        (let [honey-sql (sql.qp/date :mysql
                                     :week-of-year-instance
                                     (h2x/with-database-type-info (h2x/identifier :field "weeks" "d") "date"))]
          (testing (format "\nHoney SQL =\n%s" (u/pprint-to-str honey-sql))
            (is (= expected
                   (some-> (sql/format-expr honey-sql)
                           vec
                           (update 0 #(str/split-lines (driver/prettify-native-form :mysql %))))))))))))

;; Test how TINYINT(1) columns are interpreted. By default, they should be interpreted as integers, but with the
;; correct additional options, we should be able to change that -- see
;; https://github.com/metabase/metabase/issues/3506
(tx/defdataset tiny-int-ones
  [["number-of-cans"
    [{:field-name "thing",          :base-type :type/Text}
     {:field-name "number-of-cans", :base-type {:native "tinyint(1)"}, :effective-type :type/Integer}]
    [["Six Pack"              6]
     ["Toucan"                2]
     ["Empty Vending Machine" 0]]]])

(defn db->fields
  "Given a DB return its fields as a set."
  [db]
  (let [table-ids (t2/select-pks-set :model/Table :db_id (u/the-id db))]
    (set (map (partial into {}) (t2/select [:model/Field :name :base_type :semantic_type] :table_id [:in table-ids])))))

(deftest tiny-int-1-test
  (mt/test-driver :mysql
    (mt/dataset tiny-int-ones
      ;; trigger a full sync on this database so fields are categorized correctly
      (sync/sync-database! (mt/id))
      (testing "By default TINYINT(1) should be a boolean"
        (is (= #{{:name "number-of-cans", :base_type :type/Boolean, :semantic_type nil}
                 {:name "id", :base_type :type/Integer, :semantic_type :type/PK}
                 {:name "thing", :base_type :type/Text, :semantic_type :type/Category}}
               (db->fields (mt/db)))))
      (testing "if someone says specifies `tinyInt1isBit=false`, it should come back as a number instead"
        (mt/with-temp [:model/Database db {:engine  "mysql"
                                           :details (assoc (:details (mt/db))
                                                           :additional-options "tinyInt1isBit=false")}]
          (sync/sync-database! (:id db))
          (is (= #{{:name "number-of-cans", :base_type :type/Integer, :semantic_type :type/Quantity}
                   {:name "id", :base_type :type/Integer, :semantic_type :type/PK}
                   {:name "thing", :base_type :type/Text, :semantic_type :type/Category}}
                 (db->fields db))))))))

(deftest tinyint-1-model-filter-test
  (mt/test-driver :mysql
    (mt/dataset tiny-int-ones
      ;; trigger a full sync on this database so fields are categorized correctly
      (sync/sync-database! (mt/id))
      (testing "Can filter on TINYINT(1) boolean columns in models (metabase#65826)"
        (let [mp (as-> (mt/metadata-provider) $mp
                   (lib.tu/mock-metadata-provider $mp {:cards
                                                       [{:id              1
                                                         :name            "Test Model"
                                                         :database-id     (mt/id)
                                                         :type :model
                                                         :dataset-query   (lib/query $mp (lib.metadata/table $mp (mt/id :number-of-cans)))}]}))
              field-metadata (lib.card/saved-question-metadata mp 1)
              boolean-col    (m/find-first #(= (:name %) "number-of-cans")
                                           field-metadata)]
          (testing "Model has boolean metadata"
            (is (= :type/Boolean (:base-type boolean-col))))
          (testing "Can query model with boolean filter"
            (let [query (as-> (lib/query mp (lib.metadata/card mp 1)) $q
                          (lib/filter $q (lib/= (m/find-first #(= (:name %) "number-of-cans") (lib/fieldable-columns $q))
                                                true)))]
              (is (some? (mt/rows (qp/process-query query)))))))))))

(tx/defdataset year-db
  [["years"
    [{:field-name "year_column", :base-type {:native "YEAR"}, :effective-type :type/Date}]
    [[2001] [2002] [1999]]]])

(deftest year-test
  (mt/test-driver :mysql
    (mt/dataset year-db
      (testing "By default YEAR"
        (is (= #{{:name "year_column", :base_type :type/Integer, :semantic_type nil}
                 {:name "id", :base_type :type/Integer, :semantic_type :type/PK}}
               (db->fields (mt/db)))))
      (let [table  (t2/select-one :model/Table :db_id (u/id (mt/db)))
            fields (t2/select :model/Field :table_id (u/id table) :name "year_column")]
        (testing "Can select from this table"
          (is (= [[2001] [2002] [1999]]
                 (table-rows-sample/table-rows-sample table fields (constantly conj)))))
        (testing "We can fingerprint this table"
          (is (= 1
                 (:updated-fingerprints (#'sync.fingerprint/fingerprint-fields! table fields)))))))))

(deftest db-default-timezone-test
  (mt/test-driver :mysql
    (let [timezone (fn [result-row]
                     (let [db (mt/db)]
                       (with-redefs [jdbc/query (let [orig jdbc/query]
                                                  (fn [spec sql-args & options]
                                                    (if (and (string? sql-args)
                                                             (str/includes? sql-args "GLOBAL.time_zone"))
                                                      [result-row]
                                                      (apply orig spec sql-args options))))]
                         (driver/db-default-timezone driver/*driver* (driver.u/ensure-lib-database db)))))]
      (testing "Should use global timezone by default"
        (is (= "US/Pacific"
               (timezone {:global_tz "US/Pacific", :system_tz "UTC"}))))
      (testing "If global timezone is 'SYSTEM', should use system timezone"
        (is (= "UTC"
               (timezone {:global_tz "SYSTEM", :system_tz "UTC"}))))
      (testing "Should fall back to returning `offset` if global/system aren't present"
        (is (= "+00:00"
               (timezone {:offset "00:00"}))))
      (testing "If global timezone is invalid, should fall back to offset"
        (is (= "-08:00"
               (timezone {:global_tz "PDT", :system_tz "PDT", :offset "-08:00"}))))
      (testing "Should add a `+` if needed to offset"
        (is (= "+00:00"
               (timezone {:global_tz "PDT", :system_tz "UTC", :offset "00:00"})))))
    (testing "real timezone query doesn't fail"
      (is (nil? (try
                  (driver/db-default-timezone driver/*driver* (lib.metadata/database (mt/metadata-provider)))
                  nil
                  (catch Throwable e
                    e)))))))

(deftest timezone-date-formatting-test
  (mt/test-driver :mysql
    ;; Most of our tests either deal in UTC (offset 00:00) or America/Los_Angeles timezones (-07:00/-08:00). When dealing
    ;; with dates, we will often truncate the timestamp to a date. When we only test with negative timezone offsets, in
    ;; combination with this truncation, means we could have a bug and it's hidden by this negative-only offset. As an
    ;; example, if we have a datetime like 2018-08-17 00:00:00-08:00, converting to UTC this becomes 2018-08-17
    ;; 08:00:00+00:00, which when truncated is still 2018-08-17. That same scenario in Hong Kong is 2018-08-17
    ;; 00:00:00+08:00, which then becomes 2018-08-16 16:00:00+00:00 when converted to UTC, which will truncate to
    ;; 2018-08-16, instead of 2018-08-17
    (mt/with-system-timezone-id! "Asia/Hong_Kong"
      (letfn [(run-query-with-report-timezone [report-timezone]
                (mt/with-temporary-setting-values [report-timezone report-timezone]
                  (mt/first-row
                   (qp/process-query
                    {:database   (mt/id)
                     :type       :native
                     :settings   {:report-timezone "UTC"}
                     :native     {:query         "SELECT cast({{date}} as date)"
                                  :template-tags {:date {:name "date" :display_name "Date" :type "date"}}}
                     :parameters [{:type "date/single" :target ["variable" ["template-tag" "date"]] :value "2018-04-18"}]}))))]
        (testing "date formatting when system-timezone == report-timezone"
          (is (= ["2018-04-18T00:00:00+08:00"]
                 (run-query-with-report-timezone "Asia/Hong_Kong"))))
        ;; [August, 2018]
        ;; This tests a similar scenario, but one in which the JVM timezone is in Hong Kong, but the report timezone
        ;; is in Los Angeles. The Joda Time date parsing functions for the most part default to UTC. Our tests all run
        ;; with a UTC JVM timezone. This test catches a bug where we are incorrectly assuming a date is in UTC when
        ;; the JVM timezone is different.
        ;;
        ;; The original bug can be found here: https://github.com/metabase/metabase/issues/8262. The MySQL driver code
        ;; was parsing the date using Joda Time's date parser, which is in UTC. The MySQL driver code was assuming
        ;; that date was in the system timezone rather than UTC which caused an incorrect conversion and with the
        ;; trucation, let to it being off by a day.
        ;;
        ;; [April, 2024]
        ;; We no longer use Joda Time at all (this logic has been pulled out to qp.timezone, and uses java-time), but
        ;; are keeping the test in place since it's still a legitimate case.
        (testing "date formatting when system-timezone != report-timezone"
          (is (= ["2018-04-18T00:00:00-07:00"]
                 (run-query-with-report-timezone "America/Los_Angeles"))))))))

(def ^:private sample-connection-details
  {:db "my_db", :host "localhost", :port "3306", :user "cam", :password "bad-password"})

(deftest ^:parallel connection-spec-test
  (testing "Do `:ssl` connection details give us the connection spec we'd expect?"
    (is (=? {:useSSL true, :serverSslCert "sslCert"}
            (sql-jdbc.conn/connection-details->spec :mysql (assoc sample-connection-details :ssl      true
                                                                  :ssl-cert "sslCert"))))))

(deftest ^:parallel connection-spec-test-2
  (testing "what about non-SSL connections?"
    (is (=? {:useSSL false}
            (sql-jdbc.conn/connection-details->spec :mysql sample-connection-details)))))

(deftest ^:parallel connection-spec-test-3
  (testing "Connections that are `:ssl false` but with `useSSL` in the additional options should be treated as SSL (see #9629)"
    (is (=? {:useSSL true, :subname "//localhost:3306/my_db?useSSL=true&trustServerCertificate=true&allowLocalInfile=false"}
            (sql-jdbc.conn/connection-details->spec :mysql
                                                    (assoc sample-connection-details
                                                           :ssl false
                                                           :additional-options "useSSL=true&trustServerCertificate=true"))))))

(deftest ^:parallel connection-spec-test-4
  (testing "A program_name specified in additional-options is not overwritten by us"
    (let [conn-attrs "connectionAttributes=program_name:my_custom_value"]
      (is (=? {:subname (str "//localhost:3306/my_db?" conn-attrs "&allowLocalInfile=false")
               :useSSL false
               ;; because program_name was in additional-options, we shouldn't use emit :connectionAttributes
               :connectionAttributes (symbol "nil #_\"key is not present.\"")}
              (sql-jdbc.conn/connection-details->spec
               :mysql
               (assoc sample-connection-details :additional-options conn-attrs)))))))

(defn- spec->allow-local-infile?
  "Whether the MariaDB JDBC driver would let a server ask `spec`'s connection to read a file off the Metabase host.
  Asks the driver's own URL parser rather than eyeballing the connection string, because URL parameters and connection
  `Properties` do not carry equal weight and the last duplicate URL parameter wins."
  [{:keys [subprotocol subname] :as spec}]
  (let [props (Properties.)]
    (doseq [[k v] (dissoc spec :classname :subprotocol :subname)]
      (.setProperty props (name k) (str v)))
    (.-allowLocalInfile (.getOptions (UrlParser/parse (str "jdbc:" subprotocol ":" subname) props)))))

(deftest ^:parallel local-infile-always-disabled-test
  (testing "connections never honor `LOAD DATA LOCAL INFILE`"
    (are [additional-options] (false? (spec->allow-local-infile?
                                       (sql-jdbc.conn/connection-details->spec
                                        :mysql
                                        (cond-> sample-connection-details
                                          additional-options (assoc :additional-options additional-options)))))
      nil
      "allowLocalInfile=true"
      "useSSL=true&allowLocalInfile=true"
      ;; the driver lets a later duplicate win, so ours has to be appended after whatever the user wrote
      "allowLocalInfile=false&allowLocalInfile=true")))

(deftest ^:parallel validate-db-details-rejects-dangerous-additional-options-test
  (testing "MySQL inherits the shared SQL-JDBC denylist: socketFactory et al. are rejected"
    (doseq [opt ["socketFactory=evil.SocketFactory"
                 "sslfactory=evil.Factory"
                 "hostnameverifier=evil.Verifier"
                 ;; the driver's own denylist still applies too
                 "autoDeserialize=true"
                 "allowLoadLocalInfile=true"]]
      (testing opt
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"dangerous"
             (driver/validate-db-details! :mysql {:additional-options opt}))))))
  (testing "...and so is the same property sent as a detail key, which the spec passes to the client too"
    (doseq [details [{:host "h" :autoDeserialize true}
                     {:host "h" :allowLoadLocalInfile true}
                     {:host "h" :socketFactory "evil.SocketFactory"}]]
      (testing (pr-str details)
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"dangerous"
             (driver/validate-db-details! :mysql details))))))
  (testing "benign additional options are still allowed"
    (doseq [opt [nil "tinyInt1isBit=false" "useSSL=true&trustServerCertificate=true"]]
      (is (nil? (driver/validate-db-details! :mysql {:additional-options opt}))))))

(deftest ^:synchronized local-infile-blocked-for-write-queries-test
  (mt/test-driver :mysql
    (testing "a write query cannot make the driver read a file off the Metabase host"
      ;; Write queries — query actions, transforms — reach the database without the `-- Metabase::` remark that native
      ;; queries carry, and that remark was the only thing keeping the driver from treating user SQL as a local-infile
      ;; request. The connection now refuses local infile outright, so the remark no longer matters.
      (let [spec      (sql-jdbc.conn/connection-details->spec driver/*driver* (:details (mt/db)))
            temp-file (File/createTempFile "local-infile" ".txt")]
        (try
          (spit temp-file "secret-from-the-metabase-host\n")
          (jdbc/execute! spec "DROP TABLE IF EXISTS local_infile_loot")
          (jdbc/execute! spec "CREATE TABLE local_infile_loot (line TEXT)")
          (let [query (lib/native-query
                       (mt/metadata-provider)
                       (format "LOAD DATA LOCAL INFILE '%s' INTO TABLE local_infile_loot"
                               (.getAbsolutePath temp-file)))]
            ;; TODO (Cam 2026-11-16) change this to `thrown-with-msg?` so we make sure we're actually failing for
            ;; the reasons we expect and not just a schema error or something dumb
            (is (thrown?
                 clojure.lang.ExceptionInfo
                 (driver/execute-write-query! driver/*driver* query))))
          (is (= [] (jdbc/query spec "SELECT * FROM local_infile_loot"))
              "nothing from the Metabase host made it into the warehouse")
          (finally
            (jdbc/execute! spec "DROP TABLE IF EXISTS local_infile_loot")
            (.delete temp-file)))))))

(deftest ^:parallel local-infile-enabled-for-uploads-test
  (testing "the dedicated connection uploads bulk-load through is the one exception"
    (is (true? (spec->allow-local-infile?
                (#'mysql/set-local-infile
                 (sql-jdbc.conn/connection-details->spec
                  :mysql
                  (assoc sample-connection-details :additional-options "allowLocalInfile=false"))
                 true))))))

(deftest read-timediffs-test
  (mt/test-driver :mysql
    (testing "Make sure negative result of *diff() functions don't cause Exceptions (#10983)"
      (binding [sync-util/*log-exceptions-and-continue?* true]
        (doseq [{:keys [interval expected message]}
                [{:interval "-1 HOUR"
                  :expected "-01:00:00"
                  :message  "Negative durations should come back as Strings"}
                 {:interval "25 HOUR"
                  :expected "25:00:00"
                  :message  "Durations outside the valid range of `LocalTime` should come back as Strings"}
                 {:interval "1 HOUR"
                  :expected #t "01:00:00"
                  :message  "A `timediff()` result within the valid range should still come back as a `LocalTime`"}]]
          (testing (str "\n" interval "\n" message)
            (is (= [expected]
                   (mt/first-row
                    (qp/process-query
                     (assoc (mt/native-query
                             {:query (format "SELECT timediff(current_timestamp + INTERVAL %s, current_timestamp)" interval)})
                            ;; disable the middleware that normally converts `LocalTime` to `Strings` so we can verify
                            ;; our driver is actually doing the right thing
                            :middleware {:format-rows? false})))))))))))

(defn- table-fingerprint
  [{:keys [fields name]}]
  {:name   name
   :fields (map #(select-keys % [:name :base_type]) fields)})

(deftest system-versioned-tables-test
  (mt/test-driver :mysql
    (testing "system versioned tables appear during a sync"
      (tx/drop-if-exists-and-create-db! driver/*driver* "versioned_tables")
      ;; Create Table & add data
      (let [details (tx/dbdef->connection-details :mysql :db {:database-name "versioned_tables"})
            spec    (sql-jdbc.conn/connection-details->spec :mysql details)
            compat  (try
                      (doseq [sql ["CREATE TABLE IF NOT EXISTS src1 (id INTEGER, t TEXT);"
                                   "CREATE TABLE IF NOT EXISTS src2 (id INTEGER, t TEXT);"
                                   "ALTER TABLE src2 ADD SYSTEM VERSIONING;"
                                   "INSERT INTO src1 VALUES (1, '2020-03-01 12:20:35');"
                                   "INSERT INTO src2 VALUES (1, '2020-03-01 12:20:35');"]]
                        (jdbc/execute! spec [sql]))
                      true
                      (catch java.sql.SQLSyntaxErrorException se
                        ;; if an error is received with SYSTEM VERSIONING mentioned, the version
                        ;; of mysql or mariadb being tested against does not support system versioning,
                        ;; so do not continue
                        (if (re-matches #".*VERSIONING'.*" (.getMessage se))
                          false
                          (throw se))))]
        (when compat
          (mt/with-temp [:model/Database database {:engine "mysql", :details details}]
            (sync/sync-database! (:id database))
            (is (= [{:name   "src1"
                     :fields [{:name      "id"
                               :base_type :type/Integer}
                              {:name      "t"
                               :base_type :type/Text}]}
                    {:name   "src2"
                     :fields [{:name      "id"
                               :base_type :type/Integer}
                              {:name      "t"
                               :base_type :type/Text}]}]
                   (->> (t2/hydrate (t2/select :model/Table :db_id (:id database) {:order-by [:name]}) :fields)
                        (map table-fingerprint))))))))))

(defn- create-enums-table! [db]
  (let [spec (sql-jdbc.conn/connection-details->spec :mysql (:details db))]
    (doseq [sql ["CREATE TABLE birds (name VARCHAR(50) PRIMARY KEY, bird_type ENUM('toucan', 'pigeon', 'turkey'));"
                 "INSERT INTO birds (name, bird_type) VALUES ('Rasta', 'toucan');"]]
      (jdbc/execute! spec sql))))

(deftest enums-test
  (mt/test-driver :mysql
    (mt/with-empty-db
      (create-enums-table! (mt/db))
      (sync/sync-database! (mt/id))
      (testing "ENUM columns are synced with the correct base and semantic types"
        (is (=? {:base_type     :type/MySQLEnum
                 :semantic_type :type/Category}
                (t2/select-one :model/Field :name "bird_type"))))
      (testing "string functions work on ENUM fields"
        (let [query (mt/mbql-query birds
                      {:expressions {"typ" [:replace $bird_type "ou" "hree"]}})]
          (mt/with-native-query-testing-context query
            (is (= [["Rasta" "toucan" "threecan"]]
                   (mt/rows (qp/process-query query))))))))))

(deftest enums-actions-test
  (mt/test-driver :mysql
    (testing "actions with enums"
      (mt/with-empty-db
        (create-enums-table! (mt/db))
        (sync/sync-database! (mt/id))
        (mt/with-actions-enabled
          (mt/with-actions [model {:type          :model
                                   :dataset_query (mt/mbql-query birds)}
                            {action-id :action-id} {:type :implicit
                                                    :kind "row/create"}]
            (testing "Enum fields are a valid implicit parameter target"
              (let [columns        (->> model :result_metadata (map :name) set)
                    action-targets (->> (action/select-action :id action-id)
                                        :parameters
                                        (map :id)
                                        set)]
                (is (= columns action-targets))))
            (testing "Can create new records with an enum value"
              (is (= {:created-row {:name "Lucky", :bird_type "pigeon"}}
                     (mt/user-http-request :crowberto
                                           :post 200
                                           (format "action/%s/execute" action-id)
                                           {:parameters {"name" "Lucky", "bird_type" "pigeon"}}))))))))))

(deftest group-on-time-column-test
  (mt/test-driver :mysql
    (testing "can group on TIME columns (#12846)"
      (mt/with-temporary-setting-values [report-timezone "UTC"]
        (mt/dataset attempted-murders
          (testing "by minute"
            (let [query (mt/mbql-query attempts
                          {:breakout [!minute.time]
                           :order-by [[:asc !minute.time]]
                           :limit    3})]
              (mt/with-native-query-testing-context query
                (is (= [["00:14:00Z"]
                        ["00:23:00Z"]
                        ["00:35:00Z"]]
                       (mt/rows (qp/process-query query)))))))
          (testing "by hour"
            (let [query (mt/mbql-query attempts
                          {:breakout [!hour.time]
                           :order-by [[:desc !hour.time]]
                           :limit    3})]
              (mt/with-native-query-testing-context query
                (is (= [["23:00:00Z"]
                        ["20:00:00Z"]
                        ["19:00:00Z"]]
                       (mt/rows (qp/process-query query))))))))))))

(defn- pretty-sql [s]
  (str/replace s #"`" ""))

(deftest ^:parallel do-not-cast-to-date-if-column-is-already-a-date-test
  (testing "Don't wrap Field in date() if it's already a DATE (#11502)"
    (mt/test-driver :mysql
      (mt/dataset attempted-murders
        (let [query (mt/mbql-query attempts
                      {:aggregation [[:count]]
                       :breakout    [!day.date]})]
          (is (= (str "SELECT attempts.date AS date, COUNT(*) AS count "
                      "FROM attempts "
                      "GROUP BY attempts.date "
                      "ORDER BY attempts.date ASC")
                 (some-> (qp.compile/compile query) :query pretty-sql))))))
    (testing "trunc-with-format should not cast a field if it is already a DATETIME"
      (is (= ["SELECT STR_TO_DATE(DATE_FORMAT(CAST(`field` AS datetime), '%Y'), '%Y')"]
             (sql.qp/format-honeysql :mysql {:select [[(#'mysql/trunc-with-format "%Y" :field)]]})))
      (is (= ["SELECT STR_TO_DATE(DATE_FORMAT(`field`, '%Y'), '%Y')"]
             (sql.qp/format-honeysql :mysql {:select [[(#'mysql/trunc-with-format
                                                        "%Y"
                                                        (h2x/with-database-type-info :field "datetime"))]]}))))))

(deftest mysql-connect-with-ssl-and-pem-cert-test
  (mt/test-driver :mysql
    (if (System/getenv "MB_MYSQL_SSL_TEST_SSL_CERT")
      (testing "MySQL with SSL connectivity using PEM certificate"
        (mt/with-env-keys-renamed-by #(str/replace-first % "mb-mysql-ssl-test" "mb-mysql-test")
          (string-extracts-test/test-breakout)))
      (log/info (u/format-color 'yellow
                                "Skipping %s because %s env var is not set"
                                "mysql-connect-with-ssl-and-pem-cert-test"
                                "MB_MYSQL_SSL_TEST_SSL_CERT")))))

(deftest ^:parallel json-query-test
  (let [boop-identifier (h2x/identifier :field "boop" "bleh -> meh")]
    (testing "Transforming MBQL query with JSON in it to mysql query works"
      (let [boop-field {:nfc-path [:bleh :meh] :database-type "bigint"}]
        (is (= ["CONVERT(JSON_UNQUOTE(JSON_EXTRACT(`boop`.`bleh`, ?)), UNSIGNED)" "$.\"meh\""]
               (sql.qp/format-honeysql :mysql (sql.qp/json-query :mysql boop-identifier boop-field))))))
    (testing "What if types are weird and we have lists"
      (let [weird-field {:nfc-path [:bleh "meh" :foobar 1234] :database-type "bigint"}]
        (is (= ["CONVERT(JSON_UNQUOTE(JSON_EXTRACT(`boop`.`bleh`, ?)), UNSIGNED)" "$.\"meh\".\"foobar\".\"1234\""]
               (sql.qp/format-honeysql :mysql (sql.qp/json-query :mysql boop-identifier weird-field))))))
    (testing "Doesn't complain when field is boolean"
      (let [boolean-boop-field {:database-type "boolean" :nfc-path [:bleh "boop" :foobar 1234]}]
        (is (= ["JSON_UNQUOTE(JSON_EXTRACT(`boop`.`bleh`, ?))" "$.\"boop\".\"foobar\".\"1234\""]
               (sql.qp/format-honeysql :mysql (sql.qp/json-query :mysql boop-identifier boolean-boop-field))))))
    (testing "a database-type that isn't a plain type name is rejected instead of spliced raw into CONVERT"
      (let [evil-field {:database-type "signed); select 1 --" :nfc-path [:bleh :meh]}]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo
                              #"Invalid database type for MySQL CONVERT"
                              (sql.qp/json-query :mysql boop-identifier evil-field)))))))

(deftest ^:parallel json-query-timestamp-version-test
  (testing "JSON datetimes are parsed with REGEXP_REPLACE only on MySQL versions that have it"
    (let [identifier (h2x/identifier :field "boop" "bleh -> meh")
          field      {:nfc-path [:bleh :meh] :database-type "timestamp"}
          sql-for    (fn [semantic-version]
                       (qp.store/with-metadata-provider (lib.tu/mock-metadata-provider
                                                         {:database {:id           1
                                                                     :engine       :mysql
                                                                     :dbms-version {:flavor           "MySQL"
                                                                                    :semantic-version semantic-version}}})
                         (first (sql.qp/format-honeysql :mysql (sql.qp/json-query :mysql identifier field)))))]
      (is (str/includes? (sql-for [5 7 44]) "STR_TO_DATE("))
      (is (not (str/includes? (sql-for [5 7 44]) "REGEXP_REPLACE(")))
      (is (str/includes? (sql-for [8 4 0]) "REGEXP_REPLACE(")))))

(tx/defdataset json-unquote-test
  [["json_test"
    [{:field-name "data", :base-type :type/JSON}]
    [["{\"int_val\": 42, \"str_val\": \"hello\"}"]
     ["{\"int_val\": 123, \"str_val\": \"world\"}"]]]])

(deftest json-unfolding-returns-unquoted-values-test
  (testing "JSON unfolding should return values without JSON quotes (#61408)"
    (mt/test-driver :mysql
      (when-not (mysql/mariadb? (mt/db))
        (mt/dataset json-unquote-test
          (let [mp        (mt/metadata-provider)
                json-table (lib.metadata/table mp (mt/id :json_test))
                int-field (lib.metadata/field mp (mt/id :json_test "data → int_val"))
                str-field (lib.metadata/field mp (mt/id :json_test "data → str_val"))]
            (is (= [[42.0 "hello"]
                    [123.0 "world"]]
                   (-> (lib/query mp json-table)
                       (lib/with-fields [int-field str-field])
                       (qp/process-query)
                       (mt/rows))))))))))

(tx/defdataset json-datetime-test
  [["json_datetime_test"
    [{:field-name "data", :base-type :type/JSON}]
    [["{\"created_at\": \"2025-05-19T10:00:00.250Z\"}"]
     ["{\"created_at\": \"2025-05-19T12:00:00.250+02:00\"}"]
     ["{\"created_at\": \"2025-05-19T12:00+02:00\"}"]
     ["{\"created_at\": \"2025-05-19T10:00Z\"}"]
     ["{\"created_at\": \"2025-05-19T10:00:00-00:00\"}"]
     ["{\"created_at\": \"2025-05-19T12:00:00+02:00:00\"}"]
     ["{\"created_at\": \"2025-05-20 11:30:00\"}"]]]])

(deftest json-unfolding-returns-datetime-values-test
  (testing "JSON unfolding parses nested UTC, offset and local datetime strings (#58869)"
    (mt/test-driver :mysql
      (when-not (mysql/mariadb? (mt/db))
        (mt/dataset json-datetime-test
          (let [mp         (mt/metadata-provider)
                table      (lib.metadata/table mp (mt/id :json_datetime_test))
                created-at (lib.metadata/field mp (mt/id :json_datetime_test "data → created_at"))
                query      (-> (lib/query mp table)
                               (lib/with-fields [created-at])
                               (lib/order-by created-at))]
            (is (= [["2025-05-19T10:00:00Z"]
                    ["2025-05-19T10:00:00Z"]
                    ["2025-05-19T10:00:00Z"]
                    ["2025-05-19T10:00:00Z"]
                    ["2025-05-19T10:00:00.25Z"]
                    ["2025-05-19T10:00:00.25Z"]
                    ["2025-05-20T11:30:00Z"]]
                   (mt/rows (qp/process-query query))))
            (testing "in report timezone other than UTC"
              (mt/with-temporary-setting-values [report-timezone "America/New_York"]
                (is (= [["2025-05-19T06:00:00-04:00"]
                        ["2025-05-19T06:00:00-04:00"]
                        ["2025-05-19T06:00:00-04:00"]
                        ["2025-05-19T06:00:00-04:00"]
                        ["2025-05-19T06:00:00.25-04:00"]
                        ["2025-05-19T06:00:00.25-04:00"]
                        ["2025-05-20T11:30:00-04:00"]]
                       (mt/rows (qp/process-query query))))))))))))

;; MariaDB doesn't have support for explicit JSON columns, it does it in a more SQL Server-ish way
;; where LONGTEXT columns are the actual JSON columns and there's JSON functions that just work on them,
;; construed as text.
;; You could even have mixed JSON / non JSON columns...
;; Therefore, we can't just automatically get JSON columns in MariaDB. Therefore, no JSON support.
;; Therefore, no JSON tests.
(deftest sync-json-with-composite-pks-test
  (testing "Make sure sync a table with json columns that have composite pks works"
    (mt/test-driver :mysql
      (when-not (mysql/mariadb? (mt/db))
        (tx/drop-if-exists-and-create-db! driver/*driver* "composite_pks_test")
        (with-redefs [table-rows-sample/nested-field-sample-limit 4]
          (let [details (mt/dbdef->connection-details driver/*driver* :db {:database-name "composite_pks_test"})
                spec    (sql-jdbc.conn/connection-details->spec driver/*driver* details)]
            (doseq [statement (concat ["CREATE TABLE `json_table` (`first_id` INT, `second_id` INT, `json_val` JSON, PRIMARY KEY(`first_id`, `second_id`));"]
                                      (for [[first-id second-id json] [[1 1 "{\"int_turn_string\":1}"]
                                                                       [2 2 "{\"int_turn_string\":2}"]
                                                                       [3 3 "{\"int_turn_string\":3}"]
                                                                       [4 4 "{\"int_turn_string\":4}"]
                                                                       [4 5 "{\"int_turn_string\":\"x\"}"]
                                                                       [4 6 "{\"int_turn_string\":5}"]]]
                                        (format "INSERT INTO `json_table` (first_id, second_id, json_val) VALUES (%d, %d, '%s');" first-id second-id json)))]
              (jdbc/execute! spec [statement]))
            (mt/with-temp
              [:model/Database database {:name "composite_pks_test" :engine driver/*driver* :details details}]
              (mt/with-db database
                (sync-tables/sync-tables-and-database! (driver.u/lib-database (:id database)))
                (is (= #{{:name              "json_val → int_turn_string",
                          :database-type     "text"
                          :base-type         :type/Text
                          :database-position 0
                          :json-unfolding    false
                          :visibility-type   :normal
                          :nfc-path          [:json_val "int_turn_string"]}}
                       (sql-jdbc.sync/describe-nested-field-columns
                        driver/*driver*
                        (driver.u/lib-database (:id database))
                        (t2/select-one :model/Table :db_id (mt/id) :name "json_table"))))))))))))

(deftest json-unfolding-ignores-table-differing-only-in-case-test
  (testing "JSON unfolding lists only the synced table's columns, not a table's differing only in case (#83790)"
    (mt/test-driver :mysql
      (when-not (mysql/mariadb? (mt/db))
        (tx/drop-if-exists-and-create-db! driver/*driver* "json_case_test")
        (let [details (mt/dbdef->connection-details driver/*driver* :db {:database-name "json_case_test"})
              spec    (sql-jdbc.conn/connection-details->spec driver/*driver* details)]
          (doseq [statement ["CREATE TABLE `orders` (`id` INT PRIMARY KEY, `data` JSON);"
                             "CREATE TABLE `Orders` (`id` INT PRIMARY KEY, `payload` JSON);"
                             "INSERT INTO `orders` VALUES (1, '{\"a\": 1}');"]]
            (jdbc/execute! spec [statement]))
          (mt/with-temp [:model/Database database {:engine driver/*driver* :details details}]
            (sync/sync-database! (:id database) {:scan :schema})
            (is (= #{"id" "data" "data → a"}
                   (t2/select-fn-set :name :model/Field
                                     :table_id (t2/select-one-pk :model/Table :db_id (:id database) :name "orders")
                                     :active true)))))))))

(deftest json-alias-test
  (mt/test-driver :mysql
    (when (not (mysql/mariadb? (mt/db)))
      (testing "json breakouts and order bys have alias coercion"
        (mt/dataset json
          (let [table  (t2/select-one :model/Table :db_id (u/id (mt/db)) :name "json")]
            (sync/sync-table! table)
            (let [field (t2/select-one :model/Field :table_id (u/id table) :name "json_bit → 1234")
                  compile-res (qp.compile/compile
                               (mt/mbql-query nil
                                 {:source-table (u/the-id table)
                                  :aggregation  [[:count]]
                                  :breakout     [[:field (u/the-id field) nil]]}))]
              (is (= ["SELECT"
                      "  ("
                      "    JSON_UNQUOTE(JSON_EXTRACT(`json`.`json_bit`, ?)) + 0.0"
                      "  ) AS `json_bit → 1234`,"
                      "  COUNT(*) AS `count`"
                      "FROM"
                      "  `json`"
                      "GROUP BY"
                      "  ("
                      "    JSON_UNQUOTE(JSON_EXTRACT(`json`.`json_bit`, ?)) + 0.0"
                      "  )"
                      "ORDER BY"
                      "  ("
                      "    JSON_UNQUOTE(JSON_EXTRACT(`json`.`json_bit`, ?)) + 0.0"
                      "  ) ASC"]
                     (str/split-lines (driver/prettify-native-form :mysql (:query compile-res)))))
              (is (= '("$.\"1234\"" "$.\"1234\"" "$.\"1234\"") (:params compile-res))))))))))

(deftest complicated-json-identifier-test
  (mt/test-driver :mysql
    (when (not (mysql/mariadb? (mt/db)))
      (testing "Deal with complicated identifier (#22967, but for mysql)"
        (mt/dataset json
          (let [database (mt/db)
                table    (t2/select-one :model/Table :db_id (u/id database) :name "json")]
            (sync/sync-table! table)
            (let [field    (t2/select-one :model/Field :table_id (u/id table) :name "json_bit → 1234")]
              (mt/with-metadata-provider (mt/id)
                (let [field-clause [:field
                                    {:lib/uuid (str (random-uuid))
                                     :binning
                                     {:strategy :num-bins,
                                      :num-bins 100,
                                      :min-value 0.75,
                                      :max-value 54.0,
                                      :bin-width 0.75}}
                                    (u/the-id field)]]
                  (is (= ["((FLOOR((((JSON_UNQUOTE(JSON_EXTRACT(`json`.`json_bit`, ?)) + 0.0) - 0.75) / 0.75)) * 0.75) + 0.75)"
                          "$.\"1234\""]
                         (sql.qp/format-honeysql :mysql (sql.qp/->honeysql :mysql field-clause)))))))))))))

(deftest ddl-execute-with-timeout-test
  (mt/test-driver :mysql
    (mt/dataset json
      (let [db-spec (sql-jdbc.conn/db->pooled-connection-spec (lib.metadata/database (mt/metadata-provider)))]
        (testing "When the query takes longer that the timeout, it is killed."
          (is (thrown-with-msg?
               Exception
               #"Killed MySQL process id [\d,]+ due to timeout."
               (#'mysql.ddl/execute-with-timeout! :mysql db-spec db-spec 10 ["select sleep(5)"]))))
        (testing "When the query takes less time than the timeout, it is successful."
          (is (some? (#'mysql.ddl/execute-with-timeout! :mysql db-spec db-spec 5000 ["select sleep(0.1) as val"]))))))))

(deftest syncable-schemas-test
  (mt/test-driver :mysql
    (testing "`syncable-schemas` should return an empty set because mysql doesn't support schemas"
      (mt/with-empty-db
        (is (= #{}
               (driver/syncable-schemas driver/*driver* (lib.metadata/database (mt/metadata-provider)))))))))

;;; ------------------------------------------------ Actions related ------------------------------------------------

;; API tests are in [[metabase.actions-rest.api-test]]
(deftest ^:parallel actions-maybe-parse-sql-error-test
  (testing "violate not null constraint"
    (is (=? {:type :metabase.actions.error/violate-not-null-constraint
             :message "F1 must have values."
             :errors {"f1" "You must provide a value."}}
            (sql-jdbc.actions/maybe-parse-sql-error
             :mysql actions.error/violate-not-null-constraint nil nil
             "Column 'f1' cannot be null")))))

(deftest actions-maybe-parse-sql-error-test-2
  (testing "violate unique constraint"
    (mt/with-dynamic-fn-redefs [mysql.actions/constraint->column-names (constantly ["PRIMARY"])]
      (is (=? {:type :metabase.actions.error/violate-unique-constraint,
               :message "Primary already exists.",
               :errors {"PRIMARY" "This Primary value already exists."}}
              (sql-jdbc.actions/maybe-parse-sql-error
               :mysql actions.error/violate-unique-constraint nil nil
               "(conn=10) Duplicate entry 'ID' for key 'string_pk.PRIMARY'"))))))

(deftest ^:parallel actions-maybe-parse-sql-error-test-3
  (testing "incorrect type"
    (is (=? {:type :metabase.actions.error/incorrect-value-type,
             :message "Some of your values aren’t of the correct type for the database."
             :errors {"id" "This value should be of type Integer."}}
            (sql-jdbc.actions/maybe-parse-sql-error
             :mysql actions.error/incorrect-value-type nil nil
             "(conn=183) Incorrect integer value: 'STRING' for column `table`.`id` at row 1")))))

(deftest ^:parallel actions-maybe-parse-sql-error-test-4
  (testing "violate fk constraints"
    (is (=? {:type :metabase.actions.error/violate-foreign-key-constraint
             :message "Unable to create a new record."
             :errors {"group-id" "This value does not exist in table \"group\"."}}
            (sql-jdbc.actions/maybe-parse-sql-error
             :mysql actions.error/violate-foreign-key-constraint nil :model.row/create
             "(conn=45) Cannot add or update a child row: a foreign key constraint fails (`action-error-handling`.`user`, CONSTRAINT `user_group-id_group_-159406530` FOREIGN KEY (`group-id`) REFERENCES `group` (`id`))")))))

(deftest ^:parallel actions-maybe-parse-sql-error-test-5
  (testing "violate fk constraints"
    (is (=? {:type :metabase.actions.error/violate-foreign-key-constraint,
             :message "Other rows refer to this row so it cannot be changed."
             :errors {"group" "Referenced in table \"user\"."}}
            (sql-jdbc.actions/maybe-parse-sql-error
             :mysql actions.error/violate-foreign-key-constraint nil :model.row/update
             "(conn=21) Cannot delete or update a parent row: a foreign key constraint fails (`action-error-handling`.`user`, CONSTRAINT `user_group-id_group_-159406530` FOREIGN KEY (`group-id`) REFERENCES `group` (`id`))")))))

(deftest ^:parallel actions-maybe-parse-sql-error-test-6
  (testing "violate fk constraints"
    (is (=? {:type    :metabase.actions.error/violate-foreign-key-constraint
             :message "Other rows refer to this row so it cannot be deleted."
             :errors  {"group" "Referenced in table \"user\"."}}
            (sql-jdbc.actions/maybe-parse-sql-error
             :mysql actions.error/violate-foreign-key-constraint nil :model.row/delete
             "(conn=21) Cannot delete or update a parent row: a foreign key constraint fails (`action-error-handling`.`user`, CONSTRAINT `user_group-id_group_-159406530` FOREIGN KEY (`group-id`) REFERENCES `group` (`id`))")))))

(deftest check-constraint-test
  (mt/test-driver :mysql
    (testing "violate check constraints"
      (tx/drop-if-exists-and-create-db! driver/*driver* "check_constraint_test")
      (let [details (mt/dbdef->connection-details driver/*driver* :db {:database-name "check_constraint_test"})]
        (doseq [stmt ["CREATE TABLE test_users (
                        id INT AUTO_INCREMENT PRIMARY KEY,
                        email VARCHAR(255) NOT NULL,
                        age INT,
                        CONSTRAINT email_format_check CHECK (email REGEXP '^[A-Za-z0-9._%-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$')
                      );"]]
          (jdbc/execute! (sql-jdbc.conn/connection-details->spec driver/*driver* details) [stmt]))
        (mt/with-temp [:model/Database database {:engine driver/*driver* :details details}]
          (mt/with-db database
            (sync/sync-database! (:id database))
            (mt/with-actions-enabled
              (testing "when creating with invalid email"
                (is (=? {:errors      {}
                         :message     "Some of your values violate the constraint: email_format_check"
                         :status-code 400
                         :type        actions.error/violate-check-constraint}
                        (sql-jdbc.actions-test/perform-action-ex-data!
                         :model.row/create (mt/$ids {:create-row {"email" "invalid-email"
                                                                  "age"   25}
                                                     :database   (:id database)
                                                     :table-id   $$test_users}))))))))))))

;; this contains specical test cases for mysql
;; for generic tests, check [[metabase.driver.sql-jdbc.actions-test/action-error-handling-test]]
(deftest action-error-handling-test
  (mt/test-driver :mysql
    (testing "violate not-null constraints with multiple columns"
      (tx/drop-if-exists-and-create-db! driver/*driver* "not_null_constraint_on_multiple_cols")
      (let [details (mt/dbdef->connection-details driver/*driver* :db {:database-name "not_null_constraint_on_multiple_cols"})]
        (doseq [stmt ["CREATE TABLE IF NOT EXISTS mytable (
                      id INT PRIMARY KEY,
                      column1 VARCHAR(50),
                      column2 VARCHAR(50),
                      UNIQUE KEY unique_constraint (column1, column2)
                      );"
                      "INSERT INTO mytable (id, column1, column2)
                      VALUES  (1, 'A', 'A'), (2, 'B', 'B');"]]
          (jdbc/execute! (sql-jdbc.conn/connection-details->spec driver/*driver* details) [stmt]))
        (mt/with-temp [:model/Database database {:engine driver/*driver* :details details}]
          (mt/with-db database
            (sync/sync-database! (:id database))
            (mt/with-actions-enabled
              (testing "when creating"
                (is (=? {:type        :metabase.actions.error/violate-unique-constraint
                         :message     "Column1 and Column2 already exist."
                         :errors      {"column1" "This Column1 value already exists." "column2" "This Column2 value already exists."}
                         :status-code 400}
                        (sql-jdbc.actions-test/perform-action-ex-data!
                         :model.row/create (mt/$ids {:create-row {"id"      3
                                                                  "column1" "A"
                                                                  "column2" "A"}
                                                     :database   (:id database)
                                                     :table-id   $$mytable})))))
              (testing "when updating"
                (is (=? {:errors      {"column1" "This Column1 value already exists."
                                       "column2" "This Column2 value already exists."}
                         :message     "Column1 and Column2 already exist."
                         :status-code 400
                         :type        actions.error/violate-unique-constraint}
                        (sql-jdbc.actions-test/perform-action-ex-data!
                         :model.row/update (mt/$ids {:update-row {"column1" "A"
                                                                  "column2" "A"}
                                                     :database   (:id database)
                                                     :table-id   $$mytable
                                                     :pk         {"id" 2}}))))))))))))

(deftest ^:parallel parse-grant-test
  (testing "`parse-grant` should work correctly"
    (is (= {:type            :privileges
            :privilege-types #{:select :insert :update :delete}
            :level           :database
            :object          "`test-data`.*"}
           (#'mysql/parse-grant "GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, SELECT (id) ON `test-data`.* TO 'metabase'@'localhost' WITH GRANT OPTION")))
    (is (= {:type            :privileges
            :privilege-types #{:select :insert :update :delete}
            :level           :database
            :object          "`test-data`.*"}
           (#'mysql/parse-grant "GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, SELECT (id) ON `test-data`.* TO 'metabase'@'localhost' WITH GRANT OPTION")))
    (is (= {:type            :privileges
            :privilege-types #{:select}
            :level           :database
            :object          "`test-data`.*"}
           (#'mysql/parse-grant "GRANT SELECT, DELETE (id) ON `test-data`.* TO 'metabase'@'localhost' WITH GRANT OPTION")))
    (is (= {:type            :privileges
            :privilege-types #{:select :insert :update :delete}
            :level           :table
            :object          "`test-data`.`foo`"}
           (#'mysql/parse-grant "GRANT ALL PRIVILEGES ON `test-data`.`foo` TO 'metabase'@'localhost'")))
    (is (= {:type  :roles
            :roles #{"`example_role`@`%`" "`example_role_2`@`%`"}}
           (#'mysql/parse-grant "GRANT `example_role`@`%`,`example_role_2`@`%` TO 'metabase'@'localhost'")))
    (testing "role names keep their case (GHY-3835): MySQL 8 backticked role identifiers are case-sensitive, so lowercasing them makes the follow-up `SHOW GRANTS ... USING` fail with error 3530"
      (is (= {:type  :roles
              :roles #{"`AWS_FOO_ROLE`@`%`"}}
             (#'mysql/parse-grant "GRANT `AWS_FOO_ROLE`@`%` TO `mb_case_test`@`%`"))))
    (is (nil? (#'mysql/parse-grant "GRANT PROXY ON 'metabase'@'localhost' TO 'metabase'@'localhost' WITH GRANT OPTION")))
    (testing "REVOKE grants (emitted under partial_revokes) are ignored rather than throwing"
      (is (nil? (#'mysql/parse-grant "REVOKE INSERT ON `test-data`.`foo` FROM 'metabase'@'localhost'")))
      (is (nil? (#'mysql/parse-grant "REVOKE INSERT, DELETE ON `test-data`.* FROM 'metabase'@'localhost'"))))))

(deftest ^:parallel table-name->privileges-test
  (testing "table-names->privileges should work correctly"
    (is (= {"foo" #{:select}, "bar" #{:select}}
           (#'mysql/table-names->privileges [{:type            :privileges
                                              :privilege-types #{:select}
                                              :level           :database
                                              :object          "`test-data`.*"}]
                                            "test-data"
                                            ["foo" "bar"])))
    (is (= {"foo" #{:select}, "bar" #{:select}}
           (#'mysql/table-names->privileges [{:type            :privileges
                                              :privilege-types #{:select}
                                              :level           :global
                                              :object          "*.*"}]
                                            "test-data"
                                            ["foo" "bar"])))
    (is (= {"foo" #{:select :insert :update :delete}}
           (#'mysql/table-names->privileges [{:type            :privileges
                                              :privilege-types #{:select :insert :update :delete}
                                              :level           :table
                                              :object          "`test-data`.`foo`"}]
                                            "test-data"
                                            ["foo" "bar"])))))

(deftest ^:parallel table-names->privileges-wildcard-database-grants-test
  (testing "database grants match database names with MySQL wildcards and escapes (#38701)"
    (let [privileges (fn [grants database-name]
                       (#'mysql/table-names->privileges (map #'mysql/parse-grant grants) database-name ["foo"]))]
      (is (= {"foo" #{:select}} (privileges ["GRANT SELECT ON `%`.* TO 'u'@'%'"] "testdb")))
      (is (= {"foo" #{:select}} (privileges ["GRANT SELECT ON `test%`.* TO 'u'@'%'"] "testdb")))
      (is (= {"foo" #{:select}} (privileges ["GRANT SELECT ON `my\\_db`.* TO 'u'@'%'"] "my_db")))
      (is (= {"foo" #{:select}} (privileges ["GRANT SELECT ON `my_db`.* TO 'u'@'%'"] "myxdb")))
      (is (= {} (privileges ["GRANT SELECT ON `my\\_db`.* TO 'u'@'%'"] "myxdb")))
      (is (= {} (privileges ["GRANT SELECT ON `prod%`.* TO 'u'@'%'"] "testdb")))
      (is (= {} (privileges ["GRANT SELECT ON `test.b`.* TO 'u'@'%'"] "testdb"))))))

(deftest table-privileges-test
  (mt/test-driver :mysql
    (when-not (mysql/mariadb? (mt/db))
      (testing "`table-privileges` should return the correct data for current_user and role privileges"
        (tx/drop-if-exists-and-create-db! driver/*driver* "table_privileges_test")
        (let [details          (tx/dbdef->connection-details :mysql :db {:database-name "table_privileges_test"})
              spec             (sql-jdbc.conn/connection-details->spec :mysql details)
              get-privileges   (fn []
                                 (let [new-connection-details (assoc details
                                                                     :user "table_privileges_test_user",
                                                                     :password "password"
                                                                     :ssl true
                                                                     :additional-options "trustServerCertificate=true")]
                                   (sql-jdbc.conn/with-connection-spec-for-testing-connection
                                    [spec [:mysql new-connection-details]]
                                     (mt/with-dynamic-fn-redefs [sql-jdbc.conn/db->pooled-connection-spec (fn [_] spec)]
                                       (sql-jdbc.sync/current-user-table-privileges driver/*driver* spec {})))))]
          (try
            (doseq [stmt ["CREATE TABLE `bar` (id INTEGER);"
                          "CREATE TABLE `baz` (id INTEGER);"
                          "CREATE USER 'table_privileges_test_user' IDENTIFIED BY 'password';"
                          "GRANT SELECT ON table_privileges_test.`bar` TO 'table_privileges_test_user'"]]
              (jdbc/execute! spec stmt))
            (testing "should return privileges on the table"
              (is (= [{:role   nil
                       :schema nil
                       :table  "bar"
                       :select true
                       :update false
                       :insert false
                       :delete false}]
                     (get-privileges))))
            (testing "should return privileges on the database"
              (jdbc/execute! spec "GRANT UPDATE ON `table_privileges_test`.* TO 'table_privileges_test_user'")
              (is (= [{:role nil, :schema nil, :table "bar", :select true, :update true, :insert false, :delete false}
                      {:role nil, :schema nil, :table "baz", :select false, :update true, :insert false, :delete false}]
                     (get-privileges))))
            (testing "should return privileges on roles that the user has been granted"
              (doseq [stmt ["CREATE ROLE 'table_privileges_test_role'"
                            "GRANT INSERT ON `bar` TO 'table_privileges_test_role'"
                            "GRANT 'table_privileges_test_role' TO 'table_privileges_test_user'"]]
                (jdbc/execute! spec stmt))
              (is (= [{:role nil, :schema nil, :table "bar", :select true, :update true, :insert true, :delete false}
                      {:role nil, :schema nil, :table "baz", :select false, :update true, :insert false, :delete false}]
                     (get-privileges))))
            (finally
              (jdbc/execute! spec "DROP USER IF EXISTS 'table_privileges_test_user';")
              (doseq [stmt ["DROP ROLE IF EXISTS 'table_privileges_test_role';"
                            "DROP ROLE IF EXISTS 'table_privileges_test_role_2';"
                            "DROP ROLE IF EXISTS 'table_privileges_test_role_3';"]]
                (jdbc/execute! spec stmt)))))))))

(deftest ^:parallel temporal-column-with-binning-keeps-type
  (mt/test-driver :mysql
    (let [mp (mt/metadata-provider)]
      (doseq [[field bins] [[:birth_date [:year :quarter :month :week :day]]
                            [:created_at [:year :quarter :month :week :day :hour :minute]]]
              bin bins]
        (testing (str "field " (name field) " for temporal bucket " (name bin))
          (let [field-md (lib.metadata/field mp (mt/id :people field))
                unbinned-query (-> (lib/query mp (lib.metadata/table mp (mt/id :people)))
                                   (lib/with-fields [field-md])
                                   (lib/limit 1))
                binned-query (-> unbinned-query
                                 (lib/breakout (lib/with-temporal-bucket field-md bin)))]
            ;; mysql has no way to cast to TIMESTAMP, so if you do anything to it, it becomes a DATETIME
            (is (= (->> unbinned-query qp/process-query mt/cols (map :database_type)
                        (map #(get {"TIMESTAMP" "DATETIME"} % %)))
                   (->> binned-query   qp/process-query mt/cols (map :database_type))))))))))

(deftest have-select-privelege?-timeout-test
  (mt/test-driver :mysql
    (let [{schema :schema, table-name :name} (t2/select-one :model/Table :id (mt/id :checkins))]
      (qp.store/with-metadata-provider (mt/id)
        (testing "checking select privilege defaults to allow on timeout (#56737)"
          (mt/with-dynamic-fn-redefs [sql-jdbc.describe-database/simple-select-probe-query (constantly ["SELECT sleep(3)"])]
            (binding [sql-jdbc.describe-database/*select-probe-query-timeout-seconds* 1]
              (sql-jdbc.execute/do-with-connection-with-options
               driver/*driver*
               (mt/id)
               nil
               (fn [^java.sql.Connection conn]
                 (is (true? (sql-jdbc.sync.interface/have-select-privilege?
                             driver/*driver* conn schema table-name))))))))))))

;; table privileges for mysql currently has bug unfortunately
(deftest sync-writable-test
  (mt/test-driver :mysql
    (when-not (mysql/mariadb? (mt/db))
      (testing "`sync-tables-and-database!` should set is_writable correctly based on table privileges"
        (tx/drop-if-exists-and-create-db! driver/*driver* "sync_writable_test")
        (let [details (tx/dbdef->connection-details :mysql :db {:database-name "sync_writable_test"})
              spec    (sql-jdbc.conn/connection-details->spec :mysql details)]
          (try
            (doseq [stmt ["CREATE TABLE `readonly_table` (id INTEGER);"
                          "CREATE TABLE `readwrite_table` (id INTEGER);"
                          "CREATE TABLE `fullaccess_table` (id INTEGER);"
                          "CREATE USER 'sync_writable_test_user' IDENTIFIED BY 'password';"]]
              (jdbc/execute! spec stmt))
            (doseq [stmt ["GRANT SELECT ON sync_writable_test.`readonly_table` TO 'sync_writable_test_user'"
                          "GRANT SELECT, INSERT ON sync_writable_test.`readwrite_table` TO 'sync_writable_test_user'"
                          "GRANT SELECT, INSERT, UPDATE, DELETE ON sync_writable_test.`fullaccess_table` TO 'sync_writable_test_user'"]]
              (jdbc/execute! spec stmt))
            (let [user-connection-details (assoc details
                                                 :user "sync_writable_test_user"
                                                 :password "password"
                                                 :ssl true
                                                 :additional-options "trustServerCertificate=true")]
              (mt/with-temp [:model/Database database {:engine "mysql", :details user-connection-details}]
                (sync/sync-database! (:id database))
                (testing "only fullaccess table has writeable permissions"
                  (is (= {"readonly_table"   false
                          "readwrite_table"  false
                          "fullaccess_table" true}
                         (t2/select-fn->fn :name :is_writable :model/Table :db_id (:id database)))))
                (testing "After granting full access to all tables and re-syncing"
                  (doseq [table-name ["readonly_table" "readwrite_table"]]
                    (jdbc/execute! spec (format "GRANT INSERT, UPDATE, DELETE ON sync_writable_test.`%s` TO 'sync_writable_test_user'" table-name)))
                  (sync/sync-database! (:id database))
                  (is (= {"readonly_table"   true
                          "readwrite_table"  true
                          "fullaccess_table" true}
                         (t2/select-fn->fn :name :is_writable :model/Table :db_id (:id database)))))))
            (finally
              (jdbc/execute! spec "DROP USER IF EXISTS 'sync_writable_test_user';"))))))))

(deftest partial-revokes-writable-test
  (mt/test-driver :mysql
    (when-not (mysql/mariadb? (mt/db))
      (testing "a genuinely-writable table stays editable under partial_revokes, even when another table is revoked"
        (tx/drop-if-exists-and-create-db! driver/*driver* "partial_revokes_test")
        (let [details (tx/dbdef->connection-details :mysql :db {:database-name "partial_revokes_test"})
              spec    (sql-jdbc.conn/connection-details->spec :mysql details)]
          (try
            ;; Two fully-writable tables and a user with full DML on both.
            (doseq [stmt ["CREATE TABLE `writable_table` (id INTEGER);"
                          "CREATE TABLE `revoked_table` (id INTEGER);"
                          "CREATE USER 'partial_revokes_test_user' IDENTIFIED BY 'password';"
                          "GRANT SELECT, INSERT, UPDATE, DELETE ON partial_revokes_test.writable_table TO 'partial_revokes_test_user'"
                          "GRANT SELECT, INSERT, UPDATE, DELETE ON partial_revokes_test.revoked_table TO 'partial_revokes_test_user'"]]
              (jdbc/execute! spec stmt))
            (let [user-connection-details (assoc details
                                                 :user "partial_revokes_test_user"
                                                 :password "password"
                                                 :ssl true
                                                 :additional-options "trustServerCertificate=true")]
              (mt/with-temp [:model/Database database {:engine "mysql", :details user-connection-details
                                                       :dbms_version {:flavor "MySQL"}}]
                (testing "With partial_revokes OFF (default), both tables sync as writable"
                  (jdbc/execute! spec "SET GLOBAL partial_revokes = OFF;")
                  (is (true? (driver/database-supports? driver/*driver* :metadata/table-writable-check database))
                      "Should support metadata/table-writable-check when partial_revokes is OFF")
                  (sync/sync-database! (:id database))
                  (is (= {"writable_table" true, "revoked_table" true}
                         (t2/select-fn->fn :name :is_writable :model/Table :db_id (:id database)))))
                (testing "With partial_revokes ON and INSERT revoked on one table, the check stays enabled"
                  (jdbc/execute! spec "SET GLOBAL partial_revokes = ON;")
                  (jdbc/execute! spec "REVOKE INSERT ON partial_revokes_test.revoked_table FROM 'partial_revokes_test_user';")
                  (is (true? (driver/database-supports? driver/*driver* :metadata/table-writable-check database))
                      "Should still support metadata/table-writable-check when partial_revokes is ON")
                  (sync/sync-database! (:id database))
                  ;; The bug (metabase#73276): turning partial_revokes ON disabled the writable check for the whole
                  ;; database, so *every* table became uneditable. The fix removes that blanket gate, so writability is
                  ;; computed per-table from the GRANT lines again: the untouched table stays writable, and the table
                  ;; whose INSERT was revoked correctly reports not-writable instead of dragging everything down with it.
                  ;; (Optimistic handling of schema-level partial-revoke REVOKE lines is covered by `parse-grant-test`.)
                  (is (= {"writable_table" true, "revoked_table" false}
                         (t2/select-fn->fn :name :is_writable :model/Table :db_id (:id database)))
                      "writable_table stays writable; revoked_table loses writability after its INSERT is revoked"))))
            (finally
              ;; Clean up: Reset partial_revokes to OFF before exiting
              (jdbc/execute! spec "SET GLOBAL partial_revokes = OFF;")
              (jdbc/execute! spec "DROP USER IF EXISTS 'partial_revokes_test_user';"))))))))

(deftest describe-database-when-show-grants-fails-test
  (mt/test-driver :mysql
    (when-not (mysql/mariadb? (mt/db))
      (let [mp          (mt/metadata-provider)
            venues      (:name (lib.metadata/table mp (mt/id :venues)))
            writability (fn []
                          (into {}
                                (map (juxt :name :is_writable))
                                (:tables (driver/describe-database driver/*driver* (lib.metadata/database mp)))))]
        (testing "MySQL reads table writability from `SHOW GRANTS`"
          (is (true? (get (writability) venues))))
        (testing "A server that rejects `SHOW GRANTS FOR CURRENT_USER()` still lists its tables, with unknown writability (#68309)"
          (with-redefs [jdbc/query (let [orig jdbc/query]
                                     (fn [spec sql-args & options]
                                       (if (and (string? sql-args)
                                                (str/starts-with? sql-args "SHOW GRANTS FOR "))
                                         (throw (java.sql.SQLSyntaxErrorException.
                                                 (str "You have an error in your SQL syntax; check the manual that corresponds to"
                                                      " your MySQL server version for the right syntax to use near"
                                                      " 'CURRENT_USER()' at line 1")))
                                         (apply orig spec sql-args options))))]
            (let [tables (writability)]
              (is (contains? tables venues))
              (is (= #{nil} (set (vals tables)))))))))))

(deftest ^:parallel only-connect-when-non-malicious-properties
  (mt/test-driver :mysql
    (let [details (:details (mt/db))]
      (testing "Reject connection strings with malicious properties"
        (are [bad-option] (let [details (assoc details :additional-options bad-option)]
                            (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                                  #"Potentially dangerous keys in additional options"
                                                  (driver/can-connect? :mysql details))))
          "allowLoadLocalInfile=true"
          "allowLoadLocalInfileInPath=1"
          "allowLocalInfile=true"
          "allowUrlInLocalInfile=1"
          "autoDeserialize=1"
          "serverRSAPublicKeyFile=/path/to/file"))
      (testing "Allow connection strings with non-malicious properties"
        (are [ok-option] (let [details (assoc details :additional-options ok-option)]
                           (is (true? (driver/can-connect? :mysql details))))
          nil
          ""
          " "
          "tinyInt1isBit=1")
        (is (true? (driver/can-connect? :mysql details)))))))

(deftest ^:parallel set-role-statement-escape-quotes-test
  (mt/test-driver :mysql
    (sql-jdbc.execute/do-with-connection-with-options
     :mysql (mt/id) nil
     (fn [conn]
       (are [role expected] (= expected
                               (driver.sql-jdbc/set-role-statement :mysql conn role))
         "role'; SELECT sleep(10); --"
         "SET ROLE 'role\\'; SELECT sleep(10); --';"

         "webapp@localhost"
         "SET ROLE 'webapp'@'localhost';")))))

(defn- timeout-recording-connection
  "A MariaDB Connector/J `Connection` to a MySQL `version` server whose statements record their query timeouts."
  ^Connection [^String version timeouts]
  (let [metadata  (reify DatabaseMetaData
                    (getDriverName [_] "MariaDB Connector/J")
                    (getDatabaseProductVersion [_] version)
                    (getDatabaseMajorVersion [_] (parse-long (first (str/split version #"\.")))))
        statement (fn [conn]
                    (reify PreparedStatement
                      (getConnection [_] conn)
                      (setQueryTimeout [_ seconds] (swap! timeouts conj seconds))
                      (setObject [_ _ _])))]
    (reify Connection
      (getMetaData [_] metadata)
      (createStatement [this _ _ _] (statement this))
      (prepareStatement [this _ _ _ _] (statement this)))))

(defn- statement-query-timeouts
  "The query timeouts set on the statement that sql-jdbc creates with `params` for a MySQL `version` server."
  [version params]
  (let [timeouts (atom [])]
    (sql-jdbc.execute/statement-or-prepared-statement
     :mysql (timeout-recording-connection version timeouts) "SELECT 1" params nil)
    @timeouts))

(deftest mysql-26-statements-carry-no-query-timeout-test
  (binding [driver.settings/*query-timeout-ms* 7000]
    (doseq [[statement-type params] [["statement" []] ["prepared statement" ["shop"]]]]
      (testing statement-type
        (testing "a MySQL 9 server gets the query timeout"
          (is (= [7] (statement-query-timeouts "9.7.1" params))))
        (testing "a MySQL 26 server gets none, since MariaDB Connector/J would send it as SQL MySQL 26 rejects (#83703)"
          (is (= [] (statement-query-timeouts "26.7.0" params))))))))

(deftest ^:synchronized cancel-slow-mysql-query-via-query-timeout-test
  (mt/test-driver :mysql
    (testing "Slow MySQL query is cancelled server-side when *query-timeout-ms* elapses (GHY-3266, #59070)"
      (let [spec            (sql-jdbc.conn/db->pooled-connection-spec (lib.metadata/database (mt/metadata-provider)))
            running-queries #(jdbc/query spec [(str "SELECT ID FROM information_schema.PROCESSLIST"
                                                    " WHERE ID <> CONNECTION_ID() AND INFO LIKE '%timeout_probe%'")])]
        (binding [driver.settings/*query-timeout-ms* 2000]
          (let [timer  (u/start-timer)
                query  (lib/native-query (mt/metadata-provider)
                                         (str "SELECT x AS timeout_probe FROM (SELECT 1 AS x UNION ALL SELECT 2 AS x) t"
                                              " WHERE SLEEP(30) = 0"))
                result (future
                         (try
                           (qp/process-query query)
                           (catch Throwable e e)))]
            (is (seq (u/poll {:thunk running-queries, :done? seq, :timeout-ms 10000}))
                "the query runs on the server before the timeout")
            (is (some #(instance? SQLTimeoutException %) (u/full-exception-chain @result))
                "the query fails with a timeout, which MySQL raises only when a row follows the interrupted SLEEP")
            (is (< (u/since-ms timer) 30000)
                "the query fails well before its 60 seconds of SLEEP complete")
            (is (some? (u/poll {:thunk running-queries, :done? empty?}))
                "the query no longer runs on the server")))))))

(deftest ^:parallel compile-create-index-test
  (testing "btree renders with backticks; UNIQUE only when asked, direction only on btree"
    (is (= [["CREATE INDEX `by_cat` ON `t` (`category`)"]]
           (driver/compile-create-index :mysql nil "t"
                                        {:kind :btree :name "by_cat" :columns [{:name "category"}]})))
    (is (= [["CREATE UNIQUE INDEX `by_cat` ON `s`.`t` (`category` DESC)"]]
           (driver/compile-create-index :mysql "s" "t"
                                        {:kind :btree :name "by_cat" :unique true
                                         :columns [{:name "category" :direction :desc}]}))))
  (testing "fulltext has no UNIQUE and no per-column direction"
    (is (= [["CREATE FULLTEXT INDEX `ft_cat` ON `t` (`category`)"]]
           (driver/compile-create-index :mysql nil "t"
                                        {:kind :fulltext :name "ft_cat" :unique true
                                         :columns [{:name "category" :direction :asc}]}))))
  (testing "MySQL has no CREATE INDEX IF NOT EXISTS, so :if-not-exists guards via dynamic SQL instead"
    (let [stmts (driver/compile-create-index :mysql nil "t"
                                             {:kind :btree :name "by_cat" :if-not-exists true
                                              :columns [{:name "category"}]})]
      (is (not-any? #(str/includes? (first %) "IF NOT EXISTS") stmts)
          "no literal IF NOT EXISTS clause")
      (is (str/includes? (first (last stmts)) "DEALLOCATE PREPARE")
          "ends by deallocating the prepared guard statement"))))

(deftest ^:parallel compile-create-index-hex-escaping-test
  (let [hex     (fn [^String s] (codecs/bytes->hex (.getBytes s "UTF-8")))
        expr    (fn [s] (format "CONVERT(UNHEX('%s') USING utf8mb4)" (hex s)))
        decode  (fn [h] (String. ^bytes (codecs/hex->bytes h) "UTF-8"))
        compile (fn [schema table nm]
                  (driver/compile-create-index
                   :mysql schema table
                   {:kind :btree :name nm :if-not-exists true :columns [{:name "category"}]}))
        joined  (fn [stmts] (str/join "\n" (map first stmts)))]
    (testing ":if-not-exists true guards the create with dynamic SQL, inlining every string as hex"
      (let [stmts        (compile nil "t" "by_cat")
            sql          (joined stmts)
            plain-create (ffirst (driver/compile-create-index
                                  :mysql nil "t"
                                  {:kind :btree :name "by_cat" :columns [{:name "category"}]}))]
        (testing "shape: existence check, IF guard, then PREPARE/EXECUTE/DEALLOCATE"
          (is (= 5 (count stmts)))
          (is (str/includes? (ffirst stmts)
                             "@mb_idx_exists := (SELECT COUNT(*) FROM information_schema.statistics"))
          (is (str/includes? (first (nth stmts 1)) "@mb_idx_sql := IF(@mb_idx_exists > 0, 'DO 0'"))
          (is (= ["PREPARE mb_idx_stmt FROM @mb_idx_sql"] (nth stmts 2)))
          (is (= ["EXECUTE mb_idx_stmt"] (nth stmts 3)))
          (is (= ["DEALLOCATE PREPARE mb_idx_stmt"] (nth stmts 4))))
        (testing "table and index name are compared as hex-encoded utf8mb4 expressions"
          (is (str/includes? sql (str "table_name = " (expr "t"))))
          (is (str/includes? sql (str "index_name = " (expr "by_cat")))))
        (testing "the embedded CREATE is exactly the plain create, hex-encoded"
          (is (str/includes? sql (expr plain-create)))
          (is (str/starts-with? (decode (hex plain-create)) "CREATE INDEX")))
        (testing "no schema compares against DATABASE(), not a hex literal"
          (is (str/includes? sql "table_schema = DATABASE()")))))
    (testing "an explicit schema is inlined as hex too"
      (is (str/includes? (joined (compile "s" "t" "by_cat"))
                         (str "table_schema = " (expr "s")))))
    (testing "a backslash in the name (which defeats ansi quote-doubling) is hex-encoded, never literal"
      (let [nm  "my\\index"
            sql (joined (compile nil "t" nm))]
        (is (str/includes? (hex nm) "5c")
            "sanity: the name's hex includes the backslash byte 5c")
        (is (str/includes? sql (hex nm))
            "the exact bytes (backslash included) are inlined as hex")
        (is (str/includes? sql (str "index_name = " (expr nm))))
        (is (not (str/includes? sql "\\"))
            "no raw backslash survives anywhere in the SQL, so it cannot escape a literal")
        (is (= nm (decode (hex nm)))
            "the hex round-trips back to the original name")))
    (testing "an injection-style name is hex-encoded and cannot break out of a literal"
      (let [nm  "a' OR 1=1 -- "
            sql (joined (compile nil "t" nm))]
        (is (str/includes? sql (hex nm))
            "the payload is inlined as hex")
        (is (str/includes? sql (str "index_name = " (expr nm))))
        (is (not (str/includes? sql "1=1"))
            "the injection text never appears unencoded")
        (is (not (str/includes? sql "OR 1=1")))
        (is (= nm (decode (hex nm)))
            "the hex round-trips back to the original name")))
    (testing ":if-not-exists false emits the plain single-statement CREATE, no dynamic SQL"
      (let [stmts (driver/compile-create-index
                   :mysql nil "t"
                   {:kind :btree :name "by_cat" :if-not-exists false :columns [{:name "category"}]})]
        (is (= [["CREATE INDEX `by_cat` ON `t` (`category`)"]] stmts))
        (is (not (str/includes? (ffirst stmts) "PREPARE")))
        (is (not (str/includes? (ffirst stmts) "UNHEX")))))))

(deftest error-while-reading-rows-is-invalid-query-test
  (mt/test-driver :mysql
    (testing "An error in the query that the database raises after the first fetch of rows is an invalid query"
      ;; MariaDB raises this with SQLState HY000, which its JDBC driver throws as SQLTransientConnectionException
      (is (=? {:status     :failed
               :error_type :invalid-query
               :error      #"(?s).*JSON_TABLE.*"}
              (qp/process-query
               (qp/userland-query
                (lib/native-query
                 (mt/metadata-provider)
                 (str "WITH RECURSIVE seq (n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM seq WHERE n < 601) "
                      "SELECT seq.n, jt.a FROM seq STRAIGHT_JOIN JSON_TABLE(IF(seq.n < 601, '{\"a\": 1}', '{}'), '$' "
                      "COLUMNS (a INT PATH '$.a' ERROR ON EMPTY)) AS jt")))))))))

(deftest lock-timeout-while-reading-rows-is-qp-error-test
  (mt/test-driver :mysql
    (let [db             (mt/db)
          connection     (mt/original-fn #'sql-jdbc.execute/do-with-resolved-connection)
          row-thunk      (mt/original-fn #'sql-jdbc.execute/row-thunk)
          delivered      (atom 0)
          failure        (atom nil)]
      (sql-jdbc.execute/do-with-connection-with-options
       driver/*driver* (driver.u/ensure-lib-database db) {:write? true}
       (fn [^Connection conn]
         (.setAutoCommit conn false)
         (with-open [stmt (.createStatement conn)]
           (.execute stmt "UPDATE venues SET name = name WHERE id = 100"))
         (try
           (mt/with-temporary-setting-values [sql-jdbc-fetch-size 20]
             (mt/with-dynamic-fn-redefs [sql-jdbc.execute/do-with-resolved-connection
                                         (fn [driver db options f]
                                           (connection driver db options
                                                       (fn [^Connection c]
                                                         (let [read-timeout #(-> (jdbc/query {:connection c}
                                                                                             ["SELECT @@session.innodb_lock_wait_timeout AS timeout"])
                                                                                 first :timeout)
                                                               timeout (read-timeout)]
                                                           (try
                                                             (jdbc/execute! {:connection c} ["SET SESSION innodb_lock_wait_timeout = 1"])
                                                             (f c)
                                                             (finally
                                                               (jdbc/execute! {:connection c}
                                                                              [(str "SET SESSION innodb_lock_wait_timeout = " timeout)])
                                                               (is (= timeout (read-timeout)))))))))
                                         sql-jdbc.execute/row-thunk
                                         (fn [& args]
                                           (let [next-row (apply row-thunk args)]
                                             #(try
                                                (let [row (next-row)]
                                                  (when row (swap! delivered inc))
                                                  row)
                                                (catch SQLException e
                                                  (reset! failure e)
                                                  (throw e)))))]
               (is (=? {:status :failed :error_type :qp}
                       (qp/process-query
                        (qp/userland-query
                         (lib/native-query (mt/metadata-provider)
                                           "SELECT id FROM venues ORDER BY id LOCK IN SHARE MODE")))))))
           (is (pos? @delivered) "The timeout happens during row reads, after the first fetch")
           (is (= "HY000" (some-> ^SQLException @failure .getSQLState)))
           (is (= 1205 (some-> ^SQLException @failure .getErrorCode)))
           (finally (.rollback conn))))))))

(deftest ^:parallel query-error-evidence-test
  (mt/test-driver :mysql
    (doseq [[^String state code expected] [["HY000" 4176 true] ["HY000" 1205 false] [nil 4176 false]]]
      (is (= expected (sql-jdbc.execute/impl-error-in-query?
                       :mysql (SQLTransientConnectionException. "Row read failed" state (int code))))))))

(deftest ^:parallel url-building-details-reject-separators-test
  (doseq [details [{:host "localhost" :port 3306 :user "u" :db "a?b"}
                   {:host "localhost" :port 3306 :user "u" :db "a%3Fb"}]]
    (testing (pr-str details)
      (is (=? {:status-code 400}
              (try (driver.u/validate-connection-parameters! :mysql details)
                   nil
                   (catch clojure.lang.ExceptionInfo e
                     (ex-data e))))))))

(deftest table-row-count-estimates-test
  (mt/test-driver :mysql
    (testing "describe-database gives venues its row count estimate, from information_schema.TABLES"
      (let [tables (into [] (:tables (driver/describe-database :mysql (lib.metadata/database (mt/metadata-provider)))))
            venues (m/find-first (comp #{"venues"} :name) tables)]
        (is (pos-int? (:estimated_row_count venues)))))
    (testing "when the estimates cannot be read, the tables come without them"
      (mt/with-dynamic-fn-redefs [mysql/query-row-count-estimates (fn [_conn] (throw (ex-info "no estimates" {})))]
        (let [tables (into [] (:tables (driver/describe-database :mysql (lib.metadata/database (mt/metadata-provider)))))]
          (is (seq tables))
          (is (not-any? #(contains? % :estimated_row_count) tables)))))))

(deftest row-count-estimates-come-from-the-current-database-only-test
  (mt/test-driver :mysql
    (let [database (lib.metadata/database (mt/metadata-provider))
          spec     (sql-jdbc.conn/db->pooled-connection-spec database)
          catalog  #(-> (jdbc/query spec [(str "SELECT TABLE_ROWS AS table_rows FROM information_schema.TABLES"
                                               " WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'venues'")])
                        first :table_rows long)]
      (try
        (jdbc/execute! spec ["CREATE DATABASE IF NOT EXISTS row_count_estimates_other"])
        (jdbc/execute! spec ["CREATE TABLE IF NOT EXISTS row_count_estimates_other.venues (id INT PRIMARY KEY)"])
        (jdbc/execute! spec ["INSERT IGNORE INTO row_count_estimates_other.venues VALUES (1), (2), (3)"])
        (jdbc/execute! spec ["ANALYZE TABLE row_count_estimates_other.venues"])
        (let [venues (m/find-first (comp #{"venues"} :name)
                                   (into [] (:tables (driver/describe-database :mysql database))))]
          (testing "premise: the estimate of venues in the synced database is not 3"
            (is (not= 3 (catalog))))
          (testing "venues gets the estimate of the synced database, not of a same-named table in another database"
            (is (= (catalog) (:estimated_row_count venues)))))
        (finally
          (jdbc/execute! spec ["DROP DATABASE IF EXISTS row_count_estimates_other"]))))))

(deftest row-count-estimates-query-has-a-time-limit-test
  (testing "The estimate query is sent with a 15 second limit"
    (let [opts (atom nil)]
      (mt/with-dynamic-fn-redefs [jdbc/query (fn [_db _sql-params & [options]] (reset! opts options) [])]
        (#'mysql/query-row-count-estimates (reify java.sql.Connection (getCatalog [_] "sales"))))
      (is (= 15 (:timeout @opts))))))

(deftest row-count-estimates-query-strips-the-vitess-routing-suffix-test
  (testing "On a PlanetScale replica connection the bound database is `<db>@replica`, which no TABLE_SCHEMA matches"
    (doseq [[catalog expected] [["sales@replica" "sales"]
                                ["sales@primary" "sales"]
                                ["sales" "sales"]]]
      (testing catalog
        (let [params (atom nil)
              conn   (reify java.sql.Connection
                       (getCatalog [_] catalog))]
          (mt/with-dynamic-fn-redefs [jdbc/query (fn [_db sql-params & _] (reset! params (vec (rest sql-params))) [])]
            (#'mysql/query-row-count-estimates conn))
          (is (= [expected] @params)))))))

(deftest row-count-estimates-leave-out-system-versioned-tables-test
  (mt/test-driver :mysql
    (when (mysql/mariadb? (mt/db))
      (let [database (lib.metadata/database (mt/metadata-provider))
            spec     (sql-jdbc.conn/db->pooled-connection-spec database)]
        (try
          (jdbc/execute! spec ["CREATE TABLE row_count_versioned (id INT PRIMARY KEY, v INT) WITH SYSTEM VERSIONING"])
          (jdbc/execute! spec ["INSERT INTO row_count_versioned VALUES (1, 1), (2, 2), (3, 3)"])
          (jdbc/execute! spec ["UPDATE row_count_versioned SET v = v + 1"])
          (jdbc/execute! spec ["UPDATE row_count_versioned SET v = v + 1"])
          (jdbc/execute! spec ["ANALYZE TABLE row_count_versioned"])
          (let [table (m/find-first (comp #{"row_count_versioned"} :name)
                                    (into [] (:tables (driver/describe-database :mysql database))))]
            (testing "premise: the catalog counts the history rows of the table"
              (is (< 3 (-> (jdbc/query spec [(str "SELECT TABLE_ROWS AS n FROM information_schema.TABLES"
                                                  " WHERE TABLE_SCHEMA = DATABASE()"
                                                  " AND TABLE_NAME = 'row_count_versioned'")])
                           first :n))))
            (testing "a system-versioned table gets no estimate, since the catalog counts its history rows"
              (is (some? table))
              (is (nil? (:estimated_row_count table)))))
          (finally
            (jdbc/execute! spec ["DROP TABLE IF EXISTS row_count_versioned"])))))))

(deftest ^:parallel table-row-count-estimates-feature-test
  (testing "MySQL declares row count estimates"
    (is (true? (driver/database-supports? :mysql :metadata/table-row-count-estimates nil)))))

(tx/defdataset bird-flags
  [["birds"
    [{:field-name "flies", :base-type {:native "BIT(1)"}}
     {:field-name "sings", :base-type {:native "TINYINT(1)"}}]
    [[true true] [false false] [true true] [nil nil]]]])

(deftest ^:parallel cast-to-text-adds-zero-only-for-bit-columns-test
  (let [cast-sql (fn [opts expr]
                   (first (sql.qp/format-honeysql
                           :mysql
                           {:select [[(sql.qp/->honeysql :mysql [::sql.qp/cast-to-text opts expr]) :x]]})))
        column   (h2x/identifier :field "t" "c")]
    (testing "a BIT column (sync also records TINYINT(1) as BIT) is cast through a number"
      (is (= "SELECT CAST(`t`.`c` + 0 AS char) AS `x`" (cast-sql {:database-type "BIT"} column))))
    (testing "another column type keeps the plain cast"
      (is (= "SELECT CAST(`t`.`c` AS char) AS `x`" (cast-sql {:database-type "VARCHAR"} column))))
    (testing "an untyped column with empty options keeps the plain cast"
      (is (= "SELECT CAST(`t`.`c` AS char) AS `x`" (cast-sql {} column))))))

(deftest ^:parallel text-of-boolean-expression-adds-zero-test
  (let [bit-mp   (lib.tu/merged-mock-metadata-provider
                  meta/metadata-provider
                  {:database {:engine :mysql}
                   :fields   [{:id             (meta/id :venues :name)
                               :base-type      :type/Boolean
                               :effective-type :type/Boolean
                               :database-type  "BIT"}]})
        mp       (lib.tu/mock-metadata-provider
                  bit-mp
                  {:cards [{:id            1
                            :name          "Venue flags"
                            :database-id   (meta/id)
                            :type          :question
                            :dataset-query (-> (lib/query bit-mp (lib.metadata/table bit-mp (meta/id :venues)))
                                               (lib/with-fields [(lib.metadata/field bit-mp (meta/id :venues :name))]))}]})
        text-sql (fn [query column-name wrap]
                   (let [col (m/find-first #(= column-name (:name %)) (lib/visible-columns query))]
                     (:query (qp.compile/compile (lib/expression query "t" (lib/text (wrap col)))))))
        table    (lib/query mp (lib.metadata/table mp (meta/id :venues)))]
    (testing "text() of a Boolean column is cast through a number"
      (doseq [[desc query] {"of the source table"  table
                            "of an earlier stage"  (lib/append-stage table)
                            "of a saved question"  (lib/query mp (lib.metadata/card mp 1))}]
        (testing desc
          (is (re-find #"CAST\((`[^`]+`\.)+`NAME` \+ 0 AS char\)" (text-sql query "NAME" identity))))))
    (testing "text() of a Boolean expression is cast through a number"
      (is (re-find #"CAST\(CASE .* END \+ 0 AS char\)"
                   (text-sql table "NAME" #(lib/case [[(lib/= % true) %]] %))))
      (is (re-find #"CAST\(COALESCE\(.*\) \+ 0 AS char\)"
                   (text-sql table "NAME" #(lib/coalesce % %)))))
    (testing "text() of a column of another type keeps the plain cast"
      (is (re-find #"CAST\(`PUBLIC`\.`VENUES`\.`ID` AS char\)" (text-sql table "ID" identity))))))

(deftest text-of-bit-column-keeps-true-and-false-apart-test
  (mt/test-driver :mysql
    (mt/dataset bird-flags
      (let [mp           (mt/metadata-provider)
            flies        (lib.metadata/field mp (mt/id :birds :flies))
            base         (lib/query mp (lib.metadata/table mp (mt/id :birds)))
            group-counts (fn [query]
                           (->> (mt/rows (qp/process-query query)) (map second) sort))]
        (testing "a breakout on the BIT(1) column itself has one group per value"
          (is (= [1 1 2]
                 (group-counts (-> base (lib/breakout flies) (lib/aggregate (lib/count)))))))
        (testing "a breakout on text() of the BIT(1) column has one group per value"
          (let [query (lib/expression base "flies_text" (lib/text flies))
                col   (m/find-first #(= "flies_text" (:name %)) (lib/breakoutable-columns query))]
            (is (= [1 1 2]
                   (group-counts (-> query (lib/breakout col) (lib/aggregate (lib/count))))))))))))

(deftest on-demand-value-scan-of-bit-column-test
  (mt/test-driver :mysql
    (mt/dataset bird-flags
      (let [field-ids (map #(mt/id :birds %) [:flies :sings])]
        (testing "sync records BIT(1) and TINYINT(1) (without tinyInt1isBit=false) as Boolean BIT columns"
          (is (=? [{:base_type :type/Boolean, :database_type "BIT"}
                   {:base_type :type/Boolean, :database_type "BIT"}]
                  (map #(t2/select-one :model/Field :id %) field-ids))))
        (testing "the on-demand value scan stores all three values of each column"
          (mt/with-temp-vals-in-db :model/Database (mt/id) {:is_on_demand true}
            (t2/delete! :model/FieldValues :field_id [:in field-ids])
            (sync/update-field-values-for-on-demand-dbs! (set field-ids))
            (doseq [field-id field-ids]
              (is (= #{true false nil}
                     (set (t2/select-one-fn :values :model/FieldValues :field_id field-id :type :full)))))))))))

(deftest ^:parallel stage-ctes-only-for-known-mysql-8-or-mariadb-test
  (testing "Stage CTEs only on MySQL 8 and later, or MariaDB (QUE-1294)"
    (doseq [[dbms-version expected] [[{:flavor "MySQL", :version "8.0.36", :semantic-version [8 0]}      true]
                                     [{:flavor "MySQL", :version "8.4.0", :semantic-version [8 4]}       true]
                                     [{:flavor "MySQL", :version "5.7.44", :semantic-version [5 7]}      false]
                                     [{:flavor "MariaDB", :version "10.11.6", :semantic-version [10 11]} true]
                                     [{:flavor "MariaDB"}                                                true]
                                     [{:flavor "MySQL"}                                                  false]
                                     [nil                                                                false]]]
      (testing (pr-str dbms-version)
        (is (= expected
               (driver/database-supports? :mysql :stage-ctes {:lib/type     :metadata/database
                                                              :id           1
                                                              :engine       :mysql
                                                              :dbms-version dbms-version})))))
    (testing "No recorded version"
      (is (false? (driver/database-supports? :mysql :stage-ctes {:lib/type :metadata/database, :id 1, :engine :mysql}))))))

(defn- venues-sample
  "The key-block sample of `table` (by default `venues`) with `opts`, with `:statements`, the native SQL and the
  parameters of each statement that the sample sent."
  ([opts] (venues-sample (t2/select-one :model/Table :id (mt/id :venues)) opts))
  ([table opts]
   (let [fields     (mapv #(t2/select-one :model/Field :id (mt/id :venues %)) [:id :name])
         statements (atom [])
         execute    qp.pipeline/*execute*]
     (binding [qp.pipeline/*execute* (fn [driver query respond]
                                       (swap! statements conj
                                              (select-keys (get-in query [:stages 0]) [:native :params]))
                                       (execute driver query respond))]
       (assoc (driver/table-random-sample :mysql table fields (constantly conj) opts)
              :statements @statements)))))

(deftest table-random-sample-test
  (mt/test-driver :mysql
    ;; sync reads samples with no user; the namespace fixture may bind a user who is not an admin
    (mt/with-test-user :crowberto
      (is (driver.u/supports? :mysql :table-random-sample (mt/db)))
      (testing "key blocks: short runs over the primary key"
        (let [{:keys [method runs fraction result]} (venues-sample {:rows 20 :runs 4 :row-count 100 :seed 1})
              ids (set (map first result))]
          (is (= :block method))
          (is (= 4 runs))
          (is (= 20 (count result)))
          (is (= 0.2 fraction))
          (testing "with the true first and last rows"
            (is (contains? ids 1))
            (is (contains? ids 100)))
          (testing "with no row twice, and only rows of the table"
            (is (= 20 (count ids)))
            (is (every? #(<= 1 % 100) ids))))))))

(deftest table-random-sample-same-seed-test
  (mt/test-driver :mysql
    (mt/with-test-user :crowberto
      (testing "the same seed reads the same rows"
        (is (= (:result (venues-sample {:rows 20 :runs 4 :row-count 100 :seed 1}))
               (:result (venues-sample {:rows 20 :runs 4 :row-count 100 :seed 1}))))))))

(deftest table-random-sample-declines-with-no-row-count-estimate-test
  (mt/test-driver :mysql
    (mt/with-test-user :crowberto
      (testing "the driver declines, so that sync reads the first rows, when there is no row count estimate"
        (is (= {:method :first-rows :statements []} (venues-sample {:rows 20 :row-count nil})))))))

(deftest table-random-sample-declines-for-a-view-test
  (mt/test-driver :mysql
    (mt/with-test-user :crowberto
      (testing "the driver declines for a table with no InnoDB primary key, such as a view"
        (let [spec  (sql-jdbc.conn/db->pooled-connection-spec (lib.metadata/database (mt/metadata-provider)))
              table (t2/select-one :model/Table :id (mt/id :venues))]
          (jdbc/execute! spec ["CREATE OR REPLACE VIEW key_block_view AS SELECT * FROM venues"])
          (try
            (is (= {:method :first-rows :statements []}
                   (venues-sample (assoc table :name "key_block_view") {:rows 20 :row-count 100})))
            (finally
              (jdbc/execute! spec ["DROP VIEW IF EXISTS key_block_view"]))))))))

(deftest table-random-sample-plan-test
  (mt/test-driver :mysql
    (mt/with-test-user :crowberto
      (testing "each run is a range read of the primary key, with no limit inside the derived table, which would keep it from being merged"
        (let [{:keys [statements]} (venues-sample {:rows 20 :runs 4 :row-count 100 :seed 1})
              ;; the last statement is the read of the rows
              {:keys [native params]} (last statements)
              spec       (sql-jdbc.conn/db->pooled-connection-spec (lib.metadata/database (mt/metadata-provider)))
              ;; the tabular plan: a MySQL server can default to another `explain_format`; MariaDB has no such option
              explain    (if (mysql/mariadb? (mt/db)) "EXPLAIN " "EXPLAIN FORMAT=TRADITIONAL ")
              plan       (jdbc/query spec (into [(str explain native)] params))
              venue-rows (filter #(= "venues" (:table %)) plan)]
          (is (= 4 (count venue-rows)))
          (is (every? #(= "PRIMARY" (:key %)) venue-rows))
          (is (every? #(= "range" (:type %)) venue-rows))
          (testing "with the derived table merged, and no sort"
            (is (not-any? #(str/starts-with? (str (:table %)) "<derived") plan))
            (is (not-any? #(str/includes? (str (:extra %)) "filesort") venue-rows))))))))

(deftest ^:parallel table-random-sample-asks-the-catalog-only-for-a-large-table-test
  (testing "the driver declines a table below three times the sample size without a catalog query"
    (let [asked (atom 0)]
      (mt/with-dynamic-fn-redefs [mysql/key-block-key-name (fn [_table] (swap! asked inc) nil)]
        (is (= {:method :first-rows}
               (driver/table-random-sample :mysql {:id 1 :db_id 1 :name "t"} [] (constantly conj)
                                           {:rows 10000 :row-count 29999})))
        (is (= 0 @asked))
        (testing "(control: a large table does ask)"
          (driver/table-random-sample :mysql {:id 1 :db_id 1 :name "t"} [] (constantly conj)
                                      {:rows 10000 :row-count 30000})
          (is (= 1 @asked)))))))

(defn- do-with-key-block-table!
  "Create the MySQL table `table-name` with the key type `key-type` and the rows `rows` of `[key kind]`, and call `f`
  with its Table and its two Fields, `key` of `base-type` and `kind`."
  [table-name key-type base-type rows f]
  (let [spec (sql-jdbc.conn/db->pooled-connection-spec (lib.metadata/database (mt/metadata-provider)))]
    (jdbc/execute! spec [(str "DROP TABLE IF EXISTS " table-name)])
    (jdbc/execute! spec [(format "CREATE TABLE %s (k %s PRIMARY KEY, kind VARCHAR(10)) ENGINE=InnoDB"
                                 table-name key-type)])
    (try
      (when (seq rows)
        (jdbc/insert-multi! spec (keyword table-name) [:k :kind] rows))
      (mt/with-temp [:model/Table table {:db_id (mt/id) :name table-name :schema nil}
                     :model/Field k     {:table_id (:id table) :name "k" :base_type base-type :semantic_type :type/PK}
                     :model/Field kind  {:table_id (:id table) :name "kind" :base_type :type/Text}]
        (f table k kind))
      (finally
        (jdbc/execute! spec [(str "DROP TABLE IF EXISTS " table-name)])))))

(deftest table-random-sample-with-gaps-test
  (mt/test-driver :mysql
    (mt/with-test-user :crowberto
      ;; 100 dense rows at the start of the key, then 31 rows 1,000 keys apart
      (do-with-key-block-table!
       "key_block_gaps" "BIGINT" :type/BigInteger
       (concat (for [id (range 1 101)] [id "dense"])
               (for [id (range 10000 40001 1000)] [id "sparse"]))
       (fn [table k kind]
         (let [{:keys [method result]} (driver/table-random-sample :mysql table [k kind] (constantly conj)
                                                                   {:rows 20 :runs 4 :row-count 131 :seed 1})
               kinds (frequencies (map second result))]
           (is (= :block method))
           (testing "the runs in the sparse part of the key keep few rows, so dense rows are most of the sample"
             (is (< (get kinds "sparse" 0) (get kinds "dense" 0))))
           (testing "the dense runs read longer, so all the runs together still read at least half the sample size"
             (is (<= 10 (count result))))))))))

(deftest table-random-sample-date-time-key-test
  (mt/test-driver :mysql
    (mt/with-test-user :crowberto
      (testing "a key of dates and times: the runs start at times of the key's type"
        (let [start #t "2026-01-01T00:00"]
          (do-with-key-block-table!
           "key_block_times" "DATETIME" :type/DateTime
           (for [h (range 100)] [(t/plus start (t/hours h)) "hour"])
           (fn [table k kind]
             (let [{:keys [method result]} (driver/table-random-sample :mysql table [k kind] (constantly conj)
                                                                       {:rows 20 :runs 4 :row-count 100 :seed 1})
                   keys (map first result)]
               (is (= :block method))
               (is (<= 15 (count (distinct keys))))
               (is (= (count keys) (count (distinct keys))))
               (testing "with the true first and last rows"
                 (is (some #{start} (map #(t/local-date-time %) keys)))
                 (is (some #{(t/plus start (t/hours 99))} (map #(t/local-date-time %) keys))))))))))))

(deftest table-random-sample-declines-for-a-key-with-clusters-test
  (mt/test-driver :mysql
    (mt/with-test-user :crowberto
      (testing "a key whose rows are nearly all in one cluster would need a run much longer than the others, so it declines"
        (do-with-key-block-table!
         "key_block_clusters" "BIGINT" :type/BigInteger
         (for [id (concat (range 1 31) [1000000000])] [id "x"])
         (fn [table k kind]
           (is (= {:method :first-rows}
                  (driver/table-random-sample :mysql table [k kind] (constantly conj)
                                              {:rows 20 :runs 10 :row-count 131 :seed 1})))))))))

(deftest table-random-sample-declines-for-a-key-of-several-columns-test
  (mt/test-driver :mysql
    (mt/with-test-user :crowberto
      (testing "a primary key of several columns gives no density, since a run can stay inside one value of its first column"
        (let [spec (sql-jdbc.conn/db->pooled-connection-spec (lib.metadata/database (mt/metadata-provider)))]
          (jdbc/execute! spec ["DROP TABLE IF EXISTS key_block_composite"])
          (jdbc/execute! spec [(str "CREATE TABLE key_block_composite (tenant INT, seq INT, PRIMARY KEY (tenant, seq))"
                                    " ENGINE=InnoDB")])
          (try
            (jdbc/insert-multi! spec :key_block_composite [:tenant :seq] (for [t (range 50) n (range 10)] [t n]))
            (mt/with-temp [:model/Table table  {:db_id (mt/id) :name "key_block_composite" :schema nil}
                           :model/Field tenant {:table_id (:id table) :name "tenant" :base_type :type/Integer}
                           :model/Field n      {:table_id (:id table) :name "seq" :base_type :type/Integer}]
              (is (= {:method :first-rows}
                     (driver/table-random-sample :mysql table [tenant n] (constantly conj)
                                                 {:rows 20 :runs 4 :row-count 500 :seed 1}))))
            (finally
              (jdbc/execute! spec ["DROP TABLE IF EXISTS key_block_composite"]))))))))

(deftest table-random-sample-float-key-keeps-the-true-last-row-test
  (mt/test-driver :mysql
    (mt/with-test-user :crowberto
      (testing "a FLOAT key whose highest value has no exact float: the sample has the true last row"
        (do-with-key-block-table!
         "key_block_float_last" "FLOAT" :type/Float
         (conj (vec (for [k (range 3901 4001)] [(double k) "whole"])) [4000.3 "last"])
         (fn [table k kind]
           (let [{:keys [method result]} (driver/table-random-sample :mysql table [k kind] (constantly conj)
                                                                     {:rows 20 :runs 4 :row-count 101 :seed 1})]
             (is (= :block method))
             (testing "(control: the true first row)"
               (is (some #(== 3901.0 (double (first %))) result)))
             (is (some #{"last"} (map second result))))))))))

(deftest table-random-sample-declines-for-a-timestamp-key-test
  (mt/test-driver :mysql
    (mt/with-test-user :crowberto
      (testing "a TIMESTAMP key keeps the first rows: the server reads a bound in a repeated hour of the session time zone as its first pass"
        (mt/with-report-timezone-id! "America/New_York"
          (do-with-key-block-table!
           "key_block_timestamp" "TIMESTAMP" :type/DateTimeWithLocalTZ
           (for [n (range 100)] [(t/format "yyyy-MM-dd HH:mm:ss" (t/plus #t "2024-11-03T00:00" (t/minutes n))) "x"])
           (fn [table k kind]
             (is (= {:method :first-rows}
                    (driver/table-random-sample :mysql table [k kind] (constantly conj)
                                                {:rows 20 :runs 4 :row-count 100 :seed 1}))))))))))

(deftest table-random-sample-with-a-column-named-like-the-key-alias-test
  (mt/test-driver :mysql
    (mt/with-test-user :crowberto
      (let [spec (sql-jdbc.conn/db->pooled-connection-spec (lib.metadata/database (mt/metadata-provider)))]
        ;; the column's values lie outside the key's range
        (doseq [column ["other_value" "mb_sample_key" "MB_SAMPLE_KEY"]]
          (testing (str "a table with a column " column ": the runs are read on the primary key")
            (jdbc/execute! spec ["DROP TABLE IF EXISTS key_block_alias"])
            (jdbc/execute! spec [(format "CREATE TABLE key_block_alias (k INT PRIMARY KEY, %s INT) ENGINE=InnoDB"
                                         column)])
            (try
              (jdbc/insert-multi! spec :key_block_alias [:k (keyword column)] (for [k (range 1 101)] [k (- 1000000 k)]))
              (mt/with-temp [:model/Table table {:db_id (mt/id) :name "key_block_alias" :schema nil}
                             :model/Field k     {:table_id (:id table) :name "k" :base_type :type/Integer
                                                 :semantic_type :type/PK}
                             :model/Field other {:table_id (:id table) :name column :base_type :type/Integer}]
                (let [{:keys [method result]} (driver/table-random-sample :mysql table [k other] (constantly conj)
                                                                          {:rows 20 :runs 4 :row-count 100 :seed 1})
                      ks (set (map first result))]
                  (is (= :block method))
                  (is (<= 15 (count result)))
                  (testing "with the true first and last rows"
                    (is (contains? ks 1))
                    (is (contains? ks 100)))))
              (finally
                (jdbc/execute! spec ["DROP TABLE IF EXISTS key_block_alias"])))))))))

(deftest table-random-sample-with-a-remapped-field-test
  (mt/test-driver :mysql
    (mt/with-test-user :crowberto
      (let [table    (t2/select-one :model/Table :id (mt/id :venues))
            fields   (mapv #(t2/select-one :model/Field :id (mt/id :venues %)) [:id :name :category_id])
            sample   (fn []
                       (let [cols (atom nil)
                             {:keys [method result]} (driver/table-random-sample
                                                      :mysql table fields
                                                      (fn [metadata] (reset! cols (:cols metadata)) conj)
                                                      {:rows 20 :runs 4 :row-count 100 :seed 1})]
                         {:method method :cols (mapv :name @cols) :widths (set (map count result))}))
            expected {:method :block :cols (mapv :name fields) :widths #{3}}]
        (testing "(control: with no remap, the cols and the rows are the sampled fields)"
          (is (= expected (sample))))
        (testing "with an FK remap on a sampled field, the cols and the rows are still the sampled fields"
          (mt/with-column-remappings [venues.category_id categories.name]
            (is (= expected (sample)))))))))

(deftest table-random-sample-declines-for-a-myisam-table-test
  (mt/test-driver :mysql
    (mt/with-test-user :crowberto
      (testing "a MyISAM table with a primary key of one column keeps the first rows"
        (let [spec (sql-jdbc.conn/db->pooled-connection-spec (lib.metadata/database (mt/metadata-provider)))]
          (jdbc/execute! spec ["DROP TABLE IF EXISTS key_block_myisam"])
          (jdbc/execute! spec ["CREATE TABLE key_block_myisam (k BIGINT PRIMARY KEY, kind VARCHAR(10)) ENGINE=MyISAM"])
          (try
            (jdbc/insert-multi! spec :key_block_myisam [:k :kind] (for [k (range 1 101)] [k "x"]))
            (testing "(premise: the server made the table MyISAM)"
              (is (= "MyISAM" (:engine (first (jdbc/query spec [(str "SELECT ENGINE AS engine"
                                                                     " FROM information_schema.TABLES"
                                                                     " WHERE TABLE_SCHEMA = DATABASE()"
                                                                     " AND TABLE_NAME = 'key_block_myisam'")]))))))
            (mt/with-temp [:model/Table table {:db_id (mt/id) :name "key_block_myisam" :schema nil}
                           :model/Field k     {:table_id (:id table) :name "k" :base_type :type/BigInteger
                                               :semantic_type :type/PK}
                           :model/Field kind  {:table_id (:id table) :name "kind" :base_type :type/Text}]
              (is (= {:method :first-rows}
                     (driver/table-random-sample :mysql table [k kind] (constantly conj)
                                                 {:rows 20 :runs 4 :row-count 100 :seed 1}))))
            (finally
              (jdbc/execute! spec ["DROP TABLE IF EXISTS key_block_myisam"]))))))))

(deftest table-random-sample-declines-for-a-coerced-key-test
  (mt/test-driver :mysql
    (mt/with-test-user :crowberto
      (testing "a key with a coercion, which no index reads, keeps the first rows"
        (do-with-key-block-table!
         "key_block_coerced" "BIGINT" :type/BigInteger
         (for [h (range 100)] [(+ 1767225600 (* 3600 h)) "x"])
         (fn [table k kind]
           (let [sample #(driver/table-random-sample :mysql table [k kind] (constantly conj)
                                                     {:rows 20 :runs 4 :row-count 100 :seed 1})]
             (t2/update! :model/Field :id (:id k) {:effective_type    :type/DateTime
                                                   :coercion_strategy :Coercion/UNIXSeconds->DateTime})
             (is (= {:method :first-rows} (sample)))
             (testing "(control: the same key without the coercion gets key blocks)"
               (t2/update! :model/Field :id (:id k) {:effective_type :type/BigInteger :coercion_strategy nil})
               (is (= :block (:method (sample))))))))))))

(deftest table-random-sample-runs-stay-in-their-own-part-test
  (mt/test-driver :mysql
    (mt/with-test-user :crowberto
      (testing "a part with no rows gives no run, and no run reads into the next part"
        ;; keys 0 to 400 in 4 parts of 100; the part from 100 to 200 is empty
        (do-with-key-block-table!
         "key_block_empty_part" "BIGINT" :type/BigInteger
         (concat (for [k (range 0 100)] [k "a"]) (for [k (range 200 401)] [k "b"]))
         (fn [table k kind]
           (let [{:keys [method runs result]} (driver/table-random-sample :mysql table [k kind] (constantly conj)
                                                                          {:rows 20 :runs 4 :row-count 301 :seed 1})
                 ks (map first result)]
             (is (= :block method))
             (is (= 3 runs))
             (is (= (count ks) (count (distinct ks)))))))))))

(deftest table-random-sample-declines-for-a-wide-table-test
  (mt/test-driver :mysql
    (mt/with-test-user :crowberto
      (testing "a table whose read of the rows would be a very large statement keeps the first rows"
        (let [spec (sql-jdbc.conn/db->pooled-connection-spec (lib.metadata/database (mt/metadata-provider)))
              sample-of
              (fn [column-count]
                (let [columns (mapv #(str "c" %) (range column-count))]
                  (jdbc/execute! spec ["DROP TABLE IF EXISTS key_block_wide"])
                  (jdbc/execute! spec [(format "CREATE TABLE key_block_wide (k BIGINT PRIMARY KEY, %s) ENGINE=InnoDB"
                                               (str/join ", " (map #(str % " INT") columns)))])
                  (try
                    (jdbc/insert-multi! spec :key_block_wide [:k] (for [k (range 1 1001)] [k]))
                    (mt/with-temp [:model/Table table {:db_id (mt/id) :name "key_block_wide" :schema nil}
                                   :model/Field k     {:table_id (:id table) :name "k" :base_type :type/BigInteger
                                                       :semantic_type :type/PK}]
                      (let [fields (into [k] (t2/insert-returning-instances!
                                              :model/Field
                                              (for [column columns]
                                                {:table_id (:id table) :name column :base_type :type/Integer
                                                 :database_type "INT"})))]
                        (:method (driver/table-random-sample :mysql table fields (constantly conj)
                                                             {:rows 20 :row-count 1000 :seed 1}))))
                    (finally
                      (jdbc/execute! spec ["DROP TABLE IF EXISTS key_block_wide"])))))]
          ;; 200 runs of the sample query of 300 columns: about 2 MB of SQL
          (is (= :first-rows (sample-of 300)))
          (testing "(control: a table of 10 columns gets key blocks)"
            (is (= :block (sample-of 10)))))))))

(ns ^:mb/driver-tests metabase.driver.redshift-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.driver.redshift-test]}}}}}}
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.driver :as driver]
   [metabase.driver.redshift :as redshift]
   [metabase.driver.sql :as driver.sql]
   [metabase.driver.sql-jdbc :as driver.sql-jdbc]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.driver.sql-jdbc.sync.describe-table :as sql-jdbc.describe-table]
   [metabase.driver.sql-jdbc.sync.interface :as sql-jdbc.sync]
   [metabase.driver.sql.query-processor :as sql.qp]
   [metabase.driver.sql.query-processor-test-util :as sql.qp-test-util]
   [metabase.driver.sync :as driver.s]
   [metabase.driver.util :as driver.u]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.test-metadata :as meta]
   [metabase.lib.test-util :as lib.tu]
   [metabase.plugins.jdbc-proxy :as jdbc-proxy]
   ;; binds mock metadata providers via the ambient store, which the code under test reads
   ^{:clj-kondo/ignore [:deprecated-namespace]} [metabase.query-processor.store :as qp.store]
   [metabase.query-processor.test :as qp]
   [metabase.sync.core :as sync]
   [metabase.sync.util :as sync-util]
   [metabase.system.core :as system]
   [metabase.test :as mt]
   [metabase.test.data.impl.get-or-create :as test.get-or-create]
   [metabase.test.data.interface :as tx]
   [metabase.test.data.redshift :as redshift.tx]
   [metabase.test.data.sql :as sql.tx]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.util.honey-sql-2 :as h2x]
   [metabase.util.log :as log]
   [metabase.util.log.capture :as log.capture]
   [toucan2.core :as t2])
  (:import
   (metabase.plugins.jdbc_proxy ProxyDriver)))

(set! *warn-on-reflection* true)

(deftest ^:parallel default-schema-test
  (mt/test-driver :redshift
    (testing "default"
      (is (= "public"
             (driver.sql/default-schema :redshift (lib.metadata/database (mt/metadata-provider))))))
    (testing "schema configured in the JDBC additional options"
      (let [schema  (redshift.tx/unique-session-schema)
            details (assoc (:details (mt/db)) :additional-options (str "currentSchema=" schema))]
        (mt/with-temp [:model/Database database {:engine :redshift, :details details}]
          (is (= schema
                 (driver.sql/default-schema :redshift (driver.u/ensure-lib-database database)))))))))

(use-fixtures :once (fixtures/initialize :plugins))
(use-fixtures :once (fixtures/initialize :db))

(deftest ^:parallel correct-driver-test
  (mt/test-driver :redshift
    (testing "Make sure we're using the correct driver for Redshift"
      (let [driver (java.sql.DriverManager/getDriver "jdbc:redshift://host:5432/testdb")
            driver (if (instance? ProxyDriver driver)
                     (jdbc-proxy/wrapped-driver driver)
                     driver)]
        ;; although we set this as com.amazon.redshift.jdbc42.Driver, that is apparently an alias for this "real" class
        (is (= "com.amazon.redshift.Driver"
               (.getName (class driver))))))))

(deftest ^:parallel default-select-test
  (is (= ["SELECT \"source\".* FROM (SELECT *) AS \"source\""]
         (->> {:from [[{::sql.qp/sql-source-query ["SELECT *"]}
                       [(h2x/identifier :table-alias "source")]]]}
              (#'sql.qp/add-default-select :redshift)
              (sql.qp/format-honeysql :redshift)))))

(defn- query->native! [query]
  (let [native-query (atom nil)
        check-sql-fn (fn [_ _ sql & _]
                       (reset! native-query sql)
                       (throw (Exception. "done")))]
    (with-redefs [sql-jdbc.execute/prepared-statement check-sql-fn
                  sql-jdbc.execute/execute-statement! check-sql-fn]
      (u/ignore-exceptions
        (qp/process-query query))
      @native-query)))

(defn- sql->lines [sql]
  (str/split-lines (driver/prettify-native-form :redshift sql)))

(deftest remark-test
  (testing "if I run a Redshift query, does it get a remark added to it?"
    (mt/test-driver :redshift
      (let [expected (for [line ["-- /* partner: \"metabase\", {\"dashboard_id\":5678,\"chart_id\":1234,\"optional_user_id\":1000,\"optional_account_id\":\"{{site-uuid}}\",\"filter_values\":{\"id\":[\"1\",\"2\",\"3\"]}} */ Metabase:: userID: 1000 queryType: MBQL queryHash: cb83d4f6eedc250edb0f2c16f8d9a21e5d42f322ccece1494c8ef3d634581fe2 accountID: {{site-uuid}} dashboardID: 5678 cardID: 1234 context: ad-hoc databaseID: {{database-id}}"
                                 "SELECT"
                                 "  \"{{schema}}\".\"test_data_users\".\"id\" AS \"id\","
                                 "  \"{{schema}}\".\"test_data_users\".\"name\" AS \"name\","
                                 "  \"{{schema}}\".\"test_data_users\".\"last_login\" AS \"last_login\""
                                 "FROM"
                                 "  \"{{schema}}\".\"test_data_users\""
                                 "WHERE"
                                 "  ("
                                 "    \"{{schema}}\".\"test_data_users\".\"id\" = 1"
                                 "  )"
                                 "  OR ("
                                 "    \"{{schema}}\".\"test_data_users\".\"id\" = 2"
                                 "  )"
                                 "  OR ("
                                 "    \"{{schema}}\".\"test_data_users\".\"id\" = 3"
                                 "  )"
                                 "LIMIT"
                                 "  2000"]]
                       (-> line
                           (str/replace #"\Q{{site-uuid}}\E" (system/site-uuid))
                           (str/replace #"\Q{{database-id}}\E" (str (mt/id)))
                           (str/replace #"\Q{{schema}}\E" (redshift.tx/dataset-schema "test-data"))))]
        (is (= expected
               (sql->lines
                (query->native!
                 (assoc
                  (mt/mbql-query users {:limit 2000})
                  :parameters [{:type   "id"
                                :target [:dimension [:field (mt/id :users :id) nil]]
                                :value  ["1" "2" "3"]}]
                  :info {:executed-by  1000
                         :card-id      1234
                         :dashboard-id 5678
                         :context      :ad-hoc
                         :query-hash   (byte-array [-53 -125 -44 -10 -18 -36 37 14 -37 15 44 22 -8 -39 -94 30
                                                    93 66 -13 34 -52 -20 -31 73 76 -114 -13 -42 52 88 31 -30])})))))))))

;; the extsales table is a Redshift Spectrum linked table, provided by AWS's sample data set for Redshift.
;; See https://docs.aws.amazon.com/redshift/latest/dg/c-getting-started-using-spectrum.html
;;
;; Data is loaded into S3 via:
;;
;; aws s3 cp s3://awssampledbuswest2/tickit/spectrum/sales/ s3://mb-rs-test/tickit/spectrum/sales/ --recursive
;;
;; And the Redshift table and schema is created via:
;;
;; create external schema spectrum
;; from data catalog
;; database 'spectrumdb'
;; iam_role ''
;; create external database if not exists;
;;
;; create external table spectrum.extsales(
;; salesid integer,
;; listid integer,
;; sellerid integer,
;; buyerid integer,
;; eventid integer,
;; dateid smallint,
;; qtysold smallint,
;; pricepaid decimal(8,2),
;; commission decimal(8,2),
;; saletime timestamp)
;; row format delimited
;; fields terminated by '\t'
;; stored as textfile
;; location 's3://mb-rs-test/tickit/spectrum/sales/'
;; table properties ('numRows'='172000');

(deftest ^:parallel test-external-table
  ;; The extsales table is an AWS Redshift Spectrum external table that only exists in the real
  ;; Redshift database - it's not part of our test data definitions. Skip this test when using
  ;; fake sync since the table won't be synced.
  (when (tx/on-master-or-release-branch?)
    (mt/test-driver :redshift
      (testing "expects spectrum schema to exist"
        (is (=? [{:table_id        (mt/id :extsales)
                  :name            "buyerid"
                  :source          :fields
                  :field_ref       [:field (mt/id :extsales :buyerid) nil]
                  :id              (mt/id :extsales :buyerid)
                  :visibility_type :normal
                  :display_name    "Buyerid"
                  :base_type       :type/Integer
                  :effective_type  :type/Integer}
                 {:table_id        (mt/id :extsales)
                  :name            "salesid"
                  :source          :fields
                  :field_ref       [:field (mt/id :extsales :salesid) nil]
                  :id              (mt/id :extsales :salesid)
                  :visibility_type :normal
                  :display_name    "Salesid"
                  :base_type       :type/Integer
                  :effective_type  :type/Integer}]
                ;; in different Redshift instances, the fingerprint on these columns is different.
                (map #(dissoc % :fingerprint)
                     (get-in (qp/process-query (mt/mbql-query extsales
                                                 {:limit    1
                                                  :fields   [$buyerid $salesid]
                                                  :order-by [[:asc $buyerid]
                                                             [:asc $salesid]]
                                                  :filter   [:= [:field (mt/id :extsales :buyerid) nil] 11498]}))
                             [:data :cols]))))))))

(deftest ^:parallel parameters-test
  (mt/test-driver :redshift
    (testing "Native query parameters should work with filters. (#12984)"
      (is (= [[693 "2015-12-29T00:00:00Z" 10 90]]
             (mt/rows
              (qp/process-query
               {:database   (mt/id)
                :type       :native
                :native     {:query         (str "select * "
                                                 (format "from \"%s\".test_data_checkins " (redshift.tx/dataset-schema "test-data"))
                                                 "where {{date}} "
                                                 "order by date desc "
                                                 "limit 1;")
                             :template-tags {"date" {:name         "date"
                                                     :display-name "date"
                                                     :type         :dimension
                                                     :widget-type  :date/all-options
                                                     :dimension    [:field (mt/id :checkins :date) nil]}}}
                :parameters [{:type   :date/all-options
                              :target [:dimension [:template-tag "date"]]
                              :value  "past30years"}]})))))))

(defn- execute! [format-string & args]
  (let [sql  (apply format format-string args)
        spec (sql-jdbc.conn/connection-details->spec :redshift (tx/dbdef->connection-details :redshift))]
    (log/info (u/format-color 'blue "[redshift] %s" sql))
    (try
      (jdbc/execute! spec sql)
      (catch Throwable e
        (throw (ex-info (format "Error executing SQL: %s" (ex-message e))
                        {:sql sql}
                        e)))))
  (log/info (u/format-color 'blue "[ok]")))

(deftest redshift-types-test
  (mt/test-driver
    :redshift
    (testing "Redshift specific types should be synced correctly"
      (let [db-details (tx/dbdef->connection-details :redshift nil nil)]
        (mt/with-temp [:model/Database database {:engine :redshift, :details db-details}]
          (let [tbl-nm       (tx/db-qualified-table-name (:name database) "table")
                qual-tbl-nm  (format "\"%s\".\"%s\"" (redshift.tx/unique-session-schema) tbl-nm)
                view-nm      (tx/db-qualified-table-name (:name database) "view")
                qual-view-nm (format "\"%s\".\"%s\"" (redshift.tx/unique-session-schema) view-nm)]
            ;; create a table with a CHARACTER VARYING and a NUMERIC column, and a late bound view that selects from it
            (execute!
             (str "DROP TABLE IF EXISTS %1$s;%n"
                  "CREATE TABLE %1$s(weird_varchar CHARACTER VARYING(50), numeric_col NUMERIC(10,2));%n"
                  "CREATE OR REPLACE VIEW %2$s AS SELECT * FROM %1$s WITH NO SCHEMA BINDING;")
             qual-tbl-nm
             qual-view-nm)
            ;; sync the schema again to pick up the new view (and table, though we aren't checking that)
            (binding [sync-util/*log-exceptions-and-continue?*                       false
                      redshift.tx/*override-describe-database-to-filter-by-db-name?* false]
              (sync/sync-database! (:id database) {:scan :schema}))
            (testing "the new view should have been synced"
              (is (contains?
                   (t2/select-fn-set :name :model/Table :db_id (u/the-id database))
                   view-nm)))
            (let [table-id (t2/select-one-pk :model/Table :db_id (u/the-id database), :name view-nm)]
              (testing "and its columns' :base_type should have been identified correctly"
                (is (= [{:name "numeric_col",   :database_type "numeric",           :base_type :type/Decimal}
                        {:name "weird_varchar", :database_type "character varying", :base_type :type/Text}]
                       (map
                        mt/derecordize
                        (t2/select [:model/Field :name :database_type :base_type] :table_id table-id {:order-by [:name]}))))))))))))

(deftest redshift-lbv-sync-error-test
  (mt/test-driver
    :redshift
    (testing "Late-binding view with with data types that cause a JDBC error can still be synced successfully (#21215)"
      (let [db-details (tx/dbdef->connection-details :redshift nil nil)]
        (mt/with-temp [:model/Database database {:engine :redshift, :details db-details}]
          (let [view-nm      (tx/db-qualified-table-name (:name database) "lbv")
                qual-view-nm (format "\"%s\".\"%s\"" (redshift.tx/unique-session-schema) view-nm)]
            (execute!
             (str "CREATE OR REPLACE VIEW %1$s AS ("
                  "WITH test_data AS (SELECT 'open' AS shop_status UNION ALL SELECT 'closed' AS shop_status) "
                  "SELECT NULL as raw_null, "
                  "'hello' as raw_var, "
                  "CASE WHEN shop_status = 'open' THEN 11387.133 END AS case_when_numeric_inc_nulls "
                  "FROM test_data) WITH NO SCHEMA BINDING;")
             qual-view-nm)
            (binding [sync-util/*log-exceptions-and-continue?*                       false
                      redshift.tx/*override-describe-database-to-filter-by-db-name?* false]
              (sync/sync-database! (:id database) {:scan :schema}))
            (testing "the new view should have been synced without errors"
              (is (contains?
                   (t2/select-fn-set :name :model/Table :db_id (u/the-id database))
                   view-nm)))
            (let [table-id (t2/select-one-pk :model/Table :db_id (u/the-id database), :name view-nm)]
              (testing "and its columns' :base_type should have been identified correctly"
                (is (= [{:name "case_when_numeric_inc_nulls", :database_type "numeric",           :base_type :type/Decimal}
                        {:name "raw_null",                    :database_type "character varying", :base_type :type/Text}
                        {:name "raw_var",                     :database_type "character varying", :base_type :type/Text}]
                       (t2/select [:model/Field :name :database_type :base_type] :table_id table-id {:order-by [:name]})))))))))))

(deftest describe-database-privileges-test
  (mt/test-driver :redshift
    (testing "Should filter out schemas for which the user has insufficient select perms"
      (let [user-name    (u/lower-case-en (mt/random-name))
            schema       (sql.tx/session-schema :redshift)
            table-name   (u/lower-case-en (mt/random-name))
            schema+table (format "\"%s\".\"%s\"" schema table-name)
            user-pw      "Password1234"
            details      (assoc (:details (mt/db)) :user user-name, :password user-pw)
            revoke-schema-usage (format "REVOKE USAGE ON SCHEMA \"%s\" FROM %s;%n" schema user-name)]
        (try (execute! (str (format "CREATE USER %s PASSWORD '%s';%n" user-name user-pw)
                            (format "CREATE TABLE %s (i INTEGER);%n" schema+table)))
             (mt/with-temp [:model/Database db {:engine :redshift, :details details}]
               (let [table-is-in-results? (fn []
                                            (binding [redshift.tx/*override-describe-database-to-filter-by-db-name?* false]
                                              (->> (:tables (driver/describe-database :redshift (driver.u/ensure-lib-database db)))
                                                   (map :name)
                                                   (some #{table-name})
                                                   boolean)))
                     grant-schema-usage   (format "GRANT USAGE ON SCHEMA \"%s\" TO %s;%n" schema user-name)
                     revoke-table-select  (format "REVOKE SELECT ON TABLE %s FROM %s;%n" schema+table user-name)
                     grant-table-select   (format "GRANT SELECT ON TABLE %s TO %s;%n" schema+table user-name)]
                 (testing "with schema usage and table select grants, table should be in results"
                   (execute! (str grant-schema-usage grant-table-select))
                   (is (true? (table-is-in-results?))))
                 (testing "with no schema usage and no table select grants, table should not be in results"
                   (execute! (str revoke-schema-usage revoke-table-select))
                   (is (false? (table-is-in-results?))))
                 (testing "with no schema usage but table select grants, table should not be in results"
                   (execute! (str revoke-schema-usage grant-table-select))
                   (is (false? (table-is-in-results?))))
                 (testing "with schema usage but no table select grants, table should not be in results"
                   (execute! (str grant-schema-usage revoke-table-select))
                   (is (false? (table-is-in-results?))))))
             (finally
               (execute! (str revoke-schema-usage
                              (format "DROP USER IF EXISTS %s;%n" user-name)))))))))

(deftest describe-database-exclude-metabase-cache-test
  (mt/test-driver :redshift
    (testing "metabase_cache tables should be excluded from the describe-database results"
      (mt/dataset avian-singles
        (mt/with-persistence-enabled! [persist-models!]
          (let [dataset-schema (redshift.tx/dataset-schema "avian-singles")
                details        (assoc (:details (mt/db))
                                      :schema-filters-type "inclusion"
                                      :schema-filters-patterns (str "metabase_cache*," dataset-schema ",pg_*"))]
            (mt/with-temp [:model/Card _      {:name          "model"
                                               :type          :model
                                               :dataset_query (mt/mbql-query users)
                                               :database_id   (mt/id)}
                           :model/Database db {:engine :redshift, :details details}]
              (binding [redshift.tx/*override-describe-database-to-filter-by-db-name?* false]
                (persist-models!)
                (let [synced-schemas (into #{} (map :schema) (:tables (driver/describe-database :redshift (driver.u/ensure-lib-database db))))]
                  (testing "sense check: there are results matching some schemas in the schema-filters-patterns"
                    ;; the schema that holds `avian-singles`, by the name the test extensions give it, so that
                    ;; renaming those schemas fails here instead of silently emptying the result
                    (is (contains? synced-schemas dataset-schema)))
                  (let [all-schemas (map :table_schema (jdbc/query (sql-jdbc.conn/db->pooled-connection-spec (lib.metadata/database (mt/metadata-provider)))
                                                                   "select distinct table_schema from information_schema.tables;"))]
                    (testing "metabase_cache_ tables are excluded from results"
                      (let [match? #(re-matches #"metabase_cache(.*)" %)]
                        (is (some match? all-schemas))
                        (is (not-any? match? synced-schemas))))
                    (testing "system tables are excluded from results"
                      (let [match? #(re-matches #"pg_(.*)" %)]
                        (is (some match? all-schemas))
                        (is (not-any? match? synced-schemas))))))))))))))

(deftest sync-materialized-views-test
  (mt/test-driver :redshift
    (testing "Check that we properly fetch materialized views"
      (let [db-details (tx/dbdef->connection-details :redshift nil nil)]
        (mt/with-temp [:model/Database database {:engine :redshift, :details db-details}]
          (let [table-name    (tx/db-qualified-table-name (:name database) "sync_t")
                qual-tbl-nm   (format "\"%s\".\"%s\"" (redshift.tx/unique-session-schema) table-name)
                mview-nm      (tx/db-qualified-table-name (:name database) "sync_mv")
                qual-mview-nm (format "\"%s\".\"%s\"" (redshift.tx/unique-session-schema) mview-nm)]
            (execute!
             (str "CREATE TABLE IF NOT EXISTS %1$s(weird_varchar CHARACTER VARYING(50), numeric_col NUMERIC(10,2));\n"
                  "CREATE MATERIALIZED VIEW %2$s AS SELECT * FROM %1$s;")
             qual-tbl-nm
             qual-mview-nm)
            (binding [redshift.tx/*override-describe-database-to-filter-by-db-name?* false]
              (u/auto-retry 3
                (let [table-names (into #{} (map :name) (:tables (driver/describe-database :redshift (driver.u/ensure-lib-database database))))]
                  (when-not (contains? table-names mview-nm)
                    (Thread/sleep 1000)
                    (throw (ex-info "Materialized view not yet visible in describe-database results"
                                    {:expected mview-nm :actual table-names})))
                  (is (contains? table-names mview-nm)))))))))))

(mt/defdataset unix-timestamps
  [["timestamps"
    [{:field-name "timestamp", :base-type {:native "numeric"}, :effective-type :type/Decimal}]
    [[1642704550656]]]])

(deftest ^:parallel unix-timestamp-test
  (mt/test-driver :redshift
    (testing "NUMERIC columns should work with UNIX timestamp conversion (#7487)"
      (mt/dataset unix-timestamps
        (testing "without coercion strategy"
          (let [query (mt/mbql-query timestamps)]
            (mt/with-native-query-testing-context query
              (is (= [1 1642704550656M]
                     (mt/first-row (qp/process-query query)))))))
        (testing "WITH coercion strategy"
          ;; Use merged-mock-metadata-provider to set coercion strategy, avoiding
          ;; caching issues with with-temp-vals-in-db (see coercion_test.clj for pattern)
          (let [mp    (lib.tu/merged-mock-metadata-provider
                       (mt/metadata-provider)
                       {:fields [{:id                (mt/id :timestamps :timestamp)
                                  :coercion-strategy :Coercion/UNIXMilliSeconds->DateTime
                                  :effective-type    :type/Instant}]})
                query (lib/query mp (lib.metadata/table mp (mt/id :timestamps)))]
            (mt/with-native-query-testing-context query
              (is (= [[1 "2022-01-20T18:49:10.656Z"]]
                     (mt/formatted-rows [int str]
                                        (qp.store/with-metadata-provider mp
                                          (qp/process-query query))))))))))))

(deftest ^:parallel interval-test
  (mt/test-drivers #{:postgres :redshift}
    (testing "Redshift Interval values should behave the same as postgres (#19501)"
      (is (= ["0 years 0 mons 5 days 0 hours 0 mins 0.0 secs"]
             (mt/first-row
              (qp/process-query
               (mt/native-query {:query "select interval '5 days'"}))))))))

(deftest ^:parallel single-row-aggregation-stays-at-top-level-test
  (testing "Redshift keeps a single-row aggregation at the top level, not in its own stage CTE, because Redshift fails
            with an internal assert when it projects a numeric aggregate again from a CTE"
    (let [mp    (lib.tu/merged-mock-metadata-provider meta/metadata-provider {:database {:engine :redshift}})
          query (lib/append-stage (lib/query mp (lib.metadata/table mp (meta/id :venues))))
          query (lib/aggregate query (lib/count))]
      (qp.store/with-metadata-provider mp
        (driver/with-driver :redshift
          (is (=? [{:source-table (meta/id :venues)}
                   {:aggregation [[:count {}]]}]
                  (sql.qp/preprocess :redshift query))))))))

;; Cal 2024-04-10: Commented this out instead of deleting it. We used to use this for `driver/describe-database` (see metabase#37439)
;; We might use it again in the future for getting privileges for actions.
#_(deftest table-privileges-test
    (mt/test-driver :redshift
      (testing "`table-privileges` should return the correct data for current_user and role privileges"
        (mt/with-temp [Database database {:engine :redshift :details (tx/dbdef->connection-details :redshift nil nil)}]
          (let [schema-name                  (redshift.tx/unique-session-schema)
                username                     (str (sql.tu.unique-prefix/unique-prefix) "privilege_rows_test_role")
                db-name                      (:name database)
                table-name                   (tx/db-qualified-table-name db-name "table")
                qual-tbl-name                (format "\"%s\".\"%s\"" schema-name table-name)
                table-partial-select-name    (tx/db-qualified-table-name db-name "tbl_sel")
                qual-tbl-partial-select-name (format "\"%s\".\"%s\"" schema-name table-partial-select-name)
                table-partial-update-name    (tx/db-qualified-table-name db-name "tbl_upd")
                qual-tbl-partial-update-name (format "\"%s\".\"%s\"" schema-name table-partial-update-name)
                view-nm                      (tx/db-qualified-table-name db-name "view")
                qual-view-name               (format "\"%s\".\"%s\"" schema-name view-nm)
                mview-name                   (tx/db-qualified-table-name db-name "mview")
                qual-mview-name              (format "\"%s\".\"%s\"" schema-name mview-name)
                conn-spec                    (sql-jdbc.conn/db->pooled-connection-spec (driver.u/ensure-lib-database database))
                get-privileges               (fn []
                                               (sql-jdbc.conn/with-connection-spec-for-testing-connection
                                                [spec [:redshift (assoc (:details database) :user username)]
                                                 (with-redefs [sql-jdbc.conn/db->pooled-connection-spec (fn [_] spec)]
                                                   (set (sql-jdbc.sync/current-user-table-privileges driver/*driver* spec)))]))]
            (try
              (execute! (format
                         (str
                          "CREATE TABLE %1$s (id INTEGER);\n"
                          "CREATE VIEW %2$s AS SELECT * from %1$s;\n"
                          "CREATE MATERIALIZED VIEW %3$s AS SELECT * from %1$s;\n"
                          "CREATE TABLE %4$s (id INTEGER);\n"
                          "CREATE TABLE %5$s (id INTEGER);\n"
                          "CREATE USER \"%6$s\" WITH PASSWORD '%7$s';\n"
                          "GRANT SELECT ON %1$s TO \"%6$s\";\n"
                          "GRANT UPDATE ON %1$s TO \"%6$s\";\n"
                          "GRANT SELECT ON %2$s TO \"%6$s\";\n"
                          "GRANT SELECT ON %3$s TO \"%6$s\";\n"
                          "GRANT SELECT (id) ON %4$s TO \"%6$s\";\n"
                          "GRANT UPDATE (id) ON %5$s TO \"%6$s\";")
                         qual-tbl-name
                         qual-view-name
                         qual-mview-name
                         qual-tbl-partial-select-name
                         qual-tbl-partial-update-name
                         username
                         (get-in database [:details :password])))
              (testing "check that without USAGE privileges on the schema, nothing is returned"
                (is (= #{}
                       (get-privileges))))
              (testing "with USAGE privileges, SELECT and UPDATE privileges are returned"
                (jdbc/execute! conn-spec (format "GRANT USAGE ON SCHEMA \"%s\" TO \"%s\";" schema-name username))
                (is (= (into #{} (map #(merge {:schema schema-name
                                               :role   nil
                                               :select false
                                               :update false
                                               :insert false
                                               :delete false}
                                              %)
                                      [{:table  table-name
                                        :update true
                                        :select true}
                                       {:table  table-partial-select-name
                                        :select true}
                                       {:table  table-partial-update-name
                                        :update true}
                                       {:table  view-nm
                                        :select true}
                                       {:table  mview-name
                                        :select true}]))
                       (get-privileges))))
              (finally
                (execute! (format
                           (str
                            "DROP TABLE IF EXISTS %2$s CASCADE;\n"
                            "DROP VIEW IF EXISTS %3$s CASCADE;\n"
                            "DROP MATERIALIZED VIEW IF EXISTS %4$s CASCADE;\n"
                            "DROP TABLE IF EXISTS %5$s CASCADE;\n"
                            "DROP TABLE IF EXISTS %6$s CASCADE;\n"
                            "REVOKE ALL PRIVILEGES ON ALL TABLES IN SCHEMA \"%1$s\" FROM \"%7$s\";\n"
                            "REVOKE ALL PRIVILEGES ON SCHEMA \"%1$s\" FROM \"%7$s\";\n"
                            "REVOKE USAGE ON SCHEMA \"%1$s\" FROM \"%7$s\";\n"
                            "DROP USER IF EXISTS \"%7$s\";")
                           schema-name
                           qual-tbl-name
                           qual-view-name
                           qual-mview-name
                           qual-tbl-partial-select-name
                           qual-tbl-partial-update-name
                           username)))))))))

(deftest ^:parallel date-plus-integer-test
  (testing "Can we add a {{date}} template tag parameter to an integer in SQL queries? (#40755)"
    (mt/test-driver :redshift
      (is (= [[#t "2024-07-03"]]
             (mt/rows
              (qp/process-query
               {:database   (mt/id)
                :type       :native
                :native     {:query         "SELECT {{date}} + 1 AS t;"
                             :template-tags {"date" {:type         :date
                                                     :name         "date"
                                                     :display-name "Date"}}}
                :parameters [{:type   :date/single
                              :target [:variable [:template-tag "date"]]
                              :value  "2024-07-02"}]
                :middleware {:format-rows? false}})))))))

(deftest ^:parallel dont-query-pg-enum-test
  (testing "Make sure redshift doesn't try to grab postgres enums. (#56992)"
    (mt/test-driver
      :redshift
      (is (= 1
             (->> (mt/native-query {:query "SELECT usename FROM pg_user limit 1;"})
                  qp/process-query
                  mt/rows
                  count))))))

(deftest ^:parallel database-type->base-type-external-table-types-test
  (doseq [[database-type exp-base-type] [["tinyint" :type/Integer]
                                         ["smallint" :type/Integer]
                                         ["mediumint" :type/Integer]
                                         [:mediumint :type/Integer]
                                         [:MEDIUMINT :type/Integer]
                                         ["tinytext" :type/Text]
                                         ["mediumtext" :type/Text]
                                         ["longtext" :type/Text]
                                         ["varchar(100)" :type/Text]
                                         ["varchar(100)" :type/Text]
                                         ["int(11) unsigned" :type/Integer]
                                         ["int(10)" :type/Integer]
                                         ["tinyint(1)" :type/Integer]
                                         ["BIGINTEGER" :type/BigInteger]
                                         ["double(10,20)" :type/Float]
                                         ["float(10)" :type/Float]
                                         ["datetime" :type/DateTime]
                                         ["year" :type/Integer]
                                         ;; Iceberg table types https://docs.aws.amazon.com/redshift/latest/dg/querying-iceberg-supported-data-types.html
                                         ["string" :type/Text]
                                         [:string :type/Text]
                                         [:STRING :type/Text]
                                         ["boolean" :type/Boolean]
                                         ["int" :type/Integer]
                                         ["long" :type/BigInteger]
                                         ["double" :type/Float]
                                         ["decimal(2, 10)" :type/Decimal]
                                         ["binary" :type/*]
                                         ["date" :type/Date]
                                         ["time" nil]
                                         ["timestamp" :type/DateTime]
                                         ["timestamptz" :type/DateTimeWithTZ]
                                         ;; MySQL federated table enum types
                                         ["enum('A','B')" :type/Text]
                                         ["enum('open','closed')" :type/Text]
                                         ["enum('active','inactive')" :type/Text]
                                         ;; nonsense
                                         ["fadlsjfldskajfl" nil]]]
    (testing (format "database-type %s" (pr-str database-type))
      (is (= exp-base-type
             (sql-jdbc.sync/database-type->base-type :redshift database-type))))))

(deftest ^:parallel type->database-type-test
  (testing "type->database-type multimethod returns correct Redshift types"
    (are [base-type expected] (= expected (driver/type->database-type :redshift base-type))
      :type/TextLike           [[:varchar 65535]]
      :type/Text               [[:varchar 65535]]
      :type/Integer            [:integer]
      :type/Float              [(keyword "double precision")]
      :type/Number             [:bigint]
      :type/Boolean            [:boolean]
      :type/Date               [:date]
      :type/DateTime           [:timestamp]
      :type/DateTimeWithTZ     [:timestamp-with-time-zone]
      :type/Time               [:time])))

(deftest ^:parallel describe-fields-pre-process-xf-removes-all-duplicates-test
  (testing "describe-fields-pre-process-xf removes ALL fields that have duplicate (table-schema, table-name, name)"
    (is (= [{:table-schema "public" :table-name "orders" :name "id" :database-type "integer"}
            {:table-schema "other" :table-name "users" :name "id" :database-type "integer"}]
           (into []
                 (sql-jdbc.describe-table/describe-fields-pre-process-xf :redshift nil)
                 [{:table-schema "public" :table-name "users" :name "id" :database-type "integer"}
                  {:table-schema "public" :table-name "users" :name "id" :database-type "bigint"}
                  {:table-schema "public" :table-name "orders" :name "id" :database-type "integer"}
                  {:table-schema "other" :table-name "users" :name "id" :database-type "integer"}
                  {:table-schema "public" :table-name "users" :name "name" :database-type "varchar"}
                  {:table-schema "public" :table-name "users" :name "name" :database-type "text"}])))))

(deftest ^:parallel alternate-config-options-test
  (testing "Can configure with either db or dbname"
    (let [options {:host "test.example.com"}]
      (is (= {:classname "com.amazon.redshift.jdbc42.Driver"
              :subprotocol "redshift"
              :subname "//test.example.com:/test-db"
              :ssl true
              :OpenSourceSubProtocolOverride false}
             (sql-jdbc.conn/connection-details->spec :redshift (assoc options :db "test-db"))))
      (is (= {:classname "com.amazon.redshift.jdbc42.Driver"
              :subprotocol "redshift"
              :subname "//test.example.com:/test-db"
              :ssl true
              :OpenSourceSubProtocolOverride false}
             (sql-jdbc.conn/connection-details->spec :redshift (assoc options :dbname "test-db"))))
      (is (= {:classname "com.amazon.redshift.jdbc42.Driver"
              :subprotocol "redshift"
              :subname "//test.example.com:/test-db"
              :ssl true
              :OpenSourceSubProtocolOverride false}
             (sql-jdbc.conn/connection-details->spec :redshift (assoc options :dbname "test-dbname" :db "test-db")))
          ":db should take precedence")))
  (testing "IAM auth type"
    (is (=? {:subprotocol "redshift:iam"}
            (sql-jdbc.conn/connection-details->spec :redshift {:host "test.example.com"
                                                               :db "test-db"
                                                               :auth-mode "iam-instance-profile"}))
        "auth-type should set subprotocol")))

;; Unfortunately testing IAM auth can't be done in CI because it depends on
;; running on an EC2 instance with a specific IAM role applied. So it's
;; got to be done manually! What a drag. Anyway these are the steps.

;; Create an IAM role that has AmazonRedshiftFullAccess
;; Launch an EC2 instance that has that role in the default security group
;; Create (or find an existing) Redshift "workgroup"

;; (As far as I can tell, "workgroup" is Amazon marketing speak for a database
;; server in a product they call "serverless" so they can't use the word "server"
;; for it despite that being obviously what it is.)

;; Make sure the Redshift workgroup is in the same security group as the EC2
;; instance. The workgroup should have a JDBC URL displayed in the infobox in
;; the AWS console. Replace "jdbc:redshift://" with "jdbc:redshift:iam//" and
;; put it in the connection string for metabase running on the EC2 instance.
;; It should populate the host, database name, and auth method, and if the IAM
;; role is working right, you should be able to Test Connection successfully.

;;; ------------------------------------------------ Real Sync Test ------------------------------------------------
;; This test uses real sync (not fake sync) to validate that fake sync produces equivalent metadata.
;; It uses a minimal dataset to keep sync time reasonable (~30s instead of ~6min for test-data).

(deftest real-sync-validation-test
  (mt/test-driver :redshift
    (testing "Forces a real sync for a minimal dataset to test real sync logic"
      ;; Disable fake sync for this test to force a real sync
      (tx/with-driver-supports-feature! [:redshift :test/use-fake-sync false]
        (mt/dataset (mt/dataset-definition "real-sync-validation"
                                           [["sync_test_table"
                                             [{:field-name "text_col" :base-type :type/Text}
                                              {:field-name "int_col" :base-type :type/Integer}]
                                             [["hello" 1]
                                              ["world" 2]]]])
          (testing "Table was synced with correct schema"
            (let [table (t2/select-one :model/Table :db_id (mt/id) :name "real_sync_validation_sync_test_table")]
              (is (some? table) "Table should exist")
              (is (= (redshift.tx/unique-session-schema) (:schema table)) "Schema should match session schema")))
          (testing "Fields were synced with correct types"
            (let [fields (t2/select [:model/Field :name :base_type :semantic_type]
                                    :table_id (mt/id :sync_test_table)
                                    :active true
                                    {:order-by [:database_position]})]
              (is (= 3 (count fields)) "Should have 3 fields (id + 2 defined)")
              (is (= "id" (:name (first fields))) "First field should be auto-generated PK")
              (is (= :type/PK (:semantic_type (first fields))) "PK should have :type/PK semantic type")
              (is (= :type/Text (:base_type (second fields))) "text_col should be :type/Text")
              (is (= :type/Integer (:base_type (nth fields 2))) "int_col should be :type/Integer"))))))))

;;; ---------------------------------------- Fake Sync Transformation Test ----------------------------------------
;; Tests the pure transformation functions that convert dbdefs to Table/Field row maps.
;; These are the "debuggable" pure functions separated from the stateful insertion code.

(deftest ^:parallel fake-sync-transformation-test
  (mt/test-driver :redshift
    (testing "dbdef->fake-sync-rows produces correct Table and Field row maps"
      (let [dbdef {:database-name "transform-test"
                   :table-definitions
                   [{:table-name "users"
                     :table-comment "User accounts"
                     :field-definitions
                     [{:field-name "name" :base-type :type/Text :field-comment "User name"}
                      {:field-name "age" :base-type :type/Integer}
                      {:field-name "org_id" :base-type :type/Integer :fk :organizations}]}
                    {:table-name "organizations"
                     :field-definitions
                     [{:field-name "org_name" :base-type :type/Text}]}]}
            rows  (@#'test.get-or-create/dbdef->fake-sync-rows :redshift 123 dbdef)]
        (testing "returns one entry per table"
          (is (= 2 (count rows)))
          (is (= ["users" "organizations"] (mapv :table-name rows))))
        (testing "table rows have correct structure"
          (let [users-table (:table-row (first rows))]
            (is (= 123 (:db_id users-table)))
            (is (= "transform_test_users" (:name users-table)))
            (is (= (redshift.tx/unique-session-schema) (:schema users-table)))
            (is (= "Users" (:display_name users-table)))
            (is (= "User accounts" (:description users-table)))
            (is (= "complete" (:initial_sync_status users-table)))))
        (testing "auto PK field is injected at position 0"
          (let [users-fields (:field-rows (first rows))
                pk-field     (first users-fields)]
            (is (= 4 (count users-fields)) "Should have 4 fields: auto PK + 3 defined")
            (is (= "id" (:name pk-field)))
            (is (= :type/PK (:semantic_type pk-field)))
            (is (= 0 (:position pk-field)))))
        (testing "user-defined fields have correct positions and types"
          (let [users-fields (:field-rows (first rows))
                name-field   (second users-fields)
                age-field    (nth users-fields 2)
                fk-field     (nth users-fields 3)]
            (is (= "name" (:name name-field)))
            (is (= 1 (:position name-field)))
            (is (= :type/Text (:base_type name-field)))
            (is (= "User name" (:description name-field)))
            (is (= "age" (:name age-field)))
            (is (= 2 (:position age-field)))
            (is (= :type/Integer (:base_type age-field)))
            (is (= "org_id" (:name fk-field)))
            (is (= 3 (:position fk-field)))
            (is (= :type/FK (:semantic_type fk-field)) "FK fields get :type/FK semantic type"))))))
  (testing "native type maps are handled correctly"
    (let [dbdef {:database-name "native-types"
                 :table-definitions
                 [{:table-name "binary_data"
                   :field-definitions
                   [{:field-name "raw_bytes"
                     :base-type {:native "VARBYTE"}
                     :effective-type :type/Text}
                    {:field-name "multi_driver"
                     :base-type {:natives {"redshift" "SUPER" "postgres" "JSONB"}}
                     :effective-type :type/JSON}]}]}
          rows  (@#'test.get-or-create/dbdef->fake-sync-rows :redshift 456 dbdef)
          fields (:field-rows (first rows))]
      (testing "{:native ...} form"
        (let [raw-field (second fields)] ; first is auto PK
          (is (= "VARBYTE" (:database_type raw-field)))
          (is (= :type/Text (:effective_type raw-field)))
          ;; When effective-type is provided, base_type uses it; otherwise would be :type/*
          (is (= :type/Text (:base_type raw-field)))))
      (testing "{:natives ...} form picks driver-specific type"
        (let [multi-field (nth fields 2)]
          (is (= "SUPER" (:database_type multi-field)))
          (is (= :type/JSON (:effective_type multi-field))))))))

(deftest ^:parallel set-role-statement-test
  (testing "set-role-statement should return a SET ROLE command, with the role quoted if it contains special characters"
    (mt/test-driver :redshift
      (sql-jdbc.execute/do-with-connection-with-options
       :redshift (mt/id) nil
       (fn [conn]
         (are [role expected] (= expected
                                 (driver.sql-jdbc/set-role-statement :redshift conn role))
           "MY_ROLE"                      "SET SESSION AUTHORIZATION MY_ROLE;"
           "ROLE123"                      "SET SESSION AUTHORIZATION ROLE123;"
           "lowercase_role"               "SET SESSION AUTHORIZATION lowercase_role;"
           "Role.123"                     "SET SESSION AUTHORIZATION \"Role.123\";"
           "$role"                        "SET SESSION AUTHORIZATION \"$role\";"
           "role\"; SELECT sleep(10); --" "SET SESSION AUTHORIZATION \"role\"\"; SELECT sleep(10); --\";"
           ;; None (special role in Postgres to revert back to login role; should not be quoted)
           "none"                         "SET SESSION AUTHORIZATION none;"
           "NONE"                         "SET SESSION AUTHORIZATION NONE;"))))))

(deftest ^:parallel exactly-named-schemas-agrees-with-filter-test
  (testing "when the inclusion filter names its schemas outright, membership decides exactly what the filter keeps"
    (let [candidates ["spectrum"
                      "2026_08_27_18_abc_schema"
                      "2026_08_27_18_abc_schema_extra"
                      "prefix_spectrum"
                      "spectrumx"
                      "SPECTRUM"
                      "other"
                      "with space"
                      "withxspace"
                      "hyphen-schema"
                      "hyphenxschema"
                      "unicodé"
                      "unicode"
                      "at@sign"
                      "atxsign"]]
      (doseq [patterns ["spectrum"
                        "spectrum,2026_08_27_18_abc_schema"
                        "  spectrum ,  2026_08_27_18_abc_schema  "
                        "spectrum,spectrum"
                        ;; legal Redshift schema names that carry no regex syntax
                        "with space"
                        "hyphen-schema"
                        "unicodé"
                        "at@sign"]]
        (testing (pr-str patterns)
          (let [named (#'redshift/exactly-named-schemas patterns)]
            (is (some? named))
            (doseq [candidate candidates]
              (is (= (driver.s/include-schema? patterns nil candidate)
                     (contains? (set named) candidate))
                  (pr-str candidate))))))))
  (testing "a filter that needs every schema to evaluate falls through to the unrestricted query"
    (are [patterns] (nil? (#'redshift/exactly-named-schemas patterns))
      nil
      ""
      "   "
      "test*"
      "*_schema"
      "spectrum,test*"
      "crazy\\*schema"
      "a.c"
      "a|b"
      "a$b"
      "a+b"
      "a(b)"
      "a[b]"
      "a^b"
      "a?b"
      ;; an interior empty segment names nothing, so it cannot stand in for the filter
      "spectrum,,other"))
  (testing "a trailing comma leaves no empty segment behind, so it still qualifies"
    (is (= ["spectrum"] (#'redshift/exactly-named-schemas "spectrum,")))))

(deftest ^:parallel regex-metacharacters-is-complete-test
  (testing "every character the guard admits really does compile to a regex matching only itself"
    ;; Pins the metacharacter enumeration itself: a character missing from it would be admitted here and show up as
    ;; a disagreement, rather than as a silently wrong `in (...)` against a real cluster.
    (let [chars (concat (map char (range 32 127)) [\é \ü \空])
          ;; the filter splits on commas, so a comma never reaches a segment
          chars (remove #{\,} chars)]
      (doseq [c chars
              :let [segment (str "a" c "c")
                    named   (#'redshift/exactly-named-schemas segment)]
              :when named]
        (testing (pr-str segment)
          (doseq [candidate [segment "abc" "axc" "ac" "aXc" "a" "other"]]
            (is (= (boolean (driver.s/include-schema? segment nil candidate))
                   (contains? (set named) candidate))
                (pr-str candidate))))))))

(deftest ^:parallel get-tables-sql-test
  (testing "named schemas are bound once per union branch"
    (let [[sql & params] (#'redshift/get-tables-sql ["spectrum" "sess"])]
      (is (= ["spectrum" "sess" "spectrum" "sess"] params))
      (is (= 2 (count (re-seq #"in \(\?, \?\)" sql))))))
  (testing "no named schemas leaves the query and its params untouched"
    (let [[sql & params] (#'redshift/get-tables-sql nil)]
      (is (empty? params))
      (is (not (str/includes? sql "nspname in")))
      (is (not (str/includes? sql "schemaname in")))))
  (testing "per-relation privilege calls are select-list expressions, never predicates"
    ;; As predicates the planner hoists them over the schema filter and they cost ~10s per sync. See the
    ;; comment in `get-tables-sql`.
    (let [[sql]           (#'redshift/get-tables-sql nil)
          predicate-lines (filter #(re-find #"^\s*(where|and)\b" %) (str/split-lines sql))]
      (is (str/includes? sql "as selectable"))
      (is (not-any? #(re-find #"has_(table|any_column)_privilege" %) predicate-lines)))))

(deftest ^:parallel describe-database-tables-drops-unselectable-test
  (testing "the query no longer filters on privilege, so the caller must, and only a boolean true passes"
    ;; The other half of the guard above: moving the privilege calls into the select list means an unreadable
    ;; relation now reaches Clojure, and this is the one place that drops it.
    (mt/with-temp [:model/Database db {:engine :redshift, :details {}}]
      (mt/with-dynamic-fn-redefs [sql-jdbc.execute/reducible-query
                                  (fn [_database _sql]
                                    (for [[nm selectable] [["readable" true]
                                                           ["unreadable" false]
                                                           ["missing" nil]
                                                           ["stringly" "false"]]]
                                      {:name nm, :schema "s", :type "table", :description nil, :selectable selectable}))]
        (is (= [{:name "readable", :schema "s", :description nil}]
               (into [] (#'redshift/describe-database-tables (driver.u/lib-database (:id db))))))))))

(deftest ^:parallel normalize-details-removes-irrelevant-fields
  (let [db {:details {:auth-mode "iam-instance-profile"
                      :username "glitchwitch"
                      :password "57121092-73d7-4294-a3df-4bd24f50e864"}}
        db2 {:details {:username "nullCh!LL"
                       :password "a1b32feb-8c7b-401d-9459-150c9fba9e12"}}
        normalized (driver/normalize-db-details :redshift db)
        normalized2 (driver/normalize-db-details :redshift db2)]
    (is (not (contains? normalized :username)))
    (is (not (contains? normalized :password)))
    (is (not (contains? normalized2 :username)))
    (is (not (contains? normalized2 :password)))))

(deftest ^:parallel url-building-details-reject-separators-test
  (doseq [details [{:host "r.example.com" :port 5439 :user "u" :db "a?b"}]]
    (testing (pr-str details)
      (is (=? {:status-code 400}
              (try (driver.u/validate-connection-parameters! :redshift details)
                   nil
                   (catch clojure.lang.ExceptionInfo e
                     (ex-data e))))))))

;;; ---------------------------------------- Workspace provisioning ----------------------------------------------

(defn- try-execute!
  "Run `sql` against `spec`, logging exceptions at warn level. For cleanup
   paths where the object may not exist *or* where a residual catalog row
   (the very class of bug GHY-3709 covers) might prevent a successful drop.
   Logging instead of swallowing surfaces orphan-role accumulation on CI."
  [spec sql]
  (try (jdbc/execute! spec [sql])
       (catch Throwable t
         (log/warnf t "Test cleanup failed: %s" sql))))

(deftest ^:synchronized workspace-precondition-alter-default-privileges-test
  ;; Redshift mirror of `metabase.driver.postgres-test/workspace-precondition-alter-default-privileges-test`,
  ;; covering GHY-3709. We simulate the prod failure mode by:
  ;;   - creating a non-superuser "tenant" role,
  ;;   - seeding a schema with a table whose owner is a different role,
  ;;   - connecting as the tenant role and running the pre-flight assert.
  ;;
  ;; The assert must throw with status 412, since the tenant role can neither
  ;; impersonate the foreign owner nor flip to superuser at runtime. Once admin
  ;; reassigns the table to the tenant role, the assert must pass.
  ;;
  ;; Note: Redshift's impersonation graph collapses to "current_user == owner
  ;; OR current_user is superuser" -- there is no working `pg_has_role(...)`
  ;; on RA3 clusters. The PG mirror grants role membership instead; here we
  ;; ALTER OWNER to dodge the missing-overload problem.
  (mt/test-driver :redshift
    (let [admin-spec (sql-jdbc.conn/connection-details->spec :redshift (tx/dbdef->connection-details :redshift))
          suffix     (u/lower-case-en (mt/random-name))
          tenant     (str "ws_pre_adp_tenant_" suffix)
          owner      (str "ws_pre_adp_owner_" suffix)
          schema     (str "ws_pre_adp_schema_" suffix)
          table      (str "ws_pre_adp_t_" suffix)
          password   "Pwd_ws_pre_adp_1!"]
      (try
        (execute! (str
                   (format "CREATE USER \"%s\" WITH PASSWORD '%s';%n"  tenant password)
                   (format "CREATE USER \"%s\" WITH PASSWORD '%s';%n"  owner password)
                   (format "CREATE SCHEMA \"%s\";%n"                   schema)
                   (format "GRANT USAGE ON SCHEMA \"%s\" TO \"%s\";%n" schema tenant)
                   (format "CREATE TABLE \"%s\".\"%s\" (id INTEGER);%n" schema table)
                   ;; Reassign the table to a different role so tenant doesn't own it.
                   (format "ALTER TABLE \"%s\".\"%s\" OWNER TO \"%s\";%n" schema table owner)))
        (sql-jdbc.conn/with-connection-spec-for-testing-connection
         [tenant-spec [:redshift (assoc (tx/dbdef->connection-details :redshift)
                                        :user tenant
                                        :password password)]]
          (testing "throws when a relation in the input schema is owned by an unmemberable role"
            (is (thrown-with-msg?
                 clojure.lang.ExceptionInfo
                 #"not a member of \d+ role"
                 (redshift/assert-can-alter-default-privileges! tenant-spec schema))))
          (testing "passes once the foreign-owned object is reassigned to the tenant"
            (jdbc/execute! admin-spec
                           [(format "ALTER TABLE \"%s\".\"%s\" OWNER TO \"%s\""
                                    schema table tenant)])
            (is (nil? (redshift/assert-can-alter-default-privileges! tenant-spec schema)))))
        (finally
          (try-execute! admin-spec (format "DROP SCHEMA IF EXISTS \"%s\" CASCADE" schema))
          (try-execute! admin-spec (format "DROP OWNED BY \"%s\""                 owner))
          (try-execute! admin-spec (format "DROP USER IF EXISTS \"%s\""           tenant))
          (try-execute! admin-spec (format "DROP USER IF EXISTS \"%s\""           owner)))))))

(deftest ^:synchronized workspace-precondition-foreign-default-acl-grantor-test
  ;; The other half of GHY-3709: a `pg_default_acl` row owned by a role the
  ;; tenant cannot impersonate must be caught at grant time. If we let
  ;; provisioning through, destroy-time REVOKE has no way to drop that row
  ;; and `DROP USER` fails -- which is exactly the production error reported
  ;; on workspace 69.
  (mt/test-driver :redshift
    (let [admin-spec (sql-jdbc.conn/connection-details->spec :redshift (tx/dbdef->connection-details :redshift))
          suffix     (u/lower-case-en (mt/random-name))
          tenant     (str "ws_pre_facl_tenant_" suffix)
          grantor    (str "ws_pre_facl_grantor_" suffix)
          schema     (str "ws_pre_facl_schema_" suffix)
          dummy      (str "ws_pre_facl_dummy_" suffix)
          password   "Pwd_ws_pre_facl_1!"]
      (try
        (execute! (str
                   (format "CREATE USER \"%s\" WITH PASSWORD '%s';%n"  tenant password)
                   (format "CREATE USER \"%s\" WITH PASSWORD '%s' CREATEUSER;%n" grantor password)
                   (format "CREATE USER \"%s\" WITH PASSWORD '%s';%n"  dummy password)
                   (format "CREATE SCHEMA \"%s\" AUTHORIZATION \"%s\";%n" schema grantor)
                   (format "GRANT USAGE ON SCHEMA \"%s\" TO \"%s\";%n" schema tenant)))
        ;; Connect as the foreign grantor to seed a pg_default_acl row owned by them.
        (sql-jdbc.conn/with-connection-spec-for-testing-connection
         [grantor-spec [:redshift (assoc (tx/dbdef->connection-details :redshift)
                                         :user grantor
                                         :password password)]]
          (jdbc/execute! grantor-spec
                         [(format "ALTER DEFAULT PRIVILEGES IN SCHEMA \"%s\" GRANT SELECT ON TABLES TO \"%s\""
                                  schema dummy)]))
        (sql-jdbc.conn/with-connection-spec-for-testing-connection
         [tenant-spec [:redshift (assoc (tx/dbdef->connection-details :redshift)
                                        :user tenant
                                        :password password)]]
          (testing "throws when the schema carries a pre-existing default-priv row from a foreign grantor"
            (is (thrown-with-msg?
                 clojure.lang.ExceptionInfo
                 #"not a member of \d+ role"
                 (redshift/assert-can-alter-default-privileges! tenant-spec schema)))))
        (finally
          ;; Revoke the seeded default-priv as the grantor (only they can).
          (sql-jdbc.conn/with-connection-spec-for-testing-connection
           [grantor-spec [:redshift (assoc (tx/dbdef->connection-details :redshift)
                                           :user grantor
                                           :password password)]]
            (try-execute! grantor-spec
                          (format "ALTER DEFAULT PRIVILEGES IN SCHEMA \"%s\" REVOKE ALL ON TABLES FROM \"%s\""
                                  schema dummy)))
          (try-execute! admin-spec (format "DROP SCHEMA IF EXISTS \"%s\" CASCADE" schema))
          ;; Flush any residual catalog rows referencing these test roles -- the
          ;; whole point of this test is the case where DROP USER would fail on
          ;; lingering default-priv entries, so cleanup must be belt-and-
          ;; suspenders to keep CI re-runs from accumulating orphan roles.
          (try-execute! admin-spec (format "DROP OWNED BY \"%s\""                 grantor))
          (try-execute! admin-spec (format "DROP OWNED BY \"%s\""                 dummy))
          (try-execute! admin-spec (format "DROP USER IF EXISTS \"%s\""           tenant))
          (try-execute! admin-spec (format "DROP USER IF EXISTS \"%s\""           grantor))
          (try-execute! admin-spec (format "DROP USER IF EXISTS \"%s\""           dummy)))))))

(deftest ^:synchronized workspace-destroy-survives-foreign-grantor-default-priv-test
  ;; GHY-3709 destroy-path integration test (Redshift counterpart to the PG test
  ;; of the same name). PG sidesteps this via `DROP OWNED BY <iso-user>`, which
  ;; removes default-priv ACL entries where the iso-user is grantee regardless
  ;; of grantor. Redshift has no equivalent, so destroy has to enumerate
  ;; `pg_default_acl` and issue `ALTER DEFAULT PRIVILEGES FOR USER <grantor>
  ;; REVOKE` per discovered (grantor, schema) pair before `DROP USER`.
  ;;
  ;; Repro shape:
  ;;   1. Provision an iso-user via `init-workspace-isolation!`.
  ;;   2. Connect as a foreign role (not the current connection user) and
  ;;      `ALTER DEFAULT PRIVILEGES IN SCHEMA <s> GRANT SELECT ON TABLES TO
  ;;      <iso-user>` -- catalog row is owned by that foreign grantor.
  ;;   3. Run `destroy-workspace-isolation!`. Without the fix, `DROP USER`
  ;;      fails with "user cannot be dropped because some objects depend on
  ;;      it / privileges for default privileges on new relations belonging
  ;;      to user <grantor> in schema <s>". With the fix, destroy enumerates
  ;;      the row, REVOKEs it FOR USER the grantor, and DROP USER succeeds.
  (mt/test-driver :redshift
    (let [admin-spec (sql-jdbc.conn/connection-details->spec :redshift (tx/dbdef->connection-details :redshift))
          suffix     (u/lower-case-en (mt/random-name))
          grantor    (str "ws_dest_grantor_" suffix)
          schema     (str "ws_dest_schema_" suffix)
          password   "Pwd_ws_dest_1!"
          workspace  {:id   (rand-int Integer/MAX_VALUE)
                      :name (str "wsd-dest-foreign-" suffix)}]
      (try
        (execute! (str
                   (format "CREATE USER \"%s\" WITH PASSWORD '%s' CREATEUSER;%n" grantor password)
                   (format "CREATE SCHEMA \"%s\" AUTHORIZATION \"%s\";%n"        schema grantor)))
        (let [workspace+det  (merge workspace (driver/workspace-isolation-details :redshift (mt/db) workspace))
              ;; the shared test cluster's `public` may grant CREATE to PUBLIC, which init refuses: not this test's to change
              _              (mt/with-dynamic-fn-redefs [redshift/check-no-public-create-in-cluster! (constantly nil)]
                               (driver/init-workspace-isolation! :redshift (mt/db) workspace+det))
              iso-user       (-> workspace+det :database_details :user)]
          (try
            ;; Seed the foreign-grantor default-priv: connect as the foreign role
            ;; and issue ALTER DEFAULT PRIVILEGES so the resulting pg_default_acl
            ;; row's grantor (defacluser) is the foreign role, not current_user.
            ;; This is the exact production shape that reproduced GHY-3709.
            (sql-jdbc.conn/with-connection-spec-for-testing-connection
             [grantor-spec [:redshift (assoc (tx/dbdef->connection-details :redshift)
                                             :user grantor
                                             :password password)]]
              (jdbc/execute! grantor-spec
                             [(format "ALTER DEFAULT PRIVILEGES IN SCHEMA \"%s\" GRANT SELECT ON TABLES TO \"%s\""
                                      schema iso-user)]))
            (testing "destroy completes without error despite foreign-grantor default-priv row"
              (is (some? (driver/destroy-workspace-isolation! :redshift (mt/db) workspace+det))))
            (testing "iso-user is gone from pg_user after destroy"
              (is (empty? (jdbc/query admin-spec ["SELECT 1 FROM pg_user WHERE usename = ?" iso-user]))))
            (finally
              ;; Belt-and-suspenders: if destroy raised, the iso-user may still
              ;; exist with the foreign-grantor row still pinned to it. Revoke
              ;; as the grantor (only they can drop their own default-priv) and
              ;; force-drop the iso-user so CI re-runs don't accumulate orphans.
              (try
                (sql-jdbc.conn/with-connection-spec-for-testing-connection
                 [grantor-spec [:redshift (assoc (tx/dbdef->connection-details :redshift)
                                                 :user grantor
                                                 :password password)]]
                  (try-execute! grantor-spec
                                (format "ALTER DEFAULT PRIVILEGES IN SCHEMA \"%s\" REVOKE ALL ON TABLES FROM \"%s\""
                                        schema iso-user)))
                (catch Throwable t
                  (log/warn t "Test cleanup: connecting as foreign grantor failed")))
              (try-execute! admin-spec (format "DROP OWNED BY \"%s\""       iso-user))
              (try-execute! admin-spec (format "DROP USER IF EXISTS \"%s\"" iso-user)))))
        (finally
          (try-execute! admin-spec (format "DROP SCHEMA IF EXISTS \"%s\" CASCADE" schema))
          (try-execute! admin-spec (format "DROP OWNED BY \"%s\""                  grantor))
          (try-execute! admin-spec (format "DROP USER IF EXISTS \"%s\""            grantor)))))))

(deftest ^:synchronized workspace-public-create-schemas-live-test
  ;; every live init stubs out the PUBLIC CREATE check, because the shared cluster's `public` may grant CREATE to
  ;; PUBLIC; this runs its catalog query on the cluster, with search_path pinned as init pins it
  (mt/test-driver :redshift
    (let [admin-spec (sql-jdbc.conn/connection-details->spec :redshift (tx/dbdef->connection-details :redshift))
          schema     (str "ws_public_create_" (u/lower-case-en (mt/random-name)))]
      (try
        (execute! "CREATE SCHEMA \"%s\"; GRANT CREATE ON SCHEMA \"%s\" TO PUBLIC;" schema schema)
        (testing "the unfiltered svv_schema_privileges query runs under search_path pg_catalog and finds the grant"
          (jdbc/with-db-transaction [conn admin-spec]
            (#'redshift/start-workspace-transaction! conn)
            (is (some #{schema} (#'redshift/public-create-schemas conn)))))
        (finally
          (try-execute! admin-spec (format "DROP SCHEMA IF EXISTS \"%s\" CASCADE" schema)))))))

(defn- drop-database! [admin-spec db-name]
  ;; Redshift's DROP DATABASE has no IF EXISTS, and it cannot run in a transaction block
  (jdbc/execute! admin-spec [(format "DROP DATABASE \"%s\"" db-name)] {:transaction? false}))

(defn- public-create-test-db-name
  "A name for the database that [[workspace-public-create-other-database-live-test]] creates. It carries the creation
  time in epoch seconds, so a later run can tell a leaked database from one a concurrent CI job is still using.
  Redshift database names are at most 64 characters."
  []
  (format "ws_pcdb_%d_%s" (.getEpochSecond (java.time.Instant/now)) (u/lower-case-en (mt/random-name))))

(def ^:private public-create-test-db-pattern
  #"ws_pcdb_(\d+)_[a-z]+")

(defn- public-create-test-database?
  "Is `db-name` a temporary database created by [[workspace-public-create-other-database-live-test]]?"
  [db-name]
  (boolean (or (str/starts-with? db-name "ws_pc_db_")
               (re-matches public-create-test-db-pattern db-name))))

(defn- leaked-public-create-database?
  "Is `db-name` a database that an earlier run of [[workspace-public-create-other-database-live-test]] left behind?
  A `ws_pc_db_` name comes from a run whose cleanup always failed; a `ws_pcdb_` name counts once it is 3 hours old."
  [db-name]
  (or (str/starts-with? db-name "ws_pc_db_")
      (when-let [[_ created] (re-matches public-create-test-db-pattern db-name)]
        (< (parse-long created)
           (- (.getEpochSecond (java.time.Instant/now)) (* 3 60 60))))))

(defn- drop-leaked-public-create-databases!
  "Drop every database on the cluster that [[leaked-public-create-database?]] matches. The cluster allows 64
  databases, and leaked ones fill it until CREATE DATABASE fails."
  [admin-spec]
  (doseq [{db-name :datname} (jdbc/query admin-spec ["SELECT datname FROM pg_database"])
          :when (leaked-public-create-database? db-name)]
    (log/infof "Dropping leaked test database %s" db-name)
    ;; a concurrent CI job may still be using it
    (try (drop-database! admin-spec db-name)
         (catch Throwable t
           (log/warnf t "Could not drop leaked test database %s" db-name)))))

(defn- check-no-public-create-excluding-peer-test-dbs!
  "Run `redshift/check-no-public-create-in-cluster!` while skipping other runs' temporary test databases. Concurrent CI
  jobs on the shared Redshift cluster create and drop their own temporary databases mid-check, which can otherwise make
  a vanished peer database show up in `:unverifiable` or hold a connection that blocks the peer's `DROP DATABASE`. Our
  own `own-db-name` and every permanent database are still checked."
  [database conn own-db-name]
  (let [orig-local-databases (mt/original-fn #'redshift/local-databases)]
    (mt/with-dynamic-fn-redefs
      [redshift/local-databases (fn [c]
                                  (remove #(and (not= % own-db-name) (public-create-test-database? %))
                                          (orig-local-databases c)))]
      (#'redshift/check-no-public-create-in-cluster! database conn))))

(deftest ^:synchronized workspace-public-create-other-database-live-test
  ;; a new database's `public` grants CREATE to PUBLIC by default, and every user may connect to it: init must find
  ;; it from a connection to another database
  (mt/test-driver :redshift
    (let [admin-spec (sql-jdbc.conn/connection-details->spec :redshift (tx/dbdef->connection-details :redshift))
          db2-name   (public-create-test-db-name)]
      (drop-leaked-public-create-databases! admin-spec)
      (try
        ;; CREATE DATABASE cannot run in a transaction block
        (jdbc/execute! admin-spec [(format "CREATE DATABASE \"%s\"" db2-name)] {:transaction? false})
        (let [error (try
                      (jdbc/with-db-transaction [conn admin-spec]
                        (#'redshift/start-workspace-transaction! conn)
                        (check-no-public-create-excluding-peer-test-dbs! (mt/db) conn db2-name))
                      nil
                      (catch clojure.lang.ExceptionInfo e
                        e))]
          (testing "init's check refuses with a 412 naming the other database's `public`"
            (is (=? {:status-code 412} (ex-data error)))
            (is (some #{(str db2-name ".public")} (:schemas (ex-data error))))
            (is (not (some #{db2-name} (:unverifiable (ex-data error)))))
            (is (empty? (:unverifiable (ex-data error))))
            (is (str/includes? (ex-message error)
                               (format "`REVOKE CREATE ON SCHEMA \"public\" FROM PUBLIC;` in database \"%s\"" db2-name)))))
        (finally
          (let [drop-error (try (drop-database! admin-spec db2-name)
                                nil
                                (catch Throwable t
                                  t))]
            (is (nil? drop-error)
                (format (str "Could not drop test database %s: %s. It stays on the shared Redshift cluster, which "
                             "allows 64 databases; leaked databases fill it until every run's CREATE DATABASE fails.")
                        db2-name
                        (some-> drop-error ex-message)))))))))

(deftest ^:synchronized workspace-grant-refuses-public-writes-live-test
  (mt/test-driver :redshift
    (let [admin-spec (sql-jdbc.conn/connection-details->spec :redshift (tx/dbdef->connection-details :redshift))
          schema     (str "ws_public_write_" (u/lower-case-en (mt/random-name)))
          workspace  {:id 1, :database_details {:user (str "ws_public_write_user_" (u/lower-case-en (mt/random-name)))}}]
      (try
        (execute! "CREATE SCHEMA \"%s\"; CREATE TABLE \"%s\".t (i int); GRANT INSERT ON \"%s\".t TO PUBLIC;"
                  schema schema schema)
        (testing "grant refuses with a 412 naming the table PUBLIC may write to"
          (is (=? {:status-code 412, :schema schema, :objects ["t"]}
                  (try
                    (driver/grant-workspace-read-access! :redshift (mt/db) workspace [schema])
                    nil
                    (catch clojure.lang.ExceptionInfo e
                      (ex-data e))))))
        (finally
          (try-execute! admin-spec (format "DROP SCHEMA IF EXISTS \"%s\" CASCADE" schema)))))))

(deftest ^:synchronized workspace-block-logins-live-test
  (mt/test-driver :redshift
    (let [admin-spec (sql-jdbc.conn/connection-details->spec :redshift (tx/dbdef->connection-details :redshift))
          user       (str "ws_block_logins_" (u/lower-case-en (mt/random-name)))
          password   "Pwd_ws_block_1!"
          user-spec  (sql-jdbc.conn/connection-details->spec
                      :redshift (assoc (tx/dbdef->connection-details :redshift) :user user :password password))]
      (try
        (execute! "CREATE USER \"%s\" WITH PASSWORD '%s'" user password)
        (testing "control: the user can log in"
          (is (= [{:one 1}] (jdbc/query user-spec ["SELECT 1 AS one"]))))
        (testing "Redshift accepts the statement that blocks logins"
          (is (nil? (#'redshift/block-logins! admin-spec user))))
        (testing "and the user can no longer log in"
          (is (thrown? java.sql.SQLException (jdbc/query user-spec ["SELECT 1 AS one"]))))
        (finally
          (try-execute! admin-spec (format "DROP USER IF EXISTS \"%s\"" user)))))))

(deftest ^:synchronized workspace-destroy-leaves-no-user-and-no-session-live-test
  (mt/test-driver :redshift
    (let [admin-spec (sql-jdbc.conn/connection-details->spec :redshift (tx/dbdef->connection-details :redshift))
          suffix     (u/lower-case-en (mt/random-name))
          workspace  {:id (rand-int Integer/MAX_VALUE), :name (str "wsd-dest-session-" suffix)}
          workspace  (merge workspace (driver/workspace-isolation-details :redshift (mt/db) workspace))
          {iso-user :user, password :password} (:database_details workspace)
          user-spec  (sql-jdbc.conn/connection-details->spec
                      :redshift (assoc (tx/dbdef->connection-details :redshift) :user iso-user :password password))]
      ;; the shared test cluster's `public` may grant CREATE to PUBLIC, which init refuses: not this test's to change
      (mt/with-dynamic-fn-redefs [redshift/check-no-public-create-in-cluster! (constantly nil)]
        (driver/init-workspace-isolation! :redshift (mt/db) workspace))
      (try
        (sql-jdbc.execute/do-with-connection-with-options
         :redshift user-spec nil
         (fn [^java.sql.Connection held]
           (testing "control: the workspace user has an open session"
             (jdbc/query {:connection held} ["SELECT 1"])
             (is (seq (jdbc/query admin-spec ["SELECT 1 FROM stv_sessions WHERE TRIM(user_name) = ?" iso-user]))))
           (driver/destroy-workspace-isolation! :redshift (mt/db) workspace)
           (testing "teardown leaves no workspace user"
             (is (empty? (jdbc/query admin-spec ["SELECT 1 FROM pg_user WHERE usename = ?" iso-user]))))
           (testing "and no session of it"
             (is (empty? (jdbc/query admin-spec ["SELECT 1 FROM stv_sessions WHERE TRIM(user_name) = ?" iso-user]))))))
        (finally
          (try-execute! admin-spec (format "DROP SCHEMA IF EXISTS \"%s\" CASCADE" (:schema workspace)))
          (try-execute! admin-spec (format "DROP USER IF EXISTS \"%s\"" iso-user)))))))

(deftest ^:synchronized workspace-init-refuses-non-superuser-login-live-test
  (mt/test-driver :redshift
    (let [admin-spec (sql-jdbc.conn/connection-details->spec :redshift (tx/dbdef->connection-details :redshift))
          suffix     (u/lower-case-en (mt/random-name))
          login      (str "ws_plain_admin_" suffix)
          password   "Pwd_ws_plain_1!"
          workspace  {:id (rand-int Integer/MAX_VALUE), :name (str "wsd-plain-admin-" suffix)}
          workspace  (merge workspace (driver/workspace-isolation-details :redshift (mt/db) workspace))
          iso-user   (-> workspace :database_details :user)]
      (try
        (execute! "CREATE USER \"%s\" WITH PASSWORD '%s'" login password)
        (mt/with-temp [:model/Database database {:engine  :redshift
                                                 :details (assoc (tx/dbdef->connection-details :redshift)
                                                                 :user login :password password)}]
          (let [error (try
                        (driver/init-workspace-isolation! :redshift database workspace)
                        nil
                        (catch clojure.lang.ExceptionInfo e
                          e))]
            (testing "init refuses an admin login that is not a superuser with a 412 that needs no teardown"
              (is (=? {:status-code 412, :workspace/cleanup? false} (ex-data error)))
              (is (re-find #"need a superuser admin login" (str (ex-message error)))))
            (testing "and leaves no workspace user and no workspace schema"
              (is (empty? (jdbc/query admin-spec ["SELECT 1 FROM pg_user WHERE usename = ?" iso-user])))
              (is (empty? (jdbc/query admin-spec ["SELECT 1 FROM pg_namespace WHERE nspname = ?" (:schema workspace)]))))))
        (finally
          (try-execute! admin-spec (format "DROP SCHEMA IF EXISTS \"%s\" CASCADE" (:schema workspace)))
          (try-execute! admin-spec (format "DROP USER IF EXISTS \"%s\"" iso-user))
          (try-execute! admin-spec (format "DROP USER IF EXISTS \"%s\"" login)))))))

(deftest ^:synchronized workspace-destroy-revokes-schema-only-grants-test
  ;; `DROP USER` fails with `user ... cannot be dropped because the user has a
  ;; privilege on some object` when the iso-user holds a schema-level USAGE
  ;; grant on a schema with no relations: destroy used to discover schemas to
  ;; revoke via `svv_relation_privileges` only, which cannot surface
  ;; schema-level grants when the schema has no tables. The production grant
  ;; path (`grant-workspace-read-access!`) issues `GRANT USAGE` per input
  ;; schema, so any input schema without tables (or whose tables were dropped
  ;; after provisioning) reproduces this.
  (mt/test-driver :redshift
    (let [admin-spec (sql-jdbc.conn/connection-details->spec :redshift (tx/dbdef->connection-details :redshift))
          suffix     (u/lower-case-en (mt/random-name))
          schema     (str "ws_empty_schema_" suffix)
          workspace  {:id   (rand-int Integer/MAX_VALUE)
                      :name (str "wsd-dest-empty-" suffix)}]
      (try
        (execute! (format "CREATE SCHEMA \"%s\"" schema))
        (let [workspace (merge workspace (driver/workspace-isolation-details :redshift (mt/db) workspace))
              ;; the shared test cluster's `public` may grant CREATE to PUBLIC, which init refuses: not this test's to change
              _         (mt/with-dynamic-fn-redefs [redshift/check-no-public-create-in-cluster! (constantly nil)]
                          (driver/init-workspace-isolation! :redshift (mt/db) workspace))
              iso-user  (-> workspace :database_details :user)]
          (try
            (jdbc/execute! admin-spec [(format "GRANT USAGE ON SCHEMA \"%s\" TO \"%s\"" schema iso-user)])
            (testing "destroy completes despite a schema-level-only grant on an empty schema"
              (is (some? (driver/destroy-workspace-isolation! :redshift (mt/db) workspace))))
            (testing "iso-user is gone from pg_user after destroy"
              (is (empty? (jdbc/query admin-spec ["SELECT 1 FROM pg_user WHERE usename = ?" iso-user]))))
            (finally
              (try-execute! admin-spec (format "DROP OWNED BY \"%s\""       iso-user))
              (try-execute! admin-spec (format "DROP USER IF EXISTS \"%s\"" iso-user)))))
        (finally
          (try-execute! admin-spec (format "DROP SCHEMA IF EXISTS \"%s\" CASCADE" schema)))))))

(deftest ^:parallel discrete-percentile-test
  (testing "Redshift's only discrete percentile aggregate is APPROXIMATE PERCENTILE_DISC"
    (sql.qp-test-util/test-percentile-sql
     {:engine :redshift}
     (-> sql.qp-test-util/standard-percentile-sql
         (update :discrete-percentile #(str "APPROXIMATE " %))
         (update :discrete-median #(str "APPROXIMATE " %))))))

(deftest percentile-disc-group-limit-error-test
  (let [group-limit-error "ERROR: GROUP BY limit for approximate percentile_disc exceeded."
        other-error       "ERROR: relation \"venues\" does not exist"
        prepared          (fn [message]
                            (reify java.sql.PreparedStatement
                              (executeQuery [_]
                                (throw (java.sql.SQLException. ^String message)))))
        statement         (fn [message]
                            (reify java.sql.Statement
                              (execute [_ _sql]
                                (throw (java.sql.SQLException. ^String message)))))]
    (testing "the error for a discrete percentile with too many groups says what to change"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo
                            #"Redshift limits the number of groups a discrete median or percentile can have"
                            (sql-jdbc.execute/execute-prepared-statement! :redshift (prepared group-limit-error))))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo
                            #"Redshift limits the number of groups a discrete median or percentile can have"
                            (sql-jdbc.execute/execute-statement! :redshift (statement group-limit-error) "SELECT 1"))))
    (testing "other errors are thrown as they are"
      (is (thrown-with-msg? java.sql.SQLException
                            #"relation \"venues\" does not exist"
                            (sql-jdbc.execute/execute-prepared-statement! :redshift (prepared other-error))))
      (is (thrown-with-msg? java.sql.SQLException
                            #"relation \"venues\" does not exist"
                            (sql-jdbc.execute/execute-statement! :redshift (statement other-error) "SELECT 1"))))))

;;; ------------------------------ Workspace provisioning: generated SQL, no Redshift ------------------------------

(defn- run-with-fake-jdbc
  "Calls `(f)` with JDBC replaced, so that no Redshift is needed. A query returns `(answer sql)`. Returns
  `{:log [...], :error throwable-or-nil}`: `:log` holds every query, as `[:query sql params]`, every statement run,
  as `[:execute sql]`, every rollback, as `[:rollback]`, and every pooled connection discarded, as `[:discard]`, in
  order.

  Options: `:batch-error`, thrown by `executeBatch`; `:real-transaction?`, to run the real `jdbc/db-transaction*` on
  the fake connection; `:commit-error`, thrown by that connection's `commit`; `:rollback-error`, thrown by that
  connection's `rollback`."
  ([answer f]
   (run-with-fake-jdbc answer f {}))
  ([answer f {:keys [batch-error real-transaction? commit-error rollback-error]}]
   (let [log        (atom [])
         autocommit (atom true)
         stmt       (reify java.sql.Statement
                      (addBatch [_ sql] (swap! log conj [:execute sql]))
                      (executeBatch [_] (if batch-error (throw batch-error) (int-array 0)))
                      (close [_]))
         ;; a c3p0 proxy, so that `discard-pooled-connection!` acts on it
         conn       (reify com.mchange.v2.c3p0.C3P0ProxyConnection
                      (rawConnectionOperation [_ _method _target _args]
                        (swap! log conj [:discard])
                        nil)
                      (createStatement [_] stmt)
                      (getAutoCommit [_] @autocommit)
                      (setAutoCommit [_ v] (reset! autocommit v))
                      (getMetaData [_] (reify java.sql.DatabaseMetaData
                                         (supportsTransactionIsolationLevel [_ _] true)))
                      (getTransactionIsolation [_] java.sql.Connection/TRANSACTION_READ_COMMITTED)
                      (setTransactionIsolation [_ _])
                      (setHoldability [_ _])
                      (isReadOnly [_] false)
                      (setReadOnly [_ _])
                      (commit [_]
                        (when commit-error (throw commit-error)))
                      (rollback [_]
                        (swap! log conj [:rollback])
                        (when rollback-error (throw rollback-error)))
                      (close [_]))
         run        (fn []
                      (mt/with-dynamic-fn-redefs [jdbc/query                               (fn [_conn [sql & params]]
                                                                                             (swap! log conj [:query sql (vec params)])
                                                                                             (answer sql))
                                                  jdbc/execute!                            (fn [_conn [sql]]
                                                                                             (swap! log conj [:execute sql])
                                                                                             [0])
                                                  sql-jdbc.conn/db->pooled-connection-spec (constantly {:connection conn})
                                                  driver.u/lib-database                    identity]
                        (try (f) nil (catch Throwable e e))))
         error      (if real-transaction?
                      (run)
                      (mt/with-dynamic-fn-redefs [jdbc/db-transaction* (fn [_db func & _] (func {:connection conn}))]
                        (run)))]
     {:log @log, :error error})))

(def ^:private usesuper-query
  "SELECT usesuper FROM pg_user WHERE usename = current_user")

(defn- answer-with
  "An `answer` for [[run-with-fake-jdbc]]: rows for the queries whose SQL contains one of the keys of `rows-by-table`,
  none for the rest. The admin connection's login is a superuser unless `rows-by-table` answers [[usesuper-query]]."
  [rows-by-table]
  (fn [sql]
    (if (= usesuper-query sql)
      (get rows-by-table usesuper-query [{:usesuper true}])
      (or (some (fn [[table rows]] (when (str/includes? sql table) rows)) rows-by-table)
          []))))

(def ^:private unit-workspace
  {:id               1
   :schema           "mb__isolation_ws_1"
   :database_details {:user "mb__isolation_user_1", :password "pa'ss"}})

(defn- executed [log]
  (keep (fn [[kind sql]] (when (= :execute kind) sql)) log))

(deftest workspace-init-sql-test
  (testing "init pins search_path, then creates the schema and the user, and grants on the schema"
    (let [{:keys [log error]} (run-with-fake-jdbc
                               (answer-with {})
                               #(driver/init-workspace-isolation! :redshift {:id 1} unit-workspace))]
      (is (nil? error))
      (is (= ["SET LOCAL search_path TO pg_catalog"
              "CREATE SCHEMA \"mb__isolation_ws_1\""
              "CREATE USER \"mb__isolation_user_1\" WITH PASSWORD 'pa''ss'"
              "GRANT USAGE, CREATE ON SCHEMA \"mb__isolation_ws_1\" TO \"mb__isolation_user_1\""]
             (executed log))))))

(deftest workspace-init-requires-superuser-test
  (testing "init passes the check when the admin connection's login is a superuser"
    (let [{:keys [log error]} (run-with-fake-jdbc
                               (answer-with {})
                               #(driver/init-workspace-isolation! :redshift {:id 1} unit-workspace))]
      (is (nil? error))
      (is (some #{[:query usesuper-query []]} log))))
  (testing "init refuses a login that is not a superuser with a 412, before any other check or change"
    (let [{:keys [log error]} (run-with-fake-jdbc
                               (answer-with {usesuper-query [{:usesuper false}]})
                               #(driver/init-workspace-isolation! :redshift {:id 1} unit-workspace))]
      (is (= {:status-code 412, :workspace/cleanup? false} (ex-data error)))
      (is (= (str "Workspaces on Redshift need a superuser admin login. Only a superuser can end the sessions of "
                  "another user, which teardown must do. A login that is not a superuser may not see every grant to "
                  "PUBLIC in every database, which init must check. Connect the database with a superuser login and "
                  "retry.")
             (ex-message error)))
      (is (= [[:execute "SET LOCAL search_path TO pg_catalog"] [:query usesuper-query []]] log))))
  (testing "a failure to read the superuser flag is marked so that the caller does not tear down"
    (let [{:keys [log error]} (run-with-fake-jdbc
                               (fn [sql]
                                 (if (= usesuper-query sql)
                                   (throw (java.sql.SQLException. "permission denied for relation pg_user" "42501"))
                                   []))
                               #(driver/init-workspace-isolation! :redshift {:id 1} unit-workspace))]
      (is (= "permission denied for relation pg_user" (ex-message error)))
      (is (=? {:workspace/cleanup? false} (ex-data error)))
      (is (= ["SET LOCAL search_path TO pg_catalog"] (executed log))))))

(deftest workspace-init-refuses-before-any-change-test
  (doseq [[desc rows expected-data expected-message]
          [["an existing user"
            {"FROM pg_user WHERE" [{:?column? 1}]}
            {:status-code 409, :workspace/cleanup? false, :user "mb__isolation_user_1"}
            #"already has a user named \"mb__isolation_user_1\".*run `DROP USER \"mb__isolation_user_1\";`.*revoke those first"]
           ["an existing user and its schema, in the order the drops succeed"
            {"FROM pg_user WHERE" [{:?column? 1}], "FROM pg_namespace WHERE" [{:?column? 1}]}
            {:status-code 409, :workspace/cleanup? false, :user "mb__isolation_user_1", :schema "mb__isolation_ws_1"}
            (re-pattern (str "already has a schema named \"mb__isolation_ws_1\" and a user named \"mb__isolation_user_1\"\\. "
                             ".*run `DROP SCHEMA \"mb__isolation_ws_1\" CASCADE;`, then `DROP USER \"mb__isolation_user_1\";`"))]
           ["an existing schema"
            {"FROM pg_namespace WHERE" [{:?column? 1}]}
            {:status-code 409, :workspace/cleanup? false, :schema "mb__isolation_ws_1"}
            #"already has a schema named \"mb__isolation_ws_1\".*run `DROP SCHEMA \"mb__isolation_ws_1\" CASCADE;`"]
           ["a schema, any schema, that grants CREATE to PUBLIC"
            {"SELECT current_database()" [{:db "dev"}]
             "svv_schema_privileges"     [{:namespace_name "public"} {:namespace_name "other"}]}
            {:status-code 412, :workspace/cleanup? false, :schemas ["dev.public" "dev.other"]}
            (re-pattern (str "REVOKE CREATE ON SCHEMA \"public\" FROM PUBLIC;` in database \"dev\".*"
                             "REVOKE CREATE ON SCHEMA \"other\" FROM PUBLIC;` in database \"dev\""))]
           ["a database that grants CREATE to PUBLIC"
            {"SELECT current_database()" [{:db "dev"}]
             "svv_database_privileges"   [{:database_name "dev"}]}
            {:status-code 412, :workspace/cleanup? false, :databases ["dev"]}
            #"REVOKE CREATE ON DATABASE \"dev\" FROM PUBLIC;"]]]
    (testing (str "init refuses " desc ", and runs nothing but the search_path pin")
      (let [{:keys [log error]} (run-with-fake-jdbc
                                 (answer-with rows)
                                 #(driver/init-workspace-isolation! :redshift {:id 1} unit-workspace))]
        (is (= expected-data (select-keys (ex-data error) (keys expected-data))))
        (is (re-find expected-message (ex-message error)))
        (is (= ["SET LOCAL search_path TO pg_catalog"] (executed log)))))))

(deftest workspace-public-create-check-has-no-schema-filter-test
  (testing "init looks for PUBLIC CREATE grants on every schema, not only the input schemas"
    (let [{:keys [log]} (run-with-fake-jdbc
                         (answer-with {})
                         #(driver/init-workspace-isolation! :redshift {:id 1} unit-workspace))
          [_ sql params] (first (filter (fn [[kind sql]] (and (= :query kind) (str/includes? sql "svv_schema_privileges")))
                                        log))]
      (is (= (str "SELECT DISTINCT namespace_name FROM svv_schema_privileges "
                  "WHERE identity_type = 'public' AND privilege_type = 'CREATE' ORDER BY namespace_name")
             sql))
      (is (= [] params)))))

(deftest workspace-public-create-check-reads-every-local-database-test
  (let [answer  (answer-with {"SELECT current_database()" [{:db "dev"}]
                              "svv_redshift_databases"    [{:database_name "db2"} {:database_name "dev"}
                                                           {:database_name "db3"}]})
        checked (atom [])
        init!   #(driver/init-workspace-isolation! :redshift {:id 1} unit-workspace)]
    (testing "init checks the connected database on its own connection, and connects to each other local database"
      (let [{:keys [log error]} (mt/with-dynamic-fn-redefs [redshift/do-in-other-database
                                                            (fn [_database db _f]
                                                              (swap! checked conj db)
                                                              (case db "db2" ["public"] "db3" []))]
                                  (run-with-fake-jdbc answer init!))]
        (is (= ["db2" "db3"] @checked))
        (is (some (fn [[kind sql]] (and (= :query kind) (str/includes? sql "WHERE database_type = 'local'"))) log))
        (testing "and refuses with a 412 naming the database, the schema and the REVOKE to run there"
          (is (=? {:status-code 412, :workspace/cleanup? false, :databases [], :schemas ["db2.public"], :unverifiable []}
                  (ex-data error)))
          (is (str/includes? (ex-message error)
                             "`REVOKE CREATE ON SCHEMA \"public\" FROM PUBLIC;` in database \"db2\"")))))
    (testing "a database the admin connection's login cannot check is refused as unverifiable, and the cause logged"
      (log.capture/with-log-messages-for-level [messages [metabase.driver.redshift :warn]]
        (let [{:keys [error]} (mt/with-dynamic-fn-redefs [redshift/do-in-other-database
                                                          (fn [_database db _f]
                                                            (if (= "db3" db)
                                                              (throw (java.sql.SQLException. "connection refused" "08001"))
                                                              []))]
                                (run-with-fake-jdbc answer init!))]
          (is (=? {:status-code 412, :schemas [], :unverifiable ["db3"]} (ex-data error)))
          (is (str/includes? (ex-message error) "could not check these databases: db3"))
          (is (=? [{:level   :warn
                    :message "Could not check database db3 for schemas that grant CREATE to PUBLIC"
                    :e       #(= "connection refused" (ex-message %))}]
                  (messages))))))
    (testing "init passes when no database is found to grant CREATE to PUBLIC"
      (let [{:keys [error]} (mt/with-dynamic-fn-redefs [redshift/do-in-other-database (constantly [])]
                              (run-with-fake-jdbc answer init!))]
        (is (nil? error))))))

(deftest workspace-public-create-other-database-test-skips-peer-test-dbs-test
  (let [own-db    "ws_pcdb_1798630465_ownrandomnameaaaaaaa"
        peer-db   "ws_pcdb_1798630460_ayvrzyrspbmjjpnlmdff"
        legacy-db "ws_pc_db_legacyrandomnameaaaaaa"
        answer    (answer-with {"SELECT current_database()" [{:db "testdb"}]
                                "svv_redshift_databases"    [{:database_name "dev"}
                                                             {:database_name legacy-db}
                                                             {:database_name "testdb"}
                                                             {:database_name peer-db}
                                                             {:database_name own-db}]})]
    (testing "skips concurrent runs' temporary databases without connecting to them"
      (log.capture/with-log-messages-for-level [_messages [metabase.driver.redshift :warn]]
        (let [checked             (atom [])
              {:keys [log error]} (mt/with-dynamic-fn-redefs
                                    [redshift/do-in-other-database
                                     (fn [_database db _f]
                                       (swap! checked conj db)
                                       (cond
                                         (= db own-db) ["public"]
                                         (= db "dev")  []
                                         :else         (throw (java.sql.SQLException.
                                                               (format "FATAL: database \"%s\" does not exist" db)
                                                               "3D000"))))]
                                    (run-with-fake-jdbc
                                     answer
                                     #(check-no-public-create-excluding-peer-test-dbs! {:id 1} {:connection nil} own-db)))]
          (is (some (fn [[kind sql]] (and (= :query kind) (str/includes? sql "WHERE database_type = 'local'"))) log))
          (is (= ["dev" own-db] @checked))
          (is (=? {:status-code 412, :schemas [(str own-db ".public")], :unverifiable []} (ex-data error)))
          (is (str/includes? (ex-message error)
                             (format "`REVOKE CREATE ON SCHEMA \"public\" FROM PUBLIC;` in database \"%s\"" own-db))))))
    (testing "still checks permanent databases and our own test database"
      (doseq [failing-db ["dev" own-db]]
        (testing failing-db
          (log.capture/with-log-messages-for-level [_messages [metabase.driver.redshift :warn]]
            (let [{:keys [error]} (mt/with-dynamic-fn-redefs
                                    [redshift/do-in-other-database
                                     (fn [_database db _f]
                                       (if (= db failing-db)
                                         (throw (java.sql.SQLException. "connection refused" "08001"))
                                         (if (= db own-db) ["public"] [])))]
                                    (run-with-fake-jdbc
                                     answer
                                     #(check-no-public-create-excluding-peer-test-dbs! {:id 1} {:connection nil} own-db)))]
              (is (=? {:status-code 412, :unverifiable [failing-db]} (ex-data error))))))))))

(deftest ^:parallel workspace-public-create-error-test
  (testing "no finding, no error"
    (is (nil? (#'redshift/public-create-error [] [] []))))
  (testing "every finding is named, with the statement that fixes it"
    (let [e (#'redshift/public-create-error ["db2"] [["dev" "public"] ["db2" "x"]] ["db3"])]
      (is (= {:status-code        412
              :workspace/cleanup? false
              :databases          ["db2"]
              :schemas            ["dev.public" "db2.x"]
              :unverifiable       ["db3"]}
             (ex-data e)))
      (is (= (str "The workspace user could create objects outside its output schema. These databases grant CREATE "
                  "to PUBLIC, so it could create schemas there: db2. These schemas grant CREATE to PUBLIC: dev.public, "
                  "db2.x. Redshift grants CREATE on `public` to PUBLIC by default, in every database. The REVOKE on "
                  "`public` also takes CREATE there from every other login that relies on PUBLIC's grant, so give such "
                  "logins a direct GRANT. The admin connection's login could not check these databases: db3. Every "
                  "user may connect to "
                  "every database of the cluster, so they must be checked. As the owner of each database and schema "
                  "named, or a superuser, run `REVOKE CREATE ON DATABASE \"db2\" FROM PUBLIC;`, `REVOKE CREATE ON "
                  "SCHEMA \"public\" FROM PUBLIC;` in database \"dev\", `REVOKE CREATE ON SCHEMA \"x\" FROM PUBLIC;` "
                  "in database \"db2\". Make sure the admin connection's login can connect to each database named. "
                  "Then retry. The REVOKEs persist, but each database created later has a `public` that grants CREATE "
                  "to PUBLIC again, and init refuses it until its REVOKE runs.")
             (ex-message e))))))

(deftest workspace-grant-refuses-public-writes-test
  (testing "grant refuses an input schema where PUBLIC may change a table, before any GRANT"
    (let [{:keys [log error]} (run-with-fake-jdbc
                               (answer-with {"svv_default_privileges" [{:kind "default", :object "etl", :privilege "INSERT"}
                                                                       {:kind "table", :object "t", :privilege "DELETE"}
                                                                       {:kind "table", :object "t", :privilege "INSERT"}]})
                               #(driver/grant-workspace-read-access! :redshift {:id 1} unit-workspace ["src"]))]
      (is (= {:status-code 412, :schema "src", :objects ["default privileges for etl" "t"]} (ex-data error)))
      (is (str/includes? (ex-message error)
                         (str "run `ALTER DEFAULT PRIVILEGES FOR USER \"etl\" IN SCHEMA \"src\" REVOKE INSERT ON TABLES "
                              "FROM PUBLIC; REVOKE DELETE, INSERT ON TABLE \"src\".\"t\" FROM PUBLIC;` and retry")))
      (is (not-any? #(str/starts-with? % "GRANT") (executed log)))))
  (testing "the query reads the input schema's table grants and default privileges to PUBLIC"
    (let [{:keys [log]} (run-with-fake-jdbc
                         (answer-with {})
                         #(driver/grant-workspace-read-access! :redshift {:id 1} unit-workspace ["src"]))
          [_ sql params] (first (filter (fn [[kind sql]] (and (= :query kind) (str/includes? sql "svv_default_privileges")))
                                        log))]
      (is (str/includes? sql "FROM svv_relation_privileges WHERE namespace_name = ? AND identity_type = 'public'"))
      (is (= ["src" "src"] params)))))

(deftest workspace-grant-pins-search-path-before-catalog-queries-test
  (testing "grant pins search_path before its preflight catalog queries, and again before the grants"
    (let [{:keys [log error]} (run-with-fake-jdbc
                               (answer-with {})
                               #(driver/grant-workspace-read-access! :redshift {:id 1} unit-workspace ["src"]))
          pin                 [:execute "SET LOCAL search_path TO pg_catalog"]]
      (is (nil? error))
      (is (= pin (first log)))
      (is (= 2 (count (filter #{pin} log)))))))

(deftest workspace-destroy-ends-sessions-before-drops-test
  (testing "destroy pins search_path, then ends the workspace user's sessions, before any REVOKE or DROP"
    (let [{:keys [log error]} (run-with-fake-jdbc
                               (answer-with {"FROM pg_user WHERE"      [{:?column? 1}]
                                             "FROM pg_namespace WHERE" [{:?column? 1}]
                                             "FROM stv_sessions"       [{:process 41} {:process 42}]})
                               #(driver/destroy-workspace-isolation! :redshift {:id 1} unit-workspace))
          positions           (map #(.indexOf ^java.util.List log %)
                                   [[:query "SELECT process FROM stv_sessions WHERE TRIM(user_name) = ?"
                                     ["mb__isolation_user_1"]]
                                    [:query "SELECT pg_terminate_backend(?) AS ended" [41]]
                                    [:query "SELECT pg_terminate_backend(?) AS ended" [42]]
                                    [:execute (str "ALTER DEFAULT PRIVILEGES IN SCHEMA \"mb__isolation_ws_1\" "
                                                   "REVOKE ALL ON TABLES FROM \"mb__isolation_user_1\"")]
                                    [:execute "DROP SCHEMA IF EXISTS \"mb__isolation_ws_1\" CASCADE"]
                                    [:execute "DROP USER IF EXISTS \"mb__isolation_user_1\""]])]
      (is (nil? error))
      (is (= [:execute "SET LOCAL search_path TO pg_catalog"] (first log)))
      (is (every? nat-int? positions))
      (is (apply < positions))))
  (testing "pg_terminate_backend runs only in statements that read no table: Redshift refuses it on the leader node otherwise"
    (let [{:keys [log]} (run-with-fake-jdbc
                         (answer-with {"FROM pg_user WHERE" [{:?column? 1}], "FROM stv_sessions" [{:process 41}]})
                         #(driver/destroy-workspace-isolation! :redshift {:id 1} unit-workspace))]
      (is (= ["SELECT pg_terminate_backend(?) AS ended"]
             (keep (fn [[_ sql]] (when (str/includes? sql "pg_terminate_backend") sql)) log)))))
  (testing "destroy ends no sessions when the workspace user is already gone"
    (let [{:keys [log]} (run-with-fake-jdbc
                         (answer-with {})
                         #(driver/destroy-workspace-isolation! :redshift {:id 1} unit-workspace))]
      (is (not-any? (fn [[_ sql]] (str/includes? sql "pg_terminate_backend")) log)))))

(def ^:private block-logins-statement
  "ALTER USER \"mb__isolation_user_1\" CONNECTION LIMIT 0")

(defn- fail-block-logins
  "Calls `(f)` with `jdbc/execute!` failing on the statement that blocks logins, as a login without the ALTER USER
  privilege would."
  [f]
  (mt/with-dynamic-fn-redefs [jdbc/execute! (fn [_conn [sql]]
                                              (when (= block-logins-statement sql)
                                                (throw (java.sql.SQLException. "permission denied" "42501")))
                                              [0])]
    (f)))

(deftest workspace-destroy-blocks-logins-before-ending-sessions-test
  (let [answer (answer-with {"FROM pg_user WHERE"      [{:?column? 1}]
                             "FROM pg_namespace WHERE" [{:?column? 1}]
                             "FROM stv_sessions"       [{:process 41}]})]
    (testing "destroy blocks the workspace user's logins, then ends its sessions, then drops"
      (let [{:keys [log error]} (run-with-fake-jdbc
                                 answer
                                 #(driver/destroy-workspace-isolation! :redshift {:id 1} unit-workspace))
            positions           (map #(.indexOf ^java.util.List log %)
                                     [[:execute block-logins-statement]
                                      [:query "SELECT pg_terminate_backend(?) AS ended" [41]]
                                      [:execute "DROP SCHEMA IF EXISTS \"mb__isolation_ws_1\" CASCADE"]
                                      [:execute "DROP USER IF EXISTS \"mb__isolation_user_1\""]])]
        (is (nil? error))
        (is (every? nat-int? positions))
        (is (apply < positions))))
    (testing "destroy blocks no logins when the workspace user is already gone"
      (let [{:keys [log]} (run-with-fake-jdbc
                           (answer-with {})
                           #(driver/destroy-workspace-isolation! :redshift {:id 1} unit-workspace))]
        (is (not-any? #{[:execute block-logins-statement]} log))))
    (testing "a failure to block logins does not stop the drops, and is logged when they succeed"
      (log.capture/with-log-messages-for-level [messages [metabase.driver.redshift :warn]]
        (let [{:keys [log error]} (run-with-fake-jdbc
                                   answer
                                   #(fail-block-logins
                                     (fn [] (driver/destroy-workspace-isolation! :redshift {:id 1} unit-workspace))))]
          (is (nil? error))
          (is (some #{[:execute "DROP USER IF EXISTS \"mb__isolation_user_1\""]} log))
          (is (=? [{:level :warn, :message #"Could not keep workspace user mb__isolation_user_1 from logging in.*"}]
                  (messages))))))
    (testing "when the drops fail too, their error is thrown with the failure to block logins as suppressed"
      (let [batch-error     (java.sql.BatchUpdateException. "Batch entry 0 was aborted" "2BP01" 0 (int-array 0))
            {:keys [error]} (run-with-fake-jdbc
                             answer
                             #(fail-block-logins
                               (fn [] (driver/destroy-workspace-isolation! :redshift {:id 1} unit-workspace)))
                             {:batch-error batch-error})]
        (is (some? error))
        (is (= ["permission denied"] (map ex-message (.getSuppressed ^Throwable error))))))))

(deftest workspace-init-refuses-late-collision-test
  (testing "control: a schema that the check finds gives the 409 refusal"
    (let [{:keys [error]} (run-with-fake-jdbc
                           (answer-with {"FROM pg_namespace WHERE" [{:?column? 1}]})
                           #(driver/init-workspace-isolation! :redshift {:id 1} unit-workspace))]
      (is (= {:status-code 409, :workspace/cleanup? false}
             (select-keys (ex-data error) [:status-code :workspace/cleanup?])))))
  (doseq [[what sqlstate message check-table] [["schema" "42P06" "ERROR: schema \"mb__isolation_ws_1\" already exists"
                                                "FROM pg_namespace WHERE"]
                                               ["user" "42710" "ERROR: user \"mb__isolation_user_1\" already exists"
                                                "FROM pg_user WHERE"]]]
    (testing (str "a " what " created after the check fails CREATE with " sqlstate ", and init refuses: provisioning must not tear down")
      (let [batch-error         (doto (java.sql.BatchUpdateException. "Batch entry 0 was aborted" ^String sqlstate 0 (int-array 0))
                                  (.setNextException (java.sql.SQLException. ^String message ^String sqlstate)))
            {:keys [log error]} (run-with-fake-jdbc
                                 (answer-with {})
                                 #(driver/init-workspace-isolation! :redshift {:id 1} unit-workspace)
                                 {:batch-error batch-error})
            check-error         (:error (run-with-fake-jdbc
                                         (answer-with {check-table [{:?column? 1}]})
                                         #(driver/init-workspace-isolation! :redshift {:id 1} unit-workspace)))]
        (is (some #{"CREATE SCHEMA \"mb__isolation_ws_1\""} (executed log)))
        (is (=? {:status-code 409, :workspace/cleanup? false} (ex-data error)))
        (testing "with the message and data of the check's 409, which give the recovery steps"
          (is (= (ex-message check-error) (ex-message error)))
          (is (= (ex-data check-error) (ex-data error))))
        (testing "and the server's error as its cause"
          (is (= message (ex-message (ex-cause error)))))))))

(deftest workspace-init-refusal-survives-failed-rollback-test
  (let [answer (answer-with {"FROM pg_namespace WHERE" [{:?column? 1}]})]
    (testing "control: after a successful rollback, init's error is the 409 refusal"
      (let [{:keys [log error]} (run-with-fake-jdbc
                                 answer
                                 #(driver/init-workspace-isolation! :redshift {:id 1} unit-workspace)
                                 {:real-transaction? true})]
        (is (some #{[:rollback]} log))
        (is (not-any? #{[:discard]} log))
        (is (= {:status-code 409, :workspace/cleanup? false}
               (select-keys (ex-data error) [:status-code :workspace/cleanup?])))))
    (testing "after a failed rollback, init's error still says that provisioning must not tear down"
      (let [{:keys [log error]} (run-with-fake-jdbc
                                 answer
                                 #(driver/init-workspace-isolation! :redshift {:id 1} unit-workspace)
                                 {:real-transaction? true
                                  :rollback-error    (java.sql.SQLException. "An I/O error occurred while sending to the backend." "08006")})]
        (is (some #{[:rollback]} log))
        (is (=? {:status-code 409, :workspace/cleanup? false} (ex-data error)))
        (testing "with the rollback's error attached as suppressed"
          (is (= ["An I/O error occurred while sending to the backend."]
                 (map ex-message (.getSuppressed ^Throwable error)))))
        (testing "and the connection discarded, not returned to the pool"
          (is (some #{[:discard]} log)))))))

(deftest workspace-init-connection-error-during-checks-test
  (testing "a connection error during the checks, before any change, is marked so that the caller does not tear down"
    (let [{:keys [log error]} (run-with-fake-jdbc
                               (fn [sql]
                                 (if (str/includes? sql "FROM pg_namespace WHERE")
                                   (throw (java.sql.SQLException. "An I/O error occurred while sending to the backend." "08006"))
                                   ((answer-with {}) sql)))
                               #(driver/init-workspace-isolation! :redshift {:id 1} unit-workspace))]
      (is (= "An I/O error occurred while sending to the backend." (ex-message error)))
      (is (=? {:workspace/cleanup? false} (ex-data error)))
      (is (= ["SET LOCAL search_path TO pg_catalog"] (executed log))))))

(deftest workspace-init-connection-error-at-commit-test
  (testing "a connection error at COMMIT is not marked: the transaction may have committed, so the caller must tear down"
    (let [commit-error        (java.sql.SQLException. "An I/O error occurred while sending to the backend." "08006")
          {:keys [log error]} (run-with-fake-jdbc
                               (answer-with {})
                               #(driver/init-workspace-isolation! :redshift {:id 1} unit-workspace)
                               {:real-transaction? true
                                :commit-error      commit-error})]
      (is (some #{"CREATE SCHEMA \"mb__isolation_ws_1\""} (executed log)))
      (is (= commit-error error))
      (is (not (contains? (ex-data error) :workspace/cleanup?))))))

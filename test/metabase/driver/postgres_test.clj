(ns ^:mb/driver-tests metabase.driver.postgres-test
  "Tests for features/capabilities specific to PostgreSQL driver, such as support for Postgres UUID or enum types."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query     {:namespaces [metabase.driver.postgres-test]}
                                                            metabase.test.data/query          {:namespaces [metabase.driver.postgres-test]}
                                                            metabase.test.data/run-mbql-query {:namespaces [metabase.driver.postgres-test]}}}}}}
  (:require
   [clojure.core.async :as a]
   [clojure.java.jdbc :as jdbc]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [honey.sql :as sql]
   [java-time.api :as t]
   [malli.core :as mc]
   [medley.core :as m]
   [metabase.actions.error :as actions.error]
   [metabase.actions.models :as action]
   [metabase.config.core :as config]
   [metabase.driver :as driver]
   [metabase.driver-api.core :as driver-api]
   [metabase.driver.common.table-rows-sample :as table-rows-sample]
   [metabase.driver.common.table-rows-sample-test :as table-rows-sample-test]
   [metabase.driver.postgres :as postgres]
   [metabase.driver.postgres.actions :as postgres.actions]
   [metabase.driver.settings :as driver.settings]
   [metabase.driver.sql :as driver.sql]
   [metabase.driver.sql-jdbc :as driver.sql-jdbc]
   [metabase.driver.sql-jdbc.actions :as sql-jdbc.actions]
   [metabase.driver.sql-jdbc.actions-test :as sql-jdbc.actions-test]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.driver.sql-jdbc.sync :as sql-jdbc.sync]
   [metabase.driver.sql-jdbc.sync.common :as sql-jdbc.sync.common]
   [metabase.driver.sql-jdbc.sync.describe-database :as sql-jdbc.describe-database]
   [metabase.driver.sql-jdbc.sync.interface :as sql-jdbc.sync.interface]
   [metabase.driver.sql.query-processor :as sql.qp]
   [metabase.driver.sql.query-processor-test-util :as sql.qp-test-util]
   [metabase.driver.sql.util :as sql.u]
   [metabase.driver.util :as driver.u]
   [metabase.lib-be.metadata.jvm :as lib.metadata.jvm]
   [metabase.lib.convert :as lib.convert]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.options :as lib.options]
   [metabase.lib.pivot :as lib.pivot]
   [metabase.lib.test-metadata :as meta]
   [metabase.lib.test-util :as lib.tu]
   [metabase.lib.test-util.metadata-providers.mock :as providers.mock]
   [metabase.lib.test-util.notebook-helpers :as lib.tu.notebook]
   [metabase.notification.payload.temp-storage :as temp-storage]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.query-processor.error-type :as qp.error-type]
   [metabase.query-processor.middleware.catch-exceptions :as catch-exceptions]
   [metabase.query-processor.middleware.nest-for-pivot :as nest-for-pivot]
   [metabase.query-processor.pipeline :as qp.pipeline]
   [metabase.query-processor.pivot :as qp.pivot]
   [metabase.query-processor.preprocess :as qp.preprocess]
   [metabase.query-processor.reducible :as qp.reducible]
   ;; binds mock metadata providers via the ambient store, which the code under test reads
   ^{:clj-kondo/ignore [:deprecated-namespace]} [metabase.query-processor.store :as qp.store]
   [metabase.query-processor.test :as qp]
   [metabase.query-processor.timezone :as qp.timezone]
   [metabase.secrets.models.secret :as secret]
   [metabase.sync.analyze.fingerprint :as sync.fingerprint]
   [metabase.sync.core :as sync]
   [metabase.sync.sync-metadata :as sync-metadata]
   [metabase.sync.sync-metadata.tables :as sync-tables]
   [metabase.sync.util :as sync-util]
   [metabase.system.core :as system]
   [metabase.test :as mt]
   [metabase.test.data.interface :as tx]
   [metabase.util :as u]
   [metabase.util.honey-sql-2 :as h2x]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.malli.registry :as mr]
   [metabase.warehouses.provider-detection :as provider-detection]
   [next.jdbc :as next.jdbc]
   [taoensso.nippy :as nippy]
   [toucan2.core :as t2])
  (:import
   (java.sql Connection SQLException)
   (org.postgresql.util PGobject PSQLException PSQLState)))

(set! *warn-on-reflection* true)

(deftest default-schema-test
  (mt/test-driver :postgres
    (testing "default"
      (is (= "public"
             (driver.sql/default-schema :postgres (lib.metadata/database (mt/metadata-provider))))))
    (testing "schema configured in the JDBC additional options"
      (let [details (assoc (:details (mt/db)) :additional-options "currentSchema=information_schema")]
        (mt/with-temp [:model/Database database {:engine :postgres, :details details}]
          (is (= "information_schema"
                 (driver.sql/default-schema :postgres (driver.u/ensure-lib-database database)))))))))

(use-fixtures :each (fn [thunk]
                      ;; 1. If sync fails when loading a test dataset, don't swallow the error; throw an Exception so we
                      ;;    can debug it. This is much less confusing when trying to fix broken tests.
                      ;;
                      ;; 2. Make sure we're in Honey SQL 2 mode for all the little SQL snippets we're compiling in these
                      ;;    tests.
                      (binding [sync-util/*log-exceptions-and-continue?* false]
                        (mt/with-test-user :rasta (thunk)))))

(deftest ^:parallel extract-test
  (is (= ["extract(month from NOW())"]
         (sql.qp/format-honeysql :postgres (#'postgres/extract :month :%now)))))

(deftest ^:parallel hour-bucketing-time-without-database-type-test
  (testing (str "Hour bucketing on a TIME-typed expression without `:database-type` (as happens for "
                "fields referenced by name from a source query, #75193) should use the time-aware path "
                "and not cast to `timestamp`")
    (let [expr (h2x/with-type-info :test_col {:effective-type :type/Time})]
      (is (= ["MAKE_TIME(extract(hour from \"test_col\")::integer, 0, 0.0)"]
             (sql.qp/format-honeysql :postgres (sql.qp/date :postgres :hour expr)))))))

(deftest ^:parallel datetime-diff-test
  (is (= [["CAST("
           "  extract("
           "    year"
           "    from"
           "      AGE("
           "        DATE_TRUNC('day', CAST(? AS timestamp)),"
           "        DATE_TRUNC('day', CAST(? AS timestamp))"
           "      )"
           "  ) AS integer"
           ")"]
          "2021-10-03T09:00:00"
          "2021-10-03T09:00:00"]
         (as-> [:datetime-diff {} "2021-10-03T09:00:00" "2021-10-03T09:00:00" :year] <>
           (sql.qp/->honeysql :postgres <>)
           (sql.qp/format-honeysql :postgres <>)
           (update (vec <>) 0 #(str/split-lines (driver/prettify-native-form :postgres %)))))))

(defn- exec!
  "Execute a sequence of statements against the database whose spec is passed as the first param."
  [spec statements]
  ;; `Statement.execute` rather than `jdbc/execute!`'s `executeUpdate`: MotherDuck returns a result set for DROP.
  (sql-jdbc.execute/do-with-connection-with-options
   driver/*driver* spec {:write? true}
   (fn [^Connection conn]
     (with-open [stmt (.createStatement conn)]
       (doseq [^String statement statements]
         (.execute stmt statement))))))

;;; ----------------------------------------------- Connection Details -----------------------------------------------

(deftest ^:parallel connection-details->spec-test
  (testing (str "Check that SSL params get added the connection details in the way we'd like # no SSL -- this should "
                "*not* include the key :ssl (regardless of its value) since that will cause the PG driver to use SSL "
                "anyway")
    (is (= {:classname                     "org.postgresql.Driver"
            :subprotocol                   "postgresql"
            :subname                       "//localhost:5432/bird_sightings"
            :OpenSourceSubProtocolOverride true
            :user                          "camsaul"
            :sslmode                       "disable"
            :ApplicationName               config/mb-version-and-process-identifier}
           (sql-jdbc.conn/connection-details->spec :postgres
                                                   {:ssl    false
                                                    :host   "localhost"
                                                    :port   5432
                                                    :dbname "bird_sightings"
                                                    :user   "camsaul"})))))

(deftest ^:parallel connection-details->spec-test-2
  (testing "ssl - check that expected params get added"
    (is (= {:classname                     "org.postgresql.Driver"
            :subprotocol                   "postgresql"
            :subname                       "//localhost:5432/bird_sightings"
            :OpenSourceSubProtocolOverride true
            :user                          "camsaul"
            :ssl                           true
            :sslmode                       "require"
            :sslpassword                   ""
            :ApplicationName               config/mb-version-and-process-identifier}
           (sql-jdbc.conn/connection-details->spec :postgres
                                                   {:ssl    true
                                                    :host   "localhost"
                                                    :port   5432
                                                    :dbname "bird_sightings"
                                                    :user   "camsaul"})))))

(deftest ^:parallel connection-details->spec-test-3
  (testing "make sure connection details w/ extra params work as expected"
    (is (= {:classname                     "org.postgresql.Driver"
            :subprotocol                   "postgresql"
            :subname                       "//localhost:5432/cool?prepareThreshold=0"
            :OpenSourceSubProtocolOverride true
            :sslmode                       "disable"
            :ApplicationName               config/mb-version-and-process-identifier}
           (sql-jdbc.conn/connection-details->spec :postgres
                                                   {:host               "localhost"
                                                    :port               "5432"
                                                    :dbname             "cool"
                                                    :additional-options "prepareThreshold=0"})))))

(deftest ^:parallel connection-details->spec-test-4
  (testing "user-specified SSL options should always take precendence over defaults"
    (is (= {:classname                     "org.postgresql.Driver"
            :subprotocol                   "postgresql"
            :subname                       "//localhost:5432/bird_sightings"
            :OpenSourceSubProtocolOverride true
            :user                          "camsaul"
            :ssl                           true
            :sslmode                       "verify-ca"
            :sslcert                       "my-cert"
            :sslkey                        "my-key"
            :sslfactory                    "myfactoryoverride"
            :sslrootcert                   "myrootcert"
            :sslpassword                   ""
            :ApplicationName               config/mb-version-and-process-identifier}
           (sql-jdbc.conn/connection-details->spec :postgres
                                                   {:ssl         true
                                                    :host        "localhost"
                                                    :port        5432
                                                    :dbname      "bird_sightings"
                                                    :user        "camsaul"
                                                    :sslmode     "verify-ca"
                                                    :sslcert     "my-cert"
                                                    :sslkey      "my-key"
                                                    :sslfactory  "myfactoryoverride"
                                                    :sslrootcert "myrootcert"})))))

;;; ------------------------------------------- Tests for sync edge cases --------------------------------------------

(deftest ^:synchronized edge-case-identifiers-test
  (mt/test-drivers #{:postgres :motherduck}
    ;; Each section queries another database as Rasta, and dev mode limits the permission cache misses in one user scope.
    ;; Start a new scope for each driver.
    (mt/with-test-user :rasta
      (testing "Make sure that Tables / Fields with dots in their names get escaped properly"
        (mt/dataset dots-in-names
          (is (= {:columns ["id" "dotted.name"]
                  :rows    [[1 "toucan_cage"]
                            [2 "four_loko"]
                            [3 "ouija_board"]]}
                 (mt/rows+column-names (mt/run-mbql-query objects.stuff))))))
      (testing "make sure schema/table/field names with hyphens in them work correctly (#8766)"
        (let [details (mt/dbdef->connection-details driver/*driver* :db {:database-name "hyphen-names-test"})
              spec    (sql-jdbc.conn/connection-details->spec driver/*driver* details)]
          ;; create the postgres DB
          (tx/drop-if-exists-and-create-db! driver/*driver* "hyphen-names-test")
          ;; create the DB object
          (mt/with-temp [:model/Database database {:engine driver/*driver*, :details details}]
            (let [sync! #(sync/sync-database! (:id database))]
              ;; populate the DB and create a view
              (exec! spec ["CREATE SCHEMA \"x-mas\";"
                           "CREATE TABLE \"x-mas\".\"presents-and-gifts\" (\"gift-description\" TEXT NOT NULL);"
                           "INSERT INTO \"x-mas\".\"presents-and-gifts\" (\"gift-description\") VALUES ('Bird Hat');;"])
              (sync!)
              (is (= [["Bird Hat"]]
                     (mt/rows (qp/process-query
                               {:database (u/the-id database)
                                :type     :query
                                :query    {:source-table (t2/select-one-pk :model/Table :name "presents-and-gifts")}}))))))))
      (testing "Make sure that Schemas / Tables / Fields with backslashes in their names get escaped properly"
        (mt/with-empty-db
          (let [conn-spec (sql-jdbc.conn/db->pooled-connection-spec (lib.metadata/database (mt/metadata-provider)))]
            (doseq [stmt ["CREATE SCHEMA \"my\\schema\";"
                          "CREATE TABLE \"my\\schema\".\"my\\table\" (\"my\\field\" INTEGER);"
                          "INSERT INTO \"my\\schema\".\"my\\table\" (\"my\\field\") VALUES (42);"]]
              (jdbc/execute! conn-spec stmt))
            (sync/sync-database! (mt/id) {:scan :schema})
            (is (= [[42]]
                   (mt/rows (qp/process-query
                             {:database (mt/id)
                              :type     :query
                              :query    {:source-table (t2/select-one-pk :model/Table :db_id (mt/id))}}))))))))))

(mt/defdataset duplicate-names
  [["birds"
    [{:field-name "name", :base-type :type/Text}]
    [["Rasta"]
     ["Lucky"]]]
   ["people"
    [{:field-name "name", :base-type :type/Text}
     {:field-name "bird_id", :base-type :type/Integer, :fk :birds}]
    [["Cam" 1]]]])

(deftest duplicate-names-test
  (mt/test-drivers #{:postgres :motherduck}
    (testing "Make sure that duplicate column names (e.g. caused by using a FK) still return both columns"
      (mt/dataset duplicate-names
        (is (= {:columns ["name" "name_2"]
                :rows    [["Cam" "Rasta"]]}
               (mt/rows+column-names
                (mt/run-mbql-query people
                  {:fields [$name $bird_id->birds.name]}))))))))

(defn- default-table-result
  ([table-name]
   (default-table-result table-name {}))
  ([table-name opts]
   (merge
    {:name table-name :schema "public" :description nil
     ;; estimated-row-count is estimated, so the value can't be known for sure "during" test without
     ;; VACUUM-ing. So for tests that don't concern the exact value of estimated-row-count, use schema instead
     :estimated_row_count (mt/malli=? [:maybe :int])}
    opts)))

(defn- describe-database->tables
  "Returns a seq of tables sorted by name from calling [[driver/describe-database]]."
  [& args]
  (->> (apply driver/describe-database args)
       :tables
       (into [])
       (sort-by :name)))

(deftest materialized-views-test
  (mt/test-driver :postgres
    (testing (str "Check that we properly fetch materialized views. As discussed in #2355 they don't come back from "
                  "JDBC `DatabaseMetadata` so we have to fetch them manually.")
      (tx/drop-if-exists-and-create-db! driver/*driver* "materialized_views_test")
      (let [details (mt/dbdef->connection-details :postgres :db {:database-name "materialized_views_test"})]
        (jdbc/execute! (sql-jdbc.conn/connection-details->spec :postgres details)
                       ["DROP MATERIALIZED VIEW IF EXISTS test_mview;
                       CREATE MATERIALIZED VIEW test_mview AS
                       SELECT 'Toucans are the coolest type of bird.' AS true_facts;
                       COMMENT ON COLUMN test_mview.true_facts IS 'Facts that are true';
                       ANALYZE test_mview;"])
        (mt/with-temp [:model/Database database {:engine :postgres, :details (assoc details :dbname "materialized_views_test")}]
          (is (=? [(default-table-result "test_mview")]
                  (describe-database->tables :postgres (driver.u/lib-database (:id database)))))
          (is (=? [{:table-schema  "public"
                    :table-name    "test_mview"
                    :name          "true_facts"
                    :field-comment "Facts that are true"}]
                  (into [] (driver/describe-fields :postgres (driver.u/ensure-lib-database database) {:table-names ["test_mview"]})))))))))

(deftest foreign-tables-test
  (mt/test-driver :postgres
    (testing "Check that we properly fetch foreign tables."
      (tx/drop-if-exists-and-create-db! driver/*driver* "fdw_test")
      (let [details (mt/dbdef->connection-details :postgres :db {:database-name "fdw_test"})]
        ;; You need to set `MB_POSTGRESQL_TEST_USER` in order for this to work apparently.
        ;;
        ;; make sure that the details include optional stuff like `:user`. Otherwise the test is going to FAIL. You can
        ;; set it at run time from the REPL using [[mt/db-test-env-var!]]
        ;; (mt/db-test-env-var! :postgresql :user "postgres").
        (is (mc/coerce [:map
                        [:port :int]
                        [:host :string]
                        [:user :string]]
                       details))
        (jdbc/execute! (sql-jdbc.conn/connection-details->spec :postgres details)
                       [(str "CREATE EXTENSION IF NOT EXISTS postgres_fdw;
                              CREATE SERVER foreign_server
                                FOREIGN DATA WRAPPER postgres_fdw
                                OPTIONS (host '" (:host details) "', port '" (:port details) "', dbname 'fdw_test');
                              CREATE TABLE public.local_table (data text);
                              CREATE FOREIGN TABLE foreign_table (data text)
                                SERVER foreign_server
                                OPTIONS (schema_name 'public', table_name 'local_table');

                              CREATE USER MAPPING FOR " (:user details) "
                                SERVER foreign_server
                                OPTIONS (user '" (:user details) "');
                              GRANT ALL ON public.local_table to PUBLIC;")])
        (mt/with-temp [:model/Database database {:engine :postgres, :details (assoc details :dbname "fdw_test")}]
          (is (=? [(default-table-result "foreign_table")
                   (default-table-result "local_table" {:estimated_row_count nil})]
                  (describe-database->tables :postgres (driver.u/lib-database (:id database))))))))))

(defn- end-session!
  "Ends the server session of `conn`, as a server that terminates the session does."
  [^Connection conn]
  (try
    (with-open [stmt (.createStatement conn)]
      (.execute stmt "SELECT pg_terminate_backend(pg_backend_pid())"))
    (catch SQLException _)))

(deftest sync-hides-only-foreign-table-whose-probe-ends-its-session-test
  (mt/test-driver :postgres
    (tx/drop-if-exists-and-create-db! driver/*driver* "fdw_probe_test")
    (let [details (mt/dbdef->connection-details :postgres :db {:database-name "fdw_probe_test"})]
      (exec! (sql-jdbc.conn/connection-details->spec :postgres details)
             (into ["CREATE EXTENSION IF NOT EXISTS postgres_fdw"
                    (format "CREATE SERVER foreign_server FOREIGN DATA WRAPPER postgres_fdw OPTIONS (host '%s', port '%s', dbname 'fdw_probe_test')"
                            (:host details) (:port details))
                    (format "CREATE USER MAPPING FOR %s SERVER foreign_server OPTIONS (user '%s')" (:user details) (:user details))
                    "CREATE TABLE local_table (data text)"]
                   (for [table-name ["foreign_a" "foreign_b" "foreign_c"]]
                     (format "CREATE FOREIGN TABLE %s (data text) SERVER foreign_server OPTIONS (table_name 'local_table')"
                             table-name))))
      (mt/with-temp [:model/Database database {:engine :postgres, :details (assoc details :dbname "fdw_probe_test")}]
        (let [probe      (mt/original-fn #'sql-jdbc.describe-database/execute-select-probe-query)
              sync!      (fn [before-probe]
                           (mt/with-dynamic-fn-redefs [sql-jdbc.describe-database/execute-select-probe-query
                                                       (fn [driver conn [sql :as query]]
                                                         (when (str/includes? sql "\"foreign_b\"")
                                                           (before-probe conn))
                                                         (probe driver conn query))]
                             (binding [sync-util/*log-exceptions-and-continue?* true]
                               (sync/sync-db-metadata! (:id database)))))
              step-error (fn [results]
                           (some (fn [[step-name {:keys [throwable]}]]
                                   (when (= "sync-tables" step-name)
                                     throwable))
                                 (:steps results)))
              active     #(t2/select-fn->fn :name :active :model/Table :db_id (:id database))]
          (testing "the first sync of a database hides the foreign table whose probe ends its session, and completes"
            (let [results (sync! end-session!)]
              (is (nil? (step-error results)))
              (is (= {"foreign_a" true, "foreign_c" true, "local_table" true}
                     (active)))
              (is (= "complete" (t2/select-one-fn :initial_sync_status :model/Database :id (:id database))))))
          (testing "a later sync retires the foreign table whose probe ends its session, and keeps the next one"
            (sync/sync-db-metadata! (:id database))
            (is (true? (get (active) "foreign_b")))
            (let [results (sync! end-session!)]
              (is (nil? (step-error results)))
              (is (= {"foreign_a" true, "foreign_b" false, "foreign_c" true, "local_table" true}
                     (active)))))
          (testing "a probe that ends its session while no new connection opens fails table sync and keeps every table (#61709)"
            (sync/sync-db-metadata! (:id database))
            (is (true? (get (active) "foreign_b")))
            (let [outage?     (volatile! false)
                  data-source (mt/original-fn #'sql-jdbc.execute/do-with-resolved-connection-data-source)
                  results     (mt/with-dynamic-fn-redefs [sql-jdbc.execute/do-with-resolved-connection-data-source
                                                          (fn [driver db options]
                                                            (when @outage?
                                                              (throw (PSQLException. "Connection refused"
                                                                                     PSQLState/CONNECTION_UNABLE_TO_CONNECT)))
                                                            (data-source driver db options))]
                                (sync! (fn [conn]
                                         (vreset! outage? true)
                                         (end-session! conn))))]
              (is (some? (step-error results)))
              (is (= {"foreign_a" true, "foreign_b" true, "foreign_c" true, "local_table" true}
                     (active)))))
          (testing "with a pool of two connections, a sync that probes ends, and hides only the foreign table whose probe ends its session"
            (is (true? (get (active) "foreign_b")))
            (mt/with-temporary-setting-values [jdbc-data-warehouse-max-connection-pool-size          2
                                               jdbc-data-warehouse-connection-pool-checkout-timeout-ms 0]
              (sql-jdbc.conn/invalidate-pool-for-db! (:id database))
              (let [sync-result (future (sync! end-session!))
                    results     (deref sync-result 60000 ::timed-out)]
                (sql-jdbc.conn/invalidate-pool-for-db! (:id database))
                (deref sync-result 60000 nil)
                (is (not= ::timed-out results))
                (is (nil? (step-error results)))
                (is (= {"foreign_a" true, "foreign_b" false, "foreign_c" true, "local_table" true}
                       (active))))))
          (testing "a probe that falls back to the sync's own connection and ends its session, while no other connection opens until then, hides only that foreign table"
            (sync/sync-db-metadata! (:id database))
            (is (true? (get (active) "foreign_b")))
            (let [refusing?   (volatile! true)
                  refused     (volatile! 0)
                  data-source (mt/original-fn #'sql-jdbc.execute/do-with-resolved-connection-data-source)
                  results     (mt/with-dynamic-fn-redefs [sql-jdbc.execute/do-with-resolved-connection-data-source
                                                          (fn [driver db options]
                                                            (when (and @refusing? (:keep-open? options))
                                                              (vswap! refused inc)
                                                              (throw (PSQLException. "Connection refused"
                                                                                     PSQLState/CONNECTION_UNABLE_TO_CONNECT)))
                                                            (data-source driver db options))]
                                (sync! (fn [conn]
                                         (end-session! conn)
                                         (vreset! refusing? false))))]
              (is (pos? @refused))
              (is (nil? (step-error results)))
              (is (= {"foreign_a" true, "foreign_b" false, "foreign_c" true, "local_table" true}
                     (active))))))))))

(deftest estimated-row-count-hides-zero-test
  (mt/test-driver :postgres
    (testing "Check that tables with n_live_tup = 0 return nil for estimated_row_count to avoid confusion with stale stats"
      (tx/drop-if-exists-and-create-db! driver/*driver* "estimated_count_test")
      (let [details (mt/dbdef->connection-details :postgres :db {:database-name "estimated_count_test"})]
        (jdbc/execute! (sql-jdbc.conn/connection-details->spec :postgres details)
                       ["CREATE TABLE empty_table (id INTEGER);
                         ANALYZE empty_table;"])
        (mt/with-temp [:model/Database database {:engine :postgres, :details (assoc details :dbname "estimated_count_test")}]
          (is (=? [(default-table-result "empty_table" {:estimated_row_count nil})]
                  (describe-database->tables :postgres (driver.u/lib-database (:id database))))))))))

(deftest ^:parallel table-row-count-estimates-feature-test
  (testing "Postgres declares row count estimates"
    (is (true? (driver/database-supports? :postgres :metadata/table-row-count-estimates nil)))))

(deftest recreated-views-test
  (mt/test-driver :postgres
    (testing (str "make sure that if a view is dropped and recreated that the original Table object is marked active "
                  "rather than a new one being created (#3331)")
      (let [details (mt/dbdef->connection-details :postgres :db {:database-name "dropped_views_test"})
            spec    (sql-jdbc.conn/connection-details->spec :postgres details)]
        ;; create the postgres DB
        (tx/drop-if-exists-and-create-db! driver/*driver* "dropped_views_test")
        ;; create the DB object
        (mt/with-temp [:model/Database database {:engine :postgres, :details (assoc details :dbname "dropped_views_test")}]
          (let [sync! #(sync/sync-database! (:id database))]
            ;; populate the DB and create a view
            (exec! spec ["CREATE table birds (name VARCHAR UNIQUE NOT NULL);"
                         "INSERT INTO birds (name) VALUES ('Rasta'), ('Lucky'), ('Parroty');"
                         "CREATE VIEW angry_birds AS SELECT upper(name) AS name FROM birds;"
                         "GRANT ALL ON angry_birds to PUBLIC;"])
            ;; now sync the DB
            (sync!)
            ;; drop the view
            (exec! spec ["DROP VIEW angry_birds;"])
            ;; sync again
            (sync!)
            ;; recreate the view
            (exec! spec ["CREATE VIEW angry_birds AS SELECT upper(name) AS name FROM birds;"
                         "GRANT ALL ON angry_birds to PUBLIC;"])
            ;; sync one last time
            (sync!)
            ;; now take a look at the Tables in the database related to the view. THERE SHOULD BE ONLY ONE!
            (is (= [{:name "angry_birds", :active true}]
                   (map (partial into {})
                        (t2/select [:model/Table :name :active] :db_id (u/the-id database), :name "angry_birds"))))))))))

(deftest partitioned-table-test
  (mt/test-driver :postgres
    (testing (str "Make sure that partitioned tables (in addition to the individual partitions themselves) are"
                  " synced properly (#15049)")
      (let [db-name "partitioned_table_test"
            details (mt/dbdef->connection-details :postgres :db {:database-name db-name})
            spec    (sql-jdbc.conn/connection-details->spec :postgres details)]
        ;; create the postgres DB
        (tx/drop-if-exists-and-create-db! driver/*driver* db-name)
        (let [major-v (sql-jdbc.execute/do-with-connection-with-options
                       :postgres
                       spec
                       nil
                       (fn [^java.sql.Connection conn]
                         (.. conn getMetaData getDatabaseMajorVersion)))]
          (if (>= major-v 10)
            ;; create the DB object
            (mt/with-temp [:model/Database database {:engine :postgres, :details (assoc details :dbname db-name)}]
              (let [sync! #(sync/sync-database! (:id database))]
                ;; create a main partitioned table and two partitions for it
                (exec! spec ["CREATE TABLE part_vals (val bigint NOT NULL) PARTITION BY RANGE (\"val\");"
                             "CREATE TABLE part_vals_0 (val bigint NOT NULL);"
                             "ALTER TABLE ONLY part_vals ATTACH PARTITION part_vals_0 FOR VALUES FROM (0) TO (1000);"
                             "CREATE TABLE part_vals_1 (val bigint NOT NULL);"
                             "ALTER TABLE ONLY part_vals ATTACH PARTITION part_vals_1 FOR VALUES FROM (1000) TO (2000);"
                             "GRANT ALL ON part_vals to PUBLIC;"
                             "GRANT ALL ON part_vals_0 to PUBLIC;"
                             "GRANT ALL ON part_vals_1 to PUBLIC;"])
                ;; now sync the DB
                (sync!)
                ;; all three of these tables should appear in the metadata (including, importantly, the "main" table)
                (is (=? (map default-table-result ["part_vals" "part_vals_0" "part_vals_1"])
                        (describe-database->tables :postgres (driver.u/lib-database (:id database)))))))
            (log/warn
             (u/format-color
              'yellow
              "Skipping partitioned-table-test; Postgres major version %d doesn't support PARTITION BY" major-v))))))))

(deftest ^:parallel json-query-test
  (let [boop-identifier (h2x/identifier :field "boop" "bleh -> meh")]
    (testing "Transforming MBQL query with JSON in it to postgres query works"
      (let [boop-field {:nfc-path [:bleh :meh] :database-type "decimal"}]
        (is (= [::postgres/json-query
                [::h2x/identifier :field ["boop" "bleh"]]
                "decimal"
                [:meh]]
               (#'sql.qp/json-query :postgres boop-identifier boop-field)))
        (is (= ["(boop.bleh#>> (array[?]::text[]))::decimal" "meh"]
               (sql/format-expr (#'sql.qp/json-query :postgres boop-identifier boop-field))))))
    (testing "What if types are weird and we have lists"
      (let [weird-field {:nfc-path [:bleh "meh" :foobar 1234] :database-type "bigint"}]
        (is (= ["(boop.bleh#>> (array[?, ?, 1234]::text[]))::bigint" "meh" "foobar"]
               (sql/format-expr (#'sql.qp/json-query :postgres boop-identifier weird-field))))))
    (testing "Give us a boolean cast when the field is boolean"
      (let [boolean-boop-field {:database-type "boolean" :nfc-path [:bleh "boop" :foobar 1234]}]
        (is (= ["(boop.bleh#>> (array[?, ?, 1234]::text[]))::boolean" "boop" "foobar"]
               (sql/format-expr (#'sql.qp/json-query :postgres boop-identifier boolean-boop-field))))))
    (testing "Give us a bigint cast when the field is bigint (#22732)"
      (let [boolean-boop-field {:database-type "bigint" :nfc-path [:bleh "boop" :foobar 1234]}]
        (is (= ["(boop.bleh#>> (array[?, ?, 1234]::text[]))::bigint" "boop" "foobar"]
               (sql/format-expr (#'sql.qp/json-query :postgres boop-identifier boolean-boop-field))))))
    (testing "a database-type that isn't a plain type name is quoted as an identifier instead of spliced raw"
      (let [evil-field {:database-type "integer); select 1 --" :nfc-path [:bleh :meh]}]
        (is (= ["(\"boop\".\"bleh\"#>> (array[?]::text[]))::\"integer); select 1 --\"" "meh"]
               (sql.qp/format-honeysql :postgres (#'sql.qp/json-query :postgres boop-identifier evil-field))))))))

(deftest ^:parallel json-query-survives-impersonation-validation-test
  (testing "JSON-extracted field SQL still extracts the same value after `validate-impersonated-query*` re-emits it (#73776)"
    ;; `validate-impersonated-query*` runs the native SQL through sqlglot's parse-and-emit
    ;; canonicalization. We need its reconstruction of our `(parent #>> path)::field-type`
    ;; expression to keep the inner `::text[]` cast on the path argument — not on the result
    ;; of `#>>`, which would tell Postgres to read text values as array literals and fail.
    (let [parent     (h2x/identifier :field "public" "test_table" "data")
          nfc-field  {:nfc-path ["data" "key"] :database-type "text"}
          [json-sql] (sql/format-expr (#'sql.qp/json-query :postgres parent nfc-field))
          query      (lib/native-query meta/metadata-provider (str "SELECT " json-sql " AS k FROM t"))
          out-sql    (lib/raw-native-query (driver.sql/validate-impersonated-query* :postgres query))]
      ;; The broken reconstruction looks like `CAST(parent #>> array[?] AS TEXT[])` — i.e.
      ;; the cast wraps the entire `#>>` expression instead of just the path argument.
      (is (not (re-find #"(?i)#>>\s+array\s*\[\?\]\s+AS\s+TEXT\s*\[\s*\]" out-sql))
          (str "validate-impersonated-query* placed the TEXT[] cast on the result of #>> "
               "rather than on the array path argument:\n  " out-sql)))))

(deftest ^:parallel json-field-test
  (mt/test-driver :postgres
    (testing "Deal with complicated identifier (#22967)"
      (qp.store/with-metadata-provider (lib.tu/mock-metadata-provider
                                        {:database (assoc meta/database :engine driver/*driver*, :id 1)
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
        (let [field-clause [:field
                            {:lib/uuid (str (random-uuid))
                             :binning
                             {:strategy  :num-bins
                              :num-bins  100
                              :min-value 0.75
                              :max-value 54.0
                              :bin-width 0.75}}
                            1]]
          (is (= ["((FLOOR((((complicated_identifiers.jsons#>> (array[?, ?]::text[]))::integer - 0.75) / 0.75)) * 0.75) + 0.75)"
                  "values" "qty"]
                 (sql/format-expr (sql.qp/->honeysql driver/*driver* field-clause) {:nested true}))))))))

(defn- ^:private maybe-convert-and-compile [driver query]
  (cond-> query
    (= driver :postgres) (lib.convert/->mbql5)
    :always qp.compile/compile))

(defn- ^:private json-alias-mock-metadata-provider [driver]
  (lib.tu/mock-metadata-provider
   {:database (assoc meta/database :engine driver, :id 1)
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

(deftest ^:parallel json-alias-test
  (mt/test-driver :postgres
    (testing "json breakouts and order bys have alias coercion"
      (qp.store/with-metadata-provider (json-alias-mock-metadata-provider driver/*driver*)
        ;; need to make this a function to avoid a duplicate `:lib/uuid` error when we use it in `compile-res`
        (let [field-bucketed-fn (fn []
                                  [:field
                                   {:temporal-unit                                              :month
                                    :metabase.query-processor.util.add-alias-info/source-table  1
                                    :metabase.query-processor.util.add-alias-info/source-alias  "dontwannaseethis"
                                    :metabase.query-processor.util.add-alias-info/desired-alias "dontwannaseethis"
                                    :metabase.query-processor.util.add-alias-info/position      1}
                                   1])
              compile-res (maybe-convert-and-compile
                           driver/*driver*
                           (mt/query nil
                             {:database 1
                              :type     :query
                              :query    {:source-table 1
                                         :aggregation  [[:count]]
                                         :breakout     [(field-bucketed-fn)]
                                         :order-by     [[:asc (field-bucketed-fn)]]}}))]
          (is (= ["SELECT"
                  "  DATE_TRUNC("
                  "    'month',"
                  "    CAST("
                  "      (\"json_alias_test\".\"bob\" #>> (array [ ?, ? ] :: text [ ])) :: VARCHAR AS timestamp"
                  "    )"
                  "  ) AS \"json_alias_test\","
                  "  COUNT(*) AS \"count\""
                  "FROM"
                  "  \"json_alias_test\""
                  "GROUP BY"
                  "  \"json_alias_test\""
                  "ORDER BY"
                  "  \"json_alias_test\" ASC"]
                 (str/split-lines (driver/prettify-native-form driver/*driver* (:query compile-res)))))
          (is (= ["injection' OR 1=1--' AND released = 1"
                  "injection' OR 1=1--' AND released = 1"]
                 (:params compile-res))))))))

(deftest ^:parallel json-alias-test-2
  (mt/test-driver :postgres
    (testing "json breakouts and order bys have alias coercion"
      (qp.store/with-metadata-provider (json-alias-mock-metadata-provider driver/*driver*)
        (let [field-ordinary [:field {} 1]
              only-order (maybe-convert-and-compile
                          driver/*driver*
                          {:database 1
                           :type     :query
                           :query    {:source-table 1
                                      :order-by     [[:asc field-ordinary]]}})]
          (is (= ["SELECT"
                  "  (\"json_alias_test\".\"bob\" #>> (array [ ?, ? ] :: text [ ])) :: VARCHAR AS \"json_alias_test\""
                  "FROM"
                  "  \"json_alias_test\""
                  "ORDER BY"
                  "  \"json_alias_test\" ASC"
                  "LIMIT"
                  "  1048575"]
                 (str/split-lines (driver/prettify-native-form driver/*driver* (:query only-order))))))))))

(defn- ^:private json-alias-in-model-mock-metadata-provider [driver]
  (providers.mock/mock-metadata-provider
   (json-alias-mock-metadata-provider driver)
   {:cards [{:name          "Model with JSON"
             :id            123
             :database-id   1
             :dataset-query (mt/query nil
                              {:database 1
                               :type     :query
                               :query    {:source-table 1
                                          :aggregation  [[:count]]
                                          :breakout     [[:field 1 nil]]}})}]}))

(deftest ^:parallel json-breakout-in-model-test
  (mt/test-driver :postgres
    (testing "JSON columns in inner queries are referenced properly in outer queries #34930"
      (qp.store/with-metadata-provider (json-alias-in-model-mock-metadata-provider driver/*driver*)
        (let [nested (maybe-convert-and-compile
                      driver/*driver*
                      {:database (meta/id)
                       :type     :query
                       :query    {:source-table "card__123"}})]
          (is (= ["WITH \"__mb_stage_0\" AS ("
                  "  SELECT"
                  "    (\"json_alias_test\".\"bob\" #>> (array [ ?, ? ] :: text [ ])) :: VARCHAR AS \"json_alias_test\","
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
                 (str/split-lines (driver/prettify-native-form :postgres (:query nested))))))))))

(deftest ^:parallel multi-stage-join-source-stage-ctes-test
  (testing "Stage CTEs of a multi-stage join source go in the top-level WITH, not inside the JOIN (#87571)"
    (let [mp       (lib.tu/mock-metadata-provider
                    (lib.tu/merged-mock-metadata-provider meta/metadata-provider {:database {:engine :postgres}})
                    {:cards [{:id            1
                              :database-id   (meta/id)
                              :dataset-query (-> (lib/query meta/metadata-provider (meta/table-metadata :checkins))
                                                 (lib/aggregate (lib/count))
                                                 (lib/breakout (meta/field-metadata :checkins :venue-id))
                                                 lib/append-stage)}]})
          card     (lib.metadata/card mp 1)
          query    (lib/query mp (lib.metadata/table mp (meta/id :venues)))
          card-col (m/find-first #(= (:name %) "VENUE_ID")
                                 (lib/join-condition-rhs-columns query card nil nil))
          query    (lib/join query (lib/join-clause card [(lib/= (lib.metadata/field mp (meta/id :venues :id))
                                                                 card-col)]))]
      (qp.store/with-metadata-provider mp
        (let [hsql        (driver/with-driver :postgres
                            (sql.qp/mbql->honeysql :postgres (qp.preprocess/preprocess query)))
              join-source (get-in hsql [:join-by 1 0 0])]
          (is (= ["__mb_stage_0" "__mb_stage_1"]
                 (map first (:with hsql))))
          (is (not (contains? join-source :with)))
          (is (=? {:from [[[::h2x/identifier :table-alias ["__mb_stage_1"]] some?]]}
                  join-source)))))))

(deftest ^:parallel single-row-aggregation-stage-cte-test
  (testing "A last stage that aggregates without breakouts goes in its own stage CTE, so Postgres can use its MIN/MAX
            index optimization, which it skips in a query level with a WITH list"
    (let [mp     (lib.tu/merged-mock-metadata-provider meta/metadata-provider {:database {:engine :postgres}})
          query  (lib/append-stage (lib/query mp (lib.metadata/table mp (meta/id :venues))))
          id-col (m/find-first #(= (:name %) "ID") (lib/visible-columns query))
          query  (lib/aggregate query (lib/max id-col))]
      (qp.store/with-metadata-provider mp
        (driver/with-driver :postgres
          (testing "without breakouts, a stage that selects the aggregation goes after it"
            (is (=? [{:source-table (meta/id :venues)}
                     {:aggregation [[:max {} [:field {} "ID"]]]}
                     {:fields [[:field {} "max"]]}]
                    (sql.qp/preprocess :postgres query))))
          (testing "with a breakout, no stage goes after the aggregation"
            (is (=? [{:source-table (meta/id :venues)}
                     {:aggregation [[:max {} [:field {} "ID"]]]
                      :breakout    [some?]}]
                    (sql.qp/preprocess :postgres (lib/breakout query (m/find-first #(= (:name %) "NAME")
                                                                                   (lib/breakoutable-columns query))))))))))))

(deftest ^:parallel nested-field-pivot-compile-test
  (mt/test-driver :postgres
    (testing "Pivot with a nested-field (JSON-unfolded) breakout compiles to a derived table that pre-computes the JSON path expression and references plain identifiers in GROUPING SETS / GROUPING"
      (let [mp       (lib.tu/mock-metadata-provider
                      {:database (assoc meta/database :engine :postgres :id 1)
                       :tables   [(merge (meta/table-metadata :venues)
                                         {:id 1 :db-id 1 :name "json_table" :schema nil})]
                       :fields   [(merge (meta/field-metadata :venues :id)
                                         {:id            1
                                          :table-id      1
                                          :name          "category"
                                          :nfc-path      ["payload" "category"]
                                          :base-type     :type/Text
                                          :effective-type :type/Text
                                          :database-type "text"})
                                  (merge (meta/field-metadata :venues :name)
                                         {:id 2 :table-id 1 :name "region"})]})
            json-col (lib.metadata/field mp 1)
            reg-col  (lib.metadata/field mp 2)
            base     (-> (lib/query mp (lib.metadata/table mp 1))
                         (lib/breakout json-col)
                         (lib/breakout reg-col)
                         (lib/aggregate (lib/count)))
            bks      (lib/breakouts base)
            pivot-q  (lib.pivot/with-pivot base
                       {:rows               [(lib.options/uuid (first bks))]
                        :columns            [(lib.options/uuid (second bks))]
                        :show-row-totals    true
                        :show-column-totals true})]
        (qp.store/with-metadata-provider mp
          (let [sql (:query (qp.compile/compile (nest-for-pivot/wrap-nested-field-breakouts pivot-q)))]
            (is (= ["WITH \"__mb_stage_0\" AS ("
                    "  SELECT"
                    "    (\"json_table\".\"payload\" #>> (array [ ? ] :: text [ ])) :: text AS \"category\","
                    "    \"json_table\".\"region\" AS \"region\","
                    "    (\"json_table\".\"payload\" #>> (array [ ? ] :: text [ ])) :: text AS \"__mb_pivot_nfc\""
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
                   (str/split-lines (driver/prettify-native-form :postgres sql))))))))))

(deftest nested-field-pivot-e2e-test
  (mt/test-drivers #{:postgres :motherduck}
    (mt/dataset json
      (testing "pivot with a nested-field (JSON-unfolded) breakout executes end-to-end and the native path agrees with the multi-query path"
        (let [mp        (mt/metadata-provider)
              json-tbl  (lib.metadata/table mp (mt/id :json))
              q-base    (lib/query mp json-tbl)
              cols      (lib/breakoutable-columns q-base)
              doop-col  (m/find-first #(= (:name %) "json_bit → doop") cols)
              bloop-col (m/find-first #(= (:name %) "bloop") cols)]
          (assert (and doop-col bloop-col)
                  "expected json_bit → doop and bloop columns from json dataset")
          (let [pivot-q (-> q-base
                            (lib/breakout doop-col)
                            (lib/breakout bloop-col)
                            (lib/aggregate (lib/count))
                            ;; Use the legacy positional pivot keys — same shape as what dashboards and the
                            ;; REST API send. `apply-legacy-pivot-keys` in the native path will convert these
                            ;; to a `:pivot` clause; the multi-query path reads them directly.
                            (assoc :pivot-rows [0] :pivot-cols [1]))
                results (qp.pivot/run-pivot-query pivot-q)
                rows    (mt/rows results)
                pgs     (mapv #(nth % 2) rows)]
            (is (= #{;; pivot-grouping = 0  base detail rows
                     ["boop" "doopdoopy" 0 1]
                     ["boop" "moopywoop" 0 1]
                     ["boop" "woopywoop" 0 1]
                     ["boop" "zoopyzoop" 0 1]
                     [nil    "doopyboop" 0 1]
                     ;; pivot-grouping = 1  per-bloop subtotals (doop dropped)
                     [nil    "doopdoopy" 1 1]
                     [nil    "doopyboop" 1 1]
                     [nil    "moopywoop" 1 1]
                     [nil    "woopywoop" 1 1]
                     [nil    "zoopyzoop" 1 1]
                     ;; pivot-grouping = 2  per-doop subtotals (bloop dropped)
                     ["boop" nil 2 4]
                     [nil    nil 2 1]
                     ;; pivot-grouping = 3  grand total
                     [nil    nil 3 5]}
                   (set rows)))
            (is (= (sort pgs) pgs)
                "rows should appear in non-decreasing pivot-grouping order")))))))

(defn- set-standard-conforming-strings!
  "Sets `standard_conforming_strings` to `value` on `conn`, and returns whether the server accepted it.
   Returns false when the server refuses `value` as unsupported, and rethrows any other error."
  [^Connection conn value]
  (try
    (with-open [stmt (.createStatement conn)]
      (.execute stmt (str "SET standard_conforming_strings TO " value)))
    true
    (catch PSQLException e
      (if (= (.getState PSQLState/NOT_IMPLEMENTED) (.getSQLState e))
        false
        (throw e)))))

;;; Postgres `:contains`/`:starts-with`/`:ends-with` must produce SQL that the PostgreSQL JDBC
;;; driver can prepare regardless of the server's `standard_conforming_strings` setting. With
;;; that setting off, PGJDBC's parser treats `\` as an escape inside string literals, so the
;;; `'\'` in `LIKE ? ESCAPE '\'` is parsed as an unterminated literal and the query crashes with
;;; `Unterminated string literal started at position N` before the SQL ever reaches the server
;;; (#73721). PostgreSQL 19 refuses the setting off, so only the `on` case runs there.
(deftest contains-filter-jdbc-parser-test
  (mt/test-driver :postgres
    (testing "PGJDBC parses LIKE filters under each standard_conforming_strings setting the server allows (#73721)"
      (let [mp       (mt/metadata-provider)
            venues   (lib.metadata/table mp (mt/id :venues))
            name-col (lib.metadata/field mp (mt/id :venues :name))]
        (doseq [scs ["on" "off"]]
          (testing (str "standard_conforming_strings = " scs)
            ;; Fresh non-pooled connection per setting (the pool is bypassed because we pass a
            ;; raw JDBC spec rather than a Database ID), so:
            ;; - the session-scoped `SET` can't contaminate the shared pool, and
            ;; - PGJDBC's per-connection parsed-query cache starts empty, so each
            ;;   `prepareStatement` actually exercises the parser.
            (sql-jdbc.execute/do-with-connection-with-options
             :postgres
             (sql-jdbc.conn/connection-details->spec :postgres (:details (mt/db)))
             nil
             (fn [^Connection conn]
               (when (set-standard-conforming-strings! conn scs)
                 (doseq [[op-name op-fn] {:contains    lib/contains
                                          :starts-with lib/starts-with
                                          :ends-with   lib/ends-with}]
                   (testing op-name
                     (let [query (-> (lib/query mp venues)
                                     (lib/filter (op-fn name-col "Foo")))
                           {sql :query} (qp.compile/compile query)]
                       (is (some? (with-open [pstmt (.prepareStatement conn sql)] pstmt))
                           (str "PGJDBC should prepare the SQL; got SQL: " sql))))))))))))))

(deftest describe-nested-field-columns-identifier-test
  (mt/test-driver :postgres
    (testing "sync goes and runs with identifier if there is a schema other than default public one"
      (tx/drop-if-exists-and-create-db! driver/*driver* "describe-json-with-schema-test")
      (let [details (mt/dbdef->connection-details :postgres :db {:database-name  "describe-json-with-schema-test"
                                                                 :json-unfolding true})
            spec    (sql-jdbc.conn/connection-details->spec :postgres details)]
        (jdbc/execute! spec [(str "CREATE SCHEMA bobdobbs;"
                                  "CREATE TABLE bobdobbs.describe_json_table (trivial_json JSONB NOT NULL);"
                                  "INSERT INTO bobdobbs.describe_json_table (trivial_json) VALUES ('{\"a\": 1}');")])
        (mt/with-temp [:model/Database database {:engine :postgres, :details details}]
          (mt/with-db database
            (sync-tables/sync-tables-and-database! (driver.u/lib-database (:id database)))
            (is (= #{{:name              "trivial_json → a",
                      :database-type     "decimal",
                      :base-type         :type/Integer,
                      :database-position 0,
                      :json-unfolding    false,
                      :visibility-type   :normal,
                      :nfc-path          [:trivial_json "a"]}}
                   (sql-jdbc.sync/describe-nested-field-columns
                    :postgres
                    (driver.u/lib-database (:id database))
                    {:schema "bobdobbs" :name "describe_json_table" :id (mt/id "describe_json_table")})))))))))

(deftest describe-funky-name-table-nested-field-columns-test
  (mt/test-driver :postgres
    (testing "sync goes and still works with funky schema and table names, including caps and special chars (#23026, #23027)"
      (tx/drop-if-exists-and-create-db! driver/*driver* "describe-json-funky-names-test")
      (let [details (mt/dbdef->connection-details :postgres :db {:database-name  "describe-json-funky-names-test"
                                                                 :json-unfolding true})
            spec    (sql-jdbc.conn/connection-details->spec :postgres details)]
        (jdbc/execute! spec [(str "CREATE SCHEMA \"AAAH_#\";"
                                  "CREATE TABLE \"AAAH_#\".\"dESCribe_json_table_%\" (trivial_json JSONB NOT NULL);"
                                  "INSERT INTO \"AAAH_#\".\"dESCribe_json_table_%\" (trivial_json) VALUES ('{\"a\": 1}');")])
        (mt/with-temp [:model/Database database {:engine :postgres, :details details}]
          (mt/with-db database
            (sync-tables/sync-tables-and-database! (driver.u/lib-database (:id database)))
            (is (= #{{:name              "trivial_json → a",
                      :database-type     "decimal",
                      :base-type         :type/Integer,
                      :database-position 0,
                      :json-unfolding    false,
                      :visibility-type   :normal,
                      :nfc-path          [:trivial_json "a"]}}
                   (sql-jdbc.sync/describe-nested-field-columns
                    :postgres
                    (driver.u/lib-database (:id database))
                    {:schema "AAAH_#" :name "dESCribe_json_table_%" :id (mt/id "dESCribe_json_table_%")})))))))))

(mt/defdataset with-uuid
  [["users"
    [{:field-name "user_id", :base-type :type/UUID}]
    [[#uuid "4f01dcfd-13f7-430c-8e6f-e505c0851027"]
     [#uuid "4652b2e7-d940-4d55-a971-7e484566663e"]
     [#uuid "da1d6ecc-e775-4008-b366-c38e7a2e8433"]
     [#uuid "7a5ce4a2-0958-46e7-9685-1a4eaa3bd08a"]
     [#uuid "84ed434e-80b4-41cf-9c88-e334427104ae"]]]])

(deftest uuid-columns-test
  (mt/test-drivers #{:postgres :motherduck}
    (mt/dataset with-uuid
      (testing "Check that we can load a Postgres Database with a :type/UUID"
        (is (= [{:name "id", :base_type :type/Integer}
                {:name "user_id", :base_type :type/UUID}]
               (map #(select-keys % [:name :base_type])
                    (mt/cols (mt/run-mbql-query users))))))
      (testing "Check that we can filter by a UUID Field"
        (is (= [[2 #uuid "4652b2e7-d940-4d55-a971-7e484566663e"]]
               (mt/rows (mt/run-mbql-query users
                          {:filter [:= $user_id "4652b2e7-d940-4d55-a971-7e484566663e"]})))))
      (testing "check that a nil value for a UUID field doesn't barf (#2152)"
        (is (= []
               (mt/rows (mt/run-mbql-query users
                          {:filter [:= $user_id nil]})))))
      (testing "check that is-empty doesn't barf (#22667)"
        (is (= []
               (mt/rows (mt/run-mbql-query users
                          {:filter [:is-empty $user_id]})))))
      (testing "check that not-empty doesn't barf (#22667)"
        (is (= (map-indexed (fn [i [uuid]] [(inc i) uuid])
                            (-> with-uuid :table-definitions first :rows))
               (mt/rows (mt/run-mbql-query users
                          {:filter [:not-empty $user_id]})))))
      (testing "Check that we can filter by a UUID for SQL Field filters (#7955)"
        (is (= [[1 #uuid "4f01dcfd-13f7-430c-8e6f-e505c0851027"]]
               (mt/rows
                (qp/process-query
                 (assoc (mt/native-query
                         {:query         "SELECT * FROM users WHERE {{user}}"
                          :template-tags {:user
                                          {:name         "user"
                                           :display_name "User ID"
                                           :type         "dimension"
                                           :widget-type  "number"
                                           :field-id     (mt/id :users :user_id)}}})
                        :parameters
                        [{:type   "text"
                          :target ["dimension" ["template-tag" "user"]]
                          :value  "4f01dcfd-13f7-430c-8e6f-e505c0851027"}]))))))
      (testing "Check that we can filter by multiple UUIDs for SQL Field filters"
        (is (= [[1 #uuid "4f01dcfd-13f7-430c-8e6f-e505c0851027"]
                [3 #uuid "da1d6ecc-e775-4008-b366-c38e7a2e8433"]]
               (mt/rows
                (qp/process-query
                 (assoc (mt/native-query
                         {:query         "SELECT * FROM users WHERE {{user}}"
                          :template-tags {:user
                                          {:name         "user"
                                           :display_name "User ID"
                                           :type         "dimension"
                                           :widget-type  :number
                                           :field-id     (mt/id :users :user_id)}}})
                        :parameters
                        [{:type   "text"
                          :target ["dimension" ["template-tag" "user"]]
                          :value  ["4f01dcfd-13f7-430c-8e6f-e505c0851027"
                                   "da1d6ecc-e775-4008-b366-c38e7a2e8433"]}]))))))
      (testing "Check that we can filter using string functions on a UUID Field"
        (testing "= (uuid)"
          (is (= [[5 #uuid "84ed434e-80b4-41cf-9c88-e334427104ae"]]
                 (mt/rows (mt/run-mbql-query users
                            {:filter [:=
                                      [:field %user_id {:base-type :type/UUID}]
                                      "84ed434e-80b4-41cf-9c88-e334427104ae"]})))))
        (testing "= (not a uuid)"
          (is (= []
                 (mt/rows (mt/run-mbql-query users
                            {:filter [:= [:field %user_id {:base-type :type/UUID}] "x"]})))))
        (testing "!="
          (is (= [[1 #uuid "4f01dcfd-13f7-430c-8e6f-e505c0851027"]
                  [2 #uuid "4652b2e7-d940-4d55-a971-7e484566663e"]
                  [3 #uuid "da1d6ecc-e775-4008-b366-c38e7a2e8433"]
                  [4 #uuid "7a5ce4a2-0958-46e7-9685-1a4eaa3bd08a"]
                  [5 #uuid "84ed434e-80b4-41cf-9c88-e334427104ae"]]
                 (mt/rows (mt/run-mbql-query users
                            {:filter [:!= [:field %user_id {:base-type :type/UUID}] "x"]
                             :order-by [[:asc $id]]})))))
        (testing "contains"
          (is (= [[2 #uuid "4652b2e7-d940-4d55-a971-7e484566663e"]
                  [4 #uuid "7a5ce4a2-0958-46e7-9685-1a4eaa3bd08a"]]
                 (mt/rows (mt/run-mbql-query users
                            {:filter [:contains [:field %user_id {:base-type :type/UUID}] "46"]
                             :order-by [[:asc $id]]})))))
        (testing "does not contain"
          (is (= [[1 #uuid "4f01dcfd-13f7-430c-8e6f-e505c0851027"]
                  [3 #uuid "da1d6ecc-e775-4008-b366-c38e7a2e8433"]
                  [5 #uuid "84ed434e-80b4-41cf-9c88-e334427104ae"]]
                 (mt/rows (mt/run-mbql-query users
                            {:filter [:does-not-contain [:field %user_id {:base-type :type/UUID}] "46"]
                             :order-by [[:asc $id]]})))))
        (testing "starts with"
          (is (= [[2 #uuid "4652b2e7-d940-4d55-a971-7e484566663e"]]
                 (mt/rows (mt/run-mbql-query users
                            {:filter [:starts-with [:field %user_id {:base-type :type/UUID}] "46"]})))))
        (testing "ends with"
          (is (= [[3 #uuid "da1d6ecc-e775-4008-b366-c38e7a2e8433"]]
                 (mt/rows (mt/run-mbql-query users
                            {:filter [:ends-with [:field %user_id {:base-type :type/UUID}] "33"]})))))))))

(mt/defdataset ip-addresses
  [["addresses"
    [{:field-name "ip", :base-type {:native "inet"}, :effective-type :type/IPAddress}]
    [[[:raw "'192.168.1.1'::inet"]]
     [[:raw "'10.4.4.15'::inet"]]]]])

(deftest inet-columns-test
  (mt/test-driver :postgres
    (testing (str "Filtering by inet columns should add the appropriate SQL cast, e.g. `cast('192.168.1.1' AS inet)` "
                  "(otherwise this wouldn't work)")
      (mt/dataset ip-addresses
        (is (= [[1]]
               (mt/rows (mt/run-mbql-query addresses
                          {:aggregation [[:count]]
                           :filter      [:= $ip "192.168.1.1"]}))))))))

(defn- do-with-money-test-db! [thunk]
  (tx/drop-if-exists-and-create-db! driver/*driver* "money_columns_test")
  (let [details (mt/dbdef->connection-details :postgres :db {:database-name "money_columns_test"})]
    (sql-jdbc.execute/do-with-connection-with-options
     :postgres
     (sql-jdbc.conn/connection-details->spec :postgres details)
     {:write? true}
     (fn [^java.sql.Connection conn]
       (doseq [sql+args [["CREATE table bird_prices (bird TEXT, price money);"]
                         ["INSERT INTO bird_prices (bird, price) VALUES (?, ?::numeric::money), (?, ?::numeric::money);"
                          "Lucky Pigeon"   6.0
                          "Katie Parakeet" 23.99]]]
         (next.jdbc/execute! conn sql+args))))
    (mt/with-temp [:model/Database db {:engine :postgres, :details (assoc details :dbname "money_columns_test")}]
      (sync/sync-database! (:id db))
      (mt/with-db db
        (thunk)))))

(deftest ^:parallel money-columns-in-results-test
  (mt/test-driver :postgres
    (testing "It should be possible to return money column results (#3754)"
      (sql-jdbc.execute/do-with-connection-with-options
       :postgres
       (mt/id)
       nil
       (fn [conn]
         (with-open [stmt (sql-jdbc.execute/prepared-statement :postgres conn "SELECT 1000::money AS \"money\";" nil)
                     rs   (sql-jdbc.execute/execute-prepared-statement! :postgres stmt)]
           (let [row-thunk (sql-jdbc.execute/row-thunk :postgres rs (.getMetaData rs))]
             (is (= [1000.00M]
                    (row-thunk))))))))))

(deftest money-columns-test
  (mt/test-driver :postgres
    (testing "We should support the Postgres MONEY type"
      (do-with-money-test-db!
       (fn []
         (testing "We should be able to select avg() of a money column (#11498)"
           (is (= "SELECT AVG(bird_prices.price::numeric) AS avg FROM bird_prices"
                  (sql.qp-test-util/query->sql
                   (mt/mbql-query bird_prices
                     {:aggregation [[:avg $price]]}))))
           (is (= [[14.995M]]
                  (mt/rows
                   (mt/run-mbql-query bird_prices
                     {:aggregation [[:avg $price]]})))))
         (testing "Should be able to filter on a money column"
           (is (= [["Katie Parakeet" 23.99M]]
                  (mt/rows
                   (mt/run-mbql-query bird_prices
                     {:filter [:= $price 23.99]}))))
           (is (= []
                  (mt/rows
                   (mt/run-mbql-query bird_prices
                     {:filter [:!= $price $price]})))))
         (testing "Should be able to sort by price"
           (is (= [["Katie Parakeet" 23.99M]
                   ["Lucky Pigeon" 6.00M]]
                  (mt/rows
                   (mt/run-mbql-query bird_prices
                     {:order-by [[:desc $price]]})))))
         (testing "Should support floor/ceil/round (#32068)"
           (doseq [[expr expected] (mt/$ids bird_prices
                                     {[:ceil $price]                      [[24M]  [6M]]
                                      [:floor $price]                     [[23M]  [6M]]
                                      [:round $price]                     [[24M]  [6M]]
                                      [:* [:floor [:/ $price 10.0]] 10.0] [[20.0] [0.0]]})]
             (testing (pr-str expr)
               (let [query (mt/mbql-query bird_prices
                             {:fields      [[:expression "expr"]]
                              :expressions {"expr" expr}
                              :order-by    [[:desc $price]]})]
                 (is (= expected
                        (mt/rows (qp/process-query query)))))))))))))

(defn- enums-test-db-details [] (mt/dbdef->connection-details :postgres :db {:database-name "enums_test"}))

(def ^:private enums-db-sql
  (str/join
   \newline
   ["CREATE SCHEMA bird_schema;"
    "CREATE TYPE \"bird type\" AS ENUM ('toucan', 'pigeon', 'turkey');"
    "CREATE TYPE bird_status AS ENUM ('good bird', 'angry bird', 'delicious bird');"
    "CREATE TYPE bird_schema.bird_status AS ENUM ('sad bird', 'baby bird', 'big bird');"
    "CREATE TABLE birds ("
    "  name varchar PRIMARY KEY NOT NULL,"
    "  status bird_status NOT NULL,"
    "  other_status bird_schema.bird_status NOT NULL,"
    "  type \"bird type\" NOT NULL"
    ");"
    "INSERT INTO"
    "  birds (\"name\", status, other_status, \"type\")"
    "VALUES"
    "  ('Rasta', 'good bird', 'sad bird', 'toucan'),"
    "  ('Lucky', 'angry bird', 'baby bird', 'pigeon'),"
    "  ('Theodore', 'delicious bird', 'big bird', 'turkey');"]))

(defn- create-enums-db!
  "Create a Postgres database called `enums_test` that has a couple of enum types and a couple columns of those types.
  One of those types has a space in the name, which is legal when quoted, to make sure we handle such wackiness
  properly."
  []
  (tx/drop-if-exists-and-create-db! driver/*driver* "enums_test")
  (let [spec (sql-jdbc.conn/connection-details->spec :postgres (enums-test-db-details))]
    (jdbc/execute! spec [enums-db-sql])))

(defn- do-with-enums-db! [f]
  (create-enums-db!)
  (mt/with-temp [:model/Database database {:engine :postgres, :details (enums-test-db-details)}]
    (sync-metadata/sync-db-metadata! (:id database))
    (f database)
    (driver/notify-database-updated :postgres (driver.u/lib-database (:id database)))))

(deftest ^:parallel enums-test
  (mt/test-driver :postgres
    (testing "check that values for enum types get wrapped in appropriate CAST() fn calls in `->honeysql`"
      (is (= (h2x/with-database-type-info [:cast "toucan" (h2x/identifier :type-name "bird type")]
                                          "bird type")
             (sql.qp/->honeysql driver/*driver* [:value {:database-type "bird type", :base-type :type/PostgresEnum} "toucan"]))))))

(deftest enums-test-2
  (mt/test-driver :postgres
    (do-with-enums-db!
     (fn [db]
       (testing "check that we can actually fetch the enum types from a DB"
         (is (= #{"\"bird_schema\".\"bird_status\"" "bird type" "bird_status"}
                (#'postgres/enum-types (driver.u/lib-database (:id db))))))

       (testing "check that describe-table properly describes the database & base types of the enum fields"
         (is (=? [{:table-schema               "public"
                   :table-name                 "birds"
                   :name                       "name"
                   :database-type              "varchar"
                   :base-type                  :type/Text
                   :pk?                        true
                   :database-position          0
                   :database-required          true
                   :database-is-auto-increment false
                   :json-unfolding             false}
                  {:table-schema               "public"
                   :table-name                 "birds"
                   :name                       "status"
                   :database-type              "bird_status"
                   :base-type                  :type/PostgresEnum
                   :database-position          1
                   :database-required          true
                   :database-is-auto-increment false
                   :json-unfolding             false}
                  {:table-schema               "public"
                   :table-name                 "birds"
                   :name                       "other_status"
                   :database-type              "\"bird_schema\".\"bird_status\""
                   :base-type                  :type/PostgresEnum
                   :database-position          2
                   :database-required          true
                   :database-is-auto-increment false
                   :json-unfolding             false}
                  {:table-schema               "public"
                   :table-name                 "birds"
                   :name                       "type"
                   :database-type              "bird type"
                   :base-type                  :type/PostgresEnum
                   :database-position          3
                   :database-required          true
                   :database-is-auto-increment false
                   :json-unfolding             false}]
                 (->> (driver/describe-fields :postgres (driver.u/ensure-lib-database db) {:table-names ["birds"]})
                      (into #{})
                      (sort-by :database-position)))))

       (testing "check that when syncing the DB the enum types get recorded appropriately"
         (let [table-id (t2/select-one-pk :model/Table :db_id (u/the-id db), :name "birds")]
           (is (= #{{:name "name", :database_type "varchar", :base_type :type/Text}
                    {:name "type", :database_type "bird type", :base_type :type/PostgresEnum}
                    {:name "status", :database_type "bird_status", :base_type :type/PostgresEnum}
                    {:name "other_status", :database_type "\"bird_schema\".\"bird_status\"", :base_type :type/PostgresEnum}}
                  (set (map (partial into {})
                            (t2/select [:model/Field :name :database_type :base_type] :table_id table-id)))))))

       (testing "End-to-end check: make sure everything works as expected when we run an actual query"
         (let [table-id           (t2/select-one-pk :model/Table :db_id (u/the-id db), :name "birds")
               bird-type-field-id (t2/select-one-pk :model/Field :table_id table-id, :name "type")]
           (is (= {:rows        [["Rasta" "good bird" "sad bird" "toucan"]]
                   :native_form {:query  (str "SELECT \"public\".\"birds\".\"name\" AS \"name\","
                                              " \"public\".\"birds\".\"status\" AS \"status\","
                                              " \"public\".\"birds\".\"other_status\" AS \"other_status\","
                                              " \"public\".\"birds\".\"type\" AS \"type\" "
                                              "FROM \"public\".\"birds\" "
                                              "WHERE \"public\".\"birds\".\"type\" = CAST('toucan' AS \"bird type\") "
                                              "LIMIT 10")
                                 :params nil}}
                  (-> (qp/process-query
                       {:database (u/the-id db)
                        :type     :query
                        :query    {:source-table table-id
                                   :filter       [:= [:field (u/the-id bird-type-field-id) nil] "toucan"]
                                   :limit        10}})
                      :data
                      (select-keys [:rows :native_form]))))))))))

(deftest enum-field-filter-test
  (mt/test-driver :postgres
    (do-with-enums-db!
     (fn [db]
       (let [mp            (lib.metadata.jvm/application-database-metadata-provider (u/the-id db))
             table-id      (t2/select-one-pk :model/Table :db_id (u/the-id db) :name "birds")
             type-field-id (t2/select-one-pk :model/Field :table_id table-id :name "type")
             type-field    (lib.metadata/field mp type-field-id)]
         (testing "an MBQL string/= param on a postgres enum column filters correctly (#40396)"
           (is (= [["Rasta" "good bird" "sad bird" "toucan"]]
                  (mt/rows
                   (qp/process-query
                    (assoc (lib/query mp (lib.metadata/table mp table-id))
                           :parameters [{:type   :string/=
                                         :target [:dimension (lib.convert/->legacy-MBQL-ref (lib/ref type-field))]
                                         :value  ["toucan"]}]))))))
         (testing "a native field filter over a postgres enum column filters correctly (#63537)"
           (is (= [["Rasta" "good bird" "sad bird" "toucan"]]
                  (mt/rows
                   (qp/process-query
                    (assoc (-> (lib/native-query mp "SELECT * FROM birds WHERE {{type}}")
                               (lib/with-template-tags
                                 {"type" {:name         "type"
                                          :display-name "Type"
                                          :type         :dimension
                                          :field-id     (:id type-field)
                                          :widget-type  :string/=}}))
                           :parameters [{:type   :string/=
                                         :target [:dimension [:template-tag "type"]]
                                         :value  ["toucan"]}])))))))))))

(deftest enums-test-3
  (mt/test-driver :postgres
    (do-with-enums-db!
     (fn [db]
       (tx/create-view-of-table! driver/*driver* db "birds_m" "birds" true)
       (sync/sync-database! (:id db))

       (testing "check that describe-table properly describes the database & base types of the enum fields"
         (is (=? [{:table-schema               "public"
                   :table-name                 "birds_m"
                   :name                       "name"
                   :database-type              "varchar"
                   :base-type                  :type/Text
                   :pk?                        false
                   :database-position          0
                   :database-required          false
                   :database-is-auto-increment false
                   :json-unfolding             false}
                  {:table-schema               "public"
                   :table-name                 "birds_m"
                   :name                       "status"
                   :database-type              "bird_status"
                   :base-type                  :type/PostgresEnum
                   :database-position          1
                   :database-required          false
                   :database-is-auto-increment false
                   :json-unfolding             false}
                  {:table-schema               "public"
                   :table-name                 "birds_m"
                   :name                       "other_status"
                   :database-type              "\"bird_schema\".\"bird_status\""
                   :base-type                  :type/PostgresEnum
                   :database-position          2
                   :database-required          false
                   :database-is-auto-increment false
                   :json-unfolding             false}
                  {:table-schema               "public"
                   :table-name                 "birds_m"
                   :name                       "type"
                   :database-type              "bird type"
                   :base-type                  :type/PostgresEnum
                   :database-position          3
                   :database-required          false
                   :database-is-auto-increment false
                   :json-unfolding             false}]
                 (->> (driver/describe-fields :postgres (driver.u/ensure-lib-database db) {:table-names ["birds_m"]})
                      (into #{})
                      (sort-by :database-position)))))

       (testing "check that when syncing the DB the enum types get recorded appropriately"
         (let [table-id (t2/select-one-pk :model/Table :db_id (u/the-id db), :name "birds_m")]
           (is (= #{{:name "name", :database_type "varchar", :base_type :type/Text}
                    {:name "type", :database_type "bird type", :base_type :type/PostgresEnum}
                    {:name "other_status", :database_type "\"bird_schema\".\"bird_status\"", :base_type :type/PostgresEnum}
                    {:name "status", :database_type "bird_status", :base_type :type/PostgresEnum}}
                  (set (map (partial into {})
                            (t2/select [:model/Field :name :database_type :base_type] :table_id table-id)))))))

       (testing "End-to-end check: make sure everything works as expected when we run an actual query"
         (let [table-id           (t2/select-one-pk :model/Table :db_id (u/the-id db), :name "birds_m")
               bird-type-field-id (t2/select-one-pk :model/Field :table_id table-id, :name "type")]
           (is (= {:rows        [["Rasta" "good bird" "sad bird" "toucan"]]
                   :native_form {:query  (str "SELECT \"public\".\"birds_m\".\"name\" AS \"name\","
                                              " \"public\".\"birds_m\".\"status\" AS \"status\","
                                              " \"public\".\"birds_m\".\"other_status\" AS \"other_status\","
                                              " \"public\".\"birds_m\".\"type\" AS \"type\" "
                                              "FROM \"public\".\"birds_m\" "
                                              "WHERE \"public\".\"birds_m\".\"type\" = CAST('toucan' AS \"bird type\") "
                                              "LIMIT 10")
                                 :params nil}}
                  (-> (qp/process-query
                       {:database (u/the-id db)
                        :type     :query
                        :query    {:source-table table-id
                                   :filter       [:= [:field (u/the-id bird-type-field-id) nil] "toucan"]
                                   :limit        10}})
                      :data
                      (select-keys [:rows :native_form]))))))))))

(deftest enums-actions-test
  (mt/test-driver :postgres
    (testing "actions with enums"
      (do-with-enums-db!
       (fn [enums-db]
         (mt/with-db enums-db
           (mt/with-actions-enabled
             (mt/with-actions [model {:type :model
                                      :dataset_query
                                      (mt/mbql-query birds)}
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
                 (is (= {:created-row
                         {:name "new bird", :status "good bird", :other_status "sad bird" :type "turkey"}}
                        (mt/user-http-request :crowberto
                                              :post 200
                                              (format "action/%s/execute" action-id)
                                              {:parameters {"name"         "new bird"
                                                            "status"       "good bird"
                                                            "other_status" "sad bird"
                                                            "type"         "turkey"}}))))))))))))

(deftest filtering-on-enum-from-source-test
  (mt/test-driver
    :postgres
    (do-with-enums-db!
     (fn [enums-db]
       (mt/with-db enums-db
         (let [query {:database (mt/id)
                      :type     :native
                      :native   {:query "select * from birds"
                                 :parameters []}}]
           (testing "results_metadata columns are correctly typed"
             (is (=? [{:name "name"}
                      {:name "status"
                       :base_type :type/PostgresEnum
                       :effective_type :type/PostgresEnum
                       :database_type "bird_status"}
                      {:name "other_status"
                       :base_type :type/PostgresEnum
                       :effective_type :type/PostgresEnum
                       :database_type "\"bird_schema\".\"bird_status\""}
                      {:name "type"
                       :base_type :type/PostgresEnum
                       :effective_type :type/PostgresEnum
                       :database_type "bird type"}]
                     (-> (qp/process-query query) :data :results_metadata :columns)))
             (doseq [card-type [:question #_:model]]
               (mt/with-temp
                 [:model/Card {id :id} (mt/card-with-metadata {:dataset_query query
                                                               :type          card-type})]
                 (let [mp (mt/metadata-provider)
                       query (as-> (lib/query mp (lib.metadata/card mp id)) $
                               (lib/filter $ (lib/= (m/find-first (comp #{"status"} :name)
                                                                  (lib/filterable-columns $))
                                                    "good bird"))
                               (lib/filter $ (lib/= (m/find-first (comp #{"other_status"} :name)
                                                                  (lib/filterable-columns $))
                                                    "sad bird"))
                               (lib/filter $ (lib/= (m/find-first (comp #{"type"} :name)
                                                                  (lib/filterable-columns $))
                                                    "toucan")))]
                   (testing (format "Filtering on enums in `%s` based query works as expected (#27680)" card-type)
                     (is (=? {:data {:rows [["Rasta" "good bird" "sad bird" "toucan"]]}}
                             (qp/process-query query))))))))))))))

(deftest filtering-on-enum-from-source-bad-effective-type-test
  (mt/test-driver
    :postgres
    (do-with-enums-db!
     (fn [enums-db]
       (mt/with-db enums-db
         (testing "filtering on enum column should cast properly (#67440)"
           (let [mp (-> (mt/metadata-provider)
                        (lib.tu/merged-mock-metadata-provider
                         {:fields [{:id (mt/id :birds :status)
                                    :effective-type :type/Text}]}))
                 query (as-> (lib/query mp (lib.metadata/table mp (mt/id :birds))) $q
                         (lib/filter $q (lib/= (m/find-first (comp #{"status"} :name)
                                                             (lib/filterable-columns $q))
                                               "good bird")))
                 sql (:query (qp.compile/compile query))]
             (is (re-find #"CAST" sql))
             (is (some? (mt/rows (qp/process-query query)))))))))))

(deftest create-schema-if-needed-nil-guard-test
  (testing "create-schema-if-needed! is a no-op when schema is nil or blank (GDGT-2144)"
    (let [executed-queries (atom [])]
      (with-redefs [driver/execute-raw-queries! (fn [_driver _conn-spec queries]
                                                  (swap! executed-queries conj queries))]
        (driver/create-schema-if-needed! :postgres ::fake-conn nil)
        (driver/create-schema-if-needed! :postgres ::fake-conn "")
        (driver/create-schema-if-needed! :postgres ::fake-conn "   ")
        (is (empty? @executed-queries)
            "nil/blank schema should not issue any SQL")))))

(deftest ^:parallel describe-fields-sql-nil-schema-test
  (testing "describe-fields-sql for Postgres handles nil schema-names correctly (GDGT-2144)"
    (let [[nil-schema-sql]   (sql-jdbc.sync/describe-fields-sql
                              :postgres
                              {:schema-names [nil]
                               :table-names  ["my_table"]
                               :details      {}})
          [mixed-schema-sql] (sql-jdbc.sync/describe-fields-sql
                              :postgres
                              {:schema-names [nil "public"]
                               :table-names  ["my_table"]
                               :details      {}})
          [normal-schema-sql] (sql-jdbc.sync/describe-fields-sql
                               :postgres
                               {:schema-names ["public"]
                                :table-names  ["my_table"]
                                :details      {}})]
      (is (not (re-find #"(?i)IN \(NULL\)" nil-schema-sql))
          "rendered SQL must not contain `IN (NULL)` which never matches anything")
      (is (re-find #"\"table_schema\" IS NULL" nil-schema-sql)
          "passing [nil] schemas should produce an IS NULL check on table_schema")
      (is (re-find #"\"table_schema\" IN .+OR .+\"table_schema\" IS NULL" mixed-schema-sql)
          "mixed nil + non-nil schemas should include both IN and IS NULL")
      (is (not (re-find #"\"table_schema\" IS NULL" normal-schema-sql))
          "non-nil-only schemas should not have IS NULL on table_schema"))))

;; API tests are in [[metabase.actions-rest.api-test]]
(deftest ^:parallel actions-maybe-parse-sql-violate-not-null-constraint-test
  (testing "violate not null constraint"
    (is (=? {:type :metabase.actions.error/violate-not-null-constraint,
             :message "Ranking must have values."
             :errors {"ranking" "You must provide a value."}}
            (sql-jdbc.actions/maybe-parse-sql-error
             :postgres actions.error/violate-not-null-constraint nil :model.row/created
             "ERROR: null value in column \"ranking\" violates not-null constraint\n  Detail: Failing row contains (3, admin, null).")))))

(deftest ^:parallel actions-maybe-parse-sql-violate-not-null-constraint-test-2
  (testing "violate not null constraint"
    (is (=? {:type :metabase.actions.error/violate-not-null-constraint,
             :message "Ranking must have values."
             :errors {"ranking" "You must provide a value."}}
            (sql-jdbc.actions/maybe-parse-sql-error
             :postgres actions.error/violate-not-null-constraint nil :model.row/created
             "ERROR: null value in column \"ranking\" of relation \"group\" violates not-null constraint\n  Detail: Failing row contains (57, admin, null).")))))

(deftest actions-maybe-parse-sql-error-violate-unique-constraint-test
  (testing "violate unique constraint"
    (mt/with-dynamic-fn-redefs [postgres.actions/constraint->column-names (constantly ["ranking"])]
      (is (=? {:type :metabase.actions.error/violate-unique-constraint,
               :message "Ranking already exists.",
               :errors {"ranking" "This Ranking value already exists."}}
              (sql-jdbc.actions/maybe-parse-sql-error
               :postgres actions.error/violate-unique-constraint nil nil
               "Batch entry 0 UPDATE \"public\".\"group\" SET \"ranking\" = CAST(2 AS INTEGER) WHERE \"public\".\"group\".\"id\" = 1 was aborted: ERROR: duplicate key value violates unique constraint \"group_ranking_key\"\n  Detail: Key (ranking)=(2) already exists.  Call getNextException to see other errors in the batch."))))))

(deftest ^:parallel actions-maybe-parse-sql-error-incorrect-type-test
  (testing "incorrect type"
    (is (=? {:type :metabase.actions.error/incorrect-value-type,
             :message "Some of your values aren’t of the correct type for the database.",
             :errors {}}
            (sql-jdbc.actions/maybe-parse-sql-error
             :postgres actions.error/incorrect-value-type nil nil
             "Batch entry 0 UPDATE \"public\".\"group\" SET \"ranking\" = CAST('S' AS INTEGER) WHERE \"public\".\"group\".\"id\" = 1 was aborted: ERROR: invalid input syntax for type integer: \"S\"  Call getNextException to see other errors in the batch.")))))

(deftest ^:parallel actions-maybe-parse-sql-error-violate-fk-constraints-test
  (testing "violate fk constraints"
    (is (=? {:type    :metabase.actions.error/violate-foreign-key-constraint,
             :message "Unable to create a new record."
             :errors  {"group-id" "This value does not exist in table \"group\"."}}
            (sql-jdbc.actions/maybe-parse-sql-error
             :postgres actions.error/violate-foreign-key-constraint nil :model.row/create
             "ERROR: insert or update on table \"user\" violates foreign key constraint \"user_group-id_group_-159406530\"\n  Detail: Key (group-id)=(999) is not present in table \"group\".")))))

(deftest ^:parallel actions-maybe-parse-sql-error-violate-fk-constraints-test-2
  (testing "violate fk constraints"
    (is (=? {:type    :metabase.actions.error/violate-foreign-key-constraint,
             :message "Other rows refer to this value so it cannot be changed."
             :errors  {"id" "Referenced in table \"user\"."}}
            (sql-jdbc.actions/maybe-parse-sql-error
             :postgres actions.error/violate-foreign-key-constraint nil :model.row/update
             "ERROR: update or delete on table \"group\" violates foreign key constraint \"user_group-id_group_-159406530\" on table \"user\"\n  Detail: Key (id)=(1) is still referenced from table \"user\".")))))

(deftest ^:parallel actions-maybe-parse-sql-error-violate-fk-constraints-test-3
  (testing "violate fk constraints"
    (is (=? {:type :metabase.actions.error/violate-foreign-key-constraint,
             :message "Other rows refer to this row so it cannot be deleted.",
             :errors {}}
            (sql-jdbc.actions/maybe-parse-sql-error
             :postgres actions.error/violate-foreign-key-constraint nil :model.row/delete
             "ERROR: update or delete on table \"group\" violates foreign key constraint \"user_group-id_group_-159406530\" on table \"user\"\n  Detail: Key (id)=(1) is still referenced from table \"user\".")))))

;; this contains special tests case for postgres
;; for generic tests, check [[metabase.driver.sql-jdbc.actions-test/action-error-handling-test]]
(deftest check-constraint-test
  (mt/test-driver :postgres
    (testing "violate check constraints"
      (tx/drop-if-exists-and-create-db! driver/*driver* "check-constraint-test")
      (let [details (mt/dbdef->connection-details :postgres :db {:database-name "check-constraint-test"})]
        (doseq [stmt ["CREATE TABLE test_users (
                        id serial PRIMARY KEY,
                        email VARCHAR(255) NOT NULL,
                        age INTEGER,
                        CONSTRAINT email_format_check CHECK (email ~ '^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$')
                      );"]]
          (jdbc/execute! (sql-jdbc.conn/connection-details->spec :postgres details) [stmt]))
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

;; this contains special tests case for postgres
;; for generic tests, check [[metabase.driver.sql-jdbc.actions-test/action-error-handling-test]]
(deftest action-error-handling-test
  (mt/test-driver :postgres
    (testing "violate not-null constraints with multiple columns"
      (tx/drop-if-exists-and-create-db! driver/*driver* "not-null-constraint-on-multiple-cols")
      (let [details (mt/dbdef->connection-details :postgres :db {:database-name "not-null-constraint-on-multiple-cols"})]
        (doseq [stmt ["CREATE TABLE mytable (id serial PRIMARY KEY,
                      column1 VARCHAR(50),
                      column2 VARCHAR(50),
                      CONSTRAINT unique_columns UNIQUE (column1, column2)
                      );"
                      "INSERT INTO mytable (id, column1, column2)
                      VALUES  (1, 'A', 'A'), (2, 'B', 'B');"]]
          (jdbc/execute! (sql-jdbc.conn/connection-details->spec :postgres details) [stmt]))
        (mt/with-temp [:model/Database database {:engine driver/*driver* :details details}]
          (mt/with-db database
            (sync/sync-database! (:id database))
            (mt/with-actions-enabled
              (testing "when creating"
                (is (=? {:errors      {"column1" "This Column1 value already exists."
                                       "column2" "This Column2 value already exists."}
                         :message     "Column1 and Column2 already exist."
                         :status-code 400
                         :type        actions.error/violate-unique-constraint}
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

(deftest ^:parallel float-special-values-test
  ;; MotherDuck's endpoint sends infinities as `+Inf` and `-Inf`, which pgjdbc can't parse (QUE-1013).
  (mt/test-drivers #{:postgres :motherduck}
    (let [values ["Infinity" "-Infinity" "NaN" "1.5"]
          query  (mt/native-query
                  {:query (str "SELECT "
                               (str/join ", " (for [[i v] (map-indexed vector values)
                                                    [prefix db-type] [["d" "DOUBLE PRECISION"] ["r" "REAL"]]]
                                                (format "CAST('%s' AS %s) AS %s%d" v db-type prefix i)))
                               ", ARRAY[CAST('Infinity' AS DOUBLE PRECISION), CAST('-Infinity' AS DOUBLE PRECISION), 1.5]"
                               " AS a")})
          row    (first (mt/rows (qp/process-query query)))]
      ;; Compare classes and strings, since NaN isn't equal to itself.
      (is (= [[Double "Infinity"]  [Float "Infinity"]
              [Double "-Infinity"] [Float "-Infinity"]
              [Double "NaN"]       [Float "NaN"]
              [Double "1.5"]       [Float "1.5"]]
             (mapv (juxt class str) (butlast row))))
      (is (= [Double Double Double]
             (map class (last row))))
      (is (= "[##Inf ##-Inf 1.5]"
             (str (last row)))))))

;;; ------------------------------------------------ Timezone-related ------------------------------------------------

(deftest timezone-test
  (mt/test-drivers #{:postgres :motherduck}
    (letfn [(get-timezone-with-report-timezone [report-timezone]
              (mt/with-temporary-setting-values [report-timezone report-timezone]
                (ffirst
                 (mt/rows
                  (qp/process-query {:database (mt/id)
                                     :type     :native
                                     :native   {:query "SELECT current_setting('TIMEZONE') AS timezone;"}})))))]
      (testing "check that if we set report-timezone to US/Pacific that the session timezone is in fact US/Pacific"
        (is  (= "America/Los_Angeles"
                (get-timezone-with-report-timezone "America/Los_Angeles"))))
      (testing "check that we can set it to something else: America/Chicago"
        (is (= "America/Chicago"
               (get-timezone-with-report-timezone "America/Chicago"))))
      (testing (str "ok, check that if we try to put in a fake timezone that the query still reëxecutes without a "
                    "custom timezone. This should give us the same result as if we didn't try to set a timezone at all")
        (is (= (get-timezone-with-report-timezone nil)
               (get-timezone-with-report-timezone "Crunk Burger")))))))

(deftest timetz-values-test
  ;; MotherDuck's endpoint sends TIMETZ values in its own format (QUE-969). Metabase shows every time with an offset in
  ;; the results time zone, so both drivers must give the same output for the same values.
  (mt/test-drivers #{:postgres :motherduck}
    (let [literals ["12:34:56+05"
                    "12:34:56.123456+05:30"
                    "20:00:00-05"
                    "00:00:00+15:59"
                    "23:59:59-15:59"
                    "12:00:00+05:30:15"]
          query    (mt/native-query
                    {:query (str "SELECT "
                                 (str/join ", " (map-indexed #(format "CAST('%s' AS TIMETZ) AS t%d" %2 %1) literals)))})]
      (testing "in UTC"
        (is (= [["07:34:56Z"
                 "07:04:56.123456Z"
                 "01:00:00Z"
                 "08:01:00Z"
                 "15:58:59Z"
                 "06:29:45Z"]]
               (mt/rows (qp/process-query query)))))
      (testing "in another report time zone"
        (mt/with-temporary-setting-values [report-timezone "Asia/Tokyo"]
          (is (= [["16:34:56+09:00"
                   "16:04:56.123456+09:00"
                   "10:00:00+09:00"
                   "17:01:00+09:00"
                   "00:58:59+09:00"
                   "15:29:45+09:00"]]
                 (mt/rows (qp/process-query query)))))))))

(deftest fingerprint-time-fields-test
  (mt/test-drivers #{:postgres :motherduck}
    (testing "Make sure we're able to fingerprint TIME fields (#5911)"
      (tx/drop-if-exists-and-create-db! driver/*driver* "time_field_test")
      (let [details (mt/dbdef->connection-details driver/*driver* :db {:database-name "time_field_test"})]
        (exec! (sql-jdbc.conn/connection-details->spec driver/*driver* details)
               [(str "CREATE TABLE toucan_sleep_schedule ("
                     "  start_time TIME WITHOUT TIME ZONE NOT NULL, "
                     "  end_time TIME WITHOUT TIME ZONE NOT NULL, "
                     "  reason VARCHAR(256) NOT NULL"
                     ");")
                (str "INSERT INTO toucan_sleep_schedule (start_time, end_time, reason) "
                     "  VALUES ('22:00'::time, '9:00'::time, 'Beauty Sleep');")])
        (mt/with-temp [:model/Database database {:engine driver/*driver*, :details details}]
          (sync/sync-database! (:id database))
          (let [fingerprints  (t2/select-fn->fn :name :fingerprint :model/Field
                                                :table_id (t2/select-one-pk :model/Table :db_id (u/the-id database)))
                ;; Strip extended interestingness stats — this test covers the core TIME fingerprint
                ;; shape (#5911), not the interestingness metrics.
                extended-keys [:skewness :mode-fraction :top-3-fraction :percent-blank]
                trim-type     (fn [fp]
                                (update fp :type
                                        (fn [types]
                                          (update-vals types #(apply dissoc % extended-keys)))))]
            (is (= {"start_time" {:global {:distinct-count 1
                                           :nil%           0.0}
                                  :type   {:type/DateTime {:earliest "22:00:00"
                                                           :latest   "22:00:00"}}}
                    "end_time"   {:global {:distinct-count 1
                                           :nil%           0.0}
                                  :type   {:type/DateTime {:earliest "09:00:00"
                                                           :latest   "09:00:00"}}}
                    "reason"     {:global {:distinct-count 1
                                           :nil%           0.0}
                                  :type   {:type/Text {:percent-json   0.0
                                                       :percent-url    0.0
                                                       :percent-email  0.0
                                                       :percent-state  0.0
                                                       :average-length 12.0}}}}
                   (update-vals fingerprints trim-type)))))))))

;;; ----------------------------------------------------- Other ------------------------------------------------------

(deftest ^:parallel exception-test
  (mt/test-driver :postgres
    (testing (str "If the DB throws an exception, is it properly returned by the query processor? Is it status "
                  ":failed? (#9942)")
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"Error executing query"
           (qp/process-query
            {:database (mt/id)
             :type     :native
             :native   {:query "SELECT adsasdasd;"}})))
      (try
        (qp/process-query
         {:database (mt/id)
          :type     :native
          :native   {:query "SELECT adsasdasd;"}})
        (catch Throwable e
          ;; The position counts the `-- <remark>\n` line that comes before the query.
          (is (= (format "ERROR: column \"adsasdasd\" does not exist\n  Position: %d"
                         (+ (count (format "-- Metabase accountID: %s databaseID: %d\n" (system/site-uuid) (mt/id)))
                            (count "SELECT ")
                            1))
                 (try
                   (-> e ex-cause ex-message)
                   (catch Throwable e
                     e)))))))))

;;; see [[metabase.query-processor.middleware.annotate-test/native-query-infer-effective-type-test]] for a test that
;;; just makes sure metadata is calculated correctly.
(deftest ^:parallel pgobject-test
  (mt/test-driver :postgres
    (testing "Make sure PGobjects are decoded correctly"
      (let [results (qp/process-query (mt/native-query {:query "SELECT pg_sleep(0.01) AS sleep;"}))]
        (testing "rows"
          (is (= [[""]]
                 (mt/rows results))))
        (testing "cols"
          (is (=? [{:display_name   "sleep"
                    :base_type      :type/Text
                    :effective_type :type/Text
                    :database_type  "void"
                    :source         :native
                    :field_ref      [:field "sleep" {:base-type :type/Text}]
                    :name           "sleep"}]
                  (mt/cols results))))))))

(deftest ^:parallel id-field-parameter-test
  (mt/test-driver :postgres
    (testing "We should be able to filter a PK column with a String value -- should get parsed automatically (#13263)"
      (is (= [[2 "Stout Burgers & Beers" 11 34.0996 -118.329 2]]
             (mt/rows
              (mt/run-mbql-query venues
                {:filter [:= $id "2"]})))))))

(deftest dont-sync-tables-with-no-select-permissions-test
  (testing "Make sure we only sync databases for which the current user has SELECT permissions"
    (mt/test-driver :postgres
      (tx/drop-if-exists-and-create-db! driver/*driver* "no-select-test")
      (let [details (mt/dbdef->connection-details :postgres :db {:database-name "no-select-test"})
            spec    (sql-jdbc.conn/connection-details->spec :postgres details)]
        (doseq [statement ["CREATE TABLE PUBLIC.table_with_perms (x INTEGER NOT NULL);"
                           "CREATE TABLE PUBLIC.table_with_no_perms (y INTEGER NOT NULL);"
                           "DROP USER IF EXISTS no_select_test_user;"
                           "CREATE USER no_select_test_user WITH PASSWORD '123456';"
                           "GRANT SELECT ON TABLE \"no-select-test\".PUBLIC.table_with_perms TO no_select_test_user;"]]
          (is (= [0]
                 (jdbc/execute! spec [statement])))))
      (let [test-user-details (assoc (mt/dbdef->connection-details :postgres :db {:database-name "no-select-test"})
                                     :user "no_select_test_user"
                                     :password "123456")]
        (mt/with-temp [:model/Database database {:engine :postgres, :details test-user-details}]
          ;; make sure that sync still succeeds even tho some tables are not SELECTable.
          (binding [sync-util/*log-exceptions-and-continue?* false]
            (is (some? (sync/sync-database! (:id database) {:scan :schema}))))
          (is (= #{"table_with_perms"}
                 (t2/select-fn-set :name :model/Table :db_id (:id database)))))))))

(deftest json-unfolding-skips-columns-without-select-privilege-test
  (testing "JSON unfolding only samples JSON columns the connection user can read, so column-level grants don't break field sync (#83790)"
    (mt/test-driver :postgres
      (tx/drop-if-exists-and-create-db! driver/*driver* "json-column-grants-test")
      (let [role          (str "mb_restricted_" (u/lower-case-en (mt/random-name)))
            details       (mt/dbdef->connection-details :postgres :db {:database-name  "json-column-grants-test"
                                                                       :json-unfolding true})
            spec          (sql-jdbc.conn/connection-details->spec :postgres details)
            active-fields (fn [database]
                            (t2/select-fn-set :name :model/Field
                                              :table_id (t2/select-one-pk :model/Table :db_id (:id database) :name "table_a")
                                              :active true))]
        (doseq [statement ["CREATE TABLE public.table_a (id INTEGER PRIMARY KEY, col_visible TEXT, col_json JSONB, col_json_hidden JSONB, col_hidden TEXT);"
                           "INSERT INTO public.table_a VALUES (1, 'a', '{\"key_a\": 1}', '{\"key_b\": 2}', 'b');"
                           (format "CREATE ROLE %s LOGIN PASSWORD 'password';" role)
                           (format "GRANT SELECT (id, col_visible, col_json) ON public.table_a TO %s;" role)]]
          (jdbc/execute! spec [statement]))
        (try
          (mt/with-temp [:model/Database database {:engine :postgres, :details details}]
            (testing "sanity check: a user that can read every column syncs all of them"
              (sync/sync-database! (:id database) {:scan :schema})
              (is (= #{"id" "col_visible" "col_json" "col_json → key_a" "col_json_hidden" "col_json_hidden → key_b" "col_hidden"}
                     (active-fields database))))
            (t2/update! :model/Database :id (:id database) {:details (assoc details :user role :password "password")})
            (let [database (t2/select-one :model/Database :id (:id database))]
              (binding [sync-util/*log-exceptions-and-continue?* false]
                (sync/sync-database! (:id database) {:scan :schema}))
              (testing "after switching to a user with column-level grants, unreadable columns are retired and readable JSON is still unfolded"
                (is (= #{"id" "col_visible" "col_json" "col_json → key_a"}
                       (active-fields database))))
              (testing "a raw query on the table runs"
                (mt/with-db database
                  (is (= 1 (count (mt/rows (mt/run-mbql-query table_a)))))))))
          (finally
            (jdbc/execute! spec [(format "DROP OWNED BY %s;" role)])
            (jdbc/execute! spec [(format "DROP ROLE %s;" role)])))))))

(deftest json-operator-?-works
  (testing "Make sure the Postgres ? operators (for JSON types) work in native queries"
    (mt/test-driver :postgres
      (tx/drop-if-exists-and-create-db! driver/*driver* "json-test")
      (let [details (mt/dbdef->connection-details :postgres :db {:database-name "json-test"})
            spec    (sql-jdbc.conn/connection-details->spec :postgres details)]
        (doseq [statement ["DROP TABLE IF EXISTS PUBLIC.json_table;"
                           "CREATE TABLE PUBLIC.json_table (json_val JSON NOT NULL);"
                           "INSERT INTO PUBLIC.json_table (json_val) VALUES ('{\"a\": 1, \"b\": 2}');"]]
          (jdbc/execute! spec [statement])))
      (let [json-db-details (mt/dbdef->connection-details :postgres :db {:database-name "json-test"})
            query           (str "SELECT json_val::jsonb ? 'a',"
                                 "json_val::jsonb ?| array['c', 'd'],"
                                 "json_val::jsonb ?& array['a', 'b']"
                                 "FROM \"json_table\";")]
        (mt/with-temp [:model/Database database {:engine :postgres, :details json-db-details}]
          (mt/with-db database (sync/sync-database! (:id database))
            (is (= [[true false true]]
                   (-> {:query query}
                       (mt/native-query)
                       (qp/process-query)
                       (mt/rows)))))
          (testing "Make sure we get a good error message when using ? with other parameters"
            (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                  #"It looks like you have a '\?' in your code which Postgres's JDBC driver interprets as a parameter\. You might need to escape it like '\?\?'\."
                                  (-> {:query         (str "SELECT * FROM json_table "
                                                           "WHERE json_val::jsonb ? 'a' "
                                                           "AND json_val::jsonb ->> 'a' = {{val}}")
                                       :template-tags {"val"
                                                       {:name         "val"
                                                        :display-name "Val"
                                                        :type         :text}}}
                                      mt/native-query
                                      (assoc :parameters
                                             [{:type   "number/="
                                               :target ["variable" ["template-tag" "val"]]
                                               :value  ["1"]}])
                                      qp/process-query)))))))))

(deftest sync-json-with-composite-pks-test
  (testing "Make sure sync a table with json columns that have composite pks works"
    (mt/test-drivers #{:postgres :motherduck}
      (tx/drop-if-exists-and-create-db! driver/*driver* "composite-pks-test")
      (with-redefs [table-rows-sample/nested-field-sample-limit 4]
        (let [details (mt/dbdef->connection-details driver/*driver* :db {:database-name "composite-pks-test"})
              spec    (sql-jdbc.conn/connection-details->spec driver/*driver* details)]
          (exec! spec (concat ["CREATE TABLE json_table(first_id INTEGER, second_id INTEGER, json_val JSON, PRIMARY KEY(first_id, second_id));"]
                              (for [[first-id second-id json] [[1 1 "{\"int_turn_string\":1}"]
                                                               [2 2 "{\"int_turn_string\":2}"]
                                                               [3 3 "{\"int_turn_string\":3}"]
                                                               [4 4 "{\"int_turn_string\":4}"]
                                                               [4 5 "{\"int_turn_string\":\"x\"}"]
                                                               [4 6 "{\"int_turn_string\":5}"]]]
                                (format "INSERT INTO json_table (first_id, second_id, json_val) VALUES (%d, %d, '%s');" first-id second-id json))))
          (mt/with-temp [:model/Database database {:engine driver/*driver* :details details}]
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
                      (t2/select-one :model/Table :db_id (mt/id) :name "json_table")))))))))))

(defn- pretty-sql [s]
  (-> s
      (str/replace #"\"" "")
      (str/replace #"public\." "")))

(deftest ^:parallel do-not-cast-to-date-if-column-is-already-a-date-test
  (testing "Don't wrap Field in date() if it's already a DATE (#11502)"
    (mt/test-driver :postgres
      (mt/dataset attempted-murders
        (let [query (mt/mbql-query attempts
                      {:aggregation [[:count]]
                       :breakout    [!day.date]})]
          (is (= (str "SELECT attempts.date AS date, COUNT(*) AS count "
                      "FROM attempts "
                      "GROUP BY attempts.date "
                      "ORDER BY attempts.date ASC")
                 (some-> (qp.compile/compile query) :query pretty-sql))))))))

(defn- count-by-price-over-1-query
  "Two-stage query: `venues` counted by `price`, then filtered to rows with more than one venue."
  [mp]
  (as-> (lib/query mp (lib.metadata/table mp (mt/id :venues))) $q
    (lib/aggregate $q (lib/count))
    (lib/breakout $q (lib.metadata/field mp (mt/id :venues :price)))
    (lib/append-stage $q)
    (lib/filter $q (lib/> (m/find-first (comp #{"count"} :name) (lib/filterable-columns $q)) 1))))

(deftest ^:parallel multi-stage-query-test
  (testing "a multi-stage query, compiled as chained CTEs on Postgres, runs and returns the right result"
    (mt/test-driver :postgres
      (mt/dataset test-data
        (let [mp    (mt/metadata-provider)
              query (as-> (count-by-price-over-1-query mp) $q
                      (lib/append-stage $q)
                      (lib/aggregate $q (lib/sum (m/find-first (comp #{"count"} :name) (lib/aggregable-columns $q nil)))))]
          (is (= [[100]]
                 (mt/formatted-rows [int] (qp/process-query query)))))))))

(deftest ^:parallel multi-stage-join-source-test
  (testing "a multi-stage join source, compiled as a WITH nested inside the JOIN parens on Postgres, runs"
    (mt/test-driver :postgres
      (mt/dataset test-data
        (let [mp     (mt/metadata-provider)
              venues (lib.metadata/table mp (mt/id :venues))
              price  (lib.metadata/field mp (mt/id :venues :price))
              source (count-by-price-over-1-query mp)
              rhs    (m/find-first (comp #{"price"} :name) (lib/returned-columns source))
              join   (-> (lib/join-clause source [(lib/= price rhs)])
                         (lib/with-join-alias "J")
                         (lib/with-join-fields :all))
              query  (-> (lib/query mp venues)
                         (lib/join join)
                         (lib/limit 1))]
          (is (= [[1 "Red Medicine" 4 10.0646 -165.374 3 3 13]]
                 (mt/formatted-rows [int str int 4.0 4.0 int int int] (qp/process-query query)))))))))

(deftest ^:parallel native-source-stage-test
  (testing "a native first stage that has its own WITH runs on Postgres"
    (mt/test-driver :postgres
      (mt/dataset test-data
        (let [mp    (mt/metadata-provider)
              ;; lib can't see the columns of an unsaved native stage, so the filter uses a literal ref
              cnt   [:field {:lib/uuid (str (random-uuid)), :base-type :type/Integer} "cnt"]
              query (-> (lib/native-query mp "WITH v AS (SELECT price, count(*) AS cnt FROM venues GROUP BY price) SELECT * FROM v;")
                        (lib/append-stage)
                        (lib/filter (lib/> cnt 1))
                        (lib/aggregate (lib/count)))]
          (is (= [[4]]
                 (mt/formatted-rows [int] (qp/process-query query)))))))))

(defn- compile-honeysql
  "The HoneySQL form that the SQL QP compiles for `query`."
  [query]
  (mt/with-metadata-provider (mt/id)
    (sql.qp/mbql->honeysql :postgres (qp.preprocess/preprocess query))))

(deftest ^:parallel multi-stage-card-referenced-from-native-query-test
  (mt/test-driver :postgres
    (mt/dataset test-data
      (let [mp         (mt/metadata-provider)
            card-query (count-by-price-over-1-query mp)
            ref-query  (assoc-in card-query [:middleware :card-reference?] true)]
        (testing "a multi-stage card uses stage CTEs on its own, and subselects when a native query references it"
          (is (seq (:with (compile-honeysql card-query))))
          (is (nil? (:with (compile-honeysql ref-query)))))
        (mt/with-temp [:model/Card card {:dataset_query card-query}]
          (let [tag   (format "#%d" (:id card))
                query (-> (lib/native-query mp (format "SELECT SUM(c.count) FROM {{%s}} AS c" tag))
                          (lib/with-template-tags {tag {:name         tag
                                                        :display-name tag
                                                        :type         :card
                                                        :card-id      (:id card)}}))]
            (testing "the native query has the card compiled with subselects"
              (is (str/includes? (:query (qp.compile/compile query))
                                 (:query (qp.compile/compile ref-query)))))
            (testing "the native query runs"
              (is (= [[100]]
                     (mt/formatted-rows [int] (qp/process-query query)))))))))))

(deftest ^:parallel do-not-cast-to-timestamp-if-column-if-timestamp-tz-or-date-test
  (testing "Don't cast a DATE or TIMESTAMPTZ to TIMESTAMP, it's not necessary (#19816)"
    (mt/test-driver :postgres
      (mt/dataset test-data
        (let [query (mt/mbql-query people
                      {:fields [!month.birth_date
                                !month.created_at
                                !month.id]
                       :limit  1})]
          (is (= {:query ["SELECT"
                          "  CAST("
                          "    DATE_TRUNC('month', \"public\".\"people\".\"birth_date\") AS date"
                          "  ) AS \"birth_date\","
                          "  DATE_TRUNC('month', \"public\".\"people\".\"created_at\") AS \"created_at\","
                          "  DATE_TRUNC('month', CAST(\"public\".\"people\".\"id\" AS timestamp)) AS \"id\""
                          "FROM"
                          "  \"public\".\"people\""
                          "LIMIT"
                          "  1"]
                  :params nil}
                 (-> (qp.compile/compile query)
                     (update :query #(str/split-lines (driver/prettify-native-form :postgres %)))))))))))

(defn- ist-convert-timezone-expression
  "Returns `[base ist-expr]` for a lib query on `attempts` with a `convert-timezone` expression `ist_dt`."
  []
  (let [mp       (mt/metadata-provider)
        datetime (lib.metadata/field mp (mt/id :attempts :datetime))
        base     (-> (lib/query mp (lib.metadata/table mp (mt/id :attempts)))
                     (lib/expression "ist_dt" (lib/convert-timezone datetime "Asia/Kolkata" "UTC")))
        ist-expr (lib.tu.notebook/find-col-with-spec base
                                                     (lib/filterable-columns base)
                                                     {}
                                                     {:display-name "ist_dt"})]
    [base ist-expr]))

(defn- assert-now-wrapped-in-target-timezone
  "Compile `query` and assert that every `NOW()` in the SQL is wrapped in `TIMEZONE(zone, NOW())`, with the zone as a
  parameter or, as MotherDuck emits it, an inlined literal. Then run `query`, to check the database accepts that SQL."
  [query]
  (let [sql       (:query (qp.compile/compile query))
        bare-nows (count (re-seq #"(?i)\bNOW\(\)" sql))
        wrapped   (count (re-seq #"(?i)TIMEZONE\(\s*(?:\?|'[^']*')\s*,\s*NOW\(\)\s*\)" sql))]
    (is (pos? bare-nows)
        "sanity: the compiled SQL uses NOW() as a filter boundary")
    (is (= bare-nows wrapped)
        (str "Every NOW() must be wrapped in TIMEZONE(zone, NOW()) so it lands in the"
             " target timezone of the convertTimezone LHS.\nSQL:\n" sql))
    (is (=? {:status :completed} (qp/process-query query)))))

(deftest ^:parallel convert-timezone-relative-datetime-filter-test
  ;; Regression for #80155.
  (testing "Relative-datetime filter on a convertTimezone expression compiles LHS and RHS in the same wall-clock frame"
    (mt/test-drivers #{:postgres :motherduck}
      (mt/dataset attempted-murders
        (let [[base ist-expr] (ist-convert-timezone-expression)]
          (assert-now-wrapped-in-target-timezone
           (lib/filter base (lib/time-interval ist-expr -3 :month))))))))

(deftest ^:parallel convert-timezone-bucketed-lhs-filter-test
  ;; Regression for #80155.
  (testing "A bucketed convertTimezone LHS still compiles LHS and RHS in the same wall-clock frame"
    (mt/test-drivers #{:postgres :motherduck}
      (mt/dataset attempted-murders
        ;; Field bucket (week) and relative-datetime bucket (month) are incompatible, so
        ;; `optimize-temporal-clauses` (an index-friendliness rewrite that otherwise unbuckets the LHS)
        ;; leaves this alone.
        (let [[base ist-expr] (ist-convert-timezone-expression)]
          (assert-now-wrapped-in-target-timezone
           (lib/filter base (lib/>= (lib/with-temporal-bucket ist-expr :week)
                                    (lib/relative-datetime -2 :month)))))))))

(deftest ^:parallel convert-timezone-now-filter-test
  ;; Regression for #80155.
  (testing "A :now filter RHS on a convertTimezone LHS compiles both sides in the same wall-clock frame"
    (mt/test-drivers #{:postgres :motherduck}
      (mt/dataset attempted-murders
        (let [[base ist-expr] (ist-convert-timezone-expression)]
          (assert-now-wrapped-in-target-timezone
           (lib/filter base (lib/< ist-expr (lib/now)))))))))

(deftest ^:parallel convert-timezone-today-filter-test
  ;; Regression for #80155.
  (testing "A :today filter RHS on a convertTimezone LHS compiles both sides in the same wall-clock frame"
    (mt/test-drivers #{:postgres :motherduck}
      (mt/dataset attempted-murders
        (let [[base ist-expr] (ist-convert-timezone-expression)]
          (assert-now-wrapped-in-target-timezone
           (lib/filter base (lib/< ist-expr (lib/today)))))))))

(deftest ^:parallel convert-timezone-wrapped-in-datetime-add-filter-test
  ;; Regression for #80155.
  (testing "A convertTimezone nested inside datetime-add still compiles LHS and RHS in the same wall-clock frame"
    (mt/test-drivers #{:postgres :motherduck}
      (mt/dataset attempted-murders
        (let [mp       (mt/metadata-provider)
              datetime (lib.metadata/field mp (mt/id :attempts :datetime))
              base     (-> (lib/query mp (lib.metadata/table mp (mt/id :attempts)))
                           (lib/expression "shifted"
                                           (lib/datetime-add
                                            (lib/convert-timezone datetime "Asia/Kolkata" "UTC")
                                            1 :hour)))
              shifted  (lib.tu.notebook/find-col-with-spec base (lib/filterable-columns base)
                                                           {} {:display-name "shifted"})]
          (assert-now-wrapped-in-target-timezone
           (lib/filter base (lib/time-interval shifted -3 :month))))))))

(deftest postgres-ssl-connectivity-test
  (mt/test-driver :postgres
    (if (config/config-bool :mb-postgres-ssl-test-ssl)
      (testing "We should be able to connect to a Postgres instance, providing our own root CA via a secret property"
        (mt/with-env-keys-renamed-by #(str/replace-first % "mb-postgres-ssl-test" "mb-postgres-test")
          (id-field-parameter-test)))
      (log/warn (u/format-color 'yellow
                                "Skipping %s because %s env var is not set"
                                "postgres-ssl-connectivity-test"
                                "MB_POSTGRES_SSL_TEST_SSL")))))

(def ^:private dummy-pem-contents
  (str "-----BEGIN CERTIFICATE-----\n"
       "-----END CERTIFICATE-----"))

(deftest handle-nil-client-ssl-properties-test
  (mt/test-driver :postgres
    (testing "Setting only one of the client SSL params doesn't result in an NPE error (#19984)"
      (mt/with-temp-file [dummy-root-cert   "dummy-root-cert.pem"
                          dummy-client-cert "dummy-client-cert.pem"]
        (spit dummy-root-cert dummy-pem-contents)
        (spit dummy-client-cert dummy-pem-contents)
        (let [db-details {:host "dummy-hostname"
                          :dbname "test-db"
                          :port 5432
                          :user "dummy-login"
                          :password "dummy-password"
                          :ssl true
                          :ssl-use-client-auth true
                          :ssl-mode "verify-full"
                          :ssl-root-cert-options "local"
                          :ssl-root-cert-path dummy-root-cert
                          :ssl-client-cert-options "local"
                          :ssl-client-cert-value dummy-client-cert}]
          ;; this will fail/throw an NPE if the fix for #19984 is not put in place (since the server code will
          ;; attempt to "store" a non-existent :ssl-client-key-value to a temp file)
          (is (map? (#'postgres/ssl-params db-details))))))))

(deftest can-set-ssl-key-via-gui
  (testing "ssl key can be set via the gui (#20319)"
    (mt/with-dynamic-fn-redefs [secret/value-as-file!
                                (fn [driver details secret-property & [_ext]]
                                  (str "file:" secret-property "="  (u/bytes-to-string (:value (#'secret/resolve-secret-map driver details secret-property)))))]
      (is (= "file:ssl-key=/clientkey.pkcs12"
             (:sslkey
              (#'postgres/ssl-params
               {:ssl true
                :ssl-client-cert-options "local"
                :ssl-client-cert-path "/client.pem"
                :ssl-key-options "local"
                :ssl-key-password-value "sslclientkeypw!"
                :ssl-key-path "/clientkey.pkcs12" ;; <-- this is what is set via ui.
                :ssl-mode "verify-ca"
                :ssl-root-cert-options "local"
                :ssl-root-cert-path "/root.pem"
                :ssl-use-client-auth true
                :tunnel-enabled false
                :advanced-options false
                :dbname "metabase"
                :engine :postgres
                :host "localhost"
                :user "bcm"
                :password "abcdef123"
                :port 5432})))))))

(deftest pkcs-12-extension-test
  (testing "Uploaded PKCS-12 SSL keys are stored in a file with the .p12 extension (#20319)"
    (letfn [(absolute-path [^java.io.File file]
              (some-> file .getAbsolutePath))]
      (is (-> (#'postgres/ssl-params
               {:ssl                 true
                :ssl-key-options     "uploaded"
                :ssl-key-value       "data:application/x-pkcs12;base64,SGVsbG8="
                :ssl-mode            "require"
                :ssl-use-client-auth true
                :tunnel-enabled      false
                :advanced-options    false
                :dbname              "metabase"
                :engine              :postgres
                :host                "localhost"
                :user                "bcm"
                :password            "abcdef123"
                :port                5432})
              :sslkey
              absolute-path
              (str/ends-with? ".p12"))))))

(deftest syncable-schemas-test
  (mt/test-driver :postgres
    (testing "`syncable-schemas` should return schemas that should be synced"
      (mt/with-empty-db
        (is (= #{"public"}
               (driver/syncable-schemas driver/*driver* (lib.metadata/database (mt/metadata-provider)))))))
    (testing "metabase_cache schemas should be excluded"
      (mt/dataset test-data
        (mt/with-persistence-enabled! [persist-models!]
          (let [conn-spec (sql-jdbc.conn/db->pooled-connection-spec (lib.metadata/database (mt/metadata-provider)))]
            (mt/with-temp [:model/Card _ {:name "model"
                                          :type :model
                                          :dataset_query (mt/mbql-query categories)
                                          :database_id (mt/id)}]
              (persist-models!)
              (is (some (partial re-matches #"metabase_cache(.*)")
                        (map :schema_name (jdbc/query conn-spec "SELECT schema_name from INFORMATION_SCHEMA.SCHEMATA;"))))
              (is (nil? (some (partial re-matches #"metabase_cache(.*)")
                              (driver/syncable-schemas driver/*driver* (lib.metadata/database (mt/metadata-provider)))))))))))))

(deftest table-privileges-test
  (mt/test-driver :postgres
    (testing "`table-privileges` should return the correct data for current_user and role privileges"
      (mt/with-empty-db
        (let [conn-spec      (sql-jdbc.conn/db->pooled-connection-spec (lib.metadata/database (mt/metadata-provider)))
              get-privileges (fn []
                               (sql-jdbc.conn/with-connection-spec-for-testing-connection
                                [spec [:postgres (assoc (:details (mt/db)) :user "privilege_rows_test_example_role")]]
                                 (mt/with-dynamic-fn-redefs [sql-jdbc.conn/db->pooled-connection-spec (fn [_] spec)]
                                   (set (sql-jdbc.sync/current-user-table-privileges driver/*driver* spec)))))]
          (try
            (jdbc/execute! conn-spec (str
                                      "DROP SCHEMA IF EXISTS \"dotted.schema\" CASCADE;"
                                      "DROP SCHEMA IF EXISTS \"doublequote\"\"schema\" CASCADE;"
                                      "CREATE SCHEMA \"doublequote\"\"schema\";"
                                      "CREATE TABLE \"doublequote\"\"schema\".\"doublequote\"\"table\" (id INTEGER);"
                                      "CREATE SCHEMA \"dotted.schema\";"
                                      "CREATE TABLE \"dotted.schema\".bar (id INTEGER);"
                                      "CREATE TABLE \"dotted.schema\".\"dotted.table\" (id INTEGER);"
                                      "CREATE TABLE \"dotted.schema\".\"dotted.partial_select\" (id INTEGER);"
                                      "CREATE TABLE \"dotted.schema\".\"dotted.partial_update\" (id INTEGER);"
                                      "CREATE TABLE \"dotted.schema\".\"dotted.partial_insert\" (id INTEGER, text TEXT);"
                                      "CREATE VIEW \"dotted.schema\".\"dotted.view\" AS SELECT 'hello world';"
                                      "CREATE MATERIALIZED VIEW \"dotted.schema\".\"dotted.materialized_view\" AS SELECT 'hello world';"
                                      "DROP ROLE IF EXISTS privilege_rows_test_example_role;"
                                      "CREATE ROLE privilege_rows_test_example_role WITH LOGIN;"
                                      "GRANT SELECT ON \"doublequote\"\"schema\".\"doublequote\"\"table\" TO privilege_rows_test_example_role;"
                                      "GRANT SELECT ON \"dotted.schema\".\"dotted.table\" TO privilege_rows_test_example_role;"
                                      "GRANT UPDATE ON \"dotted.schema\".\"dotted.table\" TO privilege_rows_test_example_role;"
                                      "GRANT SELECT (id) ON \"dotted.schema\".\"dotted.partial_select\" TO privilege_rows_test_example_role;"
                                      "GRANT UPDATE (id) ON \"dotted.schema\".\"dotted.partial_update\" TO privilege_rows_test_example_role;"
                                      "GRANT INSERT (text) ON \"dotted.schema\".\"dotted.partial_insert\" TO privilege_rows_test_example_role;"
                                      "GRANT SELECT ON \"dotted.schema\".\"dotted.view\" TO privilege_rows_test_example_role;"
                                      "GRANT SELECT ON \"dotted.schema\".\"dotted.materialized_view\" TO privilege_rows_test_example_role;"))
            (testing "check that without USAGE privileges on the schema, nothing is returned"
              (is (= #{}
                     (get-privileges))))
            (testing "with USAGE privileges, SELECT and UPDATE privileges are returned"
              (jdbc/execute! conn-spec (str "GRANT USAGE ON SCHEMA \"doublequote\"\"schema\" TO privilege_rows_test_example_role;"
                                            "GRANT USAGE ON SCHEMA \"dotted.schema\" TO privilege_rows_test_example_role;"))
              (is (= (-> #{{:role   nil,
                            :schema "doublequote\"schema",
                            :table  "doublequote\"table",
                            :update false,
                            :select true,
                            :insert false,
                            :delete false}}
                         (into (map #(merge {:role   nil
                                             :schema "dotted.schema"
                                             :update false
                                             :select false
                                             :insert false
                                             :delete false} %)
                                    [{:table  "dotted.materialized_view"
                                      :select true}
                                     {:table "dotted.view"
                                      :select true}
                                     {:table "dotted.table"
                                      :select true
                                      :update true}
                                     {:table "dotted.partial_select"
                                      :select true}
                                     {:table "dotted.partial_update"
                                      :update true}
                                     {:table "dotted.partial_insert"
                                      :insert true}])))
                     (get-privileges))))
            (finally
              (doseq [stmt ["REVOKE ALL PRIVILEGES ON ALL TABLES IN SCHEMA \"doublequote\"\"schema\" FROM privilege_rows_test_example_role;"
                            "REVOKE ALL PRIVILEGES ON SCHEMA \"doublequote\"\"schema\" FROM privilege_rows_test_example_role;"
                            "REVOKE ALL PRIVILEGES ON ALL TABLES IN SCHEMA \"dotted.schema\" FROM privilege_rows_test_example_role;"
                            "REVOKE ALL PRIVILEGES ON SCHEMA \"dotted.schema\" FROM privilege_rows_test_example_role;"
                            "DROP ROLE privilege_rows_test_example_role;"]]
                (jdbc/execute! conn-spec stmt)))))))))

(deftest query-canceled?-test
  (testing "Recognizes timeout exceptions from postgres"
    (mt/test-driver :postgres
      (mt/dataset test-data
        (let [long-sleep-sql "select pg_sleep(5)"]
          (sql-jdbc.execute/do-with-connection-with-options
           :postgres (mt/id) nil
           (fn [conn]
             (with-open [stmt (sql-jdbc.sync.common/prepare-statement :postgres conn long-sleep-sql [])]
               (try (doto stmt
                      (.setQueryTimeout 1)
                      (.execute))
                    (throw (ex-info "Query successfully executed. Should sleep for 5s with a timeout of 1s" {}))
                    (catch Throwable e
                      (is (driver/query-canceled? :postgres e))))))))))))

(deftest ^:parallel set-role-statement-test
  (testing "set-role-statement should return a SET ROLE command, with the role quoted if it contains special characters"
    (mt/test-driver :postgres
      (sql-jdbc.execute/do-with-connection-with-options
       :postgres (mt/id) nil
       (fn [conn]
         (are [role expected] (= expected
                                 (driver.sql-jdbc/set-role-statement :postgres conn role))
           "MY_ROLE"                      "SET ROLE MY_ROLE;"
           "ROLE123"                      "SET ROLE ROLE123;"
           "lowercase_role"               "SET ROLE lowercase_role;"
           "Role.123"                     "SET ROLE \"Role.123\";"
           "$role"                        "SET ROLE \"$role\";"
           "role\"; SELECT sleep(10); --" "SET ROLE \"role\"\"; SELECT sleep(10); --\";"
           ;; None (special role in Postgres to revert back to login role; should not be quoted)
           "none"                         "SET ROLE none;"
           "NONE"                         "SET ROLE NONE;"))))))

(deftest get-tables-parity-with-jdbc-test
  (testing "make sure our get-tables return result consistent with jdbc getTables"
    (mt/test-driver :postgres
      (mt/with-empty-db
        (sql-jdbc.execute/do-with-connection-with-options
         :postgres
         (mt/id)
         nil
         (fn [^Connection conn]
           (let [do-test (fn [& {:keys [schema-pattern table-pattern schemas tables]
                                 :or   {schema-pattern "public%" ;; postgres get-tables exclude system tables by default
                                        schemas        nil
                                        table-pattern  "%"
                                        tables         nil}
                                 :as _opts}]
                           (is (= (into #{} (#'sql-jdbc.describe-database/jdbc-get-tables
                                             :postgres (.getMetaData conn) nil schema-pattern table-pattern
                                             ["TABLE" "PARTITIONED TABLE" "VIEW" "FOREIGN TABLE" "MATERIALIZED VIEW"]))
                                  (into #{} (map #(dissoc % :estimated_row_count))
                                        (#'postgres/get-tables (lib.metadata/database (mt/metadata-provider)) schemas tables)))))]
             (doseq [stmt ["CREATE TABLE public.table (id INTEGER, type TEXT);"
                           "CREATE UNIQUE INDEX idx_table_type ON public.table(type);"
                           "CREATE TABLE public.partition_table (id INTEGER) PARTITION BY RANGE (id);"
                           "CREATE UNIQUE INDEX idx_partition_table_id ON public.partition_table(id);"
                           "CREATE SEQUENCE public.table_id_seq;"
                           "CREATE VIEW public.view AS SELECT * FROM public.table;"
                           "CREATE TYPE public.enum_type AS ENUM ('a', 'b', 'c');"
                           "CREATE MATERIALIZED VIEW public.materialized_view AS SELECT * FROM public.table;"
                           "CREATE SCHEMA public_2;"
                           "CREATE TABLE public_2.table (id INTEGER);"]]
               (next.jdbc/execute! conn [stmt]))
             (testing "without any filters"
               (do-test))
             (testing "filter by schema"
               (do-test :schema-pattern "private" :schemas ["private"]))
             (testing "filter by table name"
               (do-test :table-pattern "table" :tables ["table"])))))))))

(deftest ^:parallel date-plus-integer-test
  (testing "Can we add a {{date}} template tag parameter to an integer in SQL queries? (#40755)"
    (mt/test-driver :postgres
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

(deftest ^:parallel xml-column-is-readable-test
  (mt/test-driver :postgres
    (let [xml-str "<abc>abc</abc>"]
      (is (= [[xml-str]]
             (mt/rows
              (qp/process-query
               {:database (mt/id)
                :type :native
                :native {:query (format "SELECT '%s'::xml" xml-str)}})))))))

(deftest ^:parallel temporal-column-with-binning-keeps-type
  (mt/test-driver :postgres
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
            (is (= (->> unbinned-query qp/process-query mt/cols (map :database_type))
                   (->> binned-query   qp/process-query mt/cols (map :database_type))))))))))

(deftest ^:parallel datetime-diff-works-for-all-units
  (mt/test-driver :postgres
    (let [mp (mt/metadata-provider)]
      (doseq [[field units] [[:birth_date [:year :quarter :month :week :day]]
                             [:created_at [:year :quarter :month :week :day :hour :minute :second]]]
              unit units]
        (testing (str "field " (name field) " can be datetime-diffed for " (name unit))
          (let [field-md (lib.metadata/field mp (mt/id :people field))
                query (-> (lib/query mp (lib.metadata/table mp (mt/id :people)))
                          (lib/expression "DIFF" (lib/expression-clause :datetime-diff
                                                                        [field-md field-md unit]
                                                                        nil))
                          (lib/limit 1))]
            (is (->> query qp/process-query mt/rows))))))))

(deftest have-select-privelege?-timeout-test
  (mt/test-driver :postgres
    (let [{schema :schema, table-name :name} (t2/select-one :model/Table :id (mt/id :checkins))]
      (qp.store/with-metadata-provider (mt/id)
        (testing "checking select privilege defaults to allow on timeout (#56737)"
          (mt/with-dynamic-fn-redefs [sql-jdbc.describe-database/simple-select-probe-query (constantly ["SELECT pg_sleep(3)"])]
            (binding [sql-jdbc.describe-database/*select-probe-query-timeout-seconds* 1]
              (sql-jdbc.execute/do-with-connection-with-options
               driver/*driver*
               (mt/id)
               nil
               (fn [^java.sql.Connection conn]
                 (is (true? (sql-jdbc.sync.interface/have-select-privilege?
                             driver/*driver* conn schema table-name))))))))))))

(deftest sync-writable-test
  (mt/test-driver :postgres
    (testing "`sync-tables-and-database!` should set is_writable correctly based on table privileges"
      (let [db-name "sync_writable_test"
            details (tx/dbdef->connection-details :postgres :db {:database-name db-name})]
        (tx/drop-if-exists-and-create-db! driver/*driver* db-name)
        ;; fixture DDL on a scratch pg database with no :model/Database row, so raw jdbc on the spec
        #_{:clj-kondo/ignore [:discouraged-var]}
        (jdbc/with-db-connection [conn (sql-jdbc.conn/connection-details->spec :postgres details)]
          (try
            (jdbc/execute! conn "CREATE SCHEMA IF NOT EXISTS sync_test_schema")
            (doseq [stmt ["CREATE TABLE sync_test_schema.readonly_table (id INTEGER);"
                          "CREATE TABLE sync_test_schema.readwrite_table (id INTEGER);"
                          "CREATE TABLE sync_test_schema.fullaccess_table (id INTEGER);"]]
              (jdbc/execute! conn stmt))
            (jdbc/execute! conn "DROP USER IF EXISTS sync_writable_test_user")
            (jdbc/execute! conn "CREATE USER sync_writable_test_user WITH PASSWORD 'password'")
            (jdbc/execute! conn "GRANT USAGE ON SCHEMA sync_test_schema TO sync_writable_test_user")
            (jdbc/execute! conn "GRANT SELECT ON sync_test_schema.readonly_table TO sync_writable_test_user")
            (jdbc/execute! conn "GRANT SELECT, INSERT ON sync_test_schema.readwrite_table TO sync_writable_test_user")
            (jdbc/execute! conn "GRANT SELECT, INSERT, UPDATE, DELETE ON sync_test_schema.fullaccess_table TO sync_writable_test_user")
            (let [user-connection-details (assoc details
                                                 :user "sync_writable_test_user"
                                                 :password "password")]
              (mt/with-temp [:model/Database database {:engine "postgres", :details user-connection-details}]
                (sync/sync-database! (:id database))
                (testing "only fullaccess table has writeable permissions"
                  (is (= {"readonly_table"   false
                          "readwrite_table"  false
                          "fullaccess_table" true}
                         (t2/select-fn->fn :name :is_writable :model/Table :db_id (:id database)))))
                (testing "After granting full access to all tables and re-syncing"
                  (doseq [table-name ["readonly_table" "readwrite_table"]]
                    (jdbc/execute! conn (format "GRANT INSERT, UPDATE, DELETE ON sync_test_schema.%s TO sync_writable_test_user" table-name)))
                  (sync/sync-database! (:id database))
                  (is (= {"readonly_table"   true
                          "readwrite_table"  true
                          "fullaccess_table" true}
                         (t2/select-fn->fn :name :is_writable :model/Table :db_id (:id database)))))))
            (finally
              (jdbc/execute! conn "DROP SCHEMA IF EXISTS sync_test_schema CASCADE")
              (jdbc/execute! conn "DROP USER IF EXISTS sync_writable_test_user"))))))))

(deftest ^:parallel null-array-query-test
  (testing "queries with nulls in arrays should be returned in a readable format"
    (mt/test-driver :postgres
      (is (= [[[nil]
               [nil nil]
               [1 nil 3]
               [[nil]]
               [[nil] [nil]]
               [[1 nil] [nil 2]]]]
             (->> (mt/native-query {:query "select array[null], array[null, null],
                                            array[1, null, 3], array[array[null]],
                                            array[array[null], array[null]],
                                            array[array[1, null], array[null, 2]]"})
                  mt/process-query
                  mt/rows))))))

(deftest ^:parallel arrays-have-base-type
  (testing "queries with pg arrays have a base type on column metadata (#63909)"
    (mt/test-drivers #{:postgres :motherduck}
      (is (=? [{:name "id"
                :database_type "int4"
                :base_type :type/Integer}
               {:name "urls"
                :database_type "_text"
                :base_type :type/*}]
              (->> (mt/native-query {:query "SELECT *
                                             FROM (
                                               VALUES
                                                 (1, ARRAY['https://example.com', 'https://example.org']),
                                                 (2, ARRAY['https://test.com']),
                                                 (3, ARRAY['https://foo.com', 'https://bar.com', 'https://baz.com'])
                                             ) AS adhoc_table (id, urls);"})
                   mt/process-query
                   mt/cols))))))

(deftest can-edit-model-metadata
  (testing "queries with pg arrays have a base type on column metadata (#63909)"
    (mt/test-driver :postgres
      (let [query "SELECT *
                   FROM (
                     VALUES
                       (1, ARRAY['https://example.com', 'https://example.org']),
                       (2, ARRAY['https://test.com']),
                       (3, ARRAY['https://foo.com', 'https://bar.com', 'https://baz.com'])
                   ) AS adhoc_table (id, urls);"]
        (mt/with-temp [:model/Card model (mt/card-with-metadata
                                          {:name "model"
                                           :type :model
                                           :dataset_query (mt/native-query {:query query})
                                           :database_id (mt/id)})]
          ;; update cards such that base_type is missing, similuating existing data
          (t2/query {:update (t2/table-name :model/Card)
                     :set    {:result_metadata (json/encode [(first (:result_metadata model))
                                                             (assoc (second (:result_metadata model))
                                                                    :base_type nil)])}
                     :where  [:= :id (:id model)]})
          (let [response (mt/user-http-request :crowberto :put 200
                                               (format "card/%d" (:id model))
                                               {:dataset_query
                                                (mt/native-query {:query (str "-- comment at top\n " query)})})]
            (is (=? [{:name "id"
                      :database_type "int4"
                      :base_type "type/Integer"}
                     {:name "urls"
                      :database_type "_text"
                      :base_type "type/*"}]
                    (:result_metadata response)))))))))

(deftest ^:parallel detect-provider-from-database-test
  (let [tests [["Aiven" "mydb-project.aivencloud.com"]
               ["Amazon RDS" "czrs8kj4isg7.us-east-1.rds.amazonaws.com"]
               ["Azure" "production-flexible-server.postgres.database.azure.com"]
               ["Crunchy Data" "p.vbjrfujv5beutaoelw725gvi3i.db.postgresbridge.com"]
               ["DigitalOcean" "cluster-do-user-1234567-0.db.ondigitalocean.com"]
               ["Fly.io" "db.fly.dev"]
               ["Neon" "ep-autumn-frost-alwlmval-pooler.ap-southeast-1.aws.neon.tech"]
               ["PlanetScale" "my-db.horizon.psdb.cloud"]
               ["Railway" "nodejs-copy-production-7aa4.up.railway.app"]
               ["Render" "your_host_name.your_region-postgres.render.com"]
               ["Scaleway" "my-db.region-1.scw.cloud"]
               ["Supabase" "db.apbkobhfnmcqqzqeeqss.supabase.co"]
               ["Supabase" "aws-0-us-west-1.pooler.supabase.com"]
               ["Timescale" "service.project.tsdb.cloud.timescale.com"]]]
    (testing "full database entity detection with postgres engine"
      (doseq [[provider host] tests]
        (let [database {:details {:host host} :engine :postgres}]
          (is (= provider (provider-detection/detect-provider-from-database database))))))))

(deftest ^:parallel complex-types-in-notification-payload
  (mt/test-driver :postgres
    (testing "we handle complex types in notifications"
      (let [sql "SELECT
                    i AS id,
                    'User_' || i AS username,
                    -- JSON types
                    ('{\"userId\": ' || i || ', \"score\": ' || (i % 1000) || ', \"active\": ' || (i % 2 = 0)::text || '}')::jsonb AS settings,
                    -- Arrays
                    ARRAY['tag' || (i % 10), 'category' || (i % 5)]::text[] AS tags,
                    ARRAY[i, i*2, i*3]::integer[] AS numbers,
                    -- UUID
                    '7e3cd49d-bfe1-4620-83dd-0c163719175c'::uuid AS uuid,
                    -- Network
                    ('192.168.' || (i % 255) || '.' || ((i*7) % 255))::inet AS ip,
                    -- Geometric
                    point(i % 180 - 90, i % 360 - 180) AS coordinates,
                    circle(point(i % 100, i % 100), 50) AS area,
                    -- Text search
                    to_tsvector('english', 'Content for row ' || i) AS search_data,
                    -- Binary
                    decode(md5(i::text), 'hex') AS hash,
                    -- Range types
                    int4range(i, i + 100) AS value_range,
                    -- Money
                    ((RANDOM() * 1000)::numeric(10,2))::money AS price,
                    -- Standard
                    NOW() - ((i % 365) || ' days')::interval AS created_at
               FROM generate_series(1, 5000) AS i;"
            results (qp/process-query (mt/native-query {:query sql})
                                      (temp-storage/notification-rff
                                       {:budget (temp-storage/make-resident-budget
                                                 {:per-card 5000 :resident-cap Long/MAX_VALUE :floor Long/MAX_VALUE})}
                                       {:context 'complex-types-in-notification-payload}))]
        (is (integer? (:data.rows-file-size results)))
        (is (temp-storage/streaming-temp-file? (-> results :data :rows)))
        (is (=? [1
                 "User_1"
                 "{\"score\": 1, \"active\": false, \"userId\": 1}"
                 ["tag1" "category1"]
                 [1 2 3]
                 ;; match on type
                 uuid?
                 "192.168.1.7"
                 "(-89.0,-179.0)"
                 "<(1.0,1.0),50.0>"
                 "'1':4 'content':1 'row':3"
                 "\\xc4ca4238a0b923820dcc509a6f75849b"
                 "[1,101)"
                 ;; match on type
                 decimal?
                 ;; we don't have an easy way to recognize a datetime string. assuming if it's a string and query
                 ;; doesnt error then it worked
                 string?]
                (-> results :data :rows deref first)))))))

(defn- hex->bytes [hex]
  (->> (partition 2 hex)
       (map #(apply str %))
       (map #(Integer/parseInt % 16))
       (map unchecked-byte)
       byte-array))

(deftest bytea-column-not-truncated-test
  (testing "fix for #30671"
    (mt/test-drivers #{:postgres :motherduck}
      (mt/dataset (mt/dataset-definition
                   "bytea_dataset"
                   [["bytea_table"
                     [{:field-name "bytea_col", :base-type {:native "bytea"}, :effective-type :type/*}]
                     [[(hex->bytes "900000000000810074123E9DB008AB5C")]
                      [(hex->bytes "900000000000475000DE4EC0C0A920AB")]]]])
        (let [mp (mt/metadata-provider)]
          (is (= [[1 "\\x900000000000810074123e9db008ab5c"]
                  [2 "\\x900000000000475000de4ec0c0a920ab"]]
                 (->> (lib.metadata/table mp (mt/id :bytea_table))
                      (lib/query mp)
                      (qp/process-query)
                      (mt/rows)))))))))

(defn- pg-obj [type val]
  (doto (PGobject.) (.setType type) (.setValue val)))

(deftest pgobject-freeze-thaw-test
  (letfn [(test-pgobject-caching [obj]
            (is (= obj (-> obj nippy/freeze nippy/thaw))))]
    (testing "Simple PGobject instances can be frozen and thawed"
      (test-pgobject-caching (pg-obj "foo_type" "abc_val")))
    (testing "PGobjects in an array can be frozen and thawed"
      (let [pg-obj-1 (pg-obj "foo_type" "abc_val")
            pg-obj-2 (pg-obj "foo_type" "xyz_val")
            pg-obj-arr [pg-obj-1 pg-obj-2]]
        (test-pgobject-caching pg-obj-arr)))
    (testing "PGobjects in a map can be frozen and thawed"
      (let [pg-object (pg-obj "foo_type" "abc_val")
            pg-obj-map {:data [pg-object] :metadata {:type "test"}}]
        (test-pgobject-caching pg-obj-map)))))

(deftest canceled-query-no-stacktrace-test
  (mt/test-driver :postgres
    (letfn [(catch-exceptions [run]
              (let [query    (cond-> {:type :query, :database 1}
                               (= driver/*driver* :postgres) (lib.convert/->mbql5))
                    metadata {}
                    rows     []
                    qp       (fn [query rff]
                               (run)
                               (binding [qp.pipeline/*execute* (fn [_driver _query respond]
                                                                 (respond metadata rows))]
                                 (qp.pipeline/*run* query rff)))
                    qp       (catch-exceptions/catch-exceptions qp)
                    result   (driver/with-driver driver/*driver*
                               (qp (qp/userland-query query) qp.reducible/default-rff))]
                (cond-> result
                  (map? result) (update :data dissoc :rows))))
            (cancel-messages []
              (comp
               (filter (comp #(str/includes? % "canceling statement due to user request")
                             :message))
               ;; grab first line of the log message to exclude huge stacktrace
               (map (comp first str/split-lines :message))))]
      (mt/with-log-messages-for-level [log-messages :error]
        (testing "Regular exceptions are logged"
          (catch-exceptions (fn [] (throw (ex-info "Regular error during query" {}))))
          (is (>= (count (log-messages)) 1)
              "Regular exceptions should be logged")))
      (testing "Query cancellation exceptions are not logged"
        (mt/with-log-messages-for-level [log-messages :error]
          (let [pg-cancel-ex (PSQLException. "canceling statement due to user request" PSQLState/QUERY_CANCELED)]
            ;; Wrap it in an ExceptionInfo with the :query-canceled? flag, as our code does
            (catch-exceptions
             (fn [] (throw (ex-info "Error executing query: canceling statement due to user request"
                                    {:driver driver/*driver*
                                     :sql    ["SELECT pg_sleep(1000)"]
                                     :params []
                                     :type   qp.error-type/invalid-query
                                     :query/query-canceled? true}
                                    pg-cancel-ex)))))
          (is (= 0 (count (into [] (cancel-messages) (log-messages))))
              "Query cancellation exceptions should not be logged")))
      (let [mp (mt/metadata-provider)]
        ;; Refresh the permission set in case the metadata provider created this test DB.
        (mt/with-test-user :rasta
          (binding [qp.pipeline/*canceled-chan* (a/promise-chan)]
            (future
              (Thread/sleep 400)
              (a/put! qp.pipeline/*canceled-chan* :cancel))
            (mt/with-log-messages-for-level [messages :error]
              (let [response (qp/process-query (assoc-in (lib/native-query mp "select pg_sleep(8), false")
                                                         [:middleware :userland-query?] true))]
                (is (= "ERROR: canceling statement due to user request" (:error response)))
                (let [bad-messages (into [] (cancel-messages) (messages))]
                  (is (empty? bad-messages)))))))))))

(deftest bit-strings-can-be-filtered
  (mt/test-driver :postgres
    (mt/dataset (mt/dataset-definition
                 "bit_string_dataset"
                 [["bit_string_table"
                   [{:field-name "single_bit", :base-type {:native "BIT"}}
                    {:field-name "fixed_bit", :base-type {:native "BIT(8)"}}
                    {:field-name "var_bit", :base-type {:native "VARBIT(16)"}}
                    {:field-name "bit_varying", :base-type {:native "BIT VARYING(32)"}}]
                   [[(pg-obj "BIT" "1") (pg-obj "BIT" "10101010") (pg-obj "BIT" "1101") (pg-obj "BIT" "111000111")]
                    [(pg-obj "BIT" "0") (pg-obj "BIT" "00001111") (pg-obj "BIT" "10101") (pg-obj "BIT" "1001001")]
                    [nil nil nil nil]]]])
      (let [mp (mt/metadata-provider)
            base-query (lib/query mp (lib.metadata/table mp (mt/id :bit_string_table)))]
        (testing "can query all rows"
          (is (= [[1 "1" "10101010" "1101" "111000111"]
                  [2 "0" "00001111" "10101" "1001001"]
                  [3 nil nil nil nil]]
                 (mt/rows (qp/process-query base-query)))))
        (testing "can filter by single_bit column"
          (let [single-bit-col (mt/id :bit_string_table :single_bit)
                query (-> base-query
                          (lib/filter (lib/= (lib.metadata/field mp single-bit-col)
                                             "1")))]
            (is (= [[1 "1" "10101010" "1101" "111000111"]]
                   (mt/rows (qp/process-query query))))))
        (testing "can filter by fixed_bit column"
          (let [fixed-bit-col (mt/id :bit_string_table :fixed_bit)
                query (-> base-query
                          (lib/filter (lib/= (lib.metadata/field mp fixed-bit-col)
                                             "00001111")))]
            (is (= [[2 "0" "00001111" "10101" "1001001"]]
                   (mt/rows (qp/process-query query))))))
        (testing "can filter by var_bit column"
          (let [var-bit-col (mt/id :bit_string_table :var_bit)
                query (-> base-query
                          (lib/filter (lib/= (lib.metadata/field mp var-bit-col)
                                             "1101")))]
            (is (= [[1 "1" "10101010" "1101" "111000111"]]
                   (mt/rows (qp/process-query query))))))
        (testing "can filter by bit_varying column"
          (let [bit-varying-col (mt/id :bit_string_table :bit_varying)
                query (-> base-query
                          (lib/filter (lib/= (lib.metadata/field mp bit-varying-col)
                                             "1001001")))]
            (is (= [[2 "0" "00001111" "10101" "1001001"]]
                   (mt/rows (qp/process-query query))))))
        (let [fixed-bit-col (mt/id :bit_string_table :fixed_bit)]
          (testing "can filter with not equals"
            (let [query (-> base-query
                            (lib/filter (lib/!= (lib.metadata/field mp fixed-bit-col)
                                                "00001111")))]
              (is (= [[1 "1" "10101010" "1101" "111000111"]
                      [3 nil nil nil nil]]
                     (mt/rows (qp/process-query query))))))
          (testing "can filter with is empty"
            (let [query (-> base-query
                            (lib/filter (lib/is-empty (lib.metadata/field mp fixed-bit-col))))]
              (is (= [[3 nil nil nil nil]]
                     (mt/rows (qp/process-query query))))))
          (testing "can filter with is not empty"
            (let [query (-> base-query
                            (lib/filter (lib/not-empty (lib.metadata/field mp fixed-bit-col))))]
              (is (= [[1 "1" "10101010" "1101" "111000111"]
                      [2 "0" "00001111" "10101" "1001001"]]
                     (mt/rows (qp/process-query query)))))))))))

(deftest set-network-timeout-test
  (mt/test-driver :postgres
    (testing "network hangs are interrupted after *network-timeout-ms*"
      (binding [driver.settings/*network-timeout-ms* 3000]
        (is (thrown-with-msg?
             org.postgresql.util.PSQLException
             #"An I/O error occurred while sending to the backend"
             (try
               (sql-jdbc.execute/do-with-connection-with-options
                driver/*driver* (mt/id) nil
                (fn [^Connection conn]
                  (with-open [stmt (.createStatement conn)]
                    (.execute stmt "SELECT pg_sleep(6)"))))
               (catch Exception e
                 (is (true? (some #(instance? java.net.SocketTimeoutException %)
                                  (u/full-exception-chain e))))
                 (throw e)))))))
    (testing "network hangs are not interrupted before *network-timeout-ms*"
      (is (true?
           (sql-jdbc.execute/do-with-connection-with-options
            driver/*driver* (mt/id) nil
            (fn [^Connection conn]
              (with-open [stmt (.createStatement conn)]
                (.execute stmt "SELECT pg_sleep(6)")))))))))

(deftest ^:parallel parse-final-identifier-test
  (mt/test-driver :postgres
    (testing "`final` is allowed as identifier and parsed correctly"
      (mt/with-temp [:model/Database db {:engine "postgres"
                                         :name "final"
                                         :default_schema "public"
                                         :initial_sync_status "complete"}
                     :model/Table t {:name "final"
                                     :schema "public"
                                     :db_id (:id db)}
                     :model/Field _ {:name "final"
                                     :table_id (:id t)}]
        (mt/with-db
          db
          (let [mp (mt/metadata-provider)
                query (lib/native-query mp "select final from final")
                broken-query (lib/native-query mp "select final, xix from final")]
            (is (=? #{{:table (:id t)}}
                    (driver/native-query-deps :postgres query)))
            (is (=? [{:name "final"
                      :lib/desired-column-alias "final"}]
                    (driver/native-result-metadata :postgres query)))
            (is (=? {:type :missing-column
                     :name "xix"}
                    (first (driver/validate-native-query-fields :postgres broken-query))))))))))

;;; ---------------------------------------- Workspace provisioning ----------------------------------------------

(defmacro ^:private with-drop-schema!
  "Run `body`, ensuring `schema` is dropped (CASCADE) on `admin-spec` afterward."
  [admin-spec schema & body]
  `(try
     ~@body
     (finally
       (jdbc/execute! ~admin-spec
                      [(format "DROP SCHEMA IF EXISTS %s CASCADE"
                               (sql.u/quote-name :postgres :schema ~schema))]))))

(defmacro ^:private with-drop-role!
  "Run `body`, ensuring `role` is dropped on `admin-spec` afterward."
  [admin-spec role & body]
  `(try
     ~@body
     (finally
       (jdbc/execute! ~admin-spec
                      [(format "DROP ROLE IF EXISTS %s"
                               (sql.u/quote-name :postgres :field ~role))]))))

(deftest workspace-precondition-usage-grant-option-test
  (mt/test-driver :postgres
    (testing "assert-has-usage-grant-option! throws when current_user lacks USAGE WITH GRANT OPTION on the schema"
      (mt/with-empty-db
        (let [admin-spec (sql-jdbc.conn/db->pooled-connection-spec (driver.u/ensure-lib-database (mt/db)))
              role       "ws_pre_usage_role"
              schema     "ws_pre_usage_schema"
              password   (str (random-uuid))]
          (with-drop-role! admin-spec role
            (with-drop-schema! admin-spec schema
              (let [qrole   (sql.u/quote-name :postgres :field role)
                    qschema (sql.u/quote-name :postgres :schema schema)]
                (jdbc/execute! admin-spec
                               [(format (str "CREATE ROLE %s WITH LOGIN PASSWORD '%s'; "
                                             "CREATE SCHEMA %s; "
                                             ;; USAGE without WITH GRANT OPTION
                                             "GRANT USAGE ON SCHEMA %s TO %s;")
                                        qrole password qschema qschema qrole)])
                (sql-jdbc.conn/with-connection-spec-for-testing-connection
                 [user-spec [:postgres (assoc (:details (mt/db)) :user role :password password)]]
                  (testing "fails when grant option is missing"
                    (is (thrown-with-msg?
                         clojure.lang.ExceptionInfo
                         #"USAGE WITH GRANT OPTION"
                         (postgres/assert-has-usage-grant-option! user-spec schema))))
                  (testing "passes once WITH GRANT OPTION is granted"
                    (jdbc/execute! admin-spec
                                   [(format "GRANT USAGE ON SCHEMA %s TO %s WITH GRANT OPTION"
                                            qschema qrole)])
                    (is (nil? (postgres/assert-has-usage-grant-option! user-spec schema)))))))))))))

(deftest workspace-precondition-table-grant-option-test
  (mt/test-driver :postgres
    (testing "assert-has-grant-option! throws when current_user lacks SELECT WITH GRANT OPTION on a schema table"
      (mt/with-empty-db
        (let [admin-spec (sql-jdbc.conn/db->pooled-connection-spec (driver.u/ensure-lib-database (mt/db)))
              role       "ws_pre_table_role"
              schema     "ws_pre_table_schema"
              table      "ws_pre_table_t"
              password   (str (random-uuid))]
          (with-drop-role! admin-spec role
            (with-drop-schema! admin-spec schema
              (let [qrole   (sql.u/quote-name :postgres :field role)
                    qschema (sql.u/quote-name :postgres :schema schema)
                    qtable  (sql.u/quote-name :postgres :table table)
                    qobject (str qschema "." qtable)]
                (jdbc/execute! admin-spec
                               [(format (str "CREATE ROLE %s WITH LOGIN PASSWORD '%s'; "
                                             "CREATE SCHEMA %s; "
                                             "CREATE TABLE %s (id INT); "
                                             ;; Pass the schema-USAGE precondition so we test the table check in isolation.
                                             "GRANT USAGE ON SCHEMA %s TO %s WITH GRANT OPTION; "
                                             ;; SELECT *without* WITH GRANT OPTION
                                             "GRANT SELECT ON %s TO %s;")
                                        qrole password qschema qobject qschema qrole qobject qrole)])
                (sql-jdbc.conn/with-connection-spec-for-testing-connection
                 [user-spec [:postgres (assoc (:details (mt/db)) :user role :password password)]]
                  (testing "fails and names the offending table"
                    (is (thrown-with-msg?
                         clojure.lang.ExceptionInfo
                         #"SELECT WITH GRANT OPTION"
                         (postgres/assert-has-grant-option! user-spec schema))))
                  (testing "passes once SELECT WITH GRANT OPTION is granted"
                    (jdbc/execute! admin-spec
                                   [(format "GRANT SELECT ON %s TO %s WITH GRANT OPTION"
                                            qobject qrole)])
                    (is (nil? (postgres/assert-has-grant-option! user-spec schema)))))))))))))

(deftest workspace-precondition-alter-default-privileges-test
  (mt/test-driver :postgres
    (testing "assert-can-alter-default-privileges! throws when an object owner is not a role the current_user belongs to"
      (mt/with-empty-db
        (let [admin-spec (sql-jdbc.conn/db->pooled-connection-spec (driver.u/ensure-lib-database (mt/db)))
              role       "ws_pre_adp_role"
              owner      "ws_pre_adp_other_owner"
              schema     "ws_pre_adp_schema"
              table      "ws_pre_adp_t"
              password   (str (random-uuid))]
          (with-drop-role! admin-spec role
            (with-drop-role! admin-spec owner
              (with-drop-schema! admin-spec schema
                (let [qrole   (sql.u/quote-name :postgres :field role)
                      qowner  (sql.u/quote-name :postgres :field owner)
                      qschema (sql.u/quote-name :postgres :schema schema)
                      qobject (str qschema "." (sql.u/quote-name :postgres :table table))]
                  (jdbc/execute! admin-spec
                                 [(format (str "CREATE ROLE %s WITH LOGIN PASSWORD '%s'; "
                                               "CREATE ROLE %s; "
                                               "CREATE SCHEMA %s; "
                                               "GRANT USAGE ON SCHEMA %s TO %s WITH GRANT OPTION; "
                                               "CREATE TABLE %s (id INT); "
                                               "ALTER TABLE %s OWNER TO %s;")
                                          qrole password qowner qschema qschema qrole qobject qobject qowner)])
                  (sql-jdbc.conn/with-connection-spec-for-testing-connection
                   [user-spec [:postgres (assoc (:details (mt/db)) :user role :password password)]]
                    (testing "fails and names the unmemberable owner"
                      (is (thrown-with-msg?
                           clojure.lang.ExceptionInfo
                           #"login \"ws_pre_adp_role\" lacks the privileges of 1 role.*`GRANT \"ws_pre_adp_other_owner\" TO \"ws_pre_adp_role\"( WITH INHERIT TRUE)?;`"
                           (postgres/assert-can-alter-default-privileges! user-spec schema))))
                    (testing "passes once the current_user becomes a member of the owner role"
                      (jdbc/execute! admin-spec
                                     [(format "GRANT %s TO %s" qowner qrole)])
                      (is (nil? (postgres/assert-can-alter-default-privileges! user-spec schema))))))))))))))

(deftest ^:synchronized workspace-destroy-survives-foreign-grantor-default-priv-test
  ;; PostgreSQL counterpart to Redshift's GHY-3709 destroy fix. The Redshift
  ;; driver had to grow explicit `pg_default_acl` discovery + per-grantor
  ;; REVOKEs because Redshift's `DROP OWNED BY` semantics differ from PG. PG's
  ;; destroy issues `DROP OWNED BY <iso-user>` which removes default-priv ACL
  ;; entries where the iso-user appears as a grantee, regardless of who granted
  ;; them. This test pins that contract: seed a foreign-grantor default-priv
  ;; row targeting the iso-user and confirm `destroy-workspace-isolation!`
  ;; still cleans up without raising "user cannot be dropped because some
  ;; objects depend on it".
  (mt/test-driver :postgres
    (testing "destroy succeeds when a non-current_user grantor seeded a default-priv targeting the iso-user"
      (mt/with-empty-db
        (let [admin-spec (sql-jdbc.conn/db->pooled-connection-spec (driver.u/ensure-lib-database (mt/db)))
              grantor    "ws_destroy_foreign_grantor"
              schema     "ws_destroy_foreign_schema"
              qgrantor   (sql.u/quote-name :postgres :field grantor)
              qschema    (sql.u/quote-name :postgres :schema schema)
              workspace  {:id   (rand-int Integer/MAX_VALUE)
                          :name "wsd-foreign-destroy"}]
          (with-drop-role! admin-spec grantor
            (with-drop-schema! admin-spec schema
              (jdbc/execute! admin-spec
                             [(format (str "CREATE ROLE %s WITH LOGIN PASSWORD 'pwd'; "
                                           "GRANT %s TO CURRENT_USER; "
                                           "CREATE SCHEMA %s AUTHORIZATION %s;")
                                      qgrantor qgrantor qschema qgrantor)])
              (let [workspace+det (merge workspace (driver/workspace-isolation-details :postgres (mt/db) workspace))
                    ;; the shared test cluster grants CREATE on public to PUBLIC on Postgres 14, which init
                    ;; refuses; metabase.driver.postgres.workspace-test covers that check
                    _             (mt/with-dynamic-fn-redefs [postgres/check-no-public-create-anywhere! (constantly nil)]
                                    (driver/init-workspace-isolation! :postgres (mt/db) workspace+det))
                    iso-user      (-> workspace+det :database_details :user)
                    qiso          (sql.u/quote-name :postgres :field iso-user)]
                (try
                  ;; Seed the foreign-grantor default-priv: set the grantor role and
                  ;; issue ALTER DEFAULT PRIVILEGES so the resulting pg_default_acl
                  ;; row is owned by the grantor, not by current_user.
                  (jdbc/execute! admin-spec
                                 [(format (str "SET ROLE %s; "
                                               "ALTER DEFAULT PRIVILEGES IN SCHEMA %s "
                                               "GRANT SELECT ON TABLES TO %s; "
                                               "RESET ROLE;")
                                          qgrantor qschema qiso)])
                  (testing "destroy completes without error"
                    (is (nil? (driver/destroy-workspace-isolation! :postgres (mt/db) workspace+det))))
                  (testing "the iso-user has been dropped"
                    (is (empty? (jdbc/query admin-spec
                                            ["SELECT 1 FROM pg_roles WHERE rolname = ?" iso-user]))))
                  (finally
                    ;; If destroy raised, the iso-user may still exist -- clean up so the
                    ;; with-drop-role!/with-drop-schema! frames don't fail on the schema.
                    ;; Log instead of swallowing so CI surfaces orphan-role accumulation
                    ;; rather than masking it behind a failed schema drop downstream.
                    (try (jdbc/execute! admin-spec
                                        [(format "DROP OWNED BY %s CASCADE" qiso)])
                         (catch Throwable t
                           (log/warnf t "Test cleanup: DROP OWNED BY %s failed" qiso)))
                    (try (jdbc/execute! admin-spec
                                        [(format "DROP USER IF EXISTS %s" qiso)])
                         (catch Throwable t
                           (log/warnf t "Test cleanup: DROP USER %s failed" qiso)))))))))))))

(deftest ^:synchronized reducible-query-streams-large-result-set-test
  (testing "reducible-query streams large result sets via a server-side cursor (autoCommit=false)"
    (mt/test-driver :postgres
      ;; A 2.1-billion-row generate_series in the SELECT list streams row-by-row (no server-side materialization).
      ;; Pulling just the first few is fast ONLY if reducible-query streams (a cursor) and stops early; without
      ;; streaming the JDBC driver buffers the whole ResultSet (~2.1B rows) and OOMs at any heap size.
      (let [n      Integer/MAX_VALUE
            result (sql-jdbc.execute/reducible-query
                    (lib.metadata/database (mt/metadata-provider)) [(format "SELECT generate_series(1, %d) AS i" n)])]
        (testing "only the first rows are pulled, not all ~2 billion"
          (is (= [1 2 3] (into [] (comp (take 3) (map :i)) result))))))))

(deftest ^:parallel url-building-details-reject-separators-test
  (doseq [details [{:host "localhost" :port 5432 :user "u" :db "a?b"}
                   {:host "localhost:5432/d?b" :port 5432 :user "u" :db "d"}]]
    (testing (pr-str details)
      (is (=? {:status-code 400}
              (try (driver.u/validate-connection-parameters! :postgres details)
                   nil
                   (catch clojure.lang.ExceptionInfo e
                     (ex-data e))))))))

(deftest ^:synchronized workspace-isolation-accepts-an-id-only-database-test
  (mt/test-driver :postgres
    (testing "init and destroy load the Database by id, so an id-only database map works, as it did before #85487"
      (let [database  {:id (mt/id)}
            ws-id     (str "idonly" (mt/random-hash))
            workspace (merge {:id ws-id}
                             (driver/workspace-isolation-details :postgres (mt/db) {:id ws-id}))]
        (try
          ;; the shared test cluster grants CREATE on public to PUBLIC on Postgres 14, which init refuses;
          ;; metabase.driver.postgres.workspace-test covers that check
          (is (= :ok (mt/with-dynamic-fn-redefs [postgres/check-no-public-create-anywhere! (constantly nil)]
                       (driver/init-workspace-isolation! :postgres database workspace)
                       :ok)))
          (finally
            (is (= :ok (do (driver/destroy-workspace-isolation! :postgres database workspace) :ok)))))))))

(deftest pinned-current-datetime-is-an-instant-literal-test
  (testing "while the clock is pinned, the current time is a literal of the pinned instant, with its offset"
    (mt/with-results-timezone-id "Asia/Tokyo"
      (driver/with-driver :postgres
        (let [form (qp.timezone/with-pinned-now (t/instant "2020-06-17T12:00:00Z")
                     (sql.qp/current-datetime-honeysql-form :postgres))]
          (is (= ["timestamp with time zone '2020-06-17 21:00:00.000 +09:00'"]
                 (sql.qp/format-honeysql :postgres form)))
          (is (= "timestamptz" (h2x/database-type form))))))))

(deftest failed-parameterized-query-in-a-test-transaction-reports-its-own-error-test
  (mt/test-driver :postgres
    (testing "inside a transaction, a parameterized query that fails reports its own error, not \"current transaction is aborted\""
      ;; The `:sql-jdbc` test connection, without the autosave the `:postgres` one adds: the transaction Redshift runs.
      ((get-method driver/do-with-test-connection :sql-jdbc)
       :postgres
       (mt/id)
       (fn [conn]
         ;; The driver opens the transaction with the first statement it executes.
         (driver/query-on-connection :postgres conn ["SELECT 1" []] {})
         (is (thrown-with-msg? Exception #"column \"no_such_column\" does not exist"
                               (driver/query-on-connection :postgres conn ["SELECT no_such_column WHERE 1 = ?" [1]] {}))))))))

(deftest parameter-in-a-comment-on-a-streaming-connection-gets-the-friendly-error-test
  (mt/test-driver :postgres
    (testing "outside a data-test run, a connection with autocommit off still checks the parameter count"
      ;; Downloads and other streamed queries turn autocommit off on Postgres.
      (sql-jdbc.execute/do-with-connection-with-options
       :postgres
       (mt/id)
       {:stream? true}
       (fn [^java.sql.Connection conn]
         (is (false? (.getAutoCommit conn)))
         (is (thrown-with-msg? Exception #"more parameters than we can handle"
                               (.close ^java.sql.PreparedStatement (sql-jdbc.execute/prepared-statement
                                                                    :postgres conn "SELECT 1 -- ?" [1])))))))))

(deftest table-sample-compile-test
  (mt/test-driver :postgres
    (testing "a stage with :table-sample reads the source table with TABLESAMPLE SYSTEM"
      (let [query (-> (lib/query (mt/metadata-provider) (lib.metadata/table (mt/metadata-provider) (mt/id :venues)))
                      (lib/limit 10)
                      (lib/with-table-sample {:percent 2.5}))]
        (is (re-find #"FROM \"public\".\"venues\" TABLESAMPLE SYSTEM \(2\.5\)"
                     (:query (qp.compile/compile query))))))
    (testing "the sample query of sync, with its text expressions, keeps the clause"
      (let [mp    (mt/metadata-provider)
            table (lib.metadata/table mp (mt/id :venues))
            query (#'table-rows-sample/table-rows-sample-query mp table (lib.metadata/fields mp (mt/id :venues))
                                                               {:truncation-size 50 :table-sample {:percent 2.5}})
            sql   (:query (qp.compile/compile query))]
        (is (re-find #"TABLESAMPLE SYSTEM \(2\.5\)" sql))
        (is (re-find #"(?i)substring" sql))))))

(deftest table-random-sample-test
  (mt/test-driver :postgres
    ;; sync reads samples with no user; the namespace fixture binds a user who is not an admin
    (mt/with-test-user :crowberto
      (let [table  (t2/select-one :model/Table :id (mt/id :venues))
            fields [(t2/select-one :model/Field :id (mt/id :venues :name))]
            sample #(table-rows-sample-test/table-random-sample-with-sqls :postgres table fields %)]
        (testing "the driver reads a block sample of about the sample size, with a limit it does not usually reach"
          (is (driver.u/supports? :postgres :table-random-sample (mt/db)))
          (let [{:keys [method fraction result sqls]} (sample {:rows 100 :row-count 100})]
            (is (= :block method))
            (is (= 1.0 fraction))
            (is (=? [#".*TABLESAMPLE SYSTEM \(100\.0\) LIMIT 200"] sqls))
            (is (= 100 (count result)))))
        (testing "the driver declines, so that sync reads the first rows, when there is no row count estimate"
          (is (= {:method :first-rows :sqls []} (sample {:rows 100 :row-count nil}))))))))

(deftest table-random-sample-truncation-size-test
  (mt/test-driver :postgres
    (mt/with-test-user :crowberto
      (let [table  (t2/select-one :model/Table :id (mt/id :venues))
            fields [(t2/select-one :model/Field :id (mt/id :venues :name))]
            sqls   #(:sqls (table-rows-sample-test/table-random-sample-with-sqls :postgres table fields %))]
        (testing "without :truncation-size the block sample reads text columns in full"
          (let [[sql :as all] (sqls {:rows 100 :row-count 1000})]
            (is (= 1 (count all)))
            (is (re-find #"TABLESAMPLE SYSTEM" sql))
            (is (not (re-find #"(?i)substring" sql)))))
        (testing "the block sample truncates text columns to the :truncation-size that sync passes"
          (let [[sql :as all] (sqls {:rows 100 :row-count 1000 :truncation-size 50})]
            (is (= 1 (count all)))
            (is (re-find #"TABLESAMPLE SYSTEM" sql))
            (is (re-find #"(?i)substring\(.*, 1, 50\)" sql))))))))

(deftest ^:parallel table-sample-split-stage-compile-test
  (let [mp     (lib.tu/merged-mock-metadata-provider meta/metadata-provider {:database {:engine :postgres}})
        stages (fn [nest query]
                 (mapv :table-sample (:stages (nest (qp.preprocess/preprocess query)))))]
    (driver/with-driver :postgres
      (qp.store/with-metadata-provider mp
        (testing "a breakout on an expression splits the stage; the sample stays with the source table"
          (let [query (as-> (lib/query mp (meta/table-metadata :venues)) $
                        (lib/expression $ "price2" (lib/+ (meta/field-metadata :venues :price) 1))
                        (lib/breakout $ (lib/expression-ref $ "price2"))
                        (lib/aggregate $ (lib/count))
                        (lib/with-table-sample $ {:percent 2.5}))
                sql   (:query (qp.compile/compile query))]
            (is (= [{:percent 2.5} nil] (stages driver-api/nest-expressions query)))
            (is (re-find #"\(SELECT .* FROM \"PUBLIC\"\.\"VENUES\" TABLESAMPLE SYSTEM \(2\.5\)\)" sql))
            (is (= 1 (count (re-seq #"TABLESAMPLE" sql))))))
        (testing "a cumulative aggregation with a breakout splits the stage; the sample stays with the source table"
          (let [query (-> (lib/query mp (meta/table-metadata :checkins))
                          (lib/breakout (lib/with-temporal-bucket (meta/field-metadata :checkins :date) :month))
                          (lib/aggregate (lib/cum-count))
                          (lib/with-table-sample {:percent 2.5}))
                sql   (:query (qp.compile/compile query))]
            (is (= [{:percent 2.5} nil]
                   (stages driver-api/nest-breakouts-in-stages-with-window-aggregation query)))
            (is (re-find #"\(SELECT .* FROM \"PUBLIC\"\.\"CHECKINS\" TABLESAMPLE SYSTEM \(2\.5\)\)" sql))
            (is (= 1 (count (re-seq #"TABLESAMPLE" sql))))))))))

(defn- changes-since-analyze
  "The change counter and the last `ANALYZE` time of the table `table-name`, as the statistics views show them on
  `conn`. The counter of a partitioned table is the sum of the counters of its partitions."
  [conn table-name]
  (first (jdbc/query conn [(format (str "SELECT CASE WHEN c.relkind = 'p'"
                                        " THEN (SELECT COALESCE(SUM(pg_stat_get_mod_since_analyze(p.relid)), 0)"
                                        " FROM pg_partition_tree(c.oid) p WHERE p.isleaf)"
                                        " ELSE pg_stat_get_mod_since_analyze(c.oid) END::bigint AS modified,"
                                        " GREATEST(pg_stat_get_last_analyze_time(c.oid),"
                                        " pg_stat_get_last_autoanalyze_time(c.oid)) AS analyzed_at"
                                        " FROM pg_class c WHERE c.oid = '%s'::regclass")
                                   table-name)])))

(defn- wait-for-statistics!
  "Wait until the statistics views show `pred` true of [[changes-since-analyze]] of `table-name`, for at most 20 s, and
  return what they show then. A backend publishes its change counts some time after its transaction: up to 10 s later
  when it is idle on Postgres 15 and later, and only at its next statement before that. So `conn` is the connection
  that made the changes, and the statements of the wait make it publish them."
  [conn table-name pred]
  (or (u/poll {:thunk       #(changes-since-analyze conn table-name)
               :done?       pred
               :timeout-ms  20000
               :interval-ms 100})
      (changes-since-analyze conn table-name)))

(defn- analyze!
  "Run ANALYZE on the table `table-name` on `conn`, after the views show `changed` changes, and wait until they show the
  ANALYZE: its time, and no changes since. Otherwise the counts of an earlier write can arrive after the ANALYZE."
  [conn table-name changed]
  (wait-for-statistics! conn table-name #(= changed (:modified %)))
  (jdbc/execute! conn [(str "ANALYZE " table-name)])
  (wait-for-statistics! conn table-name #(and (some? (:analyzed_at %)) (zero? (:modified %)))))

(defn- insert-and-analyze!
  "Insert the rows of `select-sql` into the table `table-name` on `conn`, and [[analyze!]] it."
  [conn table-name select-sql]
  (let [n (first (jdbc/execute! conn [(format "INSERT INTO %s %s" table-name select-sql)]))]
    (analyze! conn table-name n)))

(defn- create-analyzed-table!
  "Create the table `table-name` with the column `k`, and [[insert-and-analyze!]] the rows of `select-sql`."
  [conn table-name select-sql]
  (jdbc/execute! conn [(format "CREATE TABLE %s (k int) WITH (autovacuum_enabled = false)" table-name)])
  (insert-and-analyze! conn table-name select-sql))

(defn- change-rows!
  "Run the statement `sql`, which changes rows of `table-name`, and wait until its change counter is `expected`."
  [conn table-name sql expected]
  (jdbc/execute! conn [sql])
  (wait-for-statistics! conn table-name #(= expected (:modified %))))

(defn- table-statistics-of
  "The answer of [[driver/table-statistics]] for the table `table-name` in `public`, with the Field `k`."
  ([table-name]
   (table-statistics-of table-name {}))
  ([table-name field-props]
   (mt/with-temp [:model/Table table {:db_id (mt/id) :name table-name :schema "public"}
                  :model/Field k     (merge {:table_id (:id table) :name "k" :base_type :type/Integer
                                             :database_type "int4"}
                                            field-props)]
     (driver/table-statistics :postgres (lib.metadata/database (mt/metadata-provider)) table [k]
                              {:max-cost :metadata}))))

(defn- distinct-count-of-k [answer]
  (some-> answer :fields vals first :fingerprint :global :distinct-count))

(defn- do-with-connection-and-dropped-tables!
  "Call `f` with a db-spec of one connection to the test database, dropping the tables `table-names` before and
  after."
  [table-names f]
  (let [spec  (sql-jdbc.conn/db->pooled-connection-spec (lib.metadata/database (mt/metadata-provider)))
        drop! #(jdbc/execute! spec [(str "DROP TABLE IF EXISTS " (str/join ", " table-names))])]
    (drop!)
    (try
      (sql-jdbc.execute/do-with-connection-with-options
       :postgres (mt/id) {:write? true}
       (fn [^Connection conn]
         (f {:connection conn})))
      (finally
        (drop!)))))

(defn- do-with-stats-table!
  "Create the table `kb_stats` with 1,000 rows: `a` with 10 values and NULL in a tenth of the rows, `b` unique; run
  `analyze?` ANALYZE, and call `f` with its Table and Fields."
  [analyze? f]
  (do-with-connection-and-dropped-tables!
   ["kb_stats"]
   (fn [conn]
     (jdbc/execute! conn ["CREATE TABLE kb_stats (a int, b int, j json) WITH (autovacuum_enabled = false)"])
     (let [n (first (jdbc/execute! conn [(str "INSERT INTO kb_stats"
                                              " SELECT CASE WHEN g % 10 = 0 THEN NULL ELSE g % 10 END, g,"
                                              " CASE WHEN g % 2 = 0 THEN NULL ELSE json_build_object('g', g) END"
                                              " FROM generate_series(1, 1000) g")]))]
       (when analyze? (analyze! conn "kb_stats" n)))
     (mt/with-temp [:model/Table table {:db_id (mt/id) :name "kb_stats" :schema "public"}
                    :model/Field a     {:table_id (:id table) :name "a" :base_type :type/Integer :database_type "int4"}
                    :model/Field b     {:table_id (:id table) :name "b" :base_type :type/Integer :database_type "int4"}
                    :model/Field j     {:table_id (:id table) :name "j" :base_type :type/JSON :database_type "json"}]
       (f table [a b j])))))

(deftest table-statistics-test
  (mt/test-driver :postgres
    (is (driver.u/supports? :postgres :table-statistics (mt/db)))
    (testing "the statistics of ANALYZE in pg_stats: distinct counts and nil fractions, as sampled by ANALYZE"
      (do-with-stats-table!
       true
       (fn [table [a b j]]
         (let [answer (driver/table-statistics :postgres (lib.metadata/database (mt/metadata-provider)) table [a b j]
                                               {:max-cost :metadata})]
           (testing "no distinct count for a column whose n_distinct is 0, which means unknown, such as json"
             (is (nil? (get-in answer [:fields (:id j) :fingerprint :global :distinct-count]))))
           (is (mr/validate ::driver/table-statistics.result answer))
           (testing "a distinct count that counts NULL as a value, as a sample does"
             (is (= 10 (get-in answer [:fields (:id a) :fingerprint :global :distinct-count]))))
           (is (< 0.09 (get-in answer [:fields (:id a) :fingerprint :global :nil%]) 0.11))
           (is (= 1000 (get-in answer [:fields (:id b) :fingerprint :global :distinct-count])))
           (is (=? {:source :catalog :kind :sampled :collected-at #"^\d{4}-.*Z$"}
                   (get-in answer [:fields (:id a) :origin])))
           (is (=? {:value 1000 :origin {:source :catalog :kind :estimate}} (:row-count answer)))))))
    (testing "a table that ANALYZE has not read: nothing"
      (do-with-stats-table!
       false
       (fn [table fields]
         (is (= {} (driver/table-statistics :postgres (lib.metadata/database (mt/metadata-provider)) table fields
                                            {:max-cost :metadata}))))))
    (testing "only the row count when that is what is wanted"
      (do-with-stats-table!
       true
       (fn [table fields]
         (let [answer (driver/table-statistics :postgres (lib.metadata/database (mt/metadata-provider)) table fields
                                               {:max-cost :metadata :want #{:row-count}})]
           (is (=? {:row-count {:value 1000}} answer))
           (is (not (contains? answer :fields)))))))
    (testing "nothing that is not wanted"
      (do-with-stats-table!
       true
       (fn [table fields]
         (is (= {} (driver/table-statistics :postgres (lib.metadata/database (mt/metadata-provider)) table fields
                                            {:max-cost :metadata :want #{:values}}))))))))

(deftest fingerprints-use-pg-stats-test
  (mt/test-driver :postgres
    (testing "sync takes the distinct count of a column from pg_stats, which reads more rows than the sample"
      (do-with-connection-and-dropped-tables!
       ["kb_big"]
       (fn [conn]
         (create-analyzed-table! conn "kb_big" "SELECT g FROM generate_series(1, 20000) g")
         (mt/with-temp [:model/Table table {:db_id (mt/id) :name "kb_big" :schema "public"}
                        :model/Field k     {:table_id (:id table) :name "k" :base_type :type/Integer
                                            :database_type "int4"}]
           (binding [sync.fingerprint/*refingerprint?* true]
             (sync.fingerprint/fingerprint-table! table))
           (let [{:keys [fingerprint fingerprint_origin]} (t2/select-one :model/Field :id (:id k))]
             (testing "premise: the sample reads at most 10,000 rows, so it counts at most 10,000 values"
               (is (= 10000 table-rows-sample/max-sample-rows)))
             (is (= 20000 (get-in fingerprint [:global :distinct-count])))
             (is (= #{"global.distinct-count" "global.nil%"} (set (map :part (:parts fingerprint_origin)))))
             (is (every? #(= [:catalog :sampled] [(:source %) (:kind %)]) (:parts fingerprint_origin))))))))))

(deftest table-statistics-of-parents-and-stale-tables-test
  (mt/test-driver :postgres
    (do-with-connection-and-dropped-tables!
     ["kb_child" "kb_parent" "kb_part_1" "kb_part_2" "kb_parted" "kb_stale"]
     (fn [conn]
       (testing "a partitioned table: the statistics over its partitions"
         (jdbc/execute! conn ["CREATE TABLE kb_parted (k int) PARTITION BY RANGE (k)"])
         (jdbc/execute! conn [(str "CREATE TABLE kb_part_1 PARTITION OF kb_parted FOR VALUES FROM (0) TO (500)"
                                   " WITH (autovacuum_enabled = false)")])
         (jdbc/execute! conn [(str "CREATE TABLE kb_part_2 PARTITION OF kb_parted FOR VALUES FROM (500) TO (1000)"
                                   " WITH (autovacuum_enabled = false)")])
         (insert-and-analyze! conn "kb_parted" "SELECT g % 50 + (g % 2) * 500 FROM generate_series(1, 1000) g")
         (is (= 50 (distinct-count-of-k (table-statistics-of "kb_parted")))))
       (testing "a partitioned table whose partitions changed much since its ANALYZE: nothing"
         (is (=? {:modified 2000}
                 (change-rows! conn "kb_parted" "INSERT INTO kb_parted SELECT g % 1000 FROM generate_series(1, 2000) g"
                               2000)))
         (is (= {} (table-statistics-of "kb_parted"))))
       (testing "a table with inheritance children: nothing"
         (jdbc/execute! conn ["CREATE TABLE kb_parent (k int) WITH (autovacuum_enabled = false)"])
         (jdbc/execute! conn ["CREATE TABLE kb_child () INHERITS (kb_parent) WITH (autovacuum_enabled = false)"])
         (insert-and-analyze! conn "kb_parent" "SELECT g FROM generate_series(1, 100) g")
         (is (= {} (table-statistics-of "kb_parent"))))
       (testing "a table that changed much since its ANALYZE: nothing"
         (create-analyzed-table! conn "kb_stale" "SELECT g % 5 FROM generate_series(1, 1000) g")
         (is (=? {:modified 5000}
                 (change-rows! conn "kb_stale" "INSERT INTO kb_stale SELECT g FROM generate_series(1, 5000) g" 5000)))
         (is (= {} (table-statistics-of "kb_stale"))))))))

(deftest table-statistics-after-reset-of-change-counters-test
  (mt/test-driver :postgres
    (do-with-connection-and-dropped-tables!
     ["kb_reset"]
     (fn [conn]
       (create-analyzed-table! conn "kb_reset" "SELECT g % 5 FROM generate_series(1, 1000) g")
       (testing "control: a table just analyzed gets its statistics"
         (is (= 5 (distinct-count-of-k (table-statistics-of "kb_reset")))))
       (change-rows! conn "kb_reset" "UPDATE kb_reset SET k = k * 1000 + (random() * 999)::int" 1000)
       (testing "control: with every row changed and the counter showing it, nothing"
         (is (= {} (table-statistics-of "kb_reset"))))
       (jdbc/query conn ["SELECT pg_stat_reset_single_table_counters('kb_reset'::regclass)"])
       (testing "premise: the reset leaves no change counter and no analyze time"
         (is (=? {:modified 0 :analyzed_at nil}
                 (wait-for-statistics! conn "kb_reset" #(and (zero? (:modified %)) (nil? (:analyzed_at %)))))))
       (testing "statistics older than the changes are not used when the change counters were reset"
         (is (= {} (table-statistics-of "kb_reset"))))))))

(defn- extension-available? [conn extension]
  (seq (jdbc/query conn ["SELECT 1 FROM pg_available_extensions WHERE name = ?" extension])))

(deftest table-statistics-of-changed-foreign-table-test
  (mt/test-driver :postgres
    (let [file "/tmp/kb_foreign.csv"]
      (sql-jdbc.execute/do-with-connection-with-options
       :postgres (mt/id) {:write? true}
       (fn [^Connection connection]
         (let [conn {:connection connection}]
           (when (extension-available? conn "file_fdw")
             (try
               (jdbc/execute! conn ["CREATE EXTENSION IF NOT EXISTS file_fdw"])
               (jdbc/execute! conn ["CREATE SERVER kb_files FOREIGN DATA WRAPPER file_fdw"])
               (jdbc/execute! conn [(format "COPY (SELECT g FROM generate_series(1, 1000) g) TO '%s' (FORMAT csv)"
                                            file)])
               (jdbc/execute! conn [(format (str "CREATE FOREIGN TABLE kb_foreign (k int) SERVER kb_files"
                                                 " OPTIONS (filename '%s', format 'csv')")
                                            file)])
               (jdbc/execute! conn ["ANALYZE kb_foreign"])
               (wait-for-statistics! conn "kb_foreign" #(some? (:analyzed_at %)))
               (testing "premise: pg_stats holds the statistics of the analyzed rows, all distinct"
                 (is (= [{:n_distinct -1.0}]
                        (jdbc/query conn [(str "SELECT n_distinct FROM pg_stats"
                                               " WHERE tablename = 'kb_foreign' AND attname = 'k'")]))))
               (jdbc/execute! conn [(format "COPY (SELECT g %% 3 FROM generate_series(1, 1000) g) TO '%s' (FORMAT csv)"
                                            file)])
               (testing "premise: the rows differ from the analyzed ones, and the change counter does not show it"
                 (is (= 3 (:n (first (jdbc/query conn ["SELECT count(DISTINCT k) AS n FROM kb_foreign"])))))
                 (is (=? {:modified 0} (changes-since-analyze conn "kb_foreign"))))
               (testing "statistics older than the changes of a foreign table are not used"
                 (is (= {} (table-statistics-of "kb_foreign"))))
               (finally
                 (jdbc/execute! conn ["DROP SERVER IF EXISTS kb_files CASCADE"]))))))))))

(driver/register! ::postgres-child, :parent :postgres)

(deftest table-statistics-only-for-postgres-itself-test
  (testing "control: Postgres itself supports it"
    (is (true? (driver/database-supports? :postgres :table-statistics nil))))
  (testing "a driver derived from Postgres does not"
    (is (false? (driver/database-supports? ::postgres-child :table-statistics nil))))
  (when (isa? driver/hierarchy :redshift :postgres)
    (testing "Redshift does not"
      (is (false? (driver/database-supports? :redshift :table-statistics nil))))))

(deftest table-statistics-up-to-a-tenth-of-rows-changed-test
  (mt/test-driver :postgres
    (do-with-connection-and-dropped-tables!
     ["kb_tenth"]
     (fn [conn]
       (create-analyzed-table! conn "kb_tenth" "SELECT g FROM generate_series(1, 1000) g")
       (testing "premise: the row count of the ANALYZE"
         (is (=? {:row-count {:value 1000}} (table-statistics-of "kb_tenth"))))
       (testing "a tenth of the rows changed: the statistics"
         (is (=? {:modified 100}
                 (change-rows! conn "kb_tenth" "UPDATE kb_tenth SET k = -k WHERE k <= 100" 100)))
         (is (= 1000 (distinct-count-of-k (table-statistics-of "kb_tenth")))))
       (testing "one row more than a tenth changed: nothing"
         (is (=? {:modified 101}
                 (change-rows! conn "kb_tenth" "UPDATE kb_tenth SET k = -k WHERE k = 101" 101)))
         (is (= {} (table-statistics-of "kb_tenth"))))))))

(deftest table-statistics-of-partitioned-table-at-most-7-days-old-test
  (mt/test-driver :postgres
    (do-with-connection-and-dropped-tables!
     ["kb_old_parted"]
     (fn [conn]
       (jdbc/execute! conn ["CREATE TABLE kb_old_parted (k int) PARTITION BY RANGE (k)"])
       (jdbc/execute! conn ["CREATE TABLE kb_old_parted_1 PARTITION OF kb_old_parted FOR VALUES FROM (0) TO (1000)"])
       (jdbc/execute! conn ["INSERT INTO kb_old_parted SELECT g % 5 FROM generate_series(1, 1000) g"])
       (jdbc/execute! conn ["ANALYZE kb_old_parted"])
       (wait-for-statistics! conn "kb_old_parted" #(some? (:analyzed_at %)))
       (let [in-days #(t/mock-clock (t/plus (t/instant) (t/days %)) (t/zone-id "UTC"))]
         (testing "statistics 6 days old are used"
           (mt/with-clock (in-days 6)
             (is (= 5 (distinct-count-of-k (table-statistics-of "kb_old_parted"))))))
         (testing "statistics 8 days old are not"
           (mt/with-clock (in-days 8)
             (is (= {} (table-statistics-of "kb_old_parted"))))))))))

(deftest table-statistics-skip-nested-json-fields-test
  (mt/test-driver :postgres
    (do-with-connection-and-dropped-tables!
     ["kb_nested"]
     (fn [conn]
       (jdbc/execute! conn [(str "CREATE TABLE kb_nested (k int, \"j → k\" int, j json)"
                                 " WITH (autovacuum_enabled = false)")])
       (insert-and-analyze! conn "kb_nested" (str "SELECT g % 5, g % 5, json_build_object('k', g)"
                                                  " FROM generate_series(1, 1000) g"))
       (testing "control: the column whose name the nested field has gets its statistics"
         (is (= 5 (distinct-count-of-k (table-statistics-of "kb_nested" {:name "j → k"})))))
       (testing "a nested JSON field gets nothing, even when a column has its name"
         (is (nil? (:fields (table-statistics-of "kb_nested" {:name "j → k" :nfc_path ["j" "k"]})))))))))

(deftest table-statistics-query-time-limit-test
  (mt/test-driver :postgres
    (do-with-connection-and-dropped-tables!
     ["kb_limit"]
     (fn [conn]
       (create-analyzed-table! conn "kb_limit" "SELECT g % 5 FROM generate_series(1, 1000) g")
       (let [options (atom [])
             orig    (mt/original-fn #'jdbc/query)]
         (mt/with-dynamic-fn-redefs [jdbc/query (fn [db sql-params & opts]
                                                  (when (str/includes? (first sql-params) "pg_stats")
                                                    (swap! options conj (first opts)))
                                                  (apply orig db sql-params opts))]
           (is (= 5 (distinct-count-of-k (table-statistics-of "kb_limit")))))
         (testing "the catalog query has a time limit of 15 s"
           (is (= [15] (map :timeout @options)))))))))

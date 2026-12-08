(ns ^:mb/driver-tests metabase.warehouses-rest.api-drivers-test
  "The tests from [[metabase.warehouses-rest.api-test]] that exercise database drivers."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.warehouses-rest.api-drivers-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [metabase.analytics.snowplow-test :as snowplow-test]
   [metabase.driver :as driver]
   [metabase.driver.settings :as driver.settings]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.driver.util :as driver.u]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [metabase.test.data.impl :as data.impl]
   [metabase.test.data.interface :as tx]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.util.quick-task :as quick-task]
   [metabase.util.random :as u.random]
   [metabase.warehouses-rest.api-test]
   [toucan2.core :as t2]
   [toucan2.jdbc.query :as t2.jdbc.query])
  (:import
   (java.sql Connection)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :plugins :test-drivers :row-lock))

(deftest create-db-succesful-track-snowplow-test
  ;; h2 is no longer supported as a db source
  ;; the rests are disj because it's timeouted when adding it as a DB for some reasons
  ;;
  ;; TODO (Cam 6/20/25) -- we should NOT be hardcoding driver names in tests
  (mt/test-drivers (disj (mt/normal-drivers-with-feature :test/dynamic-dataset-loading)
                         :h2 :bigquery-cloud-sdk :snowflake)
    (snowplow-test/with-fake-snowplow-collector
      (let [dataset-def (tx/get-dataset-definition (data.impl/resolve-dataset-definition *ns* 'avian-singles))]
        ;; trigger this to make sure the database exists before we add them
        (data.impl/get-or-create-database! driver/*driver* dataset-def)
        (mt/with-model-cleanup [:model/Database]
          (is (=? {:id int?}
                  (mt/user-http-request :crowberto :post 200 "database"
                                        {:name    (mt/random-name)
                                         :engine  (u/qualified-name driver/*driver*)
                                         :details (tx/dbdef->connection-details driver/*driver* nil dataset-def)})))
          (is (=? {"database"     (name driver/*driver*)
                   "database_id"  int?
                   "source"       "admin"
                   "dbms_version" string?
                   "event"        "database_connection_successful"}
                  (:data (last (snowplow-test/pop-event-data-and-user-id!))))))))))

(deftest update-database-enable-actions-open-connection-test
  (testing "Updating a database's `database-enable-actions` setting shouldn't close existing connections (metabase#27877)"
    (mt/test-drivers (filter #(isa? driver/hierarchy % :sql-jdbc)
                             (mt/normal-drivers-with-feature :actions :test/dynamic-dataset-loading))
      (let [;; 1. create a database and sync
            database-name      (u.random/random-name)
            empty-dbdef        {:database-name database-name}
            _                  (tx/create-db! driver/*driver* empty-dbdef)
            connection-details (tx/dbdef->connection-details driver/*driver* :db empty-dbdef)
            db                 (first (t2/insert-returning-instances! :model/Database {:name    database-name
                                                                                       :engine  (u/qualified-name driver/*driver*)
                                                                                       :details connection-details}))
            _                  (sync/sync-database! (:id db))
            ;; 2. start a long running process on another thread that uses a connection
            connections-stay-open? (future
                                     (sql-jdbc.execute/do-with-connection-with-options
                                      driver/*driver*
                                      (driver.u/ensure-lib-database db)
                                      nil
                                      (fn [^Connection conn]
                                        ;; sleep long enough to make sure the PUT request below finishes processing,
                                        ;; including any async operations that it might trigger
                                        (Thread/sleep 1000)
                                        ;; test the connection is open by executing a query
                                        (try
                                          (let [stmt      (.createStatement conn)
                                                resultset (.executeQuery stmt "SELECT 1")]
                                            (.next resultset))
                                          (catch Exception _e
                                            false)))))]
        ;; 3. update the database's `database-enable-actions` setting
        (mt/user-http-request :crowberto :put 200 (format "database/%d" (u/the-id db))
                              {:settings {:database-enable-actions true}})
        ;; 4. test the connection was still open at the end of it of the long running process
        (is (true? @connections-stay-open?))
        (tx/destroy-db! driver/*driver* empty-dbdef)))))

(deftest ^:parallel db-metadata-tables-have-non-nil-schemas
  (mt/test-drivers (mt/normal-drivers)
    (is (every? some?
                (->> (mt/user-http-request :crowberto :get 200
                                           (format "database/%d/metadata" (mt/id)))
                     :tables
                     (map :schema))))))

(deftest sync-schema-does-not-refetch-database-per-field-test
  (testing (str "GHY-3289: POST /api/database/:id/sync_schema must not read the Database row from the app DB once "
                "per column. The Database does not change during a sync, so the number of reads should not grow "
                "with the number of columns.")
    (mt/test-drivers #{:h2 :postgres}
      (mt/dataset (mt/dataset-definition "ghy_3289_wide"
                                         [["wide_table"
                                           (for [i (range 60)]
                                             {:field-name (str "col_" i) :base-type :type/Integer})
                                           [(vec (range 60))]]])
        ;; `mt/dataset` syncs the dataset's own Database when it loads. Sync a new Database row that points at the
        ;; same warehouse instead, so its Fields exist only if the sync_schema request really ran.
        (let [details (:details (mt/db))]
          (mt/with-temporary-setting-values [disable-auto-sync true]
            (mt/with-temp [:model/Database {db-id :id} {:engine (tx/driver) :details details}]
              (let [db-reads  (atom 0)
                    run-query (mt/original-fn #'t2.jdbc.query/reduce-jdbc-query)]
                (mt/with-dynamic-fn-redefs [quick-task/submit-task!           (fn [f]
                                                                                (binding [driver.settings/*allow-testing-h2-connections* true]
                                                                                  (f)))
                                            t2.jdbc.query/reduce-jdbc-query (fn [rf init conn model [sql :as sql-args] opts]
                                                                              ;; app DB quoting differs: "..." on Postgres and H2, `...` on MySQL.
                                                                              ;; The id is a `?` parameter under Honey SQL but an inlined literal
                                                                              ;; under FunnySQL, so accept either.
                                                                              (when (re-find #"(?i)^SELECT \* FROM [\"`]?metabase_database[\"`]? WHERE [\"`]?id[\"`]? = (?:\?|\d+)$" sql)
                                                                                (swap! db-reads inc))
                                                                              (run-query rf init conn model sql-args opts))]
                  (t2/select-one :model/Database :id db-id)
                  (testing "the counter sees a Database read on this app DB"
                    (is (= 1 @db-reads)))
                  (reset! db-reads 0)
                  (mt/user-http-request :crowberto :post 200 (format "database/%d/sync_schema" db-id)))
                (let [fields (->> (mt/user-http-request :crowberto :get 200 (format "database/%d/metadata" db-id))
                                  :tables
                                  (mapcat :fields))]
                  (testing "the sync ran and created a field for every column"
                    (is (<= 60 (count fields))))
                  (testing "the Database row is read a few times per sync, not once per column"
                    (is (< @db-reads 30))))))))))))

(deftest restore-sample-database-endpoint-test
  (testing "POST /api/database/sample_database"
    (testing "requires a superuser"
      (is (= "You don't have permissions to do that."
             (mt/user-http-request :rasta :post 403 "database/sample_database"))))
    (testing "restores and returns the sample database"
      (mt/with-model-cleanup [:model/Database]
        (is (=? {:is_sample true}
                (mt/user-http-request :crowberto :post 200 "database/sample_database")))))))

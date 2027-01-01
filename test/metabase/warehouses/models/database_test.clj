(ns metabase.warehouses.models.database-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [mb.hawk.assert-exprs.approximately-equal :as =?]
   [metabase.api.common :as api]
   [metabase.config.core :as config]
   [metabase.driver :as driver]
   [metabase.driver.settings :as driver.settings]
   [metabase.driver.util :as driver.u]
   [metabase.events.test-util :as events.tu]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.test-util :as lib.tu]
   [metabase.logger.core :as logger]
   [metabase.models.interface :as mi]
   [metabase.permissions.core :as perms]
   [metabase.permissions.data-permissions :as data-perms]
   [metabase.permissions.models.permissions-group-membership :as perms-group-membership]
   ;; binds mock metadata providers via the ambient store, which the code under test reads
   ^{:clj-kondo/ignore [:deprecated-namespace]} [metabase.query-processor.store :as qp.store]
   [metabase.request.core :as request]
   [metabase.search.ingestion :as search.ingestion]
   [metabase.secrets.core :as secret]
   [metabase.serialization.core :as serialization]
   [metabase.settings.core :refer [defsetting]]
   [metabase.sync.task.sync-databases :as task.sync-databases]
   [metabase.task.core :as task]
   [metabase.test :as mt]
   [metabase.test.data.interface :as tx]
   [metabase.test.fixtures :as fixtures]
   [metabase.transforms.models.transform :as transform]
   [metabase.util :as u]
   [metabase.util.encryption :as encryption]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.quick-task :as quick-task]
   [metabase.warehouses.models.database :as database]
   [metabase.warehouses.serialization :as warehouses.serialization]
   [metabase.warehouses.util :as warehouses.util]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :plugins :test-drivers))

(deftest should-auto-sync?-respects-disable-auto-sync-test
  (testing "should-auto-sync? gates automatically-triggered syncs on the disable-auto-sync setting,"
    (testing "so that newly inserted or edited databases skip Quartz trigger registration."
      (mt/with-temp [:model/Database db {}]
        (testing "default (disable-auto-sync=false): a regular database is auto-sync-eligible"
          (is (true? (database/should-auto-sync? (:id db)))))
        (testing "with disable-auto-sync=true: a regular database is not auto-sync-eligible"
          (mt/with-temporary-setting-values [disable-auto-sync true]
            (is (false? (database/should-auto-sync? (:id db))))))))
    (testing "but should-sync? (the gate for explicit, user-requested syncs) ignores the setting"
      (mt/with-temp [:model/Database db {}]
        (is (true? (database/should-sync? (:id db))))
        (mt/with-temporary-setting-values [disable-auto-sync true]
          (is (true? (database/should-sync? (:id db)))
              "an explicit Sync-now must remain available even when auto-sync is disabled")))))
  (testing "destination databases (router children) are excluded from both, regardless of the flag"
    (mt/with-temp [:model/Database router {}
                   :model/Database dest   {:router_database_id (:id router)}]
      (is (false? (database/should-sync? (:id dest))))
      (is (false? (database/should-auto-sync? (:id dest))))
      (mt/with-temporary-setting-values [disable-auto-sync true]
        (is (false? (database/should-sync? (:id dest))))
        (is (false? (database/should-auto-sync? (:id dest))))))))

(defn- trigger-for-db [db-id]
  (some (fn [{trigger-key :key, :as trigger}]
          (when (str/ends-with? trigger-key (str \. db-id))
            trigger))
        (:triggers (task/job-info "metabase.task.sync-and-analyze.job"))))

(deftest cleanup-permissions-after-delete-db-test
  (mt/with-temp [:model/Database {db-id :id} {}]
    (is (true? (t2/exists? :model/DataPermissions :db_id db-id)))
    (t2/delete! :model/Database :id db-id)
    (testing "All permissions are deleted when we delete the database"
      (is (false? (t2/exists? :model/DataPermissions :db_id db-id))))))

(deftest ^:synchronized delete-empty-database-does-not-run-field-delete-test
  (testing "Deleting a Database with no Fields avoids the locking bulk-delete query"
    (mt/with-temp [:model/Database {db-id :id} {}]
      (let [original-query-one @#'t2/query-one
            delete-queries     (atom [])]
        ;; A dynamic redef permanently proxies this hot var. This test is synchronized, so a temporary root swap is
        ;; both safe and cheaper for the rest of the test JVM.
        (with-redefs [t2/query-one (fn [& args]
                                     (swap! delete-queries into (filter :delete-from args))
                                     (apply original-query-one args))]
          (database/delete-for-databases! :model/Field [{:id db-id}]))
        (is (empty? @delete-queries))))))

(deftest ^:parallel delete-database-fields-test
  (testing "Fields, including nested Fields, are deleted when the Database has Fields"
    (mt/with-temp [:model/Database {db-id :id}     {}
                   :model/Table    {table-id :id}  {:db_id db-id}
                   :model/Field    {parent-id :id} {:table_id table-id}
                   :model/Field    _               {:table_id table-id :parent_id parent-id}]
      ;; This only deletes the test-local Database Fields created above.
      ;; [kondo-keep] suppresses a warning :redundant-ignore can't see; --audit rechecks
      #_{:clj-kondo/ignore [:metabase/validate-deftest]}
      (database/delete-for-databases! :model/Field [{:id db-id}])
      (is (not (t2/exists? :model/Field :id parent-id)))
      (is (not (t2/exists? :model/Field :table_id table-id))))))

(deftest delete-database-fields-statement-count-test
  (testing "deleting the nested Fields of a Database runs the same number of statements for 2 and 6 parent Fields"
    (mt/with-temp [:model/Database {db-id :id}    {}
                   :model/Table    {table-id :id} {:db_id db-id}]
      (let [counted (fn [n]
                      (let [parent-ids (t2/insert-returning-pks! :model/Field
                                                                 (for [i (range n)]
                                                                   {:table_id table-id :name (str "P" i)
                                                                    :base_type :type/Text :database_type "TEXT"}))]
                        (t2/insert! :model/Field (for [parent-id parent-ids]
                                                   {:table_id table-id :parent_id parent-id :name "C"
                                                    :base_type :type/Text :database_type "TEXT"}))
                        (t2/with-call-count [call-count]
                          (database/delete-for-databases! :model/Field [{:id db-id}])
                          (call-count))))]
        (counted 1)
        (is (= (counted 2) (counted 6)))
        (is (not (t2/exists? :model/Field :table_id table-id)))))))

(deftest tasks-test
  (testing "Sync tasks should get scheduled for a newly created Database"
    (mt/with-temp-scheduler!
      (task/init! ::task.sync-databases/SyncDatabases)
      (let [db-id (:id (first (database/create-databases! [{:name "Tasks Test" :engine :h2 :details {}}])))]
        (is (=? {:description         (format "sync-and-analyze Database %d" db-id)
                 :key                 (format "metabase.task.sync-and-analyze.trigger.%d" db-id)
                 :misfire-instruction "DO_NOTHING"
                 :may-fire-again?     true
                 :schedule            (mt/malli=? some?)
                 :final-fire-time     nil
                 :data                {"db-id" db-id}}
                (trigger-for-db db-id)))
        (testing "When deleting a Database, sync tasks should get removed"
          (database/delete-databases! [db-id])
          (is (= nil
                 (trigger-for-db db-id))))))))

(deftest create-databases-keeps-defaults-of-left-out-columns-test
  (testing "a bulk create of rows with different columns keeps the default of each column a row leaves out"
    (mt/with-model-cleanup [:model/Database]
      (let [[a b] (database/create-databases! [{:name "Defaults A" :engine :h2 :details {}}
                                               {:name "Defaults B" :engine :h2 :details {} :auto_run_queries false}])]
        (is (= [true false]
               (mapv #(t2/select-one-fn :auto_run_queries :model/Database :id (:id %)) [a b])))))))

(deftest delete-database-deletes-query-actions-test
  (testing "deleting a Database deletes the query Actions that run against it, including the ones without a model"
    (mt/with-temp [:model/Database    {db-id :id}     {}
                   :model/Action      {action-id :id} {:type :query :name "No model" :model_id nil}
                   :model/QueryAction _               {:action_id     action-id
                                                       :dataset_query {:database db-id
                                                                       :type     :native
                                                                       :native   {:query "select 1"}}}]
      (database/delete-databases! [db-id])
      (is (not (t2/exists? :model/Action :id action-id))))))

(deftest health-check-candidates-test
  (testing "startup health checks pick one representative database per engine: the lowest id, skipping
            audit/sample/destination databases"
    (mt/with-temp [:model/Database {router :id} {:engine :postgres}
                   :model/Database {dest :id}   {:engine :mysql :router_database_id router}
                   :model/Database {sample :id} {:engine :mysql :is_sample true}
                   :model/Database {audit :id}  {:engine :mysql :is_audit true}
                   :model/Database {stub :id}   {:engine :mysql :is_stub true}
                   :model/Database {_mysql :id} {:engine :mysql}
                   :model/Database {pg2 :id}    {:engine :postgres}
                   :model/Database {pg3 :id}    {:engine :postgres}]
      (let [candidates    (#'database/health-check-candidates)
            candidate-ids (into #{} (map :id) candidates)
            engines       (into #{} (map :engine) candidates)]
        (testing "exactly one representative per engine"
          (is (= (count candidates) (count engines))))
        (testing "every engine with an eligible database gets a representative"
          (is (contains? engines :postgres))
          (is (contains? engines :mysql)))
        (testing "only the lowest-id database of an engine can be the representative"
          (is (not (contains? candidate-ids pg2)))
          (is (not (contains? candidate-ids pg3))))
        (testing "router destinations are never candidates"
          (is (not (contains? candidate-ids dest))))
        (testing "sample databases can't claim an engine's slot"
          (is (not (contains? candidate-ids sample))))
        (testing "audit databases are never candidates"
          (is (not (contains? candidate-ids audit))))
        (testing "stub databases can't claim an engine's slot"
          (is (not (contains? candidate-ids stub))))))))

(deftest ^:mb/driver-tests check-health!-test
  (mt/test-drivers (mt/normal-drivers)
    (let [original-select (mt/original-fn #'t2/select)]
      (mt/with-dynamic-fn-redefs [quick-task/submit-task! (fn [task] (task))
                                  ;; make the startup candidate fetch return only the test DB
                                  t2/select (fn [model & args]
                                              (if (= model :model/Database)
                                                [(mt/db)]
                                                (apply original-select model args)))]
        (binding [driver.settings/*allow-testing-h2-connections* true]
          (testing "status gauge resets"
            (mt/with-prometheus-system! [_ system]
              (mt/with-temporary-setting-values [db-connection-timeout-ms 30000]
                (database/check-health!)
                (is (== 1.0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy true :connection-type "default"})))
                (database/check-health!)
                (is (== 1.0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy true :connection-type "default"})))))))))))

(deftest ^:mb/driver-tests health-check-database-test
  (mt/test-drivers (mt/normal-drivers)
    (mt/with-dynamic-fn-redefs [quick-task/submit-task! (fn [task] (task))]
      (binding [driver.settings/*allow-testing-h2-connections* true]
        (testing "successes"
          (mt/with-prometheus-system! [_ system]
            (mt/with-temporary-setting-values [db-connection-timeout-ms 30000]
              (database/health-check-database! (mt/db))
              (is (== 1 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy true :connection-type "default"})) "healthy")
              (is (== 0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy false :reason "user-input" :connection-type "default"})) "unhealthy user-input")
              (is (== 0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy false :reason "exception" :connection-type "default"})) "unhealthy exception"))))
        (testing "skip audit"
          (mt/with-prometheus-system! [_ system]
            (database/health-check-database! (assoc (mt/db) :is_audit true))
            (is (== 0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy true :connection-type "default"})) "healthy")
            (is (== 0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy false :reason "user-input" :connection-type "default"})) "unhealthy user-input")
            (is (== 0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy false :reason "exception" :connection-type "default"})) "unhealthy exception")))
        (testing "skip sample"
          (mt/with-prometheus-system! [_ system]
            (database/health-check-database! (assoc (mt/db) :is_sample true))
            (is (== 0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy true :connection-type "default"})) "healthy")
            (is (== 0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy false :reason "user-input" :connection-type "default"})) "unhealthy user-input")
            (is (== 0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy false :reason "exception" :connection-type "default"})) "unhealthy exception")))
        (testing "failures for timeout"
          (mt/with-prometheus-system! [_ system]
            (mt/with-temporary-setting-values [db-connection-timeout-ms 1]
              (with-redefs [driver/can-connect? (fn [& _args] (Thread/sleep 500) true)]
                (database/health-check-database! (mt/db)))
              (is (== 0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy true :connection-type "default"})) "healthy")
              (is (== 0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy false :reason "user-input" :connection-type "default"})) "unhealthy user-input")
              (is (== 1 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy false :reason "exception" :connection-type "default"})) "unhealthy exception"))))
        (testing "failures for bad connections"
          (when-let [bad-conn (tx/bad-connection-details driver/*driver*)]
            (mt/with-prometheus-system! [_ system]
              (database/health-check-database! (update (mt/db) :details merge bad-conn))
              (is (== 0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy true :connection-type "default"})) "healthy")
              (is (or (== 1 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy false :reason "user-input" :connection-type "default"}))
                      (== 1 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy false :reason "exception" :connection-type "default"}))) "unhealthy user-input or exception"))))
        (testing "failures for exception"
          (with-redefs [driver/can-connect? (fn [& _args] (throw (Exception. "boom")))]
            (mt/with-prometheus-system! [_ system]
              (database/health-check-database! (mt/db))
              (is (== 0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy true :connection-type "default"})) "healthy")
              (is (== 0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy false :reason "user-input" :connection-type "default"})) "unhealthy user-input")
              (is (== 1 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy false :reason "exception" :connection-type "default"})) "unhealthy exception"))))))))

(deftest ^:mb/driver-tests health-check-write-connection-test
  (mt/test-drivers (mt/normal-drivers)
    (when config/ee-available?
      (mt/with-premium-features #{:writable-connection}
        (mt/with-dynamic-fn-redefs [quick-task/submit-task! (fn [task] (task))]
          (binding [driver.settings/*allow-testing-h2-connections* true]
            (testing "database with write_data_details checks both connections"
              (mt/with-prometheus-system! [_ system]
                (mt/with-temporary-setting-values [db-connection-timeout-ms 30000]
                  (database/health-check-database! (assoc (mt/db) :write_data_details (:details (mt/db))))
                  (is (== 1 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy true :connection-type "default"}))
                      "default connection healthy")
                  (is (== 1 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy true :connection-type "write-data"}))
                      "write-data connection healthy"))))
            (testing "database without write_data_details only checks default connection"
              (mt/with-prometheus-system! [_ system]
                (mt/with-temporary-setting-values [db-connection-timeout-ms 30000]
                  (database/health-check-database! (mt/db))
                  (is (== 1 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy true :connection-type "default"}))
                      "default connection healthy")
                  (is (== 0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy true :connection-type "write-data"}))
                      "no write-data connection checked"))))
            (testing "write connection failure does not prevent default check"
              (let [call-count (atom 0)]
                (with-redefs [driver/can-connect? (fn [& _args]
                                                    (if (< (swap! call-count inc) 2)
                                                      true
                                                      (throw (Exception. "write connection failed"))))]
                  (mt/with-prometheus-system! [_ system]
                    (mt/with-temporary-setting-values [db-connection-timeout-ms 30000]
                      (database/health-check-database! (assoc (mt/db) :write_data_details (:details (mt/db))))
                      (is (== 1 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy true :connection-type "default"}))
                          "default connection healthy")
                      (is (== 1 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy false :reason "exception" :connection-type "write-data"}))
                          "write-data connection failed"))))))))))))

(deftest can-read-database-setting-test
  (let [encode-decode (comp json/decode json/encode)
        pg-db         (mi/instance
                       :model/Database
                       {:description nil
                        :name        "testpg"
                        :details     {}
                        :settings    {:database-enable-actions          true   ; visibility: :public
                                      :unaggregated-query-row-limit 2000}  ; visibility: :authenticated
                        :id          3})]
    (testing "authenticated users should see settings with authenticated visibility"
      (request/with-current-user
        (mt/user->id :rasta)
        (is (= {"description" nil
                "name"        "testpg"
                "settings"    {"database-enable-actions"          true
                               "unaggregated-query-row-limit" 2000}
                "id"          3}
               (encode-decode pg-db)))))
    (testing "non-authenticated users shouldn't see settings with authenticated visibility"
      (request/with-current-user nil
        (is (= {"description" nil
                "name"        "testpg"
                "settings"    {"database-enable-actions" true}
                "id"          3}
               (encode-decode pg-db)))))))

(deftest unknown-database-setting-test
  (testing "a removed setting left in a database's settings is hidden, and isn't logged as an error (GHY-4961)"
    (let [db (mi/instance :model/Database {:id       3
                                           :settings {:database-enable-actions true
                                                      :removed-setting         true}})]
      (request/with-current-user (mt/user->id :rasta)
        (mt/with-log-messages-for-level [messages [metabase.warehouses.models.database :debug]]
          (is (= {"database-enable-actions" true}
                 (get (json/decode (json/encode db)) "settings")))
          (is (=? [{:level :debug, :message #"Hiding unknown setting :removed-setting.*"}]
                  (filter #(re-find #"removed-setting" (:message %)) (messages)))))))))

(deftest ^:mb/driver-tests driver-supports-actions-and-database-enable-actions-test
  (mt/test-drivers #{:sqlite}
    (testing "Updating database-enable-actions to true should fail if the engine doesn't support actions"
      (mt/with-temp [:model/Database database {:engine :sqlite}]
        (is (= false (driver.u/supports? :sqlite :actions database)))
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"Setting database-enable-actions requires driver feature :actions"
             (t2/update! :model/Database :id (:id database) {:settings {:database-enable-actions true}})))))
    (testing "Updating the engine when database-enable-actions is true should fail if the engine doesn't support actions"
      (mt/with-temp [:model/Database database {:engine :h2 :settings {:database-enable-actions true}}]
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"Setting database-enable-actions requires driver feature :actions"
             (t2/update! :model/Database :id (:id database) {:engine :sqlite})))))
    (testing "Inserting a database with database-enable-actions should fail if the engine doesn't support actions"
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"Setting database-enable-actions requires driver feature :actions"
           (t2/insert! :model/Database {:name     "Test Database"
                                        :engine   :sqlite
                                        :details  {}
                                        :settings {:database-enable-actions true}}))))))

(deftest ^:parallel sensitive-data-redacted-test
  (let [encode-decode (comp json/decode json/encode)
        project-id    "random-project-id" ; the actual value here doesn't seem to matter
        ;; this is trimmed for the parts we care about in the test
        pg-db         (mi/instance
                       :model/Database
                       {:description nil
                        :name        "testpg"
                        :engine      :postgres
                        :details     {:additional-options            nil
                                      :ssl                           false
                                      :password                      "Password1234"
                                      :tunnel-host                   "localhost"
                                      :port                          5432
                                      :dbname                        "mydb"
                                      :host                          "localhost"
                                      :tunnel-enabled                true
                                      :tunnel-auth-option            "ssh-key"
                                      :tunnel-port                   22
                                      :tunnel-private-key            "PRIVATE KEY IS HERE"
                                      :user                          "metabase"
                                      :tunnel-user                   "a-tunnel-user"
                                      :tunnel-private-key-passphrase "Password1234"}
                        :settings    {:database-enable-actions true}
                        :id          3})
        bq-db         (mi/instance
                       :model/Database
                       {:description nil
                        :name        "testbq"
                        :details     {:use-service-account  nil
                                      :dataset-id           "office_checkins"
                                      :service-account-json "SERVICE-ACCOUNT-JSON-HERE"
                                      :use-jvm-timezone     false
                                      :project-id           project-id}
                        :settings    {:database-enable-actions true}
                        :id          2
                        :engine      :bigquery-cloud-sdk})]
    (testing "sensitive fields are redacted when database details are encoded"
      (testing "details removed for non-admin users"
        (request/with-current-user
          (mt/user->id :rasta)
          (qp.store/with-metadata-provider (lib.tu/mock-metadata-provider {:database pg-db})
            (is (= {"description" nil
                    "name"        "testpg"
                    "engine"      "postgres"
                    "settings"    {"database-enable-actions" true}
                    "id"          3}
                   (encode-decode pg-db))))
          (is (= {"description" nil
                  "name"        "testbq"
                  "id"          2
                  "engine"      "bigquery-cloud-sdk"
                  "settings"    {"database-enable-actions" true}}
                 (encode-decode bq-db)))))
      (testing "details are obfuscated for admin users"
        (request/with-current-user
          (mt/user->id :crowberto)
          (is (= {"description" nil
                  "name"        "testpg"
                  "engine"      "postgres"
                  "details"     {"tunnel-user"                   "a-tunnel-user"
                                 "dbname"                        "mydb"
                                 "host"                          "localhost"
                                 "tunnel-auth-option"            "ssh-key"
                                 "tunnel-private-key-passphrase" "**MetabasePass**"
                                 "additional-options"            nil
                                 "tunnel-port"                   22
                                 "user"                          "metabase"
                                 "tunnel-private-key"            "**MetabasePass**"
                                 "ssl"                           false
                                 "tunnel-enabled"                true
                                 "port"                          5432
                                 "password"                      "**MetabasePass**"
                                 "tunnel-host"                   "localhost"}
                  "settings"    {"database-enable-actions" true}
                  "id"          3}
                 (encode-decode pg-db)))
          (is (= {"description" nil
                  "name"        "testbq"
                  "details"     {"use-service-account"  nil
                                 "dataset-id"           "office_checkins"
                                 "service-account-json" "**MetabasePass**"
                                 "use-jvm-timezone"     false
                                 "project-id"           project-id}
                  "id"          2
                  "settings"    {"database-enable-actions" true}
                  "engine"      "bigquery-cloud-sdk"}
                 (encode-decode bq-db))))))))

;; register a dummy "driver" for the sole purpose of running sensitive-fields-test
(driver/register! :test-sensitive-driver, :parent #{:h2})

;; define a couple custom connection properties for this driver, one of which has :type :password
(defmethod driver/connection-properties :test-sensitive-driver
  [_]
  [{:name         "custom-field-1"
    :display-name "Custom Field 1"
    :placeholder  "Not particularly secret field"
    :type         :string
    :required     true}
   {:name         "custom-field-2-secret"
    :display-name "Custom Field 2"
    :placeholder  "Has some secret stuff in it"
    :type         :password
    :required     true}])

(deftest sensitive-fields-test
  (testing "get-sensitive-fields returns the custom :password type field in addition to all default ones"
    (is (= (conj driver.u/default-sensitive-fields :custom-field-2-secret)
           (driver.u/sensitive-fields :test-sensitive-driver))))
  (testing "get-sensitive-fields-for-db returns default fields for null or empty database map"
    (is (= driver.u/default-sensitive-fields
           (database/sensitive-fields-for-db nil)))
    (is (= driver.u/default-sensitive-fields
           (database/sensitive-fields-for-db {})))))

(def ^:private ^:dynamic *secret-can-connect?* (constantly true))

(defmethod driver/can-connect? :secret-test-driver [& args] (apply *secret-can-connect?* args))

(defmethod driver/db-details-to-test-and-migrate :secret-test-driver
  [_ {:keys [password keystore-id] :as details}]
  (when (and password keystore-id)
    [(-> details
         (assoc :keystore-value nil)
         (dissoc :keystore-id))
     (dissoc details :password)]))

(deftest maybe-test-and-migrate-details!-no-connect-test
  (mt/with-driver
   :secret-test-driver
    (mt/with-temp [:model/Database db {:engine "secret-test-driver"
                                       :name "Secret Test"
                                       :details {:keystore-value "secret"
                                                 :password "secret"}}]
      (log/with-no-logs
        (testing "neither connects"
          (binding [*secret-can-connect?* (constantly false)]
            (is (= (:details db)
                   (database/maybe-test-and-migrate-details! db)))
            (is (= (:details db)
                   (t2/select-one-fn :details :model/Database :id (:id db)))
                (str [(:id db) "query"]))))))))

(deftest maybe-test-and-migrate-details!-password-test
  (mt/with-driver
   :secret-test-driver
    (mt/with-model-cleanup [:model/Database :model/Secret]
      (let [[db] (database/create-databases! [{:engine :secret-test-driver
                                               :name "Secret Test"
                                               :details {:keystore-value "secret"
                                                         :password "secret"}}])]
        (log/with-no-logs
          (testing "password connects"
            (binding [*secret-can-connect?* (fn [_driver details]
                                              (contains? details :password))]
              (is (= {:keystore-value nil
                      :password "secret"}
                     (database/maybe-test-and-migrate-details! db)))
              (is (= {:password "secret"}
                     (t2/select-one-fn :details :model/Database :id (:id db)))))))))))

(deftest maybe-test-and-migrate-details!-keystore-test
  (mt/with-driver
   :secret-test-driver
    (mt/with-model-cleanup [:model/Database :model/Secret]
      (let [[db] (database/create-databases! [{:engine :secret-test-driver
                                               :name "Secret Test"
                                               :details {:keystore-value "secret"
                                                         :password "secret"}}])]
        (log/with-no-logs
          (testing "keystore connects"
            (binding [*secret-can-connect?* (fn [_driver details]
                                              (get details :keystore-id))]
              (is (= {:keystore-id (get-in db [:details :keystore-id])}
                     (database/maybe-test-and-migrate-details! db)))
              (is (= {:keystore-id (get-in db [:details :keystore-id])}
                     (t2/select-one-fn :details :model/Database :id (:id db)))))))))))

(deftest secrets-in-details-test
  (mt/with-driver :secret-test-driver
    (testing "Existing Secret id and value does not leak"
      (mt/with-temp [:model/Secret {secret-id :id} {:name "secret-name" :kind "secret-kind" :value "secret"}]
        (let [json-details (json/encode {:keystore-value "secret" :host "localhost" :keystore-id secret-id})
              database-table (t2/table-name :model/Database)]
          (mt/with-temp [database-table {db-id :id} {:engine "secret-test-driver"
                                                     :name "Secret Test"
                                                     :created_at (t/instant)
                                                     :updated_at (t/instant)
                                                     :details json-details}]
            (is (= json-details (t2/select-one-fn :details database-table :id db-id)))
            (is (= {:host "localhost" :keystore-id secret-id} (t2/select-one-fn :details :model/Database :id db-id)))
            (is (= {:host "localhost" :keystore-id secret-id :keystore-options "uploaded" :keystore-value secret/protected-password}
                   (:details (mt/user-http-request :crowberto :get 200 (format "database/%d" db-id))))
                "API request")))))
    (testing "Existing value no secret id does not leak"
      (let [json-details (json/encode {:keystore-value "secret" :host "localhost"})
            database-table (t2/table-name :model/Database)]
        (mt/with-temp [database-table {db-id :id} {:engine "secret-test-driver"
                                                   :name "Secret Test"
                                                   :created_at (t/instant)
                                                   :updated_at (t/instant)
                                                   :details json-details}]
          (is (= json-details (t2/select-one-fn :details database-table :id db-id)))
          (is (= {:host "localhost"} (t2/select-one-fn :details :model/Database :id db-id)))
          (is (= {:host "localhost"}
                 (:details (mt/user-http-request :crowberto :get 200 (format "database/%d" db-id))))
              "API request"))))))

(deftest secret-value-will-not-save-in-details-test
  (mt/with-model-cleanup [:model/Database :model/Secret]
    (let [[db] (database/create-databases! [{:engine :secret-test-driver
                                             :name "Secret Test"
                                             :details {:keystore-value "secret"}}])
          db-id (:id db)
          secret-id (get-in db [:details :keystore-id])
          expected {:keystore-id secret-id}]
      (is (= expected (t2/select-one-fn (comp json/decode+kw :details) (t2/table-name :model/Database) :id db-id)))
      (is (=? {:value (u/string-to-bytes "secret") :source :uploaded :version 1}
              (secret/latest-for-id secret-id)))
      (database/update-databases! [{:id db-id :details {:keystore-path "secret-path"}}])
      (is (= expected (t2/select-one-fn (comp json/decode+kw :details) (t2/table-name :model/Database) :id db-id)))
      (is (=? {:value (u/string-to-bytes "secret-path") :source :file-path :version 2}
              (secret/latest-for-id secret-id)))
      (database/update-databases! [{:id db-id :details {:keystore-path "ignore-path" :keystore-value "prefer-value"}}])
      (is (= expected (t2/select-one-fn (comp json/decode+kw :details) (t2/table-name :model/Database) :id db-id)))
      (is (=? {:value (u/string-to-bytes "prefer-value") :source :uploaded :version 3}
              (secret/latest-for-id secret-id)))
      (database/update-databases! [{:id db-id :details {:keystore-options "local"
                                                        :keystore-path "prefer-path"
                                                        :keystore-value "ignore-value"}}])
      (is (= expected (t2/select-one-fn (comp json/decode+kw :details) (t2/table-name :model/Database) :id db-id)))
      (is (=? {:value (u/string-to-bytes "prefer-path") :source :file-path :version 4}
              (secret/latest-for-id secret-id)))
      (database/update-databases! [{:id db-id :details {:keystore-value nil}}])
      (is (= {} (t2/select-one-fn (comp json/decode+kw :details) (t2/table-name :model/Database) :id db-id)))
      (is (=? nil
              (secret/latest-for-id secret-id))))))

(deftest secret-db-test-changes
  (mt/with-driver :secret-test-driver
    (let [original-details {:host "localhost"}
          ;; Operate on the table to ensure handling of secrets in the model does not come into play
          db-table (t2/table-name :model/Database)
          host-and-keystore-id [:map {:closed true}
                                [:keystore-id :int]
                                [:host [:enum "localhost"]]]
          expected-path-response (conj host-and-keystore-id
                                       [:keystore-path [:enum "local.key"]]
                                       [:keystore-options [:enum "local"]])
          secret-key (u/encode-base64 "secret")]
      (mt/with-temp [db-table {db-id :id} {:engine (name :secret-test-driver)
                                           :name "Secret Test"
                                           :created_at (t/instant)
                                           :updated_at (t/instant)
                                           :details (json/encode original-details)}]
        (testing "Initially setting secret value"
          (is (=? (=?/malli expected-path-response)
                  (:details (mt/user-http-request :crowberto :put 200 (format "database/%d" db-id)
                                                  {:details (assoc original-details
                                                                   :keystore-path "local.key"
                                                                   :keystore-options "local")}))))
          (is (=? (=?/malli host-and-keystore-id)
                  (json/decode (:details (t2/select-one db-table :id db-id)) keyword))
              "Database value")
          (is (=? (=?/malli expected-path-response)
                  (:details (mt/user-http-request :crowberto :get 200 (format "database/%d" db-id))))
              "API request"))
        (testing "Change secret value from local path to uploaded"
          (is (=? (=?/malli (conj host-and-keystore-id
                                  ;; The secret gets passed back on the put for the ui
                                  [:keystore-value [:enum secret-key]]
                                  [:keystore-options [:enum "uploaded"]]))
                  (:details (mt/user-http-request :crowberto :put 200 (format "database/%d" db-id)
                                                  {:details (assoc original-details
                                                                   :keystore-value secret-key
                                                                   :keystore-options "uploaded")}))))
          (is (=? (=?/malli host-and-keystore-id)
                  (json/decode (:details (t2/select-one db-table :id db-id)) keyword))
              "Database value")
          (is (=? (=?/malli (conj host-and-keystore-id
                                  [:keystore-value [:enum secret/protected-password]]
                                  [:keystore-options [:enum "uploaded"]]))
                  (:details (mt/user-http-request :crowberto :get 200 (format "database/%d" db-id))))
              "API request"))))))

(deftest secret-redaction-to-json-test
  (let [base-details {:host "localhost"}
        expected-uploaded {:keystore-value secret/protected-password
                           :keystore-options "uploaded"}
        expected-path {:keystore-path "stored-secret-path"
                       :keystore-options "local"}
        incoming-value {:keystore-value "incoming-secret-value"}
        incoming-path {:keystore-path "incoming-secret-path"}]
    (mt/with-temp [:model/Secret {uploaded-secret :id} {:name "secret" :value "stored-secret-value" :kind "s" :source "uploaded"}
                   :model/Secret {path-secret :id} {:name "secret" :value "stored-secret-path" :kind "s" :source "file-path"}
                   :model/Secret {other-secret :id} {:name "secret" :value "stored-secret-something" :kind "s" :source "something"}
                   :model/Secret {nil-source-secret :id} {:name "secret" :value "sotred-secret-nil-source" :kind "s"}
                   :model/Database db {:engine (name :secret-test-driver)
                                       :name "Secret Test"
                                       :details base-details}]
      (mt/with-current-user (mt/user->id :crowberto)
        (are [expected extra-details] (= (merge
                                          base-details
                                          expected)
                                         (-> db
                                             (update :details merge extra-details)
                                             json/encode
                                             json/decode+kw
                                             :details))
          ;; Incoming values gets passed back, as is
          incoming-value
          incoming-value

          incoming-path
          incoming-path

          (merge incoming-path incoming-value)
          (merge incoming-path incoming-value)

          ;; We should pass incoming back as is even if it has a keystore-id
          (merge incoming-path {:keystore-id path-secret})
          (merge incoming-path {:keystore-id path-secret})

          ;; We should pass incoming back as is even if it has a keystore-id
          (merge incoming-value {:keystore-id uploaded-secret})
          (merge incoming-value {:keystore-id uploaded-secret})

          ;; If there's only a keystore-id then we should do a lookup and fill in with redacted secrets
          (assoc expected-uploaded :keystore-id uploaded-secret)
          {:keystore-id uploaded-secret}

          (assoc expected-path :keystore-id path-secret)
          {:keystore-id path-secret}

          (assoc expected-uploaded :keystore-id other-secret)
          {:keystore-id other-secret}

          (assoc expected-uploaded :keystore-id nil-source-secret)
          {:keystore-id nil-source-secret})))))

(deftest secret-db-details-integration-test
  (testing "manipulating secret values in db-details works correctly"
    (mt/with-driver :secret-test-driver
      (binding [api/*current-user-id* (mt/user->id :crowberto)]
        (let [secret-ids  (atom #{})    ; keep track of all secret IDs created with the temp database
              check-db-fn (fn [{:keys [details] :as _database} exp-secret]
                            (is (not (contains? details :password-value))
                                "password-value is always removed")
                            (is (contains? details :password-id) "password-id was added to details")
                            (let [secret-id                                  (:password-id details)
                                  {:keys [created_at updated_at] :as secret} (secret/latest-for-id secret-id)]
                              (swap! secret-ids conj secret-id)
                              (is (some? secret) "Loaded Secret instance by ID")
                              (is (some? created_at) "created_at populated for the secret instance")
                              (is (some? updated_at) "updated_at populated for the secret instance")
                              (doseq [[exp-key exp-val] exp-secret]
                                (testing (format "%s=%s in secret" exp-key exp-val)
                                  (let [v (exp-key secret)
                                        v (if (and (string? exp-val)
                                                   (bytes? v))
                                            (String. ^bytes v "UTF-8")
                                            v)]
                                    (is (= exp-val
                                           v)))))))]
          (testing "values for referenced secret IDs are resolved in a new DB"
            (mt/with-model-cleanup [:model/Database :model/Secret]
              (let [[{:keys [id details] :as database}] (database/create-databases!
                                                         [{:engine  :secret-test-driver
                                                           :name    "Test DB with secrets"
                                                           :details {:host           "localhost"
                                                                     :password-value "new-password"}}])]
                (testing " and saved db-details looks correct"
                  (check-db-fn database {:kind    :password
                                         :source  :uploaded
                                         :version 1
                                         :value   "new-password"})
                  (testing " updating the value works as expected"
                    (database/update-databases! [{:id id :details (assoc details :password-path "/path/to/my/password-file")}])
                    (check-db-fn (t2/select-one :model/Database :id id) {:kind    :password
                                                                         :source  :file-path
                                                                         :version 2
                                                                         :value   "/path/to/my/password-file"})))
                (database/delete-databases! [id])
                (testing "Secret instances are deleted from the app DB when the DatabaseInstance is deleted"
                  (is (seq @secret-ids) "At least one Secret instance should have been created")
                  (doseq [secret-id @secret-ids]
                    (testing (format "Secret ID %d should have been deleted after the Database was" secret-id)
                      (is (nil? (t2/select-one :model/Secret :id secret-id))
                          (format "Secret ID %d was not removed from the app DB" secret-id)))))))))))))

(deftest write-data-details-secrets-on-insert-test
  (testing "handle-incoming-client-secrets! processes write_data_details on insert"
    (mt/with-model-cleanup [:model/Database :model/Secret]
      (let [[db] (database/create-databases! [{:engine             :secret-test-driver
                                               :name               "Secret Test"
                                               :details            {:host "localhost"}
                                               :write_data_details {:keystore-value "write-secret"}}])
            db-id             (:id db)
            raw-write-details (t2/select-one-fn
                               (comp json/decode+kw :write_data_details)
                               (t2/table-name :model/Database) :id db-id)]
        (testing "keystore-value replaced with keystore-id"
          (is (contains? raw-write-details :keystore-id))
          (is (not (contains? raw-write-details :keystore-value))))
        (testing "Secret record created with correct value"
          (when-let [secret-id (:keystore-id raw-write-details)]
            (is (=? {:value (u/string-to-bytes "write-secret") :source :uploaded :version 1}
                    (secret/latest-for-id secret-id)))))))))

(deftest write-data-details-secrets-on-update-test
  (testing "handle-incoming-client-secrets! processes write_data_details on update"
    (mt/with-temp [:model/Database db {:engine  "secret-test-driver"
                                       :name    "Secret Test"
                                       :details {:host "localhost"}}]
      (let [db-id (:id db)]
        (database/update-databases! [{:id db-id :write_data_details {:keystore-value "write-secret"}}])
        (let [raw-write-details (t2/select-one-fn
                                 (comp json/decode+kw :write_data_details)
                                 (t2/table-name :model/Database) :id db-id)]
          (testing "keystore-value replaced with keystore-id"
            (is (contains? raw-write-details :keystore-id))
            (is (not (contains? raw-write-details :keystore-value))))
          (testing "Secret record created with correct value"
            (when-let [secret-id (:keystore-id raw-write-details)]
              (is (=? {:value (u/string-to-bytes "write-secret") :source :uploaded :version 1}
                      (secret/latest-for-id secret-id))))))))))

(deftest delete-orphaned-secrets-includes-write-data-details-test
  (testing "Secret records referenced in write_data_details are deleted when database is deleted"
    (let [db-table (t2/table-name :model/Database)]
      (mt/with-temp [:model/Secret {write-secret-id :id} {:name "write-secret" :value "secret-value" :kind "keystore"}]
        (mt/with-temp [db-table {db-id :id} {:engine             (name :secret-test-driver)
                                             :name               "Secret Test"
                                             :created_at         (t/instant)
                                             :updated_at         (t/instant)
                                             :details            (json/encode {:host "localhost"})
                                             :write_data_details (json/encode {:keystore-id write-secret-id})}]
          (database/delete-databases! [db-id])
          (is (nil? (t2/select-one :model/Secret :id write-secret-id))
              "Secret referenced in write_data_details should be deleted"))))))

(deftest write-data-details-redaction-to-json-test
  (testing "to-json-hydrate-redacted-secrets hydrates redacted values in write_data_details"
    (mt/with-temp [:model/Secret {secret-id :id} {:name "secret" :value "stored-secret-value" :kind "s" :source "uploaded"}
                   :model/Database db {:engine  (name :secret-test-driver)
                                       :name    "Secret Test"
                                       :details {:host "localhost"}}]
      (mt/with-current-user (mt/user->id :crowberto)
        (let [db-with-write-details (assoc db :write_data_details {:keystore-id secret-id})
              json-result           (-> db-with-write-details json/encode json/decode+kw)]
          (testing "keystore-value hydrated with redacted placeholder"
            (is (= secret/protected-password
                   (get-in json-result [:write_data_details :keystore-value]))))
          (testing "keystore-options hydrated"
            (is (= "uploaded"
                   (get-in json-result [:write_data_details :keystore-options])))))))))

(deftest clean-secret-properties-from-write-data-details-test
  (testing "results-transform cleans secret properties from write_data_details"
    (let [db-table (t2/table-name :model/Database)]
      (mt/with-temp [db-table {db-id :id} {:engine             (name :secret-test-driver)
                                           :name               "Secret Test"
                                           :created_at         (t/instant)
                                           :updated_at         (t/instant)
                                           :details            (json/encode {:host "localhost"})
                                           :write_data_details (json/encode {:keystore-value "should-be-cleaned"
                                                                             :keystore-id    999})}]
        (let [db (t2/select-one :model/Database :id db-id)]
          (testing "keystore-value cleaned from write_data_details"
            (is (not (contains? (:write_data_details db) :keystore-value)))))))))

(deftest after-select-keywordizes-auth-provider-in-details-test
  (testing "after-select keywordizes :auth-provider in both :details and :write_data_details"
    (mt/with-temp [:model/Database db {:engine             :h2
                                       :name               "Auth Provider Test"
                                       :details            {:auth-provider "aws-iam"}
                                       :write_data_details {:auth-provider "aws-iam"}}]
      (let [db (t2/select-one :model/Database :id (:id db))]
        (testing ":details :auth-provider is keywordized"
          (is (keyword? (get-in db [:details :auth-provider]))))
        (testing ":write_data_details :auth-provider is keywordized"
          (is (keyword? (get-in db [:write_data_details :auth-provider]))))))))

(driver/register! ::test, :abstract? true)

(driver/register! ::host-details-driver, :abstract? true)
(driver/register! ::alternate-details-driver, :abstract? true)

(defmethod driver/connection-hosts ::host-details-driver
  [_driver details]
  (driver/hosts-from-details details [:host]))

(defmethod driver/connection-hosts ::alternate-details-driver
  [_driver details]
  (driver/hosts-from-details details [:alternate-host]))

(deftest engine-change-validates-existing-details-with-new-driver-test
  (mt/with-temp-env-var-value! [mb-warehouse-allowed-networks "external-only"]
    (mt/with-temp [:model/Database db {:engine  (u/qualified-name ::host-details-driver)
                                       :details {:host "8.8.8.8" :alternate-host "127.0.0.1"}}]
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"private or internal network address"
           (t2/update! :model/Database :id (:id db) {:engine (u/qualified-name ::alternate-details-driver)}))))))

(deftest overlay-details-are-validated-the-way-they-are-resolved-test
  ;; `:write_data_details` and `:admin_details` are merged onto `:details` by
  ;; [[metabase.driver.connection/effective-details]] rather than used on their own, so that merge is what has to
  ;; satisfy the policy -- an overlay holding nothing but credentials repoints nothing.
  (mt/with-temp-env-var-value! [mb-warehouse-allowed-networks "external-only"]
    (mt/with-temp [:model/Database db {:engine  (u/qualified-name ::host-details-driver)
                                       :details {:host "8.8.8.8"}}]
      (testing "an overlay carrying only credentials inherits the host it will be merged with"
        (is (pos? (t2/update! :model/Database :id (:id db) {:write_data_details {:user "hummingbird"}}))))
      (testing "an overlay that repoints the connection at an internal address is refused"
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"private or internal network address"
             (t2/update! :model/Database :id (:id db) {:write_data_details {:host "127.0.0.1" :user "hummingbird"}})))
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"private or internal network address"
             (t2/update! :model/Database :id (:id db) {:admin_details {:host "127.0.0.1" :user "hummingbird"}})))))))

(deftest disallowed-connection-parameters-are-refused-on-save-test
  ;; like the network policy, enforced on the model so serialization import and config-file provisioning -- which
  ;; write a Database without testing a connection -- cannot store one either
  (testing "a disallowed connection parameter cannot be stored"
    (doseq [details [{:host "db.example.com" :additional-options "socketFactory=a.b.C"}
                     {:host "db.example.com" :sslfactory "a.b.C"}]]
      (testing (pr-str details)
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"dangerous"
             (mt/with-temp [:model/Database _ {:engine :postgres :details details}]))))))
  (testing "...including by adding it to an existing database"
    (mt/with-temp [:model/Database db {:engine :postgres :details {:host "db.example.com"}}]
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo #"dangerous"
           (t2/update! :model/Database :id (:id db) {:details {:host "db.example.com" :sslfactory "a.b.C"}})))))
  (testing "a database whose driver isn't registered (e.g. an uninstalled plugin) can still be saved"
    (mt/with-temp [:model/Database db {:engine "not-a-registered-driver" :details {:host "db.example.com"}}]
      (t2/update! :model/Database :id (:id db) {:details {:host "db2.example.com"}})
      (is (=? {:details {:host "db2.example.com"}}
              (t2/select-one :model/Database :id (:id db)))))))

(deftest empty-details-are-not-subject-to-the-network-policy-test
  (mt/with-temp-env-var-value! [mb-warehouse-allowed-networks "external-only"]
    (testing "a database with empty details can be created"
      (mt/with-temp [:model/Database db {:engine :h2, :details {}}]
        (testing "and its engine changed, the way installing analytics flips the audit db's"
          (is (pos? (t2/update! :model/Database :id (:id db) {:engine "postgres"}))))
        (testing "but giving it an internal address is refused"
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo
               #"private or internal network address"
               (t2/update! :model/Database :id (:id db) {:details {:host "127.0.0.1"}}))))))))

(deftest attached-dwh-relaxes-the-network-policy-test
  (mt/with-temp-env-var-value! [mb-warehouse-allowed-networks "external-only"]
    (mt/with-premium-features #{:attached-dwh}
      ;; the exemption requires the :attached-dwh token feature, which an OSS build can never have
      (when config/ee-available?
        (testing "an attached DWH on a private address can be written"
          (mt/with-temp [:model/Database db {:engine          (u/qualified-name ::host-details-driver)
                                             :is_attached_dwh true
                                             :details         {:host "10.224.7.141"}}]
            (testing "and updated"
              (is (pos? (t2/update! :model/Database :id (:id db) {:details {:host "10.224.7.142"}})))))))
      (testing "loopback and link-local stay blocked even for the attached DWH"
        (doseq [host ["127.0.0.1" "169.254.169.254"]]
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo
               #"private or internal network address"
               (t2/insert! :model/Database {:name            "attached dwh"
                                            :engine          (u/qualified-name ::host-details-driver)
                                            :is_attached_dwh true
                                            :details         {:host host}}))
              (str "should be refused: " host)))))
    (testing "without the :attached-dwh token feature the flag confers no exemption"
      (mt/with-premium-features #{}
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"private or internal network address"
             (t2/insert! :model/Database {:name            "dwh-flavored smuggling"
                                          :engine          (u/qualified-name ::host-details-driver)
                                          :is_attached_dwh true
                                          :details         {:host "10.224.7.141"}})))))))

(deftest preserve-driver-namespaces-test
  (testing "Make sure databases preserve namespaced driver names"
    (mt/with-temp [:model/Database {db-id :id} {:engine (u/qualified-name ::test)}]
      (is (= ::test
             (t2/select-one-fn :engine :model/Database :id db-id))))))

(deftest ^:parallel serdes-extract-is-stub-test
  (testing "serialization never exports :is_stub"
    (mt/with-temp [:model/Database stub     {:engine :h2 :name "stub" :is_stub true}
                   :model/Database non-stub {:engine :h2 :name "non-stub"}]
      (doseq [exported (serialization/export-batch :model/Database [stub non-stub])]
        (is (not (contains? exported :is_stub)))))))

(deftest ^:parallel serdes-is-sample-not-trusted-test
  (testing "serialization never trusts archive's :is_sample (SEC-1175): real Sample Database is excluded from export,
            so incoming is_sample is forged. It is not exported and imported as false."
    (mt/with-temp [:model/Database db {:engine :h2 :name "sample-ish" :is_sample true}]
      (let [exported (first (serialization/export-batch :model/Database [db]))]
        (is (not (contains? exported :is_sample)))
        (is (false? (:is_sample (first (serialization/import :model/Database [(assoc exported :is_sample true)])))))))))

(deftest ^:parallel connection-edit-checks-every-password-test
  (let [stored {:id 1 :engine :test-sensitive-driver
                :details {:host "db.example.com" :custom-field-2-secret "saved" :tunnel-pass "tunnel"}}
        moved  {:host "other.example.com"}]
    (doseq [edit [moved (assoc moved :tunnel-pass "tunnel") (assoc moved :custom-field-2-secret "saved")]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Re-enter"
                            (database/check-connection-edit stored {:details edit}
                                                            {:details (merge (:details stored) edit)}))))
    (let [resubmitted {:details (merge (:details stored) moved)}]
      (is (nil? (database/check-connection-edit stored resubmitted resubmitted))))))

(deftest import-requires-connection-password-test
  (mt/with-driver :secret-test-driver
    (mt/with-model-cleanup [:model/Database :model/Secret]
      (let [[{:keys [id details] :as db}] (database/create-databases!
                                           [{:engine :secret-test-driver :name "Imported warehouse"
                                             :details {:host "db.example.com" :password-value "saved"}}])
            entity  (first (serialization/export-batch :model/Database [db]))
            import! #(serialization/load :model/Database [(assoc entity :details %)])
            moved   {:host "new.example.com"}]
        (is (some? (:password-id details)))
        (doseq [edit [moved (assoc moved :password-value secret/protected-password)]]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Re-enter" (import! edit))))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid stored credential"
                              (serialization/load :model/Database [(assoc entity :name "Another warehouse"
                                                                          :details details)])))
        (is (= details (t2/select-one-fn :details :model/Database :id id)))
        (is (= "saved" (secret/value-as-string :secret-test-driver details "password")))
        (import! (assoc moved :password-value "fresh"))
        (is (= (:host moved) (:host (t2/select-one-fn :details :model/Database :id id))))
        (is (= "fresh" (secret/value-as-string :secret-test-driver details "password")))))))

(deftest import-of-overlay-requires-connection-password-test
  (mt/with-driver :secret-test-driver
    (mt/with-model-cleanup [:model/Database :model/Secret]
      (let [[{:keys [id] :as db}] (database/create-databases!
                                   [{:engine :secret-test-driver :name "Imported warehouse"
                                     :details {:host "db.example.com" :password-value "saved"}}])
            entity (first (serialization/export-batch :model/Database [db]))]
        (doseq [k [:write_data_details :admin_details]]
          (testing k
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Re-enter"
                                  (serialization/load :model/Database [(assoc entity k {:host "new.example.com" :password-id false})])))
            (is (nil? (t2/select-one-fn k :model/Database :id id)))))))))

(deftest import-password-by-path-again-test
  (mt/with-driver :secret-test-driver
    (doseq [k [:details :write_data_details :admin_details]]
      (testing k
        (mt/with-model-cleanup [:model/Database :model/Secret]
          (let [file    {:host "db.example.com" :password-options "local" :password-path "/tmp/password"}
                [db]    (database/create-databases! [(assoc {:engine :secret-test-driver :name "Imported warehouse" :details {}} k file)])
                entity  (first (serialization/export-batch :model/Database [db]))
                import! #(serialization/load :model/Database [(assoc entity k %)])
                stored  #(t2/select-one-fn k :model/Database :id (:id db))
                before  (stored)]
            (testing "the same file, with a password by path, can be imported again"
              (dotimes [_ 2] (import! file))
              (is (= before (stored))))
            (testing "another host or path needs the password"
              (doseq [edit [{:host "new.example.com"} {:password-path "/tmp/other"}]]
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Re-enter" (import! (merge file edit))))))))))))

(deftest import-of-every-kind-of-password-again-test
  (mt/with-model-cleanup [:model/Database :model/Secret]
    (let [file    {:host "db.example.com" :user "u" :password "plain" :ssl true
                   :ssl-key-options "uploaded" :ssl-key-value "data:application/octet-stream;base64,a2V5"
                   :ssl-key-password-options "local" :ssl-key-password-path "/tmp/password"}
          [db]    (database/create-databases! [{:engine :postgres :name "Imported warehouse" :details file}])
          entity  (first (serialization/export-batch :model/Database [db]))
          import! #(serialization/load :model/Database [(assoc entity :details %)])
          stored  #(t2/select-one-fn :details :model/Database :id (:id db))
          before  (stored)]
      (is (every? before [:ssl-key-id :ssl-key-password-id]))
      (testing "the same file can be imported again, also with another preference"
        (doseq [edit [{} {} {:schema-filters-type "all"}]]
          (import! (merge file edit))
          (is (= (merge before edit) (stored)))))
      (testing "another host, key or path needs the password"
        (doseq [edit [{:host "new.example.com"}
                      {:ssl-key-value "data:application/octet-stream;base64,b3RoZXI="}
                      {:ssl-key-password-path "/tmp/other"}]]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Re-enter" (import! (merge file edit)))))))))

(deftest ^:parallel preference-edit-needs-no-password-test
  (testing "a preference can change without the password"
    (let [stored {:id 1 :engine :test-sensitive-driver :details {:host "db.example.com" :custom-field-2-secret "saved"}}]
      (doseq [edit [{:schema-filters-type "inclusion"} {:db-filters-patterns "a"} {:dataset-filters-type "all"}
                    {:multi-level-schema true} {:schedules.metadata_sync {}} {:write-data-connection true}]
              :let [submitted {:write_data_details edit}]]
        (testing edit
          (is (nil? (database/check-connection-edit stored submitted submitted))))))))

(deftest import-refuses-h2-test
  (testing "serialization import never writes an H2 Database, whether or not the H2 testing flag is set"
    (doseq [allow-h2? [false true]]
      (binding [driver.settings/*allow-testing-h2-connections* allow-h2?]
        (testing (str "*allow-testing-h2-connections* " allow-h2?)
          (mt/with-temp [:model/Database existing {:engine :h2 :name "import-h2-target" :details {:db "mem:import-h2-target"}}
                         :model/Database template {:engine :postgres :name "import-h2-template" :details {}}]
            (let [entity  (first (serialization/export-batch :model/Database [template]))
                  payload {:db "file:/tmp/import-h2-poc;LOCK_TIMEOUT=1000 --\\" :cache_size "8192"}
                  ;; production does not check `mu/defn` schemas, so the import runs with the checks off
                  import! #(mu/disable-enforcement (serialization/load :model/Database %))]
              (testing "an entity that leaves out the engine and matches an existing H2 Database by name"
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"h2 is not supported for serialization import"
                                      (import! [(-> entity (dissoc :engine) (assoc :name "import-h2-target" :details payload))])))
                (is (= {:db "mem:import-h2-target"}
                       (t2/select-one-fn :details :model/Database :id (:id existing))))))))))))

(deftest assert-sqlite-not-hosted-test
  (testing "serdes import refuses a SQLite Database on a hosted instance (SEC-1175); self-hosted and non-SQLite are fine"
    (mt/with-premium-features #{:hosting}
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"SQLite is not available"
                            (warehouses.serialization/assert-sqlite-not-hosted!
                             {:engine :sqlite :name "x" :details {:db "/etc/hosts"}})))
      (is (nil? (warehouses.serialization/assert-sqlite-not-hosted! {:engine :postgres :name "x"}))))
    (mt/with-premium-features #{}
      (is (nil? (warehouses.serialization/assert-sqlite-not-hosted! {:engine :sqlite :name "x"}))))))

(defn- exported-database
  "The entity that `database` exports to."
  [database]
  (first (serialization/export-batch :model/Database [database])))

(deftest import-keeps-local-connection-and-schedules-test
  (testing "import of a Database with the same sync options keeps its local connection details and schedules"
    (let [local {:details                     {:host "local.example.com" :port 5432 :dbname "local" :user "local"
                                               :password "local-password" :let-user-control-scheduling true}
                 :write_data_details          {:user "local-writer" :password "writer-password"}
                 :admin_details               {:user "local-admin" :password "admin-password"}
                 :metadata_sync_schedule      "0 17 3 * * ? *"
                 :cache_field_values_schedule "0 0 4 * * ? *"}]
      (mt/with-temp [:model/Database {db-id :id :as database} (merge {:engine      :postgres
                                                                      :name        "import-keeps-local"
                                                                      :description "Before"}
                                                                     local)]
        (let [entity (exported-database database)]
          (testing "an export holds none of them"
            (is (= {} (select-keys entity (keys local)))))
          (serialization/load :model/Database [(assoc entity :description "After")])
          (is (= (assoc local :description "After")
                 (into {} (t2/select-one (into [:model/Database :description] (keys local)) :id db-id)))))))))

(deftest import-drops-low-level-connection-details-test
  (testing "serialization import drops the connection details that bypass the driver, like :connection-uri"
    (mt/with-model-cleanup [:model/Database]
      (mt/with-temp [:model/Database existing {:engine :postgres :name "import-low-level-update"}]
        (let [details      {:host "db.example.com" :port 5432 :dbname "app"}
              low-level    {:connection-uri "jdbc:postgresql://other.example.com/app"
                            :subname        "//other.example.com/app"
                            :subprotocol    "postgresql"
                            :classname      "org.postgresql.Driver"}
              details-keys [:details :write_data_details :admin_details]
              entity       (merge (exported-database existing)
                                  (zipmap details-keys (repeat (merge details low-level))))]
          (doseq [[message db-name] {"creating a Database" "import-low-level-create"
                                     "updating a Database" "import-low-level-update"}]
            (testing message
              (serialization/load :model/Database [(assoc entity :name db-name)])
              (is (= (zipmap details-keys (repeat details))
                     (into {} (t2/select-one (into [:model/Database] details-keys) :name db-name)))))))))))

(deftest import-marks-new-database-as-synced-test
  (testing "a Database that serialization import creates is not left looking like its first sync is still running"
    (mt/with-model-cleanup [:model/Database]
      (mt/with-temp [:model/Database template {:engine :postgres :name "import-synced-template"
                                               :initial_sync_status "incomplete"}]
        (let [entity (exported-database template)]
          (serialization/load :model/Database [(assoc entity :name "import-synced")])
          (is (= "complete" (t2/select-one-fn :initial_sync_status :model/Database :name "import-synced"))))))))

(deftest import-keeps-workspace-schema-test
  (testing "import keeps the workspace schema of the Database it updates, and replaces its other settings"
    (doseq [[message imported expected]
            [["a file with settings"
              {:database-workspace-schema "imported", :database-enable-actions false}
              {:database-workspace-schema "local", :database-enable-actions false}]
             ["a file without settings"
              nil
              {:database-workspace-schema "local"}]]]
      (testing message
        (mt/with-temp [:model/Database {db-id :id :as database} {:engine   :postgres
                                                                 :name     "import-workspace-schema"
                                                                 :settings {:database-workspace-schema "local"
                                                                            :database-enable-actions   true}}]
          (serialization/load :model/Database [(cond-> (dissoc (exported-database database) :settings)
                                                 imported (assoc :settings imported))])
          (is (= expected
                 (t2/select-one-fn :settings :model/Database :id db-id))))))))

(deftest import-keeps-settings-of-the-database-it-updates-test
  (testing "import updates the oldest Database with a name, and keeps that one's workspace schema"
    (mt/with-temp [:model/Database older {:engine :postgres :name "import-same-name" :settings {:database-workspace-schema "older"}}
                   :model/Database newer {:engine :postgres :name "import-same-name" :settings {:database-workspace-schema "newer"}}]
      (serialization/load :model/Database [(exported-database older)])
      (is (= ["older" "newer"]
             (for [{:keys [id]} [older newer]]
               (:database-workspace-schema (t2/select-one-fn :settings :model/Database :id id))))))))

(defsetting traveling-database-setting
  "A Database-local setting that serialization carries"
  :type           :boolean
  :database-local :only
  :export?        true
  :encryption     :no)

(defsetting instance-only-database-setting
  "A Database-local setting that stays on its instance"
  :type           :boolean
  :database-local :only
  :export?        false
  :encryption     :no)

(def ^:private local-database-settings
  {:traveling-database-setting     false
   :instance-only-database-setting false
   :unknown-database-setting       false})

(def ^:private imported-database-settings
  {:traveling-database-setting     true
   :instance-only-database-setting true
   :unknown-database-setting       true})

(deftest export-holds-only-exportable-database-settings-test
  (mt/with-temp [:model/Database database {:engine :postgres, :settings local-database-settings}]
    (is (= {:traveling-database-setting false}
           (:settings (exported-database database))))))

(deftest import-replaces-only-exportable-database-settings-test
  (doseq [[message imported expected]
          [["a file with settings"
            imported-database-settings
            {:traveling-database-setting     true
             :instance-only-database-setting false
             :unknown-database-setting       false}]
           ["a file without settings"
            nil
            {:instance-only-database-setting false
             :unknown-database-setting       false}]]]
    (testing message
      (mt/with-temp [:model/Database {db-id :id :as database} {:engine :postgres, :settings local-database-settings}]
        (serialization/load :model/Database [(cond-> (dissoc (exported-database database) :settings)
                                               imported (assoc :settings imported))])
        (is (= expected
               (t2/select-one-fn :settings :model/Database :id db-id)))))))

(deftest import-creates-database-with-only-exportable-settings-test
  (mt/with-model-cleanup [:model/Database]
    (mt/with-temp [:model/Database template {:engine :postgres}]
      (serialization/load :model/Database [(assoc (exported-database template)
                                                  :name     "import-new-database-settings"
                                                  :settings imported-database-settings)])
      (is (= {:traveling-database-setting true}
             (t2/select-one-fn :settings :model/Database :name "import-new-database-settings"))))))

(deftest import-without-settings-keeps-those-of-analytics-database-test
  (testing "the internal analytics Database keeps the columns that a file lacks, so all of its settings"
    (mt/with-temp [:model/Database {db-id :id :as database} {:engine   :postgres
                                                             :is_audit true
                                                             :settings local-database-settings}]
      (serialization/load :model/Database [(dissoc (exported-database database) :settings)])
      (is (= local-database-settings
             (t2/select-one-fn :settings :model/Database :id db-id))))))

(deftest create-database-with-null-details-test
  (testing "Details should get a default value of {} if unspecified"
    (mt/with-model-cleanup [:model/Database]
      (let [db (first (t2/insert-returning-instances! :model/Database (dissoc (mt/with-temp-defaults :model/Database) :details)))]
        (is (partial= {:details {}}
                      db))))))

(deftest ^:parallel hydrate-tables-test
  (is (= ["CATEGORIES"
          "CHECKINS"
          "ORDERS"
          "PEOPLE"
          "PRODUCTS"
          "REVIEWS"
          "USERS"
          "VENUES"]
         (-> (mt/db)
             (t2/hydrate :tables)
             :tables
             (#(map :name %))))))

;;; ------------------------------------- visible-databases-filter-clause tests -------------------------------------

(defn- fetch-visible-db-ids
  "Helper to fetch visible database IDs using `perms/visible-databases-filter-clause`."
  [db-ids user-info permission-mapping column-field]
  (t2/select-pks-set :model/Database
                     {:where [:and
                              (perms/visible-databases-filter-clause column-field user-info permission-mapping)
                              [:in :id db-ids]]}))

(def ^:private default-permission-mapping
  {:perms/view-data :unrestricted
   :perms/create-queries :query-builder})

(deftest visible-databases-filter-clause-superuser-test
  (testing "Superuser should see all databases"
    (mt/with-no-data-perms-for-all-users!
      (mt/with-temp [:model/Database {db1-id :id} {:name "Database 1"}
                     :model/Database {db2-id :id} {:name "Database 2"}
                     :model/Database {db3-id :id} {:name "Database 3"}
                     :model/Table _ {:db_id db1-id :name "Table1"}
                     :model/Table _ {:db_id db2-id :name "Table2"}
                     :model/Table _ {:db_id db3-id :name "Table3"}
                     :model/PermissionsGroup pg1 {}
                     :model/PermissionsGroup pg2 {}]
        (perms-group-membership/add-users-to-groups! [{:user (mt/user->id :rasta) :group pg1}])
        (perms-group-membership/add-users-to-groups! [{:user (mt/user->id :rasta) :group pg2}])
        (t2/delete! :model/DataPermissions :db_id [:in [db1-id db2-id db3-id]])
        (data-perms/set-database-permission! pg1 db1-id :perms/view-data :unrestricted)
        (data-perms/set-database-permission! pg1 db1-id :perms/create-queries :query-builder)
        (data-perms/set-database-permission! pg2 db2-id :perms/view-data :unrestricted)
        (data-perms/set-database-permission! pg2 db2-id :perms/create-queries :query-builder)
        (data-perms/set-database-permission! pg1 db3-id :perms/view-data :blocked)
        (data-perms/set-database-permission! pg2 db3-id :perms/view-data :blocked)
        (is (= #{db1-id db2-id db3-id}
               (fetch-visible-db-ids [db1-id db2-id db3-id]
                                     {:user-id (mt/user->id :rasta) :is-superuser? true :is-data-analyst? false}
                                     default-permission-mapping
                                     :id)))))))

(deftest visible-databases-filter-clause-non-superuser-test
  (testing "Non-superuser should only see databases they have permissions for"
    (mt/with-no-data-perms-for-all-users!
      (mt/with-temp [:model/Database {db1-id :id} {:name "Database 1"}
                     :model/Database {db2-id :id} {:name "Database 2"}
                     :model/Database {db3-id :id} {:name "Database 3"}
                     :model/Table _ {:db_id db1-id :name "Table1"}
                     :model/Table _ {:db_id db2-id :name "Table2"}
                     :model/Table _ {:db_id db3-id :name "Table3"}
                     :model/PermissionsGroup pg1 {}
                     :model/PermissionsGroup pg2 {}]
        (perms-group-membership/add-users-to-groups! [{:user (mt/user->id :rasta) :group pg1}])
        (perms-group-membership/add-users-to-groups! [{:user (mt/user->id :rasta) :group pg2}])
        (t2/delete! :model/DataPermissions :db_id [:in [db1-id db2-id db3-id]])
        (data-perms/set-database-permission! pg1 db1-id :perms/view-data :unrestricted)
        (data-perms/set-database-permission! pg1 db1-id :perms/create-queries :query-builder)
        (data-perms/set-database-permission! pg2 db2-id :perms/view-data :unrestricted)
        (data-perms/set-database-permission! pg2 db2-id :perms/create-queries :query-builder)
        (data-perms/set-database-permission! pg1 db3-id :perms/view-data :blocked)
        (data-perms/set-database-permission! pg2 db3-id :perms/view-data :blocked)
        (is (= #{db1-id db2-id}
               (fetch-visible-db-ids [db1-id db2-id db3-id]
                                     {:user-id (mt/user->id :rasta) :is-superuser? false :is-data-analyst? false}
                                     default-permission-mapping
                                     :id)))))))

(deftest visible-databases-filter-clause-qualified-column-test
  (testing "Should work with qualified column names"
    (mt/with-no-data-perms-for-all-users!
      (mt/with-temp [:model/Database {db1-id :id} {:name "Database 1"}
                     :model/Database {db2-id :id} {:name "Database 2"}
                     :model/Database {db3-id :id} {:name "Database 3"}
                     :model/Table _ {:db_id db1-id :name "Table1"}
                     :model/Table _ {:db_id db2-id :name "Table2"}
                     :model/Table _ {:db_id db3-id :name "Table3"}
                     :model/PermissionsGroup pg1 {}
                     :model/PermissionsGroup pg2 {}]
        (perms-group-membership/add-users-to-groups! [{:user (mt/user->id :rasta) :group pg1}])
        (perms-group-membership/add-users-to-groups! [{:user (mt/user->id :rasta) :group pg2}])
        (t2/delete! :model/DataPermissions :db_id [:in [db1-id db2-id db3-id]])
        (data-perms/set-database-permission! pg1 db1-id :perms/view-data :unrestricted)
        (data-perms/set-database-permission! pg1 db1-id :perms/create-queries :query-builder)
        (data-perms/set-database-permission! pg2 db2-id :perms/view-data :unrestricted)
        (data-perms/set-database-permission! pg2 db2-id :perms/create-queries :query-builder)
        (data-perms/set-database-permission! pg1 db3-id :perms/view-data :blocked)
        (data-perms/set-database-permission! pg2 db3-id :perms/view-data :blocked)
        (is (= #{db1-id db2-id}
               (fetch-visible-db-ids [db1-id db2-id db3-id]
                                     {:user-id (mt/user->id :rasta) :is-superuser? false :is-data-analyst? false}
                                     default-permission-mapping
                                     (u/qualified-key (t2/table-name :model/Database) :id))))))))

(deftest visible-databases-filter-clause-column-expression-test
  (testing "Should work with column expressions"
    (mt/with-no-data-perms-for-all-users!
      (mt/with-temp [:model/Database {db1-id :id} {:name "Database 1"}
                     :model/Database {db2-id :id} {:name "Database 2"}
                     :model/Database {db3-id :id} {:name "Database 3"}
                     :model/Table _ {:db_id db1-id :name "Table1"}
                     :model/Table _ {:db_id db2-id :name "Table2"}
                     :model/Table _ {:db_id db3-id :name "Table3"}
                     :model/PermissionsGroup pg1 {}
                     :model/PermissionsGroup pg2 {}]
        (perms-group-membership/add-users-to-groups! [{:user (mt/user->id :rasta) :group pg1}])
        (perms-group-membership/add-users-to-groups! [{:user (mt/user->id :rasta) :group pg2}])
        (t2/delete! :model/DataPermissions :db_id [:in [db1-id db2-id db3-id]])
        (data-perms/set-database-permission! pg1 db1-id :perms/view-data :unrestricted)
        (data-perms/set-database-permission! pg1 db1-id :perms/create-queries :query-builder)
        (data-perms/set-database-permission! pg2 db2-id :perms/view-data :unrestricted)
        (data-perms/set-database-permission! pg2 db2-id :perms/create-queries :query-builder)
        (data-perms/set-database-permission! pg1 db3-id :perms/view-data :blocked)
        (data-perms/set-database-permission! pg2 db3-id :perms/view-data :blocked)
        (is (= #{db1-id db2-id}
               (fetch-visible-db-ids [db1-id db2-id db3-id]
                                     {:user-id (mt/user->id :rasta) :is-superuser? false :is-data-analyst? false}
                                     default-permission-mapping
                                     [:coalesce :id (u/qualified-key (t2/table-name :model/Database) :id)])))))))

(deftest visible-databases-filter-clause-view-data-only-test
  (testing "Requiring only view-data permissions should include databases where user has view permissions"
    (mt/with-no-data-perms-for-all-users!
      (mt/with-temp [:model/Database {db1-id :id} {:name "Database 1"}
                     :model/Database {db2-id :id} {:name "Database 2"}
                     :model/Database {db3-id :id} {:name "Database 3"}
                     :model/Table _ {:db_id db1-id :name "Table1"}
                     :model/Table _ {:db_id db2-id :name "Table2"}
                     :model/Table _ {:db_id db3-id :name "Table3"}
                     :model/PermissionsGroup pg1 {}
                     :model/PermissionsGroup pg2 {}]
        (perms-group-membership/add-users-to-groups! [{:user (mt/user->id :rasta) :group pg1}])
        (perms-group-membership/add-users-to-groups! [{:user (mt/user->id :rasta) :group pg2}])
        (t2/delete! :model/DataPermissions :db_id [:in [db1-id db2-id db3-id]])
        (data-perms/set-database-permission! pg1 db1-id :perms/view-data :unrestricted)
        (data-perms/set-database-permission! pg1 db1-id :perms/create-queries :query-builder)
        (data-perms/set-database-permission! pg2 db2-id :perms/view-data :unrestricted)
        (data-perms/set-database-permission! pg2 db2-id :perms/create-queries :query-builder)
        (data-perms/set-database-permission! pg1 db3-id :perms/view-data :blocked)
        (data-perms/set-database-permission! pg2 db3-id :perms/view-data :blocked)
        (is (= #{db1-id db2-id}
               (fetch-visible-db-ids [db1-id db2-id db3-id]
                                     {:user-id (mt/user->id :rasta) :is-superuser? false :is-data-analyst? false}
                                     {:perms/view-data :unrestricted
                                      :perms/create-queries :no}
                                     :id)))))))

(deftest visible-databases-filter-clause-blocked-level-test
  (testing "Requiring blocked level permissions (most permissive) should include all databases"
    (mt/with-no-data-perms-for-all-users!
      (mt/with-temp [:model/Database {db1-id :id} {:name "Database 1"}
                     :model/Database {db2-id :id} {:name "Database 2"}
                     :model/Database {db3-id :id} {:name "Database 3"}
                     :model/Table _ {:db_id db1-id :name "Table1"}
                     :model/Table _ {:db_id db2-id :name "Table2"}
                     :model/Table _ {:db_id db3-id :name "Table3"}
                     :model/PermissionsGroup pg1 {}
                     :model/PermissionsGroup pg2 {}]
        (perms-group-membership/add-users-to-groups! [{:user (mt/user->id :rasta) :group pg1}])
        (perms-group-membership/add-users-to-groups! [{:user (mt/user->id :rasta) :group pg2}])
        (t2/delete! :model/DataPermissions :db_id [:in [db1-id db2-id db3-id]])
        (data-perms/set-database-permission! pg1 db1-id :perms/view-data :unrestricted)
        (data-perms/set-database-permission! pg1 db1-id :perms/create-queries :query-builder)
        (data-perms/set-database-permission! pg2 db2-id :perms/view-data :unrestricted)
        (data-perms/set-database-permission! pg2 db2-id :perms/create-queries :query-builder)
        (data-perms/set-database-permission! pg1 db3-id :perms/view-data :blocked)
        (data-perms/set-database-permission! pg2 db3-id :perms/view-data :blocked)
        (is (= #{db1-id db2-id db3-id}
               (fetch-visible-db-ids [db1-id db2-id db3-id]
                                     {:user-id (mt/user->id :rasta) :is-superuser? false :is-data-analyst? false}
                                     {:perms/view-data :blocked
                                      :perms/create-queries :no}
                                     :id)))))))

(deftest visible-databases-filter-clause-no-permissions-test
  (testing "User with no group memberships should see no databases"
    (mt/with-no-data-perms-for-all-users!
      (mt/with-temp [:model/Database {db1-id :id} {:name "Database 1"}
                     :model/Database {db2-id :id} {:name "Database 2"}
                     :model/Database {db3-id :id} {:name "Database 3"}
                     :model/Table _ {:db_id db1-id :name "Table1"}
                     :model/Table _ {:db_id db2-id :name "Table2"}
                     :model/Table _ {:db_id db3-id :name "Table3"}
                     :model/PermissionsGroup pg1 {}
                     :model/PermissionsGroup pg2 {}]
        (perms-group-membership/add-users-to-groups! [{:user (mt/user->id :rasta) :group pg1}])
        (perms-group-membership/add-users-to-groups! [{:user (mt/user->id :rasta) :group pg2}])
        (t2/delete! :model/DataPermissions :db_id [:in [db1-id db2-id db3-id]])
        (data-perms/set-database-permission! pg1 db1-id :perms/view-data :unrestricted)
        (data-perms/set-database-permission! pg1 db1-id :perms/create-queries :query-builder)
        (data-perms/set-database-permission! pg2 db2-id :perms/view-data :unrestricted)
        (data-perms/set-database-permission! pg2 db2-id :perms/create-queries :query-builder)
        (data-perms/set-database-permission! pg1 db3-id :perms/view-data :blocked)
        (data-perms/set-database-permission! pg2 db3-id :perms/view-data :blocked)
        ;; Remove user from groups we added (avoid touching All Users group)
        (t2/delete! :model/PermissionsGroupMembership
                    :user_id (mt/user->id :rasta)
                    :group_id [:in [(:id pg1) (:id pg2)]])
        (is (empty? (fetch-visible-db-ids [db1-id db2-id db3-id]
                                          {:user-id (mt/user->id :rasta) :is-superuser? false :is-data-analyst? false}
                                          default-permission-mapping
                                          :id)))))))

(deftest visible-databases-filter-clause-table-level-permissions-test
  (testing "Database should be visible when user has access to at least one table"
    (mt/with-no-data-perms-for-all-users!
      (mt/with-temp [:model/Database {db-id :id} {:name "Test Database"}
                     :model/Table {table1-id :id} {:db_id db-id :name "Table1"}
                     :model/Table {table2-id :id} {:db_id db-id :name "Table2"}
                     :model/Table _ {:db_id db-id :name "Table3"}
                     :model/PermissionsGroup pg {}]
        (perms-group-membership/add-users-to-groups! [{:user (mt/user->id :rasta) :group pg}])
        ;; Clear existing permissions for our test database only
        (t2/delete! :model/DataPermissions :db_id db-id)
        ;; Block database-level access
        (data-perms/set-database-permission! pg db-id :perms/view-data :blocked)
        (data-perms/set-database-permission! pg db-id :perms/create-queries :no)
        ;; Grant table-level permissions to only table1 and table2 (table3 remains blocked)
        (data-perms/set-table-permission! pg table1-id :perms/view-data :unrestricted)
        (data-perms/set-table-permission! pg table1-id :perms/create-queries :query-builder)
        (data-perms/set-table-permission! pg table2-id :perms/view-data :unrestricted)
        (data-perms/set-table-permission! pg table2-id :perms/create-queries :query-builder)
        (is (contains? (fetch-visible-db-ids [db-id]
                                             {:user-id (mt/user->id :rasta) :is-superuser? false :is-data-analyst? false}
                                             default-permission-mapping
                                             :id)
                       db-id))))))

;;; ---------------------------------------- can-read? permission tests ----------------------------------------

(deftest database-can-read?-with-create-queries-permission-test
  (testing "User with create-queries permission can read database"
    (mt/with-temp [:model/Database {db-id :id} {}
                   :model/Table _ {:db_id db-id :name "Table1"}
                   :model/PermissionsGroup pg {}]
      (perms-group-membership/add-users-to-groups! [{:user (mt/user->id :rasta) :group pg}])
      (t2/delete! :model/DataPermissions :db_id db-id)
      (data-perms/set-database-permission! pg db-id :perms/view-data :unrestricted)
      (data-perms/set-database-permission! pg db-id :perms/create-queries :query-builder)
      (mt/with-test-user :rasta
        (is (true? (mi/can-read? (t2/hydrate (t2/select-one :model/Database :id db-id) :can_read))))))))

(deftest database-can-read?-with-manage-database-permission-test
  (testing "User with manage-database permission can read database"
    (mt/with-temp [:model/Database {db-id :id} {}
                   :model/Table _ {:db_id db-id :name "Table1"}
                   :model/PermissionsGroup pg {}]
      (perms-group-membership/add-users-to-groups! [{:user (mt/user->id :rasta) :group pg}])
      (t2/delete! :model/DataPermissions :db_id db-id)
      (data-perms/set-database-permission! pg db-id :perms/view-data :blocked)
      (data-perms/set-database-permission! pg db-id :perms/create-queries :no)
      (data-perms/set-database-permission! pg db-id :perms/manage-database :yes)
      (mt/with-test-user :rasta
        (is (true? (mi/can-read? (t2/hydrate (t2/select-one :model/Database :id db-id) :can_read))))))))

(deftest database-can-read?-with-manage-table-metadata-on-any-table-test
  (testing "User with manage-table-metadata on any table can read database"
    (mt/with-temp [:model/Database {db-id :id} {}
                   :model/Table {table-id :id} {:db_id db-id :name "Table1"}
                   :model/PermissionsGroup pg {}]
      (perms-group-membership/add-users-to-groups! [{:user (mt/user->id :rasta) :group pg}])
      (t2/delete! :model/DataPermissions :db_id db-id)
      (data-perms/set-database-permission! pg db-id :perms/view-data :blocked)
      (data-perms/set-database-permission! pg db-id :perms/create-queries :no)
      (data-perms/set-table-permission! pg table-id :perms/manage-table-metadata :yes)
      (mt/with-test-user :rasta
        (is (true? (mi/can-read? (t2/hydrate (t2/select-one :model/Database :id db-id) :can_read))))))))

;;; ---------------------------------------- can-query? permission tests ----------------------------------------

(deftest database-can-query?-requires-create-queries-permission-test
  (testing "User needs create-queries to query database"
    (mt/with-temp [:model/Database {db-id :id} {}
                   :model/Table _ {:db_id db-id :name "Table1"}
                   :model/PermissionsGroup pg {}]
      (perms-group-membership/add-users-to-groups! [{:user (mt/user->id :rasta) :group pg}])
      (t2/delete! :model/DataPermissions :db_id db-id)
      (data-perms/set-database-permission! pg db-id :perms/view-data :unrestricted)
      (data-perms/set-database-permission! pg db-id :perms/create-queries :no)
      (mt/with-test-user :rasta
        (is (false? (mi/can-query? (t2/hydrate (t2/select-one :model/Database :id db-id) :can_query)))))
      (data-perms/set-database-permission! pg db-id :perms/create-queries :query-builder)
      (mt/with-test-user :rasta
        (is (true? (mi/can-query? (t2/hydrate (t2/select-one :model/Database :id db-id) :can_query))))))))

(deftest database-can-query?-manage-database-does-not-grant-query-access-test
  (testing "manage-database alone does NOT grant query access"
    (mt/with-temp [:model/Database {db-id :id} {}
                   :model/Table _ {:db_id db-id :name "Table1"}
                   :model/PermissionsGroup pg {}]
      (perms-group-membership/add-users-to-groups! [{:user (mt/user->id :rasta) :group pg}])
      (t2/delete! :model/DataPermissions :db_id db-id)
      (data-perms/set-database-permission! pg db-id :perms/view-data :blocked)
      (data-perms/set-database-permission! pg db-id :perms/create-queries :no)
      (data-perms/set-database-permission! pg db-id :perms/manage-database :yes)
      (mt/with-test-user :rasta
        (is (false? (mi/can-query? (t2/hydrate (t2/select-one :model/Database :id db-id) :can_query))))))))

(deftest router-database-id-is-immutable-test
  (testing "updating a database's router_database_id throws"
    (mt/with-temp [:model/Database {router-id :id} {}
                   :model/Database {normal-id :id} {}]
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"router_database_id"
           (t2/update! :model/Database :id normal-id {:router_database_id router-id})))))
  (testing "a no-op update that does not touch router_database_id is allowed (destination can still be edited)"
    (mt/with-temp [:model/Database {router-id :id} {}
                   :model/Database {dest-id :id} {:router_database_id router-id}]
      (is (t2/update! :model/Database :id dest-id {:name "renamed-destination"})))))

(deftest database-settings-checked-for-driver-features-only-test
  (testing "a writer may turn on a setting whose reasons against the database depend on other rows, such as its tables"
    (mt/with-temp [:model/Database {db-id :id} {:engine :h2, :initial_sync_status "complete"}]
      (is (pos? (t2/update! :model/Database :id db-id {:settings {:database-enable-table-editing true}})))
      (testing "and an unregistered setting is left alone"
        (is (pos? (t2/update! :model/Database :id db-id {:settings {:database-enable-table-editing true
                                                                    :unregistered-setting          true}})))))))

(deftest database-overlays-refused-on-destinations-test
  (testing "a destination database has no write or admin connection of its own"
    (mt/with-temp [:model/Database {router-id :id} {}
                   :model/Database {dest-id :id} {:router_database_id router-id}]
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"Cannot configure a write connection on a destination database"
           (t2/update! :model/Database :id dest-id {:write_data_details {:user "writer"}})))
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"Cannot configure an admin connection on a destination database"
           (t2/update! :model/Database :id dest-id {:admin_details {:user "admin"}})))
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"Cannot configure a write connection on a destination database"
           (t2/insert! :model/Database {:name               "Other Destination"
                                        :engine             :h2
                                        :details            {}
                                        :router_database_id router-id
                                        :write_data_details {:user "writer"}})))
      (testing "while a database that is no destination can have them"
        (is (pos? (t2/update! :model/Database :id router-id {:write_data_details {:user "writer"}})))))))

(deftest destination-router-is-no-destination-test
  (testing "a destination cannot route on to another destination"
    (mt/with-temp [:model/Database {router-id :id} {}
                   :model/Database {dest-id :id} {:router_database_id router-id}]
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"A destination database cannot be the router of another destination database"
           (first (database/create-databases! [{:name               "Nested Destination"
                                                :engine             :h2
                                                :details            {}
                                                :router_database_id dest-id}])))))))

(deftest provider-name-derived-from-engine-and-host-test
  (testing "provider_name follows the engine and the host, whatever the writer sends"
    (let [neon-host "ep-autumn-frost-alwlmval-pooler.ap-southeast-1.aws.neon.tech"
          db-id     (t2/insert-returning-pk! :model/Database {:name          "Provider Database"
                                                              :engine        :postgres
                                                              :details       {:host neon-host}
                                                              :provider_name "Something Else"})]
      (try
        (is (= "Neon" (t2/select-one-fn :provider_name :model/Database :id db-id)))
        (testing "an update of the host recomputes it"
          (t2/update! :model/Database :id db-id {:details {:host "db.apbkobhfnmcqqzqeeqss.supabase.co"}})
          (is (= "Supabase" (t2/select-one-fn :provider_name :model/Database :id db-id))))
        (testing "a change to it alone is refused"
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo
               #"provider_name follows the engine and the host"
               (t2/update! :model/Database :id db-id {:provider_name "Neon"}))))
        (finally
          (t2/delete! :model/Database :id db-id))))))

(deftest provider-name-heals-test
  (testing "a stored provider_name that is not the one the engine and host tell is corrected"
    (mt/with-temp [:model/Database {db-id :id} {:engine  :postgres
                                                :details {:host "ep-autumn-frost-alwlmval-pooler.ap-southeast-1.aws.neon.tech"}}]
      (let [stale! (fn []
                     (t2/query {:update (t2/table-name :model/Database)
                                :set    {:provider_name nil}
                                :where  [:= :id db-id]})
                     (is (nil? (t2/select-one-fn :provider_name :model/Database :id db-id))))]
        (testing "by any update of the database"
          (stale!)
          (t2/update! :model/Database :id db-id {:name "Renamed Provider Database"})
          (is (= "Neon" (t2/select-one-fn :provider_name :model/Database :id db-id))))
        (testing "by the health check, which stores the name of a database nobody edits"
          (stale!)
          (#'database/refresh-provider-name! (t2/select-one :model/Database :id db-id))
          (is (= "Neon" (t2/select-one-fn :provider_name :model/Database :id db-id))))))))

(deftest stub-cleared-when-details-change-test
  (testing "a stub that gets connection details is a database to sync"
    (mt/with-temp [:model/Database {db-id :id} {:is_stub true, :initial_sync_status "complete"}]
      (t2/update! :model/Database :id db-id {:details {:db "mem:stub-details"}})
      (is (= {:is_stub false, :initial_sync_status "incomplete"}
             (t2/select-one [:model/Database :is_stub :initial_sync_status] :id db-id)))))
  (testing "a writer that sets is_stub itself keeps its own values"
    (mt/with-temp [:model/Database {db-id :id} {:is_stub true, :initial_sync_status "complete"}]
      (t2/update! :model/Database :id db-id {:details {:db "mem:stub-details"}, :is_stub false})
      (is (= {:is_stub false, :initial_sync_status "complete"}
             (t2/select-one [:model/Database :is_stub :initial_sync_status] :id db-id))))))

(deftest sample-database-can-update-test
  (testing "a user who can write the Sample Database still cannot edit it, unless the test endpoints are enabled"
    (mt/with-temp [:model/Database database {:is_sample true}]
      (mt/with-current-user (mt/user->id :crowberto)
        (let [database (t2/hydrate database :can_write)]
          (is (true? (mi/can-write? database)))
          (is (false? (mi/can-update? database {:name "New Name"})))
          (mt/with-temp-env-var-value! [mb-enable-test-endpoints "true"]
            (is (true? (mi/can-update? database {:name "New Name"})))))))))

(deftest can-write-hydration-fixed-queries-test
  (testing "the :can_write hydration costs the same number of queries for one database as for several"
    (mt/with-temp [:model/Database db-1 {}
                   :model/Database db-2 {}
                   :model/Database db-3 {:router_database_id (:id db-1)}]
      (mt/with-test-user :rasta
        (let [query-count (fn [databases]
                            (t2/with-call-count [call-count]
                              (doall (t2/hydrate databases :can_write))
                              (call-count)))]
          (query-count [db-1])
          (is (= (query-count [db-1])
                 (query-count [db-1 db-2 db-3]))))))))

(defn- create-test-databases!
  "Create `n` Databases with `prefix` names through [[database/create-databases!]], destinations of the Database with
  `router-id` when it is given, and return their ids."
  ([prefix n]
   (create-test-databases! prefix n nil))
  ([prefix n router-id]
   (mapv :id (database/create-databases! (vec (for [i (range n)]
                                                (cond-> {:name (str prefix " " i) :engine :h2 :details {}}
                                                  router-id (assoc :router_database_id router-id))))))))

(deftest create-databases-call-count-test
  (testing "creating Databases runs the same number of statements for 2 and 6 rows, consumers aside"
    (let [counted (fn [n]
                    (let [ids (atom [])]
                      (try
                        (events.tu/statement-count!
                         #(reset! ids (create-test-databases! (str "Create Plain Count " n) n)))
                        (finally
                          (database/delete-databases! @ids)))))]
      (counted 1)
      (is (= (counted 2) (counted 6)))))
  (testing "creating the destinations of a router runs the same number of statements for 2 and 6 rows, consumers aside"
    (mt/with-temp [:model/Database {router-id :id} {}]
      (let [counted (fn [n]
                      (let [ids (atom [])]
                        (try
                          (events.tu/statement-count!
                           #(reset! ids (create-test-databases! (str "Create Count " n) n router-id)))
                          (finally
                            (database/delete-databases! @ids)))))]
        (counted 1)
        (is (= (counted 2) (counted 6)))))))

(deftest create-databases-grants-default-permissions-test
  (testing "every created Database gets the default permissions of its groups"
    (let [ids (create-test-databases! "Default Permissions" 3)]
      (try
        (doseq [id ids]
          (is (t2/exists? :model/DataPermissions :db_id id :group_id (u/the-id (perms/all-users-group)))))
        (finally
          (database/delete-databases! ids))))))

(deftest update-databases-call-count-test
  (testing "updating the details of Databases runs the same number of statements for 2 and 6 rows"
    (let [counted (fn [n]
                    (let [ids (create-test-databases! (str "Update Count " n) n)]
                      (try
                        (t2/with-call-count [call-count]
                          (database/update-databases! (for [id ids] {:id id :details {:db "mem:update-count"}}))
                          (call-count))
                        (finally
                          (database/delete-databases! ids)))))]
      (counted 1)
      (is (= (counted 2) (counted 6))))))

(deftest update-databases-plain-changes-add-fixed-statements-to-plain-update-test
  (testing "a change that needs nothing but its statement adds the same number of statements to a plain update for 2
           and 6 rows, the search index left out as it reacts to the event the plain update does not publish"
    (let [extra (fn [n]
                  (let [ids (create-test-databases! (str "Plain Count " n) n)]
                    (try
                      (let [plain   (t2/with-call-count [call-count]
                                      (t2/update! :model/Database :id [:in ids] {:dbms_version {:version "1"}})
                                      (call-count))
                            written (binding [search.ingestion/*disable-updates* true]
                                      (t2/with-call-count [call-count]
                                        (database/update-databases! (for [id ids] {:id id :dbms_version {:version "2"}}))
                                        (call-count)))]
                        (is (= #{{:version "2"}} (t2/select-fn-set :dbms_version :model/Database :id [:in ids])))
                        (- written plain))
                      (finally
                        (database/delete-databases! ids)))))]
      (extra 1)
      (is (= (extra 2) (extra 6))))))

(defn- insert-measure-and-segment!
  "Give the Table with `table-id`, of the Database with `db-id`, a Measure and a Segment and, where the enterprise code
  is present, one test of each. The Table must have a Field."
  [db-id table-id]
  (let [mp         (lib-be/application-database-metadata-provider db-id)
        query      (lib/query mp (lib.metadata/table mp table-id))
        field      (lib.metadata/field mp (t2/select-one-pk :model/Field :table_id table-id))
        creator-id (mt/user->id :crowberto)
        measure-id (t2/insert-returning-pk! :model/Measure {:name "M" :table_id table-id :creator_id creator-id
                                                            :definition (lib/aggregate query (lib/count))})
        segment-id (t2/insert-returning-pk! :model/Segment {:name "S" :table_id table-id :creator_id creator-id
                                                            :definition (lib/filter query (lib/not-null field))})]
    (when config/ee-available?
      (t2/insert! :model/MeasureTest {:measure_id measure-id :name "T" :inputs [] :expectations [] :creator_id creator-id})
      (t2/insert! :model/SegmentTest {:segment_id segment-id :name "T" :inputs [] :expectations [] :creator_id creator-id}))))

(deftest delete-databases-call-count-test
  (testing "deleting Databases with Tables and Fields runs the same number of statements for 2 and 6 rows"
    (let [counted (fn [n]
                    (let [ids (create-test-databases! (str "Delete Count " n) n)]
                      (doseq [id ids]
                        (let [table-id (t2/insert-returning-pk! :model/Table {:db_id id :name "T" :active true})]
                          (t2/insert! :model/Field {:table_id table-id :name "F" :base_type :type/Text
                                                    :database_type "TEXT"})))
                      (t2/with-call-count [call-count]
                        (database/delete-databases! ids)
                        (call-count))))]
      (counted 1)
      (is (= (counted 2) (counted 6)))))
  (testing "deleting Databases whose Tables have Measures and Segments with tests runs the same number of statements for 2 and 6 rows"
    (let [counted (fn [n]
                    (let [ids (create-test-databases! (str "Delete Measures and Segments Count " n) n)]
                      (try
                        (doseq [db-id ids]
                          (let [table-id (t2/insert-returning-pk! :model/Table {:db_id db-id :name "T" :active true})]
                            (t2/insert! :model/Field {:table_id table-id :name "F" :base_type :type/Text
                                                      :database_type "TEXT"})
                            (insert-measure-and-segment! db-id table-id)))
                        (events.tu/statement-count! #(database/delete-databases! ids))
                        (finally
                          (database/delete-databases! ids)))))]
      (counted 1)
      (is (= (counted 2) (counted 6))))))

(deftest delete-database-deletes-transforms-through-write-function-test
  (testing "deleting a Database deletes the Transforms that read from it through their delete function"
    (let [db-id   (first (create-test-databases! "Transform Source" 1))
          deleted (atom nil)]
      (mt/with-temp [:model/Transform {transform-id :id}
                     {:source {:type  :query
                               :query (lib/native-query (lib-be/application-database-metadata-provider db-id)
                                                        "SELECT 1")}}]
        (let [original (mt/original-fn #'transform/delete-transforms!)]
          (mt/with-dynamic-fn-redefs [transform/delete-transforms! (fn [ids]
                                                                     (reset! deleted ids)
                                                                     (original ids))]
            (database/delete-databases! [db-id])))
        (is (= [transform-id] @deleted))
        (is (not (t2/exists? :model/Transform :id transform-id)))))))

(deftest write-function-statement-counts-do-not-grow-with-rows-test
  (mt/with-temp-scheduler!
    (testing "updating Databases, some of which already hold the new values"
      (let [update! (fn [n]
                      (mt/with-model-cleanup [:model/Database]
                        (let [ids (vec (t2/insert-returning-pks! :model/Database
                                                                 (for [i (range n)] {:name (str "Count " i) :engine :h2 :details {}})))]
                          (t2/update! :model/Database :id [:in (vec (take-nth 2 ids))] {:auto_run_queries false})
                          (events.tu/statement-count!
                           #(database/update-databases! (for [id ids] {:id id :auto_run_queries false :is_full_sync false}))))))]
        (update! 1)
        (testing "half the Databases already hold a value, so Toucan writes them separately: at most 2 statements per row"
          (is (<= (- (update! 6) (update! 2)) (* 4 2))))))
    (testing "deleting Databases that have Tables and Fields"
      (let [delete! (fn [n]
                      (let [ids (vec (t2/insert-returning-pks! :model/Database
                                                               (for [i (range n)] {:name (str "Count " i) :engine :h2 :details {}})))]
                        (doseq [id ids]
                          (let [table-id (t2/insert-returning-pk! :model/Table {:db_id id :name "T" :active true})]
                            (t2/insert! :model/Field {:table_id table-id :name "F" :base_type :type/Text :database_type "TEXT" :position 0})))
                        (events.tu/statement-count! #(database/delete-databases! ids))))]
        (delete! 1)
        (is (= (delete! 2) (delete! 6)))))))

(deftest health-check-log-context-test
  (testing "a failed health check logs its error with the database in the log context"
    (mt/test-driver :h2
      (let [marker (str "health-check-log-context-test " (random-uuid))]
        (mt/with-dynamic-fn-redefs [quick-task/submit-task! (fn [task] (task))]
          (with-redefs [driver/can-connect? (fn [& _args] (throw (Exception. marker)))]
            (database/health-check-database! (mt/db))))
        (is (= {"db-id" (str (mt/id)), "db-name" (:name (mt/db))}
               (some #(when (str/includes? (str (:msg %)) marker)
                        (select-keys (:context %) ["db-id" "db-name"]))
                     (logger/messages))))))))

(deftest health-check-driver-log-context-test
  (testing "an event that the driver logs in a health check has the database in the log context"
    (mt/test-driver :h2
      (let [marker (str "health-check-driver-log-context-test " (random-uuid))]
        (mt/with-dynamic-fn-redefs [quick-task/submit-task! (fn [task] (task))]
          (with-redefs [driver/can-connect? (fn [& _args] (log/warn marker) true)]
            (database/health-check-database! (mt/db))))
        (is (= {"db-id" (str (mt/id)), "db-name" (:name (mt/db))}
               (some #(when (= marker (str (:msg %)))
                        (select-keys (:context %) ["db-id" "db-name"]))
                     (logger/messages))))))))

(deftest sensitive-detail-values-test
  (binding [api/*current-user-id* (mt/user->id :crowberto)]
    (mt/with-model-cleanup [:model/Database :model/Secret]
      (mt/with-temp [:model/Database _ {:engine             :postgres
                                        :details            {:host "pg.example.com" :user "metabase"
                                                             :password "pg-password-1" :tunnel-pass "tunnel-pass-1"}
                                        :write_data_details {:password "write-password-1"}
                                        :admin_details      {:password "admin-password-1"}}]
        (database/create-databases! [{:engine  :secret-test-driver
                                      :name    "Secret driver DB"
                                      :details {:host                    "secret.example.com"
                                                :keystore-password-value "keystore-password-1"}}])
        (let [values (set (warehouses.util/sensitive-detail-values))]
          (testing "the sensitive details of each set of details are in the values"
            (is (contains? values "pg-password-1"))
            (is (contains? values "tunnel-pass-1"))
            (is (contains? values "write-password-1"))
            (is (contains? values "admin-password-1")))
          (testing "a password that the secrets table holds is in the values"
            (is (contains? values "keystore-password-1")))
          (testing "the details that are not secret are not in the values"
            (is (not-any? #{"pg.example.com" "metabase" "secret.example.com"} values))))))))

(deftest sensitive-detail-values-query-count-test
  (testing "the number of queries does not grow with the number of Databases whose passwords the secrets table holds"
    (binding [api/*current-user-id* (mt/user->id :crowberto)]
      (mt/with-model-cleanup [:model/Database :model/Secret]
        (let [create!     (fn [n]
                            (database/create-databases!
                             (for [i (range n)]
                               {:engine  :secret-test-driver
                                :name    (str "Secret driver DB " (random-uuid))
                                :details {:keystore-password-value (str "keystore-count-" i "-" (random-uuid))}})))
              call-count  (fn []
                            (t2/with-call-count [call-count]
                              (warehouses.util/sensitive-detail-values)
                              (call-count)))
              _           (create! 1)
              ;; a first call can read a cache that the next calls do not read again
              _           (call-count)
              one-count   (call-count)
              _           (create! 3)
              four-count  (call-count)]
          (is (= one-count four-count)))))))

(driver/register! ::normalize-test-driver, :parent #{:h2})

(def ^:private ^:dynamic *normalized-db-ids*
  "An atom with the ids of the Databases that [[driver/normalize-db-details]] of `::normalize-test-driver` gets."
  nil)

(defmethod driver/normalize-db-details ::normalize-test-driver
  [_ database]
  (some-> *normalized-db-ids* (swap! conj (:id database)))
  database)

(deftest sensitive-detail-values-no-after-select-test
  (testing "the values are read without the after-select hook of the Database model, so no driver normalizes, and can
            save, the details of a Database"
    (mt/with-temp [:model/Database {db-id :id} {:engine  ::normalize-test-driver
                                                :details {:password "normalize-password-1"}}]
      (binding [*normalized-db-ids* (atom #{})]
        (testing "a select of the model calls the driver"
          (t2/select-one :model/Database :id db-id)
          (is (contains? @*normalized-db-ids* db-id)))
        (reset! *normalized-db-ids* #{})
        (is (contains? (set (warehouses.util/sensitive-detail-values)) "normalize-password-1"))
        (is (not (contains? @*normalized-db-ids* db-id)))))))

(deftest sensitive-detail-values-inline-secret-test
  (testing "a password secret that the details hold themselves, not by the id of a Secret, is in the values"
    (mt/with-temp [:model/Database {db-id :id} {:engine :secret-test-driver :details {:host "secret.example.com"}}]
      ;; a write of the model moves the value to a Secret row, so the test writes the table
      (t2/update! (t2/table-name :model/Database) :id db-id
                  {:details (json/encode {:host "secret.example.com" :keystore-password-value "inline-keystore-1"})})
      (is (contains? (set (warehouses.util/sensitive-detail-values)) "inline-keystore-1")))))

(deftest sensitive-detail-values-number-test
  (testing "a password stored as a number is in the values as text"
    (mt/with-temp [:model/Database _ {:engine :postgres :details {:host "pg.example.com" :password 987654321}}]
      (is (contains? (set (warehouses.util/sensitive-detail-values)) "987654321")))))

(deftest sensitive-detail-values-unreadable-test
  (testing "a set of details that does not decrypt is left out, and the details of the other Databases are read"
    (mt/with-temp [:model/Database _ {:engine :postgres :details {:password "readable-password-1"}}
                   :model/Database {bad-id :id} {:engine :postgres :details {:password "unreadable-password-1"}}]
      ;; a stored value that no read has cached yet, which the decrypt refuses, as it refuses a value that is not
      ;; encrypted with the key of the instance; the test instance has no key, so the other values are plain JSON
      (let [bad-details (json/encode {:password "unreadable-password-1" :nonce (str (random-uuid))})]
        (t2/update! (t2/table-name :model/Database) :id bad-id {:details bad-details})
        (mt/with-dynamic-fn-redefs [encryption/maybe-decrypt (fn [v & _]
                                                               (if (= bad-details v)
                                                                 (throw (ex-info "Expected an encrypted value" {}))
                                                                 v))]
          (mt/with-log-messages-for-level [messages :warn]
            (let [values (set (warehouses.util/sensitive-detail-values))]
              (is (contains? values "readable-password-1"))
              (is (not (contains? values "unreadable-password-1"))))
            (testing "the read logs no warning, as each doctor tool call reads the rows again"
              (is (empty? (messages))))))))))

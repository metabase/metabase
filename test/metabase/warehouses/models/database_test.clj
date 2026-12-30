(ns ^:mb/driver-tests metabase.warehouses.models.database-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [mb.hawk.assert-exprs.approximately-equal :as =?]
   [metabase.api.common :as api]
   [metabase.driver :as driver]
   [metabase.driver.settings :as driver.settings]
   [metabase.driver.util :as driver.u]
   [metabase.lib.test-util :as lib.tu]
   [metabase.models.interface :as mi]
   [metabase.models.serialization :as serdes]
   [metabase.permissions.core :as perms]
   [metabase.permissions.models.data-permissions :as data-perms]
   [metabase.permissions.models.permissions-group-membership :as perms-group-membership]
   ^{:clj-kondo/ignore [:deprecated-namespace]} [metabase.query-processor.store :as qp.store]
   [metabase.request.core :as request]
   [metabase.secrets.core :as secret]
   [metabase.sync.task.sync-databases :as task.sync-databases]
   [metabase.task.core :as task]
   [metabase.test :as mt]
   [metabase.test.data.interface :as tx]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.quick-task :as quick-task]
   [metabase.warehouses.models.database :as database]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :plugins :test-drivers))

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
        #_{:clj-kondo/ignore [:metabase/prefer-with-dynamic-fn-redefs]}
        (with-redefs [t2/query-one (fn [& args]
                                     (swap! delete-queries into (filter :delete-from args))
                                     (apply original-query-one args))]
          (#'database/delete-database-fields! db-id))
        (is (empty? @delete-queries))))))

#_{:clj-kondo/ignore [:metabase/validate-deftest]}
(deftest ^:parallel delete-database-fields-test
  (testing "Fields, including nested Fields, are deleted when the Database has Fields"
    (mt/with-temp [:model/Database {db-id :id}     {}
                   :model/Table    {table-id :id}  {:db_id db-id}
                   :model/Field    {parent-id :id} {:table_id table-id}
                   :model/Field    _               {:table_id table-id :parent_id parent-id}]
      (t2/with-call-count [call-count]
        ;; This only deletes the test-local Database Fields created above.
        (#'database/delete-database-fields! db-id)
        (is (= 4 (call-count))
            "One existence check, two successful DELETEs, and one terminating DELETE"))
      (is (not (t2/exists? :model/Field :id parent-id)))
      (is (not (t2/exists? :model/Field :table_id table-id))))))

(deftest tasks-test
  (testing "Sync tasks should get scheduled for a newly created Database"
    (mt/with-temp-scheduler!
      (task/init! ::task.sync-databases/SyncDatabases)
      (mt/with-temp [:model/Database {db-id :id}]
        (is (=? {:description         (format "sync-and-analyze Database %d" db-id)
                 :key                 (format "metabase.task.sync-and-analyze.trigger.%d" db-id)
                 :misfire-instruction "DO_NOTHING"
                 :may-fire-again?     true
                 :schedule            (mt/malli=? some?)
                 :final-fire-time     nil
                 :data                {"db-id" db-id}}
                (trigger-for-db db-id)))

        (testing "When deleting a Database, sync tasks should get removed"
          (t2/delete! :model/Database :id db-id)
          (is (= nil
                 (trigger-for-db db-id))))))))

(deftest check-health!-test
  (mt/test-drivers (mt/normal-drivers)
    (with-redefs [quick-task/submit-task! (fn [task] (task))
                  t2/select (fn [model & args]
                              (if (and (= model :model/Database) (nil? args))
                                [(mt/db)]
                                (apply t2/select model args)))]
      (binding [driver.settings/*allow-testing-h2-connections* true]
        (testing "status gauge resets"
          (mt/with-prometheus-system! [_ system]
            (mt/with-temporary-setting-values [db-connection-timeout-ms 30000]
              (database/check-health!)
              (is (== 1.0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy true})))
              (database/check-health!)
              (is (== 1.0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy true}))))))))))

(deftest health-check-database-test
  (mt/test-drivers (mt/normal-drivers)
    (with-redefs [quick-task/submit-task! (fn [task] (task))]
      (binding [driver.settings/*allow-testing-h2-connections* true]
        (testing "successes"
          (mt/with-prometheus-system! [_ system]
            (mt/with-temporary-setting-values [db-connection-timeout-ms 30000]
              (database/health-check-database! (mt/db))
              (is (== 1 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy true})) "healthy")
              (is (== 0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy false :reason "user-input"})) "unhealthy user-input")
              (is (== 0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy false :reason "exception"})) "unhealthy exception"))))

        (testing "skip audit"
          (mt/with-prometheus-system! [_ system]
            (database/health-check-database! (assoc (mt/db) :is_audit true))
            (is (== 0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy true})) "healthy")
            (is (== 0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy false :reason "user-input"})) "unhealthy user-input")
            (is (== 0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy false :reason "exception"})) "unhealthy exception")))

        (testing "skip sample"
          (mt/with-prometheus-system! [_ system]
            (database/health-check-database! (assoc (mt/db) :is_sample true))
            (is (== 0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy true})) "healthy")
            (is (== 0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy false :reason "user-input"})) "unhealthy user-input")
            (is (== 0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy false :reason "exception"})) "unhealthy exception")))

        (testing "failures for timeout"
          (mt/with-prometheus-system! [_ system]
            (mt/with-temporary-setting-values [db-connection-timeout-ms -1] ;; setting to -1 because 0 sometimes flakes
              (database/health-check-database! (mt/db))
              (is (== 0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy true})) "healthy")
              (is (== 0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy false :reason "user-input"})) "unhealthy user-input")
              (is (== 1 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy false :reason "exception"})) "unhealthy exception"))))

        (testing "failures for bad connections"
          (when-let [bad-conn (tx/bad-connection-details driver/*driver*)]
            (mt/with-prometheus-system! [_ system]
              (database/health-check-database! (update (mt/db) :details merge bad-conn))
              (is (== 0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy true})) "healthy")
              (is (or (== 1 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy false :reason "user-input"}))
                      (== 1 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy false :reason "exception"}))) "unhealthy user-input or exception"))))

        (testing "failures for exception"
          (with-redefs [driver/can-connect? (fn [& _args] (throw (Exception. "boom")))]
            (mt/with-prometheus-system! [_ system]
              (database/health-check-database! (mt/db))
              (is (== 0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy true})) "healthy")
              (is (== 0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy false :reason "user-input"})) "unhealthy user-input")
              (is (== 1 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy false :reason "exception"})) "unhealthy exception"))))))))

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

(deftest driver-supports-actions-and-database-enable-actions-test
  (mt/test-drivers #{:sqlite}
    (testing "Updating database-enable-actions to true should fail if the engine doesn't support actions"
      (mt/with-temp [:model/Database database {:engine :sqlite}]
        (is (= false (driver.u/supports? :sqlite :actions database)))
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"The database does not support actions."
             (t2/update! :model/Database :id (:id database) {:settings {:database-enable-actions true}})))))
    (testing "Updating the engine when database-enable-actions is true should fail if the engine doesn't support actions"
      (mt/with-temp [:model/Database database {:engine :h2 :settings {:database-enable-actions true}}]
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"The database does not support actions."
             (t2/update! :model/Database :id (:id database) {:engine :sqlite})))))))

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
                [(:id db) "query"])))))))

(deftest maybe-test-and-migrate-details!-password-test
  (mt/with-driver
   :secret-test-driver
    (mt/with-temp [:model/Database db {:engine "secret-test-driver"
                                       :name "Secret Test"
                                       :details {:keystore-value "secret"
                                                 :password "secret"}}]
      (log/with-no-logs
        (testing "password connects"
          (binding [*secret-can-connect?* (fn [_driver details]
                                            (contains? details :password))]
            (is (= {:keystore-value nil
                    :password "secret"}
                   (database/maybe-test-and-migrate-details! db)))
            (is (= {:password "secret"}
                   (t2/select-one-fn :details :model/Database :id (:id db))))))))))

(deftest maybe-test-and-migrate-details!-keystore-test
  (mt/with-driver
   :secret-test-driver
    (mt/with-temp [:model/Database db {:engine "secret-test-driver"
                                       :name "Secret Test"
                                       :details {:keystore-value "secret"
                                                 :password "secret"}}]
      (log/with-no-logs
        (testing "keystore connects"
          (binding [*secret-can-connect?* (fn [_driver details]
                                            (get details :keystore-id))]
            (is (= {:keystore-id (get-in db [:details :keystore-id])}
                   (database/maybe-test-and-migrate-details! db)))
            (is (= {:keystore-id (get-in db [:details :keystore-id])}
                   (t2/select-one-fn :details :model/Database :id (:id db))))))))))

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
  (mt/with-temp [:model/Database db {:engine "secret-test-driver"
                                     :name "Secret Test"
                                     :details {:keystore-value "secret"}}]
    (let [db-id (:id db)
          secret-id (get-in db [:details :keystore-id])
          expected {:keystore-id secret-id}]
      (is (= expected (t2/select-one-fn (comp json/decode+kw :details) (t2/table-name :model/Database) :id db-id)))
      (is (=? {:value (u/string-to-bytes "secret") :source :uploaded :version 1}
              (secret/latest-for-id secret-id)))

      (t2/update! :model/Database :id db-id {:details {:keystore-path "secret-path"}})
      (is (= expected (t2/select-one-fn (comp json/decode+kw :details) (t2/table-name :model/Database) :id db-id)))
      (is (=? {:value (u/string-to-bytes "secret-path") :source :file-path :version 2}
              (secret/latest-for-id secret-id)))

      (t2/update! :model/Database :id db-id {:details {:keystore-path "ignore-path" :keystore-value "prefer-value"}})
      (is (= expected (t2/select-one-fn (comp json/decode+kw :details) (t2/table-name :model/Database) :id db-id)))
      (is (=? {:value (u/string-to-bytes "prefer-value") :source :uploaded :version 3}
              (secret/latest-for-id secret-id)))

      (t2/update! :model/Database :id db-id {:details {:keystore-options "local"
                                                       :keystore-path "prefer-path"
                                                       :keystore-value "ignore-value"}})
      (is (= expected (t2/select-one-fn (comp json/decode+kw :details) (t2/table-name :model/Database) :id db-id)))
      (is (=? {:value (u/string-to-bytes "prefer-path") :source :file-path :version 4}
              (secret/latest-for-id secret-id)))

      (t2/update! :model/Database :id db-id {:details {:keystore-value nil}})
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
        #_{:clj-kondo/ignore [:redundant-nested-call]}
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
            (mt/with-temp [:model/Database {:keys [id details] :as database} {:engine  :secret-test-driver
                                                                              :name    "Test DB with secrets"
                                                                              :details {:host           "localhost"
                                                                                        :password-value "new-password"}}]
              (testing " and saved db-details looks correct"
                (check-db-fn database {:kind    :password
                                       :source  :uploaded
                                       :version 1
                                       :value   "new-password"})
                (testing " updating the value works as expected"
                  (t2/update! :model/Database :id id {:details (assoc details :password-path "/path/to/my/password-file")})
                  (check-db-fn (t2/select-one :model/Database :id id) {:kind    :password
                                                                       :source  :file-path
                                                                       :version 2
                                                                       :value   "/path/to/my/password-file"}))))
            (testing "Secret instances are deleted from the app DB when the DatabaseInstance is deleted"
              (is (seq @secret-ids) "At least one Secret instance should have been created")
              (doseq [secret-id @secret-ids]
                (testing (format "Secret ID %d should have been deleted after the Database was" secret-id)
                  (is (nil? (t2/select-one :model/Secret :id secret-id))
                      (format "Secret ID %d was not removed from the app DB" secret-id)))))))))))

(deftest user-may-not-update-sample-database-test
  (mt/with-temp [:model/Database {:keys [id] :as _sample-database} {:engine    :h2
                                                                    :is_sample true
                                                                    :name      "Sample Database"
                                                                    :details   {:db "./resources/sample-database.db;USER=GUEST;PASSWORD=guest"}}]
    (testing " updating the engine of a sample database is not allowed"
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"The engine on a sample database cannot be changed."
           (t2/update! :model/Database :id id {:engine :sqlite})))
      (testing "is refused before the details are validated against the new driver"
        (mt/with-dynamic-fn-redefs [driver.u/validate-connection-parameters! (fn [& _]
                                                                               (throw (ex-info "validated" {})))]
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo
               #"The engine on a sample database cannot be changed."
               (t2/update! :model/Database :id id {:engine :postgres}))))))
    (testing " updating other attributes of a sample database is allowed"
      (t2/update! :model/Database :id id {:name "My New Name"})
      (is (= "My New Name" (t2/select-one-fn :name :model/Database :id id))))))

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

;; master also has `overlay-details-are-validated-the-way-they-are-resolved-test` here; this branch predates the
;; `:write_data_details`/`:admin_details` overlay columns, so there is nothing to exercise.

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

(deftest audit-db-is-not-subject-to-the-network-policy-test
  ;; The Audit DB is a clone of the *application* database, not a warehouse an admin pointed somewhere: it carries no
  ;; `:details` and is reached over the app-db connection. Under the policy its empty details read as `localhost` --
  ;; every `:sql-jdbc` client substitutes that -- so validating it refuses the instance's own app db.
  ;;
  ;; This has to hold on update as well as insert, because
  ;; [[metabase-enterprise.audit-app.audit/adjust-audit-db-to-source!]] flips `:engine` to "postgres" on every boot
  ;; that installs analytics, and an `:engine` change is what makes `before-update` validate every details map. A
  ;; refusal there is thrown during init, so Metabase fails to start rather than failing a request.
  (mt/with-temp-env-var-value! [mb-warehouse-allowed-networks "external-only"]
    (testing "the audit db can be created"
      (mt/with-temp [:model/Database db {:is_audit true, :engine :h2, :details {}}]
        (testing "and its engine can be flipped the way installing analytics flips it"
          (is (pos? (t2/update! :model/Database :id (:id db) {:engine "postgres"}))))))
    (testing "an ordinary database with the same empty details is still refused"
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"private or internal network address"
           (t2/insert! :model/Database {:name "not the audit db", :engine :postgres, :details {}}))))
    (testing "`is_audit` is not itself a way past the policy -- serdes import can set it, so the exemption is
             narrowed to the detail-less shape the analytics installer actually writes"
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"private or internal network address"
           (t2/insert! :model/Database {:name       "audit-flavored smuggling"
                                        :is_audit   true
                                        :engine     (u/qualified-name ::host-details-driver)
                                        :details    {:host "127.0.0.1"}}))))))

(deftest preserve-driver-namespaces-test
  (testing "Make sure databases preserve namespaced driver names"
    (mt/with-temp [:model/Database {db-id :id} {:engine (u/qualified-name ::test)}]
      (is (= ::test
             (t2/select-one-fn :engine :model/Database :id db-id))))))

(deftest identity-hash-test
  (testing "Database hashes are composed of the name and engine"
    (mt/with-temp [:model/Database db {:engine :mysql :name "hashmysql"}]
      (is (= (Integer/toHexString (hash ["hashmysql" :mysql]))
             (serdes/identity-hash db)))
      (is (= "b6f1a9e8"
             (serdes/identity-hash db))))))

(deftest ^:parallel serdes-is-sample-not-trusted-test
  (testing "serdes never trusts an archive's :is_sample (SEC-1175): the only real Sample Database is the bundled H2 one,
            which import rejects, so an incoming is_sample is forged. It is dropped from :copy and imported as false."
    (let [spec (serdes/make-spec "Database" nil)]
      (is (not (contains? (set (:copy spec)) :is_sample)))
      (is (false? ((get-in spec [:transform :is_sample :import]) true))))))

(defn- load-database!
  "Imports the serialized Database `entity`."
  [entity]
  (serdes/load-one! entity (serdes/load-find-local [{:model "Database" :id (:name entity)}])))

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
      (let [[{:keys [id details] :as db}] (t2/insert-returning-instances! :model/Database
                                                                          [{:engine :secret-test-driver :name "Imported warehouse"
                                                                            :details {:host "db.example.com" :password-value "saved"}}])
            entity  (serdes/extract-one "Database" {} db)
            import! #(load-database! (assoc entity :details %))
            moved   {:host "new.example.com"}]
        (is (some? (:password-id details)))
        (doseq [edit [moved (assoc moved :password-value secret/protected-password)]]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Re-enter" (import! edit))))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid stored credential"
                              (load-database! (assoc entity :name "Another warehouse"
                                                     :details details))))
        (is (= details (t2/select-one-fn :details :model/Database :id id)))
        (is (= "saved" (secret/value-as-string :secret-test-driver details "password")))
        (import! (assoc moved :password-value "fresh"))
        (is (= (:host moved) (:host (t2/select-one-fn :details :model/Database :id id))))
        (is (= "fresh" (secret/value-as-string :secret-test-driver details "password")))))))

(deftest import-password-by-path-again-test
  (mt/with-driver :secret-test-driver
    (mt/with-model-cleanup [:model/Database :model/Secret]
      (let [file    {:host "db.example.com" :password-options "local" :password-path "/tmp/password"}
            [db]    (t2/insert-returning-instances! :model/Database [{:engine :secret-test-driver :name "Imported warehouse" :details file}])
            entity  (serdes/extract-one "Database" {} db)
            import! #(load-database! (assoc entity :details %))
            stored  #(t2/select-one-fn :details :model/Database :id (:id db))
            before  (stored)]
        (testing "the same file, with a password by path, can be imported again"
          (dotimes [_ 2] (import! file))
          (is (= before (stored))))
        (testing "another host or path needs the password"
          (doseq [edit [{:host "new.example.com"} {:password-path "/tmp/other"}]]
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Re-enter" (import! (merge file edit))))))))))

(deftest import-of-every-kind-of-password-again-test
  (mt/with-model-cleanup [:model/Database :model/Secret]
    (let [file    {:host "db.example.com" :user "u" :password "plain" :ssl true
                   :ssl-key-options "uploaded" :ssl-key-value "data:application/octet-stream;base64,a2V5"
                   :ssl-key-password-options "local" :ssl-key-password-path "/tmp/password"}
          [db]    (t2/insert-returning-instances! :model/Database [{:engine :postgres :name "Imported warehouse" :details file}])
          entity  (serdes/extract-one "Database" {} db)
          import! #(load-database! (assoc entity :details %))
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
                    {:multi-level-schema true} {:schedules.metadata_sync {}}]
              :let [submitted {:details (merge (:details stored) edit)}]]
        (testing edit
          (is (nil? (database/check-connection-edit stored submitted submitted))))))))

(deftest serdes-load-refuses-h2-test
  (testing "serialization import never writes an H2 Database, whether or not the H2 testing flag is set"
    (doseq [allow-h2? [false true]]
      (binding [driver.settings/*allow-testing-h2-connections* allow-h2?]
        (testing (str "*allow-testing-h2-connections* " allow-h2?)
          (mt/with-temp [:model/Database existing {:engine :h2 :name "import-h2-target" :details {:db "mem:import-h2-target"}}]
            (let [payload {:db "file:/tmp/import-h2-poc;LOCK_TIMEOUT=1000 --\\" :cache_size "8192"}]
              (testing "an entity that names H2"
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"h2 is not supported for serialization import"
                                      (serdes/load-one! {:serdes/meta [{:model "Database" :id "import-h2-new"}] :name "import-h2-new" :engine "h2" :details payload} nil))))
              (testing "an entity that leaves out the engine and matches an existing H2 Database by name"
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"h2 is not supported for serialization import"
                                      (serdes/load-one! {:serdes/meta [{:model "Database" :id "import-h2-target"}] :name "import-h2-target" :details payload} existing)))
                (is (= {:db "mem:import-h2-target"}
                       (t2/select-one-fn :details :model/Database :id (:id existing))))))))))))

(deftest assert-sqlite-not-hosted-test
  (testing "serdes import refuses a SQLite Database on a hosted instance (SEC-1175); self-hosted and non-SQLite are fine"
    (mt/with-premium-features #{:hosting}
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"SQLite is not available"
                            (database/assert-sqlite-not-hosted! {:engine :sqlite :name "x" :details {:db "/etc/hosts"}})))
      (is (nil? (database/assert-sqlite-not-hosted! {:engine :postgres :name "x"}))))
    (mt/with-premium-features #{}
      (is (nil? (database/assert-sqlite-not-hosted! {:engine :sqlite :name "x"}))))))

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

;;; ---------------------------------------- visible-filter-clause tests ----------------------------------------

(defn- fetch-visible-db-ids
  "Helper to fetch visible database IDs using visible-filter-clause.
   Handles the :with/:clause return value format."
  [db-ids user-info permission-mapping column-field]
  (let [{:keys [clause]} (mi/visible-filter-clause :model/Database column-field user-info permission-mapping)]
    (t2/select-pks-set :model/Database
                       {:where [:and
                                clause
                                [:in :id db-ids]]})))

(def ^:private default-permission-mapping
  {:perms/view-data :unrestricted
   :perms/create-queries :query-builder})

(deftest visible-filter-clause-superuser-test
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
        (perms/add-user-to-group! (mt/user->id :rasta) pg1)
        (perms/add-user-to-group! (mt/user->id :rasta) pg2)
        (t2/delete! :model/DataPermissions :db_id [:in [db1-id db2-id db3-id]])
        (data-perms/set-database-permission! pg1 db1-id :perms/view-data :unrestricted)
        (data-perms/set-database-permission! pg1 db1-id :perms/create-queries :query-builder)
        (data-perms/set-database-permission! pg2 db2-id :perms/view-data :unrestricted)
        (data-perms/set-database-permission! pg2 db2-id :perms/create-queries :query-builder)
        (data-perms/set-database-permission! pg1 db3-id :perms/view-data :blocked)
        (data-perms/set-database-permission! pg2 db3-id :perms/view-data :blocked)
        (is (= #{db1-id db2-id db3-id}
               (fetch-visible-db-ids [db1-id db2-id db3-id]
                                     {:user-id (mt/user->id :rasta) :is-superuser? true}
                                     default-permission-mapping
                                     :id)))))))

(deftest visible-filter-clause-non-superuser-test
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
        (perms/add-user-to-group! (mt/user->id :rasta) pg1)
        (perms/add-user-to-group! (mt/user->id :rasta) pg2)
        (t2/delete! :model/DataPermissions :db_id [:in [db1-id db2-id db3-id]])
        (data-perms/set-database-permission! pg1 db1-id :perms/view-data :unrestricted)
        (data-perms/set-database-permission! pg1 db1-id :perms/create-queries :query-builder)
        (data-perms/set-database-permission! pg2 db2-id :perms/view-data :unrestricted)
        (data-perms/set-database-permission! pg2 db2-id :perms/create-queries :query-builder)
        (data-perms/set-database-permission! pg1 db3-id :perms/view-data :blocked)
        (data-perms/set-database-permission! pg2 db3-id :perms/view-data :blocked)
        (is (= #{db1-id db2-id}
               (fetch-visible-db-ids [db1-id db2-id db3-id]
                                     {:user-id (mt/user->id :rasta) :is-superuser? false}
                                     default-permission-mapping
                                     :id)))))))

(deftest visible-filter-clause-qualified-column-test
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
        (perms/add-user-to-group! (mt/user->id :rasta) pg1)
        (perms/add-user-to-group! (mt/user->id :rasta) pg2)
        (t2/delete! :model/DataPermissions :db_id [:in [db1-id db2-id db3-id]])
        (data-perms/set-database-permission! pg1 db1-id :perms/view-data :unrestricted)
        (data-perms/set-database-permission! pg1 db1-id :perms/create-queries :query-builder)
        (data-perms/set-database-permission! pg2 db2-id :perms/view-data :unrestricted)
        (data-perms/set-database-permission! pg2 db2-id :perms/create-queries :query-builder)
        (data-perms/set-database-permission! pg1 db3-id :perms/view-data :blocked)
        (data-perms/set-database-permission! pg2 db3-id :perms/view-data :blocked)
        (is (= #{db1-id db2-id}
               (fetch-visible-db-ids [db1-id db2-id db3-id]
                                     {:user-id (mt/user->id :rasta) :is-superuser? false}
                                     default-permission-mapping
                                     :metabase_database.id)))))))

(deftest visible-filter-clause-column-expression-test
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
        (perms/add-user-to-group! (mt/user->id :rasta) pg1)
        (perms/add-user-to-group! (mt/user->id :rasta) pg2)
        (t2/delete! :model/DataPermissions :db_id [:in [db1-id db2-id db3-id]])
        (data-perms/set-database-permission! pg1 db1-id :perms/view-data :unrestricted)
        (data-perms/set-database-permission! pg1 db1-id :perms/create-queries :query-builder)
        (data-perms/set-database-permission! pg2 db2-id :perms/view-data :unrestricted)
        (data-perms/set-database-permission! pg2 db2-id :perms/create-queries :query-builder)
        (data-perms/set-database-permission! pg1 db3-id :perms/view-data :blocked)
        (data-perms/set-database-permission! pg2 db3-id :perms/view-data :blocked)
        (is (= #{db1-id db2-id}
               (fetch-visible-db-ids [db1-id db2-id db3-id]
                                     {:user-id (mt/user->id :rasta) :is-superuser? false}
                                     default-permission-mapping
                                     [:coalesce :id :metabase_database.id])))))))

(deftest visible-filter-clause-view-data-only-test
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
        (perms/add-user-to-group! (mt/user->id :rasta) pg1)
        (perms/add-user-to-group! (mt/user->id :rasta) pg2)
        (t2/delete! :model/DataPermissions :db_id [:in [db1-id db2-id db3-id]])
        (data-perms/set-database-permission! pg1 db1-id :perms/view-data :unrestricted)
        (data-perms/set-database-permission! pg1 db1-id :perms/create-queries :query-builder)
        (data-perms/set-database-permission! pg2 db2-id :perms/view-data :unrestricted)
        (data-perms/set-database-permission! pg2 db2-id :perms/create-queries :query-builder)
        (data-perms/set-database-permission! pg1 db3-id :perms/view-data :blocked)
        (data-perms/set-database-permission! pg2 db3-id :perms/view-data :blocked)
        (is (= #{db1-id db2-id}
               (fetch-visible-db-ids [db1-id db2-id db3-id]
                                     {:user-id (mt/user->id :rasta) :is-superuser? false}
                                     {:perms/view-data :unrestricted
                                      :perms/create-queries :no}
                                     :id)))))))

(deftest visible-filter-clause-blocked-level-test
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
        (perms/add-user-to-group! (mt/user->id :rasta) pg1)
        (perms/add-user-to-group! (mt/user->id :rasta) pg2)
        (t2/delete! :model/DataPermissions :db_id [:in [db1-id db2-id db3-id]])
        (data-perms/set-database-permission! pg1 db1-id :perms/view-data :unrestricted)
        (data-perms/set-database-permission! pg1 db1-id :perms/create-queries :query-builder)
        (data-perms/set-database-permission! pg2 db2-id :perms/view-data :unrestricted)
        (data-perms/set-database-permission! pg2 db2-id :perms/create-queries :query-builder)
        (data-perms/set-database-permission! pg1 db3-id :perms/view-data :blocked)
        (data-perms/set-database-permission! pg2 db3-id :perms/view-data :blocked)
        (is (= #{db1-id db2-id db3-id}
               (fetch-visible-db-ids [db1-id db2-id db3-id]
                                     {:user-id (mt/user->id :rasta) :is-superuser? false}
                                     {:perms/view-data :blocked
                                      :perms/create-queries :no}
                                     :id)))))))

(deftest visible-filter-clause-no-permissions-test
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
        (perms/add-user-to-group! (mt/user->id :rasta) pg1)
        (perms/add-user-to-group! (mt/user->id :rasta) pg2)
        (t2/delete! :model/DataPermissions :db_id [:in [db1-id db2-id db3-id]])
        (data-perms/set-database-permission! pg1 db1-id :perms/view-data :unrestricted)
        (data-perms/set-database-permission! pg1 db1-id :perms/create-queries :query-builder)
        (data-perms/set-database-permission! pg2 db2-id :perms/view-data :unrestricted)
        (data-perms/set-database-permission! pg2 db2-id :perms/create-queries :query-builder)
        (data-perms/set-database-permission! pg1 db3-id :perms/view-data :blocked)
        (data-perms/set-database-permission! pg2 db3-id :perms/view-data :blocked)
        ;; Remove user from groups we added (avoid touching All Users group)
        (perms-group-membership/with-allow-direct-deletion
          (t2/delete! :model/PermissionsGroupMembership
                      :user_id (mt/user->id :rasta)
                      :group_id [:in [(:id pg1) (:id pg2)]]))
        (is (empty? (fetch-visible-db-ids [db1-id db2-id db3-id]
                                          {:user-id (mt/user->id :rasta) :is-superuser? false}
                                          default-permission-mapping
                                          :id)))))))

(deftest visible-filter-clause-table-level-permissions-test
  (testing "Database should be visible when user has access to at least one table"
    (mt/with-no-data-perms-for-all-users!
      (mt/with-temp [:model/Database {db-id :id} {:name "Test Database"}
                     :model/Table {table1-id :id} {:db_id db-id :name "Table1"}
                     :model/Table {table2-id :id} {:db_id db-id :name "Table2"}
                     :model/Table _ {:db_id db-id :name "Table3"}
                     :model/PermissionsGroup pg {}]
        (perms/add-user-to-group! (mt/user->id :rasta) pg)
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
                                             {:user-id (mt/user->id :rasta) :is-superuser? false}
                                             default-permission-mapping
                                             :id)
                       db-id))))))

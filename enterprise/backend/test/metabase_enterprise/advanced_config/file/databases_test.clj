(ns metabase-enterprise.advanced-config.file.databases-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.advanced-config.file :as advanced-config.file]
   [metabase-enterprise.advanced-config.file.databases :as advanced-config.file.databases]
   [metabase.app-db.core :as mdb]
   [metabase.driver :as driver]
   [metabase.driver.connection :as driver.conn]
   [metabase.driver.connection.operator-supplied :as driver.operator-supplied]
   [metabase.driver.settings :as driver.settings]
   [metabase.driver.util :as driver.u]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.sample-data.core :as sample-data]
   [metabase.sync.sync-metadata :as sync-metadata]
   [metabase.test :as mt]
   [metabase.transforms.models.transform :as transform]
   [metabase.util :as u]
   [metabase.util.quick-task :as quick-task]
   [metabase.util.yaml :as yaml]
   [toucan2.core :as t2])
  (:import
   (clojure.lang ExceptionInfo)))

(use-fixtures :each (fn [thunk]
                      (binding [advanced-config.file/*supported-versions* {:min 1, :max 1}
                                driver.settings/*allow-testing-h2-connections* true]
                        (mt/with-premium-features #{:config-text-file}
                          (thunk)))))

(def ^:private test-db-name (u/qualified-name ::test-db))

(deftest init-from-config-file-test
  (mt/with-temporary-setting-values [config-from-file-sync-databases true]
    (let [db-type     (mdb/db-type)
          original-db (mt/with-driver db-type (mt/db))
          config      {:version 1
                       :config  {:databases [{:name    test-db-name
                                              :engine  (name db-type)
                                              :details (:details original-db)}]}}]
      (try
        (testing "Create a Database if it does not already exist"
          (is (= :ok
                 (advanced-config.file/initialize! config)))
          (let [db (t2/select-one :model/Database :name test-db-name)]
            (is (partial= {:engine db-type}
                          db))
            (is (= 1
                   (t2/count :model/Database :name test-db-name)))
            (testing "do not duplicate if Database already exists"
              (is (= :ok
                     (advanced-config.file/initialize! config)))
              (is (= 1
                     (t2/count :model/Database :name test-db-name)))
              (is (partial= {:engine db-type}
                            (t2/select-one :model/Database :name test-db-name))))
            (testing "updates db"
              (is (= :ok
                     (advanced-config.file/initialize!
                      (assoc-in config [:config :databases 0 :description] "foo"))))
              (is (partial= {:description "foo"}
                            (t2/select-one :model/Database :name test-db-name))))
            (testing "does not re-set attached dwh db keys on update"
              (is (= :ok
                     (advanced-config.file/initialize!
                      (update-in config [:config :databases 0] merge
                                 {:is_attached_dwh      true
                                  :uploads_enabled      true
                                  :uploads_schema_name  "db_123"
                                  :uploads_table_prefix "upload_"}))))
              (is (partial= {:is_attached_dwh      true
                             :uploads_enabled      false
                             :uploads_schema_name  nil
                             :uploads_table_prefix nil}
                            (t2/select-one :model/Database :name test-db-name))))))
        (finally
          (t2/delete! :model/Database :name test-db-name))))))

(deftest init-from-config-file-connection-validation-test
  (testing "Validate connection details when creating a Database from a config file, and error if they are invalid"
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"Database cannot be found\."
         (advanced-config.file/initialize!
          {:version 1
           :config  {:databases [{:name    (str test-db-name "-in-memory")
                                  :engine  "h2"
                                  :details {:db "mem:some-in-memory-db"}}]}})))))

(deftest init-attached-dwh-from-config-file-under-external-only-networks-test
  (mt/with-premium-features #{:config-text-file :attached-dwh}
    (mt/with-temp-env-var-value! [mb-warehouse-allowed-networks "external-only"]
      (mt/with-temporary-setting-values [config-from-file-sync-databases false]
        (with-redefs [driver/can-connect? (constantly true)]
          (let [entry->config (fn [entry] {:version 1, :config {:databases [entry]}})]
            (try
              (testing "an attached-DWH entry on a private address is provisioned"
                (is (= :ok
                       (advanced-config.file/initialize!
                        (entry->config {:name            test-db-name
                                        :engine          "postgres"
                                        :is_attached_dwh true
                                        :details         {:host "10.224.7.141", :port 5432, :dbname "dwh"}}))))
                (is (partial= {:is_attached_dwh true}
                              (t2/select-one :model/Database :name test-db-name)))
                (testing "and updated in place on a later boot"
                  (is (= :ok
                         (advanced-config.file/initialize!
                          (entry->config {:name            test-db-name
                                          :engine          "postgres"
                                          :is_attached_dwh true
                                          :details         {:host "10.224.7.142", :port 5432, :dbname "dwh"}}))))
                  (is (partial= {:details {:host "10.224.7.142"}}
                                (t2/select-one :model/Database :name test-db-name)))))
              (finally
                (t2/delete! :model/Database :name test-db-name)))
            (testing "an ordinary entry with the same private address is still refused"
              (is (thrown-with-msg?
                   ExceptionInfo
                   #"private or internal network address"
                   (advanced-config.file/initialize!
                    (entry->config {:name    "not-the-attached-dwh"
                                    :engine  "postgres"
                                    :details {:host "10.224.7.141", :port 5432, :dbname "dwh"}}))))
              (is (nil? (t2/select-one :model/Database :name "not-the-attached-dwh"))))))))))

(deftest init-from-config-file-skips-disallowed-connection-parameters-test
  (mt/with-temporary-setting-values [config-from-file-sync-databases false]
    (with-redefs [driver/can-connect? (constantly true)]
      (let [details   {:host "db.example.com", :port 5432, :dbname "db", :additional-options "socketFactory=a.b.C"}
            entry     (fn [details] {:name test-db-name, :engine "postgres", :details details})
            stored-id #(t2/select-one-pk :model/Database :name test-db-name)]
        (testing "the config file on disk, and the env vars it reads, are not checked against the disallowed parameters"
          (try
            (mt/with-temp-file [filename "disallowed-parameters-config.yml"]
              (spit filename (yaml/generate-string
                              {:version 1
                               :config  {:databases [(entry (assoc details :additional-options
                                                                   "{{env MB_TEST_ADDITIONAL_OPTIONS}}"))]}}))
              (binding [advanced-config.file/*env* (assoc @#'advanced-config.file/*env*
                                                          :mb-config-file-path filename
                                                          :mb-test-additional-options "socketFactory=a.b.C")]
                (is (= :ok (advanced-config.file/boot-initialize!)))))
            (is (partial= {:details {:additional-options "socketFactory=a.b.C"}}
                          (t2/select-one :model/Database :name test-db-name)))
            (testing "nor are the saved details when a connection pool is later built from them"
              (let [lib-db (lib.metadata/database (lib-be/application-database-metadata-provider (stored-id)))]
                (is (true? (driver.operator-supplied/operator-supplied-details?
                            (driver.conn/effective-details lib-db))))))
            (testing "nor when sync or a health check tests a connection with them, outside the config-file load"
              (is (nil? (driver.u/validate-connection-parameters!
                         :postgres (:details (t2/select-one :model/Database :id (stored-id)))))))
            (testing "an admin may add a write/admin overlay, which is checked on its own"
              (t2/update! :model/Database :id (stored-id) {:write_data_details {:user "writer"}})
              (is (thrown-with-msg?
                   ExceptionInfo #"dangerous"
                   (t2/update! :model/Database :id (stored-id) {:write_data_details {:sslfactory "a.b.C"}}))))
            (testing "but once anything else edits the details, they are checked again"
              (t2/update! :model/Database :id (stored-id) {:details (dissoc details :additional-options)})
              (let [lib-db (lib.metadata/database (lib-be/application-database-metadata-provider (stored-id)))]
                (is (false? (driver.operator-supplied/operator-supplied-details?
                             (driver.conn/effective-details lib-db))))))
            (finally
              (some-> (stored-id) vector driver.operator-supplied/unmark-operator-supplied-databases!)
              (t2/delete! :model/Database :name test-db-name))))
        (testing "the same details written by anything else are still refused"
          (is (thrown-with-msg?
               ExceptionInfo #"dangerous"
               (t2/insert! :model/Database (entry details))))
          (is (nil? (stored-id))))))))

(deftest init-from-config-file-stub-test
  (testing "stub databases skip the connection test and never trigger sync"
    (mt/with-temporary-setting-values [config-from-file-sync-databases true]
      (try
        (let [submit-calls (atom 0)]
          (mt/with-dynamic-fn-redefs [quick-task/submit-task! (fn [_] (swap! submit-calls inc))]
            (testing "config entry with :is_stub true and empty :details is accepted"
              (is (= :ok
                     (advanced-config.file/initialize!
                      {:version 1
                       :config  {:databases [{:name    test-db-name
                                              :engine  "h2"
                                              :details {}
                                              :is_stub true}]}}))))
            (testing "row is created with :is_stub true"
              (is (true? (t2/select-one-fn :is_stub :model/Database :name test-db-name))))
            (testing "no sync task is submitted for stubs"
              (is (zero? @submit-calls)))))
        (finally
          (t2/delete! :model/Database :name test-db-name))))))

(deftest init-from-config-file-stub-does-not-clobber-existing-test
  (testing "Stub config entries with the same name as an existing real DB must not overwrite it, whatever their engine.
            This protects round-trip workflows where /config emits stubs for the same instance's other DBs."
    (mt/with-temporary-setting-values [config-from-file-sync-databases false]
      (mt/with-temp [:model/Database existing {:name    test-db-name
                                               :engine  "h2"
                                               :details {:db "real-details"}}]
        (is (= :ok
               (advanced-config.file/initialize!
                {:version 1
                 :config  {:databases [{:name    test-db-name
                                        :engine  "postgres"
                                        :details {}
                                        :is_stub true}]}})))
        (let [reloaded (t2/select-one :model/Database :id (:id existing))]
          (testing "existing :details are preserved"
            (is (= {:db "real-details"} (:details reloaded))))
          (testing "existing :is_stub flag is preserved (still false)"
            (is (false? (:is_stub reloaded)))))))))

(deftest init-from-config-file-connects-existing-stub-test
  (testing "A real config entry named like an existing stub connects that stub in place, whatever its engine"
    (mt/with-temporary-setting-values [config-from-file-sync-databases true]
      (let [db-type      (mdb/db-type)
            details      (:details (mt/with-driver db-type (mt/db)))
            submit-calls (atom 0)]
        (mt/with-temp [:model/Database stub {:name                test-db-name
                                             :engine              (if (= db-type :postgres) "mysql" "postgres")
                                             :details             {}
                                             :is_stub             true
                                             :initial_sync_status "complete"}]
          (mt/with-dynamic-fn-redefs [quick-task/submit-task! (fn [_] (swap! submit-calls inc))]
            (is (= :ok
                   (advanced-config.file/initialize!
                    {:version 1
                     :config  {:databases [{:name    test-db-name
                                            :engine  (name db-type)
                                            :details details}]}}))))
          (is (= 1 (t2/count :model/Database :name test-db-name)))
          (is (=? {:engine              db-type
                   :is_stub             false
                   :initial_sync_status "incomplete"}
                  (t2/select-one :model/Database :id (:id stub))))
          (is (= 1 @submit-calls)))))))

(deftest init-from-config-file-sample-recreates-missing-test
  (testing "An is_sample entry triggers recreation of the Sample Database when one is not present."
    (let [delete-existing! (fn []
                             (when-let [ids (seq (t2/select-pks-vec :model/Database :is_sample true))]
                               (t2/delete! :model/Database :id [:in ids])))
          extract-calls    (atom 0)]
      (delete-existing!)
      (try
        (mt/with-dynamic-fn-redefs [sample-data/extract-and-sync-sample-database!
                                    (fn []
                                      (swap! extract-calls inc)
                                      ;; simulate extract by inserting a sample row
                                      (t2/insert! :model/Database
                                                  {:name "Sample Database" :engine :h2 :details {} :is_sample true}))]
          (is (= :ok
                 (advanced-config.file/initialize!
                  {:version 1
                   :config  {:databases [{:name      "Sample Database"
                                          :engine    "h2"
                                          :details   {}
                                          :is_sample true}]}})))
          (testing "extract-and-sync-sample-database! is invoked exactly once"
            (is (= 1 @extract-calls)))
          (testing "a sample DB row now exists"
            (is (t2/exists? :model/Database :is_sample true))))
        (finally
          (delete-existing!))))))

(deftest init-from-config-file-sample-noop-when-present-test
  (testing "An is_sample entry is a no-op when the Sample Database already exists."
    (let [extract-calls (atom 0)]
      (mt/with-temp [:model/Database _existing {:name      "Sample Database"
                                                :engine    :h2
                                                :details   {:db "preexisting"}
                                                :is_sample true}]
        (mt/with-dynamic-fn-redefs [sample-data/extract-and-sync-sample-database!
                                    (fn [] (swap! extract-calls inc))]
          (is (= :ok
                 (advanced-config.file/initialize!
                  {:version 1
                   :config  {:databases [{:name      "Sample Database"
                                          :engine    "h2"
                                          :details   {}
                                          :is_sample true}]}})))
          (testing "extract-and-sync-sample-database! is NOT invoked"
            (is (zero? @extract-calls)))
          (testing "existing sample row is untouched"
            (is (= {:db "preexisting"}
                   (:details (t2/select-one :model/Database :is_sample true))))))))))

(deftest init-from-config-file-sample-rejects-wrong-name-test
  (testing "An is_sample entry with a name other than the canonical Sample Database name is rejected."
    (is (thrown-with-msg?
         ExceptionInfo
         #"(?i)sample database"
         (advanced-config.file/initialize!
          {:version 1
           :config  {:databases [{:name      "ABC"
                                  :engine    "h2"
                                  :details   {}
                                  :is_sample true}]}})))))

(deftest init-from-config-file-sample-rejects-wrong-engine-test
  (testing "An is_sample entry with an engine other than h2 is rejected."
    (is (thrown-with-msg?
         ExceptionInfo
         #"(?i)sample database"
         (advanced-config.file/initialize!
          {:version 1
           :config  {:databases [{:name      "Sample Database"
                                  :engine    "postgres"
                                  :details   {}
                                  :is_sample true}]}})))))

(deftest sync-test
  (testing "`init-from-config-file!` returns syncs database in a separate thread by default"
    ;; unset setting to test default behavior
    (mt/with-temporary-setting-values [config-from-file-sync-databases nil]
      (try
        (let [sync-future (@#'advanced-config.file.databases/init-from-config-file! {:name    test-db-name
                                                                                     :engine  "h2"
                                                                                     :details (:details (mt/db))})]
          (is (future? sync-future))
          ;; wait for the sync to finish or crash out after 30 seconds
          (u/deref-with-timeout sync-future (u/seconds->ms 30))
          (is (= 1 (t2/count :model/Database :name test-db-name))))
        (finally
          (t2/delete! :model/Database :name test-db-name))))))

(defn- test-cruft-tables! [crufted-table-setting freq message]
  (mt/with-temporary-setting-values [config-from-file-sync-databases nil]
    (try
      (let [sync-future (@#'advanced-config.file.databases/init-from-config-file!
                         {:name    test-db-name
                          :engine  "h2"
                          :details (:details (mt/db))
                          :settings {:auto-cruft-tables crufted-table-setting}})]
        (is (future? sync-future))
        ;; wait for the sync to finish or crash out after 30 seconds
        (u/deref-with-timeout sync-future (u/seconds->ms 30))
        (is (= 1 (t2/count :model/Database :name test-db-name)))
        (let [db (t2/select-one :model/Database :name test-db-name)
              vis-types (t2/select-fn-vec :data_layer :model/Table :db_id (u/the-id db))]
          (is (= freq (frequencies vis-types))
              message)))
      (finally
        (t2/delete! :model/Database :name test-db-name)))))

(deftest sync-cruft-tables-test
  (testing "tables marked crufty should be marked as such in the database"
    (test-cruft-tables! []           {:internal 8}          "No tables marked crufty")
    (test-cruft-tables! ["^venues$"] {:hidden 1 :internal 7} "VENUES table is marked crufty")
    (test-cruft-tables! ["."]        {:hidden 8}            "All tables marked crufty")))

(deftest cruft-hidden-tables-test
  (mt/with-temporary-setting-values [config-from-file-sync-databases nil]
    (try
      (let [sync-future (@#'advanced-config.file.databases/init-from-config-file!
                         {:name    test-db-name
                          :engine  "h2"
                          :details (:details (mt/db))})]
        (is (future? sync-future))
        ;; wait for the sync to finish or crash out after 30 seconds
        (u/deref-with-timeout sync-future (u/seconds->ms 30))
        (is (= 1 (t2/count :model/Database :name test-db-name)))
        (let [db (t2/select-one :model/Database :name test-db-name)
              _hide_tables-> (t2/update! :model/Table :db_id (u/the-id db) {:data_layer :hidden})
              vis-types (t2/select-fn-vec :data_layer :model/Table :db_id (u/the-id db))]
          ;; Now, all the tables are hidden, so do another sync with empty auto-cruft-tables setting
          ;; and make sure they are still hidden:
          (is (= {:hidden 8} (frequencies vis-types)))
          (sync-metadata/sync-db-metadata! (:id db))
          (testing "Hidden tables stay hidden"
            (let [vis-types (t2/select-fn-vec :data_layer :model/Table :db_id (u/the-id db))]
              (is (= {:hidden 8} (frequencies vis-types)))))))
      (finally
        (t2/delete! :model/Database :name test-db-name)))))

(defn- test-cruft-columns! [crufted-field-setting freq message]
  (mt/with-temporary-setting-values [config-from-file-sync-databases nil]
    (try
      (let [sync-future (@#'advanced-config.file.databases/init-from-config-file!
                         {:name    test-db-name
                          :engine  "h2"
                          :details (:details (mt/db))
                          :settings {:auto-cruft-columns crufted-field-setting}})]
        (is (future? sync-future))
        ;; wait for the sync to finish or crash out after 30 seconds
        (u/deref-with-timeout sync-future (u/seconds->ms 30))
        (sync-metadata/sync-db-metadata! (:id (t2/select-one :model/Database :name test-db-name)))
        (is (= 1 (t2/count :model/Database :name test-db-name)))
        (let [db (t2/select-one :model/Database :name test-db-name)
              tables (t2/select :model/Table :db_id (u/the-id db))
              fields (t2/select :model/Field :table_id [:in (map :id tables)])]
          (is (= freq (frequencies (map :visibility_type fields)))
              message)))
      (finally
        (t2/delete! :model/Database :name test-db-name)))))

(deftest sync-cruft-columns-test
  (testing "columns (aka fields) marked crufty should be marked as such in the database"
    (test-cruft-columns! [] {:normal 52} "No fields marked crufty")
    (test-cruft-columns! ["id"] {:normal 38, :details-only 14}  "All id fields marked crufty")))

(deftest disable-sync-test
  (testing "We should be able to disable sync for new Databases by specifying a Setting in the config file"
    ;; make sure we're actually testing something if it was already set to false locally.
    (mt/with-temporary-setting-values [config-from-file-sync-databases true]
      (try
        (is (= :ok (advanced-config.file/initialize!
                    {:version 1
                     :config {:settings {:config-from-file-sync-databases false}}})))
        (let [sync-future (@#'advanced-config.file.databases/init-from-config-file! {:name    test-db-name
                                                                                     :engine  "h2"
                                                                                     :details (:details (mt/db))})]
          (is (nil? sync-future))
          (let [db (t2/select-one :model/Database :name test-db-name)]
            (is (partial= {:engine :h2}
                          db))
            (is (= 1 (t2/count :model/Database :name test-db-name)))
            (testing "Database should NOT have been synced"
              (is (zero? (t2/count :model/Table :db_id (u/the-id db)))))))
        (finally
          (t2/delete! :model/Database :name test-db-name))))))

(deftest delete-test
  (testing "We should be able to delete Databases from the config file if we pass the confirmation string"
    (mt/with-temp [:model/Database _ {:name   test-db-name
                                      :engine "h2"}]
      (try
        (is (= :ok
               (advanced-config.file/initialize!
                {:version 1
                 :config  {:settings  {:config-from-file-sync-databases false}
                           :databases [{:name    test-db-name
                                        :engine  "h2"
                                        :details {}
                                        :delete  (format "DELETE_WITH_DEPENDENTS:%s" test-db-name)}]}})))
        (is (not (t2/exists? :model/Database :name test-db-name)))
        (finally
          (t2/delete! :model/Database :name test-db-name)))))
  (testing "We should not delete Databases from the config file if the confirmation string mismatches"
    (mt/with-temp [:model/Database _ {:name   test-db-name
                                      :engine "h2"}]
      (try
        (is (thrown-with-msg?
             ExceptionInfo
             (re-pattern (format "To delete database \"%s\" set `delete` to \"DELETE_WITH_DEPENDENTS:%s\"" test-db-name test-db-name))
             (advanced-config.file/initialize!
              {:version 1
               :config  {:settings  {:config-from-file-sync-databases false}
                         :databases [{:name    test-db-name
                                      :engine  "h2"
                                      :details {}
                                      :delete  "DELETE_WITH_DEPENDENTS:copy-paste-mistake"}]}})))
        (is (t2/exists? :model/Database :name test-db-name))
        (finally
          (t2/delete! :model/Database :name test-db-name))))))

(deftest delete-database-with-transforms-test
  (testing "Deleting a Database from the config file deletes the Transforms that read from it through their delete function (#71657)"
    (mt/with-temp [:model/Database  {db-id :id}        {:name   test-db-name
                                                        :engine "h2"}
                   :model/Transform {transform-id :id} {:source {:type  :query
                                                                 :query (lib/native-query
                                                                         (lib-be/application-database-metadata-provider db-id)
                                                                         "SELECT 1")}}]
      (let [deleted  (atom nil)
            original (mt/original-fn #'transform/delete-transforms!)]
        (mt/with-dynamic-fn-redefs [transform/delete-transforms! (fn [ids]
                                                                   (reset! deleted ids)
                                                                   (original ids))]
          (is (= :ok
                 (advanced-config.file/initialize!
                  {:version 1
                   :config  {:settings  {:config-from-file-sync-databases false}
                             :databases [{:name    test-db-name
                                          :engine  "h2"
                                          :details {}
                                          :delete  (format "DELETE_WITH_DEPENDENTS:%s" test-db-name)}]}}))))
        (is (not (t2/exists? :model/Database :id db-id)))
        (is (= [transform-id] @deleted))
        (is (not (t2/exists? :model/Transform :id transform-id)))))))

(ns metabase-enterprise.remote-sync.settings-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [metabase-enterprise.remote-sync.settings :as remote-sync.settings]
   [metabase.driver.util :as driver.u]
   [metabase.settings.core :as setting]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(deftest old-env-vars-set-git-sync-settings-test
  (testing "the git-sync-* settings take their values from the env vars of their old remote-sync-* names, and
           git-sync-enabled follows the URL"
    (mt/with-premium-features #{:remote-sync}
      (mt/with-temp-env-var-value! [mb-remote-sync-url                 "https://example.com/repo.git"
                                    mb-remote-sync-token               "github_pat_example"
                                    mb-remote-sync-branch              "develop"
                                    mb-remote-sync-type                "read-write"
                                    mb-remote-sync-branch-read-only    "true"
                                    mb-remote-sync-auto-import         "true"
                                    mb-remote-sync-auto-import-rate    "7"
                                    mb-remote-sync-task-time-limit-ms  "1000"
                                    mb-remote-sync-git-timeout-seconds "9"
                                    mb-remote-sync-transforms          "true"]
        (let [expected {:git-sync-enabled            true
                        :git-sync-url                "https://example.com/repo.git"
                        :git-sync-token              "github_pat_example"
                        :git-sync-branch             "develop"
                        :git-sync-type               :read-write
                        :git-sync-branch-read-only   true
                        :git-sync-auto-import        true
                        :git-sync-auto-import-rate   7
                        :git-sync-task-time-limit-ms 1000
                        :git-sync-timeout-seconds    9
                        :git-sync-transforms         true}]
          (is (= expected (into {} (map (juxt identity setting/get)) (keys expected)))))))))

(deftest setting-api-accepts-remote-sync-names-test
  (mt/with-premium-features #{:remote-sync}
    (mt/with-temporary-setting-values [git-sync-branch nil]
      (testing "PUT /api/setting/:key under a remote-sync-* name sets the git-sync-* setting"
        (mt/user-http-request :crowberto :put 204 "setting/remote-sync-branch" {:value "via-old-name"})
        (is (= "via-old-name" (setting/get :git-sync-branch))))
      (testing "GET /api/setting/:key under a remote-sync-* name reads the git-sync-* setting"
        (is (= "via-old-name" (mt/user-http-request :crowberto :get 200 "setting/remote-sync-branch"))))
      (testing "PUT /api/setting with both names keeps the git-sync-* value"
        (mt/user-http-request :crowberto :put 204 "setting" {:git-sync-branch "current" :remote-sync-branch "old"})
        (is (= "current" (setting/get :git-sync-branch)))))))

(deftest git-sync-mark-official-not-exported-test
  (testing "git-sync-mark-official is left out of a SerDes export of the settings"
    (mt/with-premium-features #{:remote-sync}
      (mt/with-current-user (mt/user->id :crowberto)
        (mt/with-temporary-setting-values [git-sync-mark-official false
                                           site-name              "Test Site"]
          (let [exported (set (map :key (setting/exportable-settings)))]
            (testing "premise: the export holds a setting that is exported"
              (is (contains? exported :site-name)))
            (is (not (contains? exported :git-sync-mark-official)))))))))

(deftest git-sync-mark-official-requires-remote-sync-feature-test
  (testing "git-sync-mark-official can be set only with the remote-sync feature"
    (mt/with-temporary-setting-values [git-sync-mark-official nil]
      (mt/with-premium-features #{:remote-sync}
        (setting/set! :git-sync-mark-official false)
        (is (false? (setting/get :git-sync-mark-official))))
      (mt/with-premium-features #{}
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"feature :remote-sync is not available"
                              (setting/set! :git-sync-mark-official true)))))))

(deftest table-remapping-settings-requirements-test
  (let [put!     (fn [status database-id]
                   (mt/user-http-request :crowberto :put status (str "database/" database-id)
                                         {:settings
                                          {:database-transform-table-remapping-enabled true
                                           :database-transform-table-remapping-schema  "mb__isolation__dev"}}))
        stored   (fn [database-id]
                   (select-keys (t2/select-one-fn :settings :model/Database :id database-id)
                                [:database-transform-table-remapping-enabled
                                 :database-transform-table-remapping-schema]))
        enabled? (fn [database-id]
                   (-> (mt/user-http-request :crowberto :get 200 (format "database/%d/settings-available" database-id))
                       :settings :database-transform-table-remapping-enabled :enabled))]
    (mt/with-temp [:model/Database {with-schemas :id}    {:engine :postgres}
                   :model/Database {without-schemas :id} {:engine :mysql}]
      (testing "with the remote-sync feature, a database with schemas takes the settings"
        (mt/with-premium-features #{:remote-sync}
          (is (true? (enabled? with-schemas)))
          (put! 200 with-schemas)
          (is (= {:database-transform-table-remapping-enabled true
                  :database-transform-table-remapping-schema  "mb__isolation__dev"}
                 (stored with-schemas)))))
      (testing "a database without schemas refuses them"
        (mt/with-premium-features #{:remote-sync}
          (is (false? (enabled? without-schemas)))
          (put! 400 without-schemas)
          (is (= {} (stored without-schemas)))))
      (testing "without the remote-sync feature, a database refuses them"
        (mt/with-premium-features #{}
          (t2/update! :model/Database :id with-schemas {:settings {}})
          (is (not (enabled? with-schemas)))
          (put! 400 with-schemas)
          (is (= {} (stored with-schemas))))))))

(deftest table-remapping-schema-name-test
  (let [put!   (fn [status database-id schema]
                 (mt/user-http-request :crowberto :put status (str "database/" database-id)
                                       {:settings {:database-transform-table-remapping-schema schema}}))
        schema (fn [database-id]
                 (setting/with-database (t2/select-one :model/Database :id database-id)
                   (remote-sync.settings/database-transform-table-remapping-schema)))]
    (mt/with-premium-features #{:remote-sync}
      (mt/with-temp [:model/Database {database-id :id} {:engine :postgres}]
        (testing "the default is the prefix that sync leaves out"
          (is (= driver.u/isolation-schema-prefix (schema database-id)))
          (is (str/ends-with? driver.u/isolation-schema-prefix "__")))
        (testing "a name with the prefix is stored"
          (put! 200 database-id "mb__isolation__dev_1")
          (is (= "mb__isolation__dev_1" (schema database-id))))
        (testing "another name is refused, and the stored one stays"
          (doseq [bad ["public" "mb__isolation_dev" "mb__isolation__a-b" "mb__isolation__a.b" " mb__isolation__"]]
            (testing bad
              (put! 400 database-id bad)
              (is (= "mb__isolation__dev_1" (schema database-id))))))
        (testing "a name of 63 characters is stored, and a longer one is refused"
          (let [longest (apply str driver.u/isolation-schema-prefix (repeat 48 "a"))]
            (put! 200 database-id longest)
            (put! 400 database-id (str longest "a"))
            (is (= longest (schema database-id)))))
        (testing "a stored name that breaks the rule fails the read"
          (t2/update! :model/Database :id database-id
                      {:settings {:database-transform-table-remapping-schema "public"}})
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"must start with mb__isolation__"
                                (schema database-id))))))))

(defn- put-table-remapping-schema!
  "Writes only the schema setting of table remapping to the Database, and returns the name it stores then."
  [status database-id schema]
  (mt/user-http-request :crowberto :put status (str "database/" database-id)
                        {:settings {:database-transform-table-remapping-schema schema}})
  (:database-transform-table-remapping-schema (t2/select-one-fn :settings :model/Database :id database-id)))

(deftest table-remapping-schema-requires-remote-sync-feature-test
  (mt/with-temp [:model/Database {database-id :id} {:engine :postgres}]
    (testing "without the remote-sync feature, a write of the schema setting alone is refused"
      (mt/with-premium-features #{}
        (is (nil? (put-table-remapping-schema! 400 database-id "mb__isolation__dev")))))
    (testing "with the feature, the same write is stored"
      (mt/with-premium-features #{:remote-sync}
        (is (= "mb__isolation__dev"
               (put-table-remapping-schema! 200 database-id "mb__isolation__dev")))))))

(deftest table-remapping-schema-requires-schemas-test
  (mt/with-premium-features #{:remote-sync}
    (mt/with-temp [:model/Database {without-schemas :id} {:engine :mysql}
                   :model/Database {with-schemas :id}    {:engine :postgres}]
      (testing "a database without schemas refuses a write of the schema setting alone"
        (is (nil? (put-table-remapping-schema! 400 without-schemas "mb__isolation__dev"))))
      (testing "a database with schemas stores the same write"
        (is (= "mb__isolation__dev"
               (put-table-remapping-schema! 200 with-schemas "mb__isolation__dev")))))))

(deftest table-remapping-enabled-default-test
  (testing "table remapping is off for a database that never stored the setting"
    (mt/with-premium-features #{:remote-sync}
      (mt/with-temp [:model/Database database {:engine :postgres}]
        (is (false? (setting/with-database database
                      (remote-sync.settings/database-transform-table-remapping-enabled))))))))

(deftest table-remapping-schema-name-ascii-test
  (mt/with-premium-features #{:remote-sync}
    (doseq [[what schema] {"a name with a letter outside ASCII is refused" "mb__isolation__caf\u00e9"
                           "a name with a space at its end is refused"     "mb__isolation__dev "}]
      (mt/with-temp [:model/Database {database-id :id} {:engine :postgres}]
        (testing what
          (is (nil? (put-table-remapping-schema! 400 database-id schema))))))))

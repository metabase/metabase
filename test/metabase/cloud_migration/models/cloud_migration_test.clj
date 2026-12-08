(ns metabase.cloud-migration.models.cloud-migration-test
  (:require
   [clj-http.fake :as http-fake]
   [clojure.test :refer :all]
   [clojurewerkz.quartzite.scheduler :as qs]
   [metabase.cloud-migration.db :as cloud-migration.db]
   [metabase.cloud-migration.models.cloud-migration :as cloud-migration]
   [metabase.cloud-migration.settings :as cloud-migration.settings]
   [metabase.cmd.dump-to-h2 :as dump-to-h2]
   [metabase.config.core :as config]
   [metabase.task.bootstrap :as task.bootstrap]
   [metabase.task.core :as task]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :test-users))

(use-fixtures :each (fn [thunk]
                      (mt/discard-setting-changes [read-only-mode]
                        (thunk))))

(defmacro mock-external-calls!
  "Mock external calls around a `body` that starts one migration, and wait until the API's future has called the
  mocked `migrate!`, so that the real one never runs after the redefinitions end."
  [& body]
  `(let [migrate-called# (promise)]
     (with-redefs [cloud-migration/get-store-migration (constantly {:external_id 1 :upload_url "https://up.loady"})
                   cloud-migration/migrate!            (fn [migration#] (deliver migrate-called# migration#))]
       (u/prog1 (do ~@body)
         (is (not= ::timeout (deref migrate-called# 10000 ::timeout))
             "the API's future calls the mocked migrate! before the redefinitions end")))))

(defn- start-migration!
  "Starts a cloud migration through the API, with external calls mocked, after ending the ones other tests left
  unfinished, since the API refuses to start one while another is ongoing."
  []
  (t2/update! :model/CloudMigration {:state [:not-in cloud-migration/terminal-states]} {:state :cancelled})
  (mock-external-calls! (mt/user-http-request :crowberto :post 200 "cloud-migration")))

(defn- fake-upload-route-handler
  [migration]
  {(:upload_url migration)
   (fn [{:keys [body request-method]}]
     ;; slurp it to progress the upload
     (slurp body)
     (is (= :put
            request-method))
     {:status 200})
   (cloud-migration/migration-url (:external_id migration) "/uploaded")
   (constantly {:status 201})})

(deftest cluster?-test
  (is (boolean? (cloud-migration/cluster?))))

(deftest abs-progress-test
  (is (= 51 (cloud-migration/abs-progress 0 51 99)))
  (is (= 75 (cloud-migration/abs-progress 50 51 99)))
  (is (= 99 (cloud-migration/abs-progress 100 51 99))))

(deftest migrate!-test
  (let [migration         (mock-external-calls! (mt/user-http-request :crowberto :post 200 "cloud-migration"))
        progress-calls    (atom {:setup  []
                                 :dump   []
                                 :upload []
                                 :done   []})
        orig-set-progress (mt/original-fn #'cloud-migration/set-progress)]
    ;; The redefs below are read on the test thread before the scheduler stops/starts;
    ;; if a future change dispatches `cluster?` or `set-progress` through a quartz worker
    ;; (which doesn't inherit `*local-redefs*`), revert that site to `with-redefs` per
    ;; the docstring of `with-dynamic-fn-redefs`.
    (mt/with-dynamic-fn-redefs [cloud-migration/cluster?     (constantly false)
                                cloud-migration/set-progress (fn [id state n]
                                                               (swap! progress-calls update state conj n)
                                                               (orig-set-progress id state n))]
      (http-fake/with-fake-routes-in-isolation (fake-upload-route-handler migration)
        (testing "works"
          (try
            (#'cloud-migration/migrate! migration)
            (finally
              (task/stop-scheduler!)))
          (is (-> @progress-calls :upload count (> 3))
              "several progress calls during upload")
          (is (->> @progress-calls :upload (every? #(and (<= 50 %) (< % 100))))
              "progress calls are between 50 (inclusive) and 100 (exclusive)")
          (is (= {:setup [1] :dump [20] :done [100]}
                 (dissoc @progress-calls :upload))
              "one progress call during other stages"))))))

(deftest migrate!-test-managed-scheduler
  (let [migration         (mock-external-calls! (mt/user-http-request :crowberto :post 200 "cloud-migration"))]
    (mt/with-dynamic-fn-redefs [cloud-migration/cluster?     (constantly false)]
      (http-fake/with-fake-routes-in-isolation (fake-upload-route-handler migration)
        (testing "works when quartz scheduler is running"
          (task/start-scheduler!)
          (try
            (let [ex (try
                       (#'cloud-migration/migrate! migration)
                       nil
                       (catch Throwable e
                         e))]
              (is (nil? ex)))
            (finally
              (task/stop-scheduler!))))))))

(deftest migrate!-test-2
  (testing "exits early on terminal state"
    (let [migration (mock-external-calls! (mt/user-http-request :crowberto :post 200 "cloud-migration"))]
      (mt/user-http-request :crowberto :put 200 "cloud-migration/cancel")
      (try
        (#'cloud-migration/migrate! migration)
        (finally
          (task/stop-scheduler!)))
      (is (< (:progress (t2/select-one :model/CloudMigration :id (:id migration))) 100))
      (is (not (cloud-migration.settings/read-only-mode))))))

(defn- scheduler-started? []
  (boolean (some-> (task/scheduler) qs/started?)))

(deftest migrate!-restarts-scheduler-when-interrupted-test
  (let [orig-set-progress (mt/original-fn #'cloud-migration/set-progress)]
    (testing "a migration cancelled after the scheduler stopped restarts it"
      (let [migration (start-migration!)]
        (mt/with-dynamic-fn-redefs [cloud-migration/cluster?     (constantly false)
                                    cloud-migration/set-progress (fn [id state n]
                                                                   (when (= state :dump)
                                                                     (cloud-migration.db/cancel-cloud-migrations-not-in-states!
                                                                      cloud-migration/terminal-states))
                                                                   (orig-set-progress id state n))]
          (task/start-scheduler!)
          (try
            (#'cloud-migration/migrate! migration)
            (is (= :cancelled (t2/select-one-fn :state :model/CloudMigration :id (:id migration))))
            (is (scheduler-started?))
            (finally
              (task/stop-scheduler!))))))
    (testing "a failed migration restarts the scheduler"
      (let [migration (start-migration!)]
        (mt/with-dynamic-fn-redefs [cloud-migration/cluster? (constantly false)]
          (http-fake/with-fake-routes-in-isolation {(:upload_url migration) (constantly {:status 500})}
            (task/start-scheduler!)
            (try
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Error performing migration"
                                    (#'cloud-migration/migrate! migration)))
              (is (= :error (t2/select-one-fn :state :model/CloudMigration :id (:id migration))))
              (is (scheduler-started?))
              (finally
                (task/stop-scheduler!)))))))))

(deftest migrate!-scheduler-restart-failure-test
  (testing "a cloud migration whose scheduler restart fails is marked as an error and retries the restart once"
    (let [migration     (start-migration!)
          restart-calls (atom 0)]
      (mt/with-dynamic-fn-redefs [cloud-migration/cluster?                    (constantly false)
                                  dump-to-h2/dump-to-h2!                      (fn [path & _] (spit path "dump"))
                                  task.bootstrap/set-jdbc-backend-properties! (fn [_db-type]
                                                                                (swap! restart-calls inc)
                                                                                (throw (ex-info "restart failed" {})))]
        (http-fake/with-fake-routes-in-isolation (fake-upload-route-handler migration)
          (try
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Error performing migration"
                                  (#'cloud-migration/migrate! migration)))
            (is (= :error (t2/select-one-fn :state :model/CloudMigration :id (:id migration))))
            (is (= 2 @restart-calls))
            (finally
              (task/stop-scheduler!))))))))

(deftest migrate!-cancelled-during-dump-test
  (testing "a cloud migration cancelled during the h2 dump stays cancelled"
    (let [migration (start-migration!)]
      (mt/with-dynamic-fn-redefs [cloud-migration/cluster? (constantly false)
                                  dump-to-h2/dump-to-h2!   (fn [& _]
                                                             (mt/user-http-request :crowberto :put 200 "cloud-migration/cancel"))]
        (try
          (#'cloud-migration/migrate! migration)
          (is (= :cancelled (t2/select-one-fn :state :model/CloudMigration :id (:id migration))))
          (finally
            (task/stop-scheduler!)))))))

(deftest read-only-login-test
  (mt/with-temporary-setting-values [read-only-mode true]
    (cloud-migration.settings/read-only-mode! true)
    (mt/client :post 200 "session" (mt/user->credentials :rasta))))

(deftest ^:synchronized store-url-test
  (testing "When not dev"
    (testing "get production store"
      (with-redefs [config/is-dev? false]
        (is (= "https://store.metabase.com" (#'cloud-migration.settings/store-url-default)))))
    (testing "Can force it with :mb-store-use-staging"
      (with-redefs [config/is-dev? false
                    config/config-bool (fn [k] (when (= k :mb-store-use-staging) true))]
        (is (= "https://store.staging.metabase.com" (#'cloud-migration.settings/store-url-default))))))
  (testing "When dev"
    (with-redefs [config/is-dev? true]
      (testing "uses staging url"
        (is (= "https://store.staging.metabase.com" (#'cloud-migration.settings/store-url-default))))
      (testing "But can force to prod"
        (mt/with-dynamic-fn-redefs [config/config-bool (fn [k] (when (= k :mb-store-use-staging) false))]
          (is (= "https://store.metabase.com" (#'cloud-migration.settings/store-url-default)))))))
  (testing "with custom url is set"
    (mt/with-dynamic-fn-redefs [config/config-str (fn [k] (when (= k :mb-store-url) "https://custom.store.com"))]
      (testing "in dev is honored"
        (with-redefs [config/is-dev? true]
          (is (= "https://custom.store.com" (#'cloud-migration.settings/store-url-default)))))
      (testing "not in dev is not honored"
        (with-redefs [config/is-dev? false]
          (is (= "https://store.metabase.com" (#'cloud-migration.settings/store-url-default))))))))

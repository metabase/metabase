(ns metabase.sync.api.notify-test
  (:require
   [clj-http.client :as http]
   [clojure.test :refer :all]
   [metabase.api.response :as api.response]
   [metabase.api.routes.common :as api.routes.common]
   [metabase.sync.core :as sync]
   [metabase.sync.sync-metadata]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.http-client :as client]))

(use-fixtures :once (fixtures/initialize :db :web-server))

(deftest authentication-test
  (testing "POST /api/notify/db/:id"
    (testing "endpoint requires MB_API_KEY set"
      (mt/with-temporary-setting-values [api-key nil]
        (is (= (-> @#'api.routes.common/key-not-set-response :body str)
               (client/client :post 403 "notify/db/100")))))
    (testing "endpoint requires authentication"
      (mt/with-temporary-setting-values [api-key "test-api-key"] ;; set in :test but not in :dev
        (is (= (get api.response/response-forbidden :body)
               (client/client :post 403 "notify/db/100")))))))

(def api-headers {:headers {"x-metabase-apikey" "test-api-key"
                            "content-type"      "application/json"}})

(deftest not-found-test
  (mt/with-temporary-setting-values [api-key "test-api-key"]
    (testing "POST /api/notify/db/:id"
      (testing "database must exist or we get a 404"
        (is (= {:status 404
                :body   "Not found."}
               (try (http/post (client/build-url (format "notify/db/%d" Integer/MAX_VALUE) {})
                               (merge {:accept :json} api-headers))
                    (catch clojure.lang.ExceptionInfo e
                      (select-keys (ex-data e) [:status :body]))))))
      (testing "table ID must exist or we get a 404"
        (is (= {:status 404
                :body   "Not found."}
               (try (http/post (client/build-url (format "notify/db/%d" (mt/id)) {})
                               (merge {:accept       :json
                                       :content-type :json
                                       :form-params  {:table_id Integer/MAX_VALUE}}
                                      api-headers))
                    (catch clojure.lang.ExceptionInfo e
                      (select-keys (ex-data e) [:status :body]))))))
      (testing "table name must exist or we get a 404"
        (is (= {:status 404
                :body   "Not found."}
               (try (http/post (client/build-url (format "notify/db/%d" (mt/id)) {})
                               (merge {:accept       :json
                                       :content-type :json
                                       :form-params  {:table_name "IncorrectToucanFact"}}
                                      api-headers))
                    (catch clojure.lang.ExceptionInfo e
                      (select-keys (ex-data e) [:status :body])))))))))

(deftest synchronous-flag-test
  (testing "POST /api/notify/db/:id withholds the response until the sync finishes when :synchronous? is true"
    (let [sync-started (promise)
          release-sync (promise)
          ;; realize the test database before the redef is installed — creating it runs a sync of its
          ;; own, which would otherwise block on `release-sync`
          db-id        (mt/id)]
      (mt/with-dynamic-fn-redefs [sync/sync-database! (fn [_db]
                                                        (deliver sync-started true)
                                                        (deref release-sync 10000 :timed-out))]
        (mt/with-temporary-setting-values [api-key "test-api-key"]
          (let [response (future (mt/client :post 200 (format "notify/db/%d" db-id)
                                            {:request-options api-headers}
                                            {:synchronous? true}))]
            (is (true? (deref sync-started 10000 nil))
                "the sync should have been triggered")
            ;; The whole effect of `:synchronous?` is `(cond-> (future ...) synchronous? deref)`, so a
            ;; synchronous request cannot answer while the sync is still running. Were the flag dropped
            ;; from the request body, the response would arrive well inside this window. Waiting on a
            ;; timeout rather than `realized?` keeps this from racing the HTTP round-trip.
            (is (= :still-syncing (deref response 1000 :still-syncing)))
            (deliver release-sync true)
            (is (= {:success true} (deref response 10000 nil)))))))))

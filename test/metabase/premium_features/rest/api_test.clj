(ns metabase.premium-features.rest.api-test
  (:require
   [clj-http.client :as http]
   [clj-http.cookies :as cookies]
   [clojure.test :refer :all]
   [metabase.config.core :as config]
   [metabase.global-system.mutable-component :as mc]
   [metabase.premium-features.core :as premium-features]
   [metabase.premium-features.test-util :as premium-features.tu]
   [metabase.premium-features.token-check :as token-check]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.test :as mt]
   [metabase.util.json :as json]
   [metabase.util.retry :as retry])
  (:import
   (clojure.lang ExceptionInfo)))

(set! *warn-on-reflection* true)

(def fake-token-status
  {:valid    true
   :status   "fake"
   :features ["test" "fixture"]
   :trial    false})

(deftest get-token-status-test
  (testing "GET /api/premium-features/token/status"
    (testing "returns correctly"
      (mt/with-dynamic-fn-redefs [premium-features/token-status (constantly fake-token-status)]
        (is (= fake-token-status
               (mt/user-http-request :crowberto :get 200 "premium-features/token/status")))))
    (testing "requires superusers"
      (is (= "You don't have permissions to do that."
             (mt/user-http-request :rasta :get 403 "premium-features/token/status"))))
    (testing "returns 404 if no token is set"
      (mt/with-dynamic-fn-redefs [premium-features/token-status (constantly nil)]
        (is (= "Not found."
               (mt/user-http-request :crowberto :get 404 "premium-features/token/status")))))))

(deftest post-token-refresh-test
  (testing "POST /api/premium-features/token/refresh"
    (testing "refreshes and returns the fresh token status"
      (let [refreshed? (atom false)]
        (mt/with-dynamic-fn-redefs [premium-features/premium-embedding-token (constantly nil)
                                    token-check/refresh-now!                (fn []
                                                                              (reset! refreshed? true)
                                                                              fake-token-status)]
          (is (=? (dissoc fake-token-status :trial)
                  (mt/user-http-request :crowberto :post 200 "premium-features/token/refresh")))
          (is (true? @refreshed?))))))
  (testing "requires superusers"
    (is (= "You don't have permissions to do that."
           (mt/user-http-request :rasta :post 403 "premium-features/token/refresh"))))
  (testing "returns 404 if no token is set"
    (mt/with-dynamic-fn-redefs [token-check/refresh-now!                (constantly nil)
                                premium-features/premium-embedding-token (constantly nil)]
      (is (= "Not found."
             (mt/user-http-request :crowberto :post 404 "premium-features/token/refresh"))))))

(deftest worktree-refuses-token-refresh-test
  (testing "a worktree other than the default one can't refresh the token status, which every worktree shares"
    (when config/ee-available?
      (worktree.tu/with-worktree [worktree-id]
        (let [refreshed? (atom false)]
          (mt/with-dynamic-fn-redefs [premium-features/premium-embedding-token (constantly nil)
                                      token-check/refresh-now!                (fn []
                                                                                (reset! refreshed? true)
                                                                                fake-token-status)]
            (is (= "This can only be done in the default worktree."
                   (mt/user-http-request :crowberto :post 400 "premium-features/token/refresh"
                                         (worktree.tu/worktree-request-options worktree-id))))
            (is (false? @refreshed?))))))))

;; The mock HTTP client handles each request on the test's own thread, so a binding of fresh state isolates a test, and
;; brings a fresh circuit breaker that a failure in one test cannot trip for the next.
(defmacro ^:private with-fresh-token-state
  [& body]
  `(mc/with-bindings {(token-check/state-handle) (token-check/initial-state)}
     ~@body))

(deftest post-token-refresh-returns-fresh-status-test
  (testing "POST /api/premium-features/token/refresh fetches from the store and returns what it said"
    (let [status (atom {:valid true :status "ok" :features ["sandboxes"]})]
      (with-fresh-token-state
        (mt/with-temp-env-var-value! [mb-premium-embedding-token nil]
          (mt/with-temporary-raw-setting-values [premium-embedding-token (premium-features.tu/random-token)]
            (mt/with-dynamic-fn-redefs [token-check/http-fetch (fn [& _] {:status 200 :body (json/encode @status)})]
              (is (=? {:valid true :features ["sandboxes"]}
                      (mt/user-http-request :crowberto :post 200 "premium-features/token/refresh")))
              (reset! status {:valid true :status "ok" :features ["sandboxes" "audit-app"]})
              (is (=? {:valid true :features ["sandboxes" "audit-app"]}
                      (mt/user-http-request :crowberto :post 200 "premium-features/token/refresh")))
              (is (= #{"sandboxes" "audit-app"} (token-check/*token-features*))))))))))

(deftest post-token-refresh-reports-a-failed-check-test
  (testing "POST /api/premium-features/token/refresh reports a failed store call, while feature checks keep the held status"
    (let [fail? (atom false)]
      (with-fresh-token-state
        (mt/with-temp-env-var-value! [mb-premium-embedding-token nil]
          (mt/with-temporary-raw-setting-values [premium-embedding-token (premium-features.tu/random-token)]
            (mt/with-dynamic-fn-redefs [token-check/http-fetch (fn [& _]
                                                                 (if @fail?
                                                                   (throw (ex-info "network failure!" {}))
                                                                   {:status 200
                                                                    :body   (json/encode {:valid    true
                                                                                          :status   "ok"
                                                                                          :features ["sandboxes"]})}))]
              (is (=? {:valid true :features ["sandboxes"]}
                      (mt/user-http-request :crowberto :post 200 "premium-features/token/refresh")))
              (reset! fail? true)
              (binding [retry/*test-time-config-hook* #(assoc % :initial-interval-millis 1 :max-interval-millis 2)]
                (is (= {:valid         false
                        :canonical?    false
                        :status        "Unable to validate token"
                        :error-details "network failure!"}
                       (mt/user-http-request :crowberto :post 200 "premium-features/token/refresh"))))
              (is (premium-features/has-feature? :sandboxes))
              (is (=? {:valid true :features ["sandboxes"]} (premium-features/token-status))))))))))

(deftest post-token-refresh-invalidates-llm-proxy-cache-test
  (testing "POST /api/premium-features/token/refresh invalidates the AI service token cache when explicitly configured"
    (let [token "SOME_RANDOM_TOKEN"]
      (mt/with-premium-features #{:metabase-ai-managed}
        (mt/with-temp-env-var-value! [mb-premium-embedding-token nil]
          (mt/with-temporary-raw-setting-values [premium-embedding-token token]
            (mt/with-temporary-setting-values [llm-proxy-base-url  "https://proxy.example.com/llm/"
                                               ai-service-base-url "https://ai-service.example.com/"]
              (let [request* (atom nil)]
                (mt/with-dynamic-fn-redefs [token-check/refresh-now! (constantly fake-token-status)
                                            http/post                     (fn [url request-options]
                                                                            (reset! request* [url request-options])
                                                                            {:status 200})]
                  (mt/user-http-request :crowberto :post 200 "premium-features/token/refresh")
                  (let [[url opts] @request*]
                    (is (= (str "https://ai-service.example.com/v1/invalidate-token-cache/" token) url))
                    (is (false? (:throw-exceptions opts))))))))))))
  (testing "POST /api/premium-features/token/refresh does not invalidate the AI service cache when it is not configured"
    (mt/with-dynamic-fn-redefs [token-check/refresh-now!                (constantly fake-token-status)
                                premium-features/premium-embedding-token (constantly "proxy-token")
                                http/post                                (fn [& _]
                                                                           (throw (ex-info "should not be called" {})))]
      (is (=? (dissoc fake-token-status :trial)
              (mt/user-http-request :crowberto :post 200 "premium-features/token/refresh"))))))

(deftest token-refresh-sets-premium-features-cookie-test
  (testing "POST /api/premium-features/token/refresh sets the premium-features-last-updated cookie"
    ;; user-real-request hits a real Jetty server; handler thread doesn't inherit *local-redefs*.
    #_{:clj-kondo/ignore [:metabase/prefer-with-dynamic-fn-redefs]}
    (with-redefs [token-check/refresh-now!                (constantly fake-token-status)
                  premium-features/premium-embedding-token (constantly nil)]
      (let [cs (cookies/cookie-store)]
        (mt/user-real-request :crowberto :post 200 "premium-features/token/refresh"
                              {:request-options {:cookie-store cs}})
        (let [pf-cookie (get (cookies/get-cookies cs) "metabase.PREMIUM_FEATURES_LAST_UPDATED")]
          (is (some? pf-cookie) "No premium-features-last-updated cookie set"))))))

(deftest token-cache-invalidation-carries-the-llm-network-policy-test
  (testing (str "the invalidation URL carries the instance token in its path, and ai-service-base-url is a stored "
                "setting a superuser can write through the generic settings API, so the request is held to the "
                "LLM network policy like any other")
    (let [token    "SOME_RANDOM_TOKEN"
          request* (atom nil)
          refresh! (fn []
                     (reset! request* nil)
                     (mt/user-http-request :crowberto :post 200 "premium-features/token/refresh")
                     (second @request*))]
      (mt/with-premium-features #{:metabase-ai-managed}
        (mt/with-temp-env-var-value! [mb-premium-embedding-token nil]
          (mt/with-temporary-raw-setting-values [premium-embedding-token token]
            (mt/with-dynamic-fn-redefs [token-check/refresh-now! (constantly fake-token-status)
                                        http/post (fn [url opts] (reset! request* [url opts]) {:status 200})]
              (testing "a stored base URL gets no more than llm-allowed-networks allows"
                (mt/with-temporary-setting-values [ai-service-base-url "http://10.0.0.1/"]
                  (let [opts (refresh!)]
                    (testing "no redirect can carry the token off to a host of the responder's choosing"
                      (is (= :none (:redirect-strategy opts))))
                    (is (thrown-with-msg?
                         ExceptionInfo #"non-permitted"
                         (.resolve ^org.apache.http.conn.DnsResolver (:dns-resolver opts) "10.0.0.1"))))))
              (testing "a base URL the environment supplies is deployment configuration and reaches its own cluster"
                (mt/with-temp-env-var-value! [mb-ai-service-base-url "http://10.0.0.1/"]
                  (let [opts (refresh!)]
                    (is (= 1 (alength ^"[Ljava.net.InetAddress;"
                              (.resolve ^org.apache.http.conn.DnsResolver (:dns-resolver opts) "10.0.0.1"))))))))))))))

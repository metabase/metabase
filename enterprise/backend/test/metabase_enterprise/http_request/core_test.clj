(ns metabase-enterprise.http-request.core-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.http-actions.test-util :refer [thrown]]
   [metabase-enterprise.http-request.core :as http-request]
   [metabase.test :as mt]
   [metabase.util.json :as json]))

(set! *warn-on-reflection* true)

(def ^:private request
  {:method  "GET"
   :url     "https://api.example.com/deals/{{params.id}}"
   :headers {"Authorization" "Bearer {{secrets.token}}"}})

(def ^:private secrets
  {"token" {:value "s3cr3t" :allowed_hosts ["https://api.example.com"]}})

(def ^:private ctx
  {:params {"id" 7} :secrets {"token" "s3cr3t"}})

(deftest prepare-test
  (testing "renders the request and checks its secrets, with the request's timeout or 10 s"
    (is (=? {:rendered   {:url "https://api.example.com/deals/7" :headers {"Authorization" "Bearer s3cr3t"}}
             :identity   nil
             :claims     nil
             :secrets    secrets
             :timeout-ms 10000}
            (http-request/prepare request ctx {:secrets secrets})))
    (is (= 2500 (:timeout-ms (http-request/prepare (assoc request :timeout_ms 2500) ctx {:secrets secrets})))))
  (testing "a test run's trace keeps the rendered request and the values to mask when a secret's origin refuses it"
    (let [trace (volatile! nil)]
      (is (=? {:error-code "not-configured"}
              (thrown #(http-request/prepare request ctx {:secrets (assoc-in secrets ["token" :allowed_hosts]
                                                                             ["https://other.example.com"])
                                                          :trace   trace}))))
      (is (=? {:rendered {:url "https://api.example.com/deals/7"} :mask-values ["s3cr3t"]} @trace))))
  (testing "signs the identity for the rendered method and URL when the request says so"
    (let [signed (atom nil)
          trace  (volatile! nil)]
      (mt/with-dynamic-fn-redefs [http-request/sign-identity (fn [identity-request]
                                                               (reset! signed identity-request)
                                                               {:token "jwt" :claims {"sub" "1"}})]
        (is (=? {:identity "jwt" :claims {"sub" "1"}}
                (http-request/prepare (assoc request :sign_identity true)
                                      ctx
                                      {:secrets    secrets
                                       :user       {:id 1 :email "a@example.com" :groups []}
                                       :app        "crm"
                                       :action     "action-eid"
                                       :request-id "req-1"
                                       :trace      trace}))))
      (is (= {:user       {:id 1 :email "a@example.com" :groups []}
              :app        "crm"
              :action     "action-eid"
              :request-id "req-1"
              :method     :get
              :url        "https://api.example.com/deals/7"}
             @signed))
      (testing "and the trace masks the token too"
        (is (=? {:identity "jwt"} @trace))
        (is (= #{"s3cr3t" "jwt"} (set (:mask-values @trace))))))))

(defn- response [status body & {:as more}]
  (merge {:status     status
          :headers    {"Content-Type" "application/json"}
          :body-bytes (.getBytes ^String (json/encode body) "UTF-8")
          :truncated? false}
         more))

(deftest call!-test
  (let [prepared (http-request/prepare request ctx {:secrets secrets})
        sent     (atom nil)
        call!    (fn [answer opts]
                   (mt/with-dynamic-fn-redefs [http-request/send! (fn [rendered send-opts]
                                                                    (reset! sent [rendered send-opts])
                                                                    answer)]
                     (http-request/call! (assoc prepared :identity "jwt") {:result {:name :string}} opts)))]
    (testing "sends the prepared request with its secrets, identity and timeout, and maps the response"
      (let [trace (volatile! nil)]
        (is (= {:name "Acme"} (call! (response 200 {:name "Acme" :secret "s3cr3t"}) {:trace trace})))
        (is (= [(:rendered prepared) {:timeout-ms 10000 :secrets secrets :identity-header "jwt"}] @sent))
        (testing "the trace gets the raw response"
          (is (=? {:response {:status 200}} @trace)))))
    (testing "a response that says when to retry calls on-retry-after with the seconds, and the error is thrown"
      (let [waits (atom [])]
        (is (=? {:status-code 429 :error-code "too-many-requests" :retry-after 120}
                (thrown #(call! (response 429 {} :headers {"Retry-After" "120"})
                                {:on-retry-after (partial swap! waits conj)}))))
        (is (= [120] @waits))
        (is (=? {:error-code "upstream-rejected"} (thrown #(call! (response 400 {}) {:on-retry-after (partial swap! waits conj)}))))
        (is (= [120] @waits))))))

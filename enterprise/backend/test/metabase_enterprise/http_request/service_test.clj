(ns metabase-enterprise.http-request.service-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.http-request.service :as service]))

(def ^:private linear
  {:secrets   [{:name "linear_api_key" :description "A personal API key" :allowed_hosts ["https://api.linear.app"]}]
   :variables [{:name "linear_api_url" :description "The API root" :default "https://api.linear.app"}]
   :request   {:url           "{{variables.linear_api_url}}/graphql"
               :headers       {:Authorization "{{secrets.linear_api_key}}"}
               :timeout_ms    10000
               :sign_identity false}
   :response  {:success_status [200]
               :error_message  "errors[0].message"}})

(defn- problem-paths [service]
  (set (map first (service/service-problems service))))

(deftest ^:parallel service-problems-test
  (testing "a service with its secrets, variables, request and response has no problems"
    (is (= [] (vec (service/service-problems linear)))))
  (testing "a service sends no parameters, which only its actions have"
    (is (= #{[:request :headers :X-Deal]}
           (problem-paths (assoc-in linear [:request :headers :X-Deal] "{{params.deal_id}}")))))
  (testing "the URL of a service has no query or fragment: its actions add them"
    (is (= #{[:request :url]} (problem-paths (assoc-in linear [:request :url] "https://a.example/x?v=1"))))
    (is (= #{[:request :url]} (problem-paths (assoc-in linear [:request :url] "https://a.example/x#top")))))
  (testing "the scheme and host of the URL are literal or come from a variable"
    (is (= #{[:request :url]} (problem-paths (assoc-in linear [:request :url] "https://{{secrets.linear_api_key}}/x")))))
  (testing "two headers whose names differ only in case, each named"
    (is (= #{[:request :headers :Authorization] [:request :headers :authorization]}
           (problem-paths (assoc-in linear [:request :headers :authorization] "{{secrets.linear_api_key}}")))))
  (testing "the same name twice in a list, ignoring case"
    (is (= #{[:secrets]} (problem-paths (update linear :secrets conj {:name "LINEAR_API_KEY"}))))
    (is (= #{[:variables]} (problem-paths (update linear :variables conj {:name "linear_api_url"})))))
  (testing "a service that caches can't send an idempotency key, which means its calls write"
    (is (= #{[:response :cache]}
           (problem-paths (-> linear
                              (assoc-in [:response :cache] {:ttl_seconds 300})
                              (assoc-in [:request :headers :X-Key] "{{request.id}}")))))
    (is (= [] (vec (service/service-problems (assoc-in linear [:response :cache] {:ttl_seconds 300}))))))
  (testing "what the schema refuses"
    (is (= #{[:request :method]} (problem-paths (assoc-in linear [:request :method] "GET"))))
    (is (= #{[:request]} (problem-paths (dissoc linear :request))))))

(deftest ^:parallel names-test
  (testing "the names a service lists or its request uses"
    (is (= {:secrets #{"linear_api_key" "linear_other_key"} :variables #{"linear_api_url" "linear_region"}}
           (service/names (-> linear
                              (update :secrets conj {:name "linear_other_key"})
                              (assoc-in [:request :headers :X-Region] "{{variables.linear_region}}")))))))

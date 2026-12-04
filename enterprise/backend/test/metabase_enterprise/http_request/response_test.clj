(ns metabase-enterprise.http-request.response-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.http-request.response :as response]
   [metabase.util.json :as json])
  (:import
   (clojure.lang ExceptionInfo)))

(set! *warn-on-reflection* true)

(defn- resp
  [status body & {:as more}]
  (merge {:status status
          :headers {"Content-Type" "application/json"}
          :body-bytes (.getBytes ^String (if (string? body) body (json/encode body)) "UTF-8")}
         more))

(defn- failure [spec response secrets]
  (try (response/map-response spec response secrets)
       (catch ExceptionInfo e
         (assoc (ex-data e) :message (ex-message e)))))

(deftest ^:parallel success-projection-test
  (is (= {:result {:request_id "x" :status "ok"}}
         (response/map-response {:result {:request_id {:path "id"} :status {:type :enum}}}
                                (resp 200 "{\"id\":\"x\",\"status\":\"ok\",\"secret\":1}")
                                [])))
  (testing "string keys, and a bare type"
    (is (= {:result {:status "ok" :first "a"}}
           (response/map-response {"result" {"status" "string" "first" {"path" "items[0]" "type" "string"}}}
                                  (resp 200 {:status "ok" :items ["a"]})
                                  []))))
  (testing "missing fields are left out, no result gives {}"
    (is (= {:result {}} (response/map-response {:result {:a :string}} (resp 200 {:b 1}) [])))
    (is (= {:result {}} (response/map-response {} (resp 204 "") [])))))

(deftest ^:parallel success-status-list-test
  (is (= {:status-code 400 :error-code "upstream-rejected" :upstream-status 202
          :message "The request failed with status 202"}
         (failure {:success_status [200 201]} (resp 202 {}) [])))
  (is (= {:result {}} (response/map-response {:success_status [200 202]} (resp 202 {}) []))))

(deftest ^:parallel error-message-path-test
  (is (= {:status-code 400 :error-code "upstream-rejected" :upstream-status 422 :message "m"}
         (failure {:error_message "error.message"} (resp 422 {:error {:message "m"}}) []))))

(deftest ^:parallel text-fallback-test
  (is (= "bad thing"
         (:message (failure {} (resp 400 "bad thing" :headers {"content-type" "text/plain; charset=utf-8"}) []))))
  (is (= "The request failed with status 400"
         (:message (failure {} (resp 400 (apply str (repeat 501 "x")) :headers {"Content-Type" "text/plain"}) [])))))

(deftest ^:parallel server-error-test
  (is (= {:status-code 502 :error-code "upstream-unavailable" :upstream-status 503
          :message "The request failed with status 503"}
         (failure {} (resp 503 "") []))))

(deftest ^:parallel not-json-with-result-test
  (is (= {:status-code 502 :error-code "upstream-invalid-response" :upstream-status 200
          :message "The request failed with status 200"}
         (failure {:result {:a :string}} (resp 200 "<html>" :headers {"Content-Type" "text/html"}) []))))

(deftest ^:parallel truncated-test
  (is (= {:status-code 502 :error-code "upstream-response-too-large" :upstream-status 200
          :message "The request failed with status 200"}
         (failure {} (resp 200 "{}" :truncated? true) []))))

(deftest ^:parallel message-capped-and-masked-test
  (let [m (:message (failure {:error_message "message"}
                             (resp 400 {:message (str "tok=s3cr3t+/x\u0000\n " (apply str (repeat 2000 "y")))})
                             ["s3cr3t+/x"]))]
    (is (str/starts-with? m "tok=*** "))
    (is (not (str/includes? m "s3cr3t")))
    (is (= 1000 (count m)))
    (is (not (re-find #"\p{Cntrl}" m))))
  (testing "result values are masked"
    (is (= {:result {:a "***"}}
           (response/map-response {:result {:a :string}} (resp 200 {:a "s3cr3t"}) ["s3cr3t"])))))

(deftest ^:parallel secret-with-control-characters-test
  (let [secret "line1\nline2\tend"]
    (testing "echoed raw in a JSON error message"
      (let [m (:message (failure {:error_message "message"}
                                 (resp 400 {:message (str "got " secret " done")})
                                 [secret]))]
        (is (= "got *** done" m))))
    (testing "echoed raw in a text body"
      (let [m (:message (failure {}
                                 (resp 400 (str "got " secret " done") :headers {"Content-Type" "text/plain"})
                                 [secret]))]
        (is (= "got *** done" m))))))

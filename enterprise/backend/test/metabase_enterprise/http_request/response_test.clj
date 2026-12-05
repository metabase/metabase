(ns metabase-enterprise.http-request.response-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.http-request.response :as response]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [ring.util.time :as ring.time])
  (:import
   (clojure.lang ExceptionInfo)
   (java.util Date)))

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
  (testing "missing and null fields are left out, no result gives {}"
    (is (= {:result {}} (response/map-response {:result {:a :string}} (resp 200 {:b 1}) [])))
    (is (= {:result {}} (response/map-response {:result {:a :string}} (resp 200 {:a nil}) [])))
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

(defn- http-date
  "The HTTP date `seconds` from now."
  [seconds]
  (ring.time/format-date (Date. (long (u/wallclock-ms-in (* 1000 seconds))))))

(deftest ^:parallel retry-after-test
  (let [retry-after #(:retry-after (failure {} (resp %1 {} :headers {"Retry-After" %2}) []))]
    (testing "an upstream 429 says to slow down, with the seconds to wait"
      (is (= {:status-code 429 :error-code "too-many-requests" :upstream-status 429 :retry-after 120
              :message "slow down"}
             (failure {:error_message "error"} (resp 429 {:error "slow down"} :headers {"retry-after" "120"}) []))))
    (testing "delta-seconds or an HTTP date, from 1 to 300 s, so the answer never says to retry at once"
      (is (= 1 (retry-after 429 "0")))
      (is (= 300 (retry-after 429 "86400")))
      (is (= 300 (retry-after 429 "99999999999999999999999")))
      (is (<= 119 (retry-after 429 (http-date 120)) 120))
      (is (= 300 (retry-after 429 (http-date 86400))))
      (is (= 1 (retry-after 429 (http-date -60))))
      (is (= 1 (retry-after 503 "0"))))
    (testing "a 429 without a valid header waits 30 s"
      (is (= 30 (:retry-after (failure {} (resp 429 {}) []))))
      (is (= 30 (retry-after 429 "soon")))
      (is (= 30 (retry-after 429 "-5"))))
    (testing "a 503 keeps its 502 and carries the header's seconds, but only when it sends a valid one"
      (is (= {:status-code 502 :error-code "upstream-unavailable" :upstream-status 503 :retry-after 2
              :message "The request failed with status 503"}
             (failure {} (resp 503 "" :headers {"Retry-After" "2"}) [])))
      (is (= 300 (retry-after 503 (http-date 86400))))
      (is (not (contains? (failure {} (resp 503 "") []) :retry-after)))
      (is (not (contains? (failure {} (resp 503 "" :headers {"Retry-After" "soon"}) []) :retry-after))))
    (testing "no other status carries it"
      (is (not (contains? (failure {} (resp 500 "" :headers {"Retry-After" "2"}) []) :retry-after)))
      (is (not (contains? (failure {} (resp 400 "" :headers {"Retry-After" "2"}) []) :retry-after))))))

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

(deftest ^:parallel failure-when-bare-test
  (let [spec {:error_message "errors[0].message" :failure_when [{:path "errors"}]}]
    (is (= {:status-code 400 :error-code "upstream-rejected" :upstream-status 200 :message "m"
            :failure-condition {:index 0 :path "errors"}}
           (failure spec (resp 200 {:errors [{:message "m"}]}) [])))
    (testing "an empty value, or none, doesn't match"
      (doseq [v [[] nil false "" {}]]
        (testing (pr-str v)
          (is (= {:result {}} (response/map-response spec (resp 200 {:errors v}) [])))))
      (is (= {:result {}} (response/map-response spec (resp 200 {:data {}}) []))))
    (testing "0 is a value"
      (is (=? {:error-code "upstream-rejected" :failure-condition {:index 0}}
              (failure spec (resp 200 {:errors 0}) [])))))
  (testing "the first condition that matches is named, with the path as written"
    (is (=? {:failure-condition {:index 1 :path "data['x.y']"}}
            (failure {:failure_when [{:path "errors"} {:path "data['x.y']"}]} (resp 200 {:data {"x.y" 1}}) []))))
  (testing "string keys"
    (is (=? {:failure-condition {:index 0 :path "errors"}}
            (failure {"failure_when" [{"path" "errors"}]} (resp 200 {:errors ["e"]}) []))))
  (testing "an empty list has no conditions"
    (is (= {:result {}} (response/map-response {:failure_when []} (resp 200 {:errors ["e"]}) [])))))

(deftest ^:parallel failure-when-equals-test
  (let [spec {:error_message "error" :failure_when [{:path "ok" :equals false}]}]
    (is (= {:status-code 400 :error-code "upstream-rejected" :upstream-status 200 :message "channel_not_found"
            :failure-condition {:index 0 :path "ok"}}
           (failure spec (resp 200 {:ok false :error "channel_not_found"}) [])))
    (testing "the message is masked"
      (is (= "bad ***" (:message (failure spec (resp 200 {:ok false :error "bad s3cr3t"}) ["s3cr3t"])))))
    (testing "another value, or none, doesn't match"
      (doseq [body [{:ok true} {} {:ok "false"} {:ok nil}]]
        (testing (pr-str body)
          (is (= {:result {}} (response/map-response spec (resp 200 body) [])))))))
  (testing "values compare as JSON: a stored object's keywordized keys as strings, numbers by value"
    (is (=? {:failure-condition {:index 0 :path "a"}}
            (failure {:failure_when [{:path "a" :equals {:b 1}}]} (resp 200 "{\"a\":{\"b\":1}}") [])))
    (is (=? {:failure-condition {:index 0 :path "n"}}
            (failure {:failure_when [{:path "n" :equals 1}]} (resp 200 "{\"n\":1.0}") [])))
    (is (=? {:failure-condition {:index 0 :path "a"}}
            (failure {:failure_when [{:path "a" :equals [1 {:b "x"}]}]} (resp 200 "{\"a\":[1.0,{\"b\":\"x\"}]}") [])))
    (is (= {:result {}}
           (response/map-response {:failure_when [{:path "n" :equals 1}]} (resp 200 "{\"n\":\"1\"}") [])))))

(deftest ^:parallel failure-when-equals-out-of-range-number-test
  (testing "a number beyond the range of a double, which decodes as an infinite one, equals no finite number, so the
            call succeeds"
    (doseq [body ["{\"n\":1e400}" "{\"n\":-1e400}" "{\"n\":[1e400]}"]]
      (testing body
        (is (= {:result {}}
               (response/map-response {:failure_when [{:path "n" :equals 1}]} (resp 200 body) [])))))))

(deftest ^:parallel failure-when-absent-test
  (let [spec {:failure_when [{:path "data" :absent true}]}]
    (doseq [body [{} {:data nil}]]
      (testing (pr-str body)
        (is (=? {:status-code 400 :error-code "upstream-rejected" :upstream-status 200
                 :failure-condition {:index 0 :path "data"}}
                (failure spec (resp 200 body) [])))))
    (is (= {:result {}} (response/map-response spec (resp 200 {:data {}}) []))))
  (is (=? {:failure-condition {:index 0 :path "data.projects"}}
          (failure {:failure_when [{:path "data.projects" :absent true}]} (resp 200 {:data {:projects nil}}) []))))

(deftest ^:parallel failure-when-default-message-test
  (let [spec {:failure_when [{:path "ok" :equals false}]}]
    (testing "a match with no error_message, in a JSON body"
      (is (= "The service reported an error."
             (:message (failure spec (resp 200 {:ok false}) [])))))
    (testing "a short text body still comes first"
      (is (= "{\"ok\":false}"
             (:message (failure spec (resp 200 "{\"ok\":false}" :headers {"Content-Type" "text/plain"}) [])))))))

(deftest ^:parallel failure-when-success-only-test
  (testing "a status that isn't a success is the plain rejection, which no condition names"
    (is (= {:status-code 400 :error-code "upstream-rejected" :upstream-status 422 :message "invalid_auth"}
           (failure {:error_message "error" :failure_when [{:path "ok" :equals false}]}
                    (resp 422 {:ok false :error "invalid_auth"})
                    [])))))

(deftest ^:parallel failure-when-body-test
  (let [spec {:failure_when [{:path "data" :absent true}]}]
    (testing "conditions read the body without result fields"
      (is (=? {:failure-condition {:index 0}} (failure spec (resp 200 {}) []))))
    (testing "a body that isn't JSON matches nothing"
      (is (= {:result {}} (response/map-response spec (resp 204 "") [])))
      (is (= {:result {}}
             (response/map-response spec (resp 200 "<html>" :headers {"Content-Type" "text/html"}) []))))
    (testing "with result fields it is still an invalid response"
      (is (= {:status-code 502 :error-code "upstream-invalid-response" :upstream-status 200
              :message "The request failed with status 200"}
             (failure (assoc spec :result {:a :string})
                      (resp 200 "<html>" :headers {"Content-Type" "text/html"})
                      []))))))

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

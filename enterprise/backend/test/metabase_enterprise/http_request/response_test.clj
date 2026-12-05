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

(defn- outcome
  "The result of [[response/map-response]], or the ex-data and `:message` of what it throws."
  [spec response secrets]
  (try (response/map-response spec response secrets)
       (catch ExceptionInfo e
         (assoc (ex-data e) :message (ex-message e)))))

(defn- rejected
  "The ex-data and message of a 400 `upstream-rejected` for `status`, with `more`."
  [status message & {:as more}]
  (merge {:status-code 400 :error-code "upstream-rejected" :upstream-status status :message message} more))

(def ^:private html {"Content-Type" "text/html"})

(def ^:private map-response-cases
  "`[description spec response secrets expected]`, `expected` being the result, or the ex-data plus `:message`, of
  [[response/map-response]]; compared with `=?` when `expected` is wrapped in `(list '=? x)`."
  [;; projection
   ["only declared fields, by path or by name"
    {:result {:request_id {:path "id"} :status {:type :enum}}} (resp 200 "{\"id\":\"x\",\"status\":\"ok\",\"secret\":1}") []
    {:result {:request_id "x" :status "ok"}}]
   ["a bare type, and a path into a list"
    {:result {:status :string :first {:path "items[0]" :type :string}}} (resp 200 {:status "ok" :items ["a"]}) []
    {:result {:status "ok" :first "a"}}]
   ["a missing field is left out"      {:result {:a :string}} (resp 200 {:b 1})   [] {:result {}}]
   ["a null field is left out"         {:result {:a :string}} (resp 200 {:a nil}) [] {:result {}}]
   ["no result gives {}"               {}                     (resp 204 "")       [] {:result {}}]
   ["result values are masked"         {:result {:a :string}} (resp 200 {:a "s3cr3t"}) ["s3cr3t"] {:result {:a "***"}}]
   ;; success statuses
   ["a status off the success list is rejected" {:success_status [200 201]} (resp 202 {}) []
    (rejected 202 "The request failed with status 202")]
   ["a status on it succeeds"                   {:success_status [200 202]} (resp 202 {}) [] {:result {}}]
   ;; failures and their messages
   ["the message at error_message" {:error_message "error.message"} (resp 422 {:error {:message "m"}}) []
    (rejected 422 "m")]
   ["a short text body"            {} (resp 400 "bad thing" :headers {"content-type" "text/plain; charset=utf-8"}) []
    (rejected 400 "bad thing")]
   ["a text body over 500 characters gives the generic message"
    {} (resp 400 (apply str (repeat 501 "x")) :headers {"Content-Type" "text/plain"}) []
    (rejected 400 "The request failed with status 400")]
   ["a 5xx is a 502" {} (resp 503 "") []
    {:status-code 502 :error-code "upstream-unavailable" :upstream-status 503 :message "The request failed with status 503"}]
   ["a body that isn't JSON, with result fields" {:result {:a :string}} (resp 200 "<html>" :headers html) []
    {:status-code 502 :error-code "upstream-invalid-response" :upstream-status 200
     :message "The request failed with status 200"}]
   ["a truncated body" {} (resp 200 "{}" :truncated? true) []
    {:status-code 502 :error-code "upstream-response-too-large" :upstream-status 200
     :message "The request failed with status 200"}]
   ;; a secret with control characters, echoed raw
   ["masked in a JSON error message" {:error_message "message"} (resp 400 {:message "got line1\nline2\tend done"})
    ["line1\nline2\tend"] (rejected 400 "got *** done")]
   ["masked in a text body" {} (resp 400 "got line1\nline2\tend done" :headers {"Content-Type" "text/plain"})
    ["line1\nline2\tend"] (rejected 400 "got *** done")]
   ;; failure_when: a value that isn't empty
   ["a value that isn't empty matches"
    {:error_message "errors[0].message" :failure_when [{:path "errors"}]} (resp 200 {:errors [{:message "m"}]}) []
    (rejected 200 "m" :failure-condition {:index 0 :path "errors"})]
   ["0 is a value" {:failure_when [{:path "errors"}]} (resp 200 {:errors 0}) []
    (list '=? {:error-code "upstream-rejected" :failure-condition {:index 0}})]
   ["no value doesn't match" {:failure_when [{:path "errors"}]} (resp 200 {:data {}}) [] {:result {}}]
   ["the first match is named, with the path as written"
    {:failure_when [{:path "errors"} {:path "data['x.y']"}]} (resp 200 {:data {"x.y" 1}}) []
    (list '=? {:failure-condition {:index 1 :path "data['x.y']"}})]
   ["an empty list has no conditions" {:failure_when []} (resp 200 {:errors ["e"]}) [] {:result {}}]
   ;; failure_when: equals
   ["equals"
    {:error_message "error" :failure_when [{:path "ok" :equals false}]} (resp 200 {:ok false :error "channel_not_found"}) []
    (rejected 200 "channel_not_found" :failure-condition {:index 0 :path "ok"})]
   ["equals, the message masked"
    {:error_message "error" :failure_when [{:path "ok" :equals false}]} (resp 200 {:ok false :error "bad s3cr3t"})
    ["s3cr3t"] (list '=? {:message "bad ***"})]
   ["a stored object's keywordized keys compare as strings"
    {:failure_when [{:path "a" :equals {:b 1}}]} (resp 200 "{\"a\":{\"b\":1}}") []
    (list '=? {:failure-condition {:index 0 :path "a"}})]
   ["numbers compare by value" {:failure_when [{:path "n" :equals 1}]} (resp 200 "{\"n\":1.0}") []
    (list '=? {:failure-condition {:index 0 :path "n"}})]
   ["nested values compare as JSON"
    {:failure_when [{:path "a" :equals [1 {:b "x"}]}]} (resp 200 "{\"a\":[1.0,{\"b\":\"x\"}]}") []
    (list '=? {:failure-condition {:index 0 :path "a"}})]
   ["a string doesn't equal a number" {:failure_when [{:path "n" :equals 1}]} (resp 200 "{\"n\":\"1\"}") [] {:result {}}]
   ;; failure_when: absent
   ["absent matches a missing value" {:failure_when [{:path "data" :absent true}]} (resp 200 {}) []
    (list '=? {:status-code 400 :error-code "upstream-rejected" :upstream-status 200
               :failure-condition {:index 0 :path "data"}})]
   ["absent matches null" {:failure_when [{:path "data.projects" :absent true}]} (resp 200 {:data {:projects nil}}) []
    (list '=? {:failure-condition {:index 0 :path "data.projects"}})]
   ["absent doesn't match a value" {:failure_when [{:path "data" :absent true}]} (resp 200 {:data {}}) [] {:result {}}]
   ;; failure_when: messages, statuses and bodies
   ["a match without error_message in a JSON body" {:failure_when [{:path "ok" :equals false}]} (resp 200 {:ok false}) []
    (list '=? {:message "The service reported an error."})]
   ["a short text body still comes first"
    {:failure_when [{:path "ok" :equals false}]} (resp 200 "{\"ok\":false}" :headers {"Content-Type" "text/plain"}) []
    (list '=? {:message "{\"ok\":false}"})]
   ["a status that isn't a success is the plain rejection, which no condition names"
    {:error_message "error" :failure_when [{:path "ok" :equals false}]} (resp 422 {:ok false :error "invalid_auth"}) []
    (rejected 422 "invalid_auth")]
   ["a body that isn't JSON matches nothing" {:failure_when [{:path "data" :absent true}]} (resp 204 "") [] {:result {}}]
   ["an HTML body matches nothing"
    {:failure_when [{:path "data" :absent true}]} (resp 200 "<html>" :headers html) [] {:result {}}]
   ["with result fields an HTML body is still an invalid response"
    {:failure_when [{:path "data" :absent true}] :result {:a :string}} (resp 200 "<html>" :headers html) []
    {:status-code 502 :error-code "upstream-invalid-response" :upstream-status 200
     :message "The request failed with status 200"}]])

(deftest ^:parallel map-response-test
  (doseq [[description spec response secrets expected] map-response-cases]
    (testing description
      (if (and (seq? expected) (= '=? (first expected)))
        (is (=? (second expected) (outcome spec response secrets)))
        (is (= expected (outcome spec response secrets))))))
  (testing "an empty or missing value doesn't match a bare condition"
    (doseq [v [[] nil false "" {}]]
      (testing (pr-str v)
        (is (= {:result {}} (outcome {:failure_when [{:path "errors"}]} (resp 200 {:errors v}) []))))))
  (testing "another value, or none, doesn't equal"
    (doseq [body [{:ok true} {} {:ok "false"} {:ok nil}]]
      (testing (pr-str body)
        (is (= {:result {}} (outcome {:failure_when [{:path "ok" :equals false}]} (resp 200 body) []))))))
  (testing "a number beyond the range of a double, which decodes as an infinite one, equals no finite number"
    (doseq [body ["{\"n\":1e400}" "{\"n\":-1e400}" "{\"n\":[1e400]}"]]
      (testing body
        (is (= {:result {}} (outcome {:failure_when [{:path "n" :equals 1}]} (resp 200 body) [])))))))

(defn- http-date
  "The HTTP date `seconds` from now."
  [seconds]
  (ring.time/format-date (Date. (long (u/wallclock-ms-in (* 1000 seconds))))))

(deftest ^:parallel retry-after-test
  (let [retry-after #(:retry-after (outcome {} (resp %1 {} :headers {"Retry-After" %2}) []))]
    (testing "an upstream 429 says to slow down, with the seconds to wait"
      (is (= {:status-code 429 :error-code "too-many-requests" :upstream-status 429 :retry-after 120
              :message "slow down"}
             (outcome {:error_message "error"} (resp 429 {:error "slow down"} :headers {"retry-after" "120"}) []))))
    (testing "delta-seconds or an HTTP date, from 1 to 300 s, so the answer never says to retry at once"
      (is (= 1 (retry-after 429 "0")))
      (is (= 300 (retry-after 429 "86400")))
      (is (= 300 (retry-after 429 "99999999999999999999999")))
      (is (<= 119 (retry-after 429 (http-date 120)) 120))
      (is (= 300 (retry-after 429 (http-date 86400))))
      (is (= 1 (retry-after 429 (http-date -60))))
      (is (= 1 (retry-after 503 "0"))))
    (testing "a 429 without a valid header waits 30 s"
      (is (= 30 (:retry-after (outcome {} (resp 429 {}) []))))
      (is (= 30 (retry-after 429 "soon")))
      (is (= 30 (retry-after 429 "-5"))))
    (testing "a 503 keeps its 502 and carries the header's seconds, but only when it sends a valid one"
      (is (= {:status-code 502 :error-code "upstream-unavailable" :upstream-status 503 :retry-after 2
              :message "The request failed with status 503"}
             (outcome {} (resp 503 "" :headers {"Retry-After" "2"}) [])))
      (is (= 300 (retry-after 503 (http-date 86400))))
      (is (not (contains? (outcome {} (resp 503 "") []) :retry-after)))
      (is (not (contains? (outcome {} (resp 503 "" :headers {"Retry-After" "soon"}) []) :retry-after))))
    (testing "no other status carries it"
      (is (not (contains? (outcome {} (resp 500 "" :headers {"Retry-After" "2"}) []) :retry-after)))
      (is (not (contains? (outcome {} (resp 400 "" :headers {"Retry-After" "2"}) []) :retry-after))))))

(deftest ^:parallel message-capped-and-masked-test
  (let [m (:message (outcome {:error_message "message"}
                             (resp 400 {:message (str "tok=s3cr3t+/x\u0000\n " (apply str (repeat 2000 "y")))})
                             ["s3cr3t+/x"]))]
    (is (str/starts-with? m "tok=*** "))
    (is (not (str/includes? m "s3cr3t")))
    (is (= 1000 (count m)))
    (is (not (re-find #"\p{Cntrl}" m)))))

(deftest ^:parallel effective-response-test
  (let [graphql #(response/effective-response {:method "POST" :body {:type "graphql" :query "{ a }"}} %)
        result  {:a {:path "data.a" :type "integer"}}]
    (testing "a graphql body fails on any errors and reads its message from the first"
      (is (= {:failure_when [{:path "errors"}] :error_message "errors[0].message" :result result}
             (graphql {:result result})))
      (is (= {:failure_when [{:path "errors"}] :error_message "errors[0].message"}
             (graphql nil))))
    (testing "each default applies only where the response has no key of its own"
      (is (= {:error_message "message" :failure_when [{:path "errors"}]}
             (graphql {:error_message "message"})))
      (is (= {:failure_when [] :error_message "errors[0].message"}
             (graphql {:failure_when []}))))
    (testing "another body type gets neither"
      (is (= {:result result}
             (response/effective-response {:method "POST" :body {:type "json" :content {}}} {:result result}))))
    (testing "an answer with data and errors fails by default"
      (is (= (rejected 200 "x" :failure-condition {:index 0 :path "errors"})
             (outcome (graphql {:result result}) (resp 200 {:data {:a 1} :errors [{:message "x"}]}) []))))))

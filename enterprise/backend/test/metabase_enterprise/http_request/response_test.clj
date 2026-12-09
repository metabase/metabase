(ns metabase-enterprise.http-request.response-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.http-request.response :as response]
   [metabase-enterprise.http-request.test-util :refer [response]])
  (:import
   (clojure.lang ExceptionInfo)))

(set! *warn-on-reflection* true)

(defn- outcome
  "The result of [[response/map-response]], or the ex-data and `:message` of what it throws."
  [spec upstream secrets]
  (try (response/map-response spec upstream secrets)
       (catch ExceptionInfo e
         (assoc (ex-data e) :message (ex-message e)))))

(defn- rejected
  "The ex-data and message of a 400 `upstream-rejected` for `status`."
  [status message]
  {:status-code 400 :error-code "upstream-rejected" :upstream-status status :message message})

(def ^:private html {"Content-Type" "text/html"})

(def ^:private map-response-cases
  "`[description spec upstream secrets expected]`, `expected` being the result, or the ex-data plus `:message`, of
  [[response/map-response]]."
  [;; projection
   ["only declared fields, by path or by name"
    {:result {:request_id {:path "id"} :status {:type :enum}}}
    (response 200 "{\"id\":\"x\",\"status\":\"ok\",\"secret\":1}") []
    {:result {:request_id "x" :status "ok"}}]
   ["a bare type, and a path into a list"
    {:result {:status :string :first {:path "items[0]" :type :string}}} (response 200 {:status "ok" :items ["a"]}) []
    {:result {:status "ok" :first "a"}}]
   ["a missing field is left out"      {:result {:a :string}} (response 200 {:b 1})   [] {:result {}}]
   ["no result gives {}"               {}                     (response 204 "")       [] {:result {}}]
   ["result values are masked"         {:result {:a :string}} (response 200 {:a "s3cr3t"}) ["s3cr3t"]
    {:result {:a "***"}}]
   ;; success statuses
   ["a status off the success list is rejected" {:success_status [200 201]} (response 202 {}) []
    (rejected 202 "The request failed with status 202")]
   ["a status on it succeeds"                   {:success_status [200 202]} (response 202 {}) [] {:result {}}]
   ;; failures and their messages
   ["the message at error_message" {:error_message "error.message"} (response 422 {:error {:message "m"}}) []
    (rejected 422 "m")]
   ["a short text body"
    {} (response 400 "bad thing" :headers {"content-type" "text/plain; charset=utf-8"}) []
    (rejected 400 "bad thing")]
   ["a text body over 500 characters gives the generic message"
    {} (response 400 (apply str (repeat 501 "x")) :headers {"Content-Type" "text/plain"}) []
    (rejected 400 "The request failed with status 400")]
   ["a 5xx is a 502" {} (response 503 "") []
    {:status-code 502 :error-code "upstream-unavailable" :upstream-status 503
     :message "The request failed with status 503"}]
   ["a body that isn't JSON, with result fields" {:result {:a :string}} (response 200 "<html>" :headers html) []
    {:status-code 502 :error-code "upstream-invalid-response" :upstream-status 200
     :message "The request failed with status 200"}]
   ["a truncated body" {} (response 200 "{}" :truncated? true) []
    {:status-code 502 :error-code "upstream-response-too-large" :upstream-status 200
     :message "The request failed with status 200"}]
   ;; a secret with control characters, echoed raw
   ["masked in a JSON error message" {:error_message "message"} (response 400 {:message "got line1\nline2\tend done"})
    ["line1\nline2\tend"] (rejected 400 "got *** done")]
   ["masked in a text body" {} (response 400 "got line1\nline2\tend done" :headers {"Content-Type" "text/plain"})
    ["line1\nline2\tend"] (rejected 400 "got *** done")]])

(deftest ^:parallel map-response-test
  (doseq [[description spec upstream secrets expected] map-response-cases]
    (testing description
      (is (= expected (outcome spec upstream secrets))))))

(deftest ^:parallel message-capped-and-masked-test
  (let [m (:message (outcome {:error_message "message"}
                             (response 400 {:message (str "tok=s3cr3t+/x\u0000\n " (apply str (repeat 2000 "y")))})
                             ["s3cr3t+/x"]))]
    (is (str/starts-with? m "tok=*** "))
    (is (not (str/includes? m "s3cr3t")))
    (is (= 1000 (count m)))
    (is (not (re-find #"\p{Cntrl}" m)))))

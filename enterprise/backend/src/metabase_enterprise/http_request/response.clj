(ns metabase-enterprise.http-request.response
  "An upstream response turned into the declared `result` fields, or into a normalized error."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.http-request.mask :as mask]
   [metabase-enterprise.http-request.path :as path]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.json :as json]
   [ring.util.time :as ring.time])
  (:import
   (java.nio.charset StandardCharsets)
   (java.util Date)))

(set! *warn-on-reflection* true)

(def ^:private max-message-length 1000)
(def ^:private max-text-body-length 500)

(def max-retry-after-seconds
  "The longest wait an upstream's `Retry-After` is taken for, which is also the longest an upstream holds an action
  back."
  300)

(def ^:private default-429-retry-after-seconds
  "The wait of an upstream 429 without a valid `Retry-After`."
  30)

(defn- failure
  ([status-code error-code message upstream-status]
   (failure status-code error-code message upstream-status nil))
  ([status-code error-code message upstream-status more]
   (ex-info message (cond-> (merge {:status-code status-code :error-code error-code} more)
                      upstream-status (assoc :upstream-status upstream-status)))))

(defn- get-key
  "`k` in the map `m`, whether it is a keyword or a string there."
  [m k]
  (let [v (get m (keyword k))]
    (if (nil? v) (get m k) v)))

(defn- get-path
  "Walk `ks` through decoded JSON: strings into objects, integers into lists, nil when a step finds nothing."
  [body ks]
  (reduce (fn [node k]
            (cond
              (and (map? node) (string? k))     (get node k)
              (and (vector? node) (integer? k)) (get node k)
              :else                             (reduced nil)))
          body ks))

(defn- body-string ^String [^bytes body-bytes]
  (String. body-bytes StandardCharsets/UTF_8))

(defn- decode-body
  "The decoded JSON body, or `::not-json`."
  [^bytes body-bytes]
  (let [s (body-string body-bytes)]
    (if (str/blank? s)
      ::not-json
      (try
        (json/decode s)
        (catch Exception _ ::not-json)))))

(defn- header-value
  "The value of the header `lower-name` in `headers`, whatever the case of its name there; the first one when it
  came more than once."
  [headers lower-name]
  (some (fn [[k v]] (when (= lower-name (u/lower-case-en (name k))) (if (sequential? v) (first v) v))) headers))

(defn- content-type [headers]
  (header-value headers "content-type"))

(defn- retry-after-seconds
  "The seconds the `Retry-After` header in `headers` says to wait, delta-seconds or an HTTP date less now (RFC 9110
  §10.2.3), at least 1, so that the answer never says to retry at once, and at most [[max-retry-after-seconds]]; nil
  when it is missing or malformed."
  [headers]
  (when-let [value (some-> (header-value headers "retry-after") str/trim)]
    (some->> (if (re-matches #"\d+" value)
               (or (parse-long value) max-retry-after-seconds)
               (when-let [^Date date (ring.time/parse-date value)]
                 (long (Math/ceil (/ (- (.getTime date) (u/now-epoch-ms)) 1000.0)))))
             (max 1)
             (min max-retry-after-seconds))))

(defn- clean-message
  "`message` without control characters or secrets, at most 1000 characters."
  [message secret-values]
  ;; masking comes first: a secret may hold control characters, and stripping them would hide it from the mask
  (let [stripped (str/replace (mask/mask message secret-values) #"\p{Cntrl}" "")]
    (subs stripped 0 (min (count stripped) max-message-length))))

(defn- upstream-message
  "The message of a failed `response`: the text the `error_message` path finds in `body`, else a short `text/plain`
  body, else `fallback`."
  [{:keys [headers body-bytes]} error-message body fallback]
  (let [from-path (when-let [ks (and (string? error-message) (path/parse-path error-message))]
                    (when-not (= ::not-json body)
                      (let [v (get-path body ks)]
                        (when (and (string? v) (not (str/blank? v))) v))))
        text      (when (some-> (content-type headers) u/lower-case-en (str/starts-with? "text/plain"))
                    (let [s (str/trim (body-string body-bytes))]
                      (when (and (seq s) (<= (count s) max-text-body-length)) s)))]
    (or from-path text fallback)))

(defn- json-value
  "`v`, a value of decoded JSON or of a stored definition, in the form two JSON values compare in: keys and keywords as
  strings, finite numbers as BigDecimals, which `=` compares by value, and an infinite double, which no finite number
  equals, as it is."
  [v]
  (cond
    (map? v)        (into {} (map (fn [[k x]] [(u/qualified-name k) (json-value x)])) v)
    (sequential? v) (mapv json-value v)
    (keyword? v)    (u/qualified-name v)
    ;; a number beyond the range of a double, such as `1e400`, decodes as an infinite one, which `bigdec` throws on
    (number? v)     (if (and (float? v) (Double/isInfinite (double v))) v (bigdec v))
    :else           v))

(defn- empty-value? [v]
  (or (nil? v) (false? v) (= "" v) (and (coll? v) (empty? v))))

(defn- condition-matches?
  "Whether `body`, decoded JSON, matches the `failure_when` `condition`."
  [condition body]
  (when-let [ks (path/parse-path (get-key condition "path"))]
    (let [v      (get-path body ks)
          equals (get-key condition "equals")]
      (cond
        (true? (get-key condition "absent")) (nil? v)
        (some? equals)                       (= (json-value equals) (json-value v))
        :else                                (not (empty-value? v))))))

(defn- matched-condition
  "`{:index :path}` of the first of `conditions` that `body` matches, or nil. A body that isn't JSON matches none."
  [conditions body]
  (when-not (= ::not-json body)
    (first (keep-indexed (fn [i condition]
                           (when (condition-matches? condition body)
                             {:index i :path (get-key condition "path")}))
                         conditions))))

(defn- result-path
  "The key vector `result-name` is read from, given its `result` spec entry."
  [result-name field-spec]
  (let [p (when (map? field-spec) (get-key field-spec "path"))]
    (if (some? p)
      (path/parse-path p)
      [(name result-name)])))

(defn- project [result body secret-values]
  (let [fields (reduce-kv (fn [acc result-name field-spec]
                            (let [v (some->> (result-path result-name field-spec) (get-path body))]
                              (cond-> acc (some? v) (assoc (keyword result-name) v))))
                          {}
                          result)]
    (mask/mask fields secret-values)))

(defn effective-response
  "`response-spec`, the `response` of an HTTP action whose `request` is `request-template`, with the defaults of its
  body, each on its own: with a `graphql` body, `failure_when [{path: errors}]` when `response-spec` has no
  `failure_when`, and `error_message errors[0].message` when it has no `error_message`. A GraphQL service answers a
  query that failed, in whole or in part, with a success status and `errors`, which it leaves out when there are none.
  An own `failure_when`, `[]` included, replaces the default rather than adding to it. Any other `response-spec` is
  returned as it is."
  [request-template response-spec]
  (if (= "graphql" (some-> (get-in request-template [:body :type]) u/qualified-name))
    (cond-> (or response-spec {})
      (not (contains? response-spec :failure_when))  (assoc :failure_when [{:path "errors"}])
      (not (contains? response-spec :error_message)) (assoc :error_message "errors[0].message"))
    response-spec))

(defn map-response
  "The `result` map of a successful upstream `response`, `{:status :headers :body-bytes :truncated?}`, or an `ex-info`
  with `{:status-code :error-code :upstream-status?}` when it failed.

  `response-spec` has `success_status` (a vector of integers; nil means 200-299), `error_message` (a response path),
  `failure_when` (conditions, as [[metabase-enterprise.http-request.schema/failure-condition]] describes them) and `result` (a map
  of name to a type, or to `{:path :type}`). Its keys, and the keys of a condition's or a `result` field's map, may be
  keywords or strings. A success status whose JSON body matches a condition is a 400 `upstream-rejected` whose
  `:failure-condition` is the first match's `{:index :path}`. Only the declared fields are returned, and a field that
  is not found is left out. Secrets are masked in the message and in the result values.

  Any other status is an error: a 429 is a 429 `too-many-requests`, a 5xx a 502 `upstream-unavailable`, and the rest a
  400 `upstream-rejected`. The 429, and a 503 that sends a valid `Retry-After`, carry `:retry-after`, the seconds its
  `Retry-After` says to wait, delta-seconds or an HTTP date, at most 300; 30 for a 429 without a valid one."
  [response-spec {:keys [status truncated?] :as response} secret-values]
  (when truncated?
    (throw (failure 502 "upstream-response-too-large"
                    (clean-message (tru "The request failed with status {0}" status) secret-values)
                    status)))
  (let [success-status (get-key response-spec "success_status")
        success?       (if (seq success-status)
                         (boolean (some #{status} success-status))
                         (<= 200 status 299))
        error-message  (get-key response-spec "error_message")
        conditions     (get-key response-spec "failure_when")
        result         (get-key response-spec "result")
        body           (when (or (not success?) (seq conditions) (seq result))
                         (decode-body (:body-bytes response)))]
    (if success?
      (if-let [matched (matched-condition conditions body)]
        (throw (failure 400 "upstream-rejected"
                        (clean-message (upstream-message response error-message body
                                                         (tru "The service reported an error."))
                                       secret-values)
                        status
                        {:failure-condition matched}))
        (cond
          (empty? result)      {:result {}}
          (= ::not-json body)  (throw (failure 502 "upstream-invalid-response"
                                               (clean-message (tru "The request failed with status {0}" status)
                                                              secret-values)
                                               status))
          :else                {:result (project result body secret-values)}))
      (let [message     (clean-message (upstream-message response error-message body
                                                         (tru "The request failed with status {0}" status))
                                       secret-values)
            retry-after (when (#{429 503} status)
                          (retry-after-seconds (:headers response)))]
        (throw (cond
                 (= 429 status)  (failure 429 "too-many-requests" message status
                                          {:retry-after (or retry-after default-429-retry-after-seconds)})
                 (>= status 500) (failure 502 "upstream-unavailable" message status
                                          (when retry-after {:retry-after retry-after}))
                 :else           (failure 400 "upstream-rejected" message status)))))))

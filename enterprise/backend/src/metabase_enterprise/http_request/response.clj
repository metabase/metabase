(ns metabase-enterprise.http-request.response
  "An upstream response turned into the declared `result` fields, or into a normalized error."
  (:require
   [buddy.core.codecs :as codecs]
   [clojure.string :as str]
   [metabase-enterprise.http-request.mask :as mask]
   [metabase-enterprise.http-request.path :as path]
   [metabase-enterprise.http-request.send :as send]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.json :as json]
   [ring.util.time :as ring.time])
  (:import
   (java.util Date)))

(set! *warn-on-reflection* true)

(def ^:private max-message-length 1000)
(def ^:private max-text-body-length 500)

(def ^:private max-retry-after-seconds
  "The longest wait an upstream's `Retry-After` is taken for, and so the longest an upstream holds an action back."
  300)

(def ^:private default-429-retry-after-seconds 30)

(defn- get-path
  "Walk `ks` through decoded JSON: strings into objects, integers into lists, nil when a step finds nothing."
  [body ks]
  (reduce (fn [node k]
            (cond
              (and (map? node) (string? k))     (get node k)
              (and (vector? node) (integer? k)) (get node k)
              :else                             (reduced nil)))
          body ks))

(defn- decode-body
  "The decoded JSON body, or `::not-json`."
  [^bytes body-bytes]
  (let [s (codecs/bytes->str body-bytes)]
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
  "The seconds the `Retry-After` header in `headers` says to wait (RFC 9110 §10.2.3), from 1, so that the answer never
  says to retry at once, to [[max-retry-after-seconds]]; nil when it is missing or malformed."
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
                    (let [s (str/trim (codecs/bytes->str body-bytes))]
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
  (when-let [ks (path/parse-path (:path condition))]
    (let [v      (get-path body ks)
          equals (:equals condition)]
      (cond
        (true? (:absent condition)) (nil? v)
        (some? equals)              (= (json-value equals) (json-value v))
        :else                       (not (empty-value? v))))))

(defn- matched-condition
  "`{:index :path}` of the first of `conditions` that `body` matches, or nil. A body that isn't JSON matches none."
  [conditions body]
  (when-not (= ::not-json body)
    (first (keep-indexed (fn [i condition]
                           (when (condition-matches? condition body)
                             {:index i :path (:path condition)}))
                         conditions))))

(defn- result-path
  "The key vector `result-name` is read from, given its `result` spec entry."
  [result-name field-spec]
  (let [p (when (map? field-spec) (:path field-spec))]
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
  "`response-spec`, the `response` of an HTTP action whose `request` is `request-template`, with a `graphql` body's
  defaults for the keys it doesn't set: `failure_when [{path: errors}]`, as GraphQL answers a failed query with a
  success status and `errors`, and `error_message errors[0].message`."
  [request-template response-spec]
  (if (= "graphql" (some-> (get-in request-template [:body :type]) u/qualified-name))
    (cond-> (or response-spec {})
      (not (contains? response-spec :failure_when))  (assoc :failure_when [{:path "errors"}])
      (not (contains? response-spec :error_message)) (assoc :error_message "errors[0].message"))
    response-spec))

(defn map-response
  "`{:result}`, the fields `response-spec` declares read from the upstream `response`, those not found left out, or an
  error with `:upstream-status` when it failed. A success status whose JSON body matches a `failure_when` condition
  is a 400 `upstream-rejected` with the first match's `{:index :path}` as `:failure-condition`. A 429 is a 429
  `too-many-requests`; it and a 503 carry the seconds of their `Retry-After` as `:retry-after`, a 429 without one 30.
  Secrets are masked in the message and the result."
  [response-spec {:keys [status truncated?] :as response} secret-values]
  (when truncated?
    (throw (send/error 502 "upstream-response-too-large"
                       (clean-message (tru "The request failed with status {0}" status) secret-values)
                       :upstream-status status)))
  (let [{success-status :success_status error-message :error_message conditions :failure_when :keys [result]}
        response-spec

        success? (if (seq success-status)
                   (boolean (some #{status} success-status))
                   (<= 200 status 299))
        body     (when (or (not success?) (seq conditions) (seq result))
                   (decode-body (:body-bytes response)))]
    (if success?
      (if-let [matched (matched-condition conditions body)]
        (throw (send/error 400 "upstream-rejected"
                           (clean-message (upstream-message response error-message body
                                                            (tru "The service reported an error."))
                                          secret-values)
                           :upstream-status status
                           :failure-condition matched))
        (cond
          (empty? result)      {:result {}}
          (= ::not-json body)  (throw (send/error 502 "upstream-invalid-response"
                                                  (clean-message (tru "The request failed with status {0}" status)
                                                                 secret-values)
                                                  :upstream-status status))
          :else                {:result (project result body secret-values)}))
      (let [message     (clean-message (upstream-message response error-message body
                                                         (tru "The request failed with status {0}" status))
                                       secret-values)
            retry-after (when (#{429 503} status)
                          (retry-after-seconds (:headers response)))]
        (throw (cond
                 (= 429 status)  (send/error 429 "too-many-requests" message
                                             :upstream-status status
                                             :retry-after (or retry-after default-429-retry-after-seconds))
                 (>= status 500) (send/error 502 "upstream-unavailable" message
                                             (cond-> {:upstream-status status}
                                               retry-after (assoc :retry-after retry-after)))
                 :else           (send/error 400 "upstream-rejected" message :upstream-status status)))))))

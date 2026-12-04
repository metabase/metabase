(ns metabase-enterprise.http-request.response
  "An upstream response turned into the declared `result` fields, or into a normalized error."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.http-request.mask :as mask]
   [metabase-enterprise.http-request.path :as path]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.json :as json])
  (:import
   (java.nio.charset StandardCharsets)))

(set! *warn-on-reflection* true)

(def ^:private max-message-length 1000)
(def ^:private max-text-body-length 500)

(defn- failure
  [status-code error-code message upstream-status]
  (ex-info message (cond-> {:status-code status-code :error-code error-code}
                     upstream-status (assoc :upstream-status upstream-status))))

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

(defn- content-type [headers]
  (some (fn [[k v]] (when (= "content-type" (u/lower-case-en (name k))) v)) headers))

(defn- clean-message
  "`message` without control characters or secrets, at most 1000 characters."
  [message secret-values]
  ;; masking comes first: a secret may hold control characters, and stripping them would hide it from the mask
  (let [stripped (str/replace (mask/mask message secret-values) #"\p{Cntrl}" "")]
    (subs stripped 0 (min (count stripped) max-message-length))))

(defn- upstream-message
  [{:keys [status headers body-bytes]} error-message body]
  (let [from-path (when-let [ks (and (string? error-message) (path/parse-path error-message))]
                    (when-not (= ::not-json body)
                      (let [v (get-path body ks)]
                        (when (and (string? v) (not (str/blank? v))) v))))
        text      (when (some-> (content-type headers) u/lower-case-en (str/starts-with? "text/plain"))
                    (let [s (str/trim (body-string body-bytes))]
                      (when (and (seq s) (<= (count s) max-text-body-length)) s)))]
    (or from-path text (tru "The request failed with status {0}" status))))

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

(defn map-response
  "The `result` map of a successful upstream `response`, `{:status :headers :body-bytes :truncated?}`, or an `ex-info`
  with `{:status-code :error-code :upstream-status?}` when it failed.

  `response-spec` has `success_status` (a vector of integers; nil means 200-299), `error_message` (a response path)
  and `result` (a map of name to a type, or to `{:path :type}`). Its keys, and the keys of a `result` field's map,
  may be keywords or strings. Only the declared fields are returned, and a field that is not found is left out.
  Secrets are masked in the message and in the result values."
  [response-spec {:keys [status truncated?] :as response} secret-values]
  (when truncated?
    (throw (failure 502 "upstream-response-too-large"
                    (clean-message (tru "The request failed with status {0}" status) secret-values)
                    status)))
  (let [success-status (get-key response-spec "success_status")
        success?       (if (seq success-status)
                         (boolean (some #{status} success-status))
                         (<= 200 status 299))
        result         (get-key response-spec "result")
        body           (when (or (not success?) (seq result))
                         (decode-body (:body-bytes response)))]
    (if success?
      (cond
        (empty? result)      {:result {}}
        (= ::not-json body)  (throw (failure 502 "upstream-invalid-response"
                                             (clean-message (tru "The request failed with status {0}" status)
                                                            secret-values)
                                             status))
        :else                {:result (project result body secret-values)})
      (throw (failure (if (>= status 500) 502 400)
                      (if (>= status 500) "upstream-unavailable" "upstream-rejected")
                      (clean-message (upstream-message response (get-key response-spec "error_message") body)
                                     secret-values)
                      status)))))

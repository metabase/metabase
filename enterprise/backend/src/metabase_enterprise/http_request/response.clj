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
   [metabase.util.json :as json]))

(set! *warn-on-reflection* true)

(def ^:private max-message-length 1000)
(def ^:private max-text-body-length 500)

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

(defn- content-type [headers]
  (some (fn [[k v]] (when (= "content-type" (u/lower-case-en (name k))) v)) headers))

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

(defn map-response
  "`{:result}`, the fields `response-spec` declares read from the upstream `response`, those not found left out, or an
  error with `:upstream-status` when it failed. Secrets are masked in the message and the result."
  [response-spec {:keys [status truncated?] :as response} secret-values]
  (when truncated?
    (throw (send/error 502 "upstream-response-too-large"
                       (clean-message (tru "The request failed with status {0}" status) secret-values)
                       :upstream-status status)))
  (let [{success-status :success_status error-message :error_message :keys [result]}
        response-spec

        success? (if (seq success-status)
                   (boolean (some #{status} success-status))
                   (<= 200 status 299))
        body     (when (or (not success?) (seq result))
                   (decode-body (:body-bytes response)))]
    (if success?
      (cond
        (empty? result)      {:result {}}
        (= ::not-json body)  (throw (send/error 502 "upstream-invalid-response"
                                                (clean-message (tru "The request failed with status {0}" status)
                                                               secret-values)
                                                :upstream-status status))
        :else                {:result (project result body secret-values)})
      (let [message (clean-message (upstream-message response error-message body
                                                     (tru "The request failed with status {0}" status))
                                   secret-values)]
        (throw (if (>= status 500)
                 (send/error 502 "upstream-unavailable" message :upstream-status status)
                 (send/error 400 "upstream-rejected" message :upstream-status status)))))))

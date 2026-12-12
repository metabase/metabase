(ns metabase.util.json
  "Functions for encoding and decoding JSON that abstract away the underlying implementation."
  (:require
   ;; this ns is the JSON facade; it wraps cheshire directly
   #_{:clj-kondo/ignore [:discouraged-namespace]}
   [cheshire.core :as cheshire]
   [cheshire.factory]
   [cheshire.generate :as json.generate]
   [clojure.java.io :as io]
   [clojure.string :as str])
  (:import
   (com.fasterxml.jackson.core JsonGenerator)
   (java.io InputStream Reader StringReader Writer)))

(set! *warn-on-reflection* true)

(defn add-encoder
  "Register a custom `encoder` for `class`."
  [class encoder]
  (json.generate/add-encoder class encoder))

(defn create-generator
  "Returns JsonGenerator for given writer."
  [writer]
  (cheshire/create-generator writer))

;; Tell the JSON middleware to use a date format that includes milliseconds (why?)
(def default-date-format "Default date formatter for JSON serialization." "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")

(alter-var-root #'cheshire.factory/default-date-format (constantly default-date-format))
(alter-var-root #'json.generate/*date-format* (constantly default-date-format))

(defn generate
  "Call `cheshire.generate/generate`."
  [jg obj date-format ex key-fn]
  (json.generate/generate jg obj date-format ex key-fn))

(defn generate-map
  "Encode a clojure map to the json generator."
  [m jg]
  (json.generate/encode-map m jg))

(defn generate-nil
  "Encode null to the json generator."
  [_ ^JsonGenerator jg]
  (.writeNull jg))

(defn raw-json-generator
  "Wrap a string so it will be spliced directly into resulting JSON as-is. Analogous to HoneySQL `raw`."
  [^String s]
  (reify json.generate/JSONable
    (to-json [_ generator]
      (.writeRawValue ^JsonGenerator generator s))))

(defn has-custom-encoder?
  "Return true if the type of the given value has a registered custom implementation of JSONable."
  [value]
  (contains? (:impls json.generate/JSONable) (type value)))

(defn write-string
  "Encode string to the json generator."
  [^JsonGenerator jg ^String str]
  (json.generate/write-string jg str))

(defn encode
  "Return a JSON-encoding String for the given object."
  (^String [obj]
   (cheshire/generate-string obj))
  (^String [obj opt-map]
   (cheshire/generate-string obj opt-map)))

(defn encode-to
  "Encode a value as JSON and write to the given Writer object."
  [obj writer opt-map]
  (cheshire/generate-stream obj writer opt-map))

(defn- bounded-writer
  ^Writer [^StringBuilder sb ^long limit]
  (letfn [(write-slice [x off len]
            (let [n (int (min len (- limit (.length sb))))]
              (if (string? x)
                (.append sb ^String x (int off) (int (+ off n)))
                (.append sb ^chars x (int off) n))
              (when (< n len)
                (throw (ex-info "JSON limit reached" {::limit true})))))]
    (proxy [Writer] []
      (write
        ([x]
         (if (integer? x)
           (write-slice (str (char x)) 0 1)
           (write-slice x 0 (count x))))
        ([x off len]
         (write-slice x off len)))
      (flush [])
      (close []))))

(defn encode-bounded
  "Encode `obj` as JSON. If the output exceeds `limit` characters, stop and return nil, or call `on-limit` with
  the first `limit` characters and return its result."
  ([obj limit] (encode-bounded obj limit nil))
  ([obj limit on-limit]
   {:pre [(not (neg? limit))]}
   (let [sb (StringBuilder.)]
     (try
       (encode-to obj (bounded-writer sb limit) {})
       (str sb)
       (catch Exception e
         (if (some #(::limit (ex-data %)) (take-while some? (iterate ex-cause e)))
           (when on-limit (on-limit (str sb)))
           (throw e)))))))

(defn decode
  "Decode a value from a JSON from a string, InputStream, or Reader.

  For strings this uses `cheshire/parse-string-strict`, NOT `parse-string`: for a top-level JSON array `parse-string`
  returns a *lazy* seq that retains the Jackson parser (and its ~8KB read buffers) until fully realized -- so e.g.
  every Field's `nfc_path` (a JSON array) would pin a parser, and a wide table's worth of them costs >1GB. The strict
  variant realizes the value and releases the parser; laziness buys nothing here anyway since the source string is
  already fully in memory."
  ([source] (decode source nil))
  ([source key-fn]
   (cond (string? source) (cheshire/parse-string-strict source key-fn)
         (instance? Reader source) (cheshire/parse-stream source key-fn)
         (instance? InputStream source) (with-open [r (io/reader source)]
                                          (cheshire/parse-stream r key-fn))
         (nil? source) nil
         (bytes? source) (with-open [r (io/reader (java.io.ByteArrayInputStream. ^bytes source))]
                           (cheshire/parse-stream r))
         :else (throw (ex-info (str "Unsupported source type: " (type source)) {})))))

(defn decode+kw
  "Decode a value from a JSON from a string, InputStream, or Reader, keywordizing map keys."
  [source]
  (decode source true))

(defn decode-document
  "Decode the single JSON value that makes up string `s`, with map keys as [[decode]] takes `key-fn`.
  Throws if anything other than whitespace follows that value."
  ([s] (decode-document s nil))
  ([^String s key-fn]
   (let [[value & more] (cheshire/parsed-seq (io/reader (StringReader. s)) key-fn)]
     (when more
       (throw (ex-info "Expected one JSON value, found more" {})))
     value)))

(defn decode-document+kw
  "Decode the single JSON value that makes up string `s`, keywordizing map keys.
  Throws if anything other than whitespace follows that value."
  [s]
  (decode-document s true))

(defn- parse-charset
  "Parse charset from content-type header, e.g. 'application/json; charset=utf-8' -> 'utf-8'.
   Returns nil if no charset is specified."
  [content-type]
  (when content-type
    (second (re-find #"(?i)charset=([^\s;]+)" content-type))))

(defn- decode-with-encoding
  "Decode JSON from body, respecting the charset from content-type header."
  [body content-type]
  (let [encoding (or (parse-charset content-type) "UTF-8")]
    (cond
      (string? body)               (decode body true)
      (instance? InputStream body) (with-open [r (io/reader body :encoding encoding)]
                                     (cheshire/parse-stream r true))
      (instance? Reader body)      (cheshire/parse-stream body true)
      (nil? body)                  nil
      :else                        (decode body true))))

(defn decode-body
  "Given a response map, decodes body if headers indicate it's a JSON response, or just slurps if it's not a string."
  [res]
  (let [ctype (get-in res [:headers "content-type"])]
    (cond
      (some-> ctype (str/starts-with? "application/json")) (update res :body decode-with-encoding ctype)
      (string? (:body res))                                res
      :else                                                (update res :body slurp))))

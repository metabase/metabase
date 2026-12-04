(ns metabase-enterprise.http-request.mask
  "Hiding secret values in what comes back from an upstream, which can echo a token in any encoding."
  (:require
   [clojure.string :as str]
   [metabase.util.json :as json]
   [ring.util.codec :as codec])
  (:import
   (java.net URLEncoder)))

(set! *warn-on-reflection* true)

(def ^:private mask-text "***")

(defn- forms
  "The raw, url-encoded, form-encoded and JSON-escaped forms of the secret `value`."
  [value]
  (let [json-escaped (let [s (json/encode value)] (subs s 1 (dec (count s))))
        url-encoded  (codec/url-encode value)
        ;; ring leaves `+` and `~` as they are, other encoders do not
        strict       (URLEncoder/encode ^String value "UTF-8")]
    (distinct
     [value
      url-encoded
      ;; as a URL holds a value, `+` encoded too
      (str/replace url-encoded "+" "%2B")
      (str/replace url-encoded "%20" "+")
      strict
      (str/replace strict "+" "%20")
      json-escaped
      ;; some encoders escape the slash too, which this one doesn't
      (str/replace json-escaped "/" "\\/")])))

(defn mask
  "Replace every form of each of `secret-values` in the strings and string keys of `x`, which may be a string or nested
  maps and vectors, with `***`, and a number of `x` whose JSON text is one of those forms with the string `***`. Blank
  secrets are skipped."
  [x secret-values]
  (let [needles (->> secret-values
                     (remove str/blank?)
                     (mapcat forms)
                     distinct)
        mask-string (fn [^String s]
                      (let [spans (->> needles
                                       (mapcat (fn [^String n]
                                                 (loop [from 0, acc []]
                                                   (let [i (.indexOf s n (int from))]
                                                     (if (neg? i)
                                                       acc
                                                       (recur (inc i) (conj acc [i (+ i (count n))])))))))
                                       (sort-by first)
                                       ;; overlapping matches are one span, so no fragment of a secret is left
                                       (reduce (fn [merged [b e :as span]]
                                                 (let [[pb pe] (peek merged)]
                                                   (if (and pe (<= b pe))
                                                     (conj (pop merged) [pb (max pe e)])
                                                     (conj merged span))))
                                               []))]
                        (if (empty? spans)
                          s
                          (let [sb (StringBuilder.)
                                last-end (reduce (fn [pos [b e]]
                                                   (.append sb (subs s pos b))
                                                   (.append sb ^String mask-text)
                                                   e)
                                                 0 spans)]
                            (str (.append sb (subs s last-end)))))))
        needle-set (set needles)
        ;; a number that merely contains a secret's digits, such as an id, keeps its type
        mask-number (fn [n]
                      (if (contains? needle-set (json/encode n)) mask-text n))
        ;; a keyword key is a name that Metabase or the admin gave, not the upstream; masking it could break the shape
        ;; of the map
        mask-key (fn [k]
                   (if (string? k) (mask-string k) k))
        walk (fn walk [v]
               (cond
                 (string? v)     (mask-string v)
                 (number? v)     (mask-number v)
                 (map? v)        (-> v (update-vals walk) (update-keys mask-key))
                 (sequential? v) (mapv walk v)
                 :else           v))]
    (if (seq needles) (walk x) x)))

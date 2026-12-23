(ns metabase-enterprise.http-request.mask
  "Hiding secret values in what comes back from an upstream, which can echo a token in any encoding."
  (:require
   [clojure.string :as str]
   [clojure.walk :as walk]
   [metabase.util.json :as json]
   [ring.util.codec :as codec]))

(set! *warn-on-reflection* true)

(def ^:private mask-text "***")

(defn- forms
  "The raw, url-encoded, form-encoded and JSON-escaped forms of the secret `value`."
  [value]
  (let [json-escaped (let [s (json/encode value)] (subs s 1 (dec (count s))))
        url-encoded  (codec/url-encode value)
        ;; `url-encode` leaves `+` and `~` as they are, `form-encode` and other encoders do not
        strict       (codec/form-encode value)]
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
                      (let [marked (boolean-array (count s))
                            sb     (StringBuilder.)]
                        (doseq [^String n needles]
                          (loop [from 0]
                            (let [i (.indexOf s n (int from))]
                              (when-not (neg? i)
                                (dotimes [j (count n)] (aset marked (+ i j) true))
                                (recur (inc i))))))
                        ;; overlapping and touching matches make one run, so no fragment of a secret is left
                        (dotimes [i (count s)]
                          (cond
                            (not (aget marked i))                      (.append sb (.charAt s i))
                            (or (zero? i) (not (aget marked (dec i)))) (.append sb ^String mask-text)))
                        (str sb)))
        needle-set (set needles)]
    ;; keyword keys are names Metabase or the admin gave, never the upstream's, so only strings and numbers are masked;
    ;; a number that merely contains a secret's digits, such as an id, keeps its type
    (if (seq needles)
      (walk/postwalk #(cond
                        (string? %) (mask-string %)
                        (and (number? %) (contains? needle-set (json/encode %))) mask-text
                        :else %)
                     x)
      x)))

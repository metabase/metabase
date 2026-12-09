(ns metabase-enterprise.http-request.path
  "Response paths, lodash `_.get` style but only `a.b`, `a[0]` and `a['x.y']`. A path becomes a vector of keys, strings
  for object keys and integers for list indexes."
  (:require
   [clojure.string :as str]
   [metabase.util.malli.registry :as mr])
  (:import
   (java.util.regex Matcher)))

(set! *warn-on-reflection* true)

(def ^:private token-re
  #"\['((?:[^'\\]|\\.)*)'\]|\[(\d+)\]|(\.?)([^.\[\]']+)")

(defn parse-path
  "The key vector of the response path `s`, or nil when `s` is not a path. The grammar is `a.b`, `a[0]` and `a['x.y']`;
  a dotted segment of digits (`a.0`) is not accepted, so that a browser preview and the backend agree."
  [s]
  (when (and (string? s) (seq s))
    (let [^Matcher m (re-matcher token-re s)
          end        (count s)]
      (loop [pos 0, ks []]
        (if (= pos end)
          ks
          (when (.lookingAt (.region m pos end))
            (let [[_ quoted index dot segment] (re-groups m)
                  next-pos                     (.end m)]
              (cond
                quoted  (recur next-pos (conj ks (str/replace quoted #"\\(.)" "$1")))
                index   (recur next-pos (conj ks (parse-long index)))
                ;; a name needs a dot before it, except at the start
                (and (= dot ".") (pos? pos) (not (re-matches #"\d+" segment)))
                (recur next-pos (conj ks segment))
                (and (= dot "") (zero? pos) (not (re-matches #"\d+" segment)))
                (recur next-pos (conj ks segment))))))))))

(mr/def ::path
  "A response path, as `parse-path` reads it."
  [:fn {:error/message "must be a path such as error.message, errors[0].text or error['detail.text']"
        :json-schema   {:type "string"}}
   #(some? (parse-path %))])

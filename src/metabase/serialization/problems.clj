(ns metabase.serialization.problems
  "The problems of content an import refuses, each a map an agent or a person can fix the content from:

  - `:kind`, one of `unreadable-yaml`, `schema`, `unresolved-reference`, `invalid-query` and `other`.
  - `:key_path`, the path into the YAML file of the entity, strings for keys and integers for positions, empty when
    the problem is the whole file or no finer place is known.
  - `:message`, what was expected there.

  An import adds what names the entity and its file."
  (:require
   [clojure.string :as str]
   [malli.core :as mc]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli.humanize :as mu.humanize])
  (:import
   (org.yaml.snakeyaml.error Mark MarkedYAMLException YAMLException)))

(set! *warn-on-reflection* true)

(defn key-path
  "`path`, a path into a parsed YAML entity, as a problem names it: keyword keys as the YAML keys they parse from."
  [path]
  (mapv #(if (keyword? %) (u/qualified-name %) %) path))

(def ^:private listed-enum-values
  "The most values a problem lists of an enum a value is not one of."
  10)

(defn- enum-message
  "The message of a value that is none of `values`, listing them when they are few."
  [values]
  (if (<= (count values) listed-enum-values)
    (tru "should be one of: {0}" (str/join ", " (map #(if (keyword? %) (u/qualified-name %) (pr-str %)) values)))
    (tru "should be one of the {0} values this key accepts" (count values))))

(defn explanation-errors
  "Each place where the value `explanation`, a Malli explanation, explains failed its schema, as `{:key-path
  :message}`, with the messages of the same place joined, and an enum's values named when they are few."
  [explanation]
  (let [errors        (:errors explanation)
        by-path       (group-by :in errors)
        error-message (fn [{:keys [schema] :as error}]
                        (case (mc/type schema)
                          :enum    (enum-message (mc/children schema))
                          ;; YAML holds a keyword as a string
                          :keyword (tru "should be a string")
                          (let [[_ message] (mu.humanize/resolve-error explanation error)]
                            (if (string? message) message (pr-str message)))))]
    (into []
          (comp (map :in)
                (distinct)
                (map (fn [path]
                       {:key-path (key-path path)
                        :message  (str/join "; " (distinct (map error-message (by-path path))))})))
          errors)))

(defn unreadable-file-problem
  "The problem of a YAML entity file that reading threw `e` for: where the parser stopped, or what was wrong, without
  quoting the file."
  [e]
  (let [data (ex-data e)]
    {:kind     "unreadable-yaml"
     :key_path (key-path (:key-path data))
     :message  (cond
                 (and (instance? MarkedYAMLException e) (.getProblemMark ^MarkedYAMLException e))
                 (let [^Mark mark (.getProblemMark ^MarkedYAMLException e)]
                   (tru "The file isn''t valid YAML at line {0}, column {1}."
                        (inc (.getLine mark)) (inc (.getColumn mark))))

                 (instance? YAMLException e)
                 (tru "The file isn''t valid YAML.")

                 (instance? clojure.lang.ExceptionInfo e)
                 (ex-message e)

                 :else
                 (tru "Metabase couldn''t read the file."))}))

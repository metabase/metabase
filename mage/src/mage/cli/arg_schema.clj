(ns mage.cli.arg-schema
  "The parts of [[mage.cli]] that need Malli. Loading Malli is slow, so [[mage.cli]] loads this namespace on demand."
  (:require
   [clojure.string :as str]
   [malli.core :as mc]
   [malli.transform :as mtx]))

(set! *warn-on-reflection* true)

(defn- arg-name
  ([arg]
   (arg-name nil arg))
  ([idx arg]
   ;; TODO: support `:maybe` as an optional argument?
   (or (:name (mc/properties arg))
       (cond-> "arg"
         ;; Don't zero index generated argument names
         idx (str (inc idx))))))

(defn- seq-arg-name
  [arg]
  (str (arg-name arg) "..."))

(defn- name-arguments
  [arg-schema]
  (case (mc/type arg-schema)
    :or (map name-arguments (mc/children arg-schema))
    :tuple (str/join " " (map-indexed arg-name (mc/children arg-schema)))
    :sequential (seq-arg-name (first (mc/children arg-schema)))))

(defn- desc-arguments
  [arg-schema]
  (case (mc/type arg-schema)
    :or (reduce merge {} (map desc-arguments (mc/children arg-schema)))
    :tuple (reduce (fn [acc [idx arg]]
                     (let [desc (:desc (mc/properties arg))]
                       (cond-> acc
                         desc (assoc (arg-name idx arg) desc))))
                   {} (map-indexed vector (mc/children arg-schema)))
    :sequential (when-let [desc (-> arg-schema mc/children first :desc)]
                  {(name-arguments arg-schema) desc})))

(defn usage
  "How to describe `arg-schema` in a task's help."
  [arg-schema]
  {:arg-usages            (name-arguments (mc/schema arg-schema))
   :argument-descriptions (desc-arguments arg-schema)})

(defn coerce
  "Decode the strings in `arguments` as `arg-schema` says.
  Returns the result as `:value`, or `:errors` with the `:path`, `:form` and `:value` of each mismatch."
  [arg-schema arguments]
  (let [decoded (try (mc/decode arg-schema arguments mtx/string-transformer)
                     (catch Exception _e arguments))]
    (if (mc/validate arg-schema decoded)
      {:value decoded}
      {:errors (for [{:keys [path schema value]} (:errors (mc/explain arg-schema decoded))]
                 {:path path, :form (mc/form schema), :value value})})))

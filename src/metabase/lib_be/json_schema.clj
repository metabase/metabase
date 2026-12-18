(ns metabase.lib-be.json-schema
  "Create JSON Schema for MBQL 5 queries and other serialized representations from their Malli schemas."
  (:require
   [metabase.lib.schema :as schema]
   [metabase.util :as u]
   [metabase.util.json :as json-util]
   [metabase.util.malli.json-schema :as mu.json-schema]
   [metabase.util.performance :as perf]))

(defn- without-required-defaults
  "The JSON Schema `schema` whose objects don't require the properties with a default, which a document can leave out."
  [schema]
  (perf/postwalk (fn [node]
                   (let [{:keys [properties required]} (when (map? node) node)]
                     (if (and (map? properties) (sequential? required))
                       (->> required
                            (into [] (remove #(contains? (get properties %) :default)))
                            perf/not-empty
                            (u/assoc-dissoc node :required))
                       node)))
                 schema))

(defn make-schema
  "Generate the JSON Schema of a Malli schema, by default the external query one, for validators to check documents."
  ([]
   (make-schema ::schema/external-query))
  ([schema]
   (-> (mu.json-schema/transform schema)
       mu.json-schema/dispatch-on-tag
       without-required-defaults)))

(defn write-schema
  "Print JSON Schema for MBQL5 queries, or write to a file if given."
  [{:keys [file]}]
  (let [json (json-util/encode (make-schema) {:pretty true})]
    (spit (or file "/dev/stdout") json)))

(comment (write-schema {:file "schema.json"}))

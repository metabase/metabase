(ns metabase.segments.serialization
  "The SerDes of Segments."
  (:require
   [metabase.serialization.core :as serialization]))

(set! *warn-on-reflection* true)

(defn- inner-query?
  "Whether `definition` is the inner part of an MBQL 4 query, which Segments held before they held whole queries."
  [definition]
  (and (map? definition)
       (not-any? definition [:lib/type :stages :type :query :native])
       (some? (:filter definition))))

(defn loaded-entities
  "The Segment `entities` an import loads, with the definition that an older export wrote as the inner part of an MBQL 4
  query as a query on the Table of the Segment."
  [entities]
  (mapv (fn [{:keys [definition table_id] :as entity}]
          (if (inner-query? definition)
            (let [table-ref (:source-table definition table_id)]
              (assoc entity :definition {:type     "query"
                                         :database (when (sequential? table-ref) (first table-ref))
                                         :query    {:source-table table-ref, :filter (:filter definition)}}))
            entity))
        entities))

(defn import-dependencies
  "The dependencies of the definition of each of the Segment `entities`."
  [entities]
  (mapv (fn [{:keys [definition]}]
          (serialization/import-mbql-dependencies definition))
        entities))

(defn storage-paths
  "The storage path of each of the Segment `entities`, under `segments/` of the Table its definition queries."
  [entities _ctx]
  (mapv (fn [segment]
          (let [table-path (-> segment :definition serialization/serialized-query-source-table)]
            (into (serialization/storage-path-prefixes table-path)
                  [{:label "segments"} {:label (:name segment) :key (:entity_id segment)}])))
        entities))

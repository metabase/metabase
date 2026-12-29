(ns metabase.lib.repair
  "Repairs for normalized queries whose refs no longer resolve, such as one that lost its `:lib/*` keys on the way
  through a client."
  (:refer-clojure :exclude [mapv])
  (:require
   [metabase.lib.schema :as lib.schema]
   [metabase.util.performance :refer [mapv]]))

(declare repoint-stage)

(defn- repoint-stages
  "Repoint the refs in each of the `:stages` of `query-or-join`."
  [query-or-join]
  (cond-> query-or-join
    (sequential? (:stages query-or-join))
    (update :stages (partial mapv repoint-stage))))

(defn- sole-aggregation-uuid
  "The `:lib/uuid` of the only aggregation of `stage`, or nil when it has none or several."
  [stage]
  (let [uuids (into #{} (map (comp :lib/uuid second)) (:aggregation stage))]
    (when (= 1 (count uuids))
      (first uuids))))

(defn- repoint-refs
  "Repoint the refs in `stage` itself, leaving its joins alone."
  [stage]
  (if-let [sole (sole-aggregation-uuid stage)]
    (reduce (fn [stage [path [tag :as clause]]]
              (cond-> stage
                (and (= :aggregation tag) (= 3 (count clause)))
                (assoc-in (conj path 2) sole)))
            stage
            (lib.schema/ref-errors-for-stage stage))
    stage))

(defn- repoint-stage
  [stage]
  (cond-> (repoint-refs stage)
    (sequential? (:joins stage))
    (update :joins (partial mapv repoint-stages))))

(defn repoint-dangling-aggregation-refs
  "Point every `[:aggregation opts uuid]` ref in normalized `query` that names none of its stage's aggregations at the
  stage's only aggregation, in the stages of joins too.
  With several aggregations the target is unknown, so the ref stays dangling and the result is not a valid query."
  [query]
  ;; No `::lib.schema/query` schema on the argument, and no [[metabase.lib.walk]]: both refuse a query with a dangling
  ;; ref, which is the only kind this is for.
  (repoint-stages query))

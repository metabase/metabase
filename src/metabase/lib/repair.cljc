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

(defn- repoint-stage
  [stage]
  (let [uuids (into #{} (map (comp :lib/uuid second)) (:aggregation stage))
        stage (if (= 1 (count uuids))
                (let [sole (first uuids)]
                  (reduce (fn [stage [path clause]]
                            (cond-> stage
                              (and (= :aggregation (first clause))
                                   (= 3 (count clause)))
                              (assoc-in (conj path 2) sole)))
                          stage
                          (lib.schema/ref-errors-for-stage stage)))
                stage)]
    ;; `ref-errors-for-stage` skips `:joins`
    (cond-> stage
      (sequential? (:joins stage))
      (update :joins (partial mapv repoint-stages)))))

(defn repoint-dangling-aggregation-refs
  "Point every `[:aggregation opts uuid]` ref in normalized `query` that names none of its stage's aggregations at the
  stage's only aggregation, in the stages of joins too. With several aggregations the target is unknown, so the ref
  stays dangling, and the result is not a valid query."
  [query]
  ;; No `::lib.schema/query` schema on the argument, and no [[metabase.lib.walk]]: both refuse a query with a dangling
  ;; ref, which is the only kind this is for.
  (repoint-stages query))

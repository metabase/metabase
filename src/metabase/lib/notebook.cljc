(ns metabase.lib.notebook
  "Diagnostics for operations the notebook cannot expose for editing."
  (:refer-clojure :exclude [empty?])
  (:require
   [metabase.lib.stage.util :as lib.stage.util]
   [metabase.util.performance :refer [empty?]]))

(defn- ungrouped-summary? [stage]
  (and (seq (:aggregation stage)) (empty? (:breakout stage))))

(defn step-restriction
  "Why the notebook hides this step given the current and previous visible stages, or nil."
  [previous stage clause]
  (case clause
    (:data :fields)                   (when previous :later-stage-fields)
    (:aggregation :breakout :filters) (when (ungrouped-summary? previous) :after-ungrouped-summary)
    (:order-by :limit)                (when (ungrouped-summary? stage) :ungrouped-summary)
    nil))

(defn- join-source-issues [stage path]
  ;; The picker renders the first stage's source table/card. It has no editor for stages inside the join.
  (for [[j join]   (map-indexed vector (:joins stage))
        [i source] (map-indexed vector (:stages join))
        clause     (sort (keys (lib.stage.util/stage-clauses source)))]
    {:path   (conj path :joins j :stages i clause)
     :reason :join-source}))

(defn hidden-clauses
  "Locations of known hidden operations in an authored MBQL query. Paths refer to the input query.
  A saved source is a separate notebook and can be checked independently."
  [{:keys [stages]}]
  (let [visible-stages (filter (fn [[i stage]] (or (zero? i) (seq (lib.stage.util/stage-clauses stage))))
                               (map-indexed vector stages))]
    (into []
          (mapcat (fn [[[_ previous] [i stage]]]
                    (let [path [:stages i]]
                      (concat
                       (for [clause (sort (keys (lib.stage.util/stage-clauses stage)))
                             :let [reason (step-restriction previous stage clause)]
                             :when reason]
                         {:path (conj path clause), :reason reason})
                       (join-source-issues stage path)))))
          (partition 2 1 (cons nil visible-stages)))))

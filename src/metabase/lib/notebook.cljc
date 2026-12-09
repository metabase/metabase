(ns metabase.lib.notebook
  "Diagnostics for operations the notebook cannot expose for editing."
  (:refer-clojure :exclude [empty? some])
  (:require
   [metabase.lib.stage.util :as lib.stage.util]
   [metabase.util.performance :refer [empty? some]]))

(defn- ungrouped-summary? [stage]
  (and (seq (:aggregation stage)) (empty? (:breakout stage))))

(defn- previous-stage-with-clauses [stages index]
  (some (fn [stage] (when (seq (lib.stage.util/stage-clause-keys stage)) stage))
        (rseq (subvec (vec stages) 0 index))))

(defn step-restriction
  "Why the notebook hides this step at a zero-based stage index, or nil.
  Empty intervening stages are invisible in the notebook."
  [stages index clause]
  (case clause
    (:data :fields)                   (when (pos? index) :later-stage-fields)
    (:aggregation :breakout :filters) (when (ungrouped-summary? (previous-stage-with-clauses stages index))
                                        :after-ungrouped-summary)
    (:order-by :limit)                (when (ungrouped-summary? (nth stages index)) :ungrouped-summary)
    nil))

(defn- join-source-issues [stage path]
  ;; The picker renders the first stage's source table/card. It has no editor for stages inside the join.
  (for [[j join]   (map-indexed vector (:joins stage))
        [i source] (map-indexed vector (:stages join))
        clause     (sort (lib.stage.util/stage-clause-keys source))]
    {:path   (conj path :joins j :stages i clause)
     :reason :join-source}))

(defn hidden-clauses
  "Return a vector of diagnostics for operations the notebook hides.
  Each diagnostic has a `:path` into the supplied query and a `:reason` keyword identifying the restriction.
  Saved questions have their own notebooks and are checked separately."
  [{:keys [stages]}]
  (into []
        (mapcat (fn [[i stage]]
                  (let [path [:stages i]]
                    (concat
                     (for [clause (sort (lib.stage.util/stage-clause-keys stage))
                           :let [reason (step-restriction stages i clause)]
                           :when reason]
                       {:path (conj path clause), :reason reason})
                     (join-source-issues stage path)))))
        (map-indexed vector stages)))

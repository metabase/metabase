(ns metabase.lib.notebook
  "Diagnostics for operations the notebook cannot expose for editing."
  (:refer-clojure :exclude [empty? some])
  (:require
   [metabase.lib.schema.aggregation :as lib.schema.aggregation]
   [metabase.lib.stage.util :as lib.stage.util]
   [metabase.lib.util :as lib.util]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.match :as match]
   [metabase.util.performance :refer [empty? some]]))

(mr/def ::query
  "An MBQL 5 query whose stages may omit clause UUIDs."
  [:merge
   [:ref ::lib.util/mbql5-query]
   [:map [:stages [:sequential :map]]]])

(mr/def ::step-restriction
  "Why the notebook hides a step of a stage."
  [:enum :later-stage-fields :after-ungrouped-summary :ungrouped-summary])

(mr/def ::reason
  "Why the notebook hides a clause: a step restriction, or `:join-source` for any clause inside a join's source."
  [:or ::step-restriction [:= :join-source]])

(defn- ungrouped-summary? [stage]
  (and (seq (:aggregation stage)) (empty? (:breakout stage))))

(defn- previous-stage-with-clauses [stages index]
  (some (fn [stage] (when (seq (lib.stage.util/stage-clause-keys stage)) stage))
        (rseq (subvec (vec stages) 0 index))))

(mu/defn step-restriction :- [:maybe ::step-restriction]
  "Return the reason this rule hides the step for `clause`, or nil if the rule permits it.
  The editor separately checks database features and whether the query has data.
  Negative stage numbers count from the end, and an out-of-range stage number throws.

  - `:later-stage-fields` hides `:data` and `:fields` after the first stage.
  - `:after-ungrouped-summary` hides `:filters`, `:aggregation`, and `:breakout` after an ungrouped summary.
  - `:ungrouped-summary` hides `:order-by` and `:limit` on an ungrouped summary.

  The previous nonempty stage determines `:after-ungrouped-summary`. Other clause keywords return nil."
  [{:keys [stages] :as query} :- ::query
   stage-number               :- :int
   clause                     :- :keyword]
  (let [index (lib.util/canonical-stage-index query stage-number)]
    (case clause
      (:data :fields)                   (when (pos? index) :later-stage-fields)
      (:aggregation :breakout :filters) (when (ungrouped-summary? (previous-stage-with-clauses stages index))
                                          :after-ungrouped-summary)
      (:order-by :limit)                (when (ungrouped-summary? (nth stages index)) :ungrouped-summary)
      nil)))

(defn- join-source-issues [stage path]
  ;; The picker renders the first stage's source table/card. It has no editor for stages inside the join.
  (mapcat identity
          (for [[j join]   (map-indexed vector (:joins stage))
                [i source] (map-indexed vector (:stages join))
                :let       [source-path (conj path :joins j :stages i)]]
            (concat (for [clause (sort (lib.stage.util/stage-clause-keys source))]
                      {:path   (conj source-path clause)
                       :reason :join-source})
                    (join-source-issues source source-path)))))

;; A window can depend on sort order and return multiple rows. Saved aggregations can expand into windows.
(defn- window-or-saved-aggregation? [expression]
  (or (lib.schema.aggregation/window-aggregation-expression? expression)
      (match/match-one expression [#{:metric :measure} _ _] true)))

(defn single-row-summary?
  "Whether an ungrouped summary stage is known to return at most one row."
  [stage]
  (and (ungrouped-summary? stage)
       (not (some window-or-saved-aggregation? (concat (:aggregation stage) (:expressions stage))))))

(defn- redundant-clause? [stage clause reason]
  (case reason
    ;; The query processor drops field selections in summarizing stages.
    :later-stage-fields (or (seq (:aggregation stage)) (seq (:breakout stage)))
    :ungrouped-summary  (and (single-row-summary? stage)
                             (case clause
                               :order-by true
                               :limit    (pos-int? (:limit stage))
                               false))
    false))

(mu/defn hidden-clauses :- [:sequential [:map
                                         [:path   [:vector [:or :keyword :int]]]
                                         [:reason ::reason]
                                         [:rewrite {:optional true} [:= :remove-clause]]]]
  "Return a vector of diagnostics for operations the notebook hides.
  Each diagnostic has a `:path` into the supplied query and a `:reason` keyword identifying the restriction.
  A `:rewrite` of `:remove-clause` means the clause can be removed without changing the result.
  The diagnostics cover inline join sources and stop at references to saved questions."
  [{:keys [stages] :as query} :- ::query]
  (into []
        (mapcat (fn [[i stage]]
                  (let [path [:stages i]]
                    (concat
                     (for [clause (sort (lib.stage.util/stage-clause-keys stage))
                           :let [reason (step-restriction query i clause)]
                           :when reason]
                       (cond-> {:path (conj path clause), :reason reason}
                         (redundant-clause? stage clause reason) (assoc :rewrite :remove-clause)))
                     (join-source-issues stage path)))))
        (map-indexed vector stages)))

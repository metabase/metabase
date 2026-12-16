(ns metabase.lib.notebook
  "Diagnostics for operations the notebook cannot expose for editing."
  (:refer-clojure :exclude [empty? every? some])
  (:require
   [metabase.lib.schema.aggregation :as lib.schema.aggregation]
   [metabase.lib.stage.util :as lib.stage.util]
   [metabase.lib.util :as lib.util]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.match :as match]
   [metabase.util.performance :refer [empty? every? some]]))

(mr/def ::query
  "An MBQL 5 query whose stages may omit clause UUIDs."
  [:merge
   [:ref ::lib.util/mbql5-query]
   [:map [:stages [:sequential :map]]]])

(mr/def ::step-restriction
  "Why the notebook hides a step of a stage."
  [:enum :later-stage-fields :after-ungrouped-summary :ungrouped-summary])

(mr/def ::reason
  "Why the notebook hides a clause or field selection."
  [:or ::step-restriction [:enum :explicit-join-field :implicit-join-field :join-source]])

(defn- ungrouped-summary? [stage]
  (and (seq (:aggregation stage)) (empty? (:breakout stage))))

(defn- previous-stage-with-clauses [stages index]
  (some (fn [stage] (when (seq (lib.stage.util/stage-clause-keys stage)) stage))
        (rseq (subvec (vec stages) 0 index))))

(def ^:private summary-following-clauses #{:aggregation :breakout :filters})

(defn- clause-restriction [index stage previous-stage clause]
  (cond
    (#{:data :fields} clause)          (when (pos? index) :later-stage-fields)
    (summary-following-clauses clause) (when (ungrouped-summary? previous-stage) :after-ungrouped-summary)
    (= :order-by clause)              (when (ungrouped-summary? stage) :ungrouped-summary)
    (= :limit clause)                 (when (and (ungrouped-summary? stage) (not= 0 (:limit stage)))
                                        :ungrouped-summary)))

(mu/defn step-restriction :- [:maybe ::step-restriction]
  "Return the reason this rule hides the step for `clause`, or nil if the rule permits it.
  The editor separately checks database features and whether the query has data.
  Negative stage numbers count from the end, and an out-of-range stage number throws.

  - `:later-stage-fields` hides `:data` and `:fields` after the first stage.
  - `:after-ungrouped-summary` hides `:filters`, `:aggregation`, and `:breakout` after an ungrouped summary.
  - `:ungrouped-summary` hides `:order-by` and `:limit` on an ungrouped summary, except when an existing limit is zero.

  The previous nonempty stage determines `:after-ungrouped-summary`. Other clause keywords return nil."
  [{:keys [stages] :as query} :- ::query
   stage-number               :- :int
   clause                     :- :keyword]
  (let [index          (lib.util/canonical-stage-index query stage-number)
        previous-stage (when (summary-following-clauses clause)
                         (previous-stage-with-clauses stages index))]
    (clause-restriction index (nth stages index) previous-stage clause)))

(defn- raw-field? [[_ {:keys [temporal-unit binning]}]]
  (and (or (nil? temporal-unit) (= :default temporal-unit))
       (nil? binning)))

(defn- join-selects-field? [{:keys [fields]} [_ _ field-id :as field]]
  ;; The Join picker selects source columns and cannot edit a transformation in the stage's fields.
  (and (raw-field? field)
       (case fields
         :all        true
         (:none nil) false
         (some (fn [[_ _ selected-id :as selected]]
                 (and (= field-id selected-id) (raw-field? selected)))
               fields))))

(defn- join-field-issues [{:keys [joins fields]}]
  (let [joins-by-alias (into {} (map (juxt :alias identity)) joins)]
    (keep-indexed
     (fn [index [operator {:keys [source-field join-alias]} :as field]]
       (when (= :field operator)
         (let [join   (get joins-by-alias join-alias)
               reason (cond
                        (and join (not (join-selects-field? join field))) :explicit-join-field
                        (and source-field (nil? join-alias))                :implicit-join-field)]
           (when reason
             {:path [:stages 0 :fields index], :reason reason}))))
     fields)))

(defn- join-issues [stage path]
  (mapcat
   (fn [[j {:keys [fields stages]}]]
     (let [join-path (conj path :joins j)]
       (concat
        (when (sequential? fields)
          (keep-indexed (fn [i field]
                          (when-not (raw-field? field)
                            {:path (conj join-path :fields i), :reason :explicit-join-field}))
                        fields))
        ;; The picker cannot edit stages inside the join's source.
        (mapcat (fn [[i source]]
                  (let [source-path (conj join-path :stages i)]
                    (concat (for [clause (sort (lib.stage.util/stage-clause-keys source))]
                              {:path (conj source-path clause), :reason :join-source})
                            (join-issues source source-path))))
                (map-indexed vector stages)))))
   (map-indexed vector (:joins stage))))

;; A window can depend on sort order and return multiple rows. Saved aggregations can expand into windows.
(defn- window-or-saved-aggregation? [expression]
  (or (lib.schema.aggregation/window-aggregation-expression? expression)
      (match/match-one expression [#{:metric :measure} _ _] true)))

(defn single-row-summary?
  "Whether an ungrouped summary stage is known to return at most one row."
  [stage]
  (and (ungrouped-summary? stage)
       (not (some window-or-saved-aggregation? (concat (:aggregation stage) (:expressions stage))))))

(defn- sorts-by-own-aggregations?
  "Whether every sort in `stage` is by one of the stage's aggregations.
  A sort by any other expression can bring in a column, and with it an implicit join that changes what is summarized."
  [stage]
  (every? (fn [[_direction _opts expression]]
            (and (vector? expression) (= :aggregation (first expression))))
          (:order-by stage)))

(defn- redundant-clause? [stage clause reason]
  (case reason
    ;; The query processor drops field selections in summarizing stages.
    :later-stage-fields (or (seq (:aggregation stage)) (seq (:breakout stage)))
    :ungrouped-summary  (and (single-row-summary? stage)
                             (case clause
                               :order-by (sorts-by-own-aggregations? stage)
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
  [{:keys [stages]} :- ::query]
  (loop [index          0
         remaining      (seq stages)
         previous-stage nil
         diagnostics    []]
    (if-let [[stage & more] remaining]
      (let [clauses       (sort (lib.stage.util/stage-clause-keys stage))
            path          [:stages index]
            hidden        (for [clause clauses
                                :let [reason (clause-restriction index stage previous-stage clause)]
                                :when reason]
                            (cond-> {:path (conj path clause), :reason reason}
                              (redundant-clause? stage clause reason) (assoc :rewrite :remove-clause)))]
        (recur (inc index)
               more
               (if (seq clauses) stage previous-stage)
               (into diagnostics (concat hidden
                                         (when (zero? index) (join-field-issues stage))
                                         (join-issues stage path)))))
      diagnostics)))

(mu/defn remove-redundant-clauses :- ::query
  "Remove the clauses that [[hidden-clauses]] marks with a `:rewrite` of `:remove-clause`.
  The result is unchanged, and so is every stage index, since each such clause is in a stage that keeps its summary."
  [query :- ::query]
  (reduce (fn [query {:keys [path rewrite]}]
            (cond-> query
              (= :remove-clause rewrite) (update-in (pop path) dissoc (peek path))))
          query
          (hidden-clauses query)))

(ns metabase.lib.analysis
  (:require
   [metabase.lib.core :as lib]
   [metabase.lib.metadata.column :as column]
   [metabase.lib.options :as lib.options]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.expression :as lib.schema.expression]
   [metabase.util.malli.registry :as mr]))

(mr/def ::drill.dimension
  "A clicked cell's value in one of the analysis's result columns. `:column` is the column's unique key."
  [:map {:decode/normalize lib.schema.common/normalize-map}
   [:column [:ref ::lib.schema/column-unique-key]]
   [:value  :any]])

(mr/def ::drill
  "A clicked cell of an analysis's result, and what to show for it instead of the result. `:actors` lists the actors
  in the cell."
  [:map {:decode/normalize lib.schema.common/normalize-map}
   [:type       [:ref ::lib.schema.common/keyword]]
   [:dimensions [:sequential [:ref ::drill.dimension]]]])

;; this looks like the same thing as lib.schema/product-analysis, but it's
;; subtly different: the name field under habit.active is not used here while
;; it needs to be persisted, and this map accepts :drill while the other does
;; not because it's never persisted.
(mr/def ::analysis-state
  [:map {:decode/normalize lib.schema.common/normalize-map}
   [:kind         [:ref ::lib.schema.common/keyword]]
   [:granularity  [:ref ::lib.schema.common/keyword]]
   [:drill        {:optional true} [:maybe [:ref ::drill]]]
   [:breakout     {:optional true} ::lib.schema/breakout]
   [:habit.values {:optional true} [:ref ::lib.schema.common/keyword]]
   [:habit.active {:optional true} [:maybe [:map {:decode/normalize lib.schema.common/normalize-map}
                                            [:conditions [:sequential [:ref ::lib.schema.expression/boolean]]]]]]])

(defn- named [clause column-name]
  (lib.options/update-options clause assoc :name column-name))

(defn- event-condition
  "`conditions`, ANDed into one boolean expression."
  [event-name conditions]
  ;; The conditions may also be filters of the base query, and a query can't repeat a `:lib/uuid`.
  (let [conditions (map lib/fresh-uuids conditions)]
    (case (count conditions)
      0 (throw (ex-info "An event must have at least one condition" {:event event-name}))
      1 (first conditions)
      (apply lib/and conditions))))

(defn add-events
  "Adds each of `events`, a map of name to a list of boolean expressions, to `base-query` as one boolean expression
  with that name: true when every one of its expressions is. Throws when an event has none."
  [base-query events]
  (reduce-kv (fn [query event-name conditions]
               (lib/expression query event-name (event-condition event-name conditions)))
             base-query
             events))

(defmulti ->mbql
  "Convert the given analysis state into MBQL."
  {:arglists '([analysis-state])}
  (fn [{:keys [kind]}] kind))

(defmethod ->mbql :default
  [{:keys [kind]}]
  (throw (ex-info "unsupported analysis kind" {:kind kind})))

(defn- habit-period-aggregation [habit-values]
  (case habit-values
    :count   (lib/count)
    :percent (lib// (lib/count)
                    (lib/window (lib/sum (lib/count))
                                {:partition-by []}))))

(defn- filter-to-cell
  "Filters the last stage of `actors-query`, which has a row per actor, to the actors in the clicked cell. Throws when
  a dimension's `:column` isn't the key of a column the stage returns."
  [actors-query dimensions]
  (reduce (fn [query {column-key :column, :keys [value]}]
            (let [col (or (column/column-with-unique-key query column-key)
                          (throw (ex-info "A drill names a column the analysis doesn't have" {:column column-key})))]
              (lib/filter query (lib/= col value))))
          actors-query
          dimensions))

(defn- project-visible-columns
  "Project the stage's visible columns, dropping each implicit-join target that an FK on the stage already carries."
  [query]
  (let [visible    (lib/visible-columns query -1)
        fk-targets (into #{} (keep :fk-target-field-id) visible)
        kept       (remove (fn [col]
                             (and (= :source/implicitly-joinable (:lib/source col))
                                  (fk-targets (:id col))))
                           visible)]
    (lib/with-fields query -1 kept)))

(defn- add-breakout-window [query breakout person-column timestamp-column]
  ;; Any temporal bucket or binning on `breakout` should applied downstream where the actors stage groups by the
  ;; window's column, not inside the "breakout" expression.
  (let [raw (-> breakout (lib/with-temporal-bucket nil) (lib/with-binning nil))
        window (lib/window (lib/first-value raw)
                           {:partition-by [(lib/ref person-column)]
                            :order-by [[(lib/is-null (lib/fresh-uuids raw)) :asc]
                                       [(lib/ref timestamp-column) :asc]]})]
    (-> query
        (lib/expression "breakout" window)
        (lib/append-stage))))

(defn- add-breakout [query column-name source-ref]
  (let [[col]   (filter #(= column-name (:lib/original-name %))
                        (lib/breakoutable-columns query))
        bucket  (some-> source-ref lib/temporal-bucket)
        binning (some-> source-ref lib/binning)]
    (lib/breakout query (cond-> col
                          bucket  (lib/with-temporal-bucket bucket)
                          binning (lib/with-binning binning)))))

(defn- drill->mbql
  "The query `drill` asks for, from `actors-query`, whose last stage has a row per actor and the columns the drill's
  dimensions name."
  [actors-query {drill-type :type, :keys [dimensions]}]
  (case drill-type
    :actors (-> (filter-to-cell actors-query dimensions) project-visible-columns)
    (throw (ex-info "unsupported drill type" {:type drill-type}))))

(defmethod ->mbql :habit
  [{:keys [base-query granularity drill breakout]
    habit-values :habit.values
    habit-active :habit.active
    person-column-key :columns.person timestamp-column-key :columns.timestamp}]
  (let [timestamp-column (column/column-with-unique-key base-query timestamp-column-key)
        person-column (column/column-with-unique-key base-query person-column-key)
        base-query (add-events base-query
                               (cond-> {}
                                 habit-active (assoc "habit.active" (:conditions habit-active))))
        actors-query (-> base-query
                         (cond-> habit-active
                           (lib/filter (lib/expression-ref base-query "habit.active")))
                         (cond-> breakout (add-breakout-window breakout person-column
                                                               timestamp-column))
                         (lib/aggregate (named (lib/distinct
                                                (lib/with-temporal-bucket timestamp-column granularity))
                                               "periods"))
                         (lib/breakout person-column)
                         (cond-> breakout (add-breakout "breakout" breakout))
                         lib/append-stage)]
    (if drill
      (drill->mbql actors-query drill)
      (-> actors-query
          (lib/aggregate (named (habit-period-aggregation habit-values) "people"))
          (cond-> breakout (add-breakout "breakout" breakout))
          (add-breakout "periods" nil)))))

(defn- lifecycle-classified [query person-column period-column]
  (let [query (lib/expression query "previous_period"
                              (lib/window (lib/lag period-column)
                                          {:partition-by [(lib/ref person-column)]
                                           :order-by [[(lib/ref period-column) :asc]]}))
        [previous] (filter #(= "previous_period" (:name %)) (lib/visible-columns query))]
    (lib/expression query "state" (lib/case [[(lib/is-null period-column) "new"]
                                             [(lib/= period-column previous) "returning"]]
                                    "resurrected"))))

(defn- with-went-quiet-fields [query]
  (lib/with-fields query
    ;; field order has to match the other branch of the union
    (sort-by (comp {"next_period" 0 "new_period" 1 "state" 2} :name)
             (for [col (lib/visible-columns query)
                   :when (not= "period" (:name col))] ; new_period replaces period
               ;; TODO: this is very stupid; don't do it this way
               (if (= (:name col) "new_period")
                 (assoc col :effective-type :type/Integer)
                 col)))))

(defn- lifecycle-went-quiet [query person-column period-column granularity]
  (let [query (lib/expression query "next_period"
                              (lib/window (lib/lead period-column)
                                          {:partition-by [(lib/ref person-column)]
                                           :order-by [[(lib/ref period-column) :asc]]}))
        [next-period] (filter #(= "next_period" (:name %)) (lib/visible-columns query))]
    (-> query
        (lib/filter (lib/!= next-period period-column))
        (lib/expression "state" "dormant")
        (lib/expression "new_period" (lib/+ period-column (lib/interval 1 granularity)))
        (with-went-quiet-fields))))

(defn- lifecycle-query [query person-column granularity breakout]
  (let [[period-column] (filter #(= "period" (:name %)) (lib/breakoutable-columns query))
        classified (lifecycle-classified query person-column period-column)
        went-quiet (lifecycle-went-quiet query person-column period-column granularity)
        ;; it needs to share the CTEs across both of these
        query (lib/union-all [classified went-quiet])
        [state-column] (filter #(= "state" (:name %)) (lib/breakoutable-columns query))]
    (-> query
        ;; TODO: filter date range, after merging analysis-api branch
        (cond-> breakout (lib/breakout breakout))
        (lib/breakout period-column)
        (lib/breakout state-column)
        (lib/aggregate (lib/* (lib/count person-column)
                              (lib/case [[(lib/= state-column "dormant") -1]] 1))))))

(defmethod ->mbql :lifecycle
  [{:keys [base-query granularity counting breakout]
    active :lifecycle.active
    person-column-key :columns.person timestamp-column-key :columns.timestamp}]
  ;; TODO: wait till the analysis API merge to factor shared stuff out here
  (let [timestamp-column (column/column-with-unique-key base-query timestamp-column-key)
        person-column (column/column-with-unique-key base-query person-column-key)
        base-query (add-events base-query
                               (cond-> {}
                                 active (assoc "lifecycle.active" (:conditions active))))
        actors-query (-> base-query
                         (cond-> active
                           (lib/filter (lib/expression-ref base-query "lifecycle.active")))
                         (cond-> breakout (add-breakout-window breakout person-column
                                                               timestamp-column))
                         (lib/aggregate (named (lib/distinct
                                                (lib/with-temporal-bucket timestamp-column
                                                  granularity)) "period"))
                         (cond-> breakout (add-breakout "breakout" breakout))
                         (lib/breakout person-column)
                         (lib/append-stage)
                         (add-breakout "period" nil))]
    ;; TODO: counting=person locked in for now; come back to this
    (lifecycle-query (lib/wrap-as-cte actors-query "actor_periods")
                     person-column granularity breakout)))


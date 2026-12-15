(ns metabase.lib.analysis
  (:require
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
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

(mr/def ::event
  [:map {:decode/normalize lib.schema.common/normalize-map}
   [:conditions [:sequential [:ref ::lib.schema.expression/boolean]]]])

;; this looks like the same thing as lib.schema/product-analysis, but it's
;; subtly different: an event's name is not used here while it needs to be
;; persisted, and this map accepts :drill while the other does not because
;; it's never persisted.
(mr/def ::analysis-state
  [:map {:decode/normalize lib.schema.common/normalize-map}
   [:kind         [:ref ::lib.schema.common/keyword]]
   [:granularity  [:ref ::lib.schema.common/keyword]]
   ;; A condition on the timestamp column. The base query doesn't have it: the planner adds it, and reads the
   ;; range's bounds from it.
   [:date-range   {:optional true} [:maybe [:ref ::lib.schema.expression/boolean]]]
   [:drill        {:optional true} [:maybe [:ref ::drill]]]
   [:breakout     {:optional true} ::lib.schema/breakout]
   [:habit.values {:optional true} [:ref ::lib.schema.common/keyword]]
   [:habit.active {:optional true} [:maybe [:ref ::event]]]
   [:cohorts.start       {:optional true} [:maybe [:ref ::event]]]
   [:cohorts.return      {:optional true} [:maybe [:ref ::event]]]
   [:cohorts.return-rule {:optional true} [:ref ::lib.schema.common/keyword]]])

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

(defn- event-rows
  "The rows of `query` that match every condition of `event`, which `query` then has as the expression `event-name`.
  Every row when there is no `event`."
  [query event-name event]
  (if event
    (let [query (add-events query {event-name (:conditions event)})]
      (lib/filter query (lib/expression-ref query event-name)))
    query))

(defn- in-date-range
  "The rows of `base-query` that `date-range` keeps. Every row when there is none."
  [base-query date-range]
  (cond-> base-query
    date-range (lib/filter date-range)))

(defn- relative-bounds
  [{:keys [value unit offset-value offset-unit options]}]
  (let [current?    (:include-current options)
        [start end] (cond
                      (neg? value) [value (if current? 0 -1)]
                      (pos? value) [(if current? 0 1) value]
                      :else        [0 0])
        moment      (fn [units-from-now]
                      (cond-> (lib/relative-datetime units-from-now unit)
                        (and offset-value offset-unit) (lib/+ (lib/interval offset-value offset-unit))))]
    {:start (moment start), :end (moment end), :unit unit}))

(defn- specific-bounds
  [[operator _options _column from to] with-time?]
  (when-let [to (case operator
                  :=       from
                  :between to
                  nil)]
    {:start from, :end to, :unit (if with-time? :minute :day)}))

(defn date-range-bounds
  "The first and the last unit of time that `date-range` keeps. `date-range` is a condition on a temporal column of
  `query`. `:start` and `:end` are each an expression for a moment, and the range is every `:unit` from the one
  `:start` is in to the one `:end` is in.

  nil for a range that is open on a side or isn't one span, like one that leaves out the weekends."
  [query date-range]
  (or (some-> (lib/relative-date-filter-parts query -1 date-range) relative-bounds)
      (when-let [{:keys [with-time?]} (lib/specific-date-filter-parts query -1 date-range)]
        (specific-bounds date-range with-time?))))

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
  [{:keys [base-query date-range granularity drill breakout]
    habit-values :habit.values
    habit-active :habit.active
    person-column-key :columns.person timestamp-column-key :columns.timestamp}]
  (let [base-query (in-date-range base-query date-range)
        timestamp-column (column/column-with-unique-key base-query timestamp-column-key)
        person-column (column/column-with-unique-key base-query person-column-key)
        actors-query (-> (event-rows base-query "habit.active" habit-active)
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

(defn- joined-columns
  "The columns `query` returns, as a query that joins it under `join-alias` sees them."
  [query join-alias]
  (map #(lib/with-join-alias % join-alias)
       (lib/returned-columns (lib/append-stage query))))

(defn- as-cte
  "A query that reads `query` as a CTE named `cte-name`."
  [query cte-name]
  ;; Fresh ids, because the CTE keeps `query`'s clauses, and the query it ends up in may have them too.
  (lib/wrap-as-cte (update query :stages lib/fresh-uuids) cte-name))

(defn- with-ctes-of
  "`query`, also declaring the CTEs `other-query` declares."
  [query other-query]
  (let [declared (into #{} (map :lib/uuid) (:ctes query))
        missing  (remove (comp declared :lib/uuid) (:ctes other-query))]
    (cond-> query
      (seq missing) (update :ctes (fnil into []) missing))))

(defn- join-query
  "Joins `joined-query` to the last stage of `query` under `join-alias`. The stage returns the joined query's
  `fields`. A CTE that `joined-query` declares moves to `query`, where other joins can read it too."
  [query joined-query join-alias strategy conditions fields]
  (lib/join (with-ctes-of query joined-query)
            ;; The CTEs leave the clause, not the joined query: on its own, a query has to declare the CTEs it reads.
            (-> (lib/join-clause joined-query conditions strategy)
                (dissoc :ctes)
                ;; The joined query shares clauses with `query`, and a query can't repeat a `:lib/uuid`.
                lib/fresh-uuids
                (lib/with-join-alias join-alias)
                (lib/with-join-fields fields))))

(defn- cohort-actors
  "A row per person and period they can be followed to, with the columns period, `cohort`, `offset`, `events`,
  `returned` and person, in that order. `offset` is how many periods after the person's cohort the period is,
  `events` is how many return events they did in it, and `returned` is 1 when they came back by the return rule,
  else 0.

  `periods` has a row per period. `starts` has a row per person, with the person and their cohort. `returns` has a
  row per person and period they did a return event in, with the person, the period and how many they did.
  `last-returns` has a row per person, with the person and the last period they did a return event in. With it, a
  person came back in every period up to that one. Without it, only in the periods they did a return event in."
  [periods starts returns last-returns granularity]
  (let [periods-stage                               (lib/append-stage periods)
        [period]                                    (lib/returned-columns periods-stage)
        [person cohort]                             (joined-columns starts "starts")
        [return-person return-period return-events] (joined-columns returns "returns")
        [last-person last-return]                   (some-> last-returns (joined-columns "last_returns"))
        returned?                                   (if last-returns
                                                      (lib/>= last-return period)
                                                      (lib/not-null return-period))]
    ;; The periods come first and the people are joined to them, not the other way round. A database without hash
    ;; joins, like H2, runs a joined query again for every row before it. That is cheap for the few periods, and
    ;; the joins after them look a person up, which an index on the person column answers.
    (-> periods-stage
        (join-query starts "starts" :inner-join [(lib/>= period cohort)] [person])
        (join-query returns "returns" :left-join [(lib/= person return-person)
                                                  (lib/= period return-period)] :none)
        (cond-> last-returns
          (join-query last-returns "last_returns" :left-join [(lib/= person last-person)] :none))
        (lib/expression "cohort" cohort)
        (lib/expression "offset" (lib/expression-clause :datetime-diff [cohort period granularity] nil))
        (lib/expression "events" (lib/coalesce return-events 0))
        (lib/expression "returned" (lib/case [[returned? 1]] 0))
        lib/append-stage)))

(defn- cohort-cells
  "A row per cohort and offset of `actors-query`, from [[cohort-actors]]: how many people can be followed that far,
  how many of them came back, and the events per person who came back in that very period."
  [actors-query granularity]
  (let [[_period cohort offset events returned] (lib/returned-columns actors-query)]
    (-> actors-query
        (lib/aggregate (named (lib/count) "cohort_size"))
        (lib/aggregate (named (lib/sum returned) "retained"))
        (lib/aggregate (named (lib// (lib/sum events) (lib/count-where (lib/> events 0))) "avg_events"))
        ;; `cohort` already is the start of a period. The bucket tells the result's readers which unit it is in.
        (lib/breakout (lib/with-temporal-bucket cohort granularity))
        (lib/breakout offset))))

(defn- cohort-drill->mbql
  "The query `drill` asks for, from `actors-query`, from [[cohort-actors]]: only the people who came back."
  [actors-query drill]
  (let [[_period _cohort _offset _events returned] (lib/returned-columns actors-query)]
    (-> actors-query
        (lib/filter (lib/= returned 1))
        (drill->mbql drill)
        ;; It is 1 in every row that is left.
        (lib/remove-field -1 returned))))

(defn- cohort-periods
  "A row per period that `date-range` keeps of `base-query`, with the period."
  [base-query period _date-range]
  ;; TODO (Denis 2026-12-14) -- only the periods that have an event. A period nobody did anything in has no cell in
  ;; any cohort, where it should have a 0. Once MBQL can make rows (QUE-1099), make a calendar here: every period
  ;; from `:start` to `:end` of `(date-range-bounds base-query date-range)`. Keep the periods that have an event for
  ;; a range with no bounds.
  (lib/breakout base-query period))

(defmethod ->mbql :cohorts
  [{:keys [base-query date-range granularity drill]
    start                :cohorts.start
    return               :cohorts.return
    return-rule          :cohorts.return-rule
    person-column-key    :columns.person
    timestamp-column-key :columns.timestamp}]
  (let [base-query    (in-date-range base-query date-range)
        person-column (column/column-with-unique-key base-query person-column-key)
        period        (-> (column/column-with-unique-key base-query timestamp-column-key)
                          (lib/with-temporal-bucket granularity))
        return-events (event-rows base-query "cohorts.return" return)
        periods       (cohort-periods base-query period date-range)
        starts        (-> (event-rows base-query "cohorts.start" start)
                          ;; Events with no person would form one more person, who never comes back: a join
                          ;; doesn't match a missing person to itself.
                          (lib/filter (lib/not-null person-column))
                          (lib/aggregate (named (lib/min period) "cohort"))
                          (lib/breakout person-column))
        or-later?     (case return-rule
                        :exactly  false
                        :or-later true
                        (throw (ex-info "unsupported return rule" {:return-rule return-rule})))
        ;; Both the returns and the last returns come from the return events. Where the database has CTEs, the
        ;; returns are one, and the last returns are read from it, not from the events again. Elsewhere, like on
        ;; H2, each is its own sub-query.
        returns-cte?  (and or-later? (lib.metadata/database-supports? base-query :stage-ctes))
        returns       (cond-> (-> return-events
                                  (lib/aggregate (named (lib/count) "events"))
                                  (lib/breakout person-column)
                                  (lib/breakout period))
                        returns-cte? (as-cte "returns"))
        last-returns  (when or-later?
                        (let [[events person period] (if returns-cte?
                                                       (cons returns (lib/returned-columns returns))
                                                       [return-events person-column period])]
                          (-> events
                              (lib/aggregate (named (lib/max period) "last_return"))
                              (lib/breakout person))))
        actors-query  (cohort-actors periods starts returns last-returns granularity)]
    (if drill
      (cohort-drill->mbql actors-query drill)
      (cohort-cells actors-query granularity))))

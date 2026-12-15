(ns metabase.lib.analysis
  (:require
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.metadata.column :as column]
   [metabase.lib.options :as lib.options]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.expression :as lib.schema.expression]
   [metabase.util.i18n :as i18n]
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

(defn- cohort-activity
  "A row per person and period of `base-query`, with the columns person, period, `starts` and `events`, then `cohort`,
  `last_return` and `last`. `starts` is how many start events and `events` how many return events the person did in
  the period. `starts` is left out when there is no `start` event, because then every event is one. With no `return`
  event, every event is a return event.

  The rest is the same in every row of a person: `cohort` is the first period they did a start event in, or nil when
  they did none, and `last_return`, there only when `or-later?`, the last period they did a return event in. `last`
  is the last period of all. They are columns here, so the queries reading the activity need no other source, and a
  database that reads a CTE again at each use reads the events fewer times.

  Rows with no person are kept: their periods are periods of the analysis too."
  [base-query person-column period start return or-later?]
  (let [query                         (add-events base-query (cond-> {}
                                                               start  (assoc "cohorts.start" (:conditions start))
                                                               return (assoc "cohorts.return" (:conditions return))))
        matching                      (fn [event-name] (lib/count-where (lib/expression-ref query event-name)))
        counts                        (-> query
                                          (cond-> start (lib/aggregate (named (matching "cohorts.start") "starts")))
                                          (lib/aggregate (named (if return (matching "cohorts.return") (lib/count))
                                                                "events"))
                                          (lib/breakout person-column)
                                          (lib/breakout period)
                                          lib/append-stage)
        [person period-column & more] (lib/returned-columns counts)
        events                        (last more)
        ;; A function, because each window needs refs of its own.
        per-person                    #(hash-map :partition-by [(lib/ref person)])] ; BT: why hash-map?
    (-> counts
        (lib/expression "cohort" (lib/window (lib/min (if start
                                                        (lib/case [[(lib/> (first more) 0) period-column]])
                                                        period-column))
                                             (per-person)))
        (cond-> or-later?
          (lib/expression "last_return" (lib/window (lib/max (lib/case [[(lib/> events 0) period-column]]))
                                                    (per-person))))
        (lib/expression "last" (lib/window (lib/max period-column) {})))))

(defn- activity-columns
  "The columns of `activity`, from [[cohort-activity]], as a map. A column the activity doesn't have is nil."
  [activity]
  (let [[person period & more] (lib/returned-columns activity)
        by-name                (into {} (map (juxt :name identity)) more)] ; BT: m/index-by
    {:person      person
     :period      period
     :starts      (by-name "starts")
     :events      (by-name "events")
     :cohort      (by-name "cohort")
     :last-return (by-name "last_return")
     :last-period (by-name "last")}))

(defn- periods-between
  "How many periods of `granularity` `to` is after `from`."
  [from to granularity]
  (lib/expression-clause :datetime-diff [from to granularity] nil)) ; BT: this looks like a missing lib expression

(defn- cohort-bounds
  "A one-row query of `activity`, from [[cohort-activity]], with the columns `first` and `last`: its first and last
  period."
  [activity]
  (let [{:keys [period]} (activity-columns activity)]
    (-> activity
        (lib/aggregate (named (lib/min period) "first"))
        (lib/aggregate (named (lib/max period) "last")))))

(def ^:private max-offsets
  "How many periods of each granularity after their cohort a Cohorts analysis can follow people: 100 years of them."
  {:day 36525, :week 5218, :month 1200})

(defn- cohort-offsets
  "A row per offset a person can be followed to, with the one column `offset`: 0, 1, ... up to how many periods of
  `granularity` the `last` period of `bounds`, from [[cohort-bounds]], is after its `first`, but at most
  [[max-offsets]]. Every offset is in it, also one nobody came back at." ; BT: is "followed to" BI jargon?
  [bounds granularity]
  (let [offsets                    (lib/sequence-query bounds (max-offsets granularity) {:column-name "offset"})
        [offset]                   (lib/returned-columns offsets)
        [first-period last-period] (joined-columns bounds "bounds")]
    (join-query offsets bounds "bounds" :inner-join
                [(lib/<= offset (periods-between first-period last-period granularity))]
                :none)))

(defn- followed-activity
  "The rows of `activity`, from [[cohort-activity]], of the people who have a cohort."
  [activity]
  (let [{:keys [person cohort]} (activity-columns activity)]
    ;; The rows without a person would form one more person, who never comes back: a join doesn't match a missing
    ;; person to itself.
    (-> activity
        (lib/filter (lib/not-null person))
        (lib/filter (lib/not-null cohort)))))

(defn- cohort-people
  "A row per person of `activity`, from [[cohort-activity]], who has a cohort, with the columns person, `cohort`,
  `max_offset` and, when `or-later?`, `return_offset`, in that order. `max_offset` is how many periods of
  `granularity` the last period of all is after the person's cohort: how far they can be followed. `return_offset` is
  how many periods their last return is after their cohort, or nil when they never came back."
  [activity or-later? granularity]
  (let [{:keys [person cohort last-period last-return]} (activity-columns activity)
        ;; The columns are the same in every row of a person.
        people                                   (-> (followed-activity activity)
                                                     (lib/aggregate (named (lib/min cohort) "cohort"))
                                                     (lib/aggregate (named (lib/max last-period) "last"))
                                                     (cond-> or-later?
                                                       (lib/aggregate (named (lib/max last-return) "last_return")))
                                                     (lib/breakout person)
                                                     lib/append-stage)
        [person cohort last-period last-return]  (lib/returned-columns people)
        query                                    (-> people
                                                     (lib/expression "max_offset"
                                                                     (periods-between cohort last-period granularity))
                                                     (cond-> or-later?
                                                       (lib/expression "return_offset"
                                                                       (periods-between cohort last-return
                                                                                        granularity))))]
    (lib/with-fields query (cond-> [person cohort (lib/expression-ref query "max_offset")]
                             or-later? (conj (lib/expression-ref query "return_offset"))))))

(defn- activity-offsets
  "A row per person of `activity`, from [[cohort-activity]], who has a cohort, and period they did something in, with
  the columns person, `offset`, `events`, `cohort` and, when `or-later?`, `last_returned`, in that order. `offset` is
  how many periods of `granularity` the period is after the person's cohort, and `last_returned` is 1 in the period
  of their last return, else 0."
  [activity or-later? granularity]
  (let [{:keys [person period events cohort last-return]} (activity-columns activity)
        query                                             (-> (followed-activity activity)
                                                              (lib/expression "offset"
                                                                              (periods-between cohort period granularity))
                                                              (cond-> or-later?
                                                                (lib/expression "last_returned"
                                                                                (lib/case [[(lib/= period last-return) 1]]
                                                                                  0))))]
    (lib/with-fields query (cond-> [person (lib/expression-ref query "offset") events cohort]
                             or-later? (conj (lib/expression-ref query "last_returned"))))))

(defn- cohort-actors
  "A row per person and offset they can be followed to, with the columns `offset`, `cohort`, `events`, `returned` and
  person, in that order. `events` is how many return events they did `offset` periods after their cohort, and
  `returned` is 1 when they came back then by the return rule, else 0.

  `offsets` is from [[cohort-offsets]], `people` from [[cohort-people]] and `offset-activity` from
  [[activity-offsets]]. With `or-later?`, a person came back at every offset up to their last return. Without it,
  only at the offsets they did a return event at."
  [offsets people offset-activity or-later?]
  (let [offsets-stage                                (lib/append-stage offsets)
        [offset]                                     (lib/returned-columns offsets-stage)
        [person cohort max-offset return-offset]     (joined-columns people "people")
        [activity-person activity-offset activity-events] (joined-columns offset-activity "activity")
        ;; ClickHouse gives the columns of a row that a left join doesn't match their default value, not NULL, so
        ;; nothing here tests a column of the activity for NULL: its `events` are 0 either way.
        events                                       #(lib/coalesce activity-events 0)
        returned?                                    (if or-later?
                                                       ;; `return_offset` comes from the inner join, so it is NULL
                                                       ;; only when the person never came back.
                                                       (lib/>= return-offset offset)
                                                       (lib/> (events) 0))]
    ;; The offsets come first and the people are joined to them, not the other way round. A database without hash
    ;; joins runs a joined query again for every row before it. That is cheap for the few offsets, and the join
    ;; after them looks a person up, which an index on the person column answers.
    (-> offsets-stage
        (join-query people "people" :inner-join [(lib/<= offset max-offset)] [person])
        (join-query offset-activity "activity" :left-join [(lib/= person activity-person)
                                                           (lib/= offset activity-offset)] :none)
        (lib/expression "cohort" cohort)
        (lib/expression "events" (events))
        (lib/expression "returned" (lib/case [[returned? 1]] 0))
        lib/append-stage)))

(defn- cohort-sizes
  "A row per cohort of `people`, from [[cohort-people]], with the columns `cohort`, `cohort_size` and `max_offset`, in
  that order: how many people it has, and how many periods they can be followed."
  [people]
  (let [stage                       (lib/append-stage people) ; BT: append-stage appends a stage and returns a query
        [_person cohort max-offset] (lib/returned-columns stage)]
    (-> stage
        (lib/aggregate (named (lib/count) "cohort_size"))
        ;; The same for everyone in a cohort: the periods from it to the last one.
        (lib/aggregate (named (lib/max max-offset) "max_offset"))
        (lib/breakout cohort))))

(defn- cohort-grid
  "A row per cohort of `sizes`, from [[cohort-sizes]], and offset of `offsets`, from [[cohort-offsets]], it can be
  followed to, with the columns `offset`, `cohort` and `cohort_size`, in that order."
  [offsets sizes]
  (let [offsets-stage                   (lib/append-stage offsets)
        [offset]                        (lib/returned-columns offsets-stage)
        [cohort cohort-size max-offset] (joined-columns sizes "cohorts")]
    (-> offsets-stage
        (join-query sizes "cohorts" :inner-join [(lib/<= offset max-offset)] :none)
        ;; Expressions, so the columns go on under their own names, not the join's: a drill names the cohort.
        (lib/expression "cohort" cohort)
        (lib/expression "cohort_size" cohort-size)
        lib/append-stage)))

(defn- cohort-returns
  "A row per cohort and offset of `offset-activity`, from [[activity-offsets]], with the columns `cohort`, `offset`,
  `returners`, `events` and, when `or-later?`, `last_returners`, in that order: how many people of the cohort did a
  return event that many periods after it, how many return events they did, and how many of them did their last one
  then."
  [offset-activity or-later?]
  (let [stage                                        (lib/append-stage offset-activity)
        [_person offset events cohort last-returned] (lib/returned-columns stage)]
    (-> stage
        ;; Not `count-where`, whose SQL sums 1s and 0.0s, so the count would come back as a decimal.
        (lib/aggregate (named (lib/sum (lib/case [[(lib/> events 0) 1]] 0)) "returners"))
        (lib/aggregate (named (lib/sum events) "events"))
        (cond-> or-later? (lib/aggregate (named (lib/sum last-returned) "last_returners")))
        (lib/breakout cohort)
        (lib/breakout offset))))

(defn- cohort-cells
  "A row per cohort and offset of `grid`, from [[cohort-grid]], with the columns `cohort`, `offset`, `cohort_size`,
  `retained` and `avg_events`: how many people can be followed that far, how many of them came back by the return
  rule, and the events per person who did a return event at that very offset. `returns` is from [[cohort-returns]].

  Each table here has a row per cohort, not per person."
  [grid returns or-later? granularity]
  (let [[offset cohort]                                                    (lib/returned-columns grid)
        [returns-cohort returns-offset returners events last-returners] (joined-columns returns "returns")
        ;; ClickHouse gives the columns of a row that a left join doesn't match their default value, not NULL, so
        ;; the counts are 0 for an offset nobody came back at either way.
        retained                                                           (if or-later?
                                                                             ;; The people whose last return is at
                                                                             ;; this offset or a later one.
                                                                             (lib/window
                                                                              (lib/sum (lib/coalesce last-returners 0))
                                                                              {:partition-by [(lib/ref cohort)]
                                                                               :order-by     [[(lib/ref offset) :desc]]})
                                                                             (lib/coalesce returners 0))
        cells                                                              (-> grid
                                                                               (join-query returns "returns" :left-join
                                                                                           [(lib/= cohort returns-cohort)
                                                                                            (lib/= offset returns-offset)]
                                                                                           :none)
                                                                               (lib/expression "retained" retained)
                                                                               (lib/expression "avg_events"
                                                                                               (lib// events returners))
                                                                               lib/append-stage)
        [offset cohort cohort-size retained avg-events]                    (lib/returned-columns cells)]
    ;; Each cohort and offset already is one row, so the aggregations only pass its values on. The breakouts give the
    ;; result its order, and the cohort its unit, which tells the result's readers what a period is.
    (-> cells
        (lib/aggregate (named (lib/max cohort-size) "cohort_size"))
        (lib/aggregate (named (lib/max retained) "retained"))
        (lib/aggregate (named (lib/max avg-events) "avg_events"))
        (lib/breakout (lib/with-temporal-bucket cohort granularity))
        (lib/breakout offset))))

(defn- cohort-drill->mbql
  "The query `drill` asks for, from `actors-query`, from [[cohort-actors]]: only the people who came back."
  [actors-query drill]
  (let [[_offset _cohort _events returned] (lib/returned-columns actors-query)]
    (-> actors-query
        (lib/filter (lib/= returned 1))
        (drill->mbql drill)
        ;; It is 1 in every row that is left.
        (lib/remove-field -1 returned))))

(def ^:private cohorts-features
  "The database features a Cohorts analysis needs."
  [:stage-ctes :row-generators :window-functions])

(defn- check-cohorts-features
  "Throws a 400 when the database of `base-query` lacks one of [[cohorts-features]]."
  [base-query]
  (when-let [missing (seq (remove #(lib.metadata/database-supports? base-query %) cohorts-features))]
    (throw (ex-info (i18n/tru "This database doesn''t support cohorts.")
                    {:status-code 400, :missing-features (vec missing)}))))

(defmethod ->mbql :cohorts
  [{:keys [base-query date-range granularity drill]
    start                :cohorts.start
    return               :cohorts.return
    return-rule          :cohorts.return-rule
    person-column-key    :columns.person
    timestamp-column-key :columns.timestamp}]
  (check-cohorts-features base-query)
  (let [base-query      (in-date-range base-query date-range)
        person-column   (column/column-with-unique-key base-query person-column-key)
        period          (-> (column/column-with-unique-key base-query timestamp-column-key)
                            (lib/with-temporal-bucket granularity))
        or-later?       (case return-rule
                          :exactly  false
                          :or-later true
                          (throw (ex-info "unsupported return rule" {:return-rule return-rule})))
        ;; The bounds, the people and the returns all read the activity, a CTE, so a database that keeps a CTE
        ;; reads the events once, and one that reads it again at each use, three times.
        activity        (as-cte (cohort-activity base-query person-column period start return or-later?) "activity")
        offsets         (cohort-offsets (cohort-bounds activity) granularity)
        people          (cohort-people activity or-later? granularity)
        offset-activity (activity-offsets activity or-later? granularity)]
    (if drill
      ;; Only the drill needs a row per person, and only for one cell.
      (cohort-drill->mbql (cohort-actors offsets people offset-activity or-later?) drill)
      (cohort-cells (cohort-grid offsets (cohort-sizes people))
                    (cohort-returns offset-activity or-later?)
                    or-later?
                    granularity))))

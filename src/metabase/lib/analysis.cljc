(ns metabase.lib.analysis
  (:require
   [malli.error :as me]
   [medley.core :as m]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.metadata.column :as column]
   [metabase.lib.options :as lib.options]
   [metabase.lib.query :as lib.query]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.expression :as lib.schema.expression]
   [metabase.lib.schema.temporal-bucketing :as lib.schema.temporal-bucketing]
   [metabase.lib.schema.visualization :as lib.schema.visualization]
   [metabase.lib.types.isa :as lib.types.isa]
   [metabase.util.i18n :as i18n]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.performance :as perf]))

(mr/def ::drill.dimension
  "A clicked cell's value in one of the analysis's result columns. `:column` is the column's unique key."
  [:map {:decode/normalize lib.schema.common/normalize-map}
   [:column [:ref ::lib.schema/column-unique-key]]
   [:value  [:ref ::mu/value]]])

(mr/def ::drill
  "A clicked cell of an analysis's result, and what to show for it instead of the result. `:actors` lists the actors
  in the cell."
  [:map {:decode/normalize lib.schema.common/normalize-map}
   [:type       [:ref ::lib.schema.common/keyword]]
   [:dimensions [:sequential [:ref ::drill.dimension]]]])

(mr/def ::event
  "The rows that match every one of `:conditions`. The planner doesn't read its name."
  [:map {:decode/normalize lib.schema.common/normalize-map}
   [:name [:maybe :string]]
   [:conditions [:sequential {:min 1} ::lib.schema.expression/boolean]]])

(mr/def ::color-name
  "The name of a chart color in the palette, like \"accent0\" or \"accent-gray-light\"."
  [:re {:error/message "must be the name of a palette color, like accent0"}
   #"^accent(?:[0-7]|-gray)(?:-light|-dark)?$"])

(mr/def ::analysis.common
  "What every kind of analysis has."
  [:map {:closed true}
   [:base-query ::lib.schema/query]
   ;; A condition on a column of the base query, which the planner moves to the `:columns.timestamp` column. Only one
   ;; that Lib's date filter parts functions read is valid, which [[validate!]] checks.
   [:date-range [:ref ::lib.schema.expression/boolean]]
   [:columns.person :string]
   [:columns.timestamp :string]
   [:counting [:enum {:decode/normalize keyword} :person]]
   [:breakout {:optional true} [:maybe ::lib.schema/breakout]]
   [:drill {:optional true} [:maybe [:ref ::drill]]] ; never saved
   ;; What the user changed about the chart, which the planner doesn't read: chart settings, and palette colors by
   ;; the analysis's color slot.
   [:display.settings {:optional true} [:ref ::lib.schema.visualization/visualization-settings]]
   [:display.colors {:optional true} [:map-of
                                      ;; The keys are color slot names like "series", so they are strings. The
                                      ;; Card model reads its JSON with keyword keys, so without this an analysis
                                      ;; with a picked color wouldn't match its own schema once it's read.
                                      {:decode/normalize #(cond-> % (map? %)
                                                                  (perf/update-keys lib.schema.common/normalize-string-key))}
                                      :string [:ref ::color-name]]]])

(mr/def ::analysis
  "An analysis. Each kind has its own settings, so a setting of one kind isn't accepted on another."
  [:multi {;; Here rather than on each kind's map, because the dispatch reads `:kind`.
           :decode/normalize lib.schema.common/normalize-map
           :dispatch         (fn [analysis] (some-> (:kind analysis) keyword))
           :error/message    "Invalid analysis :kind"}
   [:habit   [:merge
              ::analysis.common
              [:map {:closed true}
               [:kind [:= {:decode/normalize keyword} :habit]]
               [:granularity [:enum {:decode/normalize keyword} :day :week]]
               [:habit.active {:optional true} [:maybe [:ref ::event]]]
               [:habit.values [:enum {:decode/normalize keyword} :count :percent]]]]]
   [:lifecycle [:merge
                ::analysis.common
                [:map {:closed true}
                 [:kind [:= {:decode/normalize keyword} :lifecycle]]
                 [:counting [:enum {:decode/normalize keyword} :person :session :event]]
                 [:granularity [:enum {:decode/normalize keyword} :day :week :month]]
                 ;; nil when the event table has no session column, so sessions can't be counted.
                 [:columns.session {:optional true} [:maybe :string]]
                 [:lifecycle.active {:optional true} [:maybe [:ref ::event]]]
                 ;; The states the chart shows. The planner doesn't read it.
                 [:lifecycle.shown [:sequential [:enum {:decode/normalize keyword}
                                                 :new :returning :resurrected :dormant]]]]]]
   [:cohorts [:merge
              ::analysis.common
              [:map {:closed true}
               [:kind [:= {:decode/normalize keyword} :cohorts]]
               [:granularity [:enum {:decode/normalize keyword} :day :week :month]]
               [:cohorts.start {:optional true} [:maybe [:ref ::event]]]
               [:cohorts.return {:optional true} [:maybe [:ref ::event]]]
               [:cohorts.return-rule [:enum {:decode/normalize keyword} :exactly :or-later]]
               [:cohorts.show-empty-periods {:optional true} :boolean]
               [:cohorts.view [:enum {:decode/normalize keyword} :table :curves]]
               [:cohorts.lines [:enum {:decode/normalize keyword} :each :average]]
               [:cohorts.x-axis [:enum {:decode/normalize keyword} :since-start :date]]
               [:cohorts.values [:enum {:decode/normalize keyword} :percent :count]]]]]])

(def ^:private common-defaults
  {:counting         :person
   :breakout         nil
   :drill            nil
   :display.settings {}
   :display.colors   {}})

(def ^:private defaults-by-kind
  {:habit     {:granularity  :day
               :habit.active nil
               :habit.values :count}
   :lifecycle {:granularity      :week
               :columns.session  nil
               :lifecycle.active nil
               :lifecycle.shown  [:new :returning :resurrected :dormant]}
   :cohorts   {:granularity                :week
               :cohorts.start              nil
               :cohorts.return             nil
               :cohorts.return-rule        :exactly
               :cohorts.show-empty-periods false
               :cohorts.view               :table
               :cohorts.lines              :each
               :cohorts.x-axis             :since-start
               :cohorts.values             :percent}})

(defn defaults
  "The settings a new analysis of `kind` starts with, apart from the ones that depend on its event table."
  [kind]
  (merge {:kind kind} common-defaults (get defaults-by-kind kind)))

(defn default-date-range
  "The date range a new analysis of `kind` starts with, as a condition on `timestamp-column`."
  [kind timestamp-column]
  (let [[value unit] (case kind
                       :habit                [-90 :day]
                       ;; They start by week, and the past 90 days usually starts and ends partway through one.
                       (:lifecycle :cohorts) [-13 :week])]
    (lib/relative-date-filter-clause timestamp-column value unit nil nil nil)))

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

(defn with-typed-date-range
  "Returns `analysis` with types added to the field refs in its date range that lack them. Lib's date filter parts
  functions, like `lib/relative-date-filter-parts`, read a column's type from its ref, so they don't recognize a date
  range on a ref without types."
  [{:keys [base-query date-range] :as analysis}]
  (cond-> analysis
    ;; In place of the stage's own filters, one of which may equal it: `lib/filter` skips a duplicate.
    date-range (assoc :date-range (-> (lib/query-stage base-query -1)
                                      (assoc :filters [date-range])
                                      (lib.query/add-types-to-fields (lib.metadata/->metadata-provider base-query))
                                      :filters
                                      first))))

(defn- date-range?
  "Whether `date-range`, a condition on a column of `base-query`, is a valid date range for an analysis."
  [base-query date-range]
  ;; A date range is one span of time, because some analyses look back from where it starts or ends: Cohorts reads
  ;; them to know which periods it observes. An exclusion, like weekends, isn't one span, but it works as a filter.
  (try
    (let [date-range (:date-range (with-typed-date-range {:base-query base-query, :date-range date-range}))]
      (boolean (or (lib/relative-date-filter-parts base-query -1 date-range)
                   (lib/specific-date-filter-parts base-query -1 date-range))))
    ;; Like a ref to an expression the base query doesn't have.
    (catch #?(:clj Exception :cljs :default) _
      false)))

(defn- invalid-date-range [date-range]
  (ex-info (i18n/tru "A date range must be relative dates or specific dates. Add other date conditions as filters.")
           {:status-code 400, :date-range date-range}))

(defn- replace-date-range-column
  "Returns `date-range` with its column ref replaced using `new-column`. The planner passes the Event time column,
  which may be different from the column the date range was set on. Throws when `date-range` isn't a [[date-range?]]."
  [base-query date-range new-column]
  (when-not (date-range? base-query date-range)
    (throw (invalid-date-range date-range)))
  ;; Every date range has its column right after its options. The operator, options, other arguments and the column's
  ;; temporal unit stay as they are.
  (let [[operator options old-column-ref & args] date-range
        unit           (:temporal-unit (lib.options/options old-column-ref))
        new-column-ref (lib/ref (lib/with-temporal-bucket new-column unit))]
    (lib/fresh-uuids (into [operator options new-column-ref] args))))

(defn- event-rows
  "The rows of `query` that match every condition of `event`, which `query` then has as the expression `event-name`.
  Every row when there is no `event`."
  [query event-name event]
  (if event
    (let [query (add-events query {event-name (:conditions event)})]
      (lib/filter query (lib/expression-ref query event-name)))
    query))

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
    {:start (moment start), :end (moment (inc end))}))

(defn- with-numeric-value
  "`date-range` with the `:last` or `:next` of a `:time-interval` as the number of units it means, which
  [[lib/relative-date-filter-parts]] reads."
  [[tag opts column value unit :as date-range]]
  (if-let [n (and (= :time-interval tag) ({:last -1, :next 1} value))]
    [tag opts column n unit]
    date-range))

(defn- one-unit-bounds
  "The bounds of `date-range` when it is `[:= column [:relative-datetime n unit]]`, which keeps the one `unit`, the
  bucket of `column`, that is `n` from the current one. A `:current` moment is the current unit of the bucket."
  [[tag _opts column moment :as date-range]]
  (when (and (= := tag) (= 4 (count date-range)))
    (let [[moment-tag _opts n moment-unit] moment
          unit                             (:unit (lib/temporal-bucket column))
          n                                (if (= :current n) 0 n)]
      (when (and (= :relative-datetime moment-tag) unit (number? n) (contains? #{nil unit} moment-unit))
        {:start (lib/relative-datetime n unit), :end (lib/relative-datetime (inc n) unit)}))))

(defn- specific-bounds
  [[operator _options _column from to] with-time?]
  (when-let [to (case operator
                  :=       from
                  :between to
                  nil)]
    {:start from
     :end   (lib/+ (lib/datetime to) (lib/interval 1 (if with-time? :minute :day)))}))

(defn date-range-bounds
  "The bounds of `date-range`, a condition on a temporal column of `query`: `:start`, the first moment it keeps, and
  `:end`, the first moment after it. Each is an expression for a moment, or a date string.

  nil for a range that is open on a side or isn't one span, like one that leaves out the weekends."
  [query date-range]
  (or (some-> (lib/relative-date-filter-parts query -1 (with-numeric-value date-range)) relative-bounds)
      (one-unit-bounds date-range)
      (when-let [{:keys [with-time?]} (lib/specific-date-filter-parts query -1 date-range)]
        (specific-bounds date-range with-time?))))

(defn- analysis-result
  "`query`, marked as computing the result of an analysis of `kind` (as opposed to a drill into one)."
  [query kind]
  (assoc query :product-analysis kind))

(defmulti ->mbql
  "Convert the given analysis state into MBQL."
  {:arglists '([analysis-state])}
  (fn [{:keys [kind]}] kind))

(defmethod ->mbql :default
  [{:keys [kind]}]
  (throw (ex-info "unsupported analysis kind" {:kind kind})))

(defn- habit-period-aggregation
  "`percent-group` are the columns a percent is a share within: none for a share of everyone."
  [habit-values percent-group]
  (case habit-values
    :count   (lib/count)
    :percent (lib// (lib/count)
                    (lib/window (lib/sum (lib/count))
                                {:partition-by percent-group}))))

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

(defn- breakout-values
  "`breakout`, a breakout, as the plain column its values are in, without any temporal bucket or binning."
  [breakout]
  (-> breakout (lib/with-temporal-bucket nil) (lib/with-binning nil) lib/fresh-uuids))

(defn- first-value-order
  "The order that has the first row with a value of `breakout`, by `timestamp-column`, before any other."
  [breakout timestamp-column]
  ;; Not a bare `is-null`: SQL Server and Oracle can't sort by a condition.
  [[(lib/case [[(lib/is-null (breakout-values breakout)) 1]] 0) :asc]
   [(lib/ref timestamp-column) :asc]])

(defn- add-first-breakout-value
  "Adds an expression called \"breakout\" to `query`: in every row of a person, the first value of `breakout` among
  that person's rows, in the order of `order-by`. Appends a stage, so that what follows can use it as a column."
  [query breakout person-column order-by]
  ;; Any temporal bucket or binning on `breakout` should applied downstream where the actors stage groups by the
  ;; window's column, not inside the "breakout" expression.
  (let [window (lib/window (lib/first-value (breakout-values breakout))
                           {:partition-by [(lib/ref person-column)]
                            :order-by     order-by
                            ;; Redshift has no default frame for an ordered window.
                            :frame        {:type :rows, :start :unbounded-preceding, :end :current-row}})]
    (-> query
        (lib/expression "breakout" window)
        (lib/append-stage))))

(defn- breakout-column
  "The column of `query` named `column-name`, with any temporal bucket and binning of `source-ref`."
  [query column-name source-ref]
  (let [[col]   (filter #(= column-name (:lib/original-name %))
                        (lib/breakoutable-columns query))
        bucket  (some-> source-ref lib/temporal-bucket)
        binning (some-> source-ref lib/binning)]
    (cond-> col
      bucket  (lib/with-temporal-bucket bucket)
      binning (lib/with-binning binning))))

(defn- add-breakout [query column-name source-ref]
  (lib/breakout query (breakout-column query column-name source-ref)))

(defn- remove-extraction-bucket
  "`source-ref`, a breakout, without its temporal bucket when that is an extraction, like `:day-of-week`. For breaking
  out by a column that a stage before has bucketed already: an extraction can't be taken again from the integers it
  gave. A truncation, like `:month`, stays: it gives the same values again and tells the result's readers the unit."
  [source-ref]
  (cond-> source-ref
    (contains? lib.schema.temporal-bucketing/datetime-integer-extraction-units
               (:unit (lib/temporal-bucket source-ref)))
    (lib/with-temporal-bucket nil)))

(defn- drill->mbql
  "The query `drill` asks for, from `actors-query`, whose last stage has a row per actor and the columns the drill's
  dimensions name."
  [actors-query {drill-type :type, :keys [dimensions]}]
  (case drill-type
    :actors (-> (filter-to-cell actors-query dimensions) project-visible-columns)
    (throw (ex-info "unsupported drill type" {:type drill-type}))))

(def ^:private features-by-kind
  {:habit     [:nested-queries :expressions :window-functions]
   :lifecycle [:stage-ctes :set-operations/union-all :window-functions :expressions/datetime :date-arithmetics
               :datetime-diff]
   :cohorts   [:stage-ctes :row-generators :window-functions :expressions/datetime
               :date-arithmetics/expression-amount]})

(defn required-features
  "The database features an analysis of `kind` needs. A database that lacks one of them can't run it."
  [kind]
  (get features-by-kind kind []))

(defn- check-features
  "Throws a 400 when the database of `base-query` lacks one of the [[required-features]] of `kind`."
  [base-query kind]
  (when-let [missing (seq (remove #(lib.metadata/database-supports? base-query %) (required-features kind)))]
    (throw (ex-info (i18n/tru "This database doesn''t support this kind of analysis.")
                    {:status-code 400, :missing-features (vec missing)}))))

(defn- resolve-inputs
  "What every planner needs from `analysis`: `:timestamp-column` and `:person-column`, its role columns, and its
  `:date-range` on the Event time column. Throws when the database can't run the analysis, or the base query lacks a
  role column."
  [{:keys [kind base-query date-range]
    person-column-key :columns.person, timestamp-column-key :columns.timestamp}]
  (check-features base-query kind)
  (let [timestamp-column (or (column/column-with-unique-key base-query timestamp-column-key)
                             (throw (ex-info (i18n/tru "Couldn''t find the Event time column")
                                             {:status-code 400, :column timestamp-column-key})))
        person-column    (or (column/column-with-unique-key base-query person-column-key)
                             (throw (ex-info (i18n/tru "Couldn''t find the Person column")
                                             {:status-code 400, :column person-column-key})))]
    {:timestamp-column timestamp-column
     :person-column    person-column
     :date-range       (when date-range
                         (replace-date-range-column base-query date-range timestamp-column))}))

(defn- in-date-range
  "The rows of `base-query` that `date-range` keeps. Every row when there is none."
  [base-query date-range]
  (cond-> base-query
    date-range (lib/filter date-range)))

(defmethod ->mbql :habit
  [{:keys [base-query granularity drill breakout]
    habit-values :habit.values
    habit-active :habit.active
    :as          analysis}]
  (let [{:keys [date-range timestamp-column person-column]} (resolve-inputs analysis)
        actors-query (-> (in-date-range base-query date-range)
                         (event-rows "habit.active" habit-active)
                         (cond-> breakout (add-first-breakout-value breakout person-column
                                                                    (first-value-order breakout timestamp-column)))
                         (lib/aggregate (named (lib/distinct
                                                (lib/with-temporal-bucket timestamp-column granularity))
                                               "periods"))
                         (lib/breakout person-column)
                         (cond-> breakout (add-breakout "breakout" breakout))
                         lib/append-stage)]
    (if drill
      (drill->mbql actors-query drill)
      (let [breakout      (some-> breakout remove-extraction-bucket)
            percent-group (if breakout
                            [(lib/ref (breakout-column actors-query "breakout" breakout))]
                            [])]
        (-> actors-query
            (lib/aggregate (named (habit-period-aggregation habit-values percent-group) "people"))
            (cond-> breakout (add-breakout "breakout" breakout))
            (add-breakout "periods" nil)
            (analysis-result :habit))))))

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
  "A row per `person-column` and `period` of `base-query`, with the columns person, period, `starts` and `events`,
  then `cohort`, `last_return` and `last`. `starts` is how many `start` events and `events` how many `return` events
  the person did in the period. `starts` is left out when there is no `start` event, because then every event is one.
  With no `return` event, every event is a return event.

  The rest is the same in every row of a person: `cohort` is the first period they did a start event in, or nil when
  they did none, and `last_return`, there only when `or-later?`, the last period they did a return event in. `last`,
  there only when `last?`, is the last period of all. They are columns here, so the queries reading the activity need
  no other source, and a database that reads a CTE again at each use reads the events fewer times.

  Rows with no person are kept: their periods are periods of the analysis too."
  [base-query person-column period {:keys [start return or-later? last?]}]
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
        per-person                    (fn [] {:partition-by [(lib/ref person)]})]
    (-> counts
        (lib/expression "cohort" (lib/window (lib/min (if start
                                                        (lib/case [[(lib/> (first more) 0) period-column]])
                                                        period-column))
                                             (per-person)))
        (cond-> or-later?
          (lib/expression "last_return" (lib/window (lib/max (lib/case [[(lib/> events 0) period-column]]))
                                                    (per-person))))
        (cond-> last?
          (lib/expression "last" (lib/window (lib/max period-column) {}))))))

(defn- activity-columns
  "The columns of `activity`, from [[cohort-activity]], as a map. A column the activity doesn't have is nil."
  [activity]
  (let [[person period & more] (lib/returned-columns activity)
        by-name                (m/index-by :name more)]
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
  (lib/expression-clause :datetime-diff [from to granularity] nil))

(defn- cohort-bounds
  "A one-row query of `activity`, from [[cohort-activity]], with the columns `first` and `last`: its first and last
  period."
  [activity]
  (let [{:keys [period]} (activity-columns activity)]
    (-> activity
        (lib/aggregate (named (lib/min period) "first"))
        (lib/aggregate (named (lib/max period) "last")))))

(defn- range-moment
  "`bound`, a `:start` or `:end` of [[date-range-bounds]], as an expression of its own. A date string becomes a
  datetime, because some databases, like ClickHouse, don't take a string where a datetime goes."
  [bound]
  (if (string? bound)
    (lib/datetime bound)
    (lib/fresh-uuids bound)))

(defn- observed-until
  "The last moment of the date range with the bounds `range-bounds`, from [[date-range-bounds]]: the last moment an
  analysis observes, unless its data ends earlier. It can be after now, like in a simulation's data."
  [{:keys [end]}]
  (lib/+ (range-moment end) (lib/interval -1 :second)))

(def ^:private max-offsets
  "How many periods of each granularity after it a Cohorts analysis can observe a cohort: 100 years of them."
  {:day 36525, :week 5218, :month 1200})

(defn- cohort-offsets
  "A row per offset a cohort can be observed at, with the one column `offset`: 0, 1, ... up to how many periods of
  `granularity` the `last` period of `bounds`, from [[cohort-bounds]], is after its `first`, but at most
  [[max-offsets]]. Every offset is in it, also one nobody came back at."
  [bounds granularity]
  (let [offsets                    (lib/sequence-query bounds (max-offsets granularity) {:column-name "offset"})
        [offset]                   (lib/returned-columns offsets)
        [first-period last-period] (joined-columns bounds "bounds")]
    (join-query offsets bounds "bounds" :inner-join
                [(lib/<= offset (periods-between first-period last-period granularity))]
                :none)))

(defn- range-offsets
  "A row per offset a cohort can be observed at, with the one column `offset`: 0, 1, ... up to how many periods of
  `granularity` the date range with the bounds `range-bounds` spans, from [[date-range-bounds]], but at most
  [[max-offsets]]. `mp` is where the query gets its metadata."
  [mp {:keys [start], :as range-bounds} granularity]
  (let [offsets  (lib/sequence-query mp (max-offsets granularity) {:column-name "offset"})
        [offset] (lib/returned-columns offsets)]
    ;; One more, because the range can start inside the first cohort's period. Each cohort's own end comes later, in
    ;; [[cohort-grid]].
    (lib/filter offsets (lib/<= offset (lib/+ (periods-between (range-moment start)
                                                               (observed-until range-bounds)
                                                               granularity)
                                              1)))))

(defn- member-activity
  "The rows of `activity`, from [[cohort-activity]], of the people who have a cohort: the cohorts' members."
  [activity]
  (let [{:keys [person cohort]} (activity-columns activity)]
    ;; The rows without a person would form one more person, who never comes back: a join doesn't match a missing
    ;; person to itself.
    (-> activity
        (lib/filter (lib/not-null person))
        (lib/filter (lib/not-null cohort)))))

(defn- cohort-people
  "A row per person of `activity`, from [[cohort-activity]], who has a cohort, with the columns person, `cohort`,
  `max_offset` and, when `activity` has `last_return`, `return_offset`, in that order. `max_offset` is how many
  periods of `granularity` the end is after the person's cohort: the last offset they can be observed at. The end is
  the earlier of [[observed-until]] of `range-bounds`, from [[date-range-bounds]], and the `last` period of all, of
  those there are: `range-bounds` can be nil, and `activity` can be without `last`. `return_offset` is how many periods
  their last return is after their cohort, or nil when they never came back.

  With `groups`, from [[cohort-groups]], a last column `group`: the person's group."
  [activity range-bounds granularity groups]
  (let [{:keys [person cohort last-period last-return]} (activity-columns activity)
        ;; The columns are the same in every row of a person.
        people (-> (member-activity activity)
                   (lib/aggregate (named (lib/min cohort) "cohort"))
                   (cond-> last-period
                     (lib/aggregate (named (lib/max last-period) "last")))
                   (cond-> last-return
                     (lib/aggregate (named (lib/max last-return) "last_return")))
                   (lib/breakout person)
                   lib/append-stage)
        [person cohort & more] (lib/returned-columns people)
        {person-last "last", person-last-return "last_return"} (m/index-by :name more)
        ;; Functions, because each use of an offset needs refs of its own.
        end-offsets (cond-> []
                      range-bounds (conj #(periods-between cohort (observed-until range-bounds) granularity))
                      person-last  (conj #(periods-between cohort person-last granularity)))
        max-offset  (let [[to-until to-last] end-offsets]
                      (if to-last
                        (lib/case [[(lib/< (to-until) (to-last)) (to-until)]] (to-last))
                        (to-until)))
        [groups-person group] (some-> groups (joined-columns "groups"))
        query (-> people
                  ;; Everyone with a cohort did a start event, so they have a row in the groups.
                  (cond-> groups
                    (-> (join-query groups "groups" :inner-join [(lib/= person groups-person)] :none)
                        (lib/expression "group" group)))
                  (lib/expression "max_offset" max-offset)
                  (cond-> person-last-return
                    (lib/expression "return_offset" (periods-between cohort person-last-return granularity))))]
    (lib/with-fields query (cond-> [person cohort (lib/expression-ref query "max_offset")]
                             person-last-return (conj (lib/expression-ref query "return_offset"))
                             groups             (conj (lib/expression-ref query "group"))))))

(defn- cohort-groups
  "A row per person of `base-query` who did a `start` event, with the columns person and `breakout`: the value of
  `breakout` in the first of their start events that has one, or nil when none has."
  [base-query person-column timestamp-column start breakout]
  (-> (event-rows base-query "cohorts.start" start)
      (add-first-breakout-value breakout person-column (first-value-order breakout timestamp-column))
      (lib/breakout person-column)
      (add-breakout "breakout" breakout)))

(defn- activity-offsets
  "A row per person of `activity`, from [[cohort-activity]], who has a cohort, and period they did something in, with
  the columns person, `offset`, `events`, `cohort` and, when `activity` has `last_return`, `last_returned`, in that
  order. `offset` is how many periods of `granularity` the period is after the person's cohort, and `last_returned`
  is 1 in the period of their last return, else 0."
  [activity granularity]
  (let [{:keys [person period events cohort last-return]} (activity-columns activity)
        query (-> (member-activity activity)
                  (lib/expression "offset" (periods-between cohort period granularity))
                  (cond-> last-return
                    (lib/expression "last_returned" (lib/case [[(lib/= period last-return) 1]] 0))))]
    (lib/with-fields query (cond-> [person (lib/expression-ref query "offset") events cohort]
                             last-return (conj (lib/expression-ref query "last_returned"))))))

(defn- add-date-for-offset
  "Adds the expression `date` to `query`: the period `offset` periods of `granularity` after `first-period`."
  [query first-period offset granularity]
  (lib/expression query "date" (lib/datetime-add first-period offset granularity)))

(defn- cohort-actors
  "A row per person and offset they can be observed at, with the columns person, `cohort`, `offset`, `events` and
  `returned`, in that order, which is the order a drill lists them in. `events` is how many return events they did
  `offset` periods after their cohort, and `returned` is 1 when they came back then by the return rule, else 0.

  `offsets` is from [[cohort-offsets]], `people` from [[cohort-people]] and `offset-activity` from
  [[activity-offsets]]. When `people` has `return_offset`, a person came back at every offset up to their last
  return. Without it, only at the offsets they did a return event at.

  When `people` has `group`, `cohort` is the person's group, not the period they started in. With `by-date?`, a last
  column `date`: the period `offset` periods of `granularity` after the one they started in."
  [offsets people offset-activity {:keys [by-date? granularity]}]
  (let [actors (lib/append-stage offsets)
        [offset] (lib/returned-columns actors)
        [person cohort max-offset & more-of-people] (joined-columns people "people")
        {return-offset "return_offset", group "group"} (m/index-by :name more-of-people)
        [activity-person activity-offset activity-events] (joined-columns offset-activity "activity")
        ;; ClickHouse gives the columns of a row that a left join doesn't match their default value, not NULL, so
        ;; nothing here tests a column of the activity for NULL: its `events` are 0 either way.
        events #(lib/coalesce activity-events 0)
        returned? (if return-offset
                    ;; `return_offset` comes from the inner join, so it is NULL only when the person never came back.
                    (lib/>= return-offset offset)
                    (lib/> (events) 0))]
    ;; The offsets come first and the people are joined to them. A database without hash joins runs a joined query
    ;; again for every row before it. That is cheap for the few offsets, and the join after them looks a person up,
    ;; which an index on the person column answers.
    (-> actors
        (join-query people "people" :inner-join [(lib/<= offset max-offset)] :none)
        (join-query offset-activity "activity" :left-join [(lib/= person activity-person)
                                                           (lib/= offset activity-offset)] :none)
        (lib/expression "cohort" (or group cohort))
        (lib/expression "events" (events))
        (lib/expression "returned" (lib/case [[returned? 1]] 0))
        (cond-> by-date? (add-date-for-offset cohort offset granularity))
        (as-> query (lib/with-fields query (cond-> [person
                                                    (lib/expression-ref query "cohort")
                                                    offset
                                                    (lib/expression-ref query "events")
                                                    (lib/expression-ref query "returned")]
                                             by-date? (conj (lib/expression-ref query "date")))))
        lib/append-stage)))

(defn- cohort-sizes
  "A row per cohort of `people`, from [[cohort-people]], with the columns `cohort`, `cohort_size` and `max_offset`, in
  that order: how many people it has, and the last offset it can be observed at."
  [people]
  (let [sizes (lib/append-stage people)
        [_person cohort max-offset] (lib/returned-columns sizes)]
    (-> sizes
        (lib/aggregate (named (lib/count) "cohort_size"))
        ;; The same for everyone in a cohort: the periods from it to the last one.
        (lib/aggregate (named (lib/max max-offset) "max_offset"))
        (lib/breakout cohort))))

(defn- cohort-grid
  "A row per cohort of `sizes`, from [[cohort-sizes]], and offset of `offsets`, from [[cohort-offsets]], it can be
  observed at, with the columns `offset`, `cohort` and `cohort_size`, in that order. With `by-date?`, a last column
  `date`: the period `offset` periods of `granularity` after the cohort."
  [offsets sizes {:keys [by-date? granularity]}]
  (let [grid                            (lib/append-stage offsets)
        [offset]                        (lib/returned-columns grid)
        [cohort cohort-size max-offset] (joined-columns sizes "cohorts")]
    (-> grid
        (join-query sizes "cohorts" :inner-join [(lib/<= offset max-offset)] :none)
        ;; Expressions, so the columns go on under their own names, not the join's: a drill names the cohort.
        (lib/expression "cohort" cohort)
        (lib/expression "cohort_size" cohort-size)
        (cond-> by-date? (add-date-for-offset cohort offset granularity))
        lib/append-stage)))

(defn- returner-count
  "How many rows did a return event, where `events` is a row's count of them."
  [events]
  ;; Not `count-where`, whose SQL sums 1s and 0.0s, so the count would come back as a decimal.
  (lib/sum (lib/case [[(lib/> events 0) 1]] 0)))

(defn- cohort-returns
  "A row per cohort and offset of `offset-activity`, from [[activity-offsets]], with the columns `cohort`, `offset`,
  `returners`, `events` and, when `offset-activity` has `last_returned`, `last_returners`, in that order: how many
  people of the cohort did a return event that many periods after it, how many return events they did, and how many
  of them did their last one then."
  [offset-activity]
  (let [returns (lib/append-stage offset-activity)
        [_person offset events cohort & more] (lib/returned-columns returns)
        {last-returned "last_returned"} (m/index-by :name more)]
    (-> returns
        (lib/aggregate (named (returner-count events) "returners"))
        (lib/aggregate (named (lib/sum events) "events"))
        (cond-> last-returned (lib/aggregate (named (lib/sum last-returned) "last_returners")))
        (lib/breakout cohort)
        (lib/breakout offset))))

(defn- cohort-cells
  "A row per cohort and offset of `grid`, from [[cohort-grid]], with the columns `cohort`, `offset`, `cohort_size`,
  `retained`, `avg_events` and `retention`: how many people can be observed at the offset, how many of them came back
  by the return rule, the events per person who did a return event at that very offset, and `retained` as a share of
  `cohort_size`. `returns` is from [[cohort-returns]]. When it has `last_returners`, a person came back at every
  offset up to their last return.

  With `average?`, a row per offset instead, without the `cohort` column: the cohorts as one pool of people. Only
  the people of the cohorts that can be observed at an offset are in its `cohort_size`.

  With `by-date?`, `grid` has `date`, and a row is a cohort and a `date`, which comes after `cohort` in place of
  `offset`, with `offset` after it.

  With `newest-first?`, the newest cohort's rows come first. Without it, the oldest's do.

  Each table here has a row per cohort, not per person."
  [grid returns {:keys [average? by-date? newest-first? granularity]}]
  (let [[offset cohort] (lib/returned-columns grid)
        [returns-cohort returns-offset returns-returners returns-events last-returners]
        (joined-columns returns "returns")
        ;; ClickHouse gives the columns of a row that a left join doesn't match their default value, not NULL, so
        ;; the counts are 0 for an offset nobody came back at either way.
        retained (if last-returners
                   ;; The people whose last return is at this offset or a later one.
                   (lib/window (lib/sum (lib/coalesce last-returners 0))
                               {:partition-by [(lib/ref cohort)]
                                :order-by     [[(lib/ref offset) :desc]]})
                   (lib/coalesce returns-returners 0))
        cells (-> grid
                  (join-query returns "returns" :left-join
                              [(lib/= cohort returns-cohort) (lib/= offset returns-offset)]
                              :none)
                  (lib/expression "retained" retained)
                  (lib/expression "events" (lib/coalesce returns-events 0))
                  (lib/expression "returners" (lib/coalesce returns-returners 0))
                  lib/append-stage)
        [offset cohort cohort-size & more] (lib/returned-columns cells)
        [date retained events returners] (cond->> more (not by-date?) (cons nil))
        ;; A cohort and an offset already are one row, so `max` only passes its values on. The average adds the
        ;; cohorts up.
        total (if average? lib/sum lib/max)
        ;; The cohort's unit tells the result's readers what a period is. A cell of the curves by date is a cohort
        ;; and a date, which a click on it names.
        summary (-> cells
                    (cond-> by-date? (lib/aggregate (named (lib/max offset) "offset")))
                    (lib/aggregate (named (total cohort-size) "cohort_size"))
                    (lib/aggregate (named (total retained) "retained"))
                    (lib/aggregate (named (lib// (total events) (total returners)) "avg_events"))
                    (lib/aggregate (named (lib// (total retained) (total cohort-size)) "retention"))
                    (cond-> (not average?) (lib/breakout (lib/with-temporal-bucket cohort granularity)))
                    (lib/breakout (if by-date?
                                    (lib/with-temporal-bucket date granularity)
                                    offset)))
        [cohort-breakout offset-breakout] (lib/breakouts-metadata summary)]
    (cond-> summary
      newest-first? (-> (lib/order-by cohort-breakout :desc)
                        (lib/order-by offset-breakout :asc)))))

(defn- group-cells
  "A row per group and offset of `actors`, from [[cohort-actors]] of people with groups, with the columns of
  [[cohort-cells]]. `cohort` is the group. Only the people who can be observed at an offset are in its `cohort_size`.

  Unlike [[cohort-cells]], this reads a row per person and offset: a group can be nil, which a join of the groups'
  sizes to their returns wouldn't match."
  [actors breakout]
  (let [[_person _cohort offset events returned] (lib/returned-columns actors)]
    (-> actors
        (lib/aggregate (named (lib/count) "cohort_size"))
        (lib/aggregate (named (lib/sum returned) "retained"))
        (lib/aggregate (named (lib// (lib/sum events) (returner-count events)) "avg_events"))
        (lib/aggregate (named (lib// (lib/sum returned) (lib/count)) "retention"))
        ;; [[cohort-groups]] has put the breakout's binning on the groups. It can't go on again: a binning needs the
        ;; field's fingerprint, which the group lost on its way through the joins.
        (add-breakout "cohort" (lib/with-binning (remove-extraction-bucket breakout) nil))
        (lib/breakout offset))))

(defn- cohort-drill->mbql
  "The query `drill` asks for, from `actors-query`, from [[cohort-actors]]: only the people who came back."
  [actors-query drill]
  (let [[_person _cohort _offset _events returned] (lib/returned-columns actors-query)]
    (-> actors-query
        (lib/filter (lib/= returned 1))
        (drill->mbql drill)
        ;; It is 1 in every row that is left.
        (lib/remove-field -1 returned))))

(defn cohorts-lines
  "The `:cohorts.lines` of a Cohorts `analysis`, or nil when they don't apply. Only the curves have lines to pick, and
  only without a breakout: the average of all its groups is the average without it."
  [{view :cohorts.view, lines :cohorts.lines, :keys [breakout]}]
  (when (and (= view :curves) (not breakout))
    lines))

(defn cohorts-x-axis
  "The `:cohorts.x-axis` of a Cohorts `analysis`, or nil when it doesn't apply. Only the curves of each cohort have an
  x-axis to pick."
  [{x-axis :cohorts.x-axis, :as analysis}]
  (when (= (cohorts-lines analysis) :each)
    x-axis))

(defmethod ->mbql :cohorts
  [{:keys [base-query granularity drill breakout]
    view                :cohorts.view
    start               :cohorts.start
    return              :cohorts.return
    return-rule         :cohorts.return-rule
    show-empty-periods? :cohorts.show-empty-periods
    :as                 analysis}]
  (let [{:keys [date-range timestamp-column person-column]} (resolve-inputs analysis)
        base-query      (in-date-range base-query date-range)
        period          (lib/with-temporal-bucket timestamp-column granularity)
        or-later?       (case return-rule
                          :exactly  false
                          :or-later true
                          (throw (ex-info "unsupported return rule" {:return-rule return-rule})))
        range-bounds    (some->> date-range (date-range-bounds base-query))
        ;; The people, the returns and, for a range without bounds, the bounds all read the activity, a CTE, so a
        ;; database that keeps a CTE reads the events once, and one that reads it again at each use, two or three
        ;; times. A breakout's groups read the events again. Without bounds, the cohorts are observed up to the last
        ;; period of all. With them, also, unless the empty periods after it are shown: in real data, a stretch with
        ;; no events at all means that the data stops.
        activity        (as-cte (cohort-activity base-query person-column period
                                                 {:start     start
                                                  :return    return
                                                  :or-later? or-later?
                                                  :last?     (not (and range-bounds show-empty-periods?))})
                                "activity")
        offsets         #(if range-bounds
                           (range-offsets activity range-bounds granularity)
                           (cohort-offsets (cohort-bounds activity) granularity))
        groups          (when breakout
                          (cohort-groups base-query person-column timestamp-column start breakout))
        dates           {:by-date? (= (cohorts-x-axis analysis) :date), :granularity granularity}
        people          (cohort-people activity range-bounds granularity groups)
        offset-activity (activity-offsets activity granularity)
        actors          #(cohort-actors (offsets) people offset-activity dates)
        sizes           #(cohort-sizes people)]
    (if drill
      ;; The drill needs a row per person, but only for one cell.
      (cohort-drill->mbql (actors) drill)
      (-> (if breakout
            (group-cells (actors) breakout)
            (cohort-cells (cohort-grid (offsets) (sizes) dates)
                          (cohort-returns offset-activity)
                          (assoc dates
                                 :average?      (= (cohorts-lines analysis) :average)
                                 ;; So that a row limit leaves out the table's oldest cohorts, not the newest. The
                                 ;; curves draw their lines, and stack their areas, in the order of the rows: the
                                 ;; oldest first.
                                 :newest-first? (not= view :curves))))
          (analysis-result :cohorts)))))

(defn- one-sided-bounds
  "The bounds of `date-range`, a condition on a temporal column of `query`, like [[date-range-bounds]] has them, but for
  a range that is open on a side, which has no `:start` or no `:end`."
  [query date-range]
  (when-let [{:keys [operator with-time?]} (lib/specific-date-filter-parts query -1 date-range)]
    (let [[_operator _options _column moment] date-range]
      (case operator
        :> {:start (lib/+ (lib/datetime moment) (lib/interval 1 (if with-time? :minute :day)))}
        :< {:end moment}
        nil))))

(defn- range-conditions
  "Conditions for where `period`, a column with the first moment of a period of `granularity`, lies to the date range
  with the bounds `range-bounds`, as a map: it ends `:before` the range or `:not-before` it, and it starts `:after` the
  range or `:not-after` it. Without the ones for a side the range is open on."
  [period {:keys [start end], :as range-bounds} granularity]
  (let [;; Its last moment, or its last day when the events only have dates. Not the first one after it: `>` a relative
        ;; moment of a unit, like this week, is `>=` the unit after it.
        until (lib/interval -1 (if (lib.types.isa/date-without-time? period) :day :second))
        last-moment #(lib/+ (lib/datetime-add period 1 granularity) (lib/fresh-uuids until))]
    (cond-> {}
      start (assoc :before     (lib/< (last-moment) (range-moment start))
                   :not-before (lib/>= (last-moment) (range-moment start)))
      ;; Against the last moment of the range, not the first one after it: SQLite compares dates as strings, and a
      ;; day comes before its own midnight.
      end   (assoc :after      (lib/> period (observed-until range-bounds))
                   :not-after  (lib/<= period (observed-until range-bounds))))))

(defn- shown-conditions
  "The [[range-conditions]] for a part of `period` to be in the date range: the result has a row for it only then."
  [period range-bounds granularity]
  (keep (range-conditions period range-bounds granularity) [:not-before :not-after]))

(defn- shown-value-order
  "The order that has the first row with a value of `breakout`, by `timestamp-column`, in the periods that are shown
  before any other, then the last row with one before those periods."
  [breakout timestamp-column range-bounds granularity]
  (if (perf/empty? range-bounds)
    (first-value-order breakout timestamp-column)
    (let [period                 (lib/with-temporal-bucket timestamp-column granularity)
          {:keys [before after]} (range-conditions period range-bounds granularity)
          [shown & more]         (shown-conditions period range-bounds granularity)]
      [[(lib/case (cond-> [[(lib/is-null (breakout-values breakout)) 2]]
                    after  (conj [after 3])
                    before (conj [before 1]))
          0)
        :asc]
       ;; The same in every row that isn't shown, so the next one orders those.
       [(lib/case [[(if more (apply lib/and shown more) shown) (lib/ref timestamp-column)]]) :asc]
       [(lib/ref timestamp-column) :desc]])))

(defn- session-column
  "The Session column of a Lifecycle `analysis`. Throws when the base query lacks it."
  [{:keys [base-query] session-column-key :columns.session}]
  (or (some->> session-column-key (column/column-with-unique-key base-query))
      (throw (ex-info (i18n/tru "Couldn''t find the Session column")
                      {:status-code 400, :column session-column-key}))))

(defn- lifecycle-amount
  "What a Lifecycle `analysis` counts, as the aggregation of a person's events in a period that they add to a bar, or
  nil when they add 1, for themselves."
  [{:keys [counting] :as analysis}]
  (case counting
    :person  nil
    :session (named (lib/distinct (session-column analysis)) "sessions")
    :event   (named (lib/count) "events")))

(defn- lifecycle-activity
  "A row per person and period they were active in, from all the events of `analysis`, also those out of its date
  range, with the columns person, `breakout` when it has a breakout, the period, and its [[lifecycle-amount]]
  when it has one, in that order."
  [{:keys [base-query granularity breakout] active :lifecycle.active, :as analysis}
   {:keys [timestamp-column person-column]}
   range-bounds]
  (let [amount (lifecycle-amount analysis)]
    (-> (event-rows base-query "lifecycle.active" active)
        (lib/filter (lib/not-null person-column))
        (cond-> breakout (add-first-breakout-value
                          breakout person-column
                          (shown-value-order breakout timestamp-column range-bounds granularity))
                amount   (lib/aggregate amount))
        (lib/breakout person-column)
        (cond-> breakout (add-breakout "breakout" breakout))
        (lib/breakout (lib/with-temporal-bucket timestamp-column granularity)))))

(defn- lifecycle-columns
  "The columns of `query`, a stage that reads the [[lifecycle-activity]] of `analysis`, as a map: `:person`, `:group`,
  `:period` and `:amount`, of those it has, and `:more`, the columns added to them."
  [query analysis]
  (let [has-amount?       (some? (lifecycle-amount analysis))
        [person & others] (lib/returned-columns query)
        [group others]    (if (:breakout analysis) [(first others) (rest others)] [nil others])
        [period & others] others
        [amount more]     (if has-amount? [(first others) (rest others)] [nil others])]
    {:person person, :group group, :period period, :amount amount, :more more}))

(defn- lifecycle-window
  "`function`, a window function, over the active periods of each person, in their order."
  [function {:keys [person period]}]
  (lib/window function {:partition-by [(lib/ref person)]
                        :order-by     [[(lib/ref period) :asc]]}))

(defn- lifecycle-states
  "The person, their group when there is one, and `period`, `state` and `amount`, expressions, of each row of `query`,
  whose [[lifecycle-columns]] are `columns`. The amount is named as in `columns`, or \"amount\" without one there."
  [query {:keys [person group], :as columns} {:keys [period state amount]}]
  (let [amount-name (:name (:amount columns) "amount")
        query       (-> query
                        (lib/expression "period" period)
                        (lib/expression "state" state)
                        (lib/expression amount-name amount))]
    (lib/with-fields query (concat [person]
                                   (when group [group])
                                   (map #(lib/expression-ref query %) ["period" "state" amount-name])))))

(defn- active-states
  "The [[lifecycle-states]] of the periods in `activity`, the [[lifecycle-activity]] of `analysis`: a person is new in
  the first period they were active in, returning when they were active in the period before too, and otherwise
  resurrected."
  [activity {:keys [granularity] :as analysis}]
  (let [{:keys [period] :as columns} (lifecycle-columns activity analysis)
        query (-> activity
                  (lib/expression "previous" (lifecycle-window (lib/lag period) columns))
                  lib/append-stage)
        {:keys [period amount], [previous] :more, :as columns} (lifecycle-columns query analysis)]
    (lifecycle-states query columns
                      {:period period
                       ;; By the number of periods between, not by the date one period on: SQLite's dates are strings,
                       ;; and it writes one it added to in another format.
                       :state  (lib/case [[(lib/is-null previous) "new"]
                                          [(lib/= (periods-between previous period granularity) 1) "returning"]]
                                 "resurrected")
                       ;; Subtracting, like the dormant states do, gives both the same type: a count is unsigned in
                       ;; ClickHouse, which can't sum a union of signed and unsigned numbers.
                       :amount (if amount (lib/- amount 0) 1)})))

(defn- dormant-states
  "The [[lifecycle-states]] of the periods a person went quiet in, from `activity`, the [[lifecycle-activity]] of
  `analysis`: the period after each one they were active in, when they weren't active in it. The amount is that of the
  period they were active in, as a negative number.

  Nobody has gone quiet in a period after the last one anyone was active in: the data has just ended."
  [activity {:keys [granularity] :as analysis}]
  (let [{:keys [period] :as columns} (lifecycle-columns activity analysis)
        query (-> activity
                  (lib/expression "next" (lifecycle-window (lib/lead period) columns))
                  (lib/expression "last" (lib/window (lib/max period) {}))
                  lib/append-stage)
        {:keys [period amount], [next-period last-period] :more, :as columns} (lifecycle-columns query analysis)]
    (-> query
        (lib/filter (lib/or (lib/is-null next-period)
                            (lib/> (periods-between period next-period granularity) 1)))
        (lib/filter (lib/< period last-period))
        (lifecycle-states columns
                          {:period (lib/datetime-add period 1 granularity)
                           :state  "dormant"
                           :amount (if amount (lib/- 0 amount) -1)}))))

(defmethod ->mbql :lifecycle
  [{:keys [base-query granularity counting breakout drill] :as analysis}]
  (let [{:keys [date-range] :as inputs} (resolve-inputs analysis)
        range-bounds (when date-range
                       (or (date-range-bounds base-query date-range)
                           (one-sided-bounds base-query date-range)))
        activity     (as-cte (lifecycle-activity analysis inputs range-bounds) "actor_periods")
        states       (lib/wrap-as-cte (lib/union-all [(active-states activity analysis)
                                                      (dormant-states activity analysis)])
                                      "lifecycle")
        [person & columns]          (lib/returned-columns states)
        [group period state amount] (cond->> columns (not breakout) (cons nil))
        ;; Truncated again, which tells the result's readers the unit, and gives the periods of all states one format
        ;; in SQLite, whose dates are strings.
        period       (lib/with-temporal-bucket period granularity)
        states       (reduce lib/filter states (shown-conditions period range-bounds granularity))]
    (if drill
      (-> states
          (lib/with-fields (concat [person]
                                   (when group [group])
                                   [period state]
                                   ;; Counting people, everyone in a bar adds the same to it.
                                   (when (not= counting :person) [amount])))
          lib/append-stage
          (drill->mbql drill))
      (-> states
          (lib/aggregate (named (lib/sum amount) "value"))
          (cond-> breakout (add-breakout "breakout" (remove-extraction-bucket breakout)))
          (lib/breakout period)
          (lib/breakout state)
          (analysis-result :lifecycle)))))

(defn validate!
  "Returns `analysis`, or throws when it doesn't match the schema or its date range isn't a [[date-range?]]. Its base
  query needs a metadata provider. A column it names that the base query lacks isn't an error here, so such an
  analysis can still be opened and changed: [[->mbql]] throws for it."
  [{:keys [base-query date-range] :as analysis}]
  ;; An explicit check, because `mu/defn` doesn't check its schemas in cljs.
  (when-let [error (mr/explain ::analysis analysis)]
    (let [humanized (me/humanize error)]
      (throw (ex-info (i18n/tru "Invalid analysis: {0}" (pr-str humanized))
                      {:status-code 400, :error humanized}))))
  (when-not (date-range? base-query date-range)
    (throw (invalid-date-range date-range)))
  analysis)

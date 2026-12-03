(ns metabase.lib.analysis
  (:require
   [medley.core :as m]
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
   [:breakout     {:optional true} [:maybe [:ref ::lib.schema/breakout]]]
   [:habit.values {:optional true} [:ref ::lib.schema.common/keyword]]
   [:habit.active {:optional true} [:maybe [:map {:decode/normalize lib.schema.common/normalize-map}
                                            [:conditions [:sequential [:ref ::lib.schema.expression/boolean]]]]]]])

(defn- named [aggregation column-name]
  (lib.options/update-options aggregation assoc :name column-name))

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
              (lib/filter query (if (nil? value)
                                  (lib/is-null col)
                                  (lib/= col value)))))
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

(defn- drill->mbql
  "The query `drill` asks for, from `actors-query`, whose last stage has a row per actor and the columns the drill's
  dimensions name."
  [actors-query {drill-type :type, :keys [dimensions]}]
  (case drill-type
    :actors (-> (filter-to-cell actors-query dimensions) project-visible-columns)
    (throw (ex-info "unsupported drill type" {:type drill-type}))))

(def ^:private breakout-column-name "breakout")

(defn- breakoutable-column
  "The column named `column-name` that the last stage of `query` can break out by."
  [query column-name]
  (m/find-first #(= column-name (:lib/original-name %))
                (lib/breakoutable-columns query -1)))

(defn- first-touch
  "A window expression: on each of an actor's rows, the actor's first non-null value of `breakout`, ordered by
  `timestamp-column`."
  [breakout person-column timestamp-column]
  ;; Each use of the clause needs its own `:lib/uuid`.
  (let [value #(lib/fresh-uuids breakout)]
    (lib/window (lib/first-value (value))
                {:partition-by [(lib/ref person-column)]
                 :order-by     [[(lib/case [[(lib/is-null (value)) 1]] 0) :asc]
                                [(lib/ref timestamp-column) :asc]]})))

(defn- with-first-touch-breakout
  "Adds `breakout`'s first-touch value to the last stage of `query`, and appends a stage that can group by it. The
  window runs after the stage's filters, so it only sees the events the analysis reads."
  [query breakout person-column-key timestamp-column-key]
  (-> query
      (lib/expression breakout-column-name
                      (first-touch breakout
                                   (column/column-with-unique-key query person-column-key)
                                   (column/column-with-unique-key query timestamp-column-key)))
      lib/append-stage))

(defmethod ->mbql :habit
  [{:keys [base-query granularity drill breakout]
    habit-values :habit.values
    habit-active :habit.active
    person-column-key :columns.person timestamp-column-key :columns.timestamp}]
  (let [base-query (add-events base-query
                               (cond-> {}
                                 habit-active (assoc "habit.active" (:conditions habit-active))))
        events-query (cond-> base-query
                       habit-active (lib/filter (lib/expression-ref base-query "habit.active"))
                       breakout     (with-first-touch-breakout breakout person-column-key timestamp-column-key))
        timestamp-column (column/column-with-unique-key events-query timestamp-column-key)
        person-column (column/column-with-unique-key events-query person-column-key)
        actors-query (-> events-query
                         (lib/aggregate (named (lib/distinct
                                                (lib/with-temporal-bucket timestamp-column granularity))
                                               "periods"))
                         (lib/breakout person-column)
                         (cond-> breakout
                           (lib/breakout (breakoutable-column events-query breakout-column-name)))
                         lib/append-stage)]
    (if drill
      (drill->mbql actors-query drill)
      (let [query (lib/aggregate actors-query (named (habit-period-aggregation habit-values) "people"))]
        (cond-> (lib/breakout query (breakoutable-column query "periods"))
          breakout (lib/breakout (breakoutable-column query breakout-column-name)))))))

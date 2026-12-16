(ns metabase.lib.analysis
  (:require
   [malli.error :as me]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata.column :as column]
   [metabase.lib.options :as lib.options]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.expression :as lib.schema.expression]
   [metabase.lib.schema.visualization :as lib.schema.visualization]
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

;; this looks like the same thing as lib.schema/product-analysis, but it's
;; subtly different: the name field under habit.active is not used here while
;; it needs to be persisted, and this map accepts :drill while the other does
;; not because it's never persisted.
(mr/def ::analysis
  [:map {:closed true, :decode/normalize lib.schema.common/normalize-map}
   [:kind [:enum {:decode/normalize keyword} :habit]]
   [:base-query ::lib.schema/query]
   [:date-range :string]
   [:columns.person :string]
   [:columns.timestamp :string]
   [:drill        {:optional true} [:maybe [:ref ::drill]]] ; never saved
   [:habit.active {:optional true} [:maybe [:map {:decode/normalize lib.schema.common/normalize-map}
                                            [:name [:maybe :string]]
                                            [:conditions [:sequential {:min 1}
                                                          ::lib.schema.expression/boolean]]]]]
   [:habit.values [:enum {:decode/normalize keyword} :count :percent]]
   [:granularity [:enum {:decode/normalize keyword} :day :week]]
   [:counting [:enum {:decode/normalize keyword} :person]]
   [:breakout {:optional true} [:maybe ::lib.schema/breakout]]
   ;; What the user changed about the chart, which the planner doesn't read: chart settings, and colors by the
   ;; analysis's color slot.
   [:display.settings {:optional true} [:ref ::lib.schema.visualization/visualization-settings]]
   [:display.colors {:optional true} [:map-of
                                      ;; The keys are color slot names like "series", so they are strings. The
                                      ;; Card model reads its JSON with keyword keys, so without this an analysis
                                      ;; with a picked color wouldn't match its own schema once it's read.
                                      {:decode/normalize #(cond-> % (map? %)
                                                                  (perf/update-keys lib.schema.common/normalize-string-key))}
                                      :string :string]]])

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
  (let [timestamp-column (or (column/column-with-unique-key base-query timestamp-column-key)
                             (throw (ex-info (i18n/tru "Couldn''t find the Event time column")
                                             {:column timestamp-column-key})))
        person-column (or (column/column-with-unique-key base-query person-column-key)
                          (throw (ex-info (i18n/tru "Couldn''t find the Person column")
                                          {:column person-column-key})))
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

(defn validate!
  "Returns `analysis`, or throws when it doesn't match the schema. It doesn't check that the columns it names exist, so
  that an analysis whose column is gone can still be opened and changed: [[->mbql]] throws for those."
  [analysis]
  ;; An explicit check, because `mu/defn` doesn't check its schemas in cljs.
  (when-let [error (mr/explain ::analysis analysis)]
    (let [humanized (me/humanize error)]
      (throw (ex-info (i18n/tru "Invalid analysis: {0}" (pr-str humanized))
                      {:error humanized}))))
  analysis)

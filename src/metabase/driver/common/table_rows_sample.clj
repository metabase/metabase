(ns metabase.driver.common.table-rows-sample
  (:require
   [metabase.driver :as driver]
   [metabase.driver.util :as driver.u]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.ref :as lib.ref]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.lib.schema.order-by :as lib.schema.order-by]
   [metabase.query-processor.core :as qp]
   [metabase.query-processor.schema :as qp.schema]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.performance :as perf]
   [metabase.warehouse-schema.metadata-queries :as schema.metadata-queries]))

(def max-sample-rows
  "The maximum number of values we should return when using `table-rows-sample`. This many is probably fine for
  inferring semantic types and what-not; we don't want to scan millions of values at any rate."
  10000)

(def nested-field-sample-limit
  "Number of rows to sample for tables with nested (e.g., JSON) columns."
  500)

(mr/def ::table-rows-sample.options
  "Schema for `table-rows-sample` options"
  [:maybe
   [:map {:closed true}
    [:truncation-size {:optional true} :int]
    [:limit           {:optional true} [:maybe :int]]
    [:order-by        {:optional true} [:maybe [:sequential [:or ::lib.schema.order-by/order-by ::lib.ref/referenceable]]]]
    [:table-sample    {:optional true} [:ref ::lib.schema/stage.table-sample]]
    [:rff             {:optional true} fn?]]])

(def ^:private block-sample-limit-factor
  "The limit of a block sample, as a multiple of the sample size: a cap for an old row count estimate, which a sample of
  the expected size does not reach."
  2)

(def ^:private block-sample-min-share
  "The share of the sample size below which a block sample is too small to keep, for example after a row count estimate
  that is far too high."
  1/10)

(mu/defn block-sample-percent :- [:maybe [:double {:min 0 :max 100}]]
  "The percent of a table that a block sample reads to give about `rows` rows, from the row count estimate
  `row-count`. Nil when there is no estimate."
  [{:keys [rows row-count]} :- [:and ::driver/table-random-sample.options [:map [:rows pos-int?]]]]
  (when (some-> row-count pos?)
    (min 100.0 (/ (* 100.0 rows) row-count))))

(mu/defn table-rows-sample-query :- ::lib.schema/query
  "Returns the mbql query to query a table for sample rows. With an explicit `:limit nil` the query has no `:limit`
  clause; the query processor's default limit still applies unless the caller disables it with
  `qp/disable-max-results`."
  [mp    :- ::lib.schema.metadata/metadata-provider
   table :- ::lib.schema.metadata/table
   cols  :- [:maybe [:sequential ::lib.schema.metadata/column]]
   {:keys [truncation-size limit order-by table-sample]
    :or   {limit max-sample-rows}
    :as   _opts} :- ::table-rows-sample.options]
  (let [database             (lib.metadata/database mp)
        driver               (driver.u/database->driver database)
        col->expression-name (if (and truncation-size (driver.u/supports? driver :expressions database))
                               (into {}
                                     (comp (filter (fn [field]
                                                     ;; only do this for columns that are `:type/Text`, not for anything derived from
                                                     ;; `:type/Text`
                                                     (= ((some-fn :effective-type :base-type) field) :type/Text)))
                                           (map (juxt identity (fn [_field]
                                                                 (str (gensym "substring"))))))
                                     cols)
                               {})]
    (-> (lib/query mp table)
        (as-> $query (transduce
                      (filter col->expression-name)
                      (completing
                       (fn [query col]
                         (let [expression-name (get col->expression-name col)
                               expression      (lib/substring col 1 truncation-size)]
                           (lib/expression query expression-name expression))))
                      $query
                      cols))
        (as-> $query (lib/with-fields $query (for [col cols]
                                               (if-let [expression-name (get col->expression-name col)]
                                                 (lib/expression-ref $query expression-name)
                                                 col))))
        (lib/limit limit)
        (cond-> (seq order-by)
          (as-> $query (reduce lib/order-by $query order-by)))
        (lib/with-table-sample table-sample)
        (assoc :middleware {:format-rows?           false
                            :skip-results-metadata? true})
        (assoc-in [:info :context] :table-rows-sample)
        schema.metadata-queries/add-required-filters-if-needed)))

;;; TODO (Cam 9/30/25) -- at some point we should update this stuff to use Lib-style metadata instead of Toucan
;;; instances

(mu/defn table-rows-sample
  "Run a basic MBQL query to fetch a sample of rows of `fields` belonging to a `table`.

  Options: a map of
  `:truncation-size`: [optional] size to truncate text fields if the driver supports expressions.
  `:table-sample`: [optional] `{:percent p}`, to read the table with the driver's built-in block sample of about `p`
  percent of it. Only for a driver that implements [[metabase.driver.sql.query-processor/table-sample->honeysql]]
  (an inherited method counts).
  `:rff`: [optional] a reducing function function (a function that given initial results metadata returns a reducing
  function) to reduce over the result set in the the query-processor rather than realizing the whole collection"
  ([table  :- :metabase.warehouse-schema.schema/table
    fields :- [:sequential :metabase.warehouse-schema.schema/field]
    rff    :- ::qp.schema/rff]
   (table-rows-sample table fields rff nil))

  ([table  :- :metabase.warehouse-schema.schema/table
    fields :- [:sequential :metabase.warehouse-schema.schema/field]
    rff    :- ::qp.schema/rff
    opts   :- ::table-rows-sample.options]
   (let [database-id (:db_id table)
         mp          (lib-be/application-database-metadata-provider database-id)
         table       (lib-be/instance->metadata table :metadata/table)
         fields      (map #(lib-be/instance->metadata % :metadata/column) fields)
         query       (table-rows-sample-query mp table fields opts)]
     (qp/process-query query rff))))

(defn- counting-rff
  "`rff`, with each row it reduces counted in the volatile `counter`."
  [rff counter]
  (fn [metadata]
    (let [rf (rff metadata)]
      (fn
        ([] (rf))
        ([acc] (rf acc))
        ([acc row]
         (vswap! counter inc)
         (rf acc row))))))

(mu/defn block-sample :- [:or
                          ::driver/table-random-sample.result
                          [:map {:closed true} [:method [:= :first-rows]]]]
  "The [[metabase.driver/table-random-sample]] of a driver that implements
  [[metabase.driver.sql.query-processor/table-sample->honeysql]]: about `(:rows opts)` rows from about
  [[block-sample-percent]] of the table. Declines, so that sync reads the first rows, when the table has no row count
  estimate, or when the sample has fewer than a tenth of the rows it should have. A sample that reaches its limit of
  twice the sample size is reported as `:first-rows`."
  [table                   :- :metabase.warehouse-schema.schema/table
   fields                  :- [:maybe [:sequential :metabase.warehouse-schema.schema/field]]
   rff                     :- fn?
   {:keys [rows] :as opts} :- [:and ::driver/table-random-sample.options [:map [:rows pos-int?]]]]
  (if-let [percent (block-sample-percent opts)]
    (let [limit  (* block-sample-limit-factor rows)
          n-read (volatile! 0)
          result (table-rows-sample table fields (counting-rff rff n-read)
                                    (-> (perf/select-keys opts [:truncation-size])
                                        (assoc :table-sample {:percent percent}
                                               :limit        limit)))]
      (cond
        (< @n-read (* block-sample-min-share rows))
        {:method :first-rows}

        ;; A block sample gives its rows in storage order, so one that reaches its limit holds the start of the table
        ;; and not a sample of all of it.
        (>= @n-read limit)
        {:method :first-rows, :result result}

        :else
        {:method :block, :fraction (/ percent 100.0), :result result}))
    {:method :first-rows}))

(defmethod driver/table-rows-sample :default
  [_driver table fields rff opts]
  (table-rows-sample table fields rff opts))

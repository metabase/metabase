(ns metabase.query-processor.middleware.metrics
  (:refer-clojure :exclude [select-keys some empty? not-empty])
  (:require
   #?@(:clj
       ([metabase.api.common :refer [*is-superuser?*]]
        [metabase.request.core :as request])
       ;; for the error that takes the place of expanding a metric
       :cljs
       ([clojure.string :as str]
        [metabase.query-processor.error-type :as qp.error-type]))
   [medley.core :as m]
   [metabase.analytics-interface.core :as analytics]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.options :as lib.options]
   [metabase.lib.schema.expression :as lib.schema.expression]
   [metabase.lib.util :as lib.util]
   [metabase.lib.walk :as lib.walk]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.match :as match]
   [metabase.util.performance :refer [select-keys some empty? not-empty]]))

(defn- filters->condition
  [filters]
  (when (seq filters)
    (lib/fresh-uuids
     (if (next filters)
       (apply lib/and filters)
       (first filters)))))

(def ^:private aggregations-pred-arg
  #{:count-where
    :sum-where
    :distinct-where})

(def ^:private count-aggregations
  #{:count
    :cum-count})

(def ^:private aggregations-expr-1st-arg
  #{:avg
    :cum-sum
    :distinct
    :max
    :median
    :min
    :percentile
    :stddev
    :sum
    :var})

(defn- and-join-conditions
  [c1 c2]
  (let [c2-operator (first c2)
        c2-maybe-unwrapped (cond-> c2
                             (= :and c2-operator) (subvec 2))
        c1-operator (first c1)]
    (lib/fresh-uuids
     (if (= :and c1-operator)
       (if (= :and c2-operator)
         (into c1 c2-maybe-unwrapped)
         (conj c1 c2-maybe-unwrapped))
       (if (= :and c2-operator)
         (apply lib/and c1 c2-maybe-unwrapped)
         (lib/and c1 c2-maybe-unwrapped))))))

(defn- transform-aggregation-with-predicate
  "For `aggregation` with predicate arg, merge the predicate with the `condition` from filter. Return aggregation with
  merged condition."
  [condition aggregation]
  (assert (vector? aggregation))
  (if (empty? condition)
    aggregation
    (let [predicate-arg-index (dec (count aggregation))
          original-predicate (aggregation predicate-arg-index)
          adjusted-predicate (and-join-conditions original-predicate condition)]
      (assoc aggregation predicate-arg-index adjusted-predicate))))

(mu/defn- transform-count-aggregation :- [:or :mbql.clause/count :mbql.clause/cum-count]
  "Restrict a `:count` or `:cum-count` `aggregation`, with or without an argument, to the rows that pass `condition`."
  [condition                       :- ::lib.schema.expression/boolean
   [tag opts expr :as aggregation] :- [:or :mbql.clause/count :mbql.clause/cum-count]]
  ;; a count of a `case` still skips the NULLs of `expr` (#88988), and is 0, not NULL, for a group in which no row
  ;; passes, also after another condition wraps the `case` again (#88989)
  (-> [tag opts (lib/case [[condition (if (some? expr) expr 1)]])]
      (with-meta (meta aggregation))))

(defn- transform-share-aggregation
  [condition aggregation]
  (let [opts (lib.options/options aggregation)
        predicate (nth aggregation 2)]
    (-> (lib// (lib/count-where (and-join-conditions predicate condition))
               (lib/count-where condition))
        (lib.options/with-options opts)
        (with-meta (meta aggregation)))))

(defn- case-wrap-metric-aggregation
  [aggregation condition]
  (if (seq condition)
    (match/replace-all aggregation
      [:share & _] (transform-share-aggregation condition &match)
      [#'aggregations-pred-arg & _] (transform-aggregation-with-predicate condition &match)
      [#'count-aggregations & _] (transform-count-aggregation condition &match)
      [#'aggregations-expr-1st-arg _ arg & _] (assoc &match 2 (lib/case [[condition arg]])))
    aggregation))

(defn- metric-query-filters->aggregation
  "Entrypoint into transformation of metric aggregation into one that has case wrapped column arg."
  [metric-query]
  (if-some [filters (not-empty (lib/filters metric-query))]
    (let [aggregation-names (select-keys (last (lib/returned-columns metric-query))
                                         [:name :display-name])]
      (-> metric-query
          (lib.util/update-query-stage -1 update-in [:aggregation 0]
                                       #(-> %
                                            (case-wrap-metric-aggregation (filters->condition filters))
                                            (lib.options/update-options merge aggregation-names)))
          (lib.util/update-query-stage -1 dissoc :filters)))
    metric-query))

(defn- replace-metric-aggregation-refs [query stage-number lookup]
  (if-let [aggregations (lib/aggregations query stage-number)]
    (let [columns (lib/visible-columns query stage-number)]
      (assoc-in query [:stages stage-number :aggregation]
                (match/replace aggregations
                  [:metric _ metric-id]
                  (if-let [{replacement :aggregation, metric-name :name} (get lookup metric-id)]
                    ;; We have to replace references from the source-metric with references appropriate for
                    ;; this stage (expression/aggregation -> field, field-id to string)
                    (let [replacement (match/replace replacement
                                        [#{:expression :field :aggregation} _ _]
                                        (if-let [col (lib/find-matching-column &match columns)]
                                          (lib/ref col)
                                          ;; This is probably due to a field-id where it shouldn't be
                                          &match))]
                      (update (lib/fresh-uuids replacement)
                              1
                              #(merge
                                %
                                {:name (lib/column-name query stage-number replacement)}
                                (select-keys % [:name :display-name])
                                ;; The metric card's name is the column's display-name externally,
                                ;; overriding the inner aggregation's display-name (#58307).
                                (when metric-name {:display-name metric-name})
                                (select-keys (get &match 1) [:lib/uuid :name :display-name]))))
                    (throw (ex-info "Incompatible metric" {:match &match :lookup lookup}))))))
    query))

(defn- find-metric-ids
  [x]
  (match/match-many x
    [:metric _ (id :guard pos-int?)]
    id))

(defn- find-first-metric-id
  [x]
  (first (find-metric-ids x)))

#?(:clj
   (defn- fetch-metric
     [query card-metadata]
     (let [metric-query (->> (:dataset-query card-metadata)
                             (lib/query query)
                             ((requiring-resolve 'metabase.query-processor.preprocess/preprocess))
                             (lib/query query)
                             metric-query-filters->aggregation)]
       (if-let [aggregation (first (lib/aggregations metric-query))]
         [(:id card-metadata)
          {:query metric-query
           ;; Aggregation inherits `:name` of original aggregation used in a metric query. The original name is added
           ;; in `preprocess` above if metric is defined using unnamed aggregation.
           :aggregation aggregation
           :name (:name card-metadata)}]
         (throw (ex-info "Source metric missing aggregation" {:source metric-query}))))))

(defn- fetch-metrics
  "Preprocess the definitions of `metric-ids`, keyed by metric ID.

  Preprocessing happens as admin so user-context middleware leaves the definitions alone; the consuming query goes
  through those passes itself and sandboxes the spliced result (#76044). Sandboxing and impersonation both stand down
  for superusers, which is what `as-admin` makes us, so being one already — whether for real or inside the context an
  enclosing metric established — means there is nothing to elevate. Entering it again would only re-read the current
  user and hand out empty request-scoped caches.

  ClojureScript cannot do this, and throws an error of the type
  [[metabase.query-processor.error-type/unsupported-feature]] when `metric-ids` is not empty: the definition of a
  metric is a query that has to be preprocessed, and the preprocessing of the regular query processor is JVM-only."
  [query metric-ids]
  #?(:clj
     (let [cards (lib.metadata/bulk-metadata-or-throw query :metadata/card metric-ids)
           fetch #(not-empty (into {} (map (fn [card] (fetch-metric query card))) cards))]
       (if *is-superuser?*
         (fetch)
         (request/as-admin (fetch))))
     :cljs
     (when (seq metric-ids)
       (throw (ex-info (str "Metrics are not supported in ClojureScript: the query of a metric cannot be preprocessed"
                            " here. The query uses metric " (str/join ", " (sort metric-ids)) ".")
                       {:type       qp.error-type/unsupported-feature
                        :metric-ids (set metric-ids)})))))

(defn- fetch-referenced-metrics
  [query stage]
  (fetch-metrics query (find-metric-ids stage)))

(defn- expression-with-name-from-source
  [query agg-stage-index [_ {:lib/keys [expression-name]} :as expression]]
  (lib/expression query agg-stage-index expression-name expression))

(defn- update-metric-query-expression-names
  [metric-query unique-name-fn]
  (let [original+new-name-pairs (into []
                                      (keep (fn [[_ {:lib/keys [expression-name]}]]
                                              (let [new-name (unique-name-fn expression-name)]
                                                (when-not (= new-name expression-name)
                                                  [expression-name new-name]))))
                                      (lib/expressions metric-query))]
    (reduce
     (fn [metric-query [original-name new-name]]
       (let [expression (m/find-first (comp #{original-name} :lib/expression-name second) (lib/expressions metric-query))]
         (lib/replace-clause
          metric-query
          expression
          (lib/with-expression-name expression new-name))))
     metric-query
     original+new-name-pairs)))

(defn- temp-query-at-stage-path
  [query stage-path]
  (cond-> query
    stage-path (lib.walk/query-for-path stage-path)
    stage-path :query))

(defn- aggregation-stage-index
  [stages]
  (count (take-while (complement (comp find-metric-ids :aggregation)) stages)))

(defn- add-join-aliases
  [x source-field->join-alias]
  (match/replace x
    [:field (opts :guard (and (source-field->join-alias (:source-field opts)) (not (:join-alias opts)))) _]
    (assoc-in &match [1 :join-alias] (-> opts :source-field source-field->join-alias))))

(defn- include-implicit-joins
  [query agg-stage-index metric-query]
  (let [metric-joins (lib/joins metric-query -1)
        existing-joins (into #{}
                             (map (juxt :fk-field-id :alias))
                             (lib/joins query agg-stage-index))
        new-joins (remove (comp existing-joins (juxt :fk-field-id :alias)) metric-joins)
        source-field->join-alias (dissoc (into {} (map (juxt :fk-field-id :alias)) new-joins) nil)
        query-with-joins (reduce #(lib/join %1 agg-stage-index %2)
                                 query
                                 new-joins)]
    (lib/update-query-stage query-with-joins agg-stage-index add-join-aliases source-field->join-alias)))

(defn- splice-compatible-metrics
  "Splices in metric definitions that are compatible with the query."
  [query path expanded-stages]
  (let [agg-stage-index (aggregation-stage-index expanded-stages)]
    (if-let [lookup (->> expanded-stages
                         (drop agg-stage-index)
                         first
                         :aggregation
                         (fetch-referenced-metrics query))]
      (let [temp-query (temp-query-at-stage-path query path)
            unique-name-fn (lib/unique-name-generator
                            (map
                             (comp :lib/expression-name second)
                             (lib/expressions temp-query)))
            new-query (reduce
                       (fn [query [metric-id {metric-query :query}]]
                         (if (and (= (lib/primary-source-table-id query) (lib/primary-source-table-id metric-query))
                                  (or (= (lib/stage-count metric-query) 1)
                                      (= (:qp/stage-had-source-card (last (:stages metric-query)))
                                         (:qp/stage-had-source-card (lib/query-stage query agg-stage-index)))))
                           (let [metric-query (update-metric-query-expression-names metric-query unique-name-fn)
                                 lookup (-> lookup
                                            (assoc-in [metric-id :query] metric-query)
                                            (assoc-in [metric-id :aggregation] (first (lib/aggregations metric-query))))]
                             (as-> query $q
                               (reduce #(expression-with-name-from-source %1 agg-stage-index %2)
                                       $q (lib/expressions metric-query -1))
                               (include-implicit-joins $q agg-stage-index metric-query)
                               (replace-metric-aggregation-refs $q agg-stage-index lookup)))
                           (throw (ex-info "Incompatible metric" {:query query
                                                                  :metric metric-query}))))
                       temp-query
                       lookup)]
        (:stages new-query))
      expanded-stages)))

(defn- find-metric-transition
  "Finds an unadjusted transition between a metric source-card and the next stage."
  [query expanded-stages]
  (some (fn [[[idx-a stage-a] [_idx-b stage-b]]]
          (let [stage-a-source (:qp/stage-is-from-source-card stage-a)
                metric-metadata (some->> stage-a-source (lib.metadata/card query))]
            (when (and
                   stage-a-source
                   (not= stage-a-source (:qp/stage-is-from-source-card stage-b))
                   (= (:type metric-metadata) :metric)
                   ;; This indicates this stage has not been processed
                   ;; because metrics must have aggregations
                   ;; if it is missing, then it has been removed in this process
                   (:aggregation stage-a))
              [idx-a metric-metadata])))
        (partition-all 2 1 (m/indexed expanded-stages))))

(defn- update-metric-transition-stages
  "Adjusts source-card metrics referencing themselves in the next stage.

   The final stage of the metric is adjusted by removing:
   ```
     :aggregation
     :breakout
     :order-by
   ```

   `:fields` are added explicitly to pass previous-stage fields onto the following-stage

   The following stages will have `[:metric {} id]` clauses
   replaced with the actual aggregation of the metric."
  [query stage-path expanded-stages last-metric-stage-number metric-metadata]
  (mu/disable-enforcement
    (let [[pre-transition-stages [last-metric-stage _following-stage & following-stages]]
          (split-at last-metric-stage-number expanded-stages)
          metric-name (:name metric-metadata)
          metric-aggregation (-> last-metric-stage :aggregation first)
          stage-query (temp-query-at-stage-path query stage-path)
          stage-query (update-in stage-query
                                 [:stages last-metric-stage-number]
                                 (fn [stage]
                                   (dissoc stage :breakout :order-by :aggregation :fields :lib/stage-metadata)))
          ;; Needed for field references to resolve further in the pipeline
          stage-query (lib/with-fields stage-query last-metric-stage-number (lib/fieldable-columns stage-query last-metric-stage-number))
          new-metric-stage (lib/query-stage stage-query last-metric-stage-number)
          lookup {(:id metric-metadata)
                  {:name metric-name :aggregation metric-aggregation}}
          stage-query (replace-metric-aggregation-refs
                       stage-query
                       (inc last-metric-stage-number)
                       lookup)
          new-following-stage (lib/query-stage stage-query (inc last-metric-stage-number))
          combined-stages (vec (remove nil? (concat pre-transition-stages
                                                    [new-metric-stage new-following-stage]
                                                    following-stages)))]
      combined-stages)))

(defn- adjust-metric-stages
  "`expanded-stages` are the result of :stages from fetch-source-query.
   All source-card stages have been spliced in already.

   To adjust:

   We look for the transition between the last stage of a metric and the next stage following it.
   We adjust those two stages - as explained in `expand`.
   "
  [query path expanded-stages]
  ;; Find a transition point, if it exists
  (let [[idx metric-metadata] (find-metric-transition query expanded-stages)
        [first-stage] expanded-stages]
    (cond
      idx
      (let [new-stages (update-metric-transition-stages query path expanded-stages idx metric-metadata)]
        (recur (assoc-in query (conj path :stages) new-stages) path new-stages))

      (or (= (:lib/type first-stage) :mbql.stage/mbql)
          (and (= (:lib/type first-stage) :mbql.stage/native)
               (:qp/stage-is-from-source-card first-stage)))
      (splice-compatible-metrics query path expanded-stages)

      :else
      expanded-stages)))

(defn adjust
  "Looks for `[:metric {} id]` clause references and adjusts the query accordingly.

   Expects stages to have been processed by `fetch-source-query/resolve-source-cards`
   such that source card stages have been spliced in across the query.

   Metrics can be referenced in two scenarios:
   1. Compatible source table metrics.
      Multiple metrics can be referenced in the first stage of a query that references a `:source-table`
      Those metrics must:
      - Be single stage metrics.
      - Have the same `:source-table` as the query
   2. Metric source cards can reference themselves.
      A query built from a `:source-card` of `:type :metric` can reference itself."
  [query]
  (if-not (find-first-metric-id (:stages query))
    query
    (do
      (analytics/inc! :metabase-query-processor/metrics-adjust)
      (try
        (let [query (lib.walk/walk
                     query
                     (fn [_query path-type path stage-or-join]
                       (when (= path-type :lib.walk/join)
                         (update stage-or-join :stages #(adjust-metric-stages query path %)))))]
          (u/prog1
            (update query :stages #(adjust-metric-stages query nil %))
            (when-let [metric-id (find-first-metric-id (:stages <>))]
              (let [metric-data (-> (fetch-metrics query [metric-id])
                                    (get metric-id)
                                    u/ignore-exceptions)]
                (throw (ex-info "Failed to replace metric"
                                {:metric-id   metric-id
                                 :metric-data metric-data}))))))
        (catch #?(:clj Throwable :cljs :default) e
          (analytics/inc! :metabase-query-processor/metrics-adjust-errors)
          (throw e))))))

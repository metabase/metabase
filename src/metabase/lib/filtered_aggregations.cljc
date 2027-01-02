(ns metabase.lib.filtered-aggregations
  "Restricts an aggregation expression to the rows that pass a condition, by pushing the condition into each
  aggregation function in it. This is how a `:filtered` clause is expanded."
  (:refer-clojure :exclude [mapv])
  (:require
   [medley.core :as m]
   [metabase.lib.aggregation :as lib.aggregation]
   [metabase.lib.expression :as lib.expression]
   [metabase.lib.filter :as lib.filter]
   [metabase.lib.hierarchy :as lib.hierarchy]
   [metabase.lib.metadata.calculation :as lib.metadata.calculation]
   [metabase.lib.options :as lib.options]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.aggregation :as lib.schema.aggregation]
   [metabase.lib.schema.expression :as lib.schema.expression]
   [metabase.lib.schema.mbql-clause :as lib.schema.mbql-clause]
   [metabase.lib.util :as lib.util]
   [metabase.lib.walk :as lib.walk]
   [metabase.util.i18n :as i18n]
   [metabase.util.malli :as mu]
   [metabase.util.match :as match]
   [metabase.util.performance :refer [mapv]]))

(def ^:private aggregations-with-condition
  "Aggregations whose last argument is a condition."
  #{:count-where
    :distinct-where
    :sum-where})

(def ^:private count-aggregations
  #{:count
    :cum-count})

(def ^:private aggregations-of-expression
  "Aggregations whose first argument is the expression they aggregate, and that skip its NULLs."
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

(def ^:private aggregation-wrappers
  "Clauses that wrap an aggregation expression and read no rows of their own. A condition only has to reach the
  aggregations inside them."
  #{:offset})

(mu/defn- and-join-conditions :- ::lib.schema.expression/boolean
  [c1 :- ::lib.schema.expression/boolean
   c2 :- ::lib.schema.expression/boolean]
  (let [c2-operator        (first c2)
        c2-maybe-unwrapped (cond-> c2
                             (= :and c2-operator) (subvec 2))
        c1-operator        (first c1)]
    (lib.util/fresh-uuids
     (if (= :and c1-operator)
       (if (= :and c2-operator)
         (into c1 c2-maybe-unwrapped)
         (conj c1 c2-maybe-unwrapped))
       (if (= :and c2-operator)
         (apply lib.filter/and c1 c2-maybe-unwrapped)
         (lib.filter/and c1 c2-maybe-unwrapped))))))

(mu/defn- case-when :- :mbql.clause/case
  "A `:case` that is `expr` for the rows that pass `condition`, and NULL for the others."
  [condition :- ::lib.schema.expression/boolean
   expr      :- ::lib.schema.expression/expression]
  ;; one condition goes into every aggregation function of an expression, and each copy needs UUIDs of its own
  (lib.expression/case [[(lib.util/fresh-uuids condition) expr]]))

(mu/defn- aggregation-with-anded-condition :- ::lib.schema.mbql-clause/clause
  "`aggregation` with `condition` ANDed into the condition that it already has."
  [condition   :- ::lib.schema.expression/boolean
   aggregation :- ::lib.schema.mbql-clause/clause]
  (let [condition-index (dec (count aggregation))]
    (update aggregation condition-index and-join-conditions condition)))

(mu/defn- filtered-count-aggregation :- [:or :mbql.clause/count :mbql.clause/cum-count]
  [condition                       :- ::lib.schema.expression/boolean
   [tag opts expr :as aggregation] :- [:or :mbql.clause/count :mbql.clause/cum-count]]
  ;; a count of a `case` still skips the NULLs of `expr` (#88988), and is 0, not NULL, for a group in which no row
  ;; passes, also after another condition wraps the `case` again (#88989)
  (-> [tag opts (case-when condition (if (some? expr) expr 1))]
      (with-meta (meta aggregation))))

(mu/defn- filtered-share-aggregation :- ::lib.schema.mbql-clause/clause
  [condition                               :- ::lib.schema.expression/boolean
   [_share opts predicate :as aggregation] :- :mbql.clause/share]
  (-> (lib.expression// (lib.aggregation/count-where (and-join-conditions predicate condition))
                        (lib.aggregation/count-where (lib.util/fresh-uuids condition)))
      (lib.options/with-options opts)
      (with-meta (meta aggregation))))

(mu/defn filter-aggregation :- ::lib.schema.aggregation/aggregation
  "Aggregation expression `aggregation`, computed over only the rows that pass `condition`.

  `aggregation` must be free of `:aggregation`, `:metric` and `:measure` references and of `:filtered` clauses, so
  replace those first. Throws for them, and for an aggregation function that has no rule here."
  [aggregation :- ::lib.schema.aggregation/aggregation
   condition   :- ::lib.schema.expression/boolean]
  ;; [[match/replace-all]] works from the inside outwards, so the functions inside arithmetic and inside wrappers
  ;; like `:offset` each get the condition
  (match/replace-all aggregation
    [:share & _]
    (filtered-share-aggregation condition &match)

    [#'aggregations-with-condition & _]
    (aggregation-with-anded-condition condition &match)

    [#'count-aggregations & _]
    (filtered-count-aggregation condition &match)

    [#'aggregations-of-expression _ expr & _]
    (assoc &match 2 (case-when condition expr))

    [#'aggregation-wrappers & _]
    &match

    ;; an aggregation clause with no rule above throws, so that none can lose a condition silently
    [(tag :guard (lib.hierarchy/isa? tag ::lib.schema.aggregation/aggregation-clause-tag)) & _]
    (throw (ex-info (i18n/tru "Cannot apply a filter to the aggregation {0}" (pr-str tag))
                    {:aggregation &match
                     :condition   condition}))))

(mu/defn- aggregation-with-expanded-filtered-clauses :- ::lib.schema.aggregation/aggregation
  [query        :- ::lib.schema/query
   stage-number :- :int
   aggregation  :- ::lib.schema.aggregation/aggregation]
  ;; [[match/replace-all]] works from the inside outwards, so a `:filtered` inside another one is already expanded
  ;; when the outer one is
  (match/replace-all aggregation
    [:filtered opts wrapped condition]
    (lib.options/update-options
     (filter-aggregation wrapped condition)
     merge
     ;; the expansion stands in for the clause: `:aggregation` refs find it by UUID, and the column keeps the names
     ;; of the `:filtered` clause, which the expansion would not get by itself
     {:lib/uuid     (:lib/uuid opts)
      :name         (lib.metadata.calculation/column-name query stage-number &match)
      :display-name (lib.metadata.calculation/display-name query stage-number &match)})))

(mu/defn expand-filtered-aggregations :- ::lib.schema/query
  "Replace each `[:filtered opts aggregation condition]` clause in `query` with `aggregation`, restricted to the rows
  that pass `condition` by [[filter-aggregation]].

  Replace the `:aggregation`, `:metric` and `:measure` references in `query` first: a reference inside a `:filtered`
  clause has to be an aggregation by the time the condition is pushed into it."
  [query :- ::lib.schema/query]
  (if-not (match/match-one (:stages query) [:filtered & _] true)
    query
    (lib.walk/walk-stages
     query
     (fn [walked-query path stage]
       (let [{stage-query :query, :keys [stage-number]} (lib.walk/query-for-path walked-query path)]
         (m/update-existing stage :aggregation
                            (fn [aggregations]
                              (mapv #(aggregation-with-expanded-filtered-clauses stage-query stage-number %)
                                    aggregations))))))))

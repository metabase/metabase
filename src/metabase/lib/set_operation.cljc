(ns metabase.lib.set-operation
  "\"Set\" operations (`UNION`, `UNION ALL`) as composite MBQL 5 queries."
  (:require
   [medley.core :as m]
   [metabase.lib.metadata.calculation :as lib.metadata.calculation]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.util :as lib.schema.util]
   [metabase.lib.set-operation.view :as lib.set-operation.view]
   [metabase.lib.util :as lib.util]
   [metabase.lib.walk :as lib.walk]
   [metabase.util.i18n :as i18n]
   [metabase.util.malli :as mu]
   [metabase.util.performance :as perf]))

(defn set-operation?
  "True when `query` is a set-operation query (has `:set-operation`), not a stage pipeline."
  [query]
  (contains? query :set-operation))

(def ^{:arglists '([query branch])} query-for-branch
  "A workable query for a `branch` of `query`'s set-operation — re-exported from
  [[metabase.lib.set-operation.view/query-for-branch]]."
  lib.set-operation.view/query-for-branch)

(def ^:private keys-kept-from-first-branch
  "The properties that are kept even if branches other than first disagree on them."
  ;; Include the triple (`:name`, `:lib/original-name`, `:lib/deduplicated-name`) so that the deduplication
  ;; machinery sees a consistent view.
  #{:name :lib/original-name :lib/deduplicated-name :lib/source-column-alias :lib/desired-column-alias})

(def ^:private keys-invalid-for-set-operation-source
  #{:lib/join-alias :lib/expression-name :fk-field-id})

(defn returned-columns
  "Columns returned by a set-operation query: one per position across branches, tagged `:source/set-operation`,
  carrying the metadata the branches agree on."
  [query]
  (let [branches   (-> query :set-operation :branches)
        per-branch (perf/mapv #(lib.metadata.calculation/returned-columns (query-for-branch query %)) branches)]
    (into []
          (map-indexed
           (fn [i base-col]
             (let [cols-at-i (perf/mapv #(nth % i) per-branch)
                   ;; Start from branch-0's column and keep everything in `keys-kept-from-first-branch` plus
                   ;; anything every other branch agrees on.
                   merged    (reduce-kv (fn [acc k v]
                                          (if (or (keys-kept-from-first-branch k)
                                                  (perf/every? #(= (k %) v) (rest cols-at-i)))
                                            acc
                                            (dissoc acc k)))
                                        base-col
                                        base-col)
                   ;; Recompute after the merge so that an id-style promise doesn't outlive a dropped `:id`.
                   ref-style (if (:id merged) :original-ref-style/id :original-ref-style/name)]
               ;; Drop regardless of agreement, since overwriting `:lib/source` invalidates them.
               (-> (apply dissoc merged keys-invalid-for-set-operation-source)
                   (assoc :lib/source :source/set-operation
                          :lib/original-ref-style-for-result-metadata-purposes ref-style)))))
          (first per-branch))))

(defn- same-database? [branches]
  (apply = (map :database branches)))

(defn- check-compatible-columns [branches]
  (let [cols-per-branch (map lib.metadata.calculation/returned-columns branches)
        counts          (map count cols-per-branch)]
    (when-not (apply = counts)
      (throw (ex-info (i18n/tru "Set-operation branches must return the same number of columns.")
                      {:counts counts
                       :names (map (partial map :name) cols-per-branch)})))
    (doseq [[position cols] (map-indexed vector (apply map vector cols-per-branch))
            :let [effective-types (map :effective-type cols)]]
      (when-not (apply = effective-types)
        (throw (ex-info (i18n/tru "Set-operation branches must share the same :effective-type at each column position.")
                        {:position position, :effective-types effective-types}))))))

(defn- same-query?
  "Whether CTE bodies `x` and `y` differ at most in the `:lib/uuid`s of their clauses."
  [x y]
  (letfn [(comparable [body]
            (-> body
                (lib.walk/walk (fn [_query path-type _path node]
                                 (when (= path-type :lib.walk/stage)
                                   (lib.schema.util/indexed-aggregation-refs-for-stage node))))
                lib.schema.util/remove-lib-uuids))]
    (or (= x y)
        (= (comparable x) (comparable y)))))

(defn- distinct-ctes
  "`ctes` without repetitions. CTEs with the same `:lib/uuid` must have the same body. The first of them is kept, with
  its `:cte-name`."
  [ctes]
  (let [firsts    (into [] (m/distinct-by :lib/uuid) ctes)
        uuid->cte (m/index-by :lib/uuid firsts)]
    (doseq [cte  ctes
            :let [known (uuid->cte (:lib/uuid cte))]]
      (when-not (same-query? (:query known) (:query cte))
        (throw (ex-info (i18n/tru "Set-operation branches declare different CTEs with the same :lib/uuid.")
                        {:ctes [known cte]}))))
    firsts))

(defn- with-distinct-uuids
  "`query-likes`, with fresh `:lib/uuid`s for each one that repeats a `:lib/uuid` of an earlier one."
  [query-likes]
  (second (reduce (fn [[taken acc] query-like]
                    (let [uuids (lib.schema.util/collect-uuids query-like)]
                      [(into taken uuids)
                       (conj acc (cond-> query-like
                                   (perf/some taken uuids) lib.util/fresh-uuids-preserving-refs))]))
                  [#{} []]
                  query-likes)))

(defn- lift-ctes
  "Move every CTE declared in a branch of the set-operation `query`, at any depth, to `query` itself, each once. The CTEs
  keep their `:lib/uuid`s, by which stages refer to them. A CTE body or a branch that repeats a clause of an earlier one
  gets fresh `:lib/uuid`s for its clauses."
  [query]
  (let [declared (volatile! [])
        query    (lib.walk/walk-query-likes query
                                            (fn [{:keys [ctes], :as query-like} _path]
                                              (when (seq ctes)
                                                (vswap! declared into ctes)
                                                (dissoc query-like :ctes))))
        ctes     (distinct-ctes @declared)
        ;; A CTE or a branch can repeat the clauses of another one, for example of the query it was made from.
        [bodies branches] (split-at (count ctes)
                                    (with-distinct-uuids (concat (map :query ctes)
                                                                 (-> query :set-operation :branches))))]
    (cond-> (assoc-in query [:set-operation :branches] (vec branches))
      (seq ctes) (assoc :ctes (perf/mapv #(assoc %1 :query %2) ctes bodies)))))

(mu/defn set-operation :- ::lib.schema/query
  "Build a set-operation query combining `branches` with `op` (`:union-all` or `:union`). Branches must share the
  same `:database`, return the same number of columns, and agree on each column's `:effective-type`. If they declare
  CTEs with the same `:lib/uuid`, those must have the same body.

  `:database` and `:lib/metadata` are stripped from each branch — the outer query owns them, like `wrap-as-cte` does
  with CTE bodies. The result also declares all the CTEs of the branches, each once. A branch or CTE body that repeats a
  `:lib/uuid` of an earlier one, like a query used as a branch twice, gets fresh ones."
  [op       :- [:ref :metabase.lib.schema/set-operation.op]
   branches :- [:sequential {:min 1} [:ref ::lib.schema/query]]]
  (when (perf/empty? branches)
    (throw (ex-info (i18n/tru "Set-operation needs at least one branch.") {})))
  (when-not (same-database? branches)
    (throw (ex-info (i18n/tru "Set-operation branches must target the same database.")
                    {:databases (perf/mapv :database branches)})))
  (check-compatible-columns branches)
  (let [head (first branches)]
    (-> {:lib/type      :mbql/query
         :database      (:database head)
         :set-operation {:op op, :branches (perf/mapv #(dissoc % :database :lib/metadata) branches)}}
        (cond-> (:lib/metadata head) (assoc :lib/metadata (:lib/metadata head)))
        lift-ctes)))

(defn union-all
  "Sugar: `UNION ALL` of `branches`."
  [branches]
  (set-operation :union-all branches))

(defn union
  "Sugar: `UNION` of `branches`."
  [branches]
  (set-operation :union branches))

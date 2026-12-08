(ns metabase.lib.set-operation
  "\"Set\" operations (`UNION`, `UNION ALL`) as composite MBQL 5 queries."
  (:require
   [metabase.lib.metadata.calculation :as lib.metadata.calculation]
   [metabase.lib.schema :as lib.schema]
   [metabase.util.i18n :as i18n]
   [metabase.util.malli :as mu]
   [metabase.util.performance :as perf]))

(defn set-operation?
  "True when `query` is a set-operation query (has `:set-operation`), not a stage pipeline."
  [query]
  (contains? query :set-operation))

(defn query-for-branch
  "A workable query for a `branch` of `query`'s set-operation, with the outer's `:database` and `:lib/metadata`
  re-attached so the branch can be resolved in isolation."
  [query branch]
  (merge (perf/select-keys query [:database :lib/metadata]) branch))

(def ^:private keys-kept-from-first-branch
  "The properties that are kept even if branches other than first disagree on them."
  #{:name :lib/source-column-alias :lib/desired-column-alias})

(defn returned-columns
  "Returned columns of a set-operation query.

  Position-wise: start from branch-0's column, keep branch-0's values for [[keys-kept-from-first-branch]], retag
  `:lib/source` as `:source/set-operation`, and keep every other property only if every branch agrees; otherwise drop
  it. `:lib/original-ref-style-for-result-metadata-purposes` is recomputed from the merged `:id`: present ⇒ `:id`,
  absent ⇒ `:name`, since the agreement rule would otherwise leave an `:original-ref-style/id` promise with no `:id`
  to back it. Assumes construction has already enforced equal column counts and matching `:effective-type` per
  position."
  [query]
  (let [branches   (-> query :set-operation :branches)
        per-branch (perf/mapv #(lib.metadata.calculation/returned-columns (query-for-branch query %)) branches)]
    (into []
          (map-indexed
           (fn [i base-col]
             (let [cols-at-i (perf/mapv #(nth % i) per-branch)
                   merged    (reduce-kv (fn [acc k v]
                                          (if (or (keys-kept-from-first-branch k)
                                                  (perf/every? #(= (k %) v) (rest cols-at-i)))
                                            acc
                                            (dissoc acc k)))
                                        base-col
                                        base-col)
                   ref-style (if (:id merged) :original-ref-style/id :original-ref-style/name)]
               (assoc merged
                      :lib/source :source/set-operation
                      :lib/original-ref-style-for-result-metadata-purposes ref-style))))
          (first per-branch))))

(defn- same-database? [branches]
  (apply = (map :database branches)))

(defn- check-compatible-columns [branches]
  (let [cols-per-branch (map lib.metadata.calculation/returned-columns branches)
        counts          (map count cols-per-branch)]
    (when-not (apply = counts)
      (throw (ex-info (i18n/tru "Set-operation branches must return the same number of columns.")
                      {:counts counts})))
    (doseq [[position cols] (map-indexed vector (apply map vector cols-per-branch))
            :let [effective-types (map :effective-type cols)]]
      (when-not (apply = effective-types)
        (throw (ex-info (i18n/tru "Set-operation branches must share the same :effective-type at each column position.")
                        {:position position, :effective-types effective-types}))))))

(mu/defn set-operation :- ::lib.schema/query
  "Build a set-operation query combining `branches` with `op` (`:union-all` or `:union`). Branches must share the
  same `:database`, return the same number of columns, and agree on each column's `:effective-type`.

  `:database` and `:lib/metadata` are stripped from each branch — the outer query owns them, like `wrap-as-cte` does
  with CTE bodies."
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
        (cond-> (:lib/metadata head) (assoc :lib/metadata (:lib/metadata head))))))

(defn union-all
  "Sugar: `UNION ALL` of `branches`."
  [branches]
  (set-operation :union-all branches))

(defn union
  "Sugar: `UNION` of `branches`."
  [branches]
  (set-operation :union branches))

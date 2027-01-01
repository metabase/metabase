(ns metabase.query-processor.util.nest-query
  "The [[nest-expressions]] query transformation (see docstring for more info).

  TODO (Cam 10/22/25) -- this is a pure-MBQL-5 high-level query transformation, and almost certainly belongs in Lib
  rather than in QP -- we should move it there. (This also applies
  to [[metabase.query-processor.util.transformations.nest-breakouts]])."
  (:refer-clojure :exclude [mapv select-keys some])
  (:require
   [medley.core :as m]
   [metabase.lib.core :as lib]
   [metabase.lib.equality :as lib.equality]
   [metabase.lib.options :as lib.options]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.walk :as lib.walk]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.match :as match]
   [metabase.util.performance :refer [mapv select-keys some]]))

;; Mark all Fields at the new top level as `:qp/ignore-coercion` so QP implementations know not to apply coercion
;; or whatever to them a second time.
;; In fact, we don't mark all Fields, only the ones we deem coercible. Marking all would make a bunch of tests
;; fail, but it might still make sense. For example, #48721 would have been avoided by unconditional marking.

(defn- contains-expression-refs? [location]
  (match/match-one location [:expression & _] true))

(defn- should-nest-expressions? [query path]
  (and (lib.walk/apply-f-for-stage-at-path lib/mbql-stage? query path)
       (some (fn [f]
               (contains-expression-refs? (lib.walk/apply-f-for-stage-at-path f query path)))
             [lib/breakouts
              lib/aggregations
              lib/order-bys])))

(def ^:private first-stage-keys
  #{:expressions :joins :source-table :source-card :filters :table-sample})

;; TODO (Cam 10/22/25) -- somewhat duplicated with/copied
;; from [[metabase.query-processor.util.transformations.nest-breakouts/fields-used-in-breakouts-aggregations-or-expressions]]
(defn- fields-needed-by-second-stage [query path stage]
  (let [stage' (apply dissoc stage first-stage-keys)
        refs (volatile! (transient []))]
    ;; temporarily disable enforcement since this stage is technically invalid since we removed all
    ;; the [[first-stage-keys]]
    (binding [lib.schema/*HACK-disable-ref-validation* true]
      (lib.walk/walk-clauses-in-stage
       stage'
       (fn [clause]
         (u/prog1 clause
           (when (lib/clause-of-type? clause #{:field :expression})
             ;; preserve the unbucketed/unbinned versions of things in the new first stage; we'll apply the
             ;; binning/bucketing in the second stage instead
             (let [unbucketed-ref (-> clause
                                      (cond-> (lib/clause-of-type? clause :field) (lib/with-binning nil))
                                      (lib/with-temporal-bucket nil)
                                      ;; unset these just to be safe in case they were set -- they're technically
                                      ;; allowed if the binning/bucketing is happening at this stage but they're no
                                      ;; longer happening here so leaving them in place would be incorrect.
                                      (lib/update-options dissoc
                                                          :original-temporal-unit
                                                          :lib/original-binning))]
               (vswap! refs conj! unbucketed-ref)))))))
    (into
     []
     (comp (m/distinct-by (fn [[tag opts id-or-name]]
                            [tag
                             (select-keys opts [:join-alias])
                             id-or-name]))
           ;; if you are a psycho and have both a Field ID ref and a Field name ref to the same column the we need to
           ;; deduplicate those otherwise this is going to result in queries with duplicate column
           ;; names (see [[literal-boolean-expressions-and-fields-in-conditions-test]]). An expression can have the
           ;; same name as a Field, but it is a different column.
           (m/distinct-by (fn [a-ref]
                            (let [col (lib.walk/apply-f-for-stage-at-path lib/metadata query path a-ref)]
                              [(= (:lib/source col) :source/expressions)
                               (:lib/source-column-alias col)
                               (lib/current-join-alias col)]))))
     (persistent! @refs))))

(defn- new-first-stage [query path stage]
  (-> stage
      (select-keys (conj first-stage-keys :lib/type))
      (assoc :fields (lib/fresh-uuids (fields-needed-by-second-stage query path stage)))))

(defn- new-second-stage [query path stage]
  (let [returned-cols (lib.walk/apply-f-for-stage-at-path lib/returned-columns query path)]
    (letfn [(update-ref [a-ref]
              (let [col            (lib.walk/apply-f-for-stage-at-path lib/metadata query path a-ref)
                    unbucketed-col (-> col
                                       (lib/with-binning nil)
                                       (lib/with-temporal-bucket nil))
                    returned-col   (m/find-first (partial lib.equality/= unbucketed-col) returned-cols)]
                (-> returned-col
                    lib/update-keys-for-col-from-previous-stage
                    (lib/with-binning (lib/binning col))
                    (lib/with-temporal-bucket (lib/raw-temporal-bucket col))
                    lib/ref
                    ;; Preserve the pre-nest ref's `:lib/uuid`. Downstream systems (notably the SQL pivot
                    ;; compiler's `:pivot :rows`/`:columns` uuid lookups) track refs by uuid.
                    (lib.options/update-options assoc :lib/uuid (lib.options/uuid a-ref)))))]
      ;; temporarily disable enforcement since this stage will be invalid while we're messing with it... it will look
      ;; pretty nice when we're done tho.
      (binding [lib.schema/*HACK-disable-ref-validation* true]
        (-> stage
            (as-> $stage (apply dissoc $stage first-stage-keys))
            (lib.walk/walk-clauses-in-stage
             (fn [clause]
               (cond-> clause
                 (lib/clause-of-type? clause #{:field :expression})
                 update-ref))))))))

(defn- keep-returned-aliases
  "Update `second-stage` so it returns its columns with the same aliases as `original-cols`, the columns that the
  original stage returned. Later stages refer to the columns by these aliases.

  Each clause of `second-stage` that returns a column must have the `:lib/uuid` that it had in the original stage, and
  the `:lib/source-uuid` of the column that it returned there must be that UUID. This is not true of a ref in an
  ordinary later stage, which has a UUID of its own. Throws an exception if no column has the UUID of a clause."
  [{:keys [breakout aggregation], :as second-stage} original-cols]
  (let [uuid->original-col (m/index-by :lib/source-uuid original-cols)]
    (letfn [(keep-alias [[_tag opts id-or-name, :as clause]]
              (let [{source-alias  :lib/source-column-alias
                     desired-alias :lib/desired-column-alias}
                    (or (uuid->original-col (:lib/uuid opts))
                        (throw (ex-info "No returned column has the :lib/uuid of the clause"
                                        {:clause       clause
                                         :source-uuids (mapv :lib/source-uuid original-cols)})))
                    default-alias (if (lib/clause-of-type? clause :field)
                                    (or (:name opts) id-or-name)
                                    source-alias)]
                (cond-> clause
                  (not= default-alias desired-alias)
                  (lib/update-options assoc :name desired-alias))))]
      (reduce (fn [stage k]
                (m/update-existing stage k (partial mapv keep-alias)))
              second-stage
              ;; a stage with breakouts or aggregations doesn't return its `:fields`
              (if (or (seq breakout) (seq aggregation))
                [:breakout :aggregation]
                [:fields])))))

(mu/defn- nest-expressions* :- [:sequential {:min 2, :max 2} ::lib.schema/stage.mbql]
  [query :- ::lib.schema/query
   path  :- ::lib.walk/path
   stage :- ::lib.schema/stage.mbql]
  (let [new-first-stage (new-first-stage query path stage)
        original-cols   (lib.walk/apply-f-for-stage-at-path lib/returned-columns query path)]
    [new-first-stage
     (-> (new-second-stage (assoc-in query path new-first-stage) path stage)
         (keep-returned-aliases original-cols))]))

(mu/defn nest-expressions :- ::lib.schema/query
  "For queries with `expressions` in the final stage, adds an additional stage and moves the breakouts, aggregations,
  and order bys into the new final stage. This is because lots of our SQL databases don't really like when you do
  stuff like this:

    SELECT (x + ?) AS x_1
    FROM my_table
    GROUP BY (x + ?)
    ORDER BY (x + ?) ASC

  Why? They are dumb and can't figure out `x + ?` is the same thing. So instead we will introduce an additional stage
  that will give us SQL that looks like this:

    SELECT x_1 AS x_1
    FROM (
      SELECT (x + ?) AS x_1
      FROM my_table
    ) source
    GROUP BY x_1
    ORDER BY x_1 ASC"
  [query :- ::lib.schema/query]
  (lib.walk/walk-stages
   query
   (fn [query path stage]
     (when (should-nest-expressions? query path)
       (nest-expressions* query path stage)))))

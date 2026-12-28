(ns metabase.lib.walk
  "Tools for walking and transforming a query."
  (:refer-clojure :exclude [mapv empty? get-in])
  (:require
   [medley.core :as m]
   [metabase.lib.cte.view :as lib.cte.view]
   [metabase.lib.dispatch :as lib.dispatch]
   [metabase.lib.hierarchy :as lib.hierarchy]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.expression :as lib.schema.expression]
   [metabase.lib.schema.join :as lib.schema.join]
   [metabase.lib.schema.mbql-clause :as lib.schema.mbql-clause]
   [metabase.lib.set-operation.view :as lib.set-operation.view]
   [metabase.lib.util :as lib.util]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.performance :refer [mapv empty? get-in]]))

(declare walk-stages*)

(defn- walk-items-backward* [query path-to-items walk-item-fn f]
  (u/reduce-preserving-reduced
   (fn [query absolute-item-number]
     (let [path-to-item (conj (vec path-to-items) absolute-item-number)]
       (walk-item-fn query path-to-item f)))
   query
   ;; With 3 items, we want (2 1 0), so (range 2 -1 -1).
   (range (dec (count (get-in query path-to-items []))) -1 -1)))

(defn- walk-items-forward* [query path-to-items walk-item-fn f]
  ;; negative-item-offset below is a negative index e.g. [-3 -2 -1] rather than normal positive index e.g. [0 1 2] to
  ;; handle splicing in additional stages/joins if the walk function `f` returns more than one stage/join. The total
  ;; number of stages/joins might change, but for walking purposes the negative indexes will refer to the same things
  ;; regardless of how many things we splice in front of it. This way the path always is correct even if the number of
  ;; items change. See [[metabase.lib.walk/return-multiple-stages-test]]
  ;; and [[metabase.lib.walk/return-multiple-joins-test]]
  (u/reduce-preserving-reduced
   (fn [query negative-item-offset]
     (let [items                (get-in query path-to-items)
           absolute-item-number (+ negative-item-offset (count items)) ; e.g. [-3 -2 1] => [0 1 2]
           path-to-item         (conj (vec path-to-items) absolute-item-number)]
       (walk-item-fn query path-to-item f)))
   query
   (range (- (count (get-in query path-to-items []))) 0 1)))

(defn- walk-items* [query path-to-items walk-item-fn f {:keys [reversed?] :as _opts}]
  (if reversed?
    (walk-items-backward* query path-to-items walk-item-fn f)
    (walk-items-forward*  query path-to-items walk-item-fn f)))

(declare walk-ctes* walk-branches*)

(defn- walk-join* [query path-to-join f opts]
  (let [base-path (vec path-to-join)
        path-to-join-stages   (conj base-path :stages)
        path-to-join-ctes     (conj base-path :ctes)
        path-to-join-branches (conj base-path :set-operation :branches)
        query' (cond-> query
                 (seq (get-in query path-to-join-ctes))
                 (walk-ctes* path-to-join-ctes f opts))
        query' (cond-> query'
                 (not (reduced? query'))
                 (walk-stages* path-to-join-stages f opts))
        query' (cond-> query'
                 (and (not (reduced? query'))
                      (seq (get-in query' path-to-join-branches)))
                 (walk-branches* path-to-join-branches f opts))]
    (if (reduced? query')
      query'
      (f query' :lib.walk/join path-to-join))))

(defn- walk-joins* [query path-to-joins f opts]
  (walk-items* query path-to-joins #(walk-join* %1 %2 %3 opts) f opts))

(defn- walk-stage* [query path-to-stage f opts]
  (let [stage         (get-in query path-to-stage)
        path-to-joins (conj (vec path-to-stage) :joins)
        ;; only walk joins in MBQL stages, if someone tries to put them in a native stage ignore them since they're
        ;; not allowed there anyway.
        query' (cond-> query
                 (and (= (:lib/type stage :mbql.stage/mbql) :mbql.stage/mbql)
                      (seq (get-in query path-to-joins)))
                 (walk-joins* path-to-joins f opts))]
    (if (reduced? query')
      query'
      (f query' :lib.walk/stage path-to-stage))))

(defn- walk-stages* [query path-to-stages f opts]
  (walk-items* query path-to-stages #(walk-stage* %1 %2 %3 opts) f opts))

(defn- walk-cte* [query path-to-cte f opts]
  (let [base-path (conj (vec path-to-cte) :query)
        path-to-cte-body-stages   (conj base-path :stages)
        path-to-cte-body-ctes     (conj base-path :ctes)
        path-to-cte-body-branches (conj base-path :set-operation :branches)
        query' (cond-> query
                 (seq (get-in query path-to-cte-body-ctes))
                 (walk-ctes* path-to-cte-body-ctes f opts))
        query' (cond-> query'
                 (and (not (reduced? query'))
                      (seq (get-in query' path-to-cte-body-stages)))
                 (walk-stages* path-to-cte-body-stages f opts))
        query' (cond-> query'
                 (and (not (reduced? query'))
                      (seq (get-in query' path-to-cte-body-branches)))
                 (walk-branches* path-to-cte-body-branches f opts))]
    (if (reduced? query')
      query'
      (f query' :lib.walk/cte-body base-path))))

(defn- walk-ctes* [query path-to-ctes f opts]
  (walk-items* query path-to-ctes #(walk-cte* %1 %2 %3 opts) f opts))

(defn- walk-branch* [query path-to-branch f opts]
  (let [base-path (vec path-to-branch)
        path-to-branch-ctes     (conj base-path :ctes)
        path-to-branch-stages   (conj base-path :stages)
        path-to-branch-branches (conj base-path :set-operation :branches)
        query' (cond-> query
                 (seq (get-in query path-to-branch-ctes))
                 (walk-ctes* path-to-branch-ctes f opts))
        query' (cond-> query'
                 (and (not (reduced? query'))
                      (seq (get-in query' path-to-branch-stages)))
                 (walk-stages* path-to-branch-stages f opts))
        query' (cond-> query'
                 (and (not (reduced? query'))
                      (seq (get-in query' path-to-branch-branches)))
                 (walk-branches* path-to-branch-branches f opts))]
    (if (reduced? query')
      query'
      (f query' :lib.walk/set-operation-branch base-path))))

(defn- walk-branches* [query path-to-branches f opts]
  (walk-items* query path-to-branches #(walk-branch* %1 %2 %3 opts) f opts))

(defn- walk-query* [query f opts]
  (let [query' (cond-> query
                 (seq (:ctes query))
                 (walk-ctes* [:ctes] f opts))
        query' (cond-> query'
                 (and (not (reduced? query'))
                      (seq (:stages query')))
                 (walk-stages* [:stages] f opts))
        query' (cond-> query'
                 (and (not (reduced? query'))
                      (seq (get-in query' [:set-operation :branches])))
                 (walk-branches* [:set-operation :branches] f opts))]
    (if (reduced? query')
      query'
      (f query' :lib.walk/root []))))

(defn- splice-at-point
  "Splice multiple `new-items` into `m` at `path`.

    ;; replace item at [:stages 2] -- {:n 2} -- with three new items
    (#'metabase.lib.walk/splice-at-point
                        {:stages [{:n 0} {:n 1} {:n 2} {:n 3} {:n 4}]}
                        [:stages 2]
                        [{:x 1}
                         {:x 2}
                         {:x 3}])
    ;; =>
    {:stages [{:n 0} {:n 1} {:x 1} {:x 2} {:x 3} {:n 3} {:n 4}]}"
  [m path new-items]
  (update-in m (butlast path) (fn [coll]
                                (let [[before after] (split-at (last path) coll)
                                      after          (rest after)]
                                  (into []
                                        cat
                                        [before new-items after])))))

(mr/def ::path-type
  [:enum
   :lib.walk/stage
   :lib.walk/join
   :lib.walk/cte-body
   :lib.walk/set-operation-branch
   :lib.walk/root])

(def ^:private query-like-path-types
  "Path-types whose event targets a query-like map."
  #{:lib.walk/root :lib.walk/cte-body :lib.walk/set-operation-branch :lib.walk/join})

(defn query-like-path-type?
  "True when `path-type` identifies a query-like event."
  [path-type]
  (contains? query-like-path-types path-type))

(mr/def ::walk-stages-fn-result
  "Schema for the return value for the function passed into [[walk-stages]]. One stage can be replaced with multiple
  stages."
  [:maybe
   [:or
    ::lib.schema/stage
    [:sequential ::lib.schema/stage]]])

(mr/def ::walk-fn-result
  "Schema for the return value for the function passed into [[walk]]."
  [:maybe
   [:or
    ::walk-stages-fn-result
    ::lib.schema.join/join]])

(mr/def ::walk-opts
  "Schema for options to [[walk]], [[walk-stages]], etc."
  [:map [:reversed? {:optional true} :boolean]])

(mu/defn walk :- :any
  "Depth-first recursive walk and replace for a `query`; call

    (f query path-type path node)

  for each visited node. `path-type` indicates which kind of node and matches [[::path-type]]:

    `:lib.walk/stage`                 — `node` is a stage. `path` is the stage path, e.g. `[:stages 2]` or
                                        `[:ctes 0 :query :stages 0]`. Returning a vector of stages splices them in.
    `:lib.walk/join`                  — `node` is a join. `path` ends in `[:joins K]`.
    `:lib.walk/cte-body`              — `node` is a CTE body. `path` ends in `[:ctes K :query]`.
    `:lib.walk/set-operation-branch`  — `node` is a set-operation branch. `path` ends in
                                        `[:set-operation :branches K]`.
    `:lib.walk/root`                  — `node` is the root (top-level) query. `path` is `[]`.

  All but `:lib.walk/stage` are query-like events — see [[query-like-path-type?]].

  `query` is the full query at the time of the call. Children are visited before their parent (post-order).

  `f` returns the transformed node, or `nil` to leave it unchanged. Returning `(reduced v)` short-circuits the walk
  and returns `v` unwrapped.

    ;; add default limit to every stage
    (defn add-default-limit [query]
      (walk
       query
       (fn [_query path-type _path node]
         (when (= path-type :lib.walk/stage)
           (merge {:limit 1000} node)))))

  Callbacks that dispatch on `path-type` via `case` need a default clause, otherwise unexpected path types throw."
  ([query :- :map
    f     :- [:=>
              [:cat :map ::path-type ::any-path :map]
              ::walk-fn-result]]
   (walk query f nil))
  ([query :- :map
    f     :- [:=>
              [:cat :map ::path-type ::any-path :map]
              ::walk-fn-result]
    opts  :- [:maybe ::walk-opts]]
   (unreduced
    (walk-query*
     query
     (mu/fn [query     :- :map ; query can be invalid during the walk process, only needs to be valid again at the end.
             path-type :- ::path-type
             path      :- ::any-path]
       (let [visited  (if (seq path) (get-in query path) query)
             visited' (or (f query path-type path visited)
                          visited)]
         (cond
           (reduced? visited')               visited'
           (identical? visited' visited)     query
           (sequential? visited')            (splice-at-point query path visited')
           (empty? path)                     visited'  ; outer query-like replacement
           :else                             (assoc-in query path visited'))))
     opts))))

(mu/defn walk-stages :- ::lib.schema/query
  "Like [[walk]], but only walks the stages in a query. `f` is invoked like

    (f query path stage) => updated-stage-or-nil"
  ([query :- ::lib.schema/query
    f     :- [:=> [:cat :map ::path ::lib.schema/stage] ::walk-stages-fn-result]]
   (walk-stages query f nil))
  ([query :- ::lib.schema/query
    f     :- [:=> [:cat :map ::path ::lib.schema/stage] ::walk-stages-fn-result]
    opts  :- [:maybe ::walk-opts]]
   (walk
    query
    (mu/fn :- ::walk-stages-fn-result
      ;; `path` is `::any-path` here because [[walk]] also emits query-like events whose paths don't match the
      ;; strict `::path` shape. The callback `f` only sees stage events, where `path` is a strict stage path, so
      ;; the user-facing contract is unchanged.
      ;; `node` is also `:any` for the same reason.
      [query     :- :map
       path-type :- ::path-type
       path      :- ::any-path
       node      :- :any]
      (when (= path-type :lib.walk/stage)
        (f query path node)))
    opts)))

(mr/def ::spliced-query
  "What the function passed to [[splice-queries]] returns: the `:stages` replace a stage, and the `:ctes` go to the
  root query. Other keys are ignored."
  [:map
   {:closed false, :description "query-like map with :stages"}
   [:stages [:sequential {:min 1} ::lib.schema/stage]]
   [:ctes {:optional true} [:maybe ::lib.schema/ctes]]])

(mu/defn splice-queries :- ::lib.schema/query
  "Replace stages of `query`, at any depth, with whole queries. `f` is invoked like

    (f query path stage) => spliced-query-or-nil

  for every stage of `query`. When it returns a [[::spliced-query]], the `:stages` of that replace the stage, and its
  `:ctes` are added after those of `query` itself, where every stage can read them. `f` is not called for the stages it
  returns, nor for those of the CTEs that come with them. To process those too, splice again.

  The query that `f` gets has the stages and CTEs spliced in so far, and may be invalid during the walk.

  The queries that `f` returns must not share `:lib/uuid`s with each other or with `query`,
  see [[lib.util/fresh-uuids-preserving-refs]]."
  [query :- ::lib.schema/query
   f     :- [:=> [:cat :map ::path ::lib.schema/stage] [:maybe ::spliced-query]]]
  (let [spliced-ctes (volatile! [])
        add-ctes     (fn [query]
                       (cond-> query
                         (seq @spliced-ctes) (update :ctes (fnil into []) @spliced-ctes)))]
    (walk
     query
     (fn [query path-type path node]
       (case path-type
         ;; The stages spliced in so far may read the CTEs that came with them, so `f` has to get those too.
         :lib.walk/stage (when-let [{:keys [stages ctes]} (f (add-ctes query) path node)]
                           (vswap! spliced-ctes into ctes)
                           (vec stages))
         :lib.walk/root  (add-ctes node)
         nil)))))

(mr/def ::path.stages-part
  [:cat
   [:= :stages]
   nat-int?])

(mr/def ::path.joins-part
  [:cat
   [:= :joins]
   nat-int?])

(mr/def ::path.ctes-part
  [:cat
   [:= :ctes]
   nat-int?
   [:= :query]])

(mr/def ::path.set-operation-branches-part
  [:cat
   [:= :set-operation]
   [:= :branches]
   nat-int?])

(mr/def ::path.descent-part
  [:alt ::path.ctes-part ::path.set-operation-branches-part])

;;; A path to a specific stage, possibly nested inside CTE bodies, set-operation branches, and/or joins.
(mr/def ::stage-path
  [:cat
   [:* ::path.descent-part]
   ::path.stages-part
   [:*
    [:cat
     ::path.joins-part
     [:* ::path.descent-part]
     ::path.stages-part]]])

;; a path to a specific stage OR a specific join.
(mr/def ::path
  [:cat
   ::stage-path
   [:? ::path.joins-part]])

;; Path emitted by [[walk]]: either a stage/join path (strict `::path` shape) or a non-join query-like path.
;; Empty for the root, `[:ctes K :query]` for a CTE body, `[:set-operation :branches K]` for a set-operation branch.
(mr/def ::any-path
  [:sequential [:or :keyword nat-int?]])

(mu/defn query-for-path :- [:map
                            [:query ::lib.schema/query]
                            [:stage-number :int]]
  "For compatibility with functions that take query + stage-number. Create a fake query with the top-level `:stages`
   pointing to the stages in `path`; return a map with this fake `:query` and `stage-number`. A path that ends at a
   container (a CTE body, a set-operation branch, or a join) resolves to stage 0 of that container.

   Lets you use stuff like [[metabase.lib.aggregation/resolve-aggregation]] in combination with [[walk-stages]]."
  [query :- ::lib.schema/query
   stage-path :- ::any-path]
  ;; Two trackings: `original` is the raw subtree the path NAMES (position/UUID lookups resolve here), `scoped` is
  ;; the workable query with CTE scope merged along the way.
  (loop [original query
         scoped   query
         path     stage-path]
    (case (first path)
      :ctes
      (let [[_ cte-number _query-kw & more] path
            cte     (nth (:ctes original) cte-number)
            scoped' (lib.cte.view/query-for-cte-body scoped cte)]
        (if (empty? more)
          {:query scoped' :stage-number 0}
          (recur (:query cte) scoped' more)))

      :set-operation
      (let [[_ _branches-kw branch-number & more] path
            branch  (nth (-> original :set-operation :branches) branch-number)
            scoped' (lib.set-operation.view/query-for-branch scoped branch)]
        (if (empty? more)
          {:query scoped' :stage-number 0}
          (recur branch scoped' more)))

      :stages
      (let [[_ stage-number & more] path]
        (if (empty? more)
          {:query scoped :stage-number stage-number}
          (let [[_ join-number & more] more
                ;; direct :stages lookup — `original` may be a join, not a query.
                join    (nth (:joins (nth (:stages original) stage-number)) join-number)
                scoped' (lib.util/query-for-join scoped join)]
            (if (empty? more)
              {:query scoped' :stage-number 0}
              (recur join scoped' more))))))))

(mr/def ::walked-clause
  "An MBQL clause, or a literal or keyword (e.g. a temporal unit) argument of one, as [[walk-clause]] visits it."
  [:or
   [:ref ::lib.schema.mbql-clause/clause]
   ::lib.schema.expression/expression
   :keyword])

(mu/defn apply-f-for-stage-at-path
  "Use a function that takes top-level `query` and `stage-number` with a `query` and `path`,
  via [[query-for-stage-at-path]]. Lets you use stuff like [[metabase.lib.aggregation/resolve-aggregation]] in
  combination with [[walk-stages]].

    (lib.walk/apply-f-for-stage-at-path f query path x y)

    =>

    (f <query> <stage-number> x y)"
  [f          :- fn?
   query      :- ::lib.schema/query
   stage-path :- ::path
   & args     :- [:* [:or ::walked-clause [:ref ::lib.schema.join/join] [:ref :metabase.lib.metadata.calculation/visible-columns.options]]]]
  (let [{:keys [query stage-number]} (query-for-path query stage-path)]
    (apply f query stage-number args)))

(mu/defn previous-path :- [:maybe ::path]
  "Return to the previous stage or join, if there is one; if not, returns `nil`."
  [path :- ::path]
  (when (pos-int? (last path))
    (conj (vec (butlast path)) (dec (last path)))))

(mu/defn next-path :- [:maybe ::path]
  "Return to the next stage or join, if there is one; if not, returns `nil`."
  [query :- ::lib.schema/query
   path  :- ::path]
  (let [num-stages-or-joins (count (get-in query (butlast path)))]
    (when (< (inc (last path)) num-stages-or-joins)
      (conj (vec (butlast path)) (inc (last path))))))

(mu/defn join-parent-stage-path :- ::path
  "Given a `join-path`, return the path to its parent stage (the stage that has this join inside its `:joins`)."
  [join-path :- ::path]
  (-> (vec join-path) pop pop))

(mu/defn join-last-stage-path :- ::path
  "Given a `join-path`, return the path to the last stage within the join."
  [join-path :- ::path
   join      :- [:ref ::lib.schema.join/join]]
  (into (vec join-path) [:stages (dec (count (:stages join)))]))

(declare walk-clause* walk-clauses*)

;;; [[clojure.core.walk]] functions generally have the form `(walk f x)` but reversing the args is more natural and
;;; lets you use these functions in `->` or with things like [[update]]. I went back and forth on this but decided
;;; this is better -- your BFF Cam

(defmulti ^:private walk-subclauses-method
  "Impl for [[walk-clause]]; walk the subclauses of an MBQL clause calling `f` on each one."
  {:arglists '([clause f])}
  (fn [clause _f]
    (lib.dispatch/dispatch-value clause))
  :hierarchy lib.hierarchy/hierarchy)

(mu/defmethod walk-subclauses-method :default
  [clause f]
  (let [[tag opts & subclauses] clause
        subclauses'             (walk-clauses* subclauses f)]
    (when-not (= subclauses' subclauses)
      (into [tag opts] subclauses'))))

;; `:case` and `:if` have the same (messed up/weird) syntax.
(lib.hierarchy/derive :case ::case)
(lib.hierarchy/derive :if ::case)

(mu/defmethod walk-subclauses-method ::case
  [[tag opts if-then-pairs default :as clause] f]
  (let [if-then-pairs' (mapv (fn [[if-expr then-expr]]
                               [(walk-clause* if-expr f) (walk-clause* then-expr f)])
                             if-then-pairs)]
    (case (count clause)
      ;; no default value
      3
      [tag opts if-then-pairs']
      ;; has default value
      4
      (let [default' (walk-clause* default f)]
        [tag opts if-then-pairs' default']))))

;; `:window` carries a window-spec map as its last arg. Walk the inner call and the clause-valued parts
;; of the spec (`:partition-by` refs, `:order-by` [expr dir] pairs); leave `:frame` and `:exclude` alone.
(mu/defmethod walk-subclauses-method :window
  [[_tag opts inner spec] f]
  (let [inner-walked (walk-clause* inner f)
        pb           (:partition-by spec)
        pb-walked    (some->> pb (mapv #(walk-clause* % f)))
        ob           (:order-by spec)
        ob-walked    (some->> ob (mapv (fn [[expr dir]] [(walk-clause* expr f) dir])))]
    (when (or (not= inner-walked inner) (not= pb-walked pb) (not= ob-walked ob))
      [:window opts
       (if (= inner-walked inner) inner inner-walked)
       (cond-> spec
         (not= pb-walked pb) (assoc :partition-by pb-walked)
         (not= ob-walked ob) (assoc :order-by ob-walked))])))

(defn- walk-subclauses [clause f]
  (let [clause' (walk-subclauses-method clause f)]
    (cond
      (nil? clause')     clause
      (= clause' clause) clause
      :else              clause')))

(defn- walk-clause-wrap-f
  "Wrap `f` so it

  1. Returns the original value if the wrapped function returns `nil`

  2. Returns the original value if the wrapped function returns a value that is `=` to it (this is so we can return
     an [[identical?]] clause if `f` does not make any changes)."
  [f]
  (fn f* [clause]
    (let [clause' (f clause)]
      (cond
        (nil? clause')     clause
        (= clause' clause) clause
        :else              clause'))))

(defn- walk-clause* [clause f]
  (if-not (lib.util/clause? clause)
    ;; not a clause -- an atomic value like a number or string literal. Call `f` but do not recurse.
    (f clause)
    ;; MBQL clause -- recurse into subclauses first then call `f` on the result.
    (let [clause' (walk-subclauses clause f)]
      (f clause'))))

(mu/defn walk-clause
  "Impl for [[walk-clauses]]. You can call this directly if you are a psycho who needs to walk some clauses but don't
  have `query` for some
  reason (e.g. [[metabase.query-processor.middleware.wrap-value-literals/wrap-value-literals-in-mbql]]).

  Walks `clause` in a depth-first postorder manner and calls

    (f clause)

  on every MBQL subclause of `clause`, then on `clause` itself. (Also includes non-clause arguments like the `1` and
  `2` in `[:= {} [:field {} 1] 2]`.)"
  [clause :- ::walked-clause
   f      :- [:=> [:cat ::walked-clause] [:maybe ::walked-clause]]]
  (walk-clause* clause (walk-clause-wrap-f f)))

(mu/defn walk-clauses*
  "Impl for [[walk-clauses]].

  Calls

    (f clause)

  on every clause in the normal places clauses live in a query."
  [clauses :- [:maybe [:sequential ::walked-clause]]
   f       :- [:=> [:cat ::walked-clause] [:maybe ::walked-clause]]]
  ;; we're doing this the hard way instead of using `mapv` to avoid allocating new objects/creating a new query map
  ;; if we don't actually change anything
  (when clauses
    (reduce
     (fn [clauses i]
       (let [clause  (nth clauses i)
             clause' (walk-clause clause f)]
         (if (= clause' clause)
           clauses
           (assoc (vec clauses) i clause'))))
     clauses
     (range (count clauses)))))

(mu/defn walk-clauses-in-stage :- [:maybe ::lib.schema/stage.mbql]
  "Walk all the clauses in a stage. Calls

    (f clause)

  for every clause in the stage."
  [stage :- ::lib.schema/stage
   f     :- [:=> [:cat ::walked-clause] [:maybe ::walked-clause]]]
  (when (lib.util/mbql-stage? stage)
    (reduce
     (fn [stage k]
       (m/update-existing stage k walk-clauses* f))
     stage
     [:aggregation :breakout :expressions :fields :filters :order-by])))

(mu/defn walk-clauses :- ::lib.schema/query
  "Walk all the MBQL clauses in a query in a depth-first manner.

  `f` is of the form

    (f query path-type stage-or-join-path clause) => replacement-clause-or-nil

  `clause` in this case includes any MBQL clause in the normal places they live in a query as well as other args
  inside MBQL clauses, e.g.

    [:> {} [:field {} 1] 2]

  will call `f` with `1` and `2` as well as the `:field` and `:>` clauses.

  If `f` returns `nil` the clause will be left as-is. Use this to your advantage.

  Avoids creating new objects except for when `f` actually returns something different."
  [query :- ::lib.schema/query
   f     :- [:=>
             [:cat ::lib.schema/query ::path-type ::path ::lib.schema.mbql-clause/clause]
             [:maybe ::lib.schema.mbql-clause/clause]]]
  (walk
   query
   (fn [query path-type path stage-or-join]
     (let [f (partial f query path-type path)]
       (case path-type
         :lib.walk/join
         (-> stage-or-join
             (m/update-existing :conditions walk-clauses* f)
             (m/update-existing :fields (fn [fields]
                                          (cond-> fields
                                            (sequential? fields)
                                            (walk-clauses* f)))))

         :lib.walk/stage
         (walk-clauses-in-stage stage-or-join f)

         nil)))))

(mu/defn walk-query-likes :- :any
  "Depth-first walk over every query-like in `query-like`. For each one, calls `(f query-like path)`.
  Children are visited before their parents.

  `path` uses the same conventions as [[walk]]'s paths."
  [query-like :- :map
   f          :- [:=> [:cat :map ::path] :any]]
  (walk query-like
        (fn [_q path-type path node]
          (when (query-like-path-type? path-type)
            (f node path)))))

(defn reduce-walk
  "Reduce-style walk over `query`. Visits every stage query-like container in [[walk]]'s traversal order,
  threading `acc` through each visit left-to-right (including across siblings).
  `f` is `(fn [acc q path-type path node])` and returns the next `acc`, or `(reduced v)` to short-circuit
  and return `v`.

  Does not transform the query; use [[walk]] for that."
  [f init query]
  (let [acc (volatile! init)]
    (walk query
          (fn [q path-type path node]
            (let [r (f @acc q path-type path node)]
              (if (reduced? r)
                (do (vreset! acc (unreduced r)) r)
                (do (vreset! acc r) nil)))))
    @acc))

(defn reduce-walk-query-likes
  "Like [[reduce-walk]], but only visits query-likes events (see [[query-like-path-type?]]).
  `f` is `(fn [acc query-like path])` and gets the current query-like node."
  [f init query]
  (reduce-walk (fn [acc _q path-type path node]
                 (if (query-like-path-type? path-type)
                   (f acc node path)
                   acc))
               init query))

(defn reduce-walk-clauses
  "Reduce-style walk over every MBQL clause in `query`. `f` is `(fn [acc clause])` and returns the
  next `acc`, or `(reduced v)` to short-circuit and return `v`.

  Does not transform; use [[walk-clauses]] for that."
  [f init query]
  ;; `walk-clauses` has no reduced-handling of its own and would splice a Reduced back into the clause tree.
  ;; Short-circuit via a `done` flag: once the callback returns `(reduced v)`, subsequent clause visits become
  ;; no-ops (the traversal still runs, but `f` is no longer called).
  (let [acc  (volatile! init)
        done (volatile! false)]
    (walk-clauses query
                  (fn [_q _path-type _path clause]
                    (when-not @done
                      (let [r (f @acc clause)]
                        (if (reduced? r)
                          (do (vreset! acc (unreduced r)) (vreset! done true))
                          (vreset! acc r))))
                    nil))
    @acc))

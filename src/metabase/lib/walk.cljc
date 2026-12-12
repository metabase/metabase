(ns metabase.lib.walk
  "Tools for walking and transforming a query."
  (:refer-clojure :exclude [empty? get-in])
  (:require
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
   [metabase.util.performance :refer [empty? get-in]]))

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
   stage-path :- ::path]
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

;;; ----- Core primitive: post-order visit over every clause in a stage/join, threading `acc` -----
;;;
;;; Both the transformer [[walk-clauses]] and the reducer [[reduce-walk-clauses]] are specializations of this
;;; primitive. The core function takes
;;;
;;;     f :: (fn [acc clause]) → [new-acc replacement-or-nil]
;;;
;;; and returns `[new-acc transformed-clause]`. `nil` as the replacement means "no change" — the original clause
;;; object is preserved for `identical?` checks upstream.
;;;
;;; The user signals short-circuit by returning `(reduced v)`. The internals do NOT carry a Reduced wrapper
;;; through every call site; instead [[apply-clause-step]] translates it to a sentinel exception that
;;; [[reduce-walk-clauses]] catches at the top. The transformer [[walk-clauses]] never passes a reducible `f`
;;; (its wrapped callback always returns `[nil clause']`), so the throw path is dead code for it.

(declare walk-clause-core walk-clauses-seq-core)

(defn- apply-clause-step
  "Call `(f acc clause)`, normalize the replacement (nil / =clause → clause).
  If `f` returns `(reduced v)`, throws a sentinel exception carrying `v` for [[reduce-walk-clauses]] to catch."
  [acc clause f]
  (let [r (f acc clause)]
    (if (reduced? r)
      (throw (ex-info "walk-clauses short-circuit" {::short-circuit true, ::acc (unreduced r)}))
      (let [[a c] r
            c'    (if (or (nil? c) (= c clause)) clause c)]
        [a c']))))

(defmulti ^:private walk-clause-method-core
  "Impl for [[walk-clause-core]]; walks the subclauses of an MBQL clause threading `acc`.
  Returns `[acc clause']` where `clause'` is the original object if no subclause changed."
  {:arglists '([acc clause f])}
  (fn [_acc clause _f]
    (lib.dispatch/dispatch-value clause))
  :hierarchy lib.hierarchy/hierarchy)

(mu/defmethod walk-clause-method-core :default
  [acc clause f]
  (let [[tag opts & subclauses] clause
        [a subs'] (walk-clauses-seq-core acc subclauses f)
        clause'   (if (identical? subs' subclauses) clause (into [tag opts] subs'))]
    [a clause']))

;; `:case` and `:if` share the (weird) if-then-pairs-plus-optional-default syntax.
(lib.hierarchy/derive :case ::case)
(lib.hierarchy/derive :if ::case)

(mu/defmethod walk-clause-method-core ::case
  [acc clause f]
  (let [[tag opts if-then-pairs default] clause
        [a pairs']    (reduce (fn [[a pairs] i]
                                (let [[iff th]      (nth pairs i)
                                      [a1 iff']     (walk-clause-core a iff f)
                                      [a2 th']      (walk-clause-core a1 th f)
                                      pair-changed? (or (not (identical? iff' iff))
                                                        (not (identical? th' th)))]
                                  [a2 (cond-> pairs
                                        pair-changed? (-> vec (assoc i [iff' th'])))]))
                              [acc if-then-pairs]
                              (range (count if-then-pairs)))
        pairs-changed? (not (identical? pairs' if-then-pairs))]
    (if (= (count clause) 4)
      (let [[a' default'] (walk-clause-core a default f)
            clause'       (if (and (not pairs-changed?) (identical? default' default))
                            clause
                            [tag opts pairs' default'])]
        [a' clause'])
      [a (if pairs-changed? [tag opts pairs'] clause)])))

;; `:window` carries a window-spec map as its last arg. Walk the inner call and the clause-valued parts
;; of the spec (`:partition-by` refs, `:order-by` [expr dir] pairs); leave `:frame` and `:exclude` alone.
(mu/defmethod walk-clause-method-core :window
  [acc clause f]
  (let [[_tag opts inner spec] clause
        [a1 inner'] (walk-clause-core acc inner f)
        pb          (:partition-by spec)
        [a2 pb']    (if pb (walk-clauses-seq-core a1 pb f) [a1 nil])
        ob          (:order-by spec)
        [a3 ob']    (if ob
                      (reduce (fn [[a entries] i]
                                (let [[expr dir]  (nth entries i)
                                      [a' expr']  (walk-clause-core a expr f)]
                                  [a' (cond-> entries
                                        (not (identical? expr' expr)) (-> vec (assoc i [expr' dir])))]))
                              [a2 ob]
                              (range (count ob)))
                      [a2 nil])
        spec'       (cond-> spec
                      (and pb (not (identical? pb' pb))) (assoc :partition-by pb')
                      (and ob (not (identical? ob' ob))) (assoc :order-by ob'))
        clause'     (if (and (identical? inner' inner) (identical? spec' spec))
                      clause
                      [:window opts inner' spec'])]
    [a3 clause']))

(defn- walk-clause-core
  "Walks `clause` in post-order, threading `acc`. Returns `[acc clause']`."
  [acc clause f]
  (if-not (lib.util/clause? clause)
    ;; Non-clause atom (literal number, string, keyword). Apply `f` directly; don't recurse.
    (apply-clause-step acc clause f)
    ;; MBQL clause: walk subclauses first, then apply `f` to the rebuilt clause.
    (let [[a c'] (walk-clause-method-core acc clause f)]
      (apply-clause-step a c' f))))

(defn- walk-clauses-seq-core
  "Walks a seq of clauses in order, threading `acc`. Returns `[acc clauses']`. Returns the original `clauses`
  object when no clause changed."
  [acc clauses f]
  (if (empty? clauses)
    [acc clauses]
    (reduce (fn [[a out] i]
              (let [c          (nth out i)
                    [a' c']    (walk-clause-core a c f)]
                [a' (cond-> out (not (identical? c' c)) (-> vec (assoc i c')))]))
            [acc clauses]
            (range (count clauses)))))

(defn- walk-stage-clauses-core
  "Walks every clause in `stage`'s clause-bearing keys, threading `acc`. Returns `[acc stage']`. For non-mbql
  stages, returns `[acc stage]`."
  [acc stage f]
  (if-not (lib.util/mbql-stage? stage)
    [acc stage]
    (reduce (fn [[a stage] k]
              (if-not (contains? stage k)
                [a stage]
                (let [cs       (get stage k)
                      [a' cs'] (walk-clauses-seq-core a cs f)]
                  [a' (cond-> stage (not (identical? cs' cs)) (assoc k cs'))])))
            [acc stage]
            [:aggregation :breakout :expressions :fields :filters :order-by])))

(defn- walk-join-clauses-core
  "Walks `:conditions` and clause-valued `:fields` on `join`, threading `acc`. Returns `[acc join']`."
  [acc join f]
  (let [conds       (:conditions join)
        [a1 conds'] (if conds (walk-clauses-seq-core acc conds f) [acc nil])
        join        (cond-> join (and conds (not (identical? conds' conds))) (assoc :conditions conds'))
        fields      (:fields join)
        [a2 fs']    (if (sequential? fields) (walk-clauses-seq-core a1 fields f) [a1 nil])
        join        (cond-> join
                      (and (sequential? fields) (not (identical? fs' fields))) (assoc :fields fs'))]
    [a2 join]))

;;; ----- Public API: thin wrappers over the core -----

(mu/defn walk-clause
  "Walk `clause` in a depth-first post-order manner and call `(f clause)` on every MBQL subclause of `clause`,
  then on `clause` itself. Also includes non-clause arguments like the `1` and `2` in `[:= {} [:field {} 1] 2]`."
  [clause :- ::walked-clause
   f      :- [:=> [:cat ::walked-clause] [:maybe ::walked-clause]]]
  (let [[_ c'] (walk-clause-core nil clause (fn [_ c] [nil (f c)]))]
    c'))

(mu/defn walk-clauses*
  "Call `(f clause)` on every clause in `clauses` in post-order. Returns `clauses` unchanged (identical?) if nothing
  replaced."
  [clauses :- [:maybe [:sequential ::walked-clause]]
   f       :- [:=> [:cat ::walked-clause] [:maybe ::walked-clause]]]
  (when clauses
    (let [[_ cs'] (walk-clauses-seq-core nil clauses (fn [_ c] [nil (f c)]))]
      cs')))

(mu/defn walk-clauses-in-stage :- [:maybe ::lib.schema/stage.mbql]
  "Call `(f clause)` for every clause in the clause-bearing keys of `stage`."
  [stage :- ::lib.schema/stage
   f     :- [:=> [:cat ::walked-clause] [:maybe ::walked-clause]]]
  (when (lib.util/mbql-stage? stage)
    (let [[_ stage'] (walk-stage-clauses-core nil stage (fn [_ c] [nil (f c)]))]
      stage')))

(mu/defn walk-clauses :- ::lib.schema/query
  "Walk all the MBQL clauses in a query in a depth-first manner. `f` is of the form

    (f query path-type stage-or-join-path clause) => replacement-clause-or-nil

  Includes non-clause arguments inside MBQL clauses (e.g. the `1` and `2` in `[:> {} [:field {} 1] 2]`).
  If `f` returns `nil` the clause is left as-is. Avoids creating new objects when `f` makes no changes."
  [query :- ::lib.schema/query
   f     :- [:=>
             [:cat ::lib.schema/query ::path-type ::path ::lib.schema.mbql-clause/clause]
             [:maybe ::lib.schema.mbql-clause/clause]]]
  (walk
   query
   (fn [query path-type path stage-or-join]
     (let [f* (fn [_acc clause] [nil (f query path-type path clause)])]
       (case path-type
         :lib.walk/join
         (let [[_ join'] (walk-join-clauses-core nil stage-or-join f*)]
           (when-not (identical? join' stage-or-join) join'))

         :lib.walk/stage
         (let [[_ stage'] (walk-stage-clauses-core nil stage-or-join f*)]
           (when-not (identical? stage' stage-or-join) stage'))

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
  ;; Share the clause-walker core with [[walk-clauses]]. The user's reducer is adapted to the core's
  ;; `[acc replacement]` shape; a `(reduced v)` return becomes a sentinel exception from
  ;; [[apply-clause-step]] that we catch here. The clause-walker internals stay plain `[acc clause']`.
  (let [f* (fn [a clause]
             (let [r (f a clause)]
               (if (reduced? r)
                 (reduced [(unreduced r) nil])
                 [r nil])))]
    (try
      (reduce-walk
       (fn [a _q path-type _path node]
         (case path-type
           :lib.walk/stage (first (walk-stage-clauses-core a node f*))
           :lib.walk/join  (first (walk-join-clauses-core a node f*))
           a))
       init
       query)
      (catch #?(:clj clojure.lang.ExceptionInfo :cljs :default) e
        (let [d (ex-data e)]
          (if (::short-circuit d)
            ;; `::acc` is the Reduced-wrapped `[v nil]` from f*; peel to the user's v.
            (first (::acc d))
            (throw e)))))))

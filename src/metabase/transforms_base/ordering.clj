(ns metabase.transforms-base.ordering
  "Transform dependency ordering and cycle detection.

   Pure functions for computing execution order based on table dependencies."
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [flatland.ordered.set :refer [ordered-set]]
   [metabase.app-db.core :as mdb]
   [metabase.driver :as driver]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.query-processor.preprocess :as qp.preprocess]
   [metabase.table-remapping.core :as table-remapping]
   [metabase.transforms-base.db :as transforms-base.db]
   [metabase.transforms-base.interface :as transforms-base.i]
   [metabase.transforms-base.schema :as transforms-base.schema]
   [metabase.transforms-base.util :as transforms-base.u]
   [metabase.util :as u]
   [metabase.util.i18n :as i18n]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms])
  (:import
   (clojure.lang ExceptionInfo)))

(set! *warn-on-reflection* true)

;;; ------------------------------------------------- Query Dependencies -------------------------------------------------

(mr/def ::table-dependencies
  "The dependencies of a transform: computed live as a set, or stored as a sequence."
  [:or [:set ::transforms-base.schema/table-dependency] [:sequential ::transforms-base.schema/table-dependency]])

(mu/defn query-table-dependencies :- [:set ::transforms-base.schema/table-dependency]
  "Compute table dependencies for a query transform.
  This is the base implementation - callers may wrap with additional error handling."
  [{:keys [source]} :- ::transforms-base.schema/transform]
  (let [query (-> (:query source)
                  transforms-base.u/massage-sql-query
                  qp.preprocess/preprocess)
        driver (-> query
                   lib.metadata/database
                   :engine)]
    (if (lib/native-only-query? query)
      (into #{} (remove :unresolved-table) (driver/native-query-deps driver query))
      (into #{}
            (map (fn [table-id]
                   {:table table-id}))
            (lib/all-source-table-ids query)))))

(mu/defn- database-routing-error-ex-data :- [:maybe [:map {:closed true}
                                                     [:status-code              :int]
                                                     [:database-routing-enabled :boolean]
                                                     [:database-id              [:maybe :int]]
                                                     [:database-name            [:maybe :string]]]]
  [e :- [:maybe (ms/InstanceOfClass Throwable)]]
  (when e
    (if (:database-routing-enabled (ex-data e))
      (ex-data e)
      (recur (.getCause ^Throwable e)))))

(defmethod transforms-base.i/table-dependencies :query
  [transform]
  (try
    (query-table-dependencies transform)
    (catch ExceptionInfo e
      (if-some [data (database-routing-error-ex-data e)]
        (let [message (i18n/trs "Failed to run transform because the database {0} has database routing turned on. Running transforms on databases with db routing enabled is not supported." (:database-name data))]
          (throw (ex-info message
                          {:metabase.transforms.jobs/transform-failure true
                           :metabase.transforms.jobs/failures [{:metabase.transforms.jobs/transform transform
                                                                :metabase.transforms.jobs/message message}]}
                          e)))
        (throw e)))))

;;; ------------------------------------------------- Ordering Logic -------------------------------------------------

(mu/defn stored-or-live-deps :- ::table-dependencies
  "Dependencies of `transform`, preferring the precomputed `:table_dependencies` column and falling
  back to a live `table-dependencies` call when it is absent (`nil`). An empty (but non-nil) stored
  value is taken at face value as \"no dependencies\"."
  [transform :- ::transforms-base.schema/transform-row]
  (if-some [deps (:table_dependencies transform)]
    deps
    (transforms-base.i/table-dependencies
     ;; load :source on demand on a cache miss, so callers can omit the heavy blob from their select
     (cond-> transform
       (and (not (:source transform)) (:id transform))
       (assoc :source (transforms-base.db/transform-source (:id transform)))))))

(mu/defn references-card-or-snippet? :- :boolean
  "True if `transform`'s source query reads through a saved card or native snippet."
  [transform :- ::transforms-base.schema/transform-row]
  (let [query (:query (or (:source transform)
                          (transforms-base.db/transform-source (:id transform))))]
    (boolean
     (when query
       (try
         (or (seq (lib/all-source-card-ids query))
             (seq (lib/all-template-tag-snippet-ids query)))
         (catch Throwable _ false))))))

(mu/defn safe-table-dependencies :- ::table-dependencies
  "Like `stored-or-live-deps`, but returns `#{}` if the computation throws. Used by cycle
  detection where a single broken transform must not block the whole check. Callers that need
  to know *which* transforms failed should walk the graph themselves and capture the failure
  ids — see `transform-ordering`."
  [transform :- ::transforms-base.schema/transform-row]
  (try
    (stored-or-live-deps transform)
    (catch Throwable _ #{})))

(def ^:private TransformIdAndTargetTable
  "The subset of a Transform row [[output-table-map]] reads: its id and its target Table id, if any."
  [:map {:closed true}
   [:id :metabase.lib.schema.id/transform]
   [:target_table_id {:optional true} [:maybe :metabase.lib.schema.id/table]]])

(mu/defn- output-table-map :- [:map-of :metabase.lib.schema.id/table :metabase.lib.schema.id/transform]
  [transforms :- [:sequential TransformIdAndTargetTable]]
  (into {}
        (keep (fn [{:keys [target_table_id id]}]
                (when target_table_id
                  [target_table_id id])))
        transforms))

(mr/def ::target-refs
  "Transform ids by target `[database_id schema table_name]` triple and by target Table id."
  [:map {:closed true}
   [:by-triple   [:map-of [:tuple [:maybe :int] [:maybe :string] :string] ::lib.schema.id/transform]]
   [:by-table-id [:map-of ::lib.schema.id/table ::lib.schema.id/transform]]])

(mu/defn- target-ref-map :- ::target-refs
  "Build maps for resolving dependencies to transform ids.
   Returns {:by-triple {[database_id schema table_name] -> transform_id}
            :by-table-id {table_id -> transform_id}}"
  [transforms :- [:sequential ::transforms-base.schema/transform-row]]
  {:by-triple   (into {}
                      (keep (fn [{:keys [id target]}]
                              (when target
                                [[(:database target) (:schema target) (:name target)] id])))
                      transforms)
   :by-table-id (into {}
                      (keep (fn [{:keys [id target_table_id]}]
                              (when target_table_id
                                [target_table_id id])))
                      transforms)})

(mu/defn- named-output-tables :- [:map-of ::lib.schema.id/table ::lib.schema.id/transform]
  "The Tables that `transforms` write to and that no `target_table_id` names: the replacements of their targets, found
  by name. Outside the default worktree a run doesn't store a `target_table_id`, so there the targets are included."
  [transforms :- [:sequential ::transforms-base.schema/transform-row]]
  (let [target->id      (:by-triple (target-ref-map transforms))
        database-ids    (into [] (comp (keep first) (distinct)) (keys target->id))
        replacement->id (into {}
                              (keep (fn [[[database-id :as target] {:keys [schema], table-name :name}]]
                                      (when-let [id (target->id target)]
                                        [[database-id schema table-name] id])))
                              (table-remapping/replacements database-ids))
        triple->id      (cond->> replacement->id
                          (mdb/non-default-worktree?) (into target->id))
        triples         (into [] (filter first) (keys triple->id))]
    (into {}
          (keep (fn [{:keys [id db_id schema], table-name :name}]
                  (when-let [transform-id (triple->id [db_id schema table-name])]
                    [id transform-id])))
          (when (seq triples)
            (transforms-base.db/active-tables-named triples)))))

(mu/defn- resolve-dependency :- [:maybe ::lib.schema.id/transform]
  "Resolve a single dependency to a transform id, or nil if not resolvable.
  Used to map table/transform/table-ref dependencies to actual transform ids."
  [{dep-table :table dep-transform :transform :keys [table-ref]} :- ::transforms-base.schema/table-dependency
   output-tables :- [:map-of ::lib.schema.id/table ::lib.schema.id/transform]
   transform-ids :- [:set ::lib.schema.id/transform]
   target-refs   :- ::target-refs]
  (or (get output-tables dep-table)
      (get (:by-table-id target-refs) dep-table)
      (get transform-ids dep-transform)
      (when table-ref
        (let [{:keys [database_id schema table]} table-ref]
          (get (:by-triple target-refs) [database_id schema table])))))

(mu/defn- assoc-sources-of-uncached :- [:map-of ::lib.schema.id/transform ::transforms-base.schema/transform-row]
  "The `transforms` by id, those without cached `:table_dependencies` and without a `:source` given theirs, read
  together."
  [transforms :- [:sequential ::transforms-base.schema/transform-row]]
  (let [id->transform (u/index-by :id transforms)
        sourceless    (into [] (comp (filter #(and (nil? (:table_dependencies %)) (not (:source %))))
                                     (map :id))
                            transforms)
        id->source    (when (seq sourceless)
                        (transforms-base.db/transform-sources sourceless))]
    (reduce-kv (fn [acc id source]
                 (cond-> acc source (assoc-in [id :source] source)))
               id->transform
               id->source)))

(mu/defn transform-ordering :-  [:map {:closed true}
                                 [:dependencies [:map-of ::lib.schema.id/transform [:set ::lib.schema.id/transform]]]
                                 [:not-found    [:set ::lib.schema.id/transform]]
                                 [:failed       [:set ::lib.schema.id/transform]]
                                 [:uncached     [:map-of ::lib.schema.id/transform ::table-dependencies]]]
  "Compute the execution ordering for the dependency closure of `start-ids`.

  Walks the dependency graph starting from `start-ids`, calling `table-dependencies` only on
  transforms it actually visits. `all-transforms` provides the resolution context: when a
  transform in the closure references a table produced by another transform, that producer is
  discovered by looking it up in lookup tables built from `all-transforms`. This is what makes
  cross-DB dependencies (e.g. Python transforms pulling from a database different from their
  target) resolve correctly.

  Per-transform `table-dependencies` failures are caught and treated as no dependencies, with
  the failing id captured in `:failed`. The ordering is a best-effort scheduling hint —
  execution-time checks (e.g. `throw-if-db-routing-enabled!`) are the source of truth for
  whether a transform can actually run. This means a single broken transform anywhere in the
  system can never poison the scheduler: it will simply be treated as a leaf in the closure
  (or skipped entirely if no caller depends on it), and any actual problem with running it
  will surface at execution time and be attributed to the transform that tried to run it.

  Returns a map:

      {:dependencies {transform-id -> #{transform-ids it depends on}}
       :not-found    #{ids in start-ids that don't refer to any transform in all-transforms}
       :failed       #{ids whose table-dependencies threw}
       :uncached     {transform-id -> raw-deps} for visited transforms whose `:table_dependencies`
                     column was absent, computed live, and safe to cache}

  `:dependencies` is restricted to the transitive closure reachable from `start-ids`. `:uncached`
  lets the caller persist freshly computed deps so later reads hit the cache instead.
  Diagnostics in `:not-found` and `:failed` let the caller decide how to surface them
  (logging, metrics, error responses)."
  [start-ids      :- [:or [:sequential ::lib.schema.id/transform] [:set ::lib.schema.id/transform]]
   all-transforms :- [:sequential ::transforms-base.schema/transform-row]]
  (let [id->xf        (assoc-sources-of-uncached all-transforms)
        output-tables (merge (named-output-tables all-transforms)
                             (output-table-map (map #(select-keys % [:id :target_table_id]) all-transforms)))
        target-refs   (target-ref-map all-transforms)
        all-ids       (into #{} (map :id) all-transforms)]
    (loop [visited   {}
           not-found #{}
           failed    #{}
           uncached  {}
           queue     (vec start-ids)]
      (if-let [id (first queue)]
        (cond
          (contains? visited id)
          (recur visited not-found failed uncached (rest queue))

          (not (id->xf id))
          (recur visited (conj not-found id) failed uncached (rest queue))

          :else
          (let [transform        (id->xf id)
                miss?            (nil? (:table_dependencies transform))
                [raw-deps fail?] (try
                                   [(stored-or-live-deps transform) false]
                                   (catch Throwable _ [#{} true]))
                resolved-ids     (into #{}
                                       (keep (fn [dep]
                                               (resolve-dependency dep output-tables all-ids target-refs)))
                                       raw-deps)]
            (recur (assoc visited id resolved-ids)
                   not-found
                   (cond-> failed fail? (conj id))
                   ;; Only cache transforms that don't read through a card/snippet; those pass through
                   ;; since their deps can change without the transform doing.
                   (cond-> uncached (and miss? (not fail?) (not (references-card-or-snippet? transform)))
                           (assoc id raw-deps))
                   (into (rest queue) resolved-ids))))
        {:dependencies visited
         :not-found    not-found
         :failed       failed
         :uncached     uncached}))))

(defenterprise persist-table-dependencies!
  "Best-effort write-back of `:uncached` deps from `transform-ordering` into the
  `transform.table_dependencies` column, keyed by transform id.

  OSS fallback: a no-op. Caching transform dependencies is an EE-only optimization."
  metabase-enterprise.transforms.core
  [_id->raw-deps]
  nil)

(mr/def ::node->children
  "The children of each node in a graph of transform ids: a map, or a function."
  [:or
   [:map-of ::lib.schema.id/transform [:or [:sequential ::lib.schema.id/transform] [:set ::lib.schema.id/transform]]]
   [:=> [:cat ::lib.schema.id/transform] [:or [:sequential ::lib.schema.id/transform] [:set ::lib.schema.id/transform]]]])

(mu/defn find-cycle :- [:maybe [:vector ::lib.schema.id/transform]]
  "Finds a path containing a cycle in the directed graph `node->children`.

  Optionally takes a set of starting nodes.  If starting nodes are specified, `node->children` can be any
  function-equivalent.  Without starting nodes, `node->children` must specifically be a map."
  ([node->children :- ::node->children]
   (find-cycle node->children (keys node->children)))
  ([node->children  :- ::node->children
    starting-nodes  :- [:maybe [:sequential ::lib.schema.id/transform]]]
   (loop [stack (into [] (map #(vector % (ordered-set))) starting-nodes)
          visited #{}]
     (when-let [[node path] (peek stack)]
       (cond
         (contains? path node)
         (into [] (drop-while (complement #{node})) (conj path node))

         (contains? visited node)
         (recur (pop stack) visited)

         :else
         (let [path' (conj path node)
               stack' (into (pop stack)
                            (map #(vector % path'))
                            (node->children node))]
           (recur stack' (conj visited node))))))))

(mr/def ::cycle
  "A cycle of transforms feeding one another."
  [:map {:closed true}
   [:cycle-str :string]
   [:cycle     [:vector ::lib.schema.id/transform]]])

(defn- live-target-table-ids
  "A map from the `:id` of each of `transforms` with a target to the id of the active Table its target names, read for
  all of them at once."
  [transforms]
  (let [targets (into {}
                      (keep (fn [transform]
                              (when-let [db-id (transforms-base.i/target-db-id transform)]
                                (let [{:keys [schema name]} (:target transform)]
                                  [(:id transform) [db-id schema name]]))))
                      transforms)
        tables  (when (seq targets)
                  (u/index-by (juxt :db_id :schema :name) (transforms-base.db/active-tables-named (vals targets))))]
    (update-vals targets #(:id (get tables %)))))

(defn- transform-cycle
  "The cycle that `to-check`, a transform as its update leaves it, is part of among the stored transforms in
  `all-transforms`, or nil, with its target Table `target-table-id`."
  [all-transforms target-table-id {transform-id :id :as to-check}]
  (let [db-id            (get-in to-check [:source :query :database])
        to-check         (-> to-check
                             (assoc :source_database_id db-id
                                    :target_table_id    target-table-id)
                             (dissoc :table_dependencies))
        transforms       (conj (into [] (remove #(= transform-id (:id %))) all-transforms)
                               to-check)
        transforms-by-id (into {}
                               (map (juxt :id identity))
                               transforms)
        db-transforms    (filter #(= (:source_database_id %) db-id) transforms)
        output-tables    (output-table-map (map #(select-keys % [:id :target_table_id]) db-transforms))
        transform-ids    (into #{} (map :id) db-transforms)
        target-refs      (target-ref-map transforms)
        node->children   #(->> % transforms-by-id safe-table-dependencies
                               (keep (fn [dep] (resolve-dependency dep output-tables transform-ids target-refs))))
        id->name         (comp :name transforms-by-id)
        cycle            (find-cycle node->children [transform-id])]
    (when cycle
      {:cycle-str (str/join " -> " (map id->name cycle))
       :cycle     cycle})))

(mu/defn get-transform-cycles :- [:sequential [:maybe ::cycle]]
  "For each of `to-checks`, transforms as their update leaves them, the cycle it is part of (otherwise `nil`), among
  the transforms stored, which are read once for all of them, lazily so that a caller that stops at the first cycle
  computes the dependencies of no later transform, each cycle being
  `{:cycle-str \"transform-1 => tranform-2\" :cycle [1 2]}`."
  [to-checks :- [:sequential ::transforms-base.schema/transform]]
  (when (seq to-checks)
    (let [all-transforms (transforms-base.db/transforms-for-ordering)
          target-ids     (live-target-table-ids to-checks)
          check          (fn check [[to-check & more]]
                           (lazy-seq
                            (when to-check
                              (cons (transform-cycle all-transforms (get target-ids (:id to-check)) to-check)
                                    (check more)))))]
      (check to-checks))))

(mu/defn get-transform-cycle :- [:maybe ::cycle]
  "Get a cycle `to-check` is part of if it exists (otherwise `nil`), as [[get-transform-cycles]] does."
  [to-check :- ::transforms-base.schema/transform]
  (first (get-transform-cycles [to-check])))

(mu/defn available-transforms :- [:sequential ::lib.schema.id/transform]
  "Given an ordering (see transform-ordering), a set of running transform ids, and a set of completed transform ids,
  computes which transforms are currently able to be run.  Returns transform ids in the order that they appear in the
  ordering map.  If you want them returned in a specific order, use a map with ordered keys, e.g., a sorted-map."
  [ordering :- [:map-of ::lib.schema.id/transform [:set ::lib.schema.id/transform]]
   running  :- [:set ::lib.schema.id/transform]
   complete :- [:set ::lib.schema.id/transform]]
  (for [[transform-id deps] ordering
        :when (and (not (or (running transform-id)
                            (complete transform-id)))
                   (empty? (set/difference deps complete)))]
    transform-id))

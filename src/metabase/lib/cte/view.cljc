(ns metabase.lib.cte.view
  "A workable query-view of a CTE body (see [[query-for-cte-body]]) plus the helpers it needs."
  (:refer-clojure :exclude [not-empty select-keys])
  (:require
   [medley.core :as m]
   [metabase.lib.metadata.protocols :as lib.metadata.protocols]
   [metabase.lib.schema :as lib.schema]
   [metabase.util.malli :as mu]
   [metabase.util.performance :as perf :refer [not-empty select-keys]]))

(defn find-cte-in-tree
  "Walk the tree rooted at `query-like` to find the CTE with `cte-uuid`."
  [query-like cte-uuid]
  (when query-like
    (or (perf/some #(when (= (:lib/uuid %) cte-uuid) %) (:ctes query-like))
        (perf/some #(find-cte-in-tree (:query %) cte-uuid) (:ctes query-like))
        (perf/some (fn [stage]
                     (perf/some #(find-cte-in-tree % cte-uuid) (:joins stage)))
                   (:stages query-like))
        (perf/some #(find-cte-in-tree % cte-uuid)
                   (-> query-like :set-operation :branches)))))

(defn source-cte-uuids
  "Set of `:source-cte` UUIDs referenced anywhere inside `query-like`."
  [query-like]
  (let [acc  (volatile! (transient #{}))
        walk (fn walk [q]
               (doseq [stage (:stages q)]
                 (when-some [cte-uuid (:source-cte stage)]
                   (vswap! acc conj! cte-uuid))
                 (doseq [join (:joins stage)]
                   (walk join)))
               (doseq [branch (-> q :set-operation :branches)]
                 (walk branch))
               (doseq [cte (:ctes q)]
                 (walk (:query cte))))]
    (walk query-like)
    (persistent! @acc)))

(defn- compute-transitive-cte-deps
  [outer-query cte]
  ;; `frontier` is kept as a persistent set throughout and only extended via `into`, so sibling expansions that both
  ;; discover the same dependency fuse into one entry. Combined with the `(remove seen')` filter, each uuid is
  ;; dequeued and expanded exactly once.
  (loop [frontier (source-cte-uuids (:query cte))
         seen     #{}]
    (if-some [cte-uuid (first frontier)]
      (let [frontier (disj frontier cte-uuid)
            seen'    (conj seen cte-uuid)]
        (if-some [dep-cte (find-cte-in-tree outer-query cte-uuid)]
          (recur (into frontier (remove seen') (source-cte-uuids (:query dep-cte)))
                 seen')
          (recur frontier seen')))
      seen)))

(mu/defn transitive-cte-deps :- [:set :string]
  "The set of CTE `:lib/uuid`s that `cte`'s body transitively references via `:source-cte`, resolved against the CTEs
  declared on `outer-query`. Does not include `cte` itself; assumes the CTE graph is acyclic.

  Memoized by `:lib/uuid` on the query's metadata provider cache when it supports [[CachedMetadataProvider]] with a
  cache."
  [outer-query :- ::lib.schema/query
   cte         :- [:ref ::lib.schema/cte-definition]]
  (let [mp         (:lib/metadata outer-query)
        cacheable? (and mp (lib.metadata.protocols/cached-metadata-provider-with-cache? mp))
        ;; CTE bodies are immutable once created and `:lib/uuid` identifies each one globally, so the result is stable
        ;; across every call that sees the same CTE.
        cache-key  [::transitive-cte-deps (:lib/uuid cte)]
        cached     (when cacheable?
                     (lib.metadata.protocols/cached-value mp cache-key ::miss))]
    (if (and cacheable? (not= cached ::miss))
      cached
      (let [deps (compute-transitive-cte-deps outer-query cte)]
        (when cacheable?
          (lib.metadata.protocols/cache-value! mp cache-key deps))
        deps))))

(mu/defn query-for-cte-body :- ::lib.schema/query
  "A workable query whose shape is the body of `cte` executed in the scope of `outer-query`. Carries forward only the
  CTEs the body transitively depends on, so the result is independently resolvable without any ambient CTE context."
  [outer-query :- ::lib.schema/query
   cte         :- [:ref ::lib.schema/cte-definition]]
  (let [deps     (transitive-cte-deps outer-query cte)
        dep-ctes (filterv (comp deps :lib/uuid) (:ctes outer-query))]
    (-> (merge (select-keys outer-query [:database :lib/metadata]) (:query cte))
        (m/assoc-some :ctes (not-empty dep-ctes)))))

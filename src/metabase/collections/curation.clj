(ns metabase.collections.curation
  "Canonical definition of \"curated\" content, for the browse and search curated filters and Metabot's \"verified or
  curated content\" setting.
  Curated content is library/published content, and the official content in effect (see [[official-signals]]):
  synced-collection content while synced content is official, and otherwise verified cards/dashboards and
  Official-collection content.
  [[curated?]] and [[curated-honeysql]] apply the rule in Clojure and SQL.
  (The source-of-truth variant that reads signals from cards/dashboards/tables lives in
  `metabase.metabot.curation`, since this foundational module shouldn't reference those higher-level models.)"
  (:require
   [metabase.collections.models.collection :as collection]
   [metabase.collections.schema :as collections.schema]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.util.malli :as mu]))

(def library-root-collection-types
  "Collection `type`s (as strings) whose members count as library content."
  (into #{} (map name) collection/library-collection-types))

(defn- as-name
  "Normalize a text signal that may arrive as a keyword or string."
  [v]
  (some-> v name))

(defn as-bool
  "Coerce a raw boolean signal: only `true`/`1` count as true.
  Guards against DB drivers that surface a boolean column/expression as numeric `0`/`1`, where a plain
  Clojure truthiness check would treat `0` as true."
  [v]
  (or (true? v) (= 1 v)))

(def all-official-signals
  "The official signals of both kinds of official content: synced content, and verified and Official-collection
  content."
  #{:verified :official_collection :is_remote_synced})

(mu/defn official-signals :- ::collections.schema/official-signals
  "The official signals that count: `#{:is_remote_synced}` while synced content is official, and otherwise
  `#{:verified :official_collection}`."
  []
  (if (remote-sync/synced-content-official?)
    #{:is_remote_synced}
    #{:verified :official_collection}))

(defn effective-authority-level
  "The collection authority level to expose under the current official-content policy."
  [authority-level]
  (when (contains? (official-signals) :official_collection)
    authority-level))

(mu/defn curated? :- :boolean
  "Whether the given curation-signal map is curated. THIS IS THE AUTHORITATIVE RULE.
  Reads `:model` `:verified` `:official_collection` `:is_remote_synced` `:is_published` `:root_collection_type`
  `:data_layer`.
  Text signals may be strings or keywords.

  Several places re-encode or apply this rule and MUST be kept in sync when it changes:
    - [[curated-honeysql]] — SQL mirror used by Metabot schema browsing and the semantic backfill
    - metabase.search.in-place.filter/build-optional-filter-query (the `[:curated …]` methods) — in-place
      engine SQL filter
    - metabase.metabot.db/metabot-metrics-and-models-query — suggested-prompt source filter
    - metabase.queries.curation/card-curation-signals — source-of-truth reader of the Card (and Dashboard)
      signals, shared by metabase.metabot.curation/curated-ids and metabase.queries.recent-views
    - metabase.metabot.curation/curated-ids — source-of-truth check for recent views
    - metabase-enterprise.data-complexity-score.complexity/enumerate-catalogs — set-membership mirror
      for the `:metabot` catalog's Cards (Tables call [[curated?]] directly)
    - metabase-enterprise.search.semantic.db.migration.impl — migrations that recompute the precomputed
      `curated` column for existing index rows

  The signals above are populated at ingestion by the search specs, so a NEW signal must also be added to the spec
  of each model that carries it (cards in metabase.queries.search, dashboards in metabase.dashboards.models.dashboard,
  tables in metabase.warehouse-schema.models.table) and to metabase.search.spec attr-types, and reaches existing rows
  only on reindex / via the migration above. Only cards and dashboards carry `is_remote_synced`.

  Of [[all-official-signals]], only those in `counted` count; `counted` defaults to [[official-signals]]."
  ([signals :- :map]
   (curated? signals (official-signals)))
  ([{:keys [model verified official_collection is_remote_synced is_published root_collection_type data_layer]} :- :map
    counted :- ::collections.schema/official-signals]
   ;; No feature gate: the index stores this result at ingestion, and a signal stays set after its feature is gone
   ;; (an official or remote-synced collection keeps its flag), so the stored flag can count content that the
   ;; feature-gated checks no longer count.
   (boolean
    (or (and (counted :verified) (as-bool verified))
        (and (counted :official_collection) (as-bool official_collection))
        (and (counted :is_remote_synced) (as-bool is_remote_synced))
        (and (or (as-bool is_published)
                 (contains? library-root-collection-types (as-name root_collection_type)))
             ;; published tables count only at the `final` layer; non-table library content has none
             (or (not= (as-name model) "table")
                 (= "final" (as-name data_layer))))))))

(defn curated-honeysql
  "HoneySQL mirror of [[curated?]] for SQL contexts, e.g. backfilling the precomputed `curated` column (with
  [[all-official-signals]] as `counted`).
  Keep in sync with [[curated?]] (the authoritative rule).
  `col` resolves a signal key to a HoneySQL fragment for the target table; pass a constant for any
  column the table lacks (the semantic index has no `is_published`, so it leans on
  `root_collection_type`).
  A `col` that gives nil for a signal counts that signal as false.
  Of [[all-official-signals]], only those in `counted` count; `counted` defaults to [[official-signals]]."
  ([col]
   (curated-honeysql col (official-signals)))
  ([col counted]
   [:coalesce
    (-> [:or]
        (into (for [signal [:verified :official_collection :is_remote_synced]
                    :when  (counted signal)]
                [:is (col signal) true]))
        (conj [:and
               [:or [:is (col :is_published) true]
                [:in (col :root_collection_type) (vec library-root-collection-types)]]
               [:or [:not= (col :model) "table"]
                [:= (col :data_layer) "final"]]]))
    false]))

(defn- non-table-index-column
  "Resolves `signal` with `col`, except that `:is_published`, which only tables carry, resolves to false."
  [col signal]
  (if (= signal :is_published) [:inline false] (col signal)))

(mu/defn curated-index-honeysql :- vector?
  "HoneySQL that is true for the rows of a search index whose stored `curated` is true, except those that only official
  signals outside `counted` make curated. `col` resolves a column key, such as `:curated` or `:model`, to an index
  column. A row of the `table` model keeps its stored `curated` value."
  [col     :- ifn?
   counted :- ::collections.schema/official-signals]
  (let [signal-col (partial non-table-index-column col)]
    [:and
     [:= (col :curated) true]
     [:or
      [:= (col :model) "table"]
      (curated-honeysql signal-col counted)
      [:not (curated-honeysql signal-col all-official-signals)]]]))

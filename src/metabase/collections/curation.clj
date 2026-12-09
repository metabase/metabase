(ns metabase.collections.curation
  "Canonical definition of \"curated\" content, for the browse and search curated filters and Metabot's \"verified or
  curated content\" setting.
  Curated content is verified cards/dashboards, official-collection or remote-synced collection content,
  library/published content, or authoritative tables.
  [[curated?]] is the predicate; [[curated-honeysql]] is its SQL mirror for migrations.
  (The source-of-truth variant that reads signals from cards/dashboards/tables lives in
  `metabase.metabot.curation`, since this foundational module shouldn't reference those higher-level models.)"
  (:require
   [metabase.collections.models.collection :as collection]))

(def library-root-collection-types
  "Collection `type`s (as strings) whose members count as library content."
  (into #{} (map name) collection/library-collection-types))

(defn- as-name
  "Normalize a text signal that may arrive as a keyword or string."
  [v]
  (some-> v name))

(defn- as-bool
  "Coerce a raw boolean signal: only `true`/`1` count as true.
  Guards against DB drivers that surface a boolean column/expression as numeric `0`/`1`, where a plain
  Clojure truthiness check would treat `0` as true."
  [v]
  (or (true? v) (= 1 v)))

(defn curated?
  "Whether the given curation-signal map is curated. THIS IS THE AUTHORITATIVE RULE.
  Reads `:model` `:verified` `:official_collection` `:is_remote_synced` `:is_published` `:root_collection_type`
  `:data_layer` `:data_authority`; text signals may be strings or keywords.

  Several places re-encode or apply this rule and MUST be kept in sync when it changes:
    - [[curated-honeysql]] — SQL mirror of this predicate (used by the semantic backfill)
    - metabase.search.in-place.filter/build-optional-filter-query (the `[:curated …]` methods) — in-place
      engine SQL filter
    - metabase.metabot.db/metabot-metrics-and-models-query — suggested-prompt source filter
    - metabase.metabot.curation/curated-ids — source-of-truth check for recent views
    - metabase-enterprise.data-complexity-score.complexity/enumerate-catalogs — set-membership mirror
      for the `:metabot` catalog's Cards (Tables call [[curated?]] directly)
    - metabase-enterprise.search.semantic.db.migration.impl/add-data-authority-and-curated-columns! —
      recomputes the precomputed `curated` column for existing index rows

  The signals above are populated at ingestion by the search specs, so a NEW signal must also be added to the spec
  of each model that carries it (cards in metabase.queries.search, dashboards in metabase.dashboards.models.dashboard,
  tables in metabase.warehouse-schema.models.table) and to metabase.search.spec attr-types, and reaches existing rows
  only on reindex / via the migration above. Only cards and dashboards carry `is_remote_synced`."
  [{:keys [model verified official_collection is_remote_synced is_published root_collection_type data_layer
           data_authority]}]
  ;; No feature gate: the index stores this result at ingestion, and a signal stays set after its feature is gone
  ;; (an official or remote-synced collection keeps its flag), so the stored flag can count content that the
  ;; feature-gated checks no longer count.
  (boolean
   (or (as-bool verified)
       (as-bool official_collection)
       (as-bool is_remote_synced)
       (and (or (as-bool is_published)
                (contains? library-root-collection-types (as-name root_collection_type)))
            ;; published tables count only at the `final` layer; non-table library content has none
            (or (not= (as-name model) "table")
                (= "final" (as-name data_layer))))
       (= "authoritative" (as-name data_authority)))))

(defn curated-honeysql
  "HoneySQL mirror of [[curated?]] for SQL contexts, e.g. backfilling the precomputed `curated` column.
  Keep in sync with [[curated?]] (the authoritative rule).
  `col` resolves a signal key to a HoneySQL fragment for the target table; pass a constant for any
  column the table lacks (the semantic index has no `is_published`, so it leans on
  `root_collection_type`).
  A `col` that gives nil for a signal counts that signal as false."
  [col]
  [:coalesce
   [:or
    [:is (col :verified) true]
    [:is (col :official_collection) true]
    [:is (col :is_remote_synced) true]
    [:and
     [:or [:is (col :is_published) true]
      [:in (col :root_collection_type) (vec library-root-collection-types)]]
     [:or [:not= (col :model) "table"]
      [:= (col :data_layer) "final"]]]
    [:= (col :data_authority) "authoritative"]]
   false])

(ns metabase.collections.curation
  "Canonical definition of \"curated\" content, for the browse and search curated filters and Metabot's \"verified or
  curated content\" setting.
  Curated content is verified cards/dashboards, official-collection or remote-synced collection content, or
  library/published content. An official collection doesn't count while remote sync is on, as the frontend stops
  showing it as official then.
  [[curated?]] and [[curated-honeysql]] apply the rule in Clojure and SQL. The search indexes store the rule as it
  stands with remote sync off, and [[index-curated?]] and [[index-curated-honeysql]] read that stored flag.
  (The source-of-truth variant that reads signals from cards/dashboards/tables lives in
  `metabase.metabot.curation`, since this foundational module shouldn't reference those higher-level models.)"
  (:require
   [metabase.collections.models.collection :as collection]
   [metabase.premium-features.core :as premium-features]
   [metabase.remote-sync.core :as remote-sync]))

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

(defn curation-opts
  "The [[curated?]] opts for this instance as it is now."
  []
  {:remote-sync-enabled? (remote-sync/enabled?)})

(defn official-collections-count?
  "Whether content in an official collection gets its official treatment now: it ranks higher in search, Metabot calls
  it official, and the live curation checks count it. That takes the `:official-collections` feature, and remote sync
  off, as the frontend stops showing official collections as official while remote sync is on."
  []
  (and (premium-features/has-feature? :official-collections)
       (not (remote-sync/enabled?))))

(defn effective-authority-level
  "A collection's `authority-level` as its official treatment stands now: nil for an official collection while remote
  sync is on, as the frontend stops showing it as official then. For what Metabot is told about a collection."
  [authority-level]
  (when-not (and (= "official" (some-> authority-level name))
                 (remote-sync/enabled?))
    authority-level))

(defn curated?
  "Whether the given curation-signal map is curated. THIS IS THE AUTHORITATIVE RULE.
  Reads `:model` `:verified` `:official_collection` `:is_remote_synced` `:is_published` `:root_collection_type`
  `:data_layer`.
  Text signals may be strings or keywords.
  `:remote-sync-enabled?` of `opts` says whether remote sync is on, see `metabase.remote-sync.core/enabled?`. While it
  is, `:official_collection` doesn't count.

  Several places re-encode or apply this rule and MUST be kept in sync when it changes:
    - [[curated-honeysql]] — SQL mirror used by Metabot schema browsing and the semantic backfill
    - [[index-curated?]] and [[index-curated-honeysql]] — the search index's stored flag, read under remote sync
    - metabase.search.in-place.filter/build-optional-filter-query (the `[:curated …]` methods) — in-place
      engine SQL filter
    - metabase.metabot.db/metabot-metrics-and-models-query — suggested-prompt source filter
    - metabase.metabot.curation/curated-ids — source-of-truth check for recent views
    - metabase-enterprise.data-complexity-score.complexity/enumerate-catalogs — set-membership mirror
      for the `:metabot` catalog's Cards (Tables call [[curated?]] directly)
    - metabase-enterprise.search.semantic.db.migration.impl — migrations that recompute the precomputed
      `curated` column for existing index rows
    - [[official-collections-count?]] — the live checks of official collections (ranking, the in-place filter,
      Metabot)

  The signals above are populated at ingestion by the search specs, so a NEW signal must also be added to the spec
  of each model that carries it (cards in metabase.queries.search, dashboards in metabase.dashboards.models.dashboard,
  tables in metabase.warehouse-schema.models.table) and to metabase.search.spec attr-types, and reaches existing rows
  only on reindex / via the migration above. Only cards and dashboards carry `is_remote_synced`."
  [{:keys [model verified official_collection is_remote_synced is_published root_collection_type data_layer]}
   {:keys [remote-sync-enabled?]}]
  ;; No feature gate: the index stores this result at ingestion, and a signal stays set after its feature is gone
  ;; (an official or remote-synced collection keeps its flag), so the stored flag can count content that the
  ;; feature-gated checks no longer count.
  (boolean
   (or (as-bool verified)
       (and (not remote-sync-enabled?) (as-bool official_collection))
       (as-bool is_remote_synced)
       (and (or (as-bool is_published)
                (contains? library-root-collection-types (as-name root_collection_type)))
            ;; published tables count only at the `final` layer; non-table library content has none
            (or (not= (as-name model) "table")
                (= "final" (as-name data_layer)))))))

(defn curated-honeysql
  "HoneySQL mirror of [[curated?]] for SQL contexts, e.g. backfilling the precomputed `curated` column.
  Keep in sync with [[curated?]] (the authoritative rule).
  `col` resolves a signal key to a HoneySQL fragment for the target table; pass a constant for any
  column the table lacks (the semantic index has no `is_published`, so it leans on
  `root_collection_type`).
  A `col` that gives nil for a signal counts that signal as false.
  `opts` are those of [[curated?]]."
  [col {:keys [remote-sync-enabled?]}]
  [:coalesce
   [:or
    [:is (col :verified) true]
    (when-not remote-sync-enabled?
      [:is (col :official_collection) true])
    [:is (col :is_remote_synced) true]
    [:and
     [:or [:is (col :is_published) true]
      [:in (col :root_collection_type) (vec library-root-collection-types)]]
     [:or [:not= (col :model) "table"]
      [:= (col :data_layer) "final"]]]]
   false])

(defn index-curated?
  "Whether a search index row is curated under `opts` (those of [[curated?]]).
  The index stores `:curated` as [[curated?]] gives it with remote sync off. Remote sync is a setting, not a signal of
  the row, so applying it at query time keeps every row right when it turns on or off. While it is on, a row that is
  curated only through its official collection doesn't count.
  `row` carries `:curated` and the signals [[curated?]] reads. The semantic index has no `:is_published`, which only
  tables carry, and a table is never in an official collection, so that row's stored flag stands."
  [row opts]
  (and (as-bool (:curated row))
       (or (not (:remote-sync-enabled? opts))
           (not (as-bool (:official_collection row)))
           (curated? row opts))))

(defn index-curated-honeysql
  "HoneySQL mirror of [[index-curated?]], for the search filters and the `curated` flag of results.
  `col` and `opts` are those of [[curated-honeysql]]."
  [col {:keys [remote-sync-enabled?] :as opts}]
  (if remote-sync-enabled?
    [:and
     [:is (col :curated) true]
     [:or
      [:not [:is (col :official_collection) true]]
      (curated-honeysql col opts)]]
    [:is (col :curated) true]))

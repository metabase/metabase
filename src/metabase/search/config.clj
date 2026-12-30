(ns metabase.search.config
  (:require
   [metabase.api.common :as api]
   [metabase.config.core :as config]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.search.settings :as search.settings]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *db-max-results*
  "Number of raw results to fetch from the database. This number is in place to prevent massive application DB load by
  returning tons of results; this number should probably be adjusted downward once we have UI in place to indicate
  that results are truncated.

  Under normal situations it shouldn't be rebound, but it's dynamic to make unit testing easier."
  1000)

(defn db-fetch-limit
  "The rows a search engine fetches: one more than [[*db-max-results*]], so that search can tell a result that fills
  the cap from one that the cap cut short."
  []
  (inc *db-max-results*))

(def ^:const max-filtered-results
  "Number of results to return in an API response"
  1000)

(def ^:const stale-time-in-days
  "Results older than this number of days are all considered to be equally old. In other words, there is a ranking
  bonus for results newer than this (scaled to just how recent they are). c.f. `search.scoring/recency-score`"
  30)

(def ^:const dashboard-count-ceiling
  "Results in more dashboards than this are all considered to be equally popular."
  10)

(def ^:const view-count-scaling-percentile
  "The percentile of the given search model's view counts, to be multiplied by [[view-count-scaling]].
  The larger this value, the longer it will take for the score to approach 1.0. It will never quite reach it."
  0.99)

(def ^:const surrounding-match-context
  "Show this many words of context before/after matches in long search results"
  2)

(def model->db-model
  "Mapping of model name to :db_model and :alias"
  (cond-> api/model->db-model
    config/ee-available? (assoc "data-app" {:db-model :model/DataApp :alias :data-app})))

;; We won't need this once fully migrated to specs, but kept for now in case legacy cod falls out of sync
(def excluded-models
  "Set of models that should not be included in search results."
  #{"dashboard-card"
    "dashboard-tab"
    "dimension"
    "permissions-group"
    "pulse"
    "pulse-card"
    "pulse-channel"
    "snippet"
    "timeline"
    "user"})

;; TODO we could almost replace this using the spec, but there are two blockers
;; - We do not cover index-entity yet
;; - We also need to provide an alias (and this must match the API one for legacy)
(def model-to-db-model
  "Mapping from string model to the Toucan model backing it."
  (apply dissoc model->db-model excluded-models))

(def all-models
  "Set of all valid models to search for. "
  (set (keys model-to-db-model)))

(def curated-search-models
  "Search models that can carry a curation signal, so the `:curated` filter restricts to these (and
  keeps them consistent across the appdb and in-place engines). Includes `table`, which is exactly why
  curated content stays visible where the older verified-only filter dropped it (BOT-1536).
  Measures and segments count as curated when their parent table is published into the Library."
  #{"card"
    "dashboard"
    "dataset"
    "measure"
    "metric"
    "segment"
    "table"})

(def models-search-order
  "The order of this list influences the order of the results: items earlier in the
  list will be ranked higher."
  (cond-> ["dashboard" "metric" "segment" "measure" "indexed-entity" "card" "dataset" "collection" "table" "action"
           "document" "exploration" "transform"]
    config/ee-available? (conj "data-app")
    true                 (conj "database")))

(assert (= all-models (set models-search-order)) "The models search order has to include all models")

(def static-default-weights
  "Base scorer weights that every search inherits.
  Each context layers its overrides on top (see [[static-context-weights]] and [[weights]])."
  {:pinned              0
   :bookmarked          1
   :recency             1
   :user-recency        5
   :dashboard           0
   :model               2
   :view-count          2
   :text                5
   :mine                1
   ;; An exact (case-insensitive) name match is the strongest single intent signal: :exact (100) overpowers
   ;; any one curation tier (the :data-picker boosts: :official-collection/library 80, :official-collection/official
   ;; and :verified 35 each).
   ;; Base text/recency scorers (0–5) only break ties within a tier.
   :exact               100
   :prefix              0
   ;; Curation badges act as tie-breakers by default; the :data-picker context boosts them (to 35 each).
   ;; :official-collection gives an item one tier: :library in the Library, :official (1 when unset) in another
   ;; official or remote-synced collection. Library membership is a curation signal for choosing data sources, so its
   ;; tier is off by default; the :data-picker and :metabot contexts turn it on, at a level an exact match can override.
   :official-collection         1
   :official-collection/library 0
   :verified                    1
   ;; RRF is the "Reciprocal Rank Fusion" score used by the semantic search backend to blend semantic and keyword scores
   :rrf                 500
   ;; Maps the backend's cosine distance to a [0, 1] score: 1 = identical vector, 0 = maximally distant or keyword-only hit.
   :semantic-distance   10})

(def static-context-weights
  "Per-context scorer overrides, keyed by [[normalized-contexts]].
  Merged onto [[static-default-weights]] for that context (see [[weights]])."
  {:global
   {:prefix               5
    :model/collection     1
    :model/dashboard      1
    :model/metric         1
    :model/dataset        0.8
    :model/table          0.8
    :model/indexed-entity 0.5
    :model/database       0.5
    :model/question       0}
   :entity-picker
   {:model/table    1
    :model/dataset  1
    :model/metric   1
    :model/question 0}
   :data-picker
   ;; Boost curated items when picking a data source, but keep them curation-tier signals that an exact
   ;; name match (:exact 100) can overpower. Library content gets the library tier instead of the official one.
   {:official-collection/library  80
    :official-collection/official 35
    :verified                     35}
   ;; TODO: lift :data-layer up to :default. It's a structural signal (every visible warehouse
   ;; table gets `data_layer "final"`), so the +33 boost flips orderings across every search
   ;; surface and breaks e2e specs that pin specific top results. To make progress:
   ;;
   ;; - Update the e2e snapshot in `e2e/snapshot-creators/default.cy.snap.js` so the sample-DB
   ;;   tables aren't all at `final` (mark non-essential ones `internal`/`hidden`), or
   ;; - Rewrite the brittle assertions to not depend on a specific top result.
   ;;
   ;; Affected specs (broken by an earlier lift attempt):
   ;;
   ;; - `search.cy.spec.js`
   ;; - `models.cy.spec.js`
   ;; - `documents.cy.spec.ts`
   ;; - `rich-text-input.cy.spec.ts`
   ;; - `custom-viz.cy.spec.ts`
   ;; - `search-snowplow.cy.spec.js`
   :metabot
   ;; Metabot searches for data sources, so it uses the data picker's library boost.
   ;; General search needs the boost too, because library-only retrieval falls back to it.
   {:official-collection/library 80
    ;; An exact name match must win.
    ;; So :exact is larger than the library boost, the largest type boost and the tie-breakers combined.
    :exact               150
    ;; Popularity and recency only break ties within a tier.
    ;; Recency alone (0.4) stays below the narrowest tier gap (1).
    ;; All of them together (1.9) stay below the gap that keeps a metric over a final-layer table (2).
    :view-count          0.5
    :bookmarked          0.5
    :mine                0.5
    :recency             0.2
    :user-recency        0.2
    ;; Relevance has to be able to cross that gap, or any metric that matches at all outranks a better-matching table.
    ;; The scorer maps cosine distance d to 1 - d/2, so at double the default a 0.2 difference in distance (2) does it.
    :semantic-distance   20
    :data-layer          33
    :data-layer/final    1     ; ≈ 33
    ;; New tables use the internal layer by default, so an ordinary table gets this score even if nobody has vetted it.
    ;; That score ranks it above dashboards, questions, and models.
    :data-layer/internal 0.3   ; ≈ 10
    :data-layer/hidden   0.03  ; ≈ 1
    ;; Semantic-layer content ranks above saved questions, and saved questions above models.
    ;; Tables are ranked mostly by :data-layer; their small type boost only keeps a table above a model.
    ;; A metric beats every table on an equal match: the semantic layer leads a final-layer table (33 + 1) by 2.
    ;; That is more than the tie-breakers add together, but small enough that a clearly better match wins.
    ;;
    ;; Every search model is listed, because [[models-search-order]] supplies a fallback boost for any left out.
    ;; Collections and actions are here because MCP search uses this context and returns them.
    :model                10
    :model/metric         3.6   ; = 36
    :model/measure        3.6   ; = 36
    :model/segment        3.6   ; = 36
    :model/dashboard      0.3   ; = 3
    :model/card           0.3   ; = 3
    :model/table          0.1   ; = 1
    :model/collection     0.1   ; = 1
    :model/dataset        0
    :model/document       0
    :model/transform      0
    :model/database       0
    :model/action         0
    :model/exploration    0
    :model/indexed-entity 0}})

(def known-rankers
  "Scorer keys the weights API accepts as overrides: the union across [[static-default-weights]] and every
  [[static-context-weights]] profile.
  Namespaced scorer params (e.g. `:model/dashboard`) collapse to their namespace (`:model`)."
  (into #{}
        (map #(if (namespace %) (keyword (namespace %)) %))
        (concat (keys static-default-weights)
                (mapcat keys (vals static-context-weights)))))

(defn- scorer-key? [k]
  (and (keyword? k) (contains? known-rankers (if (namespace k) (keyword (namespace k)) k))))

(mr/def ::scorer-key
  "A weights map key: a scorer name, optionally namespaced with a scorer-specific parameter (e.g.
  `:model/dashboard`), that collapses to one of [[known-rankers]]."
  [:fn scorer-key?])

(mr/def ::weights
  [:map-of ::scorer-key number?])

(defn- build-filters [definitions]
  (u/for-map [[k definition] definitions]
    [k (merge {:field            (u/->snake_case_en (name k))
               :supported-value? (constantly true)}
              definition
              {:type (keyword "metabase.search.filter" (name (:type definition)))})]))

(def filters
  "Search filters, their value schemas, and SQL representations."
  (build-filters
   {:archived       {:type :single-value, :schema :boolean}
    :collection-id  {:type :collection-hierarchy, :schema ms/PositiveInt}
    :created-at     {:type :date-range, :field "model_created_at", :schema ms/NonBlankString}
    :creator-id     {:type :list, :schema [:set ms/PositiveInt]}
    :database-id    {:type :single-value, :schema ms/PositiveInt}
    :id             {:type :id-list, :field "model_id", :schema [:set ms/PositiveInt]}
    :last-edited-at {:type :date-range, :schema ms/NonBlankString}
    :last-editor-id {:type :list, :schema [:set ms/PositiveInt]}
    :native-query   {:type :native-query, :schema true?}
    :verified       {:type :verified, :schema true?, :supported-value? #{true}}
    :curated        {:type :curated, :schema true?, :supported-value? #{true}}
    :display-type   {:type :list, :schema [:set ms/NonBlankString]}}))

(defn- filter-values-schema [input?]
  (into [:map {:closed true}]
        (for [[k {value-schema :schema}] (dissoc filters :archived :native-query)]
          [k {:optional true}
           (if input?
             [:maybe value-schema]
             (if (and (vector? value-schema) (= :set (first value-schema)))
               (into [:set {:min 1}] (rest value-schema))
               value-schema))])))

(mr/def ::filters
  "Optional search filters, keyed by their registry names."
  (filter-values-schema false))

(mr/def ::filters.input
  "Filter inputs before nil and empty values are removed."
  (filter-values-schema true))

(def ^:private filter-defaults-by-context
  ;; Keyed by [[normalized-contexts]] plus a `:default` base; the broad-search surfaces share `:global`.
  {:default {:archived                            false
             ;; keys will typically those in [[filters]], but this is an atypical filter.
             ;; we plan to generify it, by precalculating it on the index.
             :filter-items-in-personal-collection "all"}
   :global  {:filter-items-in-personal-collection "exclude-others"}})

(defn filter-default
  "Get the default value for the given filter in the given context."
  [_engine context filter-key]
  (let [fetch (fn [ctx] (when ctx (-> filter-defaults-by-context (get ctx) (get filter-key))))]
    (or (fetch context) (fetch :default))))

(declare normalized-context)

(defn- normalize-override-keys
  "Re-key persisted weight overrides ([[search.settings/experimental-search-weight-overrides]]) by
  [[normalized-context]], merging overrides whose alias has since collapsed onto the surviving context.
  Legacy flat `{scorer weight}` overrides fold into the `:default` base, losing to an explicit `:default`."
  [overrides]
  (let [;; legacy overrides (pre-#50338) were a flat {scorer weight} map with no context layer, so they
        ;; applied to every context; these are the entries whose value is a bare weight, not a per-context map
        legacy (into {} (remove (comp map? val)) overrides)
        nested (reduce-kv (fn [acc context weight-overrides]
                            (let [normalized (normalized-context context)]
                              (update acc normalized
                                      ;; when an alias and its normalized context both carry overrides the
                                      ;; normalized one wins -- it's what the weights API writes today
                                      (if (= context normalized)
                                        #(merge % weight-overrides)
                                        #(merge weight-overrides %)))))
                          {}
                          ;; sorted so the winner is deterministic when several aliases collapse to one
                          ;; normalized context (the normalized key still wins; among aliases the lowest-sorted)
                          (into (sorted-map) (filter (comp map? val)) overrides))]
    (cond-> nested
      ;; :default feeds every context, so folding the flat weights there preserves their global reach
      (seq legacy) (update :default #(merge legacy %)))))

;; This gets called *a lot* during a search request, so we'll almost certainly need to optimize it. Maybe just TTL.
(defn weights
  "Strength of the various scorers. Copied from metabase.search.in-place.scoring, but allowing divergence."
  ([]
   (weights {}))
  ([{request-overrides :weights, :keys [context]}]
   (let [context          (or context :default)
         system-overrides (normalize-override-keys (search.settings/experimental-search-weight-overrides))]
     (if (= :all context)
       (merge-with merge (assoc static-context-weights :default static-default-weights) system-overrides)
       (merge static-default-weights
              ;; Not sure which of the next two should have precedence, arguments for both "¯\_(ツ)_/¯"
              (get system-overrides :default)
              (get static-context-weights context)
              (get system-overrides context)
              request-overrides)))))

(defn weight
  "The relative strength the corresponding score has in influencing the total score."
  [search-ctx scorer-key]
  (get (weights search-ctx) scorer-key (when-not (namespace scorer-key) 0)))

(defn scorer-param
  "Get a nested parameter scoped to the given scorer"
  [search-ctx scorer-key param-key]
  (let [flat-key (keyword (name scorer-key) (name param-key))]
    (weight search-ctx flat-key)))

(defn model->alias
  "Given a model string returns the model alias"
  [model]
  (-> model model-to-db-model :alias))

(mu/defn column-with-model-alias :- keyword?
  "Given a column and a model name, Return a keyword representing the column with the model alias prepended.

  (column-with-model-alias \"card\" :id) => :card.id)"
  [model-string :- ms/KeywordOrString
   column       :- ms/KeywordOrString]
  (keyword (str (name (model->alias model-string)) "." (name column))))

(def SearchableModel
  "Schema for searchable models"
  (into [:enum] all-models))

(def vector-search-strategies
  "Valid semantic-search vector-search strategies, as keywords. Mastered here (rather than in the EE module)
  so the OSS search API param and the EE semantic-search setting validation share one definition.
  Note: the per-strategy dispatch in [[metabase-enterprise.search.semantic.index/semantic-search-query]] is a
  separate dispatch (unknown strategies fall back to `:brute-force`) and must be updated by hand when
  adding a strategy.

   - `:hnsw`                   approximate, index-backed, post-filters the candidate set
   - `:brute-force`            exact, filter-first full scan (skips the index)
   - `:hnsw-iterative-relaxed` index-backed iterative scan, filters inline, results in approximate distance
                               order (pgvector `hnsw.iterative_scan = relaxed_order`)
   - `:hnsw-iterative-strict`  as above but exact distance order (`hnsw.iterative_scan = strict_order`)

  The iterative scan keeps pulling neighbours until the limit is met or `hnsw.max_scan_tuples` is hit; the
  `ef-search` and `max-scan-tuples` knobs tune it further."
  [:hnsw :brute-force :hnsw-iterative-relaxed :hnsw-iterative-strict])

(def hnsw-index-backed-strategies
  "The subset of [[vector-search-strategies]] that read the HNSW index. Selecting one of these must build the
  index just-in-time, and a query under one must fail fast when the index is missing. `:brute-force` is the
  only strategy that needs no index."
  #{:hnsw :hnsw-iterative-relaxed :hnsw-iterative-strict})

(def ^:private ui-contexts
  "Search `context` values issued by the frontend, one per UI surface.
  Selects ranking weights ([[static-context-weights]]) and filter defaults ([[filter-defaults-by-context]]).
  Keep in sync with the frontend `SearchContext` type (frontend/src/metabase-types/api/search.ts).
  Give every value a comment naming the surface that issues it."
  [:basic-actions       ; the command palette's basic-actions "do any models exist?" gate (New action), not a user search
   :browse              ; the Browse models / Browse metrics pages
   :command-palette     ; the ⌘K command palette
   :data-picker         ; picking a data source (table/model/metric) while building a query
   :dependencies        ; the dependency-graph entry search (EE)
   :document            ; entity references embedded in documents
   :embedding-setup     ; embedding/SDK setup and preview resource selection
   :entity-picker       ; the entity-picker modal (cards, dashboards, collections, …)
   :library             ; the data-studio Library page (EE)
   :search-app          ; the full-page search results app
   :search-bar          ; the global navbar search typeahead
   :type-filter])       ; the search type-filter dropdown's available-models lookup

(def ^:private non-ui-contexts
  "Search `context` values for non-frontend callers.
  Excluded from the frontend `SearchContext` type so the frontend cannot use them."
  [:api       ; programmatic / third-party API access
   :metabot]) ; Metabot searches; accepted over HTTP too, for debugging and reproduction

(def ^:private contexts
  "All valid search request `context` values: [[ui-contexts]] plus [[non-ui-contexts]]."
  (into ui-contexts non-ui-contexts))

(def Context
  "Malli enum for the search request `context` query parameter, over every value in [[contexts]].
  The `:decode/string keyword` hook coerces the query-string value (e.g. \"search-app\") to a keyword."
  (into [:enum {:decode/string keyword}] contexts))

(def context->normalized-context
  "Collapses search `context` values that should rank and filter alike onto a shared normalized context.
  Only genuine remappings appear here; an unlisted context normalizes to itself and inherits `:default`.
  Add an entry to make a surface share another's ranking/filter profile; omit it to keep the surface's own."
  ;; TODO (Chris 2026-06-08) -- the nav search bar is deliberately left off `:global` for now so it keeps
  ;; the default filters/weights; decide whether any of its behaviour should be DRYed up with the other
  ;; broad-search surfaces.
  {:search-app      :global
   :command-palette :global
   :type-filter     :global})

(assert (every? (set contexts) (keys context->normalized-context))
        "context->normalized-context keys must be valid contexts")

(def normalized-contexts
  "Context values [[normalized-context]] can return: the remap targets plus every un-remapped context.
  [[static-context-weights]] and [[filter-defaults-by-context]] are keyed by these (each also has a
  `:default` base entry)."
  (into (set (vals context->normalized-context))
        (remove (set (keys context->normalized-context)))
        contexts))

(def NormalizedContext
  "Malli enum schema for a normalized search context (see [[normalized-contexts]])."
  (into [:enum] (sort normalized-contexts)))

(defn normalized-context
  "Normalize a search `context` for weight and filter-default lookup.
  Contexts that should behave alike collapse to a shared value; all others map to themselves.
  Also used by the `/api/search/weights` endpoints so stored/read override keys agree with search."
  [context]
  (get context->normalized-context context context))

(def card-models
  "The search models stored as cards."
  ["card" "dataset" "metric"])

(def analytics-card-contexts
  "Normalized search contexts that return questions, models and metrics from the audit app's `analytics` namespace.
  Every other context, pickers and the embedding setup among them, leaves them out."
  #{:global :search-bar})

(defn analytics-cards-allowed?
  "Whether a search with `context` returns cards from the `analytics` namespace (see [[analytics-card-contexts]])."
  [context]
  (contains? analytics-card-contexts (normalized-context context)))

(assert (every? (partial mr/validate NormalizedContext) (keys static-context-weights))
        "static-context-weights must be keyed by normalized contexts")

(mr/def ::vector-search
  "Semantic-search overrides. Absent keys use the corresponding settings."
  [:map {:closed true}
   [:strategy             {:optional true} (into [:enum] vector-search-strategies)]
   [:ef-search            {:optional true} pos-int?]
   [:max-scan-tuples      {:optional true} pos-int?]
   [:explain?             {:optional true} :boolean]
   [:force-index?         {:optional true} :boolean]
   [:allow-missing-index? {:optional true} :boolean]])

(def SearchContext
  "Search options after defaults, engine selection, and filter normalization."
  [:map {:closed true}
   ;; Called at results dispatch for every engine attempted, including nested fallbacks.
   [:on-engine                           {:optional true} fn?]
   [:current-user-id                     pos-int?]
   [:is-superuser?                       :boolean]
   [:is-impersonated-user?                :boolean]
   [:is-sandboxed-user?                   :boolean]
   [:is-routed-user?                      :boolean]
   [:archived?                           [:maybe :boolean]]
   [:models                              [:set SearchableModel]]
   [:filters                             ::filters]
   [:context                             {:optional true} [:maybe :keyword]]
   [:search-engine                       {:optional true} :keyword]
   ;; Attribution for an internal fallback or a page fused from several successful searches.
   [:telemetry-engine                   {:optional true} :keyword]
   [:telemetry-caller                   {:optional true} [:enum :api :metabot :mcp]]
   ;; Longest input query on a fused page, which has no single search string.
   [:telemetry-query-length             {:optional true} nat-int?]
   [:search-string                       {:optional true} [:maybe ms/NonBlankString]]
   [:weights                             {:optional true} [:maybe ::weights]]
   [:vector-search                       {:optional true} ::vector-search]
   [:vector-selection                    {:optional true} [:enum :cutoff :floor]]
   [:vector-k                            {:optional true} pos-int?]
   ;; With the `:floor` selection, also return the nearest hits up to this count, each marked `:extra_candidate`.
   ;; The caller must drop the ones it does not use.
   [:candidate-k                         {:optional true} pos-int?]
   [:filter-items-in-personal-collection {:optional true} [:enum "all" "only" "only-mine" "exclude" "exclude-others"]]
   [:limit-int                           {:optional true} ms/Int]
   [:offset-int                          {:optional true} ms/Int]
   [:search-native-query                 {:optional true} true?]
   [:calculate-available-models?         {:optional true} :boolean]
   [:model-counts?                       {:optional true} :boolean]
   [:include-dashboard-questions?        {:optional true} :boolean]
   [:include-metadata?                   {:optional true} :boolean]
   ;; The time that recency scores count from, the database's current time unless given. A search that runs more than
   ;; one query and merges their results by score gives all of them the same one.
   [:scored-at                           {:optional true} (ms/InstanceOfClass java.time.OffsetDateTime)]
   [:enabled-transform-source-types      [:set ms/NonBlankString]]])

(defmulti column->string
  "Turn a complex column into a string"
  {:arglists '([column-value model column-name])}
  (fn [_column-value model column-name]
    [(keyword model) column-name]))

(defmethod column->string :default
  [value _ _]
  value)

(defmethod column->string [:card :dataset_query]
  [value _ _]
  (or (when-let [query (not-empty ((lib-be/transform-query :out) value))]
        (when (lib/native-only-query? query)
          (lib/raw-native-query query)))
      ""))

(ns metabase.metabot.curation
  "Source-of-truth curation checks for Metabot: the recent-view context, and the tools that must stay within curated
  content when a Metabot has `use_verified_content` on (see [[curated-only?]]).
  Reads each item's curation signals straight from the source tables and applies the canonical
  [[metabase.collections.curation/curated?]] predicate, so it has no dependency on the search index being
  present, fresh, or complete, and can't drift from the rule.
  Lives in metabot rather than collections.curation because it reads cards/dashboards/tables/reviews, which
  are higher-level models a foundational module shouldn't reference; a consistency test pins it to the
  `curated` flag of search results."
  (:require
   [clojure.set :as set]
   [metabase.audit-app.core :as audit-app]
   [metabase.collections.curation :as curation]
   [metabase.collections.models.collection :as collection]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.walk :as lib.walk]
   [metabase.metabot.db :as metabot.db]
   [metabase.metabot.schema :as metabot.schema]
   [metabase.metabot.tools.recoverable.common :as recoverable.common]
   [metabase.models.interface :as mi]
   [metabase.premium-features.core :as premium-features]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

;;; ----- Session -----

(def ^:private curation-exemptions
  "What `use_verified_content` does not restrict for each profile: `:tools` (its tools reach content that isn't curated,
  and its search and recent views still hold only curated content) or `:all` (its search and recent views too). A
  profile that isn't here is restricted everywhere. The nlq profile discovers data through the Library index, which
  carries its own scope; `nlq-fallback` serves the same profile with general search. The sql profile writes SQL, which
  the product decision leaves outside the rule, and reads raw tables' columns to do it. The doctor troubleshoots
  content for a superuser, and the content that fails is often not curated."
  {:nlq          :tools
   :nlq-fallback :tools
   :sql          :tools
   :doctor       :all})

(defn- exemption [metabot profile-id]
  (when (:use_verified_content metabot)
    (get curation-exemptions (some-> profile-id name keyword) :none)))

(defn curated-only?
  "Whether a Metabot tool running for the Metabot row `metabot` under `profile-id` may only reach curated content:
  the Metabot has `use_verified_content` on and the profile has no exemption (see [[curation-exemptions]])."
  [metabot profile-id]
  (= :none (exemption metabot profile-id)))

(defn curated-search?
  "Whether a Metabot search for the Metabot row `metabot` under `profile-id` returns only curated content: the Metabot
  has `use_verified_content` on and the profile's search is not exempt (see [[curation-exemptions]])."
  [metabot profile-id]
  (contains? #{:none :tools} (exemption metabot profile-id)))

;;; ----- Curation signals -----

(def ^:private report-card-models
  "Search-model strings backed by `report_card`, moderated as \"card\"."
  #{"card" "dataset" "metric"})

(def curation-features
  "The premium feature of each curation signal of [[feature-gates]], any one of which lets a Metabot be limited to
  curated content."
  {:verified?      :content-verification
   :official?      :official-collections
   :remote-synced? :remote-sync
   :library?       :library})

(def ^:private official-signal-gates
  "The official signal of each gate of [[feature-gates]] that has one."
  {:verified?      :verified
   :official?      :official_collection
   :remote-synced? :is_remote_synced})

(mu/defn feature-gates :- ::metabot.schema/curation-gates
  "Which curation signals count now: each whose feature the licence grants, and of the official signals, only those
  in [[curation/official-signals]]. The signals are read live from the source tables, where a review, an official or
  remote-synced collection, or a Library stays after a downgrade, so each one counts only while its feature is
  active, as in [[metabot.db/metabot-metrics-and-models]] and the in-place search filter."
  []
  (let [counted (curation/official-signals)]
    (into {}
          (for [[gate feature] curation-features
                :let [signal (official-signal-gates gate)]]
            [gate (and (or (nil? signal) (contains? counted signal))
                       (premium-features/has-feature? feature))]))))

(defn- verified-item-ids
  "Subset of `ids` whose most-recent moderation review for `item-type` is \"verified\"."
  [ids item-type]
  (if (empty? ids)
    #{}
    (metabot.db/verified-item-ids ids item-type)))

(defn- collection-info
  "`collection-id → {:authority_level :is_remote_synced :location :type}` for the given ids."
  [coll-ids]
  (when (seq coll-ids)
    (update-vals (metabot.db/collection-curation-info-by-id coll-ids)
                 #(select-keys % [:authority_level :is_remote_synced :location :type]))))

(defn- root-id-of
  "The id of the top-level ancestor in `location`, or nil for a top-level Collection."
  [location]
  (when (and location (not= "/" location))
    (first (collection/location-path->ids location))))

(defn- root-collection-types
  "The type of the top-level ancestors of the Collections of `coll-id->info`, by ancestor id, read together."
  [coll-id->info]
  (let [root-ids (into #{} (keep (comp root-id-of :location)) (vals coll-id->info))]
    (if (seq root-ids)
      (into {}
            (keep (fn [[id {:keys [location type]}]] (when (= "/" location) [id type])))
            (metabot.db/collection-curation-info-by-id root-ids))
      {})))

(defn- root-collection-type-of
  "The `:type` of the top-level ancestor of the Collection with `coll-id`, which is its own type when it is top-level."
  [coll-id->info root-id->type coll-id]
  (when coll-id
    (let [{:keys [location type]} (get coll-id->info coll-id)]
      (if-let [root-id (root-id-of location)]
        (get root-id->type root-id)
        type))))

(defn- moderatable-curation-signals
  "`[id signal-map]` pairs for collection-housed, moderatable models (report_card-backed and dashboards). An archived
  item, or a Card owned by a document, gets no pair: search never returns either, so neither is curated."
  [search-model t2-model item-type ids]
  (let [{:keys [verified? official? remote-synced? library?]} (feature-gates)
        rows     (->> (case t2-model
                        :model/Card      (metabot.db/card-curation-rows ids)
                        :model/Dashboard (metabot.db/dashboard-curation-rows ids))
                      (remove #(or (:archived %) (:document_id %))))
        coll     (collection-info (into #{} (keep :collection_id) rows))
        roots    (if library? (root-collection-types coll) {})
        verified (if verified? (verified-item-ids (mapv :id rows) item-type) #{})]
    (for [{:keys [id collection_id]} rows]
      [id {:model                search-model
           :verified             (contains? verified id)
           ;; authority_level is keyword-transformed on read (collection :type is not — it stays a string,
           ;; which is what curated? and library-root-collection-types expect)
           :official_collection  (and official? (= :official (:authority_level (get coll collection_id))))
           :is_remote_synced     (and remote-synced? (:is_remote_synced (get coll collection_id)))
           :root_collection_type (when library? (root-collection-type-of coll roots collection_id))}])))

(defn- table-curation-signals
  "The `[id signal-map]` pairs for tables, whose curation comes from is_published and data_layer.
  An inactive or hidden table, or one on a routing destination or the audit database, gets no pair: search
  never returns it, so it isn't curated.
  The pairs intentionally omit root_collection_type: the table search spec joins the collection only for
  published tables, and for a published table is_published already decides curation, so the root type never
  changes a table's verdict.
  Omitting it avoids re-deriving from a possibly-stale collection_id.
  The is_published signal is coerced to a boolean here, so a Table without settings counts as unpublished."
  [ids]
  (let [{:keys [library?]} (feature-gates)
        rows          (metabot.db/table-curation-rows ids)
        destinations  (let [db-ids (into #{} (keep :db_id) rows)]
                        (if (seq db-ids) (metabot.db/destination-database-ids db-ids) #{}))]
    (for [{:keys [id db_id active is_published data_layer]} rows
          :when (and active
                     (not= :hidden (some-> data_layer keyword))
                     (not (contains? destinations db_id))
                     (not= db_id audit-app/audit-db-id))]
      [id {:model        "table"
           :is_published (boolean (and library? is_published))
           :data_layer   data_layer}])))

(defn- curation-signals
  "`[id signal-map]` pairs for the given search-model string and ids, read from source-of-truth tables."
  [model ids]
  (cond
    (report-card-models model) (moderatable-curation-signals model :model/Card "card" ids)
    (= "dashboard" model)      (moderatable-curation-signals model :model/Dashboard "dashboard" ids)
    (= "table" model)          (table-curation-signals ids)))

(def ^:private curation-batch-size
  "How many ids one curation lookup reads at a time. Curated-only listings can judge every table in a warehouse, and
  one `IN (...)` over all of them could exceed the app DB's bind-parameter limit (65535 on Postgres)."
  10000)

(defn curated-ids
  "Of `model+ids` (`[search-model-string id]` pairs), return the subset that are curated.
  Reads each item's signals from the source tables and applies [[curation/curated?]], with no search-index
  dependency. Recognizes the Metabot recent-view models: card/dataset/metric, dashboard, table."
  [model+ids]
  (let [counted (curation/official-signals)]
    (into #{}
          (for [[model ids]  (u/group-by first second conj #{} model+ids)
                batch        (partition-all curation-batch-size ids)
                [id signals] (curation-signals model (vec batch))
                :when        (curation/curated? signals counted)]
            [model id]))))

;;; ----- Query sources -----
;;;
;;; One rule for what a curated-only Metabot may query, shared by `construct_notebook_query`, `run_query` over a
;;; viewed saved question, and the metric reads of `read_resource`, `list_available_fields`, and `get_field_values`,
;;; so an uncurated Table can't be reached by naming it directly rather than finding it through search (BOT-1649).
;;; A curated entity covers what `read_resource` exposes through it:
;;; - a curated Table or Card covers the Tables one FK hop away (its related tables) as joins: their rows and
;;;   columns are exposed through the join, as `read_resource` exposes them through the curated entity, but the
;;;   query's own source must be curated itself, or be what a curated metric in the query is defined on;
;;; - a curated metric covers the Table or Card it's defined on (its primary source) and that source's related
;;;   tables; the Tables its definition merely joins are reachable as joins only, and widen coverage no further;
;;; - a curated Table or Card covers the metrics defined on it: an uncurated metric may be used when its definition
;;;   passes this rule standing alone, which is also how a metric read is judged, so the two sides agree by
;;;   construction. The metrics a definition references are judged the same way in turn;
;;; - a measure or segment is usable when its Table, and every Table its definition reads, is curated or covered.

(declare uncurated-query-sources)

(def ^:private max-metric-nesting
  "Deepest chain of metric references the curation check follows. Deeper, or cyclic, references fail closed."
  10)

(defn- definition-query
  "`definition` (a Card's dataset query, or a measure's or segment's definition, legacy or MBQL 5) as a query against
  `mp`, or nil when it's empty or can't be built, which the callers treat as uncurated."
  [mp definition]
  (when (seq definition)
    (try
      (lib/query mp definition)
      (catch Exception e
        (log/debug e "Curation check can't build a definition query; treating it as uncurated")
        nil))))

(defn- metric-context
  "State for one judgement of a query's metrics. Two values scope it: `:seen`, the metrics being judged up the
  current reference chain (the cycle guard), and `:root`, the metric a batch judges (nil outside a batch). `:state`,
  the one atom of the judgement, holds:
  - `:definitions`, a map of `:database-id` (nil outside a batch) -> metric id -> definition query, so each Card is
    loaded once ([[load-metric-definitions!]]);
  - `:verdicts`, a map of `[root id depth]` -> verdict, so a metric reachable through several references is judged
    once per depth ([[metric-ok?]]);
  - `:curation`, a map of `[model id]` -> curated, so each entity's curation is read once ([[curated-in-context]]);
  - `:readable`, a map of `[model-kw id]` -> whether the current user may query or read it, so each entity's
    permissions are read once ([[load-readable!]]).
  [[usable-metric-ids]] shares one context across a batch."
  []
  {:seen  #{}
   :root  nil
   :state (atom {:definitions {} :verdicts {} :curation {} :readable {}})})

(defn- context-definitions
  "The map of metric id -> definition query that the judgement `ctx` holds for its `:database-id`."
  [{:keys [state database-id]}]
  (get-in @state [:definitions database-id] {}))

(defn- load-metric-definitions!
  "Load into the judgement `ctx`, a [[metric-context]], the definitions of `metric-ids` and of the metrics they
  reference, transitively, `levels` levels deep: a map of metric id -> definition query, or nil for a metric whose
  Card is missing, archived, not a metric, or has no usable definition. Each Card is loaded once per judgement: a
  nested call finds what the top-level walk already loaded, and the walk stops where [[max-metric-nesting]] would
  fail the chain anyway."
  [mp {:keys [state database-id] :as ctx} metric-ids levels]
  (loop [todo   (set metric-ids)
         levels levels]
    (when (and (seq todo) (pos? levels))
      (let [unloaded (into [] (remove #(contains? (context-definitions ctx) %)) todo)
            archived (if (seq unloaded) (metabot.db/archived-card-ids unloaded) #{})
            loaded   (into (zipmap unloaded (repeat nil))
                           (map (fn [{:keys [id type dataset-query]}]
                                  ;; only a live metric Card is judged by its definition; a Card of another type
                                  ;; counts as missing
                                  [id (when (and (= type :metric) (not (contains? archived id)))
                                        (definition-query mp dataset-query))]))
                           (lib.metadata/bulk-metadata mp :metadata/card unloaded))
            _        (swap! state update-in [:definitions database-id] merge loaded)
            defs     (context-definitions ctx)
            nested   (into #{}
                           (comp (keep defs)
                                 (mapcat #(:metric (lib/all-referenced-entity-ids [%]))))
                           todo)]
        (recur (set/difference nested (set (keys defs))) (dec levels))))))

(defn- metric-closure
  "Map of metric id -> definition query for `metric-ids` and every metric their definitions reference, `levels`
  levels deep, as far as `definitions` holds them, so curated metrics count toward coverage as deep as the load
  walk reaches. Missing metrics are left out.
  Walks level by level, and stops at the depth [[load-metric-definitions!]] loads to, so that a definition another
  metric of the same batch loaded deeper doesn't widen this metric's coverage: a verdict is the one the metric
  would get alone."
  [definitions metric-ids levels]
  (loop [acc      {}
         frontier (set metric-ids)
         levels   levels]
    (if (and (seq frontier) (pos? levels))
      (let [found  (into {} (keep (fn [id] (when-let [q (get definitions id)] [id q]))) frontier)
            acc    (merge acc found)
            nested (into #{}
                         (comp (mapcat #(:metric (lib/all-referenced-entity-ids [%])))
                               (remove #(contains? acc %)))
                         (vals found))]
        (recur acc nested (dec levels)))
      acc)))

(defn- curated-in-context
  "[[curated-ids]] of `model+ids` within the judgement `ctx`, a [[metric-context]]: reads only the pairs the judgement
  has not read yet."
  [{:keys [state]} model+ids]
  (let [unread (into [] (comp (distinct) (remove #(contains? (:curation @state) %))) model+ids)]
    (when (seq unread)
      (let [curated (curated-ids unread)]
        (swap! state update :curation into (map (fn [pair] [pair (contains? curated pair)])) unread)))
    (into #{} (filter (:curation @state)) model+ids)))

(defn- load-readable!
  "Load into the judgement `ctx`, a [[metric-context]], whether the current user may query the Tables `table-ids` and
  read the Cards `card-ids`, for the ids the judgement has not read yet: per model, one narrowed select and one
  permission hydration for each [[curation-batch-size]] ids. The narrowed rows carry the columns the hydrations
  read. An id with no row, a missing entity, is loaded as not readable, so it fails closed."
  [{:keys [state]} table-ids card-ids]
  (let [load! (fn [model ids readable? hydrated-rows]
                (let [unread   (into [] (comp (distinct) (remove #(contains? (:readable @state) [model %]))) ids)
                      readable (into #{}
                                     (comp (mapcat hydrated-rows) (filter readable?) (map :id))
                                     (partition-all curation-batch-size unread))]
                  (swap! state update :readable into (map (fn [id] [[model id] (contains? readable id)])) unread)))]
    (load! :model/Table table-ids mi/can-query? #(t2/hydrate (metabot.db/table-schema-rows %) :can_query))
    (load! :model/Card card-ids mi/can-read? #(t2/hydrate (metabot.db/card-source-rows %) :can_read))))

(defn- definition-readable?
  "Whether the current user may query every Table and read every Card the definition query `definition` names. An
  uncurated metric is judged by its definition only when they may: otherwise the verdict would tell them whether a
  Table they cannot see is curated, so the metric fails closed instead. `ctx` is the [[metric-context]] of the
  judgement: what it has loaded already ([[load-readable!]]) is not read again."
  [definition {:keys [state] :as ctx}]
  (let [{:keys [table card]} (lib/all-referenced-entity-ids [definition])]
    (load-readable! ctx table card)
    (let [readable (:readable @state)]
      (and (every? #(get readable [:model/Table %]) table)
           (every? #(get readable [:model/Card %]) card)))))

(defn- metric-ok?
  "Whether the metric `id`, whose definition query is `definition` (nil when unusable), may be used: it's curated,
  or its definition is structured, reads only what the current user may ([[definition-readable?]]), and passes
  [[uncurated-query-sources]] on its own. A missing metric, a native definition, a definition over something the
  user cannot read, a reference cycle, or a chain deeper than [[max-metric-nesting]] fails closed. A native
  definition references no tables, so there's nothing to judge it by: like the permissions code, treat it as its own
  thing rather than as covered by default."
  [curated? id definition {:keys [seen root state] :as ctx}]
  ;; keyed by depth as well as id: the depth guard is a property of the path, so the same metric may pass when
  ;; referenced directly and fail at the end of a long chain. Keyed by root too: in a batch, each metric gets the
  ;; verdicts it would get alone.
  (let [k [root id (count seen)]]
    (if-some [verdict (get-in @state [:verdicts k])]
      verdict
      (u/prog1 (boolean
                (or (curated? "card" id)
                    (and (some? definition)
                         (not (lib/any-native-stage? definition))
                         (not (seen id))
                         (< (count seen) max-metric-nesting)
                         (definition-readable? definition ctx)
                         (empty? (uncurated-query-sources definition (update ctx :seen conj id))))))
        (swap! state assoc-in [:verdicts k] <>)))))

(defn- entity-queries
  "Queries over the Tables `table-ids` and the Cards `card-ids` that `mp` can resolve."
  [mp table-ids card-ids]
  (concat (keep #(some->> (lib.metadata/table mp %) (lib/query mp)) table-ids)
          (keep #(some->> (lib.metadata/card mp %) (lib/query mp)) card-ids)))

(defn- query-coverage
  "What the curated content among the `table`s, `card`s, and `curated-metric-queries` a query reads exposes:
  `:covered`, the Tables and Cards reachable through it, and `:metric-sources`, what the curated metrics are
  defined on."
  [mp curated? table card curated-metric-queries]
  (let [metric-tables (into #{} (keep lib/primary-source-table-id) curated-metric-queries)
        metric-cards  (into #{} (keep lib/primary-source-card-id) curated-metric-queries)
        ;; a curated table or card, or a curated metric's primary source, covers itself and one FK hop out of it
        primary       (entity-queries mp
                                      (into metric-tables (filter #(curated? "table" %)) table)
                                      (into metric-cards (filter #(curated? "card" %)) card))
        ;; a curated metric's definition covers the tables it joins, as joins, and nothing beyond them
        joined        (if (seq curated-metric-queries)
                        (lib/all-referenced-entity-ids (vec curated-metric-queries))
                        {})]
    {:metric-sources {:table metric-tables :card metric-cards}
     :covered        (merge-with set/union
                                 (if (seq primary)
                                   (lib/all-referenced-entity-ids (vec primary) {:include-implicitly-joinable? true})
                                   {})
                                 joined)}))

(defn- measure-and-segment-tables
  "Map of `[kind id]` (`:measure` or `:segment`) to the set of Table ids the entity depends on: its own Table and the
  Tables its definition reads. An id `mp` can't resolve, one in the trash, or one whose definition can't be built,
  maps to nil, so the caller fails closed on it."
  [mp measure-ids segment-ids]
  (let [tables-of (fn [{:keys [table-id definition]}]
                    (when-let [definition-tables (some->> (definition-query mp definition)
                                                          vector
                                                          lib/all-referenced-entity-ids
                                                          :table)]
                      (cond-> (set definition-tables)
                        table-id (conj table-id))))
        ;; a by-id lookup returns trashed rows too; one in the trash is judged like one that is missing
        found     (fn [kind metadata-type ids]
                    (let [by-id (u/index-by :id (remove :archived (lib.metadata/bulk-metadata mp metadata-type ids)))]
                      (into {} (map (fn [id] [[kind id] (some-> (get by-id id) tables-of)])) ids)))]
    (merge (found :measure :metadata/measure measure-ids)
           (found :segment :metadata/segment segment-ids))))

(defn- uncurated-sources*
  "[[uncurated-sources]] within the judgement `ctx`, a [[metric-context]]."
  [mp {:keys [source-table source-card table card metric measure segment]} {:keys [seen] :as ctx}]
  (let [;; `:card` also lists the metrics the query references, and a metric Card may be a source Card; judge
        ;; both as metrics, not as source Cards
        card            (set/difference (set card) (set metric))
        source-metrics  (into #{}
                              (comp (filter #(= :metric (:type %))) (map :id))
                              (lib.metadata/bulk-metadata mp :metadata/card card))
        metric          (into (set metric) source-metrics)
        card            (set/difference card source-metrics)
        levels          (- max-metric-nesting (count seen))
        _               (load-metric-definitions! mp ctx metric levels)
        id->definition  (metric-closure (context-definitions ctx) metric levels)
        dependents      (measure-and-segment-tables mp measure segment)
        ;; `metric` as well as the loaded closure: a curated metric passes on its curation alone, including one
        ;; the walk stopped short of loading
        curated         (curated-in-context ctx
                                            (concat (for [id (into (set table) (mapcat val) dependents)] ["table" id])
                                                    (for [id (concat card metric (keys id->definition))] ["card" id])))
        curated?        (fn [model id] (contains? curated [model id]))
        curated-metric-queries (keep (fn [[id q]] (when (curated? "card" id) q)) id->definition)
        {:keys [covered metric-sources]} (query-coverage mp curated? table card curated-metric-queries)
        allowed?        (fn [model id] (or (curated? model id) (contains? (get covered (keyword model)) id)))
        source-allowed? (fn [model id] (or (curated? model id) (contains? (get metric-sources (keyword model)) id)))]
    (into []
          cat
          [(for [id table
                 :when (not (if (= id source-table) (source-allowed? "table" id) (allowed? "table" id)))]
             ["table" id])
           (for [id card
                 :when (not (if (= id source-card) (source-allowed? "card" id) (allowed? "card" id)))]
             ["card" id])
           (for [id metric :when (not (metric-ok? curated? id (id->definition id) ctx))]
             ["card" id])
           (for [[subject tables] dependents
                 :when (or (nil? tables) (not (every? #(allowed? "table" %) tables)))]
             subject)])))

(defn uncurated-sources
  "The `[kind id]` pairs (`\"table\"`, `\"card\"`, `:measure`, `:segment`) among `refs` that a curated-only Metabot
  may not read, or empty when a query over them may run. `refs` names what a query reads, resolved against `mp`:
  `:source-table` or `:source-card`, the query's own source, and the sets `:table`, `:card`, `:metric`,
  `:measure`, and `:segment` of everything it references. [[uncurated-query-sources]] applies the same rule to a
  resolved query; this entry point is for a caller that has only ids, so that the two can't disagree."
  [mp refs]
  (uncurated-sources* mp refs (metric-context)))

(defn uncurated-query-sources
  "[[uncurated-sources]] for `query`: its source, joined, and implicitly joined Tables, source Cards, metrics,
  measures, and segments. `ctx` is the [[metric-context]] of the judgement this call is part of."
  ([query]
   (uncurated-query-sources query (metric-context)))
  ([query ctx]
   (uncurated-sources* query
                       (assoc (lib/all-referenced-entity-ids [query])
                              :source-table (lib/primary-source-table-id query)
                              :source-card  (lib/primary-source-card-id query))
                       ctx)))

(defn covered-table-ids
  "The Tables one FK hop away from the Tables `table-ids` and the result columns of the Cards `card-ids`, plus the
  Tables themselves: what a curated-only Metabot may join when those entities are curated."
  [mp table-ids card-ids]
  (let [queries (entity-queries mp table-ids card-ids)]
    (if (seq queries)
      (:table (lib/all-referenced-entity-ids (vec queries) {:include-implicitly-joinable? true}))
      #{})))

(defn- prefetch-referenced-curation!
  "Read into `ctx` (a [[metric-context]]) in one lookup the curation of everything the definitions it holds name, and
  in one [[load-readable!]] whether the current user may read the Tables and Cards they read, so that judging the
  metrics one by one reads none of it again. Only a cache: what this misses is read on demand."
  [mp ctx]
  (let [definitions (context-definitions ctx)]
    (when-let [queries (seq (keep val definitions))]
      (let [{:keys [table card metric measure segment]} (lib/all-referenced-entity-ids (vec queries))
            dependents (measure-and-segment-tables mp measure segment)]
        (curated-in-context ctx (concat (for [id (into (set table) (mapcat val) dependents)] ["table" id])
                                        (for [id (concat card metric (keys definitions))] ["card" id])))
        ;; `definition-readable?` asks about the Tables and Cards one definition names, which are a subset of these
        (load-readable! ctx table (concat card metric))))))

(defn- usable-metric-ids-in-database
  "Of the uncurated Card ids `ids`, all of the Database `database-id`, those whose definition passes the rule, judged
  with one metadata provider and the state of `ctx` (a [[metric-context]]) shared across the batch. The definitions
  are scoped to the Database and the verdicts to each metric, so each verdict is the one the metric would get
  alone."
  [database-id ids ctx]
  (let [mp      (lib-be/application-database-metadata-provider database-id)
        db-ctx  (assoc ctx :database-id database-id)
        curated (fn [model id] (contains? (curated-in-context db-ctx [[model id]]) [model id]))]
    (doseq [batch (partition-all curation-batch-size ids)]
      (load-metric-definitions! mp db-ctx batch max-metric-nesting))
    (prefetch-referenced-curation! mp db-ctx)
    (let [definitions (context-definitions db-ctx)]
      (into #{}
            (filter #(metric-ok? curated % (get definitions %) (assoc db-ctx :root %)))
            ids))))

(defn usable-metric-ids
  "The subset of the Card ids `ids` a curated-only Metabot may use where a metric is expected: the same judgement
  [[uncurated-query-sources]] makes for a metric a query uses (see [[metric-ok?]]). A curated Card of any type passes
  on its own curation; only a live metric Card is judged by its definition, so an uncurated question or model named
  here is denied like anywhere else, and a missing or archived Card is. So is an uncurated metric whose definition
  reads a Table or Card the user cannot ([[definition-readable?]]): judging it would tell them whether that Table is
  curated.
  Judges the batch in a number of app-DB queries that does not grow with the number of metrics: one metadata
  provider per Database, the definitions read once per level of metric nesting, and the curation and readability
  each read once for the batch. The count still grows with the number of distinct Tables and Cards the definitions
  read, because the metadata provider fetches each Table and its Fields once."
  [ids]
  (let [ids       (into [] (distinct) ids)
        shared    (metric-context)
        curated   (curated-in-context shared (map #(vector "card" %) ids))
        uncurated (into [] (remove #(contains? curated ["card" %])) ids)
        db-ids    (into {} (mapcat metabot.db/card-database-ids) (partition-all curation-batch-size uncurated))]
    (into (into #{} (map second) curated)
          (mapcat (fn [[database-id entries]]
                    (usable-metric-ids-in-database database-id (mapv key entries) shared)))
          (group-by val db-ids))))

(defn curated-metric?
  "Whether a curated-only Metabot may read the Card with `metric-id` where a metric is expected: [[usable-metric-ids]]
  of that one id."
  [metric-id]
  (contains? (usable-metric-ids [metric-id]) metric-id))

(defn measure-or-segment-curated?
  "Whether a curated-only Metabot may read the measure or segment `id` (`kind` is `:measure` or `:segment`): its
  Table is curated, and every Table its definition reads is curated or one FK hop from its Table, the way
  [[uncurated-query-sources]] judges a measure or segment a query uses. A missing or trashed one, or one whose
  definition can't be built, fails closed."
  [kind id]
  (when-let [table-id (case kind
                        :measure (metabot.db/live-measure-table-id id)
                        :segment (metabot.db/live-segment-table-id id))]
    (let [mp     (lib-be/application-database-metadata-provider (metabot.db/table-database-id table-id))
          tables (get (measure-and-segment-tables mp
                                                  (when (= kind :measure) [id])
                                                  (when (= kind :segment) [id]))
                      [kind id])]
      (when (seq tables)
        (let [curated  (curated-ids (map #(vector "table" %) tables))
              curated? (fn [tid] (contains? curated ["table" tid]))]
          (boolean
           (and (curated? table-id)
                (let [covered (covered-table-ids mp (filter curated? tables) [])]
                  (every? #(or (curated? %) (contains? covered %)) tables)))))))))

(defn subject-curated?
  "Whether `subject`, a `[model id]` pair, is curated: `\"table\"`, `\"card\"`, and `\"dashboard\"` by their own
  signals; `\"metric\"` as [[curated-metric?]] judges a Card named where a metric is expected; `:measure` and
  `:segment` as [[measure-or-segment-curated?]]; anything else (`\"transform\"`) never."
  [[model id :as subject]]
  (case model
    "metric"            (curated-metric? id)
    (:measure :segment) (measure-or-segment-curated? model id)
    (contains? (curated-ids [subject]) subject)))

(defn check-curated-subject!
  "Reject `subject` — a `[model id]` pair, see [[subject-curated?]] — unless it's curated, naming it by `label` (a
  URI or a short description such as \"table 12\") rather than by the entity's own name. Callers decide whether
  the session is curated-only. A nil `subject` passes."
  [label subject]
  (when (and subject (not (subject-curated? subject)))
    (recoverable.common/not-curated! {:label label})))

(defn check-curated-readable-metrics!
  "[[check-curated-subject!]] in order for each of `metric-ids` naming a Card the current user can read, so a missing
  or unreadable id gets the handler's own answer and an unreadable Card doesn't reveal whether it's curated."
  [metric-ids]
  (let [readable (into #{} (map :id) (mi/readable (metabot.db/cards-with-ids (into [] (distinct) metric-ids))))]
    (doseq [id metric-ids
            :when (contains? readable id)]
      (check-curated-subject! (str "metric " id) ["metric" id]))))

(defn- without-native-refs
  "`query` with the template tags of its native stages removed, in joins too, so that the entity walk sees only what
  the structured stages name."
  [query]
  (lib.walk/walk-stages query
                        (fn [_query _path stage]
                          (when (= :mbql.stage/native (:lib/type stage))
                            (dissoc stage :template-tags)))))

(defn curated-query?
  "Whether everything `query` reads is curated or covered, as [[check-curated-query!]] judges it."
  [query]
  (let [query (cond-> query
                (not (:lib/metadata query))
                (->> (lib/query (lib-be/application-database-metadata-provider (:database query)))))]
    (empty? (uncurated-query-sources (without-native-refs query)))))

(defn check-curated-query!
  "Reject `query` — a query the conversation holds, as a lib query or a query map with `:database` — unless everything
  it reads is curated or covered (see [[uncurated-query-sources]]), naming it by `label`. A native stage is left to
  the SQL tools' own gates: what it and its template tags name is set aside, and the structured stages around it,
  a notebook joined to SQL or built on a SQL question, are judged like any other. Callers decide whether the session
  is curated-only.

  The rule runs before the query processor checks the user's permissions on the query. A query the user may not
  run is refused here when it reads an uncurated entity, and by the processor otherwise, so the shape of the refusal
  tells a user who already holds the query whether its entities are curated. Accepted: that user put the query in
  the conversation, and the alternative is a second permission walk ahead of the processor's own."
  [label query]
  (when-not (curated-query? query)
    (recoverable.common/not-curated! {:label label})))

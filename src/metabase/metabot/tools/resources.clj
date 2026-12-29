(ns metabase.metabot.tools.resources
  "Tool for reading Metabase resources via URI patterns.

  Implements 'Context Engineering with Links' pattern where URIs serve as lightweight,
  token-efficient references to resources that can be fetched on-demand at the
  appropriate level of detail.

  URI dispatch uses [[metabase.util.match/match-one]] — every supported URI shape lives
  in the [[dispatch]] match table, and each fetch-* handler takes only the IDs/names it
  needs. Adding a new URI = adding one match clause + one focused fn.

  Supported URI patterns:

  Navigation (top-level lists, no id):
  - metabase://databases - list databases
  - metabase://collections - list root collections
  - metabase://collections?tree=true - flat list of all collections (hierarchy via :location)
  - metabase://user/recent-items - current user's recent items

  Pagination:
  List responses are capped at page-size items per page. When :truncated is true, the
  structured-output carries a ready-to-fetch :next-page-uri — request that URI directly rather
  than building a page=N query param by hand (a second `?` on a URI that already has one silently
  breaks the query instead of erroring). The response also includes :page (current, 1-indexed)
  and :pages (total).

  Database drill-down:
  - metabase://database/{id} - one database
  - metabase://database/{id}/tables - tables in the database
  - metabase://database/{id}/models - models targeting the database
  - metabase://database/{id}/schemas - schemas in the database
  - metabase://database/{id}/schemas/{schemaName}/tables - tables in a schema

  Collection drill-down:
  - metabase://collection/{id} - one collection
  - metabase://collection/{id}/items - direct children (subcollections + leaves)
  - metabase://collection/{id}/subcollections - just subcollections

  Entity drill-down:
  - metabase://table/{id} - basic table info
  - metabase://table/{id}/fields - table with fields
  - metabase://table/{id}/fields/{field_id} - specific field details
  - metabase://table/{id}/derived - cards/transforms derived from this table
  - metabase://model/{id} - basic model info
  - metabase://model/{id}/fields - model with fields
  - metabase://model/{id}/fields/{field_id} - specific field details
  - metabase://model/{id}/sources - tables/models this model is derived from
  - metabase://question/{id} - basic question info
  - metabase://question/{id}/fields - question with fields
  - metabase://question/{id}/fields/{field_id} - specific field details
  - metabase://question/{id}/sources - tables/models this question references
  - metabase://metric/{id} - basic metric info
  - metabase://metric/{id}/dimensions - metric with dimensions
  - metabase://metric/{id}/dimensions/{dimension_id} - specific dimension details
  - metabase://measure/{id} - measure detail (definition + parent table)
  - metabase://segment/{id} - segment detail (definition + parent table)
  - metabase://transform/{id} - transform details
  - metabase://transform/{id}/sources - tables/databases this transform reads from
  - metabase://transform/{id}/target - table this transform writes to
  - metabase://dashboard/{id} - dashboard details
  - metabase://dashboard/{id}/items - cards on the dashboard
  - metabase://document/{id} - document name + indexed outline of its top-level blocks

  Conversation state (agent-memory charts/queries, e.g. pasted chart mentions):
  - metabase://chart/{chart_id} - chart type + query of a conversation chart
  - metabase://query/{query_id} - a query from this conversation's state"
  (:require
   [clojure.string :as str]
   [metabase.activity-feed.core :as activity-feed]
   [metabase.api.common :as api]
   [metabase.documents.core :as documents]
   [metabase.documents.prose-mirror :as prose-mirror]
   [metabase.metabot.agent.streaming :as streaming]
   [metabase.metabot.curation :as curation]
   [metabase.metabot.db :as metabot.db]
   [metabase.metabot.scope :as scope]
   [metabase.metabot.tmpl :as te]
   [metabase.metabot.tools.entity-details :as entity-details]
   [metabase.metabot.tools.field-stats :as field-stats]
   [metabase.metabot.tools.shared :as shared]
   [metabase.metabot.tools.shared.content-store :as shared.content-store]
   [metabase.metabot.tools.shared.instructions :as instructions]
   [metabase.metabot.tools.shared.llm-shape :as llm-shape]
   [metabase.metabot.tools.util :as metabot.tools.u]
   [metabase.models.interface :as mi]
   [metabase.permissions.core :as perms]
   [metabase.transforms.core :as transforms]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.match :as match]
   [metabase.warehouses.core :as warehouses]
   [ring.util.codec :as codec]))

(set! *warn-on-reflection* true)

(def ^:private max-concurrent-uris
  "Maximum number of URIs that can be fetched in a single call."
  5)

(def ^:private page-size
  "Page size for list responses."
  25)

(defn- paginate-list
  "Return one page of items. `page-str` is a 1-indexed string (from a URI query param), defaults to 1.
   Page size is always `page-size`. Throws if `page-str` parses to a page number outside [1, pages]
   rather than silently clamping, so a caller (the agent) finds out it passed a bad value."
  [items page-str]
  (let [items (vec items)
        total (count items)
        pages (max 1 (int (Math/ceil (/ (double total) page-size))))
        page  (or (some-> page-str parse-long) 1)
        _     (when (or (< page 1) (> page pages))
                (throw (ex-info (str "Invalid page " page ". This list has " pages
                                     (if (= pages 1) " page." " pages."))
                                {:page page :pages pages})))
        start (* (dec page) page-size)]
    {:items (subvec items start (min total (+ start page-size)))
     :total total
     :page  page
     :pages pages}))

(def ^:private item-type->curation-model
  "List-item `:type` -> the model [[curation/curated-ids]] judges it as, for data-bearing items that carry a
   curation signal."
  {"table"     "table"
   "model"     "card"
   "question"  "card"
   "metric"    "card"
   "dashboard" "dashboard"})

(def ^:private uncuratable-item-types
  "Data-bearing list-item types that can never be curated, so they're hidden under [[shared/curated-only?]]."
  #{"transform"})

(defn- curation-key
  "The `[curation-model id]` pair [[curation/curated-ids]] judges `item` by, or nil for items without a curation
   signal."
  [{:keys [type id]}]
  (when-let [model (item-type->curation-model type)]
    [model id]))

(defn- curated-items
  "Keep the `items` a curated-only read may show: curated tables/cards/dashboards, plus navigation items (databases,
   schemas, collections, documents, dashcards without a card, ...) that carry no data of their own."
  [items]
  (let [curated (curation/curated-ids (keep curation-key items))]
    (filterv (fn [item]
               (if-let [k (curation-key item)]
                 (contains? curated k)
                 (not (uncuratable-item-types (:type item)))))
             items)))

(defn- list-result
  "Build a structured-output map for a list of items.
   `list-type` is a keyword like :databases, :collection-items, :recents, etc.
   `query-params` is the parsed URI query-param map; `:page` selects the page (1-indexed string).
   Under [[shared/curated-only?]], uncurated items are dropped before paginating so totals stay accurate."
  ([list-type items] (list-result list-type items nil))
  ([list-type items query-params]
   (let [items (cond-> items (shared/curated-only?) curated-items)
         {:keys [items total page pages]} (paginate-list items (:page query-params))]
     {:structured-output
      {:result-type :metabot-list
       :list-type   list-type
       :items       items
       :total       total
       :page        page
       :pages       pages}})))

(defn- entity-result
  "Build a structured-output map for a single entity (databases, collections, etc.)."
  [item]
  {:structured-output (assoc item :result-type :metabot-entity)})

(defn- uri-with-page
  "Return `uri` with its `page` query param set to `page`. Replaces an existing `page` param
   (e.g. a request for page 2 asking for its own next page) rather than appending a duplicate,
   and only adds `?` when `uri` has no query string yet."
  [uri page]
  (let [[base qs] (str/split uri #"\?" 2)
        kept      (when-not (str/blank? qs)
                    (remove #(str/starts-with? % "page=") (str/split qs #"&")))]
    (str base "?" (str/join "&" (concat kept [(str "page=" page)])))))

(defn- attach-next-page-uri
  "If `result` is a truncated metabot-list, add a ready-to-fetch :next-page-uri — the model
   doesn't have to work out whether the URI needs `?page=N` or `&page=N`."
  [uri result]
  (let [{:keys [result-type page pages]} (:structured-output result)]
    (cond-> result
      (and (= result-type :metabot-list) page pages (< page pages))
      (assoc-in [:structured-output :next-page-uri] (uri-with-page uri (inc page))))))

(defn- parse-query-string
  "Parse a URI query string like \"tree=true&foo=bar\" into a keyword-keyed map.
   Returns nil for empty or nil input."
  [qs]
  (when (and qs (not (str/blank? qs)))
    (->> (str/split qs #"&")
         (keep (fn [pair]
                 (when-not (str/blank? pair)
                   (let [[k v] (str/split pair #"=" 2)]
                     (when k [(keyword k) (or v "")])))))
         (into {}))))

(defn- parse-uri
  "Parse a metabase:// URI into a vector of path segments and a query-params map.

   Each segment is URL-decoded after splitting on `/`, so encoded values like
   `weird%2Fname` (a database schema with a literal `/`) round-trip correctly
   from `metabase-uri` back into the matched pattern.

   Returns:
   - :segments     - vector of non-empty path segments (e.g. [\"database\" \"1\" \"tables\"])
   - :query-params - {keyword string} map (e.g. {:tree \"true\"}), or nil if no query string"
  [uri]
  (when-not (str/starts-with? uri "metabase://")
    (throw (ex-info (str "Invalid URI scheme. Expected 'metabase://' but got: " uri)
                    {:uri uri})))
  (let [stripped (subs uri 11)
        [path qs] (str/split stripped #"\?" 2)
        segments  (->> (str/split path #"/")
                       (remove str/blank?)
                       (mapv codec/url-decode))]
    (when (zero? (count segments))
      (throw (ex-info (str "Invalid URI: " uri " — empty path")
                      {:uri uri})))
    {:segments     segments
     :query-params (parse-query-string qs)}))

;; ----- Item presenters (list-row shapes) -----

(defn- present-database
  "Trim a database row to a token-frugal item map for list responses."
  [{:keys [id name engine description]}]
  {:type        "database"
   :id          id
   :name        name
   :engine      (some-> engine clojure.core/name)
   :description description
   :uri         (llm-shape/metabase-uri :database id)})

(defn- present-collection
  "Trim a collection row to an item map. `path-name` may be supplied if the caller pre-computed it."
  ([coll] (present-collection coll nil))
  ([{:keys [id name location authority_level description personal_owner_id] :as coll} path-name]
   {:type              "collection"
    :id                id
    :name              name
    :path              (or path-name name)
    :location          location
    :authority_level   authority_level
    :is_personal       (boolean personal_owner_id)
    :can_write         (boolean (mi/can-write? coll))
    :description       description
    :uri               (llm-shape/metabase-uri :collection id)}))

(defn- present-table
  [{:keys [id name display_name schema db_id description]}]
  {:type         "table"
   :id           id
   :name         name
   :display_name display_name
   :schema       schema
   :database_id  db_id
   :description  description
   :uri          (llm-shape/metabase-uri :table id)})

(defn- present-card
  "Cards (questions or models) — :type on a Card is :question / :model / :metric."
  [{:keys [id name type collection_id description database_id table_id]}]
  (let [model-type (case type
                     :model    "model"
                     :metric   "metric"
                     :question "question"
                     "question")]
    {:type          model-type
     :id            id
     :name          name
     :collection_id collection_id
     :database_id   database_id
     :table_id      table_id
     :description   description
     :uri           (llm-shape/metabase-uri (keyword model-type) id)}))

(defn- present-dashboard
  [{:keys [id name collection_id description] :as dashboard}]
  {:type          "dashboard"
   :id            id
   :name          name
   :collection_id collection_id
   :can_write     (boolean (mi/can-write? dashboard))
   :description   description
   :uri           (llm-shape/metabase-uri :dashboard id)})

(defn- present-document
  [{:keys [id name collection_id] :as document}]
  {:type          "document"
   :id            id
   :name          name
   :collection_id collection_id
   :can_write     (boolean (mi/can-write? document))
   :uri           (llm-shape/metabase-uri :document id)})

(defn- present-transform
  [{:keys [id name description source_database_id]}]
  {:type        "transform"
   :id          id
   :name        name
   :database_id source_database_id
   :description description
   :uri         (llm-shape/metabase-uri :transform id)})

(defn- present-source-card
  "Resolve a source-card id to a typed item map (model / metric / question)."
  [source-card-id]
  (let [src-card (metabot.db/card-type-row source-card-id)
        src-type (case (:type src-card)
                   :model  "model"
                   :metric "metric"
                   "question")]
    {:type src-type
     :id   source-card-id
     :uri  (llm-shape/metabase-uri (keyword src-type) source-card-id)}))

;; ----- Lineage helpers -----

(defn- card-sources-items
  "Build URI list for the entities a card references, FK-only (database_id, table_id, source_card_id)."
  [{:keys [database_id table_id source_card_id]}]
  (cond-> []
    database_id    (conj {:type "database"
                          :id   database_id
                          :uri  (llm-shape/metabase-uri :database database_id)})
    table_id       (conj {:type "table"
                          :id   table_id
                          :uri  (llm-shape/metabase-uri :table table_id)})
    source_card_id (conj (present-source-card source_card_id))))

(defn- transform-source-table-ids
  "FK-only source tables for a transform: walks (:source :source-tables) entries when present."
  [transform]
  (->> (get-in transform [:source :source-tables])
       (keep :table_id)))

;; ----- Fetch handlers (one per URI shape) -----

(defn- fetch-databases-list [query-params]
  (let [all (metabot.db/non-audit-databases)
        _   (perms/prime-database-perms-cache {:db-ids (into #{} (map :id) all)})
        dbs (->> all
                 (filter mi/can-read?)
                 (mapv present-database))]
    (list-result :databases dbs query-params)))

(defn- fetch-collections-list
  "metabase://collections (root only) and metabase://collections?tree=true (flat list of all)."
  [{:keys [tree] :as query-params}]
  (let [tree?    (= "true" tree)
        colls    (->> (metabot.db/navigable-collections tree?)
                      (filter mi/can-read?))
        ;; For tree mode, compute path names by chaining ancestor names.
        id->name (when tree? (into {} (map (juxt :id :name)) colls))
        ancestors (fn [{:keys [location]}]
                    (when (and location (not= "/" location))
                      (->> (str/split location #"/")
                           (remove str/blank?)
                           (keep parse-long))))
        path-of  (fn [coll]
                   (str/join "/" (concat (keep id->name (ancestors coll))
                                         [(:name coll)])))
        ;; Build items and, for tree mode, re-sort by computed path name.
        ;; The DB ORDER BY location ASC sorts path strings lexicographically — "/10/" sorts
        ;; before "/2/", interleaving children of high-ID parents incorrectly. Sorting by
        ;; the human-readable path ("Analytics/Reports") is stable and groups children
        ;; directly under their parents.
        items    (cond-> (mapv (fn [c] (present-collection c (when tree? (path-of c)))) colls)
                   tree? (->> (sort-by :path) vec))]
    (list-result (if tree? :collections-tree :collections-root) items query-params)))

(defn- fetch-user-recents []
  (let [recents (or (-> (activity-feed/get-recents api/*current-user-id* [:views])
                        :recents)
                    [])
        items   (mapv (fn [{:keys [id model timestamp] item-name :name}]
                        ;; recents carry keyword models (`:card`, `:dataset`, ...); list items carry the public
                        ;; string type, which [[curated-items]] keys on
                        (let [type (case (some-> model name)
                                     "card"    "question"
                                     "dataset" "model"
                                     nil       "item"
                                     (name model))]
                          {:type      type
                           :id        id
                           :name      item-name
                           :timestamp timestamp
                           :uri       (llm-shape/metabase-uri (keyword type) id)}))
                      recents)]
    (list-result :recent-items items)))

;; ----- Database drill-down -----

(defn- fetch-database [id-str]
  (let [db (warehouses/get-database (parse-long id-str))]
    (entity-result (present-database db))))

(defn- fetch-database-tables [id-str query-params]
  (let [db-id  (parse-long id-str)
        _      (warehouses/get-database db-id)
        _      (perms/prime-table-perms-cache {:db-ids #{db-id}})
        tables (->> (metabot.db/active-tables-for-database db-id)
                    (filter mi/can-read?)
                    (mapv present-table))]
    (list-result :database-tables tables query-params)))

(defn- fetch-database-models [id-str query-params]
  (let [db-id  (parse-long id-str)
        _      (warehouses/get-database db-id)
        models (->> (metabot.db/models-for-database db-id)
                    (filter mi/can-read?)
                    (mapv present-card))]
    (list-result :database-models models query-params)))

(defn- curated-table-schemas
  "The schemas of the Database with `db-id` that hold at least one curated active Table the current user can read.
   Readable first, then curated, so the listing reveals nothing about a Table the user cannot read."
  [db-id]
  (let [_       (perms/prime-table-perms-cache {:db-ids #{db-id}})
        tables  (filter mi/can-read? (metabot.db/active-tables-for-database db-id))
        curated (curation/curated-ids (map (fn [{:keys [id]}] ["table" id]) tables))]
    (into #{}
          (comp (filter (fn [{:keys [id]}] (contains? curated ["table" id])))
                (keep :schema))
          tables)))

(defn- fetch-database-schemas [id-str query-params]
  (let [db-id   (parse-long id-str)
        _       (warehouses/get-database db-id)
        rows    (metabot.db/active-schemas-for-database db-id)
        schemas (->> (cond->> (keep :schema rows)
                       (shared/curated-only?) (filter (curated-table-schemas db-id)))
                     (mapv (fn [s]
                             {:type        "schema"
                              :name        s
                              :database_id db-id
                              :uri         (llm-shape/metabase-uri :database db-id "schemas" s "tables")})))]
    (list-result :database-schemas schemas query-params)))

(defn- fetch-database-schema-tables [id-str schema-name query-params]
  (let [db-id  (parse-long id-str)
        _      (warehouses/get-database db-id)
        tables (->> (metabot.db/active-tables-in-schema db-id schema-name)
                    (filter mi/can-read?)
                    (mapv present-table))]
    (list-result :database-schema-tables tables query-params)))

;; ----- Collection drill-down -----

(defn- fetch-collection [id-str]
  (let [coll (api/read-check :model/Collection (parse-long id-str))]
    (entity-result (present-collection coll))))

(defn- fetch-collection-items [id-str query-params]
  (documents/with-content-gate-cache
    (let [coll-id        (parse-long id-str)
          coll           (api/read-check :model/Collection coll-id)
          cards          (->> (metabot.db/cards-in-collection coll-id)
                              (filter mi/can-read?))
          dashboards     (->> (metabot.db/dashboards-in-collection coll-id)
                              (filter mi/can-read?))
          ;; Exploration Summary documents are only through their exploration — so they stay out of this listing
          documents      (->> (metabot.db/documents-in-collection coll-id)
                              (filter mi/can-read?))
          subcollections (->> (metabot.db/unarchived-collections-at-location (str (:location coll) coll-id "/"))
                              (filter mi/can-read?))
          items          (concat (map present-collection subcollections)
                                 (map present-card cards)
                                 (map present-dashboard dashboards)
                                 (map present-document documents))]
      (list-result :collection-items items query-params))))

(defn- fetch-collection-subcollections [id-str query-params]
  (let [coll-id (parse-long id-str)
        coll    (api/read-check :model/Collection coll-id)
        subs    (->> (metabot.db/unarchived-collections-at-location (str (:location coll) coll-id "/"))
                     (filter mi/can-read?)
                     (mapv present-collection))]
    (list-result :collection-subcollections subs query-params)))

;; ----- Table -----

(defn- check-resource-database
  "Require that a resource's backing database is addressable as a Metabot resource.
   Routed destination databases are routing internals here: users should navigate via
   the router database, not direct destination-backed resource URIs."
  [db-id]
  (when db-id
    (warehouses/get-database db-id)))

(defn check-table-resource-database
  "Require that `table-id`'s backing database is addressable as a Metabot resource (see
  [[check-resource-database]]). Exported for [[metabase.metabot.tools.metadata]], which needs the
  same guard for the `get_field_values` tool."
  [table-id]
  (when-let [table (api/read-check :model/Table table-id)]
    (check-resource-database (:db_id table))))

(defn check-card-resource-database
  "Require that `card-id`'s (model/question/metric) backing database is addressable as a Metabot
  resource (see [[check-resource-database]]). Exported for [[metabase.metabot.tools.metadata]]."
  [card-id]
  (when-let [card (api/read-check :model/Card card-id)]
    (check-resource-database (:database_id card))))

(defn- check-measure-or-segment-resource-database [model id]
  (when-let [table-id (case model
                        :model/Measure (metabot.db/measure-table-id id)
                        :model/Segment (metabot.db/segment-table-id id))]
    (check-table-resource-database table-id)))

(defn- usable-metrics
  "The `metrics` embedded in a table's or card's details that a `metric/{id}` read would serve (see
   [[curation/usable-metric-ids]]). Only metrics the current user can read are judged, so the listing reveals nothing
   about the curation of one they cannot."
  [metrics]
  (let [readable (filterv (fn [{:keys [id]}] (mi/can-read? :model/Card id)) metrics)
        usable   (curation/usable-metric-ids (map :id readable))]
    (filterv (fn [{:keys [id]}] (contains? usable id)) readable)))

(defn- curated-only-details
  "Under [[shared/curated-only?]], trim a table's or card's details `result` to what this Metabot may use: the
   embedded metrics `metric/{id}` would deny are dropped, and a card's exported definition (`:query_json`) is
   withheld, since it names the tables the definition reads rather than the result columns the card covers."
  [result]
  (cond-> result
    (and (shared/curated-only?) (seq (get-in result [:structured-output :metrics])))
    (update-in [:structured-output :metrics] usable-metrics)
    (shared/curated-only?)
    (update :structured-output dissoc :query_json)))

(defn- table-details
  "Shared `entity-details/get-table-details` call for both /table/{id} and /table/{id}/fields.
   `entity-type` is :table, :model, or :question."
  [entity-type id with-fields?]
  (case entity-type
    :table (check-table-resource-database id)
    (:model :question) (check-card-resource-database id))
  (curated-only-details
   (entity-details/get-table-details {:entity-type          entity-type
                                      :entity-id            id
                                      :with-fields?         with-fields?
                                      :with-field-values?   false
                                      :with-related-tables? (= entity-type :table)
                                      :with-measures?       true
                                      :with-segments?       true})))

(defn- fetch-table [id-str]
  (table-details :table (parse-long id-str) false))

(defn- fetch-table-fields [id-str]
  (table-details :table (parse-long id-str) true))

(defn- fetch-table-field [id-str field-id]
  (let [table-id (parse-long id-str)]
    (check-table-resource-database table-id)
    (field-stats/field-values {:entity-type "table"
                               :entity-id   table-id
                               :field-id    field-id
                               :limit       30})))

(defn- fetch-table-derived [id-str query-params]
  (let [table-id   (parse-long id-str)
        table      (api/read-check :model/Table table-id)
        db-id      (:db_id table)
        _          (check-resource-database db-id)
        cards      (->> (metabot.db/cards-for-table table-id)
                        (filter mi/can-read?)
                        (mapv present-card))
        ;; SQL-narrow transforms by source_database_id (a transform can only reference
        ;; tables in its source DB). Pull `:source` in the same select to extract source
        ;; table ids in memory — no per-row re-fetch. Apply the can-read? check last,
        ;; on the already-narrowed candidate set.
        transforms (when db-id
                     (->> (metabot.db/transforms-for-source-database db-id)
                          (filter (fn [t] (some #{table-id} (transform-source-table-ids t))))
                          (filter mi/can-read?)
                          (mapv present-transform)))]
    (list-result :table-derived (concat cards transforms) query-params)))

;; ----- Card (model / question) -----

(defn- fetch-card
  "type-str is \"model\" or \"question\"."
  [type-str id-str]
  (table-details (keyword type-str) (parse-long id-str) false))

(defn- fetch-card-fields [type-str id-str]
  (table-details (keyword type-str) (parse-long id-str) true))

(defn- fetch-card-field [type-str id-str field-id]
  (let [card-id (parse-long id-str)]
    (check-card-resource-database card-id)
    (field-stats/field-values {:entity-type type-str
                               :entity-id   card-id
                               :field-id    field-id
                               :limit       30})))

(defn- readable-source-item?
  "Whether the current user can read the table or card a `card-sources-items` entry names."
  [{:keys [type id]}]
  (case type
    "table"                      (mi/can-read? :model/Table id)
    ("model" "metric" "question") (mi/can-read? :model/Card id)
    true))

(defn- fetch-card-sources [id-str]
  (let [card (api/read-check :model/Card (parse-long id-str))]
    (check-resource-database (:database_id card))
    ;; under curated-only the list is filtered by curation, so what the user cannot read is dropped first
    (list-result :card-sources
                 (cond->> (card-sources-items card)
                   (shared/curated-only?) (filterv readable-source-item?)))))

;; ----- Metric -----

(defn- fetch-metric [id-str]
  (let [metric-id (parse-long id-str)]
    (check-card-resource-database metric-id)
    (entity-details/get-metric-details {:metric-id                  metric-id
                                        :with-queryable-dimensions? false
                                        :with-field-values?         false})))

(defn- fetch-metric-dimensions [id-str]
  (let [metric-id (parse-long id-str)]
    (check-card-resource-database metric-id)
    (entity-details/get-metric-details {:metric-id                  metric-id
                                        :with-queryable-dimensions? true
                                        :with-field-values?         false})))

(defn- fetch-metric-dimension [id-str dim-id]
  (let [metric-id (parse-long id-str)]
    (check-card-resource-database metric-id)
    (field-stats/field-values {:entity-type "metric"
                               :entity-id   metric-id
                               :field-id    dim-id
                               :limit       30})))

;; ----- Measure / Segment -----

(defn- fetch-measure [id-str]
  (let [measure-id (parse-long id-str)]
    (check-measure-or-segment-resource-database :model/Measure measure-id)
    (entity-details/get-measure-details {:measure-id measure-id})))

(defn- fetch-segment [id-str]
  (let [segment-id (parse-long id-str)]
    (check-measure-or-segment-resource-database :model/Segment segment-id)
    (entity-details/get-segment-details {:segment-id segment-id})))

;; ----- Transform -----

(defn- fetch-transform [id-str]
  {:structured-output (-> (transforms/get-transform (parse-long id-str))
                          (assoc :result-type :entity :type :transform))})

(defn- fetch-transform-sources [id-str]
  (let [transform        (transforms/get-transform (parse-long id-str))
        source-table-ids (transform-source-table-ids transform)
        source-tables    (when (seq source-table-ids)
                           (->> (metabot.db/table-summaries (set source-table-ids))
                                (filter mi/can-read?)
                                (mapv present-table)))
        db-id            (:source_database_id transform)
        items            (cond-> []
                           db-id         (conj {:type "database"
                                                :id   db-id
                                                :uri  (llm-shape/metabase-uri :database db-id)})
                           source-tables (into source-tables))]
    (list-result :transform-sources items)))

(defn- fetch-transform-target [id-str]
  (let [transform    (transforms/get-transform (parse-long id-str))
        ;; The target table is hydrated by `transforms/get-transform` without a per-table
        ;; permission check (the read-check on the Transform itself only verifies *source*
        ;; tables are readable). Gate it here so users who can read the transform definition
        ;; but lack perms on the target database don't see the target's name/schema.
        target-table (when-let [tt (:table transform)]
                       (when (mi/can-read? tt) tt))
        db-id        (:target_db_id transform)
        items        (cond-> []
                       db-id        (conj {:type "database"
                                           :id   db-id
                                           :uri  (llm-shape/metabase-uri :database db-id)})
                       target-table (conj (present-table target-table)))]
    (list-result :transform-target items)))

;; ----- Dashboard -----

(defn- fetch-dashboard [id-str]
  (let [dashboard-id (parse-long id-str)
        result       (entity-details/get-dashboard-details {:dashboard-id dashboard-id})]
    (if-let [dashboard (:structured-output result)]
      {:structured-output (assoc dashboard
                                 :result-type :entity
                                 :can_write (boolean (mi/can-write? :model/Dashboard dashboard-id)))}
      {:status-code 404 :output (:output result)})))

(defn- present-non-question-dashcard
  "Dashcards not rendered as a saved question — virtual cards (headings, text, links, ...) and
   action buttons (which may reference a backing model via `card_id` but render as a button).
   They carry their `dashcard_id`. The card's text (or a link card's target) renders as the item
   body via `:description`."
  [{:keys [id action_id visualization_settings]}]
  (let [display (some-> (get-in visualization_settings [:virtual_card :display]) name)]
    ;; action_id wins over the virtual display: frontend-created action buttons carry BOTH an
    ;; action_id and a virtual_card with display "action", and should read as one type.
    {:type        (cond
                    action_id "action"
                    display   (str "virtual_" display)
                    :else     "virtual_dashcard")
     :dashcard_id id
     ;; action buttons carry their visible label here; nil for virtual cards
     :name        (:button.label visualization_settings)
     ;; external link URLs only: an entity link's stored :link :entity snapshot (name etc.) may
     ;; describe something this user can't read, so rendering it would bypass the read-check the
     ;; REST path applies via the :dashcard/linkcard-info hydration
     :description (or (:text visualization_settings)
                      (get-in visualization_settings [:link :url]))}))

(defn- fetch-dashboard-items
  "One item per dashcard in row/col (layout) order, each carrying its `dashcard_id`. On a tabbed
   dashboard the items come grouped by tab (nil-tab dashcards belong to the first tab, where the
   frontend renders them), each carries its `tab_id`, and the response's `:tabs` lists every tab —
   empty ones included — in display order. Card-backed dashcards keep the card fields; virtual
   dashcards (headings, text, links, ...) render their text; action buttons keep a `uri` to their
   backing model when it's readable. Dashcards whose card is archived or unreadable are omitted."
  [id-str query-params]
  (let [dashboard-id (parse-long id-str)
        _            (api/read-check :model/Dashboard dashboard-id)
        tabs         (metabot.db/dashboard-tabs dashboard-id)
        dashcards    (metabot.db/dashcards dashboard-id)
        card-ids     (into #{} (keep :card_id) dashcards)
        readable     (when (seq card-ids)
                       (->> (metabot.db/unarchived-card-summaries card-ids)
                            (filter mi/can-read?)
                            (into {} (map (juxt :id identity)))))
        ;; An action button's uri points at its backing model, which [[list-result]]'s curation filter can't see
        ;; through, so under [[shared/curated-only?]] only curated models keep their uri.
        linkable     (if (shared/curated-only?)
                       (let [action-card-ids (into [] (keep #(when (:action_id %) (:card_id %))) dashcards)]
                         (select-keys readable (map second (curation/curated-ids (map #(vector "card" %)
                                                                                      action-card-ids)))))
                       readable)
        ->item       (fn [{:keys [id card_id action_id] :as dashcard}]
                       ;; action_id wins over card_id: an action button may reference its backing
                       ;; model through card_id but renders as a button — with a uri to that model
                       ;; so it stays drillable.
                       (if (and card_id (not action_id))
                         (when-let [card (get readable card_id)]
                           (assoc (present-card card) :dashcard_id id))
                         (cond-> (present-non-question-dashcard dashcard)
                           (get linkable card_id) (assoc :uri (:uri (present-card (get linkable card_id)))))))
        items        (if (seq tabs)
                       ;; group by tab without emitting tab pseudo-items — those would inflate the
                       ;; paginated total; the tab list rides on the response as `:tabs` instead.
                       ;; `sort-by` is stable, so the SQL row/col ordering survives within each
                       ;; tab; a nil tab id means the frontend renders the card on the first tab.
                       (let [tab-pos (into {} (map-indexed (fn [i {:keys [id]}] [id i])) tabs)
                             eff-tab #(or (:dashboard_tab_id %) (:id (first tabs)))]
                         (into []
                               (keep (fn [dashcard]
                                       (some-> (->item dashcard) (assoc :tab_id (eff-tab dashcard)))))
                               (sort-by (comp tab-pos eff-tab) dashcards)))
                       (into [] (keep ->item) dashcards))]
    (cond-> (list-result :dashboard-items items query-params)
      (seq tabs) (update :structured-output assoc :tabs (mapv #(select-keys % [:id :name]) tabs)))))

;; ----- Document -----

(defn- document-block-line
  "One outline line for a top-level document block: `[index] type`, plus the ids of any
  embedded cards and a truncated text preview when the block has either."
  [index block]
  (let [card-ids (->> (tree-seq :content :content block)
                      (keep #(when (= (:type %) prose-mirror/card-embed-type)
                               (get-in % [:attrs "id"]))))
        text     (prose-mirror/ast->text block)]
    (str "[" index "] " (:type block)
         (when (seq card-ids)
           (str " (embeds card " (str/join ", " card-ids) ")"))
         (when-not (str/blank? text)
           (str ": " (u/truncate text 200))))))

(defn- fetch-document
  "Present a document as an indexed outline of its top-level blocks. The indices are the
  `position` values the `save_entity` tool accepts when inserting a chart into the document."
  [id-str]
  (let [document (documents/get-document (parse-long id-str))
        blocks   (get-in document [:document :content])]
    (entity-result
     {:type        "document"
      :id          (:id document)
      :name        (:name document)
      :can_write   (boolean (:can_write document))
      :description (if (seq blocks)
                     (str "Top-level blocks, listed as `[index] type`. Inserting at `position` i "
                          "places new content before the block currently at index i:\n"
                          (str/join "\n" (map-indexed document-block-line blocks)))
                     "The document is empty.")})))

(def ^:private query-withheld-message
  "Names no particular grant: the body is withheld both for an unreadable database and for a
  403 on a card, measure or segment inside the query."
  "The query is hidden because it references content the user cannot read.")

(defn- export-state-query
  "Export a conversation-state query for presentation, nil when the user may not see it.
  `query-id` picks the treatment: an id seeded from the client's viewing context carries
  ids that are the caller's own, so its refusals are audited; one the agent's tools wrote
  is routine presentation and stays quiet."
  [query-id query]
  (let [audited? (contains? (shared/current-client-ids) query-id)]
    (when-let [[gated mp] (shared.content-store/query-for-export query audited?)]
      (llm-shape/export-query-for-llm gated mp (if audited?
                                                 shared.content-store/audited-store
                                                 shared.content-store/default-store)))))

(defn- fetch-conversation-query
  "Present a query stored in this conversation's agent state (created by tools or pasted
  as a chart mention). A query the user may not see is withheld."
  [query-id]
  (if-let [query (get (shared/current-queries-state) query-id)]
    (entity-result
     (merge {:type "conversation-query"
             :id   query-id}
            (if-let [query-text (export-state-query query-id query)]
              {:query_text query-text}
              {:description query-withheld-message})))
    {:status-code 404
     :output (str "No chart or query with id '" query-id "' exists in this conversation. "
                  "It may belong to another conversation; ask the user to paste or recreate it here.")}))

(defn- fetch-conversation-chart
  "Present a chart stored in this conversation's agent state (created by chart tools or
  pasted as a mention). Falls back to the queries state when the id is actually a query id."
  [chart-id]
  (if-let [chart (get (shared/current-charts-state) chart-id)]
    (let [[query-id query] (if-let [q (first (:queries chart))]
                             ;; create_chart mints a new chart id for a client-supplied query and
                             ;; keeps the original under :query_id, so the audit polarity has to
                             ;; follow the query rather than the chart
                             [(or (:query_id chart) chart-id) q]
                             [(:query_id chart) (get (shared/current-queries-state) (:query_id chart))])
          query-text (when query (export-state-query query-id query))]
      (entity-result
       {:type        "conversation-chart"
        :id          chart-id
        :description (str "Chart type: "
                          (or (some-> (get-in chart [:visualization_settings :chart_type]) name)
                              "table")
                          (cond
                            (nil? query)      ". No query is attached to this chart."
                            (nil? query-text) (str ". " query-withheld-message)))
        :query_text  query-text}))
    (fetch-conversation-query chart-id)))

;; ----- Dispatch -----

(def ^:private numeric-id-uri-types
  "URI entity-type segments whose next segment must be a numeric id (see `dispatch`)."
  #{"database" "collection" "table" "model" "question" "metric"
    "measure" "segment" "transform" "dashboard"})

(defn- check-numeric-id-segment!
  "Entity URIs take numeric ids only. The common miss is the LLM pasting a 21-char entity id
   where the numeric id belongs; without this check that fails downstream as a bare 404 the
   LLM misreads as a permissions problem. Throw a directive error instead so it
   self-corrects in one step."
  [uri [type-seg id-seg]]
  (when (and (numeric-id-uri-types type-seg)
             (some? id-seg)
             (nil? (parse-long id-seg)))
    (throw (ex-info
            (str "Invalid id `" id-seg "` in URI. read_resource URIs use the numeric entity "
                 "id — copy the `uri` attribute from a search result, or build the URI from "
                 "its numeric `id` attribute, e.g. metabase://" type-seg "/42.")
            {:agent-error? true
             :status-code  400
             :uri          uri
             :id-segment   id-seg}))))

(defn- curation-subject
  "What a single-entity URI must be curated as under [[shared/curated-only?]]: a `[model id]` pair — `\"table\"`,
   `\"card\"`, `\"dashboard\"`, `\"metric\"` (judged by [[curation/curated-metric?]]), `:measure` and `:segment`
   (judged by [[curation/measure-or-segment-curated?]]: their Table, and the Tables their definition reads), or
   `\"transform\"` (never curated) — or nil when the URI isn't gated: navigation, collections, documents,
   conversation state, and `table/{id}/derived` (whose listing is filtered instead), plus measures and segments
   that don't exist (left to their handler's 404)."
  [[type-seg id-seg aspect]]
  (let [id (some-> id-seg parse-long)]
    (when (and id (pos? id))
      (case type-seg
        "table"              (when-not (= aspect "derived") ["table" id])
        ("model" "question") ["card" id]
        "metric"             ["metric" id]
        "dashboard"          ["dashboard" id]
        "measure"            (when (metabot.db/measure-table-id id) [:measure id])
        "segment"            (when (metabot.db/segment-table-id id) [:segment id])
        "transform"          ["transform" id]
        nil))))

(defn- check-curated-uri!
  "Under [[shared/curated-only?]], reject a URI naming an entity that isn't curated, without naming the entity. Runs
   before the handler, so a denied read does none of its work: `table/{id}/fields/{field}` would otherwise compute
   and persist field values and a fingerprint for a table this Metabot may not use. The handler's own existence,
   read, and resource-database checks run first, so a missing or routing-destination entity still reads as missing
   and an inactive table as inactive, rather than uncurated, and whether an unreadable one is curated isn't
   revealed."
  [uri segments]
  (when (shared/curated-only?)
    (when-let [[model id :as subject] (curation-subject segments)]
      (case model
        "table"           (do (check-table-resource-database id)
                              ;; an inactive table is missing, as `table-details` treats it, not uncurated
                              (metabot.tools.u/get-table id :db_id))
        ("card" "metric") (check-card-resource-database id)
        "dashboard"       (api/read-check :model/Dashboard id)
        :measure          (check-measure-or-segment-resource-database :model/Measure id)
        :segment          (check-measure-or-segment-resource-database :model/Segment id)
        "transform"       (transforms/get-transform id))
      (curation/check-curated-subject! uri subject))))

(defn- dispatch
  "Route a parsed URI to the right fetch handler. The match-one table is the canonical
   list of supported URI shapes — adding a new URI = adding a clause here + a handler.

   Pattern ordering: more-specific patterns (no rest-binding) must come before less-specific
   ones (with rest-binding) so the exact-length match wins for the no-extra-segments case."
  [uri]
  (let [{:keys [segments query-params]} (parse-uri uri)]
    (check-numeric-id-segment! uri segments)
    (check-curated-uri! uri segments)
    (->> (match/match-one segments
           ;; Navigation
           ["databases"]                                    (fetch-databases-list query-params)
           ["collections"]                                  (fetch-collections-list query-params)
           ["user" "recent-items"]                          (fetch-user-recents)

           ;; Database drill-down
           ["database" id]                                  (fetch-database id)
           ["database" id "tables"]                         (fetch-database-tables id query-params)
           ["database" id "models"]                         (fetch-database-models id query-params)
           ["database" id "schemas"]                        (fetch-database-schemas id query-params)
           ["database" id "schemas" schema "tables"]        (fetch-database-schema-tables id schema query-params)

           ;; Collection drill-down
           ["collection" id]                                (fetch-collection id)
           ["collection" id "items"]                        (fetch-collection-items id query-params)
           ["collection" id "subcollections"]               (fetch-collection-subcollections id query-params)

           ;; Table
           ["table" id]                                     (fetch-table id)
           ["table" id "fields"]                            (fetch-table-fields id)
           ["table" id "fields" & rst]                      (fetch-table-field id (str/join "/" rst))
           ["table" id "derived"]                           (fetch-table-derived id query-params)

           ;; Card (model / question — share handlers, dispatch on the type segment)
           [(t :guard #{"model" "question"}) id]            (fetch-card t id)
           [(t :guard #{"model" "question"}) id "fields"]   (fetch-card-fields t id)
           [(t :guard #{"model" "question"}) id "fields" & rst] (fetch-card-field t id (str/join "/" rst))
           [(t :guard #{"model" "question"}) id "sources"]  (fetch-card-sources id)

           ;; Metric
           ["metric" id]                                    (fetch-metric id)
           ["metric" id "dimensions"]                       (fetch-metric-dimensions id)
           ["metric" id "dimensions" & rst]                 (fetch-metric-dimension id (str/join "/" rst))

           ;; Measure / Segment
           ["measure" id]                                   (fetch-measure id)
           ["segment" id]                                   (fetch-segment id)

           ;; Transform
           ["transform" id]                                 (fetch-transform id)
           ["transform" id "sources"]                       (fetch-transform-sources id)
           ["transform" id "target"]                        (fetch-transform-target id)

           ;; Dashboard
           ["dashboard" id]                                 (fetch-dashboard id)
           ["dashboard" id "items"]                         (fetch-dashboard-items id query-params)

           ;; Document
           ["document" id]                                  (fetch-document id)

           ;; Conversation state
           ["chart" id]                                     (fetch-conversation-chart id)
           ["query" id]                                     (fetch-conversation-query id)

           ;; Default — required to make match non-recursive
           _ (throw (ex-info (str "Unsupported URI: " uri)
                             {:uri uri :segments segments})))
         (attach-next-page-uri uri))))

;; ----- Display titles -----

(def ^:private link-models
  "URI leading segment -> model, for entities rendered as `metabase://` links. Mirrors
   `METABASE_PROTOCOL_ENTITY_MODELS` in metabot/utils/links.ts — keep the two in sync."
  {"dashboard"  :model/Dashboard
   "database"   :model/Database
   "collection" :model/Collection
   "table"      :model/Table
   "question"   :model/Card
   "model"      :model/Card
   "document"   :model/Document
   "transform"  :model/Transform})

(def ^:private plain-models
  "URI leading segment -> model for entities that aren't `metabase://`-linkable; their
   name still shows as plain text instead of the bare \"Reading resource\" fallback."
  {"metric"  :model/Card
   "measure" :model/Measure
   "segment" :model/Segment})

(defn- nav-noun
  "Localized noun for a top-level navigation URI, so browsing reads as e.g.
   \"Read databases\" rather than the bare fallback."
  [segments]
  (case segments
    ["databases"]           (tru "databases")
    ["collections"]         (tru "collections")
    ["user" "recent-items"] (tru "recent items")
    nil))

(defn- aspect-noun
  "Localized noun for the sub-resource an `entity/{id}/…` URI drills into; words match
   existing site copy. nil for the bare entity."
  [segment aspect]
  (if (and (= segment "dashboard") (= aspect "items"))
    (tru "cards")
    (case aspect
      "fields"         (tru "fields")
      "derived"        (tru "dependents")
      "sources"        (tru "sources")
      "dimensions"     (tru "dimensions")
      "items"          (tru "items")
      "tables"         (tru "tables")
      "models"         (tru "models")
      "schemas"        (tru "schemas")
      "subcollections" (tru "subcollections")
      "target"         (tru "target")
      nil)))

(defn- uri-label
  "Label for one successfully read resource, built from what the read returned — no
   extra queries. The entity plus any drilled-into aspect (`[Orders](…) columns`), an
   aspect noun alone when the result carries no entity name (`tables`), or a
   navigation noun (`databases`). nil when nothing fits."
  [{:keys [uri content]}]
  (let [{segments :segments} (parse-uri uri)
        [segment id-str & rst] segments
        id          (some-> id-str parse-long)
        ;; tables carry a raw :name (ORDERS) and a friendly :display_name (Orders);
        ;; prefer the latter so the label matches the search results
        entity-name (when (and id (or (link-models segment) (plain-models segment)))
                      (let [so (:structured-output content)]
                        (or (:display_name so) (:name so))))
        title       (when (string? entity-name)
                      (if (link-models segment)
                        (te/link entity-name "metabase://" segment "/" id)
                        entity-name))
        ;; drop the trailing field/dimension id so `.../fields/10` still reads as "fields"
        noun        (when id (aspect-noun segment (last (remove parse-long rst))))]
    (cond
      (and title noun) (str title " " noun)
      title            title
      noun             noun
      :else            (nav-noun segments))))

;; ----- Tool entry points -----

(defn- fetch-single-uri
  "Fetch a single URI and return formatted content.

  Returns a map with either:
  - {:uri uri :content result}
  - {:uri uri :error error-message}"
  [uri]
  (try
    (let [result (dispatch uri)]
      (if (:status-code result)
        {:uri uri :error (or (:output result) result)}
        {:uri uri :content result}))
    (catch Exception e
      (log/warn "Error fetching resource" {:error (ex-message e)})
      {:uri uri :error (or (ex-message e) "Unknown error")})))

(defn- format-with-instructions
  "Wrap content in `<result>` / `<instructions>` tags."
  [content instruction-text]
  (str "<result>\n" content "\n</result>\n"
       "<instructions>\n" instruction-text "\n</instructions>"))

(defn- format-content
  "Format a tool result as an LLM-ready string.
   Dispatches to the right llm-shape formatter based on :result-type.
   Returns the :output string directly for error results (404s etc.)."
  [content]
  (if-let [structured (:structured-output content)]
    (case (:result-type structured)
      ;; NOTE: keep in sync with agent/tools/metadata.clj/format-field-metadata-output
      :field-metadata (format-with-instructions
                       (llm-shape/field-metadata->xml structured)
                       instructions/field-metadata-instructions)
      :entity         (llm-shape/entity->xml structured)
      :metabot-list   (llm-shape/metabot-list->xml structured)
      :metabot-entity (llm-shape/metabot-entity->xml structured)
      ;; fallback — should not happen, but better than EDN
      (llm-shape/entity->xml structured))
    ;; error case — :output is already a string
    (:formatted content)))

(defn- format-resources
  "Format resources for LLM output."
  [resources]
  (str "<resources>\n"
       (str/join "\n"
                 (for [{:keys [uri content error]} resources]
                   (str "<resource uri=\"" uri "\">"
                        (if content
                          (str "\n" (format-content content) "\n")
                          (str "\n**Error:** " error "\n"))
                        "</resource>")))
       "\n</resources>"))

(defn read-resource
  "Read one or more Metabase resources via URI patterns.

  Parameters:
  - uris: List of metabase:// URIs to fetch (max 5)

  Returns a map with formatted resources or error details."
  [{:keys [uris]}]
  (log/info "Reading resources" {:uri-count (count uris)})

  ;; Validate URI count
  (when (> (count uris) max-concurrent-uris)
    (throw (ex-info
            (str "Too many URIs provided (" (count uris) "). "
                 "Please limit to " max-concurrent-uris " URIs maximum. "
                 "Be more selective and focus on the most relevant items for the current task or fetch them in batches.")
            {:uri-count (count uris) :max max-concurrent-uris})))

  ;; Fetch all URIs (sequentially for now, could parallelize with pmap)
  (let [resources (mapv fetch-single-uri uris)
        formatted (format-resources resources)
        labels    (into []
                        (comp (filter :content)
                              (keep #(try (uri-label %) (catch Throwable _ nil)))
                              (distinct))
                        resources)]
    (log/info "Fetched resources" {:total      (count resources)
                                   :successful (count (filter :content resources))
                                   :errors     (count (filter :error resources))})
    (cond-> {:resources resources
             :output    formatted}
      (seq labels)
      ;; just the object (the entities/aspects) — the client wraps it in the verb
      ;; + tense ("Reading …" while active, "Read …" once settled)
      (assoc :data-parts [(streaming/tool-title-part (str/join ", " labels))]))))

(mu/defn ^{:tool-name  "read_resource"
           :scope      scope/agent-resource-read}
  read-resource-tool
  "Read detailed information about Metabase resources via URI patterns. Use this to navigate
  the instance and drill into specific entities. URIs returned by `search` can be fed directly
  back here. Only numeric IDs accepted, never alphanumeric entity-id's.

  Up to 5 URIs may be requested in one call. List responses are capped at 25 items per page.
  When :truncated is true, fetch the next page by requesting the :next-page-uri given in the
  truncation note — don't build a page=N query param by hand. The response also includes :page
  (current, 1-indexed) and :pages (total page count).

  NAVIGATION (top-level lists):
  - metabase://databases - all databases
  - metabase://collections - root collections
  - metabase://collections?tree=true - flat list of all collections (use :location for hierarchy)
  - metabase://user/recent-items - your recently-viewed items

  DATABASE DRILL-DOWN:
  - metabase://database/{id}
  - metabase://database/{id}/tables
  - metabase://database/{id}/models
  - metabase://database/{id}/schemas
  - metabase://database/{id}/schemas/{schemaName}/tables

  COLLECTION DRILL-DOWN:
  - metabase://collection/{id}
  - metabase://collection/{id}/items - subcollections + leaves
  - metabase://collection/{id}/subcollections

  ENTITY DRILL-DOWN:
  - metabase://table/{id}[/fields[/{field_id}]] [/derived]
  - metabase://model/{id}[/fields[/{field_id}]] [/sources]
  - metabase://question/{id}[/fields[/{field_id}]] [/sources]
  - metabase://metric/{id}[/dimensions[/{dim_id}]]
  - metabase://measure/{id}
  - metabase://segment/{id}
  - metabase://transform/{id}[/sources|/target]
  - metabase://dashboard/{id}[/items]
  - metabase://document/{id} - name + indexed outline of the document's top-level blocks
    (the indices are valid `position` values for `save_entity` document destinations)

  CONVERSATION STATE (charts and queries generated in or pasted into this conversation,
  e.g. referenced in a user message as [name](metabase://chart/{id})):
  - metabase://chart/{chart_id} - the chart's type and its query
  - metabase://query/{query_id} - the query definition"
  [{:keys [uris]} :- [:map {:closed true}
                      [:uris [:sequential {:error/message "must be an array of URI strings"}
                              [:string {:description "Metabase resource URIs to fetch"}]]]]]
  (try
    (read-resource {:uris uris})
    (catch Exception e
      (log/errorf "Error in read_resource tool: %s" (ex-message e))
      {:output (str "Failed to read resources: " (or (ex-message e) "Unknown error"))})))

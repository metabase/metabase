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
   [metabase.appearance.core :as appearance]
   [metabase.audit-app.core :as audit]
   [metabase.collections.models.collection :as collection]
   [metabase.documents.core :as documents]
   [metabase.documents.prose-mirror :as prose-mirror]
   [metabase.metabot.agent.streaming :as streaming]
   [metabase.metabot.curation :as curation]
   [metabase.metabot.db :as metabot.db]
   [metabase.metabot.query-export :as query-export]
   [metabase.metabot.scope :as scope]
   [metabase.metabot.tmpl :as te]
   [metabase.metabot.tools.core :as tools]
   [metabase.metabot.tools.entity-details :as entity-details]
   [metabase.metabot.tools.field-stats :as field-stats]
   [metabase.metabot.tools.recoverable.common :as recoverable.common]
   [metabase.metabot.tools.shared :as shared]
   [metabase.metabot.tools.shared.content-store :as shared.content-store]
   [metabase.metabot.tools.shared.instructions :as instructions]
   [metabase.metabot.tools.shared.llm-shape :as llm-shape]
   [metabase.metabot.tools.util :as tools.u]
   [metabase.models.interface :as mi]
   [metabase.transforms.core :as transforms]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.match :as match]
   [metabase.warehouses.core :as warehouses]
   [ring.util.codec :as codec]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(def ^:private max-concurrent-uris
  "Maximum number of URIs that can be fetched in a single call."
  5)

(def ^:private max-uri-length
  "Maximum number of characters in a resource URI."
  4096)

(def ^:private max-uri-preview-length
  "URI echoes occupy at most this many characters after escaping."
  200)

(def ^:private max-batch-error-length
  "The failed resources in one call share this many characters of displayed error text."
  2000)

(def ^:private truncation-marker "...[truncated]")

(defn- text-preview
  "Return a prefix and marker that fit the rendered text budget."
  [^String text limit length-fn]
  (if (<= (length-fn text) limit)
    text
    (loop [end 0]
      (let [next-end (.offsetByCodePoints text (int end) 1)
            candidate (str (subs text 0 next-end) truncation-marker)]
        (if (> (length-fn candidate) limit)
          (str (subs text 0 end) truncation-marker)
          (recur (long next-end)))))))

(defn- uri-preview
  "Return a URI preview of at most 200 characters after XML or string escaping."
  [uri]
  (text-preview uri max-uri-preview-length
                (fn [text]
                  (max (count (llm-shape/escape-xml text))
                       (count (pr-str text))))))

(def ^:private page-size
  "Page size for list responses."
  25)

;;; ------------------------------------------ Recoverable errors --------------------------------------------------

(def ^:private uri-templates
  "The supported URI shapes, by leading segment — what an agent that guessed a URI wrong is told.

  [[dispatch]]'s match table is what actually routes; this is the same information written for the
  model. `uri-templates-cover-dispatch-test` reads both out of this file's source and fails when they
  disagree, so a new URI shape cannot be added without the guidance following it."
  {"databases"   ["metabase://databases"]
   "collections" ["metabase://collections"
                  "metabase://collections?tree=true"]
   "user"        ["metabase://user/recent-items"]
   "database"    ["metabase://database/{id}"
                  "metabase://database/{id}/tables"
                  "metabase://database/{id}/models"
                  "metabase://database/{id}/schemas"
                  "metabase://database/{id}/schemas/{schema_name}/tables"]
   "collection"  ["metabase://collection/{id}"
                  "metabase://collection/{id}/items"
                  "metabase://collection/{id}/subcollections"
                  "metabase://collection/root"
                  "metabase://collection/root/items"
                  "metabase://collection/root/subcollections"]
   "table"       ["metabase://table/{id}"
                  "metabase://table/{id}/fields"
                  "metabase://table/{id}/fields/{field_id}"
                  "metabase://table/{id}/derived"]
   "model"       ["metabase://model/{id}"
                  "metabase://model/{id}/fields"
                  "metabase://model/{id}/fields/{field_id}"
                  "metabase://model/{id}/sources"]
   "question"    ["metabase://question/{id}"
                  "metabase://question/{id}/fields"
                  "metabase://question/{id}/fields/{field_id}"
                  "metabase://question/{id}/sources"]
   "metric"      ["metabase://metric/{id}"
                  "metabase://metric/{id}/dimensions"
                  "metabase://metric/{id}/dimensions/{dimension_id}"]
   "measure"     ["metabase://measure/{id}"]
   "segment"     ["metabase://segment/{id}"]
   "transform"   ["metabase://transform/{id}"
                  "metabase://transform/{id}/sources"
                  "metabase://transform/{id}/target"]
   "dashboard"   ["metabase://dashboard/{id}"
                  "metabase://dashboard/{id}/items"]
   "document"    ["metabase://document/{id}"]
   "chart"       ["metabase://chart/{chart_id}"]
   "query"       ["metabase://query/{query_id}"]})

(defn- templates-step
  "A recovery step listing the URI shapes served under `kind`, or nil when `kind` is not one we serve.

  Names no tool, so it survives every profile: the agent is already holding the tool that raised
  this, and the step tells it what to pass next time."
  [kind]
  (when-let [templates (seq (get uri-templates kind))]
    {:uses #{}
     :text (str "URIs under `" kind "` are: " (str/join ", " templates) ".")}))

(def ^:private kinds-step
  "A recovery step listing the leading segments we serve. The fallback when the agent's URI names
  nothing we recognise, so there is no kind to be specific about."
  {:uses #{}
   :text (str "The resource types served here are: "
              (str/join ", " (sort (keys uri-templates)))
              ". Read `metabase://databases` or `metabase://collections` to start navigating.")})

(def ^:private search-step
  "The step to offer whenever the agent composed a URI by hand. Dropped automatically in a profile
  without `search`."
  {:uses #{"search"}
   :text "Copy the `uri` attribute from a `search` result instead of composing a URI by hand."})

(tools/defrecoverable malformed-uri!
  "The string is not a metabase:// URI at all."
  {:payload [:map {:closed true} [:uri :string]]}
  [{:keys [uri]}]
  {:message  (str (pr-str (uri-preview uri)) " is not a " (appearance/application-name) " resource URI. One starts"
                  " with `metabase://` and"
                  " has at least one path segment, for example `metabase://databases`.")
   :recovery [kinds-step search-step]})

(tools/defrecoverable unsupported-uri!
  "The URI parses, but no handler serves that shape."
  {:payload [:map {:closed true}
             [:uri  :string]
             ;; The leading segment, when there is one. Absent for a URI whose first segment is
             ;; itself unknown — then there is no kind to list shapes for.
             [:kind {:optional true} [:maybe :string]]]}
  [{:keys [uri kind]}]
  {:message  (str "No resource is served at " (pr-str (uri-preview uri)) ".")
   :recovery (vec (keep identity [(templates-step kind) kinds-step search-step]))})

(def ^:private search-id-step
  "The step that finds a numeric id through `search`."
  {:uses #{"search"}
   :text (str "Call `search` and build the URI from a result's numeric `id`"
              " attribute, or copy its `uri` attribute as-is.")})

(def ^:private id-lookup-steps
  "A kind → step map for `database` and `collection`, because the agent-loop `search` tools do not return them.

  Each step names the URI that lists the entities of its kind.

  The steps name no tool, so `:uses` is empty: they stay in every profile."
  {"database"   {:uses #{}
                 :text (str "Read `metabase://databases` to list the databases you can read and their numeric"
                            " `id` attributes. Use that `id` in the URI.")}
   "collection" {:uses #{}
                 :text (str "Read `metabase://collections?tree=true` to list the collections you can read and"
                            " their numeric `id` attributes. Use that `id` in the URI. The root collection"
                            " (by default \"Our analytics\") has no numeric id: use `metabase://collection/root`.")}})

(tools/defrecoverable non-numeric-id!
  "An entity URI carried something other than a numeric id.

  Usually it is a 21-character entity id, or the name of a database or collection. The agent-loop
  `search` tools return no databases or collections, so for those kinds the recovery names the URI
  that lists them."
  {:payload [:map {:closed true}
             [:uri  :string]
             [:kind :string]
             [:id   :string]]}
  [{:keys [kind id]}]
  {:message  (str "Invalid id " (pr-str (uri-preview id)) " in URI. Resource URIs use the numeric entity id, not"
                  " an entity_id, a name or a slug.")
   :recovery (vec (keep identity
                        [(templates-step kind)
                         (get id-lookup-steps kind search-id-step)]))})

(tools/defrecoverable inactive-table!
  "Report a readable table that is no longer active."
  {:payload [:map {:closed true} [:id :int] [:database-id :int]]}
  [{:keys [id database-id]}]
  {:message (str "Table " id " is inactive.")
   :recovery [{:uses #{}
               :text (str "Read `metabase://database/" database-id "/tables` to find active tables.")}]})

(tools/defrecoverable no-column-metadata!
  "Report a native model with no stored result metadata: its columns are unknown."
  {:payload [:map {:closed true} [:id :int]]}
  [{:keys [id]}]
  {:message  (str "Model " id " has no column metadata, so its columns are unknown.")
   :recovery [{:uses #{"search"}
               :text "Choose another metric or model from the `search` results, or call `search` again."}]})

(tools/defrecoverable missing-schema!
  "Report a schema with no browsable tables."
  {:payload [:map {:closed true} [:database-id :int] [:schema :string]]
   :status-code 404}
  [{:keys [database-id schema]}]
  {:message (str "No tables are available to browse in schema " (pr-str (uri-preview schema))
                 " of database " database-id ".")
   :recovery [{:uses #{}
               :text (str "Read `metabase://database/" database-id "/schemas` for available schema names.")}]})

(tools/defrecoverable invalid-page!
  "A `?page=N` outside the list's range."
  {:payload [:map {:closed true}
             [:page  :int]
             [:pages :int]]}
  [{:keys [page pages]}]
  {:message  (str "There is no page " page ". This list has " pages (if (= 1 pages) " page." " pages."))
   :recovery [{:uses #{}
               :text (str "Request a page between 1 and " pages
                          ", or re-read the list without `?page=` and follow the `next-page-uri`"
                          " it gives you.")}]})

(tools/defrecoverable not-in-conversation!
  "A chart or query id that is not in this conversation's state."
  {:payload [:map {:closed true}
             [:id        :string]
             [:available [:sequential :string]]]}
  [{:keys [id available]}]
  {:message  (if (seq available)
               (str "No chart or query with id " (pr-str (uri-preview id)) " exists in this conversation."
                    " The ids that do: " (str/join ", " (map uri-preview available)) ".")
               (str "No chart or query with id " (pr-str (uri-preview id)) " exists in this conversation, and"
                    " none have been created in it yet."))
   :recovery [{:uses #{}
               :text (str "Charts and queries are per-conversation. If the user mentioned this one,"
                          " ask them to paste it again; otherwise construct it here first.")}]})

(tools/defrecoverable already-read!
  "A URI whose earlier reads in this turn returned this same output."
  {:payload [:map {:closed true} [:uri :string]]}
  [{:keys [uri]}]
  {:message  (str "You already read `" (uri-preview uri) "` in this turn, and its content has not changed.")
   :recovery [{:uses #{}
               :text "Use what it returned: build the chart or the answer now, or read another resource."}]})

;;; ------------------------------------------ Pagination ----------------------------------------------------------

(defn- page-info
  "Pages are one-indexed and default to 1. An out-of-range page is a recoverable tool error."
  [total page-str]
  (let [pages (max 1 (int (Math/ceil (/ (double total) page-size))))
        page  (or (some-> page-str parse-long) 1)]
    (when-not (<= 1 page pages)
      (invalid-page! {:page page :pages pages}))
    {:total total, :page page, :pages pages}))

(defn- paginate-list [items page-str]
  (let [items (vec items)
        info  (page-info (count items) page-str)
        start (* (dec (:page info)) page-size)]
    (assoc info :items (subvec items start (min (count items) (+ start page-size))))))

(def ^:private item-type->curation-model
  "List-item `:type` -> the model [[curation/curated-ids]] judges it as, for data-bearing items that carry a
   direct curation signal. Metrics aren't here: [[curated-items]] judges them separately, by
   [[curation/usable-metric-ids]]."
  {"table"     "table"
   "model"     "card"
   "question"  "card"
   "dashboard" "dashboard"})

(def ^:private uncuratable-item-types
  "Data-bearing list-item types that can never be curated, so they're hidden under [[shared/curated-only?]]."
  #{"transform"})

(defn- curation-key
  "The `[curation-model id]` pair [[curation/curated-ids]] judges `item` by, or nil for items without a direct
   curation signal."
  [{:keys [type id]}]
  (when-let [model (item-type->curation-model type)]
    [model id]))

(defn- curated-items
  "Keep the `items` a curated-only read may show: curated tables/cards/dashboards, uncurated metrics whose
   definition passes [[curation/usable-metric-ids]] (the same rule a `metric/{id}` read applies), plus navigation
   items (databases, schemas, collections, documents, dashcards without a card, ...) that carry no data of their own.
   Callers pass only items the current user can read."
  [items]
  ;; a verdict on an unreadable item would tell the user whether it, or what a metric reads, is curated
  (let [usable-metrics (curation/usable-metric-ids
                        (into [] (comp (filter #(= "metric" (:type %))) (map :id)) items))
        curated        (curation/curated-ids (keep curation-key items))]
    (filterv (fn [{:keys [type id] :as item}]
               (cond
                 (= "metric" type)   (contains? usable-metrics id)
                 (curation-key item) (contains? curated (curation-key item))
                 :else               (not (uncuratable-item-types type))))
             items)))

(defn- list-page-result [list-type page]
  {:structured-output (assoc page :result-type :metabot-list, :list-type list-type)})

(defn- list-result
  "Build a structured-output map for a list of items.
   `list-type` is a keyword like :databases, :collection-items, :recents, etc.
   `query-params` is the parsed URI query-param map; `:page` selects the page (1-indexed string).
   Under [[shared/curated-only?]], uncurated items are dropped before paginating so totals stay accurate."
  ([list-type items] (list-result list-type items nil))
  ([list-type items query-params]
   (let [items (cond-> items (shared/curated-only?) curated-items)]
     (list-page-result list-type (paginate-list items (:page query-params))))))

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

(def ^:private uri-aspect-aliases
  "Alternate aspect names accepted for each resource kind."
  {"table"    {"columns" "fields"}
   "model"    {"columns" "fields"}
   "question" {"columns" "fields"}
   "dashboard" {"cards" "items"}})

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
    (malformed-uri! {:uri uri}))
  (let [stripped (subs uri 11)
        [path qs] (str/split stripped #"\?" 2)
        segments  (->> (str/split path #"/")
                       (remove str/blank?)
                       (mapv codec/url-decode))]
    (when (zero? (count segments))
      (malformed-uri! {:uri uri}))
    {:segments     (if-let [aspect (get-in uri-aspect-aliases [(first segments) (get segments 2)])]
                     (assoc segments 2 aspect)
                     segments)
     :query-params (parse-query-string qs)}))

;; ----- Item presenters (list-row shapes) -----

(defn- present-database
  "Trim a database row to a token-frugal item map for list responses."
  [{:keys [id name engine description]}]
  (cond-> {:type        "database"
           :id          id
           :name        name
           :engine      (some-> engine clojure.core/name)
           :description description
           :uri         (llm-shape/metabase-uri :database id)}
    (= audit/audit-db-id id) (assoc :sql_unavailable true)))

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
    :can_write         (boolean (mi/can-write? (t2/hydrate coll :can_write)))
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

(defn- present-schema
  [db-id schema]
  {:type        "schema"
   :name        schema
   :database_id db-id
   :uri         (llm-shape/metabase-uri :database db-id "schemas" schema "tables")})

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
        dbs (->> all
                 mi/readable
                 (mapv present-database))]
    (list-result :databases dbs query-params)))

(defn- fetch-collections-list
  "metabase://collections (root only) and metabase://collections?tree=true (flat list of all)."
  [{:keys [tree] :as query-params}]
  (let [tree?    (= "true" tree)
        colls    (t2/hydrate (mi/readable (metabot.db/navigable-collections tree?)) :can_write)
        ;; For tree mode, compute path names by chaining ancestor names.
        id->name (when tree? (u/index-by :id :name colls))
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

(defn- fetch-user-recents [query-params]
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
    (list-result :recent-items items query-params)))

;; ----- Database drill-down -----

(defn- fetch-database [id-str]
  (let [db (warehouses/get-database (parse-long id-str))]
    (entity-result (present-database db))))

(defn- fetch-database-tables [id-str query-params]
  (let [db-id  (parse-long id-str)
        _      (warehouses/get-database db-id)
        tables (mapv present-table (metabot.db/readable-tables db-id nil))]
    (list-result :database-tables tables query-params)))

(defn- fetch-database-models [id-str query-params]
  (let [db-id  (parse-long id-str)
        _      (warehouses/get-database db-id)
        models (->> (mi/readable (metabot.db/models-for-database db-id))
                    (mapv present-card))]
    (list-result :database-models models query-params)))

(defn- fetch-database-schemas [id-str query-params]
  (let [db-id    (parse-long id-str)
        _        (warehouses/get-database db-id)
        curated? (shared/curated-only?)
        info     (page-info (metabot.db/schema-count db-id curated?) (:page query-params))
        schemas  (metabot.db/schema-page db-id curated? page-size (* (dec (:page info)) page-size))]
    (list-page-result :database-schemas (assoc info :items (mapv (partial present-schema db-id) schemas)))))

(defn- fetch-database-schema-tables [id-str schema-name query-params]
  (let [db-id  (parse-long id-str)
        _      (warehouses/get-database db-id)
        tables (metabot.db/readable-tables db-id schema-name)]
    (when-not (seq tables)
      (missing-schema! {:database-id db-id, :schema schema-name}))
    (list-result :database-schema-tables (mapv present-table tables) query-params)))

;; ----- Collection drill-down -----

(defn- readable-collection [id-str]
  (if (= id-str "root")
    (api/read-check (collection/root-collection-with-ui-details nil))
    (api/read-check :model/Collection (parse-long id-str))))

(defn- fetch-collection [id-str]
  (let [coll (readable-collection id-str)]
    (entity-result (present-collection coll))))

(defn- fetch-collection-items [id-str query-params]
  (documents/with-content-gate-cache
    (let [coll-id        (parse-long id-str)
          coll           (when-not (= id-str "root") (readable-collection id-str))
          cards          (mi/readable (metabot.db/cards-in-collection coll-id))
          dashboards     (-> (mi/readable (metabot.db/dashboards-in-collection coll-id))
                             (t2/hydrate :can_write))
          ;; Exploration Summary documents are only through their exploration — so they stay out of this listing
          documents      (-> (mi/readable (metabot.db/documents-in-collection coll-id))
                             (t2/hydrate :can_write))
          subcollections (-> (mi/readable (if (= id-str "root")
                                            (metabot.db/navigable-collections false)
                                            (metabot.db/unarchived-collections-at-location (collection/children-location coll))))
                             (t2/hydrate :can_write))
          items          (concat (map present-collection subcollections)
                                 (map present-card cards)
                                 (map present-dashboard dashboards)
                                 (map present-document documents))]
      (list-result :collection-items items query-params))))

(defn- fetch-collection-subcollections [id-str query-params]
  (let [coll    (when-not (= id-str "root") (readable-collection id-str))
        subs    (-> (mi/readable (if (= id-str "root")
                                   (metabot.db/navigable-collections false)
                                   (metabot.db/unarchived-collections-at-location (collection/children-location coll))))
                    (t2/hydrate :can_write)
                    (->> (mapv present-collection)))]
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
  "Require that `table-id`'s backing database is addressable as a Metabot resource and return the table.

  See [[check-resource-database]]. Also used by [[metabase.metabot.tools.metadata]]."
  [table-id]
  (when-let [table (api/read-check :model/Table table-id)]
    (check-resource-database (:db_id table))
    table))

(defn check-card-resource-database
  "Require that `card-id`'s backing database is addressable as a Metabot resource, and return the card.

  `card-id` names a model, question or metric; see [[check-resource-database]]. Exported for
  [[metabase.metabot.tools.metadata]]."
  [card-id]
  (when-let [card (api/read-check :model/Card card-id)]
    (check-resource-database (:database_id card))
    card))

(defn- check-measure-or-segment-resource-database [model id]
  (when-let [table-id (case model
                        :model/Measure (metabot.db/measure-table-id id)
                        :model/Segment (metabot.db/segment-table-id id))]
    (check-table-resource-database table-id)))

(defn- active-table-resource [id]
  (let [table (check-table-resource-database id)]
    (when-not (:active table)
      (inactive-table! {:id id :database-id (:db_id table)}))
    table))

(defn- check-card-kind [id expected & path-segments]
  (let [{actual :type :as card} (check-card-resource-database id)]
    (when-not (= actual expected)
      (let [[aspect & more] path-segments
            path-segments   (cond
                              (= actual :metric)      (when (= aspect "fields") (cons "dimensions" more))
                              (= aspect "dimensions") (cons "fields" more)
                              :else                   path-segments)]
        (tools.u/wrong-source-type!
         {:id id :expected-type expected :actual-type actual
          :card-uri (uri-preview (apply llm-shape/metabase-uri actual id path-segments))})))
    card))

(defn- check-model-has-column-metadata
  "Throw [[no-column-metadata!]] when the model `card` is native and has no stored result metadata."
  [{:keys [id query_type result_metadata]}]
  (when (and (= :native query_type) (empty? result_metadata))
    (no-column-metadata! {:id id})))

(defn- usable-metrics
  "The `metrics` embedded in a table's or card's details that a `metric/{id}` read would serve (see
   [[curation/usable-metric-ids]]). Only metrics the current user can read are judged, so the listing reveals nothing
   about the curation of one they cannot. Reads the batch in a number of queries that does not grow with its size."
  [metrics]
  (let [ids      (into [] (comp (keep :id) (distinct)) metrics)
        readable (if (seq ids)
                   (into #{}
                         (comp (filter mi/can-read?) (map :id))
                         (t2/hydrate (metabot.db/card-source-rows ids) :can_read))
                   #{})
        usable   (curation/usable-metric-ids readable)]
    (filterv (fn [{:keys [id]}] (contains? usable id)) metrics)))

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
    :table (active-table-resource id)
    (:model :question) (let [card (apply check-card-kind id entity-type (when with-fields? ["fields"]))]
                         (when (and with-fields? (= entity-type :model))
                           (check-model-has-column-metadata card))))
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

(defn- field-values
  [{:keys [field-id] :as args}]
  (let [entity {:kind :field :id field-id}]
    (tools/with-entity entity
      (let [result (field-stats/field-values args)]
        (when-not (:structured-output result)
          (recoverable.common/not-found! entity))
        result))))

(defn- fetch-table-field [id-str field-id]
  (let [table-id (parse-long id-str)]
    (active-table-resource table-id)
    (field-values {:entity-type "table"
                   :entity-id   table-id
                   :field-id    field-id
                   :limit       30})))

(defn- fetch-table-derived [id-str query-params]
  (let [table-id   (parse-long id-str)
        table      (active-table-resource table-id)
        db-id      (:db_id table)
        cards      (->> (mi/readable (metabot.db/cards-for-table table-id))
                        (mapv present-card))
        ;; SQL-narrow transforms by source_database_id (a transform can only reference
        ;; tables in its source DB). Pull `:source` in the same select to extract source
        ;; table ids in memory — no per-row re-fetch. Apply the can-read? check last,
        ;; on the already-narrowed candidate set.
        transforms (when db-id
                     (->> (metabot.db/transforms-for-source-database db-id)
                          (filter (fn [t] (some #{table-id} (transform-source-table-ids t))))
                          mi/readable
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
    (check-card-kind card-id (keyword type-str) "fields" field-id)
    (field-values {:entity-type type-str
                   :entity-id   card-id
                   :field-id    field-id
                   :limit       30})))

(defn- readable-source-items
  "The `card-sources-items` entries `items` whose table or card the current user can read."
  [items]
  (let [ids-of   (fn [types] (into [] (comp (filter (comp types :type)) (map :id) (distinct)) items))
        readable (fn [rows] (into #{} (map :id) (mi/readable rows)))
        tables   (readable (metabot.db/tables-with-ids (ids-of #{"table"})))
        cards    (readable (metabot.db/cards-with-ids (ids-of #{"model" "metric" "question"})))]
    (filterv (fn [{:keys [type id]}]
               (case type
                 "table"                       (contains? tables id)
                 ("model" "metric" "question") (contains? cards id)
                 true))
             items)))

(defn- fetch-card-sources [type-str id-str query-params]
  (let [card (check-card-kind (parse-long id-str) (keyword type-str) "sources")]
    ;; under curated-only the list is filtered by curation, so what the user cannot read is dropped first
    (list-result :card-sources
                 (cond->> (card-sources-items card)
                   (shared/curated-only?) readable-source-items)
                 query-params)))

;; ----- Metric -----

(defn- fetch-metric [id-str]
  (let [metric-id (parse-long id-str)]
    (check-card-kind metric-id :metric)
    (entity-details/get-metric-details {:metric-id                  metric-id
                                        :with-queryable-dimensions? false
                                        :with-field-values?         false})))

(defn- fetch-metric-dimensions [id-str]
  (let [metric-id (parse-long id-str)]
    (check-card-kind metric-id :metric "dimensions")
    (entity-details/get-metric-details {:metric-id                  metric-id
                                        :with-queryable-dimensions? true
                                        :with-field-values?         false})))

(defn- fetch-metric-dimension [id-str dim-id]
  (let [metric-id (parse-long id-str)]
    (check-card-kind metric-id :metric "dimensions" dim-id)
    (field-values {:entity-type "metric"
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
                          query-export/transform-with-exportable-source
                          (assoc :result-type :entity :type :transform))})

(defn- fetch-transform-sources [id-str query-params]
  (let [transform        (transforms/get-transform (parse-long id-str))
        source-table-ids (transform-source-table-ids transform)
        source-tables    (when (seq source-table-ids)
                           (->> (metabot.db/table-summaries (set source-table-ids))
                                mi/readable
                                (mapv present-table)))
        db-id            (:source_database_id transform)
        items            (cond-> []
                           db-id         (conj {:type "database"
                                                :id   db-id
                                                :uri  (llm-shape/metabase-uri :database db-id)})
                           source-tables (into source-tables))]
    (list-result :transform-sources items query-params)))

(defn- fetch-transform-target [id-str query-params]
  (let [transform    (transforms/get-transform (parse-long id-str))
        ;; The target table is hydrated by `transforms/get-transform` without a per-table
        ;; permission check (the read-check on the Transform itself only verifies *source*
        ;; tables are readable). Gate it here so users who can read the transform definition
        ;; but lack perms on the target database don't see the target's name/schema.
        target-table (when-let [tt (:table transform)]
                       (when (mi/can-read? (t2/hydrate tt :can_read)) tt))
        db-id        (:target_db_id transform)
        items        (cond-> []
                       db-id        (conj {:type "database"
                                           :id   db-id
                                           :uri  (llm-shape/metabase-uri :database db-id)})
                       target-table (conj (present-table target-table)))]
    (list-result :transform-target items query-params)))

;; ----- Dashboard -----

(defn- fetch-dashboard [id-str]
  (let [dashboard-id (parse-long id-str)
        result       (entity-details/get-dashboard-details {:dashboard-id dashboard-id})]
    (if-let [dashboard (:structured-output result)]
      {:structured-output (assoc dashboard
                                 :result-type :entity
                                 :can_write (boolean (some-> (metabot.db/dashboard dashboard-id) (t2/hydrate :can_write) mi/can-write?)))}
      ;; `get-dashboard-details` reports a miss as a result rather than by throwing, so the
      ;; conversion is explicit here. Its `:output` is dropped on purpose: it reads
      ;; "Dashboard not found", which is what `not-found!` says with the id and a way forward.
      (recoverable.common/not-found! {:kind :dashboard :id dashboard-id}))))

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
  "One item per dashcard in row/col (layout) order, each with its `dashcard_id`, position and size.
   On a tabbed dashboard the items come grouped by tab, each carries its `tab_id`, and the response's `:tabs` lists
   every tab, empty ones included, in display order.
   A dashcard with no tab shows on every tab, so it comes first and carries `all_tabs` instead.
   Card-backed dashcards keep the card fields; virtual dashcards (headings, text, links, ...) render their text;
   action buttons keep a `uri` to their backing model when it's readable.
   Dashcards whose card is archived or unreadable are omitted."
  [id-str query-params]
  (let [dashboard-id (parse-long id-str)
        _            (api/read-check :model/Dashboard dashboard-id)
        tabs         (metabot.db/dashboard-tabs dashboard-id)
        dashcards    (metabot.db/dashcards dashboard-id)
        card-ids     (into #{} (keep :card_id) dashcards)
        readable     (when (seq card-ids)
                       (->> (mi/readable (metabot.db/unarchived-card-summaries card-ids))
                            (u/index-by :id)))
        ;; An action button's uri points at its backing model, which [[list-result]]'s curation filter can't see
        ;; through, so under [[shared/curated-only?]] only curated models keep their uri.
        linkable     (if (shared/curated-only?)
                       (let [action-card-ids (into [] (keep #(when (:action_id %) (:card_id %))) dashcards)]
                         (select-keys readable (map second (curation/curated-ids (map #(vector "card" %)
                                                                                      action-card-ids)))))
                       readable)
        present      (fn [{:keys [id card_id action_id] :as dashcard}]
                       ;; action_id wins over card_id: an action button may reference its backing
                       ;; model through card_id but renders as a button — with a uri to that model
                       ;; so it stays drillable.
                       (if (and card_id (not action_id))
                         (when-let [card (get readable card_id)]
                           (assoc (present-card card) :dashcard_id id))
                         (cond-> (present-non-question-dashcard dashcard)
                           (get linkable card_id) (assoc :uri (:uri (present-card (get linkable card_id)))))))
        ->item       (fn [dashcard]
                       (some-> (present dashcard) (merge (select-keys dashcard [:row :col :size_x :size_y]))))
        items        (if (seq tabs)
                       ;; group by tab without emitting tab pseudo-items — those would inflate the
                       ;; paginated total; the tab list rides on the response as `:tabs` instead.
                       ;; `sort-by` is stable, so the SQL row/col ordering survives within each
                       ;; tab. A dashcard with no tab predates the tabs, and the frontend shows it on
                       ;; every tab (`getVisibleCards`), so it comes first, marked `all_tabs`.
                       (let [tab-pos (into {} (map-indexed (fn [i {:keys [id]}] [id i])) tabs)
                             pos     #(if-let [tab-id (:dashboard_tab_id %)] (tab-pos tab-id) -1)]
                         (into []
                               (keep (fn [{tab-id :dashboard_tab_id :as dashcard}]
                                       (when-let [item (->item dashcard)]
                                         (if tab-id
                                           (assoc item :tab_id tab-id)
                                           (assoc item :all_tabs true)))))
                               (sort-by pos dashcards)))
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
                               (get-in % [:attrs :id]))))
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
  (let [document (documents/get-document (parse-long id-str) :log-view? false)
        blocks   (get-in document [:document :content])]
    (entity-result
     {:type        "document"
      :id          (:id document)
      :name        (:name document)
      :can_write   (boolean (:can_write document))
      :description (if (seq blocks)
                     (str "Top-level blocks, listed as `[index] type`. Inserting at `position` i "
                          "places new content before the block currently at index i:")
                     "The document is empty.")
      :lines       (map-indexed document-block-line blocks)})))

(def ^:private query-withheld-message
  "Names no particular grant: the body is withheld whenever [[shared.content-store/query-for-export]]
  refuses the query, whatever the missing permission."
  "The query is hidden because it references content the user cannot read.")

(defn- export-state-query
  "Export a conversation-state query for presentation, nil when the user may not see it.
  `query-id` picks the treatment: an id seeded from the client's viewing context carries
  ids that are the caller's own, so its refusals are audited; one the agent's tools wrote
  is routine presentation and stays quiet."
  [query-id query]
  (let [audited? (contains? (shared/current-client-ids) query-id)]
    (some-> (shared.content-store/query-for-export query audited?)
            (query-export/export->text (if audited?
                                         shared.content-store/audited-store
                                         shared.content-store/default-store)))))

(defn- fetch-conversation-query
  "Present a query stored in this conversation's agent state (created by tools or pasted
  as a chart mention). A query the user may not see is withheld."
  [query-id]
  (if-let [query (get (shared/current-queries-state) query-id)]
    (let [query-text (export-state-query query-id query)]
      (entity-result
       {:type        "conversation-query"
        :id          query-id
        :description (when-not query-text query-withheld-message)
        :query_text  query-text}))
    ;; The ids are the agent's own — it minted them in this conversation — so echoing them back is
    ;; not instance content.
    (not-in-conversation! {:id        query-id
                           :available (vec (sort (concat (keys (shared/current-charts-state))
                                                         (keys (shared/current-queries-state)))))})))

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
    "measure" "segment" "transform" "dashboard" "document"})

(defn- check-numeric-id-segment!
  "Entity URIs take numeric ids only. The common miss is the LLM pasting a 21-char entity id
   where the numeric id belongs; without this check that fails downstream as a bare 404 the
   LLM misreads as a permissions problem. Throw a directive error instead so it
   self-corrects in one step."
  [uri [type-seg id-seg]]
  (when (and (numeric-id-uri-types type-seg)
             (some? id-seg)
             (not (and (= type-seg "collection") (= id-seg "root")))
             (nil? (parse-long id-seg)))
    (non-numeric-id! {:uri uri :kind type-seg :id id-seg})))

(def ^:private uri-entity-kinds
  "Leading URI segment -> the entity kind a refusal under it is about.

  Only the segments that address one entity. A list URI (`databases`, `collections`) and the
  conversation-state URIs are absent: a refusal there is not about an entity the agent named, and
  `not-found!` would invent a noun for it."
  {"database"   :database
   "collection" :collection
   "table"      :table
   "model"      :model
   "question"   :question
   "metric"     :metric
   "measure"    :measure
   "segment"    :segment
   "transform"  :transform
   "dashboard"  :dashboard
   "document"   :document})

(defn- uri-entity
  "The `{:kind … :id …}` that a read refusal under these segments is about, for [[tools/with-entity]].

  `{}` when the URI names no single entity, which still converts a 403 or 404 into the declared
  not-found error — just without a noun. The id comes from the URI rather than from the handler, so
  a refusal deep inside a presenter is still attributed to the thing the agent asked for."
  [[type-seg id-seg]]
  (if-let [kind (get uri-entity-kinds type-seg)]
    (cond-> {:kind kind}
      (some-> id-seg parse-long) (assoc :id (parse-long id-seg))
      (and (= type-seg "collection") (= id-seg "root")) (assoc :id "root"))
    {}))

(defn- check-positive-id-segment!
  "Entity ids start at 1. The model sometimes guesses id 0 for a table that no result named. The lookups below
   validate their id with a schema, so id 0 would fail there as an internal error that ends the turn. Fail it
   here as the not-found error that any other missing id gets, so the model can try another way."
  [[type-seg id-seg :as segments]]
  (when (and (numeric-id-uri-types type-seg)
             (some-> id-seg parse-long (< 1)))
    (recoverable.common/not-found! (uri-entity segments))))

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
        "table"           (active-table-resource id)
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
   ones (with rest-binding) so the exact-length match wins for the no-extra-segments case.

   Every handler runs inside [[tools/with-entity]], so the ~10 `api/read-check` calls below it — and
   any nested one in a presenter — report the entity the URI named instead of a bare \"Not found.\"
   This is the single 404/403 translator for every resource kind; see
   `metabase.metabot.tools.recoverable.common/not-found!` for why 403 and 404 collapse."
  [uri]
  (let [{:keys [segments query-params]} (parse-uri uri)]
    (check-numeric-id-segment! uri segments)
    (check-positive-id-segment! segments)
    (->> (tools/with-entity (uri-entity segments)
           (check-curated-uri! uri segments)
           (match/match-one segments
             ;; Navigation
             ["databases"]                                    (fetch-databases-list query-params)
             ["collections"]                                  (fetch-collections-list query-params)
             ["user" "recent-items"]                          (fetch-user-recents query-params)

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
             [(t :guard #{"model" "question"}) id "sources"]  (fetch-card-sources t id query-params)

             ;; Metric
             ["metric" id]                                    (fetch-metric id)
             ["metric" id "dimensions"]                       (fetch-metric-dimensions id)
             ["metric" id "dimensions" & rst]                 (fetch-metric-dimension id (str/join "/" rst))

             ;; Measure / Segment
             ["measure" id]                                   (fetch-measure id)
             ["segment" id]                                   (fetch-segment id)

             ;; Transform
             ["transform" id]                                 (fetch-transform id)
             ["transform" id "sources"]                       (fetch-transform-sources id query-params)
             ["transform" id "target"]                        (fetch-transform-target id query-params)

             ;; Dashboard
             ["dashboard" id]                                 (fetch-dashboard id)
             ["dashboard" id "items"]                         (fetch-dashboard-items id query-params)

             ;; Document
             ["document" id]                                  (fetch-document id)

             ;; Conversation state
             ["chart" id]                                     (fetch-conversation-chart id)
             ["query" id]                                     (fetch-conversation-query id)

             ;; Default — required to make match non-recursive
             _ (unsupported-uri! {:uri uri :kind (first segments)})))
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
  [uri structured]
  (let [{segments :segments} (parse-uri uri)
        [segment id-str & rst] segments
        id          (some-> id-str parse-long)
        ;; tables carry a raw :name (ORDERS) and a friendly :display_name (Orders);
        ;; prefer the latter so the label matches the search results
        entity-name (when (and id (or (link-models segment) (plain-models segment)))
                      (or (:display_name structured) (:name structured)))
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

;;; ------------------------------------------ The tool ------------------------------------------------------------

(defn- format-content
  "Render a successful read's structured output as text by `:result-type`."
  [structured]
  (case (:result-type structured)
    ;; NOTE: keep in sync with metabase.metabot.tools.metadata/format-field-metadata-output
    :field-metadata (llm-shape/field-metadata->xml structured)
    :entity         (llm-shape/entity->xml structured)
    :metabot-list   (llm-shape/metabot-list->xml structured)
    :metabot-entity (llm-shape/metabot-entity->xml structured)
    ;; fallback — should not happen, but better than EDN
    (llm-shape/entity->xml structured)))

(mu/defn- with-linked-fields-listed-once :- [:sequential :map]
  "Return the `entries` of one call with the fields of each linked table written in one place only.

  Only the `:output` text changes, never the `:structured-output`.
  See [[metabase.metabot.tools.shared.llm-shape/list-linked-fields-once]]."
  [entries :- [:sequential :map]]
  (let [originals (mapv #(when-not (:failed? %) (:structured-output %)) entries)]
    (mapv (fn [entry original listed-once]
            (cond-> entry
              (not= (first (llm-shape/list-linked-fields-once [original])) listed-once)
              (assoc :output (format-content listed-once))))
          entries originals (llm-shape/list-linked-fields-once originals))))

(defn- resource-element
  "Wrap a resource body in XML, escaping its URI attribute."
  [uri body]
  (str "<resource uri=\"" (llm-shape/escape-xml (uri-preview uri)) "\">\n" body "\n</resource>"))

(def ^:private uri-arg
  "The one thing a read takes. Both declarations below build their `:args` from this, so the single
  and batched forms cannot drift."
  [:string {:min 1
            :max max-uri-length
            :description "A metabase:// resource URI"
            :error/message (str "must be a non-empty URI string of at most " max-uri-length " characters")}])

(defn- description
  "What a caller is told `read_resource` is."
  []
  (str "Read detailed information about Metabase resources. Copy URIs from `search` or navigation results.\n"
       "Copy URIs as they are. For the columns of a table, model or question, add `/fields` to its URI.\n"
       "Entity IDs are numeric, never a `portable_entity_id`. Use `collection/root` for the root collection.\n"
       "Schema names are case-sensitive and URI path segments must be URL-encoded.\n\n"
       "Shortened URI echoes and error text end with ...[truncated]. Reuse the original URI for another read.\n\n"
       instructions/field-values-sample-rule "\n\n"
       "SUPPORTED URI FORMS:\n"
       (str/join "\n" (for [[_kind templates] (sort-by key uri-templates)
                            uri templates]
                        (str "- " uri)))
       "\n\nALIASES (the same trailing segments are accepted):\n"
       (str/join "\n" (for [[kind aliases] (sort-by key uri-aspect-aliases)
                            [alias canonical] (sort-by key aliases)]
                        (str "- metabase://" kind "/{id}/" alias " is an alias for /" canonical)))
       "\n\nREADING TIPS:\n"
       "- Read a URI that you already have instead of searching again for the same thing.\n"
       "- Collections never appear in search results. Reach one from `metabase://collections`,\n"
       "  `metabase://collections?tree=true` or a parent collection's `/subcollections`.\n"
       "- An empty `/schemas` list means that the database has no schemas visible to you: read its `/tables` instead.\n"
       "- Before you build on a raw table, read its `/derived`: the questions, models and metrics built on it, and\n"
       "  the Python transforms that read it. A `query` transform is never in `/derived`, and its `/sources` gives\n"
       "  only its database: read the transform itself to see which tables its query reads.\n"
       "- A dashboard's `/items` lists its cards, headings, text cards, link cards and action buttons in layout\n"
       "  order, each with its `dashcard_id`, position and size. On a dashboard with tabs it also lists every tab.\n"
       "- `truncated=\"false\"` means only that no page comes after this one. A list with `pages=\"1\"` is\n"
       "  complete. On the last of several pages, you have the whole list only if you also read the earlier\n"
       "  pages. If you did not, read the list again without its `page` parameter and follow its\n"
       "  `next-page-uri`. Before you say that something is missing, do this or narrow the request."
       "\n\nDocuments return a name and an indexed outline of top-level blocks."
       " The indices are valid\n"
       "`position` values for `save_entity` document destinations.\n\n"
       "Chart and query IDs come from this conversation's state. Chart URIs return the chart type\n"
       "and its query; query URIs return a query from this conversation."))

(def ^:private tool-description
  "What the model is told `read_resource` is.

  A value rather than a docstring: the batched form has to add its own per-call limits to it, and a
  docstring cannot be computed."
  (description))

(def ^:private batch-note
  "What the batched form adds to [[tool-description]]: the limits that exist only because one call
  can carry several URIs."
  (str "\n\n"
       "Up to " max-concurrent-uris " URIs may be requested in one call.\n"
       "List responses are capped\n"
       "at " page-size " items per page; when a list is truncated its structured output carries a\n"
       "ready-to-fetch `next-page-uri` — request that rather than building a `page=N` query param\n"
       "by hand. The response also includes `page` (current, 1-indexed) and `pages` (total)."))

(def ^:private max-identical-reads
  "How many reads of one thing in a row may return the same output in one turn."
  2)

(defn- count-identical-read!
  "Record in `memory-atom` that a read of `read-key` returned `output`. Return how many reads of `read-key` in a
  row, this one included, returned it."
  [memory-atom read-key output]
  ;; The turn's memory is reset at the start of each turn, so the count is per turn. Keep a hash, not
  ;; the output: outputs can be large.
  (let [output-hash (hash output)]
    (-> (swap! memory-atom update-in [::reads read-key]
               (fn [{previous-hash :hash n :count}]
                 {:hash  output-hash
                  :count (if (= previous-hash output-hash) (inc n) 1)}))
        (get-in [::reads read-key :count]))))

(defn repeated-read?
  "Record that a read of `read-key` returned `output`, and return true when the reads of `read-key` in this turn
  returned that same output too many times in a row. `read-key` is a URI, or any value that identifies what another
  tool read. Without `memory-atom` (no conversation), nothing is counted."
  [memory-atom read-key output]
  (boolean (and memory-atom
                (< max-identical-reads (count-identical-read! memory-atom read-key output)))))

(defrecord ReadResourceTool []
  tools/Tool
  (declaration [_]
    {:name        "read_resource"
     :description tool-description
     :scope       scope/agent-resource-read
     :args        [:map {:closed true} [:uri uri-arg]]})

  (handle [_ {:keys [uri]} {:keys [memory-atom]}]
    (let [structured (:structured-output (dispatch uri))]
      (when-not structured
        ;; Table, card, metric, measure and segment helpers return failures as text.
        (recoverable.common/not-found! (uri-entity (:segments (parse-uri uri)))))
      (let [output (format-content structured)]
        ;; Models can read one URI again and again in a turn until they run out of steps. A URI whose
        ;; content changed, for example a document after a save, is never refused.
        (when (repeated-read? memory-atom uri output)
          (already-read! {:uri uri}))
        {:output            output
         :structured-output structured})))

  tools/BatchedTool
  (batched-declaration [_ declared]
    (assoc declared
           :description (str (:description declared) batch-note)
           ;; A sequence of plain strings, not of `{:uri …}` maps: that is the shape the model has
           ;; been offered all along, and a mechanical derivation from the single form is not worth
           ;; invalidating every eval and prompt that uses it. The item schema is shared, so only
           ;; the container differs.
           :args [:map {:closed true}
                  [:uris [:sequential {:min 1
                                       :max max-concurrent-uris
                                       :description (str "A non-empty array of at most " max-concurrent-uris
                                                         " URIs, each at most " max-uri-length " characters. "
                                                         "Request fewer URIs or shorten them to fit these limits.")
                                       :error/message (str "must be a non-empty array of at most "
                                                           max-concurrent-uris " URIs. Request fewer URIs per call")}
                          uri-arg]]]))

  (batched-args [_ {:keys [uris]}]
    ;; The reads run sequentially. Each URI resolves a different kind through a different presenter,
    ;; so there is no shared query to issue up front — what they do share is the permission cache,
    ;; which `tools/call` holds across the whole call. `pmap` over the fetches is worth measuring,
    ;; but it needs the request bindings carried onto the threads.
    (mapv (fn [uri] {:uri (str/replace uri "&amp;" "&")}) uris))

  (compose [_ entries _ctx]
    ;; Every entry is wrapped here rather than in `handle`, which is what puts a failed URI inside
    ;; its own `<resource uri=…>` instead of leaving its text loose in the envelope. A call that
    ;; asked for five URIs and lost one still says which one.
    (let [labels (into []
                       (comp (remove :failed?)
                             (keep (fn [{:keys [item structured-output]}]
                                     (uri-label (:uri item) structured-output)))
                             (distinct))
                       entries)
          error-length (quot max-batch-error-length (max 1 (count (filter :failed? entries))))]
      (cond-> {:output (str "<resources>\n"
                            (str/join "\n"
                                      (for [{:keys [item output failed?]} (with-linked-fields-listed-once entries)]
                                        (resource-element (:uri item)
                                                          (if failed?
                                                            (str "**Error:** " (text-preview output error-length count))
                                                            output))))
                            "\n</resources>")}
        (some :structured-output entries)
        (assoc :structured-output (mapv :structured-output entries))

        ;; The title describes the call, so only the thing that knows what the call covered can
        ;; build it. Take `BatchedTool` away and the single form keeps working but stops emitting
        ;; one, and the client falls back to its own label.
        (seq labels)
        ;; just the object (the entities/aspects) — the client wraps it in the verb
        ;; + tense ("Reading …" while active, "Read …" once settled)
        (assoc :data-parts [(streaming/tool-title-part (str/join ", " labels))])))))

(def read-resource-tool
  "`read_resource`: one URI through [[tools/handle]], several through [[tools/run-batched]]."
  (->ReadResourceTool))

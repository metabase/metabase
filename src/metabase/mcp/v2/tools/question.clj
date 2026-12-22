(ns metabase.mcp.v2.tools.question
  "The v2 MCP `question` write tool: resolves one of three query sources — `query_handle`
   (a handle from an execute tool), inline `query` (MBQL 5), or `native` (raw SQL) — into a
   `dataset_query` map, then mirrors REST `POST /api/card/`'s pre-checks to create a saved
   question."
  (:require
   [clojure.string :as str]
   [medley.core :as m]
   [metabase.api.common :as api]
   [metabase.channel.urls :as channel.urls]
   [metabase.collections.models.collection :as collection]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.mcp.db :as mcp.db]
   [metabase.mcp.scope :as mcp.scope]
   [metabase.mcp.v2.common :as common]
   [metabase.mcp.v2.message :as message]
   [metabase.mcp.v2.queries :as v2.queries]
   [metabase.mcp.v2.registry :as registry]
   [metabase.mcp.v2.resolve :as v2.resolve]
   [metabase.mcp.v2.skills :as skills]
   [metabase.mcp.v2.write :as v2.write]
   [metabase.metabot.scope :as metabot.scope]
   [metabase.metabot.toolkit.native-sql :as native-sql]
   [metabase.queries.core :as queries]
   [metabase.queries.models.card :as queries.card]
   [metabase.queries.schema :as queries.schema]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.humanize :as mu.humanize]
   [metabase.util.malli.registry :as mr]
   [metabase.util.match :as match]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(def ^:private tag-type->kw
  {"text" :text "number" :number "date" :date "boolean" :boolean
   "dimension" :dimension "temporal-unit" :temporal-unit})

(defn- tag-field-id
  "The field the tag binds: `field_id` (the write dialect) or the read-shape `field-id` `get_content` emits."
  [tag]
  (or (:field_id tag) (:field-id tag)))

(defn- ->lib-template-tag
  "Map the tool's tag shape onto `existing-tag` (the lib-extracted template-tag map, which
   already carries `:id`/`:name`/`:display-name`). `dimension` and `temporal-unit` tags
   additionally carry a field (`field_id` — a numeric field id, resolved here.
   Numeric only: `metabase_field.entity_id` was dropped by migration and `:model/Field` is not in
   the eid-translation map, so an entity_id here could only ever fail); `dimension` tags also carry a widget type (`widget_type`). Alongside the
   underscore write dialect, the kebab-case read shape `get_content` emits (`display-name`,
   `widget-type`, `field-id`) is accepted, so a read-modify-write round-trip needs no
   translation."
  [existing-tag {tag-type :type :keys [display_name widget_type required default] :as tag}]
  (let [t            (or (tag-type->kw tag-type)
                         (common/throw-teaching-error
                          (message/msg [(str "Invalid template tag type %s — use \"text\", \"number\", "
                                             "\"date\", \"boolean\", \"dimension\", or \"temporal-unit\".")
                                        "%s"]
                                       tag-type skills/template-tag-contract)))
        display-name (or display_name (:display-name tag))
        widget-type  (or widget_type (:widget-type tag))
        field-ref?   (contains? #{:dimension :temporal-unit} t)
        field-id     (when field-ref? (tag-field-id tag))]
    (when (and (= t :dimension) (str/blank? widget-type))
      (common/throw-teaching-error
       (message/msg [(str "A dimension template tag requires a widget_type, e.g. "
                          "\"string/=\", \"number/=\", or \"date/all-options\".")
                     "%s"]
                    skills/template-tag-contract)))
    (when (and field-ref? (nil? field-id))
      (common/throw-teaching-error
       (message/msg ["A %s template tag requires a field_id — the numeric id of the column it binds."
                     "%s"]
                    (name t) skills/template-tag-contract)))
    (cond-> (assoc existing-tag :type t)
      display-name (assoc :display-name display-name)
      (some? required) (assoc :required (boolean required))
      (some? default) (assoc :default default)
      field-ref? (assoc :field-id (v2.resolve/resolve-id-or-404 :model/Field field-id))
      (and (= t :dimension) widget-type) (assoc :widget-type (keyword widget-type)))))

(def ^:private reference-tag-types
  "Tag types that reference server-side SQL text — `{{snippet: …}}`, `{{#42}}` card refs, and
   source-table tags. They carry no caller-configurable value, but `get_content` emits them
   alongside the value tags, so a verbatim round-trip must accept them; entries of these types
   are skipped. On create the auto-extracted tag stands; on an update that keeps the database, a
   snippet reference the card already has keeps its stored snippet."
  #{"snippet" "card" "table"})

(defn- apply-template-tags
  "Apply caller-supplied settings to the template tags of a native query in SQL order.
   Throw a teaching error if any supplied name does not appear in the SQL."
  [query template_tags]
  (if (empty? template_tags)
    query
    (let [extracted   (lib/template-tags query)
          tag-names   (into #{} (map :name) extracted)
          settings    (update-keys template_tags name)]
      (doseq [tag-name (keys settings)]
        (when-not (contains? tag-names tag-name)
          (common/throw-teaching-error
           (message/msg ["Template tag %s does not appear in the SQL — add %s to the query or drop the tag."]
                        tag-name (str "{{" tag-name "}}")))))
      (lib/with-template-tags
        query
        (mapv (fn [{tag-name :name :as tag}]
                (let [tag-settings (get settings tag-name)]
                  (if (and tag-settings (not (contains? reference-tag-types (:type tag-settings))))
                    (->lib-template-tag tag tag-settings)
                    tag)))
              extracted)))))

(defn- ensure-pmbql-type
  "Fill in the MBQL 5 `:lib/type` discriminators a hand-written JSON `query` can't be expected to
   supply: `:mbql/query` at the top level (unless the query is already legacy MBQL 4, carrying
   `:type`), and `:mbql.stage/native` or `:mbql.stage/mbql` on each stage. A query that already
   carries `:lib/type` throughout — e.g. one round-tripped through a lib helper — passes through
   unchanged."
  [query]
  (cond-> query
    (not (or (:lib/type query) (:type query)))
    (assoc :lib/type :mbql/query)

    (:stages query)
    (update :stages
            (fn [stages]
              (mapv #(cond-> % (not (:lib/type %))
                             (assoc :lib/type (if (:native %) :mbql.stage/native :mbql.stage/mbql)))
                    stages)))))

(defn- check-native-source-gates!
  "Throw unless the current user and `token-scopes` may store a native question: the user's groups must allow
   `execute_sql`, the scopes must match `agent:sql:run`, and the `mcp-execute-sql-enabled` kill switch must be on."
  [token-scopes]
  ;; `execute_sql`'s own three gates. A stored native card is raw SQL a later `run_saved_question` executes, so
  ;; accepting one under `question_write`'s policy and the content write scope alone would rebuild `execute_sql` for
  ;; a user an admin denied it, or without its scope or its kill switch. Every source that can resolve to native
  ;; passes these, `query_handle` included: holding a handle is not proof that this credential passed the gates
  ;; (a handle resolves on `core_session.user_id`, so any credential of that user can spend one minted by another).
  (registry/check-tool-allowed! "execute_sql" (message/raw "Saving a native (SQL) query"))
  (when-not (mcp.scope/matches? token-scopes metabot.scope/agent-sql-run)
    (common/throw-insufficient-scope!
     (message/msg [(str "Saving a native (SQL) query requires the %s scope — "
                        "this token can write content but not author raw SQL.")]
                  (message/raw metabot.scope/agent-sql-run))
     metabot.scope/agent-sql-run))
  (v2.queries/check-execute-sql-enabled! (message/raw "Saving a native (SQL) query")))

(defn- needs-by-name-field-types?
  "Whether a structured MBQL 5 query contains a by-name field reference without a base type."
  [query]
  (and (not (:type query))
       (not (native-sql/native-query? query))
       (match/match-one (:stages query)
         [(_tag :guard #{:field "field"})
          (opts :guard (and (map? opts)
                            (not (contains? (lib.schema.common/normalize-map opts) :base-type))))
          #'string?] true)))

(defn- can-show-repair-details?
  "Whether the token and group policy allow the caller to use `execute_query`."
  [token-scopes]
  (and (mcp.scope/matches? token-scopes metabot.scope/agent-query-run)
       (nil? (registry/tool-denial "execute_query" (message/raw "Showing query repair details")))))

(defn- repair-inline-query
  "Return the repaired query in the input database.
   Include repair details in teaching errors only for callers who can use `execute_query`."
  [query token-scopes]
  (let [repaired (try
                   (get-in (v2.queries/execute-representations-query query) [:structured-output :query])
                   (catch clojure.lang.ExceptionInfo e
                     ;; execute_query uses the same pipeline, including diagnostics about indirect sources.
                     (if (and (:agent-error? (ex-data e))
                              (not (can-show-repair-details? token-scopes)))
                       (common/throw-teaching-error
                        (message/msg ["Could not resolve the inline query. Check its column names and types."])
                        {::common/error-category :invalid-query})
                       (throw e))))]
    (when-not (= (:database query) (:database repaired))
      (common/throw-teaching-error
       (message/msg ["The inline query's database must match the first stage's source."])
       {::common/error-category :invalid-query}))
    repaired))

(defn- resolve-inline-query
  "Return normalized, schema-valid MBQL 5 for an inline query.
   Throw a teaching error for invalid input."
  [query token-scopes]
  ;; `ensure-pmbql-type` can only fill in stages that are maps.
  (when-let [stages (:stages query)]
    (when-not (and (sequential? stages) (every? map? stages))
      (common/throw-teaching-error
       (message/msg ["Invalid inline query. `stages` must be an array of objects."])
       {::common/error-category :invalid-query})))
  (let [typed    (ensure-pmbql-type query)
        ;; Skip agent repairs for stored definitions so they round-trip without rewrites.
        resolved (if (needs-by-name-field-types? typed)
                   (repair-inline-query typed token-scopes)
                   (try
                     (lib-be/normalize-query nil typed {:strict? true})
                     (catch clojure.lang.ExceptionInfo e
                       (common/throw-teaching-error
                        (if-let [text (common/exception-message e)]
                          (message/msg ["Invalid inline query. %s"] text)
                          (message/msg ["Invalid inline query."]))
                        {::common/error-category :invalid-query}))))]
    (when-let [error (mr/explain :metabase.lib.schema/query resolved)]
      (common/throw-teaching-error
       (message/msg ["Invalid inline query. %s"]
                    (common/ellipsize (common/mu-humanize-detail (mu.humanize/humanize error)) 500))
       {::common/error-category :invalid-query}))
    resolved))

(defn- native-query-on-database?
  "Whether `stored-query` is a native-only query on `database-id`. An SQL update of such a card keeps its stored
   tag settings and snippet references."
  [stored-query database-id]
  (and stored-query
       (lib/native-only-query? stored-query)
       (= database-id (lib/database-id stored-query))))

(defn- sql-template-tag-defaults
  "Extract SQL defaults using the snippet IDs in the supplied references."
  [query references]
  (let [mp          (lib-be/application-database-metadata-provider (lib/database-id query))
        snippet-ids (into {}
                          (keep (fn [[tag-name {:keys [snippet-id]}]]
                                  (when snippet-id [tag-name snippet-id])))
                          references)]
    (lib/extract-template-tags mp (lib/raw-native-query query) nil snippet-ids)))

(defn- tags-for-retained-snippets
  "Re-extract tags when the saved snippet reference differs from the one resolved by the incoming SQL."
  [query stored configured]
  (let [incoming (lib/template-tags query)
        retained (into {}
                       (filter (fn [[tag-name tag]]
                                 (and (:snippet-id tag) (not (contains? configured tag-name)))))
                       stored)]
    (if (some (fn [{tag-name :name, tag-type :type, :keys [snippet-id]}]
                (when (= tag-type :snippet)
                  (when-let [stored-id (:snippet-id (get retained tag-name))]
                    (not= snippet-id stored-id))))
              incoming)
      (let [incoming-by-name (u/index-by :name incoming)
            configured-tags  (select-keys incoming-by-name configured)]
        (mapv (fn [tag] (get configured-tags (:name tag) tag))
              (sql-template-tag-defaults query (merge incoming-by-name retained))))
      incoming)))

(defn- resolve-query-source
  "Resolve exactly one query source to a `dataset_query` map. `query_handle` re-runs the
   save-path guards (native allowed); `query` is inline MBQL 5; `native` is built from raw SQL
   once `token-scopes` clears [[check-native-source-gates!]]. For a native update, resolve retained
   snippets from `stored-query` before applying the caller's tag settings.

   Every branch returns genuine normalized MBQL 5: the save path feeds `dataset_query` into
   strictly schema-checked functions (`queries/check-allowed-to-create-card!` and friends), so
   the JSON-shaped maps a handle or inline source yields — keyword *values* flattened to strings
   by the JSON round-trip — must be restored first."
  [{:keys [query_handle query native]} session-id token-scopes & [stored-query]]
  (let [sources (cond-> []
                  query_handle (conj :query_handle)
                  query        (conj :query)
                  native       (conj :native))]
    (when-not (= 1 (count sources))
      (common/throw-teaching-error
       (message/msg [(str "Pass exactly one query source: \"query_handle\" (a handle from an execute "
                          "tool), \"query\" (an inline query), or \"native\" ({database_id, sql}).")])))
    (cond
      query_handle
      (let [resolved (lib-be/normalize-query
                      nil
                      (:query (v2.queries/resolve-query-handle-for-save! session-id api/*current-user-id* query_handle))
                      {:strict? true})]
        (when (native-sql/native-query? resolved)
          (check-native-source-gates! token-scopes))
        resolved)

      query
      (let [resolved (resolve-inline-query query token-scopes)]
        ;; `native` on the source arg is not the same thing as native in the resolved query: an inline
        ;; `query` can carry a native stage (`ensure-pmbql-type` stamps `:mbql.stage/native` on any stage
        ;; with `:native`), and that stored card is raw SQL a later run_saved_question executes. Gate on
        ;; the resolved query's shape, whole-tree (nested native too), so the `query` source can't be a
        ;; back door around the scope + kill switch the `native` source enforces.
        (when (native-sql/native-query? resolved)
          (check-native-source-gates! token-scopes))
        resolved)

      native
      (do
        (check-native-source-gates! token-scopes)
        (let [{:keys [database_id sql template_tags]} native
              mp    (lib-be/application-database-metadata-provider database_id)
              query (lib/native-query mp sql)
              query (if (native-query-on-database? stored-query database_id)
                      (let [stored (u/index-by :name (lib/template-tags stored-query))
                            tags   (tags-for-retained-snippets query stored #{})]
                        (lib/update-query-stage query 0 #(assoc % :template-tags tags)))
                      query)]
          (apply-template-tags query template_tags))))))

;;; ------------------------------------------------------ Create --------------------------------------------------

(defn- collection-path
  "Permission-filtered location breadcrumb of `collection-id`, e.g. \"Our analytics / Marketing
   / Q3\". Ancestors the caller can't read are omitted, matching the app breadcrumb. A `nil`
   `collection-id` is the root collection (\"Our analytics\"), not a personal collection."
  [collection-id]
  (if-not collection-id
    (:name (collection/root-collection-with-ui-details nil))
    (let [coll      (mcp.db/select-one-by-id [:model/Collection :id :name :location :personal_owner_id
                                              :namespace :archived_directly]
                                             collection-id)
          ancestors (cond->> (:effective_ancestors (t2/hydrate coll :effective_ancestors))
                      (collection/is-personal-collection-or-descendant-of-one? coll)
                      (remove #(= "root" (:id %))))
          chain     (collection/personal-collections-with-ui-details (conj (vec ancestors) coll))]
      (str/join " / " (map :name chain)))))

(defn- card-response
  "The card fields the create and update responses share. `visualization_settings` is
   echoed as stored — a write that names it is otherwise unverifiable without a second read, and an
   update that leaves it alone still reports what the chart is drawing from."
  [card]
  {:id                     (:id card)
   :name                   (:name card)
   :display                (name (:display card))
   :collection_id          (:collection_id card)
   :collection_path        (collection-path (:collection_id card))
   :description            (:description card)
   :visualization_settings (or (:visualization_settings card) {})})

(def ^:private visibility-type-strs
  "String form of `::lib.schema.metadata/column.visibility-type`'s enum — the args schema and the
   value check below both need the string set the caller writes."
  #{"normal" "details-only" "hidden" "sensitive" "retired"})

(defn- check-semantic-type!
  "`semantic_type` names a keyword in the open `type/…` hierarchy (`type/Currency`,
   `type/PK`, …) — too large to enumerate in the args schema — so validate it here instead
   of letting an unrecognized value fail deep in the insert as a sanitized internal error."
  [semantic_type]
  (let [k (keyword semantic_type)]
    ;; `type/PK` and `type/FK` are relation types, not semantic ones, but the column schema accepts
    ;; either under `semantic_type` and the tool's own examples name them.
    (when-not (or (isa? k :Semantic/*) (isa? k :Relation/*))
      (common/throw-teaching-error
       (message/msg [(str "Invalid semantic_type %s — pass a type in the \"type/…\" "
                          "namespace, e.g. \"type/Currency\" or \"type/PK\".")]
                    semantic_type)))
    k))

(defn- apply-column-override
  "Apply one caller-supplied override map onto `col`. A key's presence (even with an explicit
   `null`, which — unlike top-level args — survives the registry's nil-stripping on nested
   values) sets or clears that property; an absent key leaves `col`'s existing value alone."
  [col {:keys [display_name description semantic_type visibility_type] :as override}]
  (cond-> col
    (contains? override :display_name)    (assoc :display_name display_name)
    (contains? override :description)     (assoc :description description)
    (contains? override :semantic_type)   (assoc :semantic_type (some-> semantic_type check-semantic-type!))
    (contains? override :visibility_type) (assoc :visibility_type (some-> visibility_type keyword))))

(defn- merge-column-metadata
  "Overlay caller-supplied `column_metadata` overrides onto `computed-columns` (the query's
   real, inferred result metadata), matching by `:name`. Only the override keys
   (display_name, description, semantic_type, visibility_type) are changed on a matched
   column — base_type, id, field_ref, fingerprints, and every non-annotated column pass
   through untouched. Every `column_metadata` name must match a computed column, or a
   teaching error names the offending one."
  [computed-columns column_metadata]
  (let [by-name (u/index-by :name computed-columns)]
    (doseq [{col-name :name} column_metadata]
      (when-not (contains? by-name col-name)
        (common/throw-teaching-error
         (message/msg [(str "Column %s is not in the query results — column_metadata "
                            "names must match the query's output columns.")]
                      col-name))))
    (let [overrides (u/index-by :name column_metadata)]
      (mapv (fn [col]
              (if-let [override (get overrides (:name col))]
                (apply-column-override col override)
                col))
            computed-columns))))

(defn- resolve-result-metadata
  "Compute `dataset-query`'s real column metadata — folding in `card`'s already-stored model
   overrides (so a partial update keeps annotations on columns the caller didn't resend) — then
   overlay the caller's `column_metadata` overrides by name. `card` carries `:type` and any existing
   `:result_metadata`; for create it's just the pending `{:type ...}`. Throws a teaching error for a
   native query (no inferable columns) or an unknown column name."
  [dataset-query card column_metadata]
  (let [computed-columns (queries/infer-metadata-with-model-overrides dataset-query card)]
    (when (empty? computed-columns)
      ;; infer-metadata swallows preprocess errors and returns nothing, so distinguish the two ways
      ;; to get here: a native query (columns genuinely can't be inferred) vs. an MBQL query that
      ;; failed to analyze (a real problem the caller should hear about, not a "native" red herring).
      (if (lib/native-only-query? dataset-query)
        (common/throw-teaching-error
         (message/msg [(str "column_metadata isn't supported for models built from a native (SQL) query "
                            "— Metabase can't determine column types without running the SQL. Omit "
                            "column_metadata; you can annotate the model's columns after it's created.")]))
        (common/throw-teaching-error
         (message/msg [(str "Couldn't determine the query's result columns, so column_metadata "
                            "can't be applied — check that the query is valid and returns columns.")]))))
    (merge-column-metadata computed-columns column_metadata)))

(defn- check-dashboard-collection-exclusive!
  "`dashboard_id` and `collection_id` are mutually exclusive — a dashboard question's collection
   is the dashboard's collection, not a caller-chosen one."
  [dashboard_id args]
  (when (and dashboard_id (contains? args :collection_id))
    (common/throw-teaching-error
     (message/msg [(str "Pass either collection_id or dashboard_id, not both — a "
                        "dashboard question's collection is the dashboard's collection.")]))))

(defn- resolve-dashboard!
  "Resolve `dashboard_id` to `{:dashboard-id id :collection-id (its collection_id)}`, or nil when
   `dashboard_id` is absent. Read-checked, so a dashboard that doesn't exist and one the caller
   can't read are the same not-found — answering the second with the later write check's 403 would
   make the argument an existence oracle for every dashboard on the instance. The write check still
   decides whether a card may actually be saved into it."
  [dashboard_id]
  (when dashboard_id
    (let [dashboard (v2.resolve/resolve-and-read :model/Dashboard dashboard_id)]
      {:dashboard-id (:id dashboard) :collection-id (:collection_id dashboard)})))

(defn- create!
  "Run the shared REST create check stack ([[metabase.queries.core/check-allowed-to-create-card!]])
   on the resolved query and target collection, then save a `question` (or `model`) card. Returns
   the create response: [[card-response]] plus the saved card's `:url`."
  [{:keys [name description display visualization_settings cache_ttl collection_position
           card_type column_metadata dashboard_id] :as args}
   session-id token-scopes]
  (check-dashboard-collection-exclusive! dashboard_id args)
  (let [dataset-query (resolve-query-source args session-id token-scopes)
        dashboard     (resolve-dashboard! dashboard_id)
        dashboard-id  (:dashboard-id dashboard)
        collection-id (if dashboard
                        (:collection-id dashboard)
                        (v2.resolve/resolve-collection-id-or-personal (:collection_id args)))]
    (queries/check-allowed-to-create-card! {:dataset_query          dataset-query
                                            :collection_id          collection-id
                                            :display                (keyword (or display "table"))
                                            :visualization_settings (or visualization_settings {})}
                                           (keyword (or card_type "question")))
    (let [result-metadata (when (seq column_metadata)
                            (resolve-result-metadata dataset-query
                                                     {:type (keyword (or card_type "question"))}
                                                     column_metadata))
          row  (cond-> (u/remove-nils
                        {:name                   name
                         :type                   (keyword (or card_type "question"))
                         :dataset_query          dataset-query
                         :display                (keyword (or display "table"))
                         :description            description
                         :collection_id          collection-id
                         :collection_position    collection_position
                         :cache_ttl              cache_ttl
                         :visualization_settings (or visualization_settings {})
                         :creator_id             api/*current-user-id*})
                 result-metadata (assoc :result_metadata result-metadata)
                 dashboard-id    (assoc :dashboard_id dashboard-id))
          _    (queries/check-new-dashboard-questions-timeline-permissions [row])
          card (t2/with-transaction [_conn]
                 (collection/maybe-reconcile-collection-position! (select-keys row [:collection_id :collection_position]))
                 (let [[created] (queries.card/create-cards! [row])]
                   (queries.card/place-new-dashboard-questions! [created] [row])
                   created))]
      (assoc (card-response card)
             :url (common/frontend-url (channel.urls/card-path (:id card)))))))

(defn- update-card-response
  "The update response: [[card-response]] plus `:archived`."
  [card]
  (assoc (card-response card) :archived (boolean (:archived card))))

(defn- check-is-question!
  "Refuse to write a question's contract onto a metric, so a caller can't retype a card by
   addressing it with the wrong tool. Questions and models both pass — this tool owns both, and
   converting between them stays a legitimate update."
  [card]
  (when-not (contains? #{:question :model} (:type card))
    (common/throw-teaching-error
     (message/msg ["Card %d has type %s, not question or model — use metric_write to update it."]
                  (:id card) (name (:type card))))))

(defn- force-restore-on-dashboard-move
  "Mirrors REST's `update-card!` guard: when `card-updates` moves the card into a dashboard
   (`:dashboard_id` changing to non-nil), a caller-requested `archived true` in the same patch is
   refused — archiving and moving-into-a-dashboard are separate operations — and an already
   `archived` card being moved is force-restored (`archived false`, `archived_directly false`).
   Without this, a trashed card can be re-parented under a dashboard while `archived` (and
   `archived_directly`) stay true,
   since the model layer's `apply-dashboard-question-updates` re-derives `:collection_id` from
   the dashboard whenever `:dashboard_id` is present, independent of `:archived`."
  [card-before card-updates]
  (cond-> card-updates
    (and (api/column-will-change? (:dashboard_id card-before) (get card-updates :dashboard_id ::api/not-provided))
         (:dashboard_id card-updates))
    (as-> updates
          (do
            (when (:archived updates)
              (common/throw-teaching-error
               (message/msg [(str "Can't move a card into a dashboard while also archiving "
                                  "it — archive and move are separate operations.")])))
            (assoc updates :archived false :archived_directly false)))))

;; Possessive repeats keep quoted tokens from recursing through long literals.
;; An unclosed dollar quote runs to the end of the SQL: a scan that failed at each of many distinct unclosed tags
;; would take time quadratic in the SQL length.
(def ^:private sql-comments-and-quoted-text
  #"(?sx)
    (--[^\r\n]*|/\*.*?(?:\*/|$))
    | (?<![\w$])(?i:e)'(?:''|\\.|[^'\\]++)*+'
    | '(?:''|[^']++)*+'
    | \"(?:\"\"|[^\"]++)*+\"
    | `(?:``|[^`]++)*+`
    | (?<![\w$])(\$(?:[A-Za-z_]\w*)?\$).*?(?:\2|\z)")

(def ^:private template-tag-use-pattern
  #"\{\{\s*([A-Za-z0-9_.]+)\s*\}\}")

(def ^:private quoted-placeholder-pattern
  "A quoted token that holds only a placeholder, with optional `%` wildcards, such as `'{{d}}'` or `'%{{d}}%'`."
  (re-pattern (str "(?s)(?i:e)?(['\"`])%?" template-tag-use-pattern "%?\\1")))

;; A placeholder with a comparison operator before or after it. Before it, `>` after `-` or `=` is part of `->` or
;; `=>`, which take an expression. After it, `IS` stays allowed: `{{d}} IS TRUE` is a valid condition.
(def ^:private field-filter-comparison-pattern
  (re-pattern (str "(?ix)"
                   "(?:[=<] | (?<![-=])> | \\bin\\s*\\( | \\b(?:i?like|between)\\b)\\s*(?:\\(\\s*)*+"
                   template-tag-use-pattern
                   " | "
                   template-tag-use-pattern
                   ;; A lookahead, so that the operator can still match before a later placeholder. It does not skip
                   ;; closing parentheses, which can end a subquery whose result the operator compares.
                   "(?=\\s*(?:[=<>!] | \\b(?:not\\s+)?(?:in|i?like|between)\\b))"
                   " | "
                   ;; Parentheses that wrap only the placeholder, as in `({{d}}) <= total`, end no subquery.
                   "\\(\\s*(?:\\(\\s*)*+"
                   template-tag-use-pattern
                   "(?:\\s*\\))++"
                   "(?=\\s*(?:[=<>!] | \\b(?:not\\s+)?(?:in|i?like|between)\\b))")))

(defn- retained-tag-in
  "Return the first name in retained captured by pattern in the SQL."
  [pattern sql retained]
  (some (fn [[_ & tag-names]] (some retained tag-names)) (re-seq pattern sql)))

(mu/defn- invalid-field-filter-use :- [:maybe [:map
                                               [:type [:enum :quoted :comparison]]
                                               [:tag-name :string]]]
  "Return an invalid use of a name in `retained` as a map with :type and :tag-name, or nil.
   A quoted use wins over a comparison use, wherever each one is in the SQL.
   The type is :quoted for a quoted token that holds only the placeholder, or :comparison for a placeholder right
   before or after a comparison operator once comments and quoted text are blanked.
   The checks catch common misuses and are not a validator: SQL that the lexer misreads can hide an invalid use,
   and a quoted placeholder with other text around it is not checked."
  [sql      :- :string
   retained :- [:set :string]]
  (when (seq retained)
    ;; Native parameter substitution still expands placeholders inside quoted text.
    (if-let [tag-name (some (fn [[token sql-comment]]
                              (when-not sql-comment
                                (when-let [[_ _ tag-name] (re-matches quoted-placeholder-pattern token)]
                                  (retained tag-name))))
                            (re-seq sql-comments-and-quoted-text sql))]
      {:type :quoted, :tag-name tag-name}
      (let [sql (str/replace sql sql-comments-and-quoted-text
                             (fn [[_ sql-comment]] (if sql-comment " " "''")))]
        (when-let [tag-name (retained-tag-in field-filter-comparison-pattern sql retained)]
          {:type :comparison, :tag-name tag-name})))))

(defn- field-filter-use-error
  "Return a teaching message for an invalid SQL placement of a retained field filter."
  [{use-type :type, :keys [tag-name]}]
  ;; Raw, because a quoted placeholder in the hint would fail this same check. The tag-name pattern limits the name
  ;; to `[A-Za-z0-9_.]`.
  (let [placeholder (message/raw (str "{{" tag-name "}}"))]
    (case use-type
      :quoted
      (message/msg ["Template tag %s is a field filter. Place it outside quotes as a condition (WHERE %s)."
                    "%s"]
                   tag-name placeholder skills/template-tag-contract)

      :comparison
      (message/msg [(str "Template tag %s is a field filter and expands to a whole condition. "
                         "Use it as a condition (WHERE %s). To compare a value, pass native.template_tags "
                         "with a raw variable type for that tag.")
                    "%s"]
                   tag-name placeholder skills/template-tag-contract))))

(mu/defn- configured-template-tag-names :- [:set :string]
  "Return names of configured native tags and handle tags that differ from SQL defaults."
  [query  :- :metabase.lib.schema/query
   native :- [:maybe :map]]
  (if native
    (into #{}
          (keep (fn [[tag-name tag]]
                  (when-not (contains? reference-tag-types (:type tag))
                    (name tag-name))))
          (:template_tags native))
    ;; An execute_sql handle can contain the default tags extracted from raw SQL. The tag ID alone
    ;; cannot tell those apart from configured tags because the SQL extractor assigns a fresh ID.
    (let [incoming (lib/template-tags query)
          defaults (u/index-by :name (sql-template-tag-defaults query (u/index-by :name incoming)))]
      (into #{}
            (keep (fn [{tag-name :name :as tag}]
                    (when (not= (dissoc tag :id) (some-> (get defaults tag-name) (dissoc :id)))
                      tag-name)))
            incoming))))

(mu/defn- keep-stored-template-tags :- :metabase.lib.schema/query
  "Merge stored tag settings by exact name and keep the incoming query's tag order.
   Preserve stored IDs and let explicitly configured tags replace the stored settings.
   Throw a teaching error if a retained field filter is quoted or compared as a value."
  [query        :- :metabase.lib.schema/query
   stored-query :- :metabase.lib.schema/query
   native       :- [:maybe :map]]
  (let [configured (configured-template-tag-names query native)
        stored     (u/index-by :name (lib/template-tags stored-query))
        tags       (mapv (fn [{tag-name :name :as tag}]
                           (let [{stored-id :id :as stored-tag} (get stored tag-name)]
                             (if (and stored-tag (not (contains? configured tag-name)))
                               ;; Extraction replaces the ID of a deleted snippet with the snippet of the same name.
                               (m/assoc-some stored-tag :snippet-id (:snippet-id tag))
                               (cond-> tag stored-id (assoc :id stored-id)))))
                         (tags-for-retained-snippets query stored configured))
        retained   (into #{}
                         (comp (filter #(= :dimension (:type %)))
                               (map :name)
                               (remove configured))
                         tags)]
    (when-let [invalid-use (invalid-field-filter-use (lib/raw-native-query query) retained)]
      (common/throw-teaching-error (field-filter-use-error invalid-use)))
    (lib/update-query-stage query 0 #(assoc % :template-tags tags))))

(defn- update!
  "Write-check the existing card, patch only the caller-supplied fields (archiving/restoring via
   `archived`; moving into a dashboard via `dashboard_id`, which forces the card's collection to
   the dashboard's — the model layer enforces the dashboard-question move rules), then run the
   shared REST update check stack ([[metabase.queries.core/check-allowed-to-update-card!]] plus the
   metric validity guard) before persisting. Returns [[update-card-response]].

   A native SQL update of a native-only card on the same database keeps the stored settings of each
   tag the caller does not configure; see [[keep-stored-template-tags]].

   Moving a card OUT of a dashboard isn't expressible here: a `nil` `dashboard_id` is
   indistinguishable from an omitted one once JSON-RPC args are stripped of nulls."
  [id {:keys [name description display visualization_settings cache_ttl collection_position
              card_type archived column_metadata dashboard_id] :as args}
   session-id token-scopes]
  (check-dashboard-collection-exclusive! dashboard_id args)
  (let [card-before  (v2.resolve/resolve-and-read-with
                      :model/Card id
                      ;; Hydrated like PUT /api/card/:id hydrates it: `update-card!` un-verifies a
                      ;; verified card whose query changes by reading `:moderation_reviews` off the
                      ;; card-before, and a bare row would leave the Verified badge on a swapped query.
                      (fn [cid] (t2/hydrate (api/write-check :model/Card cid)
                                            [:moderation_reviews :moderator_details])))
        ;; The resolved numeric id, never the raw `id` arg: a 21-char entity_id would build the
        ;; save-cycle graph on a node no dependency matches, and select the readback by a string.
        card-id      (:id card-before)
        _            (check-is-question! card-before)
        dashboard    (resolve-dashboard! dashboard_id)
        dashboard-id (:dashboard-id dashboard)
        new-query    (when (or (:query_handle args) (:query args) (:native args))
                       (resolve-query-source args session-id token-scopes (:dataset_query card-before)))
        new-query    (if (and (or (:native args) (:query_handle args))
                              (lib/native-only-query? new-query)
                              (string? (lib/raw-native-query new-query))
                              (native-query-on-database? (:dataset_query card-before) (lib/database-id new-query)))
                       (keep-stored-template-tags new-query (:dataset_query card-before) (:native args))
                       new-query)
        raw-updates  (cond-> {}
                       (contains? args :name)                   (assoc :name name)
                       (contains? args :description)            (assoc :description description)
                       (contains? args :collection_id)          (assoc :collection_id (v2.resolve/resolve-collection-id (:collection_id args)))
                       dashboard-id                             (assoc :dashboard_id dashboard-id
                                                                       :collection_id (:collection-id dashboard))
                       (contains? args :collection_position)    (assoc :collection_position collection_position)
                       (contains? args :display)                (assoc :display (some-> display keyword))
                       (contains? args :visualization_settings) (assoc :visualization_settings visualization_settings)
                       (contains? args :cache_ttl)              (assoc :cache_ttl cache_ttl)
                       (contains? args :card_type)              (assoc :type (keyword card_type))
                       (contains? args :archived)               (assoc :archived (boolean archived))
                       new-query                                (assoc :dataset_query new-query))
        card-updates (api/updates-without-collection-when-archiving card-before raw-updates)
        card-updates (force-restore-on-dashboard-move card-before card-updates)]
    ;; the type the card will have once written: the patch's when the caller is converting, else the
    ;; stored one. Never the raw request, which is nil whenever `card_type` is omitted.
    (queries/check-card-can-be-saved! (:dataset_query card-updates)
                                      (or (:type card-updates) (:type card-before)))
    (queries/check-allowed-to-update-card! card-before card-updates)
    ;; Result-metadata inference runs the query's preprocess over whatever tables and cards the query
    ;; names, and its teaching errors name the columns it found — so it must come AFTER a permission
    ;; check on that query, or a caller could learn the columns of a table (or another user's card)
    ;; they cannot run, one guessed name at a time. The stack above only checks the query when the
    ;; query itself changes, so a column_metadata-only update needs this check of its own. It also
    ;; covers what `check-update-result-metadata-data-perms` checks on the REST body: the overrides
    ;; only annotate columns the inference produced, so the metadata names no table the query doesn't.
    (when (seq column_metadata)
      (queries/check-allowed-to-run-query! (or new-query (:dataset_query card-before))))
    (let [card-updates (cond-> card-updates
                         (seq column_metadata) (assoc :result_metadata
                                                      (resolve-result-metadata
                                                       (or new-query (:dataset_query card-before))
                                                       card-before
                                                       column_metadata)))]
      (t2/with-transaction [_conn]
        (collection/maybe-reconcile-collection-position!
         (select-keys card-before [:collection_id :collection_position])
         (select-keys card-updates [:collection_id :collection_position]))
        (queries.card/place-updated-dashboard-question! card-before card-updates false)
        (queries.card/update-cards! [(assoc (queries.card/card-changes card-updates) :id (:id card-before))])))
    (update-card-response (mcp.db/select-one-by-id :model/Card card-id))))

(def ^:private question-write-args-schema
  [:map {:closed true}
   [:method
    [:enum {:description (str "\"create\" makes a new question or model (requires `name` and exactly one of "
                              "`query_handle`, `query`, or `native`); \"update\" edits the one named by `id`.")}
     "create" "update"]]
   [:id {:optional true}
    [:maybe [:or
             [:int {:description "Numeric id of the question to update."}]
             [:string {:description "21-character entity_id of the question to update."}]]]]
   [:card_type {:optional true}
    [:maybe [:enum {:description "\"question\" (default) or \"model\"."} "question" "model"]]]
   [:query_handle {:optional true}
    [:maybe [:string {:description (str "A handle returned by execute_query or execute_sql. The "
                                        "preferred query source on create: it saves exactly the query that tool "
                                        "validated.")}]]]
   [:query {:optional true}
    [:maybe [:map {:description (str "An inline query with numeric ids and a top-level database id "
                                     "(learn(\"query-dialect\")). Prefer `query_handle`.")}]]]
   [:native {:optional true}
    [:maybe [:map {:description (str "A native SQL query to save: {database_id, sql, template_tags?}. Requires "
                                     "the agent:sql:run scope, the mcp-execute-sql-enabled setting, and the "
                                     "execute_sql tool enabled for your groups. Call "
                                     "learn(\"native-parameters\") before first passing template_tags.")}
             [:database_id [:or :int :string]]
             [:sql [:string {:min 1}]]
             [:template_tags {:optional true}
              [:maybe [:map-of
                       {:description (str "At most one entry per {{tag}} in the SQL, keyed by tag name; a name "
                                          "absent from the SQL is an error. When an update of a single-stage "
                                          "native card keeps its database, a tag left out keeps its stored "
                                          "settings if the card already has a tag of that name. An entry "
                                          "replaces all of its tag's settings: a resubmitted field filter "
                                          "loses its stored alias and options. The shape get_content returns "
                                          "is accepted back.")}
                       :keyword
                       [:map
                        [:type [:enum {:description (str "\"dimension\" = field filter, a widget bound to a column — "
                                                         "write it bare in SQL (WHERE {{tag}}); \"temporal-unit\" = "
                                                         "time-bucket picker for a datetime column; text/number/date/"
                                                         "boolean = raw variables spliced as literals (you write the "
                                                         "operator: WHERE total > {{tag}}); snippet/card/table "
                                                         "reference entries are accepted and ignored — the SQL text "
                                                         "configures them.")}
                                "text" "number" "date" "boolean" "dimension" "temporal-unit"
                                "snippet" "card" "table"]]
                        [:display_name {:optional true} [:maybe [:string {:description "Widget label."}]]]
                        [:field_id {:optional true}
                         [:maybe [:int {:description (str "Required for dimension/temporal-unit: the bound column, as "
                                                          "a numeric field id. Fields have no entity_id.")}]]]
                        [:widget_type {:optional true}
                         [:maybe [:string {:description (str "Required for dimension: widget/operator matched to the "
                                                             "column's type — e.g. \"string/=\", \"string/contains\", "
                                                             "\"number/between\", \"date/all-options\", \"category\", "
                                                             "\"id\".")}]]]
                        [:required {:optional true} [:maybe :boolean]]
                        [:default {:optional true} [:maybe :any]]]]]]]]]
   [:name {:optional true :description "Question title. Required on create."} [:maybe ::queries.schema/card.name]]
   [:description {:optional true}
    [:maybe [:string {:description "One or two sentences on what the question answers."}]]]
   [:collection_id {:optional true}
    [:maybe [:or
             [:int {:description (str "Numeric id of the collection to save it in. Omit on create for your "
                                      "personal collection. Exclusive with `dashboard_id`.")}]
             [:string {:description "Collection entity_id, or \"root\" for the top-level collection."}]]]]
   [:dashboard_id {:optional true}
    [:maybe [:or
             [:int {:description (str "Numeric id of a dashboard to save the question inside; it inherits that "
                                      "dashboard's collection. On update, moves the card into that dashboard. "
                                      "Exclusive with `collection_id`.")}]
             [:string {:description "21-character entity_id of the dashboard to save the question inside."}]]]]
   [:collection_position {:optional true}
    [:maybe [:int {:description "Pin position within the collection; omit to leave it unpinned."}]]]
   [:display {:optional true}
    [:maybe {:description "Visualization type. learn(\"visualization-settings\") covers the choice."}
     common/card-display-enum]]
   [:visualization_settings {:optional true}
    [:maybe [:map {:description (str "Display settings for the chosen `display`; learn(\"visualization-settings\") "
                                     "lists the keys.")}]]]
   [:cache_ttl {:optional true}
    [:maybe [:int {:description (str "Legacy per-question cache TTL. Stored and echoed back, but no longer "
                                     "read: caching is configured through cache policies in admin settings.")}]]]
   [:archived {:optional true}
    [:maybe [:boolean {:description "Update only: true moves it to the trash, false restores it."}]]]
   [:clear {:optional true}
    [:maybe [:sequential [:enum {:description "Update only: property names to unset (description, collection_position, cache_ttl). Needed because a null cannot say \"clear this\" — strict clients fill every unset property with null, so nulls are stripped at the boundary."}
                          "description" "collection_position" "cache_ttl"]]]]
   [:column_metadata {:optional true}
    [:maybe [:sequential {:description (str "Per-column result metadata to set, matched to the query's result "
                                            "columns by name. Typically used with card_type \"model\".")}
             [:map
              [:name [:string {:min 1}]]
              [:display_name {:optional true} [:maybe :string]]
              [:description {:optional true} [:maybe :string]]
              [:semantic_type {:optional true}
               [:maybe [:string {:description (str "A type in the \"type/…\" namespace, e.g. \"type/Currency\", "
                                                   "\"type/PK\", \"type/Email\".")}]]]
              [:visibility_type {:optional true}
               [:maybe (into [:enum {:description "How the column shows up in the UI."}]
                             visibility-type-strs)]]]]]]])

(registry/deftool question-write-tool
  "Create, update, or archive a saved question or model. method: \"create\" | \"update\". On create, pass a name and exactly one query source: query_handle (from an execute tool — MBQL or native SQL), query (an inline query — numeric ids and a top-level database id, learn(\"query-dialect\"); prefer query_handle, which saves exactly the query execute_query validated), or native ({database_id, sql, template_tags?} — the template_tags shape is MCP-specific and not guessable: before first passing it, call learn(\"native-parameters\") unless already read; on create or update, native additionally requires the agent:sql:run scope, the instance-level mcp-execute-sql-enabled setting, and the execute_sql tool enabled for your groups, since the saved card is raw SQL). Optional: card_type (\"question\" default, or \"model\"), description, collection_id (omit = your personal collection; \"root\" = the root collection) or dashboard_id (saves the question inside that dashboard, whose collection it inherits — passing both is an error), display, visualization_settings (learn(\"visualization-settings\") covers display choice and settings keys), cache_ttl, column_metadata (list of {name, display_name?, description?, semantic_type?, visibility_type?} — sets result_metadata; typically used with card_type \"model\"). On update, pass id and the fields to change; when a native SQL update keeps the database, each tag left out of native.template_tags keeps its stored settings, so omit a field filter you are not changing; archived: true trashes, false restores; dashboard_id moves the card into that dashboard (collection follows; a question saved in another dashboard can't move to a different one; moving a card OUT of a dashboard isn't supported yet). Updating a card that is a metric is refused rather than retyping it — use metric_write."
  {:name                    "question_write"
   :default-access          :allowed
   :scope                   metabot.scope/agent-content-write
   ;; `archived: true` trashes the card, so this is not the additive-only update
   ;; `destructiveHint false` would assert.
   :annotations             {:readOnlyHint false :destructiveHint true}
   :json-string-object-args #{:query}
   :args                    question-write-args-schema}
  [args {:keys [token-scopes session-id]}]
  (let [[op a b] (v2.write/dispatch-write
                  {:create-required [:name]
                   :clearable       #{:description :collection_position :cache_ttl}}
                  args)
        payload (v2.write/readback token-scopes [metabot.scope/agent-content-read]
                                   (case op
                                     :create (create! a session-id token-scopes)
                                     :update (update! a b session-id token-scopes))
                                   nil)]
    (common/success-content payload)))

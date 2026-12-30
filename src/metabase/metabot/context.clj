(ns metabase.metabot.context
  (:require
   [clojure.java.io :as io]
   [medley.core :as m]
   [metabase.activity-feed.core :as activity-feed]
   [metabase.api.common :as api]
   [metabase.config.core :as config]
   [metabase.data-apps.core :as data-apps]
   [metabase.embedding.util :as embedding.util]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib-be.schema :as lib-be.schema]
   [metabase.lib.core :as lib]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.template-tag :as lib.schema.template-tag]
   [metabase.metabot.curation :as curation]
   [metabase.metabot.db :as metabot.db]
   [metabase.metabot.metadata-perms :as metabot.perms]
   [metabase.metabot.schema :as metabot.schema]
   [metabase.metabot.settings :as metabot.settings]
   [metabase.metabot.table-utils :as table-utils]
   [metabase.parameters.schema :as parameters.schema]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms])
  (:import
   (java.time OffsetDateTime)
   (java.time.format DateTimeFormatter)))

(set! *warn-on-reflection* true)

;; This is quick and dirty. Feel free to make it more full fledged or throw it away.
(defn log
  "Log a payload. Direction should be `:llm.log/fe->be` or similar. This should not be shipping in this form. This is
  not a rolling log, or logging to the console. This pretty prints to the file `llm-payloads`. It is explicitly useful
  for dev work and not production.

  Examples calls are ;; using doto
    (doto (request message context history)
      (metabot.context/log :llm.log/be->fe))
    ;; or just regularly
    (metabot.context/log _body :llm.log/fe->be)"
  [payload direction]
  (when config/is-dev?
    (let [directions {:llm.log/fe->be "\"FE -----------------> BE\""
                      :llm.log/be->llm "\"BE -----------------> LLM\""
                      :llm.log/llm->be "\"LLM -----------------> BE\""
                      :llm.log/be->fe "\"BE -----------------> FE\""}]
      (with-open [^java.io.BufferedWriter w (io/writer "llm-payloads" :append true)]
        (io/copy (directions direction (name direction)) w)
        (.newLine w)
        (let [payload' (json/encode payload {:pretty true})]
          (io/copy payload' w))
        (.newLine w)
        (.newLine w)))))

(def item-types-qc
  "Item types types storing query and chart configs."
  #{"adhoc"
    "question"
    "metric"
    "model"})

(def item-types
  "Allowed values for the `:type` key of `:user_is_viewing` item."
  (into item-types-qc
        #{"document"
          "dashboard"
          "code_editor"}))

(def ^:private item-type-schema
  "Schema for the `:type` key of `:user_is_viewing` item."
  (into [:enum] item-types))

(def ^:private DraftLegacyInnerQuery
  "The `:query` (inner MBQL 4 query) of a legacy dataset-query whose outer map has no `:database` yet -- a brand-new
  structured query, e.g. `STRUCTURED_QUERY_TEMPLATE` on the frontend."
  [:map {:closed true}
   [:source-table {:optional true} [:maybe [:or :int :string]]]])

(def ^:private DraftNativeQuery
  "The `:native` map of a legacy dataset-query whose outer map has no `:database` yet -- a brand-new native query,
  e.g. `NATIVE_QUERY_TEMPLATE` on the frontend."
  [:map {:closed true}
   [:query {:optional true} [:maybe :string]]
   [:template-tags {:optional true} [:maybe [:ref ::lib.schema.template-tag/template-tag-map]]]
   [:collection {:optional true} [:maybe :string]]])

(def ^:private DraftQuerySchema
  "A viewing-context/transform-source query with no `:database` yet: a brand-new adhoc question or transform
  before the user picked a data source. `::lib-be.schema/maybe-legacy-query` requires `:database`, so this covers
  the gap (`STRUCTURED_QUERY_TEMPLATE`/`NATIVE_QUERY_TEMPLATE` on the frontend, or an in-progress MBQL 5 draft)."
  [:map {:closed true}
   [:database {:optional true} nil?]
   [:type {:optional true} [:maybe [:or :string :keyword]]]
   [:native {:optional true} [:maybe DraftNativeQuery]]
   [:query {:optional true} [:maybe DraftLegacyInnerQuery]]
   [:lib/type {:optional true} [:maybe [:or :string :keyword]]]
   [:stages {:optional true} [:maybe [:sequential [:schema [:ref ::lib.schema/stage]]]]]
   [:parameters {:optional true} [:maybe [:sequential ::parameters.schema/parameter]]]])

(def ^:private ItemQuerySchema
  "Schema for the `:query` of a viewing context item: whatever query the client currently has open, in any MBQL
  version, or a databaseless draft (see [[DraftQuerySchema]]).

  Decoding converts a legacy query to MBQL 5 and validates it, so every consumer gets the shape `lib/query` expects."
  [:multi {:dispatch (fn [q] (boolean (and (map? q) (some? (:database q)))))}
   [true ::lib-be.schema/maybe-legacy-query]
   [false DraftQuerySchema]])

(def ^:private MetabotColumnTypeSchema
  "Schema for `MetabotColumnInfo`'s `:type`."
  (into [:enum] #{"number" "string" "date" "datetime" "time" "boolean" "null"}))

(def ^:private ColumnInfoSchema
  "A chart column's name and inferred type, as sent for chart analysis."
  [:map {:closed true}
   [:name :string]
   [:type {:optional true} [:maybe MetabotColumnTypeSchema]]])

(def ^:private RowValueSchema
  "One cell value in a chart series, matching the frontend's `RowValue`. The `object` arm is never read by this
  code -- it's forwarded to the interestingness stats/repr code as-is -- so it's opaque rather than typed."
  [:maybe [:or :string number? :boolean ::metabot.schema/row-value.object]])

(def ^:private SeriesConfigSchema
  "One series of a chart, pre-materialized by the frontend for `analyze_chart`."
  [:map {:closed true}
   [:x ColumnInfoSchema]
   [:y {:optional true} [:maybe ColumnInfoSchema]]
   [:x_values {:optional true} [:maybe [:sequential RowValueSchema]]]
   [:y_values {:optional true} [:maybe [:sequential RowValueSchema]]]
   [:display_name :string]
   [:chart_type [:or :string :keyword]]
   [:stacked {:optional true} [:maybe :boolean]]])

(def ^:private ChartTimelineEventSchema
  "One timeline event overlaid on a chart, pre-materialized by the frontend."
  [:map {:closed true}
   [:name :string]
   [:description {:optional true} [:maybe :string]]
   [:timestamp :string]])

(def ^:private ChartDataSchema
  "One pre-materialized table of raw chart data (columns + rows)."
  [:map {:closed true}
   [:columns [:sequential ColumnInfoSchema]]
   [:rows [:sequential [:sequential [:or :string number?]]]]])

(def ^:private ChartConfigSchema
  "A `chart_configs` entry: a chart's title, pre-materialized series data, and the query that produced it."
  [:map {:closed true}
   [:title {:optional true} [:maybe :string]]
   [:description {:optional true} [:maybe :string]]
   [:data {:optional true} [:maybe [:sequential ChartDataSchema]]]
   [:series {:optional true} [:maybe (ms/string-keyed-map SeriesConfigSchema)]]
   [:timeline_events {:optional true} [:maybe [:sequential ChartTimelineEventSchema]]]
   [:query {:optional true} ItemQuerySchema]
   [:display_type {:optional true} [:maybe [:or :string :keyword]]]])

(def ^:private CodeEditorBufferSourceSchema
  "The `:source` of a code-editor buffer: the editor's language and the database it targets."
  [:map {:closed true}
   [:language [:= "sql"]]
   [:database_id [:maybe :int]]])

(def ^:private CodeEditorCursorSchema
  [:map {:closed true}
   [:line :int]
   [:column :int]])

(def ^:private CodeEditorBufferSelectionSchema
  [:map {:closed true}
   [:text :string]
   [:start CodeEditorCursorSchema]
   [:end CodeEditorCursorSchema]])

(def ^:private CodeEditorBufferSchema
  "One open buffer in the code editor viewing context."
  [:map {:closed true}
   [:id :string]
   [:source CodeEditorBufferSourceSchema]
   [:cursor CodeEditorCursorSchema]
   [:selection {:optional true} [:maybe CodeEditorBufferSelectionSchema]]])

(def ^:private CodeEditorContextSchema
  "The top-level `:code_editor` key of [[::context]] (as distinct from a `type: code_editor` viewing-context item)."
  [:map {:closed true}
   [:type [:= "code_editor"]]
   [:buffers [:sequential CodeEditorBufferSchema]]])

(def ^:private DashboardFilterValueSchema
  "The value of one dashboard filter on the user's screen."
  [:map {:closed true}
   [:id    ms/NonBlankString]
   ;; Optional so that a value the browser left undefined, and so out of the JSON, doesn't fail the whole request
   [:value {:optional true} [:maybe [:ref :metabase.lib.schema.parameter/parameter.value]]]])

(def ^:private item-entries
  "The keys of a viewing context item this code reads. The rest of the item is the shape of one of
  `MetabotEntityInfo`'s variants (card/dashboard/adhoc/document) or `MetabotCodeEditorContext`, so
  everything the frontend can send is named here rather than forwarded opaquely."
  [[:id              {:optional true} [:maybe [:or :int :string]]]
   [:name            {:optional true} [:maybe :string]]
   [:description     {:optional true} [:maybe :string]]
   [:database_schema {:optional true} [:maybe :string]]
   [:sql_engine      {:optional true} [:maybe :string]]
   [:error           {:optional true} [:maybe :string]]
   [:used_tables     {:optional true} [:maybe [:sequential [:map {:closed true}
                                                            [:id              {:optional true} [:maybe :int]]
                                                            [:type            {:optional true} [:maybe [:or :keyword :string]]]
                                                            [:name            {:optional true} [:maybe :string]]
                                                            [:database_schema {:optional true} [:maybe :string]]
                                                            [:description     {:optional true} [:maybe :string]]]]]]
   [:buffers         {:optional true} [:maybe [:sequential CodeEditorBufferSchema]]]
   [:query           {:optional true} ItemQuerySchema]
   [:chart_configs   {:optional true} [:maybe [:vector ChartConfigSchema]]]
   ;; The open tab, sent with a dashboard
   [:tab_id          {:optional true} [:maybe :int]]
   ;; The value of each dashboard filter as the dashboard's cards ran with it, sent with a dashboard. A nil value is a
   ;; cleared filter. Without this key the values are unknown, which is not the same as none being set.
   [:parameters      {:optional true} [:maybe [:sequential DashboardFilterValueSchema]]]])

(def DefaultItemSchema
  "Default schema of viewing context item."
  (into [:map {:closed true} [:type item-type-schema]] item-entries))

(def QcItemSchema
  "Schema viewing context item with query and charts."
  (into [:map {:closed true}
         [:type (into [:enum] item-types-qc)]]
        item-entries))

(def ViewingItemSchema
  "Schema of user is viewing item."
  [:or QcItemSchema DefaultItemSchema])

(mr/def ::recently-viewed-item
  "One of the user's recent views, trimmed to what the model gets told about it."
  [:map {:closed true}
   [:id          {:optional true} [:maybe [:or :int :string]]]
   [:name        {:optional true} [:maybe :string]]
   [:description {:optional true} [:maybe :string]]
   [:type        {:optional true} [:maybe :string]]])

(mr/def ::research-plan-ref
  "A named reference to a research-plan metric/dimension/timeline: what the frontend echoes back in
  `ResearchPlanContext`."
  [:map {:closed true}
   [:id [:or :int :string]]
   [:name :string]])

(mr/def ::research-plan-group
  [:map {:closed true}
   [:block_id :string]
   [:metric ::research-plan-ref]
   [:dimensions [:sequential ::research-plan-ref]]])

(mr/def ::research-plan
  "The in-progress Research plan the frontend serializes into `:research_plan` each turn (`ResearchPlanContext`)."
  [:map {:closed true}
   [:name :string]
   [:groups [:sequential ::research-plan-group]]
   [:timelines [:sequential ::research-plan-ref]]])

(mr/def ::context
  "The context a Metabot request carries. Besides what the client sends, [[create-context]] adds the user's recent
  views, the current time and the caller's capabilities before the agent reads it."
  [:map {:closed true}
   [:user_is_viewing            {:optional true} [:vector ViewingItemSchema]]
   [:user_recently_viewed       {:optional true} [:maybe [:sequential ::recently-viewed-item]]]
   [:current_time_with_timezone {:optional true} [:maybe :string]]
   [:current_user_time          {:optional true} [:maybe :string]]
   ;; The agent reads the first day of the week from the start-of-week setting, so a value sent by the client has no
   ;; effect.
   [:first_day_of_week          {:optional true} [:maybe :string]]
   [:capabilities               {:optional true} [:maybe [:or [:set :string] [:sequential :string]]]]
   [:slack_channel_id           {:optional true} [:maybe :string]]
   [:default_database_id        {:optional true} [:maybe :int]]
   [:code_editor                {:optional true} [:maybe CodeEditorContextSchema]]
   [:research_plan              {:optional true} [:maybe ::research-plan]]
   [:references                 {:optional true} [:maybe ::metabot.schema/references]]
   ;; The agent-streaming API overwrites this from the request's client header (see [[host-app-request?]]),
   ;; so a value sent by the client has no effect.
   [:in_host_app                {:optional true} [:maybe :boolean]]])

(defn host-app-request?
  "True when `request` comes from a surface that renders Metabot inside the customer's own application —
  the React SDK, modular embedding, or a data app — so none of Metabase's own pages (SQL editor,
  dashboard builder, search) surround it. A full-app iframe embed is *not* a host app: it carries the
  `embedding-iframe-full-app` client header and shows the whole Metabase UI. (A data-app session is
  confined to the `data-apps:base` scope and `/agent-streaming` declares no scope, so today it gets a 403
  before this runs; the branch is here so the rule stays true if that changes. `mcp-apps` has no Metabot
  today; if it gets one it belongs on this list, since an MCP client shows no Metabase UI either.)"
  [request]
  (boolean (and request
                (or (embedding.util/is-modular-embedding-request? request)
                    (data-apps/data-app-header? request)))))

(defn- query-for-sql-parsing
  "Return the native query in a viewing-context item, or nil."
  [item]
  (when-let [query (:query item)]
    (when (:database query)
      (when-let [normalized-query (lib-be/normalize-query query)]
        (when (lib/native-only-query? normalized-query)
          normalized-query)))))

(defn- table-stub
  "Reference to a table used by a viewing-context item.

  Excludes columns. [[metabase.metabot.agent.user-context/format-entity]] only reads `:type` and `:id` and calculates
  column details via [[metabase.metabot.tools.entity-details/get-table-details]], so fetching columns here is wasted
  work. On large, highly-connected schemas it can contribute to heap exhaustion (metabase#76493).
  `:name`/`:database_schema`/`:description` are kept for the `format-simple-entity` fallback"
  [{:keys [id name schema description]}]
  {:id id
   :type :table
   :name name
   :database_schema schema
   :description description})

(defn- tables-named-in-text
  "The tables that the SQL text of `query` names, or nil when the look-up throws."
  [query]
  (try
    (table-utils/tables-named-in-sql query)
    (catch Exception e
      (log/errorf "Error getting database tables for context: %s" (ex-message e))
      nil)))

(defn- tables-in-query
  "The tables that `query` uses or, when the parser cannot read its SQL, the tables that its SQL text names."
  [query]
  (try
    ;; The Macaw parser ignores this option, so broken SQL gives no table there.
    (vec (table-utils/used-tables query {:fail-on-parse-error? true}))
    (catch Exception e
      ;; SQL is often broken while a user edits it, so this is no error. The message can quote the SQL.
      (log/debugf "Using the table names in the SQL text, because the parser failed: %s" (ex-message e))
      (tables-named-in-text query))))

(defn- database-tables-for-context
  "Get stubs of the tables that `query` uses, for the Metabot context, in order and without duplicates.

  When the parser cannot read the SQL, as for a syntax error, uses the table names in the SQL text. That can add a table
  that the query does not use: see [[table-utils/tables-named-in-sql]]."
  [{:keys [query]}]
  (if query
    (into []
          (comp (m/distinct-by :id)
                (map table-stub))
          (tables-in-query query))
    []))

(defn- mbql-source-table-ids
  "Given a context item with an MBQL query, return [database-id [table-id ...]] if it has source-table references, or
  nil otherwise. Handles both MBQL 4 (legacy) and MBQL 5 formats."
  [item]
  (when (= "adhoc" (:type item))
    (let [query       (:query item)
          database-id (:database query)
          normalized  (try (lib-be/normalize-query query) (catch Exception _ nil))
          table-ids   (->> (:stages normalized)
                           (keep :source-table)
                           (filter pos-int?)
                           distinct
                           vec)]
      (when (seq table-ids)
        [database-id table-ids]))))

(defn- mbql-source-tables-for-context
  "Get source tables for an MBQL query, formatted for metabot context.

  Uses a direct table lookup without native-query permission checks. The user is already
  viewing these tables in the notebook editor, so they have at least query-builder access.
  The standard `used-tables-from-ids` requires `:query-builder-and-native` permissions
  which is too restrictive for MBQL viewing context enrichment."
  [[database-id table-ids]]
  (try
    (let [raw-tables    (metabot.db/visible-table-summaries database-id table-ids)
          queryable-ids (metabot.perms/queryable-table-ids (map :id raw-tables))]
      (into []
            (comp (filter (comp queryable-ids :id))
                  (m/distinct-by :id)
                  (map table-stub))
            raw-tables))
    (catch Exception e
      (log/errorf "Error getting MBQL source tables for context: %s" (ex-message e))
      nil)))

(defn- enhance-context-with-schema
  "Enhance context by adding table schema information for native and MBQL queries."
  [context]
  (if-let [user-viewing (get context :user_is_viewing)]
    (let [enhanced-viewing
          (mapv (fn [item]
                  (or
                   ;; Handle native queries
                   (when-let [query (query-for-sql-parsing item)]
                     (when-let [tables (seq (database-tables-for-context {:query query}))]
                       (assoc item :used_tables tables)))
                   ;; Handle MBQL/notebook queries
                   (when-let [db-and-table-ids (mbql-source-table-ids item)]
                     (when-let [tables (seq (mbql-source-tables-for-context db-and-table-ids))]
                       (assoc item :used_tables tables)))
                   ;; Unknown item: return unchanged
                   item))
                user-viewing)]
      (assoc context :user_is_viewing enhanced-viewing))
    context))

(defn- filter-recents-to-curated
  "Keep only recents that are curated (library/published, or official content of
  [[metabase.collections.curation/official-signals]])."
  [recents]
  ;; Delegates to `curation/curated-ids`, the source-of-truth check, so recent-view filtering can't drift from the
  ;; canonical rule and doesn't depend on the search index. A metric needs its own curation signal here, as in search
  ;; results, though `read_resource` listings also show metrics whose definition passes
  ;; `curation/usable-metric-ids`: these recents are suggested unasked on every request.
  (let [curated (curation/curated-ids (map (juxt (comp name :model) :id) recents))]
    (filter (fn [{:keys [model id]}] (contains? curated [(name model) id])) recents)))

(def ^:private profiles-excluding-recent-views
  "Profiles for which a turn's context gets no recent views.

  The nlq profile discovers data through the curated library tool rather than general instance search, so arbitrary
  recently-viewed items (which may not be curated) would undermine that guarantee. (A :nlq request served the
  general-search fallback keeps the external profile-id :nlq, so this is reached via :nlq; :nlq-fallback is listed for
  a direct request.)  The slackbot and document-generate-content profiles historically did not include recent views,
  so we preserve that behavior."
  #{:nlq :nlq-fallback :slackbot :document-generate-content})

(defn- add-recent-views
  "Add user's recent views to the context since these have a higher likelihood of being relevant to a user's query.
  Includes the 5 most recent items across cards, datasets, metrics, dashboards, and tables.
  (Excludes collections and documents for now, which aren't searchable by Metabot.)

  When the search of the profile returns only curated content (see [[curation/curated-search?]]), filters recents down
  to curated content (library/published, or official content of [[metabase.collections.curation/official-signals]])
  before taking the top 5.

  Skips recents entirely for profiles in [[profiles-excluding-recent-views]]."
  [context {:keys [metabot profile-id] :as _opts}]
  (try
    ;; When disabled (or excluded for this profile), strip any preexisting :user_recently_viewed so this turn's
    ;; context has no recent views, even for a caller-supplied context that already carries the key.
    ;; This decides only this turn's context, and a later turn sends no recent views. So the full `<context>` block
    ;; that the history replays decides the recent views of the whole conversation, in both directions (see
    ;; `metabase.metabot.persistence/replays-full-context?`), also after a profile switch (`/profile`) or a setting
    ;; change:
    ;; - When that block holds recent views, it replays them also in a turn that excludes them here.
    ;; - When that block was sent without recent views, it still counts as full. So no later turn sends them, also
    ;;   when that turn allows them.
    (if (or (not (metabot.settings/metabot-recent-views-enabled?))
            (contains? profiles-excluding-recent-views profile-id))
      (dissoc context :user_recently_viewed)
      (assoc context :user_recently_viewed
             (let [recents (:recents (activity-feed/get-recents api/*current-user-id*
                                                                [:views :selections]
                                                                {:models [:card :dataset :metric :dashboard :table]}))
                   recents (cond->> recents
                             (curation/curated-search? metabot profile-id)
                             filter-recents-to-curated)]
               (mapv (fn [item]
                       (let [item-type
                             (case (:model item)
                               :card "question"
                               :dataset "model"
                               (name (:model item)))]
                         (-> item
                             (select-keys [:id :name :description])
                             (assoc :type item-type))))
                     (take 5 recents)))))
    (catch Exception e
      (log/errorf "Error adding recent views to metabot context: %s" (ex-message e))
      context)))

(defn- set-user-time
  [context {:keys [date-format] :or {date-format DateTimeFormatter/ISO_INSTANT}}]
  (let [offset-time (or (some-> context :current_time_with_timezone OffsetDateTime/parse)
                        (OffsetDateTime/now))]
    (-> context
        (dissoc :current_time_with_timezone)
        (assoc :current_user_time (.format ^DateTimeFormatter date-format offset-time)))))

(mu/defn create-context :- ::context
  "Create a tool context."
  [context :- ::context
   opts    :- [:map {:closed true}
               [:metabot ::metabot.schema/metabot]
               [:profile-id {:optional true} [:maybe :keyword]]
               [:date-format {:optional true} [:maybe (ms/InstanceOfClass DateTimeFormatter)]]]]
  (metabot.perms/with-cache
    (-> context
        enhance-context-with-schema
        (add-recent-views opts)
        (set-user-time opts))))

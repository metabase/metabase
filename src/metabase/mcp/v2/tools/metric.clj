(ns metabase.mcp.v2.tools.metric
  "The v2 MCP `metric_write` tool. A metric is a Card with `type: \"metric\"` — the same table and
   the same REST endpoint as a saved question — so this tool routes through the shared card check
   stack ([[metabase.queries.core]]) that `POST`/`PUT /api/card` and `question_write` run, never
   reimplementing permissions or persistence.

   Its own work is the metric authoring contract: one `definition` query source (a full query in
   the numeric-id MBQL 5 `get_content` returns, the older name-based dialect, or a `query_handle` from an
   execute tool), the metric shape gate (`lib/can-save?`: one stage, exactly one aggregation, at
   most one breakout), and refusing to retype an existing question or model."
  (:require
   [metabase.api.common :as api]
   [metabase.channel.urls :as channel.urls]
   [metabase.collections.models.collection :as collection]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.mcp.db :as mcp.db]
   [metabase.mcp.v2.common :as common]
   [metabase.mcp.v2.message :as message]
   [metabase.mcp.v2.projections :as projections]
   [metabase.mcp.v2.queries :as v2.queries]
   [metabase.mcp.v2.registry :as registry]
   [metabase.mcp.v2.resolve :as v2.resolve]
   [metabase.mcp.v2.write :as v2.write]
   [metabase.metabot.scope :as metabot.scope]
   [metabase.queries.core :as queries]
   [metabase.queries.models.card :as queries.card]
   [metabase.queries.schema :as queries.schema]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(def ^:private accepted-shapes
  "The sentence every definition-shape teaching error ends with, naming what `definition` accepts."
  (message/raw (str "`definition` accepts a full single-stage query holding exactly one aggregation: MBQL "
                    "5 with numeric ids — what get_content's \"definition\" include returns for a metric "
                    "and what execute_query takes — or the older name-based dialect, still resolved on "
                    "input. Alternatively pass a query_handle from an execute tool instead of `definition`.")))

(def ^:private accepted-displays
  "Card display types `display` accepts. Enumerated so an LLM-invented value is an argument error
   instead of junk persisted on the card."
  ["table" "bar" "line" "pie" "scatter" "area" "row" "combo" "pivot"
   "scalar" "smartscalar" "gauge" "progress" "funnel" "map" "waterfall" "sankey"])

(def ^:private default-display
  "The display a created metric gets when the caller names none."
  :scalar)

(def ^:private shape-rule
  "The metric shape rule, quoted verbatim in every gate error so the caller learns it once."
  (message/raw "A metric needs exactly one aggregation and at most one grouping, in a single query stage."))

;; This tool's write echo is built from the `:metric` projection, which `get_content` reads too, so
;; the registration lives in [[metabase.mcp.v2.projections]] — the namespace both require. Owning it
;; from either tool leaves the other depending on `api.clj`'s require order for it.

;;; --------------------------------------------- Definition handling ----------------------------------------------

(defn- normalize-definition
  "Normalize a numeric-ref query — hand-written MBQL 5, MBQL 4 (which normalizes into it), a
   resolved portable query, or a handle's stored query — into the canonical MBQL 5 the card layer
   takes. Strict, so a malformed or empty definition is a teaching error here rather than silently
   degrading to `{}` on store; the result carries the metadata provider the card write checks require."
  [definition]
  (let [normalized (try
                     (lib-be/normalize-query nil definition {:strict? true})
                     (catch Exception e
                       (common/throw-teaching-error
                        (if-let [text (common/exception-message e)]
                          (message/msg ["\"definition\" is not a valid MBQL query: %s %s"]
                                       (common/ellipsize text 300) accepted-shapes)
                          (message/msg ["\"definition\" is not a valid MBQL query. %s"] accepted-shapes)))))]
    ;; normalize-query short-circuits an empty query to `{}` before its strict validation runs, so
    ;; an empty `definition` arrives here unvalidated instead of throwing above.
    (when (empty? normalized)
      (common/throw-teaching-error
       (message/msg [(str "\"definition\" is empty. Pass the metric's query in it, or leave \"definition\" "
                          "out of the call entirely — on update that keeps the stored query as it is. %s")]
                    accepted-shapes)))
    normalized))

(defn- resolve-definition
  "Resolve the caller's query source to the query the metric card stores. Exactly one of
   `definition` (portable external dialect or MBQL 5) and `query_handle` (a handle from an execute
   tool, re-checked for shape and permissions on resolve) may be present; `nil` when neither is,
   which on update means \"leave the stored query alone\"."
  [{:keys [definition query_handle]} session-id]
  (when (and definition query_handle)
    (common/throw-teaching-error
     (message/msg [(str "Pass exactly one query source: \"definition\" (the metric's "
                        "query) or \"query_handle\" (a handle from an execute tool).")])))
  (some-> (cond
            definition   (if (v2.queries/portable-query? definition)
                           (v2.queries/resolve-external-query definition accepted-shapes)
                           definition)
            query_handle (:query (v2.queries/resolve-query-handle-for-save!
                                  session-id api/*current-user-id* query_handle)))
          normalize-definition))

(defn- check-metric-shape!
  "Throw a teaching error unless `dataset-query` is a saveable metric. `lib/can-save?` reads field
   metadata to type-check the breakout, which the query carries: [[normalize-definition]] leaves a
   metadata provider attached. Restates the rule rather than reusing
   [[metabase.queries.core/check-card-can-be-saved!]]'s REST-facing 400, whose message an agent
   can't act on — and which the update-side check stack doesn't run at all."
  [dataset-query]
  ;; Every stage, not lib/native-only-query? (which sees only a single pure-native stage): a
  ;; definition with a native stage anywhere — e.g. native + an appended MBQL stage — is still SQL
  ;; a metric must refuse, and would otherwise fall through to the generic "can't be saved" message.
  ;; [[normalize-definition]] has already refused an empty or malformed definition.
  (when (lib/any-native-stage? dataset-query)
    (common/throw-teaching-error
     (message/msg [(str "A metric can't be built from a native (SQL) query — metrics are "
                        "MBQL so other queries can reuse them. Save it with question_write "
                        "instead, or rebuild the aggregation with execute_query.")])))
  (when-not (lib/can-save? dataset-query :metric)
    (common/throw-teaching-error
     (message/msg [(str "This query can't be saved as a metric. %s Build it with execute_query first "
                        "— a single summarize (count, sum, average…) with at most one grouping.")]
                  shape-rule))))

;;; ------------------------------------------------- Responses ----------------------------------------------------

(defn- write-result
  "The created/updated metric echoed to the caller: the `:metric` concise read projection, plus
   `:entity_id` (a portable id to update by), `:archived`, `:display`, and the metric's URL. The
   echo confirms what was written rather than standing in for a read — `:query_summary` is derived
   from the query at read time rather than stored on the card, so it is the one concise key the
   echo never carries. Read the metric back through `get_content` if you need it."
  [card]
  ;; :display is a detailed-projection key, echoed here anyway: it is the one written field a
  ;; caller can set without naming it, so the echo is where a defaulted :scalar becomes visible.
  (assoc (projections/project :metric :concise card)
         :entity_id (:entity_id card)
         :archived  (boolean (:archived card))
         :display   (:display card)
         :url       (common/frontend-url (channel.urls/metric-path (:id card)))))

;;; -------------------------------------------------- Create ------------------------------------------------------

(defn- create!
  "Run the shared REST create check stack on the resolved query and target collection, then save a
   `metric` card. An omitted `collection_id` means the caller's personal collection."
  [{:keys [name description display collection_position] :as args} session-id]
  (let [dataset-query (or (resolve-definition args session-id)
                          (common/throw-teaching-error
                           (message/msg [(str "Pass the metric's query: \"definition\" (inline) "
                                              "or \"query_handle\" (from an execute tool).")])))
        collection-id (v2.resolve/resolve-collection-id-or-personal (:collection_id args))]
    (check-metric-shape! dataset-query)
    (queries/check-allowed-to-create-card! {:dataset_query dataset-query :collection_id collection-id} :metric)
    (let [row (u/remove-nils
               {:name                   name
                :type                   :metric
                :dataset_query          dataset-query
                ;; REST requires both on create, so an omitted `display` falls back to the app's default
                ;; for a single aggregation rather than being left off the insert.
                :display                (if display (keyword display) default-display)
                :visualization_settings {}
                :description            description
                :collection_id          collection-id
                :collection_position    collection_position
                :creator_id             api/*current-user-id*})]
      (write-result
       (t2/with-transaction [_conn]
         (collection/maybe-reconcile-collection-position! (select-keys row [:collection_id :collection_position]))
         (first (queries.card/create-cards! [row])))))))

;;; -------------------------------------------------- Update ------------------------------------------------------

(defn- check-is-metric!
  "Refuse to write a metric's contract onto a question or model, so a caller can't retype a card by
   addressing it with the wrong tool."
  [card]
  (when-not (= :metric (:type card))
    (common/throw-teaching-error
     (message/msg ["Card %d has type %s, not metric — use question_write to update it."]
                  (:id card) (name (:type card))))))

(defn- update!
  "Write-check the existing metric, patch only the caller-supplied fields, then run the shared REST
   update check stack before persisting. A `definition`/`query_handle` re-runs the metric shape
   gate; omitting both leaves the stored query untouched."
  [id {:keys [name description display collection_position archived] :as args} session-id]
  (let [card-before  (v2.resolve/resolve-and-read-with :model/Card id #(api/write-check :model/Card %))
        _            (check-is-metric! card-before)
        card-id      (:id card-before)
        new-query    (resolve-definition args session-id)
        _            (some-> new-query check-metric-shape!)
        new-coll-id  (when (contains? args :collection_id)
                       (v2.resolve/resolve-collection-id (:collection_id args)))
        raw-updates  (cond-> {}
                       (contains? args :name)                (assoc :name name)
                       (contains? args :description)         (assoc :description description)
                       (contains? args :display)             (assoc :display (keyword display))
                       (contains? args :collection_id)       (assoc :collection_id new-coll-id)
                       (contains? args :collection_position) (assoc :collection_position collection_position)
                       (contains? args :archived)            (assoc :archived (boolean archived))
                       new-query                             (assoc :dataset_query new-query))
        card-updates (api/updates-without-collection-when-archiving card-before raw-updates)]
    (queries/check-allowed-to-update-card! card-before card-updates)
    (t2/with-transaction [_conn]
      (collection/maybe-reconcile-collection-position!
       (select-keys card-before [:collection_id :collection_position])
       (select-keys card-updates [:collection_id :collection_position]))
      (queries.card/place-updated-dashboard-question! card-before card-updates false)
      (queries.card/update-cards! [(assoc (queries.card/card-changes card-updates) :id card-id)]))
    (write-result (mcp.db/select-one-by-id :model/Card card-id))))

;;; -------------------------------------------------- The tool ----------------------------------------------------

(def ^:private metric-write-args-schema
  [:map {:closed true}
   [:method
    [:enum {:description (str "\"create\" makes a new metric (requires `name` and one query source); "
                              "\"update\" edits the one named by `id`.")}
     "create" "update"]]
   [:id {:optional true}
    [:maybe [:or
             [:int {:description "Numeric id of the metric to update."}]
             [:string {:description "21-character entity_id of the metric to update."}]]]]
   [:name {:optional true :description "Create only (editable on update): display name of the metric."}
    [:maybe ::queries.schema/card.name]]
   [:definition {:optional true}
    [:maybe [:map {:description (str "The metric's query: a full single-stage query holding exactly one aggregation "
                                     "and at most one breakout. Accepts the same numeric-id shape get_content's "
                                     "\"definition\" include returns for a metric and execute_query takes. "
                                     "Pass this or query_handle, not both.")}]]]
   [:query_handle {:optional true}
    [:maybe [:string {:min 1 :description (str "A query_handle from execute_query — saves exactly the query "
                                               "that ran. Pass this or definition, not both.")}]]]
   [:description {:optional true}
    [:maybe [:string {:description "Optional human-readable description."}]]]
   [:display {:optional true}
    [:maybe (into [:enum {:description
                          (str "How the metric's result is visualized. Defaults to \"scalar\" — right for a "
                               "single number, wrong for a metric with a grouping, which usually wants "
                               "\"line\" (a grouping over time) or \"bar\" (a grouping over categories). "
                               "Editable on update.")}]
                  accepted-displays)]]
   [:collection_id {:optional true}
    [:maybe [:or
             [:int {:description "Numeric id of the collection to save the metric in."}]
             [:string {:description
                       "21-character entity_id of the collection, or \"root\" for the root collection."}]]]]
   [:collection_position {:optional true}
    [:maybe [:int {:min 1 :description "Pins the metric at this position in its collection."}]]]
   [:clear {:optional true}
    [:maybe [:sequential [:enum {:description
                                 (str "Update only: property names to unset (description, collection_position). "
                                      "Needed because a null cannot say \"clear this\" — strict clients fill "
                                      "every unset property with null, so nulls are stripped at the boundary.")}
                          "description" "collection_position"]]]]
   [:archived {:optional true}
    [:maybe [:boolean {:description (str "Update only: true moves the metric to the trash, false restores it. "
                                         "Archiving is the only removal path — there is no hard delete.")}]]]])

(def ^:private metric-write-entry
  {:create-required [:name]
   :clearable       #{:description :collection_position}})

(registry/deftool metric-write
  "Create or update a metric: a saved, reusable aggregation that lives in a collection and can be queried on its own
  or referenced from other queries. A metric is not a measure — a measure belongs to one table and is only usable
  inside a query against that table, while a metric is standalone content. method: \"create\" requires name and one
  query source; method: \"update\" requires id and accepts archived (true trashes, false restores — there is no hard
  delete). Pass the query as definition (a full single-stage query in the same numeric-id shape execute_query
  takes and get_content's \"definition\" include returns) or as a query_handle from
  execute_query — one or the other, not both. The query must have exactly one aggregation (count, sum, average…) and
  at most one grouping; anything else is a teaching error, so build it with execute_query first. Native
  SQL cannot be a metric — save it with question_write. Optional: description, display (how the result is visualized;
  defaults to \"scalar\", so a metric with a grouping usually wants \"line\" or \"bar\"), collection_id (omit to save
  to your personal collection; pass \"root\" for the root collection), collection_position to pin. Updating a card that is a
  question or a model is refused rather than retyping it. Requires write permission on the metric and curate
  permission on the target collection."
  {:name                    "metric_write"
   :default-access          :allowed
   :scope                   metabot.scope/agent-content-write
   ;; `archived: true` trashes the metric, so this is not the additive-only update
   ;; `destructiveHint false` would assert (matches collection_write).
   :annotations             {:readOnlyHint false :destructiveHint true}
   :json-string-object-args #{:definition}
   :args                    metric-write-args-schema}
  [args {:keys [token-scopes session-id]}]
  (let [dispatched (v2.write/dispatch-write metric-write-entry args)
        payload    (v2.write/readback token-scopes [metabot.scope/agent-content-read]
                                      (case (first dispatched)
                                        :create
                                        (let [[_ body] dispatched]
                                          (doseq [k [:id :archived]]
                                            (when (contains? body k)
                                              (common/throw-teaching-error
                                               (message/msg [(str "%s applies to method \"update\" only "
                                                                  "— remove it from this create call.")]
                                                            (name k)))))
                                          (create! (dissoc body :id) session-id))

                                        :update
                                        (let [[_ id body] dispatched]
                                          (update! id body session-id)))
                                      nil)]
    ;; text-only, matching the stack convention (see common/success-content): the write echo has no
    ;; concrete programmatic consumer, so it doesn't ride structuredContent.
    (common/success-content payload)))

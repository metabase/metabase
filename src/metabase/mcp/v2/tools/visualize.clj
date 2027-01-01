(ns metabase.mcp.v2.tools.visualize
  "The v2 MCP Apps visualization tools: `visualize_query` renders a query as an interactive
   in-chat chart, `render_drill_through` renders the follow-up when the user clicks into one.

   Both are UI tools — they return a `query_handle` and point the host at a `ui://` iframe shell
   ([[metabase.mcp.v2.resources]]). The iframe exchanges the handle for the query at
   `GET /api/embed-mcp/queries/:handle` ([[metabase.mcp.callback-api]]), authenticated with the
   scoped UI credential it was rendered with. The result data never enters the model context: the
   agent gets a handle and a steering line, the iframe gets the rows. That's the v2 change from v1,
   which inlined the base64 query in `structuredContent`."
  (:require
   [metabase.api.common :as api]
   [metabase.lib.core :as lib]
   [metabase.mcp.query-guards :as query-guards]
   [metabase.mcp.session :as mcp.session]
   [metabase.mcp.v2.common :as common]
   [metabase.mcp.v2.message :as message]
   [metabase.mcp.v2.queries :as v2.queries]
   [metabase.mcp.v2.registry :as registry]
   [metabase.mcp.v2.resources :as v2.resources]))

(set! *warn-on-reflection* true)

(def ^:private visualize-steering
  (message/raw (str "Sent the visualization to the client to display inline. You cannot see it. You may say briefly "
                    "that you sent it, but do not say it is shown or above, or describe what it looks like; rows you "
                    "fetched with an execute tool are fine to discuss. Stop here — do not call an execute tool unless "
                    "the user asks or says no chart appeared, and do not tell the user to switch display types or "
                    "open a Metabase panel or sidebar.")))

(defn- resolve-visualizable-handle!
  "Assert `handle` exists and belongs to the caller, throwing a teaching error otherwise.

   Deliberately the raw store read rather than [[metabase.mcp.v2.queries/resolve-query-handle!]]
   and friends: those re-validate the stored query against the shape v2's execute tools mint
   (`:stages`, positive `:limit`, MBQL-only). A visualizable handle need not have that shape —
   the drill-through handles the iframe mints through `POST /api/embed-mcp/drills` hold the
   SDK's legacy `dataset_query`, and `execute_sql` handles hold native SQL. Both are visualizable
   by design, so the guards would reject exactly the handles these tools exist to render.

   Access control still holds. The store read is user-scoped — [[metabase.mcp.session/find-handle-row]]
   joins `core_session` and filters on its `user_id`, so a handle resolves only for the user who
   minted it; the `mcp_session_id` on the row is telemetry, and handles deliberately survive a
   client rotating its MCP session. Native SQL is re-enforced downstream rather than here:
   `check-mcp-ui-native-query!`, mounted on `/api/dataset` via `+refuse-unscoped-native-sql`, is the
   boundary that decides whether the iframe may execute a native query."
  [session-id handle]
  (or (mcp.session/resolve-query-handle session-id api/*current-user-id* handle)
      (common/throw-teaching-error
       (message/msg ["Query handle not found — it may have expired; run the query again."]))))

(defn- handle-for-visualization!
  "Return the handle that the iframe will render for `visualize_query`.

   Accept exactly one of `query` or `query_handle`. Validate, repair and resolve a fresh `query`,
   check permissions and run the query processor's preprocessing check before creating a handle.
   Reuse a supplied `query_handle` without changing the stored query, once the same check passes for it.

   A fresh `query` must be MBQL 5, as in `execute_query`. A `query_handle` can also contain native
   SQL from `execute_sql`."
  [{:keys [query query_handle prompt]} session-id]
  (let [provided (cond-> []
                   query        (conj :query)
                   query_handle (conj :query_handle))]
    (when-not (= 1 (count provided))
      (common/throw-teaching-error
       (message/msg [(str "Pass exactly one of query | query_handle: \"query_handle\" for a query you "
                          "already ran (preferred — no re-resolution), \"query\" for a fresh query.")])))
    (if query_handle
      (do (v2.queries/check-encoded-query-runnable!
           (:encoded_query (resolve-visualizable-handle! session-id query_handle)))
          query_handle)
      (do
        (query-guards/reject-native-query! query)
        (v2.queries/mint-query-handle!
         session-id
         api/*current-user-id*
         (-> (v2.queries/execute-representations-query query {:preprocess-check? true})
             (get-in [:structured-output :query])
             lib/prepare-for-serialization
             v2.queries/encode-serialized-query)
         prompt)))))

(defn- visualization-content
  "The two response channels for both UI tools. `structuredContent` is what the iframe reads —
   it resolves the handle at `GET /api/embed-mcp/queries/:handle`; the text mirrors it so the model
   is never told less than the iframe was."
  [payload]
  (common/success-content (message/msg ["%s" "%s"] (message/data payload) visualize-steering) payload))

;;; ---------------------------------------------- visualize_query -------------------------------------------------

(def ^:private visualize-query-args-schema
  [:map {:closed true}
   [:query {:optional true}
    [:maybe [:map {:description "A fresh query in the same dialect execute_query takes: numeric table/field ids from browse_data, never base64. Exactly one of query | query_handle."}]]]
   [:query_handle {:optional true}
    [:maybe [:string {:min 1 :description "A query_handle from a previous execute_query / execute_sql call — visualizes the exact stored query, MBQL or native SQL. Preferred over query. Exactly one of query | query_handle."}]]]
   [:prompt {:optional true}
    [:maybe [:string {:min 1 :max 10000 :description "The user's original request, recorded with a freshly minted handle for the iframe's feedback flow. Ignored alongside `query_handle`: the stored prompt is fixed at mint time and there is no update path, so pass `prompt` on the call that mints the handle."}]]]])

(def ^:private visualize-query-output-schema
  [:map
   [:query_handle {:description "Handle the visualization iframe exchanges for the query at GET /api/embed-mcp/queries/:handle."}
    :string]])

(registry/deftool visualize-query
  "Send a query to the client to display inline as an interactive chart or table. Pass exactly one of: query_handle (preferred — a handle from execute_query or execute_sql, MBQL or native SQL) or query (a fresh query, in the same dialect execute_query takes). The chart type is inferred from the result shape.

Use this for any request to show, display, visualize, plot, chart, or present results — for example `Show me customers`, `Show me orders by month`, `Display revenue by region`, `Visualize active users over time`. The visualization IS the final answer, but you cannot see it: do not say it is shown or above or describe how it looks, do not call execute_query or execute_sql afterwards unless the user asks or says no chart appeared, and do not tell the user to change display types or open the Metabase query builder, a panel, or a sidebar — this is a lightweight inline visualization, not the full Metabase UI. If no chart appeared, answer from rows you already have, rerun execute_query with an MBQL query_handle, or, only for a read-only SELECT you ran yourself, rerun execute_sql with the same database_id, sql and template_tag_values; otherwise say the chart did not load."
  {:name                    "visualize_query"
   :default-access          :allowed
   :scope                   (v2.resources/resource-scope v2.resources/visualize-query-uri)
   ;; Not idempotent: the fresh-`query` path mints a new handle row on every call.
   :annotations             {:readOnlyHint true}
   :required-extensions     #{:mcp-app-ui}
   :_meta                   {:ui {:resourceUri v2.resources/visualize-query-uri}}
   :output-schema           visualize-query-output-schema
   :json-string-object-args #{:query}
   :args                    visualize-query-args-schema}
  [args {:keys [session-id]}]
  (visualization-content {:query_handle (handle-for-visualization! args session-id)}))

;;; -------------------------------------------- render_drill_through ----------------------------------------------

(def ^:private render-drill-through-args-schema
  [:map {:closed true}
   [:query_handle
    [:string {:min 1 :description "The handle UUID from the user's drill-through message. Pass it through verbatim — do not run the query yourself."}]]])

(def ^:private render-drill-through-output-schema
  [:map
   [:query_handle {:description "Handle the visualization iframe exchanges for the drill-through query at GET /api/embed-mcp/queries/:handle."}
    :string]])

(registry/deftool render-drill-through
  "Render the drill-through visualization the user just navigated into. Use this — not an execute tool — when the user asks to show a result and their message carries a handle UUID; it is the exact follow-up for the phrase `Show me the result`. Pass that UUID through as query_handle without running the query yourself. Like visualize_query, this sends a lightweight inline visualization to the client and is the final answer. You cannot see it: do not say it is shown or describe how it looks, do not call an execute tool unless the user asks or says no chart appeared, and do not tell the user to change display types or open a Metabase panel or sidebar."
  {:name                "render_drill_through"
   :default-access      :allowed
   :scope               (v2.resources/resource-scope v2.resources/render-drill-through-uri)
   :annotations         {:readOnlyHint true :idempotentHint true}
   :required-extensions #{:mcp-app-ui}
   :_meta               {:ui {:resourceUri v2.resources/render-drill-through-uri}}
   :output-schema       render-drill-through-output-schema
   :args                render-drill-through-args-schema}
  [{:keys [query_handle]} {:keys [session-id]}]
  (resolve-visualizable-handle! session-id query_handle)
  (visualization-content {:query_handle query_handle}))

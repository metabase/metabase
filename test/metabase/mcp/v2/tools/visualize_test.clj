(ns metabase.mcp.v2.tools.visualize-test
  "Contract tests for the v2 MCP Apps tools `visualize_query` and `render_drill_through`
   (GHY-4157), driven through [[metabase.mcp.v2.registry/call-tool]] — the same seam the
   JSON-RPC route uses — so scope gating, the MCP-Apps extension gate, nil-arg stripping,
   Malli validation, and teaching-error conversion are exercised on every call.

   The load-bearing v2 change from v1 is that neither tool puts query data in the model's
   context: the response carries a `query_handle` the iframe resolves out of band. Several
   tests below pin that absence directly."
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.mcp.core :as mcp.core]
   [metabase.mcp.session :as mcp.session]
   [metabase.mcp.ui-resource :as mcp.ui-resource]
   [metabase.mcp.v2.message :as message]
   [metabase.mcp.v2.queries :as v2.queries]
   [metabase.mcp.v2.registry :as registry]
   [metabase.mcp.v2.resources :as v2.resources]
   [metabase.mcp.v2.test-util :as v2.tu]
   [metabase.mcp.v2.tools.visualize]
   [metabase.oauth-server.test-util :as oauth-server.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.http-client :as client]
   [metabase.util :as u]
   [metabase.util.json :as json]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :test-users))

(def ^:private viz-scopes
  #{"agent:query:run"})

(def ^:private mcp-ui-client
  "A client that advertises the MCP Apps UI extension. Both tools are gated on it."
  {:supports-mcp-ui? true})

(defn- call!
  ([tool-name session-id arguments]
   (call! tool-name session-id arguments mcp-ui-client))
  ([tool-name session-id arguments options]
   (registry/call-tool viz-scopes session-id tool-name arguments options)))

(defn- dispatch-error?
  "Whether a [[call!]] outcome is an error, at either layer: a registry rejection before
   dispatch, or a handler that set `:isError`."
  [{:keys [result error]}]
  (boolean (or error (:isError result))))

(defn- response-text
  "The outcome's text block, or a registry-level rejection's message. A success's JSON must sit
   inside a data boundary, which is stripped; an error's text is returned raw."
  [{:keys [result error] :as outcome}]
  (cond
    error                     (message/render (:message error))
    (dispatch-error? outcome) (-> result :content first :text)
    :else                     (-> result :content first :text v2.tu/strip-data-boundary)))

(defn- payload
  "The `structuredContent` of a successful response. Throws if the tool errored, so a
   tool-level error can never masquerade as an empty payload."
  [outcome]
  (when (dispatch-error? outcome)
    (throw (ex-info "expected success, got tool error" {:outcome outcome})))
  (-> outcome :result :structuredContent))

(defn- error-text
  "The message of a tool-level error. Throws if the call succeeded, so a passing call can
   never satisfy an error assertion."
  [outcome]
  (when-not (dispatch-error? outcome)
    (throw (ex-info "expected tool error, got success" {:outcome outcome})))
  (response-text outcome))

(defn- orders-query
  "A portable MBQL 5 query over the sample Orders table."
  []
  (let [mp    (lib-be/application-database-metadata-provider (mt/id))
        table (lib.metadata/table mp (mt/id :orders))]
    {:lib/type "mbql/query"
     :stages   [{:lib/type     "mbql.stage/mbql"
                 :source-table [(:name (lib.metadata/database mp)) (:schema table) (:name table)]
                 :limit        5}]}))

(defn- mint-mbql-handle!
  [session-id user-id]
  (let [mp (lib-be/application-database-metadata-provider (mt/id))]
    (v2.queries/mint-query-handle!
     session-id user-id
     (v2.queries/encode-serialized-query
      (lib/prepare-for-serialization
       (lib/query mp (lib.metadata/table mp (mt/id :orders))))))))

;;; ---------------------------------------------- visualize_query -------------------------------------------------

;; not ^:parallel: mt/with-model-cleanup on the shared query-handle table
(deftest visualize-query-handle-passthrough-test
  (mt/with-current-user (mt/user->id :rasta)
    (mt/with-model-cleanup [:model/McpQueryHandle]
      (let [sid    (str (random-uuid))
            handle (mint-mbql-handle! sid (mt/user->id :rasta))
            body   (payload (call! "visualize_query" sid {:query_handle handle}))]
        (testing "GHY-4157: a supplied handle is reused as-is rather than re-minted — the stored query is unchanged"
          (is (= handle (:query_handle body))))
        (testing "GHY-4157: the query itself never reaches the model — only the handle does"
          ;; Asserted as the absence of query data, not as an exact key set. Pinning
          ;; `#{:query_handle}` pinned one side of a two-sided contract: it passed while the
          ;; iframe, which needs a key it can resolve, rendered a permanent spinner.
          (is (not (contains? body :query)))
          (is (not (str/includes? (response-text (call! "visualize_query" sid {:query_handle handle}))
                                  "source-table"))))))))

;; not ^:parallel: mt/with-model-cleanup on the shared query-handle table
(deftest visualize-query-fresh-query-mints-handle-test
  (mt/with-current-user (mt/user->id :rasta)
    (mt/with-model-cleanup [:model/McpQueryHandle]
      (let [sid  (str (random-uuid))
            uid  (mt/user->id :rasta)
            body (payload (call! "visualize_query" sid {:query  (orders-query)
                                                        :prompt "show me orders"}))]
        (testing "GHY-4157: an inline query mints a handle instead of echoing the query back"
          (is (string? (:query_handle body)))
          (is (not (contains? body :query))))
        (testing "GHY-4157: the minted handle resolves to the query that was visualized"
          (let [{:keys [query prompt]} (v2.queries/resolve-query-handle! sid uid (:query_handle body))]
            (is (some? (get-in query [:stages 0 :source-table])))
            (testing "and carries the prompt for the visualization feedback flow"
              (is (= "show me orders" prompt)))))))))

(deftest visualize-query-rejects-fresh-query-that-wont-run-test
  (mt/with-current-user (mt/user->id :rasta)
    (let [mp     (lib-be/application-database-metadata-provider (mt/id))
          orders (lib/query mp (lib.metadata/table mp (mt/id :orders)))]
      (mt/with-temp [:model/Card {metric-id :id} {:type :metric :dataset_query (lib/aggregate orders (lib/count))}]
        (testing "BOT-2391: a fresh query that the query processor rejects returns an error with recovery advice"
          (doseq [[description stage rejection]
                  [["a number column compared to text"
                    {:filters [["=" {} ["field" {} (mt/id :orders :total)] "abc"]]}
                    (str "\"Error filtering against :type/Float Field: unable to parse String \\\"abc\\\" "
                         "to a :type/Float\"")]
                   ["a metric used in a filter"
                    {:aggregation [["count" {}]]
                     :filters     [[">" {} ["metric" {} metric-id] 100]]}
                    (str "Metabase could not expand a metric reference. Check that it is in an aggregation and "
                         "applies to this stage's source.")]]]
            (testing description
              (is (= (str "Metabase could not prepare this query to run: " rejection "\n"
                          "Fix that part of the query and retry.")
                     (error-text (call! "visualize_query" (str (random-uuid))
                                        {:query {:lib/type "mbql/query"
                                                 :stages   [(merge {:lib/type     "mbql.stage/mbql"
                                                                    :source-table (mt/id :orders)}
                                                                   stage)]}})))))))))))

;; not ^:parallel: changes the shared venues table
(deftest visualize-query-refuses-model-over-inactive-table-test
  (mt/with-temp [:model/Card {model-id :id} {:type          :model
                                             :dataset_query (let [mp (mt/metadata-provider)]
                                                              (lib/query mp (lib.metadata/table mp (mt/id :venues))))}]
    (mt/with-temp-vals-in-db :model/Table (mt/id :venues) {:active false}
      (mt/with-current-user (mt/user->id :rasta)
        (is (= (str "A table that this query reads is no longer active, so the query cannot run.\n"
                    "Tell the user why the query cannot run. "
                    "Do not retry with another query on the same data. "
                    "If the query joins other data, a query without it may still run.")
               (error-text (call! "visualize_query" (str (random-uuid))
                                  {:query {:lib/type "mbql/query"
                                           :stages   [{:lib/type "mbql.stage/mbql", :source-card model-id}]}}))))))))

;; not ^:parallel: changes the shared data permissions
(deftest visualize-query-refuses-handle-that-lost-access-test
  (mt/with-premium-features #{}
    (mt/with-model-cleanup [:model/McpQueryHandle]
      (let [sid     (str (random-uuid))
            uid     (mt/user->id :rasta)
            handles (mt/with-current-user uid
                      {"MBQL 5"      (mint-mbql-handle! sid uid)
                       "legacy MBQL" (v2.queries/mint-query-handle!
                                      sid uid
                                      (u/encode-base64
                                       (json/encode {:type     "query"
                                                     :database (mt/id)
                                                     :query    {:source-table (mt/id :orders)}})))})]
        (testing "the handles are accepted while the user can run their queries"
          (mt/with-current-user uid
            (doseq [[shape handle] handles]
              (testing shape
                (is (= handle (:query_handle (payload (call! "visualize_query" sid {:query_handle handle})))))))))
        (mt/with-no-data-perms-for-all-users!
          (mt/with-current-user uid
            (doseq [[shape handle] handles]
              (testing shape
                (is (str/includes? (error-text (call! "visualize_query" sid {:query_handle handle}))
                                   "Tell the user that they need access to that data."))))))))))

;; not ^:parallel: mt/with-model-cleanup on the shared query-handle table
(deftest visualize-query-rejects-display-test
  ;; `display` was accepted, enum-validated and echoed, but no renderer ever read it, and
  ;; `mcp_query_handle` has no column to carry it — so on the documented preferred path (mint by
  ;; `query`, then re-visualize by `query_handle`) the chart type was silently lost. Rather than
  ;; advertise a knob that does nothing, the argument is gone until it can be honored end to end.
  ;; GHY-4451 restores it; that work must delete this test rather than route around it.
  (mt/with-current-user (mt/user->id :rasta)
    (mt/with-model-cleanup [:model/McpQueryHandle]
      (let [sid    (str (random-uuid))
            handle (mint-mbql-handle! sid (mt/user->id :rasta))]
        (testing "GHY-4157: display is rejected outright, not accepted and dropped"
          (is (str/includes? (error-text (call! "visualize_query" sid {:query_handle handle
                                                                       :display      "bar"}))
                             "Invalid arguments")))
        (testing "GHY-4157: the payload carries the handle and nothing that pretends to be a chart type"
          (is (not (contains? (payload (call! "visualize_query" sid {:query_handle handle}))
                              :display))))))))

;; not ^:parallel: mt/with-model-cleanup on the shared query-handle table
(deftest visualize-query-accepts-native-handle-test
  (mt/with-current-user (mt/user->id :rasta)
    (mt/with-model-cleanup [:model/McpQueryHandle]
      (let [sid    (str (random-uuid))
            mp     (lib-be/application-database-metadata-provider (mt/id))
            handle (v2.queries/mint-query-handle!
                    sid (mt/user->id :rasta)
                    (v2.queries/encode-serialized-query
                     (lib/prepare-for-serialization
                      (lib/native-query mp "SELECT 1 AS n"))))]
        (testing "GHY-4157: an execute_sql handle is visualizable — native results are charts too"
          (is (= handle (:query_handle (payload (call! "visualize_query" sid {:query_handle handle}))))))))))

(deftest visualize-query-input-exclusivity-test
  (mt/with-current-user (mt/user->id :rasta)
    (let [sid (str (random-uuid))]
      (testing "GHY-4157: neither input names both affordances"
        (let [message (error-text (call! "visualize_query" sid {}))]
          (is (str/includes? message "exactly one"))
          (is (str/includes? message "query_handle"))
          (is (str/includes? message "query"))))
      (testing "GHY-4157: both inputs is a teaching error, not a silent precedence rule"
        (is (str/includes? (error-text (call! "visualize_query" sid {:query        (orders-query)
                                                                     :query_handle (str (random-uuid))}))
                           "exactly one"))))))

(deftest visualize-query-rejects-inline-native-test
  (mt/with-current-user (mt/user->id :rasta)
    (let [sid (str (random-uuid))
          mp  (lib-be/application-database-metadata-provider (mt/id))]
      (testing "GHY-4157: inline `query` is MBQL 5 only, matching execute_query — SQL arrives by handle"
        (is (dispatch-error? (call! "visualize_query" sid
                                    {:query (lib/prepare-for-serialization
                                             (lib/native-query mp "SELECT 1 AS n"))})))))))

(deftest visualize-query-unknown-handle-test
  (mt/with-current-user (mt/user->id :rasta)
    (testing "GHY-4157: an unknown handle names the recovery path"
      (is (str/includes? (error-text (call! "visualize_query" (str (random-uuid))
                                            {:query_handle (str (random-uuid))}))
                         "run the query again")))))

;; not ^:parallel: mt/with-model-cleanup on the shared query-handle table
(deftest visualize-query-handle-is-user-scoped-test
  (mt/with-model-cleanup [:model/McpQueryHandle]
    (let [sid    (str (random-uuid))
          handle (mt/with-current-user (mt/user->id :crowberto)
                   (mint-mbql-handle! sid (mt/user->id :crowberto)))]
      (testing "GHY-4157: another user's handle is not resolvable — the handle is not a bearer credential"
        (mt/with-current-user (mt/user->id :rasta)
          (is (dispatch-error? (call! "visualize_query" sid {:query_handle handle}))))))))

;;; -------------------------------------------- render_drill_through ----------------------------------------------

;; not ^:parallel: mt/with-model-cleanup on the shared query-handle table
(deftest render-drill-through-test
  (mt/with-current-user (mt/user->id :rasta)
    (mt/with-model-cleanup [:model/McpQueryHandle]
      (let [sid     (str (random-uuid))
            handle  (mint-mbql-handle! sid (mt/user->id :rasta))
            outcome (call! "render_drill_through" sid {:query_handle handle})
            body    (payload outcome)]
        (testing "GHY-4157: the drill handle the iframe minted is echoed for the iframe to resolve"
          (is (= {:query_handle handle} body)))
        (testing "GHY-4544: the text mirrors the payload as JSON, then the steering line"
          (is (= (str (json/encode {:query_handle handle})
                      "\nSent the visualization to the client to display inline. You cannot see it. You may say briefly that you sent it, but do not say it is shown or above, or describe what it looks like; rows you fetched with an execute tool are fine to discuss. Stop here — do not call an execute tool unless the user asks or says no chart appeared, and do not tell the user to switch display types or open a Metabase panel or sidebar.")
                 (response-text outcome))))))))

;; not ^:parallel: mt/with-model-cleanup on the shared query-handle table
(deftest render-drill-through-accepts-iframe-minted-handle-test
  ;; The iframe mints drill handles from the SDK's `dataset_query` (legacy MBQL 4: no `:stages`),
  ;; not from the serialized shape v2's execute tools mint. Resolving these through the execute
  ;; path's guards would reject every real drill-through, so both UI tools read the store raw.
  (mt/with-current-user (mt/user->id :rasta)
    (mt/with-model-cleanup [:model/McpQueryHandle]
      (let [sid           (str (random-uuid))
            legacy-query  {:type "query" :database (mt/id) :query {:source-table (mt/id :orders)}}
            handle        (v2.queries/mint-query-handle!
                           sid (mt/user->id :rasta)
                           (u/encode-base64 (json/encode legacy-query)))]
        (testing "GHY-4157: a drill handle carrying the iframe's legacy dataset_query renders"
          (is (= {:query_handle handle}
                 (payload (call! "render_drill_through" sid {:query_handle handle})))))
        (testing "GHY-4157: and the same handle is visualizable directly"
          (is (= {:query_handle handle}
                 (payload (call! "visualize_query" sid {:query_handle handle})))))))))

(deftest render-drill-through-unknown-handle-test
  (mt/with-current-user (mt/user->id :rasta)
    (testing "GHY-4157: an unknown drill handle is a teaching error, not an empty visualization"
      (is (str/includes? (error-text (call! "render_drill_through" (str (random-uuid))
                                            {:query_handle (str (random-uuid))}))
                         "not found")))))

(deftest render-drill-through-requires-handle-test
  (mt/with-current-user (mt/user->id :rasta)
    (testing "GHY-4157: query_handle is required — the tool never runs a query of its own"
      (is (str/includes? (error-text (call! "render_drill_through" (str (random-uuid)) {}))
                         "Invalid arguments")))))

;;; ------------------------------------------------ Client gating -------------------------------------------------

(deftest mcp-app-ui-extension-gating-test
  (testing "GHY-4157: MCP Apps tools are hidden from clients that cannot render an iframe.
            Asserted per-tool rather than by set equality: the list holds every other tool too."
    (let [visible (fn [options] (set (map :name (registry/list-tools options))))
          with-ui (visible {:supports-mcp-ui? true})
          no-ui   (visible {:supports-mcp-ui? false})]
      (doseq [tool-name ["visualize_query" "render_drill_through"]]
        (testing tool-name
          (is (contains? with-ui tool-name))
          (is (not (contains? no-ui tool-name)))))))
  (testing "GHY-4157: calling one from an incapable client says what the client is missing"
    (mt/with-current-user (mt/user->id :rasta)
      (let [message (error-text (call! "visualize_query" (str (random-uuid))
                                       {:query_handle (str (random-uuid))}
                                       {:supports-mcp-ui? false}))]
        (testing "GHY-4544: the tool name and extension label are quoted"
          (is (= (str "\"visualize_query\" requires a client that supports \"MCP Apps UI\".\n"
                      "Reconnect from a client that advertises text/html;profile=mcp-app.")
                 message)))))))

(deftest scope-gating-test
  (mt/with-current-user (mt/user->id :rasta)
    (testing "GHY-4157: the MCP Apps tools are scope-gated — a token without `agent:query:run` is
              refused before the handle is ever looked up. Rendering a chart is what running a query
              looks like on screen, so they share the execute tools' scope rather than carrying one
              of their own."
      (doseq [tool-name ["visualize_query" "render_drill_through"]]
        (testing tool-name
          (is (str/includes? (-> (registry/call-tool #{"agent:content:read"} (str (random-uuid))
                                                     tool-name {:query_handle (str (random-uuid))}
                                                     mcp-ui-client)
                                 response-text)
                             "Insufficient scope")))))))

;;; ------------------------------------------------- Manifest -----------------------------------------------------

(deftest ui-tool-manifest-test
  (let [by-name (into {} (map (juxt :name identity))
                      (registry/list-tools mcp-ui-client))]
    (testing "GHY-4157: each UI tool points the host at the iframe shell it renders into"
      (is (= v2.resources/visualize-query-uri
             (get-in by-name ["visualize_query" :_meta :ui :resourceUri])))
      (is (= v2.resources/render-drill-through-uri
             (get-in by-name ["render_drill_through" :_meta :ui :resourceUri]))))
    (testing "GHY-4157: distinct resource URIs — a host that dedupes mounted iframes by URI would drop the second"
      (is (not= v2.resources/visualize-query-uri v2.resources/render-drill-through-uri)))
    (testing "GHY-4157: the published output schema documents the handle the iframe resolves"
      (is (= [:query_handle]
             (get-in by-name ["render_drill_through" :outputSchema :required])))
      (is (contains? (get-in by-name ["visualize_query" :outputSchema :properties]) :query_handle)))))

(deftest tool-and-resource-scopes-agree-test
  (testing "GHY-4157: the scope that calls a tool is the scope that reads the iframe it renders — a token holding one always holds the other"
    (mt/with-current-user (mt/user->id :rasta)
      (doseq [[tool-name uri] {"visualize_query"      v2.resources/visualize-query-uri
                               "render_drill_through" v2.resources/render-drill-through-uri}]
        (let [scope     (v2.resources/resource-scope uri)
              only-this #{scope}]
          (is (some? scope) (str uri " is registered with a scope"))
          (testing (str tool-name " is callable by that same token")
            ;; An unknown handle: the call gets past scope and extension gating to the handle
            ;; lookup, which is the point — a scope rejection would read "Insufficient scope".
            (is (not (str/includes? (-> (registry/call-tool only-this (str (random-uuid)) tool-name
                                                            {:query_handle (str (random-uuid))}
                                                            mcp-ui-client)
                                        response-text)
                                    "Insufficient scope"))))
          (testing (str tool-name " gets a credential in the shell it points at")
            ;; Any token reads a shell, so `:ok` alone proves nothing: the scope is what earns the credential.
            (let [credential (delay "test-ui-credential")
                  result     (mcp.ui-resource/with-fallback-template
                               (v2.resources/read-resource uri only-this {:ui-credential credential}))]
              (is (= :ok (:status result)))
              (is (realized? credential))
              (is (str/includes? (-> result :contents first :text) "test-ui-credential")))))))))

;;; ------------------------------------------------- Resources ----------------------------------------------------

(deftest resource-scopes-are-advertised-test
  (testing "GHY-4157: every v2 resource scope is in the MCP scope list"
    (is (seq (v2.resources/resource-scopes)) "No scopes in registered resources in MCP")
    (let [accepted (set (mcp.core/v2-scopes))]
      (doseq [scope (v2.resources/resource-scopes)]
        (is (contains? accepted scope) scope)))))

(deftest resources-scope-gating-test
  (testing "GHY-4543: resources/list lists every resource regardless of scope"
    (is (= #{v2.resources/visualize-query-uri v2.resources/render-drill-through-uri
             v2.resources/fields-catalog-uri}
           (set (map :uri (:resources (v2.resources/list-resources)))))))
  (mcp.ui-resource/with-fallback-template
    (let [read-with (fn [uri token-scopes]
                      (let [credential (delay "test-ui-credential")
                            result     (v2.resources/read-resource uri token-scopes {:ui-credential credential})]
                        {:status  (:status result)
                         :text    (-> result :contents first :text)
                         :minted? (realized? credential)}))]
      (testing "GHY-4543: a shell reads without its scope, but its credential is neither embedded nor forced"
        (doseq [uri [v2.resources/visualize-query-uri v2.resources/render-drill-through-uri]]
          (let [{:keys [status text minted?]} (read-with uri #{"agent:content:read"})]
            (is (= :ok status) uri)
            (is (not (str/includes? text "test-ui-credential")) uri)
            (is (false? minted?) uri))))
      (testing "GHY-4250: the v0.62 per-shell leaves went out with the v1 resources they gated, so a
                still-live token carrying one earns no credential — a bare grant matches only itself"
        (doseq [grant ["agent:viz:mcp-ui:query" "agent:viz:mcp-ui:drill-through"]
                uri   [v2.resources/visualize-query-uri v2.resources/render-drill-through-uri]]
          (is (false? (:minted? (read-with uri #{grant}))) (str grant " -> " uri))))
      (testing "a token holding the shell's scope gets the credential embedded"
        (let [{:keys [text minted?]} (read-with v2.resources/visualize-query-uri viz-scopes)]
          (is (str/includes? text "test-ui-credential"))
          (is (true? minted?))))
      (testing "GHY-4942: the unrestricted sentinel a cookie session binds, or a nil scope set, earns no credential"
        (doseq [token-scopes [#{:metabase.api.macros.scope/unrestricted} nil]]
          (let [{:keys [text minted?]} (read-with v2.resources/visualize-query-uri token-scopes)]
            (is (not (str/includes? text "test-ui-credential")) (pr-str token-scopes))
            (is (false? minted?) (pr-str token-scopes)))))
      (testing "GHY-4942: a wildcard does not cover the shell's scope, so it earns no credential"
        (doseq [token-scopes [#{"agent:*"} #{"agent:query:*"} #{"*"}]]
          (is (false? (:minted? (read-with v2.resources/visualize-query-uri token-scopes)))
              (pr-str token-scopes))))
      (testing "GHY-4543: a data resource is denied without its scope, naming the scope so the transport can
                challenge for it"
        (is (= {:status :scope-denied :required-scope "agent:content:read"}
               (v2.resources/read-resource v2.resources/fields-catalog-uri #{"agent:query:run"} {}))))
      (testing "GHY-4939: the fields catalog reads with agent:content:read, and a data resource mints no credential"
        (let [{:keys [status minted?]} (read-with v2.resources/fields-catalog-uri #{"agent:content:read"})]
          (is (= :ok status))
          (is (false? minted?))))
      (testing "GHY-4157: an unknown URI is not found"
        (is (= :not-found (:status (read-with "ui://metabase/nope.html" viz-scopes))))))))

(deftest resource-read-renders-iframe-shell-test
  (mcp.ui-resource/with-fallback-template
    (testing "GHY-4157: the shell carries the scoped UI credential the iframe authenticates with"
      (let [result (v2.resources/read-resource v2.resources/visualize-query-uri
                                               viz-scopes
                                               {:ui-credential "test-ui-credential"
                                                :session-id    "test-session-id"})
            {:keys [text mimeType _meta]} (first (:contents result))]
        (is (= :ok (:status result)))
        (is (= "text/html;profile=mcp-app" mimeType))
        (is (str/includes? text (json/encode "test-ui-credential")))
        (testing "and the host gets the sandbox CSP block it needs to render it"
          (is (contains? (:ui _meta) :csp))
          (is (true? (get-in _meta [:ui :prefersBorder]))))))
    (testing "GHY-4157: the two shells hash differently — a CDN that dedupes by body would drop one"
      (let [render (fn [uri] (-> (v2.resources/read-resource uri viz-scopes {}) :contents first :text))]
        (is (not= (render v2.resources/visualize-query-uri)
                  (render v2.resources/render-drill-through-uri)))))))

;;; ------------------------------------------ End-to-end contract -------------------------------------------------

;; The other tests in this namespace stop at `registry/call-tool`'s return map — one side of a
;; two-sided contract. That is why a suite this size stayed green while both tools rendered a
;; permanent spinner: nothing asserted the emitted payload was one the iframe could act on.
;;
;; This test walks the whole loop instead: mint a handle, call the tool, then resolve the handle the
;; tool returned over the same credential-authenticated route the iframe uses. It fails if the
;; resolve endpoint is deleted, if the allowlist entry that admits it is removed, or if the tool
;; stops emitting the key the iframe reads.

(def ^:private ui-app-payload-keys
  "The keys `useMcpApp.tsx` destructures out of `structuredContent`. `query` is v1's inline shape;
   `query_handle` is v2's. The iframe short-circuits unless it finds one of them, so a payload
   carrying neither renders nothing at all."
  #{:query :query_handle})

;; not ^:parallel: mt/with-model-cleanup on the shared query-handle table
(deftest visualize-query-payload-resolves-over-the-callback-route-test
  (oauth-server.tu/with-access-token-id [token-id (mt/user->id :crowberto)]
    (testing "GHY-4157: the handle visualize_query emits is resolvable by the iframe that receives it"
      (mt/with-model-cleanup [:model/McpQueryHandle]
        (let [user-id (mt/user->id :crowberto)]
          (mt/with-current-user user-id
            (let [sid        (str (random-uuid))
                  minted     (mint-mbql-handle! sid user-id)
                  body       (payload (call! "visualize_query" sid {:query_handle minted}))
                  credential (mcp.session/issue-ui-credential sid user-id token-id #{"agent:query:run"})]
              (testing "the payload names a query in a shape the iframe reads"
                (is (seq (filter (set (keys body)) ui-app-payload-keys))
                    (str "structuredContent has no key useMcpApp.tsx acts on: " (pr-str (keys body)))))
              (testing "and resolving that handle over the callback route yields the query"
                (let [{:keys [status body]}
                      (client/client-full-response
                       :get 200 (str "embed-mcp/queries/" (:query_handle body))
                       {:request-options {:headers {"x-metabase-mcp-ui-auth" credential
                                                    "mcp-session-id" sid}}})]
                  (is (= 200 status))
                  (is (string? (:query body))
                      "the iframe needs a base64 query to build a card from"))))))))))

;; not ^:parallel: mt/with-model-cleanup on the shared query-handle table
(deftest render-drill-through-payload-resolves-over-the-callback-route-test
  (oauth-server.tu/with-access-token-id [token-id (mt/user->id :crowberto)]
    (testing "GHY-4157: a drill handle survives the round trip the iframe makes"
      (mt/with-model-cleanup [:model/McpQueryHandle]
        (let [user-id (mt/user->id :crowberto)]
          (mt/with-current-user user-id
            (let [sid        (str (random-uuid))
                  ;; The shape `POST /api/embed-mcp/drills` mints: legacy dataset_query, no prompt.
                  drill      (mcp.session/store-handle! sid user-id "ZW5jb2RlZA==")
                  body       (payload (call! "render_drill_through" sid {:query_handle drill}))
                  credential (mcp.session/issue-ui-credential sid user-id token-id #{"agent:query:run"})]
              (is (= drill (:query_handle body)))
              (is (=? {:status 200 :body {:query "ZW5jb2RlZA=="}}
                      (client/client-full-response
                       :get 200 (str "embed-mcp/queries/" (:query_handle body))
                       {:request-options {:headers {"x-metabase-mcp-ui-auth" credential
                                                    "mcp-session-id" sid}}}))))))))))

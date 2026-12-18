(ns metabase.mcp.v2.registry
  "The v2 MCP tool registry.
  Define tools with [[deftool]], discover them with [[list-tools]], and invoke them with [[call-tool]].
  Discovery filters tools by group policy and advertised client extensions.
  Calls enforce group policy, token scopes, client extensions, and the original Malli argument schema."
  (:require
   [clojure.string :as str]
   [malli.error :as me]
   [metabase.ai-tracing.core :as ait]
   [metabase.api-scope.core :as api-scope]
   [metabase.api.common :as api]
   [metabase.api.macros.defendpoint.tools-manifest :as tools-manifest]
   [metabase.lib-be.core :as lib-be]
   [metabase.mcp.permissions :as mcp.perms]
   [metabase.mcp.scope :as mcp.scope]
   [metabase.mcp.ui-resource :as mcp.ui-resource]
   [metabase.mcp.usage :as mcp.usage]
   [metabase.mcp.v2.common :as common]
   [metabase.mcp.v2.message :as message]
   [metabase.util :as u]
   [metabase.util.i18n :as i18n]
   [metabase.util.json :as json]
   [metabase.util.malli.registry :as mr]))

(set! *warn-on-reflection* true)

;;; ------------------------------------------------ Registration --------------------------------------------------

(defonce ^:private tools*
  (atom {}))

;; Regenerating the manifest is slow. This atom stores a cache.
(defonce ^:private manifest-cache
  (atom nil))

(def ^:private default-accesses
  "What a tool's `:default-access` may be: whether a group without an entry for the tool may use it."
  #{:allowed :denied})

(defn- object-schema?
  [schema]
  (some #{"object"} (u/one-or-many (:type schema))))

(defn- literal-string-schema?
  "Whether a non-union schema permits literal strings."
  [schema]
  (cond
    (:type schema)            (some #{"string"} (u/one-or-many (:type schema)))
    (contains? schema :const) (string? (:const schema))
    (contains? schema :enum)  (some string? (:enum schema))
    :else                    true))

(defn- accepts-array?
  "Whether the JSON Schema property has an array alternative."
  [property]
  (some #(some #{"array"} (u/one-or-many (:type %)))
        (tree-seq :anyOf :anyOf property)))

(defn- json-string-object-schema
  [input-schema object-keys]
  (reduce (fn [schema k]
            (update-in schema [:properties k]
                       (fn [property]
                         {:type        "string"
                          :description (str (:description property)
                                            (if (accepts-array? property)
                                              " For this client, encode the query object or clause array as a JSON string."
                                              " For this client, encode the full query object as a JSON string."))})))
          input-schema
          object-keys))

(defn- argument-schemas
  "Derive input schemas for args, encoding the declared object-keys as JSON text for classic Copilot."
  [args object-keys]
  (let [input-schema    (tools-manifest/malli->json-schema args)
        standard-schema (tools-manifest/standard-tool-input-schema input-schema)
        object-keys     (or object-keys #{})]
    (when-not (and (set? object-keys) (every? keyword? object-keys))
      (throw (ex-info ":json-string-object-args must be a set of argument keywords."
                      {:json-string-object-args object-keys})))
    (doseq [k object-keys]
      (let [property (get-in standard-schema [:properties k])
            branches (when property (tree-seq :anyOf :anyOf property))]
        (when-not (and (some object-schema? branches)
                       (not-any? literal-string-schema? (remove :anyOf branches)))
          (throw (ex-info ":json-string-object-args must name arguments accepting objects but no literal strings."
                          {:argument k})))))
    {:input-schema    input-schema
     :standard-schema standard-schema
     :object-keys     object-keys}))

(defn register-tool!
  "Register a v2 tool definition.

  Does basic validation of arguments and throws when invalid."
  [{tool-name :name :keys [scope description args handler default-access renamed-from] :as tool}]
  (when (str/blank? tool-name)
    (throw (ex-info "v2 MCP tool registered without a :name" {:tool tool})))
  (doseq [[k v] {:scope scope :description description}]
    (when-not (and (string? v) (not (str/blank? v)))
      (throw (ex-info (format "v2 MCP tool %s registered without a %s string" tool-name k)
                      {:tool-name tool-name k v}))))
  (when-not args
    (throw (ex-info (format "v2 MCP tool %s registered without an :args Malli schema" tool-name)
                    {:tool-name tool-name})))
  (when-not (ifn? handler)
    (throw (ex-info (format "v2 MCP tool %s registered without a :handler fn" tool-name)
                    {:tool-name tool-name})))
  ;; Dispatch gates on :required-extensions, so a misspelled key (:require-extensions,
  ;; :requires-extension) would silently disable the gate — reject unknown keys loudly instead.
  (when-let [unknown (seq (remove #{:name :scope :description :args :handler :annotations
                                    :output-schema :required-extensions :title :_meta
                                    :default-access :renamed-from :json-string-object-args}
                                  (keys tool)))]
    (throw (ex-info (format "v2 MCP tool %s registered with unknown option(s) %s" tool-name (vec unknown))
                    {:tool-name tool-name :unknown-keys (vec unknown)})))
  (when-not (default-accesses default-access)
    (throw (ex-info (format "v2 MCP tool %s registered without a :default-access of :allowed or :denied" tool-name)
                    {:tool-name tool-name :default-access default-access})))
  (when (contains? tool :renamed-from)
    (when-not (and (vector? renamed-from) (seq renamed-from) (not-any? str/blank? renamed-from))
      (throw (ex-info (format "v2 MCP tool %s :renamed-from must be a non-empty vector of former names" tool-name)
                      {:tool-name tool-name :renamed-from renamed-from}))))
  ;; Only the extensions a client can actually advertise are gateable: an unknown keyword is never in
  ;; `ui-resource/supported-extensions`'s output, so the tool would be hidden from and refused to every
  ;; client forever, with no error to say why.
  (when (contains? tool :required-extensions)
    (let [exts (:required-extensions tool)]
      (when-not (and (set? exts) (every? keyword? exts))
        (throw (ex-info (format "v2 MCP tool %s :required-extensions must be a set of keywords" tool-name)
                        {:tool-name tool-name :required-extensions exts})))
      (when-let [unknown (seq (remove mcp.ui-resource/known-extensions exts))]
        (throw (ex-info (format "v2 MCP tool %s requires unknown client extension(s) %s — no client can satisfy them"
                                tool-name (vec unknown))
                        {:tool-name tool-name :unknown-extensions (vec unknown)})))))
  ;; Fail at load time (not first list) on a schema strict clients can't consume.
  (tools-manifest/assert-optional-fields-nullable! args tool-name)
  ;; The registry is keyed by public name, so a second definition claiming an existing name would
  ;; silently shadow the first, with load order deciding which one `tools/call` reaches. Compared by the
  ;; handler var's fully-qualified symbol, not by identity: reloading a tool namespace (REPL,
  ;; tools.namespace refresh) mints a fresh var for the same name, which an identity check would reject.
  (let [handler-sym (fn [h] (when (var? h) (symbol h)))]
    (when-let [existing (get @tools* tool-name)]
      (when-not (= (handler-sym (:handler existing)) (handler-sym handler))
        (throw (ex-info (format "v2 MCP tool %s is already registered by a different handler" tool-name)
                        {:tool-name tool-name})))))
  ;; Metadata keeps derived schemas out of the validated option keys when a tool is registered again.
  (swap! tools* assoc tool-name
         (with-meta tool (assoc (meta tool) ::argument-schemas
                                (argument-schemas args (:json-string-object-args tool)))))
  ;; flush cache to allow for repl/test redefinition.
  (reset! manifest-cache nil)
  tool-name)

(defmacro deftool
  "Define and register a v2 MCP tool.

    (deftool echo
      \"Echo the message back.\"
      {:name           \"echo\"
       :scope          metabot.scope/agent-content-read
       :default-access :allowed
       :annotations    {:readOnlyHint true}
       :args           [:map …]}
      [arguments context]
      …)

   `description` is both the handler's docstring and the tool description published by tools/list.

   Defines `handler-sym` via `defn` with two arguments:
   - `arguments` - will be schema validated
   - `context` - a map of
     - `:session-id`
     - `:token-scopes`
     - `:client-info`
     - `:request-context`

   `opts` is a map of:
   - `:name` - the mcp public-facing name of the tool
   - `:scope` - the required scope for the tool, published as `securitySchemes`
   - `:default-access` - `:allowed` or `:denied`: whether a permissions group whose admin has not said
     yes or no to this tool may use it. Group rows are keyed by tool name, so a new tool gets exactly
     this until an admin overrides it
   - `:renamed-from` - _optional_ - vector of the tool's former names. A group's stored yes or no under
     a former name still applies to the tool, and the admin API presents it under the current name;
     without it a rename silently discards every admin's choice for the tool
   - `:annotations` - _optional_ - overrides for the default annotations
   - `:args` - malli schema for the arguments, published as `inputSchema`
   - `:json-string-object-args` - _optional_ - set of query argument keys published as JSON text for classic Copilot.
     These accept full query objects and any clause arrays their schemas allow, and must not accept literal strings.
   - `:output-schema` - _optional_ - malli schema for the structured output, published as `outputSchema`
   - `:required-extensions` - _optional_ - set of client extensions (e.g. `:mcp-app-ui`) the tool
     needs to render. Clients that don't advertise one don't see the tool listed and get a
     teaching error if they call it anyway — but the advertisement is unauthenticated, so this is
     a hint that spares incapable clients an unrenderable tool, not an authorization boundary.
     `:scope` is the boundary; a tool gated only by an extension is a tool with no gate.
   - `:title` - _optional_ - human-readable display name, published alongside `:name` for clients
     that show one; without it clients fall back to the raw tool name
   - `:_meta` - _optional_ - map published verbatim on the tool entry, carrying client-specific
     hints outside the MCP tool schema (e.g. `{:ui {:visibility [\"app\"]}}` to mark a tool as one
     the app calls for itself rather than one the model should choose)

   Handlers return MCP content (see [[metabase.mcp.v2.common/success-content]]) or throw a teaching error."
  [handler-sym description opts argv & body]
  (assert (and (vector? argv)
               (= 2 (count argv))))
  `(do
     (defn ~handler-sym ~description ~argv ~@body)
     ;; Register the var (not the fn value) so re-evaluating the handler in the REPL — or
     ;; redefining it in a test — takes effect without re-registering.
     (register-tool! (assoc ~opts :description ~description :handler (var ~handler-sym)))))

(defn registered-scopes
  "The scopes from registered tools.

  All scopes must also be registered via `defscope`."
  []
  (into #{}
        (map :scope)
        (vals @tools*)))

(defn- first-sentence
  "The opening sentence of a tool `description`, ending in a period."
  [description]
  (let [flat     (str/replace description #"\s+" " ")
        sentence (first (str/split flat #"(?<!\be\.g|\bi\.e)\.\s+" 2))]
    (cond-> sentence
      (not (str/ends-with? sentence ".")) (str "."))))

(defn- app-only?
  "Whether `tool` is called only by an MCP App iframe, never by the model, like `refresh_ui_credential`."
  [tool]
  (= ["app"] (get-in tool [:_meta :ui :visibility])))

(defn- tool-allowed?
  "Whether `policy` lets its user use `tool`. An app-only tool has no row on the admin's grid: it is allowed while
   the policy allows any MCP Apps tool, since those are what call it."
  [policy tool]
  (if (app-only? tool)
    (boolean (some #(and (seq (:required-extensions %))
                         (not (app-only? %))
                         (mcp.perms/tool-allowed? policy %))
                   (vals @tools*)))
    (mcp.perms/tool-allowed? policy tool)))

(defn tool-catalog
  "Every registered tool an admin can allow or deny, as `{:name :scope :description :default_access}`, sorted by
   scope then name; `:description` is the first sentence of the tool's own and `:default_access` is `\"allowed\"` or
   `\"denied\"`. App-only tools are left out, since [[tool-allowed?]] derives their access."
  []
  (->> (vals @tools*)
       (remove app-only?)
       (map (fn [{:keys [default-access] :as tool}]
              (-> (select-keys tool [:name :scope :description])
                  (update :description first-sentence)
                  (assoc :default_access (name default-access)))))
       (sort-by (juxt :scope :name))
       vec))

(defn renamed-tool-names
  "Every former name a registered tool declares in `:renamed-from`, as `{former-name current-name}`."
  []
  (into {}
        (for [{tool-name :name :keys [renamed-from]} (vals @tools*)
              former renamed-from]
          [former tool-name])))

;;; ------------------------------------------------ Manifest ------------------------------------------------------

(def ^:private default-annotations
  "`readOnlyHint`, `destructiveHint`, and `openWorldHint` are always present — some MCP clients
   (e.g. the ChatGPT Apps SDK) reject tools that omit them.
   `openWorldHint` defaults to false because most tools stay inside the user's own Metabase.
   A tool that sends outside it sets it to true."
  {:readOnlyHint    false
   :destructiveHint false
   :openWorldHint   false})

(defn- with-required-permission
  "`description` preceded by a sentence naming the permission `scope` requires. `scope-label` is the scope's
   consent-screen description, or nil when it has none."
  [description scope scope-label]
  ;; First, so clients that truncate long descriptions keep it.
  (str "Requires the "
       (if scope-label
         (str "\"" scope-label "\" permission (" scope ").")
         (str scope " permission."))
       "\n\n" description))

(defn- security-schemes
  "The MCP tool `securitySchemes` declaring that a tool needs the OAuth `scope`."
  [scope]
  [{:type "oauth2" :scopes [scope]}])

(defn- tool->manifest-entry
  "The published manifest entry for `tool`; `scope-label` is as for [[with-required-permission]]."
  [{:keys [annotations output-schema description scope] :as tool} scope-label]
  (let [{:keys [input-schema standard-schema object-keys]} (::argument-schemas (meta tool))]
    (cond-> (assoc tool
                   :description                (with-required-permission description scope scope-label)
                   :securitySchemes            (security-schemes scope)
                   :inputSchema                (tools-manifest/strict-tool-input-schema input-schema)
                   ::standard-input-schema     standard-schema
                   ::json-string-object-schema (json-string-object-schema standard-schema object-keys)
                   :annotations                (merge default-annotations annotations))
      ;; No strict transform on outputs — that rewrite exists to satisfy OpenAI's strict-tool rules
      ;; for arguments the model produces, and outputs aren't constrained by them.
      output-schema (assoc :outputSchema (tools-manifest/malli->json-schema output-schema)))))

(defn english-scope-label
  "The consent-screen description registered for `scope`, in English, or nil."
  [scope]
  ;; Model-facing, and the manifest is cached for every caller — never the locale of whoever listed tools first.
  (binding [i18n/*user-locale* "en"]
    (some-> (api-scope/scope-description scope) str)))

(defn- generate-manifest
  []
  (->> (vals @tools*)
       (sort-by :name)
       (mapv #(tool->manifest-entry % (english-scope-label (:scope %))))))

(defn- manifest
  "Cached manifest entries for all registered tools."
  []
  (or @manifest-cache
      (reset! manifest-cache (generate-manifest))))

(defn list-tools
  "List tools allowed by the current user's group policy and the client extensions in `options`.
   Token scopes do not filter discovery; [[call-tool]] enforces them.
   The zero-argument form assumes MCP Apps support.
   Input schemas use OpenAI's strict form by default.
   Set `:standard-input-schemas?` for optional arguments that clients can omit.
   Set `:json-string-objects?` to publish declared query arguments as JSON strings for classic Copilot.
   Set `:json-string-tool-names` to select individual tools for JSON-text schemas."
  ([]
   ;; Full support because [[tools-hash]] has no session, so the hash must not depend on per-session capabilities.
   (list-tools {:supports-mcp-ui? true}))
  ([options]
   (let [supported (mcp.ui-resource/supported-extensions options)
         policy    (mcp.perms/policy-for-current-user)
         standard? (:standard-input-schemas? options)]
     (into []
           (comp
            ;; has all required extensions
            (filter #(empty? (mcp.ui-resource/missing-required-extensions % supported)))
            ;; the user's groups allow it
            (filter #(tool-allowed? policy %))
            (map #(cond-> %
                    standard? (assoc :inputSchema (::standard-input-schema %))
                    (or (:json-string-objects? options)
                        (contains? (:json-string-tool-names options) (:name %)))
                    (assoc :inputSchema (::json-string-object-schema %))))
            (map #(select-keys % [:name :title :description :inputSchema :outputSchema :annotations
                                  :securitySchemes :_meta])))
           (manifest)))))

(defn tools-hash
  "Stable 8-character hex hash of the tools listed for the current user; polled by the GET/SSE
   keepalive to emit `notifications/tools/list_changed` when the set changes (feature flips, an admin
   editing the user's group policy). Hashes the JSON encoding of the wire-visible schema, so the result
   never depends on Clojure's `hash` of non-data leaves."
  []
  (format "%08x"
          (hash (->> (list-tools)
                     (map (juxt :name :inputSchema :outputSchema))
                     (sort-by first)
                     json/encode))))

;;; ------------------------------------------------ Dispatch ------------------------------------------------------

(defn- validation-error-message
  "Validate `arguments` against the tool's Malli schema; returns a teaching-style message on failure, nil when
   valid."
  [schema arguments]
  (when-let [explanation ((mr/explainer schema) arguments)]
    (message/msg ["Invalid arguments: %s"] (common/humanize-detail (me/humanize explanation)))))

(defn insufficient-scope-message
  "The scope-denial error message refusing `action`, a message naming what was refused (e.g. `call tool:
   \"execute_sql\"`). Names the scope the action requires and the ones the token holds — both are in hand here,
   and a message that names only the tool leaves the caller with nothing to act on, against the server's own
   `initialize` instructions promising that a failed call always names its fix.

   `required` is a scope string."
  [action required token-scopes]
  (let [held (sort (filter string? token-scopes))]
    (if (seq held)
      (message/msg ["Insufficient scope to %s. Requires %s; your token holds %s."]
                   action required (common/list-message held))
      (message/msg ["Insufficient scope to %s. Requires %s; your token holds no scopes."]
                   action required))))

(defn insufficient-scope-detail
  "The `:insufficient-scope` detail of an error refusing `subject`, a tool name or resource URI, for want of
   `required-scope`: `{:required-scope ... :description ...}`."
  [subject required-scope]
  {:required-scope required-scope
   :description    (str subject " requires " required-scope
                        (when-let [label (english-scope-label required-scope)]
                          (str " (" label ")")))})

(def ^:private enable-tool-hint
  "The sentence closing every refusal of a tool the user's groups deny, naming who can enable it and where."
  (message/msg ["Ask an administrator to enable it under Admin > AI > Usage controls > MCP tools access."]))

(defn- group-policy-denial-message
  "The `tools/call` error for a tool `tool-name` the user's groups deny."
  [tool-name]
  (message/msg ["Tool %s is not enabled for your groups. %s"] tool-name enable-tool-hint))

(defn tool-denial
  "The refusal of `subject`, an action that is another tool's capability, such as storing raw SQL that `execute_sql`
   would run, when the current user's groups deny the tool registered as `tool-name`; nil when they allow it. An
   unregistered `tool-name` is denied to every caller but an unrestricted one."
  [tool-name subject]
  (let [policy (mcp.perms/policy-for-current-user)]
    (when-not (if-let [tool (get @tools* tool-name)]
                (tool-allowed? policy tool)
                (= mcp.perms/unrestricted-policy policy))
      (message/msg ["%s needs the %s tool, which is not enabled for your groups. %s"]
                   subject tool-name enable-tool-hint))))

(defn check-tool-allowed!
  "Throw a 403 teaching error with the [[tool-denial]] of `subject` when the current user's groups deny the tool
   registered as `tool-name`."
  [tool-name subject]
  (when-let [denial (tool-denial tool-name subject)]
    (common/throw-teaching-error denial {:status-code 403})))

(defn- decode-object-arguments
  [tool arguments]
  ;; Accept both representations regardless of session: clients may discover and call tools under different names.
  (let [{:keys [object-keys standard-schema]} (::argument-schemas (meta tool))]
    (reduce (fn [args k]
              (if (string? (get args k))
                (let [value  (try
                               (json/decode-document+kw (get args k))
                               (catch Exception _ ::invalid-json))
                      array? (accepts-array? (get-in standard-schema [:properties k]))]
                  (when-not (or (map? value) (and array? (vector? value)))
                    (common/throw-teaching-error
                     (if array?
                       (message/msg ["Invalid arguments: %s must be a JSON object or array encoded as a string."] (name k))
                       (message/msg ["Invalid arguments: %s must be a JSON object encoded as a string."] (name k)))
                     {::common/error-category :invalid-arguments}))
                  (assoc args k value))
                args))
            arguments
            object-keys)))

(defn- dispatch-tool-call
  [token-scopes session-id tool-name arguments options]
  (let [tool    (get @tools* tool-name)
        missing (mcp.ui-resource/missing-required-extensions
                 tool (mcp.ui-resource/supported-extensions options))]
    (cond
      (nil? tool)
      {:error {:code     common/error-code-method-not-found
               :category :unknown-tool
               :message  (if (nil? tool-name)
                           (message/msg ["The tool call is missing a tool name."])
                           (message/msg ["Unknown tool: %s"] tool-name))}}

      (not (map? (or arguments {})))
      {:error {:code     common/error-code-invalid-params
               :category :invalid-arguments
               :message  (message/msg ["Invalid arguments: expected a JSON object."])}}

      ;; Before the scope check, so a user their groups deny isn't sent to re-authorize for nothing.
      (not (tool-allowed? (mcp.perms/policy-for-current-user) tool))
      {:error {:code     common/error-code-invalid-request
               :category :permission-denied
               :message  (group-policy-denial-message tool-name)}}

      (not (mcp.scope/matches? token-scopes (:scope tool)))
      {:error {:code               common/error-code-invalid-request
               :category           :insufficient-scope
               :message            (insufficient-scope-message (message/msg ["call tool: %s"] tool-name)
                                                               (:scope tool) token-scopes)
               :insufficient-scope (insufficient-scope-detail tool-name (:scope tool))}}

      ;; Signed capability hints record what the client advertised; token scopes authorize the tool.
      ;; A UI tool the client can't render is a caller error, not a hidden tool: unlike the
      ;; scope case it stays listed for capable clients, so name what's missing.
      (seq missing)
      {:error {:code     common/error-code-invalid-params
               :category :unsupported-client
               :message  (mcp.ui-resource/missing-extensions-error tool-name missing)}}

      :else
      ;; Strict MCP clients (ChatGPT) send every declared property with `null` for the ones they
      ;; don't populate; stripping top-level nils at the boundary lets handlers treat missing and
      ;; null identically. Nested values are left alone.
      (try
        (let [arguments (decode-object-arguments tool (u/remove-nils (or arguments {})))]
          (if-let [message (validation-error-message (:args tool) arguments)]
            {:error {:code common/error-code-invalid-params :category :invalid-arguments :message message}}
            {:result ((:handler tool)
                      arguments
                      {:session-id      session-id
                       :token-scopes    token-scopes
                       :client-info     (:client-info options)
                       :request-context (:request-context options)})}))
        ;; Every failure is sanitized in one place: only deliberately caller-facing errors
        ;; surface their message; internal ones are logged and returned generically.
        (catch Exception e
          (if-let [required-scope (::common/required-scope (ex-data e))]
            {:error {:code               common/error-code-invalid-request
                     :category           :insufficient-scope
                     :message            (common/exception-message e)
                     :insufficient-scope (insufficient-scope-detail tool-name required-scope)}}
            {:result (common/->mcp-error-content e)}))))))

(defn call-tool
  "Dispatch a v2 MCP `tools/call`. Returns `{:error {:code ... :message ...}}`, with a [[message/msg]] message, when
   the registry rejects the request before dispatch, or `{:result mcp-content}` after handler execution. An
   argument decoder or handler can produce an MCP result carrying `:isError`.

   A scope refusal is always an `:error`, whether the registry's own gate or the handler (by throwing with a
   `::common/required-scope` in its ex-data) refuses, and carries
   `:insufficient-scope {:required-scope ... :description ...}`.

   Every call is recorded to `mcp_tool_call_log` (EE-only, best-effort) with its timing, success/error status, and on
   error the JSON-RPC `error_code`, the `error_category` ([[common/error-categories]]) and `error_message` (the
   latter gated/truncated by the writer)."
  ([token-scopes session-id tool-name arguments]
   (call-tool token-scopes session-id tool-name arguments {}))
  ([token-scopes session-id tool-name arguments options]
   (ait/with-tool-call {:ai/tool-name tool-name :ai/tool-args arguments}
     (let [start   (System/nanoTime)
           record! (fn [status error-code error-category error-message]
                     (mcp.usage/record-mcp-tool-call!
                      {:tool-name      tool-name
                       :user-id        api/*current-user-id*
                       :session-id     session-id
                       :status         status
                       :duration-ms    (quot (- (System/nanoTime) start) 1000000)
                       :error-code     error-code
                       :error-category (some-> error-category common/error-category->db)
                       :error-message  error-message
                       :client-info    (:client-info options)
                       :tenant-id      (some-> api/*current-user* deref :tenant_id)
                       :user-agent     (get-in options [:request-context :user-agent])
                       :ip-address     (get-in options [:request-context :ip-address])}))]
       (try
         (let [dispatched (lib-be/with-metadata-provider-cache
                            (dispatch-tool-call token-scopes session-id tool-name arguments options))
               {:keys [error result] :as outcome}
               ;; Classic Copilot omits compact single-number arrays like [18760] from model-visible text.
               ;; JSON whitespace preserves the value without changing the result's types or shape.
               (cond-> dispatched
                 (and (:classic-copilot-studio? options) (:result dispatched))
                 (update :result common/render-content {:pretty-json? true}))
               {result-error-code ::common/error-code result-error-category ::common/error-category} result]
           (if error
             (record! "error" (:code error) (:category error) (message/render (:message error)))
             (if (:isError result)
               (record! "error"
                        (or result-error-code common/error-code-internal)
                        (or result-error-category :internal-error)
                        (some-> result :content first :text))
               (record! "success" nil nil nil)))
           ;; The error code and category are internal classification markers — never expose them to the client.
           (if (contains? outcome :result)
             (let [result (dissoc result ::common/error-code ::common/error-category)]
               ;; Trace the result WITHOUT the private MCP Apps block: it can carry a live UI credential, and a
               ;; trace outlives the credential's five-minute window. The client still gets the full result.
               (ait/record! {:ai/tool-output (common/redact-mcp-apps-meta result)})
               (assoc outcome :result result))
             (update outcome :error dissoc :category)))
         (catch Throwable e
           ;; A handler that throws something the dispatch try doesn't convert would otherwise skip instrumentation
           ;; and under-report errors. Record the failure, then rethrow so the transport layer still surfaces it to
           ;; the client.
           (record! "error" common/error-code-internal :internal-error (ex-message e))
           (throw e)))))))

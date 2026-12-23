(ns metabase.mcp.transport
  "MCP (Model Context Protocol) Streamable HTTP transport.

  Owns everything transport-level: JSON-RPC 2.0 framing (single messages and batches), the `initialize` handshake and
  session issuance, origin validation (DNS-rebinding protection), OAuth bearer auth checks, per-user throttling, SSE
  responses and the GET keepalive stream, OAuth discovery hints on 401s, and `insufficient_scope` challenges on 403s."
  (:require
   [clojure.core.async :as a]
   [clojure.string :as str]
   [compojure.response :as compojure.response]
   [metabase.ai-tracing.core :as ait]
   [metabase.api.common :as api]
   [metabase.api.open-api :as open-api]
   [metabase.mcp.core :as mcp]
   [metabase.mcp.permissions :as mcp.perms]
   [metabase.mcp.session :as mcp.session]
   [metabase.mcp.usage :as mcp.usage]
   [metabase.mcp.v2.common :as v2.common]
   [metabase.mcp.v2.message :as message]
   [metabase.oauth-server.core :as oauth-server]
   [metabase.request.core :as request]
   [metabase.server.middleware.security :as mw.security]
   [metabase.server.streaming-response :as streaming-response]
   [metabase.system.core :as system]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.performance :as perf]
   [throttle.core :as throttle])
  (:import
   (java.io BufferedWriter OutputStreamWriter Writer)
   (java.nio.charset StandardCharsets)
   (java.util.concurrent ExecutorService Executors)))

(set! *warn-on-reflection* true)

;;; ------------------------------------------------- JSON-RPC 2.0 --------------------------------------------------

(def ^:private server-info
  {:name    "metabase"
   :version "0.1.0"})

(def ^:private protocol-version "2025-03-26")

(defn jsonrpc-response
  "Wrap `result` as a JSON-RPC 2.0 success response for request `id`."
  [id result]
  {:jsonrpc "2.0" :id id :result result})

(defn jsonrpc-error
  "Build a JSON-RPC 2.0 error response for request `id` with error `code` and `message`, [[message/render]]ed."
  [id code message]
  {:jsonrpc "2.0" :id id :error {:code code :message (message/render message)}})

(defn insufficient-scope
  "Mark `error-response` (a [[jsonrpc-error]]) as a refusal for scopes the token lacks. As the only response to a
   non-batched POST it is sent with HTTP 403 and an `insufficient_scope` challenge asking for `scopes` (a sequence,
   in order) and explaining `description`; in a batch it is an ordinary in-band error."
  [error-response scopes description]
  (assoc error-response ::insufficient-scope {:scopes scopes :description description}))

(defn- handle-initialize
  "Handle the MCP `initialize` method: log the connecting client and return the handshake result.

  - `capabilities` is per-surface — a surface must only advertise the methods it dispatches.
  - `instructions` rides the result as the MCP `instructions` field."
  [id params capabilities instructions]
  (when-let [client-info (:clientInfo params)]
    (log/infof "MCP client connected: %s %s" (:name client-info) (:version client-info)))
  (jsonrpc-response
   id
   (cond-> {:protocolVersion protocol-version
            :capabilities    capabilities
            :serverInfo      server-info}
     instructions (assoc :instructions instructions))))

(def mcp-access-disabled-message
  "The refusal for a user whose groups grant no MCP access, at `initialize` and on requests of a session opened
  before an admin turned MCP off."
  (message/msg [(str "MCP access is not enabled for your account. "
                     "Ask an administrator to enable it under Admin > AI > Usage controls > MCP tools access.")]))

(def ^:private standard-input-schema-client-names
  "Words in a lowercased `clientInfo.name` that mark a client known to read the standard MCP input schemas."
  ;; VS Code's Copilot is left out: it coerces a `null` argument to `false`, `0` or `""` before sending the call, while
  ;; the strict schemas type that argument with `null`, which it leaves alone.
  #{"claude"
    "codex"
    "cursor"
    "zed"})

(def ^:private copilot-studio-client-names
  "Lowercased `clientInfo.name`s observed from Copilot Studio's classic and newer builders."
  ;; Matched whole, since they are not distinctive enough to match as words of a longer name.
  ;; Keep optional arguments optional across Copilot Studio's builders.
  #{"agenticloop" "mcptoolslistclient" "mcs"})

(defn- copilot-studio-client?
  [client-name]
  (boolean (and (string? client-name)
                (contains? copilot-studio-client-names (u/lower-case-en client-name)))))

(defn- classic-copilot-studio-client?
  [client-name]
  (boolean (and (string? client-name)
                (= "mcs" (u/lower-case-en client-name)))))

(defn- standard-input-schema-client?
  "True when `client-name`, from the `initialize` handshake, selects the standard MCP input schemas.
  Every other client gets the OpenAI strict ones."
  [client-name]
  (boolean (when (string? client-name)
             (let [client-name (u/lower-case-en client-name)]
               (or (copilot-studio-client? client-name)
                   ;; whole words only, so `zed` doesn't match inside "standardized"
                   (some standard-input-schema-client-names (str/split client-name #"[^a-z0-9]+")))))))

(defn- mcp-app-ui-capability?
  "Return true if initialize params advertise support for MCP Apps HTML resources."
  [params]
  ;; The wire key is the JSON string `"io.modelcontextprotocol/ui"`; keywordizing preserves the slash, so the lookup
  ;; below is a namespaced keyword rather than the dotted `:io.modelcontextprotocol.ui` it might look like a typo for.
  (contains?
   (set (get-in params [:capabilities :extensions :io.modelcontextprotocol/ui :mimeTypes]))
   "text/html;profile=mcp-app"))

(defn- eval-session-override
  "An eval-session id the harness supplies via the `x-eval-session-id` header so it can name (and later fetch) the trace
  itself — the MCP analogue of metabot's `eval_session_id`. opencode negotiates the `Mcp-Session-Id` internally, so
  without this the harness can't know which `<uuid>.jsonl` to read.

  Validates through [[ait/checked-session-id]] — the mint-time boundary, and the single source of truth for the
  safe-id contract — and maps its throw on an unsafe/over-long id to nil, so a bad header falls back to the
  Mcp-Session-Id correlator rather than 500ing ahead of [[dispatch-request]]'s try/catch. The `when-let` guards the
  absent-header case, so we never reach `checked-session-id`'s nil -> fresh-uuid branch (which would invent a trace
  file the harness never named)."
  [request]
  (when-let [id (get-in request [:headers "x-eval-session-id"])]
    (try (ait/checked-session-id id) (catch Exception _ nil))))

(defn- redact-ui-credentials
  "Strip minted MCP Apps UI credentials from a JSON-RPC response before it is recorded into an eval
  trace. A `resources/read` of a UI shell embeds the freshly minted credential in the rendered HTML
  (`uiCredential: \"…\"` via [[metabase.mcp.ui-resource/embed-render-fn]]); recording it verbatim
  parks a live bearer authenticator in the trace file (and the superuser-readable ai-tracing API),
  where it outlives its 5-minute window in backups and log shipping. v1 stripped its credential
  channel before tracing the same way (`mcp.resources/redact-ui-credential`).

  A `tools/call` result carries the credential in its private MCP Apps `_meta` block instead
  (`refresh_ui_credential`); the registry strips that block from its own tool-output trace, and this
  response-level trace must strip it too or the credential lands in the trace one frame up."
  [response]
  (letfn [(redact-text [s]
            (cond-> s
              (string? s) (str/replace #"uiCredential: \"[^\"]*\"" "uiCredential: \"[redacted]\"")))]
    (cond-> response
      (sequential? (get-in response [:result :contents]))
      (update-in [:result :contents] (partial mapv #(update % :text redact-text)))

      (map? (:result response))
      (update :result v2.common/redact-mcp-apps-meta))))

(defn- dispatch-request
  "Dispatch a single JSON-RPC request through the surface's `dispatch-method-fn`.
  Returns a response map or nil for notifications."
  [dispatch-method-fn {:keys [id method params] :as _msg} session-id token-scopes request-context eval-session-id]
  ;; Eval tracing (inert unless MB_AI_EVAL_CAPTURE): establish a session and open a per-request root
  ;; span; tool/resource spans nest under it automatically. Key on the harness-supplied
  ;; `eval-session-id` when given (so it owns the trace file name), else the MCP session's UUID
  ;; correlator so an entire conversation's requests append to one `<uuid>.jsonl`. We key on the UUID
  ;; prefix (not the full `<uuid>.<base64>` id): it's stable across the conversation AND always
  ;; filesystem/URL-safe, whereas the full id can carry a base64 payload that `require-valid-session`
  ;; accepts but `safe-session-id-re` rejects (e.g. `=` padding) — passing that to `with-eval-session`
  ;; would throw out here, ahead of the try/catch.
  ;;
  ;; When BOTH are absent (a stateless / pre-initialize request with no header), this is nil and
  ;; `with-eval-session` mints a fresh uuid — so such requests get their own `<uuid>.jsonl` rather than
  ;; grouping. That's fine for the eval flow, which always supplies `eval-session-id`; the ungrouped
  ;; files are reaped by the appender's IdlePurgePolicy.
  (ait/with-eval-session (or eval-session-id (some-> session-id (str/split #"\.") first))
    (ait/eval-span (str "mcp." method) {:mcp/method     method
                                        :mcp/request-id id
                                        :mcp/params     params
                                        :mcp/user-id    api/*current-user-id*
                                        :mcp/scopes     token-scopes}
                   (let [response (try
                                    (dispatch-method-fn id method params session-id token-scopes request-context)
                                    (catch Throwable e
                                      ;; Logged inside `caller-safe-error-message` (once). The sanitizer, not the raw message: handlers that answer with a
                                      ;; JSON-RPC error (resources/read render-fns, tools/list) don't pass
                                      ;; through `->mcp-error-content`, and a thrown Error (not Exception)
                                      ;; skips even the tool-call sanitizer — either way an unvetted message
                                      ;; may embed SQL, schema, or connection detail.
                                      (jsonrpc-error id -32603 (v2.common/caller-safe-error-message e))))]
                     ;; record the materialized JSON-RPC result/error (the request's output)
                     (ait/record! {:mcp/response (redact-ui-credentials response)})
                     response))))

;;; ----------------------------------------------------- SSE ------------------------------------------------------

(defn- accepts-sse?
  "Return true if the request's Accept header includes text/event-stream."
  [request]
  (some-> (get-in request [:headers "accept"])
          (str/includes? "text/event-stream")))

(defn- sse-body
  "Format a sequence of JSON-RPC messages as SSE event text."
  [messages]
  (str/join (for [message messages]
              (str "event: message\ndata: " (message/json-text message) "\n\n"))))

;;; -------------------------------------------------- Responses ---------------------------------------------------

(defn- json-response
  "Build a Ring response with `body` as [[message/json-text]]."
  ([status body]
   (json-response status body nil))
  ([status body extra-headers]
   {:status  status
    :headers (merge {"Content-Type" "application/json"} extra-headers)
    :body    (message/json-text body)}))

(defn- sse-response
  "Return a plain Ring response with SSE-formatted body for POST requests."
  ([messages]
   (sse-response messages nil))
  ([messages extra-headers]
   {:status  200
    :headers (merge {"Content-Type"  "text/event-stream"
                     "Cache-Control" "no-cache"}
                    extra-headers)
    :body    (sse-body messages)}))

;;; ---------------------------------------------- OAuth challenges ------------------------------------------------

(defn- resource-metadata-url
  "The RFC 9728 protected-resource metadata URL for the path `request` hit: an alias in `endpoint-paths` names
   itself, any other path names `default-path`."
  [endpoint-paths default-path request]
  ;; Routing matches on the first path segment, so a trailing slash (e.g. `/api/metabase-mcp/`) still
  ;; reaches the handler — strip it so the alias is recognized rather than falling back to canonical.
  (let [uri  (str/replace (:uri request) #"/+$" "")
        path (if (contains? endpoint-paths uri) uri default-path)]
    (str (system/site-url) "/.well-known/oauth-protected-resource" path)))

(defn- quoted-string
  "`s` as a double-quoted auth-param value: `\"` becomes `'`, `\\` becomes `/`, and every character outside
   printable ASCII becomes `?`."
  [s]
  ;; Replaced rather than backslash-escaped: RFC 6750 section 3 excludes `\"` and `\\` from `scope` and
  ;; `error_description` values outright, so an escaped quote is still invalid there.
  (str "\""
       (-> (str s)
           (str/replace #"[^\x20-\x7E]" "?")
           (str/replace "\"" "'")
           (str/replace "\\" "/"))
       "\""))

(defn- insufficient-scope-challenge
  "The RFC 6750 `insufficient_scope` `WWW-Authenticate` value asking for `scopes` (a sequence, emitted in order),
   pointing at `metadata-url`, with `description` as `error_description` when non-nil."
  [metadata-url scopes description]
  (str "Bearer error=\"insufficient_scope\""
       ", scope=" (quoted-string (str/join " " scopes))
       ", resource_metadata=" (quoted-string metadata-url)
       (when description
         (str ", error_description=" (quoted-string description)))))

;;; ------------------------------------------------- Validation --------------------------------------------------

(defn- normalize-authority
  "Extract `[domain port]` from a URL or Host-style header value, lowercasing the domain and leaving `port` as the
  string the header carried (nil when it carried none). Bracketed IPv6 forms (`[::1]:3000`) are handled correctly.
  Returns nil for unparsable input.
  Uses [[mw.security/try-parse-url]] (the silent variant) — `Origin`/`Host` are client-controlled, so malformed inputs
  are expected and shouldn't spam the error logs."
  [url]
  (when-let [{:keys [domain port]} (some-> url str mw.security/try-parse-url)]
    [(u/lower-case-en domain) port]))

(defn- same-origin-host?
  "Is `origin` the same origin as the host the request was addressed to?

  Compares domain AND port: an origin is a (scheme, domain, port) triple, so matching on the domain alone treats
  every other app on the same hostname as same-origin. On a developer machine that is the whole threat model —
  `localhost:9999` and `localhost:3000` are different origins, and a page on the former must not drive this server.

  Two deliberate loosenesses:

  - The ports are compared only when BOTH headers carry one. A reverse proxy can rewrite `Host` to add or drop a
    port the browser's `Origin` does not carry, and a 403 on a legitimate deployment is worse than the residual
    here: exploiting it requires occupying the scheme's DEFAULT port locally, which the dev servers this guard
    is aimed at do not use.
  - Scheme is not compared at all, because `Host` does not carry one. The request's own `:scheme` is not a
    substitute — behind a TLS-terminating proxy it reads `:http` while the browser's `Origin` says `https` (cf.
    #75110).

  This is the FALLBACK comparison, used only when `site-url` gives us no instance origin to check against.
  See [[validate-origin]]: two client-supplied headers cannot establish who the request was really for."
  [origin host]
  (let [[origin-domain origin-port] (normalize-authority origin)
        [host-domain host-port]     (normalize-authority host)]
    (and (some? origin-domain)
         (= origin-domain host-domain)
         (or (nil? origin-port)
             (nil? host-port)
             (= origin-port host-port)))))

(defn- approved-mcp-origin? [origin]
  ;; Pre-lowercase both inputs so DNS hostname matching is case-insensitive (per RFC) and so mixed-case
  ;; schemes still match `try-parse-url`'s lowercase-only `https?|app|capacitor` regex.
  (boolean
   (or (mcp/sandbox-origin? origin)
       (when-let [approved-origins (not-empty (mcp/cors-origins))]
         (when-let [origin-url (mw.security/try-parse-url (u/lower-case-en origin))]
           (some (fn [approved-origin]
                   (and (mw.security/approved-domain? (:domain origin-url) (:domain approved-origin))
                        (mw.security/approved-protocol? (:protocol origin-url) (:protocol approved-origin))
                        (mw.security/approved-port? (:port origin-url) (:port approved-origin))))
                 (mw.security/parse-approved-origins (u/lower-case-en approved-origins))))))))

(def ^:private default-ports
  "Default port per scheme, so `https://h` and `https://h:443` are one origin, as the browser treats them."
  {"http" "80" "https" "443"})

(defn- canonical-origin
  "`[protocol domain port]` for `origin-map` (the [[mw.security/try-parse-url]] shape), lowercased, with an
  absent port replaced by its scheme's default. nil without a scheme: an `Origin` always carries one, and
  comparing without it would let `http://` satisfy an `https://` instance."
  [{:keys [protocol domain port]}]
  (when (and protocol domain)
    (let [protocol (u/lower-case-en protocol)]
      [protocol (u/lower-case-en domain) (or port (get default-ports protocol))])))

(defn- same-origin-as-instance?
  "Is `origin` this instance's own origin, as `site-url` declares it?"
  [origin instance-origin]
  (= (canonical-origin (mw.security/try-parse-url (u/lower-case-en (str origin))))
     (canonical-origin instance-origin)))

(defn- validate-origin
  "Validate the Origin header to prevent DNS rebinding attacks (MCP spec requirement).
   Returns a 403 response if Origin is present and is neither this instance's own origin nor an explicitly
   configured MCP app origin. Non-browser clients that omit the Origin header are allowed through.

   The instance's origin comes from `site-url`, NOT from the request. Comparing `Origin` against `Host` — which
   is what this did, and what v1 still does — cannot detect the attack it names: under DNS rebinding both
   headers carry the attacker's own name (`evil.example`), so they match each other and the request is admitted.
   `site-url` is the one origin on a request the client cannot influence.

   When `site-url` is unset or unparsable there is no instance origin to check against, and the guard falls back
   to the `Origin`/`Host` comparison. That is weaker, but a misconfigured instance degrading to the previous
   behaviour beats 403ing its own browser clients."
  [request]
  (when-let [origin (get-in request [:headers "origin"])]
    (when-not (or (approved-mcp-origin? origin)
                  (if-let [instance-origin (mw.security/site-origin)]
                    (same-origin-as-instance? origin instance-origin)
                    (same-origin-host? origin (get-in request [:headers "host"]))))
      (json-response 403 (jsonrpc-error nil -32600 (message/msg ["Origin not allowed"]))))))

(defn- require-valid-session
  "Validate the Mcp-Session-Id header value. Checks UUID format and, when a
   `core_session` has been materialized, verifies it belongs to `user-id`."
  [user-id session-id]
  (cond
    (str/blank? session-id)
    {:error (json-response 400 (jsonrpc-error nil -32600 (message/msg ["Missing Mcp-Session-Id header"])))}

    (not (mcp.session/valid-id? session-id))
    {:error (json-response 404 (jsonrpc-error nil -32600 (message/msg ["Invalid or expired session"])))}

    (not (mcp.session/owned-by-user? session-id user-id))
    {:error (json-response 404 (jsonrpc-error nil -32600 (message/msg ["Invalid or expired session"])))}

    :else
    {:session-id session-id}))

;;; -------------------------------------------------- Handlers ---------------------------------------------------

(defn- handle-post
  "Handle a POST request containing one or more JSON-RPC messages."
  [{:keys [dispatch-method-fn capabilities instructions endpoint-paths default-path]} user-id request]
  (let [body            (perf/keywordize-keys (:body request))
        session-id      (get-in request [:headers "mcp-session-id"])
        eval-session-id (eval-session-override request)
        batch?          (sequential? body)
        valid-message?  (fn [message]
                          (and (map? message)
                               (= "2.0" (:jsonrpc message))
                               (string? (:method message))))]
    (cond
      (nil? body)
      (json-response 400 (jsonrpc-error nil -32700 (message/msg ["Parse error: empty body"])))

      (and (not batch?)
           (or (not (valid-message? body))
               (and (= "initialize" (:method body))
                    (not (contains? body :id)))))
      (json-response 400 (jsonrpc-error nil -32600 (message/msg ["Invalid request"])))

      ;; JSON-RPC 2.0: empty batch is invalid
      (and batch? (empty? body))
      (json-response 400 (jsonrpc-error nil -32600 (message/msg ["Invalid request: empty batch"])))

      ;; MCP spec: "The initialize request MUST NOT be part of a JSON-RPC batch"
      (and batch? (some #(and (valid-message? %) (= "initialize" (:method %))) body))
      (json-response 400 (jsonrpc-error nil -32600 (message/msg ["initialize must not be batched"])))

      (and (not batch?) (valid-message? body) (= "initialize" (:method body))
           (not (mcp.perms/enabled? (mcp.perms/policy-for-current-user))))
      (json-response 403 (jsonrpc-error (:id body) v2.common/error-code-invalid-request mcp-access-disabled-message))

      ;; Initialize: create session and return response with session header
      (and (not batch?) (valid-message? body) (= "initialize" (:method body)))
      (let [params           (:params body)
            client-name      (get-in params [:clientInfo :name])
            ;; A client the admin switched off would only get a broken card: its iframe is blocked by CORS.
            supports-mcp-ui? (and (mcp-app-ui-capability? params)
                                  (mcp/inline-ui-enabled-for-client? client-name))
            session-id       (mcp.session/create!
                              user-id
                              {:supports-mcp-ui?        supports-mcp-ui?
                               :standard-input-schemas? (standard-input-schema-client? client-name)
                               :query-json-text?        (= "query-json-text"
                                                           (get-in request [:headers "x-metabase-mcp-input-schema"]))
                               :classic-copilot-studio? (classic-copilot-studio-client? client-name)})
            init-response (handle-initialize (:id body) params capabilities instructions)]
        ;; Record the session row (EE-only, best-effort). Identity + PII are captured once
        ;; here, from the on-thread request, and never overwritten.
        (mcp.usage/record-mcp-session!
         {:session-id     session-id
          :user-id        user-id
          :tenant-id      (some-> api/*current-user* deref :tenant_id)
          :client-info    (:clientInfo params)
          :user-agent     (get-in request [:headers "user-agent"])
          :ip-address     (request/ip-address request)})
        (if (accepts-sse? request)
          (sse-response [init-response] {"Mcp-Session-Id" session-id})
          (json-response 200 init-response {"Mcp-Session-Id" session-id})))

      ;; All other requests require a valid session
      :else
      (let [{:keys [error]} (require-valid-session user-id session-id)]
        (if error
          error
          (let [messages        (if batch? body [body])
                ;; Captured on-thread from the request so each tool-call row can denormalize IP/UA
                ;; (gated PII) alongside client identity — the view no longer joins the session.
                request-context {:user-agent (get-in request [:headers "user-agent"])
                                 :ip-address (request/ip-address request)
                                 ;; the token a UI credential minted by this request is bound to
                                 :oauth-access-token-id (:metabase/authed-oauth-access-token-id request)}
                ;; Validate each batch element independently (JSON-RPC 2.0 §6). A request must be an object with
                ;; `jsonrpc: "2.0"` and a string `method`; anything else is Invalid Request. Without this check,
                ;; non-object elements dispatch to a nil method and disappear through `keep`, while objects missing
                ;; `method` become method-not-found responses. Invalid Request uses a null id because §5 reserves
                ;; that value for requests whose ids cannot be established.
                ;; A message carrying no `id` is a NOTIFICATION (§4.1) and gets no reply, whatever it
                ;; dispatches to. It still executes — a notification is a request the client is not waiting on,
                ;; not one to ignore — but its result is dropped rather than answered. Distinct from the
                ;; malformed case above, which does reply with a null id: §5 reserves that for a message that
                ;; could not be parsed, and using it for a well-formed notification invents a response to
                ;; something nobody is listening for.
                notification?   (fn [msg] (and (map? msg) (not (contains? msg :id))))
                handle-msg      (fn [msg]
                                  (cond
                                    (not (valid-message? msg))
                                    (jsonrpc-error nil -32600 (message/msg ["Invalid request"]))

                                    :else
                                    (let [response (dispatch-request dispatch-method-fn msg session-id
                                                                     (:token-scopes request) request-context
                                                                     eval-session-id)]
                                      (when-not (notification? msg)
                                        response))))
                responses       (into [] (keep handle-msg) messages)
                ;; One HTTP status cannot describe a batch's mixed outcomes, so only a single message's refusal
                ;; becomes a 403.
                shortfall       (when-not batch? (::insufficient-scope (first responses)))
                responses       (mapv #(dissoc % ::insufficient-scope) responses)]
            (cond
              (empty? responses)
              {:status 202 :headers {} :body ""}

              ;; JSON regardless of Accept, like the transport's other error statuses.
              shortfall
              (json-response 403 (first responses)
                             {"WWW-Authenticate" (insufficient-scope-challenge
                                                  (resource-metadata-url endpoint-paths default-path request)
                                                  (:scopes shortfall)
                                                  (:description shortfall))})

              (accepts-sse? request)
              (sse-response responses)

              (and (not batch?) (= 1 (count responses)))
              (json-response 200 (first responses))

              :else
              (json-response 200 responses))))))))

(def ^:private tools-list-changed-notification
  {:jsonrpc "2.0" :method "notifications/tools/list_changed"})

(def ^:private keepalive-interval-ms
  "How often the GET stream emits an SSE comment. Clients drop an idle stream without periodic traffic, so this
  cadence is a protocol obligation and not tunable downward for the sake of cancellation latency."
  30000)

(defonce ^:private ^ExecutorService keepalive-executor
  ;; A keepalive stream blocks for the life of the client's connection, not the life of a query. Running it on the
  ;; shared streaming-response pool — a fixed pool of `mb-jetty-maxthreads`/50 threads that also serves query
  ;; downloads — lets a handful of idle MCP sessions occupy every thread and stall exports instance-wide. Virtual
  ;; threads have no such ceiling and cost nothing while parked.
  (Executors/newThreadPerTaskExecutor (.. (Thread/ofVirtual) (name "mcp-keepalive-" 0) factory)))

(defn- read-tools-hash
  "`[hash failed?]`: `(tools-hash-fn)` and false, or `fallback` and true when it throws. The hash reads the user's
  group policy from the app database, and a failed read must not end a stream that is otherwise healthy.
  `failing?` says the previous read failed too, so a sustained failure warns once rather than every tick."
  [tools-hash-fn fallback failing?]
  (try
    [(tools-hash-fn) false]
    (catch Exception e
      (if failing?
        (log/debug e "Still could not hash the MCP tool list for the keepalive stream; keeping the previous hash")
        (log/warn e "Could not hash the MCP tool list for the keepalive stream; keeping the previous hash"))
      [fallback true])))

(defn- keepalive-loop!
  "Emit SSE keepalive comments on `writer` every `interval-ms` until `canceled-chan` reports the client is gone.
  Re-reads the tool manifest hash on each tick and emits `notifications/tools/list_changed` when it differs from the
  previous tick, so the client knows to refetch `tools/list`; a tick whose hash fails keeps the previous one. Returns
  nil once canceled."
  [^Writer writer tools-hash-fn canceled-chan interval-ms]
  (loop [[last-hash failing?] (read-tools-hash tools-hash-fn nil false)]
    (.write writer ": keepalive\n\n")
    (.flush writer)
    ;; Park on the cancellation channel instead of sleeping through the interval: the cancel loop notices a
    ;; disconnected client within a second, and waiting on it releases this thread then rather than at the next tick.
    ;; `:priority` so a cancellation already delivered wins over a timeout that is ready too.
    (let [[_ port] (a/alts!! [canceled-chan (a/timeout interval-ms)] :priority true)]
      (when-not (= port canceled-chan)
        (let [[current-hash :as read] (read-tools-hash tools-hash-fn last-hash failing?)]
          ;; A nil `last-hash` means no read has succeeded yet, so the first that does seeds it rather than
          ;; announcing a change.
          (when (and last-hash (not= current-hash last-hash))
            (.write writer ^String (sse-body [tools-list-changed-notification]))
            (.flush writer))
          (recur read))))))

(def ^:private max-concurrent-keepalive-streams
  "How many GET keepalive streams one user may hold open at once.

  Running the loop on virtual threads (see [[keepalive-executor]]) removed the only ceiling these streams had:
  the fixed streaming pool refused work past its size, whereas a virtual thread costs nothing to park. A stream
  is held for as long as the client keeps it and costs a single throttle attempt to open, so nothing else bounds
  how many one credential can accumulate — and every one of them holds a connection.

  The cap is per-user rather than global so a single caller cannot crowd everyone else off the surface. It is set
  well above real use: a client opens one stream per MCP session, and the throttle's own sizing assumes a handful
  of concurrent agents."
  25)

(defonce ^:private keepalive-stream-counts
  (atom {}))

(def ^:private keepalive-cap-error
  "The JSON-RPC error every keepalive refusal carries, whether it goes out as a 429 body or as an SSE frame on a
  stream whose headers are already sent."
  (jsonrpc-error nil -32000
                 (message/msg [(str "Too many concurrent MCP event streams open for this user "
                                    "(limit %d). Close an existing stream before opening another.")]
                              max-concurrent-keepalive-streams)))

(defn- at-keepalive-cap?
  "Is `user-id` already holding [[max-concurrent-keepalive-streams]] running streams?

  Read-only on purpose: `handle-get` decides whether to serve from this, but takes nothing. Only a stream that
  is actually running holds a slot ([[acquire-keepalive-slot!]] is called from the body), so a connection that
  dies during setup has nothing to leak. The cost is that two simultaneous connects can both read under the cap
  and both proceed — over-admitting by a few is the right trade for a resource cap that must never wedge shut. A
  connection that loses that race is refused by [[keepalive-stream-body!]] instead, on the stream itself."
  [user-id]
  (>= (get @keepalive-stream-counts user-id 0) max-concurrent-keepalive-streams))

(defn- acquire-keepalive-slot!
  "Take a keepalive slot for `user-id`, returning true when taken and false when they are already at
  [[max-concurrent-keepalive-streams]]. Called from the stream body, not from the handler — see
  [[at-keepalive-cap?]]."
  [user-id]
  (let [[old new] (swap-vals! keepalive-stream-counts
                              (fn [counts]
                                (cond-> counts
                                  (< (get counts user-id 0) max-concurrent-keepalive-streams)
                                  (update user-id (fnil inc 0)))))]
    (not= (get old user-id 0) (get new user-id 0))))

(defn- release-keepalive-slot!
  "Return one of `user-id`'s keepalive slots. A user back at zero is dropped from the map rather than left as an
  entry, so the map tracks live streams and not every user the process has ever served. Releasing more than was
  acquired cannot drive the count negative — that would hand the user free slots on top of the cap."
  [user-id]
  (swap! keepalive-stream-counts
         (fn [counts]
           (let [remaining (dec (get counts user-id 0))]
             (if (pos? remaining)
               (assoc counts user-id remaining)
               (dissoc counts user-id)))))
  nil)

(defn- keepalive-stream-body!
  "Take `user-id`'s keepalive slot, run [[keepalive-loop!]], and return the slot however the loop ends —
  normally, on client disconnect, or by throwing.

  The slot is taken HERE rather than in the handler so that it exists only for a stream that is actually
  running: streaming-response reports a setup failure by neither throwing out of `send*` nor calling `raise`
  (its `Sendable` impl ignores `raise` entirely, and its own catch sends a 500 and closes its channels), so a
  handler that took the slot up front could never learn to give it back, and the cap would wedge shut a
  connection at a time.

  A slot can be missing here even though `handle-get` read the user as under the cap: that read is advisory, so
  racing connects can both pass it and one of them loses the slot. Refuse in band rather than by returning, since
  status 200 and the SSE headers are already on the wire by the time the body runs."
  [user-id ^Writer writer tools-hash-fn canceled-chan interval-ms]
  (if (acquire-keepalive-slot! user-id)
    (try
      (keepalive-loop! writer tools-hash-fn canceled-chan interval-ms)
      (finally
        (release-keepalive-slot! user-id)))
    (do
      (.write writer ^String (sse-body [keepalive-cap-error]))
      (.flush writer))))

(defn- handle-get
  "Handle a GET request for SSE stream (keepalive for server-initiated notifications).
   Polls the tool manifest hash on each keepalive tick — if the visible tool set has
   changed since the previous tick, emits an MCP `notifications/tools/list_changed`
   message so the client knows to refetch `tools/list`. Stateless: each connection
   tracks its own last-seen hash; no shared registry."
  [tools-hash-fn user-id request respond raise]
  (let [session-id (get-in request [:headers "mcp-session-id"])
        {:keys [error]} (require-valid-session user-id session-id)]
    (cond
      (some? error)
      (respond error)

      (at-keepalive-cap? user-id)
      (respond (json-response 429 keepalive-cap-error))

      :else
      ;; No slot is taken here — `keepalive-stream-body!` takes and returns it, so a connection that dies
      ;; during streaming-response setup leaves nothing behind.
      (let [resp (streaming-response/streaming-response
                  {:content-type "text/event-stream"
                   :headers      {"Cache-Control" "no-cache"}
                   :status       200
                   :executor     keepalive-executor}
                  [os canceled-chan]
                   (keepalive-stream-body! user-id
                                           (BufferedWriter. (OutputStreamWriter. os StandardCharsets/UTF_8))
                                           tools-hash-fn canceled-chan keepalive-interval-ms))]
        (compojure.response/send* resp request respond raise)))))

(defn- handle-delete
  "Handle a DELETE request by validating the session, then reporting that client-initiated termination is unsupported."
  [user-id request]
  (let [session-id-header (get-in request [:headers "mcp-session-id"])
        {:keys [error]} (require-valid-session user-id session-id-header)]
    (or error
        {:status 405 :headers {"Allow" "GET, POST"} :body ""})))

;;; -------------------------------------------------- Throttling --------------------------------------------------

;; MCP is auth-gated (OAuth bearer token), so the risk is lower than the
;; unauthenticated OAuth endpoints. The threshold is generous to accommodate users running
;; multiple concurrent agents (e.g. 5 agents × 200 req/min). throttle/check records every
;; attempt (not just failures) which is correct here — we want to cap total throughput
;; regardless of success to prevent resource exhaustion from a compromised token.
;; One throttler covers every surface built on THIS transport. During the v1 migration that is v2 only —
;; v1 carries its own copy of this namespace and its own throttler, so a user's total MCP throughput is
;; currently two caps, not one. That collapses to a single cap when v1's transport is deleted.
;; The cap counts JSON-RPC *messages*, not HTTP requests: a POST can carry a batch, so charging
;; one attempt per request would let a 1000-message batch cost a single attempt and defeat the cap
;; (see [[check-throttle]]/[[jsonrpc-message-count]]).
(def ^:private one-minute-ms (* 60 1000))

(def ^:private mcp-throttler
  (throttle/make-throttler :user-id :attempts-threshold 1000 :attempt-ttl-ms one-minute-ms))

(defn- jsonrpc-message-count
  "How many throttle attempts a request costs: the number of JSON-RPC messages it carries. A batch (array body) costs
  one per element; any other request — a single message, or a malformed/empty body still worth one unit of work —
  costs one. The body has already been parsed to Clojure data by the JSON middleware, so this reads it directly."
  [request]
  (let [body (:body request)]
    (if (sequential? body)
      (max 1 (count body))
      1)))

(defn- check-throttle
  "Charge `n` throttle attempts for `user-id` (one per JSON-RPC message in the request). Returns a 429 JSON-RPC
  response if the cap is hit partway through, nil otherwise. Checking N up front means a batch is refused before any
  of its messages run; `throttle/check` throws before recording the attempt, so a batch that trips on element k has
  charged only the k-1 attempts before it."
  [user-id n]
  (try
    (dotimes [_ n]
      (throttle/check mcp-throttler user-id))
    nil
    (catch clojure.lang.ExceptionInfo e
      (let [text          (ex-message e)
            retry-seconds (some->> text (re-find #"(\d+) seconds") second)]
        (cond-> (json-response 429 (jsonrpc-error nil -32000 (message/msg ["ERROR: %s"] text)))
          retry-seconds (assoc-in [:headers "Retry-After"] retry-seconds))))))

;;; ---------------------------------------------------- Handler ---------------------------------------------------

(defn- www-authenticate-discovery
  "Build the `WWW-Authenticate` header advertising OAuth discovery for the path the client hit.
   A client connecting via an alias is pointed at that same alias as the protected resource;
   any other path falls back to `default-path` (the surface's canonical URL).

   `default-ask-scopes`, when non-empty, is emitted as the challenge's `scope` parameter."
  [endpoint-paths default-path default-ask-scopes request]
  ;; Comma-separated per RFC 7235's `#auth-param`. Both MCP SDKs currently pull each parameter
  ;; with an unanchored per-field regex and would accept spaces, but every spec and vendor example
  ;; uses commas and the stricter parsers proposed upstream would not.
  (str "Bearer realm=\"mcp\""
       ", resource_metadata=" (quoted-string (resource-metadata-url endpoint-paths default-path request))
       ;; A client that reads this prefers it over the resource metadata's `scopes_supported`,
       ;; which is what lets a surface ask for less than it accepts: the wider set stays
       ;; advertised and requestable, this is only what an uninstructed client asks for.
       (when (seq default-ask-scopes)
         (str ", scope=" (quoted-string (str/join " " default-ask-scopes))))))

(defn make-handler
  "Build a Ring async handler for one MCP surface. Uses JSON-RPC 2.0 over HTTP rather than REST,
   so the OpenAPI spec is empty.

   Options:
   - `:dispatch-method-fn` — `(fn [id method params session-id token-scopes request-context])`
     returning a JSON-RPC response map, or nil for notifications. `initialize` is handled by the
     transport itself and never reaches this fn. A refusal for missing token scopes should be marked
     with [[insufficient-scope]] so the transport can answer it with a 403 challenge.
   - `:capabilities` — the server capabilities the `initialize` handshake advertises. Must match
     what `:dispatch-method-fn` actually serves (e.g. advertise `:resources` only when the
     surface dispatches `resources/*`).
   - `:instructions` — optional string returned as the `initialize` result's `instructions`
     field, surfaced to the model by clients that support it.
   - `:tools-hash-fn` — `(fn [])` returning a stable hash of the listed tool set,
     polled by the GET/SSE keepalive to emit `notifications/tools/list_changed`.
   - `:endpoint-paths` — the URL paths (relative to site-url) the 401 and 403 `WWW-Authenticate`
     challenges match the request URI against. NOT necessarily all served by this surface:
     during the migration the set includes v1's paths — see [[metabase.mcp.paths/endpoint-paths]].
   - `:default-path` — the canonical path advertised when the request URI matches no entry in
     `:endpoint-paths`.
   - `:default-ask-scopes` — optional scopes emitted as the `scope` parameter of the 401
     `WWW-Authenticate` challenge, i.e. what a client that has not been told otherwise asks for.
     Omit to let clients ask for everything the resource metadata advertises.
   - `:accepted-scopes` — the set of scope strings that mark an OAuth token as issued for this surface. An
     OAuth-authenticated request whose token holds none of them gets the 401 `invalid_token` challenge.
     Other auth methods are not checked."
  [{:keys [tools-hash-fn endpoint-paths default-path default-ask-scopes accepted-scopes] :as opts}]
  (open-api/handler-with-open-api-spec
   (fn [request respond raise]
     (let [origin-error    (validate-origin request)
           bearer-token    (oauth-server/extract-bearer-token request)
           current-user-id api/*current-user-id*
           token-scopes    (:token-scopes request)
           ;; RFC 6750 `invalid_token`, still carrying the RFC 9728 discovery parameters: a client whose token
           ;; expired re-discovers the protected-resource metadata from this 401 (MCP auth spec MUST).
           invalid-token (delay (json-response 401 (jsonrpc-error nil -32603 (message/msg ["Invalid bearer token"]))
                                               {"WWW-Authenticate"
                                                (str (www-authenticate-discovery endpoint-paths default-path
                                                                                 default-ask-scopes request)
                                                     ", error=\"invalid_token\"")}))]
       (letfn [(dispatch [user-id token-scopes]
                 (request/with-current-user user-id
                   ;; Charge the throttle per JSON-RPC message, not per HTTP request, so a batch can't smuggle many
                   ;; messages past the per-minute cap on one attempt. GET/DELETE carry no batch and cost one.
                   (if-let [throttle-err (check-throttle user-id (jsonrpc-message-count request))]
                     (respond throttle-err)
                     (try
                       (let [request (assoc request :token-scopes token-scopes)]
                         (cond
                           (= :post (:request-method request))
                           (respond (handle-post opts user-id request))

                           (= :get (:request-method request))
                           (handle-get tools-hash-fn user-id request respond raise)

                           (= :delete (:request-method request))
                           (respond (handle-delete user-id request))

                           :else
                           (respond (json-response 405 (jsonrpc-error nil
                                                                      -32600
                                                                      (message/msg ["Method not allowed"]))))))
                       (catch Throwable e
                         (raise e))))))]
         (cond
           (some? origin-error)
           (respond origin-error)

           ;; An OAuth token holding none of this surface's scopes was not issued for this server, e.g. a REST token,
           ;; so the MCP auth spec requires `invalid_token`. A token without scopes falls here too.
           (and (:authenticated-via-oauth? request) (not-any? accepted-scopes token-scopes))
           (respond @invalid-token)

           ;; MCP authenticates only with an OAuth bearer token. The session middleware already ignores sessions and
           ;; API keys on the MCP paths; this check keeps a request with a current user but no OAuth marker from
           ;; dispatching should one arrive anyway. It gets the 401 discovery challenge below. A token that reaches
           ;; here holds an MCP scope, so the session middleware kept only MCP scopes; the filter keeps only strings.
           (and current-user-id (:authenticated-via-oauth? request))
           (dispatch current-user-id (into #{} (filter string?) token-scopes))

           ;; A bearer token that reaches here did NOT authenticate upstream: the session middleware
           ;; ([[metabase.server.middleware.session/current-user-info-for-oauth-token]]) resolves every *valid* bearer
           ;; token — including checking `user.is_active` and running the granted scopes through the
           ;; `oauth-token->token-scopes` trust hinge — and sets `*current-user-id*`, so an active user's token is
           ;; served by the dispatch branch above. Landing here therefore means the token is unknown, expired,
           ;; revoked, or names a DEACTIVATED user. We must not re-resolve and dispatch it: doing so bypassed the
           ;; active-user check (a disabled user's token still authenticated) and the scope trust hinge (raw token
           ;; scopes dispatched verbatim). Return the RFC 6750 `invalid_token` 401 and dispatch nothing.
           bearer-token
           (respond @invalid-token)

           ;; No OAuth — return 401 with discovery
           :else
           (respond (json-response 401 (jsonrpc-error nil -32603 (message/msg ["Authentication required"]))
                                   {"WWW-Authenticate" (www-authenticate-discovery endpoint-paths default-path
                                                                                   default-ask-scopes request)}))))))
   (constantly nil)))

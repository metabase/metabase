(ns metabase.mcp.query-guards
  "Guards that every client-reachable serialized MBQL payload must pass before execution on an
   MBQL-scoped path — whether it arrives as a fresh query, a continuation token, or a stored
   query handle. Opaque payloads could otherwise smuggle native SQL past the MBQL-only scopes
   (bypassing the execute-sql kill switch) or retain access the caller has since lost, so the
   three `!` guards run together at every such entry point.

   Consumers: the v2 MCP tools and their handle and continuation-token paths run these guards
   directly. Native detection is [[metabase.metabot.toolkit.native-sql/native-query?]], which raw-scans the
   payload instead of normalizing it, so a payload too malformed to normalize fails closed.

   [[check-mcp-ui-native-query!]] is the odd one out: it guards the ordinary QP endpoints, which the
   MCP Apps iframe reaches with a credential that the endpoint scope middleware cannot narrow. It
   shares the native detection but refuses raw SQL on scope rather than banning it outright. It is
   mounted on the whole `/api/dataset` route tree via [[+refuse-unscoped-native-sql]], keyed on the
   `:mcp-ui-credential` the session middleware attaches and the scopes claim the v2 session rework
   put on it."
  (:require
   [metabase.api.common :as api]
   [metabase.mcp.settings :as mcp.settings]
   [metabase.metabot.scope :as metabot.scope]
   [metabase.metabot.toolkit.native-sql :as native-sql]))

(set! *warn-on-reflection* true)

(defn reject-native-query!
  "Throw a 400 if `query-map` is a native query.

  The MBQL execution paths are gated by the MBQL-execution scope `agent:query:run`, not
  `agent:sql:run`. The opaque base64 payloads they accept (a
  query_handle, a continuation token) could carry a native query — legacy top-level `:type :native`
  or an MBQL 5 native stage; allowing either would let a token without the SQL-execution scope run
  raw SQL, defeating the scope split and bypassing the execute-sql kill switch. Force native
  execution onto the SQL-execution path, which is correctly scoped."
  [query-map]
  (when (native-sql/native-query? query-map)
    ;; No :query-map in ex-data: the rejection can surface to the client, and echoing the decoded
    ;; payload back would bloat the response (and land it in error logs) for no diagnostic gain.
    (throw (ex-info "Native queries are not supported here; use execute_sql instead."
                    {:status-code 400}))))

(defn validate-serialized-query!
  "Sanity-check a decoded MBQL query map from a client-reachable base64 payload.
   Require a nonempty sequence of stages and a positive last-stage limit when present.
   Pass `:allow-zero-limit?` for callers that can execute a zero limit without creating a zero-sized page.
   Deep MBQL validation still happens in the QP at execution."
  ([query-map]
   (validate-serialized-query! query-map nil))
  ([query-map {:keys [allow-zero-limit?]}]
   (let [stages (:stages query-map)]
     (when-not (and (sequential? stages) (seq stages) (every? map? stages))
       (throw (ex-info "Invalid query: expected a serialized MBQL query with a non-empty :stages of maps."
                       {:status-code 400, :query-map query-map})))
     (when-let [[_ limit] (find (last stages) :limit)]
       (let [valid-limit? (if allow-zero-limit? nat-int? pos-int?)]
         (when-not (valid-limit? limit)
           (throw (ex-info (if allow-zero-limit?
                             "Invalid query: last-stage :limit must be a non-negative integer."
                             "Invalid query: last-stage :limit must be a positive integer.")
                           {:status-code 400, :query-map query-map}))))))))

(defn check-mcp-ui-native-query!
  "Throw a 403 if `request` is authenticated by an MCP Apps UI credential that may not run `query` as raw SQL.

  Mounted on the `/api/dataset` route tree by [[+refuse-unscoped-native-sql]].

  The query endpoints declare no `:scope` of their own, so the endpoint scope middleware cannot tell a native
  query apart from any other one: [[metabase.mcp.ui-surface/request-surface]] charges the whole `/api/dataset`
  tree a single `agent:query:run`, and every credential minted for a client holding that scope satisfies it.
  Raw SQL costs more, and that difference is spent here: it needs the user's groups to allow the `execute_sql`
  MCP tool, which `check-execute-sql-allowed!` (a no-arg fn that throws when they do not) decides, an
  `agent:sql:run` off the credential's signed claim,
  and the `mcp-execute-sql-enabled` kill switch.

  A credential whose claim is simply absent fails closed: a rolling deploy can hand this node one minted before
  the claim existed.

  Native is refused rather than banned because `execute_sql` handles legitimately hold raw SQL and are visualizable
  by design. Non-native queries, and requests authenticated any other way, pass straight through."
  [check-execute-sql-allowed! request query]
  ;; Keyed on the credential, not on its scopes claim, so a credential carrying no claim is refused rather than
  ;; waved through — a rolling deploy can hand this node one minted before the claim existed.
  (when-let [claims (:mcp-ui-credential request)]
    (when (native-sql/native-query? query)
      ;; Read per request rather than stamped on the credential, so an admin's denial applies to credentials
      ;; already minted.
      (check-execute-sql-allowed!)
      ;; Scope check first, kill switch second: a client that lacks the SQL-execution scope is refused
      ;; the same way whether or not the instance has raw SQL enabled. Testing the kill switch first
      ;; would leak that config bit — an unauthorized caller could tell `mcp-execute-sql-enabled`'s
      ;; state apart by which 403 message it got back.
      (let [token-scopes (:token-scopes claims)]
        ;; Exact match on the MCP scope: wildcards, the unrestricted sentinel, and agent:sql:execute of the removed
        ;; Agent API are not MCP scopes, so none of them stands in for agent:sql:run.
        (when-not (contains? token-scopes metabot.scope/agent-sql-run)
          (throw (ex-info (str "Running raw SQL requires the " metabot.scope/agent-sql-run
                               " scope, which this client was not granted.")
                          {:status-code 403}))))
      (when-not (mcp.settings/mcp-execute-sql-enabled)
        (throw (ex-info (str "Running raw SQL is disabled on this instance — an admin can re-enable it "
                             "with the mcp-execute-sql-enabled setting.")
                        {:status-code 403}))))))

(defn +refuse-unscoped-native-sql
  "Ring middleware applying [[check-mcp-ui-native-query!]], with `check-execute-sql-allowed!`, to a route tree,
  reading the query from the request body.

  It rides the route rather than the endpoints because the endpoints cannot reach it: `mcp` already
  `:uses` `query-processor`, so a call from inside `metabase.query-processor.api` would close a module cycle.
  `api-routes` is `:uses :any` and is where the two modules legitimately meet, so it also passes in the group
  policy check.

  Applying it to the whole `/api/dataset` tree rather than to the two executing routes is deliberate: the
  guard is keyed on `:mcp-ui-credential`, which the session middleware attaches only for the routes on the
  credential's own allowlist, so every other route short-circuits before the body is read. That also means a
  `/api/dataset` route later added to the allowlist is covered the day it is added — a route added ELSEWHERE
  is not, because this middleware wraps only that tree — which is why the scan decodes a
  JSON-string `query` edge rather than assuming the already-decoded shape: `/api/dataset/:export-format`
  takes one, this middleware runs ahead of Malli's `:decode/api`, and that route is off the allowlist only
  for now."
  [check-execute-sql-allowed! handler]
  (fn [request respond raise]
    (try
      (check-mcp-ui-native-query! check-execute-sql-allowed! request (:body request))
      (handler request respond raise)
      (catch Throwable e
        (raise e)))))

(defn check-token-query-permissions!
  "Re-validate the current user's permissions on a stored or client-supplied query.

  A stage-0 fast path, not the enforcement point: only a numeric first-stage `:source-table` is
  checked here, and the QP middleware remains the authoritative backstop at execution. The payload
  could in principle name a different source table than the one the original call was authorized
  against (a user's data perms can also change between calls); the explicit `api/query-check`
  gives a cleaner 403 and avoids spinning up the streaming response just to abort."
  [query-map]
  (when-let [table-id (get-in query-map [:stages 0 :source-table])]
    (when (int? table-id)
      (api/query-check :model/Table table-id))))

(ns metabase.server.middleware.data-app-scope
  "Ring middleware that confines a data-app-originated request to the `data-apps:base` scope.

  A sandboxed data app's SDK client already stamps every instance request with
  `X-Metabase-Client: data-app` (set by `setDataApp` on the FE and re-applied by the SDK's
  `useInitData` on every component mount, so it can't be dropped). Trusted host-realm code
  adds it; the membraned guest can't reach that code.

  The header is not purely a restriction. It narrows the endpoints a request reaches, but
  together with the app identifier (`X-Metabase-Client-Identifier`) it also grants something:
  the HTTP actions that app lists in its allowed actions
  ([[metabase.data-apps.core/http-action-grant]]), which nothing else runs. That is intended
  and needs no cryptographic protection either. The grant still requires a user who can open
  the named app, so a viewer who forges both headers from devtools runs only what an app
  they can open would run for them anyway. Between apps, the grant trusts the identifier to
  name the app the viewer opened, so app code must not choose it. With an isolated origin the
  host page's broker sets it, whatever the app's code sends. Without one, the frontend keeps
  the first identifier the host code sets, and only the in-page sandbox keeps app code from
  sending its own requests. With the dev-preview header as well, the grant
  covers any HTTP action named by entity id, but only for an admin's API key, which runs
  any of them through the admin test already.

  When that header is present on an otherwise full-access request, this middleware sets
  `:token-scopes #{\"data-apps:base\"}`, so the endpoint scope middleware
  ([[metabase.api.macros.scope]]) lets the request reach only endpoints tagged
  `{:scope api-scope/data-app}` and fails closed everywhere else.

  It never *broadens* access: a request already carrying a restricted `:token-scopes` (an
  OAuth or agent token) is left untouched, so the header can't turn a narrow token into a
  card-query-capable one. That's why it must run after `wrap-current-user-info`, which is
  what resolves those token scopes. The scope itself is declared in
  [[metabase.api-scope.data-app]].

  Narrowed requests also carry `:data-app-scoped?`, so downstream auth middleware that
  rewrites `:token-scopes` — the agent API's, on a JWT `scope` claim — can tell a confinement
  decision made here from an absent one and refuse to widen it back out. The HTTP action grant
  requires it too, so a token whose own scopes include the data-app scope runs no app's HTTP
  actions, header or not."
  (:require
   [metabase.api-scope.data-app :as api-scope]
   [metabase.data-apps.core :as data-apps]))

(set! *warn-on-reflection* true)

(def ^:private data-app-token-scopes
  "The scope set a data-app request is confined to — the scope declared in
  [[metabase.api-scope.data-app]] and carried by the `{:scope api-scope/data-app}` endpoint
  tags."
  #{api-scope/data-app})

(defn- narrow-to-data-app?
  "True when `request` carries the data-app client marker on a credential this may confine.

  MCP visualization iframes are excluded even though they look full-access here:
  `wrap-current-user-info` hands them `#{::scope/unrestricted}` deliberately, because their
  authorization boundary is the route allowlist in [[metabase.server.middleware.session]]
  rather than the scope set. Narrowing one would cost it the `/api/embed-mcp` routes, which
  carry no `data-app` tag, and it is already confined by that allowlist either way."
  [request]
  (and (data-apps/data-app-header? request)
       (not (:mcp-ui-credential request))
       (data-apps/full-access? (:token-scopes request))))

(defn wrap-data-app-scope
  "When a request comes from a sandboxed data app (`X-Metabase-Client: data-app`) AND is
  otherwise full-access, confine it to the `data-apps:base` scope."
  [handler]
  (fn [request respond raise]
    (handler (cond-> request
               (narrow-to-data-app? request) (assoc :token-scopes     data-app-token-scopes
                                                    :data-app-scoped? true))
             respond raise)))

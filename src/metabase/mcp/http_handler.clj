(ns metabase.mcp.http-handler
  "What MCP adds to the application's HTTP handler."
  (:require
   [metabase.mcp.core :as mcp]
   [metabase.mcp.paths :as mcp.paths]
   [metabase.oauth-server.core :as oauth-server]))

(defn- resolve-ui-credential
  "The claims of a valid MCP Apps UI `credential` while the OAuth access token that minted it is unrevoked, else nil."
  [credential]
  (when-let [{:keys [tid] :as claims} (mcp/resolve-ui-credential credential)]
    (when (oauth-server/access-token-unrevoked? tid)
      claims)))

(def options
  "Options for [[metabase.server.core/make-handler]].
  They add MCP origins to CORS and let the session middleware accept OAuth bearer tokens and MCP UI credentials.
  On the MCP endpoint paths the session middleware accepts a bearer token and nothing else.
  The fns are passed as vars, so redefining one takes effect without rebuilding the handler."
  {:cors               {:origins-fn         #'mcp/cors-origins
                        :sandbox-origin?-fn #'mcp/sandbox-origin?}
   :oauth-bearer       {:extract-token     #'oauth-server/extract-bearer-token
                        :resolve-token     #'oauth-server/resolve-access-token
                        :full-access-scope oauth-server/full-access-scope
                        :mcp-scopes        (set (mcp/v2-scopes))
                        :bearer-only-paths mcp.paths/endpoint-paths
                        :set-client-last-used-at #'oauth-server/set-client-last-used-at-if-due!}
   :mcp-ui-credentials {:on-surface?        #'mcp/ui-credential-on-surface?
                        :resolve-credential #'resolve-ui-credential
                        :scope-satisfied?   #'mcp/ui-credential-scope-satisfied?}})

(ns metabase.sso.oidc.test-util
  "A local OIDC identity provider stub for tests of the OIDC configuration check."
  (:require
   [metabase.server.test-util :as server.tu]
   [metabase.util.json :as json]))

(set! *warn-on-reflection* true)

(defn token-error-response
  "A token endpoint response with HTTP `status` and an RFC 6749 error body: `error` is `error-code`, and
  `error_description` is `stub refused: <error-code>`."
  [status error-code]
  {:status  status
   :headers {"Content-Type" "application/json"}
   :body    (json/encode {:error error-code :error_description (str "stub refused: " error-code)})})

(defn closed-port-url
  "An `http://localhost` URL on a port that nothing listens on."
  []
  (let [port (with-open [socket (java.net.ServerSocket. 0)]
               (.getLocalPort socket))]
    (str "http://localhost:" port)))

(defn do-with-stub-idp
  "Calls `f` with the issuer URI of a stub IdP on a free local port, and returns what `f` returns. The stub serves a
  discovery document, with `grant-types-supported` as its `grant_types_supported` when non-nil, then passed through
  `update-discovery` when given. The stub's token endpoint answers every request with the Ring response
  `token-response`. The stub stops when `f` returns."
  [{:keys [token-response grant-types-supported update-discovery]
    :or   {update-discovery identity}} f]
  (let [issuer (promise)]
    (server.tu/do-with-test-server
     (fn [{:keys [uri]} respond _raise]
       (respond
        (case uri
          "/.well-known/openid-configuration"
          {:status  200
           :headers {"Content-Type" "application/json"}
           :body    (json/encode (update-discovery
                                  (cond-> {:issuer                 @issuer
                                           :authorization_endpoint (str @issuer "/authorize")
                                           :token_endpoint         (str @issuer "/token")
                                           :jwks_uri               (str @issuer "/jwks")}
                                    (some? grant-types-supported)
                                    (assoc :grant_types_supported grant-types-supported))))}
          "/token"
          token-response
          {:status 404 :body "Not found"})))
     (fn [url]
       (deliver issuer url)
       (f url)))))

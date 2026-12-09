(ns metabase.sso.oidc.test-util
  "A local OIDC identity provider stub for tests of the OIDC configuration check."
  (:require
   [metabase.util.json :as json]
   [ring.adapter.jetty :as jetty])
  (:import
   (org.eclipse.jetty.server Server)))

(set! *warn-on-reflection* true)

(defn token-error-response
  "A token endpoint response with HTTP `status` and an RFC 6749 error body for `error-code`."
  [status error-code]
  {:status  status
   :headers {"Content-Type" "application/json"}
   :body    (json/encode {:error error-code :error_description (str "stub refused: " error-code)})})

(defn do-with-stub-idp
  "Serve a discovery document and a token endpoint that answers every request with `token-response` (a Ring
  response) on a local port, and call `f` with the issuer URI."
  [token-response f]
  (let [port    (promise)
        url     #(str "http://localhost:" @port %)
        handler (fn [{:keys [uri]}]
                  (case uri
                    "/.well-known/openid-configuration"
                    {:status  200
                     :headers {"Content-Type" "application/json"}
                     :body    (json/encode {:issuer                 (url "")
                                            :authorization_endpoint (url "/authorize")
                                            :token_endpoint         (url "/token")
                                            :jwks_uri               (url "/jwks")})}
                    "/token"
                    token-response
                    {:status 404}))
        ^Server server (jetty/run-jetty handler {:port 0 :join? false})]
    (try
      (deliver port (.. server getURI getPort))
      (f (url ""))
      (finally
        (.stop server)))))

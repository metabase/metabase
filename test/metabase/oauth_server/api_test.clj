(ns ^:synchronized metabase.oauth-server.api-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [metabase.api-keys.core :as api-key]
   [metabase.app-db.core :as mdb]
   [metabase.auth-identity.core :as auth-identity]
   [metabase.config.core :as config]
   [metabase.mcp.core :as mcp]
   [metabase.oauth-server.api.oauth :as api.oauth]
   [metabase.oauth-server.core :as oauth-server]
   [metabase.oauth-server.test-util :as oauth-server.tu]
   [metabase.test :as mt]
   [metabase.test.http-client :as client]
   [metabase.util :as u]
   [metabase.util.secret :as u.secret]
   [metabase.util.throttle :as u.throttle]
   [oidc-provider.store :as oidc.store]
   [oidc-provider.util :as oidc-util]
   [toucan2.core :as t2])
  (:import
   (java.net URLEncoder)
   (java.security MessageDigest)
   (java.util Base64)))

;; reset-provider! is safe here — it resets a local atom, no global side effects.
(use-fixtures :each (fn [thunk]
                      (oauth-server/reset-provider!)
                      (oauth-server.tu/reset-token-throttlers!)
                      (try
                        (binding [client/*url-prefix* ""]
                          (thunk))
                        (finally
                          (oauth-server.tu/reset-token-throttlers!)
                          (oauth-server/reset-provider!)))))

(def ^:private removed-agent-api-scopes
  "The scopes the endpoints of the Agent API declared. The API was removed in 0.67. Metabot tools still declare
  `agent:search`, `agent:resource:read`, `agent:question:create` and `agent:dashboard:create`, so those four stay
  registered. The other eleven are not registered any more. The OAuth server grants none of the fifteen: no MCP tool
  and no REST endpoint accepts one."
  ["agent:collection:create" "agent:dashboard:create" "agent:dashboard:update" "agent:metric:create"
   "agent:metric:update" "agent:query" "agent:query:construct" "agent:query:execute" "agent:question:create"
   "agent:question:execute" "agent:question:update" "agent:resource:read" "agent:search" "agent:sql:construct"
   "agent:sql:execute"])

(deftest discovery-endpoint-test
  (testing "Discovery endpoint returns valid OAuth metadata"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled true]
      (let [response (mt/user-http-request :crowberto :get 200
                                           ".well-known/oauth-authorization-server")]
        (is (=? {:issuer                 "http://localhost:3000"
                 :authorization_endpoint string?
                 :token_endpoint         string?
                 :response_types_supported sequential?
                 :registration_endpoint  "http://localhost:3000/oauth/register"}
                response))
        (is (nil? (:jwks_uri response)))
        (is (nil? (:id_token_signing_alg_values_supported response)))))))

(deftest protected-resource-metadata-test
  (testing "each MCP path advertises *itself* as the OAuth protected resource (RFC 9728), so a strict
            client connecting via an alias sees a resource value matching the URL it hit"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (doseq [path ["/api/metabase-mcp" "/api/mcp"]]
        (testing path
          (let [response (mt/user-http-request :crowberto :get 200
                                               (str ".well-known/oauth-protected-resource" path))]
            (is (=? {:resource                 (str "http://localhost:3000" path)
                     :authorization_servers    ["http://localhost:3000"]
                     :bearer_methods_supported ["header"]
                     :scopes_supported         sequential?}
                    response))))))))

(deftest protected-resource-metadata-advertises-every-v2-scope-test
  (testing "ENG-11089: every protected-resource endpoint, including the bare one, advertises every v2 scope. Claude
            Code and the Claude connectors take their first-login scope from `scopes_supported` here, and a manual
            reconnect from the connector settings asks for exactly this list, so a scope left out is one that client
            can never be granted. Every advertised scope must be accepted by the `:resource` the document names, or
            the first login is narrowed away; asserted against that `:resource` rather than the URL requested, so the
            two cannot drift."
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (doseq [url [".well-known/oauth-protected-resource"
                   ".well-known/oauth-protected-resource/api/metabase-mcp"
                   ".well-known/oauth-protected-resource/api/mcp"]]
        (testing url
          (let [response (mt/user-http-request :crowberto :get 200 url)]
            (is (= #{"agent:content:read" "agent:content:write" "agent:query:run"
                     "agent:sql:run" "agent:delivery:write"}
                   (set (:scopes_supported response))))))))))

(deftest authorization-server-metadata-stays-wide-test
  (testing "GHY-4543: the RFC 8414 document keeps advertising every v2 scope. Codex requests exactly this list on every
            login and never steps up, so narrowing it would strand Codex at the baseline. BOT-2656: it advertises no
            scope of the Agent API removed in 0.67."
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (let [advertised (set (:scopes_supported (mt/user-http-request :crowberto :get 200
                                                                     ".well-known/oauth-authorization-server")))]
        (is (= #{"agent:content:read" "agent:content:write" "agent:query:run" "agent:sql:run" "agent:delivery:write"}
               advertised))))))

(deftest protected-resource-metadata-bare-path-test
  (testing "GET /.well-known/oauth-protected-resource (no resource suffix) serves JSON advertising the canonical resource (BOT-1617)"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (let [response (mt/user-http-request :crowberto :get 200
                                           ".well-known/oauth-protected-resource")]
        (is (=? {:resource                 "http://localhost:3000/api/metabase-mcp"
                 :authorization_servers    ["http://localhost:3000"]
                 :bearer_methods_supported ["header"]}
                response))
        (testing "the bare path is the one clients probe, so it advertises the same scopes as the canonical
                  path it names, and none of the retired per-entity agent-API scopes"
          (is (= #{"agent:content:read" "agent:content:write" "agent:query:run"
                   "agent:sql:run" "agent:delivery:write"}
                 (set (:scopes_supported response))))
          (is (not (contains? (set (:scopes_supported response)) "agent:question:create"))))))))

(deftest discovery-endpoint-rebuilds-on-site-url-change-test
  (testing "Discovery advertises endpoints for the *current* site-url, even after it changes (BOT-1617)"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (is (=? {:issuer "http://localhost:3000"}
              (mt/user-http-request :crowberto :get 200 ".well-known/oauth-authorization-server"))))
    (mt/with-temporary-setting-values [site-url "https://mb.example.com"]
      (is (=? {:issuer                "https://mb.example.com"
               :authorization_endpoint "https://mb.example.com/oauth/authorize"
               :token_endpoint         "https://mb.example.com/oauth/token"}
              (mt/user-http-request :crowberto :get 200 ".well-known/oauth-authorization-server"))))))

;;; ----------------------------------------- Dynamic Client Registration ----------------------------------------------

(defn- register-client!
  "Helper to register a dynamic client via POST /oauth/register."
  [body & {:keys [expected-status] :or {expected-status 201}}]
  (client/client :post expected-status "oauth/register" body))

(defn- read-client-config
  "Helper to read client config via GET /oauth/register/:client-id with bearer token."
  [client-id token & {:keys [expected-status] :or {expected-status 200}}]
  (client/client :get expected-status (str "oauth/register/" client-id)
                 {:request-options {:headers {"authorization" (str "Bearer " token)}}}))

(deftest dynamic-register-valid-test
  (testing "POST /oauth/register with valid metadata returns 201 with credentials"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled true]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [response (register-client! {:redirect_uris               ["https://example.com/callback"]
                                          :client_name                "Test Client"
                                          :token_endpoint_auth_method "client_secret_basic"})]
          (is (=? {:client_id                 string?
                   :client_secret             string?
                   :registration_access_token string?
                   :redirect_uris             ["https://example.com/callback"]
                   :client_name               "Test Client"}
                  response)))))))

(deftest dynamic-register-missing-redirect-uris-test
  (testing "POST /oauth/register with missing redirect_uris returns 400"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled true]
      (let [response (register-client! {:client_name "No Redirects"}
                                       :expected-status 400)]
        (is (=? {:error "invalid_client_metadata"} response))))))

(deftest dynamic-register-non-https-redirect-test
  (testing "POST /oauth/register with non-HTTPS redirect URI returns 400"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled true]
      (let [response (register-client! {:redirect_uris ["http://example.com/callback"]}
                                       :expected-status 400)]
        (is (=? {:error "invalid_client_metadata"} response))))))

(deftest dynamic-register-native-http-localhost-allowed-test
  (testing "POST /oauth/register with application_type=native allows HTTP localhost redirect URI"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled true]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [response (register-client! {:redirect_uris    ["http://localhost:8080/callback"]
                                          :application_type "native"})]
          (is (=? {:client_id     string?
                   :redirect_uris ["http://localhost:8080/callback"]}
                  response)))))))

(deftest dynamic-register-sets-registration-type-test
  (testing "Dynamically registered client has registration_type = dynamic"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled true]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [response  (register-client! {:redirect_uris ["https://example.com/callback"]})
              client-id (:client_id response)
              db-client (t2/select-one :model/OAuthClient :client_id client-id)]
          (is (= "dynamic" (:registration_type db-client))))))))

(deftest dynamic-register-records-registered-event-test
  (testing "POST /oauth/register records a `registered` audit event with no user for the new client"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled true]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [response  (register-client! {:redirect_uris ["https://example.com/callback"]})
              client-pk (t2/select-one-pk :model/OAuthClient :client_id (:client_id response))
              events    (t2/select :model/OAuthClientEvent :oauth_client_id client-pk)]
          (is (= 1 (count events)) "Exactly one client event row should have been created")
          (is (= "registered" (:event_type (first events))))
          (is (nil? (:user_id (first events)))))))))

(deftest dynamic-client-read-valid-test
  (testing "GET /oauth/register/:client-id with valid registration_access_token returns 200"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled true]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [reg-response  (register-client! {:redirect_uris ["https://example.com/callback"]
                                               :client_name   "Read Test"})
              client-id     (:client_id reg-response)
              token         (:registration_access_token reg-response)
              read-response (read-client-config client-id token)]
          (is (=? {:client_id     client-id
                   :redirect_uris ["https://example.com/callback"]}
                  read-response)))))))

(deftest dynamic-client-read-invalid-token-test
  (testing "GET /oauth/register/:client-id with invalid token returns 401"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled true]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [reg-response (register-client! {:redirect_uris ["https://example.com/callback"]})
              client-id    (:client_id reg-response)
              response     (read-client-config client-id "wrong-token" :expected-status 401)]
          (is (= "invalid_token" (:error response))))))))

(deftest dynamic-client-read-missing-token-test
  (testing "GET /oauth/register/:client-id with missing Authorization header returns 401"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled true]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [reg-response (register-client! {:redirect_uris ["https://example.com/callback"]})
              client-id    (:client_id reg-response)]
          ;; Use mt/user-http-request (which doesn't set Authorization header, only session header)
          (is (= "invalid_token"
                 (:error (mt/user-http-request :crowberto :get 401
                                               (str "oauth/register/" client-id))))))))))

(deftest dynamic-client-read-wrong-client-id-test
  (testing "GET /oauth/register/:client-id with wrong client-id returns 401"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled true]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [reg-response (register-client! {:redirect_uris ["https://example.com/callback"]})
              token        (:registration_access_token reg-response)
              response     (read-client-config "nonexistent-client" token :expected-status 401)]
          (is (= "invalid_token" (:error response))))))))

;;; --------------------------------- Dynamic Registration Security Tests -----------------------------------------

(deftest dynamic-register-disabled-test
  (testing "POST /oauth/register returns 403 when dynamic registration is disabled"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled false]
      (let [response (register-client! {:redirect_uris ["https://example.com/callback"]}
                                       :expected-status 403)]
        (is (= "registration_not_supported" (:error response)))))))

(deftest dynamic-register-rejects-unregistered-scopes-test
  (testing "GHY-4542: registration is unauthenticated, and a client's registered scopes are the ceiling
            `/oauth/authorize` checks requests against. Storing a self-nominated `*` or `agent:*` lets the
            client request it later and receive a token `scope-matches?` treats as a wildcard grant, so
            a `scope` that names no registered scope is rejected before anything is stored. The error
            points the client at the metadata document listing the supported scopes and does not echo
            what it sent."
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled true]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        ;; `agent:query:execute` and `agent:sql:execute` are scopes of the Agent API removed in 0.67, no longer
        ;; registered
        (doseq [scope ["*" "agent:*" "bogus" "* agent:*" "agent:ü\"x\\" "agent:query:execute"
                       "agent:query:execute agent:sql:execute"]]
          (testing (pr-str scope)
            (let [before   (t2/count :model/OAuthClient)
                  response (register-client! {:redirect_uris ["https://example.com/callback"]
                                              :scope         scope}
                                             :expected-status 400)]
              (is (= {:error             "invalid_client_metadata"
                      :error_description (str "None of the requested scopes are supported. Request only scopes "
                                              "listed in scopes_supported at "
                                              "http://localhost:3000/.well-known/oauth-authorization-server")}
                     response)
                  "the description tells the client where the supported scopes are listed, without echoing what it
                   sent, and stays within the RFC 6749 section 5.2 character set")
              (is (= before (t2/count :model/OAuthClient))
                  "no client is stored"))))))))

(deftest dynamic-register-drops-unregistered-scopes-test
  (testing "BOT-2656: a `scope` that names a registered scope and a scope that is not registered registers the
            client for the registered part (RFC 7591 section 3.2.1), and the response names what was stored. The
            scope that is not registered is never stored, so a wildcard cannot become part of the ceiling. A client
            with a fixed scope list from before 0.67, which names scopes of the removed Agent API, can still
            register. BOT-3028: the four of those scopes that Metabot tools still declare are not stored either."
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled true]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (doseq [[label scope expected]
                [["a wildcard" "agent:content:read *" ["agent:content:read"]]
                 ["a hierarchical wildcard, keeping the requested order"
                  "agent:query:run agent:* agent:content:read" ["agent:query:run" "agent:content:read"]]
                 ["a scope that was never registered" "bogus mb:full" ["mb:full"]]
                 ["a scope of the removed Agent API that is no longer registered"
                  "agent:content:read agent:query:execute" ["agent:content:read"]]
                 ["every scope that 0.66 advertised"
                  (str/join " " (concat (mcp/v2-scopes) removed-agent-api-scopes))
                  (vec (mcp/v2-scopes))]]]
          (testing label
            (let [response (register-client! {:redirect_uris ["https://example.com/callback"]
                                              :scope         scope})]
              (is (= (str/join " " expected) (:scope response))
                  "the response names the scope that was stored")
              (is (= expected (:scopes (t2/select-one :model/OAuthClient :client_id (:client_id response))))
                  "only scopes an OAuth token can use are stored"))))))))

(deftest dynamic-register-rejects-empty-scope-test
  (testing "GHY-4542: a client that sends `scope` but leaves it empty would register with no scopes and could
            never authorize, since /oauth/authorize requires a scope. That is rejected rather than silently
            replaced with the default ceiling, which is reserved for a client that omits `scope` entirely
            (pinned in `dynamic-register-accepts-registered-scopes-test`)."
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled true]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        ;; `nil` is encoded as JSON null. Were the key dropped in decoding, the client would get the default
        ;; ceiling and a 201.
        (doseq [body [{:redirect_uris ["https://example.com/callback"] :scope nil}
                      {:redirect_uris ["https://example.com/callback"] :scope ""}
                      {:redirect_uris ["https://example.com/callback"] :scope "   "}]]
          (testing (pr-str body)
            (let [before   (t2/count :model/OAuthClient)
                  response (register-client! body :expected-status 400)]
              (is (= {:error             "invalid_client_metadata"
                      :error_description (str "The scope must not be empty. Omit scope, or include only scopes "
                                              "listed in scopes_supported at "
                                              "http://localhost:3000/.well-known/oauth-authorization-server")}
                     response))
              (is (= before (t2/count :model/OAuthClient))
                  "no client is stored"))))
        (testing "`scope` is a space-delimited string, so an empty JSON array fails the body schema"
          (let [before (t2/count :model/OAuthClient)]
            (register-client! {:redirect_uris ["https://example.com/callback"] :scope []}
                              :expected-status 400)
            (is (= before (t2/count :model/OAuthClient))
                "no client is stored")))))))

(deftest dynamic-register-accepts-registered-scopes-test
  (testing "GHY-4542: rejecting unregistered scopes must not reject registered ones"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled true]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (testing "an explicit set of registered scopes is stored as sent"
          (let [response (register-client! {:redirect_uris ["https://example.com/callback"]
                                            :scope         "agent:content:read agent:query:run"})]
            (is (= #{"agent:content:read" "agent:query:run"}
                   (set (:scopes (t2/select-one :model/OAuthClient :client_id (:client_id response))))))))
        (testing "`mb:full` is registered, and the Metabase CLI registers with it explicitly"
          (let [response (register-client! {:redirect_uris ["https://example.com/callback"]
                                            :scope         oauth-server/full-access-scope})]
            (is (= #{oauth-server/full-access-scope}
                   (set (:scopes (t2/select-one :model/OAuthClient :client_id (:client_id response))))))))
        (testing "omitting `scope` still registers the client with the default ceiling"
          (let [response (register-client! {:redirect_uris ["https://example.com/callback"]})]
            (is (= (set (oauth-server/supported-scopes))
                   (set (:scopes (t2/select-one :model/OAuthClient :client_id (:client_id response))))))))))))

(deftest discovery-registration-endpoint-disabled-test
  (testing "Discovery document omits registration_endpoint when DCR is disabled"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled false]
      (let [response (mt/user-http-request :crowberto :get 200
                                           ".well-known/oauth-authorization-server")]
        (is (not (contains? response :registration_endpoint)))))))

(deftest discovery-registration-endpoint-enabled-test
  (testing "Discovery document includes registration_endpoint when DCR is enabled"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled true]
      (let [response (mt/user-http-request :crowberto :get 200
                                           ".well-known/oauth-authorization-server")]
        (is (= "http://localhost:3000/oauth/register" (:registration_endpoint response)))))))

;;; ----------------------------------------- Authorization Endpoint ------------------------------------------------

(defn- create-test-client!
  "Insert a static OAuth client directly into the database and return a map
   with the client fields plus the plaintext `:client_secret`."
  ([]
   (create-test-client! {}))
  ([overrides]
   (let [client-secret (oidc-util/generate-client-secret)
         defaults      {:client_id          (str (random-uuid))
                        :client_type        "confidential"
                        :client_secret_hash (oidc-util/hash-client-secret client-secret)
                        :redirect_uris      ["https://example.com/callback"]
                        :client_name        "Test Auth Client"
                        :grant_types        ["authorization_code" "refresh_token"]
                        :response_types     ["code"]
                        :scopes             ["mb:full"]
                        :application_type   "web"
                        :registration_type  "static"}
         [inserted]    (t2/insert-returning-instances! :model/OAuthClient (merge defaults overrides))]
     (assoc inserted :client_secret client-secret))))

(deftest authorize-valid-request-test
  (testing "GET /oauth/authorize with valid params returns HTML consent page"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [client    (create-test-client!)
              client-id (:client_id client)
              response  (mt/user-http-request-full-response
                         :crowberto :get 200 "oauth/authorize"
                         :client_id     client-id
                         :redirect_uri  "https://example.com/callback"
                         :response_type "code"
                         :scope         "mb:full"
                         :state         "test-state")
              body      (:body response)]
          (is (str/includes? (get-in response [:headers "Content-Type"]) "text/html"))
          (is (str/includes? body "Test Auth Client"))
          (is (str/includes? body "mb:full"))
          (is (str/includes? body client-id))
          (is (str/includes? body "test-state"))
          (is (str/includes? body "/oauth/authorize/decision")))))))

(defn- authorize-request!
  "GET /oauth/authorize as crowberto with the query `params` key-value pairs, expecting `expected-status`. Returns the
   full response."
  [expected-status & params]
  (apply mt/user-http-request-full-response :crowberto :get expected-status "oauth/authorize" params))

(def ^:private invalid-request-description "The authorization request is invalid.")

(def ^:private invalid-target-description
  "The resource parameter must be an absolute URI without a fragment.")

(def ^:private invalid-token-request-description "The token request is invalid.")

(deftest authorize-invalid-client-id-test
  (testing "GHY-4542: a missing or unknown client identifier is answered with a 400 in the user's browser, with no
            redirect anywhere, even when the request also carries a second error."
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (doseq [client-params [[:client_id "nonexistent-client"] [:client_id ""] []]]
        (testing (pr-str client-params)
          (let [response (apply authorize-request! 400
                                :redirect_uri  "https://example.com/callback"
                                :response_type "code"
                                :scope         "*"
                                :state         "test-state"
                                client-params)]
            (is (= "invalid_request" (get-in response [:body :error])))
            (is (nil? (get-in response [:headers "Location"])))))))))

(deftest authorize-mismatched-redirect-uri-test
  (testing "GHY-4542: a redirect_uri that is missing, or is not registered for the requesting client (matched
            exactly, so a trailing slash, an added query, or another client's registration all count as
            unregistered), is answered with a 400 in the user's browser and no Location header."
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [client-id (:client_id (create-test-client!))]
          (create-test-client! {:redirect_uris ["https://other.example.com/callback"]})
          (doseq [redirect-params [[:redirect_uri "https://evil.com/callback"]
                                   [:redirect_uri "https://example.com/callback/"]
                                   [:redirect_uri "https://example.com/callback?next=https://evil.com"]
                                   ;; registered, but for a different client
                                   [:redirect_uri "https://other.example.com/callback"]
                                   [:redirect_uri ""]
                                   []]]
            (testing (pr-str redirect-params)
              (let [response (apply authorize-request! 400
                                    :client_id     client-id
                                    :response_type "code"
                                    :scope         "*"
                                    :state         "test-state"
                                    redirect-params)]
                (is (= "invalid_request" (get-in response [:body :error])))
                (is (nil? (get-in response [:headers "Location"])))))))))))

(deftest authorize-request-errors-name-their-rfc-error-code-test
  (testing "GHY-4542: every authorize error is a 400 JSON body in the user's browser, and each names the RFC 6749
            section 4.1.2.1 (or RFC 8707) code for what was wrong. oidc-provider labels its response_type and scope
            failures only in the data it throws, which is what these codes are derived from."
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [client-id        (:client_id (create-test-client!))
              public-client-id (:client_id (create-test-client! {:client_type "public"}))]
          (doseq [[description error params]
                  [["an unsupported response_type"
                    "unsupported_response_type" [:client_id client-id :response_type "token"
                                                 :scope "mb:full"]]
                   ["a missing response_type"
                    "invalid_request" [:client_id client-id :scope "mb:full"]]
                   ["a scope the client did not register"
                    "invalid_scope" [:client_id client-id :response_type "code" :scope "agent:sql:execute"]]
                   ["a public client without PKCE"
                    "invalid_request" [:client_id public-client-id :response_type "code"
                                       :scope "mb:full"]]
                   ["code_challenge_method without code_challenge"
                    "invalid_request" [:client_id client-id :response_type "code" :scope "mb:full"
                                       :code_challenge_method "S256"]]
                   ["an unsupported code_challenge_method"
                    "invalid_request" [:client_id client-id :response_type "code" :scope "mb:full"
                                       :code_challenge "abc" :code_challenge_method "plain"]]
                   ["a relative resource indicator"
                    "invalid_target" [:client_id client-id :response_type "code" :scope "mb:full"
                                      :resource "not-absolute"]]
                   ["a resource indicator with a fragment"
                    "invalid_target" [:client_id client-id :response_type "code" :scope "mb:full"
                                      :resource "http://localhost:3000/api/mcp#fragment"]]]]
            (testing description
              (let [response (apply authorize-request! 400
                                    :redirect_uri "https://example.com/callback"
                                    :state        "test-state"
                                    params)]
                (is (= {:error             error
                        ;; every `invalid_target`, however the indicator is wrong, says what a valid one looks like
                        :error_description (if (= error "invalid_target")
                                             invalid-target-description
                                             invalid-request-description)}
                       (:body response)))
                (is (nil? (get-in response [:headers "Location"])))))))))))

(deftest authorize-unauthenticated-test
  (testing "GET /oauth/authorize without session redirects to login page"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (let [response (client/client-full-response :get 302 "oauth/authorize"
                                                  :client_id     "some-client"
                                                  :redirect_uri  "https://example.com/callback"
                                                  :response_type "code")]
        (is (str/starts-with? (get-in response [:headers "Location"])
                              "http://localhost:3000/auth/login?redirect="))))))

;;; ----------------------------------------- Authorization Decision ------------------------------------------------

(defn- get-consent-page!
  "GET the consent page and return the full response (including CSRF cookie).
   Accepts optional extra query params (e.g. PKCE code_challenge)."
  ([user client-id]
   (get-consent-page! user client-id nil))
  ([user client-id extra-params]
   (apply mt/user-http-request-full-response
          user :get 200 "oauth/authorize"
          :client_id     client-id
          :redirect_uri  "https://example.com/callback"
          :response_type "code"
          :scope         "mb:full"
          :state         "test-state"
          (mapcat identity extra-params))))

(defn- form-post-decision!
  "POST form-encoded params to /oauth/authorize/decision as an authenticated user."
  [user params expected-status & {:keys [csrf-cookie]}]
  (mt/user-http-request-full-response
   user :post expected-status "oauth/authorize/decision"
   {:request-options {:headers {"content-type" "application/x-www-form-urlencoded"
                                "cookie"       (when csrf-cookie
                                                 (str "metabase.OAUTH_CSRF=" csrf-cookie))}}}
   params))

(deftest authorize-decision-approve-test
  (testing "POST /oauth/authorize/decision with approved=true returns 302 redirect with code"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [client       (create-test-client!)
              client-id    (:client_id client)
              consent-resp (get-consent-page! :crowberto client-id)
              consent-body (:body consent-resp)
              csrf-token   (oauth-server.tu/hidden-field consent-body "csrf_token")
              csrf-cookie  (oauth-server.tu/csrf-cookie consent-resp)
              params-sig   (oauth-server.tu/hidden-field consent-body "params_sig")
              response     (form-post-decision!
                            :crowberto
                            {:approved      "true"
                             :csrf_token    csrf-token
                             :params_sig    params-sig
                             :client_id     client-id
                             :redirect_uri  "https://example.com/callback"
                             :response_type "code"
                             :scope         "mb:full"
                             :granted_scope "mb:full"
                             :state         "test-state"}
                            302
                            :csrf-cookie csrf-cookie)
              location     (get-in response [:headers "Location"])]
          (is (string? csrf-token) "Consent page should contain a CSRF token")
          (is (string? csrf-cookie) "Response should contain a CSRF cookie")
          (is (= csrf-token csrf-cookie) "Cookie and form token should match")
          (is (string? location) "Should have a Location header")
          (is (str/starts-with? location "https://example.com/callback?"))
          (is (str/includes? location "code="))
          (is (str/includes? location "state=test-state")))))))

(deftest authorize-decision-deny-test
  (testing "POST /oauth/authorize/decision with approved=false returns 302 redirect with error"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [client       (create-test-client!)
              client-id    (:client_id client)
              consent-resp (get-consent-page! :crowberto client-id)
              consent-body (:body consent-resp)
              csrf-token   (oauth-server.tu/hidden-field consent-body "csrf_token")
              csrf-cookie  (oauth-server.tu/csrf-cookie consent-resp)
              params-sig   (oauth-server.tu/hidden-field consent-body "params_sig")
              response     (form-post-decision!
                            :crowberto
                            {:approved      "false"
                             :csrf_token    csrf-token
                             :params_sig    params-sig
                             :client_id     client-id
                             :redirect_uri  "https://example.com/callback"
                             :response_type "code"
                             :scope         "mb:full"
                             :state         "test-state"}
                            302
                            :csrf-cookie csrf-cookie)
              location     (get-in response [:headers "Location"])]
          (is (some? location))
          (is (str/starts-with? location "https://example.com/callback?"))
          (is (str/includes? location "error=access_denied"))
          (is (str/includes? location "state=test-state")))))))

;;; -------------------------------------- Subpath hosting (GIT-10551) ---------------------------------------------

;; Metabase doesn't officially support being hosted under a subpath, but the OAuth consent flow is entirely
;; driven by site-url, so these tests pin the parts of the flow the *browser* sees — the consent form action,
;; the CSRF cookie path, and the login redirect — to subpath-aware values. The server never sees the subpath
;; (the reverse proxy strips it), so the routes themselves are unchanged.

(defn- extract-csrf-cookie-path
  "Extract the Path attribute of the CSRF cookie from the response.
   Checks both the :cookies map and the Set-Cookie header (which may be a string or vector of strings)."
  [response]
  (or (get-in response [:cookies "metabase.OAUTH_CSRF" :path])
      (let [set-cookie (get-in response [:headers "Set-Cookie"])
            cookies    (cond
                         (string? set-cookie)     [set-cookie]
                         (sequential? set-cookie) (vec set-cookie)
                         :else                    [])]
        (some #(when (and (string? %) (str/includes? % "metabase.OAUTH_CSRF="))
                 (second (re-find #"Path=([^;]+)" %)))
              cookies))))

(deftest csrf-cookie-path-follows-site-url-test
  (doseq [[site-url expected-path] {"http://localhost:3000"              "/oauth/authorize"
                                    "http://localhost:3000/metabase"     "/metabase/oauth/authorize"
                                    "http://localhost:3000/metabase/"    "/metabase/oauth/authorize"
                                    "http://localhost:3000/bi/metabase"  "/bi/metabase/oauth/authorize"}]
    (testing (str "site-url " site-url)
      (mt/with-temporary-setting-values [site-url site-url]
        (is (= expected-path (:path (#'api.oauth/csrf-cookie-opts 600))))))))

(deftest subpath-consent-flow-test
  (mt/with-temporary-setting-values [site-url "http://localhost:3000/metabase"]
    (t2/with-transaction [_conn nil {:rollback-only true}]
      (let [client       (create-test-client!)
            client-id    (:client_id client)
            consent-resp (get-consent-page! :crowberto client-id)
            consent-body (:body consent-resp)]
        (testing "the consent form posts to the absolute, subpath-prefixed decision URL"
          (is (str/includes? consent-body
                             "action=\"http://localhost:3000/metabase/oauth/authorize/decision\"")))
        (testing "the CSRF cookie path includes the subpath so the browser sends the cookie with the form POST"
          (is (= "/metabase/oauth/authorize" (extract-csrf-cookie-path consent-resp))))
        (testing "the consent -> decision flow still round-trips"
          (let [csrf-token  (oauth-server.tu/hidden-field consent-body "csrf_token")
                csrf-cookie (oauth-server.tu/csrf-cookie consent-resp)
                params-sig  (oauth-server.tu/hidden-field consent-body "params_sig")
                response    (form-post-decision!
                             :crowberto
                             {:approved      "true"
                              :csrf_token    csrf-token
                              :params_sig    params-sig
                              :client_id     client-id
                              :redirect_uri  "https://example.com/callback"
                              :response_type "code"
                              :scope         "mb:full"
                              :granted_scope "mb:full"
                              :state         "test-state"}
                             302
                             :csrf-cookie csrf-cookie)
                location    (get-in response [:headers "Location"])]
            (is (str/starts-with? location "https://example.com/callback?"))
            (is (str/includes? location "code="))
            (testing "the decision response clears the CSRF cookie at the same subpath-prefixed path
                      (a clear at a different path would leave the old cookie shadowing the next flow)"
              (is (= "/metabase/oauth/authorize" (extract-csrf-cookie-path response))))))))))

(deftest subpath-login-redirect-test
  (testing "unauthenticated GET /oauth/authorize under a subpath"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000/metabase"]
      (let [response (client/client-full-response :get 302 "oauth/authorize"
                                                  :client_id     "some-client"
                                                  :redirect_uri  "https://example.com/callback"
                                                  :response_type "code")
            location (get-in response [:headers "Location"])]
        (testing "the login page URL carries the subpath"
          (is (str/starts-with? location "http://localhost:3000/metabase/auth/login?redirect=")))
        (testing "the redirect param stays basename-relative — the SPA router re-adds the subpath"
          (is (str/includes? location (str "redirect=" (URLEncoder/encode "/oauth/authorize" "UTF-8")))))))))

(defn- approve-or-deny!
  "Drive the consent + decision flow for `client-id` and return the decision response.
   `approved?` chooses approve vs deny."
  [user client-id approved?]
  (let [consent-resp (get-consent-page! user client-id)
        consent-body (:body consent-resp)]
    (form-post-decision!
     user
     {:approved      (str approved?)
      :csrf_token    (oauth-server.tu/hidden-field consent-body "csrf_token")
      :params_sig    (oauth-server.tu/hidden-field consent-body "params_sig")
      :client_id     client-id
      :redirect_uri  "https://example.com/callback"
      :response_type "code"
      :scope         "mb:full"
      :granted_scope "mb:full"
      :state         "test-state"}
     302
     :csrf-cookie (oauth-server.tu/csrf-cookie consent-resp))))

(deftest authorize-decision-records-approved-event-test
  (testing "Approving a registration records a separate `approved` event stamped with the deciding user"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [client (create-test-client!)]
          (approve-or-deny! :crowberto (:client_id client) true)
          (let [events (t2/select :model/OAuthClientEvent :oauth_client_id (:id client))]
            (is (= 1 (count events)))
            (is (= "approved" (:event_type (first events))))
            (is (= (mt/user->id :crowberto) (:user_id (first events))))))))))

(deftest authorize-decision-records-denied-event-test
  (testing "Denying a registration records a separate `denied` event stamped with the deciding user"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [client (create-test-client!)]
          (approve-or-deny! :crowberto (:client_id client) false)
          (let [events (t2/select :model/OAuthClientEvent :oauth_client_id (:id client))]
            (is (= 1 (count events)))
            (is (= "denied" (:event_type (first events))))
            (is (= (mt/user->id :crowberto) (:user_id (first events))))))))))

(deftest authorize-decision-csrf-missing-test
  (testing "POST /oauth/authorize/decision without CSRF token returns 403"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [client    (create-test-client!)
              client-id (:client_id client)
              response  (form-post-decision!
                         :crowberto
                         {:approved      "true"
                          :client_id     client-id
                          :redirect_uri  "https://example.com/callback"
                          :response_type "code"
                          :scope         "mb:full"
                          :state         "test-state"}
                         403)]
          (is (= "csrf_validation_failed" (:error (:body response)))))))))

(deftest authorize-decision-csrf-mismatch-test
  (testing "POST /oauth/authorize/decision with mismatched CSRF token returns 403"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [client       (create-test-client!)
              client-id    (:client_id client)
              consent-resp (get-consent-page! :crowberto client-id)
              csrf-cookie  (oauth-server.tu/csrf-cookie consent-resp)
              response     (form-post-decision!
                            :crowberto
                            {:approved      "true"
                             :csrf_token    "00000000000000000000000000000000"
                             :client_id     client-id
                             :redirect_uri  "https://example.com/callback"
                             :response_type "code"
                             :scope         "mb:full"
                             :state         "test-state"}
                            403
                            :csrf-cookie csrf-cookie)]
          (is (= "csrf_validation_failed" (:error (:body response)))))))))

(deftest authorize-decision-params-tampered-test
  (testing "POST /oauth/authorize/decision with tampered state returns 403 params_tampered"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [client       (create-test-client!)
              client-id    (:client_id client)
              consent-resp (get-consent-page! :crowberto client-id)
              consent-body (:body consent-resp)
              csrf-token   (oauth-server.tu/hidden-field consent-body "csrf_token")
              csrf-cookie  (oauth-server.tu/csrf-cookie consent-resp)
              params-sig   (oauth-server.tu/hidden-field consent-body "params_sig")
              response     (form-post-decision!
                            :crowberto
                            {:approved      "true"
                             :csrf_token    csrf-token
                             :params_sig    params-sig
                             :client_id     client-id
                             :redirect_uri  "https://example.com/callback"
                             :response_type "code"
                             :scope         "mb:full"
                             :state         "tampered-state"}  ;; tampered state
                            403
                            :csrf-cookie csrf-cookie)]
          (is (= "params_tampered" (:error (:body response)))))))))

(deftest authorize-decision-missing-params-sig-test
  (testing "POST /oauth/authorize/decision with missing params_sig returns 403 params_tampered"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [client       (create-test-client!)
              client-id    (:client_id client)
              consent-resp (get-consent-page! :crowberto client-id)
              consent-body (:body consent-resp)
              csrf-token   (oauth-server.tu/hidden-field consent-body "csrf_token")
              csrf-cookie  (oauth-server.tu/csrf-cookie consent-resp)
              response     (form-post-decision!
                            :crowberto
                            {:approved      "true"
                             :csrf_token    csrf-token
                             ;; no params_sig
                             :client_id     client-id
                             :redirect_uri  "https://example.com/callback"
                             :response_type "code"
                             :scope         "mb:full"
                             :state         "test-state"}
                            403
                            :csrf-cookie csrf-cookie)]
          (is (= "params_tampered" (:error (:body response)))))))))

(deftest authorize-decision-non-hex-params-sig-test
  (testing "POST /oauth/authorize/decision with non-hex params_sig returns 403 params_tampered"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [client       (create-test-client!)
              client-id    (:client_id client)
              consent-resp (get-consent-page! :crowberto client-id)
              consent-body (:body consent-resp)
              csrf-token   (oauth-server.tu/hidden-field consent-body "csrf_token")
              csrf-cookie  (oauth-server.tu/csrf-cookie consent-resp)
              response     (form-post-decision!
                            :crowberto
                            {:approved      "true"
                             :csrf_token    csrf-token
                             :params_sig    "zzzz-not-hex!"
                             :client_id     client-id
                             :redirect_uri  "https://example.com/callback"
                             :response_type "code"
                             :scope         "mb:full"
                             :state         "test-state"}
                            403
                            :csrf-cookie csrf-cookie)]
          (is (= "params_tampered" (:error (:body response)))))))))

(deftest authorize-decision-unauthenticated-test
  (testing "POST /oauth/authorize/decision without session returns 401"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (let [response (client/client :post 401 "oauth/authorize/decision"
                                    {:request-options {:headers {"content-type" "application/x-www-form-urlencoded"}}}
                                    {:approved      "true"
                                     :client_id     "some-client"
                                     :redirect_uri  "https://example.com/callback"
                                     :response_type "code"})]
        (is (= "unauthorized" (:error response)))))))

;;; ----------------------------------------- Token Endpoint -------------------------------------------------------

(defn- authorize-and-get-code!
  "Complete the authorize flow and return the authorization code.
   Creates a client, authorizes, and extracts the code from the redirect."
  [client-id]
  (let [consent-resp (get-consent-page! :crowberto client-id)
        body         (:body consent-resp)
        csrf-token   (oauth-server.tu/hidden-field body "csrf_token")
        csrf-cookie  (oauth-server.tu/csrf-cookie consent-resp)
        params-sig   (oauth-server.tu/hidden-field body "params_sig")
        response     (form-post-decision!
                      :crowberto
                      {:approved      "true"
                       :csrf_token    csrf-token
                       :params_sig    params-sig
                       :client_id     client-id
                       :redirect_uri  "https://example.com/callback"
                       :response_type "code"
                       :scope         "mb:full"
                       :granted_scope "mb:full"
                       :state         "test-state"}
                      302
                      :csrf-cookie csrf-cookie)
        location     (get-in response [:headers "Location"])]
    (oauth-server.tu/query-param location "code")))

(defn- token-request!
  "POST to /oauth/token with form-encoded params."
  [params & {:keys [expected-status authorization ip-address full-response?]
             :or   {expected-status 200}}]
  (let [request-options (cond-> {:headers {"content-type" "application/x-www-form-urlencoded"}}
                          authorization (assoc-in [:headers "authorization"] authorization)
                          ip-address    (assoc-in [:headers "x-forwarded-for"] ip-address))
        request         (if full-response? client/client-full-response client/client)]
    (request :post expected-status "oauth/token"
             {:request-options request-options}
             params)))

(set! *warn-on-reflection* true)

(deftest token-auth-code-full-flow-test
  (testing "Authorization code grant -- full flow returns tokens"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [test-client   (create-test-client!)
              client-id     (:client_id test-client)
              client-secret (:client_secret test-client)
              code          (authorize-and-get-code! client-id)]
          (is (some? code) "Should get an authorization code")
          (is (=? {:access_token  string?
                   :token_type    "Bearer"
                   :expires_in    pos-int?
                   :refresh_token string?
                   :scope         string?}
                  (token-request!
                   {:grant_type    "authorization_code"
                    :code          code
                    :redirect_uri  "https://example.com/callback"}
                   :authorization (oauth-server.tu/basic-auth client-id client-secret)))
              "Should return full token response"))))))

(deftest read-only-mode-token-flow-test
  (testing "OAuth clients can exchange codes and refresh tokens in read-only mode"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [{client-id :client_id, client-secret :client_secret} (create-test-client!)
              authorization (oauth-server.tu/basic-auth client-id client-secret)]
          (mt/with-temporary-setting-values [read-only-mode true]
            (let [tokens    (token-request! {:grant_type   "authorization_code"
                                             :code         (authorize-and-get-code! client-id)
                                             :redirect_uri "https://example.com/callback"}
                                            :authorization authorization)
                  refreshed (token-request! {:grant_type    "refresh_token"
                                             :refresh_token (:refresh_token tokens)}
                                            :authorization authorization)]
              (is (=? {:id (mt/user->id :crowberto)}
                      (client/client :get 200 "api/user/current"
                                     {:request-options {:headers {"authorization"
                                                                  (str "Bearer " (:access_token refreshed))}}})))
              (testing "Refresh revokes the rotated refresh token"
                (is (=? {:error "invalid_grant"}
                        (token-request! {:grant_type    "refresh_token"
                                         :refresh_token (:refresh_token tokens)}
                                        :expected-status 400
                                        :authorization authorization)))))))))))

(deftest read-only-mode-dynamic-registration-test
  (testing "Registering a new OAuth client is still blocked in read-only mode"
    (mt/with-temporary-setting-values [site-url                                  "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled true
                                       read-only-mode                            true]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [client-count (t2/count :model/OAuthClient)]
          (is (= {:error "Metabase is in read-only-mode mode!"}
                 (register-client! {:redirect_uris ["https://example.com/callback"]
                                    :client_name   "Read-only Client"}
                                   :expected-status 400)))
          (is (= client-count (t2/count :model/OAuthClient))))))))

(deftest token-auth-code-invalid-code-test
  (testing "GHY-4491: Authorization code grant -- an unknown code is an invalid grant (RFC 6749 section 5.2)"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [test-client   (create-test-client!)
              client-id     (:client_id test-client)
              client-secret (:client_secret test-client)
              response      (token-request!
                             {:grant_type    "authorization_code"
                              :code          "bogus-code"
                              :redirect_uri  "https://example.com/callback"}
                             :expected-status 400
                             :authorization (oauth-server.tu/basic-auth client-id client-secret))]
          (is (=? {:error "invalid_grant"} response)))))))

(deftest token-refusals-throttled-test
  (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
    (t2/with-transaction [_conn nil {:rollback-only true}]
      (let [{client-id :client_id, client-secret :client_secret} (create-test-client!)
            params        {:grant_type   "authorization_code"
                           :code         "bogus-code"
                           :redirect_uri "https://example.com/callback"}
            authorization (oauth-server.tu/basic-auth client-id client-secret)]
        (dotimes [_ 10]
          (is (= "invalid_grant"
                 (:error (token-request! params :expected-status 400 :authorization authorization)))))
        (let [response (token-request! params :expected-status 429 :authorization authorization :full-response? true)]
          (is (= "too_many_requests" (get-in response [:body :error])))
          (is (= (str "Too many attempts! You must wait " (get-in response [:headers "Retry-After"])
                      " seconds before trying again.")
                 (get-in response [:body :error_description])))
          (is (some-> (get-in response [:headers "Retry-After"]) parse-long pos-int?))
          (is (= 10 (count @(:attempts @#'api.oauth/token-ip-throttler)))))))))

(deftest token-ip-refusals-throttled-test
  (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
    (dotimes [_ 50]
      (is (= "invalid_request" (:error (token-request! {:grant_type "authorization_code"
                                                        :client_id  (str (random-uuid))
                                                        :code       "bogus-code"}
                                                       :expected-status 400)))))
    (is (= "too_many_requests"
           (:error (token-request! {:grant_type "authorization_code"
                                    :client_id  (str (random-uuid))
                                    :code       "bogus-code"}
                                   :expected-status 429))))))

(deftest token-rotating-unknown-client-ids-get-only-the-ip-limit-test
  (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
    (dotimes [i 100]
      (is (= (if (< i 50) "invalid_request" "too_many_requests")
             (:error (token-request! {:grant_type "authorization_code"
                                      :client_id  (str (random-uuid))
                                      :code       "bogus-code"}
                                     :expected-status (if (< i 50) 400 429))))))
    (is (empty? @(:attempts @#'api.oauth/token-client-throttler)))))

(deftest token-ip-throttles-do-not-extend-client-lockout-test
  (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
    (t2/with-transaction [_conn nil {:rollback-only true}]
      (doseq [client-attempt-count [0 8 9]]
        (testing (str client-attempt-count " previous client refusals")
          (oauth-server.tu/reset-token-throttlers!)
          (mt/user-http-request :crowberto :get 200 "api/user/current")
          (let [{client-id :client_id, client-secret :client_secret} (create-test-client!)
                ip-address       "198.51.100.6"
                authorization    (oauth-server.tu/basic-auth client-id client-secret)
                params           {:grant_type   "authorization_code"
                                  :code         (authorize-and-get-code! client-id)
                                  :redirect_uri "https://example.com/callback"}
                client-throttler @#'api.oauth/token-client-throttler
                ip-throttler     @#'api.oauth/token-ip-throttler
                now              (u.throttle/now-ms)]
            (reset! (:attempts client-throttler)
                    (repeat client-attempt-count [client-id (- now (* 10 60 1000))]))
            (reset! (:attempts ip-throttler) (repeat 50 [ip-address (- now (* 59 60 1000))]))
            (let [responses (repeatedly 10 #(token-request! params :authorization authorization :ip-address ip-address
                                                            :expected-status 429 :full-response? true))]
              (is (= (repeat 10 "too_many_requests") (map #(get-in % [:body :error]) responses)))
              (is (every? #(some-> (get-in % [:headers "Retry-After"]) parse-long (<= 60)) responses)))
            (is (= client-attempt-count (count @(:attempts client-throttler))))
            (swap! (:attempts ip-throttler)
                   (fn [attempts]
                     (doall (for [[throttle-key timestamp] attempts]
                              [throttle-key (- timestamp (* 60 1000))]))))
            (is (string? (:access_token (token-request! params :authorization authorization
                                                        :ip-address ip-address))))))))))

(deftest token-overlong-body-client-id-rejected-test
  (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
    (let [response (token-request! {:grant_type "authorization_code"
                                    :client_id  (apply str (repeat 256 "a"))
                                    :code       "bogus-code"}
                                   :expected-status 400 :full-response? true)]
      (is (some? (get-in response [:body :errors :client_id])))
      (is (empty? @(:attempts @#'api.oauth/token-client-throttler)))
      (is (empty? @(:attempts @#'api.oauth/token-ip-throttler))))))

(deftest token-requests-that-name-no-client-use-only-ip-throttle-test
  (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
    ;; Revalidated before the transaction, as a session created inside it would be rolled back but stay cached
    (mt/user-http-request :crowberto :get 200 "api/user/current")
    (t2/with-transaction [_conn nil {:rollback-only true}]
      (let [{client-id :client_id, client-secret :client_secret} (create-test-client!)
            ip-address "198.51.100.1"
            long-name  (apply str (repeat 256 "a"))]
        (doseq [[description params authorization]
                [["no client ID"               {}                            nil]
                 ["an empty client ID"         {:client_id ""}               nil]
                 ["an unknown client ID"       {:client_id "no-such-client"} nil]
                 ;; A Basic username, even an empty one, names the client ahead of the body's `client_id`
                 ["an empty Basic username"    {:client_id client-id}        (oauth-server.tu/basic-auth "" "secret")]
                 ["an overlong Basic username" {:client_id client-id}        (oauth-server.tu/basic-auth long-name "secret")]]]
          (testing description
            (oauth-server.tu/reset-token-throttlers!)
            (dotimes [_ 11]
              (is (= "invalid_request"
                     (:error (token-request! (merge {:grant_type "authorization_code" :code "bogus-code"} params)
                                             :authorization authorization :ip-address ip-address
                                             :expected-status 400)))))
            (is (empty? @(:attempts @#'api.oauth/token-client-throttler)))
            (is (= 11 (count @(:attempts @#'api.oauth/token-ip-throttler))))
            (is (string? (:access_token
                          (token-request! {:grant_type   "authorization_code"
                                           :code         (authorize-and-get-code! client-id)
                                           :redirect_uri "https://example.com/callback"}
                                          :ip-address ip-address
                                          :authorization (oauth-server.tu/basic-auth client-id client-secret)))))))))))

(deftest token-client-throttle-is-shared-across-ips-test
  (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
    (t2/with-transaction [_conn nil {:rollback-only true}]
      (mt/user-http-request :crowberto :get 200 "api/user/current")
      (let [{client-id :client_id, client-secret :client_secret} (create-test-client!)]
        (dotimes [i 10]
          (is (= "invalid_request"
                 (:error (token-request! {:grant_type    "refresh_token"
                                          :client_id     client-id
                                          :refresh_token "bogus-token"}
                                         :ip-address (str "198.51.100." (+ 10 i)) :expected-status 400)))))
        (is (= "too_many_requests"
               (:error (token-request! {:grant_type   "authorization_code"
                                        :client_id    client-id
                                        :code         (authorize-and-get-code! client-id)
                                        :redirect_uri "https://example.com/callback"}
                                       :ip-address "198.51.100.3"
                                       :authorization (oauth-server.tu/basic-auth client-id client-secret)
                                       :expected-status 429))))))))

(deftest token-client-throttle-keys-on-the-stored-client-id-test
  (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
    (t2/with-transaction [_conn nil {:rollback-only true}]
      (create-test-client! {:client_id "mixed-case-client"})
      ;; MySQL and MariaDB match these spellings to the client, while H2 and Postgres match none
      (let [spellings ["MIXED-CASE-CLIENT" "míxed-case-client" "mixed-case-client "
                       (str "mixed-case-client" (apply str (repeat 250 " ")))]]
        (dotimes [i 10]
          (is (= "invalid_request"
                 (:error (token-request! {:grant_type "refresh_token" :refresh_token "bogus-token"}
                                         :authorization (oauth-server.tu/basic-auth (nth spellings (mod i (count spellings)))
                                                                                    "wrong-secret")
                                         :ip-address (str "198.51.100." (+ 20 i)) :expected-status 400)))))
        (is (= (if (= :mysql (mdb/db-type)) {"mixed-case-client" 10} {})
               (frequencies (map first @(:attempts @#'api.oauth/token-client-throttler)))))))))

(deftest token-basic-auth-determines-client-throttle-key-test
  (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
    (t2/with-transaction [_conn nil {:rollback-only true}]
      (let [{client-id :client_id} (create-test-client!)
            authorization (oauth-server.tu/basic-auth client-id "wrong-secret")
            params        (fn [] {:grant_type "authorization_code"
                                  :client_id  (str (random-uuid))
                                  :code       "bogus-code"})]
        (dotimes [_ 10]
          (is (= "invalid_request"
                 (:error (token-request! (params) :authorization authorization :expected-status 400)))))
        (is (= "too_many_requests"
               (:error (token-request! (params) :authorization authorization :expected-status 429))))))))

(deftest token-retry-after-covers-the-blocking-windows-test
  (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
    (t2/with-transaction [_conn nil {:rollback-only true}]
      (doseq [[client-age-minutes ip-age-minutes expected-wait]
              [[40 nil 1200] [nil 40 1200] [40 20 2400] [20 40 2400]]]
        (testing (str "client attempts aged " client-age-minutes ", IP attempts aged " ip-age-minutes)
          (mt/user-http-request :crowberto :get 200 "api/user/current")
          (let [{client-id :client_id, client-secret :client_secret} (create-test-client!)
                ip-address "198.51.100.4"
                params     {:grant_type   "authorization_code"
                            :code         (authorize-and-get-code! client-id)
                            :redirect_uri "https://example.com/callback"}
                authorization (oauth-server.tu/basic-auth client-id client-secret)
                client-throttler @#'api.oauth/token-client-throttler
                ip-throttler     @#'api.oauth/token-ip-throttler
                now              (u.throttle/now-ms)
                attempts         (fn [throttler throttle-key age-minutes]
                                   (when age-minutes
                                     (concat (repeat (- (:attempts-threshold throttler) 2)
                                                     [throttle-key (- now (* 10 60 1000))])
                                             (repeat 4 [throttle-key (- now (* age-minutes 60 1000))]))))]
            (reset! (:attempts client-throttler)
                    (attempts client-throttler client-id client-age-minutes))
            (reset! (:attempts ip-throttler) (attempts ip-throttler ip-address ip-age-minutes))
            (let [response (token-request! params :authorization authorization :ip-address ip-address
                                           :expected-status 429 :full-response? true)
                  wait     (some-> (get-in response [:headers "Retry-After"]) parse-long)]
              (is (pos-int? wait))
              (when (pos-int? wait)
                (is (= (str "Too many attempts! You must wait " wait " seconds before trying again.")
                       (get-in response [:body :error_description])))
                (is (<= (- expected-wait 60) wait expected-wait))
                (let [second-response (token-request! params :authorization authorization :ip-address ip-address
                                                      :expected-status 429 :full-response? true)
                      second-wait     (some-> (get-in second-response [:headers "Retry-After"]) parse-long)]
                  (is (pos-int? second-wait))
                  (when (pos-int? second-wait)
                    (is (= (str "Too many attempts! You must wait " second-wait " seconds before trying again.")
                           (get-in second-response [:body :error_description])))
                    (doseq [throttler [client-throttler ip-throttler]]
                      (swap! (:attempts throttler)
                             (fn [recorded]
                               (doall (for [[throttle-key timestamp] recorded]
                                        [throttle-key (- timestamp (* 1000 second-wait))])))))
                    (is (string? (:access_token (token-request! params :authorization authorization
                                                                :ip-address ip-address))))))))))))))

(deftest successful-token-requests-do-not-count-toward-throttle-test
  (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
    (t2/with-transaction [_conn nil {:rollback-only true}]
      (let [{client-id :client_id, client-secret :client_secret} (create-test-client!)
            authorization (oauth-server.tu/basic-auth client-id client-secret)
            code          (authorize-and-get-code! client-id)
            tokens        (token-request! {:grant_type   "authorization_code"
                                           :code         code
                                           :redirect_uri "https://example.com/callback"}
                                          :authorization authorization)]
        (loop [refresh-token (:refresh_token tokens), remaining 51]
          (when (pos? remaining)
            (let [response (token-request! {:grant_type    "refresh_token"
                                            :refresh_token refresh-token}
                                           :authorization authorization)]
              (is (string? (:access_token response)))
              (recur (:refresh_token response) (dec remaining)))))))))

(deftest token-auth-code-wrong-client-test
  (testing "GHY-4491: Authorization code grant -- a code issued to another client is an invalid grant"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [client-a      (create-test-client!)
              client-b      (create-test-client! {:redirect_uris  ["https://other.com/callback"]
                                                  :client_name    "Other Client"
                                                  :grant_types    ["authorization_code"]
                                                  :response_types ["code"]
                                                  :scopes         ["mb:full"]})
              code          (authorize-and-get-code! (:client_id client-a))
              response      (token-request!
                             {:grant_type    "authorization_code"
                              :code          code
                              :redirect_uri  "https://example.com/callback"}
                             :expected-status 400
                             :authorization (oauth-server.tu/basic-auth (:client_id client-b) (:client_secret client-b)))]
          (is (=? {:error "invalid_grant"} response)))))))

(deftest token-auth-code-redirect-uri-mismatch-test
  (testing "GHY-4491: Authorization code grant -- a redirect_uri that differs from the authorization request's is an
            invalid grant"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [{:keys [client_id client_secret]} (create-test-client!)
              code (authorize-and-get-code! client_id)]
          (is (=? {:error "invalid_grant"}
                  (token-request!
                   {:grant_type    "authorization_code"
                    :code          code
                    :redirect_uri  "https://example.com/other-callback"}
                   :expected-status 400
                   :authorization (oauth-server.tu/basic-auth client_id client_secret)))))))))

(deftest token-refresh-grant-test
  (testing "Refresh token grant -- returns new access token"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [test-client    (create-test-client!)
              client-id      (:client_id test-client)
              client-secret  (:client_secret test-client)
              code           (authorize-and-get-code! client-id)
              token-response (token-request!
                              {:grant_type    "authorization_code"
                               :code          code
                               :redirect_uri  "https://example.com/callback"}
                              :authorization (oauth-server.tu/basic-auth client-id client-secret))
              refresh-response (token-request!
                                {:grant_type    "refresh_token"
                                 :refresh_token (:refresh_token token-response)}
                                :authorization (oauth-server.tu/basic-auth client-id client-secret))]
          (is (=? {:access_token string?
                   :token_type   "Bearer"
                   :expires_in   pos-int?}
                  refresh-response)))))))

(deftest refresh-token-has-expiry-test
  (testing "Refresh tokens are stored with an expiry derived from oauth-server-refresh-token-ttl"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"
                                       oauth-server-refresh-token-ttl 7200]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [test-client    (create-test-client!)
              client-id      (:client_id test-client)
              client-secret  (:client_secret test-client)
              code           (authorize-and-get-code! client-id)
              token-response (token-request!
                              {:grant_type    "authorization_code"
                               :code          code
                               :redirect_uri  "https://example.com/callback"}
                              :authorization (oauth-server.tu/basic-auth client-id client-secret))]
          (is (some? (:refresh_token token-response)))
          (let [db-token (t2/select-one :model/OAuthRefreshToken :client_id client-id)]
            (is (some? db-token) "Refresh token should be stored in the database")
            (is (some? (:expiry db-token)) "Refresh token should have an expiry set")
            (when (:expiry db-token)
              (let [now-ms    (u/now-epoch-ms)
                    ;; expiry should be ~7200s from now; allow 60s tolerance
                    expected  (* 7200 1000)
                    actual    (- (:expiry db-token) now-ms)]
                (is (< (abs (- actual expected)) 60000)
                    (str "Refresh token expiry should be ~7200s from now, got "
                         (/ actual 1000.0) "s"))))))))))

(deftest dcr-strips-client-credentials-grant-type-test
  (testing "Dynamic client registration strips client_credentials from grant_types"
    ;; client_credentials tokens have no user context (user_id = NULL) which makes
    ;; them unusable for MCP — validate-bearer-token requires a valid integer user-id.
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled true]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [response (mt/user-http-request :crowberto :post 201 "oauth/register"
                                             {:client_name   "CC Client"
                                              :redirect_uris ["https://example.com/callback"]
                                              :grant_types   ["authorization_code" "client_credentials"]})]
          (is (= ["authorization_code"] (:grant_types response))))))))

(deftest token-wrong-client-secret-test
  (testing "Token request with wrong client secret returns 400"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [test-client (create-test-client!)
              client-id   (:client_id test-client)
              response    (token-request!
                           {:grant_type    "authorization_code"
                            :code          "some-code"
                            :redirect_uri  "https://example.com/callback"}
                           :expected-status 400
                           :authorization (oauth-server.tu/basic-auth client-id "wrong-secret"))]
          (is (=? {:error string?} response)))))))

(deftest token-missing-grant-type-test
  (testing "Missing grant_type -- a malformed request stays invalid_request"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [test-client (create-test-client!)
              response    (token-request!
                           {}
                           :expected-status 400
                           :authorization (oauth-server.tu/basic-auth (:client_id test-client) (:client_secret test-client)))]
          (is (=? {:error "invalid_request"} response)))))))

(deftest token-refresh-missing-refresh-token-test
  (testing "GHY-4491: a refresh_token grant with no refresh_token is a malformed request, not an invalid grant"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [{:keys [client_id client_secret]} (create-test-client!)]
          (is (=? {:error "invalid_request"}
                  (token-request!
                   {:grant_type "refresh_token"}
                   :expected-status 400
                   :authorization (oauth-server.tu/basic-auth client_id client_secret)))))))))

(deftest token-basic-auth-test
  (testing "Client auth via Basic header works"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [test-client   (create-test-client!)
              client-id     (:client_id test-client)
              client-secret (:client_secret test-client)
              code          (authorize-and-get-code! client-id)
              response      (token-request!
                             {:grant_type   "authorization_code"
                              :code         code
                              :redirect_uri "https://example.com/callback"}
                             :authorization (oauth-server.tu/basic-auth client-id client-secret))]
          (is (=? {:access_token string?
                   :token_type   "Bearer"}
                  response)))))))

;;; ----------------------------------------- PKCE Tests -------------------------------------------------------

(defn- pkce-s256-challenge
  "Compute a S256 PKCE code challenge from a code verifier."
  [^String code-verifier]
  (let [digest (.digest (MessageDigest/getInstance "SHA-256") (.getBytes code-verifier "US-ASCII"))]
    (-> (Base64/getUrlEncoder)
        .withoutPadding
        (.encodeToString digest))))

(defn- authorize-and-get-code-with-params!
  "Complete the authorize flow with extra decision params and return the authorization code."
  [client-id extra-params]
  (let [consent-resp (get-consent-page! :crowberto client-id extra-params)
        body         (:body consent-resp)
        csrf-token   (oauth-server.tu/hidden-field body "csrf_token")
        csrf-cookie  (oauth-server.tu/csrf-cookie consent-resp)
        params-sig   (oauth-server.tu/hidden-field body "params_sig")
        response     (form-post-decision!
                      :crowberto
                      (merge {:approved      "true"
                              :csrf_token    csrf-token
                              :params_sig    params-sig
                              :client_id     client-id
                              :redirect_uri  "https://example.com/callback"
                              :response_type "code"
                              :scope         "mb:full"
                              :granted_scope "mb:full"
                              :state         "test-state"}
                             extra-params)
                      302
                      :csrf-cookie csrf-cookie)
        location     (get-in response [:headers "Location"])]
    (oauth-server.tu/query-param location "code")))

(deftest token-auth-code-pkce-s256-test
  (testing "Authorization code grant with S256 PKCE succeeds"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [test-client    (create-test-client!)
              client-id      (:client_id test-client)
              client-secret  (:client_secret test-client)
              code-verifier  "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
              code-challenge (pkce-s256-challenge code-verifier)
              code           (authorize-and-get-code-with-params!
                              client-id
                              {:code_challenge        code-challenge
                               :code_challenge_method "S256"})]
          (is (string? code) "Should get an authorization code")
          (is (=? {:access_token string?
                   :token_type   "Bearer"
                   :expires_in   pos-int?}
                  (token-request!
                   {:grant_type    "authorization_code"
                    :code          code
                    :redirect_uri  "https://example.com/callback"
                    :code_verifier code-verifier}
                   :authorization (oauth-server.tu/basic-auth client-id client-secret)))))))))

(deftest token-auth-code-pkce-missing-verifier-test
  (testing "Authorization code grant with PKCE but missing code_verifier returns error"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [test-client    (create-test-client!)
              client-id      (:client_id test-client)
              client-secret  (:client_secret test-client)
              code-verifier  "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
              code-challenge (pkce-s256-challenge code-verifier)
              code           (authorize-and-get-code-with-params!
                              client-id
                              {:code_challenge        code-challenge
                               :code_challenge_method "S256"})
              response       (token-request!
                              {:grant_type    "authorization_code"
                               :code          code
                               :redirect_uri  "https://example.com/callback"}
                              :expected-status 400
                              :authorization (oauth-server.tu/basic-auth client-id client-secret))]
          (is (=? {:error "invalid_grant"} response)))))))

;;; ----------------------------------------- Expired / Revoked Token Tests ------------------------------------

(deftest token-auth-code-expired-code-test
  (testing "GHY-4491: Authorization code grant with an expired code is an invalid grant"
    (mt/with-temporary-setting-values [site-url                            "http://localhost:3000"
                                       oauth-server-authorization-code-ttl 1]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [test-client   (create-test-client!)
              client-id     (:client_id test-client)
              client-secret (:client_secret test-client)
              code          (authorize-and-get-code! client-id)]
          (is (string? code) "Should get an authorization code")
          (Thread/sleep 1500)
          (is (=? {:error "invalid_grant"}
                  (token-request!
                   {:grant_type    "authorization_code"
                    :code          code
                    :redirect_uri  "https://example.com/callback"}
                   :expected-status 400
                   :authorization (oauth-server.tu/basic-auth client-id client-secret)))))))))

;;; ------------------------------------------ Revocation Endpoint -----------------------------------------------

(defn- revoke-request!
  "POST to /oauth/revoke with form-encoded params."
  [params & {:keys [expected-status authorization]
             :or   {expected-status 200}}]
  (let [request-options (cond-> {:headers {"content-type" "application/x-www-form-urlencoded"}}
                          authorization (assoc-in [:headers "authorization"] authorization))]
    (client/client :post expected-status "oauth/revoke"
                   {:request-options request-options}
                   params)))

(deftest token-refresh-resource-outside-the-grant-keeps-the-generic-description-test
  (testing "GHY-4542: oidc-provider raises `invalid_target` for a refresh whose `resource` is not in the original
            grant, carrying no description of its own. That is a well-formed absolute URI, so answering it with the
            description for an unparseable one would send the client chasing a syntax problem it does not have: only
            this endpoint's own resource check knows the URI was malformed."
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [{:keys [client_id client_secret]} (create-test-client! {:scopes ["agent:content:read"]})
              granted-resource (str "http://localhost:3000" (mcp/mcp-canonical-path))
              consent-resp     (authorize-request! 200
                                                   :client_id     client_id
                                                   :redirect_uri  "https://example.com/callback"
                                                   :response_type "code"
                                                   :scope         "agent:content:read"
                                                   :resource      granted-resource
                                                   :state         "test-state")
              body             (:body consent-resp)
              decision         (form-post-decision!
                                :crowberto
                                {:approved      "true"
                                 :csrf_token    (oauth-server.tu/hidden-field body "csrf_token")
                                 :params_sig    (oauth-server.tu/hidden-field body "params_sig")
                                 :client_id     client_id
                                 :redirect_uri  "https://example.com/callback"
                                 :response_type "code"
                                 ;; the MCP resource accepts it, so narrowing leaves it as requested
                                 :scope         "agent:content:read"
                                 :resource      granted-resource
                                 :state         "test-state"}
                                302
                                :csrf-cookie (oauth-server.tu/csrf-cookie consent-resp))
              tokens           (token-request! {:grant_type   "authorization_code"
                                                :code         (oauth-server.tu/query-param
                                                               (get-in decision [:headers "Location"]) "code")
                                                :redirect_uri "https://example.com/callback"}
                                               :authorization (oauth-server.tu/basic-auth client_id client_secret))]
          (is (some? (:refresh_token tokens)) "the original grant carries the resource it was issued for")
          (is (= {:error             "invalid_target"
                  :error_description invalid-token-request-description}
                 (token-request! {:grant_type    "refresh_token"
                                  :refresh_token (:refresh_token tokens)
                                  :resource      "https://other.example.com/api/mcp"}
                                 :expected-status 400
                                 :authorization (oauth-server.tu/basic-auth client_id client_secret)))))))))

(deftest token-refresh-revoked-token-test
  (testing (str "GHY-4491: a revoked refresh token is an invalid grant (RFC 6749 section 5.2). Claude Code drops its "
                "stored tokens and asks the user to sign in again on invalid_grant, but keeps retrying the dead "
                "tokens on invalid_request.")
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [test-client    (create-test-client!)
              client-id      (:client_id test-client)
              client-secret  (:client_secret test-client)
              code           (authorize-and-get-code! client-id)
              token-response (token-request!
                              {:grant_type    "authorization_code"
                               :code          code
                               :redirect_uri  "https://example.com/callback"}
                              :authorization (oauth-server.tu/basic-auth client-id client-secret))
              refresh-token  (:refresh_token token-response)]
          ;; Revoke via the revocation endpoint (tokens are hashed in the DB)
          (revoke-request!
           {:token refresh-token}
           :authorization (oauth-server.tu/basic-auth client-id client-secret))
          (let [response (token-request!
                          {:grant_type    "refresh_token"
                           :refresh_token refresh-token}
                          :expected-status 400
                          :authorization (oauth-server.tu/basic-auth client-id client-secret))]
            (is (=? {:error "invalid_grant"} response))))))))

(deftest token-refresh-unknown-token-test
  (testing "GHY-4491: an unknown refresh token is an invalid grant"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [{:keys [client_id client_secret]} (create-test-client!)]
          (is (= {:error             "invalid_grant"
                  :error_description invalid-token-request-description}
                 (token-request!
                  {:grant_type    "refresh_token"
                   :refresh_token "not-a-refresh-token"}
                  :expected-status 400
                  :authorization (oauth-server.tu/basic-auth client_id client_secret)))))))))

(deftest token-refresh-other-clients-token-test
  (testing "GHY-4491: a refresh token issued to another client is an invalid grant"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [client-a (create-test-client!)
              client-b (create-test-client!)
              tokens   (token-request!
                        {:grant_type   "authorization_code"
                         :code         (authorize-and-get-code! (:client_id client-a))
                         :redirect_uri "https://example.com/callback"}
                        :authorization (oauth-server.tu/basic-auth (:client_id client-a) (:client_secret client-a)))]
          (is (=? {:error "invalid_grant"}
                  (token-request!
                   {:grant_type    "refresh_token"
                    :refresh_token (:refresh_token tokens)}
                   :expected-status 400
                   :authorization (oauth-server.tu/basic-auth (:client_id client-b) (:client_secret client-b))))))))))

(deftest revocation-valid-token-test
  (testing "Revocation returns 200 for a valid access token"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [test-client   (create-test-client!)
              client-id     (:client_id test-client)
              client-secret (:client_secret test-client)
              code          (authorize-and-get-code! client-id)
              token-resp    (token-request!
                             {:grant_type    "authorization_code"
                              :code          code
                              :redirect_uri  "https://example.com/callback"}
                             :authorization (oauth-server.tu/basic-auth client-id client-secret))
              access-token  (:access_token token-resp)]
          (is (some? access-token))
          (revoke-request!
           {:token access-token}
           :authorization (oauth-server.tu/basic-auth client-id client-secret)))))))

(deftest revocation-unknown-token-test
  (testing "Revocation returns 200 for an unknown token (RFC 7009 S2.2)"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [test-client   (create-test-client!)
              client-id     (:client_id test-client)
              client-secret (:client_secret test-client)]
          (revoke-request!
           {:token "nonexistent-token"}
           :authorization (oauth-server.tu/basic-auth client-id client-secret)))))))

(deftest discovery-includes-revocation-endpoint-test
  (testing "Discovery document includes revocation_endpoint"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled true]
      (let [response (mt/user-http-request :crowberto :get 200
                                           ".well-known/oauth-authorization-server")]
        (is (= "http://localhost:3000/oauth/revoke"
               (:revocation_endpoint response)))))))

;;; ----------------------------------------- Bearer Token Parsing ---------------------------------------------------

(deftest extract-bearer-token-test
  (testing "standard Bearer token"
    (is (= "abc123" (oauth-server/extract-bearer-token {:headers {"authorization" "Bearer abc123"}}))))
  (testing "case-insensitive prefix"
    (is (= "TOKEN" (oauth-server/extract-bearer-token {:headers {"authorization" "bearer TOKEN"}}))))
  (testing "trims whitespace after prefix"
    (is (= "TOKEN" (oauth-server/extract-bearer-token {:headers {"authorization" "Bearer  TOKEN"}}))))
  (testing "Bearer with no token returns empty string"
    (is (= "" (oauth-server/extract-bearer-token {:headers {"authorization" "Bearer "}}))))
  (testing "missing header returns nil"
    (is (nil? (oauth-server/extract-bearer-token {:headers {}}))))
  (testing "empty header returns nil"
    (is (nil? (oauth-server/extract-bearer-token {:headers {"authorization" ""}}))))
  (testing "non-Bearer scheme returns nil"
    (is (nil? (oauth-server/extract-bearer-token {:headers {"authorization" "Basic abc123"}})))))

;;; ----------------------------------------- State Round-Trip -------------------------------------------------------

(deftest authorize-state-special-characters-test
  (testing "OAuth state with special characters survives the authorize round-trip"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        ;; Test that special characters in state survive the authorize → consent → decision
        ;; round-trip. Includes `/`, `=`, `&`, and space. Literal `+` is excluded because
        ;; codec/url-encode (RFC 3986) doesn't percent-encode it, so ring's query parser
        ;; decodes it as space. We can't pre-encode it as `%2B` either — codec/url-encode
        ;; double-escapes the `%` to `%252B`. In a real client flow, `+` is sent as `%2B`
        ;; and round-trips correctly.
        (let [state         "abc/=&foo=bar baz"
              client        (create-test-client!)
              client-id     (:client_id client)
              consent-resp  (mt/user-http-request-full-response
                             :crowberto :get 200 "oauth/authorize"
                             :client_id     client-id
                             :redirect_uri  "https://example.com/callback"
                             :response_type "code"
                             :scope         "mb:full"
                             :state         state)
              consent-body  (:body consent-resp)
              csrf-token    (oauth-server.tu/hidden-field consent-body "csrf_token")
              csrf-cookie   (oauth-server.tu/csrf-cookie consent-resp)
              params-sig    (oauth-server.tu/hidden-field consent-body "params_sig")]
          (is (some? params-sig) "Should extract params_sig from consent page")
          (let [response (form-post-decision!
                          :crowberto
                          {:approved      "true"
                           :csrf_token    csrf-token
                           :params_sig    params-sig
                           :client_id     client-id
                           :redirect_uri  "https://example.com/callback"
                           :response_type "code"
                           :scope         "mb:full"
                           :granted_scope "mb:full"
                           :state         state}
                          302
                          :csrf-cookie csrf-cookie)
                location (get-in response [:headers "Location"])]
            (is (str/includes? location "state="))
            (is (str/includes? location (URLEncoder/encode state "UTF-8")))))))))

;;; ----------------------------------------- Consent Page Security --------------------------------------------------

(deftest consent-page-xss-client-name-test
  (testing "Client name with HTML/script tags is escaped in the consent page"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [xss-name  "<script>alert('xss')</script>"
              client    (create-test-client! {:client_name xss-name})
              client-id (:client_id client)
              response  (mt/user-http-request-full-response
                         :crowberto :get 200 "oauth/authorize"
                         :client_id     client-id
                         :redirect_uri  "https://example.com/callback"
                         :response_type "code"
                         :scope         "mb:full"
                         :state         "test-state")
              body      (:body response)]
          (is (not (str/includes? body "<script>alert('xss')</script>"))
              "Raw script tags must not appear in the consent page")
          (is (str/includes? body "&lt;script&gt;")
              "Script tags should be HTML-escaped"))))))

;;; ----------------------------------- RFC 8707 resource narrowing -----------------------------------

(defn- mcp-resource-uri []
  (str "http://localhost:3000" (mcp/mcp-canonical-path)))

(deftest authorize-narrows-scope-to-mcp-resource-test
  (testing "an RFC 8707 `resource` indicator naming the MCP surface narrows the grant to the
            scopes that surface accepts, so the consent screen asks for what the token can actually
            be used for rather than everything the client registered"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [wide         "agent:content:read mb:full agent:sql:execute"
              ;; the v2 path
              mcp-uri      (str "http://localhost:3000" (mcp/mcp-canonical-path))
              client-id    (:client_id (create-test-client!
                                        {:scopes ["agent:content:read" "mb:full" "agent:sql:execute"]}))
              consent-resp (mt/user-http-request-full-response
                            :crowberto :get 200 "oauth/authorize"
                            :client_id     client-id
                            :redirect_uri  "https://example.com/callback"
                            :response_type "code"
                            :scope         wide
                            :resource      mcp-uri
                            :state         "test-state")
              body         (:body consent-resp)
              shown-scope  (oauth-server.tu/hidden-field body "scope")]
          (testing "the v2 scope survives; the REST scope and the scope of the removed Agent API are gone"
            (is (= "agent:content:read" shown-scope))
            (is (not (str/includes? body "mb:full")))
            (is (not (str/includes? body "agent:sql:execute"))))
          (testing "approving the narrowed request still verifies — narrowing happens before the
                    params are signed, so the consent form round-trips intact"
            (let [response (form-post-decision!
                            :crowberto
                            {:approved      "true"
                             :csrf_token    (oauth-server.tu/hidden-field body "csrf_token")
                             :params_sig    (oauth-server.tu/hidden-field body "params_sig")
                             :client_id     client-id
                             :redirect_uri  "https://example.com/callback"
                             :response_type "code"
                             :scope         shown-scope
                             :resource      mcp-uri
                             :state         "test-state"}
                            302
                            :csrf-cookie (oauth-server.tu/csrf-cookie consent-resp))]
              (is (str/includes? (get-in response [:headers "Location"]) "code="))))
          (testing "a client cannot re-widen the scope on the way back: the signature covers the
                    narrowed params, so posting the original wide scope is rejected as tampering"
            (let [response (form-post-decision!
                            :crowberto
                            {:approved      "true"
                             :csrf_token    (oauth-server.tu/hidden-field body "csrf_token")
                             :params_sig    (oauth-server.tu/hidden-field body "params_sig")
                             :client_id     client-id
                             :redirect_uri  "https://example.com/callback"
                             :response_type "code"
                             :scope         wide
                             :resource      mcp-uri
                             :state         "test-state"}
                            403
                            :csrf-cookie (oauth-server.tu/csrf-cookie consent-resp))]
              (is (= "params_tampered" (get-in response [:body :error]))))))))))

(deftest authorize-legacy-mcp-client-can-request-v2-scopes-test
  (testing (str "GHY-4343: a client that registered against a shipped v0.60-v0.63 release snapshotted only the "
                "pre-v2 per-entity agent scopes, and `validate-scope` rejects any requested scope absent from that "
                "snapshot, so a user forced to re-authorize is answered with a 400 `invalid_scope` JSON body "
                "rendered raw in their browser tab and has no in-product recovery path. "
                "`WidenDynamicOAuthClientScopesForMcpV2` unions the v2 scopes into every dynamically registered "
                "client's snapshot so the request validates and reaches consent.")
    ;; GHY-4543: reading a dynamic client now adds the five v2 scopes whatever the registration setting says, so the
    ;; request reaches consent with or without the migration applied. Registration is disabled so only that MCP part
    ;; of the ceiling applies. A static client carrying the same legacy snapshot is the control: it is never widened,
    ;; so it shows what the stored snapshot alone decides.
    (mt/with-temporary-setting-values [site-url                                  "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled false]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [legacy-scopes ["agent:question:create" "agent:sql:construct" "agent:viz:mcp-ui:query"]
              v2-scopes     ["agent:content:read" "agent:content:write" "agent:query:run"
                             "agent:sql:run" "agent:delivery:write"]
              authorize!    (fn [client-id expected-status]
                              (mt/user-http-request-full-response
                               :crowberto :get expected-status "oauth/authorize"
                               :client_id     client-id
                               :redirect_uri  "https://example.com/callback"
                               :response_type "code"
                               :scope         (str/join " " v2-scopes)
                               :resource      (mcp-resource-uri)
                               :state         "test-state"))
              consent!      (fn [response]
                              (is (str/includes? (get-in response [:headers "Content-Type"]) "text/html")
                                  "the user sees a consent page, not a JSON error body rendered in their browser tab")
                              (is (str/includes? (:body response) "agent:content:read")
                                  "and the five v2 scopes are what they are consenting to"))
              static-id     (:client_id (create-test-client! {:scopes legacy-scopes}))
              dynamic-id    (:client_id (create-test-client! {:scopes            legacy-scopes
                                                              :registration_type "dynamic"}))]
          (testing "control: the five v2 scopes are refused against the legacy snapshot alone"
            (is (= {:error             "invalid_scope"
                    :error_description invalid-request-description}
                   (:body (authorize! static-id 400)))))
          (testing "before the migration, the dynamic client reaches consent because reading it widens it"
            (consent! (authorize! dynamic-id 200)))
          ;; Apply what the migration applies. The change class itself is exercised against the changelog in
          ;; `metabase.app-db.custom-migrations-test`; what this test owns is the authorize consequence.
          (t2/update! :model/OAuthClient {:client_id dynamic-id}
                      {:scopes (into legacy-scopes v2-scopes)})
          (testing "after the migration, the same request still reaches consent"
            (consent! (authorize! dynamic-id 200))))))))

(defn- first-non-mcp-default-scope
  "A registered scope that REST endpoints declare and the MCP surface does not accept."
  []
  "data-apps:base")

(defn- do-with-non-mcp-scope-in-ceiling
  "Call `thunk` with [[first-non-mcp-default-scope]] added to the default grant ceiling. The ceiling holds only the MCP
  scopes since the Agent API was removed; the tests that call this cover how the server treats any other ceiling scope."
  [thunk]
  (let [supported-scopes (mt/original-fn #'oauth-server/supported-scopes)]
    (mt/with-dynamic-fn-redefs [oauth-server/supported-scopes
                                (fn [] (conj (supported-scopes) (first-non-mcp-default-scope)))]
      (thunk))))

(deftest grant-ceiling-widens-only-dynamic-clients-test
  (do-with-non-mcp-scope-in-ceiling
   (fn []
     (testing (str "GHY-4543: only a dynamically registered client is widened. It always gains the MCP scopes, and the "
                   "rest of the default ceiling only while dynamic registration is enabled. A static client may request "
                   "exactly what it was registered for.")
       (let [not-mcp   (first-non-mcp-default-scope)
             authorize (fn [registration-type registration-enabled? scope]
                         (mt/with-temporary-setting-values [site-url "http://localhost:3000"
                                                            oauth-server-dynamic-registration-enabled
                                                            registration-enabled?]
                           (t2/with-transaction [_conn nil {:rollback-only true}]
                             ;; see [[register-then-authorize-mcp!]] for why the session is revalidated first
                             (mt/user-http-request :crowberto :get 200 "api/user/current")
                             (let [client-id (:client_id (create-test-client!
                                                          {:scopes            ["agent:content:read"]
                                                           :registration_type registration-type}))]
                               (apply mt/user-http-request-full-response
                                      :crowberto :get "oauth/authorize"
                                      :client_id     client-id
                                      :redirect_uri  "https://example.com/callback"
                                      :response_type "code"
                                      :scope         scope
                                      :state         "test-state"
                                      ;; GHY-4969: an MCP scope survives only a request naming the MCP resource
                                      (when (some #{scope} (mcp/v2-scopes))
                                        [:resource (mcp-resource-uri)]))))))
             consent?  (fn [response] (is (= 200 (:status response)) (pr-str (:body response))))
             refused?  (fn [response]
                         (is (= 400 (:status response)))
                         (is (= "invalid_scope" (get-in response [:body :error]))))]
         (testing "control: a static client reaches consent for the scope it registered for"
           (consent? (authorize "static" true "agent:content:read")))
         (testing "a static client is not widened"
           (refused? (authorize "static" true "agent:content:write")))
         (testing "while registration is enabled, a dynamic client reaches consent for any ceiling scope"
           (consent? (authorize "dynamic" true "agent:content:write"))
           (consent? (authorize "dynamic" true not-mcp)))
         (testing "while registration is disabled, a dynamic client still reaches consent for an MCP scope"
           (consent? (authorize "dynamic" false "agent:content:write")))
         (testing "but not for the rest of the ceiling"
           (refused? (authorize "dynamic" false not-mcp))))))))

(deftest grant-ceiling-widening-respects-mcp-kill-switch-test
  (testing (str "GHY-4543: the MCP-scope widening stops when an admin turns MCP off, so a dynamic client gets no scope "
                "its registration never included for a surface that no longer serves.")
    (let [authorize (fn [mcp-on?]
                      (mt/with-temporary-setting-values [site-url                                  "http://localhost:3000"
                                                         mcp-enabled?                              mcp-on?
                                                         ;; off in both cases, so the only widening under test is the
                                                         ;; unconditional MCP one, not the wider default ceiling
                                                         oauth-server-dynamic-registration-enabled false]
                        (t2/with-transaction [_conn nil {:rollback-only true}]
                          ;; see [[register-then-authorize-mcp!]] for why the session is revalidated first
                          (mt/user-http-request :crowberto :get 200 "api/user/current")
                          (let [client-id (:client_id (create-test-client!
                                                       {:scopes            ["agent:content:read"]
                                                        :registration_type "dynamic"}))]
                            (mt/user-http-request-full-response
                             :crowberto :get "oauth/authorize"
                             :client_id     client-id
                             :redirect_uri  "https://example.com/callback"
                             :response_type "code"
                             :scope         "agent:query:run"
                             :resource      (mcp-resource-uri)
                             :state         "test-state")))))]
      (testing "with MCP enabled a dynamic client is widened onto the MCP scopes and reaches consent"
        (let [response (authorize true)]
          (is (= 200 (:status response)) (pr-str (:body response)))))
      (testing "with MCP disabled it is not widened, so the scope is refused"
        (let [response (authorize false)]
          (is (= 400 (:status response)))
          (is (= "invalid_scope" (get-in response [:body :error]))))))))

(deftest authorize-error-never-redirects-to-a-client-registered-uri-test
  (testing "GHY-4542: dynamic client registration is unauthenticated, so anyone can register a client whose
            redirect_uri points at their own site. If /oauth/authorize delivered its errors by redirecting there,
            a single link on the trusted Metabase host would send any logged-in user straight off-site with no
            consent step: a zero-click open redirector. RFC 9700 section 4.11 says to answer with an error rather
            than redirect when the redirect URI is not trusted, so every authorize error is a 400 rendered in the
            user's own browser and never carries a Location header."
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [off-site  "https://evil.example/callback"
              client-id (:client_id (create-test-client! {:redirect_uris [off-site]}))]
          (doseq [[label params]
                  [["an unregistered scope"                [:response_type "code" :scope "*"]]
                   ["no scope at all"                      [:response_type "code"]]
                   ["a scope the client did not register"  [:response_type "code" :scope "agent:sql:execute"]]
                   ["an unsupported response_type"         [:response_type "token" :scope "mb:full"]]
                   ["a malformed resource indicator"       [:response_type "code" :scope "mb:full"
                                                            :resource "http://bad uri"]]]]
            (testing label
              (let [response (apply authorize-request! 400
                                    :client_id    client-id
                                    :redirect_uri off-site
                                    :state        "test-state"
                                    params)]
                (is (nil? (get-in response [:headers "Location"])))
                (is (not (str/includes? (pr-str (:headers response)) off-site))
                    "no response header names the client's off-site redirect URI")))))))))

(deftest authorize-rejects-fully-narrowed-scope-test
  (testing "when every requested scope is one the named resource does not accept, answer RFC 6749
            `invalid_scope` rather than dropping the parameter. Dropping it renders a consent screen
            listing no permissions and mints a zero-scope token: a handshake that looks successful but
            authorizes nothing, with nothing telling the operator the resource rejected what was asked for."
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [not-mcp   (str oauth-server/full-access-scope " " (first-non-mcp-default-scope))
              client-id (:client_id (create-test-client! {:scopes (str/split not-mcp #" ")}))
              response  (authorize-request! 400
                                            :client_id     client-id
                                            ;; an OAuth token can use both scopes, on the REST API; the v2 resource
                                            ;; accepts neither
                                            :scope         not-mcp
                                            :redirect_uri  "https://example.com/callback"
                                            :response_type "code"
                                            :resource      (str "http://localhost:3000" (mcp/mcp-canonical-path))
                                            :state         "test-state")]
          (is (= {:error             "invalid_scope"
                  :error_description (str "The requested scopes are not accepted by the requested resource. "
                                          "The MCP server's resource URL is http://localhost:3000"
                                          (mcp/mcp-canonical-path) ".")}
                 (:body response))))
        (testing "GHY-4969: the error_description never echoes the client's resource, which may hold characters
                  RFC 6749 forbids there (it allows only printable ASCII)"
          (let [resource  "https://example.com/‮evilé"
                client-id (:client_id (create-test-client! {:scopes ["agent:content:read"]}))
                response  (authorize-request! 400
                                              :client_id     client-id
                                              :scope         "agent:content:read"
                                              :redirect_uri  "https://example.com/callback"
                                              :response_type "code"
                                              :resource      resource
                                              :state         "test-state")
                desc      (get-in response [:body :error_description])]
            (is (= "invalid_scope" (get-in response [:body :error])))
            (is (string? desc))
            (is (not (str/includes? desc "evil")))
            (is (re-matches #"[\x20-\x21\x23-\x5B\x5D-\x7E]*" desc))))))))

(deftest authorize-drops-unregistered-scopes-test
  (testing "GHY-4542: a scope that is not registered via `defscope` is dropped from the request rather than
            refusing it. A client that registered a wildcard such as `*` before registration validated scopes can
            still request it, and `scope-matches?` would honor it as a wildcard grant, so it must not survive; but
            refusing outright strands the user on a JSON error in a browser tab while the client waits, and breaks
            step-up for a client legitimately holding a scope we have since deprecated (`agent:table:read` and
            friends shipped in v0.60-v0.61). RFC 6749 section 3.3 allows issuing a narrower scope than was asked
            for. Filtering happens before resource narrowing, so the two compose."
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (doseq [[label registered requested resource expected absent]
                [["a wildcard alongside a registered scope"
                  ["mb:full" "*"] "mb:full *" nil "mb:full" []]
                 ["a hierarchical wildcard alongside a registered scope"
                  ["mb:full" "agent:*"] "agent:* mb:full" nil "mb:full" []]
                 ["a scope deprecated since the client registered"
                  ["mb:full" "agent:table:read"] "agent:table:read mb:full" nil
                  "mb:full" ["agent:table:read"]]
                 ["several survivors, keeping the requested order"
                  ["mb:full" "data-apps:base" "agent:table:read"]
                  "agent:table:read mb:full data-apps:base" nil
                  "mb:full data-apps:base" ["agent:table:read"]]
                 ["BOT-3028: a registered scope that only Metabot tools declare is dropped too"
                  ["mb:full" "agent:question:create"] "agent:question:create mb:full" nil
                  "mb:full" ["agent:question:create"]]
                 ;; The client's stored scopes still hold it, so the request passes the client's ceiling. It is not
                 ;; registered any more, so it is dropped, and it does not make this a REST request.
                 ["a scope of the Agent API removed in 0.67, alongside an MCP scope and with no resource"
                  ["agent:content:read" "agent:query:execute"] "agent:query:execute agent:content:read" nil
                  "agent:content:read" ["agent:query:execute"]]
                 ["a resource indicator narrowing the survivors further"
                  ["agent:content:read" "data-apps:base" "agent:table:read"]
                  "agent:table:read agent:content:read data-apps:base"
                  (str "http://localhost:3000" (mcp/mcp-canonical-path))
                  "agent:content:read" ["agent:table:read" "data-apps:base"]]]]
          (testing label
            (let [client-id (:client_id (create-test-client! {:scopes registered}))
                  response  (apply authorize-request! 200
                                   :client_id     client-id
                                   :redirect_uri  "https://example.com/callback"
                                   :response_type "code"
                                   :scope         requested
                                   :state         "test-state"
                                   (when resource [:resource resource]))
                  body      (:body response)]
              (is (= expected (oauth-server.tu/hidden-field body "scope"))
                  "the signed scope carries exactly the surviving scopes")
              (doseq [scope absent]
                (is (not (str/includes? body scope))
                    "a dropped scope is nowhere on the consent page")))))))))

(deftest authorize-dropping-unregistered-scopes-never-widens-test
  (testing "GHY-4542: dropping an unregistered scope must narrow the grant, never widen it. `*` is honored as a
            wildcard on the granted side by `scope-matches?`, so a token that still carried it would pass every
            endpoint that declares a scope. Followed through consent, the decision, and the token exchange."
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [{:keys [client_id client_secret]} (create-test-client! {:scopes ["*" "mb:full"]})
              consent-resp (authorize-request! 200
                                               :client_id     client_id
                                               :redirect_uri  "https://example.com/callback"
                                               :response_type "code"
                                               :scope         "* mb:full"
                                               :state         "test-state")
              body         (:body consent-resp)
              granted      (oauth-server.tu/hidden-field body "scope")]
          (is (= "mb:full" granted))
          (let [decision (form-post-decision!
                          :crowberto
                          {:approved      "true"
                           :csrf_token    (oauth-server.tu/hidden-field body "csrf_token")
                           :params_sig    (oauth-server.tu/hidden-field body "params_sig")
                           :client_id     client_id
                           :redirect_uri  "https://example.com/callback"
                           :response_type "code"
                           :scope         granted
                           :granted_scope granted
                           :state         "test-state"}
                          302
                          :csrf-cookie (oauth-server.tu/csrf-cookie consent-resp))
                code     (oauth-server.tu/query-param (get-in decision [:headers "Location"]) "code")
                token    (token-request! {:grant_type   "authorization_code"
                                          :code         code
                                          :redirect_uri "https://example.com/callback"}
                                         :authorization (oauth-server.tu/basic-auth client_id client_secret))]
            (is (= "mb:full" (:scope token))
                "the minted token carries only the registered scope")))))))

(defn- sign-decision-params
  "Sign `oauth-params` with `csrf-token` exactly as the consent page does, so a hand-built form carries a signature
   the decision endpoint accepts."
  [csrf-token oauth-params]
  (#'api.oauth/sign-oauth-params csrf-token oauth-params))

(deftest authorize-decision-enforces-scope-rules-test
  (testing "GHY-4542: the HMAC over the consent form is keyed by the CSRF token, which is printed on the page the
            user is looking at, so the user can recompute it over whatever scope they like. The signature proves no
            third party tampered with the form; it does not prove the scope was ever validated. /authorize/decision
            is the endpoint that issues the code, so it applies the scope rules itself: drop unregistered scopes,
            refuse when none survive, and grant exactly what is left."
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        ;; as :rasta, so this test's decisions don't share :crowberto's per-user decision throttle with the rest of
        ;; the namespace
        (let [{:keys [client_id client_secret]} (create-test-client!
                                                 {:scopes ["*" "mb:full" "agent:table:read"]})
              consent-resp (get-consent-page! :rasta client_id)
              csrf-token   (oauth-server.tu/hidden-field (:body consent-resp) "csrf_token")
              csrf-cookie  (oauth-server.tu/csrf-cookie consent-resp)
              approve!     (fn [scope expected-status & [granted]]
                             (let [params (cond-> {:client_id     client_id
                                                   :redirect_uri  "https://example.com/callback"
                                                   :response_type "code"
                                                   :state         "test-state"}
                                            scope (assoc :scope scope))]
                               (form-post-decision!
                                :rasta
                                (cond-> (assoc params
                                               :approved   "true"
                                               :csrf_token csrf-token
                                               :params_sig (sign-decision-params csrf-token params))
                                  granted (assoc :granted_scope granted))
                                expected-status
                                :csrf-cookie csrf-cookie)))
              refused      {:error             "invalid_request"
                            :error_description "The authorization request is invalid."}]
          (testing "a correctly signed approval of a registered scope still issues a code"
            (let [response (approve! "mb:full" 302 "mb:full")]
              (is (some? (oauth-server.tu/query-param (get-in response [:headers "Location"]) "code")))))
          (testing "a re-signed wildcard is dropped, so the code is issued for the registered scope alone and the
                    token it buys carries no wildcard"
            (let [response (approve! "* mb:full" 302 "mb:full")
                  code     (oauth-server.tu/query-param (get-in response [:headers "Location"]) "code")
                  token    (token-request! {:grant_type   "authorization_code"
                                            :code         code
                                            :redirect_uri "https://example.com/callback"}
                                           :authorization (oauth-server.tu/basic-auth client_id client_secret))]
              (is (= "mb:full" (:scope token)))))
          (testing "a re-signed request whose scopes are all unregistered is refused, since dropping leaves nothing"
            (is (= refused (:body (approve! "*" 400))))
            (is (= refused (:body (approve! "agent:table:read" 400)))))
          (testing "a re-signed request with no usable scope at all is refused"
            (doseq [scope [nil "" "   "]]
              (testing (pr-str scope)
                (let [response (approve! scope 400)]
                  (is (= refused (:body response)))
                  (is (nil? (get-in response [:headers "Location"]))))))))))))

(deftest authorize-rejects-a-request-whose-scopes-are-all-unregistered-test
  (testing "GHY-4542: dropping unregistered scopes cannot leave a request with none, because a scope-less token is
            indistinguishable downstream from scope-unaware auth. When nothing survives the filter the request is
            refused with `invalid_scope` and a description distinct from the resource-narrowing one, so the two are
            diagnosable, pointing at the metadata document without echoing what the client sent."
    (doseq [site-url ["http://localhost:3000" "http://localhost:3000/metabase"]]
      (testing (str "site-url " site-url)
        (mt/with-temporary-setting-values [site-url site-url]
          (t2/with-transaction [_conn nil {:rollback-only true}]
            (doseq [[registered requested] [[["*"] "*"]
                                            [["agent:*"] "agent:*"]
                                            ;; shipped in v0.60-v0.61 and since removed, so older DCR clients hold it
                                            [["agent:table:read"] "agent:table:read"]
                                            ;; scopes of the Agent API removed in 0.67
                                            [["agent:query:execute" "agent:sql:execute"]
                                             "agent:query:execute agent:sql:execute"]]
                    resource [nil (str site-url (mcp/mcp-canonical-path))]]
              (testing (pr-str {:requested requested :resource resource})
                (let [client-id   (:client_id (create-test-client! {:scopes registered}))
                      response    (apply authorize-request! 400
                                         :client_id     client-id
                                         :redirect_uri  "https://example.com/callback"
                                         :response_type "code"
                                         :scope         requested
                                         :state         "test-state"
                                         (when resource [:resource resource]))
                      description (str (get-in response [:body :error_description]))]
                  (is (= {:error             "invalid_scope"
                          :error_description (str "None of the requested scopes are supported. Request only scopes "
                                                  "listed in scopes_supported at " site-url
                                                  "/.well-known/oauth-authorization-server")}
                         (:body response))
                      "the description points at the metadata document, including the site-url subpath")
                  (is (not (str/includes? description requested))
                      "the description does not echo the rejected scopes")
                  (is (re-matches #"[\x20-\x21\x23-\x5B\x5D-\x7E]*" description)
                      "the description stays within the RFC 6749 section 5.2 error_description character set")
                  (is (nil? (get-in response [:headers "Location"]))))))))))))

(deftest authorize-rejects-missing-scope-test
  (testing "GHY-4542: a request with no scope used to render a consent screen listing no permissions and
            mint a token with no scopes. Nothing downstream should have to tell a scope-less OAuth token
            apart from scope-unaware auth, so /authorize answers `invalid_scope` instead, whether `scope`
            is absent, empty, or whitespace, and with or without a `resource` indicator."
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [client-id (:client_id (create-test-client! {:scopes ["agent:content:read"]}))]
          (doseq [scope-params [[] [:scope ""] [:scope "   "]]
                  resource     [nil (str "http://localhost:3000" (mcp/mcp-canonical-path))]]
            (testing (pr-str {:scope-params scope-params :resource resource})
              (let [response (apply authorize-request! 400
                                    :client_id     client-id
                                    :redirect_uri  "https://example.com/callback"
                                    :response_type "code"
                                    :state         "test-state"
                                    (concat scope-params
                                            (when resource [:resource resource])))]
                (is (= {:error             "invalid_scope"
                        :error_description (str "The request must include a scope. Request only scopes listed in "
                                                "scopes_supported at "
                                                "http://localhost:3000/.well-known/oauth-authorization-server")}
                       (:body response)))))))))))

(deftest mb-full-client-can-still-authorize-test
  (testing "removing `mb:full` from the advertised sets must not break a first-party client that
            registered with it explicitly. That works only because oidc-provider validates a
            requested scope against the client's own registered `:scopes`, never against the
            provider's `:scopes-supported` -- which feeds the discovery document alone. Pinning the
            dependency here: if that ever changes, un-advertising a scope silently starts rejecting
            the clients that legitimately hold it."
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [client-id (:client_id (create-test-client! {:scopes [oauth-server/full-access-scope]}))]
          (testing "the scope is advertised nowhere"
            (is (not (contains? (set (oauth-server/supported-scopes)) oauth-server/full-access-scope))))
          (testing "yet the consent screen still renders for a client registered with it"
            (is (mt/user-http-request :crowberto :get 200 "oauth/authorize"
                                      :client_id     client-id
                                      :redirect_uri  "https://example.com/callback"
                                      :response_type "code"
                                      :scope         oauth-server/full-access-scope
                                      :state         "test-state"))))))))

;;; ------------------------------------- Malformed resource indicators -------------------------------------

(def ^:private malformed-resources
  "`resource` values containing an entry that is not a parseable URI at all, as opposed to one that parses but is
   relative or has a fragment."
  ["http://bad uri"
   ["http://localhost:3000/api/mcp" "http://bad uri"]])

(deftest authorize-malformed-resource-is-invalid-target-test
  (testing "GHY-4542: an unparseable `resource` indicator made oidc-provider throw a URISyntaxException that nothing
            caught, answering a client input error with a 500. It is now a 400 naming the RFC 8707 section 2
            `invalid_target` code, like any other invalid resource indicator."
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [client-id (:client_id (create-test-client!))]
          (doseq [resource malformed-resources]
            (testing (pr-str resource)
              (let [response (authorize-request! 400
                                                 :client_id     client-id
                                                 :redirect_uri  "https://example.com/callback"
                                                 :response_type "code"
                                                 :scope         "mb:full"
                                                 :state         "test-state"
                                                 :resource      resource)]
                (is (= {:error             "invalid_target"
                        :error_description invalid-target-description}
                       (:body response)))
                (is (nil? (get-in response [:headers "Location"])))))))))))

(deftest authorize-decision-malformed-resource-is-invalid-request-test
  (testing "GHY-4542: the decision endpoint's parameters are untrusted until their signature verifies, so an
            unparseable `resource` there is a 400 `invalid_request` rather than a 500, and never a redirect"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [client-id    (:client_id (create-test-client!))
              consent-resp (get-consent-page! :crowberto client-id)
              consent-body (:body consent-resp)]
          (doseq [resource malformed-resources]
            (testing (pr-str resource)
              (let [response (form-post-decision!
                              :crowberto
                              {:approved      "true"
                               :csrf_token    (oauth-server.tu/hidden-field consent-body "csrf_token")
                               :params_sig    (oauth-server.tu/hidden-field consent-body "params_sig")
                               :client_id     client-id
                               :redirect_uri  "https://example.com/callback"
                               :response_type "code"
                               :scope         "mb:full"
                               :state         "test-state"
                               :resource      resource}
                              400
                              :csrf-cookie (oauth-server.tu/csrf-cookie consent-resp))]
                (is (= {:error             "invalid_request"
                        :error_description "The authorization request is invalid."}
                       (:body response)))
                (is (nil? (get-in response [:headers "Location"])))))))))))

(deftest token-malformed-resource-is-invalid-target-test
  (testing "GHY-4542: an unparseable `resource` indicator at the token endpoint is an RFC 8707 `invalid_target` 400
            in the RFC 6749 section 5.2 error shape, not a 500"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [{:keys [client_id client_secret]} (create-test-client!)]
          ;; an empty `resource` list counts as none, but an empty string is a malformed indicator
          (doseq [resource (conj malformed-resources "")]
            (testing (pr-str resource)
              (is (= {:error             "invalid_target"
                      :error_description invalid-target-description}
                     (token-request! {:grant_type   "authorization_code"
                                      :code         "some-code"
                                      :redirect_uri "https://example.com/callback"
                                      :resource     resource}
                                     :expected-status 400
                                     :authorization (oauth-server.tu/basic-auth client_id client_secret)))))))))))
;;; ------------------------------- Registration scope vs. the authorization ceiling -------------------------------

(def ^:private v2-scope-set
  #{"agent:content:read" "agent:content:write" "agent:query:run"
    "agent:sql:run" "agent:delivery:write"})

(defn- register-mcp-client!
  "Register a confidential DCR client with `registration` merged into the body. Returns the registration response."
  [registration]
  (register-client! (merge {:redirect_uris              ["https://example.com/callback"]
                            :client_name                "Step-up Client"
                            :token_endpoint_auth_method "client_secret_basic"}
                           registration)))

(defn- get-mcp-consent-page!
  "GET `/oauth/authorize` as crowberto for `scope` against the canonical MCP resource. Returns the full response,
  whatever its status."
  [client-id scope]
  ;; `/oauth/authorize` answers a stale session with a login 302, which the test client does not
  ;; retry the way it retries a 401. A session cached from an earlier rolled-back transaction would
  ;; turn every authorize below into that redirect, so revalidate it here first.
  (mt/user-http-request :crowberto :get 200 "api/user/current")
  (mt/user-http-request-full-response
   :crowberto :get "oauth/authorize"
   :client_id     client-id
   :redirect_uri  "https://example.com/callback"
   :response_type "code"
   :scope         scope
   :resource      (mcp-resource-uri)
   :state         "test-state"))

(defn- offered-scopes
  "The offered scopes signed into the consent page in `consent-resp`, in order."
  [consent-resp]
  (some-> (oauth-server.tu/hidden-field (:body consent-resp) "scope") (str/split #" ")))

(defn- post-mcp-decision!
  "Approve the MCP consent page in `consent-resp`, echoing its signed fields back with `granted` (a seq of scope
  strings, or nil to send no choice) as the user's choice. Returns the full decision response."
  [client-id consent-resp granted expected-status]
  (let [body (:body consent-resp)]
    (form-post-decision!
     :crowberto
     (cond-> {:approved      "true"
              :csrf_token    (oauth-server.tu/hidden-field body "csrf_token")
              :params_sig    (oauth-server.tu/hidden-field body "params_sig")
              :client_id     client-id
              :redirect_uri  "https://example.com/callback"
              :response_type "code"
              :scope         (oauth-server.tu/hidden-field body "scope")
              :resource      (mcp-resource-uri)
              :state         "test-state"}
       (seq granted) (assoc :granted_scope (vec granted)))
     expected-status
     :csrf-cookie (oauth-server.tu/csrf-cookie consent-resp))))

(defn- exchange-code!
  "Exchange the authorization code in `decision`'s redirect for tokens. Returns the token response body."
  [{:keys [client_id client_secret]} decision]
  (token-request! {:grant_type   "authorization_code"
                   :code         (oauth-server.tu/query-param (get-in decision [:headers "Location"]) "code")
                   :redirect_uri "https://example.com/callback"
                   :resource     (mcp-resource-uri)}
                  :authorization (oauth-server.tu/basic-auth client_id client_secret)))

(defn- register-then-authorize-mcp!
  "Register a confidential DCR client with `registration` merged into the body, then run the whole
  authorization-code flow as crowberto for `scope` against the canonical MCP resource, ticking every offered scope.
  Returns `{:authorize <consent-page response>, :token <token response or nil>}`; `:token` is nil when the
  authorize request did not reach the consent page."
  [registration scope]
  (let [client       (register-mcp-client! registration)
        consent-resp (get-mcp-consent-page! (:client_id client) scope)]
    {:authorize consent-resp
     :token     (when (= 200 (:status consent-resp))
                  (exchange-code! client (post-mcp-decision! (:client_id client) consent-resp
                                                             (offered-scopes consent-resp) 302)))}))

(defn- token-scope-set [token-response]
  (some-> (:scope token-response) (str/split #" ") set))

(def ^:private v2-baseline-scope-set
  #{"agent:content:read" "agent:query:run"})

(deftest registration-scope-does-not-narrow-step-up-test
  (testing (str "GHY-4543: Claude Code registers with the scope it read from the protected-resource metadata, then "
                "steps up on the *same* client_id with the wider scope from a 403 `insufficient_scope` challenge. "
                "If the registration `scope` were that client's ceiling, the step-up `/authorize` would be refused "
                "and the user could never reach write, SQL, or delivery.")
    (mt/with-temporary-setting-values [site-url                                  "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled true]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [{:keys [authorize token]} (register-then-authorize-mcp!
                                         {:scope "agent:content:read agent:query:run"}
                                         (str/join " " (sort v2-scope-set)))]
          (testing "the step-up request reaches the consent page"
            (is (= 200 (:status authorize)) (pr-str (:body authorize)))
            (is (str/includes? (get-in authorize [:headers "Content-Type"]) "text/html")))
          (testing "and the token carries every requested v2 scope"
            (is (= v2-scope-set (some-> (:scope token) (str/split #" ") set)))))))))

(deftest registration-without-scope-uses-default-ceiling-test
  (testing (str "GHY-4543: a client that omits `scope` at registration may authorize for every v2 scope. Pins the "
                "default ceiling that step-up relies on.")
    (mt/with-temporary-setting-values [site-url                                  "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled true]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [{:keys [authorize token]} (register-then-authorize-mcp! {} (str/join " " (sort v2-scope-set)))]
          (is (= 200 (:status authorize)) (pr-str (:body authorize)))
          (is (= v2-scope-set (some-> (:scope token) (str/split #" ") set))))))))

(deftest registration-with-wide-scope-can-authorize-for-it-test
  (testing (str "GHY-4543: the Claude Desktop native connector registers a *new* client whose `scope` is the "
                "challenged wider set, then authorizes for that set on the new client.")
    (mt/with-temporary-setting-values [site-url                                  "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled true]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [wide                      (str/join " " (sort v2-scope-set))
              {:keys [authorize token]} (register-then-authorize-mcp! {:scope wide} wide)]
          (is (= 200 (:status authorize)) (pr-str (:body authorize)))
          (is (= v2-scope-set (some-> (:scope token) (str/split #" ") set))))))))

(deftest registration-scope-step-up-is-still-narrowed-to-resource-test
  (do-with-non-mcp-scope-in-ceiling
   (fn []
     (testing (str "GHY-4543: widening a dynamic client's ceiling happens before RFC 8707 narrowing, so a step-up that "
                   "names the MCP resource is still trimmed to the scopes that resource accepts.")
       (mt/with-temporary-setting-values [site-url                                  "http://localhost:3000"
                                          oauth-server-dynamic-registration-enabled true]
         (t2/with-transaction [_conn nil {:rollback-only true}]
           (let [not-mcp                   (first (remove v2-scope-set (oauth-server/supported-scopes)))
                 {:keys [authorize token]} (register-then-authorize-mcp!
                                            {:scope "agent:content:read agent:query:run"}
                                            (str/join " " (conj (sort v2-scope-set) not-mcp)))]
             (is (some? not-mcp) "the default ceiling holds a scope the MCP resource does not accept")
             (is (= 200 (:status authorize)) (pr-str (:body authorize)))
             (is (= v2-scope-set (some-> (:scope token) (str/split #" ") set))))))))))

(defn- register-then-authorize-without-resource!
  "Register a DCR client with `registration` merged into the body and GET `/oauth/authorize` for `scope` as
  crowberto, sending no RFC 8707 resource indicator. Returns the authorize response."
  [registration scope]
  (let [{:keys [client_id]} (register-client! (merge {:redirect_uris              ["https://example.com/callback"]
                                                      :token_endpoint_auth_method "client_secret_basic"}
                                                     registration))]
    ;; see [[register-then-authorize-mcp!]] for why the session is revalidated first
    (mt/user-http-request :crowberto :get 200 "api/user/current")
    (mt/user-http-request-full-response
     :crowberto :get "oauth/authorize"
     :client_id     client_id
     :redirect_uri  "https://example.com/callback"
     :response_type "code"
     :scope         scope
     :state         "test-state")))

(deftest dynamic-client-ceiling-still-bounds-requests-test
  (do-with-non-mcp-scope-in-ceiling
   (fn []
     (testing (str "GHY-4543: a narrow registration is widened to the default ceiling, not beyond it. GHY-4969: a client "
                   "that omits the resource indicator and asks for a non-MCP scope asks for a REST token, so only the "
                   "MCP scopes are dropped, and the ceiling is what refuses these.")
       (mt/with-temporary-setting-values [site-url                                  "http://localhost:3000"
                                          oauth-server-dynamic-registration-enabled true]
         (t2/with-transaction [_conn nil {:rollback-only true}]
           (testing "control: the same flow reaches consent for a non-MCP scope inside the default ceiling"
             (let [response (register-then-authorize-without-resource!
                             {:scope "agent:content:read agent:query:run"}
                             (first-non-mcp-default-scope))]
               (is (= 200 (:status response)) (pr-str (:body response)))))
           (testing "an MCP scope inside the ceiling, asked for alone without a resource, defaults to the MCP resource"
             (let [response (register-then-authorize-without-resource!
                             {:scope "agent:content:read agent:query:run"}
                             "agent:content:write")]
               (when (is (= 200 (:status response)) (pr-str (:body response)))
                 (is (= ["agent:content:write"] (offered-scopes response)))
                 (is (= (mcp-resource-uri) (oauth-server.tu/hidden-field (:body response) "resource"))))))
           (doseq [scope [oauth-server/full-access-scope "*" "agent:*" "bogus:nonsense"]]
             (testing scope
               (let [response (register-then-authorize-without-resource!
                               {:scope "agent:content:read agent:query:run"}
                               scope)]
                 (is (= 400 (:status response)))
                 (is (= "invalid_scope" (get-in response [:body :error]))))))))))))

(deftest authorize-drops-scopes-outside-the-client-ceiling-test
  (testing (str "BOT-2656: a scope the client may not request is dropped from an authorization request, and the rest "
                "of the request goes on (RFC 6749 section 3.3). Before 0.67 `scopes_supported` listed the Agent API "
                "scopes and a dynamic client could request them whatever it registered with. A client that "
                "registered a narrow scope and still names them, for example from a cached copy of that list, must "
                "reach consent for the rest of its request.")
    (doseq [registration-enabled? [true false]]
      (testing (str "dynamic registration enabled? " registration-enabled?)
        (mt/with-temporary-setting-values [site-url                                  "http://localhost:3000"
                                           oauth-server-dynamic-registration-enabled registration-enabled?]
          (t2/with-transaction [_conn nil {:rollback-only true}]
            (let [narrow-client! #(:client_id (create-test-client! {:scopes            ["agent:content:read"]
                                                                    :registration_type "dynamic"}))]
              (testing "with the MCP resource, the MCP scopes are offered"
                (doseq [[label scopes expected]
                        [["a scope that is no longer registered"
                          ["agent:content:read" "agent:query:execute"] ["agent:content:read"]]
                         ["a scope a Metabot tool still declares"
                          ["agent:content:read" "agent:question:create"] ["agent:content:read"]]
                         ["a scope that was never registered"
                          ["agent:content:read" "bogus:nonsense"] ["agent:content:read"]]
                         ["a wildcard"
                          ["agent:content:read" "*" "agent:*"] ["agent:content:read"]]
                         ["no scope outside the ceiling, with a repeated scope and extra whitespace"
                          ["agent:content:read" "" "agent:query:run" "agent:content:read"]
                          ["agent:content:read" "agent:query:run"]]
                         ["every scope that 0.66 advertised"
                          (concat (sort v2-scope-set) removed-agent-api-scopes) (sort v2-scope-set)]]]
                  (testing label
                    (let [response (get-mcp-consent-page! (narrow-client!) (str/join " " scopes))]
                      (when (is (= 200 (:status response)) (pr-str (:body response)))
                        (is (= (set expected) (set (offered-scopes response)))))))))
              (testing "with no resource, a dropped scope does not make it a REST request"
                (doseq [dropped ["agent:query:execute" "agent:question:create"]]
                  (testing dropped
                    (let [response (mt/user-http-request-full-response
                                    :crowberto :get "oauth/authorize"
                                    :client_id     (narrow-client!)
                                    :redirect_uri  "https://example.com/callback"
                                    :response_type "code"
                                    :scope         (str "agent:content:read " dropped)
                                    :state         "test-state")]
                      (when (is (= 200 (:status response)) (pr-str (:body response)))
                        (is (= ["agent:content:read"] (offered-scopes response)))
                        (is (= (mcp-resource-uri) (oauth-server.tu/hidden-field (:body response) "resource"))))))))
              (testing "a request with no scope inside the ceiling is refused"
                (doseq [scope ["agent:query:execute agent:sql:execute" "mb:full" "* agent:*"]]
                  (testing scope
                    (let [response (get-mcp-consent-page! (narrow-client!) scope)]
                      (is (= 400 (:status response)))
                      (is (= "invalid_scope" (get-in response [:body :error])))))))))))
      (testing "a static client is not widened: an MCP scope it did not register is dropped too"
        (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
          (t2/with-transaction [_conn nil {:rollback-only true}]
            (let [client-id (:client_id (create-test-client! {:scopes ["agent:content:read"]}))
                  response  (get-mcp-consent-page! client-id "agent:content:read agent:content:write mb:full")]
              (when (is (= 200 (:status response)) (pr-str (:body response)))
                (is (= ["agent:content:read"] (offered-scopes response)))))))))))

(deftest without-scopes-outside-client-ceiling-test
  (testing (str "BOT-2656: the scopes the client may request are kept in order, each once, joined with one space. "
                "A request that oidc-provider must refuse is left as the client sent it.")
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [provider  (oauth-server/get-provider)
              client-id (:client_id (create-test-client! {:scopes ["agent:content:read" "agent:query:run"]}))
              narrowed  (fn [params] (#'api.oauth/without-scopes-outside-client-ceiling provider params))]
          (doseq [[label scope expected]
                  [["every scope inside the ceiling, repeated and with extra whitespace: one space each, no repeats"
                    " agent:query:run  agent:content:read\tagent:query:run"
                    "agent:query:run agent:content:read"]
                   ["a scope outside the ceiling: dropped, the rest keeps its order, without repeats"
                    "agent:query:run bogus  agent:content:read mb:full agent:query:run bogus"
                    "agent:query:run agent:content:read"]
                   ["no scope inside the ceiling: unchanged, the provider refuses it"
                    "bogus mb:full" "bogus mb:full"]
                   ["a blank scope: unchanged" "  " "  "]
                   ["no scope: unchanged" nil nil]]]
            (testing label
              (is (= {:client_id client-id :scope expected :state "s"}
                     (narrowed {:client_id client-id :scope scope :state "s"})))))
          (testing "an unknown or missing client: unchanged, the provider refuses it"
            (doseq [params [{:client_id "no-such-client" :scope "agent:content:read bogus"}
                            {:client_id "" :scope "agent:content:read bogus"}
                            {:scope "agent:content:read bogus"}]]
              (is (= params (narrowed params))))))))))

(deftest dynamic-client-registered-with-extra-scope-keeps-it-test
  (testing (str "GHY-4543: the ceiling is the registration `scope` *plus* the default, so a first-party client that "
                "registers for `mb:full`, which the default deliberately omits, can still authorize for it. "
                "GHY-4969: with no resource indicator the token is a REST token, so the MCP scope asked for "
                "alongside it is dropped.")
    (mt/with-temporary-setting-values [site-url                                  "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled true]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [response (register-then-authorize-without-resource!
                        {:scope oauth-server/full-access-scope}
                        (str oauth-server/full-access-scope " agent:content:read"))]
          (is (= 200 (:status response)) (pr-str (:body response)))
          (is (= [oauth-server/full-access-scope] (offered-scopes response))))))))

;;; ---------------------------------------------- Per-scope consent -----------------------------------------------

(def ^:private all-v2-scopes
  (str/join " " (sort v2-scope-set)))

(deftest decision-mints-only-chosen-scopes-test
  (testing (str "GHY-4555: a client requests all five v2 scopes and the user ticks only `agent:content:write`. The "
                "token carries that plus the always-granted baseline, and neither the token response nor the stored "
                "token holds the scopes the user left unticked.")
    (mt/with-temporary-setting-values [site-url                                  "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled true]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [client       (register-mcp-client! {})
              consent-resp (get-mcp-consent-page! (:client_id client) all-v2-scopes)
              expected     (conj v2-baseline-scope-set "agent:content:write")]
          (is (= v2-scope-set (set (offered-scopes consent-resp))) "the page offers all five")
          (let [token  (exchange-code! client (post-mcp-decision! (:client_id client) consent-resp
                                                                  ["agent:content:write"] 302))
                stored (:scopes (oauth-server/resolve-access-token (:access_token token)))]
            (testing "the token response `scope` names exactly the granted scopes (RFC 6749 section 3.3)"
              (is (= expected (token-scope-set token))))
            (testing "the stored token carries the same scopes"
              (is (= expected stored))
              (is (not-any? #{"agent:sql:run" "agent:delivery:write"} stored)))))))))

(deftest decision-rejects-choice-outside-offered-scopes-test
  (testing (str "GHY-4555: the signed `scope` is what was offered and the user's choice travels in an unsigned field, "
                "so a choice naming anything outside the offered set is rejected as tampering instead of widening "
                "the grant.")
    (mt/with-temporary-setting-values [site-url                                  "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled true]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [client       (register-mcp-client! {})
              consent-resp (get-mcp-consent-page!
                            (:client_id client)
                            "agent:content:read agent:query:run agent:content:write")]
          (doseq [granted [["agent:sql:run"]
                           ["agent:content:write" "agent:delivery:write"]
                           [oauth-server/full-access-scope]
                           ["agent:content:write agent:sql:run"]
                           [""]]]
            (testing (pr-str granted)
              (let [response (post-mcp-decision! (:client_id client) consent-resp granted 403)]
                (is (= "params_tampered" (get-in response [:body :error])))
                (is (nil? (get-in response [:headers "Location"])) "no code is issued")))))))))

(deftest decision-rejects-empty-grant-test
  (testing (str "GHY-4555: approving with nothing chosen when no baseline scope was offered would mint a token with "
                "no scope. The page disables Authorize in that case, and the server refuses it too.")
    (mt/with-temporary-setting-values [site-url                                  "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled true]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (testing "a non-baseline scope requested without a resource indicator"
          (let [client-id    (:client_id (create-test-client! {:scopes ["mb:full"]}))
                consent-resp (mt/user-http-request-full-response
                              :crowberto :get 200 "oauth/authorize"
                              :client_id     client-id
                              :redirect_uri  "https://example.com/callback"
                              :response_type "code"
                              :scope         "mb:full"
                              :state         "test-state")
                consent-body (:body consent-resp)
                response     (form-post-decision!
                              :crowberto
                              {:approved      "true"
                               :csrf_token    (oauth-server.tu/hidden-field consent-body "csrf_token")
                               :params_sig    (oauth-server.tu/hidden-field consent-body "params_sig")
                               :client_id     client-id
                               :redirect_uri  "https://example.com/callback"
                               :response_type "code"
                               :scope         "mb:full"
                               :state         "test-state"}
                              400
                              :csrf-cookie (oauth-server.tu/csrf-cookie consent-resp))]
            (is (= "invalid_request" (get-in response [:body :error])))
            (is (nil? (get-in response [:headers "Location"])) "no code is issued")))
        (testing "MCP scopes outside the baseline"
          (let [client       (register-mcp-client! {})
                consent-resp (get-mcp-consent-page! (:client_id client) "agent:content:write agent:sql:run")
                response     (post-mcp-decision! (:client_id client) consent-resp nil 400)]
            (is (= "invalid_request" (get-in response [:body :error])))))))))

(deftest decision-always-grants-offered-baseline-test
  (testing (str "GHY-4555: the baseline scopes are ticked and locked on the page, and a disabled checkbox is not "
                "submitted, so the server grants every offered baseline scope whatever the form sends.")
    (mt/with-temporary-setting-values [site-url                                  "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled true]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (testing "all five offered, nothing chosen: the token carries the baseline"
          (let [client       (register-mcp-client! {})
                consent-resp (get-mcp-consent-page! (:client_id client) all-v2-scopes)
                token        (exchange-code! client (post-mcp-decision! (:client_id client) consent-resp nil 302))]
            (is (= v2-baseline-scope-set (token-scope-set token)))))
        (testing "only the baseline scopes that were offered are granted"
          (let [client       (register-mcp-client! {})
                consent-resp (get-mcp-consent-page! (:client_id client) "agent:query:run agent:content:write")
                token        (exchange-code! client (post-mcp-decision! (:client_id client) consent-resp nil 302))]
            (is (= #{"agent:query:run"} (token-scope-set token)))))))))

(deftest reauthorize-offers-declined-scope-again-test
  (testing (str "GHY-4555: a declined scope is not remembered. Re-authorizing the same client offers it again, and "
                "ticking it this time grants it.")
    (mt/with-temporary-setting-values [site-url                                  "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled true]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [client  (register-mcp-client! {})
              initial (get-mcp-consent-page! (:client_id client) all-v2-scopes)
              token   (exchange-code! client (post-mcp-decision! (:client_id client) initial
                                                                 ["agent:content:write"] 302))]
          (is (not (contains? (token-scope-set token) "agent:sql:run")))
          (let [again (get-mcp-consent-page! (:client_id client) all-v2-scopes)]
            (is (= v2-scope-set (set (offered-scopes again))) "the declined scopes are offered again")
            (let [token (exchange-code! client (post-mcp-decision! (:client_id client) again
                                                                   ["agent:sql:run"] 302))]
              (is (= (conj v2-baseline-scope-set "agent:sql:run") (token-scope-set token))))))))))

(defn- consent-checkboxes
  "The `{:scope <value> :checked? :disabled?}` of each scope checkbox on the consent page `body`, in page order."
  [body]
  (for [tag (re-seq #"<input[^>]*type=\"checkbox\"[^>]*>" body)]
    {:scope     (second (re-find #"value=\"([^\"]*)\"" tag))
     :checked?  (boolean (re-find #"\schecked[\s=/>]" tag))
     :disabled? (boolean (re-find #"\sdisabled[\s=/>]" tag))}))

(deftest consent-page-scope-order-test
  (testing (str "GHY-4555: the five v2 scopes are listed least to most harmful whatever order they were requested in, "
                "and any other requested scope follows in request order. GHY-4969: v2 scopes and other scopes can no "
                "longer share a consent page, so each order is checked on its own page.")
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        ;; a registered non-v2 scope: GHY-4542 drops unregistered scopes before the page is rendered
        (let [not-v2     (first-non-mcp-default-scope)
              consent!   (fn [requested & resource]
                           (let [client-id (:client_id (create-test-client! {:scopes requested}))]
                             (:body (apply mt/user-http-request-full-response
                                           :crowberto :get 200 "oauth/authorize"
                                           :client_id     client-id
                                           :redirect_uri  "https://example.com/callback"
                                           :response_type "code"
                                           :scope         (str/join " " requested)
                                           :state         "test-state"
                                           resource))))
              checkboxes (fn [body]
                           (into {} (map (juxt :scope (juxt :checked? :disabled?))) (consent-checkboxes body)))]
          (testing "the v2 scopes, against the MCP resource"
            (let [body (consent! ["agent:delivery:write" "agent:sql:run" "agent:content:write" "agent:query:run"
                                  "agent:content:read"]
                                 :resource (mcp-resource-uri))]
              (is (= ["agent:content:read" "agent:query:run"
                      "agent:content:write" "agent:sql:run" "agent:delivery:write"]
                     (map :scope (consent-checkboxes body))))
              (testing "the baseline is ticked and locked; everything else starts ticked (GHY-4826)"
                (is (= {"agent:content:read"   [true true]
                        "agent:query:run"      [true true]
                        "agent:content:write"  [true false]
                        "agent:sql:run"        [true false]
                        "agent:delivery:write" [true false]}
                       (checkboxes body))))))
          (testing "other scopes, without a resource indicator"
            (let [body (consent! [not-v2 oauth-server/full-access-scope])]
              (is (= [not-v2 oauth-server/full-access-scope]
                     (map :scope (consent-checkboxes body))))
              (testing "every one, `mb:full` included, starts ticked and unlocked (GHY-4826)"
                (is (= {not-v2                         [true false]
                        oauth-server/full-access-scope [true false]}
                       (checkboxes body)))))
            (testing "in request order"
              (is (= [oauth-server/full-access-scope not-v2]
                     (map :scope (consent-checkboxes (consent! [oauth-server/full-access-scope not-v2]))))))))))))

(deftest consent-page-opts-into-script-nonce-test
  (testing (str "GHY-4568: the consent page's inline script needs a `script-src` nonce. Dev mode allows "
                "'unsafe-inline' and adds no nonce, so a response that forgot to opt in would work locally and have "
                "its script blocked in production. Outside dev mode, the CSP header's nonce must be the one on the "
                "page's script tag.")
    (with-redefs [config/is-dev? false]
      (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
        (t2/with-transaction [_conn nil {:rollback-only true}]
          (let [client-id    (:client_id (create-test-client!))
                response     (get-consent-page! :crowberto client-id)
                header-nonce (some->> (get-in response [:headers "Content-Security-Policy"])
                                      (re-find #"script-src[^;]*'nonce-([^']+)'")
                                      second)
                body-nonce   (some->> (:body response)
                                      (re-find #"<script nonce=\"([^\"]+)\">")
                                      second)]
            (is (seq header-nonce) "the CSP header's script-src carries a nonce")
            (is (seq body-nonce) "the page has a nonce'd script tag")
            (is (= header-nonce body-nonce))))))))

;;; ------------------------------------------ Unticking a held scope --------------------------------------------

(defn- register-app-client!
  "Register a confidential DCR client named `client-name` whose only redirect is `redirect-uri` and which may use
  refresh tokens. Returns the registration response."
  [client-name redirect-uri]
  (register-client! {:redirect_uris              [redirect-uri]
                     :client_name                client-name
                     :grant_types                ["authorization_code" "refresh_token"]
                     :response_types             ["code"]
                     :token_endpoint_auth_method "client_secret_basic"}))

(defn- consent-page-at!
  "GET `/oauth/authorize` as `user` for `client-id` redirecting to `redirect-uri`, requesting `scope` (every v2 scope by
  default) against `resource` (the canonical MCP resource by default, none when nil).
  Returns the full response, which must have `expected-status` (200 by default, any status when nil)."
  ([user client-id redirect-uri]
   (consent-page-at! user client-id redirect-uri all-v2-scopes))
  ([user client-id redirect-uri scope & {:keys [resource expected-status]
                                         :or   {resource (mcp-resource-uri), expected-status 200}}]
   ;; see [[get-mcp-consent-page!]] for why the session is revalidated first
   (mt/user-http-request user :get 200 "api/user/current")
   ;; the test client sends a nil query parameter as an empty one, so a missing resource leaves the key out
   (apply mt/user-http-request-full-response
          user :get
          (concat (some-> expected-status vector)
                  ["oauth/authorize"]
                  (mapcat identity (cond-> {:client_id     client-id
                                            :redirect_uri  redirect-uri
                                            :response_type "code"
                                            :scope         scope
                                            :state         "test-state"}
                                     resource (assoc :resource resource)))))))

(defn- insert-token!
  "Insert a `model` (`:model/OAuthAccessToken` or `:model/OAuthRefreshToken`) row for `user` on `client-id` holding
  `scopes`, live for an hour unless `overrides` say otherwise."
  [model user client-id scopes & {:as overrides}]
  (t2/insert! model (merge {:token     (str (random-uuid))
                            :user_id   (mt/user->id user)
                            :client_id client-id
                            :scope     (vec scopes)
                            :expiry    (u/wallclock-ms-in (* 60 60 1000))}
                           overrides)))

(defn- checkbox-states
  "`scope` -> `[checked? disabled?]` for each scope checkbox on the consent page in `response`."
  [response]
  (into {} (map (juxt :scope (juxt :checked? :disabled?))) (consent-checkboxes (:body response))))

(def ^:private baseline-locked
  {"agent:content:read"  [true true]
   "agent:query:run"     [true true]})

(deftest consent-page-ignores-held-scopes-test
  (testing (str "GHY-4555: a step-up asks for held plus required scopes, and a scope the user already holds on a live "
                "token of the same client is offered exactly like one they do not hold. Treating a held scope "
                "differently needs to know which connection is stepping up, which the consent page cannot tell "
                "(GHY-4627). Every requested scope starts ticked (GHY-4826); the baseline stays locked.")
    (mt/with-temporary-setting-values [site-url                                  "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled true]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [redirect            "https://example.com/callback"
              held                (conj v2-baseline-scope-set "agent:content:write")
              {:keys [client_id]} (register-app-client! "Step-up Client" redirect)]
          (insert-token! :model/OAuthAccessToken :crowberto client_id held)
          (insert-token! :model/OAuthRefreshToken :crowberto client_id held :expiry nil)
          (is (= (merge baseline-locked
                        {"agent:content:write"  [true false]
                         "agent:sql:run"        [true false]
                         "agent:delivery:write" [true false]})
                 (checkbox-states (consent-page-at! :crowberto client_id redirect)))))))))

(deftest consent-page-pre-ticks-requested-scopes-test
  (testing (str "GHY-4826: every scope the MCP client requests starts ticked on the consent page."
                "The baseline stays disabled.")
    (mt/with-temporary-setting-values [site-url                                  "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled true]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [redirect            "https://example.com/callback"
              {:keys [client_id]} (register-app-client! "MCP Client" redirect)]
          (is (= (merge baseline-locked
                        {"agent:content:write"  [true false]
                         "agent:sql:run"        [true false]
                         "agent:delivery:write" [true false]})
                 (checkbox-states (consent-page-at! :crowberto client_id redirect)))))))))

(defn- authorize-at!
  "Run the consent flow as crowberto for the registered `client` at `redirect-uri`, requesting `scope` against
  `resource` (as [[consent-page-at!]] takes it) and ticking exactly `granted`, then exchange the code.
  Returns the token response."
  [client redirect-uri scope granted & {:keys [resource] :or {resource (mcp-resource-uri)}}]
  (let [consent  (consent-page-at! :crowberto (:client_id client) redirect-uri scope :resource resource)
        body     (:body consent)
        decision (form-post-decision!
                  :crowberto
                  (cond-> {:approved      "true"
                           :csrf_token    (oauth-server.tu/hidden-field body "csrf_token")
                           :params_sig    (oauth-server.tu/hidden-field body "params_sig")
                           :client_id     (:client_id client)
                           :redirect_uri  redirect-uri
                           :response_type "code"
                           :scope         (oauth-server.tu/hidden-field body "scope")
                           :state         "test-state"}
                    ;; posted back from the page, as a browser would, so a resource the server added round-trips too
                    (oauth-server.tu/hidden-field body "resource") (assoc :resource (oauth-server.tu/hidden-field body "resource"))
                    (seq granted)                          (assoc :granted_scope (vec granted)))
                  302
                  :csrf-cookie (oauth-server.tu/csrf-cookie consent))]
    (token-request! (cond-> {:grant_type   "authorization_code"
                             :code         (oauth-server.tu/query-param (get-in decision [:headers "Location"]) "code")
                             :redirect_uri redirect-uri}
                      resource (assoc :resource resource))
                    :authorization (oauth-server.tu/basic-auth (:client_id client) (:client_secret client)))))

(defn- access-token-scopes
  "The scope set the bearer `token-response`'s access token resolves to, or nil when it no longer resolves."
  [token-response]
  (:scopes (oauth-server/resolve-access-token (:access_token token-response))))

(defn- live-refresh-scopes
  "The scope sets of the unrevoked refresh tokens of `client`."
  [client]
  (set (map (comp set :scope) (t2/select :model/OAuthRefreshToken :client_id (:client_id client) :revoked_at nil))))

(defn- refresh!
  "Refresh `token-response` for `client`. Returns the response body."
  [client token-response]
  (token-request! {:grant_type "refresh_token" :refresh_token (:refresh_token token-response)}
                  :authorization (oauth-server.tu/basic-auth (:client_id client) (:client_secret client))))

(def ^:private claude-redirect "https://claude.ai/api/mcp/auth_callback")

(deftest untick-leaves-other-live-tokens-alone-test
  (testing (str "GHY-4555: a consent decision governs only the token this authorization mints. Unticking a scope the "
                "same app already holds must not narrow or revoke that app's other live tokens: the authorization code "
                "and the approved event are already persisted when the decision returns, dynamic registration lets "
                "anyone register a client carrying another app's redirect, and a code issued before the untick would "
                "mint the scope back anyway. Taking a granted permission away is a separate flow.")
    (mt/with-temporary-setting-values [site-url                                  "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled true]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [held     (conj v2-baseline-scope-set "agent:content:write")
              window-a (register-app-client! "Claude" claude-redirect)
              token-a  (authorize-at! window-a claude-redirect all-v2-scopes ["agent:content:write"])
              ;; the Claude connector registers a new client for the step-up, which leaves out content:write
              window-b (register-app-client! "Claude" claude-redirect)
              step-up  (str/join " " (conj (sort v2-baseline-scope-set) "agent:content:write" "agent:sql:run"))]
          (is (= held (access-token-scopes token-a)))
          (is (= [true false] (get (checkbox-states (consent-page-at! :crowberto (:client_id window-b)
                                                                      claude-redirect step-up))
                                   "agent:content:write"))
              "content:write is offered and can be unticked, so leaving it out narrows this authorization")
          (let [token-b (authorize-at! window-b claude-redirect step-up ["agent:sql:run"])]
            (is (= (conj v2-baseline-scope-set "agent:sql:run") (token-scope-set token-b))
                "the new token carries only what was ticked")
            (testing "the other window's access and refresh tokens keep the unticked scope"
              (is (= held (access-token-scopes token-a)))
              (is (= #{held} (live-refresh-scopes window-a))))
            (testing "and its refresh token still mints it"
              (is (= held (token-scope-set (refresh! window-a token-a)))))))))))

(deftest decision-stores-a-repeated-scope-once-test
  (testing (str "GHY-4555: a client may repeat a scope in its `scope` parameter. The consent page lists it once, and "
                "the grant is filtered from the offered list, so a duplicate left there would be stored twice.")
    (mt/with-temporary-setting-values [site-url                                  "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled true]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [client  (register-app-client! "Claude" claude-redirect)
              scope   "agent:content:write agent:query:run agent:content:write"
              consent (consent-page-at! :crowberto (:client_id client) claude-redirect scope)
              _       (authorize-at! client claude-redirect scope ["agent:content:write"])
              row     (t2/select-one :model/OAuthAccessToken :client_id (:client_id client))]
          (is (= ["agent:query:run" "agent:content:write"]
                 (map :scope (consent-checkboxes (:body consent))))
              "the page lists the repeated scope once")
          (is (= ["agent:content:write" "agent:query:run"] (vec (:scope row)))
              "the stored token holds it once"))))))

(deftest registration-disabled-baseline-client-can-step-up-test
  (testing (str "GHY-4543: Claude Code registers with the baseline scopes and steps up on the same client_id. Turning "
                "dynamic registration off blocks new clients, but must not turn that step-up into a raw 400 for a "
                "client registered before it was turned off.")
    (mt/with-temporary-setting-values [site-url                                  "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled false]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        ;; see [[register-then-authorize-mcp!]] for why the session is revalidated first
        (mt/user-http-request :crowberto :get 200 "api/user/current")
        (let [mcp-uri   (str "http://localhost:3000" (mcp/mcp-canonical-path))
              not-mcp   (first-non-mcp-default-scope)
              ;; what `POST /oauth/register` stores for a client that registered with the baseline `scope`
              client-id (:client_id (create-test-client! {:scopes            (filterv mcp/v2-baseline-scope? (mcp/v2-scopes))
                                                          :registration_type "dynamic"}))
              authorize (fn [scope & resource]
                          (apply mt/user-http-request-full-response
                                 :crowberto :get "oauth/authorize"
                                 :client_id     client-id
                                 :redirect_uri  "https://example.com/callback"
                                 :response_type "code"
                                 :scope         scope
                                 :state         "test-state"
                                 resource))]
          (testing "the client reaches consent for all five v2 scopes against the MCP resource"
            (let [response (authorize (str/join " " (sort v2-scope-set)) :resource mcp-uri)]
              (is (= 200 (:status response)) (pr-str (:body response)))
              (is (= v2-scope-set (some-> (oauth-server.tu/hidden-field (:body response) "scope") (str/split #" ") set)))))
          ;; No resource indicator, so only MCP scopes are dropped and the ceiling alone decides on this one.
          (testing "the client cannot request a scope of the default ceiling outside its registration"
            (do-with-non-mcp-scope-in-ceiling
             (fn []
               (let [response (authorize not-mcp)]
                 (is (= 400 (:status response)))
                 (is (= "invalid_scope" (get-in response [:body :error])))))))
          (testing "control: with registration enabled, the same request reaches consent"
            (do-with-non-mcp-scope-in-ceiling
             (fn []
               (mt/with-temporary-setting-values [oauth-server-dynamic-registration-enabled true]
                 (is (= 200 (:status (authorize not-mcp)))))))))))))

;;; ------------------------------------------ Who may consent -----------------------------------------------------

(def ^:private consent-request-params
  {:redirect_uri  "https://example.com/callback"
   :response_type "code"
   :scope         "mb:full"
   :state         "test-state"})

(defn- consent-get!
  "GET /oauth/authorize for `client-id`, sending only `headers` (no test-user session), expecting `expected-status`.
   Returns the full response."
  [headers expected-status client-id]
  (apply client/client-full-response :get expected-status "oauth/authorize"
         {:request-options {:headers headers}}
         (mapcat identity (assoc consent-request-params :client_id client-id))))

(defn- consent-approve!
  "POST an approval of `client-id`'s consent form to /oauth/authorize/decision, sending only `headers` plus the CSRF
   cookie and `extra-cookies`. The form is signed exactly as the consent page signs it, so a refusal can only come
   from who is asking. Returns the full response."
  [headers extra-cookies expected-status client-id]
  (let [csrf-token "0123456789abcdef0123456789abcdef"
        params     (assoc consent-request-params :client_id client-id)]
    (client/client-full-response
     :post expected-status "oauth/authorize/decision"
     {:request-options {:headers (merge headers
                                        {"content-type" "application/x-www-form-urlencoded"
                                         "cookie"       (str/join "; " (cons (str "metabase.OAUTH_CSRF=" csrf-token)
                                                                             extra-cookies))})}}
     (assoc params
            :approved      "true"
            :granted_scope "mb:full"
            :csrf_token    csrf-token
            :params_sig    (sign-decision-params csrf-token params)))))

(defn- authorization-code-user-ids
  "The user ids of the authorization codes issued to `client-id`."
  [client-id]
  (t2/select-fn-vec :user_id :model/OAuthAuthorizationCode :client_id client-id))

(defn- session-cookie [session-key]
  (str "metabase.SESSION=" session-key))

(defn- refused-like-anonymous!
  "Assert that the consent endpoints treat a request sending `headers` exactly as an anonymous one: the consent page
   redirects to login, and an approval is refused without issuing a code."
  [headers client-id]
  (testing "GET /oauth/authorize redirects to login instead of rendering the consent page"
    (let [response (consent-get! headers 302 client-id)]
      (is (str/starts-with? (get-in response [:headers "Location"])
                            "http://localhost:3000/auth/login?redirect="))
      (is (not (str/includes? (str (:body response)) "/oauth/authorize/decision")))))
  (testing "POST /oauth/authorize/decision is refused and issues no code"
    (let [response (consent-approve! headers nil 401 client-id)]
      (is (= {:error "unauthorized"} (:body response)))
      (is (nil? (get-in response [:headers "Location"])))
      (is (empty? (authorization-code-user-ids client-id))))))

(deftest api-key-cannot-consent-test
  (testing "GHY-4960: an API key must never mint an OAuth token, so the consent endpoints treat it exactly like an
            anonymous request. These keys are bound to personal users, an admin and a non-admin, so the refusal
            comes from the credential, not from the user type."
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (doseq [[description user raw-key] [["an admin's API key" :crowberto "mb_consentadmin1"]
                                            ["a non-admin's API key" :rasta "mb_consentuser01"]]]
          (testing description
            (mt/with-temp [:model/ApiKey _ {:name                  description
                                            :user_id               (mt/user->id user)
                                            :creator_id            (mt/user->id :crowberto)
                                            :updated_by_id         (mt/user->id :crowberto)
                                            ::api-key/unhashed-key (u.secret/secret raw-key)}]
              (testing "the key really authenticates, so the refusal is about how, not whether"
                (client/client :get 200 "api/user/current" {:request-options {:headers {"x-api-key" raw-key}}}))
              (refused-like-anonymous! {"x-api-key" raw-key} (:client_id (create-test-client!))))))))))

(deftest oauth-bearer-token-cannot-consent-test
  (testing "GHY-4287: an OAuth bearer token, even one holding the full-access scope, cannot consent to mint another
            token. The consent endpoints treat it exactly like an anonymous request."
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [client-id (:client_id (create-test-client!))
              token     (str (random-uuid))]
          (oidc.store/save-access-token (:token-store (oauth-server/get-provider))
                                        token (str (mt/user->id :crowberto)) client-id
                                        [oauth-server/full-access-scope]
                                        (+ (inst-ms (java.util.Date.)) 3600000) nil)
          (testing "the token really authenticates, so the refusal is about how, not whether"
            (client/client :get 200 "api/user/current"
                           {:request-options {:headers {"authorization" (str "Bearer " token)}}}))
          (refused-like-anonymous! {"authorization" (str "Bearer " token)} client-id))))))

(defn- consents!
  "Assert that a request sending `headers` and `extra-cookies` sees the consent page, and that its approval issues a
   code for `user-id`."
  [headers extra-cookies user-id client-id]
  (testing "GET /oauth/authorize renders the consent page"
    (let [headers  (cond-> headers
                     (seq extra-cookies) (assoc "cookie" (str/join "; " extra-cookies)))
          response (consent-get! headers 200 client-id)]
      (is (str/includes? (:body response) "/oauth/authorize/decision"))))
  (testing "POST /oauth/authorize/decision issues a code for the session's user"
    (let [response (consent-approve! headers extra-cookies 302 client-id)]
      (is (some? (oauth-server.tu/query-param (get-in response [:headers "Location"]) "code")))
      (is (= [user-id] (authorization-code-user-ids client-id))))))

(defn- insert-user!
  "Insert a User with `overrides`. Not `with-temp`: the code an approval issues references the user, so only the
   enclosing rollback-only transaction can remove it."
  [overrides]
  (t2/insert-returning-instance! :model/User (merge (mt/with-temp-defaults :model/User) overrides)))

(defn- login-session-key!
  "Log `user` in with a password session and return its session key."
  [user]
  (:key (auth-identity/create-session-with-auth-tracking! user nil :provider/password)))

(deftest login-session-can-consent-test
  (testing "GHY-4287: a login session for a personal user can consent, whether it arrives as the session cookie or as
            the X-Metabase-Session header, and whether a password login or an SSO login minted it"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [user (insert-user! {})]
          (t2/insert! :model/AuthIdentity {:user_id (:id user) :provider "oidc"})
          (let [session-key (login-session-key! user)]
            (testing "a session cookie"
              (consents! {} [(session-cookie session-key)] (:id user) (:client_id (create-test-client!))))
            (testing "the X-Metabase-Session header"
              (consents! {"x-metabase-session" session-key} nil (:id user) (:client_id (create-test-client!)))))
          (testing "an SSO-provisioned session"
            (let [session (auth-identity/create-session-with-auth-tracking! user nil :provider/oidc)]
              (testing "the session really is auth-identity-linked, otherwise this is a plain-session test"
                (is (some? (:auth_identity_id session))))
              (consents! {} [(session-cookie (:key session))] (:id user) (:client_id (create-test-client!))))))))))

(deftest session-wins-over-api-key-for-consent-test
  (testing "GHY-4287: a request carrying both a session cookie and an API key is authenticated by the session, as on
            every other route, so consent works and the code is issued to the session's user, not the key's"
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (mt/with-temp [:model/ApiKey _ {:name                  "consent key"
                                        :user_id               (mt/user->id :crowberto)
                                        :creator_id            (mt/user->id :crowberto)
                                        :updated_by_id         (mt/user->id :crowberto)
                                        ::api-key/unhashed-key (u.secret/secret "mb_consentboth01")}]
          (let [user (insert-user! {})]
            (consents! {"x-api-key" "mb_consentboth01"} [(session-cookie (login-session-key! user))]
                       (:id user) (:client_id (create-test-client!)))))))))

(deftest non-personal-user-session-cannot-consent-test
  (testing "GHY-4287: only a personal user can consent. A login session for any other kind of user is treated like an
            anonymous request."
    (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [session-key (login-session-key! (insert-user! {:type :api-key}))]
          (testing "the session really authenticates, so the refusal is about who, not whether"
            (client/client session-key :get 200 "api/user/current"))
          (refused-like-anonymous! {"x-metabase-session" session-key} (:client_id (create-test-client!))))))))

;;; ------------------------------------------ Refresh scope vs. the grant -------------------------------------------

(defn- refresh-with-scope!
  "Refresh `token-response` as `client`, sending `scope` and, when given, `resource`. Returns the response body."
  [client token-response scope & {:keys [resource expected-status] :or {expected-status 200}}]
  (token-request! (cond-> {:grant_type    "refresh_token"
                           :refresh_token (:refresh_token token-response)
                           :scope         scope}
                    resource (assoc :resource resource))
                  :expected-status expected-status
                  :authorization (oauth-server.tu/basic-auth (:client_id client) (:client_secret client))))

(deftest refresh-drops-unregistered-scopes-and-narrows-to-resource-test
  (testing (str "A refresh that names a `scope` gets the same treatment as an authorization request: unregistered "
                "scopes are dropped and the rest narrowed to the resource. A client may refresh with the `scope` it "
                "registered with, which can be every supported scope, so a refresh that only checked the request "
                "against the grant would refuse every scope the authorization request had narrowed away.")
    (mt/with-temporary-setting-values [site-url                                  "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled true]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [redirect "https://example.com/callback"
              client   (register-app-client! "MCP Client" redirect)
              tokens   (atom (authorize-at! client redirect all-v2-scopes (vec v2-scope-set)))
              wide     (str/join " " (conj (oauth-server/supported-scopes) "mb:full"))]
          (is (= v2-scope-set (token-scope-set @tokens)))
          (doseq [[label scope resource]
                  [["unregistered scopes alongside the grant"
                    (str "offline_access " all-v2-scopes " *")
                    nil]
                   ["scopes the MCP resource does not accept, narrowed to the resource the refresh token was issued for"
                    wide
                    nil]
                   ["scopes the MCP resource does not accept, narrowed to the resource the request names"
                    wide
                    (mcp-resource-uri)]
                   ["a repeated scope"
                    (str all-v2-scopes " " all-v2-scopes)
                    nil]]]
            (testing label
              (let [response (refresh-with-scope! client @tokens scope :resource resource)]
                (reset! tokens response)
                (is (= (str/split all-v2-scopes #" ") (str/split (:scope response) #" "))
                    "the token carries each surviving scope once, in the requested order")
                (is (= v2-scope-set (access-token-scopes response)))
                (is (= #{v2-scope-set} (live-refresh-scopes client))
                    "the rotated refresh token holds no dropped scope")))))))))

(deftest refresh-grants-the-held-part-of-the-requested-scope-test
  (testing (str "RFC 6749 section 3.3: a refresh asking for scopes the refresh token does not hold is granted the ones "
                "it does hold, and the response's `scope` says which. A client that always refreshes with the same "
                "`scope` would otherwise stop working once the user declined part of it at consent.")
    (mt/with-temporary-setting-values [site-url                                  "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled true]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [redirect "https://example.com/callback"
              client   (register-app-client! "MCP Client" redirect)
              held     (conj v2-baseline-scope-set "agent:content:write")
              tokens   (authorize-at! client redirect all-v2-scopes ["agent:content:write"])
              response (refresh-with-scope! client tokens all-v2-scopes)]
          (is (= held (token-scope-set tokens)))
          (is (= (filter held (str/split all-v2-scopes #" ")) (str/split (:scope response) #" ")))
          (is (= held (access-token-scopes response)))
          (is (= #{held} (live-refresh-scopes client))))))))

(deftest refresh-scope-rejection-is-invalid-scope-test
  (testing (str "RFC 6749 section 5.2: a refresh whose `scope` cannot be granted at all is `invalid_scope`, not "
                "`invalid_request`. That tells the client the scope is at fault, so it can retry without `scope`, "
                "which RFC 6749 section 6 treats as the original grant, rather than discarding a refresh token that "
                "still works.")
    (mt/with-temporary-setting-values [site-url                                  "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled true]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [redirect "https://example.com/callback"
              client   (register-app-client! "MCP Client" redirect)
              held     (conj v2-baseline-scope-set "agent:content:write")
              tokens   (authorize-at! client redirect all-v2-scopes ["agent:content:write"])
              not-mcp  (first-non-mcp-default-scope)]
          (doseq [[label scope description]
                  [["only unregistered scopes"
                    "offline_access *"
                    (str "None of the requested scopes are supported. Request only scopes listed in "
                         "scopes_supported at http://localhost:3000/.well-known/oauth-authorization-server")]
                   ["only scopes the resource the refresh token was issued for does not accept"
                    (str not-mcp " mb:full")
                    (str "The requested scopes are not accepted by the requested resource. "
                         "The MCP server's resource URL is http://localhost:3000" (mcp/mcp-canonical-path) ".")]
                   ["only scopes the refresh token does not hold"
                    "agent:sql:run agent:delivery:write"
                    (str "None of the requested scopes were granted to this refresh token. "
                         "Omit scope to refresh with the original grant.")]]]
            (testing label
              (is (= {:error             "invalid_scope"
                      :error_description description}
                     (refresh-with-scope! client tokens scope :expected-status 400)))))
          (testing "a rejected refresh leaves the refresh token live, so retrying without `scope` gets the original grant"
            (is (= held (token-scope-set (refresh! client tokens))))))))))

(deftest refresh-blank-scope-keeps-the-original-grant-test
  (testing (str "RFC 6749 section 6: a refresh with a blank `scope` gets the original grant. oidc-provider reads a "
                "whitespace-only `scope` as asking for no scopes, and rotation revokes the old refresh token, so it "
                "would mint a token that can do nothing and leave the user to sign in again.")
    (mt/with-temporary-setting-values [site-url                                  "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled true]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [redirect "https://example.com/callback"
              client   (register-app-client! "MCP Client" redirect)
              tokens   (atom (authorize-at! client redirect all-v2-scopes (vec v2-scope-set)))]
          (doseq [scope ["" "   "]]
            (testing (pr-str scope)
              (let [response (refresh-with-scope! client @tokens scope)]
                (reset! tokens response)
                (is (= v2-scope-set (token-scope-set response)))
                (is (= v2-scope-set (access-token-scopes response)))))))))))

(deftest refresh-scope-keeps-the-answer-for-a-refresh-that-fails-anyway-test
  (testing (str "A refresh that oidc-provider refuses before it looks at the scope gets the same answer whatever "
                "`scope` it sends: a dead or misused refresh token is `invalid_grant`, which tells the client the user "
                "must sign in again, and bad client credentials never get as far as a scope check against a live "
                "token. Sent with a `scope` no refresh could be granted, so trimming it first would answer "
                "`invalid_scope`.")
    (mt/with-temporary-setting-values [site-url                                  "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled true]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [redirect "https://example.com/callback"
              issue!   (fn []
                         (let [client (register-app-client! "MCP Client" redirect)]
                           [client (authorize-at! client redirect all-v2-scopes (vec v2-scope-set))]))
              refresh  (fn [client tokens scope]
                         (token-request! (cond-> {:grant_type    "refresh_token"
                                                  :refresh_token (:refresh_token tokens)}
                                           scope (assoc :scope scope))
                                         :expected-status 400
                                         :authorization (oauth-server.tu/basic-auth (:client_id client) (:client_secret client))))]
          (doseq [[label error setup]
                  [["an unknown refresh token"
                    "invalid_grant"
                    (fn [] (let [[client] (issue!)] [client {:refresh_token "not-a-refresh-token"}]))]
                   ["an expired refresh token still stored"
                    "invalid_grant"
                    (fn [] (let [[client tokens] (issue!)]
                             (t2/update! :model/OAuthRefreshToken {:client_id (:client_id client) :revoked_at nil}
                                         {:expiry 1})
                             [client tokens]))]
                   ["another client's refresh token"
                    "invalid_grant"
                    (fn [] (let [[_ tokens] (issue!)
                                 [other]    (issue!)]
                             [other tokens]))]
                   ["a wrong client secret"
                    "invalid_request"
                    (fn [] (let [[client tokens] (issue!)]
                             [(assoc client :client_secret "wrong-secret") tokens]))]]]
            (testing label
              (let [[client tokens] (setup)
                    response        (refresh client tokens "offline_access *")]
                (is (= error (:error response)))
                (is (= (refresh client tokens nil) response)
                    "the same answer as the refresh without `scope`")))))))))

;;; ------------------------------------ Clients that omit the resource indicator ------------------------------------

;; Some MCP clients, Microsoft Copilot Studio among them, never send `resource`. Without the default such a request
;; reads as one for a REST token, every scope is dropped, and the user sees `invalid_scope` instead of the consent page.
(deftest authorize-without-resource-defaults-to-mcp-for-mcp-only-scopes-test
  (testing "BOT-2689: a request with no resource that asks only for MCP scopes is a request for the MCP server"
    (mt/with-temporary-setting-values [site-url                                  "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled true]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [redirect "https://example.com/callback"
              client   (register-app-client! "Copilot Studio" redirect)
              consent  (consent-page-at! :crowberto (:client_id client) redirect all-v2-scopes :resource nil)]
          ;; the client has already failed the test on any other status, and the page's fields are not there to read
          (when (= 200 (:status consent))
            (testing "the consent page offers the MCP scopes, signed with the MCP resource"
              (is (= v2-scope-set (set (offered-scopes consent))))
              (is (= (mcp-resource-uri) (oauth-server.tu/hidden-field (:body consent) "resource"))))
            (let [tokens (authorize-at! client redirect all-v2-scopes (vec v2-scope-set) :resource nil)]
              (testing "the code exchange, which names no resource either, yields a token bound to the MCP resource"
                (is (=? {:resource [(mcp-resource-uri)]} tokens))
                (is (= v2-scope-set (token-scope-set tokens) (access-token-scopes tokens))))
              (testing "a refresh that names the MCP scopes but no resource narrows to the token's resource"
                (let [refreshed (refresh-with-scope! client tokens all-v2-scopes)]
                  (is (= v2-scope-set (token-scope-set refreshed) (access-token-scopes refreshed))))))))))))

;; The default needs every scope to be an MCP scope, so MCP and REST tokens stay separate.
(deftest authorize-without-resource-stays-rest-for-mixed-scopes-test
  (do-with-non-mcp-scope-in-ceiling
   (fn []
     (testing "BOT-2689: a request with no resource that also asks for a non-MCP scope stays a REST request"
       (mt/with-temporary-setting-values [site-url                                  "http://localhost:3000"
                                          oauth-server-dynamic-registration-enabled true]
         (t2/with-transaction [_conn nil {:rollback-only true}]
           (let [not-mcp  (first-non-mcp-default-scope)
                 response (register-then-authorize-without-resource! {} (str all-v2-scopes " " not-mcp))]
             (when (is (= 200 (:status response)) (pr-str (:body response)))
               (is (= [not-mcp] (offered-scopes response)))
               (is (nil? (oauth-server.tu/hidden-field (:body response) "resource")))))))))))

;; A token issued before MCP and REST tokens were separated holds MCP scopes but no resource. A refresh naming those
;; scopes and no resource would read as a REST request and narrow every scope away.
(deftest refresh-of-a-token-without-resource-defaults-to-mcp-test
  (testing "BOT-2689: refreshing a resource-less MCP token keeps its scopes and binds it to the MCP resource"
    (mt/with-temporary-setting-values [site-url                                  "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled true]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [client        (register-app-client! "Copilot Studio" "https://example.com/callback")
              refresh-token (str (random-uuid))
              _             (insert-token! :model/OAuthRefreshToken :crowberto (:client_id client) v2-scope-set
                                           :token (oidc-util/hash-token refresh-token))
              refreshed     (refresh-with-scope! client {:refresh_token refresh-token} all-v2-scopes)]
          (is (=? {:resource [(mcp-resource-uri)]} refreshed))
          (is (= v2-scope-set (token-scope-set refreshed) (access-token-scopes refreshed)))
          ;; A later refresh would bind an unbound MCP token again, so only the stored token shows what rotation kept.
          (testing "the rotated refresh token keeps the MCP resource"
            (is (= [(mcp-resource-uri)]
                   (t2/select-one-fn :resource :model/OAuthRefreshToken
                                     :token (oidc-util/hash-token (:refresh_token refreshed)))))))))))

(def ^:private mcp-alias-uri
  "A legacy alias of the MCP endpoint, which a token issued before the canonical path existed may be bound to."
  "http://localhost:3000/api/mcp")

(defn- stored-token!
  "Insert a refresh token for `client` holding `scopes`, with `overrides` such as `:resource`.
  Returns a token response naming it."
  [client scopes & {:as overrides}]
  (let [refresh-token (str (random-uuid))]
    (insert-token! :model/OAuthRefreshToken :crowberto (:client_id client) scopes
                   (assoc overrides :token (oidc-util/hash-token refresh-token)))
    {:refresh_token refresh-token}))

(defn- refresh-json!
  "Refresh as `client` with the JSON `body`, which can carry an empty `resource` that a form cannot.
  Returns the response body."
  [client body]
  (client/client :post 200 "oauth/token"
                 {:request-options {:headers {"authorization" (oauth-server.tu/basic-auth (:client_id client)
                                                                                          (:client_secret client))}}}
                 (assoc body :grant_type "refresh_token")))

(defn- resources
  "The `resource` of `token-response` and the one stored on its rotated refresh token."
  [token-response]
  {:response (:resource token-response)
   :stored   (t2/select-one-fn :resource :model/OAuthRefreshToken
                               :token (oidc-util/hash-token (:refresh_token token-response)))})

;; RFC 6749 section 6 lets a refresh leave out `scope`, and oidc-provider then keeps the token's scopes. The token must
;; still be bound to the MCP resource, or a client that never sends `scope` keeps an unbound token for good.
(deftest scope-less-refresh-of-a-token-without-resource-defaults-to-mcp-test
  (mt/with-temporary-setting-values [site-url                                  "http://localhost:3000"
                                     oauth-server-dynamic-registration-enabled true]
    (t2/with-transaction [_conn nil {:rollback-only true}]
      (let [client       (register-app-client! "Copilot Studio" "https://example.com/callback")
            mcp-resource [(mcp-resource-uri)]]
        (testing "a token holding only MCP scopes keeps them and is bound to the MCP resource"
          (let [refreshed (refresh! client (stored-token! client v2-scope-set))]
            (is (= {:response mcp-resource, :stored mcp-resource} (resources refreshed)))
            (is (= v2-scope-set (token-scope-set refreshed) (access-token-scopes refreshed)))
            (testing "and the next refresh without scope keeps the binding"
              (let [again (refresh! client refreshed)]
                (is (= mcp-resource (:stored (resources again))))
                (is (= v2-scope-set (token-scope-set again)))))))
        (testing "a token already bound to a resource keeps it"
          (is (= {:response [mcp-alias-uri], :stored [mcp-alias-uri]}
                 (resources (refresh! client (stored-token! client v2-scope-set :resource [mcp-alias-uri]))))))
        (testing "a refresh that names a resource gets that one"
          (is (= {:response [mcp-alias-uri], :stored [mcp-alias-uri]}
                 (resources (refresh-json! client (assoc (stored-token! client v2-scope-set)
                                                         :resource mcp-alias-uri))))))
        (testing "a token holding a non-MCP scope stays unbound, so MCP and REST tokens stay separate"
          (let [not-mcp   (first-non-mcp-default-scope)
                refreshed (refresh! client (stored-token! client #{not-mcp}))]
            (is (= {:response nil, :stored nil} (resources refreshed)))
            (is (= #{not-mcp} (token-scope-set refreshed)))))
        (testing "a token holding an MCP scope and an unregistered one stays unbound"
          (is (= {:response nil, :stored nil}
                 (resources (refresh! client (stored-token! client #{"agent:content:read" "*"}))))))))))

(deftest authorize-with-scopes-from-before-0-67-yields-a-working-grant-test
  (testing (str "BOT-2656: a client that still uses the scope list 0.66 advertised, which names the scopes of the "
                "removed Agent API, goes through registration, consent, the code exchange and a refresh against the "
                "MCP resource. Every grant holds the MCP scopes only.")
    (mt/with-temporary-setting-values [site-url                                  "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled true]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [redirect  "https://example.com/callback"
              old-scope (str/join " " (concat (sort v2-scope-set) removed-agent-api-scopes))]
          (doseq [[label registration]
                  [["registered with that list, of which only the MCP scopes are stored"
                    {:scope old-scope}]
                   ["registered with two MCP scopes, so every scope of the removed API is outside its ceiling"
                    {:scope "agent:content:read agent:query:run"}]
                   ["registered without a scope" {}]]]
            (testing label
              (let [client    (register-client! (merge {:redirect_uris              [redirect]
                                                        :client_name                "Client from before 0.67"
                                                        :grant_types                ["authorization_code"
                                                                                     "refresh_token"]
                                                        :response_types             ["code"]
                                                        :token_endpoint_auth_method "client_secret_basic"}
                                                       registration))
                    tokens    (authorize-at! client redirect old-scope (vec v2-scope-set))
                    refreshed (refresh-with-scope! client tokens old-scope)]
                (testing "the code exchange"
                  (is (= v2-scope-set (token-scope-set tokens) (access-token-scopes tokens))))
                (testing "a refresh that names the same list"
                  (is (= v2-scope-set (token-scope-set refreshed) (access-token-scopes refreshed)))
                  (is (= #{v2-scope-set} (live-refresh-scopes client)))
                  (is (= {:response [(mcp-resource-uri)], :stored [(mcp-resource-uri)]} (resources refreshed))))
                (testing "a refresh without scope"
                  (is (= v2-scope-set (token-scope-set (refresh! client refreshed)))))))))))))

(deftest refresh-of-a-grant-that-holds-a-removed-scope-test
  (testing (str "BOT-2656: a refresh token issued before 0.67 can hold scopes of the removed Agent API. They are not "
                "removed from stored tokens. Eleven are no longer registered, and a refresh treats them as any other "
                "scope that is not registered. BOT-3028: Metabot tools still declare the other four, and a refresh "
                "treats them the same way, because no OAuth token can use them. A token that holds these scopes gets "
                "no access from them, see `metabase.mcp.v2.api-test/removed-agent-api-scopes-reach-nothing-test`.")
    (mt/with-temporary-setting-values [site-url                                  "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled true]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [client       (register-app-client! "Client from before 0.67" "https://example.com/callback")
              mcp-resource [(mcp-resource-uri)]]
          (testing "a REST grant that holds every scope of the removed API"
            (let [stored! #(stored-token! client removed-agent-api-scopes)]
              (testing "refreshed without scope keeps the stored scopes and stays unbound"
                (let [refreshed (refresh! client (stored!))]
                  (is (= (set removed-agent-api-scopes) (token-scope-set refreshed)))
                  (is (= {:response nil, :stored nil} (resources refreshed)))))
              (testing "refreshed with those scopes is refused, and the token stays live"
                (let [tokens (stored!)]
                  (is (= {:error             "invalid_scope"
                          :error_description (str "None of the requested scopes are supported. Request only scopes "
                                                  "listed in scopes_supported at "
                                                  "http://localhost:3000/.well-known/oauth-authorization-server")}
                         (refresh-with-scope! client tokens (str/join " " removed-agent-api-scopes)
                                              :expected-status 400)))
                  (is (= (set removed-agent-api-scopes) (token-scope-set (refresh! client tokens))))))))
          (testing "an MCP grant that also holds a scope of the removed API"
            (let [held    (conj v2-baseline-scope-set "agent:query:execute")
                  stored! #(stored-token! client held :resource mcp-resource)]
              (testing "refreshed without scope keeps the stored scopes and the resource"
                (let [refreshed (refresh! client (stored!))]
                  (is (= held (token-scope-set refreshed)))
                  (is (= {:response mcp-resource, :stored mcp-resource} (resources refreshed)))))
              (testing "refreshed with those scopes keeps the MCP scopes"
                (let [refreshed (refresh-with-scope! client (stored!) (str/join " " (sort held)))]
                  (is (= v2-baseline-scope-set (token-scope-set refreshed) (access-token-scopes refreshed)))
                  (is (= {:response mcp-resource, :stored mcp-resource} (resources refreshed)))))
              (testing "refreshed with the MCP resource named keeps the MCP scopes"
                (let [refreshed (refresh-with-scope! client (stored!) (str/join " " (sort held))
                                                     :resource (mcp-resource-uri))]
                  (is (= v2-baseline-scope-set (token-scope-set refreshed))))))))))))

;; oidc-provider treats a stored `[]` as a binding that contains nothing, and a requested `[]` as the new tokens'
;; resource, so either would break or drop the binding.
(deftest empty-resource-counts-as-none-test
  (mt/with-temporary-setting-values [site-url                                  "http://localhost:3000"
                                     oauth-server-dynamic-registration-enabled true]
    (t2/with-transaction [_conn nil {:rollback-only true}]
      (let [client       (register-app-client! "Copilot Studio" "https://example.com/callback")
            mcp-resource [(mcp-resource-uri)]]
        (testing "a token stored with an empty resource is bound to the MCP resource on a refresh without scope"
          (is (= {:response mcp-resource, :stored mcp-resource}
                 (resources (refresh! client (stored-token! client v2-scope-set :resource []))))))
        (testing "a token stored with an empty resource is bound to the MCP resource on a refresh with scope"
          (is (= {:response mcp-resource, :stored mcp-resource}
                 (resources (refresh-with-scope! client (stored-token! client v2-scope-set :resource [])
                                                 all-v2-scopes)))))
        (testing "a refresh that names an empty resource keeps the token's own"
          (is (= {:response [mcp-alias-uri], :stored [mcp-alias-uri]}
                 (resources (refresh-json! client (assoc (stored-token! client v2-scope-set :resource [mcp-alias-uri])
                                                         :resource []))))))))))

;; Unregistered scopes are dropped before the default checks the rest, as [[scope-to-grant]] drops them before
;; narrowing, so an unregistered scope next to MCP scopes doesn't turn the request into a REST one.
(deftest unregistered-scope-does-not-stop-the-mcp-default-test
  (testing "BOT-2689: a refresh with no resource asking for MCP scopes and an unregistered one is defaulted to MCP"
    (mt/with-temporary-setting-values [site-url                                  "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled true]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [client    (register-app-client! "Copilot Studio" "https://example.com/callback")
              refreshed (refresh-with-scope! client (stored-token! client v2-scope-set)
                                             (str all-v2-scopes " bogus:scope"))]
          (is (=? {:resource [(mcp-resource-uri)]} refreshed))
          (is (= v2-scope-set (token-scope-set refreshed) (access-token-scopes refreshed))))))))

;;; ------------------------------------- Scopes that no OAuth token can use --------------------------------------

;; A Metabot tool declares `agent:question:create`, so the scope is registered. No MCP tool and no REST endpoint
;; accepts it, so an OAuth token cannot use it.
(def ^:private metabot-only-scope "agent:question:create")

(defn- authorize-without-resource!
  "GET `/oauth/authorize` as crowberto for `client-id` and `scope`, with no RFC 8707 resource indicator. Returns the
  full response, whatever its status."
  [client-id scope]
  (consent-page-at! :crowberto client-id "https://example.com/callback" scope :resource nil :expected-status nil))

(deftest authorize-ignores-a-scope-no-oauth-token-can-use-test
  (testing (str "BOT-3028: the OAuth server treats a registered scope that no OAuth token can use as it treats a scope "
                "that is not registered. Such a scope next to MCP scopes, in a request with no resource, does not make "
                "the request a REST request, and the consent page never shows it.")
    (mt/with-temporary-setting-values [site-url                                  "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled true]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [requested (str "agent:content:read " metabot-only-scope)]
          (doseq [[label client-id]
                  [["a client that registered with the scope"
                    #(:client_id (register-mcp-client! {:scope requested}))]
                   ["a client registered before 0.67 without `scope`, which stored every scope 0.66 advertised"
                    #(:client_id (create-test-client!
                                  {:scopes            (vec (concat (mcp/v2-scopes) removed-agent-api-scopes))
                                   :registration_type "dynamic"}))]
                   ["a static client that holds the scope"
                    #(:client_id (create-test-client! {:scopes ["agent:content:read" metabot-only-scope]}))]]]
            (testing label
              (testing "with no resource, the MCP scope is offered with the MCP resource"
                (let [response (authorize-without-resource! (client-id) requested)]
                  (when (is (= 200 (:status response)) (pr-str (:body response)))
                    (is (= ["agent:content:read"] (offered-scopes response)))
                    (is (= (mcp-resource-uri) (oauth-server.tu/hidden-field (:body response) "resource")))
                    (is (not (str/includes? (:body response) metabot-only-scope))
                        "the scope is nowhere on the consent page"))))
              (testing "a request for the scope alone is refused, with or without the MCP resource"
                (doseq [response [(authorize-without-resource! (client-id) metabot-only-scope)
                                  (get-mcp-consent-page! (client-id) metabot-only-scope)]]
                  (is (= 400 (:status response)))
                  (is (= "invalid_scope" (get-in response [:body :error])))))))
          (testing (str "the client's ceiling and this rule are both applied: a scope outside the ceiling and a scope "
                        "inside it that no token can use are both dropped")
            (let [client-id (:client_id (create-test-client! {:scopes ["agent:content:read" metabot-only-scope]}))
                  response  (get-mcp-consent-page! client-id (str "agent:content:write " requested " mb:full"))]
              (when (is (= 200 (:status response)) (pr-str (:body response)))
                (is (= ["agent:content:read"] (offered-scopes response))))))
          (testing "control: a client that registered without `scope` gets the same consent page"
            (let [response (authorize-without-resource! (:client_id (register-mcp-client! {})) requested)]
              (when (is (= 200 (:status response)) (pr-str (:body response)))
                (is (= ["agent:content:read"] (offered-scopes response)))
                (is (= (mcp-resource-uri) (oauth-server.tu/hidden-field (:body response) "resource")))))))))))

(deftest dynamic-register-ignores-scopes-no-oauth-token-can-use-test
  (testing (str "BOT-3028: registration stores a scope only when an OAuth token can use it. A scope that only Metabot "
                "tools declare is not stored and not returned.")
    (mt/with-temporary-setting-values [site-url                                  "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled true]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (testing "next to scopes a token can use, the client is registered for those"
          (doseq [[scope expected]
                  [[(str "agent:content:read " metabot-only-scope) ["agent:content:read"]]
                   [(str metabot-only-scope " mb:full agent:search") ["mb:full"]]]]
            (testing (pr-str scope)
              (let [response (register-client! {:redirect_uris ["https://example.com/callback"]
                                                :scope         scope})]
                (is (= (str/join " " expected) (:scope response))
                    "the response names the scope that was stored")
                (is (= expected (:scopes (t2/select-one :model/OAuthClient :client_id (:client_id response)))))))))
        (testing "alone, the registration is refused and no client is stored"
          (doseq [scope [metabot-only-scope
                         "agent:search agent:resource:read agent:question:create agent:dashboard:create"
                         "agent:viz:mcp-ui:query agent:sql:create"]]
            (testing (pr-str scope)
              (let [before   (t2/count :model/OAuthClient)
                    response (register-client! {:redirect_uris ["https://example.com/callback"]
                                                :scope         scope}
                                               :expected-status 400)]
                (is (= {:error             "invalid_client_metadata"
                        :error_description (str "None of the requested scopes are supported. Request only scopes "
                                                "listed in scopes_supported at "
                                                "http://localhost:3000/.well-known/oauth-authorization-server")}
                       response))
                (is (= before (t2/count :model/OAuthClient)))))))))))

(deftest refresh-ignores-a-scope-no-oauth-token-can-use-test
  (testing (str "BOT-3028: a refresh token issued before the OAuth server stopped granting them can hold a scope that "
                "no OAuth token can use. A refresh that names `scope` drops it. A refresh without `scope` returns the "
                "stored scopes; the stored token is not changed.")
    (mt/with-temporary-setting-values [site-url                                  "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled true]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [client       (register-app-client! "Client from before the fix" "https://example.com/callback")
              held         #{"agent:content:read" metabot-only-scope}
              mcp-resource [(mcp-resource-uri)]]
          (testing "a grant with no resource, refreshed with its scopes: the rest are MCP scopes, so the new tokens are
                    bound to the MCP resource"
            (let [refreshed (refresh-with-scope! client (stored-token! client held) (str/join " " (sort held)))]
              (is (= #{"agent:content:read"} (token-scope-set refreshed) (access-token-scopes refreshed)))
              (is (= {:response mcp-resource, :stored mcp-resource} (resources refreshed)))))
          (testing "a grant for the MCP resource, refreshed with its scopes, keeps the MCP scope"
            (let [refreshed (refresh-with-scope! client (stored-token! client held :resource mcp-resource)
                                                 (str/join " " (sort held)))]
              (is (= #{"agent:content:read"} (token-scope-set refreshed) (access-token-scopes refreshed)))
              (is (= {:response mcp-resource, :stored mcp-resource} (resources refreshed)))))
          (testing "refreshed with that scope alone is refused, and the token stays live"
            (let [tokens (stored-token! client held)]
              (is (= {:error             "invalid_scope"
                      :error_description (str "None of the requested scopes are supported. Request only scopes "
                                              "listed in scopes_supported at "
                                              "http://localhost:3000/.well-known/oauth-authorization-server")}
                     (refresh-with-scope! client tokens metabot-only-scope :expected-status 400)))
              (testing "and a refresh without scope returns the stored scopes"
                (is (= held (token-scope-set (refresh! client tokens))))))))))))

(deftest refresh-without-resource-takes-the-resource-from-the-held-scopes-test
  (testing (str "BOT-3028: a refresh token issued before MCP and REST tokens were separated names no resource. A "
                "refresh that names `scope` and no `resource` takes its default resource from the requested scopes "
                "that the token holds. A requested scope that the token does not hold is dropped, so it must not "
                "make the refresh a REST refresh, which drops the MCP scopes that the token does hold.")
    (mt/with-temporary-setting-values [site-url                                  "http://localhost:3000"
                                       oauth-server-dynamic-registration-enabled true]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [client       (register-app-client! "Client from before the fix" "https://example.com/callback")
              mcp-resource [(mcp-resource-uri)]
              not-mcp      (first-non-mcp-default-scope)
              not-held     {:error             "invalid_scope"
                            :error_description (str "None of the requested scopes were granted to this refresh "
                                                    "token. Omit scope to refresh with the original grant.")}]
          (doseq [unheld [not-mcp "mb:full"]]
            (testing (str "an MCP grant, refreshed with its scopes and the REST scope " unheld ", which it does not hold")
              (let [held      #{"agent:content:read" metabot-only-scope}
                    refreshed (refresh-with-scope! client (stored-token! client held)
                                                   (str/join " " (conj (vec (sort held)) unheld)))]
                (is (= #{"agent:content:read"} (token-scope-set refreshed) (access-token-scopes refreshed)))
                (is (= {:response mcp-resource, :stored mcp-resource} (resources refreshed))))))
          (testing "a REST grant, refreshed with its scope and an MCP scope that it does not hold, stays a REST grant"
            (let [refreshed (refresh-with-scope! client (stored-token! client #{not-mcp})
                                                 (str "agent:content:read " not-mcp))]
              (is (= #{not-mcp} (token-scope-set refreshed) (access-token-scopes refreshed)))
              (is (= {:response nil, :stored nil} (resources refreshed)))))
          (testing "a grant that holds an MCP scope and a REST scope, refreshed with both, stays a REST grant"
            (let [refreshed (refresh-with-scope! client (stored-token! client #{"agent:content:read" not-mcp})
                                                 (str "agent:content:read " not-mcp))]
              (is (= #{not-mcp} (token-scope-set refreshed) (access-token-scopes refreshed)))
              (is (= {:response nil, :stored nil} (resources refreshed)))))
          (testing "a refresh that names no scope that the token can be granted gets the same error as before"
            (doseq [[label held scope]
                    [["an MCP grant and another MCP scope"
                      #{"agent:content:read"} "agent:sql:run"]
                     ["an MCP grant and REST scopes"
                      #{"agent:content:read"} (str not-mcp " mb:full")]
                     ["a REST grant and an MCP scope"
                      #{not-mcp} "agent:content:read"]
                     ["a grant whose only requested scope is one that no token can use, and an MCP scope"
                      #{metabot-only-scope} (str metabot-only-scope " agent:content:read")]]]
              (testing label
                (let [tokens (stored-token! client held)]
                  (is (= not-held (refresh-with-scope! client tokens scope :expected-status 400)))
                  (is (= held (token-scope-set (refresh! client tokens)))
                      "the token stays live"))))))))))

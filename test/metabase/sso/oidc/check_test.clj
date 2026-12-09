(ns metabase.sso.oidc.check-test
  (:require
   [clojure.test :refer :all]
   [metabase.sso.oidc.check :as check]
   [metabase.sso.oidc.http :as oidc.http]
   [metabase.sso.oidc.test-util :as oidc.tu]
   [metabase.test :as mt]))

(def ^:private token-endpoint "https://login.microsoftonline.com/tenant-id/oauth2/v2.0/token")

(def ^:private non-entra-token-endpoint "https://test.okta.com/oauth2/default/v1/token")

(defn- sent-scope
  "Call `check-credentials` against `endpoint` with `scopes` and return the `scope` form param it POSTed."
  [endpoint scopes]
  (let [captured (atom nil)]
    (mt/with-dynamic-fn-redefs [oidc.http/oidc-post (fn [_url opts]
                                                      (reset! captured (:form-params opts))
                                                      {:status 200 :body {:access_token "tok"}})]
      (check/check-credentials endpoint "client-id" "client-secret" scopes nil))
    (:scope @captured)))

(deftest ^:parallel check-credentials-includes-scope-test
  (testing "scope param is always included in the token endpoint request"
    (let [captured (atom nil)]
      (mt/with-dynamic-fn-redefs [oidc.http/oidc-post (fn [_url opts]
                                                        (reset! captured (:form-params opts))
                                                        {:status 200 :body {:access_token "tok"}})]
        (check/check-credentials token-endpoint "client-id" "client-secret" ["openid"] nil)
        (is (contains? @captured :scope)
            "form-params must include :scope — Entra ID rejects requests without it (AADSTS90014)")))))

(deftest ^:parallel check-credentials-uses-provided-scopes-test
  (testing "configured scopes are sent space-joined"
    (is (= "openid email profile"
           (sent-scope non-entra-token-endpoint ["openid" "email" "profile"])))))

(deftest ^:parallel check-credentials-entra-adds-default-scope-test
  (testing "OIDC credential check adds the app's own .default scope for Entra ID token endpoints (AADSTS1002012)"
    (doseq [endpoint ["https://login.microsoftonline.com/tenant-id/oauth2/v2.0/token"
                      "https://login.windows.net/tenant-id/oauth2/v2.0/token"
                      "https://login.microsoft.com/tenant-id/oauth2/v2.0/token"
                      "https://login-us.microsoftonline.com/tenant-id/oauth2/v2.0/token"
                      "https://login.microsoftonline.us/tenant-id/oauth2/v2.0/token"
                      "https://login.partner.microsoftonline.cn/tenant-id/oauth2/v2.0/token"
                      "https://login.chinacloudapi.cn/tenant-id/oauth2/v2.0/token"
                      "https://LOGIN.MicrosoftOnline.com/tenant-id/oauth2/v2.0/token"]]
      (testing endpoint
        (is (= "openid email profile client-id/.default"
               (sent-scope endpoint ["openid" "email" "profile"])))))))

(deftest ^:parallel check-credentials-entra-keeps-configured-default-scope-test
  (testing "OIDC credential check leaves Entra ID scopes alone when a .default scope is already configured"
    (is (= "openid https://graph.microsoft.com/.default"
           (sent-scope token-endpoint ["openid" "https://graph.microsoft.com/.default"])))))

(deftest ^:parallel check-credentials-non-entra-default-scope-test
  (testing "OIDC credential check never adds a .default scope for non-Entra token endpoints"
    (is (= "openid"
           (sent-scope non-entra-token-endpoint ["openid"])))))

(deftest ^:parallel check-credentials-entra-empty-scopes-test
  (testing "OIDC credential check sends only the app's own .default scope for Entra ID when no scopes are configured"
    (is (= "client-id/.default"
           (sent-scope token-endpoint [])))))

(deftest ^:parallel check-credentials-entra-invalid-scope-error-test
  (testing "OIDC credential check surfaces the full Entra ID invalid_scope error description"
    (mt/with-dynamic-fn-redefs [oidc.http/oidc-post
                                (fn [_url _opts]
                                  {:status 400
                                   :body   {:error             "invalid_scope"
                                            :error_description "AADSTS1002012: The provided value for scope openid is not valid."}})]
      (is (= {:step     :credentials
              :success  false
              :verified true
              :error    "Unexpected response from token endpoint (HTTP 400): AADSTS1002012: The provided value for scope openid is not valid."}
             (check/check-credentials token-endpoint "client-id" "client-secret" ["openid"] nil))))))

(deftest ^:parallel check-credentials-success-test
  (testing "HTTP 200 → success"
    (mt/with-dynamic-fn-redefs [oidc.http/oidc-post (fn [_url _opts]
                                                      {:status 200 :body {:access_token "tok"}})]
      (is (= {:step :credentials :success true :verified true}
             (check/check-credentials token-endpoint "client-id" "client-secret" ["openid"] nil)))))
  (testing "unsupported_grant_type → inconclusive success"
    (mt/with-dynamic-fn-redefs [oidc.http/oidc-post (fn [_url _opts]
                                                      {:status 400 :body {:error "unsupported_grant_type"}})]
      (let [result (check/check-credentials token-endpoint "client-id" "client-secret" ["openid"] nil)]
        (is (true? (:success result)))
        (is (false? (:verified result))))))
  (testing "invalid_client → failure"
    (mt/with-dynamic-fn-redefs [oidc.http/oidc-post (fn [_url _opts]
                                                      {:status 401 :body {:error "invalid_client"}})]
      (let [result (check/check-credentials token-endpoint "client-id" "wrong-secret" ["openid"] nil)]
        (is (false? (:success result)))
        (is (= "Invalid client ID or client secret" (:error result)))))))

(defn- check-against-stub
  "Runs the full configuration check against a stub IdP (`stub` as `oidc.tu/do-with-stub-idp` takes it). Returns
  `:ok` and `:credentials`; `:discovery` is left out because its URLs carry the stub's random port."
  [stub]
  (oidc.tu/do-with-stub-idp
   stub
   (fn [issuer]
     (-> (check/check-oidc-configuration issuer "client-id" "client-secret" ["openid" "email" "profile"])
         (select-keys [:ok :credentials])))))

(def ^:private grant-types-without-client-credentials
  "The `grant_types_supported` that Duo's discovery document lists."
  ["authorization_code" "refresh_token"])

(def ^:private unverified
  {:ok true :credentials {:step :credentials :success true :verified false}})

(defn- unexpected-response
  [status error-code]
  {:ok          false
   :credentials {:step     :credentials
                 :success  false
                 :verified true
                 :error    (str "Unexpected response from token endpoint (HTTP " status "): "
                                "stub refused: " error-code)}})

(def ^:private invalid-client
  {:ok          false
   :credentials {:step :credentials :success false :verified true :error "Invalid client ID or client secret"}})

(deftest check-passes-unverified-when-idp-does-not-offer-client-credentials-81559-test
  (testing (str "An IdP whose discovery document lists grant types without client_credentials passes the check,"
                " unverified, when it refuses the probe with an OAuth error (#81559)")
    (doseq [[status error-code] [[400 "invalid_grant"]
                                 [400 "invalid_request"]
                                 [400 "invalid_scope"]
                                 [400 "access_denied"]
                                 [403 "invalid_grant"]]]
      (testing (str status " " error-code)
        (is (= unverified
               (check-against-stub {:grant-types-supported grant-types-without-client-credentials
                                    :token-response        (oidc.tu/token-error-response status error-code)})))))))

(deftest check-fails-on-rejected-client-when-idp-does-not-offer-client-credentials-81559-test
  (testing "An IdP that does not offer client_credentials still fails the check when it rejects the client (#81559)"
    (doseq [status [400 401]]
      (testing (str "invalid_client with HTTP " status)
        (is (= invalid-client
               (check-against-stub {:grant-types-supported grant-types-without-client-credentials
                                    :token-response        (oidc.tu/token-error-response status "invalid_client")})))))
    (testing "HTTP 401 with another code"
      (is (= (unexpected-response 401 "invalid_grant")
             (check-against-stub {:grant-types-supported grant-types-without-client-credentials
                                  :token-response        (oidc.tu/token-error-response 401 "invalid_grant")}))))
    (testing "a server error"
      (is (= (unexpected-response 500 "server_error")
             (check-against-stub {:grant-types-supported grant-types-without-client-credentials
                                  :token-response        (oidc.tu/token-error-response 500 "server_error")}))))
    (testing "a body that is not JSON"
      (is (false? (:ok (check-against-stub {:grant-types-supported grant-types-without-client-credentials
                                            :token-response        {:status  400
                                                                    :headers {"Content-Type" "text/html"}
                                                                    :body    "<html>Bad Request</html>"}})))))))

(deftest check-keeps-error-codes-when-idp-may-offer-client-credentials-81559-test
  (testing (str "An IdP whose discovery document lists client_credentials, or lists no grant types, fails the"
                " check on invalid_grant and invalid_request, which authentik sends for a wrong secret (#81559)")
    (doseq [grant-types [["authorization_code" "client_credentials"] nil]
            error-code  ["invalid_grant" "invalid_request"]]
      (testing (str (pr-str grant-types) " " error-code)
        (is (= (unexpected-response 400 error-code)
               (check-against-stub {:grant-types-supported grant-types
                                    :token-response        (oidc.tu/token-error-response 400 error-code)}))))))
  (testing "unsupported_grant_type at HTTP 400 and unauthorized_client at HTTP 401 (Keycloak) still pass unverified"
    (doseq [[status error-code] [[400 "unsupported_grant_type"] [401 "unauthorized_client"]]]
      (testing (str status " " error-code)
        (is (= unverified
               (check-against-stub {:grant-types-supported ["authorization_code" "client_credentials"]
                                    :token-response        (oidc.tu/token-error-response status error-code)}))))))
  (testing "HTTP 200 verifies the credentials"
    (is (= {:ok true :credentials {:step :credentials :success true :verified true}}
           (check-against-stub {:grant-types-supported ["authorization_code" "client_credentials"]
                                :token-response        {:status  200
                                                        :headers {"Content-Type" "application/json"}
                                                        :body    "{\"access_token\":\"tok\"}"}})))))

(deftest check-fails-without-discovery-document-81559-test
  (testing "The check fails when the issuer serves no discovery document"
    (oidc.tu/do-with-stub-idp
     {:token-response {:status 200}}
     (fn [issuer]
       (is (= {:ok false}
              (-> (check/check-oidc-configuration (str issuer "/missing") "client-id" "client-secret" ["openid"])
                  (select-keys [:ok :credentials]))))))))

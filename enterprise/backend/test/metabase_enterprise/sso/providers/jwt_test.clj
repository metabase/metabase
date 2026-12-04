(ns ^:synchronized metabase-enterprise.sso.providers.jwt-test
  (:require
   [buddy.sign.jwt :as jwt]
   [buddy.sign.util :as buddy-util]
   [clojure.test :refer :all]
   [metabase-enterprise.sso.test-setup :as sso.test-setup]
   [metabase.http-request.core :as http-request]
   [metabase.oauth-server.test-util :as oauth-server.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.http-client :as client]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :test-users))

(use-fixtures :each (fn [thunk]
                      (oauth-server.tu/reset-token-throttlers!)
                      (try
                        (thunk)
                        (finally
                          (oauth-server.tu/reset-token-throttlers!)))))

(defn- login-jwt [email]
  (let [now (buddy-util/now)]
    (jwt/sign {:email email :iat now :exp (+ now 60)} sso.test-setup/default-jwt-secret)))

(defn- auth-sso
  "GET /auth/sso with `token`, expecting `status`."
  [status token]
  (binding [client/*url-prefix* ""]
    (client/client-real-response :get status "/auth/sso" {:request-options {:redirect-strategy :none}}
                                 :return_to "/" :jwt token)))

(defn- agent-api
  "Call the agent API with `token` as its stateless bearer JWT, expecting `status`."
  [status token]
  (client/client-full-response :get status "agent/v1/ping"
                               {:request-options {:headers {"authorization" (str "Bearer " token)}}}))

(defn- jwt-bearer-grant
  "Exchange `token` for an MCP access token with the OAuth JWT bearer grant, expecting `status`."
  [status token]
  (binding [client/*url-prefix* ""]
    (client/client-full-response :post status "oauth/token"
                                 {:request-options {:headers {"content-type" "application/x-www-form-urlencoded"}}}
                                 {:grant_type "urn:ietf:params:oauth:grant-type:jwt-bearer"
                                  :assertion  token})))

(deftest replay-refused-on-all-paths-test
  (testing "an identity header replayed at JWT login is refused on every path that verifies JWTs with the secret"
    (sso.test-setup/with-jwt-default-setup!
      (mt/with-model-cleanup [:model/OAuthAccessToken :model/AuditLog]
        (mt/with-temporary-setting-values [deprecated-agent-api-enabled?         true
                                           http-request-identity-allowed-origins ["https://crm.acme.com"]]
          (let [email    "http-identity-replay@metabase.com"
                _        (is (sso.test-setup/successful-login? (auth-sso 302 (login-jwt email)))
                             "a normal login JWT logs in at /auth/sso")
                user     (select-keys (t2/select-one :model/User :email email) [:id :email :first_name :last_name])
                identity (http-request/sign-identity {:user       (assoc user :groups ["All Users"])
                                                      :method     :post
                                                      :url        "https://crm.acme.com/deals"
                                                      :app        "sales-app"
                                                      :action     "dPCALbW7ub8tq-aDkqBEh"
                                                      :request-id (str (random-uuid))})]
            (testing "/auth/sso"
              (let [response (auth-sso 401 identity)]
                (is (not (sso.test-setup/successful-login? response)))
                (is (re-find #"identity" (str (:body response))))))
            (testing "agent API stateless JWT authentication"
              (is (= {:error "invalid_jwt" :message "Invalid or expired JWT token."}
                     (:body (agent-api 401 identity))))
              (is (= {:message "pong"} (:body (agent-api 200 (login-jwt email))))))
            (testing "OAuth JWT bearer grant, which answers a refused assertion with 400 invalid_grant (RFC 6749 5.2)"
              (is (= {:error "invalid_grant" :error_description "The JWT could not be verified."}
                     (:body (jwt-bearer-grant 400 identity))))
              (is (not (t2/exists? :model/OAuthAccessToken :user_id (:id user))))
              (is (=? {:access_token string?} (:body (jwt-bearer-grant 200 (login-jwt email))))))))))))

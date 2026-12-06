(ns ^:synchronized metabase-enterprise.sso.providers.jwt-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.http-request.core :as http-request]
   [metabase-enterprise.sso.test-setup :as sso.test-setup :refer [jwt-assertion jwt-bearer-grant]]
   [metabase.oauth-server.test-util :as oauth-server.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.http-client :as client]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :test-users))

(use-fixtures :each oauth-server.tu/fresh-token-throttlers-fixture!)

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

(deftest replay-refused-on-all-paths-test
  (testing "an identity header replayed at JWT login is refused on every path that verifies JWTs with the secret"
    (sso.test-setup/with-jwt-default-setup!
      (mt/with-model-cleanup [:model/OAuthAccessToken :model/AuditLog]
        ;; the allowed origins read as none without the data apps feature
        (mt/with-additional-premium-features #{:data-apps}
          (mt/with-temporary-setting-values [deprecated-agent-api-enabled?         true
                                             http-request-identity-allowed-origins ["https://crm.acme.com"]]
            (let [email    "http-identity-replay@metabase.com"
                  _        (is (sso.test-setup/successful-login? (auth-sso 302 (jwt-assertion {:email email})))
                               "a normal login JWT logs in at /auth/sso")
                  user     (select-keys (t2/select-one :model/User :email email) [:id :email :first_name :last_name])
                  identity (:token (http-request/sign-identity {:user       (assoc user :groups ["All Users"])
                                                                :method     :post
                                                                :url        "https://crm.acme.com/deals"
                                                                :app        "sales-app"
                                                                :action     "dPCALbW7ub8tq-aDkqBEh"
                                                                :request-id (str (random-uuid))}))]
              (testing "/auth/sso"
                (let [response (auth-sso 401 identity)]
                  (is (not (sso.test-setup/successful-login? response)))
                  (is (re-find #"identity" (str (:body response))))))
              (testing "agent API stateless JWT authentication"
                (is (= {:error "invalid_jwt" :message "Invalid or expired JWT token."}
                       (:body (agent-api 401 identity))))
                (is (= {:message "pong"} (:body (agent-api 200 (jwt-assertion {:email email}))))))
              (testing "OAuth JWT bearer grant, which answers a refused assertion with 400 invalid_grant (RFC 6749 5.2)"
                (is (= {:error "invalid_grant" :error_description "The JWT could not be verified."}
                       (:body (jwt-bearer-grant 400 {:assertion identity}))))
                (is (not (t2/exists? :model/OAuthAccessToken :user_id (:id user))))
                (is (=? {:access_token string?}
                        (:body (jwt-bearer-grant 200 {:assertion (jwt-assertion {:email email})}))))))))))))

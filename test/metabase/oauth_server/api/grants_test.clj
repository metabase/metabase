(ns ^:synchronized metabase.oauth-server.api.grants-test
  (:require
   [clojure.test :refer [deftest is testing use-fixtures]]
   [metabase.api-keys.core :as-alias api-keys]
   [metabase.api-keys.models.api-key :as api-key]
   [metabase.events.test-util :as events.tu]
   [metabase.oauth-server.core :as oauth-server]
   [metabase.oauth-server.db :as oauth-server.db]
   [metabase.oauth-server.grants :as grants]
   [metabase.oauth-server.schema :as oauth-server.schema]
   [metabase.oauth-server.test-util :as oauth-server.tu]
   [metabase.test :as mt]
   [metabase.test.http-client :as client]
   [metabase.util :as u]
   [metabase.util.secret :as u.secret]
   [oidc-provider.util :as oidc-util]
   [toucan2.core :as t2])
  (:import
   (java.time OffsetDateTime)))

(set! *warn-on-reflection* true)

(use-fixtures :each (fn [thunk]
                      (oauth-server/reset-provider!)
                      (oauth-server.tu/reset-token-throttlers!)
                      (try
                        (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
                          (t2/with-transaction [_conn nil {:rollback-only true}]
                            (thunk)))
                        (finally
                          (oauth-server.tu/reset-token-throttlers!)
                          (oauth-server/reset-provider!)))))

(defn- grant!
  "Approve `client` as `user` for `mb:full` and return the token response."
  [user client]
  (oauth-server.tu/grant! user client [oauth-server/full-access-scope]))

(defn- grants [user]
  (mt/user-http-request user :get 200 "oauth/grants"))

(defn- revoke! [user client-id]
  (mt/user-http-request user :delete 200 (str "oauth/grants/" client-id)))

(defn- bearer-call
  [method expected-status path access-token]
  (client/client method expected-status path
                 {:request-options {:headers {"authorization" (str "Bearer " access-token)}}}))

(deftest lists-only-own-grants-test
  (let [heron (oauth-server.tu/create-client!)
        egret (oauth-server.tu/create-client! :client_name "Egret MCP")]
    (grant! :rasta heron)
    (grant! :crowberto egret)
    (testing "a user sees the client they approved, described as the consent page describes it"
      (is (=? [{:client_id      (:client_id heron)
                :client_name    "Heron CLI"
                :redirects_to   {:local_app false, :web_hosts ["example.com"]}
                :scopes         [{:scope       oauth-server/full-access-scope
                                  :description "Full access to Metabase as your user account"
                                  :full_access true}]
                :connected_at   some?}]
              (grants :rasta))))
    (testing "and not the clients another user approved"
      (is (= [(:client_id egret)] (map :client_id (grants :crowberto)))))))

(deftest most-recently-connected-first-test
  (let [approved   (oauth-server.tu/create-client!)
        unapproved (oauth-server.tu/create-client!)]
    (grant! :rasta approved)
    (oauth-server.tu/insert-token! :model/OAuthRefreshToken (mt/user->id :rasta) (:client_id unapproved)
                                   {:expiry nil, :created_at (.plusHours (OffsetDateTime/now) 1)})
    (is (= [(:client_id unapproved) (:client_id approved)]
           (map :client_id (grants :rasta))))))

(deftest revoke-ends-access-and-refresh-test
  (let [client                                (oauth-server.tu/create-client!)
        other                                 (oauth-server.tu/create-client! :client_name "Egret MCP")
        {:keys [access_token refresh_token]}  (grant! :rasta client)
        other-tokens                          (grant! :rasta other)
        code                                  (oauth-server.tu/authorization-code! :rasta client
                                                                                   [oauth-server/full-access-scope])]
    (oauth-server.tu/current-user-with-bearer access_token)
    (is (= {:revoked 1} (revoke! :rasta (:client_id client))))
    (testing "the access token no longer authenticates"
      (oauth-server.tu/current-user-with-bearer access_token :expected-status 401))
    (testing "the refresh token can no longer mint a token"
      (is (=? {:error "invalid_grant"}
              (oauth-server.tu/refresh! client refresh_token :expected-status 400))))
    (testing "the pending authorization code is gone"
      (is (not (t2/exists? :model/OAuthAuthorizationCode :code (oidc-util/hash-token code)))))
    (testing "the user's grant to another client is untouched"
      (oauth-server.tu/current-user-with-bearer (:access_token other-tokens))
      (is (string? (:access_token (oauth-server.tu/refresh! other (:refresh_token other-tokens)))))
      (is (= [(:client_id other)] (map :client_id (grants :rasta)))))))

(defn- write-tokens!
  "Write an access and a refresh token for `user` and `client`, as a refresh or code exchange that read its token or
  code before a revoke writes them after it, and return them as a token response."
  [user client]
  (let [user-id   (mt/user->id user)
        client-id (:client_id client)
        expiry    (u/wallclock-ms-in 3600000)]
    {:access_token  (:token (oauth-server.tu/insert-token! :model/OAuthAccessToken user-id client-id {:expiry expiry}))
     :refresh_token (:token (oauth-server.tu/insert-token! :model/OAuthRefreshToken user-id client-id {:expiry expiry}))}))

(defn- refused! [client {:keys [access_token refresh_token]}]
  (oauth-server.tu/current-user-with-bearer access_token :expected-status 401)
  (is (=? {:error "invalid_grant"}
          (oauth-server.tu/refresh! client refresh_token :expected-status 400))))

(defn- accepted!
  "Check that `tokens` work, and return the ones their refresh gave."
  [client {:keys [access_token refresh_token]}]
  (oauth-server.tu/current-user-with-bearer access_token)
  (u/prog1 (oauth-server.tu/refresh! client refresh_token)
    (is (string? (:access_token <>)))))

(deftest tokens-written-after-a-revoke-are-refused-test
  (let [client (oauth-server.tu/create-client!)
        other  (oauth-server.tu/create-client! :client_name "Egret MCP")]
    (grant! :rasta client)
    (grant! :rasta other)
    (is (= {:revoked 1} (revoke! :rasta (:client_id client))))
    (let [late (write-tokens! :rasta client)]
      (testing "a token written after the revoke works neither as a bearer token nor for a refresh"
        (refused! client late))
      (testing "the grant stays out of the list"
        (is (= [(:client_id other)] (map :client_id (grants :rasta)))))
      (testing "the same tokens of a grant the user did not revoke work"
        (accepted! other (write-tokens! :rasta other))))))

(deftest revoked-client-is-not-listed-test
  (testing "a client an admin revoked stays out of the list, also when a token was written after the revoke"
    (let [client (oauth-server.tu/create-client!)
          other  (oauth-server.tu/create-client! :client_name "Egret MCP")]
      (grant! :rasta client)
      (grant! :rasta other)
      (oauth-server/revoke-clients! [(:client_id client)] (mt/user->id :crowberto))
      (write-tokens! :rasta client)
      (is (= [(:client_id other)] (map :client_id (grants :rasta)))))))

(deftest revoking-an-approval-with-no-tokens-yet-test
  (testing "A revoke between a first code exchange's consuming its code and writing its tokens finds neither, and still
           refuses the tokens"
    (let [client (oauth-server.tu/create-client!)]
      (grants/approve-grant! (mt/user->id :rasta) (:client_id client))
      (is (= {:revoked 1} (revoke! :rasta (:client_id client))))
      (refused! client (write-tokens! :rasta client)))))

(deftest approving-again-starts-a-new-grant-test
  (let [client (oauth-server.tu/create-client!)]
    (grant! :rasta client)
    (revoke! :rasta (:client_id client))
    (let [late      (write-tokens! :rasta client)
          refreshed (accepted! client (grant! :rasta client))]
      (testing "a new consent and code exchange give tokens that work"
        (is (= [(:client_id client)] (map :client_id (grants :rasta)))))
      (testing "the tokens written while the grant was revoked stay dead"
        (refused! client late)
        (is (not (t2/exists? :model/OAuthAccessToken :token (oidc-util/hash-token (:access_token late))
                             :revoked_at nil))))
      (testing "it can be revoked again"
        (is (= {:revoked 1} (revoke! :rasta (:client_id client))))
        (refused! client refreshed)))))

(deftest approving-a-granted-client-keeps-its-other-tokens-test
  (testing "A second consent to a client the user has not revoked, as from another device, leaves the first one's tokens
           working"
    (let [client (oauth-server.tu/create-client!)
          laptop (grant! :rasta client)
          phone  (grant! :rasta client)]
      (accepted! client laptop)
      (accepted! client phone))))

(deftest a-revoked-grant-revokes-nothing-more-test
  (let [client (oauth-server.tu/create-client!)]
    (grant! :rasta client)
    (revoke! :rasta (:client_id client))
    (let [{:keys [access_token]} (write-tokens! :rasta client)]
      (is (= {:revoked 0} (revoke! :rasta (:client_id client))))
      (testing "but still revokes the tokens written after the first revoke"
        (is (some? (t2/select-one-fn :revoked_at :model/OAuthAccessToken
                                     :token (oidc-util/hash-token access_token)))))
      (is (= 1 (t2/count :model/OAuthClientEvent :oauth_client_id (:id client) :event_type "grant_revoked"))))))

(deftest cannot-revoke-another-users-grant-test
  (let [client                               (oauth-server.tu/create-client!)
        {:keys [access_token refresh_token]} (grant! :crowberto client)]
    (is (= {:revoked 0} (revoke! :rasta (:client_id client))))
    (testing "the owner's tokens still work"
      (oauth-server.tu/current-user-with-bearer access_token)
      (is (string? (:access_token (oauth-server.tu/refresh! client refresh_token)))))
    (testing "no revocation was recorded"
      (is (not (t2/exists? :model/OAuthClientEvent :oauth_client_id (:id client) :event_type "grant_revoked"))))))

(deftest revoke-leaves-other-users-of-the-client-alone-test
  (let [client (oauth-server.tu/create-client!)
        _      (grant! :rasta client)
        tokens (grant! :crowberto client)
        code   (oauth-server.tu/authorization-code! :crowberto client [oauth-server/full-access-scope])]
    (is (= {:revoked 1} (revoke! :rasta (:client_id client))))
    (is (t2/exists? :model/OAuthAuthorizationCode :code (oidc-util/hash-token code)))
    (accepted! client tokens)
    (is (= [(:client_id client)] (map :client_id (grants :crowberto))))))

(deftest revoke-is-idempotent-test
  (let [client (oauth-server.tu/create-client!)]
    (grant! :rasta client)
    (is (= {:revoked 1} (revoke! :rasta (:client_id client))))
    (is (= {:revoked 0} (revoke! :rasta (:client_id client))))
    (is (= {:revoked 0} (revoke! :rasta (str (random-uuid))))
        "an unknown client revokes nothing")
    (is (= 1 (t2/count :model/OAuthClientEvent :oauth_client_id (:id client) :event_type "grant_revoked")))))

(defn- connect!
  "Give `user` grants to `n` new clients, each approved and holding an access and a refresh token."
  [user n]
  (let [user-id (mt/user->id user)]
    (dotimes [_ n]
      (let [{:keys [client_id]} (oauth-server.tu/create-client!)]
        (grants/approve-grant! user-id client_id)
        (doseq [model [:model/OAuthAccessToken :model/OAuthRefreshToken]]
          (oauth-server.tu/insert-token! model user-id client_id {:expiry (u/wallclock-ms-in 3600000)}))))))

(deftest list-statement-count-does-not-grow-with-grants-test
  (doseq [user [:rasta :crowberto]]
    (testing user
      (let [counted #(events.tu/statement-count! (fn [] (grants user)))]
        (connect! user 2)
        (counted)
        (let [at-2 (counted)]
          (connect! user 4)
          (is (= 6 (count (grants user))))
          (is (= at-2 (counted))))))))

(deftest expired-and-revoked-tokens-are-not-listed-test
  (let [expired  (oauth-server.tu/create-client!)
        revoked  (oauth-server.tu/create-client!)
        lasting  (oauth-server.tu/create-client!)
        rasta-id (mt/user->id :rasta)
        token-id (:id (oauth-server.tu/insert-token! :model/OAuthRefreshToken rasta-id (:client_id lasting) {:expiry nil}))]
    (oauth-server.tu/insert-token! :model/OAuthAccessToken rasta-id (:client_id expired) {:expiry (u/wallclock-ms-in -1000)})
    (oauth-server.tu/insert-token! :model/OAuthRefreshToken rasta-id (:client_id revoked) {:revoked_at (OffsetDateTime/now)})
    (testing "only the client with a live token is listed"
      (is (= [(:client_id lasting)] (map :client_id (grants :rasta)))))
    (testing "it was connected when its token was issued, as it was never approved"
      (is (= (t2/select-one-fn :created_at :model/OAuthRefreshToken :id token-id)
             (:connected_at (first (grants/grants-for-user (mt/user->id :rasta)))))))
    (testing "a revoke still revokes an expired token"
      (is (= {:revoked 1} (revoke! :rasta (:client_id expired))))
      (is (not (t2/exists? :model/OAuthAccessToken :client_id (:client_id expired) :revoked_at nil))))))

(deftest jwt-bearer-client-is-not-a-grant-test
  (let [client-id oauth-server.schema/jwt-bearer-client-id
        token-id  (:id (oauth-server.tu/insert-token! :model/OAuthAccessToken (mt/user->id :rasta) client-id
                                                      {:scope ["agent:content:read"], :expiry (u/wallclock-ms-in 3600000)}))]
    (is (t2/exists? :model/OAuthClient :client_id client-id)
        "the built-in client exists, so only the exclusion keeps its tokens out")
    (is (empty? (grants :rasta)))
    (is (= {:revoked 0} (revoke! :rasta client-id)))
    (testing "spelled in another case, which an app DB that compares ids case-insensitively matches"
      (let [oauth-client (mt/original-fn #'oauth-server.db/oauth-client)]
        (mt/with-dynamic-fn-redefs [oauth-server.db/oauth-client (comp oauth-client u/lower-case-en)]
          (is (= {:revoked 0} (revoke! :rasta (u/upper-case-en client-id)))))))
    (is (nil? (t2/select-one-fn :revoked_at :model/OAuthAccessToken :id token-id)))))

(deftest bearer-tokens-cannot-list-or-revoke-test
  (let [client                 (oauth-server.tu/create-client!)
        {:keys [access_token]} (grant! :rasta client)
        mcp-token              (:token (oauth-server.tu/insert-token! :model/OAuthAccessToken (mt/user->id :rasta)
                                                                      (:client_id client)
                                                                      {:scope  ["agent:content:read"]
                                                                       :expiry (u/wallclock-ms-in 3600000)}))]
    (doseq [[label token] {"an mb:full token" access_token, "an MCP-scoped token" mcp-token}]
      (testing label
        (bearer-call :get 403 "oauth/grants" token)
        (bearer-call :delete 403 (str "oauth/grants/" (:client_id client)) token)))
    (testing "the grant is untouched"
      (oauth-server.tu/current-user-with-bearer access_token))))

(deftest api-keys-cannot-list-or-revoke-test
  (let [client  (oauth-server.tu/create-client!)
        key     (api-key/generate-key)
        headers {:request-options {:headers {"x-api-key" (u.secret/expose key)}}}]
    (grant! :rasta client)
    (mt/with-temp [:model/ApiKey _ {::api-keys/unhashed-key key
                                    :name                   "Heron key"
                                    :user_id                (mt/user->id :rasta)
                                    :creator_id             (mt/user->id :crowberto)
                                    :updated_by_id          (mt/user->id :crowberto)}]
      (client/client :get 200 "user/current" headers)
      (client/client :get 403 "oauth/grants" headers)
      (client/client :delete 403 (str "oauth/grants/" (:client_id client)) headers))
    (testing "the grant is untouched"
      (is (= [(:client_id client)] (map :client_id (grants :rasta)))))))

(deftest revocation-is-in-the-admin-log-test
  (mt/with-premium-features #{:audit-app}
    (let [client (oauth-server.tu/create-client!)]
      (grant! :rasta client)
      (revoke! :rasta (:client_id client))
      (is (=? {:total 1
               :data  [{:event_type "grant_revoked"
                        :client_id  (:client_id client)
                        :user_id    (mt/user->id :rasta)}]}
              (mt/user-http-request :crowberto :get 200 "oauth/authorizations"
                                    :client-id (:client_id client) :event-type "grant_revoked")))
      (testing "and in the audit log"
        (is (=? {:user_id (mt/user->id :rasta), :details {:client-id (:client_id client)}}
                (mt/latest-audit-log-entry :oauth-grant-revoked)))))))

(deftest revocation-names-the-client-as-stored-test
  (testing "The audit log names the client id as stored, not as the request spelled it, which an app DB that compares
           ids case-insensitively matches"
    (mt/with-premium-features #{:audit-app}
      (let [client       (oauth-server.tu/create-client!)
            oauth-client (mt/original-fn #'oauth-server.db/oauth-client)]
        (grant! :rasta client)
        (mt/with-dynamic-fn-redefs [oauth-server.db/oauth-client (comp oauth-client u/lower-case-en)]
          (is (= {:revoked 1} (revoke! :rasta (u/upper-case-en (:client_id client))))))
        (is (=? {:details {:client-id (:client_id client)}}
                (mt/latest-audit-log-entry :oauth-grant-revoked)))))))

(deftest client-name-is-shown-in-its-stored-order-test
  (let [overridden (oauth-server.tu/create-client! :client_name "Notes \u202E ppA")
        blank      (oauth-server.tu/create-client! :client_name "   ")]
    (grant! :rasta overridden)
    (grant! :rasta blank)
    (is (= #{"Notes  ppA" nil} (set (map :client_name (grants :rasta)))))))

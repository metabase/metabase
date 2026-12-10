(ns metabase.oauth-server.revoke-test
  (:require
   [clojure.test :refer [deftest is testing use-fixtures]]
   [metabase.events.test-util :as events.tu]
   [metabase.initialization-status.core :as init-status]
   [metabase.oauth-server.core :as oauth-server]
   [metabase.oauth-server.db :as oauth-server.db]
   [metabase.oauth-server.models.oauth-access-token :as oauth-access-token]
   [metabase.oauth-server.models.oauth-client :as oauth-client]
   [metabase.oauth-server.models.oauth-client-event :as oauth-client-event]
   [metabase.oauth-server.models.oauth-refresh-token :as oauth-refresh-token]
   [metabase.oauth-server.test-util :as oauth-server.tu]
   [metabase.test :as mt]
   [metabase.test.http-client :as client]
   [oidc-provider.store :as oidc.store]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

;; The bearer path is gated on initialization, and the isolated test runner never boots the web server.
(init-status/set-complete!)

(use-fixtures :each (fn [thunk]
                      (oauth-server/reset-provider!)
                      (thunk)
                      (oauth-server/reset-provider!)))

(def ^:private full-access
  ["mb:full"])

(defmacro ^:private with-registration-enabled
  [& body]
  `(mt/with-temporary-setting-values [site-url                                  "http://localhost:3000"
                                      oauth-server-dynamic-registration-enabled true]
     (mt/with-model-cleanup [:model/OAuthClient :model/OAuthClientEvent :model/OAuthAccessToken
                             :model/OAuthRefreshToken :model/OAuthAuthorizationCode]
       ~@body)))

(defn- revoke!
  [& client-ids]
  (oauth-server/revoke-clients! (vec client-ids) (mt/user->id :crowberto)))

(defn- authorization-events
  [client-id & {:as params}]
  (apply mt/user-http-request :crowberto :get 200 "oauth/authorizations"
         (mapcat identity (merge {:client-id client-id} params))))

(deftest revoked-client-bearer-stops-authenticating-test
  (testing "a bearer token issued to a revoked client no longer authenticates a request"
    (with-registration-enabled
      (let [client (oauth-server.tu/register-client! full-access)
            tokens (oauth-server.tu/grant! :rasta client full-access)]
        (testing "before the revoke the bearer acts as the consenting user"
          (is (= (mt/user->id :rasta)
                 (:id (oauth-server.tu/current-user-with-bearer (:access_token tokens))))))
        (revoke! (:client_id client))
        (testing "afterwards it is refused"
          (oauth-server.tu/current-user-with-bearer (:access_token tokens) :expected-status 401))))))

(deftest revoked-client-cannot-obtain-consent-test
  (testing "a revoked client can no longer put a consent page in front of a user"
    (with-registration-enabled
      (let [client (oauth-server.tu/register-client! full-access)]
        (testing "before the revoke the consent page is served"
          (is (= 200 (:status (oauth-server.tu/consent-page :rasta (:client_id client) full-access)))))
        (revoke! (:client_id client))
        (testing "afterwards the client is unknown to the authorization server"
          (let [response (oauth-server.tu/consent-page :rasta (:client_id client) full-access)]
            (is (= 400 (:status response)))
            (is (= "invalid_request" (:error (:body response))))))))))

(deftest revoked-client-cannot-refresh-test
  (testing "a revoked client cannot trade its refresh token for a new bearer"
    (with-registration-enabled
      (let [client    (oauth-server.tu/register-client! full-access)
            refreshed (oauth-server.tu/refresh! client (:refresh_token (oauth-server.tu/grant! :rasta client
                                                                                               full-access)))]
        (testing "before the revoke the refresh token mints a new bearer and a new refresh token"
          (is (string? (:access_token refreshed)))
          (is (string? (:refresh_token refreshed))))
        (revoke! (:client_id client))
        (testing "afterwards the token endpoint refuses the live refresh token"
          (is (= "invalid_client"
                 (:error (oauth-server.tu/refresh! client (:refresh_token refreshed)
                                                   :expected-status 401)))))))))

(deftest revoked-client-cannot-read-its-registration-test
  (testing "a revoked client cannot read its own registration back (RFC 7592)"
    (with-registration-enabled
      (let [client (oauth-server.tu/register-client! full-access)]
        (testing "before the revoke the registration access token reads it"
          (is (= (:client_id client) (:client_id (oauth-server.tu/read-registration client)))))
        (revoke! (:client_id client))
        (testing "afterwards it is refused"
          (oauth-server.tu/read-registration client :expected-status 401))))))

(defn- revoke-token!
  "POST `token` to the RFC 7009 revocation endpoint with `client`'s credentials, and return the response body."
  [client token & {:keys [expected-status] :or {expected-status 200}}]
  (binding [client/*url-prefix* ""]
    (client/client :post expected-status "oauth/revoke"
                   {:request-options
                    {:headers {"content-type"  "application/x-www-form-urlencoded"
                               "authorization" (oauth-server.tu/basic-auth (:client_id client)
                                                                           (:client_secret client))}}}
                   {:token token})))

(deftest revoked-client-gets-invalid-client-from-token-revocation-test
  (testing "a revoked client that calls the RFC 7009 revocation endpoint gets the OAuth `invalid_client` error"
    (with-registration-enabled
      (let [client (oauth-server.tu/register-client! full-access)
            tokens (oauth-server.tu/grant! :rasta client full-access)]
        (testing "before the revoke the client revokes its own access token"
          (revoke-token! client (:access_token tokens)))
        (revoke! (:client_id client))
        (testing "afterwards its credentials are refused with 401 and an OAuth error body"
          (is (=? {:error "invalid_client"}
                  (revoke-token! client (:refresh_token tokens) :expected-status 401))))))))

(defn- mint-access-token!
  [user-id client-id]
  (let [token (str (random-uuid))]
    (oidc.store/save-access-token (:token-store (oauth-server/get-provider))
                                  token (str user-id) client-id full-access
                                  (+ (inst-ms (java.util.Date.)) 3600000) nil)
    token))

(deftest revoked-client-fails-closed-on-an-unstamped-token-test
  (testing "a bearer token on a revoked client is refused even when nothing ever stamped the token row itself —
            the resolver fails closed on the client, as it already does for a client that is gone"
    (with-registration-enabled
      (let [client  (oauth-server.tu/register-client! full-access)
            user-id (mt/user->id :rasta)]
        (testing "a token minted this way on an active client does authenticate"
          (is (= user-id (:id (oauth-server.tu/current-user-with-bearer
                               (mint-access-token! user-id (:client_id client)))))))
        (revoke! (:client_id client))
        (testing "the same token, minted after the revoke so the stamp never touched it, is refused"
          (oauth-server.tu/current-user-with-bearer (mint-access-token! user-id (:client_id client))
                                                    :expected-status 401))))))

(deftest revoke-is-recorded-in-the-client-event-history-test
  (testing "a revoke joins the client's own event history, stamped with the admin who did it"
    (with-registration-enabled
      (let [client (oauth-server.tu/register-client! full-access)]
        (oauth-server.tu/grant! :rasta client full-access)
        (revoke! (:client_id client))
        (let [events (:data (authorization-events (:client_id client)))]
          (testing "newest first, alongside the registration and the user's approval"
            (is (= ["revoked" "approved" "registered"] (mapv :event_type events))))
          (testing "carrying the revoking admin rather than the consenting user"
            (is (=? {:event_type "revoked"
                     :user_id    (mt/user->id :crowberto)
                     :user_email "crowberto@metabase.com"}
                    (first events)))))
        (testing "`event-type=revoked` narrows the timeline to it"
          (let [response (authorization-events (:client_id client) :event-type "revoked")]
            (is (= 1 (:total response)))
            (is (= ["revoked"] (mapv :event_type (:data response))))))))))

(deftest revoke-is-all-or-nothing-test
  (testing "a revoke is one transaction: when stamping the tokens fails, no client is left stamped and the grant
            it would have ended still works"
    (with-registration-enabled
      (let [client (oauth-server.tu/register-client! full-access)
            tokens (oauth-server.tu/grant! :rasta client full-access)]
        (mt/with-dynamic-fn-redefs [oauth-server.db/revoke-access-tokens-for-clients!
                                    (fn [& _] (throw (ex-info "token update failed" {})))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"token update failed"
                                (revoke! (:client_id client)))))
        (testing "the bearer still authenticates"
          (is (= (mt/user->id :rasta)
                 (:id (oauth-server.tu/current-user-with-bearer (:access_token tokens))))))
        (testing "the client can still obtain consent, so its row was not stamped"
          (is (= 200 (:status (oauth-server.tu/consent-page :rasta (:client_id client) full-access)))))
        (testing "and nothing was written to its event history"
          (is (= [] (:data (authorization-events (:client_id client) :event-type "revoked")))))))))

(deftest revoke-leaves-other-grants-alone-test
  (testing "revoking one client ends that client's grants and nothing else"
    (with-registration-enabled
      (let [revoked       (oauth-server.tu/register-client! full-access)
            kept          (oauth-server.tu/register-client! full-access :client_name "Kept Client")
            revoked-token (oauth-server.tu/grant! :rasta revoked full-access)
            kept-token    (oauth-server.tu/grant! :rasta kept full-access)]
        (revoke! (:client_id revoked))
        (testing "the revoked client's bearer is refused"
          (oauth-server.tu/current-user-with-bearer (:access_token revoked-token) :expected-status 401))
        (testing "the same user's bearer on another client still works"
          (is (= (mt/user->id :rasta)
                 (:id (oauth-server.tu/current-user-with-bearer (:access_token kept-token))))))
        (testing "and their own session is untouched"
          (is (= (mt/user->id :rasta) (:id (mt/user-http-request :rasta :get 200 "user/current")))))))))

(deftest revoking-a-revoked-client-adds-no-second-event-test
  (testing "a repeat revoke matches nothing, so the first revocation's record stands alone"
    (with-registration-enabled
      (let [client (oauth-server.tu/register-client! full-access)]
        (oauth-server.tu/grant! :rasta client full-access)
        (is (= 1 (:revoked (revoke! (:client_id client)))))
        (is (= 0 (:revoked (revoke! (:client_id client)))))
        (is (= 1 (:total (authorization-events (:client_id client) :event-type "revoked"))))))))

(deftest revoke-records-events-in-partitions-test
  (testing "the `revoked` events of a revoke are inserted in partitions, so no statement binds a value per client"
    (with-registration-enabled
      (let [clients (vec (repeatedly 5 #(:client_id (oauth-server.tu/register-client! full-access))))
            batches (atom [])
            insert! t2/insert!]
        (mt/with-partition-size 2
          (with-redefs [t2/insert! (fn [model & args]
                                     (when (= :model/OAuthClientEvent model)
                                       (let [rows (first args)]
                                         (swap! batches conj (if (map? rows) 1 (count rows)))))
                                     (apply insert! model args))]
            (is (= 5 (:revoked (apply revoke! clients))))))
        (is (= [2 2 1] @batches))
        (is (= 5 (count (filter #(= 1 (:total (authorization-events % :event-type "revoked"))) clients))))))))

(deftest overlapping-revokes-of-one-client-record-one-revocation-test
  (testing "when a second revoke reads the client before the first commits, only the first records the revocation"
    (with-registration-enabled
      (let [client      (oauth-server.tu/register-client! full-access)
            client-id   (:client_id client)
            first-admin (mt/user->id :crowberto)
            first-held? (atom false)
            stamped     (promise)
            second-read (promise)
            orig-active (mt/original-fn #'oauth-server.db/active-clients)
            orig-revoke (mt/original-fn #'oauth-server.db/revoke-access-tokens-for-clients!)]
        (oauth-server.tu/grant! :rasta client full-access)
        (mt/with-dynamic-fn-redefs [oauth-server.db/revoke-access-tokens-for-clients!
                                    (fn [ids]
                                      (when (compare-and-set! first-held? false true)
                                        (deliver stamped true)
                                        (deref second-read 10000 nil))
                                      (orig-revoke ids))
                                    oauth-server.db/active-clients
                                    (fn [ids]
                                      (let [clients (orig-active ids)]
                                        (when (realized? stamped)
                                          (deliver second-read clients))
                                        clients))]
          (let [first-call  (future (oauth-server/revoke-clients! [client-id] first-admin))
                _           (deref stamped 10000 nil)
                second-call (future (oauth-server/revoke-clients! [client-id] (mt/user->id :lucky)))
                first-res   (deref first-call 20000 ::timeout)
                second-res  (deref second-call 20000 ::timeout)]
            (testing "premise: the second call read the client as active while the first held its stamp"
              (is (= [client-id] (map :client_id (deref second-read 0 nil)))))
            (testing "the first call revokes the client"
              (is (=? {:revoked 1, :clients [{:client-id client-id}]} first-res)))
            (testing "the second call revokes nothing and reports nothing"
              (is (= {:revoked 0, :tokens-revoked 0, :user-ids [], :clients []} second-res)))))
        (testing "the client row carries the first admin"
          (is (= first-admin (:revoked_by_user_id (oauth-server.db/oauth-client client-id)))))
        (testing "the client's history has one revocation, by the first admin"
          (is (=? {:total 1, :data [{:user_id first-admin}]}
                  (authorization-events client-id :event-type "revoked"))))))))

(defn- insert-clients-with-grants!
  "Insert `n` dynamic clients, each with an access token, a refresh token and an authorization code of `:rasta`.
  Returns their client ids."
  [n]
  (let [user-id (mt/user->id :rasta)
        expiry  (+ (inst-ms (java.util.Date.)) 3600000)]
    (vec (for [_ (range n)]
           (let [client-id (str (random-uuid))
                 token     {:client_id client-id, :user_id user-id, :scope ["mb:full"], :expiry expiry}]
             (t2/insert! :model/OAuthClient {:client_id         client-id
                                             :client_name       "Counted"
                                             :redirect_uris     ["https://example.com/callback"]
                                             :grant_types       ["authorization_code" "refresh_token"]
                                             :response_types    ["code"]
                                             :scopes            ["mb:full"]
                                             :application_type  "web"
                                             :registration_type "dynamic"})
             (t2/insert! :model/OAuthAccessToken (assoc token :token (str (random-uuid))))
             (t2/insert! :model/OAuthRefreshToken (assoc token :token (str (random-uuid))))
             (t2/insert! :model/OAuthAuthorizationCode {:code         (str (random-uuid))
                                                        :user_id      user-id
                                                        :client_id    client-id
                                                        :redirect_uri "https://example.com/callback"
                                                        :scope        ["mb:full"]
                                                        :nonce        nil
                                                        :expiry       expiry})
             client-id)))))

(defmacro ^:private with-grant-cleanup [& body]
  `(mt/with-model-cleanup [:model/OAuthClient :model/OAuthClientEvent :model/OAuthAccessToken
                           :model/OAuthRefreshToken :model/OAuthAuthorizationCode]
     ~@body))

(deftest revoke-statement-counts-do-not-grow-with-clients-test
  (with-grant-cleanup
    (let [actor (mt/user->id :crowberto)]
      (doseq [[desc write!] [["revoke-clients!" #(oauth-server/revoke-clients! % actor)]
                             ["revoke-oauth-clients!" #(oauth-client/revoke-oauth-clients! % actor)]
                             ["revoke-oauth-access-tokens-for-clients!"
                              oauth-access-token/revoke-oauth-access-tokens-for-clients!]
                             ["revoke-oauth-refresh-tokens-for-clients!"
                              oauth-refresh-token/revoke-oauth-refresh-tokens-for-clients!]]]
        (testing desc
          (let [counted (fn [n]
                          (let [ids (insert-clients-with-grants! n)]
                            (events.tu/statement-count! #(write! ids))))]
            (counted 1)
            (is (= (counted 2) (counted 6))))))
      (testing "record-revocations!"
        (let [counted (fn [n]
                        (let [pks (t2/select-pks-vec :model/OAuthClient
                                                     :client_id [:in (insert-clients-with-grants! n)])]
                          (events.tu/statement-count! #(oauth-client-event/record-revocations! pks actor))))]
          (counted 1)
          (is (= (counted 2) (counted 6))))))))

(defn- revocation-shape
  "`revocation` without the generated ids, so that two revokes of equal sets of clients compare equal."
  [revocation]
  (-> revocation
      (update :clients #(sort (map (juxt :tokens-revoked :user-ids) %)))))

(deftest revoke-db-functions-partition-test
  (testing "the revoke's db functions give the same answer when their lists are split into partitions of 2"
    (with-grant-cleanup
      (let [actor (mt/user->id :crowberto)
            ids   (insert-clients-with-grants! 5)
            reads (fn []
                    {:active      (set (oauth-server.db/active-clients ids))
                     :access      (frequencies (oauth-server.db/access-token-holders ids))
                     :refresh     (frequencies (oauth-server.db/refresh-token-holders ids))
                     :codes       (set (oauth-server.db/authorization-code-ids-of-clients ids))
                     :revoked-by  (set (oauth-server.db/clients-revoked-by ids actor))})]
        (oauth-client/revoke-oauth-clients! (subvec ids 0 3) actor)
        (is (= 3 (count (:revoked-by (reads)))) "premise: some clients are revoked and some are not")
        (is (= (reads) (mt/with-partition-size 2 (reads)))))
      (let [revoke (fn [] (revocation-shape (oauth-server/revoke-clients! (insert-clients-with-grants! 5)
                                                                          (mt/user->id :crowberto))))]
        (is (= (revoke) (mt/with-partition-size 2 (revoke))))))))

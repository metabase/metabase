(ns metabase.auth-identity.provider-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.auth-identity.core :as auth-identity]
   [metabase.auth-identity.provider :as provider]
   [metabase.auth-identity.validation :as validation]
   [metabase.test :as mt]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

;; Set up test providers for testing the hierarchy
(auth-identity/derive! :provider/test-password ::provider/provider)
(auth-identity/derive! :provider/test-ldap ::provider/provider)
(auth-identity/derive! :provider/test-ldap ::provider/create-user-if-not-exists)

(deftest ^:parallel provider-hierarchy-test
  (testing "Provider hierarchy works correctly"
    (testing "Providers can derive from ::provider/provider"
      (is (auth-identity/isa? :provider/test-password ::provider/provider))
      (is (auth-identity/isa? :provider/test-ldap ::provider/provider)))
    (testing "SSO providers can derive from ::provider/create-user-if-not-exists"
      (is (auth-identity/isa? :provider/test-ldap ::provider/create-user-if-not-exists)))
    (testing "Password providers do NOT derive from create-user-if-not-exists"
      (is (not (auth-identity/isa? :provider/test-password ::provider/create-user-if-not-exists))))))

(deftest ^:parallel validate-multimethod-test
  (testing "validate multimethod has default implementation"
    (testing "Default validate returns nil (no-op)"
      (is (nil? (validation/validate :provider/test-password {:credentials {:password_hash "hash"}})))
      (is (nil? (validation/validate :provider/test-ldap {:metadata {:email "test@example.com"}}))))))

(deftest ^:parallel authenticate-multimethod-test
  (testing "authenticate multimethod"
    (testing "Default implementation throws for unimplemented providers"
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"Authentication not implemented"
           (provider/authenticate :provider/test-password {:email "test@example.com" :password "secret"}))))))

(deftest ^:parallel provider-string-conversion-test
  (testing "provider-string->keyword converts strings to provider keywords"
    (is (= :provider/password (provider/provider-string->keyword "password")))
    (is (= :provider/emailed-secret (provider/provider-string->keyword "emailed-secret")))
    (is (= :provider/ldap (provider/provider-string->keyword "ldap")))
    (is (= :provider/google (provider/provider-string->keyword "google")))
    (is (= :provider/jwt (provider/provider-string->keyword "jwt")))
    (is (= :provider/saml (provider/provider-string->keyword "saml"))))
  (testing "provider-keyword->string converts keywords to strings"
    (is (= "password" (provider/provider-keyword->string :provider/password)))
    (is (= "emailed-secret" (provider/provider-keyword->string :provider/emailed-secret)))
    (is (= "ldap" (provider/provider-keyword->string :provider/ldap)))
    (is (= "google" (provider/provider-keyword->string :provider/google)))
    (is (= "jwt" (provider/provider-keyword->string :provider/jwt)))
    (is (= "saml" (provider/provider-keyword->string :provider/saml))))
  (testing "Round-trip conversion works"
    (doseq [provider-str ["password" "emailed-secret" "ldap" "google" "jwt" "saml"]]
      (is (= provider-str
             (-> provider-str
                 provider/provider-string->keyword
                 provider/provider-keyword->string))))))

;; A test provider that returns redirect
(auth-identity/derive! :provider/test-redirect ::provider/provider)

(methodical/defmethod provider/authenticate :provider/test-redirect
  [_provider _request]
  {:success? :redirect
   :redirect-url "https://example.com/oauth"
   :message "Redirecting to provider"})

;; A test provider that returns error
(auth-identity/derive! :provider/test-error ::provider/provider)

(methodical/defmethod provider/authenticate :provider/test-error
  [_provider _request]
  {:success? false
   :error :invalid-credentials
   :message "Invalid credentials"})

(deftest login!-default-implementation-test
  (testing "login! default implementation handles redirect responses"
    (testing "Returns redirect response unchanged when authenticate returns :redirect"
      (let [result (provider/login! :provider/test-redirect
                                    {:device-info {:device_id "test" :ip_address "127.0.0.1"}})]
        (is (= :redirect (:success? result)))
        (is (= "https://example.com/oauth" (:redirect-url result)))
        (is (= "Redirecting to provider" (:message result)))
        (is (nil? (:session result)))
        (is (nil? (:user result))))))
  (testing "login! default implementation handles failure responses"
    (testing "Returns error response unchanged when authenticate fails"
      (let [result (provider/login! :provider/test-error
                                    {:email "test@example.com"
                                     :password "wrong"
                                     :device-info {:device_id "test" :ip_address "127.0.0.1"}})]
        (is (false? (:success? result)))
        (is (= :invalid-credentials (:error result)))
        (is (= "Invalid credentials" (:message result)))
        (is (nil? (:session result)))
        (is (nil? (:user result)))))))

(deftest create-user!-refuses-to-strip-tenant-id-test
  (testing (str "UXW-4898: when user-data carries :tenant_id but the sso-user-fields field list would strip it "
                "(e.g. a premium-feature check disagrees with the upstream tenant flow that stamped it), "
                "create-user! must throw rather than silently create a non-tenant user — such a user could "
                "never log in with its tenant claim again")
    (mt/with-premium-features #{:sso-jwt}
      (is (thrown-with-msg? clojure.lang.ExceptionInfo
                            #"tenant assignment could not be applied"
                            (#'provider/create-user! {:email      "uxw-4898-invariant@metabase.com"
                                                      :sso_source :jwt
                                                      :tenant_id  1}
                                                     :jwt))))))

;;; Two providers that differ only in whether their `:after` method redirects session attribution.
(auth-identity/derive! :provider/test-session-attribution ::provider/provider)
(auth-identity/derive! :provider/test-plain-attribution ::provider/provider)

(methodical/defmethod provider/authenticate :provider/test-session-attribution
  [_provider {:keys [user-id]}]
  {:success? true :user-id user-id})

(methodical/defmethod provider/login! :after :provider/test-session-attribution
  [_provider result]
  (assoc result :session/provider :provider/password))

(methodical/defmethod provider/authenticate :provider/test-plain-attribution
  [_provider {:keys [user-id]}]
  {:success? true :user-id user-id})

(deftest login!-honours-session-provider-test
  (testing "a login! :after method can attribute the session it triggers to another provider's AuthIdentity"
    (mt/with-temp [:model/User user {}]
      (auth-identity/set-password! (:id user) "test-password")
      (let [password-identity-id (t2/select-one-pk :model/AuthIdentity :user_id (:id user) :provider "password")
            result               (provider/login! :provider/test-session-attribution
                                                  {:user-id     (:id user)
                                                   :device-info {:device_id          "test"
                                                                 :embedded           false
                                                                 :token_exchange     false
                                                                 :device_description "Test"
                                                                 :ip_address         "127.0.0.1"}})]
        (is (true? (:success? result)))
        (is (= password-identity-id (get-in result [:session :auth_identity_id])))))))

(deftest login!-ignores-caller-supplied-session-provider-test
  (testing "a caller cannot choose the session's AuthIdentity by putting :session/provider in the login request"
    (mt/with-temp [:model/User user {}]
      (auth-identity/set-password! (:id user) "test-password")
      (let [result (provider/login! :provider/test-plain-attribution
                                    {:user-id          (:id user)
                                     :session/provider :provider/password
                                     :device-info      {:device_id          "test"
                                                        :embedded           false
                                                        :token_exchange     false
                                                        :device_description "Test"
                                                        :ip_address         "127.0.0.1"}})]
        (is (true? (:success? result)))
        (is (nil? (get-in result [:session :auth_identity_id]))
            "the session is attributed to the provider that actually authenticated, which has no AuthIdentity")))))

(deftest login!-without-a-session-test
  (testing "a login with `:session/skip?` returns the user without creating a session or login history"
    (mt/with-temp [:model/User user {}]
      (let [result (provider/login! :provider/test-plain-attribution
                                    {:user-id       (:id user)
                                     :session/skip? true
                                     :device-info   {:device_id          "test"
                                                     :embedded           false
                                                     :token_exchange     false
                                                     :device_description "Test"
                                                     :ip_address         "127.0.0.1"}})]
        (is (true? (:success? result)))
        (is (= (:id user) (get-in result [:user :id])))
        (is (nil? (:session result)))
        (is (not (t2/exists? :model/Session :user_id (:id user))))
        (is (not (t2/exists? :model/LoginHistory :user_id (:id user))))))))

(deftest login!-personal-only-test
  (testing "a login with `:user/personal-only?` refuses accounts that aren't personal without creating a session"
    (mt/with-temp [:model/User user {:type :api-key}]
      (is (=? {:success? false, :error :non-personal-user}
              (provider/login! :provider/test-plain-attribution
                               {:user-id (:id user), :user/personal-only? true})))
      (is (not (t2/exists? :model/Session :user_id (:id user)))))))

(deftest ^:parallel ^:parallel three-valued-success-state-test
  (testing "Success states work correctly"
    (testing "Success state: true"
      (is (true? (:success? {:success? true :user-id 123}))))
    (testing "Success state: :redirect"
      (is (= :redirect (:success? {:success? :redirect :redirect-url "https://example.com"}))))
    (testing "Success state: false"
      (is (false? (:success? {:success? false :error :invalid-credentials}))))))

(auth-identity/derive! :provider/test-custom ::provider/provider)

(deftest ^:parallel ^:parallel multimethod-dispatch-test
  (testing "Multimethod dispatch works with provider hierarchy"
    (testing "Custom provider inherits default validate implementation"
      (is (nil? (validation/validate :provider/test-custom {:credentials {:foo "bar"}}))))
    (testing "Custom provider inherits default authenticate implementation"
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"Authentication not implemented"
           (provider/authenticate :provider/test-custom {:token "test"}))))))

(auth-identity/derive! :provider/test-with-provider-id ::provider/provider)

(methodical/defmethod provider/authenticate :provider/test-with-provider-id
  [_provider {:keys [email] :as _request}]
  {:success? true
   :user-id 123
   :provider-id email})

(deftest ^:parallel provider-id-in-authenticate-response-test
  (testing "authenticate method returns :provider-id in success response"
    (testing "Provider returns :provider-id for successful authentication"
      (let [result (provider/authenticate :provider/test-with-provider-id {:email "user@example.com" :password "secret"})]
        (is (true? (:success? result)))
        (is (= 123 (:user-id result)))
        (is (= "user@example.com" (:provider-id result))))))
  (testing "authenticate docstring documents :provider-id return value"
    (let [docstring (-> #'provider/authenticate meta :doc)]
      (is (string? docstring))
      (is (re-find #":provider-id" docstring)))))

(auth-identity/derive! :provider/test-provider-id-flow ::provider/provider)

(methodical/defmethod provider/authenticate :provider/test-provider-id-flow
  [_provider _request]
  {:success? true
   :user-data {:email "newuser@example.com"
               :first_name "Test"
               :last_name "User"
               :sso_source :test}
   :provider-id "newuser@example.com"})

(deftest ^:parallel provider-id-flow-in-login-test
  (testing "login! :around flows :provider-id to user-data"
    (testing "When authenticate returns :provider-id and :user-data, it gets merged into :user-data"
      ;; Test that the :around method merges :provider-id into :user-data
      (let [auth-result (provider/authenticate :provider/test-provider-id-flow {:token "test"})]
        (is (true? (:success? auth-result)))
        (is (= "newuser@example.com" (:provider-id auth-result)))
        (is (contains? (:user-data auth-result) :email))
        (is (not (contains? (:user-data auth-result) :provider-id)))
        ;; Simulate what login! :around does
        (let [merged-request (cond-> auth-result
                               (and (:provider-id auth-result) (:user-data auth-result))
                               (assoc-in [:user-data :provider-id] (:provider-id auth-result)))]
          (is (= "newuser@example.com" (get-in merged-request [:user-data :provider-id]))))))))

(auth-identity/derive! :provider/test-expired ::provider/provider)

(methodical/defmethod provider/authenticate :provider/test-expired
  [_provider _request]
  {:success? true
   :user-id 123
   :auth-identity {:id 1
                   :user_id 123
                   :provider "test-expired"
                   :expires_at (t/minus (t/offset-date-time) (t/hours 1))}})

(deftest ^:parallel authenticate-expired-auth-identity-test
  (testing "Authentication fails when auth-identity has expired"
    (let [result (provider/authenticate :provider/test-expired {:email "test@example.com"})]
      (is (false? (:success? result))
          "Authentication should fail for expired auth-identity")
      (is (= :authentication-expired (:error result))
          "Error should be :authentication-expired")
      (is (some? (:message result))
          "Should have error message"))))

(auth-identity/derive! :provider/test-not-expired ::provider/provider)

(methodical/defmethod provider/authenticate :provider/test-not-expired
  [_provider _request]
  {:success? true
   :user-id 123
   :auth-identity {:id 1
                   :user_id 123
                   :provider "test-not-expired"
                   :expires_at (t/plus (t/offset-date-time) (t/hours 24))}})

(deftest ^:parallel authenticate-not-expired-auth-identity-test
  (testing "Authentication succeeds when auth-identity has not expired"
    (let [result (provider/authenticate :provider/test-not-expired {:email "test@example.com"})]
      (is (true? (:success? result))
          "Authentication should succeed for non-expired auth-identity")
      (is (nil? (:error result))
          "Should not have error")
      (is (= 123 (:user-id result))
          "Should return user-id"))))

(auth-identity/derive! :provider/test-no-expiration ::provider/provider)

(methodical/defmethod provider/authenticate :provider/test-no-expiration
  [_provider _request]
  {:success? true
   :user-id 123
   :auth-identity {:id 1
                   :user_id 123
                   :provider "test-no-expiration"
                   :expires_at nil}})

(deftest ^:parallel authenticate-no-expiration-test
  (testing "Authentication succeeds when auth-identity has no expiration (nil expires_at)"
    (let [result (provider/authenticate :provider/test-no-expiration {:email "test@example.com"})]
      (is (true? (:success? result))
          "Authentication should succeed when no expiration set")
      (is (nil? (:error result))
          "Should not have error")
      (is (= 123 (:user-id result))
          "Should return user-id"))))

(auth-identity/derive! :provider/test-no-auth-identity ::provider/provider)

(methodical/defmethod provider/authenticate :provider/test-no-auth-identity
  [_provider _request]
  {:success? true
   :user-data {:email "newuser@example.com"
               :first_name "New"
               :last_name "User"}})

(deftest ^:parallel authenticate-no-auth-identity-test
  (testing "Authentication with no auth-identity bypasses expiration check"
    (let [result (provider/authenticate :provider/test-no-auth-identity {:token "abc123"})]
      (is (true? (:success? result))
          "Authentication should succeed without auth-identity")
      (is (nil? (:error result))
          "Should not have error")
      (is (some? (:user-data result))
          "Should have user-data for new user creation"))))

(auth-identity/derive! :provider/test-auth-failure ::provider/provider)

(methodical/defmethod provider/authenticate :provider/test-auth-failure
  [_provider _request]
  {:success? false
   :error :invalid-credentials
   :message "Invalid password"})

(deftest ^:parallel authenticate-failure-bypasses-expiration-check-test
  (testing "Failed authentication bypasses expiration check"
    (let [result (provider/authenticate :provider/test-auth-failure {:email "test@example.com" :password "wrong"})]
      (is (false? (:success? result))
          "Authentication should fail")
      (is (= :invalid-credentials (:error result))
          "Should have original error, not expiration error"))))

;;; Provisions whatever `*sso-user-data*` holds, so tests can drive the real `login!` pipeline.
(def ^:private ^:dynamic *sso-user-data* nil)

(methodical/defmethod provider/authenticate :provider/test-sso-notify
  [_provider _request]
  {:success? true :user-data *sso-user-data*})

;;; Fails after provisioning, the way a rejected group sync would, so the whole login rolls back.
(methodical/defmethod provider/login! :after :provider/test-sso-notify-rollback
  [_provider _result]
  (throw (ex-info "group sync failed" {})))

(defn- do-with-test-sso-providers!
  "Run `thunk` with `:provider/test-sso-notify` and `:provider/test-sso-notify-rollback` in the auth-identity
  hierarchy, removing them afterwards so tests that check every registered provider (e.g. the MFA gate's) never see
  them."
  [thunk]
  (let [edges [[:provider/test-sso-notify ::provider/provider]
               [:provider/test-sso-notify ::provider/create-user-if-not-exists]
               [:provider/test-sso-notify-rollback :provider/test-sso-notify]]]
    (doseq [[tag parent] edges]
      (auth-identity/derive! tag parent))
    (try
      (thunk)
      (finally
        (doseq [[tag parent] (reverse edges)]
          (auth-identity/underive! tag parent))))))

(defn- sso-login-and-check-inboxes!
  "Log in through `:provider/test-sso-notify` as `email` and return the subjects of the emails `admin-email` got."
  [admin-email email]
  (mt/with-fake-inbox
    (binding [*sso-user-data* {:email email :first_name "Sso" :last_name "User" :sso_source :jwt}]
      (provider/login! :provider/test-sso-notify {:session/skip? true}))
    (map :subject (get @mt/inbox admin-email))))

(deftest sso-provisioning-notifies-admins-test
  (do-with-test-sso-providers!
   (fn []
     (mt/with-temporary-setting-values [site-name "Metabase"]
       (mt/with-temporary-raw-setting-values [send-new-sso-user-admin-email? "true"]
         (mt/with-temp [:model/User admin {:is_superuser true :last_login [:now]}]
           (let [email (mt/random-email)]
             (try
               (testing "provisioning a new user emails admins"
                 (is (= ["Sso User created a Metabase account"]
                        (sso-login-and-check-inboxes! (:email admin) email))))
               (testing "a later login by the same user does not"
                 (is (empty? (sso-login-and-check-inboxes! (:email admin) email))))
               (finally
                 (t2/delete! :model/User :email email))))
           (testing "no email goes out when provisioning rolls back"
             (let [email (mt/random-email)]
               (mt/with-fake-inbox
                 (binding [*sso-user-data* {:email email :first_name "Sso" :last_name "User" :sso_source :jwt}]
                   (is (thrown-with-msg? clojure.lang.ExceptionInfo #"group sync failed"
                                         (provider/login! :provider/test-sso-notify-rollback {:session/skip? true}))))
                 (is (not (t2/exists? :model/User :email email)))
                 (is (empty? (get @mt/inbox (:email admin)))))))))))))

(deftest login!-refuses-the-user-of-an-api-key-test
  (doseq [[user-type succeeds?] {:personal true, :api-key false}]
    (testing user-type
      (mt/with-temp [:model/User user {:type user-type}]
        (let [result (provider/login! :provider/test-plain-attribution
                                      {:user-id     (:id user)
                                       :device-info {:device_id          "test"
                                                     :embedded           false
                                                     :token_exchange     false
                                                     :device_description "Test"
                                                     :ip_address         "127.0.0.1"}})]
          (is (= succeeds? (:success? result)))
          (is (= succeeds? (some? (:session result))))
          (is (= succeeds? (t2/exists? :model/Session :user_id (:id user)))))))))

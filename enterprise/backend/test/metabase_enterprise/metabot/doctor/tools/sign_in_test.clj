(ns metabase-enterprise.metabot.doctor.tools.sign-in-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.metabot.doctor.tools.sign-in :as doctor.sign-in]
   [metabase.auth-identity.core :as auth-identity]
   [metabase.metabot.tools.core :as tools.core]
   [metabase.permissions.core :as perms]
   [metabase.test :as mt]))

(set! *warn-on-reflection* true)

(defn- run-tool
  ([tool]
   (run-tool tool {}))
  ([tool args]
   (mt/with-current-user (mt/user->id :crowberto)
     (:output (tools.core/handle tool args nil)))))

(defn- user-status [query]
  (run-tool doctor.sign-in/user-status-tool {:query query}))

(defn- settings-out []
  (run-tool doctor.sign-in/sign-in-settings-tool))

(defn- account-block
  "The lines of the account with `email` in a `user_status` output."
  [out email]
  (let [[_ block] (re-find (re-pattern (str "(?s)(- \"[^\n]*\", " (java.util.regex.Pattern/quote email)
                                            " \\(user id \\d+\\)\n(?:  - [^\n]*\n?)*)"))
                           out)]
    block))

;;; --------------------------------------------------- user_status ----------------------------------------------------

(deftest user-status-mistyped-address-test
  (testing "an email address also matches the accounts with the same part before @, so a mistyped domain shows"
    (mt/with-temp [:model/User _ {:first_name "Ibis" :last_name "Glossy" :email "ibis.glossy@exmaple.com"}]
      (let [out (user-status "ibis.glossy@example.com")]
        (is (str/includes? out (str "Accounts whose email or name contains \"ibis.glossy@example.com\" or "
                                    "\"ibis.glossy\" (1):")))
        (is (str/includes? out "- \"Ibis Glossy\", ibis.glossy@exmaple.com (user id ")))))
  (testing "with no match, it says how to search again"
    (is (str/includes? (user-status "nobody.at.all@example.com")
                       "- none. Call again with a part of the name or of the email address"))))

(deftest user-status-account-test
  (mt/with-temp [:model/PermissionsGroup {group-id :id} {:name "Herons"}
                 :model/User {active-id :id} {:first_name "Heron" :last_name "Grey" :email "heron.grey@example.com"
                                              :is_superuser true}
                 :model/PermissionsGroupMembership _ {:group_id group-id :user_id active-id}
                 :model/User _ {:first_name "Heron" :last_name "Night" :email "heron.night@example.com"
                                :is_active  false}]
    (auth-identity/set-password! active-id "p4ssw0rd-heron")
    (let [out    (user-status "heron")
          active (account-block out "heron.grey@example.com")
          gone   (account-block out "heron.night@example.com")]
      (testing "an active admin, with its groups and its password sign-in"
        (is (str/includes? active "  - Active: yes"))
        (is (str/includes? active "  - Admin: yes"))
        (is (str/includes? active "\"Herons\""))
        (is (re-find #"  - Sign-in methods: password \(added [^,]+, last used never\)" active))
        (is (str/includes? active "  - Made or managed by: an admin or an invite, not by SSO"))
        (is (str/includes? active "  - Two-factor authentication (authenticator app): not set up"))
        (is (not (str/includes? active "Password reset forced"))))
      (testing "a deactivated account says that no method signs it in"
        (is (str/includes? gone "  - Active: no, deactivated "))
        (is (str/includes? gone "A deactivated account cannot sign in with any method")))
      (testing "it never shows the password"
        (is (not (str/includes? out "p4ssw0rd-heron")))))))

(deftest user-status-forced-reset-and-two-factor-test
  (mt/with-temp [:model/User {user-id :id} {:first_name "Kite" :last_name "Red" :email "kite.red@example.com"}
                 :model/AuthIdentity _ {:user_id      user-id
                                        :provider     "totp"
                                        :credentials  {:secret "JBSWY3DPEHPK3PXP" :recovery_codes ["code-1"]}
                                        :confirmed_at (t/instant)}]
    (auth-identity/set-password! user-id "p4ssw0rd-kite")
    (auth-identity/force-password-resets! [user-id] (mt/user->id :crowberto))
    (let [out (user-status "kite.red@example.com")]
      (is (str/includes? out "  - Password reset forced by an admin: yes."))
      (is (re-find #"  - Two-factor authentication \(authenticator app\): set up \S+\. Unless two-factor" out))
      (testing "it never shows the two-factor secret or the recovery codes"
        (is (not (str/includes? out "JBSWY3DPEHPK3PXP")))
        (is (not (str/includes? out "code-1")))))))

(deftest user-status-sso-account-test
  (testing "an account that SCIM manages, and an account that signs in only with its SSO method"
    (mt/with-premium-features #{:sso-jwt}
      (mt/with-temporary-setting-values [jwt-enabled true]
        (mt/with-temp [:model/User {scim-id :id} {:first_name "Wren" :last_name "Scim" :email "wren.scim@example.com"
                                                  :sso_source :scim}
                       :model/User {jwt-id :id} {:first_name "Wren" :last_name "Jwt" :email "wren.jwt@example.com"
                                                 :sso_source :jwt}
                       :model/AuthIdentity _ {:user_id jwt-id :provider "jwt" :last_used_at (t/instant)}]
          (let [out (user-status "wren")]
            (is (some? scim-id))
            (is (str/includes? (account-block out "wren.scim@example.com") "  - Made or managed by: SCIM."))
            (let [jwt (account-block out "wren.jwt@example.com")]
              (is (str/includes? jwt "  - Made or managed by: JWT SSO"))
              (is (re-find #"Sign-in methods: JWT \(added [^,]+, last used \S+\)" jwt))
              (is (str/includes? jwt "  - Signs in only with JWT SSO: a password reset email")))))))))

;;; ------------------------------------------------- sign_in_settings -------------------------------------------------

(deftest sign-in-settings-password-and-sessions-test
  (testing "password sign-in, the site URL, the session timeout and the session cookie"
    (mt/with-premium-features #{:disable-password-login :sso-google :session-timeout-config}
      (mt/with-temporary-setting-values [google-auth-client-id   "123-abc.apps.googleusercontent.com"
                                         google-auth-enabled     true
                                         enable-password-login   false
                                         site-url                "http://localhost:3000"
                                         session-timeout         {:amount 10 :unit "minutes"}
                                         session-cookie-samesite :lax]
        (let [out (settings-out)]
          (is (str/includes? out "Site URL: http://localhost:3000. Metabase starts each link"))
          (is (str/includes? out "Password sign-in: off"))
          (is (str/includes? out "- Session timeout: signs a person out after 10 minutes without activity"))
          (is (str/includes? out "- Session cookie SameSite: lax."))
          (is (str/includes? out "Google sign-in: on"))))))
  (testing "with no SSO method on, password sign-in is on whatever its setting is"
    (mt/with-premium-features #{:disable-password-login}
      (mt/with-temporary-setting-values [google-auth-enabled false enable-password-login false]
        (is (str/includes? (settings-out) "Password sign-in: on"))))))

(deftest sign-in-settings-jwt-test
  (testing "the JWT settings, with the shared secret only as set, and the group mappings by group name"
    (mt/with-premium-features #{:sso-jwt}
      (mt/with-temporary-setting-values [jwt-identity-provider-uri "https://idp.example.com/sso"
                                         jwt-shared-secret         "0123456789abcdef0123456789abcdef"
                                         jwt-enabled               true
                                         jwt-attribute-email       "mail"
                                         jwt-group-sync            true
                                         jwt-group-mappings        {"idp-admins" [(:id (perms/admin-group))]}
                                         jwt-user-provisioning-enabled? false]
        (let [out (settings-out)]
          (is (str/includes? out "JWT: on"))
          (is (str/includes? out "- Identity provider URI: \"https://idp.example.com/sso\""))
          (is (str/includes? out "- Shared secret set: yes"))
          (is (str/includes? out "- Email claim: \"mail\""))
          (is (str/includes? out "- User provisioning: off"))
          (is (str/includes? out "- Group sync: on"))
          (is (str/includes? out (str "- Group mappings: \"idp-admins\" -> \"" (:name (perms/admin-group)) "\"")))
          (is (not (str/includes? out "0123456789abcdef"))))))))

(deftest sign-in-settings-saml-certificate-test
  (let [certificate (slurp "test_resources/sso/auth0-public-idp.cert")]
    (mt/with-premium-features #{:sso-saml}
      (mt/with-temporary-setting-values [saml-identity-provider-uri         "https://idp.example.com/saml"
                                         saml-identity-provider-certificate certificate
                                         saml-enabled                       true]
        (testing "it gives the end of validity of the identity provider certificate"
          (is (str/includes? (settings-out) "- Identity provider certificate: valid until 2032-02-05T21:00:23Z")))
        (testing "after that time, it says that the certificate expired"
          (mt/with-clock #t "2032-03-01T00:00:00Z"
            (is (str/includes? (settings-out) "2032-02-05T21:00:23Z, so it expired."))))))))

(deftest sign-in-settings-ldap-test
  (testing "the LDAP host and attributes of a set-up LDAP that is off, with the bind password only as set"
    (mt/with-temporary-setting-values [ldap-host            "ldap.corp.internal"
                                       ldap-port            389
                                       ldap-user-base       "ou=people,dc=example,dc=com"
                                       ldap-bind-dn         "cn=metabase,dc=example,dc=com"
                                       ldap-password        "s3cret-bind"
                                       ldap-attribute-email "mail"]
      (let [out (settings-out)]
        (is (str/includes? out "LDAP: off\n"))
        (is (str/includes? out "- Host: \"ldap.corp.internal\""))
        (is (str/includes? out "- Bind password set: yes"))
        (is (not (str/includes? out "s3cret-bind")))))))

(deftest sign-in-settings-env-var-test
  (testing "it says when an environment variable sets a setting"
    (mt/with-temp-env-var-value! [mb-site-url "https://metabase.example.com"]
      (is (str/includes? (settings-out)
                         "Site URL: https://metabase.example.com (set by the environment variable MB_SITE_URL)")))))

(deftest sign-in-settings-off-methods-test
  (testing "a method that is off and not set up shows no details"
    (mt/with-premium-features #{:sso-saml :scim}
      (mt/with-temporary-setting-values [saml-enabled false saml-identity-provider-uri nil
                                         saml-identity-provider-certificate nil]
        (let [out (settings-out)]
          (is (str/includes? out "SAML: off, not set up\n"))
          (is (not (str/includes? out "Identity provider issuer"))))))))

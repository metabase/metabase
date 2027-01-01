(ns metabase-enterprise.metabot.doctor.tools.sign-in-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.metabot.doctor.tools.sign-in :as doctor.sign-in]
   [metabase.auth-identity.core :as auth-identity]
   [metabase.metabot.tools.core :as tools.core]
   [metabase.permissions.core :as perms]
   [metabase.test :as mt]
   [metabase.util.json :as json]))

(set! *warn-on-reflection* true)

(defn- run-tool
  ([tool]
   (run-tool tool {}))
  ([tool args]
   (mt/with-current-user (mt/user->id :crowberto)
     (:output (tools.core/handle tool args nil)))))

(defn- user-status [query]
  (run-tool doctor.sign-in/user-status-tool {:query query}))

(defn- status-out []
  (run-tool doctor.sign-in/sign-in-status-tool))

(defn- account-block
  "The lines of the account with `email` in a `user_status` output."
  [out email]
  (let [[_ block] (re-find (re-pattern (str "(?s)(- \"[^\n]*\", " (java.util.regex.Pattern/quote email)
                                            " \\(user id \\d+\\)\n(?:  - [^\n]*\n?)*)"))
                           out)]
    block))

(defn- do-with-temp-users
  "Call `thunk` while the users made from `rows` exist."
  [rows thunk]
  (if-let [[row & more] (seq rows)]
    (mt/with-temp [:model/User _ row]
      (do-with-temp-users more thunk))
    (thunk)))

;;; --------------------------------------------------- user_status ----------------------------------------------------

(deftest user-status-mistyped-address-test
  (testing "an email address also matches the accounts with the same part before @, so a mistyped domain shows"
    (mt/with-temp [:model/User _ {:first_name "Ibis" :last_name "Glossy" :email "ibis.glossy@exmaple.com"}]
      (let [out (user-status "ibis.glossy@example.com")]
        (is (str/includes? out (str "Accounts whose email or name contains the `query` of the call or its part "
                                    "before the `@` (1):")))
        (is (str/includes? out "- \"Ibis Glossy\", ibis.glossy@exmaple.com (user id ")))))
  (testing "with no match, it says how to search again"
    (is (str/includes? (user-status "nobody.at.all@example.com")
                       "- none. Call again with a part of the name or of the email address"))))

(deftest user-status-exact-email-test
  (testing "the account with the exact email is shown, also when more than 10 other addresses contain it"
    (do-with-temp-users
     (cons {:first_name "Zeta" :last_name "Kestrel" :email "kestrel@example.com"}
           (for [i (range 11)]
             {:first_name "Kestrel" :last_name (str "Other " i) :email (str "a" i ".kestrel@example.com")}))
     (fn []
       (let [out (user-status "KESTREL@example.com")]
         (is (str/includes? out "(10 shown):"))
         (is (str/includes? out "- \"Zeta Kestrel\", kestrel@example.com (user id "))
         (testing "it is the first account"
           (is (re-find #"\):\n- \"Zeta Kestrel\", kestrel@example.com " out))))))))

(deftest user-status-more-accounts-test
  (let [rows (for [i (range 11)]
               {:first_name "Plover" :last_name (str "Number " i) :email (str "plover." i "@example.com")})]
    (testing "with more than 10 matching accounts, it shows 10 and says that more match"
      (do-with-temp-users
       rows
       (fn []
         (let [out (user-status "plover")]
           (is (str/includes? out "the `query` of the call (10 shown):"))
           (is (= 10 (count (re-seq #"(?m)^- \"Plover Number \d+\", " out))))
           (is (str/includes? out "(More accounts match. Call again with a longer part of the name or the email address.)"))))))
    (testing "with exactly 10 matching accounts, it shows all and says nothing more"
      (do-with-temp-users
       (take 10 rows)
       (fn []
         (let [out (user-status "plover")]
           (is (str/includes? out "the `query` of the call (10):"))
           (is (not (str/includes? out "More accounts match")))))))))

(deftest user-status-account-test
  (mt/with-temp [:model/PermissionsGroup {group-id :id} {:name "Herons"}
                 :model/User {active-id :id} {:first_name "Heron" :last_name "Grey" :email "heron.grey@example.com"
                                              :is_superuser true}
                 :model/PermissionsGroupMembership _ {:group_id group-id :user_id active-id}
                 :model/User _ {:first_name "Heron" :last_name "Night" :email "heron.night@example.com"
                                :is_active  false :deactivated_at #t "2026-03-01T10:00:00Z"}
                 :model/User _ {:first_name "Heron" :last_name "Old" :email "heron.old@example.com"
                                :is_active  false}]
    (auth-identity/set-password! active-id "p4ssw0rd-heron")
    (let [out    (user-status "heron")
          active (account-block out "heron.grey@example.com")
          gone   (account-block out "heron.night@example.com")
          old    (account-block out "heron.old@example.com")]
      (testing "an active admin, with its groups and its password sign-in"
        (is (str/includes? active "  - Active: yes"))
        (is (str/includes? active "  - Admin: yes"))
        (is (str/includes? active "\"Herons\""))
        (is (re-find #"  - Sign-in methods: password \(added [^,]+, last used never\)" active))
        (is (str/includes? active "  - Made or managed by: an admin or an invite, not by SSO"))
        (is (str/includes? active "  - Two-factor authentication (authenticator app): not set up"))
        (is (not (str/includes? active "Password reset forced"))))
      (testing "a deactivated account says which sign-ins are refused, and which reactivate it"
        (is (re-find #"  - Active: no, deactivated 2026-03-01T\S+\. Password, Google, LDAP and Slack sign-ins" gone))
        (is (str/includes? gone (str "A JWT, SAML or OIDC sign-in reactivates the account, without its admin rights, "
                                     "when user provisioning of that method is on\n"))))
      (testing "a deactivated account with no time of deactivation says that the time is not known"
        (is (str/includes? old "  - Active: no, deactivated at a time that is not known. Password, Google")))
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
      (is (str/includes? out "`notification_channels` shows whether Metabase can email that link"))
      (is (re-find #"  - Two-factor authentication \(authenticator app\): set up \S+\. Unless two-factor" out))
      (is (str/includes? out "a recovery code, or a code by email when Metabase can send email"))
      (testing "it never shows the two-factor secret or the recovery codes"
        (is (not (str/includes? out "JBSWY3DPEHPK3PXP")))
        (is (not (str/includes? out "code-1")))))))

(deftest user-status-forced-reset-of-an-sso-account-test
  (mt/with-premium-features #{:sso-jwt}
    (mt/with-temp [:model/User {user-id :id} {:first_name "Kite" :last_name "Jwt" :email "kite.jwt@example.com"
                                              :sso_source :jwt}]
      (auth-identity/set-password! user-id "p4ssw0rd-kite")
      (auth-identity/force-password-resets! [user-id] (mt/user->id :crowberto))
      (testing "while its SSO method is on, the forced reset emailed no link, so the output does not point to email"
        (mt/with-temporary-setting-values [jwt-enabled true]
          (let [out (user-status "kite.jwt@example.com")]
            (is (str/includes? out (str "  - Password reset forced by an admin: yes. The old password no longer works. "
                                        "The reset emailed no link, because the SSO method of this account is on")))
            (is (not (str/includes? out "from a reset link")))
            (is (not (str/includes? out "`notification_channels`"))))))
      (testing "while its SSO method is off, the person needs a reset link"
        (mt/with-temporary-setting-values [jwt-enabled false]
          (is (str/includes? (user-status "kite.jwt@example.com")
                             "must set a new one from a reset link. `notification_channels` shows")))))))

(deftest user-status-two-factor-setup-not-finished-test
  (testing "an authenticator app that the person added but did not confirm is a setup that is not finished"
    (mt/with-temp [:model/User {user-id :id} {:first_name "Kite" :last_name "Black" :email "kite.black@example.com"}
                   :model/AuthIdentity _ {:user_id     user-id
                                          :provider    "totp"
                                          :credentials {:secret "JBSWY3DPEHPK3PXQ" :recovery_codes ["code-2"]}}]
      (let [out (user-status "kite.black@example.com")]
        (is (str/includes? out "  - Two-factor authentication (authenticator app): setup started, not finished"))
        (is (not (str/includes? out "JBSWY3DPEHPK3PXQ")))))))

(deftest user-status-sso-account-test
  (testing "an account that SCIM manages, and an account that signs in only with its SSO method"
    (mt/with-premium-features #{:sso-jwt}
      (mt/with-temporary-setting-values [jwt-enabled true]
        (mt/with-temp [:model/User _ {:first_name "Wren" :last_name "Scim" :email "wren.scim@example.com"
                                      :sso_source :scim}
                       :model/User {jwt-id :id} {:first_name "Wren" :last_name "Jwt" :email "wren.jwt@example.com"
                                                 :sso_source :jwt}
                       :model/AuthIdentity _ {:user_id jwt-id :provider "jwt" :last_used_at (t/instant)}]
          (let [out (user-status "wren")]
            (is (str/includes? (account-block out "wren.scim@example.com") "  - Made or managed by: SCIM"))
            (is (not (str/includes? out "SCIM is on")))
            (let [jwt (account-block out "wren.jwt@example.com")]
              (is (str/includes? jwt "  - Made or managed by: JWT SSO"))
              (is (re-find #"Sign-in methods: JWT \(added [^,]+, last used \S+\)" jwt))
              (is (str/includes? jwt "  - Signs in only with SSO: a password reset email")))))))))

(deftest user-status-not-sso-only-test
  (mt/with-premium-features #{:sso-jwt}
    (mt/with-temp [:model/User {used-id :id} {:first_name "Tern" :last_name "Password"
                                              :email      "tern.password@example.com" :sso_source :jwt}
                   :model/AuthIdentity _ {:user_id      used-id
                                          :provider     "password"
                                          :credentials  {:password_hash "hash" :password_salt "salt"}
                                          :last_used_at (t/instant)}
                   :model/User _ {:first_name "Tern" :last_name "Jwt" :email "tern.jwt@example.com" :sso_source :jwt}]
      (testing "while its SSO method is on"
        (mt/with-temporary-setting-values [jwt-enabled true]
          (let [out (user-status "tern")]
            (testing "an account that never used a password signs in only with SSO"
              (is (str/includes? (account-block out "tern.jwt@example.com") "  - Signs in only with SSO: ")))
            (testing "an account that used a password does not sign in only with SSO"
              (is (not (str/includes? (account-block out "tern.password@example.com") "Signs in only with SSO")))))))
      (testing "while its SSO method is off, no account signs in only with SSO"
        (mt/with-temporary-setting-values [jwt-enabled false]
          (let [out (user-status "tern")]
            (is (str/includes? (account-block out "tern.jwt@example.com") "  - Made or managed by: JWT SSO"))
            (is (not (str/includes? out "Signs in only with SSO")))))))))

(deftest user-status-scim-on-test
  (mt/with-premium-features #{:scim :sso-jwt}
    (mt/with-temporary-setting-values [scim-enabled true]
      (mt/with-temp [:model/User _ {:first_name "Crane" :last_name "Scim" :email "crane.scim@example.com"
                                    :sso_source :scim}
                     :model/User _ {:first_name "Crane" :last_name "Jwt" :email "crane.jwt@example.com"
                                    :sso_source :jwt}]
        (let [out (user-status "crane")]
          (testing "an account that SCIM made and that has not signed in names no sign-in method"
            (is (str/includes? (account-block out "crane.scim@example.com") "  - Signs in only with SSO: ")))
          (testing "an SSO sign-in replaces SCIM as the source, so the output says once that SCIM is on"
            (is (= 1 (count (re-seq #"SCIM is on, " out))))))))))

(deftest user-status-tenant-test
  (mt/with-premium-features #{:tenants}
    (mt/with-temporary-setting-values [use-tenants true]
      (mt/with-temp [:model/Tenant {open-id :id}   {:name "Osprey Open"}
                     :model/Tenant {closed-id :id} {:name "Osprey Closed" :is_active false}
                     :model/User _ {:first_name "Osprey" :last_name "Open" :email "osprey.open@example.com"
                                    :tenant_id  open-id}
                     :model/User _ {:first_name "Osprey" :last_name "With" :email "osprey.with@example.com"
                                    :tenant_id  closed-id :is_active false :deactivated_with_tenant true}
                     :model/User _ {:first_name "Osprey" :last_name "Before" :email "osprey.before@example.com"
                                    :tenant_id  closed-id :is_active false}
                     :model/User _ {:first_name "Osprey" :last_name "Staff" :email "osprey.staff@example.com"}]
        (let [out (user-status "osprey")]
          (testing "the tenant of an account in an active tenant"
            (is (str/includes? (account-block out "osprey.open@example.com")
                               (str "  - Tenant: \"Osprey Open\" (tenant id " open-id "), active\n"))))
          (testing "an account deactivated with its tenant comes back when the tenant is reactivated"
            (let [with (account-block out "osprey.with@example.com")]
              (is (str/includes? with (str "  - Tenant: \"Osprey Closed\" (tenant id " closed-id "), deactivated, so "
                                           "no account of it can sign in, and an admin cannot reactivate one.")))
              (is (str/includes? with "deactivated with it, this one too\n"))))
          (testing "an account deactivated before its tenant does not come back with it"
            (is (str/includes? (account-block out "osprey.before@example.com")
                               "deactivated with it, but not this one: it was deactivated before the tenant")))
          (testing "an account outside any tenant has no tenant line"
            (is (not (str/includes? (account-block out "osprey.staff@example.com") "Tenant:"))))
          (testing "while tenants are on, the output does not say that they are off"
            (is (not (str/includes? out "Tenants are off")))))
        (testing "while tenants are off, no tenant account can sign in"
          ;; The raw value skips the setter, which deactivates every tenant.
          (mt/with-temporary-raw-setting-values [use-tenants "false"]
            (is (str/includes? (account-block (user-status "osprey.open") "osprey.open@example.com")
                               "active. Tenants are off (`use-tenants`), so no tenant account can sign in."))))
        (testing "without the tenants feature, the tool cannot read the tenant"
          (mt/with-premium-features #{}
            (is (str/includes? (user-status "osprey.open")
                               (str "  - Tenant: tenant id " open-id ", but the license has no `tenants` feature, so "
                                    "this account cannot sign in, and an admin cannot reactivate it")))))))))

(deftest sign-in-providers-test
  (testing (str "Each AuthIdentity provider is a sign-in method in `sign-in-providers`, or is in `other-providers`. Add "
                "the new provider to one of them.")
    (is (= (into #{}
                 (comp (map name) (remove #(str/starts-with? % "test-")))
                 (auth-identity/descendants :metabase.auth-identity.provider/provider))
           (into (set (keys @#'doctor.sign-in/sign-in-providers)) @#'doctor.sign-in/other-providers)))))

(deftest user-status-providers-test
  (mt/with-temp [:model/User {user-id :id} {:first_name "Egret" :last_name "Oidc" :email "egret.oidc@example.com"
                                            :sso_source :oidc}
                 :model/AuthIdentity _ {:user_id user-id :provider "custom-oidc" :last_used_at (t/instant)}]
    (testing "an OIDC sign-in shows"
      (is (re-find #"Sign-in methods: OIDC \(added [^,]+, last used \S+\)" (user-status "egret.oidc")))))
  (testing "a provider with no name shows as it is stored, and one that is not a sign-in method does not show"
    (is (re-find #"Sign-in methods: okta \(added [^,]+, last used never\)$"
                 (#'doctor.sign-in/sign-in-method-line [{:provider "okta" :created_at (t/offset-date-time)}
                                                        {:provider "totp" :created_at (t/offset-date-time)}]
                                                       false)))))

(deftest user-status-slack-account-test
  (mt/with-temp [:model/User {user-id :id} {:first_name "Swift" :last_name "Alpine" :email "swift.alpine@example.com"}
                 :model/AuthIdentity _ {:user_id user-id :provider "slack-connect" :last_used_at (t/instant)}]
    (testing "a Slack account signs in when Slack signs people in"
      (mt/with-temporary-setting-values [slack-connect-authentication-mode "sso"]
        (is (re-find #"Sign-in methods: Slack \(added " (user-status "swift.alpine")))))
    (testing "a Slack account that is only linked is not a sign-in method"
      (mt/with-temporary-setting-values [slack-connect-authentication-mode "link-only"]
        (is (str/includes? (user-status "swift.alpine") "Sign-in methods: none recorded"))))))

;;; -------------------------------------------------- sign_in_status --------------------------------------------------

(deftest sign-in-status-methods-test
  (testing "the methods that are on, with the `settings` query of each, and the session timeout"
    (mt/with-premium-features #{:disable-password-login :sso-google :session-timeout-config}
      (mt/with-temporary-setting-values [google-auth-client-id "123-abc.apps.googleusercontent.com"
                                         google-auth-enabled   true
                                         enable-password-login false
                                         session-timeout       {:amount 10 :unit "minutes"}]
        (let [out (status-out)]
          (is (str/includes? out "- Password: off\n"))
          (is (str/includes? out "- Google sign-in: on, set up. `settings` with query \"google-auth\" reads its settings"))
          (is (str/includes? out "- SAML: off, the license has no `sso-saml` feature."))
          (is (str/includes? out "Session timeout: signs a person out after 10 minutes without activity"))
          (testing "a method that is off and not set up shows no details"
            (is (not (str/includes? out "certificate"))))))))
  (testing "without the license feature, Metabase does not apply the session timeout"
    (mt/with-premium-features #{:session-timeout-config}
      (mt/with-temporary-setting-values [session-timeout {:amount 10 :unit "minutes"}]
        (mt/with-premium-features #{}
          (is (str/includes? (status-out) "but the license has no session timeout feature, so Metabase does not apply it"))))))
  (testing "with no SSO method on, password sign-in is on whatever its setting is"
    (mt/with-premium-features #{:disable-password-login}
      (mt/with-temporary-setting-values [google-auth-enabled false enable-password-login false]
        (is (str/includes? (status-out) (str "- Password: on (saved in Metabase; the stored value is false, but "
                                             "Metabase computes the value in effect from it and from other settings)\n")))))))

(deftest sign-in-status-session-age-test
  (testing "with no session timeout, the max session age still ends a session"
    (mt/with-temporary-setting-values [session-timeout nil]
      (let [out (status-out)]
        (is (str/includes? out "Session timeout: none, so no time without activity signs a person out\n"))
        (is (str/includes? out "Max session age: 20160 minutes (14 days). A session ends this long after sign-in")))))
  (testing "the environment variable MAX_SESSION_AGE sets the max session age"
    (mt/with-temp-env-var-value! [max-session-age "1440"]
      (is (str/includes? (status-out) "Max session age: 1440 minutes (1 day). "))))
  (testing "a max session age of whole hours, or of neither days nor hours"
    (is (= "120 minutes (2 hours)" (#'doctor.sign-in/duration-text 120)))
    (is (= "90 minutes" (#'doctor.sign-in/duration-text 90)))))

(deftest sign-in-status-slack-test
  (mt/with-temporary-setting-values [slack-connect-client-id     "123.456"
                                     slack-connect-client-secret "slack-secret-heron"
                                     slack-connect-enabled       true]
    (testing "Slack that signs people in"
      (mt/with-temporary-setting-values [slack-connect-authentication-mode "sso"]
        (let [out (status-out)]
          (is (str/includes? out "- Slack: on, set up. `settings` with query \"slack-connect\" reads its settings"))
          (is (not (str/includes? out "heron"))))))
    (testing "Slack that only links accounts"
      (mt/with-temporary-setting-values [slack-connect-authentication-mode "link-only"]
        (is (str/includes? (status-out) "- Slack: on, but it only links the Slack accounts of people who are signed in")))))
  (testing "Slack that is not set up"
    (mt/with-temporary-setting-values [slack-connect-client-id nil slack-connect-client-secret nil]
      (is (str/includes? (status-out) "- Slack: off, not set up\n")))))

(deftest sign-in-status-env-var-test
  (testing "it says when an environment variable sets a method"
    (mt/with-premium-features #{:scim}
      (mt/with-temp-env-var-value! [mb-scim-enabled "true"]
        (is (str/includes? (status-out) (str "- SCIM user provisioning: on (set by the environment variable "
                                             "MB_SCIM_ENABLED on this node"))))))
  (testing "it says when Metabase does not use the value of the environment variable"
    (mt/with-premium-features #{:sso-saml}
      (doseq [[saved note] {nil     ""
                            "false" ", and the value saved in Metabase is not used"}]
        (testing (str "with the saved value " (pr-str saved))
          (mt/with-temporary-raw-setting-values [saml-enabled saved]
            (mt/with-temp-env-var-value! [mb-saml-enabled "true"]
              (is (str/includes? (status-out)
                                 (str "- SAML: off (set by the environment variable MB_SAML_ENABLED on this node, so "
                                      "it cannot be changed in Admin settings" note "; the stored value is true, but "
                                      "Metabase computes the value in effect from it and from other settings), not "
                                      "set up"))))))))))

(deftest sign-in-status-license-test
  (testing "a method whose feature the license does not have is not shown as a method that nobody set up"
    (mt/with-premium-features #{:sso-saml}
      (mt/with-temporary-setting-values [saml-identity-provider-uri         "https://idp.example.com/saml"
                                         saml-identity-provider-certificate (slurp "test_resources/sso/auth0-public-idp.cert")
                                         saml-enabled                       true]
        (mt/with-premium-features #{}
          (is (str/includes? (status-out) (str "- SAML: off, the license has no `sso-saml` feature. `settings` with "
                                               "query \"saml\" reads its settings\n"))))))))

(deftest sign-in-status-group-mappings-test
  (testing "the group mappings of a method that is on, by group name"
    (mt/with-premium-features #{:sso-jwt}
      (mt/with-temporary-setting-values [jwt-identity-provider-uri "https://idp.example.com/sso"
                                         jwt-shared-secret         "0123456789abcdef0123456789abcdef"
                                         jwt-enabled               true
                                         jwt-group-mappings        {"idp-admins" [(:id (perms/admin-group))]}]
        (let [out (status-out)]
          (is (str/includes? out "- JWT: on, set up. `settings` with query \"jwt\" reads its settings"))
          (is (str/includes? out (str "JWT group mappings: \"idp-admins\" -> \"" (:name (perms/admin-group)) "\"")))
          (is (not (str/includes? out "0123456789abcdef"))))))))

(deftest sign-in-status-group-mappings-of-a-method-that-is-off-test
  (testing "the group mappings of a method that is set up but off, with a mapping to no group and to a missing group"
    (mt/with-premium-features #{:sso-jwt}
      (mt/with-temporary-setting-values [jwt-identity-provider-uri "https://idp.example.com/sso"
                                         jwt-shared-secret         "0123456789abcdef0123456789abcdef"
                                         jwt-enabled               false
                                         jwt-group-mappings        {"idp-empty" []
                                                                    "idp-gone"  [Integer/MAX_VALUE]}]
        (let [out (status-out)]
          (is (str/includes? out "- JWT: off, set up. `settings` with query \"jwt\" reads its settings"))
          (is (str/includes? out (str "JWT group mappings: \"idp-empty\" -> no groups; "
                                      "\"idp-gone\" -> \"group " Integer/MAX_VALUE "\"")))))))
  (testing "a method that is off and not set up shows no group mappings"
    (mt/with-premium-features #{:sso-jwt}
      (mt/with-temporary-setting-values [jwt-identity-provider-uri nil
                                         jwt-shared-secret         nil
                                         jwt-group-mappings        {"idp-empty" []}]
        (is (not (str/includes? (status-out) "JWT group mappings")))))))

(deftest sign-in-status-two-factor-test
  (testing "the two-factor enforcement"
    (is (str/includes? (status-out) "- Two-factor authentication: enforcement off\n"))
    (mt/with-premium-features #{:multi-factor-auth}
      (mt/with-temporary-setting-values [mfa-enforcement :required]
        (is (str/includes? (status-out) "- Two-factor authentication: enforcement required\n"))))))

(deftest sign-in-status-ldap-group-mappings-test
  (testing "the LDAP group mappings, whose keys are distinguished names and not keywords"
    (mt/with-temporary-setting-values [ldap-host      "ldap.example.com"
                                       ldap-user-base "ou=people,dc=example,dc=org"]
      ;; The setter ignores nil, so `with-temporary-setting-values` cannot restore a mapping that was not set.
      (mt/with-temporary-raw-setting-values [ldap-group-mappings (json/encode {"cn=Admins,ou=groups,dc=example,dc=org"
                                                                               [(:id (perms/admin-group))]})]
        (let [out (status-out)]
          (is (str/includes? out "- LDAP: off, set up. `settings` with query \"ldap\" reads its settings"))
          (is (str/includes? out (str "LDAP group mappings: \"cn=Admins,ou=groups,dc=example,dc=org\" -> \""
                                      (:name (perms/admin-group)) "\""))))))))

(deftest sign-in-status-oidc-test
  (testing "an OIDC provider with group sync shows its fields that are not secret, and its group mappings"
    (mt/with-premium-features #{:sso-oidc}
      (mt/with-temporary-setting-values [oidc-providers
                                         [{:key           "okta-heron"
                                           :login-prompt  "Sign in with Okta"
                                           :enabled       true
                                           :issuer-uri    "https://heron.okta.example.com"
                                           :client-id     "client-id-heron-123"
                                           :client-secret "client-secret-heron-456"
                                           :group-sync    {:enabled         true
                                                           :group-attribute "groups"
                                                           :group-mappings  {"okta-admins" [(:id (perms/admin-group))]}}}]]
        (let [out (status-out)]
          (is (str/includes? out "- OIDC: on, set up. `settings` with query \"oidc\" reads its settings"))
          (is (str/includes? out (str "OIDC providers:\n"
                                      "- \"okta-heron\": on, button \"Sign in with Okta\", issuer URI "
                                      "\"https://heron.okta.example.com\", client ID set: yes, client secret set: yes\n"
                                      "  - Group sync: on, group attribute \"groups\"\n"
                                      "  - Its group mappings: \"okta-admins\" -> \"" (:name (perms/admin-group)) "\"")))
          (testing "it never shows the client ID or the client secret"
            (is (not (str/includes? out "client-id-heron-123")))
            (is (not (str/includes? out "client-secret-heron-456")))))))))

(deftest sign-in-status-oidc-issuer-credentials-test
  (testing "the issuer URI of an OIDC provider does not show a password or a token"
    (mt/with-premium-features #{:sso-oidc}
      (mt/with-temporary-raw-setting-values [oidc-providers
                                             (json/encode [{:key           "okta-heron"
                                                            :login-prompt  "Sign in with Okta"
                                                            :enabled       true
                                                            :issuer-uri    "https://me:pw-heron@okta.example.com/a?t=tok-heron"
                                                            :client-id     "id"
                                                            :client-secret "secret"}])]
        (let [out (status-out)]
          (is (str/includes? out "issuer URI \"https://okta.example.com/a?[not shown]\""))
          (is (not (str/includes? out "pw-heron")))
          (is (not (str/includes? out "tok-heron"))))))))

(deftest sign-in-status-saml-certificate-test
  (let [certificate (slurp "test_resources/sso/auth0-public-idp.cert")]
    (mt/with-premium-features #{:sso-saml}
      (mt/with-temporary-setting-values [saml-identity-provider-uri         "https://idp.example.com/saml"
                                         saml-identity-provider-certificate certificate
                                         saml-enabled                       true]
        (testing "it gives the end of validity of the identity provider certificate"
          (is (str/includes? (status-out) "SAML identity provider certificate: valid until 2032-02-05T21:00:23Z\n")))
        (testing (str "after that time, it says that the certificate expired, and ties it to a failed sign-in only "
                      "through a new certificate of the identity provider")
          (mt/with-clock #t "2032-03-01T00:00:00Z"
            (let [out (status-out)]
              (is (str/includes? out "2032-02-05T21:00:23Z, so it expired. Metabase does not check this date"))
              (is (str/includes? out "when SAML sign-in fails since about that date, that new certificate"))
              (is (str/includes? out "\"SAML response validation failed\""))
              (testing "and it rules the certificate out when a tenant or group message follows that line"
                (is (str/includes? out "the signature passed, so the certificate is not the cause"))))))))))

(deftest sign-in-status-unreadable-saml-certificate-test
  (testing "a certificate that Metabase cannot read"
    (mt/with-premium-features #{:sso-saml}
      (mt/with-temporary-setting-values [saml-identity-provider-uri "https://idp.example.com/saml"]
        ;; The setter refuses such a certificate, but an environment variable sets it with no check.
        (mt/with-temp-env-var-value! [mb-saml-identity-provider-certificate "not-a-certificate"]
          (is (str/includes? (status-out) (str "SAML identity provider certificate: set, but Metabase cannot read it "
                                               "as an X.509 certificate"))))))))

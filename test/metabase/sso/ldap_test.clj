(ns metabase.sso.ldap-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.premium-features.token-check :as token-check]
   [metabase.settings.core :as setting]
   [metabase.settings.models.setting.cache :as setting.cache]
   [metabase.sso.common :as common]
   [metabase.sso.ldap :as ldap]
   [metabase.sso.ldap-test-util :as ldap.test]
   [metabase.sso.ldap.default-implementation :as default-impl]
   [metabase.sso.ldap.settings :as ldap.settings]
   [metabase.sso.settings :as sso.settings]
   [metabase.test :as mt]
   [metabase.test.util :as tu]
   [metabase.test.util.dynamic-redefs :as dynamic-redefs])
  (:import
   (com.unboundid.ldap.sdk DN LDAPConnectionPool)))

(set! *warn-on-reflection* true)

;; See test_resources/ldap.ldif for fixtures

;; The connection test should pass with valid settings
(deftest connection-test
  (ldap.test/with-ldap-server!
    (testing "anonymous binds"
      (testing "successfully connect to IPv4 host"
        (is (= {:status :SUCCESS}
               (ldap/test-ldap-connection (ldap.test/get-ldap-details))))))
    (testing "invalid user search base"
      (is (= :ERROR
             (:status (ldap/test-ldap-connection (assoc (ldap.test/get-ldap-details)
                                                        :user-base "dc=example,dc=com"))))))
    (testing "invalid group search base"
      (is (= :ERROR
             (:status (ldap/test-ldap-connection (assoc (ldap.test/get-ldap-details) :group-base "dc=example,dc=com"))))))
    (testing "invalid bind DN"
      (is (= :ERROR
             (:status (ldap/test-ldap-connection (assoc (ldap.test/get-ldap-details) :bind-dn "cn=Not Directory Manager"))))))
    (testing "invalid bind password"
      (is (= :ERROR
             (:status (ldap/test-ldap-connection (assoc (ldap.test/get-ldap-details) :password "wrong"))))))
    (testing "basic get-connection works, will throw otherwise"
      (is (= nil
             (.close ^LDAPConnectionPool (#'ldap/get-connection)))))
    (testing "login should succeed"
      (is (true?
           (ldap/verify-password "cn=Directory Manager" "password"))))
    (testing "wrong password"
      (is (= false
             (ldap/verify-password "cn=Directory Manager" "wrongpassword"))))
    (testing "invalid DN fails"
      (is (= false
             (ldap/verify-password "cn=Nobody,ou=nowhere,dc=metabase,dc=com" "password"))))
    (testing "regular user login"
      (is (true?
           (ldap/verify-password "cn=Sally Brown,ou=People,dc=metabase,dc=com" "1234"))))
    (testing "fail regular user login with bad password"
      (is (= false
             (ldap/verify-password "cn=Sally Brown,ou=People,dc=metabase,dc=com" "password"))))
    (testing "password containing dollar signs succeeds (#15145)"
      (is (true?
           (ldap/verify-password "cn=Fred Taylor,ou=People,dc=metabase,dc=com", "pa$$word"))))))

(deftest verify-password-uses-the-server-that-found-the-user-test
  (testing "a save between finding a user and checking their password doesn't send the password to another server"
    (mt/with-premium-features #{}
      (ldap.test/with-ldap-server!
        (let [user (ldap/find-user "jsmith1")]
          (mt/with-temporary-setting-values [ldap-port 1]
            (is (true? (ldap/verify-password user "strongpassword")))
            (is (false? (ldap/verify-password user "wrong")))
            (is (thrown? Exception (ldap/verify-password (:dn user) "strongpassword"))
                "control: a bare DN is checked with the current settings"))
          (testing "the options stay out of the printed metadata"
            (is (not (str/includes? (binding [*print-meta* true] (pr-str user))
                                    (sso.settings/ldap-password))))))))))

(deftest test-connection-trust-store-test
  (mt/with-temp-env-var-value! [mb-ldap-security nil mb-ldap-trust-store nil]
    (mt/with-temporary-setting-values [ldap-security :ssl ldap-trust-store "old"]
      (mt/with-dynamic-fn-redefs [ldap/test-ldap-connection
                                  (fn [details]
                                    (is (= "new" (tu/on-other-thread #(sso.settings/ldap-trust-store! "new"))))
                                    (:trust-store (#'ldap/details->ldap-options details)))]
        (is (= "old" (ldap/test-current-ldap-details)))
        (is (= "new" (sso.settings/ldap-trust-store)))))))

(deftest ldap-enablement-and-directory-test
  (mt/with-temp-env-var-value! [mb-ldap-enabled nil mb-ldap-host nil]
    (mt/with-temporary-raw-setting-values [ldap-enabled "true" ldap-host "old"]
      (let [enabled? (mt/original-fn #'ldap.settings/ldap-enabled)
            host     (atom nil)]
        (mt/with-dynamic-fn-redefs [ldap.settings/ldap-enabled
                                    (fn []
                                      (let [enabled (enabled?)]
                                        (tu/on-other-thread #(setting/set-many! {:ldap-enabled false :ldap-host "new"}))
                                        enabled))
                                    ldap/find-user (fn [_] (reset! host (sso.settings/ldap-host)) nil)]
          (common/ldap-directory-user "someone"))
        (is (= "old" @host))
        (is (= "new" (sso.settings/ldap-host)))
        (is (false? (ldap.settings/ldap-enabled)))))))

(deftest ldap-lookup-policy-test
  (ldap.test/with-ldap-server!
    (let [checks   (atom 0)
          connect  (mt/original-fn #'ldap/do-with-ldap-connection)
          timeout! (fn [] (throw (ex-info "timeout read after connecting" {})))]
      (mt/with-dynamic-fn-redefs [ldap/do-with-ldap-connection
                                  (fn [options f]
                                    (mt/with-dynamic-fn-redefs [sso.settings/ldap-timeout-seconds timeout!]
                                      (connect options f)))]
        (let [user (binding [token-check/*token-features* (fn [] (swap! checks inc) #{})]
                     (ldap/find-user "jsmith1"))]
          (is (= 1 @checks))
          (is (true? (ldap/verify-password user "strongpassword"))))))))

(deftest find-user-uses-one-configuration-test
  (testing "the server a login connects to and where it searches, when a save lands between reading the two"
    (mt/with-premium-features #{}
      (mt/with-temp-env-var-value! [mb-ldap-host nil mb-ldap-user-base nil]
        (mt/discard-setting-changes [ldap-host ldap-user-base]
          (setting/set-many! {:ldap-host "old" :ldap-user-base "old"})
          (let [ldap-settings (dynamic-redefs/original-fn #'ldap/ldap-settings)
                used          (atom {})]
            (mt/with-dynamic-fn-redefs
              [ldap/do-with-ldap-connection (fn [options f]
                                              (swap! used assoc :host (get-in options [:host :address]))
                                              (f nil))
               ldap/find-user               (let [find-user (dynamic-redefs/original-fn #'ldap/find-user)]
                                              (fn
                                                ([username] (find-user username))
                                                ([_conn _username settings]
                                                 (swap! used assoc :user-base (:user-base settings))
                                                 nil)))
               ldap/ldap-settings           (fn []
                                              (tu/on-other-thread
                                               #(setting/set-many! {:ldap-host "new" :ldap-user-base "new"}))
                                              (ldap-settings))]
              (ldap/find-user "someone")
              (is (= {:host "old" :user-base "old"} @used))
              (is (= "new" (setting/get :ldap-user-base)) "the save landed"))))))))

(deftest group-mappings-are-current-test
  (testing "a login uses the group mappings that are stored, also when another instance saved only them"
    (mt/with-premium-features #{}
      (mt/with-temp-env-var-value! [mb-ldap-group-mappings nil]
        (mt/with-temporary-raw-setting-values [ldap-group-mappings "{}"]
          (sso.settings/ldap-group-mappings! {"cn=accounting,dc=metabase,dc=com" [1]})
          (setting/restore-cache!)
          (let [cache  (:cache (setting.cache/current-state))
                before @cache]
            (sso.settings/ldap-group-mappings! {"cn=accounting,dc=metabase,dc=com" [2]})
            ;; what another instance's cache still holds: that save stored no marker, so nothing tells it to reload
            (reset! cache before)
            (is (= [[2]] (vals (:group-mappings (ldap/ldap-settings)))))))))))

(deftest find-test
  ;; there are EE-specific versions of this test in [[metabase-enterprise.sso.integrations.ldap-test]]
  (mt/with-premium-features #{}
    (ldap.test/with-ldap-server!
      (testing "find by username"
        (is (= {:dn         "cn=John Smith,ou=People,dc=metabase,dc=com"
                :first-name "John"
                :last-name  "Smith"
                :email      "John.Smith@metabase.com"
                :groups     ["cn=Accounting,ou=Groups,dc=metabase,dc=com"]}
               (ldap/find-user "jsmith1"))))
      (testing "find by email"
        (is (= {:dn         "cn=John Smith,ou=People,dc=metabase,dc=com"
                :first-name "John"
                :last-name  "Smith"
                :email      "John.Smith@metabase.com"
                :groups     ["cn=Accounting,ou=Groups,dc=metabase,dc=com"]}
               (ldap/find-user "John.Smith@metabase.com"))))
      (testing "find by email, no groups"
        (is (= {:dn         "cn=Fred Taylor,ou=People,dc=metabase,dc=com"
                :first-name "Fred"
                :last-name  "Taylor"
                :email      "fred.taylor@metabase.com"
                :groups     ["cn=Accounting,ou=Groups,dc=metabase,dc=com"]}
               (ldap/find-user "fred.taylor@metabase.com"))))
      (testing "find by email, no givenName"
        (is (= {:dn         "cn=Jane Miller,ou=People,dc=metabase,dc=com"
                :first-name nil
                :last-name  "Miller"
                :email      "jane.miller@metabase.com"
                :groups     []}
               (ldap/find-user "jane.miller@metabase.com")))))
    ;; Test group lookups for directory servers that use the memberOf attribute overlay, such as Active Directory
    (ldap.test/with-active-directory-ldap-server!
      (testing "find user with one group using memberOf attribute"
        (is (= {:dn         "cn=John Smith,ou=People,dc=metabase,dc=com"
                :first-name "John"
                :last-name  "Smith"
                :email      "John.Smith@metabase.com"
                :groups     ["cn=Accounting,ou=Groups,dc=metabase,dc=com"]}
               (ldap/find-user "jsmith1"))))
      (testing "find user with two groups using memberOf attribute"
        (is (= {:dn         "cn=Sally Brown,ou=People,dc=metabase,dc=com"
                :first-name "Sally"
                :last-name  "Brown"
                :email      "sally.brown@metabase.com"
                :groups     ["cn=Accounting,ou=Groups,dc=metabase,dc=com",
                             "cn=Engineering,ou=Groups,dc=metabase,dc=com"]}
               (ldap/find-user "sbrown20")))))))

;; fetch-or-create-user-test removed - function ldap/fetch-or-create-user! no longer exists, moved to provider system

(deftest group-matching-test
  (testing "LDAP group matching should identify Metabase groups using DN equality rules"
    (mt/with-temporary-setting-values
      [ldap-group-mappings {"cn=accounting,ou=groups,dc=metabase,dc=com" [1 2]
                            "cn=shipping,ou=groups,dc=metabase,dc=com" [2 3]}]
      (is (= #{1 2 3}
             (#'default-impl/ldap-groups->mb-group-ids
              ["CN=Accounting,OU=Groups,DC=metabase,DC=com"
               "CN=Shipping,OU=Groups,DC=metabase,DC=com"]
              {:first-name-attribute "givenname"
               :last-name-attribute  "sn"
               :email-attribute      "mail"
               :sync-groups?         true
               :user-base            "dc=metabase,dc=com"
               :user-filter          "(uid={login})"
               :group-base           nil
               :membership-filter    "(member={dn})"
               :group-mappings       (sso.settings/ldap-group-mappings)}))))))

(deftest valid-group-mapping
  (testing "Validating that a group mapping DN can contain a forward slash when set as a keyword (#29629)"
    (mt/with-temporary-setting-values
      [ldap-group-mappings nil]
      (sso.settings/ldap-group-mappings! {(keyword "CN=People,OU=Security/Distribution Groups,DC=metabase,DC=com") []})
      (is (= {(DN. "CN=People,OU=Security/Distribution Groups,DC=metabase,DC=com") []}
             (sso.settings/ldap-group-mappings))))))

;; For hosts that do not support IPv6, the connection code will return an error
;; This isn't a failure of the code, it's a failure of the host.
(deftest ipv6-test
  (testing "successfully connect to IPv6 host"
    (let [actual (ldap.test/with-ldap-server!
                   (ldap/test-ldap-connection (assoc (ldap.test/get-ldap-details)
                                                     :host "[::1]")))]
      (if (= (:status actual) :ERROR)
        (is (re-matches #"An error occurred while attempting to connect to server \[::1].*" (:message actual)))
        (is (= {:status :SUCCESS} actual))))))

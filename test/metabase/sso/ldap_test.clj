(ns metabase.sso.ldap-test
  (:require
   [clj-ldap.client]
   [clojure.test :refer :all]
   [metabase.auth-identity.core :as auth-identity]
   [metabase.sso.ldap :as ldap]
   [metabase.sso.ldap-test-util :as ldap.test]
   [metabase.sso.ldap.default-implementation :as default-impl]
   [metabase.sso.providers.ldap]
   [metabase.sso.settings :as sso.settings]
   [metabase.test :as mt]
   [toucan2.core :as t2])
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

(deftest multi-valued-attributes-test
  (testing "LDAP login succeeds when givenName, sn, mail, or uid contain multiple values (#90631)"
    (mt/with-premium-features #{}
      (mt/with-model-cleanup [:model/User]
        (ldap.test/with-ldap-server!
          (ldap/with-ldap-connection [conn]
            (clj-ldap.client/add conn "cn=Taro Yamada,ou=People,dc=metabase,dc=com"
                                 {:objectClass  ["top" "person" "organizationalPerson" "inetOrgPerson"]
                                  :cn           "Taro Yamada"
                                  :uid          ["tyamada" "tyamada_alt"]
                                  :givenName    ["太郎" "Taro"]
                                  :sn           ["山田" "Yamada"]
                                  :mail         ["taro.yamada@metabase.com" "taro.alt@metabase.com"]
                                  :userPassword "secret"}))
          (is (= {:dn         "cn=Taro Yamada,ou=People,dc=metabase,dc=com"
                  :first-name "太郎"
                  :last-name  "山田"
                  :email      "taro.yamada@metabase.com"
                  :groups     []}
                 (ldap/find-user "tyamada")))
          (let [result (auth-identity/login! :provider/ldap
                                             {:username    "tyamada"
                                              :password    "secret"
                                              :device-info {:device_id          "test-device"
                                                            :device_description "Test Device"
                                                            :ip_address         "127.0.0.1"
                                                            :embedded           false
                                                            :token_exchange     false}})]
            (is (true? (:success? result)))
            (is (= {:first_name "太郎"
                    :last_name  "山田"
                    :email      "taro.yamada@metabase.com"}
                   (select-keys (t2/select-one [:model/User :first_name :last_name :email]
                                               :id (get-in result [:user :id]))
                                [:first_name :last_name :email]))))))))
  (testing "blank or empty multi-valued attributes are skipped cleanly"
    (ldap.test/with-ldap-server!
      (ldap/with-ldap-connection [conn]
        (is (= {:dn         "cn=Taro Yamada,ou=People,dc=metabase,dc=com"
                :first-name "Taro"
                :last-name  nil
                :email      "taro@metabase.com"
                :groups     nil}
               (default-impl/ldap-search-result->user-info
                conn
                {"dn"        "cn=Taro Yamada,ou=People,dc=metabase,dc=com"
                 "uid"       #{"tyamada"}
                 "givenname" [" " "Taro"]
                 "sn"        []
                 "mail"      #{"taro@metabase.com"}}
                (assoc (ldap/ldap-settings) :sync-groups? false)
                "(member={dn})")))))))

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

(ns metabase-enterprise.security-center.health-checks-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.security-center.health-checks :as health-checks]
   [metabase-enterprise.security-center.settings :as settings]
   [metabase.app-db.cluster-lock :as cluster-lock]
   [metabase.config.core :as config]
   [metabase.permissions.core :as perms]
   [metabase.security-center.schema :as security-center.schema]
   [metabase.test :as mt]
   [metabase.util.encryption :as encryption]
   [metabase.util.i18n :refer [deferred-tru]]
   [metabase.util.malli.registry :as mr]))

(set! *warn-on-reflection* true)

(defn- fake-check
  "A registry entry for the tests, with `overrides` on top. Passes with one item unless told otherwise."
  [& {:as overrides}]
  (merge {:id                :https-redirect
          :severity          :medium
          :title             (deferred-tru "Requests are redirected to HTTPS")
          :description       (deferred-tru "Plain HTTP exposes sessions.")
          :remediation       (deferred-tru "Turn on the redirect in Admin settings.")
          :docs-page         "configuring-metabase/settings"
          :requires-restart? false
          :applicable?       (constantly true)
          :run               (constantly [{:status :pass, :message "Redirect to HTTPS is on"}])}
         overrides))

(deftest ^:parallel registry-test
  (testing "every registered check is keyed by its own id and matches the entry schema"
    (doseq [[id entry] @#'health-checks/checks]
      (is (= id (:id entry)))
      (is (mr/validate ::health-checks/entry entry))))
  (testing "an entry registered under another id fails at load time"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"registered under"
                          (#'health-checks/validated-registry {:sso-login (fake-check)}))))
  (testing "an entry outside the schema fails at load time"
    (is (thrown? clojure.lang.ExceptionInfo
                 (#'health-checks/validated-registry {:https-redirect (fake-check :severity :urgent)})))))

(deftest accessors-test
  (let [redirect (fake-check)
        sso      (fake-check :id :sso-login)]
    (with-redefs [health-checks/checks {:https-redirect redirect, :sso-login sso}]
      (is (= [redirect sso] (health-checks/all-checks)))
      (is (= [:https-redirect :sso-login] (health-checks/check-ids)))
      (is (= sso (health-checks/check-by-id :sso-login)))
      (is (nil? (health-checks/check-by-id :mfa-required))))))

(deftest ^:parallel status-of-test
  (testing "any item fails → fail"
    (is (= :fail (health-checks/status-of [{:status :pass} {:status :unknown} {:status :fail}]))))
  (testing "else any item unknown → unknown"
    (is (= :unknown (health-checks/status-of [{:status :pass} {:status :unknown}]))))
  (testing "else pass"
    (is (= :pass (health-checks/status-of [{:status :pass} {:status :pass}])))))

(deftest ^:parallel applicable-test
  (is (true? (health-checks/applicable? (fake-check :applicable? (constantly true)))))
  (is (false? (health-checks/applicable? (fake-check :applicable? (constantly false)))))
  (testing "a throw counts as applicable, and is logged"
    (mt/with-log-messages-for-level [messages [metabase-enterprise.security-center.health-checks :error]]
      (is (true? (health-checks/applicable? (fake-check :applicable? #(throw (ex-info "boom" {}))))))
      (is (=? [{:level :error, :message #"Health check https-redirect could not tell whether it applies"}]
              (messages))))))

(deftest ^:parallel run-check-test
  (testing "the response is a HealthCheck, with the texts as strings"
    (let [response (health-checks/run-check (fake-check))]
      (is (mr/validate ::security-center.schema/health-check response))
      (is (=? {:id               :https-redirect
               :severity         :medium
               :title            "Requests are redirected to HTTPS"
               :description      "Plain HTTP exposes sessions."
               :remediation      "Turn on the redirect in Admin settings."
               :docs             {:page "configuring-metabase/settings"}
               :requires_restart false
               :status           :pass
               :checked_at       java.time.OffsetDateTime
               :items            [{:status :pass, :message "Redirect to HTTPS is on"}]}
              response))
      (is (not (contains? (:docs response) :anchor)))))
  (testing "the docs anchor is returned when the entry has one"
    (is (= {:page "configuring-metabase/environment-variables", :anchor "mb_session_secret_key"}
           (:docs (health-checks/run-check (fake-check :docs-page   "configuring-metabase/environment-variables"
                                                       :docs-anchor "mb_session_secret_key"))))))
  (testing "the status follows the items"
    (is (= :fail (:status (health-checks/run-check (fake-check :run (constantly [{:status :pass} {:status :fail}]))))))
    (is (= :unknown (:status (health-checks/run-check (fake-check :run (constantly [{:status :unknown}])))))))
  (testing "a check that throws comes back as unknown with the error's message, and is logged"
    (mt/with-log-messages-for-level [messages [metabase-enterprise.security-center.health-checks :error]]
      (let [response (health-checks/run-check (fake-check :run #(throw (ex-info "the setting is unreadable" {}))))]
        (is (mr/validate ::security-center.schema/health-check response))
        (is (= :unknown (:status response)))
        (is (= [{:status :unknown, :message "Couldn't run this check. Check the server logs for the underlying error."}]
               (:items response))))
      (is (=? [{:level :error, :message "Health check https-redirect failed"}]
              (messages)))))
  (testing "a check that returns no items comes back as unknown"
    (let [response (health-checks/run-check (fake-check :run (constantly [])))]
      (is (= :unknown (:status response)))
      (is (=? [{:status :unknown, :message string?}] (:items response)))))
  (testing "a check that returns an item outside the schema comes back as unknown"
    (let [response (health-checks/run-check (fake-check :run (constantly [{:status :error}])))]
      (is (= :unknown (:status response)))
      (is (mr/validate ::security-center.schema/health-check response)))))

;;; The registered checks

(defn- run-check-by-id
  [id]
  (health-checks/run-check (health-checks/check-by-id id)))

(deftest run-check-locale-test
  (testing "the texts follow the user's locale"
    (mt/with-mock-i18n-bundles! {"es" {:messages {"Requests are redirected to HTTPS" ["Las peticiones se redirigen a HTTPS"]}}}
      (mt/with-user-locale "es"
        (is (= "Las peticiones se redirigen a HTTPS"
               (:title (health-checks/run-check (fake-check))))))
      (mt/with-user-locale "en"
        (is (= "Requests are redirected to HTTPS"
               (:title (health-checks/run-check (fake-check)))))))))

(deftest registered-checks-test
  (testing "every registered check applies or not, and answers within the schema"
    (doseq [check (health-checks/all-checks)]
      (testing (:id check)
        (is (boolean? (health-checks/applicable? check)))
        (is (mr/validate ::security-center.schema/health-check (health-checks/run-check check)))))))

;;; The env var checks

(deftest encryption-secret-key-test
  (is (true? (health-checks/applicable? (health-checks/check-by-id :encryption-secret-key))))
  (testing "passes when MB_ENCRYPTION_SECRET_KEY is set"
    (mt/with-dynamic-fn-redefs [encryption/default-encryption-enabled? (constantly true)]
      (is (=? {:status :pass, :items [{:status :pass, :message "MB_ENCRYPTION_SECRET_KEY is set"}]}
              (run-check-by-id :encryption-secret-key)))))
  (testing "fails when it is not set"
    (mt/with-dynamic-fn-redefs [encryption/default-encryption-enabled? (constantly false)]
      (is (=? {:status :fail, :items [{:status :fail, :message "MB_ENCRYPTION_SECRET_KEY is not set"}]}
              (run-check-by-id :encryption-secret-key))))))

(deftest session-secret-key-test
  (is (true? (health-checks/applicable? (health-checks/check-by-id :session-secret-key))))
  (testing "passes when MB_SESSION_SECRET_KEY is set, and the response does not contain the value"
    (mt/with-temp-env-var-value! [mb-session-secret-key "s3cret-session-key"]
      (let [response (run-check-by-id :session-secret-key)]
        (is (=? {:status :pass, :items [{:status :pass, :message "MB_SESSION_SECRET_KEY is set"}]}
                response))
        (is (not (str/includes? (pr-str response) "s3cret-session-key"))))))
  (testing "fails when it is not set"
    (mt/with-temp-env-var-value! [mb-session-secret-key nil]
      (is (=? {:status :fail, :items [{:status :fail, :message "MB_SESSION_SECRET_KEY is not set"}]}
              (run-check-by-id :session-secret-key))))))

(deftest legacy-startup-encryption-test
  (is (true? (health-checks/applicable? (health-checks/check-by-id :legacy-startup-encryption))))
  (testing "passes when MB_DISABLE_LEGACY_STARTUP_ENCRYPTION is true"
    (mt/with-temp-env-var-value! [mb-disable-legacy-startup-encryption "true"]
      (is (=? {:status :pass, :items [{:status :pass, :message "MB_DISABLE_LEGACY_STARTUP_ENCRYPTION is true"}]}
              (run-check-by-id :legacy-startup-encryption)))))
  (testing "fails when it is false"
    (mt/with-temp-env-var-value! [mb-disable-legacy-startup-encryption "false"]
      (is (=? {:status :fail, :items [{:status :fail, :message "MB_DISABLE_LEGACY_STARTUP_ENCRYPTION is not true"}]}
              (run-check-by-id :legacy-startup-encryption)))))
  (testing "fails when it is not set"
    (mt/with-temp-env-var-value! [mb-disable-legacy-startup-encryption nil]
      (is (= :fail (:status (run-check-by-id :legacy-startup-encryption)))))))

;;; The HTTPS checks

(deftest https-site-url-test
  (is (true? (health-checks/applicable? (health-checks/check-by-id :https-site-url))))
  (testing "passes when the site URL starts with https:"
    (mt/with-temporary-setting-values [site-url "https://metabase.example.com"]
      (is (=? {:status :pass, :items [{:status :pass, :message "Site URL starts with https:"}]}
              (run-check-by-id :https-site-url)))))
  (testing "fails when the site URL starts with http:"
    (mt/with-temporary-setting-values [site-url "http://metabase.example.com"]
      (is (=? {:status :fail, :items [{:status :fail, :message "Site URL does not start with https:"}]}
              (run-check-by-id :https-site-url)))))
  (testing "fails when the site URL is not set"
    (mt/with-temporary-setting-values [site-url nil]
      (is (=? {:status :fail, :items [{:status :fail, :message "Site URL is not set"}]}
              (run-check-by-id :https-site-url))))))

(deftest https-redirect-test
  (is (true? (health-checks/applicable? (health-checks/check-by-id :https-redirect))))
  (testing "passes when the redirect is on"
    (mt/with-temporary-setting-values [site-url                       "https://metabase.example.com"
                                       redirect-all-requests-to-https true]
      (is (=? {:status :pass, :items [{:status :pass, :message "Redirect to HTTPS is on"}]}
              (run-check-by-id :https-redirect)))))
  (testing "fails when the redirect is off"
    (mt/with-temporary-setting-values [redirect-all-requests-to-https false]
      (is (=? {:status :fail, :items [{:status :fail, :message "Redirect to HTTPS is off"}]}
              (run-check-by-id :https-redirect))))))

;;; The SSO and SCIM checks

(def ^:private jwt-configured-settings
  "The settings that make JWT configured, next to `jwt-enabled`."
  {:jwt-shared-secret         (apply str (repeat 64 "a"))
   :jwt-identity-provider-uri "https://idp.example.com"})

(deftest sso-login-test
  (is (true? (health-checks/applicable? (health-checks/check-by-id :sso-login))))
  (testing "passes with one item per provider that is on"
    (mt/with-premium-features #{:sso-jwt}
      (mt/with-temporary-setting-values [jwt-enabled               true
                                         jwt-shared-secret         (:jwt-shared-secret jwt-configured-settings)
                                         jwt-identity-provider-uri (:jwt-identity-provider-uri jwt-configured-settings)]
        (is (=? {:status :pass, :items [{:status :pass, :message "JWT is on"}]}
                (run-check-by-id :sso-login))))))
  (testing "fails when none of SAML, OIDC and JWT is on"
    (mt/with-premium-features #{:sso-jwt}
      (mt/with-temporary-setting-values [jwt-enabled false]
        (is (=? {:status :fail, :items [{:status :fail, :message "None of SAML, OIDC or JWT is on"}]}
                (run-check-by-id :sso-login))))))
  (testing "a provider that is on but not configured reads as off"
    (mt/with-premium-features #{:sso-jwt}
      (mt/with-temporary-setting-values [jwt-enabled true, jwt-shared-secret nil]
        (is (= :fail (:status (run-check-by-id :sso-login)))))))
  (testing "a provider whose feature is not in the token reads as off"
    (mt/with-premium-features #{:sso-jwt}
      (mt/with-temporary-setting-values [jwt-enabled               true
                                         jwt-shared-secret         (:jwt-shared-secret jwt-configured-settings)
                                         jwt-identity-provider-uri (:jwt-identity-provider-uri jwt-configured-settings)]
        (mt/with-premium-features #{}
          (is (= :fail (:status (run-check-by-id :sso-login)))))))))

(deftest scim-provisioning-test
  (testing "applies only with the :scim feature"
    (mt/with-premium-features #{:scim}
      (is (true? (health-checks/applicable? (health-checks/check-by-id :scim-provisioning)))))
    (mt/with-premium-features #{}
      (is (false? (health-checks/applicable? (health-checks/check-by-id :scim-provisioning))))))
  (mt/with-premium-features #{:scim}
    (testing "passes when SCIM is on"
      (mt/with-temporary-setting-values [scim-enabled true]
        (is (=? {:status :pass, :items [{:status :pass, :message "SCIM is on"}]}
                (run-check-by-id :scim-provisioning)))))
    (testing "fails when SCIM is off"
      (mt/with-temporary-setting-values [scim-enabled false]
        (is (=? {:status :fail, :items [{:status :fail, :message "SCIM is off"}]}
                (run-check-by-id :scim-provisioning)))))))

;;; The mfa-required check

(deftest mfa-required-test
  (testing "applies with the :multi-factor-auth feature when password or LDAP login is on"
    (mt/with-premium-features #{:multi-factor-auth}
      (is (true? (health-checks/applicable? (health-checks/check-by-id :mfa-required)))))
    (mt/with-premium-features #{}
      (is (false? (health-checks/applicable? (health-checks/check-by-id :mfa-required)))))
    (testing "and is hidden when password and LDAP login are both off"
      (mt/with-premium-features #{:multi-factor-auth :sso-jwt :disable-password-login}
        ;; password login reads as off only when an SSO provider is configured and on
        (mt/with-temporary-setting-values [jwt-enabled               true
                                           jwt-shared-secret         (apply str (repeat 64 "a"))
                                           jwt-identity-provider-uri "https://idp.example.com"
                                           enable-password-login     false
                                           ldap-enabled              false]
          (is (false? (health-checks/applicable? (health-checks/check-by-id :mfa-required))))))))
  (mt/with-premium-features #{:multi-factor-auth}
    (testing "passes when 2FA is required"
      (mt/with-temporary-setting-values [mfa-enforcement :required, mfa-requirement-deadline nil]
        (is (=? {:status :pass, :items [{:status :pass, :message "2FA is required"}]}
                (run-check-by-id :mfa-required)))))
    (testing "fails when 2FA is optional"
      (mt/with-temporary-setting-values [mfa-enforcement :optional]
        (is (=? {:status :fail, :items [{:status :fail, :message "2FA is not required"}]}
                (run-check-by-id :mfa-required)))))))

;;; The all-users-permissions check

(deftest all-users-permissions-test
  (is (true? (health-checks/applicable? (health-checks/check-by-id :all-users-permissions))))
  (let [group-id (:id (perms/all-users-group))]
    (testing "passes with two items when All Users can neither curate Our analytics nor query a database"
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-no-data-perms-for-all-users!
          (is (=? {:status :pass
                   :items  [{:status      :pass
                             :message     "All Users can't curate Our analytics"
                             :entity_type :collection
                             :entity_id   "root"
                             :entity_name "Our analytics"}
                            {:status      :pass
                             :message     "All Users can't query any database"
                             :entity_type :group
                             :entity_id   group-id
                             :entity_name "All Users"}]}
                  (run-check-by-id :all-users-permissions))))))
    (testing "fails on the collection item when All Users can curate Our analytics"
      (mt/with-no-data-perms-for-all-users!
        (is (=? {:status :fail
                 :items  [{:status :fail, :message "All Users can curate Our analytics", :entity_id "root"}
                          {:status :pass}]}
                (run-check-by-id :all-users-permissions)))))
    (testing "fails with one database item per database All Users can query"
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-temp [:model/Database {warehouse-id :id} {:name "Warehouse"}]
          (let [{:keys [status items]} (run-check-by-id :all-users-permissions)
                database-items          (filter #(= :database (:entity_type %)) items)]
            (is (= :fail status))
            (is (=? {:status :pass, :entity_type :collection} (first items)))
            (is (every? #(= :fail (:status %)) database-items))
            (is (contains? (set database-items)
                           {:status      :fail
                            :message     "All Users can query Warehouse"
                            :entity_type :database
                            :entity_id   warehouse-id
                            :entity_name "Warehouse"}))
            (is (= (count database-items) (count (set (map :entity_id database-items))))
                "one item per database")))
        (testing "not for the Sample Database"
          (mt/with-no-data-perms-for-all-users!
            (mt/with-temp [:model/Database {sample-id :id} {:name "Sample Database", :engine :h2, :details {}, :is_sample true}]
              (perms/set-database-permission! group-id sample-id :perms/create-queries :query-builder)
              (is (=? {:status :pass
                       :items  [{:status :pass}
                                {:status :pass, :message "All Users can't query any database"}]}
                      (run-check-by-id :all-users-permissions))))))
        (testing "also for query access on one table only"
          (mt/with-no-data-perms-for-all-users!
            (perms/set-table-permission! group-id (mt/id :venues) :perms/create-queries :query-builder)
            (is (=? {:status :fail
                     :items  [{:status :pass}
                              {:status      :fail
                               :message     "All Users can query test-data (h2)"
                               :entity_type :database
                               :entity_id   (mt/id)
                               :entity_name "test-data (h2)"}]}
                    (run-check-by-id :all-users-permissions)))))))))

;;; The supported-version check

(def ^:private version-info
  "A version feed with three majors, one of them past end of life."
  {:major_version_support [{:major 65, :released "2026-10-12", :lts false, :eol "2027-01-01"}
                           {:major 64, :released "2026-09-16", :lts true,  :eol "2027-12-01"}
                           {:major 63, :released "2026-07-07", :lts false, :eol "2026-11-01"}]})

(defn- supported-version-with-major
  [major]
  (mt/with-dynamic-fn-redefs [config/current-major-version (constantly major)]
    (run-check-by-id :supported-version)))

(deftest supported-version-test
  (is (true? (health-checks/applicable? (health-checks/check-by-id :supported-version))))
  (testing "unknown when Check for updates is off"
    (mt/with-temporary-setting-values [check-for-updates false]
      (is (=? {:status :unknown, :items [{:status :unknown, :message "Turn on Check for updates so Metabase can see when your version reaches end of life"}]}
              (run-check-by-id :supported-version)))))
  (testing "unknown before the first fetch"
    (mt/with-temporary-setting-values [check-for-updates true, version-info-last-checked nil]
      (is (=? {:status :unknown, :items [{:status :unknown, :message "Version info hasn't been fetched yet"}]}
              (run-check-by-id :supported-version)))))
  (mt/with-temporary-setting-values [check-for-updates         true
                                     version-info-last-checked #t "2026-11-03T10:00:00Z"]
    (testing "unknown when the last fetch failed and left no version info"
      (mt/with-temporary-setting-values [version-info {}]
        (is (=? {:status :unknown, :items [{:status :unknown, :message #"Couldn't fetch version info from static.metabase.com.*"}]}
                (supported-version-with-major 64)))))
    (mt/with-temporary-setting-values [version-info version-info]
      (testing "unknown for a build without a major version"
        (is (=? {:status :unknown, :items [{:status :unknown, :message "Can't tell the version of this build"}]}
                (supported-version-with-major nil))))
      (testing "passes for a version newer than every version in the feed"
        (is (=? {:status :pass, :items [{:status :pass, :message "Version 70 is newer than every version in the version info"}]}
                (supported-version-with-major 70))))
      (testing "fails for a version older than every version in the feed"
        (is (=? {:status :fail, :items [{:status :fail, :message "Version 50 is older than every version in the version info"}]}
                (supported-version-with-major 50))))
      (testing "fails for a version past its end of life"
        (is (=? {:status :fail, :items [{:status :fail, :message "Version 63 reached end of life on 2026-11-01"}]}
                (supported-version-with-major 63))))
      (testing "passes for a version before its end of life"
        (is (=? {:status :pass, :items [{:status :pass, :message "Version 64 is supported until 2027-12-01"}]}
                (supported-version-with-major 64)))))
    (testing "unknown for a version the feed skips"
      (mt/with-temporary-setting-values [version-info (update version-info :major_version_support
                                                              (fn [support] (remove #(= 64 (:major %)) support)))]
        (is (=? {:status :unknown, :items [{:status :unknown, :message "Version 64 is not in the version info"}]}
                (supported-version-with-major 64)))))))

;;; Background checks

(defn- background-check
  "A background check for the tests. `refresh` returns the result to store; `:run` turns the stored result into one
  item, or reports that nothing is stored yet."
  [refresh & {:as overrides}]
  (fake-check (merge {:id      :supported-version
                      :refresh refresh
                      :run     #(if-let [{:keys [status message]} (health-checks/stored-result :supported-version)]
                                  [{:status (keyword status), :message message}]
                                  [{:status :unknown, :message "Not checked yet"}])}
                     overrides)))

(defn- writable-refresh
  "A refresh that counts its calls in `calls` and finds a writable database."
  [calls]
  (fn []
    (swap! calls inc)
    {:status :fail, :message "The connection user can write"}))

(deftest refresh-and-run-checks-test
  (mt/with-premium-features #{:admin-security-center}
    (mt/with-temporary-setting-values [security-center-health-check-results nil]
      (let [calls (atom 0)]
        (with-redefs [health-checks/checks {:supported-version (background-check (writable-refresh calls))
                                            :https-redirect    (fake-check)}]
          (testing "before the first refresh, the background check has no stored result"
            (is (=? [{:id :https-redirect}
                     {:id :supported-version, :status :unknown, :items [{:message "Not checked yet"}]}]
                    (health-checks/run-checks)))
            (is (true? (health-checks/background-check-without-result?))))
          (testing "refreshes the background check, then runs every check"
            (is (=? [{:id :https-redirect, :status :pass}
                     {:id :supported-version, :status :fail, :items [{:message "The connection user can write"}]}]
                    (health-checks/refresh-and-run-checks)))
            (is (= 1 @calls))
            (is (false? (health-checks/background-check-without-result?))))
          (testing "a run without a refresh reads the stored result, with the time of the refresh"
            (let [stored-at (t/offset-date-time (get-in (settings/security-center-health-check-results)
                                                        [:supported-version :checked_at]))
                  [_ check] (health-checks/run-checks)]
              (is (=? {:status :fail, :items [{:message "The connection user can write"}]} check))
              (is (t/= stored-at (:checked_at check)))
              (is (= 1 @calls) "GET-style runs do not refresh"))))))))

(deftest refresh-that-throws-keeps-the-stored-result-test
  (mt/with-premium-features #{:admin-security-center}
    (mt/with-temporary-setting-values [security-center-health-check-results nil]
      (with-redefs [health-checks/checks {:supported-version (background-check (writable-refresh (atom 0)))}]
        (health-checks/refresh-and-run-checks))
      (with-redefs [health-checks/checks {:supported-version
                                          (background-check #(throw (ex-info "the database is gone" {})))}]
        (is (=? [{:status :fail, :items [{:message "The connection user can write"}]}]
                (health-checks/refresh-and-run-checks)))))))

(deftest refresh-that-times-out-keeps-the-stored-result-test
  (mt/with-premium-features #{:admin-security-center}
    (mt/with-temporary-setting-values [security-center-health-check-results nil]
      (with-redefs [health-checks/checks {:supported-version (background-check (writable-refresh (atom 0)))}]
        (health-checks/refresh-and-run-checks))
      (with-redefs [health-checks/refresh-timeout-ms 100
                    health-checks/checks             {:supported-version
                                                      (background-check #(do (Thread/sleep 5000)
                                                                             {:status :pass, :message "Read-only"}))}]
        (is (=? [{:status :fail, :items [{:message "The connection user can write"}]}]
                (health-checks/refresh-and-run-checks)))))))

(deftest refresh-skips-a-check-that-does-not-apply-test
  (mt/with-premium-features #{:admin-security-center}
    (mt/with-temporary-setting-values [security-center-health-check-results nil]
      (let [calls (atom 0)]
        (with-redefs [health-checks/checks {:supported-version (background-check (writable-refresh calls)
                                                                                 :applicable? (constantly false))}]
          (is (= [] (health-checks/refresh-and-run-checks)))
          (is (zero? @calls))
          (is (false? (health-checks/background-check-without-result?))
              "a background check that does not apply needs no result"))))))

(deftest refresh-keeps-the-results-of-other-checks-test
  (mt/with-premium-features #{:admin-security-center}
    (mt/with-temporary-setting-values [security-center-health-check-results {:https-redirect {:result     {:n 1}
                                                                                              :checked_at "2026-11-01T00:00:00Z"}}]
      (with-redefs [health-checks/checks {:supported-version (background-check (writable-refresh (atom 0)))}]
        (health-checks/refresh-and-run-checks)
        (is (= {:n 1} (health-checks/stored-result :https-redirect)))
        (is (= {:status "fail", :message "The connection user can write"}
               (health-checks/stored-result :supported-version))
            "the stored result is read back from JSON: keywords that are values come back as strings")))))

(deftest refreshing-test
  (mt/with-premium-features #{:admin-security-center}
    (mt/with-temporary-setting-values [security-center-health-check-results              nil
                                       security-center-health-check-refresh-started-at nil]
      (let [during (atom nil)]
        (with-redefs [health-checks/checks {:supported-version
                                            (background-check
                                             (fn []
                                               (reset! during {:refreshing? (health-checks/refreshing?)
                                                               :started-at  (settings/security-center-health-check-refresh-started-at)})
                                               ((writable-refresh (atom 0)))))}]
          (is (false? (health-checks/refreshing?)))
          (health-checks/refresh-and-run-checks)
          (testing "while the refresh runs, it is refreshing and its start time is stored"
            (is (=? {:refreshing? true, :started-at some?} @during)))
          (testing "the end of the refresh clears its start time"
            (is (nil? (settings/security-center-health-check-refresh-started-at)))
            (is (false? (health-checks/refreshing?)))))))))

(deftest refreshing-elsewhere-test
  (mt/with-premium-features #{:admin-security-center}
    (testing "a start time stored by another node counts as refreshing"
      (mt/with-temporary-setting-values [security-center-health-check-refresh-started-at (t/offset-date-time)]
        (is (true? (health-checks/refreshing?)))))
    (testing "a start time older than an hour is a refresh that never ended, not a running one"
      (mt/with-temporary-setting-values [security-center-health-check-refresh-started-at (t/minus (t/offset-date-time) (t/hours 2))]
        (is (false? (health-checks/refreshing?)))))))

(defn- lock-timeout
  "Throws what the cluster lock throws when another process holds `lock-name` past the timeout."
  [lock-name]
  (fn [_opts _thunk]
    (throw (ex-info (str "Failed to obtain cluster lock: " lock-name) {:lock-names [lock-name]}))))

;; On H2 the cluster lock waits for the lock instead of timing out, so these tests replace the lock to show what
;; another process that holds it does.
(deftest refresh-lock-held-elsewhere-test
  (mt/with-premium-features #{:admin-security-center}
    (mt/with-temporary-setting-values [security-center-health-check-results nil]
      (let [calls (atom 0)]
        (with-redefs [health-checks/checks {:supported-version (background-check (writable-refresh calls))}]
          (health-checks/refresh-and-run-checks)
          (testing "when another process holds the refresh lock, the checks run on the stored result without a refresh"
            (mt/with-dynamic-fn-redefs [cluster-lock/do-with-detached-cluster-lock
                                        (lock-timeout "metabase-enterprise.security-center.health-checks/refresh-lock")]
              (is (=? [{:status :fail, :items [{:message "The connection user can write"}]}]
                      (health-checks/refresh-and-run-checks)))
              (is (= 1 @calls))))
          (testing "a timeout on another lock propagates"
            (mt/with-dynamic-fn-redefs [cluster-lock/do-with-detached-cluster-lock (lock-timeout "metabase/other-lock")]
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"metabase/other-lock"
                                    (health-checks/refresh-and-run-checks)))
              (is (= 1 @calls)))))))))

(deftest refresh-skips-a-recent-refresh-test
  (mt/with-premium-features #{:admin-security-center}
    (let [calls (atom 0)]
      (with-redefs [health-checks/checks {:supported-version (background-check (writable-refresh calls))}]
        (mt/with-temporary-setting-values [security-center-health-check-results nil]
          (testing "without a stored result, the refresh runs"
            (health-checks/refresh-and-run-checks {:skip-if-refreshed-within (t/minutes 5)})
            (is (= 1 @calls)))
          (testing "a stored result newer than the duration skips the refresh"
            (is (=? [{:status :fail, :items [{:message "The connection user can write"}]}]
                    (health-checks/refresh-and-run-checks {:skip-if-refreshed-within (t/minutes 5)})))
            (is (= 1 @calls)))
          (testing "without the option, a recent result does not skip the refresh"
            (health-checks/refresh-and-run-checks)
            (is (= 2 @calls))))
        (mt/with-temporary-setting-values [security-center-health-check-results
                                           {:supported-version {:result     {:status "pass", :message "Read-only"}
                                                                :checked_at "2026-01-01T00:00:00Z"}}]
          (testing "a stored result older than the duration does not skip the refresh"
            (is (=? [{:status :fail}]
                    (health-checks/refresh-and-run-checks {:skip-if-refreshed-within (t/minutes 5)})))
            (is (= 3 @calls))))
        (testing "the duration must be a java.time.Duration"
          (is (thrown? clojure.lang.ExceptionInfo
                       (health-checks/refresh-and-run-checks {:skip-if-refreshed-within 300}))))))))

(ns metabase-enterprise.security-center.api-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase-enterprise.security-center.fetch :as fetch]
   [metabase-enterprise.security-center.health-check.checks :as health-checks]
   [metabase-enterprise.security-center.health-check.runner :as runner]
   [metabase-enterprise.security-center.health-check.task :as run-health-checks]
   [metabase-enterprise.security-center.health-check.util :as health-check.util]
   [metabase-enterprise.security-center.matching :as matching]
   [metabase-enterprise.security-center.notification :as notification]
   [metabase-enterprise.security-center.settings :as settings]
   [metabase.api.macros :as api.macros]
   [metabase.config.core :as config]
   [metabase.global-system.system :as system]
   [metabase.global-system.test-util :as global-system.tu]
   [metabase.permissions.core :as perms]
   [metabase.premium-features.core :as premium-features]
   [metabase.premium-features.token-check :as token-check]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.util :as tu]
   [metabase.util :as u]
   [metabase.util.i18n :refer [deferred-tru]]
   [metabase.util.json :as json]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :test-users))

(def ^:private test-advisories
  "Default test advisories covering different severities and match statuses."
  [{:advisory_id       "SC-0000-001"
    :severity          "critical"
    :title             "Test Critical Advisory"
    :description       "Critical vulnerability in serialization."
    :remediation       "Upgrade to fix."
    :affected_versions [{"min" "1.50.0" "fixed" "1.58.0"}]
    :match_status      "active"
    :published_at      #t "2026-03-24T00:00:00Z"
    :updated_at        #t "2026-03-24T00:00:00Z"}
   {:advisory_id       "SC-0000-002"
    :severity          "high"
    :title             "Test High Advisory"
    :description       "SQL injection in Redshift driver."
    :remediation       "Upgrade to fix."
    :affected_versions [{"min" "1.54.0" "fixed" "1.58.8"}]
    :match_status      "resolved"
    :published_at      #t "2026-03-20T00:00:00Z"
    :updated_at        #t "2026-03-20T00:00:00Z"}
   {:advisory_id       "SC-0000-003"
    :severity          "medium"
    :title             "Test Medium Advisory"
    :description       "GeoJSON SSRF."
    :remediation       "Upgrade to fix."
    :affected_versions [{"min" "1.50.0" "fixed" "1.58.7"}]
    :match_status      "not_affected"
    :published_at      #t "2026-03-15T00:00:00Z"
    :updated_at        #t "2026-03-15T00:00:00Z"}])

(defmacro with-test-advisories!
  "Create temporary SecurityAdvisories from [[test-advisories]] and execute `body`."
  [& body]
  (let [temps (mapcat (fn [advisory]
                        [:model/SecurityAdvisory '_ advisory])
                      test-advisories)]
    `(mt/with-temp [~@temps]
       ~@body)))

(deftest list-advisories-test
  (testing "GET /api/ee/security-center/advisories"
    (testing "requires premium feature"
      (mt/with-premium-features #{}
        (mt/assert-has-premium-feature-error
         "Security Center"
         (mt/user-http-request :crowberto :get 402 "ee/security-center/advisories"))))
    (mt/with-premium-features #{:admin-security-center}
      (with-test-advisories!
        (testing "superuser can list advisories"
          (let [response (mt/user-http-request :crowberto :get 200 "ee/security-center/advisories")]
            (is (contains? response :last_checked_at))
            (is (contains? response :last_sync_attempted_at))
            (is (contains? response :last_sync_error))
            (is (= 3 (count (:advisories response))))
            (is (= "SC-0000-001" (-> response :advisories first :advisory_id)))))
        (testing "non-superuser gets 403"
          (mt/user-http-request :rasta :get 403 "ee/security-center/advisories"))))))

(def ^:private gdgt-3584-ranges
  [{"min" "1.52.0" "fixed" "1.58.42"}
   {"min" "1.59.0" "fixed" "1.64.8"}
   {"min" "1.65.0" "fixed" "1.65.6"}])

(defn- stored-advisory
  [advisory-id match-status]
  {:advisory_id       advisory-id
   :severity          "high"
   :title             "Java4Shell (CVE-2026-114938)"
   :description       "Test"
   :remediation       "Upgrade"
   :affected_versions gdgt-3584-ranges
   :match_status      match-status
   :published_at      #t "2026-03-24T00:00:00Z"
   :updated_at        #t "2026-03-24T00:00:00Z"})

(deftest list-advisories-reads-status-for-running-version-test
  (testing (str "GET /api/ee/security-center/advisories decides the version part of a stored status "
                "for the serving node (GDGT-3584)")
    (mt/with-premium-features #{:admin-security-center}
      (mt/with-temp [:model/SecurityAdvisory _ (stored-advisory "SC-3584-ACTIVE" "active")
                     :model/SecurityAdvisory _ (stored-advisory "SC-3584-ERROR" "error")
                     :model/SecurityAdvisory _ (stored-advisory "SC-3584-UNKNOWN" "unknown")
                     :model/SecurityAdvisory _ (stored-advisory "SC-3584-NOT-AFFECTED" "not_affected")]
        (let [statuses (fn [tag]
                         (with-redefs [config/mb-version-info {:tag tag}]
                           (into {}
                                 (keep (fn [{:keys [advisory_id match_status]}]
                                         (when (str/starts-with? advisory_id "SC-3584-")
                                           [advisory_id match_status])))
                                 (:advisories (mt/user-http-request :crowberto :get 200
                                                                    "ee/security-center/advisories")))))]
          (testing "1.65.8 is outside every range: no stored status reads as impacting"
            (is (= {"SC-3584-ACTIVE"       "resolved"
                    "SC-3584-ERROR"        "not_affected"
                    "SC-3584-UNKNOWN"      "not_affected"
                    "SC-3584-NOT-AFFECTED" "not_affected"}
                   (statuses "v1.65.8"))))
          (testing "1.65.5 is in range: the stored status reads as stored"
            (is (= {"SC-3584-ACTIVE"       "active"
                    "SC-3584-ERROR"        "error"
                    "SC-3584-UNKNOWN"      "unknown"
                    "SC-3584-NOT-AFFECTED" "not_affected"}
                   (statuses "v1.65.5"))))
          (testing "reads write nothing"
            (is (= #{:active :error :unknown :not_affected}
                   (t2/select-fn-set :match_status :model/SecurityAdvisory
                                     :advisory_id [:like "SC-3584-%"])))))))))

(deftest list-advisories-survives-one-malformed-advisory-test
  (testing (str "GET /api/ee/security-center/advisories still lists the other advisories when one stored advisory's "
                "affected_versions fail the version check")
    (mt/with-premium-features #{:admin-security-center}
      ;; response validation is off in prod, so a malformed row only reaches the per-row version check there
      (with-redefs [config/mb-version-info                 {:tag "v1.65.5"}
                    api.macros/enable-response-validation false]
        (mt/with-temp [:model/SecurityAdvisory _ (stored-advisory "SC-MALFORMED-GOOD" "active")]
          (let [good-status (fn []
                              (some (fn [{:keys [advisory_id match_status]}]
                                      (when (= "SC-MALFORMED-GOOD" advisory_id)
                                        match_status))
                                    (:advisories (mt/user-http-request :crowberto :get 200
                                                                       "ee/security-center/advisories"))))]
            (testing "without the malformed advisory, the in-range advisory reads active"
              (is (= "active" (good-status))))
            (mt/with-temp [:model/SecurityAdvisory _ (assoc (stored-advisory "SC-MALFORMED-BAD" "active")
                                                            :affected_versions [{"min" 165 "fixed" "1.65.6"}])]
              (testing "with a malformed advisory beside it, the in-range advisory still reads active"
                (is (= "active" (good-status)))))))))))

(deftest acknowledge-reads-status-for-running-version-test
  (testing (str "acknowledging an out-of-range advisory with a stored active status responds and audits it "
                "as resolved (GDGT-3584)")
    (mt/with-premium-features #{:admin-security-center :audit-app}
      (with-redefs [config/mb-version-info {:tag "v1.65.8"}]
        (testing "POST /advisories/:id/acknowledge"
          (mt/with-temp [:model/SecurityAdvisory _ (stored-advisory "SC-3584-ACK-ONE" "active")]
            (is (=? {:advisory_id "SC-3584-ACK-ONE" :match_status "resolved"}
                    (mt/user-http-request :crowberto :post 200
                                          "ee/security-center/advisories/SC-3584-ACK-ONE/acknowledge")))
            (is (=? {:details {:advisory_id "SC-3584-ACK-ONE" :match_status "resolved"}}
                    (mt/latest-audit-log-entry :security-advisory-acknowledge)))))
        (testing "POST /advisories/acknowledge"
          (mt/with-temp [:model/SecurityAdvisory _ (stored-advisory "SC-3584-ACK-BULK" "error")]
            (is (=? [{:advisory_id "SC-3584-ACK-BULK" :match_status "not_affected"}]
                    (mt/user-http-request :crowberto :post 200 "ee/security-center/advisories/acknowledge"
                                          {:advisory_ids ["SC-3584-ACK-BULK"]})))
            (is (=? {:details {:advisory_id "SC-3584-ACK-BULK" :match_status "not_affected"}}
                    (mt/latest-audit-log-entry :security-advisory-acknowledge)))))))))

(deftest list-advisories-returns-download-jar-urls-test
  (testing "GET /api/ee/security-center/advisories returns download_jar_urls"
    (mt/with-premium-features #{:admin-security-center}
      (mt/with-temp [:model/SecurityAdvisory _
                     {:advisory_id       "SC-DL-001"
                      :severity          "high"
                      :title             "Advisory with download link"
                      :description       "Test"
                      :remediation       "Upgrade"
                      :affected_versions [{"min" "1.58.0" "fixed" "1.58.11"}]
                      :download_jar_urls [{"version" "1.58.11"
                                           "url" "https://downloads.example.com/metabase.jar"}]
                      :match_status      "active"
                      :published_at      #t "2026-03-24T00:00:00Z"
                      :updated_at        #t "2026-03-24T00:00:00Z"}]
        (let [response  (mt/user-http-request :crowberto :get 200 "ee/security-center/advisories")
              advisory  (->> response :advisories (some #(when (= "SC-DL-001" (:advisory_id %)) %)))]
          (is (= [{:min "1.58.0" :fixed "1.58.11"}]
                 (:affected_versions advisory)))
          (is (= [{:version "1.58.11" :url "https://downloads.example.com/metabase.jar"}]
                 (:download_jar_urls advisory))))))))

(deftest trial-subscription-gate-test
  (testing "Security Center is not available on trial subscriptions"
    (mt/with-premium-features #{:admin-security-center}
      (mt/with-dynamic-fn-redefs [token-check/is-trial? (constantly true)]
        (testing "GET /api/ee/security-center/advisories returns 402 for trial"
          (is (=? {:message  "Security Center is not available on this instance."
                   :status   "error-premium-feature-not-available"}
                  (mt/user-http-request :crowberto :get 402 "ee/security-center/advisories"))))
        (testing "POST acknowledge returns 402 for trial"
          (is (=? {:message  "Security Center is not available on this instance."
                   :status   "error-premium-feature-not-available"}
                  (mt/user-http-request :crowberto :post 402
                                        "ee/security-center/advisories/SC-0000-001/acknowledge"))))))))

(deftest acknowledge-advisory-test
  (testing "POST /api/ee/security-center/advisories/:id/acknowledge"
    (mt/with-premium-features #{:admin-security-center :audit-app}
      (with-test-advisories!
        (testing "superuser can acknowledge"
          (is (=? {:advisory_id     "SC-0000-001"
                   :acknowledged_at some?
                   :acknowledged_by some?}
                  (mt/user-http-request :crowberto :post 200
                                        "ee/security-center/advisories/SC-0000-001/acknowledge")))
          (testing "creates an audit log entry"
            (is (=? {:topic   :security-advisory-acknowledge
                     :user_id (mt/user->id :crowberto)
                     :model   "SecurityAdvisory"
                     :details {:advisory_id "SC-0000-001"
                               :title       string?
                               :severity    string?}}
                    (mt/latest-audit-log-entry :security-advisory-acknowledge)))))
        (testing "cannot acknowledge twice"
          (mt/user-http-request :crowberto :post 409
                                "ee/security-center/advisories/SC-0000-001/acknowledge"))
        (testing "404 for unknown advisory"
          (mt/user-http-request :crowberto :post 404
                                "ee/security-center/advisories/SC-0000-999/acknowledge"))
        (testing "non-superuser gets 403"
          (mt/user-http-request :rasta :post 403
                                "ee/security-center/advisories/SC-0000-001/acknowledge"))))))

(deftest acknowledge-advisories-test
  (testing "POST /api/ee/security-center/advisories/acknowledge"
    (mt/with-premium-features #{:admin-security-center :audit-app}
      (testing "superuser can acknowledge multiple advisories"
        (with-test-advisories!
          (let [response (mt/user-http-request :crowberto :post 200
                                               "ee/security-center/advisories/acknowledge"
                                               {:advisory_ids ["SC-0000-001" "SC-0000-002"]})]
            (is (= 2 (count response)))
            (is (every? :acknowledged_at response))
            (is (every? :acknowledged_by response))
            (is (= #{"SC-0000-001" "SC-0000-002"}
                   (set (map :advisory_id response)))))))
      (testing "skips already-acknowledged advisories"
        (with-test-advisories!
          ;; Acknowledge one first
          (mt/user-http-request :crowberto :post 200
                                "ee/security-center/advisories/SC-0000-001/acknowledge")
          ;; Bulk acknowledge including the already-acknowledged one
          (let [response (mt/user-http-request :crowberto :post 200
                                               "ee/security-center/advisories/acknowledge"
                                               {:advisory_ids ["SC-0000-001" "SC-0000-002"]})]
            (is (= 1 (count response)))
            (is (= "SC-0000-002" (-> response first :advisory_id))))))
      (testing "returns empty array when all are already acknowledged"
        (with-test-advisories!
          (mt/user-http-request :crowberto :post 200
                                "ee/security-center/advisories/SC-0000-001/acknowledge")
          (let [response (mt/user-http-request :crowberto :post 200
                                               "ee/security-center/advisories/acknowledge"
                                               {:advisory_ids ["SC-0000-001"]})]
            (is (= [] response)))))
      (testing "returns 400 for empty advisory_ids"
        (mt/user-http-request :crowberto :post 400
                              "ee/security-center/advisories/acknowledge"
                              {:advisory_ids []}))
      (testing "non-superuser gets 403"
        (mt/user-http-request :rasta :post 403
                              "ee/security-center/advisories/acknowledge"
                              {:advisory_ids ["SC-0000-001"]})))))

(deftest acknowledge-advisories-statement-count-test
  (mt/with-premium-features #{:admin-security-center :audit-app}
    (mt/with-model-cleanup [:model/SecurityAdvisory :model/AuditLog]
      (let [statements (fn [n]
                         (let [advisory-ids (vec (for [i (range n)] (format "SC-COUNT-%d-%d" n i)))]
                           (t2/insert! :model/SecurityAdvisory
                                       (for [advisory-id advisory-ids]
                                         {:advisory_id       advisory-id
                                          :severity          "high"
                                          :title             "Title"
                                          :description       "Description"
                                          :remediation       "Remediation"
                                          :affected_versions [{"min" "1.50.0" "fixed" "1.58.0"}]
                                          :match_status      "active"
                                          :published_at      #t "2026-03-24T00:00:00Z"
                                          :updated_at        #t "2026-03-24T00:00:00Z"}))
                           (t2/with-call-count [call-count]
                             (mt/user-http-request :crowberto :post 200 "ee/security-center/advisories/acknowledge"
                                                   {:advisory_ids advisory-ids})
                             (u/prog1 (call-count)
                               (is (= (set advisory-ids)
                                      (set (map (comp :advisory_id :details)
                                                (t2/select :model/AuditLog :topic "security-advisory-acknowledge"
                                                           :model "SecurityAdvisory"
                                                           :model_id [:in (t2/select-pks-vec :model/SecurityAdvisory
                                                                                             :advisory_id [:in advisory-ids])])))))))))]
        (statements 2)
        (testing "POST /api/ee/security-center/advisories/acknowledge costs as many statements for 10 advisories as for 40"
          (is (= (statements 10) (statements 40))))))))

(deftest sync-endpoint-test
  (testing "POST /api/ee/security-center/advisories/sync"
    (mt/with-premium-features #{:admin-security-center}
      (testing "calling twice only runs sync once"
        (let [call-count (atom 0)
              started    (promise)
              finish     (promise)]
          (with-redefs [premium-features/security-center-enabled? (constantly true)
                        fetch/sync-advisories!
                        (fn []
                          (swap! call-count inc)
                          (deliver started true)
                          @finish)
                        matching/evaluate-all-advisories! (constantly nil)]
            (is (= {:status "started"} (mt/user-http-request :crowberto :post 200 "ee/security-center/advisories/sync")))
            @started
            (is (= {:status "already-in-progress"} (mt/user-http-request :crowberto :post 200 "ee/security-center/advisories/sync")))
            (deliver finish true)
            (is (= 1 @call-count) "sync should only run once despite two API calls"))))
      (testing "non-superuser gets 403"
        (mt/user-http-request :rasta :post 403 "ee/security-center/advisories/sync")))))

(deftest test-notification-test
  (testing "POST /api/ee/security-center/advisories/test-notification"
    (testing "requires premium feature"
      (mt/with-premium-features #{}
        (mt/assert-has-premium-feature-error
         "Security Center"
         (mt/user-http-request :crowberto :post 402 "ee/security-center/advisories/test-notification"))))
    (mt/with-premium-features #{:admin-security-center}
      (testing "non-superuser gets 403"
        (mt/user-http-request :rasta :post 403 "ee/security-center/advisories/test-notification"))
      (testing "superuser can send test notification with no body — falls back to saved settings"
        (mt/with-dynamic-fn-redefs [notification/send-test-notification! (constantly nil)]
          (is (= {:success true}
                 (mt/user-http-request :crowberto :post 200 "ee/security-center/advisories/test-notification")))))
      (testing "returns 400 when no channels are configured"
        (mt/with-dynamic-fn-redefs [notification/send-test-notification!
                                    (fn [_] (throw (ex-info "No notification channels are configured."
                                                            {:status-code 400})))]
          (mt/user-http-request :crowberto :post 400 "ee/security-center/advisories/test-notification"))))))

(deftest test-notification-uses-body-test
  (testing "POST /api/ee/security-center/advisories/test-notification forwards the request body so the test reflects unsaved form state"
    (mt/with-premium-features #{:admin-security-center}
      (testing "body values are passed through to send-test-notification!"
        (let [captured (atom nil)]
          (mt/with-dynamic-fn-redefs [notification/send-test-notification! #(reset! captured %)]
            (mt/user-http-request :crowberto :post 200 "ee/security-center/advisories/test-notification"
                                  {:email_recipients [{:type "notification-recipient/raw-value"
                                                       :details {:value "form@example.com"}}
                                                      {:type "notification-recipient/user"
                                                       :user_id (str (mt/user->id :crowberto))}]
                                   :slack_channel    "#form-channel"})
            (is (= [{:type    :notification-recipient/raw-value
                     :details {:value "form@example.com"}}
                    {:type :notification-recipient/user
                     :user_id (mt/user->id :crowberto)}]
                   (:email-recipients @captured)))
            (is (= "#form-channel" (:slack-channel @captured))))))
      (testing "body distinguishes explicit nil slack_channel (disable) from missing key (fall back to setting)"
        (let [captured (atom nil)]
          (mt/with-dynamic-fn-redefs [notification/send-test-notification! #(reset! captured %)
                                      settings/security-center-slack-channel (constantly "#saved-channel")]
            (mt/user-http-request :crowberto :post 200 "ee/security-center/advisories/test-notification"
                                  {:email_recipients [{:type "notification-recipient/group"
                                                       :permissions_group_id 2}]
                                   :slack_channel    nil})
            (is (nil? (:slack-channel @captured)) "explicit nil disables Slack for the test"))
          (mt/with-dynamic-fn-redefs [notification/send-test-notification! #(reset! captured %)
                                      settings/security-center-slack-channel (constantly "#saved-channel")]
            (mt/user-http-request :crowberto :post 200 "ee/security-center/advisories/test-notification"
                                  {:email_recipients [{:type "notification-recipient/group"
                                                       :permissions_group_id 2}]})
            (is (= "#saved-channel" (:slack-channel @captured)) "missing key falls back to saved setting"))))
      (testing "missing email_recipients falls back to saved setting"
        (let [captured       (atom nil)
              saved-emails   [{:type :notification-recipient/raw-value :details {:value "saved@example.com"}}]]
          (mt/with-dynamic-fn-redefs [notification/send-test-notification!         #(reset! captured %)
                                      settings/security-center-email-recipients     (constantly saved-emails)
                                      settings/security-center-slack-channel        (constantly nil)]
            (mt/user-http-request :crowberto :post 200 "ee/security-center/advisories/test-notification" {})
            (is (= saved-emails (:email-recipients @captured)))))))))

;;; Health checks

(defn- fake-health-check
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

(def ^:private fake-health-checks
  "Three checks: one that passes, one that does not apply, and one that throws."
  {:https-redirect     (fake-health-check)
   :sso-login          (fake-health-check :id :sso-login, :applicable? (constantly false))
   :session-secret-key (fake-health-check :id                :session-secret-key
                                          :severity          :high
                                          :docs-anchor       "mb_session_secret_key"
                                          :requires-restart? true
                                          :run               #(throw (ex-info "the setting is unreadable" {})))})

(def ^:private passing-health-check
  "What the API returns for the passing check of [[fake-health-checks]]."
  {:id               "https-redirect"
   :severity         "medium"
   :title            "Requests are redirected to HTTPS"
   :description      "Plain HTTP exposes sessions."
   :remediation      "Turn on the redirect in Admin settings."
   :docs             {:page "configuring-metabase/settings"}
   :requires_restart false
   :status           "pass"
   :checked_at       string?
   :items            [{:status "pass", :message "Redirect to HTTPS is on"}]})

(def ^:private throwing-health-check
  "What the API returns for the throwing check of [[fake-health-checks]]: unknown, with the error's message."
  {:id               "session-secret-key"
   :severity         "high"
   :docs             {:page "configuring-metabase/settings", :anchor "mb_session_secret_key"}
   :requires_restart true
   :status           "unknown"
   :checked_at       string?
   :items            [{:status "unknown", :message "Couldn't run this check. Check the server logs for the underlying error."}]})

(deftest list-health-checks-test
  (testing "GET /api/ee/security-center/health-checks"
    (testing "requires premium feature"
      (mt/with-premium-features #{}
        (mt/assert-has-premium-feature-error
         "Security Center"
         (mt/user-http-request :crowberto :get 402 "ee/security-center/health-checks"))))
    (mt/with-premium-features #{:admin-security-center}
      (with-redefs [health-checks/checks fake-health-checks]
        (testing "non-superuser gets 403"
          (mt/user-http-request :rasta :get 403 "ee/security-center/health-checks"))
        (testing "returns the checks that apply, with their results"
          (let [{:keys [checks refreshing]} (mt/user-http-request :crowberto :get 200 "ee/security-center/health-checks")]
            (is (false? refreshing))
            (is (= ["https-redirect" "session-secret-key"] (map :id checks))
                "the check that does not apply is left out")
            (is (=? passing-health-check (first checks)))
            (testing "a check that throws is unknown with a message, and the other checks are unaffected"
              (is (=? throwing-health-check (second checks))))))
        (testing "sets the health-checks gauge"
          (mt/with-prometheus-system! [_ system]
            (mt/user-http-request :crowberto :get 200 "ee/security-center/health-checks")
            (is (= 1.0 (mt/metric-value system :metabase-security-center/health-checks
                                        {:check_id "https-redirect", :severity "medium", :status "pass"})))
            (is (= 1.0 (mt/metric-value system :metabase-security-center/health-checks
                                        {:check_id "session-secret-key", :severity "high", :status "unknown"})))))))))

(deftest recheck-health-checks-test
  (testing "POST /api/ee/security-center/health-checks/recheck"
    (testing "requires premium feature"
      (mt/with-premium-features #{}
        (mt/assert-has-premium-feature-error
         "Security Center"
         (mt/user-http-request :crowberto :post 402 "ee/security-center/health-checks/recheck"))))
    (mt/with-premium-features #{:admin-security-center}
      (with-redefs [health-checks/checks fake-health-checks]
        (testing "non-superuser gets 403"
          (mt/user-http-request :rasta :post 403 "ee/security-center/health-checks/recheck"))
        (testing "runs every check that applies again and returns them; without a background check, nothing refreshes"
          (let [{:keys [checks refreshing]} (mt/user-http-request :crowberto :post 200 "ee/security-center/health-checks/recheck")]
            (is (=? [passing-health-check throwing-health-check] checks))
            (is (false? refreshing))))))))

(deftest list-health-checks-reads-results-stored-by-another-node-test
  (testing "GET returns a result that another node stored after this node cached the setting"
    (mt/with-premium-features #{:admin-security-center}
      (mt/with-temporary-setting-values [security-center-health-check-results
                                         {:supported-version {:result     {:message "old"}
                                                              :checked_at "2026-11-01T00:00:00Z"}}]
        (with-redefs [health-checks/checks {:supported-version
                                            (fake-health-check
                                             :id      :supported-version
                                             :refresh (constantly {})
                                             :run     #(vector {:status  :fail
                                                                :message (:message (health-check.util/stored-result :supported-version))}))}]
          (is (=? {:checks [{:items [{:message "old"}]}]}
                  (mt/user-http-request :crowberto :get 200 "ee/security-center/health-checks")))
          ;; past the settings cache, as a write on another node is
          (t2/update! :model/Setting {:key "security-center-health-check-results"}
                      {:value (json/encode {:supported-version {:result     {:message "new"}
                                                                :checked_at "2026-11-02T00:00:00Z"}})})
          (is (=? {:checks [{:items [{:message "new"}]}]}
                  (mt/user-http-request :crowberto :get 200 "ee/security-center/health-checks"))))))))

(deftest recheck-refreshes-the-background-checks-test
  ;; global: the refresh runs on another thread
  (mt/test-helpers-set-global-values!
    (mt/with-premium-features #{:admin-security-center}
      (mt/with-temporary-setting-values [security-center-health-check-results nil]
        (let [recheck    @#'run-health-checks/recheck-component
              calls      (atom 0)
              gate       (promise)
              background (fake-health-check
                          :id      :supported-version
                          :refresh (fn []
                                     @gate
                                     (swap! calls inc)
                                     {:message "The connection user can write"})
                          :run     #(if-let [{:keys [message]} (health-check.util/stored-result :supported-version)]
                                      [{:status :fail, :message message}]
                                      [{:status :unknown, :message "Not checked yet"}]))]
          ;; a recheck starts the executor of the global system: start this test's own, and stop it
          (global-system.tu/with-root recheck nil
            (try
              (with-redefs [health-checks/checks {:supported-version background}]
                (mt/with-prometheus-system! [_ system]
                  (try
                    (testing "GET reads the stored result and does not refresh"
                      (is (=? {:refreshing false
                               :checks     [{:status "unknown", :items [{:message "Not checked yet"}]}]}
                              (mt/user-http-request :crowberto :get 200 "ee/security-center/health-checks")))
                      (is (zero? @calls))
                      (is (= 0.0 (mt/metric-value system :metabase-security-center/health-checks-last-run-timestamp-seconds))
                          "GET does not set the last-run gauge"))
                    (testing "POST recheck starts the refresh without blocking and returns the stored result"
                      (is (=? {:refreshing true
                               :checks     [{:status "unknown", :items [{:message "Not checked yet"}]}]}
                              (mt/user-http-request :crowberto :post 200 "ee/security-center/health-checks/recheck"))))
                    (testing "GET says the refresh is running, once it has started"
                      (tu/poll-until 10000 (runner/refreshing?))
                      (is (=? {:refreshing true}
                              (mt/user-http-request :crowberto :get 200 "ee/security-center/health-checks"))))
                    (testing "POST recheck during a refresh does not start another one"
                      (is (=? {:refreshing true}
                              (mt/user-http-request :crowberto :post 200 "ee/security-center/health-checks/recheck"))))
                    (finally
                      (deliver gate true)))
                  ;; the gauge is set last, after the refresh has stored its result and cleared its start time
                  (tu/poll-until 10000 (pos? (mt/metric-value system :metabase-security-center/health-checks-last-run-timestamp-seconds)))
                  (is (= 1 @calls))
                  (testing "GET then returns what the refresh stored"
                    (is (=? {:refreshing false
                             :checks     [{:status "fail", :items [{:message "The connection user can write"}]}]}
                            (mt/user-http-request :crowberto :get 200 "ee/security-center/health-checks"))))))
              (finally
                (system/stop! recheck)))))))))

;;; Monitoring application permission

(deftest monitoring-permission-reads-security-center-test
  (testing "A user whose group has the `monitoring` application permission can read Security Center, but not write"
    (mt/with-premium-features #{:admin-security-center :advanced-permissions}
      (mt/with-user-in-groups [group {:name "Security team"}
                               user  [group]]
        (with-redefs [health-checks/checks fake-health-checks]
          (testing "without the permission, both reads are refused"
            (mt/user-http-request user :get 403 "ee/security-center/advisories")
            (mt/user-http-request user :get 403 "ee/security-center/health-checks"))
          (perms/grant-application-permissions! group :monitoring)
          (testing "with the permission, both reads succeed"
            (is (=? {:advisories sequential?}
                    (mt/user-http-request user :get 200 "ee/security-center/advisories")))
            (is (=? {:checks [passing-health-check throwing-health-check]}
                    (mt/user-http-request user :get 200 "ee/security-center/health-checks"))))
          (testing "with the permission, every write is still refused"
            (with-test-advisories!
              (mt/user-http-request user :post 403 "ee/security-center/advisories/SC-0000-001/acknowledge")
              (mt/user-http-request user :post 403 "ee/security-center/advisories/acknowledge"
                                    {:advisory_ids ["SC-0000-001"]})
              (mt/user-http-request user :post 403 "ee/security-center/advisories/sync")
              (mt/user-http-request user :post 403 "ee/security-center/advisories/test-notification" {})
              (mt/user-http-request user :post 403 "ee/security-center/health-checks/recheck")))
          (testing "without `advanced-permissions`, the permission grants nothing"
            (mt/with-premium-features #{:admin-security-center}
              (mt/user-http-request user :get 403 "ee/security-center/advisories")
              (mt/user-http-request user :get 403 "ee/security-center/health-checks")))
          (testing "an admin can still read both, with `advanced-permissions` on"
            (mt/user-http-request :crowberto :get 200 "ee/security-center/advisories")
            (mt/user-http-request :crowberto :get 200 "ee/security-center/health-checks")))))))

(deftest advisories-response-by-role-test
  (testing "GET /api/ee/security-center/advisories hides who acknowledged and the raw sync error from non-admins"
    (mt/with-premium-features #{:admin-security-center :advanced-permissions}
      (mt/with-temp [:model/SecurityAdvisory _ (assoc (first test-advisories)
                                                      :acknowledged_by (mt/user->id :crowberto)
                                                      :acknowledged_at #t "2026-03-25T00:00:00Z")]
        (mt/with-user-in-groups [group {:name "Security team"}
                                 user  [group]]
          (perms/grant-application-permissions! group :monitoring)
          (mt/with-temporary-setting-values [security-center-last-sync-error "boom SECRET-MARKER"]
            (testing "a Monitoring user gets no `acknowledged_by` key and a fixed sync error"
              (let [response (mt/user-http-request user :get 200 "ee/security-center/advisories")
                    advisory (m/find-first #(= "SC-0000-001" (:advisory_id %)) (:advisories response))]
                (is (=? {:last_sync_error "The last check for security advisories failed."} response))
                (is (not (str/includes? (json/encode response) "SECRET-MARKER")))
                (is (not (str/includes? (json/encode response) "crowberto@metabase.com")))
                (is (some? (:acknowledged_at advisory)))
                (is (= #{:advisory_id :title :severity :description :advisory_url :remediation :published_at
                         :match_status :last_evaluated_at :acknowledged_at :affected_versions :download_jar_urls}
                       (set (keys advisory))))))
            (testing "an admin gets who acknowledged and the raw sync error"
              (let [response (mt/user-http-request :crowberto :get 200 "ee/security-center/advisories")]
                (is (= "boom SECRET-MARKER" (:last_sync_error response)))
                (is (=? {:acknowledged_by {:id          (mt/user->id :crowberto)
                                           :common_name string?
                                           :email       "crowberto@metabase.com"}}
                        (m/find-first #(= "SC-0000-001" (:advisory_id %)) (:advisories response)))))))
          (mt/with-temporary-setting-values [security-center-last-sync-error nil]
            (testing "with no sync error, both get nil"
              (is (nil? (:last_sync_error (mt/user-http-request user :get 200 "ee/security-center/advisories"))))
              (is (nil? (:last_sync_error
                         (mt/user-http-request :crowberto :get 200 "ee/security-center/advisories")))))))))))

(deftest user-without-monitoring-gets-403-before-other-errors-test
  (testing "A user without the Monitoring permission gets 403 before the enabled check, validation or routing"
    (doseq [features [#{:admin-security-center} #{:admin-security-center :advanced-permissions}]]
      (mt/with-premium-features features
        (testing (str "with features " features)
          (testing "when the feature is present but Security Center is not enabled, as on a trial"
            (with-redefs [premium-features/security-center-enabled? (constantly false)]
              (mt/user-http-request :rasta :get 403 "ee/security-center/advisories")
              (mt/user-http-request :rasta :get 403 "ee/security-center/health-checks")
              (testing "while an admin still learns it is not enabled"
                (mt/user-http-request :crowberto :get 402 "ee/security-center/advisories"))))
          (testing "for a write with an invalid body"
            (mt/user-http-request :rasta :post 403 "ee/security-center/advisories/acknowledge"
                                  {:advisory_ids "x"}))
          (testing "for an unknown path"
            (mt/user-http-request :rasta :get 403 "ee/security-center/nope")))))))

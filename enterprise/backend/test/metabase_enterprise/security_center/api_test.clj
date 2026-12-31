(ns metabase-enterprise.security-center.api-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.security-center.fetch :as fetch]
   [metabase-enterprise.security-center.matching :as matching]
   [metabase-enterprise.security-center.notification :as notification]
   [metabase-enterprise.security-center.settings :as settings]
   [metabase.api.macros :as api.macros]
   [metabase.config.core :as config]
   [metabase.premium-features.core :as premium-features]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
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
  (testing "GET /api/ee/security-center"
    (testing "requires premium feature"
      (mt/with-premium-features #{}
        (mt/assert-has-premium-feature-error
         "Security Center"
         (mt/user-http-request :crowberto :get 402 "ee/security-center"))))
    (mt/with-premium-features #{:admin-security-center}
      (with-test-advisories!
        (testing "superuser can list advisories"
          (let [response (mt/user-http-request :crowberto :get 200 "ee/security-center")]
            (is (contains? response :last_checked_at))
            (is (contains? response :last_sync_attempted_at))
            (is (contains? response :last_sync_error))
            (is (= 3 (count (:advisories response))))
            (is (= "SC-0000-001" (-> response :advisories first :advisory_id)))))
        (testing "non-superuser gets 403"
          (mt/user-http-request :rasta :get 403 "ee/security-center"))))))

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
  (testing (str "GET /api/ee/security-center decides the version part of a stored status "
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
                                 (:advisories (mt/user-http-request :crowberto :get 200 "ee/security-center")))))]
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
  (testing (str "GET /api/ee/security-center still lists the other advisories when one stored advisory's "
                "affected_versions fail the version check")
    (mt/with-premium-features #{:admin-security-center}
      ;; response validation is off in prod, so a malformed row only reaches the per-row version check there
      (with-redefs [config/mb-version-info                   {:tag "v1.65.5"}
                    api.macros/*enable-response-validation* false]
        (mt/with-temp [:model/SecurityAdvisory _ (stored-advisory "SC-MALFORMED-GOOD" "active")]
          (let [good-status (fn []
                              (some (fn [{:keys [advisory_id match_status]}]
                                      (when (= "SC-MALFORMED-GOOD" advisory_id)
                                        match_status))
                                    (:advisories (mt/user-http-request :crowberto :get 200 "ee/security-center"))))]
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
        (testing "POST /:advisory-id/acknowledge"
          (mt/with-temp [:model/SecurityAdvisory _ (stored-advisory "SC-3584-ACK-ONE" "active")]
            (is (=? {:advisory_id "SC-3584-ACK-ONE" :match_status "resolved"}
                    (mt/user-http-request :crowberto :post 200
                                          "ee/security-center/SC-3584-ACK-ONE/acknowledge")))
            (is (=? {:details {:advisory_id "SC-3584-ACK-ONE" :match_status "resolved"}}
                    (mt/latest-audit-log-entry :security-advisory-acknowledge)))))
        (testing "POST /acknowledge"
          (mt/with-temp [:model/SecurityAdvisory _ (stored-advisory "SC-3584-ACK-BULK" "error")]
            (is (=? [{:advisory_id "SC-3584-ACK-BULK" :match_status "not_affected"}]
                    (mt/user-http-request :crowberto :post 200 "ee/security-center/acknowledge"
                                          {:advisory_ids ["SC-3584-ACK-BULK"]})))
            (is (=? {:details {:advisory_id "SC-3584-ACK-BULK" :match_status "not_affected"}}
                    (mt/latest-audit-log-entry :security-advisory-acknowledge)))))))))

(deftest list-advisories-returns-download-jar-urls-test
  (testing "GET /api/ee/security-center returns download_jar_urls"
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
        (let [response  (mt/user-http-request :crowberto :get 200 "ee/security-center")
              advisory  (->> response :advisories (some #(when (= "SC-DL-001" (:advisory_id %)) %)))]
          (is (= [{:min "1.58.0" :fixed "1.58.11"}]
                 (:affected_versions advisory)))
          (is (= [{:version "1.58.11" :url "https://downloads.example.com/metabase.jar"}]
                 (:download_jar_urls advisory))))))))

(deftest not-enabled-gate-test
  (testing "Security Center is not available when it is not enabled"
    (mt/with-premium-features #{:admin-security-center}
      (with-redefs [premium-features/security-center-enabled? (constantly false)]
        (testing "GET /api/ee/security-center returns 402"
          (is (=? {:message  "Security Center is not available on this instance."
                   :status   "error-premium-feature-not-available"}
                  (mt/user-http-request :crowberto :get 402 "ee/security-center"))))
        (testing "POST acknowledge returns 402"
          (is (=? {:message  "Security Center is not available on this instance."
                   :status   "error-premium-feature-not-available"}
                  (mt/user-http-request :crowberto :post 402
                                        "ee/security-center/SC-0000-001/acknowledge"))))))))

(deftest acknowledge-advisory-test
  (testing "POST /api/ee/security-center/:id/acknowledge"
    (mt/with-premium-features #{:admin-security-center :audit-app}
      (with-test-advisories!
        (testing "superuser can acknowledge"
          (is (=? {:advisory_id     "SC-0000-001"
                   :acknowledged_at some?
                   :acknowledged_by some?}
                  (mt/user-http-request :crowberto :post 200
                                        "ee/security-center/SC-0000-001/acknowledge")))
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
                                "ee/security-center/SC-0000-001/acknowledge"))
        (testing "404 for unknown advisory"
          (mt/user-http-request :crowberto :post 404
                                "ee/security-center/SC-0000-999/acknowledge"))
        (testing "non-superuser gets 403"
          (mt/user-http-request :rasta :post 403
                                "ee/security-center/SC-0000-001/acknowledge"))))))

(deftest acknowledge-advisories-test
  (testing "POST /api/ee/security-center/acknowledge"
    (mt/with-premium-features #{:admin-security-center :audit-app}
      (testing "superuser can acknowledge multiple advisories"
        (with-test-advisories!
          (let [response (mt/user-http-request :crowberto :post 200
                                               "ee/security-center/acknowledge"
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
                                "ee/security-center/SC-0000-001/acknowledge")
          ;; Bulk acknowledge including the already-acknowledged one
          (let [response (mt/user-http-request :crowberto :post 200
                                               "ee/security-center/acknowledge"
                                               {:advisory_ids ["SC-0000-001" "SC-0000-002"]})]
            (is (= 1 (count response)))
            (is (= "SC-0000-002" (-> response first :advisory_id))))))
      (testing "returns empty array when all are already acknowledged"
        (with-test-advisories!
          (mt/user-http-request :crowberto :post 200
                                "ee/security-center/SC-0000-001/acknowledge")
          (let [response (mt/user-http-request :crowberto :post 200
                                               "ee/security-center/acknowledge"
                                               {:advisory_ids ["SC-0000-001"]})]
            (is (= [] response)))))
      (testing "returns 400 for empty advisory_ids"
        (mt/user-http-request :crowberto :post 400
                              "ee/security-center/acknowledge"
                              {:advisory_ids []}))
      (testing "non-superuser gets 403"
        (mt/user-http-request :rasta :post 403
                              "ee/security-center/acknowledge"
                              {:advisory_ids ["SC-0000-001"]})))))

(deftest sync-endpoint-test
  (testing "POST /api/ee/security-center/sync"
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
            (is (= {:status "started"} (mt/user-http-request :crowberto :post 200 "ee/security-center/sync")))
            @started
            (is (= {:status "already-in-progress"} (mt/user-http-request :crowberto :post 200 "ee/security-center/sync")))
            (deliver finish true)
            (is (= 1 @call-count) "sync should only run once despite two API calls"))))
      (testing "non-superuser gets 403"
        (mt/user-http-request :rasta :post 403 "ee/security-center/sync")))))

(deftest test-notification-test
  (testing "POST /api/ee/security-center/test-notification"
    (testing "requires premium feature"
      (mt/with-premium-features #{}
        (mt/assert-has-premium-feature-error
         "Security Center"
         (mt/user-http-request :crowberto :post 402 "ee/security-center/test-notification"))))
    (mt/with-premium-features #{:admin-security-center}
      (testing "non-superuser gets 403"
        (mt/user-http-request :rasta :post 403 "ee/security-center/test-notification"))
      (testing "superuser can send test notification with no body — falls back to saved settings"
        (mt/with-dynamic-fn-redefs [notification/send-test-notification! (constantly nil)]
          (is (= {:success true}
                 (mt/user-http-request :crowberto :post 200 "ee/security-center/test-notification")))))
      (testing "returns 400 when no channels are configured"
        (mt/with-dynamic-fn-redefs [notification/send-test-notification!
                                    (fn [_] (throw (ex-info "No notification channels are configured."
                                                            {:status-code 400})))]
          (mt/user-http-request :crowberto :post 400 "ee/security-center/test-notification"))))))

(deftest test-notification-uses-body-test
  (testing "POST /api/ee/security-center/test-notification forwards the request body so the test reflects unsaved form state"
    (mt/with-premium-features #{:admin-security-center}
      (testing "body values are passed through to send-test-notification!"
        (let [captured (atom nil)]
          (mt/with-dynamic-fn-redefs [notification/send-test-notification! #(reset! captured %)]
            (mt/user-http-request :crowberto :post 200 "ee/security-center/test-notification"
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
            (mt/user-http-request :crowberto :post 200 "ee/security-center/test-notification"
                                  {:email_recipients [{:type "notification-recipient/group"
                                                       :permissions_group_id 2}]
                                   :slack_channel    nil})
            (is (nil? (:slack-channel @captured)) "explicit nil disables Slack for the test"))
          (mt/with-dynamic-fn-redefs [notification/send-test-notification! #(reset! captured %)
                                      settings/security-center-slack-channel (constantly "#saved-channel")]
            (mt/user-http-request :crowberto :post 200 "ee/security-center/test-notification"
                                  {:email_recipients [{:type "notification-recipient/group"
                                                       :permissions_group_id 2}]})
            (is (= "#saved-channel" (:slack-channel @captured)) "missing key falls back to saved setting"))))
      (testing "missing email_recipients falls back to saved setting"
        (let [captured       (atom nil)
              saved-emails   [{:type :notification-recipient/raw-value :details {:value "saved@example.com"}}]]
          (mt/with-dynamic-fn-redefs [notification/send-test-notification!         #(reset! captured %)
                                      settings/security-center-email-recipients     (constantly saved-emails)
                                      settings/security-center-slack-channel        (constantly nil)]
            (mt/user-http-request :crowberto :post 200 "ee/security-center/test-notification" {})
            (is (= saved-emails (:email-recipients @captured)))))))))

(ns metabase-enterprise.security-center.notification-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.security-center.notification :as notification]
   [metabase-enterprise.security-center.settings :as settings]
   [metabase-enterprise.security-center.task.sync-advisories :as task.sync]
   [metabase.analytics.core :as analytics]
   [metabase.channel.core :as channel]
   [metabase.channel.settings :as channel.settings]
   [metabase.config.core :as config]
   [metabase.events.core :as events]
   [metabase.models.interface :as mi]
   [metabase.notification.send :as notification.send]
   [metabase.permissions.core :as perms]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :test-users))

;; without the feature the recipients setting reads as nil, not as the admin group
(use-fixtures :each (fn [thunk]
                      (mt/with-premium-features #{:admin-security-center}
                        (thunk))))

(defn- advisory-fixture
  "Common fixture map for a SecurityAdvisory row."
  [overrides]
  (merge {:severity          "critical"
          :title             "Test Advisory"
          :description       "A test advisory"
          :remediation       "Upgrade to latest"
          :affected_versions [{:min "0.1.0" :fixed "1.999.0"}]
          :matching_query    {:default {:select [1] :from [:core_user] :limit 1}}
          :match_status      "not_affected"
          :published_at      #t "2026-03-24T00:00:00Z"
          :updated_at        #t "2026-03-24T00:00:00Z"}
         overrides))

(defmacro ^:private with-send-redef
  "Redef send-notification!, email-configured?, and publish-event! to intercept notification sends."
  [send-fn & body]
  `(with-redefs [events/publish-event!               (constantly nil)
                 channel.settings/email-configured?   (constantly true)
                 notification.send/send-notification!  ~send-fn]
     ~@body))

;; Clean the security_advisory table before each repeat-notification test
;; so dev-seeded advisories don't interfere.
(defn- with-clean-advisories [f]
  (let [existing-ids (t2/select-pks-set :model/SecurityAdvisory)]
    (try
      (when (seq existing-ids)
        (t2/update! :model/SecurityAdvisory {:id [:in existing-ids]}
                    {:acknowledged_at (mi/now)
                     :acknowledged_by (mt/user->id :crowberto)}))
      (f)
      (finally
        (when (seq existing-ids)
          (t2/update! :model/SecurityAdvisory {:id [:in existing-ids]}
                      {:acknowledged_at nil
                       :acknowledged_by nil}))))))

;;; --------------------------------------------- Repeat notification task --------------------------------------------

(deftest repeat-notification-cadence-test
  (with-clean-advisories
    (fn []
      (testing "critical advisories: daily cadence"
        (let [notified (atom [])]
          (mt/with-temp [:model/SecurityAdvisory _advisory
                         (advisory-fixture {:advisory_id      "SC-REPEAT-001"
                                            :severity         "critical"
                                            :match_status     "active"
                                            :last_notified_at (t/minus (t/offset-date-time) (t/hours 25))})]
            (mt/with-dynamic-fn-redefs [notification/notify-advisory! (fn [a] (swap! notified conj (:advisory_id a)))]
              (task.sync/send-repeat-notifications!)
              (is (= ["SC-REPEAT-001"] @notified))))))

      (testing "critical advisories: too soon — no repeat"
        (let [notified (atom [])]
          (mt/with-temp [:model/SecurityAdvisory _advisory
                         (advisory-fixture {:advisory_id      "SC-REPEAT-002"
                                            :severity         "critical"
                                            :match_status     "active"
                                            :last_notified_at (t/minus (t/offset-date-time) (t/hours 12))})]
            (mt/with-dynamic-fn-redefs [notification/notify-advisory! (fn [a] (swap! notified conj (:advisory_id a)))]
              (task.sync/send-repeat-notifications!)
              (is (empty? @notified))))))

      (testing "high severity: 3-day cadence"
        (let [notified (atom [])]
          (mt/with-temp [:model/SecurityAdvisory _advisory
                         (advisory-fixture {:advisory_id      "SC-REPEAT-003"
                                            :severity         "high"
                                            :match_status     "active"
                                            :last_notified_at (t/minus (t/offset-date-time) (t/days 8))})]
            (mt/with-dynamic-fn-redefs [notification/notify-advisory! (fn [a] (swap! notified conj (:advisory_id a)))]
              (task.sync/send-repeat-notifications!)
              (is (= ["SC-REPEAT-003"] @notified))))))

      (testing "high severity: too soon — no repeat"
        (let [notified (atom [])]
          (mt/with-temp [:model/SecurityAdvisory _advisory
                         (advisory-fixture {:advisory_id      "SC-REPEAT-004"
                                            :severity         "high"
                                            :match_status     "active"
                                            :last_notified_at (t/minus (t/offset-date-time) (t/days 1))})]
            (mt/with-dynamic-fn-redefs [notification/notify-advisory! (fn [a] (swap! notified conj (:advisory_id a)))]
              (task.sync/send-repeat-notifications!)
              (is (empty? @notified))))))

      (testing "never-notified advisory is always due"
        (let [notified (atom [])]
          (mt/with-temp [:model/SecurityAdvisory _advisory
                         (advisory-fixture {:advisory_id      "SC-REPEAT-005"
                                            :severity         "low"
                                            :match_status     "active"
                                            :last_notified_at nil})]
            (mt/with-dynamic-fn-redefs [notification/notify-advisory! (fn [a] (swap! notified conj (:advisory_id a)))]
              (task.sync/send-repeat-notifications!)
              (is (= ["SC-REPEAT-005"] @notified))))))

      (testing "medium severity: weekly cadence"
        (let [notified (atom [])]
          (mt/with-temp [:model/SecurityAdvisory _advisory
                         (advisory-fixture {:advisory_id      "SC-MED-001"
                                            :severity         "medium"
                                            :match_status     "active"
                                            :last_notified_at (t/minus (t/offset-date-time) (t/days 8))})]
            (mt/with-dynamic-fn-redefs [notification/notify-advisory! (fn [a] (swap! notified conj (:advisory_id a)))]
              (task.sync/send-repeat-notifications!)
              (is (= ["SC-MED-001"] @notified))))))

      (testing "low severity: weekly cadence, too soon"
        (let [notified (atom [])]
          (mt/with-temp [:model/SecurityAdvisory _advisory
                         (advisory-fixture {:advisory_id      "SC-LOW-001"
                                            :severity         "low"
                                            :match_status     "active"
                                            :last_notified_at (t/minus (t/offset-date-time) (t/days 5))})]
            (mt/with-dynamic-fn-redefs [notification/notify-advisory! (fn [a] (swap! notified conj (:advisory_id a)))]
              (task.sync/send-repeat-notifications!)
              (is (empty? @notified))))))

      (testing "error-status advisories are included in repeat notifications"
        (let [notified (atom [])]
          (mt/with-temp [:model/SecurityAdvisory _advisory
                         (advisory-fixture {:advisory_id      "SC-ERR-001"
                                            :severity         "high"
                                            :match_status     "error"
                                            :last_notified_at nil})]
            (mt/with-dynamic-fn-redefs [notification/notify-advisory! (fn [a] (swap! notified conj (:advisory_id a)))]
              (task.sync/send-repeat-notifications!)
              (is (= ["SC-ERR-001"] @notified)))))))))

(deftest repeat-notification-exclusions-test
  (with-clean-advisories
    (fn []
      (testing "acknowledged advisories are excluded from repeat notifications"
        (let [notified (atom [])]
          (mt/with-temp [:model/User {user-id :id} {:is_superuser true}
                         :model/SecurityAdvisory _advisory
                         (advisory-fixture {:advisory_id      "SC-ACK-001"
                                            :severity         "critical"
                                            :match_status     "active"
                                            :last_notified_at nil
                                            :acknowledged_by  user-id
                                            :acknowledged_at  (mi/now)})]
            (mt/with-dynamic-fn-redefs [notification/notify-advisory! (fn [a] (swap! notified conj (:advisory_id a)))]
              (task.sync/send-repeat-notifications!)
              (is (empty? @notified))))))

      (testing "not_affected advisories are excluded from repeat notifications"
        (let [notified (atom [])]
          (mt/with-temp [:model/SecurityAdvisory _advisory
                         (advisory-fixture {:advisory_id      "SC-NA-001"
                                            :severity         "critical"
                                            :match_status     "not_affected"
                                            :last_notified_at nil})]
            (mt/with-dynamic-fn-redefs [notification/notify-advisory! (fn [a] (swap! notified conj (:advisory_id a)))]
              (task.sync/send-repeat-notifications!)
              (is (empty? @notified))))))

      (testing "resolved advisories are excluded from repeat notifications"
        (let [notified (atom [])]
          (mt/with-temp [:model/SecurityAdvisory _advisory
                         (advisory-fixture {:advisory_id      "SC-RES-001"
                                            :severity         "critical"
                                            :match_status     "resolved"
                                            :last_notified_at nil})]
            (mt/with-dynamic-fn-redefs [notification/notify-advisory! (fn [a] (swap! notified conj (:advisory_id a)))]
              (task.sync/send-repeat-notifications!)
              (is (empty? @notified)))))))))

(deftest repeat-notification-reads-status-for-running-version-test
  (with-clean-advisories
    (fn []
      (testing "a stored active or error status outside the running version's ranges sends nothing (GDGT-3584)"
        (let [ranges [{:min "1.52.0" :fixed "1.58.42"} {:min "1.59.0" :fixed "1.64.8"} {:min "1.65.0" :fixed "1.65.6"}]
              notified (atom [])]
          (mt/with-temp [:model/SecurityAdvisory _ (advisory-fixture {:advisory_id       "SC-3584-ACTIVE"
                                                                      :affected_versions ranges
                                                                      :match_status      "active"})
                         :model/SecurityAdvisory _ (advisory-fixture {:advisory_id       "SC-3584-ERROR"
                                                                      :affected_versions ranges
                                                                      :match_status      "error"})]
            (mt/with-dynamic-fn-redefs [notification/notify-advisory!
                                        (fn [a] (swap! notified conj [(:advisory_id a) (:match_status a)]))]
              (with-redefs [config/mb-version-info {:tag "v1.65.8"}]
                (task.sync/send-repeat-notifications!))
              (is (empty? @notified))
              (testing "in range, both are sent with their stored status"
                (with-redefs [config/mb-version-info {:tag "v1.65.5"}]
                  (task.sync/send-repeat-notifications!))
                (is (= #{["SC-3584-ACTIVE" :active] ["SC-3584-ERROR" :error]}
                       (set @notified)))))))))))

(deftest repeat-notification-error-isolation-test
  (with-clean-advisories
    (fn []
      (testing "failure notifying one advisory does not block others"
        (let [notified (atom [])
              call-count (atom 0)]
          (mt/with-temp [:model/SecurityAdvisory _a1
                         (advisory-fixture {:advisory_id      "SC-ISO-001"
                                            :severity         "critical"
                                            :match_status     "active"
                                            :last_notified_at nil})
                         :model/SecurityAdvisory _a2
                         (advisory-fixture {:advisory_id      "SC-ISO-002"
                                            :severity         "critical"
                                            :match_status     "active"
                                            :last_notified_at nil})]
            (mt/with-dynamic-fn-redefs [notification/notify-advisory! (fn [a]
                                                                        (swap! call-count inc)
                                                                        (if (= 1 @call-count)
                                                                          (throw (ex-info "transient failure" {}))
                                                                          (swap! notified conj (:advisory_id a))))]
              (task.sync/send-repeat-notifications!)
              ;; The second advisory should still be notified despite the first one failing
              (is (= 1 (count @notified))))))))))

(deftest repeat-notification-failure-logged-as-error-test
  (with-clean-advisories
    (fn []
      (testing "failure notifying advisory is logged as error"
        (mt/with-temp [:model/SecurityAdvisory _
                       (advisory-fixture {:advisory_id      "SC-LOG-001"
                                          :severity         "critical"
                                          :match_status     "active"
                                          :last_notified_at nil})]
          (mt/with-dynamic-fn-redefs [notification/notify-advisory! (fn [_] (throw (ex-info "Failed to deliver to channel/email" {})))]
            (mt/with-log-messages-for-level [messages [metabase-enterprise.security-center.task.sync-advisories :error]]
              (task.sync/send-repeat-notifications!)
              (is (=? [{:level   :error
                        :message "Failed to send repeat notification for advisory SC-LOG-001: Failed to deliver to channel/email"}]
                      (messages))))))))))

;;; ------------------------------------------------ notify-advisory! ------------------------------------------------

(deftest notify-advisory-publishes-event-test
  (testing "notify-advisory! publishes :event/security-advisory-match for audit logging"
    (let [published (atom [])]
      (mt/with-temp [:model/SecurityAdvisory advisory
                     (advisory-fixture {:advisory_id  "SC-EVENT-001"
                                        :severity     "high"
                                        :match_status "active"})]
        (with-redefs [events/publish-event!               (fn [topic info] (swap! published conj {:topic topic :info info}))
                      channel.settings/email-configured?   (constantly true)
                      notification.send/send-notification! (constantly nil)]
          (notification/notify-advisory! advisory)
          (is (= 1 (count @published)))
          (is (= :event/security-advisory-match (:topic (first @published))))
          (is (= "SC-EVENT-001" (get-in (first @published) [:info :object :advisory_id]))))))))

(deftest notify-advisory-audit-log-test
  (testing "notify-advisory! records which advisory matched in the audit log"
    (mt/with-premium-features #{:admin-security-center :audit-app}
      (mt/with-temp [:model/SecurityAdvisory advisory
                     (advisory-fixture {:advisory_id  "SC-AUDIT-001"
                                        :severity     "high"
                                        :match_status "active"})]
        (mt/with-dynamic-fn-redefs [channel.settings/email-configured?   (constantly true)
                                    notification.send/send-notification! (constantly nil)]
          (notification/notify-advisory! advisory)
          (is (=? {:topic   :security-advisory-match
                   :user_id nil
                   :model   "SecurityAdvisory"
                   :details {:advisory_id  "SC-AUDIT-001"
                             :title        "Test Advisory"
                             :severity     "high"
                             :match_status "active"}}
                  (mt/latest-audit-log-entry :security-advisory-match))))))))

(deftest notify-advisory-updates-last-notified-at-test
  (testing "notify-advisory! sets last_notified_at on the advisory"
    (mt/with-temp [:model/SecurityAdvisory advisory
                   (advisory-fixture {:advisory_id  "SC-TS-001"
                                      :severity     "critical"
                                      :match_status "active"})]
      (is (nil? (:last_notified_at advisory)))
      (with-send-redef (constantly nil)
        (notification/notify-advisory! advisory))
      (is (some? (:last_notified_at (t2/select-one :model/SecurityAdvisory :id (:id advisory))))))))

(deftest notify-advisory-does-not-update-on-send-failure-test
  (testing "last_notified_at is NOT set when send-notification! throws"
    (mt/with-temp [:model/SecurityAdvisory advisory
                   (advisory-fixture {:advisory_id  "SC-FAIL-001"
                                      :severity     "critical"
                                      :match_status "active"})]
      (with-send-redef (fn [& _] (throw (ex-info "boom" {})))
        (is (thrown-with-msg? Exception #"boom"
                              (notification/notify-advisory! advisory))))
      (is (nil? (:last_notified_at (t2/select-one :model/SecurityAdvisory :id (:id advisory))))))))

(deftest notify-advisory-no-channels-test
  (testing "with no channel configured, notify-advisory! throws and last_notified_at stays unset"
    (mt/with-temp [:model/SecurityAdvisory advisory
                   (advisory-fixture {:advisory_id  "SC-NOCHAN-001"
                                      :severity     "critical"
                                      :match_status "active"})]
      (let [sent? (atom false)]
        (with-redefs [events/publish-event!               (constantly nil)
                      channel.settings/email-configured?   (constantly false)
                      settings/security-center-slack-channel (constantly nil)
                      notification.send/send-notification! (fn [& _] (reset! sent? true))]
          (is (thrown-with-msg? Exception #"no notification channels are configured"
                                (notification/notify-advisory! advisory))))
        (is (false? @sent?)))
      (is (nil? (:last_notified_at (t2/select-one :model/SecurityAdvisory :id (:id advisory))))))))

;;; -------------------------------------------- Recipient resolution -------------------------------------------------

(defn- admin-group-recipient []
  {:type :notification-recipient/group :permissions_group_id (:id (perms/admin-group))})

(deftest admin-email-included-when-set-test
  (testing "site admin email is appended when recipients target the admin group"
    (let [sent   (atom nil)
          recips [(admin-group-recipient)
                  {:type :notification-recipient/user :user_id (mt/user->id :rasta)}]]
      (mt/with-temp [:model/SecurityAdvisory advisory
                     (advisory-fixture {:advisory_id  "SC-ADMIN-001"
                                        :severity     "critical"
                                        :match_status "active"})]
        (mt/with-temporary-setting-values [admin-email "boss@example.com"]
          (mt/with-dynamic-fn-redefs [settings/security-center-email-recipients (constantly recips)]
            (with-send-redef (fn [notif & _] (reset! sent notif))
              (notification/notify-advisory! advisory)
              (let [email-handler (first (filter #(= :channel/email (:channel_type %)) (:handlers @sent)))
                    recipients    (:recipients email-handler)]
                ;; admin group recipient + external email + raw admin email
                (is (= 3 (count recipients)))
                (is (= {:type :notification-recipient/raw-value :details {:value "boss@example.com"}}
                       (last recipients))))))))))
  (testing "no admin email appended when admin-email setting is nil"
    (let [sent   (atom nil)
          recips [(admin-group-recipient)
                  {:type :notification-recipient/user :user_id (mt/user->id :rasta)}]]
      (mt/with-temp [:model/SecurityAdvisory advisory
                     (advisory-fixture {:advisory_id  "SC-ADMIN-002"
                                        :severity     "high"
                                        :match_status "active"})]
        (mt/with-temporary-setting-values [admin-email nil]
          (mt/with-dynamic-fn-redefs [settings/security-center-email-recipients (constantly recips)]
            (with-send-redef (fn [notif & _] (reset! sent notif))
              (notification/notify-advisory! advisory)
              (let [email-handler (first (filter #(= :channel/email (:channel_type %)) (:handlers @sent)))
                    recipients    (:recipients email-handler)]
                (is (every? #(not= :notification-recipient/raw-value (:type %)) recipients))))))))))

(deftest admin-email-excluded-when-send-to-all-admins-off-test
  (testing "admin-email is NOT appended when the configured recipient list omits the admin group (GDGT-2422)"
    (let [sent   (atom nil)
          recips [{:type :notification-recipient/user :user_id (mt/user->id :rasta)}]]
      (mt/with-temp [:model/SecurityAdvisory advisory
                     (advisory-fixture {:advisory_id  "SC-ADMIN-OFF-001"
                                        :severity     "critical"
                                        :match_status "active"})]
        (mt/with-temporary-setting-values [admin-email "boss@example.com"]
          (mt/with-dynamic-fn-redefs [settings/security-center-email-recipients (constantly recips)]
            (with-send-redef (fn [notif & _] (reset! sent notif))
              (notification/notify-advisory! advisory)
              (let [email-handler (first (filter #(= :channel/email (:channel_type %)) (:handlers @sent)))
                    recipients    (:recipients email-handler)]
                (is (= 1 (count recipients)))
                (is (= :notification-recipient/user (:type (first recipients))))
                (is (every? #(not= :notification-recipient/raw-value (:type %)) recipients))))))))))

(deftest email-recipients-custom-list-test
  (testing "when security-center-email-recipients is set, those specific recipients are used"
    (let [sent         (atom nil)
          custom-recip [{:type :notification-recipient/user :user_id (mt/user->id :rasta)}]]
      (mt/with-temp [:model/SecurityAdvisory advisory
                     (advisory-fixture {:advisory_id  "SC-RECIP-002"
                                        :severity     "high"
                                        :match_status "active"})]
        (mt/with-temporary-setting-values [admin-email nil]
          (mt/with-dynamic-fn-redefs [settings/security-center-email-recipients (constantly custom-recip)]
            (with-send-redef (fn [notif & _] (reset! sent notif))
              (notification/notify-advisory! advisory)
              (let [email-handler (first (filter #(= :channel/email (:channel_type %)) (:handlers @sent)))]
                (is (= 1 (count (:recipients email-handler))))
                (is (= :notification-recipient/user
                       (:type (first (:recipients email-handler)))))))))))))

(deftest slack-handler-included-when-configured-test
  (testing "Slack handler is added when channel is set and slack token is valid"
    (let [sent (atom nil)]
      (mt/with-temp [:model/SecurityAdvisory advisory
                     (advisory-fixture {:advisory_id  "SC-SLACK-001"
                                        :severity     "critical"
                                        :match_status "active"})]
        (mt/with-temporary-setting-values [slack-token-valid? true]
          (mt/with-dynamic-fn-redefs [settings/security-center-slack-channel (constantly "#security-alerts")]
            (with-send-redef (fn [notif & _] (reset! sent notif))
              (notification/notify-advisory! advisory)
              (let [slack-handler (first (filter #(= :channel/slack (:channel_type %)) (:handlers @sent)))]
                (is (some? slack-handler))
                (is (= "#security-alerts"
                       (get-in (first (:recipients slack-handler)) [:details :value])))))))))))

(deftest slack-handler-omitted-when-not-configured-test
  (testing "no Slack handler when security-center-slack-channel is nil"
    (let [sent (atom nil)]
      (mt/with-temp [:model/SecurityAdvisory advisory
                     (advisory-fixture {:advisory_id  "SC-SLACK-002"
                                        :severity     "low"
                                        :match_status "active"})]
        (mt/with-dynamic-fn-redefs [settings/security-center-slack-channel (constantly nil)]
          (with-send-redef (fn [notif & _] (reset! sent notif))
            (notification/notify-advisory! advisory)
            (is (empty? (filter #(= :channel/slack (:channel_type %)) (:handlers @sent))))))))))

(deftest slack-handler-omitted-when-token-invalid-test
  (testing "no Slack handler when slack token is not valid"
    (let [sent (atom nil)]
      (mt/with-temp [:model/SecurityAdvisory advisory
                     (advisory-fixture {:advisory_id  "SC-SLACK-003"
                                        :severity     "medium"
                                        :match_status "active"})]
        (mt/with-temporary-setting-values [slack-token-valid? false]
          (mt/with-dynamic-fn-redefs [settings/security-center-slack-channel (constantly "#alerts")]
            (with-send-redef (fn [notif & _] (reset! sent notif))
              (notification/notify-advisory! advisory)
              (is (empty? (filter #(= :channel/slack (:channel_type %)) (:handlers @sent)))))))))))

;;; -------------------------------------------- Test notification ----------------------------------------------------

(deftest send-test-notification-sends-via-pipeline-test
  (testing "send-test-notification! sends a notification with test advisory data"
    (let [sent (atom nil)]
      (with-send-redef (fn [notif & _] (reset! sent notif))
        (notification/send-test-notification! {:email-recipients nil :slack-channel nil})
        (is (= :notification/system-event (:payload_type @sent)))
        (is (= :event/security-advisory-match (get-in @sent [:payload :event_topic])))
        (let [obj (get-in @sent [:payload :event_info :object])]
          (is (= "TEST-0000" (:advisory_id obj)))
          (is (= :medium (:severity obj)))
          (is (re-find #"(?i)test" (:title obj)))
          (is (re-find #"(?i)test" (:description obj))))))))

(deftest send-test-notification-uses-passed-config-test
  (testing "send-test-notification! uses the passed config — not the saved settings"
    (let [sent              (atom nil)
          form-emails       [{:type :notification-recipient/external-email :details {:email "form@example.com"}}]
          saved-emails      [{:type :notification-recipient/external-email :details {:email "saved@example.com"}}]
          form-slack-channel "#form-channel"]
      (mt/with-temporary-setting-values [admin-email nil
                                         slack-token-valid? true]
        (mt/with-dynamic-fn-redefs [settings/security-center-email-recipients (constantly saved-emails)
                                    settings/security-center-slack-channel     (constantly "#saved-channel")]
          (with-send-redef (fn [notif & _] (reset! sent notif))
            (notification/send-test-notification! {:email-recipients form-emails
                                                   :slack-channel    form-slack-channel})
            (let [email-handler (first (filter #(= :channel/email (:channel_type %)) (:handlers @sent)))
                  slack-handler (first (filter #(= :channel/slack (:channel_type %)) (:handlers @sent)))]
              (is (= [{:type    :notification-recipient/external-email
                       :details {:email "form@example.com"}}]
                     (:recipients email-handler))
                  "uses the email recipients from the passed config, not the saved setting")
              (is (= "#form-channel"
                     (get-in (first (:recipients slack-handler)) [:details :value]))
                  "uses the Slack channel from the passed config, not the saved setting"))))))))

(deftest send-test-notification-does-not-publish-event-test
  (testing "send-test-notification! does not publish an audit event"
    (let [published (atom [])]
      (with-redefs [events/publish-event!               (fn [topic _] (swap! published conj topic))
                    channel.settings/email-configured?   (constantly true)
                    notification.send/send-notification! (constantly nil)]
        (notification/send-test-notification! {:email-recipients nil :slack-channel nil})
        (is (empty? @published))))))

(deftest send-test-notification-throws-when-no-channels-test
  (testing "send-test-notification! throws when no channels are configured"
    (mt/with-dynamic-fn-redefs [channel.settings/email-configured? (constantly false)]
      (is (thrown-with-msg? Exception #"No notification channels are configured"
                            (notification/send-test-notification! {:email-recipients nil
                                                                   :slack-channel    nil}))))))

;;; -------------------------------------------- Notification payload -------------------------------------------------

(deftest notification-payload-structure-test
  (testing "build-notification produces correct payload structure"
    (let [sent (atom nil)]
      (mt/with-temp [:model/SecurityAdvisory advisory
                     (advisory-fixture {:advisory_id  "SC-STRUCT-001"
                                        :severity     "high"
                                        :match_status "active"
                                        :title        "RCE in widget parser"
                                        :description  "Remote code execution"})]
        (with-send-redef (fn [notif & _] (reset! sent notif))
          (notification/notify-advisory! advisory)
          (is (= :notification/system-event (:payload_type @sent)))
          (is (= :event/security-advisory-match (get-in @sent [:payload :event_topic])))
          (let [obj (get-in @sent [:payload :event_info :object])]
            (is (= "SC-STRUCT-001" (:advisory_id obj)))
            (is (= :high (:severity obj)))
            (is (= :active (:match_status obj)))
            (is (= "RCE in widget parser" (:title obj)))
            (is (= "Remote code execution" (:description obj)))))))))

;;; ------------------------------------------- Partial delivery (GDGT-3144) -------------------------------------------

(defn- delivery-failure
  "The exception that `send-notification!` throws when the given channel types did not deliver."
  [& channel-types]
  (ex-info "Failed to deliver"
           {:error-code      :notification/delivery-failed
            :status-code     502
            :failed-handlers (for [channel-type channel-types]
                               {:handler_id nil :channel_type channel-type :channel_id nil :error_type "x"})}))

(defn- tracked-results!
  "Run `thunk` and return the Snowplow `security_advisory_notification_sent` results as {channel result}."
  [thunk]
  (let [events (atom [])]
    (mt/with-dynamic-fn-redefs [analytics/track-event! (fn [_schema data & _] (swap! events conj data))]
      (thunk))
    (into {} (for [{:keys [event event_detail result]} @events
                   :when (= "security_advisory_notification_sent" event)]
               [event_detail result]))))

(deftest notify-advisory-partial-delivery-test
  (testing "when email delivers and Slack fails, the advisory counts as notified and the channels are tracked apart"
    (mt/with-temp [:model/SecurityAdvisory advisory
                   (advisory-fixture {:advisory_id  "SC-PARTIAL-001"
                                      :severity     "critical"
                                      :match_status "active"})]
      (mt/with-temporary-setting-values [slack-token-valid? true]
        (mt/with-dynamic-fn-redefs [settings/security-center-slack-channel (constantly "#security-alerts")]
          (with-send-redef (fn [& _] (throw (delivery-failure :channel/slack)))
            (is (= {"email" "success" "slack" "failure"}
                   (tracked-results! #(notification/notify-advisory! advisory))))))
        (is (some? (:last_notified_at (t2/select-one :model/SecurityAdvisory :id (:id advisory)))))))))

(deftest notify-advisory-partial-delivery-logged-as-error-test
  (testing "when Slack fails, its undelivered advisory is logged as error"
    (mt/with-temp [:model/SecurityAdvisory advisory
                   (advisory-fixture {:advisory_id  "SC-PARTIAL-LOG-001"
                                      :severity     "critical"
                                      :match_status "active"})]
      (mt/with-temporary-setting-values [slack-token-valid? true]
        (mt/with-dynamic-fn-redefs [settings/security-center-slack-channel (constantly "#security-alerts")]
          (with-send-redef (fn [& _] (throw (delivery-failure :channel/slack)))
            (mt/with-log-messages-for-level [messages [metabase-enterprise.security-center.notification :error]]
              (tracked-results! #(notification/notify-advisory! advisory))
              (is (=? [{:level   :error
                        :message "Advisory SC-PARTIAL-LOG-001 was not delivered to channel/slack"}]
                      (messages))))))))))

(deftest notify-advisory-every-channel-failed-test
  (testing "when no channel delivers, notify-advisory! throws and last_notified_at stays unset, so the next sync retries"
    (mt/with-temp [:model/SecurityAdvisory advisory
                   (advisory-fixture {:advisory_id  "SC-PARTIAL-002"
                                      :severity     "critical"
                                      :match_status "active"})]
      (mt/with-temporary-setting-values [slack-token-valid? true]
        (mt/with-dynamic-fn-redefs [settings/security-center-slack-channel (constantly "#security-alerts")]
          (with-send-redef (fn [& _] (throw (delivery-failure :channel/email :channel/slack)))
            (is (= {"email" "failure" "slack" "failure"}
                   (tracked-results! #(is (thrown-with-msg? Exception #"Failed to deliver"
                                                            (notification/notify-advisory! advisory)))))))))
      (is (nil? (:last_notified_at (t2/select-one :model/SecurityAdvisory :id (:id advisory))))))))

(deftest notify-advisory-partial-delivery-through-the-pipeline-test
  (testing "the real send: email delivers, the Slack post fails, and the advisory counts as notified"
    (mt/with-temp [:model/SecurityAdvisory advisory
                   (advisory-fixture {:advisory_id  "SC-PARTIAL-003"
                                      :severity     "critical"
                                      :match_status "active"})]
      (mt/with-temporary-setting-values [slack-token-valid? true]
        (mt/with-dynamic-fn-redefs [settings/security-center-slack-channel (constantly "#security-alerts")
                                    notification.send/should-skip-retry? (constantly true)]
          (let [sent (atom [])]
            (with-redefs [events/publish-event!             (constantly nil)
                          channel.settings/email-configured? (constantly true)
                          channel/render-notification        (fn [channel-type & _] [{:channel channel-type}])
                          channel/send!                      (fn [{channel-type :type} _message]
                                                               (when (= :channel/slack channel-type)
                                                                 (throw (ex-info "channel_not_found" {})))
                                                               (swap! sent conj channel-type))]
              (notification/notify-advisory! advisory))
            (is (= [:channel/email] @sent)))))
      (is (some? (:last_notified_at (t2/select-one :model/SecurityAdvisory :id (:id advisory))))))))

(deftest email-addresses-test
  (testing "resolves users, group members and raw addresses to email addresses"
    (mt/with-temp [:model/User {inactive-id :id} {:email "gone@example.com", :is_active false}]
      (mt/with-dynamic-fn-redefs [settings/security-center-email-recipients
                                  (constantly [{:type :notification-recipient/user, :user_id (mt/user->id :rasta)}
                                               {:type :notification-recipient/user, :user_id inactive-id}
                                               {:type :notification-recipient/raw-value, :details {:value "sec@example.com"}}
                                               {:type :notification-recipient/raw-value, :details {:value "not an email"}}
                                               (admin-group-recipient)])]
        (let [addresses (notification/email-addresses)]
          (is (contains? addresses "rasta@metabase.com"))
          (is (contains? addresses "sec@example.com"))
          (is (contains? addresses "crowberto@metabase.com"))
          (is (not (contains? addresses "gone@example.com")))
          (is (not (contains? addresses "not an email")))))))
  (testing "leaves out the external addresses that subscription-allowed-domains doesn't allow, as the send does"
    (mt/with-premium-features #{:admin-security-center :email-allow-list}
      (mt/with-temporary-setting-values [subscription-allowed-domains "example.com"]
        (mt/with-dynamic-fn-redefs [settings/security-center-email-recipients
                                    (constantly [{:type :notification-recipient/raw-value, :details {:value "sec@example.com"}}
                                                 {:type :notification-recipient/raw-value, :details {:value "sec@vendor.com"}}])]
          (is (= #{"sec@example.com"} (notification/email-addresses))))))))

;;; ------------------------------------------- Failed channels (GDGT-3478) -------------------------------------------

(defn- failed-channels
  "The names of the channels recorded as failed for `advisory`, or nil when nothing was recorded."
  [advisory]
  (when-let [deliveries (t2/select-one-fn :notification_deliveries :model/SecurityAdvisory :id (:id advisory))]
    (mapv name (sort (keys deliveries)))))

(deftest notify-advisory-records-failed-channels-test
  (mt/with-temporary-setting-values [slack-token-valid? true]
    (mt/with-dynamic-fn-redefs [settings/security-center-slack-channel (constantly "#security-alerts")]
      (testing "a full delivery records no failed channel"
        (mt/with-temp [:model/SecurityAdvisory advisory (advisory-fixture {:advisory_id "SC-DELIV-001", :match_status "active"})]
          (with-send-redef (constantly nil)
            (notification/notify-advisory! advisory))
          (is (= [] (failed-channels advisory)))))
      (testing "a partial delivery records the failed channel and sets last_notified_at"
        (mt/with-temp [:model/SecurityAdvisory advisory (advisory-fixture {:advisory_id "SC-DELIV-002", :match_status "active"})]
          (with-send-redef (fn [& _] (throw (delivery-failure :channel/slack)))
            (notification/notify-advisory! advisory))
          (is (= ["slack"] (failed-channels advisory)))
          (is (some? (t2/select-one-fn :last_notified_at :model/SecurityAdvisory :id (:id advisory))))
          (testing "and the next full delivery clears it"
            (with-send-redef (constantly nil)
              (notification/notify-advisory! advisory))
            (is (= [] (failed-channels advisory))))))
      (testing "a failure on every channel records both and leaves last_notified_at unset"
        (mt/with-temp [:model/SecurityAdvisory advisory (advisory-fixture {:advisory_id "SC-DELIV-003", :match_status "active"})]
          (with-send-redef (fn [& _] (throw (delivery-failure :channel/email :channel/slack)))
            (is (thrown? Exception (notification/notify-advisory! advisory))))
          (is (= ["email" "slack"] (failed-channels advisory)))
          (is (nil? (t2/select-one-fn :last_notified_at :model/SecurityAdvisory :id (:id advisory))))))
      (testing "an email that no address receives records as failed, though the pipeline sends it without an error"
        (mt/with-temp [:model/SecurityAdvisory advisory (advisory-fixture {:advisory_id "SC-DELIV-005", :match_status "active"})]
          (mt/with-temporary-setting-values [admin-email nil]
            (mt/with-dynamic-fn-redefs [settings/security-center-email-recipients (constantly [])]
              (with-send-redef (constantly nil)
                (notification/notify-advisory! advisory)
                (is (= ["email"] (failed-channels advisory)))
                (testing "and when it is the only channel, the advisory isn't notified"
                  (mt/with-dynamic-fn-redefs [settings/security-center-slack-channel (constantly nil)]
                    (mt/with-temp [:model/SecurityAdvisory email-only (advisory-fixture {:advisory_id "SC-DELIV-006", :match_status "active"})]
                      (is (thrown-with-msg? Exception #"no email recipient has an address"
                                            (notification/notify-advisory! email-only)))
                      (is (= ["email"] (failed-channels email-only)))
                      (is (nil? (t2/select-one-fn :last_notified_at :model/SecurityAdvisory :id (:id email-only))))))))))))
      (testing "an error outside delivery records nothing"
        (mt/with-temp [:model/SecurityAdvisory advisory (advisory-fixture {:advisory_id "SC-DELIV-004", :match_status "active"})]
          (with-send-redef (fn [& _] (throw (ex-info "boom" {})))
            (is (thrown? Exception (notification/notify-advisory! advisory))))
          (is (nil? (failed-channels advisory))))))))

(deftest ^:parallel failed-channel-types-fingerprints-test
  (let [advisory {:notification_deliveries {:email "e1", :slack "s1"}}]
    (testing "a failure counts while its channel's fingerprint is the current one"
      (is (= #{:channel/email :channel/slack}
             (notification/failed-channel-types advisory {:channel/email "e1", :channel/slack "s1"}))))
    (testing "and not once the channel's settings changed, or it was turned off"
      (is (= #{:channel/email}
             (notification/failed-channel-types advisory {:channel/email "e1", :channel/slack "s2"})))
      (is (= #{} (notification/failed-channel-types advisory {:channel/slack "s2"}))))))

(deftest failed-channel-types-test
  (testing "a recorded failure stops counting once the Slack channel or the SMTP settings change"
    (mt/with-temporary-setting-values [slack-token-valid? true
                                       email-smtp-host    "smtp.example.com"
                                       email-smtp-port    587]
      (mt/with-dynamic-fn-redefs [settings/security-center-slack-channel (constantly "#security-alerts")]
        (mt/with-temp [:model/SecurityAdvisory advisory (advisory-fixture {:advisory_id "SC-FP-001", :match_status "active"})]
          (with-send-redef (fn [& _] (throw (delivery-failure :channel/email :channel/slack)))
            (is (thrown? Exception (notification/notify-advisory! advisory))))
          (let [advisory (t2/select-one :model/SecurityAdvisory :id (:id advisory))]
            (is (= #{:channel/email :channel/slack} (notification/failed-channel-types advisory)))
            (mt/with-dynamic-fn-redefs [settings/security-center-slack-channel (constantly "#other")]
              (is (= #{:channel/email} (notification/failed-channel-types advisory))))
            (mt/with-temporary-setting-values [email-smtp-host "smtp.other.com"]
              (is (= #{:channel/slack} (notification/failed-channel-types advisory))))))))))

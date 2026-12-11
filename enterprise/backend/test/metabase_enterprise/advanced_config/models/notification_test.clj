(ns metabase-enterprise.advanced-config.models.notification-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.channel.email.messages :as messages]
   [metabase.notification.core :as notification]
   [metabase.notification.models :as models.notification]
   [metabase.notification.test-util :as notification.tu]
   [metabase.test :as mt]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(deftest subscription-allowed-domains-set-test
  (testing "Allowed domains are returned only when the feature is enabled"
    (mt/with-temporary-setting-values [subscription-allowed-domains "metabase.com,toucan.farm"]
      (mt/with-premium-features #{:email-allow-list}
        (is (= #{"metabase.com" "toucan.farm"} (models.notification/subscription-allowed-domains-set))))
      (mt/with-premium-features #{}
        (is (nil? (models.notification/subscription-allowed-domains-set))))))
  (testing "An unset or empty allow-list does not restrict recipients"
    (mt/with-premium-features #{:email-allow-list}
      (mt/with-temporary-setting-values [subscription-allowed-domains nil]
        (is (nil? (models.notification/subscription-allowed-domains-set))))
      (mt/with-temporary-setting-values [subscription-allowed-domains ""]
        (is (nil? (models.notification/subscription-allowed-domains-set)))))))

(deftest validate-email-domains-test
  (mt/with-temp [:model/Pulse {pulse-id :id}]
    (doseq [operation       [:create :update]
            allowed-domains [nil
                             #{"metabase.com"}
                             #{"metabase.com" "toucan.farm"}]
            emails          [nil
                             ["cam@metabase.com"]
                             ["cam@metabase.com" "cam@toucan.farm"]
                             ["cam@metabase.com" "cam@disallowed-domain.com"]]
            :let            [fail? (and allowed-domains
                                        (not (every? (fn [email]
                                                       (contains? allowed-domains (u/email->domain email)))
                                                     emails)))]]
      (mt/with-premium-features #{:email-allow-list}
        (mt/with-temporary-setting-values [subscription-allowed-domains (str/join "," allowed-domains)]
          ;; `with-premium-features` and `with-temporary-setting-values` will add `testing` context for the other
          ;; stuff.
          (testing (str (format "\nOperation = %s" operation)
                        (format "\nEmails = %s" (pr-str emails)))
            (let [thunk (case operation
                          :create
                          #(first (t2/insert-returning-instances! :model/PulseChannel
                                                                  (merge (mt/with-temp-defaults :model/PulseChannel)
                                                                         {:pulse_id pulse-id, :details {:emails emails}})))

                          :update
                          #(mt/with-temp [:model/PulseChannel {pulse-channel-id :id} {:pulse_id pulse-id}]
                             (t2/update! :model/PulseChannel :id pulse-channel-id {:details {:emails emails}})))]
              (if fail?
                (testing "should fail"
                  (is (thrown-with-msg?
                       clojure.lang.ExceptionInfo
                       #"The following email addresses are not allowed: .*"
                       (thunk))))
                (testing "should succeed"
                  (is (thunk)))))))))))

(deftest notification-recipient-validate-email-domains-test
  (testing "every write path of a raw-value NotificationRecipient enforces subscription-allowed-domains (SEC-662)"
    (mt/with-premium-features #{:email-allow-list}
      (mt/with-temporary-setting-values [subscription-allowed-domains nil]
        (let [allowed-email    "cam@metabase.com"
              disallowed-email "cam@disallowed-domain.com"
              recipient        (fn [email] {:type :notification-recipient/raw-value :details {:value email}})]
          (notification.tu/with-card-notification
            [notification {:handlers [{:channel_type :channel/email
                                       :recipients   (mapv recipient [allowed-email disallowed-email])}]}]
            (let [handler-id (-> notification :handlers first :id)
                  unsubscribe (fn [email]
                                (:undo_token
                                 (mt/client :post 200 "notification/unsubscribe"
                                            {:notification-handler-id handler-id
                                             :email                   email
                                             :hash (messages/generate-notification-unsubscribe-hash handler-id email)})))
                  allowed-token    (unsubscribe allowed-email)
                  disallowed-token (unsubscribe disallowed-email)
                  undo             (fn [status token]
                                     (mt/client :post status "notification/unsubscribe/undo" {:undo_token token}))]
              (mt/with-temporary-setting-values [subscription-allowed-domains "metabase.com"]
                (testing "direct insert of a disallowed email fails"
                  (is (thrown-with-msg?
                       clojure.lang.ExceptionInfo
                       #"The following email addresses are not allowed: .*"
                       (t2/insert! :model/NotificationRecipient
                                   (assoc (recipient disallowed-email) :notification_handler_id handler-id)))))
                (testing "Undo respects a domain allow-list added after the unsubscribe"
                  (is (= "The following email addresses are not allowed: cam@disallowed-domain.com"
                         (undo 403 disallowed-token)))
                  (is (not (t2/exists? :model/NotificationRecipient :notification_handler_id handler-id)))
                  (is (=? {:status "success"} (undo 200 allowed-token)))
                  (is (t2/exists? :model/NotificationRecipient :notification_handler_id handler-id)))))))))))

(deftest validate-email-handlers!-test
  (testing "validate-email-handlers! throws on disallowed raw external recipient"
    (let [handler (fn [email] {:channel_type :channel/email
                               :recipients   [{:type :notification-recipient/raw-value :details {:value email}}
                                              {:type :notification-recipient/user :user {:email "someone@evil.com"}}]})]
      (mt/with-premium-features #{:email-allow-list}
        (mt/with-temporary-setting-values [subscription-allowed-domains "metabase.com"]
          (testing "throws for a disallowed external recipient"
            (is (thrown-with-msg?
                 clojure.lang.ExceptionInfo
                 #"not allowed"
                 (models.notification/validate-email-handlers! [(handler "attacker@evil.com")]))))
          (testing "does not throw for an allowed external recipient (user recipients are never domain-checked)"
            (is (nil? (models.notification/validate-email-handlers! [(handler "cam@metabase.com")]))))))
      (testing "no-op without the :email-allow-list feature"
        (mt/with-premium-features #{}
          (mt/with-temporary-setting-values [subscription-allowed-domains "metabase.com"]
            (is (nil? (models.notification/validate-email-handlers! [(handler "attacker@evil.com")])))))))))

(deftest existing-notification-sends-to-recipients-on-allowed-domains-test
  (testing "recipient added before subscription-allowed-domains narrowed does not stop sending to allowed recipients"
    (mt/with-premium-features #{:email-allow-list}
      (notification.tu/with-card-notification
        [notification {:notification-card {:send_condition :has_result}
                       :handlers          [{:channel_type :channel/email
                                            :recipients   [{:type    :notification-recipient/raw-value
                                                            :details {:value "cam@metabase.com"}}
                                                           {:type    :notification-recipient/raw-value
                                                            :details {:value "cam@disallowed-domain.com"}}]}]}]
        (mt/with-temporary-setting-values [subscription-allowed-domains "metabase.com"]
          (notification.tu/with-channel-fixtures [:channel/email]
            (let [emails     (notification.tu/with-mock-inbox-email!
                               (notification/send-notification! notification :notification/sync? true))
                  recipients (into #{} (mapcat #(concat (:to %) (:bcc %))) emails)]
              (is (contains? recipients "cam@metabase.com"))
              (is (not (contains? recipients "cam@disallowed-domain.com"))))))))))

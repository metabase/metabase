(ns metabase-enterprise.advanced-config.models.notification-test
  (:require
   [clojure.test :refer :all]
   [metabase.channel.email.messages :as messages]
   [metabase.notification.core :as notification]
   [metabase.notification.models :as models.notification]
   [metabase.notification.test-util :as notification.tu]
   [metabase.notification.write :as notification.write]
   [metabase.test :as mt]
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
                (testing "a create with a disallowed email fails"
                  (is (= "The following email addresses are not allowed: cam@disallowed-domain.com"
                         (mt/user-http-request :crowberto :post 403 "notification"
                                               {:payload_type "notification/card"
                                                :payload      {:card_id (-> notification :payload :card_id)}
                                                :handlers     [{:channel_type "channel/email"
                                                                :recipients   [(recipient disallowed-email)]}]}))))
                (testing "Undo respects a domain allow-list added after the unsubscribe"
                  (is (= "The following email addresses are not allowed: cam@disallowed-domain.com"
                         (undo 403 disallowed-token)))
                  (is (not (t2/exists? :model/NotificationRecipient :notification_handler_id handler-id)))
                  (is (=? {:status "success"} (undo 200 allowed-token)))
                  (is (t2/exists? :model/NotificationRecipient :notification_handler_id handler-id)))))))))))

(deftest allowed-domains-of-a-new-notification-test
  (let [seal (fn [email]
               (mt/with-test-user :crowberto
                 (notification.write/new-notification
                  {:payload_type :notification/testing
                   :handlers     [{:channel_type :channel/email
                                   :recipients   [{:type :notification-recipient/raw-value :details {:value email}}
                                                  {:type :notification-recipient/user :user_id (mt/user->id :rasta)}]}]}
                  nil)))]
    (mt/with-premium-features #{:email-allow-list}
      (mt/with-temporary-setting-values [subscription-allowed-domains "example.com"]
        (testing "throws for a disallowed external recipient"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not allowed" (seal "attacker@evil.com"))))
        (testing "does not throw for an allowed external recipient (user recipients are never domain-checked)"
          (is (some? (seal "cam@example.com"))))))
    (testing "no-op without the :email-allow-list feature"
      (mt/with-premium-features #{}
        (mt/with-temporary-setting-values [subscription-allowed-domains "example.com"]
          (is (some? (seal "attacker@evil.com"))))))))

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

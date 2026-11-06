(ns metabase-enterprise.advanced-config.models.notification-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.channel.email.messages :as messages]
   [metabase.notification.core :as notification]
   [metabase.notification.test-util :as notification.tu]
   [metabase.notification.write :as notification.write]
   [metabase.pulse.write :as pulse.write]
   [metabase.test :as mt]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(deftest validate-email-domains-test
  (testing "A change of the address list of a subscription is judged on the addresses it adds"
    (doseq [operation       [:add :remove]
            allowed-domains [nil
                             #{"metabase.com"}
                             #{"metabase.com" "toucan.farm"}]
            emails          [nil
                             ["cam@metabase.com"]
                             ["cam@metabase.com" "cam@toucan.farm"]
                             ["cam@metabase.com" "cam@disallowed-domain.com"]]
            :let            [fail? (and (= :add operation)
                                        allowed-domains
                                        (not (every? (fn [email]
                                                       (contains? allowed-domains (u/email->domain email)))
                                                     emails)))]]
      (mt/with-premium-features #{:email-allow-list}
        (mt/with-temporary-setting-values [subscription-allowed-domains (str/join "," allowed-domains)]
          (testing (str (format "\nOperation = %s" operation)
                        (format "\nEmails = %s" (pr-str emails)))
            (let [thunk #(case operation
                           :add    (pulse.write/email-change 1 [] emails)
                           :remove (pulse.write/email-change 1 emails []))]
              (if fail?
                (testing "should fail"
                  (is (thrown-with-msg?
                       clojure.lang.ExceptionInfo
                       #"The following email addresses are not allowed: .*"
                       (thunk))))
                (testing "should succeed"
                  (is (thunk)))))))))))

(defn- api:unsubscribe-undo
  [expected-status handler-id email]
  (mt/client :post expected-status "notification/unsubscribe/undo"
             {:notification-handler-id handler-id
              :email                   email
              :hash                    (messages/generate-notification-unsubscribe-hash handler-id email)}))

(deftest notification-recipient-validate-email-domains-test
  (testing "every write path of a raw-value NotificationRecipient enforces subscription-allowed-domains (SEC-662)"
    (mt/with-premium-features #{:email-allow-list}
      (mt/with-temporary-setting-values [subscription-allowed-domains "metabase.com"]
        (notification.tu/with-card-notification
          [notification {:handlers [{:channel_type :channel/email
                                     :recipients   []}]}]
          (let [handler-id (-> notification :handlers first :id)]
            (testing "restoring a recipient with a disallowed email fails"
              (is (thrown-with-msg?
                   clojure.lang.ExceptionInfo
                   #"The following email addresses are not allowed: .*"
                   (notification.write/recipient-restore "cam@disallowed-domain.com"))))
            (testing "POST /api/notification/unsubscribe/undo with a disallowed email fails"
              (is (= "The following email addresses are not allowed: cam@disallowed-domain.com"
                     (api:unsubscribe-undo 403 handler-id "cam@disallowed-domain.com")))
              (is (not (t2/exists? :model/NotificationRecipient :notification_handler_id handler-id))))
            (testing "POST /api/notification/unsubscribe/undo with an allowed email succeeds"
              (is (=? {:status "success"}
                      (api:unsubscribe-undo 200 handler-id "cam@metabase.com")))
              (is (t2/exists? :model/NotificationRecipient :notification_handler_id handler-id)))))))))

(deftest stored-address-outside-the-allow-list-is-not-judged-again-test
  (testing "An alert whose stored address is outside the allow-list (the list changed since) can still be paused, but
            adding such an address is refused"
    (mt/with-premium-features #{:email-allow-list}
      (mt/with-temporary-setting-values [subscription-allowed-domains "metabase.com"]
        (notification.tu/with-card-notification
          [notification {:handlers [{:channel_type :channel/email
                                     :recipients   [{:type    :notification-recipient/raw-value
                                                     :details {:value "old@disallowed-domain.com"}}]}]}]
          (let [url (format "notification/%d" (:id notification))]
            (is (false? (:active (mt/user-http-request :crowberto :put 200 url (assoc notification :active false)))))
            (is (= "The following email addresses are not allowed: new@disallowed-domain.com"
                   (mt/user-http-request :crowberto :put 403 url
                                         (update-in notification [:handlers 0 :recipients] conj
                                                    {:type    :notification-recipient/raw-value
                                                     :details {:value "new@disallowed-domain.com"}}))))))))))

(deftest send-skips-only-disallowed-recipients-test
  (testing "a send delivers to every recipient the allow-list permits, and skips only the addresses it does not"
    ;; the rows are written before the allow-list is set: it was narrowed after they were stored
    (notification.tu/with-card-notification
      [notification {:notification-card {:send_condition :has_result}
                     :handlers          [{:channel_type :channel/email
                                          :recipients   [{:type    :notification-recipient/user
                                                          :user_id (mt/user->id :rasta)}
                                                         {:type    :notification-recipient/raw-value
                                                          :details {:value "ok@metabase.com"}}
                                                         {:type    :notification-recipient/raw-value
                                                          :details {:value "no@disallowed.com"}}]}
                                         {:channel_type :channel/email
                                          :recipients   [{:type    :notification-recipient/user
                                                          :user_id (mt/user->id :crowberto)}]}]}]
      (mt/with-premium-features #{:email-allow-list}
        (mt/with-temporary-setting-values [subscription-allowed-domains "metabase.com"]
          (notification.tu/with-channel-fixtures [:channel/email]
            (is (= #{"rasta@metabase.com" "ok@metabase.com" "crowberto@metabase.com"}
                   (->> (notification.tu/with-captured-channel-send!
                          (notification/send-notification! notification))
                        :channel/email
                        (mapcat :recipients)
                        set)))))))))

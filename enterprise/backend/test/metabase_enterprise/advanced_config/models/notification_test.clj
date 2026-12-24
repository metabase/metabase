(ns metabase-enterprise.advanced-config.models.notification-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.channel.email.messages :as messages]
   [metabase.mcp.v2.registry :as registry]
   [metabase.mcp.v2.test-util :as v2.tu]
   [metabase.mcp.v2.tools.alert :as tools.alert]
   [metabase.notification.core :as notification]
   [metabase.notification.models :as models.notification]
   [metabase.notification.test-util :as notification.tu]
   [metabase.notification.write :as notification.write]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [toucan2.core :as t2]))

(comment tools.alert/keep-me)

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
                (testing "restoring a recipient with a disallowed email fails"
                  (is (thrown-with-msg?
                       clojure.lang.ExceptionInfo
                       #"The following email addresses are not allowed: .*"
                       (notification.write/recipient-restore disallowed-email handler-id))))
                (testing "Undo respects a domain allow-list added after the unsubscribe"
                  (is (= "The following email addresses are not allowed: cam@disallowed-domain.com"
                         (undo 403 disallowed-token)))
                  (is (not (t2/exists? :model/NotificationRecipient :notification_handler_id handler-id)))
                  (is (=? {:status "success"} (undo 200 allowed-token)))
                  (is (t2/exists? :model/NotificationRecipient :notification_handler_id handler-id)))))))))))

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
                                                     :details {:value "new@disallowed-domain.com"}})))))))))
  (testing "MCP alert_write update pauses an alert whose stored address the allow-list now excludes"
    (notification.tu/with-card-notification
      [{id :id} {:handlers [{:channel_type :channel/email
                             :recipients   [{:type    :notification-recipient/raw-value
                                             :details {:value "old@disallowed-domain.com"}}]}]}]
      (mt/with-premium-features #{:email-allow-list}
        (mt/with-temporary-setting-values [subscription-allowed-domains "metabase.com"]
          (testing "premise: the alert is active"
            (is (true? (t2/select-one-fn :active :model/Notification :id id))))
          (let [{:keys [result error]} (mt/with-current-user (mt/user->id :crowberto)
                                         (registry/call-tool v2.tu/all-scopes nil "alert_write"
                                                             (-> {:method "update" :id id :active false}
                                                                 json/encode json/decode+kw)))]
            (is (not (or error (:isError result))) (pr-str (or error result)))
            (is (false? (t2/select-one-fn :active :model/Notification :id id)))))))))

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
      (let [permitted #{"rasta@metabase.com" "ok@metabase.com" "crowberto@metabase.com"}
            emailed   (fn [send!]
                        (notification.tu/with-channel-fixtures [:channel/email]
                          (->> (notification.tu/with-captured-channel-send! (send!))
                               :channel/email
                               (mapcat :recipients)
                               set)))]
        (doseq [[path send!] [["the scheduled send" #(notification/send-notification! notification)]
                              ["POST /api/notification/:id/send"
                               #(mt/user-http-request-full-response :crowberto :post
                                                                    (format "notification/%d/send" (:id notification))
                                                                    {})]]]
          (testing path
            (mt/with-premium-features #{:email-allow-list}
              (testing "control: with no allow-list the send reaches every address"
                (mt/with-temporary-setting-values [subscription-allowed-domains nil]
                  (is (= (conj permitted "no@disallowed.com") (emailed send!)))))
              (mt/with-temporary-setting-values [subscription-allowed-domains "metabase.com"]
                (is (= permitted (emailed send!)))))))))))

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

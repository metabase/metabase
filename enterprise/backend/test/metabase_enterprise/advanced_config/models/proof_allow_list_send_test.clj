(ns metabase-enterprise.advanced-config.models.proof-allow-list-send-test
  "After the email allow-list is narrowed, a send delivers to every recipient the list permits and skips only the
  addresses it excludes: the scheduled alert send, the send of a saved alert, and the scheduled send of a dashboard
  subscription."
  (:require
   [clojure.test :refer :all]
   [metabase.notification.core :as notification]
   [metabase.notification.test-util :as notification.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]))

(use-fixtures :once (fixtures/initialize :test-users-personal-collections :notifications))

(def ^:private permitted
  #{"rasta@metabase.com" "ok@metabase.com" "crowberto@metabase.com"})

(def ^:private everyone
  (conj permitted "no@disallowed.com"))

(defn- email-recipients
  [captured]
  (->> captured :channel/email (mapcat :recipients) set))

(defmacro ^{:private true :clj-kondo/lint-as 'clojure.core/fn} with-alert-stored-before-the-list-narrowed
  "Bind `notification` to an alert with two email destinations: Rasta, ok@metabase.com and no@disallowed.com; and
  Crowberto. Bind `send-unnarrowed` to a function that runs a thunk with no allow-list. Run `body` with the
  allow-list narrowed to metabase.com after the rows were stored."
  [[notification send-unnarrowed] & body]
  `(notification.tu/with-card-notification
     [~notification {:notification-card {:send_condition :has_result}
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
     (let [~send-unnarrowed (fn [thunk#]
                              (notification.tu/with-channel-fixtures [:channel/email]
                                (email-recipients (notification.tu/with-captured-channel-send! (thunk#)))))]
       (mt/with-premium-features #{:email-allow-list}
         (mt/with-temporary-setting-values [~'subscription-allowed-domains "metabase.com"]
           (notification.tu/with-channel-fixtures [:channel/email]
             ~@body))))))

(deftest scheduled-alert-send-skips-only-excluded-addresses-test
  (testing "the scheduled send of an alert delivers to the permitted recipients"
    (with-alert-stored-before-the-list-narrowed [notification send-unnarrowed]
      (testing "control: with no allow-list the send reaches every address"
        (mt/with-temporary-setting-values [subscription-allowed-domains nil]
          (is (= everyone (send-unnarrowed #(notification/send-notification! notification))))))
      (is (= permitted
             (email-recipients (notification.tu/with-captured-channel-send!
                                 (try
                                   (notification/send-notification! notification)
                                   (catch Exception _ nil)))))))))

(deftest saved-alert-send-skips-only-excluded-addresses-test
  (testing "POST /api/notification/:id/send delivers to the permitted recipients"
    (with-alert-stored-before-the-list-narrowed [notification send-unnarrowed]
      (testing "control: with no allow-list the send reaches every address"
        (mt/with-temporary-setting-values [subscription-allowed-domains nil]
          (is (= everyone (send-unnarrowed #(mt/user-http-request-full-response :crowberto :post
                                                                                (format "notification/%d/send" (:id notification))
                                                                                {}))))))
      (is (= permitted
             (email-recipients (notification.tu/with-captured-channel-send!
                                 (mt/user-http-request-full-response :crowberto :post
                                                                     (format "notification/%d/send" (:id notification))
                                                                     {}))))))))

(deftest scheduled-subscription-send-skips-only-excluded-addresses-test
  (testing "the scheduled send of a dashboard subscription delivers its email to the permitted recipients"
    (notification.tu/with-dashboard-notification
      [subscription {:notification  {:creator_id (mt/user->id :rasta)}
                     :subscriptions [notification.tu/default-cron-subscription]
                     :handlers      [(notification.tu/email-handler [(mt/user->id :rasta) "ok@metabase.com" "no@disallowed.com"])]}]
      (let [recipients #(notification.tu/with-channel-fixtures [:channel/email]
                          (email-recipients (notification.tu/send-dashboard-notification! subscription)))]
        (testing "control: with no allow-list the send reaches every address"
          (is (= #{"rasta@metabase.com" "ok@metabase.com" "no@disallowed.com"} (recipients))))
        (mt/with-premium-features #{:email-allow-list}
          (mt/with-temporary-setting-values [subscription-allowed-domains "metabase.com"]
            (is (= #{"rasta@metabase.com" "ok@metabase.com"} (recipients)))))))))

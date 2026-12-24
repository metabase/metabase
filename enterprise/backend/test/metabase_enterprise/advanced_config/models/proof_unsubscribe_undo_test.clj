(ns metabase-enterprise.advanced-config.models.proof-unsubscribe-undo-test
  "The link in an email that takes an address off a notification, and the undo of it, with a list of allowed email domains
  that was narrowed after the addresses were stored."
  (:require
   [clojure.test :refer :all]
   [metabase.channel.email.messages :as messages]
   [metabase.notification.test-util :as notification.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :test-users :notifications))

(deftest unsubscribe-and-undo-test
  (testing "Unsubscribing works while another stored address is outside the allowed domains, and the undo adds an address
            back only if its domain is allowed"
    (let [handler {:channel_type :channel/email
                   :recipients   (for [email ["old@excluded.com" "new@excluded.com" "a@metabase.com"]]
                                   {:type :notification-recipient/raw-value :details {:value email}})}
          check   (fn [{:keys [handlers]}]
                    (let [handler-id   (:id (first handlers))
                          unsubscribe! (fn [email]
                                         (:undo_token
                                          (mt/client :post 200 "notification/unsubscribe"
                                                     {:notification-handler-id handler-id
                                                      :email                   email
                                                      :hash                    (messages/generate-notification-unsubscribe-hash handler-id email)})))
                          undo!        (fn [status token]
                                         (mt/client :post status "notification/unsubscribe/undo" {:undo_token token}))
                          emails       #(t2/select-fn-set (comp :value :details) :model/NotificationRecipient
                                                          :notification_handler_id handler-id)]
                      (mt/with-premium-features #{:email-allow-list}
                        (mt/with-temporary-setting-values [subscription-allowed-domains "metabase.com"]
                          (let [allowed  (unsubscribe! "a@metabase.com")
                                excluded (unsubscribe! "new@excluded.com")]
                            (is (= #{"old@excluded.com"} (emails)))
                            (undo! 403 excluded)
                            (undo! 200 allowed)
                            (is (= #{"old@excluded.com" "a@metabase.com"} (emails))))))))]
      (testing "an alert"
        (notification.tu/with-card-notification [notification {:handlers [handler]}]
          (check notification)))
      (testing "a dashboard subscription"
        (notification.tu/with-dashboard-notification [notification {:handlers [handler]}]
          (check notification))))))

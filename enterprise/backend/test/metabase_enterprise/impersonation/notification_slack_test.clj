(ns metabase-enterprise.impersonation.notification-slack-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.impersonation.util-test :as impersonation.util-test]
   [metabase.notification.test-util :as notification.tu]
   [metabase.test :as mt]))

(deftest impersonated-users-cannot-create-slack-handlers-test
  (testing "POST /api/notification refuses a Slack handler from an impersonated user"
    (mt/with-premium-features #{:advanced-permissions}
      (notification.tu/with-notification-cleanup!
        (mt/with-temp [:model/Card {card-id :id} {}]
          (let [body {:payload_type  :notification/card
                      :payload       {:card_id card-id :send_condition :has_result :send_once false}
                      :subscriptions [{:type :notification-subscription/cron :cron_schedule "0 0 0 * * ?"}]
                      :handlers      [{:channel_type :channel/slack
                                       :recipients   [{:type    :notification-recipient/raw-value
                                                       :details {:value "#general" :channel_id "C1"}}]}]}]
            (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "KEY"}]
                                                           :attributes     {"KEY" "VAL"}}
              (is (= "You cannot send to Slack."
                     (mt/user-http-request :rasta :post 403 "notification" body))))
            (testing "control: a user without an impersonation policy creates it"
              (notification.tu/with-channel-fixtures [:channel/slack]
                (mt/user-http-request :rasta :post 200 "notification" body)))))))))

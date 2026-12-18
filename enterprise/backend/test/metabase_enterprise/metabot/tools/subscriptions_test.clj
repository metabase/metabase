(ns metabase-enterprise.metabot.tools.subscriptions-test
  (:require
   [clojure.test :refer :all]
   [metabase.api-scope.core :as api-scope]
   [metabase.channel.settings :as channel.settings]
   [metabase.metabot.tools.core :as tools.core]
   [metabase.metabot.tools.runtime :as tools.runtime]
   [metabase.metabot.tools.subscriptions :as agent-subscriptions]
   [metabase.metabot.tools.subscriptions-test :as subscriptions-test]
   [metabase.permissions.core :as perms]
   [metabase.test :as mt]))

(defn- subscribe [dashboard-id]
  (tools.runtime/invoke (tools.core/entries [agent-subscriptions/create-dashboard-subscription-tool])
                        {:profile-id :internal
                         :metabot    nil
                         :user-scope api-scope/unrestricted
                         :tool-names #{"create_dashboard_subscription"}}
                        "create_dashboard_subscription"
                        {:dashboard_id  dashboard-id
                         :slack_channel "#data-team"
                         :schedule      {:frequency "daily" :hour 9}}))

(deftest subscription-permission-test
  (testing "under advanced permissions, a user needs the subscription permission to subscribe to a dashboard"
    (mt/with-premium-features #{:advanced-permissions}
      (mt/with-model-cleanup [:model/Notification]
        (mt/with-dynamic-fn-redefs [channel.settings/slack-configured?                  (constantly true)
                                    channel.settings/slack-cached-channels-and-usernames
                                    (constantly {:channels [{:display-name "#data-team" :name "data-team" :id "C123"}]})]
          (mt/with-temp [:model/Dashboard     {dash-id :id} {}
                         :model/Card          {card-id :id} {}
                         :model/DashboardCard _             {:dashboard_id dash-id :card_id card-id}]
            (mt/with-user-in-groups [group {:name "Subscribers"}
                                     user  [group]]
              (try
                (perms/revoke-application-permissions! (perms/all-users-group) :subscription)
                (testing "without it, the tool is refused and creates nothing"
                  (mt/with-current-user (:id user)
                    (is (= {:class        :unrecoverable
                            :code         ::agent-subscriptions/no-subscription-permission
                            :user-message "You don't have permission to create a subscription for this dashboard."}
                           (:error (subscribe dash-id)))))
                  (is (empty? (subscriptions-test/dashboard-notifications dash-id))))
                (testing "with it, the subscription is created"
                  (perms/grant-application-permissions! group :subscription)
                  (mt/with-current-user (:id user)
                    (is (nil? (:error (subscribe dash-id)))))
                  (is (= 1 (count (subscriptions-test/dashboard-notifications dash-id)))))
                (finally
                  (perms/grant-application-permissions! (perms/all-users-group) :subscription))))))))))

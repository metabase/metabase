(ns metabase.metabot.tools.create-dashboard-subscription-test
  (:require
   [clojure.test :refer :all]
   [metabase.api-scope.core :as api-scope]
   [metabase.channel.settings :as channel.settings]
   [metabase.metabot.tools.core :as tools.core]
   [metabase.metabot.tools.create-alert :as tools.create-alert]
   [metabase.metabot.tools.create-dashboard-subscription :as tools.create-dashboard-subscription]
   [metabase.metabot.tools.runtime :as tools.runtime]
   [metabase.metabot.tools.subscriptions-test :as subscriptions-test]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(def ^:private fake-channels
  {:channels [{:display-name "#data-team" :name "data-team" :id "C123"}]})

(def ^:private daily-schedule {:frequency "daily" :hour 9})

(defn- subscribe
  "Run `create_dashboard_subscription` through the Slack agent loop and return its result.
  The call comes from Slack conversation `channel-id`."
  [args channel-id]
  (tools.runtime/invoke (tools.core/entries
                         [tools.create-dashboard-subscription/slackbot-create-dashboard-subscription-tool])
                        {:profile-id  :slackbot
                         :metabot     nil
                         :user-scope  api-scope/unrestricted
                         :tool-names  #{"create_dashboard_subscription" "search"}
                         :memory-atom (atom {:context (cond-> {} channel-id (assoc :slack_channel_id channel-id))})}
                        "create_dashboard_subscription"
                        args))

(deftest subscribes-the-current-conversation-test
  (mt/with-model-cleanup [:model/Notification :model/Pulse]
    (mt/with-dynamic-fn-redefs [channel.settings/slack-configured?                  (constantly true)
                                channel.settings/slack-cached-channels-and-usernames (constantly fake-channels)]
      (mt/with-current-user (mt/user->id :crowberto)
        (mt/with-temp [:model/Dashboard     {dash-id :id}     {:name "Sales"}
                       :model/Card          {card-id :id}     {}
                       :model/DashboardCard {dashcard-id :id} {:dashboard_id dash-id :card_id card-id}]
          (let [{:keys [output error]} (subscribe {:dashboard_id dash-id :schedule daily-schedule}
                                                  "C123")
                [notification :as notifications] (subscriptions-test/dashboard-notifications dash-id)]
            (is (nil? error))
            (is (= 1 (count notifications)))
            (is (= (str "Created subscription " (:id notification) " to dashboard \"Sales\" (ID " dash-id
                        "), posting to #data-team.")
                   output))
            (is (=? {:payload_type  :notification/dashboard
                     :creator_id    (mt/user->id :crowberto)
                     :payload       {:dashboard_id                     dash-id
                                     :skip_if_empty                    false
                                     :dashboard_subscription_dashcards [{:card_id           card-id
                                                                         :dashboard_card_id dashcard-id
                                                                         :include_csv       false
                                                                         :include_xls       false}]}
                     :subscriptions [{:type          :notification-subscription/cron
                                      :cron_schedule "0 0 9 * * ? *"}]
                     :handlers      [{:channel_type :channel/slack
                                      :recipients   [{:type    :notification-recipient/raw-value
                                                      :details {:value "#data-team"}}]}]}
                    notification))
            (is (not (t2/exists? :model/Pulse :dashboard_id dash-id)))))))))

(deftest ^:parallel outside-slack-test
  (testing "a subscription requires a Slack conversation as its destination"
    (is (= {:class        :unrecoverable
            :code         ::tools.create-alert/not-in-slack
            :user-message "This can only be set up from a Slack conversation."}
           (:error (subscribe {:dashboard_id 1 :schedule daily-schedule} nil))))))

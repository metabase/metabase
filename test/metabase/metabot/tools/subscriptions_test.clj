(ns metabase.metabot.tools.subscriptions-test
  "Test the Chat profile's dashboard subscription tool and the code shared with the Slack profile."
  (:require
   [clojure.test :refer :all]
   [metabase.api-scope.core :as api-scope]
   [metabase.channel.settings :as channel.settings]
   [metabase.metabot.test-util :as test-util]
   [metabase.metabot.tools.core :as tools.core]
   [metabase.metabot.tools.create-alert :as tools.create-alert]
   [metabase.metabot.tools.recoverable.common :as recoverable.common]
   [metabase.metabot.tools.runtime :as tools.runtime]
   [metabase.metabot.tools.subscriptions :as agent-subscriptions]
   [metabase.notification.api :as notification.api]
   [metabase.notification.models :as models.notification]
   [metabase.notification.task.send :as task.notification]
   [metabase.notification.test-util :as notification.tu]
   [metabase.permissions.core :as perms]
   [metabase.task.core :as task]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(def ^:private fake-channels
  {:channels [{:display-name "#data-team" :name "data-team" :id "C123"}]})

(defn- subscribe
  "Run `create_dashboard_subscription` through the Chat agent loop and return its result."
  [args]
  (tools.runtime/invoke (tools.core/entries [agent-subscriptions/create-dashboard-subscription-tool])
                        {:profile-id :internal
                         :metabot    nil
                         :user-scope api-scope/unrestricted
                         :tool-names #{"create_dashboard_subscription" "search"}}
                        "create_dashboard_subscription"
                        args))

(defn dashboard-notifications
  "The hydrated dashboard notifications of the dashboard with `dashboard-id`."
  [dashboard-id]
  (when-let [payload-ids (seq (t2/select-pks-vec :model/NotificationDashboard :dashboard_id dashboard-id))]
    (mapv models.notification/hydrate-notification
          (t2/select :model/Notification :payload_type :notification/dashboard :payload_id [:in payload-ids]))))

(defn- daily [dashboard-id slack-channel]
  {:dashboard_id dashboard-id :slack_channel slack-channel :schedule {:frequency "daily" :hour 9}})

(deftest ^:parallel arguments-test
  (testing "an unsupported day_of_week fails argument validation"
    (is (=? #"Invalid tool arguments: `schedule.day_of_week` should be either \"sunday\".*"
            (test-util/tool-boundary-error "create_dashboard_subscription"
                                           #'agent-subscriptions/create-dashboard-subscription-tool
                                           {:dashboard_id  1
                                            :slack_channel "data-team"
                                            :schedule      {:frequency "weekly" :day_of_week "mo" :hour 9}}))))
  (testing "Slack delivery requires a channel"
    (is (= "Invalid tool arguments: `slack_channel` is required."
           (test-util/tool-boundary-error "create_dashboard_subscription"
                                          #'agent-subscriptions/create-dashboard-subscription-tool
                                          {:dashboard_id 1 :schedule {:frequency "daily" :hour 9}})))))

(deftest subscribes-a-slack-channel-test
  (mt/with-temp-scheduler!
    (task/init! ::task.notification/SendNotifications)
    (mt/with-model-cleanup [:model/Notification]
      (mt/with-dynamic-fn-redefs [channel.settings/slack-configured?                  (constantly true)
                                  channel.settings/slack-cached-channels-and-usernames (constantly fake-channels)]
        (mt/with-current-user (mt/user->id :crowberto)
          (mt/with-temp [:model/Dashboard     {dash-id :id}  {:name "Sales"}
                         :model/Card          {card-id :id}  {}
                         :model/DashboardCard {first-id :id} {:dashboard_id dash-id :card_id card-id :row 0}
                         :model/DashboardCard _              {:dashboard_id dash-id :card_id nil :row 1
                                                              :visualization_settings {:virtual_card {:display "text"}
                                                                                       :text         "hello"}}
                         :model/DashboardCard {other-id :id} {:dashboard_id dash-id :card_id card-id :row 2}]
            (let [{:keys [output error]} (subscribe (assoc (daily dash-id "#data-team")
                                                           :schedule {:frequency    "monthly"
                                                                      :day_of_month "last-sunday"
                                                                      :hour         7}))
                  [notification :as notifications] (dashboard-notifications dash-id)]
              (is (nil? error))
              (is (= 1 (count notifications)))
              (testing "the model reads what it created"
                (is (= (str "Created subscription " (:id notification) " to dashboard \"Sales\" (ID " dash-id
                            "), posting to #data-team.")
                       output)))
              (testing "it sends the dashboard's questions, in dashcard order, to that channel on the requested schedule"
                (is (=? {:payload_type  :notification/dashboard
                         :active        true
                         :creator_id    (mt/user->id :crowberto)
                         :payload       {:dashboard_id                     dash-id
                                         :skip_if_empty                    false
                                         :dashboard_subscription_dashcards [{:card_id           card-id
                                                                             :dashboard_card_id first-id
                                                                             :include_csv       false
                                                                             :include_xls       false}
                                                                            {:card_id           card-id
                                                                             :dashboard_card_id other-id
                                                                             :include_csv       false
                                                                             :include_xls       false}]}
                         :subscriptions [{:type          :notification-subscription/cron
                                          :cron_schedule "0 0 7 ? * 1L *"}]
                         :handlers      [{:channel_type :channel/slack
                                          :recipients   [{:type    :notification-recipient/raw-value
                                                          :details {:value "#data-team" :channel_id "C123"}}]}]}
                        notification))
                (is (= 2 (count (get-in notification [:payload :dashboard_subscription_dashcards])))))
              (testing "it is scheduled"
                (is (= 1 (count (notification.tu/notification-triggers (:id notification)))))))))))))

(deftest stores-no-filter-values-test
  (testing "the subscription stores no filter values, so the dashboard's own filters and their defaults apply at send"
    (doseq [features [#{} #{:dashboard-subscription-filters}]]
      (testing (str "with features " features)
        (mt/with-premium-features features
          (mt/with-model-cleanup [:model/Notification]
            (mt/with-dynamic-fn-redefs [channel.settings/slack-configured?                  (constantly true)
                                        channel.settings/slack-cached-channels-and-usernames (constantly fake-channels)]
              (mt/with-current-user (mt/user->id :crowberto)
                (mt/with-temp [:model/Dashboard     {dash-id :id} {:parameters [{:id      "p1"
                                                                                 :name    "Category"
                                                                                 :slug    "category"
                                                                                 :type    :string/=
                                                                                 :default ["Widget"]}]}
                               :model/Card          {card-id :id} {}
                               :model/DashboardCard _             {:dashboard_id dash-id :card_id card-id}]
                  (is (nil? (:error (subscribe (daily dash-id "#data-team")))))
                  (is (= [[]] (mapv #(get-in % [:payload :parameters]) (dashboard-notifications dash-id)))))))))))))

(deftest unknown-slack-channel-test
  (testing "a channel that Metabase has never seen is for the model to sort out with the user"
    (mt/with-dynamic-fn-redefs [channel.settings/slack-configured?                  (constantly true)
                                channel.settings/slack-cached-channels-and-usernames (constantly fake-channels)]
      (mt/with-current-user (mt/user->id :crowberto)
        (mt/with-temp [:model/Dashboard {dash-id :id} {}]
          (is (= {:output (str "Metabase can't find a Slack channel or user named \"data team\". "
                               "It can send to public channels, private channels that the "
                               "Metabase app has been added to, and users. A channel created in the last few hours "
                               "may not be available yet.\n"
                               "Ask the user for the channel's exact name, as it appears in Slack.")
                  :error  {:class :recoverable :code ::agent-subscriptions/unknown-slack-channel}}
                 (subscribe (daily dash-id "data team")))))))))

(deftest slack-not-connected-test
  (mt/with-dynamic-fn-redefs [channel.settings/slack-configured? (constantly false)]
    (mt/with-current-user (mt/user->id :crowberto)
      (is (= {:class        :unrecoverable
              :code         ::tools.create-alert/slack-not-configured
              :user-message "Slack isn't connected to Metabase. An admin can connect it in Admin settings."}
             (:error (subscribe (daily 1 "data-team"))))))))

(deftest a-dashboard-it-cannot-read-is-not-found-test
  (testing "the model gets the same answer for a dashboard that is missing and one that the user can't read"
    (mt/with-dynamic-fn-redefs [channel.settings/slack-configured?                  (constantly true)
                                channel.settings/slack-cached-channels-and-usernames (constantly fake-channels)]
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-temp [:model/Dashboard {dash-id :id} {}]
          (mt/with-current-user (mt/user->id :rasta)
            (doseq [id [dash-id Integer/MAX_VALUE]
                    channel ["data-team" "unknown-channel"]]
              (is (= {:output (str "Dashboard " id " was not found. It may not exist, or you may not have access "
                                   "to it.\nCall `search` to find the entity you want and use an id from the results.")
                      :error  {:class :recoverable :code ::recoverable.common/not-found}}
                     (subscribe (daily id channel)))))))))))

(deftest refused-subscription-test
  (testing "a subscription refusal names neither the dashboard nor its questions"
    (mt/with-dynamic-fn-redefs [channel.settings/slack-configured?                  (constantly true)
                                channel.settings/slack-cached-channels-and-usernames (constantly fake-channels)]
      (mt/with-temp [:model/Collection    collection    {}
                     :model/Dashboard     {dash-id :id} {}
                     :model/Card          {card-id :id} {:collection_id (:id collection)}
                     :model/DashboardCard _             {:dashboard_id dash-id :card_id card-id}]
        (testing "a hidden question prevents the subscription"
          (doseq [channel ["data-team" "unknown-channel"]]
            (mt/with-non-admin-groups-no-collection-perms collection
              (mt/with-current-user (mt/user->id :rasta)
                (is (= {:class        :unrecoverable
                        :code         ::agent-subscriptions/dashboard-cards-not-readable
                        :user-message (str "You can't subscribe to this dashboard, because you don't have access to "
                                           "every question on it.")}
                       (:error (subscribe (daily dash-id channel)))))))))
        (testing "a 403 prevents the subscription"
          (mt/with-dynamic-fn-redefs [notification.api/create-notification!
                                      (fn [& _] (throw (ex-info "You don't have permissions to do that."
                                                                {:status-code 403})))]
            (mt/with-current-user (mt/user->id :crowberto)
              (is (= {:class        :unrecoverable
                      :code         ::agent-subscriptions/no-subscription-permission
                      :user-message "You don't have permission to create a subscription for this dashboard."}
                     (:error (subscribe (daily dash-id "data-team"))))))))))))

(deftest view-only-collection-access-is-enough-test
  (testing "a user who can only view the dashboard's collection can subscribe to the dashboard"
    (mt/with-model-cleanup [:model/Notification]
      (mt/with-dynamic-fn-redefs [channel.settings/slack-configured?                  (constantly true)
                                  channel.settings/slack-cached-channels-and-usernames (constantly fake-channels)]
        (mt/with-temp [:model/Collection    {coll-id :id :as coll} {}
                       :model/Card          {card-id :id}          {:collection_id coll-id}
                       :model/Dashboard     {dash-id :id}          {:name "Sales" :collection_id coll-id}
                       :model/DashboardCard _                      {:dashboard_id dash-id :card_id card-id}]
          (mt/with-non-admin-groups-no-collection-perms coll
            (perms/grant-collection-read-permissions! (perms/all-users-group) coll)
            (mt/with-current-user (mt/user->id :rasta)
              (let [{:keys [output error]} (subscribe (daily dash-id "#data-team"))
                    [notification]         (dashboard-notifications dash-id)]
                (is (nil? error))
                (is (=? {:creator_id (mt/user->id :rasta)} notification))
                (is (= (str "Created subscription " (:id notification) " to dashboard \"Sales\" (ID " dash-id
                            "), posting to #data-team.")
                       output))))))))))

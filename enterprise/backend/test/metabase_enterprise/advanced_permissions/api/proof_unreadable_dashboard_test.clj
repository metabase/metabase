(ns metabase-enterprise.advanced-permissions.api.proof-unreadable-dashboard-test
  "An update of a dashboard subscription by a creator who can no longer read the dashboard. Each test asserts the correct
  behavior."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.mcp.v2.registry :as registry]
   [metabase.mcp.v2.test-util :as v2.tu]
   [metabase.mcp.v2.tools.subscription :as tools.subscription]
   [metabase.notification.test-util :as notification.tu]
   [metabase.permissions.core :as perms]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(comment tools.subscription/keep-me)

(use-fixtures :once (fixtures/initialize :test-users :notifications))

(deftest filters-of-an-unreadable-dashboard-test
  (testing "A creator who can no longer read the dashboard stores no filter value, and learns no filter id of it"
    (mt/with-premium-features #{:dashboard-subscription-filters}
      (notification.tu/with-notification-cleanup!
        (mt/with-temp [:model/Collection    {coll-id :id :as coll} {}
                       :model/Card          {card-id :id}          {:collection_id coll-id}
                       :model/Dashboard     {dash-id :id}          {:collection_id coll-id
                                                                    :parameters    [{:id "p1" :name "P" :slug "p" :type "category"}]}
                       :model/DashboardCard {dashcard-id :id}      {:dashboard_id dash-id :card_id card-id}]
          (perms/grant-collection-read-permissions! (perms/all-users-group) coll)
          (let [body        {:payload_type  "notification/dashboard"
                             :active        true
                             :payload       {:dashboard_id                     dash-id
                                             :parameters                       []
                                             :skip_if_empty                    false
                                             :dashboard_subscription_dashcards [{:card_id card-id :dashboard_card_id dashcard-id}]}
                             :subscriptions [{:type "notification-subscription/cron" :cron_schedule "0 0 9 * * ? *"}]
                             :handlers      [{:channel_type "channel/email"
                                              :recipients   [{:type "notification-recipient/user" :user_id (mt/user->id :rasta)}]}]}
                id          (:id (mt/user-http-request :rasta :post 200 "notification" body))
                filters     (fn [filter-id] [{:id filter-id :name "P" :slug "p" :type "category" :value ["a"]}])
                put!        (fn [parameters]
                              (:status (mt/user-http-request-full-response :rasta :put (str "notification/" id)
                                                                           (assoc-in body [:payload :parameters] parameters))))
                mcp-update! (fn [filter-id]
                              (pr-str (mt/with-current-user (mt/user->id :rasta)
                                        (registry/call-tool v2.tu/all-scopes nil "subscription_write"
                                                            {:method "update" :id id :parameters [{:id filter-id :value ["a"]}]}))))
                stored      #(mapv :id (t2/select-one-fn :parameters :model/NotificationDashboard
                                                         :id (t2/select-one-fn :payload_id :model/Notification :id id)))]
            (testing "control: while the creator can read the dashboard, a filter value is stored"
              (is (= 200 (put! (filters "p1"))))
              (is (= ["p1"] (stored)))
              (is (= 200 (put! []))))
            (testing "control: MCP names the filters of a dashboard that the creator can read"
              (is (str/includes? (mcp-update! "guess") "p1")))
            (perms/revoke-collection-permissions! (perms/all-users-group) coll-id)
            (testing "premise: the creator cannot read the dashboard"
              (mt/user-http-request :rasta :get 403 (str "dashboard/" dash-id)))
            (testing "PUT /api/notification/:id"
              (is (= 403 (put! (filters "p1"))))
              (is (= [] (stored))))
            (testing "MCP subscription_write"
              (is (not (str/includes? (mcp-update! "guess") "p1")))
              (mcp-update! "p1")
              (is (= [] (stored))))))))))

(ns metabase.notification.actor-status-once-test
  "A write of an alert or a dashboard subscription asks once per request whether its actor is sandboxed or
  impersonated."
  (:require
   [clojure.test :refer :all]
   [metabase.mcp.v2.registry :as registry]
   [metabase.mcp.v2.test-util :as v2.tu]
   [metabase.mcp.v2.tools.alert]
   [metabase.mcp.v2.tools.subscription]
   [metabase.permissions.core :as perms]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :test-users-personal-collections :notifications))

(defn- status-calls
  "The number of calls of `perms/sandboxed-or-impersonated-user?` while `thunk` runs."
  [thunk]
  (let [calls (atom 0)
        real  (mt/original-fn #'perms/sandboxed-or-impersonated-user?)]
    (mt/with-dynamic-fn-redefs [perms/sandboxed-or-impersonated-user? (fn [& args]
                                                                        (swap! calls inc)
                                                                        (apply real args))]
      (thunk))
    @calls))

(defn- mcp-write!
  "Call the MCP tool `tool` as Rasta with `args`; throws when the tool answers with an error."
  [tool args]
  (let [{:keys [result error] :as response} (mt/with-current-user (mt/user->id :rasta)
                                              (registry/call-tool v2.tu/all-scopes nil tool args))]
    (when (or error (:isError result))
      (throw (ex-info "MCP write failed" response)))
    response))

(def ^:private schedule {:schedule_type "daily" :schedule_hour 9})

(deftest one-status-question-per-write-request-test
  (mt/with-model-cleanup [:model/Notification :model/Pulse]
    (let [rasta-id (mt/user->id :rasta)
          coll-id  (t2/select-one-pk :model/Collection :personal_owner_id rasta-id)]
      (mt/with-temp [:model/User          {other-id :id}    {}
                     :model/Card          {card-id :id}     {:collection_id coll-id}
                     :model/Dashboard     {dash-id :id}     {:collection_id coll-id}
                     :model/DashboardCard {dashcard-id :id} {:dashboard_id dash-id :card_id card-id}]
        (testing "control: one direct call counts one"
          (is (= 1 (status-calls #(mt/with-current-user rasta-id (perms/sandboxed-or-impersonated-user?))))))
        (testing "alerts"
          (let [alert    {:payload_type  "notification/card"
                          :payload       {:card_id card-id :send_condition "has_result" :send_once false}
                          :subscriptions [{:type "notification-subscription/cron" :cron_schedule "0 0 9 * * ? *"}]
                          :handlers      [{:channel_type "channel/email"
                                           :recipients   [{:type "notification-recipient/user" :user_id rasta-id}
                                                          {:type "notification-recipient/user" :user_id other-id}]}]}
                created  (volatile! nil)]
            (testing "POST /api/notification"
              (is (= 1 (status-calls #(vreset! created (mt/user-http-request :rasta :post 200 "notification" alert))))))
            (testing "PUT /api/notification/:id"
              (let [url  (str "notification/" (:id @created))
                    body (-> (mt/user-http-request :rasta :get 200 url)
                             (update :subscriptions (partial mapv #(assoc % :cron_schedule "0 0 10 * * ? *"))))]
                (is (= 1 (status-calls #(mt/user-http-request :rasta :put 200 url body))))))
            (testing "MCP alert_write create"
              (is (= 1 (status-calls #(mcp-write! "alert_write" {:method     "create"
                                                                 :card_id    card-id
                                                                 :schedule   schedule
                                                                 :recipients [rasta-id other-id]})))))
            (testing "MCP alert_write update"
              (is (= 1 (status-calls #(mcp-write! "alert_write" {:method   "update"
                                                                 :id       (:id @created)
                                                                 :schedule (assoc schedule :schedule_hour 11)})))))))
        (testing "dashboard subscriptions"
          (let [channel {:enabled true :channel_type "email" :schedule_type "daily" :schedule_hour 9
                         :recipients [{:id rasta-id} {:id other-id}]}
                cards   [{:id card-id :include_csv false :include_xls false :dashboard_card_id dashcard-id}]
                created (volatile! nil)]
            (testing "POST /api/pulse"
              (is (= 1 (status-calls #(vreset! created (mt/user-http-request :rasta :post 200 "pulse"
                                                                             {:name         "status once"
                                                                              :dashboard_id dash-id
                                                                              :cards        cards
                                                                              :channels     [channel]}))))))
            (testing "PUT /api/pulse/:id"
              (let [channel-id (-> @created :channels first :id)]
                (is (= 1 (status-calls #(mt/user-http-request :rasta :put 200 (str "pulse/" (:id @created))
                                                              {:cards    cards
                                                               :channels [(assoc channel :id channel-id :schedule_hour 10)]}))))))
            (testing "MCP subscription_write create"
              (is (= 1 (status-calls #(mcp-write! "subscription_write" {:method       "create"
                                                                        :dashboard_id dash-id
                                                                        :schedule     schedule
                                                                        :recipients   [rasta-id other-id]})))))
            (testing "MCP subscription_write update"
              (is (= 1 (status-calls #(mcp-write! "subscription_write" {:method   "update"
                                                                        :id       (:id @created)
                                                                        :schedule (assoc schedule :schedule_hour 11)})))))))))))

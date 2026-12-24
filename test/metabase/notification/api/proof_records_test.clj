(ns metabase.notification.api.proof-records-test
  "What the audit log and the change log record of writes of alerts and dashboard subscriptions. Each test asserts the
  correct behavior."
  (:require
   [clojure.test :refer :all]
   [metabase.config.core :as config]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.notification.test-util :as notification.tu]
   [metabase.permissions.core :as perms]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :test-users :notifications))

(defn- top-id [model]
  (or (:id (t2/query-one {:select [[[:max :id] :id]] :from [(t2/table-name model)]})) 0))

(defn- permission-failures
  "Call `thunk`, and return the topic, the user id, the model, and the model id of each permission failure that the audit
  log recorded during the call, in order."
  [thunk]
  (let [before (top-id :model/AuditLog)]
    (thunk)
    (mapv (juxt :topic :user_id :model :model_id)
          (t2/select [:model/AuditLog :id :topic :user_id :model :model_id]
                     :id [:> before]
                     :topic [:in ["create-permission-failure" "update-permission-failure" "write-permission-failure"]]
                     {:order-by [[:id :asc]]}))))

(defn- logged-by
  "The `[table_name row_id action]` of each change log row that `thunk` writes."
  [thunk]
  (let [before (top-id :model/ChangeLog)]
    (thunk)
    (mapv (juxt :table_name :row_id :action)
          (t2/query {:select   [:table_name :row_id :action]
                     :from     [(t2/table-name :model/ChangeLog)]
                     :where    [:> :id before]
                     :order-by [:id]}))))

(deftest refused-writes-are-in-the-audit-log-test
  (testing "The audit log records the person, the model, and the id of a create, an update, or an unsaved send that Metabase
            refuses for lack of permission, once for each request"
    (mt/with-premium-features #{:audit-app}
      (mt/with-fake-inbox
        (notification.tu/with-notification-cleanup!
          (mt/with-temp [:model/Collection    {coll-id :id} {}
                         :model/Card          {card-id :id} {:collection_id coll-id
                                                             :dataset_query (let [mp (mt/metadata-provider)]
                                                                              (lib/query mp (lib.metadata/table mp (mt/id :venues))))}
                         :model/Dashboard     {dash-id :id} {:collection_id coll-id}
                         :model/DashboardCard _             {:dashboard_id dash-id :card_id card-id}]
            (perms/revoke-collection-permissions! (perms/all-users-group) coll-id)
            (let [rasta (mt/user->id :rasta)]
              (testing "control: a refused create of a dashboard is recorded"
                (is (= [[:create-permission-failure rasta "Dashboard" nil]]
                       (permission-failures
                        #(mt/user-http-request :rasta :post 403 "dashboard" {:name "Refused" :collection_id coll-id})))))
              (doseq [[kind payload-type payload]
                      [["an alert" "notification/card" {:card_id card-id :send_condition "has_result" :send_once false}]
                       ["a dashboard subscription" "notification/dashboard"
                        {:dashboard_id                     dash-id
                         :parameters                       []
                         :skip_if_empty                    false
                         :dashboard_subscription_dashcards [{:card_id card-id}]}]]]
                (testing kind
                  (let [body {:payload_type  payload-type
                              :active        true
                              :payload       payload
                              :subscriptions [{:type "notification-subscription/cron" :cron_schedule "0 0 9 * * ? *"}]
                              :handlers      [{:channel_type "channel/email"
                                               :recipients   [{:type "notification-recipient/user" :user_id rasta}]}]}
                        id   (atom nil)]
                    (testing "control: an accepted create records no failure"
                      (is (= [] (permission-failures
                                 #(reset! id (:id (mt/user-http-request :crowberto :post 200 "notification" body)))))))
                    (testing "create"
                      (is (= [[:create-permission-failure rasta "Notification" nil]]
                             (permission-failures #(mt/user-http-request :rasta :post 403 "notification" body)))))
                    (testing "update of another person's"
                      (let [failures (permission-failures
                                      #(mt/user-http-request :rasta :put 403 (str "notification/" @id)
                                                             (assoc (mt/user-http-request :crowberto :get 200 (str "notification/" @id))
                                                                    :active false)))]
                        (is (contains? #{:update-permission-failure :write-permission-failure} (ffirst failures)))
                        (is (= [[rasta "Notification" @id]] (map rest failures)))))
                    (testing "send of an unsaved one"
                      (is (= [[:create-permission-failure rasta "Notification" nil]]
                             (permission-failures #(mt/user-http-request :rasta :post 403 "notification/send" body)))))))))))))))

(deftest update-of-the-parts-is-in-the-change-log-test
  (when config/ee-available?
    (testing "PUT /api/notification/:id that changes the schedule and adds a recipient logs both rows"
      (mt/with-premium-features #{:change-log}
        (let [[rasta crowberto] (map mt/user->id [:rasta :crowberto])
              parts             {:subscriptions [{:type :notification-subscription/cron :cron_schedule "0 0 9 * * ? *"}]
                                 :handlers      [(notification.tu/email-handler [crowberto])]}
              check             (fn [{id :id [subscription] :subscriptions [handler] :handlers}]
                                  (let [url  (str "notification/" id)
                                        body (-> (mt/user-http-request :crowberto :get 200 url)
                                                 (dissoc :creator :creator_id)
                                                 (update :subscriptions vec)
                                                 (update :handlers vec)
                                                 (assoc-in [:subscriptions 0 :cron_schedule] "0 0 10 * * ? *")
                                                 (update-in [:handlers 0 :recipients] (comp vec conj)
                                                            {:type "notification-recipient/user" :user_id rasta}))
                                        rows (logged-by #(mt/user-http-request :crowberto :put 200 url body))]
                                    (is (= #{["notification_subscription" (:id subscription) "update"]
                                             ["notification_recipient"
                                              (t2/select-one-pk :model/NotificationRecipient
                                                                :notification_handler_id (:id handler) :user_id rasta)
                                              "insert"]}
                                           (into #{} (filter #(#{"notification_subscription" "notification_recipient"} (first %)))
                                                 rows)))))]
          (testing "an alert"
            (notification.tu/with-card-notification [notification parts]
              (check notification)))
          (testing "a dashboard subscription"
            (notification.tu/with-dashboard-notification [notification parts]
              (check notification))))))))

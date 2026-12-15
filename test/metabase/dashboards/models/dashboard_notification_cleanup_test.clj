(ns metabase.dashboards.models.dashboard-notification-cleanup-test
  "What deleting a Dashboard, a DashboardCard or a DashboardTab does to the dashboard Notifications on it."
  (:require
   [clojure.test :refer :all]
   [metabase.collections.models.collection :as collection]
   [metabase.config.core :as config]
   [metabase.dashboards.models.dashboard :as dashboard]
   [metabase.dashboards.models.dashboard-tab :as dashboard-tab]
   [metabase.events.test-util :as events.tu]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.notification.models :as models.notification]
   [metabase.notification.task.send :as task.notification]
   [metabase.notification.test-util :as notification.tu]
   [metabase.task.core :as task]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(def ^:private cron "0 0 8 * * ? *")

(defn- make-dashboard!
  "A Dashboard with a tab and a DashboardCard on it, and a dashboard Notification with a cron subscription and an email
  handler that sends it. Returns the ids as a map."
  [collection-id]
  (let [{dashboard-id :id} (t2/insert-returning-instance! :model/Dashboard {:name          (mt/random-name)
                                                                            :creator_id    (mt/user->id :rasta)
                                                                            :collection_id collection-id})
        {tab-id :id}       (t2/insert-returning-instance! :model/DashboardTab {:dashboard_id dashboard-id :name "tab" :position 0})
        {card-id :id}      (t2/insert-returning-instance! :model/Card {:name                   (mt/random-name)
                                                                       :creator_id             (mt/user->id :rasta)
                                                                       :display                :table
                                                                       :visualization_settings {}
                                                                       :database_id            (mt/id)
                                                                       :dataset_query          (let [mp (mt/metadata-provider)]
                                                                                                 (lib/query mp (lib.metadata/table mp (mt/id :venues))))})
        {dashcard-id :id}  (t2/insert-returning-instance! :model/DashboardCard {:dashboard_id     dashboard-id
                                                                                :dashboard_tab_id tab-id
                                                                                :card_id          card-id
                                                                                :row 0 :col 0 :size_x 4 :size_y 4})
        [notification]     (models.notification/create-notifications!
                            [{:payload_type  :notification/dashboard
                              :creator_id    (mt/user->id :crowberto)
                              :payload       {:dashboard_id                      dashboard-id
                                              :dashboard_subscription_dashcards [{:card_id card-id :dashboard_card_id dashcard-id}]}
                              :subscriptions [{:type :notification-subscription/cron :cron_schedule cron}]
                              :handlers      [{:channel_type :channel/email
                                               :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :rasta)}]}]}])
        nd-id              (:payload_id notification)]
    {:dashboard-id    dashboard-id
     :tab-id          tab-id
     :card-id         card-id
     :dashcard-id     dashcard-id
     :notification-id (:id notification)
     :nd-id           nd-id
     :ndc-ids         (t2/select-pks-vec :model/NotificationDashboardCard :notification_dashboard_id nd-id)}))

(defn- notification-rows
  "The ids of the rows that hang off the Notification `notification-id`, by table."
  [notification-id]
  (let [handler-ids (t2/select-pks-vec :model/NotificationHandler :notification_id notification-id)]
    {:notification  (t2/select-pks-vec :model/Notification :id notification-id)
     :handlers      handler-ids
     :recipients    (if (seq handler-ids)
                      (t2/select-pks-vec :model/NotificationRecipient :notification_handler_id [:in handler-ids])
                      [])
     :subscriptions (t2/select-pks-vec :model/NotificationSubscription :notification_id notification-id)
     :triggers      (vec (notification.tu/notification-triggers notification-id))}))

(defn- cleanup!
  [{:keys [dashboard-id card-id notification-id]}]
  (when (t2/exists? :model/Notification :id notification-id)
    (models.notification/delete-notifications! [notification-id]))
  (t2/delete! :model/Dashboard :id dashboard-id)
  (t2/delete! :model/Card :id card-id))

(deftest delete-dashboards-deletes-their-notifications-test
  (mt/with-temp-scheduler!
    (task/init! ::task.notification/SendNotifications)
    (let [made (atom [])
          make (fn [collection-id] (let [m (make-dashboard! collection-id)] (swap! made conj m) m))]
      (try
        (testing "delete-dashboards! deletes the Notifications of the Dashboards, with what hangs off them"
          (let [gone        (make nil)
                kept        (make nil)
                before      (notification-rows (:notification-id gone))
                kept-before (notification-rows (:notification-id kept))]
            (is (every? seq (vals before)) "the fixture has every kind of row")
            (dashboard/delete-dashboards! [(:dashboard-id gone)])
            (is (every? empty? (vals (notification-rows (:notification-id gone)))))
            (is (not (t2/exists? :model/NotificationDashboard :id (:nd-id gone))))
            (testing "and leaves the Notifications of other Dashboards alone"
              (is (= kept-before (notification-rows (:notification-id kept)))))))
        (testing "deleting a Collection deletes the Notifications of the Dashboards in it"
          (mt/with-temp [:model/Collection {coll-id :id} {}]
            (let [in-coll (make coll-id)]
              (is (every? seq (vals (notification-rows (:notification-id in-coll)))))
              (collection/delete-in-collections! :model/Dashboard [coll-id] nil)
              (is (not (t2/exists? :model/Dashboard :id (:dashboard-id in-coll))))
              (is (every? empty? (vals (notification-rows (:notification-id in-coll))))))))
        (finally
          (run! cleanup! @made))))))

(deftest remove-dashcards-deletes-notification-dashboard-cards-test
  (let [{:keys [dashcard-id ndc-ids notification-id] :as made} (make-dashboard! nil)]
    (try
      (is (= 1 (count ndc-ids)))
      (dashboard/remove-dashcards! [dashcard-id])
      (testing "the NotificationDashboardCards of the dashcards are deleted"
        (is (zero? (t2/count :model/NotificationDashboardCard :id [:in ndc-ids]))))
      (testing "and the Notification stays"
        (is (t2/exists? :model/Notification :id notification-id)))
      (finally (cleanup! made)))))

(deftest change-log-of-removed-notification-dashboard-cards-test
  ;; An OSS build writes no change log, even with the feature on, as in `metabase.change-log.events-test`.
  (when config/ee-available?
    (mt/with-premium-features #{:change-log}
      (let [entries (fn [ids] (t2/count :model/ChangeLog :table_name "notification_dashboard_card" :action "delete" :row_id [:in ids]))
            a       (make-dashboard! nil)
            b       (make-dashboard! nil)]
        (try
          (testing "removing a dashcard logs the deleted NotificationDashboardCards"
            (dashboard/remove-dashcards! [(:dashcard-id a)])
            (is (= 1 (entries (:ndc-ids a)))))
          (testing "deleting a tab logs the NotificationDashboardCards the database deletes with its dashcards"
            (dashboard-tab/delete-dashboard-tabs! [(:tab-id b)])
            (is (= 1 (entries (:ndc-ids b))))
            (is (zero? (t2/count :model/NotificationDashboardCard :id [:in (:ndc-ids b)]))))
          (finally
            (run! cleanup! [a b])))))))

(deftest statement-counts-do-not-grow-with-rows-test
  (let [made (atom [])
        make (fn [n] (let [ms (vec (repeatedly n #(make-dashboard! nil)))]
                       (swap! made into ms)
                       ms))]
    (try
      (testing "deleting Dashboards"
        (let [counted (fn [n] (let [ids (mapv :dashboard-id (make n))]
                                (events.tu/statement-count! #(dashboard/delete-dashboards! ids))))]
          (counted 2)
          (is (= (counted 2) (counted 6)))))
      (testing "removing DashboardCards"
        (let [counted (fn [n] (let [ids (mapv :dashcard-id (make n))]
                                (events.tu/statement-count! #(dashboard/remove-dashcards! ids))))]
          (counted 2)
          (is (= (counted 2) (counted 6)))))
      (testing "deleting DashboardTabs"
        (let [counted (fn [n] (let [ids (mapv :tab-id (make n))]
                                (events.tu/statement-count! #(dashboard-tab/delete-dashboard-tabs! ids))))]
          (counted 2)
          (is (= (counted 2) (counted 6)))))
      (finally
        (run! cleanup! @made)))))

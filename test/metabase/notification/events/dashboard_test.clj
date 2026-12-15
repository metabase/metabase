(ns metabase.notification.events.dashboard-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [metabase.dashboards.models.dashboard :as dashboard]
   [metabase.events.test-util :as events.tu]
   [metabase.notification.events.dashboard :as notification.events.dashboard]
   [metabase.test :as mt]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(defn- dashcard-row [card-id]
  {:id (- (rand-int 1000000) 1000000) :card_id card-id :row 0 :col 0 :size_x 4 :size_y 4})

(defn- add-dashcards!
  "Add dashcards showing `card-ids` (nil for a virtual one) to the dashboard with `dashboard-id`."
  [dashboard-id existing card-ids]
  (dashboard/update-dashboard!
   dashboard-id
   {:dashcards (into (vec existing)
                     (map-indexed (fn [i card-id] (assoc (dashcard-row card-id) :id (- (inc i)) :row (inc i))))
                     card-ids)}))

(defn- cards-of
  "The [card_id position] pairs of the NotificationDashboardCards of `nd-id`, in position order."
  [nd-id]
  (mapv (juxt :card_id :position)
        (t2/select :model/NotificationDashboardCard :notification_dashboard_id nd-id {:order-by [:position]})))

(defn- do-with-notification
  "Call `f` with the id of a NotificationDashboard of `dashboard-id` that has a Notification with `props`, holding
  `card-rows`."
  [dashboard-id props card-rows f]
  (mt/with-temp [:model/NotificationDashboard {nd-id :id} {:dashboard_id dashboard-id}
                 :model/Notification          _           (merge {:payload_type :notification/dashboard
                                                                  :payload_id   nd-id
                                                                  :creator_id   (mt/user->id :crowberto)}
                                                                 props)]
    (doseq [row card-rows]
      (t2/insert! :model/NotificationDashboardCard (assoc row :notification_dashboard_id nd-id)))
    (f nd-id)))

(deftest adding-dashcard-appends-card-test
  (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                 :model/Card      {card-id :id}      {}]
    (do-with-notification dashboard-id nil nil (fn [nd-id]
                                                 (add-dashcards! dashboard-id nil [card-id])
                                                 (is (= [[card-id 0]] (cards-of nd-id)))
                                                 (testing "the appended row has the model defaults"
                                                   (is (=? {:format_rows true :include_csv false :include_xls false :pivot_results false
                                                            :dashboard_card_id (t2/select-one-pk :model/DashboardCard :dashboard_id dashboard-id)}
                                                           (t2/select-one :model/NotificationDashboardCard :notification_dashboard_id nd-id))))))))

(deftest adding-dashcard-through-api-appends-card-test
  (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                 :model/Card      {card-id :id}      {}]
    (do-with-notification dashboard-id nil nil (fn [nd-id]
                                                 (mt/user-http-request :crowberto :put 200 (str "dashboard/" dashboard-id)
                                                                       {:dashcards [{:id -1 :card_id card-id :row 0 :col 0 :size_x 4 :size_y 4}]})
                                                 (is (= [[card-id 0]] (cards-of nd-id)))))))

(deftest positions-test
  (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                 :model/Dashboard {empty-id :id}     {}
                 :model/Card      {c1 :id} {}
                 :model/Card      {c2 :id} {}
                 :model/Card      {c3 :id} {}
                 :model/Card      {c4 :id} {}]
    (testing "after the highest position, not the row count, when there is a gap"
      (do-with-notification dashboard-id nil [{:card_id c1 :position 0} {:card_id c2 :position 2}] (fn [nd-id]
                                                                                                     (add-dashcards! dashboard-id nil [c3 c4])
                                                                                                     (is (= [[c1 0] [c2 2] [c3 3] [c4 4]] (cards-of nd-id))))))
    (testing "0 when the notification has no cards"
      (do-with-notification empty-id nil nil (fn [nd-id]
                                               (add-dashcards! empty-id nil [c1])
                                               (is (= [[c1 0]] (cards-of nd-id))))))))

(deftest many-new-cards-keep-dashcard-order-test
  (mt/with-temp [:model/Dashboard {dashboard-id :id} {}]
    (let [card-ids (vec (repeatedly 12 #(t2/insert-returning-pk! :model/Card (mt/with-temp-defaults :model/Card))))]
      (try
        (do-with-notification dashboard-id nil nil (fn [nd-id]
                                                     (add-dashcards! dashboard-id nil card-ids)
                                                     (is (= (map-indexed (fn [i id] [id i]) (map :card_id (t2/select :model/DashboardCard :dashboard_id dashboard-id {:order-by [:id]})))
                                                            (cards-of nd-id)))
                                                     (is (= (set card-ids) (set (map first (cards-of nd-id)))))))
        (finally (t2/delete! :model/DashboardCard :dashboard_id dashboard-id)
                 (t2/delete! :model/Card :id [:in card-ids]))))))

(deftest duplicate-and-present-cards-test
  (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                 :model/Card      {old :id} {}
                 :model/Card      {new :id} {}]
    (do-with-notification dashboard-id nil [{:card_id old :position 0}] (fn [nd-id]
                                                                          (add-dashcards! dashboard-id nil [old new new])
                                                                          (is (= [[old 0] [new 1]] (cards-of nd-id)))
                                                                          (is (= (t2/select-one-fn :id :model/DashboardCard :dashboard_id dashboard-id :card_id new {:order-by [[:id :desc]]})
                                                                                 (t2/select-one-fn :dashboard_card_id :model/NotificationDashboardCard :notification_dashboard_id nd-id :card_id new)))))))

(deftest virtual-and-tabbed-dashcards-test
  (mt/with-temp [:model/Dashboard    {dashboard-id :id} {}
                 :model/DashboardTab {tab-id :id}       {:dashboard_id dashboard-id :name "t" :position 0}
                 :model/Card         {card-id :id}      {}
                 :model/Card         {tab-card :id}     {}]
    (do-with-notification dashboard-id nil nil (fn [nd-id]
                                                 (dashboard/update-dashboard!
                                                  dashboard-id
                                                  {:dashcards [{:id -1 :card_id nil :row 0 :col 0 :size_x 4 :size_y 1 :visualization_settings {:virtual_card {:display "text"}}}
                                                               {:id -2 :card_id card-id :row 1 :col 0 :size_x 4 :size_y 4}
                                                               {:id -3 :card_id tab-card :dashboard_tab_id tab-id :row 0 :col 0 :size_x 4 :size_y 4}]})
                                                 (is (= #{card-id tab-card} (set (map first (cards-of nd-id)))))
                                                 (is (= 2 (count (cards-of nd-id))))))))

(deftest inactive-and-absent-notifications-test
  (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                 :model/Dashboard {other-id :id}     {}
                 :model/Card      {card-id :id}      {}]
    (testing "an inactive notification still gets cards"
      (do-with-notification dashboard-id {:active false} nil (fn [nd-id]
                                                               (add-dashcards! dashboard-id nil [card-id])
                                                               (is (= [[card-id 0]] (cards-of nd-id))))))
    (testing "a dashboard without notifications does nothing"
      (add-dashcards! other-id nil [card-id])
      (is (zero? (t2/count :model/NotificationDashboardCard :card_id card-id))))))

(deftest only-own-dashboard-notifications-test
  (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                 :model/Dashboard {other-id :id}     {}
                 :model/Card      {card-id :id}      {}]
    (do-with-notification other-id nil nil (fn [other-nd]
                                             (add-dashcards! dashboard-id nil [card-id])
                                             (is (= [] (cards-of other-nd)))))))

(deftest pulse-and-notification-both-synced-test
  (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                 :model/Card      {card-id :id}      {}
                 :model/Pulse     {pulse-id :id}     {:dashboard_id dashboard-id}]
    (do-with-notification dashboard-id nil nil (fn [nd-id]
                                                 (add-dashcards! dashboard-id nil [card-id])
                                                 (is (= [card-id] (t2/select-fn-vec :card_id :model/PulseCard :pulse_id pulse-id)))
                                                 (is (= [[card-id 0]] (cards-of nd-id)))))))

(defn- sync-statement-count!
  "The number of statements of the sync after `dashboard-count` Dashboards, each with a notification, gain a dashcard."
  [dashboard-count]
  (let [dashboards (t2/insert-returning-instances! :model/Dashboard
                                                   (vec (repeatedly dashboard-count #(mt/with-temp-defaults :model/Dashboard))))
        card-id    (t2/insert-returning-pk! :model/Card (mt/with-temp-defaults :model/Card))
        nds        (t2/insert-returning-instances! :model/NotificationDashboard
                                                   (mapv (fn [{:keys [id]}] {:dashboard_id id}) dashboards))
        nots       (t2/insert-returning-instances! :model/Notification
                                                   (mapv (fn [{:keys [id]}] {:payload_type :notification/dashboard
                                                                             :payload_id   id
                                                                             :creator_id   (mt/user->id :crowberto)})
                                                         nds))]
    (try
      (t2/insert! :model/DashboardCard (mapv (fn [{:keys [id]}]
                                               (assoc (mt/with-temp-defaults :model/DashboardCard)
                                                      :dashboard_id id :card_id card-id))
                                             dashboards))
      (let [changes (mapv (fn [d] {:previous-object d :object d}) dashboards)]
        (u/prog1 (events.tu/statement-count!
                  #(#'notification.events.dashboard/sync-dashboard-notifications! {:changes changes :user-id nil}))
          (is (= (count dashboards)
                 (t2/count :model/NotificationDashboardCard :notification_dashboard_id [:in (map :id nds)])))))
      (finally
        (t2/delete! :model/Notification :id [:in (map :id nots)])
        (t2/delete! :model/NotificationDashboard :id [:in (map :id nds)])
        (t2/delete! :model/DashboardCard :dashboard_id [:in (map :id dashboards)])
        (t2/delete! :model/Card :id card-id)
        (t2/delete! :model/Dashboard :id [:in (map :id dashboards)])))))

(deftest sync-statement-count-test
  (testing "the sync makes the same number of statements for 2 and for 6 Dashboards"
    (sync-statement-count! 1)
    (is (= (sync-statement-count! 2) (sync-statement-count! 6)))))

(deftest sync-handles-events-with-more-rows-than-one-batch-test
  (testing "every Dashboard of an event larger than one batch gets its row"
    (let [unbatched (sync-statement-count! 5)]
      (mt/with-partition-size 2
        (is (< unbatched (sync-statement-count! 5)))))))

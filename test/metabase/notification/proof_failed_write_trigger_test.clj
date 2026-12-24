(ns metabase.notification.proof-failed-write-trigger-test
  "A write of an alert or a dashboard subscription that fails leaves the Quartz triggers as they were, and a
  notification that is turned off gets no trigger."
  (:require
   [clojure.test :refer :all]
   [metabase.events.core :as events]
   [metabase.notification.task.send :as notification.task.send]
   [metabase.notification.task.send-trigger :as notification.task.send-trigger]
   [metabase.notification.test-util :as notification.tu]
   [metabase.task.core :as task]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :test-users :notifications))

(def ^:private cron-at-9 "0 0 9 * * ? *")
(def ^:private cron-at-15 "0 0 15 * * ? *")

(defn- body [payload-type payload]
  {:payload_type  payload-type
   :active        true
   :payload       payload
   :subscriptions [{:type "notification-subscription/cron" :cron_schedule cron-at-9}]
   :handlers      [{:channel_type "channel/email"
                    :recipients   [{:type "notification-recipient/user" :user_id (mt/user->id :rasta)}]}]})

(defn- do-with-each-notification!
  "In a scheduler, for an alert and for a dashboard subscription that Rasta makes through the API, call `f` with its
  `:id`, and `:create!`, which makes another like it and returns the response. Every row is committed, so that another
  connection sees it."
  [f]
  (doseq [payload-type ["notification/card" "notification/dashboard"]]
    (testing payload-type
      (mt/test-helpers-set-global-values!
        (mt/with-temp-scheduler!
          (task/init! ::notification.task.send/SendNotifications)
          (notification.tu/with-notification-cleanup!
            (mt/with-temp [:model/Card          {card-id :id}     {}
                           :model/Dashboard     {dash-id :id}     {}
                           :model/DashboardCard {dashcard-id :id} {:dashboard_id dash-id :card_id card-id}]
              (let [payload (case payload-type
                              "notification/card"      {:card_id card-id :send_condition "has_result" :send_once false}
                              "notification/dashboard" {:dashboard_id                     dash-id
                                                        :parameters                       []
                                                        :skip_if_empty                    false
                                                        :dashboard_subscription_dashcards [{:card_id           card-id
                                                                                            :dashboard_card_id dashcard-id}]})
                    create! #(mt/user-http-request-full-response :rasta :post "notification" (body payload-type payload))]
                (f {:id (get-in (create!) [:body :id]) :create! create!})))))))))

(defn- update-status!
  "The status of Rasta's `PUT` of the notification `id` as she reads it, changed by `f`."
  [id f]
  (let [url (str "notification/" id)]
    (:status (mt/user-http-request-full-response
              :rasta :put url (-> (mt/user-http-request :rasta :get 200 url)
                                  (dissoc :creator :creator_id)
                                  (update :subscriptions vec)
                                  f)))))

(defn- do-with-failing-event!
  "Call `thunk` while a handler of the event `topic` throws."
  [topic thunk]
  (let [publish-event! events/publish-event!]
    (with-redefs [events/publish-event! (fn [published event]
                                          (if (= topic published)
                                            (throw (ex-info "event handler failed" {}))
                                            (publish-event! published event)))]
      (thunk))))

(defn- state
  "Whether the notification `id` is stored as active, and the schedules of its triggers."
  [id]
  {:active   (t2/select-one-fn :active :model/Notification :id id)
   :triggers (mapv :schedule (notification.tu/notification-triggers id))})

(defn- triggered-subscription-ids []
  (into #{}
        (map #(get-in % [:data "subscription-id"]))
        (:triggers (task/job-info notification.task.send-trigger/send-notification-job-key))))

(deftest failed-archive-keeps-trigger-test
  (do-with-each-notification!
   (fn [{:keys [id]}]
     (testing "premise: an active notification has a trigger"
       (is (= {:active true :triggers [cron-at-9]} (state id))))
     (testing "a notification that an archive leaves active, because a later step failed, keeps its trigger"
       (is (= 500 (do-with-failing-event! :event/notification-row-update
                                          (fn [] (update-status! id #(assoc % :active false))))))
       (is (= {:active true :triggers [cron-at-9]} (state id)))))))

(deftest successful-archive-removes-trigger-test
  (testing "control for `failed-archive-keeps-trigger-test`: an archive that succeeds removes the trigger"
    (do-with-each-notification!
     (fn [{:keys [id]}]
       (is (= 200 (update-status! id #(assoc % :active false))))
       (is (= {:active false :triggers []} (state id)))))))

(deftest failed-create-leaves-no-trigger-test
  (do-with-each-notification!
   (fn [{:keys [id create!]}]
     (let [before (triggered-subscription-ids)]
       (testing "premise: the notification that was created has a trigger"
         (is (= (t2/select-pks-set :model/NotificationSubscription :notification_id id) before)))
       (testing "a create that fails at a later step leaves neither a notification nor a trigger"
         (let [notifications (t2/count :model/Notification)]
           (is (= 500 (:status (do-with-failing-event! :event/notification-row-create create!))))
           (is (= notifications (t2/count :model/Notification)))
           (is (= before (triggered-subscription-ids)))))
       (testing "control: a create that succeeds adds a trigger"
         (is (= 200 (:status (create!))))
         (is (= (inc (count before)) (count (remove nil? (filter #(t2/exists? :model/NotificationSubscription :id %)
                                                                 (triggered-subscription-ids)))))))))))

(deftest new-schedule-of-an-archived-notification-adds-no-trigger-test
  (let [at-15    #(assoc-in % [:subscriptions 0 :cron_schedule] cron-at-15)
        archived #(assoc % :active false)
        after!   (fn [id & changes]
                   (doseq [change changes]
                     (is (= 200 (update-status! id change))))
                   (state id))]
    (testing "control: a new schedule of an active notification moves its trigger"
      (do-with-each-notification! (fn [{:keys [id]}] (is (= {:active true :triggers [cron-at-15]} (after! id at-15))))))
    (testing "an archived notification that gets a new schedule has no trigger"
      (do-with-each-notification! (fn [{:keys [id]}] (is (= {:active false :triggers []} (after! id archived at-15))))))
    (testing "an archive that also gives a new schedule leaves no trigger"
      (do-with-each-notification! (fn [{:keys [id]}] (is (= {:active false :triggers []} (after! id (comp archived at-15)))))))))

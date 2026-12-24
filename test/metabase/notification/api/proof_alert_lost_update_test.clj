(ns metabase.notification.api.proof-alert-lost-update-test
  "An update of an alert through `PUT /api/notification/:id` writes `active` and `creator_id` only as it changes them: a
  change of the other column that another user commits after the update read the alert, and before it writes, stays."
  (:require
   [clojure.test :refer :all]
   [metabase.notification.api.notification :as api.notification]
   [metabase.permissions.core :as perms]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :test-users-personal-collections :notifications))

(defn- alert-body
  [card-id]
  {:payload_type  "notification/card"
   :active        true
   :payload       {:card_id card-id :send_condition "has_result" :send_once false}
   :subscriptions [{:type "notification-subscription/cron" :cron_schedule "0 0 9 * * ? *"}]
   :handlers      [{:channel_type "channel/email"
                    :recipients   [{:type "notification-recipient/user" :user_id (mt/user->id :rasta)}]}]})

(defn- columns
  "The stored `[active creator_id]` of notification `id`."
  [id]
  (t2/select-one-fn (juxt :active :creator_id) :model/Notification :id id))

(defn- put-body
  "The body of a `PUT /api/notification/:id` built from `notification` as `GET /api/notification/:id` answered it."
  [notification]
  (dissoc notification :id :created_at :updated_at :can_write :creator))

(defn- put!
  [user id body]
  (mt/user-http-request user :put 200 (str "notification/" id) body))

(defn- put-with-change-between-read-and-write!
  "`PUT /api/notification/:id` by `user` with `body`. Right after the request reads notification `id`, and before it
  writes, runs `change!`, which commits through the API on its own. Returns the columns that `change!` left."
  [user id body change!]
  (let [read-notification (mt/original-fn #'api.notification/fetch-notification)
        changed           (atom nil)]
    (mt/with-dynamic-fn-redefs [api.notification/fetch-notification
                                (fn [notification-id]
                                  (let [notification (read-notification notification-id)]
                                    (when (and (= id notification-id) (nil? @changed))
                                      (reset! changed ::changing)
                                      (change!)
                                      (reset! changed (columns id)))
                                    notification))]
      (put! user id body))
    @changed))

(deftest update-keeps-a-column-another-user-changed-after-the-update-read-test
  (testing "PUT /api/notification/:id writes back neither active nor creator_id as the request read them"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-fake-inbox
        (mt/with-model-cleanup [:model/Notification]
          ;; every user reads the card, so that both Rasta and Lucky may be the alert's creator
          (mt/with-temp [:model/Collection coll      {}
                         :model/Card       {card :id} {:collection_id (:id coll)}]
            (perms/grant-collection-read-permissions! (perms/all-users-group) coll)
            (let [rasta  (mt/user->id :rasta)
                  lucky  (mt/user->id :lucky)
                  alert! #(:id (mt/user-http-request :rasta :post 200 "notification" (alert-body card)))]
              (testing "control: Rasta's update deactivates the alert, and an admin's update gives it another creator"
                (let [id   (alert!)
                      read (mt/user-http-request :rasta :get 200 (str "notification/" id))]
                  (is (= [true rasta] (columns id)))
                  (put! :rasta id (assoc (put-body read) :active false))
                  (is (= [false rasta] (columns id)))
                  (put! :crowberto id (assoc (put-body read) :active false :creator_id lucky))
                  (is (= [false lucky] (columns id)))))
              (testing "an admin gives the alert another creator; Rasta deactivates it after the admin's update read it"
                (let [id   (alert!)
                      read (mt/user-http-request :crowberto :get 200 (str "notification/" id))]
                  (testing "control: Rasta's deactivation is committed before the admin's update writes"
                    (is (= [false rasta]
                           (put-with-change-between-read-and-write!
                            :crowberto id (assoc (put-body read) :creator_id lucky)
                            #(put! :rasta id (assoc (put-body read) :active false))))))
                  (testing "the alert stays inactive"
                    (is (= [false lucky] (columns id))))))
              (testing "Rasta deactivates the alert; an admin gives it another creator after Rasta's update read it"
                (let [id   (alert!)
                      read (mt/user-http-request :rasta :get 200 (str "notification/" id))]
                  (testing "control: the admin's change of creator is committed before Rasta's update writes"
                    (is (= [true lucky]
                           (put-with-change-between-read-and-write!
                            :rasta id (assoc (put-body read) :active false)
                            #(put! :crowberto id (assoc (put-body read) :creator_id lucky))))))
                  (testing "the alert keeps the creator the admin gave it"
                    (is (= [false lucky] (columns id)))))))))))))

(defn- subscription-body
  [dash-id]
  (-> (alert-body nil)
      (assoc :payload_type "notification/dashboard"
             :payload      {:dashboard_id dash-id :parameters [] :skip_if_empty false})))

(defn- subscription-put-body
  "The body of a `PUT /api/notification/:id` built from the subscription `notification` as it was read."
  [notification]
  (-> (put-body notification)
      (update :payload dissoc :id :dashboard)))

(deftest update-of-a-subscription-keeps-a-column-another-user-changed-after-the-update-read-test
  (testing "PUT /api/notification/:id of a dashboard subscription writes back neither active nor creator_id as the
            request read them"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-fake-inbox
        (mt/with-model-cleanup [:model/Notification]
          ;; every user reads the dashboard, so that both Rasta and Lucky may be the subscription's creator
          (mt/with-temp [:model/Collection coll      {}
                         :model/Dashboard  {dash :id} {:collection_id (:id coll)}]
            (perms/grant-collection-read-permissions! (perms/all-users-group) coll)
            (let [rasta         (mt/user->id :rasta)
                  lucky         (mt/user->id :lucky)
                  subscription! #(:id (mt/user-http-request :rasta :post 200 "notification" (subscription-body dash)))]
              (testing "control: Rasta's update deactivates the subscription, and an admin's update gives it another creator"
                (let [id   (subscription!)
                      read (mt/user-http-request :rasta :get 200 (str "notification/" id))]
                  (is (= [true rasta] (columns id)))
                  (put! :rasta id (assoc (subscription-put-body read) :active false))
                  (is (= [false rasta] (columns id)))
                  (put! :crowberto id (assoc (subscription-put-body read) :active false :creator_id lucky))
                  (is (= [false lucky] (columns id)))))
              (testing "an admin gives the subscription another creator; Rasta deactivates it after the admin's update read it"
                (let [id   (subscription!)
                      read (mt/user-http-request :crowberto :get 200 (str "notification/" id))]
                  (testing "control: Rasta's deactivation is committed before the admin's update writes"
                    (is (= [false rasta]
                           (put-with-change-between-read-and-write!
                            :crowberto id (assoc (subscription-put-body read) :creator_id lucky)
                            #(put! :rasta id (assoc (subscription-put-body read) :active false))))))
                  (testing "the subscription stays inactive"
                    (is (= [false lucky] (columns id))))))
              (testing "Rasta deactivates the subscription; an admin gives it another creator after Rasta's update read it"
                (let [id   (subscription!)
                      read (mt/user-http-request :rasta :get 200 (str "notification/" id))]
                  (testing "control: the admin's change of creator is committed before Rasta's update writes"
                    (is (= [true lucky]
                           (put-with-change-between-read-and-write!
                            :rasta id (assoc (subscription-put-body read) :active false)
                            #(put! :crowberto id (assoc (subscription-put-body read) :creator_id lucky))))))
                  (testing "the subscription keeps the creator the admin gave it"
                    (is (= [false lucky] (columns id)))))))))))))

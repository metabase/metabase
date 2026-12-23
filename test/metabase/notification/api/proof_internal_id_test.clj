(ns metabase.notification.api.proof-internal-id-test
  "A write through the notification API does not store an `internal_id`, the key by which seeding finds the system
  notifications it owns."
  (:require
   [clojure.test :refer :all]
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

(defn- rows-with-internal-id
  "The ids of the notification rows that store `internal-id`. The model's after-select drops `:internal_id`, so this
  reads the table."
  [internal-id]
  (set (map :id (t2/query {:select [:id] :from [:notification] :where [:= :internal_id internal-id]}))))

(deftest create-stores-no-internal-id-test
  (testing "POST /api/notification refuses an internal_id and stores none, for a user who is not an admin"
    (mt/with-premium-features #{}
      (mt/with-model-cleanup [:model/Notification]
        (mt/with-temp [:model/Card {card-id :id} {:collection_id (t2/select-one-pk :model/Collection
                                                                                   :personal_owner_id (mt/user->id :rasta))}]
          (let [internal-id "system-event/not-seeded-yet"]
            (testing "premise: no row stores the internal_id"
              (is (= #{} (rows-with-internal-id internal-id))))
            (testing "control: the user may create the alert without an internal_id"
              (mt/user-http-request :rasta :post 200 "notification" (alert-body card-id)))
            (mt/user-http-request :rasta :post 400 "notification" (assoc (alert-body card-id) :internal_id internal-id))
            (testing "no row stores the internal_id"
              (is (= #{} (rows-with-internal-id internal-id))))))))))

(defn- subscription-body
  "A `POST /api/notification` body for a daily subscription to the dashboard `dash-id` by email to `user-ids`."
  [dash-id user-ids]
  {:payload_type  "notification/dashboard"
   :active        true
   :payload       {:dashboard_id dash-id :parameters [] :skip_if_empty false}
   :subscriptions [{:type "notification-subscription/cron" :cron_schedule "0 0 9 * * ? *"}]
   :handlers      [{:channel_type "channel/email"
                    :recipients   (vec (for [id user-ids] {:type "notification-recipient/user" :user_id id}))}]})

(deftest create-of-a-subscription-stores-no-internal-id-test
  (testing "POST /api/notification with a dashboard payload refuses an internal_id and stores none, for a user who is
            not an admin"
    (mt/with-premium-features #{}
      (mt/with-model-cleanup [:model/Notification]
        (mt/with-temp [:model/Dashboard {dash-id :id} {:collection_id (t2/select-one-pk :model/Collection
                                                                                        :personal_owner_id (mt/user->id :rasta))}]
          (let [internal-id "system-event/not-seeded-yet"
                body        (subscription-body dash-id [(mt/user->id :rasta)])]
            (testing "premise: no row stores the internal_id"
              (is (= #{} (rows-with-internal-id internal-id))))
            (testing "control: the user may create the subscription without an internal_id"
              (mt/user-http-request :rasta :post 200 "notification" body))
            (mt/user-http-request :rasta :post 400 "notification" (assoc body :internal_id internal-id))
            (testing "no row stores the internal_id"
              (is (= #{} (rows-with-internal-id internal-id))))))))))

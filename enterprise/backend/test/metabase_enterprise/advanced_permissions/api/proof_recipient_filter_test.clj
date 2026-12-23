(ns metabase-enterprise.advanced-permissions.api.proof-recipient-filter-test
  "The recipient filters of GET /api/notification do not tell a non-admin that a user they may not see receives an
  alert."
  (:require
   [clojure.test :refer :all]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :test-users-personal-collections :notifications))

(defn- alert-body
  [card-id user-ids]
  {:payload_type  "notification/card"
   :active        true
   :payload       {:card_id card-id :send_condition "has_result" :send_once false}
   :subscriptions [{:type "notification-subscription/cron" :cron_schedule "0 0 9 * * ? *"}]
   :handlers      [{:channel_type "channel/email"
                    :recipients   (vec (for [id user-ids] {:type "notification-recipient/user" :user_id id}))}]})

(defn- listed
  "The names in `names` (alert id to name) of the alerts that `user` gets from `GET /api/notification` with the query
  `params`."
  [names user params]
  (set (keep (comp names :id)
             (apply mt/user-http-request user :get 200 "notification" (mapcat identity params)))))

(deftest recipient-filter-does-not-show-a-hidden-recipient-test
  (testing "GET /api/notification: a user with no tenant who filters by a tenant user's id learns nothing"
    (mt/with-model-cleanup [:model/Notification]
      (mt/with-premium-features #{:tenants}
        (mt/with-temporary-setting-values [use-tenants true]
          (mt/with-temp [:model/Tenant {tenant-id :id} {:name "Tenant B" :slug "tenant-b"}
                         :model/User   {bob-id :id}    {:tenant_id tenant-id :email "bob@tenant-b.example"}
                         :model/Card   {card-id :id}   {:collection_id (t2/select-one-pk :model/Collection
                                                                                         :personal_owner_id (mt/user->id :rasta))}]
            (let [rasta-id    (mt/user->id :rasta)
                  {with-bob :id}   (mt/user-http-request :crowberto :post 200 "notification"
                                                         (alert-body card-id [rasta-id bob-id]))
                  {without-bob :id} (mt/user-http-request :crowberto :post 200 "notification"
                                                          (alert-body card-id [rasta-id]))
                  listed-alerts  (partial listed {with-bob    :alert-the-tenant-user-receives
                                                  without-bob :alert-without-the-tenant-user})]
              (testing "premise: the non-admin reads both alerts"
                (is (= #{:alert-the-tenant-user-receives :alert-without-the-tenant-user} (listed-alerts :rasta {}))))
              (testing "control: an admin who filters by the tenant user gets the alert the tenant user receives"
                (is (= #{:alert-the-tenant-user-receives} (listed-alerts :crowberto {:recipient_id bob-id}))))
              (testing "control: the non-admin who filters by their own id gets both alerts"
                (is (= #{:alert-the-tenant-user-receives :alert-without-the-tenant-user} (listed-alerts :rasta {:recipient_id rasta-id})))
                (is (= #{:alert-the-tenant-user-receives :alert-without-the-tenant-user} (listed-alerts :rasta {:creator_or_recipient_id rasta-id}))))
              (testing "control: an id that receives no alert gives no alert"
                (is (= #{} (listed-alerts :rasta {:recipient_id (mt/user->id :lucky)}))))
              (testing "recipient_id: the list does not say that the tenant user receives an alert"
                (is (= #{} (listed-alerts :rasta {:recipient_id bob-id}))))
              (testing "creator_or_recipient_id: the list does not say that the tenant user receives an alert"
                (is (= #{} (listed-alerts :rasta {:creator_or_recipient_id bob-id})))))))))))

(defn- subscription-body
  "A `POST /api/notification` body for a daily subscription to the dashboard `dash-id` by email to `user-ids`."
  [dash-id user-ids]
  {:payload_type  "notification/dashboard"
   :active        true
   :payload       {:dashboard_id dash-id :parameters [] :skip_if_empty false}
   :subscriptions [{:type "notification-subscription/cron" :cron_schedule "0 0 9 * * ? *"}]
   :handlers      [{:channel_type "channel/email"
                    :recipients   (vec (for [id user-ids] {:type "notification-recipient/user" :user_id id}))}]})

(deftest recipient-filter-does-not-show-a-hidden-recipient-of-a-subscription-test
  (testing "GET /api/notification: a user with no tenant who filters by a tenant user's id learns nothing about the
            recipients of dashboard subscriptions"
    (mt/with-model-cleanup [:model/Notification]
      (mt/with-premium-features #{:tenants}
        (mt/with-temporary-setting-values [use-tenants true]
          (mt/with-temp [:model/Tenant    {tenant-id :id} {:name "Tenant B" :slug "tenant-b"}
                         :model/User      {bob-id :id}    {:tenant_id tenant-id :email "bob@tenant-b.example"}
                         :model/Dashboard {dash-id :id}   {:collection_id (t2/select-one-pk :model/Collection
                                                                                            :personal_owner_id (mt/user->id :rasta))}]
            (let [rasta-id          (mt/user->id :rasta)
                  {with-bob :id}    (mt/user-http-request :crowberto :post 200 "notification"
                                                          (subscription-body dash-id [rasta-id bob-id]))
                  {without-bob :id} (mt/user-http-request :crowberto :post 200 "notification"
                                                          (subscription-body dash-id [rasta-id]))
                  both              #{:the-tenant-user-receives-it :the-tenant-user-does-not}
                  listed-subs       (partial listed {with-bob    :the-tenant-user-receives-it
                                                     without-bob :the-tenant-user-does-not})]
              (testing "premise: the non-admin reads both subscriptions, and the read shows no hidden recipient"
                (is (= both (listed-subs :rasta {})))
                (is (= [rasta-id] (->> (mt/user-http-request :rasta :get 200 (str "notification/" with-bob))
                                       :handlers
                                       (mapcat :recipients)
                                       (map :user_id)))))
              (testing "control: an admin who filters by the tenant user gets the subscription the tenant user receives"
                (is (= #{:the-tenant-user-receives-it} (listed-subs :crowberto {:recipient_id bob-id}))))
              (testing "control: the non-admin who filters by their own id gets both subscriptions"
                (is (= both (listed-subs :rasta {:recipient_id rasta-id})))
                (is (= both (listed-subs :rasta {:creator_or_recipient_id rasta-id}))))
              (testing "control: an id that receives no subscription gives none"
                (is (= #{} (listed-subs :rasta {:recipient_id (mt/user->id :lucky)}))))
              (testing "recipient_id: the list does not say that the tenant user receives a subscription"
                (is (= #{} (listed-subs :rasta {:recipient_id bob-id}))))
              (testing "creator_or_recipient_id: the list does not say that the tenant user receives a subscription"
                (is (= #{} (listed-subs :rasta {:creator_or_recipient_id bob-id})))))))))))

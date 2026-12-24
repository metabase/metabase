(ns metabase-enterprise.tenants.notification-api-test
  "Tenant isolation of the recipients of `/api/notification`."
  (:require
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.channel.email.messages :as messages]
   [metabase.notification.test-util :as notification.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.users.models.user :as user]
   [metabase.users.recipients :as users.recipients]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :test-users-personal-collections :notifications))

(defmacro ^:private with-tenant-notification!
  "Two tenants, a user in each, an internal non-superuser, and a card alert created by the tenant-A user on a card in
  tenant A's collection, whose email handler has all three users plus a raw address as recipients."
  [[binding] & body]
  `(mt/with-premium-features #{:tenants}
     (mt/with-temporary-setting-values [~'use-tenants true]
       (mt/with-temp [:model/Tenant {tenant-a-id# :id, tenant-a-coll-id# :tenant_collection_id}
                      {:name "Tenant A" :slug "tenant-a"}
                      :model/Tenant {tenant-b-id# :id} {:name "Tenant B" :slug "tenant-b"}]
         (mt/with-model-cleanup [:model/User]
           (let [[{alice-id# :id} {dave-id# :id} {jane-id# :id}]
                 (user/create-users! [{:email (mt/random-email) :tenant_id tenant-a-id#}
                                      {:email (mt/random-email) :tenant_id tenant-b-id#}
                                      {:email (mt/random-email) :tenant_id nil}])]
             (notification.tu/with-card-notification
               [notification# {:card         {:collection_id tenant-a-coll-id#}
                               :notification {:creator_id alice-id#}
                               :handlers     [{:channel_type :channel/email
                                               :recipients   (conj (mapv (fn [id#] {:type :notification-recipient/user :user_id id#})
                                                                         [alice-id# dave-id# jane-id#])
                                                                   {:type    :notification-recipient/raw-value
                                                                    :details {:value "external@vendor.example"}})}]}]
               (let [~binding {:alice-id alice-id#, :dave-id dave-id#, :jane-id jane-id#
                               :notification-id (:id notification#), :tenant-a-coll-id tenant-a-coll-id#}]
                 ~@body))))))))

(defn- recipient-user-ids [notification]
  (into #{} (comp (mapcat :recipients) (keep :user_id)) (:handlers notification)))

(defn- stored-user-ids [notification-id]
  (t2/select-fn-set :user_id :model/NotificationRecipient
                    :type :notification-recipient/user
                    :notification_handler_id [:in (t2/select-pks-vec :model/NotificationHandler :notification_id notification-id)]))

(deftest tenant-users-only-see-same-tenant-recipients-test
  (testing "GET /api/notification and GET /api/notification/:id filter recipients to the caller's tenant"
    (with-tenant-notification! [{:keys [alice-id notification-id]}]
      (testing "in the list endpoint"
        (let [notification (->> (mt/user-http-request alice-id :get 200 "notification" :creator_id alice-id)
                                (filter #(= notification-id (:id %)))
                                first)]
          (is (some? notification))
          (is (= #{alice-id} (recipient-user-ids notification)))))
      (testing "in the single-notification endpoint"
        (let [notification (mt/user-http-request alice-id :get 200 (str "notification/" notification-id))]
          (is (= #{alice-id} (recipient-user-ids notification)))
          (testing "raw email recipients are preserved"
            (is (some #(= "external@vendor.example" (-> % :details :value))
                      (mapcat :recipients (:handlers notification))))))))))

(deftest dashboard-notification-recipients-are-filtered-by-tenant-test
  (testing "GET /api/notification and GET /api/notification/:id filter the recipients of a dashboard notification"
    (with-tenant-notification! [{:keys [alice-id dave-id jane-id tenant-a-coll-id]}]
      (let [listed  (fn [user-id notification-id]
                      (m/find-first #(= notification-id (:id %))
                                    (mt/user-http-request user-id :get 200 "notification"
                                                          :creator_or_recipient_id user-id)))
            fetched (fn [user-id notification-id]
                      (mt/user-http-request user-id :get 200 (str "notification/" notification-id)))]
        (testing "a tenant user sees the recipients of their own tenant and the raw addresses"
          (notification.tu/with-dashboard-notification
            [{id :id} {:dashboard    {:collection_id tenant-a-coll-id}
                       :card         {:collection_id tenant-a-coll-id}
                       :notification {:creator_id alice-id}
                       :handlers     [(notification.tu/email-handler [alice-id dave-id jane-id "external@vendor.example"])]}]
            (doseq [[endpoint notification] {"list" (listed alice-id id) "/:id" (fetched alice-id id)}]
              (testing endpoint
                (is (= #{alice-id} (recipient-user-ids notification)))
                (is (some #(= "external@vendor.example" (-> % :details :value))
                          (mapcat :recipients (:handlers notification))))))
            (testing "a superuser sees everyone"
              (is (= #{alice-id dave-id jane-id} (recipient-user-ids (fetched :crowberto id)))))))
        (testing "an internal user sees no tenant user"
          (notification.tu/with-dashboard-notification
            [{id :id} {:notification {:creator_id jane-id}
                       :handlers     [(notification.tu/email-handler [jane-id alice-id dave-id])]}]
            (doseq [[endpoint notification] {"list" (listed jane-id id) "/:id" (fetched jane-id id)}]
              (testing endpoint
                (is (= #{jane-id} (recipient-user-ids notification)))))))))))

(deftest internal-users-dont-see-tenant-recipients-test
  (testing "GET /api/notification hides tenant users from internal non-superusers"
    (with-tenant-notification! [{:keys [alice-id dave-id jane-id]}]
      (notification.tu/with-card-notification
        [{id :id} {:notification {:creator_id jane-id}
                   :handlers     [{:channel_type :channel/email
                                   :recipients   (mapv (fn [user-id] {:type :notification-recipient/user :user_id user-id})
                                                       [jane-id alice-id dave-id])}]}]
        (is (= #{jane-id}
               (recipient-user-ids (mt/user-http-request jane-id :get 200 (str "notification/" id)))))
        (testing "superusers still see everyone"
          (is (= #{jane-id alice-id dave-id}
                 (recipient-user-ids (mt/user-http-request :crowberto :get 200 (str "notification/" id))))))))))

(deftest updating-a-notification-preserves-hidden-recipients-test
  (testing "PUT /api/notification/:id by a tenant user does not delete the recipients hidden from them"
    (with-tenant-notification! [{:keys [alice-id dave-id jane-id notification-id]}]
      (let [url          (str "notification/" notification-id)
            notification (mt/user-http-request alice-id :get 200 url)]
        (is (= #{alice-id} (recipient-user-ids notification)))
        ;; the ordinary edit round trip: PUT back what was served
        (mt/user-http-request alice-id :put 200 url (dissoc notification :creator_id))
        (is (= #{alice-id dave-id jane-id} (stored-user-ids notification-id)))))))

(deftest tenant-callers-see-only-the-groups-they-belong-to-test
  (testing "group recipients are hidden from a tenant caller who is not in the group, and survive their update"
    (with-tenant-notification! [{:keys [alice-id notification-id]}]
      (mt/with-temp [:model/PermissionsGroup {group-id :id} {:name "tenant notification group"}
                     :model/PermissionsGroup {own-group-id :id} {:name "tenant notification own group"}
                     :model/PermissionsGroupMembership _ {:group_id own-group-id :user_id alice-id}]
        (let [url          (str "notification/" notification-id)
              handler-id   (t2/select-one-pk :model/NotificationHandler :notification_id notification-id)
              group-ids    (fn [notification] (into #{} (comp (mapcat :recipients) (keep :permissions_group_id)) (:handlers notification)))]
          (notification.tu/without-proof (t2/insert! :model/NotificationRecipient
                                                     [{:notification_handler_id handler-id :type :notification-recipient/group :permissions_group_id group-id}
                                                      {:notification_handler_id handler-id :type :notification-recipient/group :permissions_group_id own-group-id}]))
          (let [notification (mt/user-http-request alice-id :get 200 url)]
            (is (= #{own-group-id} (group-ids notification)))
            (mt/user-http-request alice-id :put 200 url (dissoc notification :creator_id))
            (is (= #{group-id own-group-id}
                   (t2/select-fn-set :permissions_group_id :model/NotificationRecipient
                                     :notification_handler_id handler-id
                                     :type :notification-recipient/group)))))))))

(deftest visible-user-ids-cross-tenant-test
  (mt/with-premium-features #{:tenants}
    (mt/with-temporary-setting-values [use-tenants true]
      (mt/with-temp [:model/Tenant {tenant-id :id}       {:name "Visible T1" :slug "visible-t1"}
                     :model/Tenant {other-tenant-id :id} {:name "Visible T2" :slug "visible-t2"}
                     :model/User   {caller-id :id}       {:tenant_id tenant-id}
                     :model/User   {same-id :id}         {:tenant_id tenant-id}
                     :model/User   {other-id :id}        {:tenant_id other-tenant-id}
                     :model/User   {internal-id :id}     {}]
        (let [ids [same-id other-id internal-id caller-id]]
          (testing "a tenant caller sees only their own tenant"
            (mt/with-current-user caller-id
              (is (= #{same-id caller-id} (users.recipients/visible-user-ids ids)))))
          (testing "an internal non-superuser sees only internal users"
            (mt/with-current-user internal-id
              (is (= #{internal-id} (users.recipients/visible-user-ids ids)))))
          (testing "a superuser sees everyone"
            (mt/with-test-user :crowberto
              (is (= (set ids) (users.recipients/visible-user-ids ids))))))))))

(deftest tenant-user-unsubscribing-keeps-hidden-recipients-test
  (with-tenant-notification! [{:keys [alice-id dave-id jane-id notification-id]}]
    (let [emailed (atom nil)]
      (mt/with-dynamic-fn-redefs [messages/send-you-unsubscribed-notification-card-email!
                                  (fn [notification _emails] (reset! emailed notification))]
        (mt/user-http-request alice-id :post 204 (str "notification/" notification-id "/unsubscribe")))
      (testing "the recipients of the other tenant and the internal one are still stored"
        (is (= #{dave-id jane-id} (stored-user-ids notification-id))))
      (testing "the unsubscribe email is built from the notification with every recipient"
        (is (= #{dave-id jane-id} (recipient-user-ids @emailed)))))))

(deftest tenant-users-cannot-send-to-slack-test
  (testing "a tenant user may not add a Slack handler or send to Slack, but keeps the one an admin gave them"
    (with-tenant-notification! [{:keys [alice-id jane-id tenant-a-coll-id]}]
      (let [slack {:channel_type :channel/slack
                   :recipients   [{:type :notification-recipient/raw-value :details {:value "#general" :channel_id "C1"}}]}
            email {:channel_type :channel/email
                   :recipients   [{:type :notification-recipient/user :user_id alice-id}]}]
        (notification.tu/with-notification-cleanup!
          (mt/with-temp [:model/Card {card-id :id} {:collection_id tenant-a-coll-id}
                         :model/Card {internal-card-id :id} {}]
            (let [body (fn [card-id handlers]
                         {:payload_type  :notification/card
                          :payload       {:card_id card-id :send_condition :has_result :send_once false}
                          :subscriptions [{:type :notification-subscription/cron :cron_schedule "0 0 0 * * ?"}]
                          :handlers      handlers})]
              (testing "POST /api/notification"
                (is (= "You cannot send to Slack."
                       (mt/user-http-request alice-id :post 403 "notification" (body card-id [slack]))))
                (testing "control: an internal user creates it"
                  (notification.tu/with-channel-fixtures [:channel/slack]
                    (mt/user-http-request jane-id :post 200 "notification" (body internal-card-id [slack])))))
              (testing "POST /api/notification/send"
                (is (= "You cannot send to Slack."
                       (mt/user-http-request alice-id :post 403 "notification/send" (body card-id [slack])))))
              (notification.tu/with-card-notification
                [{id :id} {:card         {:collection_id tenant-a-coll-id}
                           :notification {:creator_id alice-id}
                           :handlers     [email slack]}]
                (let [url     (str "notification/" id)
                      fetched (mt/user-http-request alice-id :get 200 url)]
                  (testing "PUT /api/notification/:id keeps the Slack handler sent back unchanged"
                    (mt/user-http-request alice-id :put 200 url fetched))
                  (testing "PUT /api/notification/:id refuses a new Slack handler"
                    (is (= "You cannot send to Slack."
                           (mt/user-http-request alice-id :put 403 url (update fetched :handlers conj slack)))))
                  (testing "POST /api/notification/:id/send refuses a stored Slack handler"
                    (mt/user-http-request alice-id :post 403 (str url "/send") {})))))))))))

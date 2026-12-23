(ns metabase.notification.api.proof-group-recipient-test
  "Only an admin may name a permissions group as a recipient of an alert, and a reader who is not an admin sees a group
  recipient without its members."
  (:require
   [clojure.test :refer :all]
   [metabase.permissions.core :as perms]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :test-users-personal-collections :notifications))

(defn- personal-collection-id
  [user]
  (t2/select-one-pk :model/Collection :personal_owner_id (mt/user->id user)))

(defn- alert-body
  [card-id recipients]
  {:payload_type  "notification/card"
   :active        true
   :payload       {:card_id card-id :send_condition "has_result" :send_once false}
   :subscriptions [{:type "notification-subscription/cron" :cron_schedule "0 0 9 * * ? *"}]
   :handlers      [{:channel_type "channel/email" :recipients recipients}]})

(defn- user-recipient
  [user]
  {:type "notification-recipient/user" :user_id (mt/user->id user)})

(defn- admin-group-recipient
  []
  {:type "notification-recipient/group" :permissions_group_id (:id (perms/admin-group))})

(defn- group-recipients
  "The group recipients of `notification`, as an API answer holds them."
  [notification]
  (filter #(= "notification-recipient/group" (:type %)) (mapcat :recipients (:handlers notification))))

(defn- member-emails
  "The emails of the members of every group recipient of `notification`."
  [notification]
  (set (keep :email (mapcat (comp :members :permissions_group) (group-recipients notification)))))

(defn- alert-count
  [card-id]
  (t2/count :model/NotificationCard :card_id card-id))

(deftest non-admin-cannot-name-a-group-recipient-test
  (testing "POST /api/notification: a user who is not an admin is refused a permissions group as a recipient"
    (mt/with-premium-features #{}
      (mt/with-model-cleanup [:model/Notification]
        (mt/with-temp [:model/Card {card-id :id} {:collection_id (personal-collection-id :rasta)}]
          (testing "premise: Crowberto is a member of the admin group"
            (is (t2/exists? :model/PermissionsGroupMembership
                            :group_id (:id (perms/admin-group)) :user_id (mt/user->id :crowberto))))
          (testing "control: the non-admin may create an alert on the card"
            (mt/user-http-request :rasta :post 200 "notification" (alert-body card-id [(user-recipient :rasta)])))
          (testing "control: an admin may name the group"
            (mt/user-http-request :crowberto :post 200 "notification" (alert-body card-id [(admin-group-recipient)])))
          (let [before (alert-count card-id)
                answer (mt/user-http-request :rasta :post 403 "notification"
                                             (alert-body card-id [(user-recipient :rasta) (admin-group-recipient)]))]
            (testing "the answer names no member of the group"
              (is (not (contains? (member-emails answer) "crowberto@metabase.com"))))
            (testing "no alert is written"
              (is (= before (alert-count card-id))))))))))

(deftest non-admin-reads-a-group-recipient-without-members-test
  (testing "GET /api/notification/:id and GET /api/notification: a reader who is not an admin sees the group, not its members"
    (mt/with-premium-features #{}
      (mt/with-model-cleanup [:model/Notification]
        (mt/with-temp [:model/Card {card-id :id} {:collection_id (personal-collection-id :rasta)}]
          (let [{id :id} (mt/user-http-request :crowberto :post 200 "notification"
                                               (alert-body card-id [(user-recipient :rasta) (admin-group-recipient)]))
                by-id    #(mt/user-http-request % :get 200 (str "notification/" id))
                in-list  #(some (fn [n] (when (= id (:id n)) n)) (mt/user-http-request % :get 200 "notification"))]
            (testing "control: an admin sees the members"
              (is (contains? (member-emails (by-id :crowberto)) "crowberto@metabase.com"))
              (is (contains? (member-emails (in-list :crowberto)) "crowberto@metabase.com")))
            (doseq [[path read] [["GET /api/notification/:id" by-id] ["GET /api/notification" in-list]]]
              (testing path
                (let [alert (read :rasta)]
                  (testing "premise: the non-admin reads the alert and its group recipient"
                    (is (= [(:id (perms/admin-group))] (map :permissions_group_id (group-recipients alert)))))
                  (testing "the non-admin sees no member of the group"
                    (is (= #{} (member-emails alert)))))))))))))

(ns metabase-enterprise.advanced-permissions.api.proof-user-visibility-test
  "The setting `user-visibility` at `:none` or `:group` hides other users from a user who is not an admin in the recipient
  picker (`GET /api/user/recipients`). These tests ask the same of the answers about an alert or a dashboard subscription:
  no name and no email of a user whom the picker hides. Whether the setting is meant to cover these answers is a question
  about the product, so a failure here shows only that it does not cover them."
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.permissions.core :as perms]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :test-users-personal-collections :notifications))

(def ^:private lucky-markers
  "Strings that identify Lucky in an API answer: the email and the last name."
  #{"lucky@metabase.com" "Pigeon"})

(defn- lucky-shown
  "The markers of Lucky that `answer` holds; `#{}` when it shows nothing of Lucky."
  [answer]
  (let [s (pr-str answer)]
    (into #{} (filter #(str/includes? s %)) lucky-markers)))

(defn- groups-except-all-users
  [user]
  (disj (t2/select-fn-set :group_id :model/PermissionsGroupMembership :user_id (mt/user->id user))
        (:id (perms/all-users-group))))

(defn- do-with-visibility!
  "Run `thunk` with the premium feature on and `user-visibility` at `value`. For `\"group\"`, Rasta is also put in
  a group of their own, so that the setting has a group to narrow to and Rasta shares no group with Lucky but All
  Users."
  [value thunk]
  (mt/with-premium-features #{:email-restrict-recipients}
    (mt/with-temporary-setting-values [user-visibility value]
      (if (= "group" value)
        (mt/with-temp [:model/PermissionsGroup           {group-id :id} {}
                       :model/PermissionsGroupMembership _              {:group_id group-id
                                                                         :user_id  (mt/user->id :rasta)}]
          (thunk))
        (thunk)))))

(defmacro ^:private with-visibility
  [value & body]
  `(do-with-visibility! ~value (fn [] ~@body)))

(defn- check-premises!
  "Premises shared by every case: the setting holds `value`, Rasta and Lucky share no group but All Users, and
  `GET /api/user/recipients` as Rasta hides Lucky (for `:none`, it shows only Rasta)."
  [value]
  (testing "premise: the setting holds the value"
    (is (= (keyword value) (keyword (mt/user-http-request :crowberto :get 200 "setting/user-visibility")))))
  (testing "premise: Rasta and Lucky share no group but All Users"
    (is (= #{} (set/intersection (groups-except-all-users :rasta) (groups-except-all-users :lucky)))))
  (let [ids (set (map :id (:data (mt/user-http-request :rasta :get 200 "user/recipients"))))]
    (testing "control: GET /api/user/recipients as Rasta does not show Lucky"
      (is (not (contains? ids (mt/user->id :lucky)))))
    (when (= "none" value)
      (testing "control: GET /api/user/recipients as Rasta shows only Rasta"
        (is (= #{(mt/user->id :rasta)} ids))))))

;;; ------------------------------------------------------ alerts ------------------------------------------------------

(defn- personal-collection-id
  [user]
  (t2/select-one-pk :model/Collection :personal_owner_id (mt/user->id user)))

(defn- alert-body
  [card-id users]
  {:payload_type  "notification/card"
   :active        true
   :payload       {:card_id card-id :send_condition "has_result" :send_once false}
   :subscriptions [{:type "notification-subscription/cron" :cron_schedule "0 0 9 * * ? *"}]
   :handlers      [{:channel_type "channel/email"
                    :recipients   (for [u users] {:type "notification-recipient/user" :user_id (mt/user->id u)})}]})

(defn- recipient-user-ids
  [notification-id]
  (set (t2/select-fn-set :user_id :model/NotificationRecipient
                         {:join  [[:notification_handler :h] [:= :h.id :notification_recipient.notification_handler_id]]
                          :where [:= :h.notification_id notification-id]})))

(defn- check-answers-hide-lucky!
  "Assert that the answers to Rasta about a notification that the request `body` makes, for Rasta and Lucky, show nothing
  of Lucky while `user-visibility` hides Lucky from Rasta."
  [body]
  (let [create! (fn [user] (mt/user-http-request user :post 200 "notification" body))
        read-by-rasta #(mt/user-http-request :rasta :get 200 (str "notification/" %))]
    (testing "control: with user-visibility :all, Rasta's answers show Lucky"
      (with-visibility "all"
        (is (= lucky-markers (lucky-shown (create! :rasta))))
        (is (= lucky-markers (lucky-shown (read-by-rasta (:id (create! :crowberto))))))))
    (doseq [value ["none" "group"]]
      (testing (str "user-visibility " value)
        (with-visibility value
          (check-premises! value)
          (testing "POST /api/notification by Rasta that names Lucky"
            (let [{:keys [status body]} (mt/user-http-request-full-response :rasta :post "notification" body)]
              (testing (str "answered with status " status)
                (is (= #{} (lucky-shown body))))))
          (testing "GET /api/notification/:id by Rasta of one that an admin made for Rasta and Lucky"
            (let [{id :id} (create! :crowberto)]
              (testing "premise: Rasta and Lucky are stored as recipients"
                (is (= #{(mt/user->id :rasta) (mt/user->id :lucky)} (recipient-user-ids id))))
              (is (= #{} (lucky-shown (read-by-rasta id)))))))))))

(deftest alert-recipients-follow-user-visibility-test
  (mt/with-model-cleanup [:model/Notification]
    (mt/with-temp [:model/Card {card-id :id} {:collection_id (personal-collection-id :rasta)}]
      (check-answers-hide-lucky! (alert-body card-id [:rasta :lucky])))))

;;; -------------------------------------------------- subscriptions --------------------------------------------------

(defn- subscription-body
  [dashboard-id card-id users]
  {:payload_type  "notification/dashboard"
   :active        true
   :payload       {:dashboard_id                     dashboard-id
                   :parameters                       []
                   :skip_if_empty                    false
                   :dashboard_subscription_dashcards [{:card_id card-id}]}
   :subscriptions [{:type "notification-subscription/cron" :cron_schedule "0 0 9 * * ? *"}]
   :handlers      [{:channel_type "channel/email"
                    :recipients   (for [u users] {:type "notification-recipient/user" :user_id (mt/user->id u)})}]})

(deftest subscription-recipients-follow-user-visibility-test
  (mt/with-model-cleanup [:model/Notification]
    (mt/with-temp [:model/Card          {card-id :id} {}
                   :model/Dashboard     {dash-id :id} {}
                   :model/DashboardCard _             {:dashboard_id dash-id :card_id card-id}]
      (check-answers-hide-lucky! (subscription-body dash-id card-id [:rasta :lucky])))))

;;; ------------------------------------- GET /api/user/recipients, :group, no group --------------------------------

(deftest group-visibility-without-a-group-hides-other-users-test
  (testing "user-visibility group: GET /api/user/recipients as a user in no group but All Users does not show Lucky"
    (mt/with-premium-features #{:email-restrict-recipients}
      (mt/with-temporary-setting-values [user-visibility "group"]
        (testing "premise: Rasta is in no group but All Users"
          (is (= #{} (groups-except-all-users :rasta))))
        (let [ids (set (map :id (:data (mt/user-http-request :rasta :get 200 "user/recipients"))))]
          (is (not (contains? ids (mt/user->id :lucky)))))))))

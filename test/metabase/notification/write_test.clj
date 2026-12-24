(ns metabase.notification.write-test
  "The checks of [[metabase.notification.write]] and [[metabase.notification.stored]], each with a notification that
  fails it alone."
  (:require
   [clojure.test :refer :all]
   [metabase.channel.settings :as channel.settings]
   [metabase.notification.models :as models.notification]
   [metabase.notification.stored :as notification.stored]
   [metabase.notification.test-util :as notification.tu]
   [metabase.notification.write :as notification.write]
   [metabase.permissions.core :as perms]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.cron :as u.cron]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :test-users-personal-collections :notifications))

(defn- failures
  "The ids of the checks that fail when `thunk` seals a write; an empty set when it seals."
  [thunk]
  (try
    (thunk)
    #{}
    (catch clojure.lang.ExceptionInfo e
      (or (some-> (ex-data e) :failures keys set)
          (throw e)))))

(defn- create-failures [user notification]
  (mt/with-test-user user
    (failures #(notification.write/new-notification notification nil))))

(defn- update-failures [user existing f]
  (mt/with-test-user user
    (let [notification (f existing)]
      (failures #(notification.write/notification-update notification existing (:handlers notification) nil)))))

(defn- user-recipient [user]
  {:type :notification-recipient/user :user_id (if (keyword? user) (mt/user->id user) user)})

(defn- raw-recipient [value]
  {:type :notification-recipient/raw-value :details {:value value}})

(defn- group-recipient []
  {:type :notification-recipient/group :permissions_group_id (:id (perms/all-users-group))})

(defn- email-handler [& recipients]
  {:channel_type :channel/email :recipients (vec recipients)})

(defn- slack-handler [& recipients]
  {:channel_type :channel/slack :recipients (vec recipients)})

(defn- cron [schedule]
  {:type :notification-subscription/cron :cron_schedule schedule})

(defn- alert [card-id]
  {:payload_type  :notification/card
   :payload       {:card_id card-id :send_condition :has_result}
   :subscriptions [(cron "0 0 8 * * ? *")]
   :handlers      [(email-handler (user-recipient :rasta))]})

(defn- subscription [dashboard-id card-id]
  {:payload_type  :notification/dashboard
   :payload       {:dashboard_id                     dashboard-id
                   :dashboard_subscription_dashcards [{:card_id card-id}]}
   :subscriptions [(cron "0 0 8 * * ? *")]
   :handlers      [(email-handler (user-recipient :rasta))]})

(deftest checks-of-alerts-and-subscriptions-test
  (mt/with-temp [:model/Card      {card-id :id} {}
                 :model/Card      {private-card-id :id} {:collection_id (t2/select-one-pk :model/Collection :personal_owner_id
                                                                                          (mt/user->id :crowberto))}
                 :model/Dashboard {dashboard-id :id} {}
                 :model/User      {inactive-id :id} {:is_active false}
                 :model/Channel   {webhook-id :id} notification.tu/default-can-connect-channel]
    (mt/with-dynamic-fn-redefs [channel.settings/slack-configured? (constantly false)]
      (doseq [[kind notification] {"alert"        (alert card-id)
                                   "subscription" (subscription dashboard-id card-id)}]
        (testing kind
          (testing "control: the notification itself seals"
            (is (= #{} (create-failures :rasta notification))))
          (doseq [[expected f]
                  [[::notification.write/no-internal-id
                    #(assoc % :internal_id "mine")]
                   [::notification.write/recipients-active
                    #(assoc % :handlers [(email-handler (user-recipient inactive-id))])]
                   [::notification.write/recipients-visible
                    #(assoc % :handlers [(email-handler (user-recipient Integer/MAX_VALUE))])]
                   [::notification.write/recipients-fit-channel-type
                    #(assoc % :handlers [(email-handler (raw-recipient "no address"))])]
                   [::notification.write/handlers-have-recipients
                    #(assoc % :handlers [(email-handler)])]
                   [::notification.write/slack-configured
                    #(assoc % :handlers [(slack-handler (raw-recipient "#general"))])]
                   [::notification.write/channels-writable
                    #(assoc-in % [:handlers 0 :channel_id] webhook-id)]
                   [::notification.stored/type-columns
                    #(assoc % :handlers [(email-handler {:type :notification-recipient/user})])]
                   [::notification.stored/content-has-no-event-schedule
                    #(assoc % :subscriptions [{:type       :notification-subscription/system-event
                                               :event_name :event/user-joined}])]]]
            (testing (name expected)
              (is (contains? (create-failures :rasta (f notification)) expected))))))
      (testing "alert"
        (doseq [[expected user f]
                [[::notification.stored/type-columns :rasta     #(assoc % :subscriptions [(cron "nonsense")])]
                 [::u.cron/cron-fires                :rasta     #(assoc % :subscriptions [(cron "0 0 0 1 1 ? 2001")])]
                 [::u.cron/cron-at-most-once-a-minute :rasta    #(assoc % :subscriptions [(cron "* * * * * ? *")])]
                 [::notification.write/may-write     :rasta     #(assoc-in % [:payload :card_id] private-card-id)]
                 [::notification.write/payload-on-file :rasta   #(assoc-in % [:payload :card_id] Integer/MAX_VALUE)]
                 [::notification.write/goal-line     :rasta     #(assoc-in % [:payload :send_condition] :goal_above)]
                 [::notification.write/groups-admin-only :rasta #(assoc % :handlers [(email-handler (group-recipient))])]
                 [::notification.write/no-internal-templates
                  :crowberto
                  #(assoc-in % [:handlers 0 :template] {:name         "T"
                                                        :channel_type :channel/email
                                                        :details      {:type :email/handlebars-resource
                                                                       :subject "S" :path "new_user_invite"}})]
                 [::notification.write/own-templates-only :crowberto #(assoc-in % [:handlers 0 :template_id] 1)]
                 [::notification.write/template-matches-channel-type
                  :crowberto
                  #(assoc-in % [:handlers 0 :template] {:name "T" :channel_type :channel/slack})]
                 [::notification.write/templates-writable
                  :rasta
                  #(assoc-in % [:handlers 0 :template] {:name "T" :channel_type :channel/email})]]]
          (testing (name expected)
            (is (= #{expected} (create-failures user (f (alert card-id))))))))
      (testing "subscription"
        (doseq [[expected user f]
                [[::notification.stored/dashboard-schedule       :rasta     #(assoc % :subscriptions [])]
                 [::notification.stored/dashboard-schedule       :rasta     #(update % :subscriptions (partial mapcat (fn [s] [s s])))]
                 [::notification.stored/dashboard-schedule       :rasta     #(assoc % :subscriptions [(cron "0 30 8 * * ? *")])]
                 [::notification.stored/dashboard-without-webhook :crowberto #(assoc % :handlers [{:channel_type :channel/http
                                                                                                   :channel_id   webhook-id}])]
                 [::notification.stored/dashboard-without-groups :crowberto #(assoc % :handlers [(email-handler (group-recipient))])]
                 [::notification.stored/dashboard-without-templates
                  :crowberto
                  #(assoc-in % [:handlers 0 :template] {:name "T" :channel_type :channel/email})]
                 [::notification.write/payload-on-file           :rasta     #(assoc-in % [:payload :dashboard_id] Integer/MAX_VALUE)]
                 [::notification.write/dashcards-permitted       :rasta     #(assoc-in % [:payload :dashboard_subscription_dashcards]
                                                                                       [{:card_id private-card-id}])]
                 [::notification.write/dashcards-on-file         :crowberto #(assoc-in % [:payload :dashboard_subscription_dashcards]
                                                                                       [{:card_id Integer/MAX_VALUE}])]]]
          (testing (name expected)
            (is (= #{expected} (create-failures user (f (subscription dashboard-id card-id)))))))))))

(deftest filter-values-test
  (mt/with-temp [:model/Card      {card-id :id} {}
                 :model/Dashboard {dashboard-id :id} {:parameters [{:id "p1" :name "P" :slug "p" :type :category}]}]
    (let [with-value (fn [id] (assoc-in (subscription dashboard-id card-id) [:payload :parameters]
                                        [{:id id :name "P" :slug "p" :type :category :value ["a"]}]))]
      (mt/with-premium-features #{}
        (is (= #{::notification.write/parameters-available} (create-failures :rasta (with-value "p1")))))
      (mt/with-premium-features #{:dashboard-subscription-filters}
        (is (= #{} (create-failures :rasta (with-value "p1"))))
        (is (= #{::notification.write/parameters-known} (create-failures :rasta (with-value "other"))))))))

(deftest update-judges-what-it-changes-test
  (testing "what a notification already holds does not stop an update of the rest"
    (mt/with-temp [:model/User {inactive-id :id} {:is_active false}]
      (notification.tu/with-card-notification
        [existing {:notification      {:creator_id (mt/user->id :rasta)}
                   :notification-card {:send_condition :goal_above}
                   :subscriptions     [(cron "* * * * * ? *")]
                   :handlers          [(email-handler (user-recipient inactive-id) (raw-recipient "no address"))]}]
        (is (= #{} (update-failures :crowberto existing #(assoc % :active false))))
        (testing "control: the same values are refused when the update adds them"
          (doseq [[expected f]
                  [[::notification.write/goal-line                  #(assoc-in % [:payload :send_condition] :goal_below)]
                   [::u.cron/cron-at-most-once-a-minute             #(update % :subscriptions conj (cron "* * 1 * * ? *"))]
                   [::notification.write/recipients-fit-channel-type #(update-in % [:handlers 0 :recipients] conj (raw-recipient "other"))]
                   [::notification.write/payload-type-unchanged     #(-> % (assoc :payload_type :notification/testing) (dissoc :payload))]]]
            (testing (name expected)
              (is (contains? (update-failures :crowberto existing f) expected)))))
        (testing "only an admin changes the creator, to an active user who can read the question"
          (is (contains? (update-failures :rasta existing #(assoc % :creator_id (mt/user->id :lucky)))
                         ::notification.write/creator-change-allowed))
          (is (= #{::notification.write/creator-active}
                 (update-failures :crowberto existing #(assoc % :creator_id inactive-id))))
          (is (= #{} (update-failures :crowberto existing #(assoc % :creator_id (mt/user->id :lucky))))))))))

(deftest update-keeps-the-status-another-user-set-test
  (testing "an update that does not change `:active` or the creator leaves what another user has set since the read"
    (notification.tu/with-card-notification
      [existing {:handlers [(email-handler (user-recipient :rasta))]}]
      (notification.tu/set-active! false [(:id existing)])
      (mt/with-test-user :crowberto
        (models.notification/update-notification!
         (notification.write/notification-update (assoc existing :subscriptions [(cron "0 0 9 * * ? *")]) existing nil nil)))
      (is (false? (t2/select-one-fn :active :model/Notification :id (:id existing))))
      (is (= ["0 0 9 * * ? *"]
             (t2/select-fn-vec :cron_schedule :model/NotificationSubscription :notification_id (:id existing)))))))

(deftest write-functions-refuse-an-unsealed-value-test
  (testing "a write function takes only a sealed value, whose own rows are the only ones it may write"
    (mt/with-temp [:model/Card {card-id :id} {}]
      (is (thrown? Exception (models.notification/create-notifications! [(alert card-id)])))
      (is (not (t2/exists? :model/NotificationCard :card_id card-id))))))

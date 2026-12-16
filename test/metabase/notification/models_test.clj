(ns metabase.notification.models-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.notification.models-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.channel.rest.api.channel-test :as api.channel-test]
   [metabase.config.core :as config]
   [metabase.events.core :as events]
   [metabase.events.test-util :as events.tu]
   [metabase.notification.models :as models.notification]
   [metabase.notification.stored :as notification.stored]
   [metabase.notification.task.send :as task.notification]
   [metabase.notification.test-util :as notification.tu]
   [metabase.notification.write :as notification.write]
   [metabase.queries.models.card :as queries.card]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.task.core :as task]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.malli :as mu]
   [recognitum.core :as rec]
   [toucan2.core :as t2])
  (:import
   (metabase.notification.write CreatorChanges)))

(def ^:private per-part-update-growth
  "The statements the update of a Notification adds for the 4 handlers between 2 and 6 when each handler gets its own
  template id: the before-update SELECT and UPDATE of a template and of its handler, 4 for each."
  16)

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :web-server))

(def default-system-event-notification
  {:payload_type :notification/system-event
   :active       true})

(def default-user-invited-subscription
  {:type       :notification-subscription/system-event
   :event_name :event/user-invited})

(def default-card-created-subscription
  {:type       :notification-subscription/system-event
   :event_name :event/card-create})

(defn- refusal
  "The message with which [[notification.stored/seal-stored-notification]] refuses `notification`; nil when it
  seals."
  [notification]
  (try
    (notification.stored/seal-stored-notification notification)
    nil
    (catch clojure.lang.ExceptionInfo e
      (ex-message e))))

(defn- system-event-notification
  "A system event notification with `subscriptions` and `handlers`."
  [subscriptions handlers]
  (assoc default-system-event-notification :subscriptions subscriptions :handlers handlers))

;; ------------------------------------------------------------------------------------------------;;
;;                                      Life cycle test                                            ;;
;; ------------------------------------------------------------------------------------------------;;

(defn- own-refusal
  "The status code and message of the `ExceptionInfo` that `thunk` throws with no schema enforced on an argument, as in
  production, or `:no-throw`: what the function itself refuses."
  [thunk]
  (mu/disable-enforcement
    (try (thunk) :no-throw
         (catch clojure.lang.ExceptionInfo e
           [(:status-code (ex-data e)) (ex-message e)]))))

(deftest write-functions-take-sealed-values-test
  (mt/with-model-cleanup [:model/Notification]
    (mt/with-temp [:model/Card {card-id :id} {}]
      (mt/with-current-user (mt/user->id :crowberto)
        (let [actor        (models.notification/current-viewer)
              body         {:payload_type  :notification/card
                            :active        true
                            :creator_id    (mt/user->id :crowberto)
                            :payload       {:card_id card-id :send_condition :has_result}
                            :subscriptions []
                            :handlers      [{:channel_type :channel/email
                                             :recipients   [{:type    :notification-recipient/user
                                                             :user_id (mt/user->id :crowberto)}]}]}
              create-draft (notification.write/write-draft actor body nil)
              create       (notification.write/seal! create-draft)
              existing     (models.notification/hydrate-notification (first (notification.tu/create-notifications! [body])))
              update       (notification.write/seal! (notification.write/write-draft actor (assoc existing :active false) existing))
              status       (notification.write/status-changes [{:id (:id existing) :active true}])
              creator      (notification.write/creator-changes actor [existing] (mt/user->id :rasta))
              handler-id   (:id (first (:handlers existing)))
              restore      (notification.write/recipient-restore "a@example.com" handler-id)
              a-write      "metabase.notification.write.NotificationWrite"
              system       "metabase.notification.write.SystemNotification"
              changes      "metabase.notification.write.CreatorChanges or metabase.notification.write.NotificationStatusChanges"
              rows         #(mapv t2/count [:model/Notification :model/NotificationHandler :model/NotificationRecipient])
              before       (rows)]
          (testing "The write functions refuse with a 500 a plain map, a draft, and a sealed value of another type"
            (doseq [[function type-names other]
                    [[#(models.notification/create-notifications! [%]) (str a-write " or " system) status]
                     [models.notification/update-notification! a-write status]
                     [models.notification/update-notifications! changes update]
                     [models.notification/restore-notification-recipient! "metabase.notification.write.RecipientRestore" status]]]
              (testing type-names
                (is (= [500 (str "Expected a sealed " type-names ", not a clojure.lang.PersistentArrayMap")]
                       (own-refusal #(function {}))))
                (is (= [500 (str "Expected a sealed " type-names ", not a draft: seal it with rec/seal")]
                       (own-refusal #(function create-draft))))
                (is (= [500 (str "Expected a sealed " type-names ", not a " (.getName (class other)))]
                       (own-refusal #(function other))))))
            (testing "a stored notification alone is not a write"
              (is (= [500 (str "Expected a sealed " a-write " or " system ", not a metabase.notification.stored.StoredNotification")]
                     (own-refusal #(models.notification/create-notifications! [(notification.write/stored create)])))))
            (testing "a write of an existing notification does not create, and a write of a new one does not update"
              (is (= [500 "Expected a write of a new notification, not of an existing one"]
                     (own-refusal #(models.notification/create-notifications! [update]))))
              (is (= [500 "Expected a write of an existing notification, not of a new one"]
                     (own-refusal #(models.notification/update-notification! create)))))
            (is (= before (rows))))
          (testing "control: each function writes the sealed value of its type"
            (is (=? [{:id pos-int?}] (models.notification/create-notifications! [create])))
            (is (nil? (models.notification/update-notification! update)))
            (is (false? (t2/select-one-fn :active :model/Notification :id (:id existing))))
            (is (nil? (models.notification/update-notifications! status)))
            (is (true? (t2/select-one-fn :active :model/Notification :id (:id existing))))
            (is (nil? (models.notification/update-notifications! creator)))
            (is (= (mt/user->id :rasta) (t2/select-one-fn :creator_id :model/Notification :id (:id existing))))
            (is (nil? (models.notification/restore-notification-recipient! restore)))
            (is (t2/exists? :model/NotificationRecipient :notification_handler_id handler-id
                            :type :notification-recipient/raw-value))))))))

(deftest creator-changes-hold-sealed-changes-test
  (mt/with-temp [:model/Notification {noti-id :id} {:payload_type :notification/card
                                                    :payload_id   1337
                                                    :creator_id   (mt/user->id :crowberto)}]
    (let [change (mt/with-current-user (mt/user->id :crowberto)
                   (notification.write/seal! (notification.write/creator-change-draft (models.notification/current-viewer)
                                                                                      {:id noti-id :payload {:card_id nil}}
                                                                                      (mt/user->id :rasta))))]
      (testing "a plain map among the creator changes fails the batch's check"
        (is (thrown-with-msg? Exception #"failed 1 check"
                              (rec/seal (assoc (rec/draft CreatorChanges) ::notification.write/changes [(into {} change)]))))
        (is (= (mt/user->id :crowberto) (t2/select-one-fn :creator_id :model/Notification :id noti-id))))
      (testing "control: the creator of a creator change is written"
        (models.notification/update-notifications!
         (rec/seal (assoc (rec/draft CreatorChanges) ::notification.write/changes [change])))
        (is (= (mt/user->id :rasta) (t2/select-one-fn :creator_id :model/Notification :id noti-id)))))))

(deftest notification-type-test
  (mt/with-model-cleanup [:model/Notification]
    (testing "success if :payload_type is supported"
      (is (some? (t2/select-one
                  :model/Notification
                  :id (:id (notification.tu/create-notification! {:payload_type :notification/system-event} [] []))))))
    (testing "failed if payload_type is invalid"
      (is (re-find #"Invalid notification: payload_type"
                   (str (refusal {:payload_type :notification/not-existed})))))))

(deftest delete-notification-clean-up-payload-test
  (testing "cleanup :model/NotificationCard on delete"
    (notification.tu/with-card-notification [notification {}]
      (let [notification-card-id (-> notification :payload :id)]
        (testing "sanity check"
          (is (t2/exists? :model/NotificationCard :id notification-card-id)))
        (testing "delete notification will delete notification card"
          (models.notification/delete-notifications! [(:id notification)])
          (is (not (t2/exists? :model/NotificationCard :id notification-card-id))))))))

(deftest delete-card-cleans-up-notifications-test
  (testing "deleting a card should remove all associated notifications, both active and inactive"
    (notification.tu/with-notification-cleanup!
      (mt/with-temp [:model/Card {card-id :id} {:name          "alert cleanup test card"
                                                :dataset_query (mt/mbql-query products {:aggregation [[:count]]})}]
        (let [active-notification   (notification.tu/create-notification!
                                     {:payload_type :notification/card
                                      :payload      {:card_id card-id}
                                      :creator_id   (mt/user->id :crowberto)}
                                     []
                                     [])
              inactive-notification (notification.tu/create-notification!
                                     {:payload_type :notification/card
                                      :payload      {:card_id card-id}
                                      :active       false
                                      :creator_id   (mt/user->id :crowberto)}
                                     []
                                     [])]
          (testing "sanity: both notifications and notification cards exist"
            (is (t2/exists? :model/Notification :id (:id active-notification)))
            (is (t2/exists? :model/Notification :id (:id inactive-notification)))
            (is (= 2 (t2/count :model/NotificationCard :card_id card-id))))
          (queries.card/delete-cards! [card-id])
          (testing "both notifications should be removed when the card is deleted"
            (is (not (t2/exists? :model/Notification :id (:id active-notification))))
            (is (not (t2/exists? :model/Notification :id (:id inactive-notification)))))
          (testing "notification card payloads should also be removed"
            (is (not (t2/exists? :model/NotificationCard :card_id card-id)))))))))

(deftest notification-subscription-type-test
  (mt/with-model-cleanup [:model/Notification]
    (testing "success path"
      (let [noti (notification.tu/create-notification! default-system-event-notification
                                                       [{:type       :notification-subscription/system-event
                                                         :event_name :event/card-create}]
                                                       [])]
        (is (some? (t2/select-one :model/NotificationSubscription :notification_id (:id noti))))))
    (testing "fail if type is system event but event-name is nil"
      (is (re-find #"not valid for its type"
                   (str (refusal (system-event-notification [{:type :notification-subscription/system-event}] []))))))
    (testing "fail if type is cron but cron_schedule is nil"
      (is (re-find #"not valid for its type"
                   (str (refusal (system-event-notification [{:type :notification-subscription/cron}] []))))))
    (testing "fail if type is system event but has cron_schedule"
      (is (re-find #"not valid for its type"
                   (str (refusal (system-event-notification [{:type          :notification-subscription/system-event
                                                              :event_name    :event/card-create
                                                              :cron_schedule "0 * * * * ? *"}]
                                                            []))))))))

(deftest notification-subscription-event-name-test
  (mt/with-model-cleanup [:model/Notification]
    (testing "success path"
      ;; we derive other keywords into this hierarchy
      ;; like ::api-events, :metabase.audit-app.events.audit-log/remote-sync-event, etc. This was non-deterministic
      ;; for a long time
      (let [random-event (first (filter (comp #{"event"} namespace)
                                        (events/descendants :metabase/event)))
            noti         (notification.tu/create-notification! default-system-event-notification
                                                               [{:type       :notification-subscription/system-event
                                                                 :event_name random-event}]
                                                               [])]
        (is (some? (t2/select-one :model/NotificationSubscription :notification_id (:id noti))))))
    (testing "failed if type is invalid"
      (is (thrown-with-msg? Exception #"Must be a namespaced keyword under :event, got: :user-join"
                            (notification.tu/create-notification! default-system-event-notification
                                                                  [{:type       :notification-subscription/system-event
                                                                    :event_name :user-join}]
                                                                  []))))))

(deftest create-notification!+hydration-keys-test
  (mt/with-model-cleanup [:model/Notification]
    (mt/with-temp [:model/Channel         chn-1        (assoc api.channel-test/default-test-channel :name "Channel 1")
                   :model/Channel         chn-2        (assoc api.channel-test/default-test-channel :name "Channel 2")
                   :model/ChannelTemplate tmpl         {:channel_type (:type chn-1)
                                                        :name         "My Template"}
                   :model/PermissionsGroup group       {:name "Rasta and Lucky"}
                   :model/PermissionsGroupMembership _ {:group_id (:id group)
                                                        :user_id  (mt/user->id :rasta)}
                   :model/PermissionsGroupMembership _ {:group_id (:id group)
                                                        :user_id (mt/user->id :lucky)}]
      (testing "create a notification with 2 subscriptions with 2 handlers that has 2 recipients"
        (let [noti (notification.tu/create-notification!
                    default-system-event-notification
                    [default-user-invited-subscription
                     default-card-created-subscription]
                    [{:channel_type (:type chn-1)
                      :channel_id   (:id chn-1)
                      :template_id  (:id tmpl)
                      :recipients   [{:type     :notification-recipient/user
                                      :user_id  (mt/user->id :rasta)}
                                     {:type                 :notification-recipient/group
                                      :permissions_group_id (:id group)}]}
                     {:channel_type (:type chn-1)
                      :channel_id   (:id chn-2)
                      :recipients   [{:type     :notification-recipient/user
                                      :user_id  (mt/user->id :crowberto)}]}])]
          (testing "hydrate subscriptions"
            (is (=? [default-user-invited-subscription
                     default-card-created-subscription]
                    (:subscriptions (t2/hydrate noti :subscriptions)))))
          (testing "hydrate handlers"
            (is (=? [{:channel_type (:type chn-1)
                      :channel_id   (:id chn-1)
                      :template_id  (:id tmpl)}
                     {:channel_type (:type chn-2)
                      :channel_id   (:id chn-2)
                      :template_id  nil}]
                    (:handlers (t2/hydrate noti :handlers)))))
          (let [noti-handler (t2/select-one :model/NotificationHandler :channel_id (:id chn-1) :template_id (:id tmpl))]
            (testing "hydrate template + channel"
              (is (=? {:channel_type (:type chn-1)
                       :channel_id   (:id chn-1)
                       :channel      {:id (:id chn-1)
                                      :name "Channel 1"}
                       :template_id  (:id tmpl)
                       :template     {:id (:id tmpl)
                                      :name "My Template"}}
                      (t2/hydrate noti-handler :template :channel))))
            (testing "hydrate recipients will also hydrate users and members of groups"
              (is (=? [{:type     :notification-recipient/user
                        :user_id  (mt/user->id :rasta)
                        :user     {:id    (mt/user->id :rasta)
                                   :email "rasta@metabase.com"}}
                       {:type                 :notification-recipient/group
                        :permissions_group_id (:id group)
                        :permissions_group    {:name "Rasta and Lucky"
                                               :members [{:id    (mt/user->id :lucky)
                                                          :email "lucky@metabase.com"}
                                                         {:id    (mt/user->id :rasta)
                                                          :email "rasta@metabase.com"}]}}]
                      (:recipients (t2/hydrate noti-handler [:recipients :recipients-detail])))))))))))

(deftest delete-template-set-null-on-existing-handlers-test
  (testing "if a channel template is deleted, then set null on existing notification_handler"
    (mt/with-model-cleanup [:model/Notification]
      (mt/with-temp [:model/Channel         chn-1   (assoc api.channel-test/default-test-channel :name "Channel 1")
                     :model/ChannelTemplate tmpl-1 {:channel_type (:type chn-1)}]
        (let [noti (notification.tu/create-notification!
                    default-system-event-notification
                    [default-user-invited-subscription]
                    [{:channel_type (:type chn-1)
                      :channel_id   (:id chn-1)
                      :template_id  (:id tmpl-1)
                      :recipients   [{:type     :notification-recipient/user
                                      :user_id  (mt/user->id :rasta)}]}])]
          (t2/delete! :model/ChannelTemplate :id (:id tmpl-1))
          (is (=? {:template_id nil} (t2/select-one :model/NotificationHandler :notification_id (:id noti)))))))))

(deftest cross-check-channel-type-and-template-type-test
  (testing "can't create a handler with a template that has different channel type"
    (mt/with-temp [:model/Channel         chn-1  {:type    :channel/slack
                                                  :details {:channel "#general"}}
                   :model/ChannelTemplate tmpl-1 notification.tu/channel-template-email-with-handlebars-body]
      (is (= "The template is for a different channel than the destination."
             (refusal (system-event-notification [] [{:channel_type :channel/slack
                                                      :channel_id   (:id chn-1)
                                                      :template_id  (:id tmpl-1)}]))))))
  (testing "can't update a handler with a template that has different channel type"
    (mt/with-temp [:model/ChannelTemplate     slack-tmpl {:channel_type :channel/slack}
                   :model/ChannelTemplate     email-tmpl notification.tu/channel-template-email-with-handlebars-body
                   :model/Notification        noti       {}
                   :model/NotificationHandler handler    {:channel_type    :channel/slack
                                                          :notification_id (:id noti)
                                                          :template_id     (:id slack-tmpl)}]
      (let [update-to (fn [template-id]
                        (refusal (assoc (system-event-notification [] [{:id           (:id handler)
                                                                        :channel_type :channel/slack
                                                                        :template_id  template-id}])
                                        :id (:id noti))))]
        (testing "control: the handler's own template"
          (is (nil? (update-to (:id slack-tmpl)))))
        (is (= "The template is for a different channel than the destination."
               (update-to (:id email-tmpl))))))))

(deftest notification-recipient-types-test
  (mt/with-model-cleanup [:model/Notification]
    (let [insert! (fn [info]
                    (notification.tu/create-notification! default-system-event-notification
                                                          []
                                                          [{:channel_type :channel/email
                                                            :recipients   [info]}]))
          refused (fn [info]
                    (str (refusal (system-event-notification [] [{:channel_type :channel/email
                                                                  :recipients   [info]}]))))]
      (testing "notifciation-recipient/user"
        (testing "success with user_id"
          (is (some? (insert! {:type :notification-recipient/user
                               :user_id (mt/user->id :rasta)}))))
        (testing "fail without user_id"
          (is (re-find #"not valid for its type"
                       (refused {:type :notification-recipient/user}))))
        (testing "fail if has group_id"
          (is (re-find #"not valid for its type"
                       (refused {:type                 :notification-recipient/user
                                 :user_id              (mt/user->id :rasta)
                                 :permissions_group_id 1}))))
        (testing "fail if has details"
          (is (re-find #"not valid for its type"
                       (refused {:type    :notification-recipient/user
                                 :user_id (mt/user->id :rasta)
                                 :details {:something :new}})))))
      (testing "notifciation-recipient/group"
        (testing "success with group_id"
          (is (some? (insert! {:type                 :notification-recipient/group
                               :permissions_group_id (t2/select-one-pk :model/PermissionsGroup)}))))
        (testing "fail without group_id"
          (is (re-find #"not valid for its type"
                       (refused {:type :notification-recipient/group}))))
        (testing "fail if has user_id"
          (is (re-find #"not valid for its type"
                       (refused {:type                 :notification-recipient/group
                                 :permissions_group_id (t2/select-one-pk :model/PermissionsGroup)
                                 :user_id              1}))))
        (testing "fail if has details"
          (is (re-find #"not valid for its type"
                       (refused {:type                 :notification-recipient/group
                                 :permissions_group_id (t2/select-one-pk :model/PermissionsGroup)
                                 :details              {:something :new}})))))
      (testing "notifciation-recipient/raw-value"
        (testing "success with value"
          (is (some? (insert! {:type    :notification-recipient/raw-value
                               :details {:value "ngoc@metabase.com"}}))))
        (testing "fail if details does not match schema"
          (is (re-find #"not valid for its type"
                       (refused {:type    :notification-recipient/raw-value
                                 :details {:value "ngoc@metabase.com"
                                           :extra true}}))))
        (testing "fail without value"
          (is (re-find #"not valid for its type"
                       (refused {:type :notification-recipient/raw-value}))))
        (testing "if has user_id"
          (is (re-find #"not valid for its type"
                       (refused {:type    :notification-recipient/raw-value
                                 :user_id 1
                                 :details {:value "ngoc@metabase.com"}}))))
        (testing "if has permissions_group_id"
          (is (re-find #"not valid for its type"
                       (refused {:type                 :notification-recipient/raw-value
                                 :permissions_group_id 1
                                 :details              {:value "ngoc@metabase.com"}}))))))))

(defn- set-active!
  "Set `:active` of the Notifications of `updates`, each an `:id` and its new `:active`."
  [updates]
  (models.notification/update-notifications! (notification.write/status-changes updates)))

(defn- set-subscriptions!
  "Replace the subscriptions of the notification `noti-id` with `subscriptions` through its update."
  [noti-id subscriptions]
  (let [existing (models.notification/hydrate-notification (t2/select-one :model/Notification :id noti-id))]
    (notification.tu/update-notification! noti-id (assoc existing :subscriptions subscriptions))))

(defn- create-cron-subscription!
  "Add a cron subscription to the notification `noti-id` through its update and return its id."
  [noti-id cron-schedule]
  (let [existing (models.notification/hydrate-notification (t2/select-one :model/Notification :id noti-id))
        known    (into #{} (map :id) (:subscriptions existing))]
    (set-subscriptions! noti-id (conj (vec (:subscriptions existing))
                                      {:type          :notification-subscription/cron
                                       :cron_schedule cron-schedule}))
    (first (remove known (t2/select-pks-vec :model/NotificationSubscription :notification_id noti-id)))))

(deftest update-subscription-trigger-test
  (mt/with-temp-scheduler!
    (task/init! ::task.notification/SendNotifications)
    (mt/with-temp [:model/Notification {noti-id :id}]
      (testing "a trigger is created when create a notification subscription"
        (let [sub-id (create-cron-subscription! noti-id "0 * * * * ? *")]
          (is (= [(notification.tu/subscription->trigger-info
                   sub-id
                   "0 * * * * ? *")]
                 (notification.tu/send-notification-triggers sub-id)))
          (testing "update trigger when cron schedule is changed"
            (set-subscriptions! noti-id [{:id sub-id :type :notification-subscription/cron :cron_schedule "1 * * * * ? *"}])
            (is (= [(notification.tu/subscription->trigger-info
                     sub-id
                     "1 * * * * ? *")]
                   (notification.tu/send-notification-triggers sub-id))))
          (testing "delete the trigger when type changes"
            (set-subscriptions! noti-id [{:id            sub-id
                                          :type          :notification-subscription/system-event
                                          :cron_schedule nil
                                          :event_name    :event/card-create}])
            (is (empty? (notification.tu/send-notification-triggers sub-id))))))
      (testing "delete the trigger when delete subscription"
        (let [sub-id (create-cron-subscription! noti-id "0 * * * * ? *")]
          (is (not-empty (notification.tu/send-notification-triggers sub-id)))
          (set-subscriptions! noti-id [])
          (is (empty? (notification.tu/send-notification-triggers sub-id)))))
      (testing "delete notification will delete all subscription triggers"
        (let [sub-id (create-cron-subscription! noti-id "0 * * * * ? *")]
          (is (not-empty (notification.tu/send-notification-triggers sub-id)))
          (models.notification/delete-notifications! [noti-id])
          (is (empty? (notification.tu/send-notification-triggers sub-id))))))))

(deftest subscription-trigger-timezone-is-report-timezone-test
  (mt/with-temporary-setting-values [report-timezone "Asia/Ho_Chi_Minh"]
    (mt/with-temp-scheduler!
      (task/init! ::task.notification/SendNotifications)
      (mt/with-temp [:model/Notification {noti-id :id}]
        (testing "trigger timezone is report timezone"
          (let [sub-id (create-cron-subscription! noti-id "0 * * * * ? *")]
            (is (= [(notification.tu/subscription->trigger-info
                     sub-id
                     "0 * * * * ? *"
                     "Asia/Ho_Chi_Minh")]
                   (notification.tu/send-notification-triggers sub-id)))))))))

(deftest archive-notification-triggers-test
  (mt/with-temp-scheduler!
    (task/init! ::task.notification/SendNotifications)
    (notification.tu/with-temp-notification
      [{id :id} {:notification  {:active true :payload_type :notification/testing}
                 :subscriptions [{:type          :notification-subscription/cron
                                  :cron_schedule "0 * * * * ? *"}
                                 {:type          :notification-subscription/cron
                                  :cron_schedule "1 * * * * ? *"}]}]
      (testing "sanity check that it has a trigger to begin with"
        (is (= 2 (count (notification.tu/notification-triggers id)))))
      (testing "disabled notification should remove triggers"
        (set-active! [{:id id :active false}])
        (is (empty? (notification.tu/notification-triggers id))))
      (testing "activate notification should restore triggers"
        (set-active! [{:id id :active true}])
        (is (= 2 (count (notification.tu/notification-triggers id))))))))

(deftest v-alerts-schedule-type-test
  (mt/when-ee-evailable
   (testing "schedule types"
     (doseq [[schedule-type cron-schedule ui-display-type]
             [["by the minute" "0 * * * * ? *"    :cron/builder] ;; every minute
              ["by the minute" "0 0/10 * * * ? *" :cron/builder] ;; every 10 minutes
              ["hourly"        "0 8 * * * ? *"    :cron/builder] ;; every hour
              ["daily"         "0 0 2 * * ? *"    :cron/builder] ;; every day
              ["custom"        "0 0 0/4 * * ? *"   :cron/raw]     ;; every 4 hours starting at midnight #60427
              ["monthly"       "0 0 8 1 * ? *"    :cron/builder] ;; every first day of the month
              ["custom"        "0 * * * * ? *"    :cron/raw]]]
       (notification.tu/with-card-notification
         [notification {:subscriptions [{:type            :notification-subscription/cron
                                         :cron_schedule   cron-schedule
                                         :ui_display_type ui-display-type}]}]
         (let [get-schedule-type (fn []
                                   (:schedule_type (t2/select-one :v_alerts :entity_id (:id notification))))]
           (testing (str schedule-type " schedule with cron " cron-schedule "result" (t2/select-one :v_alerts :entity_id (:id notification)))
             (is (= schedule-type (get-schedule-type))))))))))

(deftest ^:parallel not-null-columns-refuse-nil-test
  (testing "a column the app DB declares NOT NULL refuses nil in a stored notification"
    (let [passes? (fn [notification]
                    (true? (rec/check (notification.stored/stored-notification-draft notification) rec/every)))
          card    {:payload_type :notification/card :creator_id 1}]
      (testing "control: an active notification, an active handler, and card settings with an id"
        (is (passes? {:payload_type :notification/system-event :active true}))
        (is (passes? (system-event-notification [] [{:channel_type :channel/email :active true}])))
        (is (passes? (assoc card :payload {:id 1 :card_id 1 :send_condition :has_result :send_once false}))))
      (testing "a notification whose active flag is nil"
        (is (not (passes? {:payload_type :notification/system-event :active nil}))))
      (testing "a handler whose active flag is nil"
        (is (not (passes? (system-event-notification [] [{:channel_type :channel/email :active nil}])))))
      (testing "card settings whose id is nil"
        (is (not (passes? (assoc card :payload {:id nil :card_id 1 :send_condition :has_result :send_once false}))))))))

(defn- notification-rows
  "`n` Notification rows that differ in what they hold: a Card or a system event payload, a cron or a system event
  subscription, an email handler with a template of its own and users and raw values as recipients, or a Slack handler
  on a Channel."
  [n card-id channel-id]
  (mapv (fn [i]
          (if (even? i)
            {:payload_type  :notification/card
             :active        true
             :creator_id    (mt/user->id :crowberto)
             :payload       {:card_id card-id :send_condition :has_result :send_once false}
             :subscriptions [{:type          :notification-subscription/cron
                              :cron_schedule "0 0 8 * * ? *"}]
             :handlers      [{:channel_type :channel/email
                              :template     (assoc notification.tu/channel-template-email-with-handlebars-body
                                                   :name (mt/random-name))
                              :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :rasta)}
                                             {:type    :notification-recipient/raw-value
                                              :details {:value "ngoc@metabase.com"}}]}]}
            {:payload_type  :notification/system-event
             :active        true
             :subscriptions [default-user-invited-subscription default-card-created-subscription]
             :handlers      [{:channel_type :channel/slack
                              :channel_id   channel-id
                              :recipients   [{:type    :notification-recipient/raw-value
                                              :details {:value "#general"}}]}
                             {:channel_type :channel/email
                              :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :lucky)}]}]}))
        (range n)))

(defn- do-with-notification-rows!
  "Call `f` with a function of `n` Notification rows, a Card and a Channel, in a scheduler and with the rows it creates
  cleaned up."
  [f]
  (mt/with-temp-scheduler!
    (task/init! ::task.notification/SendNotifications)
    (mt/with-temp [:model/Card    {card-id :id}    {}
                   :model/Channel {channel-id :id} notification.tu/default-can-connect-channel]
      (mt/with-model-cleanup [:model/Notification :model/NotificationCard :model/NotificationSubscription
                              :model/NotificationHandler :model/NotificationRecipient :model/ChannelTemplate]
        (f (fn [n] (notification-rows n card-id channel-id)) card-id channel-id)))))

(deftest write-function-statement-counts-do-not-grow-with-rows-test
  (do-with-notification-rows!
   (fn [rows _card-id _channel-id]
     (testing "creating Notifications with parts of every kind"
       (let [counted (fn [n]
                       (let [writes (mapv notification.tu/new-notification! (rows n))]
                         (events.tu/statement-count!
                          #(notification.tu/without-proof (models.notification/create-notifications! writes)))))]
         (counted 2)
         (is (= (counted 2) (counted 6)))))
     (testing "updating Notifications, some of them already inactive"
       (let [counted (fn [n]
                       (let [ids (mapv :id (notification.tu/create-notifications! (rows n)))]
                         (set-active! (mapv (fn [row-id] (assoc {:active false} :id row-id)) (vec (take-nth 2 ids))))
                         (let [changes (notification.write/status-changes (mapv (fn [row-id] (assoc {:active false} :id row-id)) ids))]
                           (events.tu/statement-count! #(models.notification/update-notifications! changes)))))]
         (counted 2)
         (is (= (counted 2) (counted 6)))))
     (testing "reactivating Notifications, some of them already active"
       (let [counted (fn [n]
                       (let [ids (mapv :id (notification.tu/create-notifications! (rows n)))]
                         (set-active! (mapv (fn [row-id] (assoc {:active false} :id row-id)) ids))
                         (set-active! (mapv (fn [row-id] (assoc {:active true} :id row-id)) (vec (take-nth 2 ids))))
                         (let [changes (notification.write/status-changes (mapv (fn [row-id] (assoc {:active true} :id row-id)) ids))]
                           (events.tu/statement-count! #(models.notification/update-notifications! changes)))))]
         (counted 2)
         (is (= (counted 2) (counted 6)))))
     (testing "deleting Notifications"
       (let [counted (fn [n]
                       (let [ids (mapv :id (notification.tu/create-notifications! (rows n)))]
                         (events.tu/statement-count! #(models.notification/delete-notifications! ids))))]
         (counted 2)
         (is (= (counted 2) (counted 6)))))
     (testing "deleting NotificationRecipients"
       (let [counted (fn [n]
                       (let [ids (mapv :id (notification.tu/create-notifications! (rows n)))
                             recipient-ids (t2/select-pks-vec :model/NotificationRecipient
                                                              :notification_handler_id [:in (t2/select-pks-vec :model/NotificationHandler
                                                                                                               :notification_id [:in ids])])]
                         (events.tu/statement-count! #(models.notification/delete-notification-recipients! recipient-ids))))]
         (counted 2)
         (is (= (counted 2) (counted 6)))))
     (testing "deleting the NotificationRecipients of Users"
       (let [counted (fn [n]
                       (notification.tu/create-notifications! (rows n))
                       (events.tu/statement-count! #(models.notification/delete-notification-recipients-for-users!
                                                     [(mt/user->id :rasta) (mt/user->id :lucky)])))]
         (counted 2)
         (is (= (counted 2) (counted 6))))))))

(deftest update-notification-statement-counts-do-not-grow-with-parts-test
  (do-with-notification-rows!
   (fn [_rows card-id channel-id]
     (let [slack-handler (fn [i]
                           {:channel_type :channel/slack
                            :channel_id   channel-id
                            :recipients   [{:type    :notification-recipient/raw-value
                                            :details {:value (str "#channel-" i)}}]})
           email-handler (fn [_i]
                           {:channel_type :channel/email
                            :template     (assoc notification.tu/channel-template-email-with-handlebars-body
                                                 :name (mt/random-name))
                            :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :rasta)}]})
           cron          (fn [expression] {:type :notification-subscription/cron :cron_schedule expression})
           without-channels (fn [handlers] (mapv #(dissoc % :channel) handlers))
           counted       (fn [handler change n]
                           (let [[created] (notification.tu/create-notifications!
                                            [{:payload_type  :notification/card
                                              :active        true
                                              :creator_id    (mt/user->id :crowberto)
                                              :payload       {:card_id card-id :send_condition :has_result :send_once false}
                                              :subscriptions (vec (repeat n (cron "0 0 8 * * ? *")))
                                              :handlers      (mapv handler (range n))}])
                                 existing  (models.notification/hydrate-notification created)
                                 write     (notification.tu/notification-update! (:id existing) (change existing n))]
                             (events.tu/statement-count!
                              #(notification.tu/without-proof (models.notification/update-notification! write)))))]
       (doseq [[part-kind handler change]
               [["removing subscriptions" slack-handler
                 (fn [existing _n] (assoc existing :subscriptions []))]
                ["adding subscriptions" slack-handler
                 (fn [existing n] (update existing :subscriptions into (repeat n (cron "0 0 10 * * ? *"))))]
                ["changing subscriptions" slack-handler
                 (fn [existing _n] (update existing :subscriptions (fn [subscriptions] (mapv #(assoc % :cron_schedule "0 0 9 * * ? *") subscriptions))))]
                ["adding handlers with recipients" slack-handler
                 (fn [existing n] (update existing :handlers (fn [handlers] (into (without-channels handlers) (map slack-handler (range n n))))))]
                ["changing handlers" slack-handler
                 (fn [existing _n] (update existing :handlers (fn [handlers] (mapv #(assoc % :active false) (without-channels handlers)))))]
                ["adding a recipient to each handler" slack-handler
                 (fn [existing _n]
                   (update existing :handlers
                           (fn [handlers]
                             (mapv (fn [handler i]
                                     (update handler :recipients conj {:type    :notification-recipient/raw-value
                                                                       :details {:value (str "#extra-" i)}}))
                                   (without-channels handlers) (range)))))]
                ["changing the recipient of each handler" slack-handler
                 (fn [existing _n]
                   (update existing :handlers
                           (fn [handlers]
                             (mapv (fn [handler]
                                     (update handler :recipients (fn [recipients] (mapv #(assoc-in % [:details :value] "#changed") recipients))))
                                   (without-channels handlers)))))]
                ["changing the template of each handler" email-handler
                 (fn [existing _n]
                   (update existing :handlers
                           (fn [handlers]
                             (mapv (fn [handler] (assoc-in handler [:template :name] "Renamed template"))
                                   (without-channels handlers)))))]
                ["removing handlers" slack-handler
                 (fn [existing _n] (assoc existing :handlers []))]]]
         (testing part-kind
           (counted handler change 1)
           (if (#{"changing the template of each handler" "changing the recipient of each handler"} part-kind)
             (is (<= (counted handler change 6) (+ (counted handler change 2) per-part-update-growth)))
             (is (= (counted handler change 1) (counted handler change 3))))))))))

(deftest notifications-are-not-created-in-worktree-test
  (when config/ee-available?
    (worktree.tu/with-worktree [worktree-id]
      (mdb/with-worktree-scope worktree-id
        (doseq [notification [(assoc default-system-event-notification :subscriptions [default-user-invited-subscription])
                              {:payload_type :notification/testing :subscriptions [] :handlers []}]]
          (testing (:payload_type notification)
            (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                  #"Notifications can only be created in the default worktree"
                                  (notification.tu/create-notifications! [notification])))))))))

(ns metabase.notification.api.proof-alert-write-checks-test
  "Checks that every write path of an alert should make: `POST /api/notification`, `PUT /api/notification/:id`,
  `POST /api/notification/send`, `POST /api/notification/admin/bulk`, and Metabot `create_alert`. Each test asserts the
  check, so it fails on a path that does not make it. The last two tests do the same for the new creator of a dashboard
  subscription."
  (:require
   [clojure.test :refer :all]
   [metabase.api-scope.core :as api-scope]
   [metabase.channel.settings :as channel.settings]
   [metabase.metabot.tools.core :as tools.core]
   [metabase.metabot.tools.create-alert :as tools.create-alert]
   [metabase.metabot.tools.runtime :as tools.runtime]
   [metabase.models.interface :as mi]
   [metabase.notification.core :as notification]
   [metabase.notification.test-util :as notification.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :test-users-personal-collections :notifications))

(defn- personal-collection-id
  [user]
  (t2/select-one-pk :model/Collection :personal_owner_id (mt/user->id user)))

(def ^:private daily-cron "0 0 9 * * ? *")

(defn- email-handler
  [& recipients]
  {:channel_type "channel/email"
   :recipients   (vec recipients)})

(defn- user-recipient
  [user-id]
  {:type "notification-recipient/user" :user_id user-id})

(defn- raw-recipient
  [value]
  {:type "notification-recipient/raw-value" :details {:value value}})

(defn- alert-body
  "A POST /api/notification body for an alert on `card-id`."
  [card-id {:keys [handlers cron send-condition]
            :or   {cron daily-cron send-condition "has_result"}}]
  {:payload_type  "notification/card"
   :active        true
   :payload       {:card_id card-id :send_condition send-condition :send_once false}
   :subscriptions [{:type "notification-subscription/cron" :cron_schedule cron}]
   :handlers      handlers})

(defn- alert-count
  [card-id]
  (t2/count :model/NotificationCard :card_id card-id))

(defmacro ^{:private true :clj-kondo/lint-as 'clojure.core/fn} with-no-delivery
  "Run `body` with sending replaced by a stub that counts calls into the atom bound to `sends`."
  [[sends] & body]
  `(let [~sends (atom 0)]
     (mt/with-dynamic-fn-redefs [notification/send-notification! (fn [& _#] (swap! ~sends inc) {:status :sent})]
       ~@body)))

(def ^:private fake-slack-channels
  {:channels [{:display-name "#data-team" :name "data-team" :id "C123"}]})

(defmacro ^:private with-slack
  [& body]
  `(mt/with-dynamic-fn-redefs [channel.settings/slack-configured?                  (constantly true)
                               channel.settings/slack-cached-channels-and-usernames (constantly fake-slack-channels)]
     ~@body))

(defn- put-body
  "The notification `id` as `user` reads it, with its handlers replaced by `(f handlers)`, ready to PUT back."
  [user id f]
  (-> (mt/user-http-request user :get 200 (format "notification/%d" id))
      (dissoc :creator_id :creator)
      (update :handlers f)))

;;; ------------------------------------------- template write on /send -------------------------------------------

(deftest send-unsaved-requires-template-write-permission-test
  (testing "POST /api/notification/send needs ChannelTemplate write for a template, as create and update do"
    (mt/with-premium-features #{}
      (mt/with-temp [:model/Card            {card-id :id}  {:collection_id (personal-collection-id :rasta)}
                     :model/ChannelTemplate {tmpl-id :id}  notification.tu/channel-template-email-with-handlebars-body]
        (let [inline-template (-> notification.tu/channel-template-email-with-handlebars-body
                                  (update :channel_type u/qualified-name)
                                  (update-in [:details :type] u/qualified-name))
              send!           (fn [user status handler-extra]
                                (with-no-delivery [sends]
                                  (mt/user-http-request user :post status "notification/send"
                                                        (alert-body card-id {:handlers [(merge (email-handler (user-recipient (mt/user->id :rasta)))
                                                                                               handler-extra)]}))
                                  @sends))]
          (testing "control: the non-admin may send without a template"
            (is (= 1 (send! :rasta 200 {}))))
          (testing "control: an admin may send with an inline template"
            (is (= 1 (send! :crowberto 200 {:template inline-template}))))
          (testing "a non-admin is refused an inline template, and nothing is sent"
            (is (= 0 (send! :rasta 403 {:template inline-template}))))
          (testing "a non-admin is refused a stored template, and nothing is sent"
            (is (= 0 (send! :rasta 403 {:template_id tmpl-id})))))))))

;;; --------------------------------------------- webhooks on create/update ---------------------------------------------

(deftest create-and-update-require-channel-write-for-webhook-test
  (testing "A handler that names an admin-configured webhook (`channel_id`) needs Channel write, as /send requires"
    (mt/with-premium-features #{}
      (mt/with-model-cleanup [:model/Notification]
        (mt/with-temp [:model/Card    {card-id :id} {:collection_id (personal-collection-id :rasta)}
                       :model/Channel {chn-id :id}  {:type    :channel/http
                                                     :details {:url "https://example.com/webhook" :auth-method "none"}}]
          (let [webhook {:channel_type "channel/http" :channel_id chn-id}]
            (testing "POST /api/notification"
              (testing "control: the non-admin may create an email alert"
                (mt/user-http-request :rasta :post 200 "notification"
                                      (alert-body card-id {:handlers [(email-handler (user-recipient (mt/user->id :rasta)))]})))
              (testing "control: an admin may attach the webhook"
                (mt/user-http-request :crowberto :post 200 "notification" (alert-body card-id {:handlers [webhook]})))
              (let [before (alert-count card-id)]
                (testing "a non-admin is refused the webhook"
                  (mt/user-http-request :rasta :post 403 "notification" (alert-body card-id {:handlers [webhook]})))
                (testing "and no alert is written"
                  (is (= before (alert-count card-id))))))
            (testing "PUT /api/notification/:id"
              (let [{id :id} (mt/user-http-request :rasta :post 200 "notification"
                                                   (alert-body card-id {:handlers [(email-handler (user-recipient (mt/user->id :rasta)))]}))]
                (testing "the owner (non-admin) is refused the webhook"
                  (mt/user-http-request :rasta :put 403 (format "notification/%d" id)
                                        (put-body :rasta id #(conj (vec %) webhook))))
                (testing "and no webhook handler is written"
                  (is (not (t2/exists? :model/NotificationHandler :notification_id id :channel_id chn-id))))))))))))

;;; ----------------------------------------------------- cron -----------------------------------------------------

(deftest rest-validates-cron-schedule-test
  (testing "REST refuses a cron that does not parse with a 400, and refuses a cron that fires more than once a minute"
    (mt/with-model-cleanup [:model/Notification]
      (mt/with-temp [:model/Card {card-id :id} {:collection_id (personal-collection-id :rasta)}]
        (let [handlers [(email-handler (user-recipient (mt/user->id :rasta)))]]
          (testing "POST /api/notification"
            (testing "control: a daily cron is accepted"
              (mt/user-http-request :rasta :post 200 "notification" (alert-body card-id {:handlers handlers})))
            (let [before (alert-count card-id)]
              (testing "a malformed cron is a 400"
                (mt/user-http-request :rasta :post 400 "notification" (alert-body card-id {:handlers handlers :cron "not a cron"})))
              (testing "a cron that fires every second is a 400"
                (mt/user-http-request :rasta :post 400 "notification" (alert-body card-id {:handlers handlers :cron "* * * * * ? *"})))
              (testing "no alert is written"
                (is (= before (alert-count card-id))))))
          (testing "PUT /api/notification/:id"
            (let [{id :id} (mt/user-http-request :rasta :post 200 "notification" (alert-body card-id {:handlers handlers}))
                  put!     (fn [status cron]
                             (mt/user-http-request :rasta :put status (format "notification/%d" id)
                                                   (-> (put-body :rasta id identity)
                                                       (update :subscriptions (fn [subs] (mapv #(assoc % :cron_schedule cron) subs))))))]
              (testing "a malformed cron is a 400"
                (put! 400 "not a cron"))
              (testing "a cron that fires every second is a 400"
                (put! 400 "* * * * * ? *"))
              (testing "the stored cron is unchanged"
                (is (= [daily-cron] (t2/select-fn-vec :cron_schedule :model/NotificationSubscription :notification_id id)))))))))))

;;; --------------------------------------------------- goal line --------------------------------------------------

(defn- metabot-create-alert
  "Run Metabot's `create_alert` as the current user from Slack conversation C123."
  [args]
  (tools.runtime/invoke (tools.core/entries [tools.create-alert/create-alert-tool])
                        {:profile-id  :slackbot
                         :metabot     nil
                         :user-scope  api-scope/unrestricted
                         :tool-names  #{"create_alert" "search"}
                         :memory-atom (atom {:context {:slack_channel_id "C123"}})}
                        "create_alert"
                        args))

(deftest goal-alert-needs-a-goal-line-test
  (testing "A goal_above/goal_below alert on a card with no goal line is refused, as MCP alert_write refuses it"
    (mt/with-model-cleanup [:model/Notification]
      (mt/with-temp [:model/Card {card-id :id}      {:collection_id (personal-collection-id :rasta)
                                                     :display       :table}
                     :model/Card {goal-card-id :id} {:collection_id          (personal-collection-id :rasta)
                                                     :display                :line
                                                     :visualization_settings {:graph.show_goal  true
                                                                              :graph.goal_value 10}}]
        (let [handlers [(email-handler (user-recipient (mt/user->id :rasta)))]]
          (testing "POST /api/notification"
            (testing "control: a goal alert on a card with a goal line is accepted"
              (mt/user-http-request :rasta :post 200 "notification"
                                    (alert-body goal-card-id {:handlers handlers :send-condition "goal_above"})))
            (testing "control: a has_result alert on the card with no goal line is accepted"
              (mt/user-http-request :rasta :post 200 "notification" (alert-body card-id {:handlers handlers})))
            (let [before (alert-count card-id)]
              (mt/user-http-request :rasta :post 400 "notification"
                                    (alert-body card-id {:handlers handlers :send-condition "goal_above"}))
              (is (= before (alert-count card-id)))))
          (testing "PUT /api/notification/:id"
            (let [{id :id} (mt/user-http-request :rasta :post 200 "notification" (alert-body card-id {:handlers handlers}))]
              (mt/user-http-request :rasta :put 400 (format "notification/%d" id)
                                    (assoc-in (put-body :rasta id identity) [:payload :send_condition] "goal_below"))
              (is (= :has_result (t2/select-one-fn :send_condition :model/NotificationCard
                                                   :id (t2/select-one-fn :payload_id :model/Notification :id id))))))
          (testing "POST /api/notification/send"
            (with-no-delivery [sends]
              (mt/user-http-request :rasta :post 400 "notification/send"
                                    (alert-body card-id {:handlers handlers :send-condition "goal_above"}))
              (is (= 0 @sends))))
          (testing "Metabot create_alert"
            (with-slack
              (mt/with-current-user (mt/user->id :rasta)
                (let [before (alert-count card-id)
                      {:keys [error]} (metabot-create-alert {:card_id        card-id
                                                             :send_condition "goal_above"
                                                             :schedule       {:frequency "daily" :hour 9}})]
                  (is (some? error))
                  (is (= before (alert-count card-id))))))))))))

;;; --------------------------------------------------- recipients -------------------------------------------------

(deftest raw-email-recipient-must-be-an-email-address-test
  (testing "An email handler's raw-value recipient must be an email address"
    (mt/with-model-cleanup [:model/Notification]
      (mt/with-temp [:model/Card {card-id :id} {:collection_id (personal-collection-id :rasta)}]
        (testing "POST /api/notification"
          (testing "control: an email address is accepted"
            (mt/user-http-request :rasta :post 200 "notification"
                                  (alert-body card-id {:handlers [(email-handler (raw-recipient "someone@example.com"))]})))
          (let [before (alert-count card-id)]
            (mt/user-http-request :rasta :post 400 "notification"
                                  (alert-body card-id {:handlers [(email-handler (raw-recipient "not-an-email"))]}))
            (is (= before (alert-count card-id)))))
        (testing "PUT /api/notification/:id"
          (let [{id :id} (mt/user-http-request :rasta :post 200 "notification"
                                               (alert-body card-id {:handlers [(email-handler (raw-recipient "someone@example.com"))]}))]
            (mt/user-http-request :rasta :put 400 (format "notification/%d" id)
                                  (put-body :rasta id (constantly [(email-handler (raw-recipient "not-an-email"))])))))
        (testing "POST /api/notification/send"
          (with-no-delivery [sends]
            (mt/user-http-request :rasta :post 400 "notification/send"
                                  (alert-body card-id {:handlers [(email-handler (raw-recipient "not-an-email"))]}))
            (is (= 0 @sends))))))))

(deftest handler-needs-at-least-one-recipient-test
  (testing "An email handler with no recipients is refused, as MCP alert_write refuses it"
    (mt/with-model-cleanup [:model/Notification]
      (mt/with-temp [:model/Card {card-id :id} {:collection_id (personal-collection-id :rasta)}]
        (testing "POST /api/notification"
          (let [before (alert-count card-id)]
            (mt/user-http-request :rasta :post 400 "notification" (alert-body card-id {:handlers [(email-handler)]}))
            (is (= before (alert-count card-id)))))
        (testing "PUT /api/notification/:id"
          (let [{id :id} (mt/user-http-request :rasta :post 200 "notification"
                                               (alert-body card-id {:handlers [(email-handler (user-recipient (mt/user->id :rasta)))]}))]
            (mt/user-http-request :rasta :put 400 (format "notification/%d" id)
                                  (put-body :rasta id (constantly [(email-handler)])))))
        (testing "POST /api/notification/send"
          (with-no-delivery [sends]
            (mt/user-http-request :rasta :post 400 "notification/send" (alert-body card-id {:handlers [(email-handler)]}))
            (is (= 0 @sends))))))))

;;; ------------------------------------------- webhook handler channel type -------------------------------------------

(deftest handler-channel-type-must-match-channel-test
  (testing "A handler's channel_type must match the type of the channel its channel_id names"
    (mt/with-model-cleanup [:model/Notification]
      (mt/with-temp [:model/Card    {card-id :id} {}
                     :model/Channel {chn-id :id}  {:type    :channel/http
                                                   :details {:url "https://example.com/webhook" :auth-method "none"}}]
        (let [mismatched {:channel_type "channel/email"
                          :channel_id   chn-id
                          :recipients   [(user-recipient (mt/user->id :crowberto))]}]
          (testing "POST /api/notification"
            (testing "control: a matching type is accepted"
              (mt/user-http-request :crowberto :post 200 "notification"
                                    (alert-body card-id {:handlers [{:channel_type "channel/http" :channel_id chn-id}]})))
            (let [before (alert-count card-id)]
              (mt/user-http-request :crowberto :post 400 "notification" (alert-body card-id {:handlers [mismatched]}))
              (is (= before (alert-count card-id)))))
          (testing "PUT /api/notification/:id"
            (let [{id :id} (mt/user-http-request :crowberto :post 200 "notification"
                                                 (alert-body card-id {:handlers [(email-handler (user-recipient (mt/user->id :crowberto)))]}))]
              (mt/user-http-request :crowberto :put 400 (format "notification/%d" id)
                                    (put-body :crowberto id (constantly [mismatched])))
              (is (not (t2/exists? :model/NotificationHandler :notification_id id :channel_id chn-id))))))))))

;;; ---------------------------------------------- admin change-creator ----------------------------------------------

(deftest bulk-change-creator-checks-the-new-creator-test
  (testing "POST /api/notification/admin/bulk change-creator refuses a creator who could not own the alert"
    (mt/with-temp [:model/User {inactive-id :id} {:is_active false}
                   :model/User {admin-id :id}    {:is_superuser true}]
      (notification.tu/with-card-notification
        [notification {:card     {:collection_id (personal-collection-id :crowberto)}
                       :handlers [{:channel_type :channel/email
                                   :recipients   [{:type    :notification-recipient/user
                                                   :user_id (mt/user->id :crowberto)}]}]}]
        (let [id      (:id notification)
              change! (fn [status creator-id]
                        (mt/user-http-request :crowberto :post status "notification/admin/bulk"
                                              {:notification_ids [id]
                                               :action           "change-creator"
                                               :creator_id       creator-id}))
              creator #(t2/select-one-fn :creator_id :model/Notification :id id)]
          (testing "premise: rasta cannot read the card, which is in crowberto's personal collection"
            (is (false? (mt/with-current-user (mt/user->id :rasta)
                          (mi/can-read? (t2/hydrate (t2/select-one :model/Card :id (-> notification :payload :card_id))
                                                    :can_read))))))
          (testing "an inactive user is refused"
            (let [before (creator)]
              (change! 400 inactive-id)
              (is (= before (creator)))))
          (testing "a user who cannot read the card is refused"
            (let [before (creator)]
              (change! 400 (mt/user->id :rasta))
              (is (= before (creator)))))
          (testing "control: an active user who can read the card is accepted"
            (change! 200 admin-id)
            (is (= admin-id (creator)))))))))

;;; ------------------------------------- the same checks on the other paths ---------------------------------------

(deftest send-unsaved-channel-type-must-match-channel-test
  (testing "POST /api/notification/send refuses a handler whose channel_type does not match the type of the channel its
            channel_id names, as create and update should"
    (mt/with-temp [:model/Card    {card-id :id} {}
                   :model/Channel {chn-id :id}  {:type    :channel/http
                                                 :details {:url "https://example.com/webhook" :auth-method "none"}}]
      (let [send! (fn [status handler]
                    (with-no-delivery [sends]
                      (mt/user-http-request :crowberto :post status "notification/send"
                                            (alert-body card-id {:handlers [handler]}))
                      @sends))]
        (testing "control: a webhook handler that names the webhook channel is sent"
          (is (= 1 (send! 200 {:channel_type "channel/http" :channel_id chn-id}))))
        (testing "an email handler that names the webhook channel is refused, and nothing is sent"
          (is (= 0 (send! 400 {:channel_type "channel/email"
                               :channel_id   chn-id
                               :recipients   [(user-recipient (mt/user->id :crowberto))]}))))))))

(deftest put-new-creator-checks-the-new-creator-test
  (testing "PUT /api/notification/:id with a new creator_id refuses a creator who could not own the alert, as the
            bulk change-creator should"
    (mt/with-temp [:model/User {inactive-id :id} {:is_active false}
                   :model/User {admin-id :id}    {:is_superuser true}]
      (notification.tu/with-card-notification
        [notification {:card     {:collection_id (personal-collection-id :crowberto)}
                       :handlers [{:channel_type :channel/email
                                   :recipients   [{:type    :notification-recipient/user
                                                   :user_id (mt/user->id :crowberto)}]}]}]
        (let [id      (:id notification)
              url     (format "notification/%d" id)
              put!    (fn [status creator-id]
                        (mt/user-http-request :crowberto :put status url
                                              (-> (mt/user-http-request :crowberto :get 200 url)
                                                  (dissoc :creator)
                                                  (assoc :creator_id creator-id))))
              creator #(t2/select-one-fn :creator_id :model/Notification :id id)]
          (testing "premise: rasta cannot read the card, which is in crowberto's personal collection"
            (is (false? (mt/with-current-user (mt/user->id :rasta)
                          (mi/can-read? (t2/hydrate (t2/select-one :model/Card :id (-> notification :payload :card_id))
                                                    :can_read))))))
          (testing "an inactive user is refused"
            (let [before (creator)]
              (put! 400 inactive-id)
              (is (= before (creator)))))
          (testing "a user who cannot read the card is refused"
            (let [before (creator)]
              (put! 400 (mt/user->id :rasta))
              (is (= before (creator)))))
          (testing "control: an active user who can read the card is accepted"
            (put! 200 admin-id)
            (is (= admin-id (creator)))))))))

;;; -------------------------------------- the new creator of a subscription ---------------------------------------

(defn- do-with-subscription-of-crowberto
  "Call `f` with a dashboard subscription by Crowberto to a dashboard in his personal collection, which Rasta cannot
  read, the id of an inactive user, and the id of an active admin."
  [f]
  (mt/with-temp [:model/User {inactive-id :id} {:is_active false}
                 :model/User {admin-id :id}    {:is_superuser true}]
    (notification.tu/with-dashboard-notification
      [notification {:dashboard     {:collection_id (personal-collection-id :crowberto)}
                     :subscriptions [{:type :notification-subscription/cron :cron_schedule daily-cron}]
                     :handlers      [{:channel_type :channel/email
                                      :recipients   [{:type    :notification-recipient/user
                                                      :user_id (mt/user->id :crowberto)}]}]}]
      (testing "premise: rasta cannot read the dashboard, which is in crowberto's personal collection"
        (is (false? (mt/with-current-user (mt/user->id :rasta)
                      (mi/can-read? (t2/hydrate (t2/select-one :model/Dashboard
                                                               :id (-> notification :payload :dashboard_id))
                                                :can_read))))))
      (f notification inactive-id admin-id))))

(defn- check-new-creators
  "Assert that `change!`, a function of the expected status and the new creator's id, refuses an inactive user and one
  who cannot read the dashboard, and accepts an active user who can."
  [id change! inactive-id admin-id]
  (let [creator #(t2/select-one-fn :creator_id :model/Notification :id id)]
    (testing "an inactive user is refused"
      (let [before (creator)]
        (change! 400 inactive-id)
        (is (= before (creator)))))
    (testing "a user who cannot read the dashboard is refused"
      (let [before (creator)]
        (change! 400 (mt/user->id :rasta))
        (is (= before (creator)))))
    (testing "control: an active user who can read the dashboard is accepted"
      (change! 200 admin-id)
      (is (= admin-id (creator))))))

(deftest bulk-change-creator-of-a-subscription-checks-the-new-creator-test
  (testing "POST /api/notification/admin/bulk change-creator refuses a creator who could not own the subscription"
    (do-with-subscription-of-crowberto
     (fn [{:keys [id]} inactive-id admin-id]
       (check-new-creators id
                           (fn [status creator-id]
                             (mt/user-http-request :crowberto :post status "notification/admin/bulk"
                                                   {:notification_ids [id]
                                                    :action           "change-creator"
                                                    :creator_id       creator-id}))
                           inactive-id admin-id)))))

(deftest put-new-creator-of-a-subscription-checks-the-new-creator-test
  (testing "PUT /api/notification/:id with a new creator_id refuses a creator who could not own the subscription"
    (do-with-subscription-of-crowberto
     (fn [{:keys [id]} inactive-id admin-id]
       (let [url (format "notification/%d" id)]
         (check-new-creators id
                             (fn [status creator-id]
                               (mt/user-http-request :crowberto :put status url
                                                     (-> (mt/user-http-request :crowberto :get 200 url)
                                                         (dissoc :creator)
                                                         (update :payload dissoc :id :dashboard)
                                                         (assoc :creator_id creator-id))))
                             inactive-id admin-id))))))

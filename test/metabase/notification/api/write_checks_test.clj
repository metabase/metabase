(ns metabase.notification.api.write-checks-test
  "Checks that every alert write path should make, and that some paths skip today. Each test asserts the
  check, so it fails until the path makes it."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.api-scope.core :as api-scope]
   [metabase.channel.settings :as channel.settings]
   [metabase.mcp.v2.registry :as registry]
   [metabase.mcp.v2.test-util :as v2.tu]
   [metabase.mcp.v2.tools.alert :as tools.alert]
   [metabase.metabot.tools.core :as tools.core]
   [metabase.metabot.tools.create-alert :as tools.create-alert]
   [metabase.metabot.tools.runtime :as tools.runtime]
   [metabase.models.interface :as mi]
   [metabase.notification.api.notification :as notification.api]
   [metabase.notification.core :as notification]
   [metabase.notification.models :as models.notification]
   [metabase.notification.test-util :as notification.tu]
   [metabase.notification.write :as notification.write]
   [metabase.permissions.core :as perms]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.util.recognitum :as u.rec]
   [toucan2.core :as t2]))

(comment tools.alert/keep-me)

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

(defn- slack-handler
  [channel-name]
  {:channel_type "channel/slack"
   :recipients   [(raw-recipient channel-name)]})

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

(defmacro ^:private with-no-delivery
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
  (testing "POST /api/notification/send needs ChannelTemplate write for a template, as create and update do (SEC-1243 finding 20)"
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

;;; ------------------------------------------------- Slack channel ------------------------------------------------

(deftest slack-channel-missing-from-the-cache-is-accepted-test
  (testing "REST accepts a Slack channel that is not in Metabase's cache, such as a private one, which the alert form lets a person type"
    (mt/with-model-cleanup [:model/Notification]
      (with-slack
        (mt/with-temp [:model/Card {card-id :id} {:collection_id (personal-collection-id :rasta)}]
          (let [body   (alert-body card-id {:handlers [(slack-handler "#a-private-channel")]})
                {id :id} (mt/user-http-request :rasta :post 200 "notification" body)]
            (mt/user-http-request :rasta :put 200 (format "notification/%d" id)
                                  (put-body :rasta id (constantly [(slack-handler "#another-private-channel")])))
            (is (= ["#another-private-channel"]
                   (t2/select-fn-vec (comp :value :details) :model/NotificationRecipient
                                     :notification_handler_id [:in (t2/select-pks-set :model/NotificationHandler :notification_id id)])))
            (with-no-delivery [sends]
              (mt/user-http-request :rasta :post 200 "notification/send" body)
              (is (= 1 @sends)))))))))

(deftest restricted-user-cannot-redirect-a-slack-handler-by-its-channel-id-test
  (testing "A send prefers a Slack recipient's channel_id to its name, so a new channel_id is a new Slack target"
    (mt/with-model-cleanup [:model/Notification]
      (with-slack
        (mt/with-temp [:model/Card {card-id :id} {:collection_id (personal-collection-id :rasta)}]
          (let [handler  (assoc-in (slack-handler "#data-team") [:recipients 0 :details :channel_id] "C123")
                {id :id} (mt/user-http-request :rasta :post 200 "notification" (alert-body card-id {:handlers [handler]}))
                put!     (fn [status f]
                           (mt/user-http-request :rasta :put status (format "notification/%d" id) (put-body :rasta id f)))]
            (mt/with-dynamic-fn-redefs [perms/sandboxed-or-impersonated-user? (constantly true)]
              (testing "control: an update that keeps the target"
                (put! 200 identity))
              (put! 403 (partial mapv (fn [handler] (update handler :recipients (partial mapv #(assoc-in % [:details :channel_id] "C999"))))))
              (is (= ["C123"]
                     (t2/select-fn-vec (comp :channel_id :details) :model/NotificationRecipient
                                       :notification_handler_id [:in (t2/select-pks-set :model/NotificationHandler :notification_id id)]))))))))))

(deftest update-without-recipients-keeps-them-test
  (testing "PUT /api/notification/:id keeps the recipients of a stored handler whose entry has no `recipients`"
    (mt/with-model-cleanup [:model/Notification]
      (mt/with-temp [:model/Card {card-id :id} {:collection_id (personal-collection-id :rasta)}]
        (let [{id :id} (mt/user-http-request :rasta :post 200 "notification"
                                             (alert-body card-id {:handlers [(email-handler (user-recipient (mt/user->id :rasta))
                                                                                            (raw-recipient "someone@example.com"))]}))
              stored   #(t2/select-fn-set (juxt :id :user_id (comp :value :details)) :model/NotificationRecipient
                                          :notification_handler_id [:in (t2/select-pks-set :model/NotificationHandler :notification_id id)])
              before   (stored)]
          (is (= 2 (count before)))
          (mt/user-http-request :rasta :put 200 (format "notification/%d" id)
                                (put-body :rasta id (partial mapv #(dissoc % :recipients))))
          (is (= before (stored))))))))

(deftest send-of-an-unsaved-send-once-alert-test
  (testing "POST /api/notification/send of an alert to send only once sends it, and answers that it did"
    (notification.tu/with-card-notification
      [{{card-id :card_id} :payload} {}]
      (let [sent (notification.tu/with-captured-channel-send!
                   (is (= {:status "sent"}
                          (mt/user-http-request :crowberto :post 200 "notification/send"
                                                (assoc-in (alert-body card-id {:handlers [(email-handler (user-recipient (mt/user->id :crowberto)))]})
                                                          [:payload :send_once] true)))))]
        (is (= 1 (count (:channel/email sent))))))))

(deftest update-by-a-user-who-may-not-edit-says-nothing-else-test
  (testing "PUT /api/notification/:id answers every update by a user who may not edit the alert alike"
    (mt/with-model-cleanup [:model/Notification]
      (mt/with-temp [:model/Card {card-id :id} {:collection_id (personal-collection-id :rasta)}]
        (let [{id :id} (mt/user-http-request :rasta :post 200 "notification"
                                             (alert-body card-id {:handlers [(email-handler (user-recipient (mt/user->id :rasta)))]}))
              body     (put-body :rasta id identity)
              changes  {"the creator's own id" #(assoc % :creator_id (mt/user->id :rasta))
                        "another creator"      #(assoc % :creator_id (mt/user->id :lucky))
                        "a missing card"       #(assoc-in % [:payload :card_id] Integer/MAX_VALUE)
                        "a missing template"   (fn [body] (update body :handlers (partial mapv #(assoc % :template_id Integer/MAX_VALUE))))}]
          (doseq [[change f] changes]
            (testing change
              (is (= {:status 403 :body "You don't have permissions to do that."}
                     (select-keys (mt/user-http-request-full-response :lucky :put (format "notification/%d" id) (f body))
                                  [:status :body]))))))))))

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
                                                   :id (t2/select-one-fn :payload_id :model/Notification :id id)))))
            (testing "a goal alert does not move to a card with no goal line"
              (let [{id :id} (mt/user-http-request :rasta :post 200 "notification"
                                                   (alert-body goal-card-id {:handlers handlers :send-condition "goal_above"}))]
                (is (= "A goal alert needs a goal line on the question's chart."
                       (mt/user-http-request :rasta :put 400 (format "notification/%d" id)
                                             (assoc-in (put-body :rasta id identity) [:payload :card_id] card-id))))
                (is (= goal-card-id (t2/select-one-fn :card_id :model/NotificationCard
                                                      :id (t2/select-one-fn :payload_id :model/Notification :id id)))))))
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
  (testing "An email handler's raw-value recipient must be an email address, as MCP and the pulse API require"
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
              (is (not (t2/exists? :model/NotificationHandler :notification_id id :channel_id chn-id)))))
          (testing "POST /api/notification/send"
            (let [send! (fn [status handler]
                          (with-no-delivery [sends]
                            (mt/user-http-request :crowberto :post status "notification/send"
                                                  (alert-body card-id {:handlers [handler]}))
                            @sends))]
              (testing "control: a webhook handler that names the webhook channel is sent"
                (is (= 1 (send! 200 {:channel_type "channel/http" :channel_id chn-id}))))
              (testing "a mismatched handler is refused, and nothing is sent"
                (is (= 0 (send! 400 mismatched)))))))))))

;;; ---------------------------------------------- admin change-creator ----------------------------------------------

(def ^:private creator-changes
  "Each path by which an admin changes an alert's creator, as `[path (fn [id status creator-id])]`."
  [["POST /api/notification/admin/bulk change-creator"
    (fn [id status creator-id]
      (mt/user-http-request :crowberto :post status "notification/admin/bulk"
                            {:notification_ids [id]
                             :action           "change-creator"
                             :creator_id       creator-id}))]
   ["PUT /api/notification/:id"
    (fn [id status creator-id]
      (let [url (format "notification/%d" id)]
        (mt/user-http-request :crowberto :put status url
                              (-> (mt/user-http-request :crowberto :get 200 url)
                                  (dissoc :creator)
                                  (assoc :creator_id creator-id)))))]])

(deftest change-of-creator-checks-the-new-creator-test
  (testing "A change of an alert's creator refuses a creator who could not own the alert"
    (doseq [[path change-creator!] creator-changes]
      (testing path
        (mt/with-temp [:model/User {inactive-id :id} {:is_active false}
                       :model/User {admin-id :id}    {:is_superuser true}]
          (notification.tu/with-card-notification
            [notification {:card     {:collection_id (personal-collection-id :crowberto)}
                           :handlers [{:channel_type :channel/email
                                       :recipients   [{:type    :notification-recipient/user
                                                       :user_id (mt/user->id :crowberto)}]}]}]
            (let [id      (:id notification)
                  change! (partial change-creator! id)
                  creator #(t2/select-one-fn :creator_id :model/Notification :id id)]
              (testing "premise: rasta cannot read the card, which is in crowberto's personal collection"
                (is (false? (mt/with-current-user (mt/user->id :rasta)
                              (mi/can-read? (t2/hydrate (t2/select-one :model/Card :id (-> notification :payload :card_id)) :can_read))))))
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
                (is (= admin-id (creator)))))))))))

(deftest bulk-change-of-creator-refuses-every-alert-test
  (testing "POST /api/notification/admin/bulk change-creator over two alerts the new creator cannot read, and one it can"
    (mt/with-model-cleanup [:model/Notification]
      (mt/with-temp [:model/Card {readable :id} {}
                     :model/Card {hidden-1 :id} {:collection_id (personal-collection-id :crowberto)}
                     :model/Card {hidden-2 :id} {:collection_id (personal-collection-id :crowberto)}]
        (let [ids      (mapv #(:id (mt/user-http-request :crowberto :post 200 "notification"
                                                         (alert-body % {:handlers [(email-handler (user-recipient (mt/user->id :crowberto)))]})))
                             [readable hidden-1 hidden-2])
              creators #(t2/select-fn-set :creator_id :model/Notification :id [:in ids])]
          (testing "is a 400 with the message of the failed check, and changes no alert"
            (is (= "The new creator must be able to view the alert's question."
                   (mt/user-http-request :crowberto :post 400 "notification/admin/bulk"
                                         {:notification_ids ids :action "change-creator" :creator_id (mt/user->id :rasta)})))
            (is (= #{(mt/user->id :crowberto)} (creators))))
          (testing "control: the readable alert alone changes"
            (mt/user-http-request :crowberto :post 200 "notification/admin/bulk"
                                  {:notification_ids [(first ids)] :action "change-creator" :creator_id (mt/user->id :rasta)})
            (is (= #{(mt/user->id :rasta) (mt/user->id :crowberto)} (creators)))))))))

;;; ------------------------------------------------ group recipients ------------------------------------------------

(defn- group-recipient
  [group-id]
  {:type "notification-recipient/group" :permissions_group_id group-id})

(defn- stored-group-ids
  "The ids of the permissions groups that notification `id` stores as recipients."
  [id]
  (t2/select-fn-set :permissions_group_id :model/NotificationRecipient
                    :type                    :notification-recipient/group
                    :notification_handler_id [:in (t2/select-pks-set :model/NotificationHandler :notification_id id)]))

(defn- mcp-alert-write!
  "Call MCP `alert_write` as `user`. Returns `{:error? bool :text string}`."
  [user args]
  (let [{:keys [result error]} (mt/with-current-user (mt/user->id user)
                                 (registry/call-tool v2.tu/all-scopes nil "alert_write" args))]
    {:error? (boolean (or error (:isError result)))
     :text   (or (some-> error :message str) (-> result :content first :text))}))

(deftest only-an-admin-names-a-group-recipient-test
  (testing "Only an admin may add a permissions group as a recipient of an alert; a write that keeps a stored group passes"
    (mt/with-premium-features #{}
      (mt/with-model-cleanup [:model/Notification]
        (mt/with-temp [:model/Card {card-id :id} {:collection_id (personal-collection-id :rasta)}]
          (let [admins (:id (perms/admin-group))
                users  (:id (perms/all-users-group))
                mine   (user-recipient (mt/user->id :rasta))
                url    #(format "notification/%d" %)]
            (testing "POST /api/notification"
              (testing "control: an admin may name a group"
                (mt/user-http-request :crowberto :post 200 "notification"
                                      (alert-body card-id {:handlers [(email-handler (group-recipient admins))]})))
              (let [before (alert-count card-id)]
                (mt/user-http-request :rasta :post 403 "notification"
                                      (alert-body card-id {:handlers [(email-handler mine (group-recipient admins))]}))
                (is (= before (alert-count card-id)))))
            (testing "PUT /api/notification/:id"
              (let [{id :id} (mt/user-http-request :rasta :post 200 "notification"
                                                   (alert-body card-id {:handlers [(email-handler mine)]}))]
                (mt/user-http-request :rasta :put 403 (url id)
                                      (put-body :rasta id (constantly [(email-handler mine (group-recipient admins))])))
                (is (empty? (stored-group-ids id)))))
            (testing "POST /api/notification/send"
              (let [send! (fn [user status]
                            (with-no-delivery [sends]
                              (mt/user-http-request user :post status "notification/send"
                                                    (alert-body card-id {:handlers [(email-handler mine (group-recipient admins))]}))
                              @sends))]
                (testing "control: an admin may send to a group"
                  (is (= 1 (send! :crowberto 200))))
                (is (= 0 (send! :rasta 403)))))
            (testing "the sealed write, which MCP alert_write create and Metabot create_alert also seal"
              (let [draft #(notification.api/create-draft
                            {:payload_type  :notification/card
                             :creator_id    (mt/user->id %)
                             :payload       {:card_id card-id :send_condition :has_result :send_once false}
                             :subscriptions [{:type :notification-subscription/cron :cron_schedule daily-cron}]
                             :handlers      [{:channel_type :channel/email
                                              :recipients   [{:type                 :notification-recipient/group
                                                              :permissions_group_id admins}]}]}
                            (mt/with-current-user (mt/user->id %) (models.notification/current-viewer)))]
                (testing "control: an admin's write seals"
                  (is (some? (mt/with-current-user (mt/user->id :crowberto)
                               (notification.write/seal! (draft :crowberto))))))
                (is (=? {:status-code 403}
                        (try (mt/with-current-user (mt/user->id :rasta)
                               (notification.write/seal! (draft :rasta)))
                             (catch clojure.lang.ExceptionInfo e (ex-data e)))))))
            (testing "a write that keeps a stored group"
              (let [{id :id} (mt/user-http-request :rasta :post 200 "notification"
                                                   (alert-body card-id {:handlers [(email-handler mine)]}))]
                (mt/user-http-request :crowberto :put 200 (url id)
                                      (put-body :crowberto id (constantly [(email-handler mine (group-recipient admins))])))
                (testing "premise: the admin's update stored the group on the non-admin's alert"
                  (is (= #{admins} (stored-group-ids id))))
                (testing "PUT /api/notification/:id of the body the non-admin reads, with a new schedule, passes"
                  (mt/user-http-request :rasta :put 200 (url id)
                                        (-> (put-body :rasta id identity)
                                            (update :subscriptions (partial mapv #(assoc % :cron_schedule "0 0 10 * * ? *")))))
                  (is (= #{admins} (stored-group-ids id))))
                (testing "MCP alert_write update passes"
                  (let [{:keys [error? text]} (mcp-alert-write! :rasta {:method "update" :id id :condition {:send_once true}})]
                    (is (not error?) text))
                  (is (= #{admins} (stored-group-ids id))))
                (testing "a second group is refused"
                  (mt/user-http-request :rasta :put 403 (url id)
                                        (put-body :rasta id #(update-in (vec %) [0 :recipients] conj (group-recipient users))))
                  (is (= #{admins} (stored-group-ids id))))))))))))

(defn- member-emails
  "The emails of the members of every group recipient in `answer`, an alert as `/api/notification` answers it."
  [answer]
  (set (keep :email (mapcat (comp :members :permissions_group)
                            (filter #(= "notification-recipient/group" (:type %))
                                    (mapcat :recipients (:handlers answer)))))))

(defn- answer-group-ids
  [answer]
  (keep :permissions_group_id (mapcat :recipients (:handlers answer))))

(deftest non-admin-reads-group-recipients-without-members-test
  (testing "A reader who is not an admin sees a group recipient without its members; an admin sees the members"
    (mt/with-premium-features #{}
      (mt/with-model-cleanup [:model/Notification]
        (mt/with-temp [:model/Card {card-id :id} {:collection_id (personal-collection-id :rasta)}]
          (let [admins   (:id (perms/admin-group))
                member   "crowberto@metabase.com"
                url      #(format "notification/%d" %)
                created  (mt/user-http-request :crowberto :post 200 "notification"
                                               (alert-body card-id {:handlers [(email-handler (user-recipient (mt/user->id :rasta))
                                                                                              (group-recipient admins))]}))
                id       (:id created)]
            (testing "premise: Crowberto is a member of the admin group"
              (is (t2/exists? :model/PermissionsGroupMembership :group_id admins :user_id (mt/user->id :crowberto))))
            (testing "POST /api/notification: an admin's answer shows the members"
              (is (contains? (member-emails created) member)))
            ;; Rasta becomes the creator, so that Rasta may update the alert and Crowberto's email is nowhere in the
            ;; answers but among the members.
            (mt/user-http-request :crowberto :put 200 (url id)
                                  (assoc (mt/user-http-request :crowberto :get 200 (url id)) :creator_id (mt/user->id :rasta)))
            (doseq [[path read] [["GET /api/notification/:id"
                                  #(mt/user-http-request % :get 200 (url id))]
                                 ["GET /api/notification"
                                  #(some (fn [n] (when (= id (:id n)) n)) (mt/user-http-request % :get 200 "notification"))]
                                 ["PUT /api/notification/:id"
                                  #(mt/user-http-request % :put 200 (url id)
                                                         (dissoc (mt/user-http-request % :get 200 (url id)) :creator :creator_id))]]]
              (testing path
                (testing "control: an admin sees the members"
                  (is (contains? (member-emails (read :crowberto)) member)))
                (let [answer (read :rasta)]
                  (testing "premise: the non-admin's answer holds the group recipient"
                    (is (= [admins] (answer-group-ids answer))))
                  (testing "the non-admin sees no member"
                    (is (= #{} (member-emails answer)))))))
            (testing "GET /api/alert/:id and GET /api/alert (deprecated) list users and addresses only"
              (doseq [user [:crowberto :rasta]]
                (is (not (str/includes? (pr-str (mt/user-http-request user :get 200 (format "alert/%d" id))) member)))
                (let [listed (some #(when (= id (:id %)) %) (mt/user-http-request user :get 200 "alert"))]
                  (is (some? listed) "premise: the list holds the alert")
                  (is (not (str/includes? (pr-str listed) member))))))
            (testing "MCP get_content names the group's id and no member"
              (let [{:keys [result error]} (mt/with-current-user (mt/user->id :rasta)
                                             (registry/call-tool v2.tu/all-scopes nil "get_content"
                                                                 {:items [{:type "alert" :id id}]}))
                    text                   (str (-> result :content first :text))]
                (is (nil? error))
                (is (str/includes? text (str "\"permissions_group_id\":" admins)))
                (is (not (str/includes? text member)))))))))))

;;; --------------------------------------------------- internal id --------------------------------------------------

(defn- stored-internal-id
  "Notification `id`'s internal id as stored. The model's after-select drops `:internal_id`, so this reads the table."
  [id]
  (:internal_id (t2/query-one {:select [:internal_id] :from [:notification] :where [:= :id id]})))

(deftest user-writes-name-no-internal-id-test
  (testing "A write through the API names no internal_id, the key by which seeding finds its system notifications"
    (mt/with-premium-features #{}
      (mt/with-model-cleanup [:model/Notification]
        (mt/with-temp [:model/Card {card-id :id} {:collection_id (personal-collection-id :rasta)}]
          (let [iid      "system-event/not-seeded-yet"
                handlers [(email-handler (user-recipient (mt/user->id :rasta)))]
                url      #(format "notification/%d" %)
                with-iid #(t2/exists? :model/Notification :internal_id iid)]
            (testing "POST /api/notification"
              (testing "control: an alert without an internal_id is created"
                (mt/user-http-request :rasta :post 200 "notification" (alert-body card-id {:handlers handlers})))
              (doseq [user [:rasta :crowberto]]
                (testing user
                  (let [before (alert-count card-id)]
                    (mt/user-http-request user :post 400 "notification"
                                          (assoc (alert-body card-id {:handlers handlers}) :internal_id iid))
                    (is (= before (alert-count card-id)))
                    (is (not (with-iid)))))))
            (testing "POST /api/notification/send"
              (with-no-delivery [sends]
                (mt/user-http-request :rasta :post 400 "notification/send"
                                      (assoc (alert-body card-id {:handlers handlers}) :internal_id iid))
                (is (= 0 @sends))))
            (testing "PUT /api/notification/:id"
              (let [{id :id} (mt/user-http-request :rasta :post 200 "notification" (alert-body card-id {:handlers handlers}))]
                (mt/user-http-request :rasta :put 400 (url id) (assoc (put-body :rasta id identity) :internal_id iid))
                (is (nil? (stored-internal-id id)))
                (testing "an update that names no internal_id keeps the stored one"
                  (u.rec/with-unproven-write [:model/Notification] "test setup: a stored internal_id, which no API write sets"
                    (t2/update! :model/Notification :id id {:internal_id iid}))
                  (mt/user-http-request :rasta :put 200 (url id)
                                        (update (put-body :rasta id identity)
                                                :subscriptions (partial mapv #(assoc % :cron_schedule "0 0 10 * * ? *"))))
                  (is (= iid (stored-internal-id id))))))))))))

;;; ------------------------------------------------ handler templates -----------------------------------------------

(defn- email-template
  "An inline email template whose subject is `subject`."
  [subject]
  {:name         "Custom template"
   :channel_type "channel/email"
   :details      {:type "email/handlebars-text" :subject subject :body "{{payload.card.name}}"}})

(defn- my-email-handler
  "An email handler that sends to Crowberto, with the keys of `extra`."
  [extra]
  (merge (email-handler (user-recipient (mt/user->id :crowberto))) extra))

(defn- create-with!
  "The id of an alert on `card-id` that Crowberto creates over the API, whose one handler has the keys of `extra`."
  [card-id extra]
  (:id (mt/user-http-request :crowberto :post 200 "notification"
                             (alert-body card-id {:handlers [(my-email-handler extra)]}))))

(defn- stored-templates
  "The `[template_id subject]` of each handler of notification `id`, in the order of the handlers."
  [id]
  (vec (for [template-id (t2/select-fn-vec :template_id :model/NotificationHandler :notification_id id {:order-by [[:id :asc]]})]
         [template-id (when template-id
                        (t2/select-one-fn (comp :subject :details) :model/ChannelTemplate :id template-id))])))

(def ^:private foreign-template-message
  "A destination can only name its own template. To use a copy of another one, send its content as the template.")

(deftest handler-names-only-its-own-template-test
  (mt/with-model-cleanup [:model/Notification :model/ChannelTemplate]
    (mt/with-temp [:model/Card {card-id :id} {}]
      (let [other       (create-with! card-id {:template (email-template "other")})
            before      (stored-templates other)
            [[other-id]] before
            put!        (fn [status id f]
                          (mt/user-http-request :crowberto :put status (format "notification/%d" id)
                                                (put-body :crowberto id f)))
            unchanged?  (fn [id stored]
                          (is (= stored (stored-templates id)))
                          (testing "and the other alert keeps its template"
                            (is (= before (stored-templates other)))))]
        (testing "premise: the other alert's handler has a template of its own"
          (is (pos-int? other-id)))
        (testing "POST /api/notification naming another alert's template is refused"
          (let [alerts (alert-count card-id)]
            (is (= foreign-template-message
                   (mt/user-http-request :crowberto :post 400 "notification"
                                         (alert-body card-id {:handlers [(my-email-handler {:template_id other-id})]}))))
            (is (= alerts (alert-count card-id)))))
        (testing "PUT /api/notification/:id naming another alert's template is refused"
          (testing "for a handler without a template"
            (let [id (create-with! card-id {})]
              (is (= foreign-template-message (put! 400 id (partial mapv #(assoc % :template_id other-id)))))
              (unchanged? id [[nil nil]])))
          (testing "for a new handler, also when another handler of the same alert has that template"
            (is (= foreign-template-message
                   (put! 400 other #(conj (vec %) (my-email-handler {:template_id other-id})))))
            (unchanged? other before))
          (testing "for a handler with a template of its own, which it keeps"
            (let [id     (create-with! card-id {:template (email-template "own")})
                  stored (stored-templates id)]
              (is (= foreign-template-message
                     (put! 400 id (partial mapv #(-> % (dissoc :template) (assoc :template_id other-id))))))
              (unchanged? id stored))))
        (testing "a handler that names its own template passes"
          (let [id     (create-with! card-id {:template (email-template "own")})
                stored (stored-templates id)]
            (testing "PUT of the body GET answered"
              (put! 200 id identity)
              (unchanged? id stored))
            (testing "PUT of its id without its content, which deletes it"
              (put! 200 id (partial mapv #(dissoc % :template)))
              (unchanged? id [[nil nil]]))))
        (testing "a handler copied from the other alert, with the content of its template, gets a copy of the template"
          (let [copied (-> (mt/user-http-request :crowberto :get 200 (format "notification/%d" other))
                           :handlers first (select-keys [:channel_type :template_id :template :recipients]))
                copy?  (fn [id]
                         (let [[[template-id subject]] (stored-templates id)]
                           (is (= "other" subject))
                           (is (not= other-id template-id))
                           (is (= before (stored-templates other)))))]
            (testing "premise: the copied handler holds the id and the content"
              (is (= [other-id other-id] [(:template_id copied) (:id (:template copied))])))
            (testing "POST /api/notification"
              (copy? (create-with! card-id copied)))
            (testing "PUT /api/notification/:id"
              (let [id (create-with! card-id {:template (email-template "own")})]
                (put! 200 id (partial mapv #(merge % (select-keys copied [:template_id :template]))))
                (copy? id)))))))))

(deftest stored-shared-template-is-left-alone-test
  (testing "An alert whose handler already names another alert's template takes an update that does not change that"
    (mt/with-model-cleanup [:model/Notification :model/ChannelTemplate]
      (mt/with-temp [:model/Card {card-id :id} {}]
        (let [other     (create-with! card-id {:template (email-template "other")})
              before    (stored-templates other)
              id        (create-with! card-id {})]
          (u.rec/with-unproven-write [:model/NotificationHandler] "a stored handler that no write makes any more"
            (t2/update! :model/NotificationHandler {:notification_id id} {:template_id (ffirst before)}))
          (mt/user-http-request :crowberto :put 200 (format "notification/%d" id)
                                (-> (put-body :crowberto id identity)
                                    (update :subscriptions (partial mapv #(assoc % :cron_schedule "0 0 10 * * ? *")))))
          (is (= "0 0 10 * * ? *" (t2/select-one-fn :cron_schedule :model/NotificationSubscription :notification_id id)))
          (is (= before (stored-templates id) (stored-templates other))))))))

(deftest unsaved-send-uses-a-stored-template-test
  (testing "POST /api/notification/send with the handler of a stored alert sends with that alert's template"
    (mt/with-model-cleanup [:model/Notification :model/ChannelTemplate]
      (notification.tu/with-card-notification
        [{{card-id :card_id} :payload} {}]
        (let [stored  (create-with! card-id {:template (email-template "Custom subject")})
              handler (-> (mt/user-http-request :crowberto :get 200 (format "notification/%d" stored))
                          :handlers first (select-keys [:channel_type :template_id :template :recipients]))
              rows    #(mapv t2/count [:model/Notification :model/NotificationHandler :model/ChannelTemplate])
              send!   (fn [handler]
                        (let [before (rows)
                              sent   (notification.tu/with-captured-channel-send!
                                       (is (= {:status "sent"}
                                              (mt/user-http-request :crowberto :post 200 "notification/send"
                                                                    (alert-body card-id {:handlers [handler]})))))]
                          (testing "and stores nothing"
                            (is (= before (rows))))
                          (map :subject (:channel/email sent))))]
          (testing "control: without a template the email has the default subject"
            (is (not= ["Custom subject"] (send! (dissoc handler :template :template_id)))))
          (testing "the handler as GET answers it"
            (is (= ["Custom subject"] (send! handler))))
          (testing "the handler with the id of the template alone"
            (is (= ["Custom subject"] (send! (dissoc handler :template))))))))))

;;; ------------------------------------------------ answers by kind ------------------------------------------------

(deftest rest-answers-of-failed-checks-test
  (testing "POST /api/notification answers a failed check with its status code and message"
    (mt/with-model-cleanup [:model/Notification]
      (mt/with-temp [:model/Card {card-id :id} {}]
        (let [handlers [(email-handler (user-recipient (mt/user->id :rasta)))]
              post     (fn [status body] (mt/user-http-request :rasta :post status "notification" body))]
          (testing "control: a write that passes every check"
            (is (pos-int? (:id (post 200 (alert-body card-id {:handlers handlers}))))))
          (testing "a 400 with the message of the failed check"
            (is (= "A notification can't set an internal id."
                   (post 400 (assoc (alert-body card-id {:handlers handlers}) :internal_id "probe")))))
          (testing "a 403 with the standard message"
            (is (= "You don't have permissions to do that."
                   (post 403 (alert-body card-id {:handlers [(email-handler (group-recipient (:id (perms/admin-group))))]})))))
          (testing "a 404 with the standard message"
            (is (= "Not found."
                   (post 404 (alert-body Integer/MAX_VALUE {:handlers handlers}))))))))))

;;; ------------------------------------------ the actor is the current user ------------------------------------------

(defn- seal-as!
  "The ex-data of the HTTP error of sealing `draft` with `user` bound as the current user (nil: no user), or `:sealed`."
  [user draft]
  (try (if user
         (mt/with-current-user (mt/user->id user) (notification.write/seal! draft))
         (notification.write/seal! draft))
       :sealed
       (catch clojure.lang.ExceptionInfo e
         (ex-data e))))

(deftest alert-writes-check-that-the-actor-is-the-current-user-test
  (testing "A draft built for Crowberto seals only with Crowberto bound as the current user"
    (mt/with-temp [:model/Card         {card-id :id} {}
                   :model/Notification {noti-id :id} {:payload_type :notification/card
                                                      :payload_id   1337
                                                      :creator_id   (mt/user->id :crowberto)}]
      (let [actor  (mt/with-current-user (mt/user->id :crowberto) (models.notification/current-viewer))
            body   {:payload_type  :notification/card
                    :creator_id    (mt/user->id :crowberto)
                    :payload       {:card_id card-id :send_condition :has_result :send_once false}
                    :subscriptions [{:type :notification-subscription/cron :cron_schedule daily-cron}]
                    :handlers      [{:channel_type :channel/email
                                     :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :crowberto)}]}]}
            drafts {"NotificationWrite" #(notification.api/create-draft body actor)
                    "CreatorChange"     #(notification.write/creator-change-draft actor {:id noti-id :payload {:card_id nil}}
                                                                                  (mt/user->id :rasta))}]
        (doseq [[type-name draft] drafts]
          (testing type-name
            (testing "control: with Crowberto bound"
              (is (= :sealed (seal-as! :crowberto (draft)))))
            (testing "with Rasta bound"
              (is (=? {:status-code 403
                       :failures    {:metabase.notification.delivery/actor-is-current-user {:current-user-id (mt/user->id :rasta)}}}
                      (seal-as! :rasta (draft)))))
            (testing "with no user bound"
              (is (=? {:status-code 403
                       :failures    {:metabase.notification.delivery/actor-is-current-user {:current-user-id nil}}}
                      (seal-as! nil (draft)))))))
        (testing "an actor whose admin flag differs from the bound user's"
          (let [actor (mt/with-current-user (mt/user->id :rasta) (models.notification/current-viewer))]
            (is (=? {:status-code 403
                     :failures    {:metabase.notification.delivery/actor-is-current-user {:current-user-id (mt/user->id :rasta)}}}
                    (seal-as! :rasta (notification.api/create-draft (assoc body :creator_id (mt/user->id :rasta))
                                                                    (assoc actor :is_superuser true)))))))))))

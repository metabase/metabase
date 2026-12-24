(ns metabase.notification.api.proof-subscription-write-checks-test
  "Checks that every dashboard-subscription write path (`POST /api/notification`, `PUT /api/notification/:id`,
  `POST /api/notification/send`) must run on the handlers, schedule and filter values it is given. Each test asserts
  the correct behavior: the request is refused with a 4xx, nothing is stored, and nothing is sent."
  (:require
   [clojure.test :refer :all]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.notification.test-util :as notification.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :test-users :notifications))

(def ^:private daily-cron "0 0 9 * * ? *")

(defn- venues-count-query []
  (let [mp (mt/metadata-provider)]
    (lib/aggregate (lib/query mp (lib.metadata/table mp (mt/id :venues))) (lib/count))))

(defn- user-recipient [user]
  {:type "notification-recipient/user" :user_id (mt/user->id user)})

(defn- raw-recipient [value]
  {:type "notification-recipient/raw-value" :details {:value value}})

(defn- email-handler [& recipients]
  {:channel_type "channel/email" :recipients (vec recipients)})

(defn- subscription-body
  "A `POST /api/notification` (or `/send`) body that sends the dashcard `dashcard-id` of `dash-id` to `handlers`."
  [{:keys [dash-id card-id dashcard-id]} handlers]
  {:payload_type  "notification/dashboard"
   :active        true
   :payload       {:dashboard_id                     dash-id
                   :parameters                       []
                   :skip_if_empty                    false
                   :dashboard_subscription_dashcards [{:card_id card-id :dashboard_card_id dashcard-id
                                                       :include_csv false :include_xls false}]}
   :subscriptions [{:type "notification-subscription/cron" :cron_schedule daily-cron}]
   :handlers      handlers})

(defn- request
  "Issue a request as `user` and return `{:status .. :body ..}` without asserting a status."
  [user method url body]
  (select-keys (mt/user-http-request-full-response user method url body) [:status :body]))

(defn- create! [user body] (request user :post "notification" body))

(defn- update!
  "`PUT` of the subscription `id` as `user` reads it, changed by `f`."
  [user id f]
  (let [url (str "notification/" id)]
    (request user :put url (-> (mt/user-http-request user :get 200 url)
                               (dissoc :creator :creator_id)
                               (update :subscriptions vec)
                               f))))

(defn- test-send!
  "`POST /api/notification/send` of `body` as `user`: the answer, with the messages sent, by channel type, as `:sent`."
  [user body]
  (let [response (atom nil)
        sent     (notification.tu/with-channel-fixtures [:channel/email :channel/slack]
                   (notification.tu/with-captured-channel-send!
                     (reset! response (request user :post "notification/send" body))))]
    (assoc @response :sent sent)))

(defn- subscription-count [dash-id]
  (t2/count :model/NotificationDashboard :dashboard_id dash-id))

(defn- channel-types [id]
  (t2/select-fn-set :channel_type :model/NotificationHandler :notification_id id))

(defn- do-with-dashboard!
  "Call `f` with `:dash-id`, `:card-id` and `:dashcard-id` of a dashboard in the root collection that holds one card (a
  count of venues), and `:id`, an email subscription to it that Rasta created with herself as the only recipient."
  [f]
  (notification.tu/with-notification-cleanup!
    (mt/with-temp [:model/Card          {card-id :id}     {:dataset_query (venues-count-query)}
                   :model/Dashboard     {dash-id :id}     {:parameters [{:id "p1" :name "P" :slug "p" :type "category"}]}
                   :model/DashboardCard {dashcard-id :id} {:dashboard_id dash-id :card_id card-id}]
      (let [ids                   {:dash-id dash-id :card-id card-id :dashcard-id dashcard-id}
            {:keys [status body]} (create! :rasta (subscription-body ids [(email-handler (user-recipient :rasta))]))]
        (testing "premise: Rasta may subscribe to the dashboard by email"
          (is (= 200 status) (pr-str body)))
        (f (assoc ids :id (:id body)))))))

(defn- refused?
  "Whether `response` is a refusal with `status` whose message matches `re`, so that it was refused for that reason."
  [status re response]
  (and (= status (:status response))
       (boolean (re-find re (pr-str (:body response))))))

;;; ------------------------------------------- webhooks for non-admins ---------------------------------------------

(deftest non-admin-cannot-attach-webhook-test
  (testing "A non-admin cannot add an admin-configured webhook to a dashboard subscription"
    (do-with-dashboard!
     (fn [{:keys [dash-id id] :as ids}]
       (mt/with-temp [:model/Channel {webhook-id :id} {:type    :channel/http
                                                       :details {:url "https://example.com/hook" :auth-method :none}}]
         (let [webhook {:channel_type "channel/http" :channel_id webhook-id}
               before  (subscription-count dash-id)]
           (testing "POST /api/notification"
             (is (refused? 400 #"cannot use an http channel" (create! :rasta (subscription-body ids [webhook]))))
             (is (= before (subscription-count dash-id))))
           (testing "PUT /api/notification/:id"
             (testing "control: an update that names no webhook is accepted"
               (is (= 200 (:status (update! :rasta id identity)))))
             (is (refused? 400 #"cannot use an http channel" (update! :rasta id #(update % :handlers conj webhook))))
             (is (= #{:channel/email} (channel-types id))))
           (testing "POST /api/notification/send"
             (testing "control: a test send by email is accepted"
               (let [{:keys [status sent]} (test-send! :rasta (subscription-body ids [(email-handler (user-recipient :rasta))]))]
                 (is (= 200 status))
                 (is (= 1 (count (:channel/email sent))))))
             (let [{:keys [status sent]} (test-send! :rasta (subscription-body ids [webhook]))]
               (is (= 403 status))
               (is (empty? sent))))))))))

;;; ------------------------------------------------ invalid schedule -----------------------------------------------

(deftest invalid-schedule-is-a-400-test
  (testing "A schedule that is missing a part, or is missing altogether, is a 400 and not a 500"
    (do-with-dashboard!
     (fn [{:keys [dash-id id] :as ids}]
       (let [body   (subscription-body ids [(email-handler (user-recipient :rasta))])
             before (subscription-count dash-id)]
         (doseq [[label subscriptions] {"a cron with no hour" [{:type "notification-subscription/cron" :cron_schedule "0 0 * * ? *"}]
                                        "no schedule"         []}]
           (testing label
             (testing "POST /api/notification"
               (is (refused? 400 #"schedule" (create! :rasta (assoc body :subscriptions subscriptions))))
               (is (= before (subscription-count dash-id))))
             (testing "PUT /api/notification/:id"
               (is (refused? 400 #"schedule" (update! :rasta id #(assoc % :subscriptions subscriptions))))
               (is (= [daily-cron] (t2/select-fn-vec :cron_schedule :model/NotificationSubscription :notification_id id)))))))))))

;;; -------------------------------------- parameters without the feature -------------------------------------------

(def ^:private known-parameter {:id "p1" :name "P" :slug "p" :type "category" :value ["a"]})

(defn- stored-parameter-ids [id]
  (mapv :id (t2/select-one-fn :parameters :model/NotificationDashboard
                              :id (t2/select-one-fn :payload_id :model/Notification :id id))))

(deftest subscription-parameters-need-the-feature-test
  (testing "Without `dashboard-subscription-filters`, the send path ignores a subscription's `parameters`, so a write
            that sets them is refused with a 400, as MCP `subscription_write` refuses it"
    (mt/with-premium-features #{}
      (do-with-dashboard!
       (fn [{:keys [dash-id id] :as ids}]
         (let [body   (assoc-in (subscription-body ids [(email-handler (user-recipient :rasta))])
                                [:payload :parameters] [known-parameter])
               before (subscription-count dash-id)]
           (testing "POST /api/notification"
             (is (= 400 (:status (create! :rasta body))))
             (is (= before (subscription-count dash-id))))
           (testing "PUT /api/notification/:id"
             (is (= 400 (:status (update! :rasta id #(assoc-in % [:payload :parameters] [known-parameter])))))
             (is (= [] (stored-parameter-ids id))))
           (testing "POST /api/notification/send"
             (is (= 400 (:status (test-send! :rasta body)))))))))))

;;; ------------------------------------------------ empty recipients -----------------------------------------------

(deftest empty-recipient-list-is-refused-test
  (testing "An email handler with no recipients delivers to nobody; it is refused with a 400, as MCP
            `subscription_write` refuses an empty recipient list"
    (do-with-dashboard!
     (fn [{:keys [dash-id id] :as ids}]
       (let [body   (subscription-body ids [(email-handler)])
             before (subscription-count dash-id)]
         (testing "POST /api/notification"
           (is (= 400 (:status (create! :rasta body))))
           (is (= before (subscription-count dash-id))))
         (testing "PUT /api/notification/:id"
           (is (= 400 (:status (update! :rasta id #(assoc % :handlers [(email-handler)]))))))
         (testing "POST /api/notification/send"
           (is (= 400 (:status (test-send! :rasta body))))))))))

;;; ------------------------------------------- a channel and its type ----------------------------------------------

(deftest channel-must-be-of-its-channel-type-test
  (testing "A handler of a subscription names a channel of its own type, on create, update and the test send. An admin
            makes the requests, so the right to write channels is not the cause."
    (do-with-dashboard!
     (fn [{:keys [dash-id id] :as ids}]
       (mt/with-temp [:model/Channel {slack-id :id}   {:type :channel/slack :details {:url "https://example.com"}}
                      :model/Channel {webhook-id :id} {:type    :channel/http
                                                       :details {:url "https://example.com/hook" :auth-method :none}}]
         (let [before (subscription-count dash-id)]
           (doseq [[label handler] {"a webhook handler that names a Slack channel"
                                    {:channel_type "channel/http" :channel_id slack-id}
                                    "an email handler that names a webhook"
                                    (assoc (email-handler (user-recipient :crowberto)) :channel_id webhook-id)}]
             (testing label
               (testing "POST /api/notification"
                 (is (refused? 400 #"handler cannot send through" (create! :crowberto (subscription-body ids [handler]))))
                 (is (= before (subscription-count dash-id))))
               (testing "PUT /api/notification/:id"
                 (is (refused? 400 #"handler cannot send through" (update! :crowberto id #(update % :handlers conj handler))))
                 (is (= [nil] (t2/select-fn-vec :channel_id :model/NotificationHandler :notification_id id))))
               (testing "POST /api/notification/send"
                 (let [response (test-send! :crowberto (subscription-body ids [handler]))]
                   (is (refused? 400 #"handler cannot send through" response))
                   (is (empty? (:sent response)))))))))))))

(defn- fits-type?
  "Whether the handler `handler-id` stores only recipients that its stored channel type sends to: an email handler users
  and email addresses, a Slack handler names that are not email addresses."
  [handler-id]
  (let [channel-type (t2/select-one-fn :channel_type :model/NotificationHandler :id handler-id)]
    (every? (fn [{:keys [type details]}]
              (case channel-type
                :channel/email (or (= :notification-recipient/user type) (u/email? (:value details)))
                :channel/slack (and (= :notification-recipient/raw-value type) (not (u/email? (:value details))))))
            (t2/select :model/NotificationRecipient :notification_handler_id handler-id))))

(defn- do-with-slack-subscription!
  "Call `f` with the ids of [[do-with-dashboard!]], where `:id` is a subscription of Rasta's that posts to #general, and
  `:handler`, its handler as Rasta reads it."
  [f]
  (do-with-dashboard!
   (fn [ids]
     (let [{:keys [status body]} (create! :rasta (subscription-body ids [{:channel_type "channel/slack"
                                                                          :recipients   [(raw-recipient "#general")]}]))
           handler               (first (:handlers body))]
       (testing "premise: the subscription has one handler, a Slack handler that posts to #general"
         (is (= 200 status))
         (is (= #{:channel/slack} (channel-types (:id body))))
         (is (fits-type? (:id handler))))
       (f (assoc ids :id (:id body) :handler handler))))))

(deftest update-leaves-no-handler-whose-type-disagrees-with-its-recipients-test
  (testing "PUT /api/notification/:id that names a Slack handler's id with `channel_type \"channel/email\"` and email
            recipients either is refused or leaves an email handler; it stores no email addresses on a Slack handler"
    (do-with-slack-subscription!
     (fn [{:keys [id handler]}]
       (testing "control: an update of the Slack handler as a Slack handler is accepted"
         (is (= 200 (:status (update! :rasta id #(assoc-in % [:subscriptions 0 :cron_schedule] "0 0 10 * * ? *"))))))
       (let [{:keys [status]} (update! :rasta id #(assoc % :handlers [(assoc handler
                                                                             :channel_type "channel/email"
                                                                             :recipients [(user-recipient :lucky)
                                                                                          (raw-recipient "outsider@example.com")])]))]
         (testing (str "the request answered " status "; the handlers' types and recipients agree")
           (is (every? fits-type? (t2/select-pks-vec :model/NotificationHandler :notification_id id)))))))))

(deftest update-that-changes-only-the-type-of-a-handler-test
  (testing "PUT /api/notification/:id that changes the channel type of a stored handler, and sends its stored recipients
            back as they were read or leaves them out, either is refused or leaves no recipient of the old type"
    (doseq [[label change] {"the recipients are sent back with their ids" #(assoc % :channel_type "channel/email")
                            "the recipients are left out"                 #(-> % (dissoc :recipients)
                                                                               (assoc :channel_type "channel/email"))}]
      (testing label
        (do-with-slack-subscription!
         (fn [{:keys [id handler]}]
           (let [{:keys [status]} (update! :rasta id #(assoc % :handlers [(change handler)]))]
             (testing (str "the request answered " status "; the handlers' types and recipients agree")
               (is (every? fits-type? (t2/select-pks-vec :model/NotificationHandler :notification_id id)))))))))))

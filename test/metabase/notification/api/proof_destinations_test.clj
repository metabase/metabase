(ns metabase.notification.api.proof-destinations-test
  "What the destinations of an alert or a dashboard subscription must be, on `POST /api/notification`,
  `PUT /api/notification/:id` and `POST /api/notification/send`. Each test asserts the correct behavior: a request that
  names a destination that cannot work is refused, nothing is stored, and nothing is sent."
  (:require
   [clojure.test :refer :all]
   [metabase.channel.settings :as channel.settings]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.notification.test-util :as notification.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :test-users :notifications))

(defn- venues-count-query []
  (let [mp (mt/metadata-provider)]
    (lib/aggregate (lib/query mp (lib.metadata/table mp (mt/id :venues))) (lib/count))))

(defn- raw-recipient [value]
  {:type "notification-recipient/raw-value" :details {:value value}})

(defn- email-handler [& recipients]
  {:channel_type "channel/email" :recipients (vec recipients)})

(defn- slack-handler [channel-name]
  {:channel_type "channel/slack" :recipients [(raw-recipient channel-name)]})

(def ^:private rasta-by-email (email-handler (raw-recipient "rasta@metabase.com")))

(defmacro ^:private with-slack [& body]
  `(mt/with-dynamic-fn-redefs [channel.settings/slack-configured?                  (constantly true)
                               channel.settings/slack-cached-channels-and-usernames
                               (constantly {:channels [{:display-name "#data-team" :name "data-team" :id "C123"}]})]
     ~@body))

(defn- status [user method url body]
  (:status (mt/user-http-request-full-response user method url body)))

(defn- do-with-each-kind!
  "For an alert and for a dashboard subscription, call `f` with `:body`, a function from handlers to the body of a create
  request; `:id`, the id of one that Crowberto made with [[rasta-by-email]]; and `:stored-count`, a function that counts
  the stored ones."
  [f]
  (notification.tu/with-notification-cleanup!
    (mt/with-temp [:model/Card          {card-id :id}     {:dataset_query (venues-count-query)}
                   :model/Dashboard     {dash-id :id}     {}
                   :model/DashboardCard {dashcard-id :id} {:dashboard_id dash-id :card_id card-id}]
      (doseq [[kind payload-type payload stored-count]
              [["an alert" "notification/card" {:card_id card-id :send_condition "has_result" :send_once false}
                #(t2/count :model/NotificationCard :card_id card-id)]
               ["a dashboard subscription" "notification/dashboard"
                {:dashboard_id                     dash-id
                 :parameters                       []
                 :skip_if_empty                    false
                 :dashboard_subscription_dashcards [{:card_id card-id :dashboard_card_id dashcard-id}]}
                #(t2/count :model/NotificationDashboard :dashboard_id dash-id)]]]
        (testing kind
          (let [body (fn [handlers]
                       {:payload_type  payload-type
                        :active        true
                        :payload       payload
                        :subscriptions [{:type "notification-subscription/cron" :cron_schedule "0 0 9 * * ? *"}]
                        :handlers      handlers})]
            (f {:body         body
                :id           (:id (mt/user-http-request :crowberto :post 200 "notification" (body [rasta-by-email])))
                :stored-count stored-count})))))))

(defn- put-handlers!
  "The status of Crowberto's `PUT` of the notification `id` as he reads it, with `(f handlers)` as its handlers."
  [id f]
  (let [url (str "notification/" id)]
    (status :crowberto :put url (-> (mt/user-http-request :crowberto :get 200 url)
                                    (dissoc :creator :creator_id)
                                    (update :handlers (fn [handlers] (f (mapv #(update % :recipients vec) handlers))))))))

(defn- answers!
  "The statuses of the create, the update and the unsaved send that name `handler`."
  [{:keys [body id]} handler]
  {:create (status :crowberto :post "notification" (body [handler]))
   :update (put-handlers! id #(conj % handler))
   :send   (status :crowberto :post "notification/send" (body [handler]))})

(def ^:private accepted {:create 200 :update 200 :send 200})

(defn- check-refused!
  "Assert that `handler` is refused with a 4xx on every path, that nothing is stored, and that nothing is sent."
  [{:keys [id stored-count] :as kind} handler]
  (let [handlers #(t2/select-fn-set :id :model/NotificationHandler :notification_id id)
        before   [(stored-count) (handlers)]
        answers  (atom nil)
        sent     (notification.tu/with-captured-channel-send!
                   (reset! answers (answers! kind handler)))
        ;; the confirmation of the alert that `:id` names, which can go out late
        sent     (update sent :channel/email (partial remove #(= "You set up an alert" (:subject %))))]
    (doseq [[path code] @answers]
      (testing (name path)
        (is (<= 400 code 499))))
    (is (= before [(stored-count) (handlers)]) "nothing is stored")
    (is (every? empty? (vals sent)) "nothing is sent")))

(deftest slack-destination-needs-slack-configured-test
  (testing "A Slack destination is refused when Slack is no longer connected and Metabase still has its list of channels"
    (with-slack
      (do-with-each-kind!
       (fn [kind]
         (mt/with-dynamic-fn-redefs [channel.settings/slack-configured? (constantly false)]
           (check-refused! kind (slack-handler "#data-team")))
         (testing "control: with Slack connected"
           (notification.tu/with-captured-channel-send!
             (is (= accepted (answers! kind (slack-handler "#data-team")))))))))))

(deftest blank-slack-channel-is-refused-test
  (testing "A Slack destination with a blank channel name is refused"
    (with-slack
      (do-with-each-kind!
       (fn [kind]
         (doseq [channel ["" " "]]
           (testing (pr-str channel)
             (check-refused! kind (slack-handler channel))))
         (testing "control: a channel name"
           (notification.tu/with-captured-channel-send!
             (is (= accepted (answers! kind (slack-handler "#data-team")))))))))))

(deftest changed-recipient-that-keeps-its-id-is-checked-test
  (testing "PUT /api/notification/:id that keeps the id of a stored email recipient and changes its address to a text that
            is no email address is refused"
    (do-with-each-kind!
     (fn [{:keys [id]}]
       (let [put!    (fn [address]
                       (put-handlers! id #(assoc-in % [0 :recipients 0 :details :value] address)))
             address #(t2/select-one-fn (comp :value :details) :model/NotificationRecipient
                                        :notification_handler_id (t2/select-one-pk :model/NotificationHandler :notification_id id))]
         (testing "control: another email address is stored"
           (is (= 200 (put! "lucky@metabase.com")))
           (is (= "lucky@metabase.com" (address))))
         (is (= 400 (put! "not an address")))
         (is (= "lucky@metabase.com" (address))))))))

(deftest references-to-missing-rows-are-refused-test
  (testing "A request that names a webhook, a question or a dashboard that does not exist is a 4xx and not a 500"
    (do-with-each-kind!
     (fn [{:keys [body] :as kind}]
       (testing "a webhook"
         (check-refused! kind {:channel_type "channel/http" :channel_id Integer/MAX_VALUE}))
       (testing "a question or a dashboard"
         (let [missing (update (body [rasta-by-email]) :payload
                               #(cond-> %
                                  (:card_id %)      (assoc :card_id Integer/MAX_VALUE)
                                  (:dashboard_id %) (assoc :dashboard_id Integer/MAX_VALUE)))]
           (doseq [url ["notification" "notification/send"]]
             (testing (str "POST /api/" url)
               (notification.tu/with-captured-channel-send!
                 (is (<= 400 (status :crowberto :post url missing) 499)))))))
       (testing "a question on the dashboard's list"
         (when (= "notification/dashboard" (:payload_type (body [])))
           (doseq [url ["notification" "notification/send"]]
             (testing (str "POST /api/" url)
               (notification.tu/with-captured-channel-send!
                 (is (<= 400
                         (status :crowberto :post url
                                 (assoc-in (body [rasta-by-email])
                                           [:payload :dashboard_subscription_dashcards 0 :card_id] Integer/MAX_VALUE))
                         499)))))))))))

(deftest recipient-that-names-nobody-is-refused-test
  (testing "An email destination whose one recipient names neither a user nor an address is refused"
    (do-with-each-kind!
     (fn [kind]
       (testing "control: a recipient that names a user"
         (notification.tu/with-captured-channel-send!
           (is (= accepted (answers! kind (email-handler {:type "notification-recipient/user" :user_id (mt/user->id :lucky)}))))))
       (check-refused! kind (email-handler {:type "notification-recipient/user"}))))))

(deftest update-adds-no-template-of-another-type-test
  (testing "PUT /api/notification/:id refuses to give an alert's destination a template of another channel type"
    (notification.tu/with-card-notification
      [{id :id} {:handlers [(notification.tu/email-handler [(mt/user->id :crowberto)])]}]
      (let [put!      (fn [template] (put-handlers! id #(assoc-in % [0 :template] template)))
            templates #(t2/select-fn-vec :template_id :model/NotificationHandler :notification_id id)]
        (is (<= 400 (put! {:name "Slack" :channel_type "channel/slack"}) 499))
        (is (= [nil] (templates)))
        (testing "control: an email template of an email destination"
          (is (= 200 (put! {:name         "Email"
                            :channel_type "channel/email"
                            :details      {:type "email/handlebars-text" :subject "Subject" :body "Body"}})))
          (is (= 1 (count (remove nil? (templates))))))))))

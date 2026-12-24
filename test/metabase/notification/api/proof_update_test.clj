(ns metabase.notification.api.proof-update-test
  "What `PUT /api/notification/:id` and the admin's bulk endpoint must refuse, and what they must leave as it is stored,
  for alerts and dashboard subscriptions. Each test asserts the correct behavior."
  (:require
   [clojure.test :refer :all]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.mcp.v2.registry :as registry]
   [metabase.mcp.v2.test-util :as v2.tu]
   [metabase.mcp.v2.tools.alert :as tools.alert]
   [metabase.mcp.v2.tools.subscription :as tools.subscription]
   [metabase.notification.api.notification :as api.notification]
   [metabase.notification.test-util :as notification.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(comment tools.alert/keep-me tools.subscription/keep-me)

(use-fixtures :once (fixtures/initialize :test-users-personal-collections :notifications))

(def ^:private daily-cron "0 0 9 * * ? *")

(defn- venues-count-query []
  (let [mp (mt/metadata-provider)]
    (lib/aggregate (lib/query mp (lib.metadata/table mp (mt/id :venues))) (lib/count))))

(defn- user-recipient [user]
  {:type "notification-recipient/user" :user_id (mt/user->id user)})

(defn- email-handler [& users]
  {:channel_type "channel/email" :recipients (mapv user-recipient users)})

(defn- alert-body
  ([card-id] (alert-body card-id {}))
  ([card-id payload]
   {:payload_type  "notification/card"
    :active        true
    :payload       (merge {:card_id card-id :send_condition "has_result" :send_once false} payload)
    :subscriptions [{:type "notification-subscription/cron" :cron_schedule daily-cron}]
    :handlers      [(email-handler :rasta)]}))

(defn- subscription-body [dash-id card-id dashcard-id]
  {:payload_type  "notification/dashboard"
   :active        true
   :payload       {:dashboard_id                     dash-id
                   :parameters                       []
                   :skip_if_empty                    false
                   :dashboard_subscription_dashcards [{:card_id card-id :dashboard_card_id dashcard-id}]}
   :subscriptions [{:type "notification-subscription/cron" :cron_schedule daily-cron}]
   :handlers      [(email-handler :rasta)]})

(defn- answer [user method url body]
  ((juxt :status :body) (mt/user-http-request-full-response user method url body)))

(defn- create! [user body]
  (:id (mt/user-http-request user :post 200 "notification" body)))

(defn- put!
  "The `[status body]` of `user`'s `PUT` of the notification `id` as the user reads it, changed by `f`."
  [user id f]
  (let [url (str "notification/" id)]
    (answer user :put url (-> (mt/user-http-request user :get 200 url)
                              (dissoc :creator :creator_id)
                              (update :subscriptions vec)
                              (update :handlers vec)
                              f))))

(defn- stored [column id]
  (t2/select-one-fn column :model/Notification :id id))

(defn- stored-card-settings [id]
  (into {} (t2/select-one [:model/NotificationCard :card_id :send_condition :send_once] :id (stored :payload_id id))))

(defn- stored-crons [id]
  (t2/select-fn-vec :cron_schedule :model/NotificationSubscription :notification_id id))

(defn- stored-recipients [id]
  (t2/select-fn-set (juxt :id :user_id (comp :value :details)) :model/NotificationRecipient
                    :notification_handler_id [:in (t2/select-pks-set :model/NotificationHandler :notification_id id)]))

(defn- stored-user-ids [id]
  (into #{} (keep second) (stored-recipients id)))

(defn- do-with-each-kind!
  "For an alert and for a dashboard subscription, call `f` with the body of a create request."
  [f]
  (notification.tu/with-notification-cleanup!
    (mt/with-temp [:model/Card          {card-id :id}     {:dataset_query (venues-count-query)}
                   :model/Dashboard     {dash-id :id}     {:parameters [{:id "p1" :name "P" :slug "p" :type "category"}]}
                   :model/DashboardCard {dashcard-id :id} {:dashboard_id dash-id :card_id card-id}]
      (doseq [[kind body] [["an alert" (alert-body card-id)]
                           ["a dashboard subscription" (subscription-body dash-id card-id dashcard-id)]]]
        (testing kind
          (f body))))))

;;; ------------------------------------------------- schedules ------------------------------------------------------

(deftest alert-schedule-must-fire-test
  (testing "An alert whose schedule parses and never fires is refused"
    (notification.tu/with-notification-cleanup!
      (mt/with-temp [:model/Card {card-id :id} {}]
        (let [with-cron #(assoc-in % [:subscriptions 0 :cron_schedule] %2)
              never     "0 0 0 31 2 ? *"]
          (testing "control: February 29, which comes every four years"
            (is (= 200 (first (answer :rasta :post "notification" (with-cron (alert-body card-id) "0 0 0 29 2 ? *"))))))
          (testing "POST /api/notification with February 31"
            (let [before (t2/count :model/NotificationCard :card_id card-id)]
              (is (= 400 (first (answer :rasta :post "notification" (with-cron (alert-body card-id) never)))))
              (is (= before (t2/count :model/NotificationCard :card_id card-id)))))
          (testing "PUT /api/notification/:id with February 31"
            (let [id (create! :rasta (alert-body card-id))]
              (is (= 400 (first (put! :rasta id #(with-cron % never)))))
              (is (= [daily-cron] (stored-crons id))))))))))

(deftest subscription-with-any-migrated-schedule-can-be-turned-off-test
  (testing "A dashboard subscription can be left by its last recipient, and turned off by its creator, with each kind of
            schedule that the migration of dashboard subscriptions writes"
    (doseq [[label cron] {"hourly"                             "0 0 * * * ? *"
                          "daily"                              "0 0 9 * * ? *"
                          "weekly"                             "0 0 9 ? * 2 *"
                          "weekly, with no hour"               "0 0 * ? * 2 *"
                          "monthly, on the first day"          "0 0 9 1 * ? *"
                          "monthly, on the 15th"               "0 0 9 15 * ? *"
                          "monthly, on the 15th, with no hour" "0 0 * 15 * ? *"
                          "monthly, on the last day"           "0 0 9 L * ? *"
                          "monthly, on the first Monday"       "0 0 9 ? * 2#1 *"
                          "monthly, on the last Monday"        "0 0 9 ? * 2L *"}]
      (testing label
        (notification.tu/with-dashboard-notification
          [{id :id} {:notification  {:creator_id (mt/user->id :rasta)}
                     :subscriptions [{:type :notification-subscription/cron :cron_schedule cron}]
                     :handlers      [(notification.tu/email-handler [(mt/user->id :rasta)])]}]
          (testing "premise: the schedule is stored"
            (is (= [cron] (stored-crons id))))
          (is (= 204 (first (answer :rasta :post (format "notification/%d/unsubscribe" id) {}))))
          (is (= #{} (stored-user-ids id)))
          (is (= 200 (first (put! :rasta id #(assoc % :active false)))))
          (is (false? (stored :active id))))))))

;;; ------------------------------------------- what an update leaves out ----------------------------------------------

(deftest update-without-recipients-keeps-them-test
  (testing "PUT /api/notification/:id keeps the recipients of a stored handler whose entry has no `recipients`"
    (do-with-each-kind!
     (fn [body]
       (let [id     (create! :rasta (update-in body [:handlers 0 :recipients] conj
                                               {:type "notification-recipient/raw-value" :details {:value "someone@example.com"}}))
             before (stored-recipients id)]
         (testing "premise: both recipients are stored"
           (is (= 2 (count before))))
         (is (= 200 (first (put! :rasta id #(update % :handlers (partial mapv (fn [h] (dissoc h :recipients))))))))
         (is (= before (stored-recipients id))))))))

(deftest new-handler-without-recipients-is-refused-test
  (testing "PUT /api/notification/:id with a handler that has neither an id nor recipients is refused: it replaces the
            stored handler by one that sends to nobody"
    (do-with-each-kind!
     (fn [body]
       (let [id (create! :rasta body)]
         (is (= 400 (first (put! :rasta id #(update % :handlers (partial mapv (fn [h] (dissoc h :recipients :id))))))))
         (is (= #{(mt/user->id :rasta)} (stored-user-ids id))))))))

(deftest update-without-active-keeps-it-test
  (testing "PUT /api/notification/:id leaves `active` as it is stored when the request does not name it"
    (do-with-each-kind!
     (fn [body]
       (doseq [active? [true false]]
         (testing (str "stored as " active?)
           (let [id (create! :rasta (assoc body :active active?))]
             (is (= 200 (first (put! :rasta id #(-> (dissoc % :active)
                                                    (assoc-in [:subscriptions 0 :cron_schedule] "0 0 10 * * ? *"))))))
             (is (= ["0 0 10 * * ? *"] (stored-crons id)))
             (is (= active? (stored :active id))))))))))

(deftest update-without-skip-if-empty-keeps-it-test
  (testing "PUT /api/notification/:id leaves a subscription's `skip_if_empty` (\"Don't send if there aren't results\") as
            it is stored when the request does not name it"
    (doseq [skip? [true false]]
      (testing (str "stored as " skip?)
        (notification.tu/with-dashboard-notification
          [{id :id} {:notification           {:creator_id (mt/user->id :rasta)}
                     :notification-dashboard {:skip_if_empty skip?}
                     :subscriptions          [{:type :notification-subscription/cron :cron_schedule daily-cron}]
                     :handlers               [(notification.tu/email-handler [(mt/user->id :rasta)])]}]
          (is (= 200 (first (put! :rasta id #(-> (assoc % :active false) (update :payload dissoc :skip_if_empty))))))
          (is (false? (stored :active id)))
          (is (= skip? (t2/select-one-fn :skip_if_empty :model/NotificationDashboard :id (stored :payload_id id)))))))))

(deftest alert-with-a-stored-mismatched-handler-can-be-turned-off-test
  (testing "An alert whose stored email handler names a webhook, which an earlier version accepted, takes the update that
            turns it off"
    (mt/with-temp [:model/Channel {webhook-id :id} {:type    :channel/http
                                                    :details {:url "https://example.com/webhook" :auth-method "none"}}]
      (doseq [[label stored] {"control: a handler in the present shape" {}
                              "an email handler that names a webhook"   {:channel_id webhook-id}}]
        (testing label
          (notification.tu/with-card-notification
            [{id :id} {:notification {:creator_id (mt/user->id :rasta)}
                       :handlers     [(notification.tu/email-handler [(mt/user->id :rasta)])]}]
            (when (seq stored)
              (t2/update! (t2/table-name :model/NotificationHandler) {:notification_id id} stored))
            (let [[status answer] (put! :rasta id #(assoc % :active false))]
              (is (= 200 status) (pr-str answer))
              (is (false? (t2/select-one-fn :active :model/Notification :id id))))))))))

(deftest alert-with-a-stored-template-of-another-type-can-be-turned-off-test
  (testing "An alert whose stored Slack handler has an email template, which an earlier version accepted, takes the
            update that turns it off"
    (mt/with-temp [:model/ChannelTemplate {template-id :id} notification.tu/channel-template-email-with-handlebars-body]
      (doseq [[label template] {"control: no template" nil "an email template" template-id}]
        (testing label
          (notification.tu/with-card-notification
            [{id :id} {:handlers [(notification.tu/slack-handler)]}]
            (when template
              (t2/update! (t2/table-name :model/NotificationHandler) {:notification_id id} {:template_id template}))
            (let [[status body] (put! :crowberto id #(assoc % :active false))]
              (is (= 200 status) (pr-str body))
              (is (false? (stored :active id))))))))))

(deftest update-of-only-the-question-is-stored-test
  (testing "PUT /api/notification/:id with another card_id stores the new question"
    (mt/with-temp [:model/Card {new-id :id} {}]
      (doseq [[label changes] {"control: when send_once changes too" {:card_id new-id :send_once true}
                               "when nothing else changes"           {:card_id new-id}}]
        (testing label
          (notification.tu/with-card-notification [{id :id payload-id :payload_id} {}]
            (let [[status] (put! :crowberto id #(update % :payload (fn [payload] (-> payload (dissoc :card) (merge changes)))))]
              (is (= 200 status))
              (is (= new-id (t2/select-one-fn :card_id :model/NotificationCard :id payload-id))))))))))

;;; -------------------------------------------- what an update may not change ------------------------------------------

(deftest update-of-a-goal-alert-to-a-question-without-a-goal-line-test
  (testing "PUT /api/notification/:id that moves a goal alert to a question with no goal line is refused"
    (notification.tu/with-notification-cleanup!
      (let [goal-chart {:display                :line
                        :visualization_settings {:graph.show_goal true :graph.goal_value 10}}]
        (mt/with-temp [:model/Card {goal-id :id}  goal-chart
                       :model/Card {other-id :id} goal-chart
                       :model/Card {table-id :id} {:display :table}]
          (let [create #(create! :crowberto (alert-body goal-id {:send_condition "goal_above"}))
                ;; send_once changes too: an update that changes only the question is stored in no case
                move!  (fn [id card-id]
                         (first (put! :crowberto id #(update % :payload (fn [payload]
                                                                          (-> (dissoc payload :card)
                                                                              (assoc :card_id card-id :send_once true)))))))]
            (testing "control: a move to another question with a goal line is stored"
              (let [id (create)]
                (is (= 200 (move! id other-id)))
                (is (= {:card_id other-id :send_condition :goal_above :send_once true} (stored-card-settings id)))))
            (testing "a move to a question with no goal line is refused, and nothing is stored"
              (let [id (create)]
                (is (= 400 (move! id table-id)))
                (is (= {:card_id goal-id :send_condition :goal_above :send_once false} (stored-card-settings id)))))))))))

(deftest update-keeps-the-payload-type-test
  (testing "PUT /api/notification/:id refuses to change a notification into another type, and keeps what it sends"
    (do-with-each-kind!
     (fn [body]
       (let [id     (create! :crowberto body)
             before ((juxt :payload_type :payload_id) (t2/select-one :model/Notification :id id))]
         (testing "control: an update with the stored type"
           (is (= 200 (first (put! :crowberto id identity)))))
         (is (= 400 (first (put! :crowberto id #(-> % (dissoc :payload :payload_id) (assoc :payload_type "notification/testing"))))))
         (is (= before ((juxt :payload_type :payload_id) (t2/select-one :model/Notification :id id)))))))))

(deftest update-keeps-the-dashboard-of-a-subscription-test
  (testing "PUT /api/notification/:id refuses to move a subscription to another dashboard"
    (mt/with-temp [:model/Dashboard {other-id :id} {}]
      (notification.tu/with-dashboard-notification
        [{id :id {dash-id :dashboard_id} :payload} {:notification  {:creator_id (mt/user->id :rasta)}
                                                    :subscriptions [{:type :notification-subscription/cron :cron_schedule daily-cron}]
                                                    :handlers      [(notification.tu/email-handler [(mt/user->id :rasta)])]}]
        (testing "control: an update with the stored dashboard"
          (is (= 200 (first (put! :rasta id identity)))))
        (is (= 400 (first (put! :rasta id #(assoc-in % [:payload :dashboard_id] other-id)))))
        (is (= dash-id (t2/select-one-fn :dashboard_id :model/NotificationDashboard :id (stored :payload_id id))))))))

(deftest refused-schedule-changes-nothing-test
  (testing "PUT /api/notification/:id of a subscription with a schedule that is refused changes no other part either"
    (notification.tu/with-dashboard-notification
      [{id :id} {:notification  {:creator_id (mt/user->id :rasta)}
                 :subscriptions [{:type :notification-subscription/cron :cron_schedule daily-cron}]
                 :handlers      [(notification.tu/email-handler [(mt/user->id :rasta)])]}]
      (let [change (fn [cron] #(-> % (assoc :active false) (assoc-in [:subscriptions 0 :cron_schedule] cron)))
            state  #(hash-map :active (stored :active id) :crons (stored-crons id))]
        (is (= 400 (first (put! :rasta id (change "0 0 9 10 * ? *")))))
        (is (= {:active true :crons [daily-cron]} (state)))
        (testing "control: the same update with a schedule that is accepted"
          (is (= 200 (first (put! :rasta id (change "0 0 10 * * ? *")))))
          (is (= {:active false :crons ["0 0 10 * * ? *"]} (state))))))))

(deftest update-with-the-handler-id-of-another-alert-test
  (testing "PUT /api/notification/:id that names the id of another person's handler leaves that handler alone"
    (do-with-each-kind!
     (fn [body]
       (let [own       (create! :rasta body)
             other     (create! :crowberto (assoc body :handlers [(email-handler :crowberto)]))
             other-id  (t2/select-one-pk :model/NotificationHandler :notification_id other)
             before    (stored-recipients other)
             [status]  (put! :rasta own #(assoc % :handlers [(assoc (email-handler :rasta :lucky) :id other-id)]))]
         (testing (str "the request answered " status)
           (is (= before (stored-recipients other)))
           (is (= other (t2/select-one-fn :notification_id :model/NotificationHandler :id other-id)))))))))

;;; ------------------------------------------------ the creator -------------------------------------------------------

(def ^:private creator-changes
  "Each path by which an admin changes the creator, as `[path (fn [id creator-id])]`, which returns the status."
  [["POST /api/notification/admin/bulk change-creator"
    (fn [id creator-id]
      (first (answer :crowberto :post "notification/admin/bulk"
                     {:notification_ids [id] :action "change-creator" :creator_id creator-id})))]
   ["PUT /api/notification/:id"
    (fn [id creator-id]
      (first (put! :crowberto id #(assoc % :creator_id creator-id))))]])

(deftest change-of-creator-refuses-an-inactive-admin-test
  (testing "An inactive admin is refused as the new creator, although an admin may read everything"
    (mt/with-temp [:model/User {inactive-id :id} {:is_active false :is_superuser true}
                   :model/User {active-id :id}   {:is_superuser true}]
      (do-with-each-kind!
       (fn [body]
         (doseq [[path change-creator!] creator-changes]
           (testing path
             (let [id (create! :crowberto body)]
               (is (= 400 (change-creator! id inactive-id)))
               (is (= (mt/user->id :crowberto) (stored :creator_id id)))
               (testing "control: an active admin is accepted"
                 (is (= 200 (change-creator! id active-id)))
                 (is (= active-id (stored :creator_id id))))))))))))

(deftest bulk-change-of-creator-changes-all-or-none-test
  (testing "POST /api/notification/admin/bulk change-creator over an alert that the new creator can read, and one that
            the new creator cannot, is refused and changes neither"
    (notification.tu/with-notification-cleanup!
      (mt/with-temp [:model/Card {readable :id} {}
                     :model/Card {hidden :id}   {:collection_id (t2/select-one-pk :model/Collection
                                                                                  :personal_owner_id (mt/user->id :crowberto))}]
        (let [ids      (mapv #(create! :crowberto (alert-body %)) [readable hidden])
              change!  #(first (answer :crowberto :post "notification/admin/bulk"
                                       {:notification_ids % :action "change-creator" :creator_id (mt/user->id :rasta)}))
              creators #(mapv (partial stored :creator_id) ids)
              admin    (mt/user->id :crowberto)]
          (testing "premise: Rasta cannot read the question of the second alert"
            (mt/user-http-request :rasta :get 403 (str "card/" hidden)))
          (is (= 400 (change! ids)))
          (is (= [admin admin] (creators)))
          (testing "control: the readable alert alone changes"
            (is (= 200 (change! [(first ids)])))
            (is (= (mt/user->id :rasta) (first (creators))))))))))

;;; ----------------------------------------------- the internal id ----------------------------------------------------

(deftest update-stores-no-internal-id-test
  (testing "PUT /api/notification/:id stores no internal_id, the key by which Metabase finds its own system notifications"
    ;; the model drops `:internal_id` after a select, so this reads the table
    (let [internal-id #(:internal_id (t2/query-one {:select [:internal_id] :from [:notification] :where [:= :id %]}))]
      (do-with-each-kind!
       (fn [body]
         (doseq [[label change] {"alone"                                 {}
                                 "with a change that writes the same row" {:active false}}]
           (testing label
             (let [id (create! :rasta body)]
               (testing "control: the update without an internal_id is accepted"
                 (is (= 200 (first (put! :rasta id identity)))))
               (put! :rasta id #(merge % change {:internal_id (str "system-event/not-seeded-yet-" id)}))
               (is (nil? (internal-id id)))))))))))

(deftest send-refuses-an-internal-id-test
  (testing "POST /api/notification/send refuses an internal_id as a mistake in the request, a 4xx and not a 500"
    (do-with-each-kind!
     (fn [body]
       (notification.tu/with-captured-channel-send!
         (testing "control: the same body without it"
           (is (= 200 (first (answer :rasta :post "notification/send" body)))))
         (is (<= 400 (first (answer :rasta :post "notification/send" (assoc body :internal_id "system-event/x"))) 499)))))))

;;; ------------------------------------- a recipient who leaves during an update -------------------------------------

(deftest mcp-alert-update-keeps-an-unsubscribe-of-another-user-test
  (testing "MCP `alert_write` with a new schedule does not put back a recipient who unsubscribed after the update read
            the alert"
    (let [rasta    (mt/user->id :rasta)
          lucky    (mt/user->id :lucky)
          leave!   #(mt/user-http-request :lucky :post 204 (format "notification/%d/unsubscribe" %))
          update!  (fn [id]
                     (let [{:keys [result error]} (mt/with-current-user rasta
                                                    (registry/call-tool v2.tu/all-scopes nil "alert_write"
                                                                        {:method   "update"
                                                                         :id       id
                                                                         :schedule {:schedule_type "daily" :schedule_hour 11}}))]
                       (is (not (or error (:isError result))) (pr-str result))))
          attempt! (fn [f]
                     (notification.tu/with-card-notification
                       [{id :id} {:notification  {:creator_id rasta}
                                  :subscriptions [{:type :notification-subscription/cron :cron_schedule daily-cron}]
                                  :handlers      [(notification.tu/email-handler [rasta lucky])]}]
                       (f id)
                       (stored-user-ids id)))]
      (testing "control: the update alone keeps both recipients"
        (is (= #{rasta lucky} (attempt! update!))))
      (testing "control: the unsubscribe alone removes Lucky"
        (is (= #{rasta} (attempt! leave!))))
      (testing "the unsubscribe after the update's first read of the whole alert, and before its write"
        (is (= #{rasta}
               (attempt! (fn [id]
                           (let [fetch   (mt/original-fn #'api.notification/fetch-notification)
                                 pending (atom true)]
                             (mt/with-dynamic-fn-redefs
                               [api.notification/fetch-notification
                                (fn [fetched-id]
                                  (u/prog1 (fetch fetched-id)
                                    (when (compare-and-set! pending true false)
                                      (leave! id))))]
                               (update! id))
                             (testing "premise: the unsubscribe ran"
                               (is (false? @pending))))))))))))

(defn- mcp-archive!
  "Archive the subscription `id` through MCP as `user`. Returns nil, or the error."
  [user id]
  (let [{:keys [result error]} (mt/with-current-user (mt/user->id user)
                                 (registry/call-tool v2.tu/all-scopes nil "subscription_write"
                                                     {:method "update" :id id :archived true}))]
    (or error (when (:isError result) (:content result)))))

(deftest mcp-archive-keeps-an-unsubscribe-of-another-user-test
  (testing "An archive of a subscription through MCP does not put back a recipient who unsubscribed after the archive
            read the subscription"
    (let [recipients (fn [id]
                       (into #{} (map :user_id)
                             (t2/select :model/NotificationRecipient
                                        :notification_handler_id [:in (t2/select-pks-vec :model/NotificationHandler :notification_id id)])))
          rasta      (mt/user->id :rasta)
          lucky      (mt/user->id :lucky)
          leave!     #(mt/user-http-request :lucky :post 204 (format "notification/%d/unsubscribe" %))
          attempt!   (fn [f]
                       (notification.tu/with-dashboard-notification
                         [{id :id} {:notification  {:creator_id rasta}
                                    :subscriptions [{:type          :notification-subscription/cron
                                                     :cron_schedule "0 0 9 * * ? *"}]
                                    :handlers      [(notification.tu/email-handler [rasta lucky])]}]
                         (f id)
                         (recipients id)))]
      (testing "control: the archive alone keeps both recipients"
        (is (= #{rasta lucky} (attempt! #(is (nil? (mcp-archive! :rasta %)))))))
      (testing "control: the unsubscribe alone removes Lucky"
        (is (= #{rasta} (attempt! leave!))))
      (testing "the unsubscribe after the archive's first read of the whole subscription, and before its write"
        (is (= #{rasta}
               (attempt! (fn [id]
                           (let [fetch   (mt/original-fn #'api.notification/fetch-notification)
                                 pending (atom true)]
                             (mt/with-dynamic-fn-redefs
                               [api.notification/fetch-notification
                                (fn [fetched-id]
                                  (u/prog1 (fetch fetched-id)
                                    (when (compare-and-set! pending true false)
                                      (leave! id))))]
                               (is (nil? (mcp-archive! :rasta id))))
                             (testing "premise: the unsubscribe ran"
                               (is (false? @pending))))))))))))

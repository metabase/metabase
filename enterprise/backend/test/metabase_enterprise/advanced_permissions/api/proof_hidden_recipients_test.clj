(ns metabase-enterprise.advanced-permissions.api.proof-hidden-recipients-test
  "Writes of alerts and dashboard subscriptions by users who may not see some of the recipients: a tenant user, who sees
  no user of another tenant, and a sandboxed user, who sees only themselves. A write keeps the recipients that the writer
  may not see, and its answer tells the writer nothing about them. Each test asserts the correct behavior."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.test :as met]
   [metabase.channel.settings :as channel.settings]
   [metabase.mcp.v2.registry :as registry]
   [metabase.mcp.v2.test-util :as v2.tu]
   [metabase.mcp.v2.tools.alert :as tools.alert]
   [metabase.mcp.v2.tools.subscription :as tools.subscription]
   [metabase.notification.test-util :as notification.tu]
   [metabase.permissions.core :as perms]
   [metabase.permissions.models.permissions-group-membership :as perms-group-membership]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(comment tools.alert/keep-me tools.subscription/keep-me)

(use-fixtures :once (fixtures/initialize :test-users-personal-collections :notifications))

;;; ------------------------------------------------------ helpers -------------------------------------------------

(defn- user-recipient [user-id]
  {:type "notification-recipient/user" :user_id user-id})

(defn- email-handler [& user-ids]
  {:channel_type "channel/email" :recipients (mapv user-recipient user-ids)})

(defn- request
  "The `:status` and the `:body` of the answer to `user`."
  [user method url body]
  (select-keys (mt/user-http-request-full-response user method url body) [:status :body]))

(defn- refusal
  "`answer`, without its body when the request succeeded."
  [answer]
  (cond-> answer (= 200 (:status answer)) (dissoc :body)))

(defn- url [id] (str "notification/" id))

(defn- put!
  "`PUT` of the notification `id` as `user` reads it, with its handlers changed by `f`."
  [user id f]
  (request user :put (url id) (-> (mt/user-http-request user :get 200 (url id))
                                  (dissoc :creator :creator_id)
                                  (update :handlers (fn [handlers] (f (mapv #(update % :recipients vec) handlers)))))))

(defn- mcp!
  "Call the MCP `tool` as `user-id`. Returns `{:error? .. :text ..}`."
  [user-id tool args]
  (let [{:keys [result error]} (mt/with-current-user user-id
                                 (registry/call-tool v2.tu/all-scopes nil tool args))]
    {:error? (boolean (or error (:isError result)))
     :text   (or (some-> error :message str) (-> result :content first :text))}))

(defn- handler-ids [id]
  (t2/select-pks-set :model/NotificationHandler :notification_id id))

(defn- stored-user-ids [id]
  (t2/select-fn-set :user_id :model/NotificationRecipient :notification_handler_id [:in (handler-ids id)]))

(defn- shown-user-ids [notification]
  (into #{} (comp (mapcat :recipients) (keep :user_id)) (:handlers notification)))

(defn- do-with-two-tenants!
  "Call `f` with the ids of Alice, a user of one tenant; of the collection of that tenant; and of Bob and Carol, users of
  another tenant."
  [f]
  (mt/with-premium-features #{:tenants}
    (mt/with-temporary-setting-values [use-tenants true]
      (mt/with-temp [:model/Tenant {tenant-a :id coll-id :tenant_collection_id} {:name "Tenant A" :slug "tenant-a"}
                     :model/Tenant {tenant-b :id}                              {:name "Tenant B" :slug "tenant-b"}
                     :model/User   {alice :id}                                 {:tenant_id tenant-a}
                     :model/User   {bob :id}                                   {:tenant_id tenant-b}
                     :model/User   {carol :id}                                 {:tenant_id tenant-b}]
        ;; `with-temp` puts a User in no group, where `user/create-users!` puts a tenant user in All tenant users
        (perms/allow-changing-all-external-users-group-members
         (perms-group-membership/add-users-to-groups!
          (for [user [alice bob carol]]
            {:user user :group (:id (perms/all-external-users-group))})))
        (f {:alice alice :bob bob :carol carol :coll-id coll-id})))))

(defn- do-with-each-kind!
  "For an alert on a question in the collection `coll-id`, and for a subscription to a dashboard there, call `f` with
  `:tool`, the name of its MCP write tool, and `:body`, a function from handlers to the body of a create request."
  [coll-id f]
  (notification.tu/with-notification-cleanup!
    (mt/with-temp [:model/Card          {card-id :id}     {:collection_id coll-id}
                   :model/Dashboard     {dash-id :id}     {:collection_id coll-id}
                   :model/DashboardCard {dashcard-id :id} {:dashboard_id dash-id :card_id card-id}]
      (doseq [[kind tool payload-type payload]
              [["an alert" "alert_write"
                "notification/card" {:card_id card-id :send_condition "has_result" :send_once false}]
               ["a dashboard subscription" "subscription_write"
                "notification/dashboard"
                {:dashboard_id                     dash-id
                 :parameters                       []
                 :skip_if_empty                    false
                 :dashboard_subscription_dashcards [{:card_id card-id :dashboard_card_id dashcard-id}]}]]]
        (testing kind
          (f {:tool tool
              :body (fn [handlers]
                      {:payload_type  payload-type
                       :active        true
                       :payload       payload
                       :subscriptions [{:type "notification-subscription/cron" :cron_schedule "0 0 9 * * ? *"}]
                       :handlers      handlers})}))))))

(defn- do-with-hidden-recipient!
  "For an alert and for a subscription that Alice created, and to which an admin added Bob, call `f` with the keys of
  [[do-with-two-tenants!]] and [[do-with-each-kind!]], and `:id`. Alice may see neither Bob nor Carol; Carol is no recipient."
  [f]
  (do-with-two-tenants!
   (fn [{:keys [alice bob coll-id] :as users}]
     (do-with-each-kind!
      coll-id
      (fn [{:keys [body] :as kind}]
        (let [id (:id (mt/user-http-request alice :post 200 "notification" (body [(email-handler alice)])))]
          (testing "premise: an admin adds Bob, and Alice is shown only herself"
            (is (= 200 (:status (put! :crowberto id #(update-in % [0 :recipients] conj (user-recipient bob))))))
            (is (= #{alice bob} (stored-user-ids id)))
            (is (= #{alice} (shown-user-ids (mt/user-http-request alice :get 200 (url id))))))
          (f (merge users kind {:id id}))))))))

;;; ------------------------------------------ hidden recipients are kept ------------------------------------------

(deftest update-keeps-hidden-recipients-test
  (testing "PUT /api/notification/:id by a writer who may not see some recipients keeps them, active or deactivated, and
            its answer does not show them"
    (do-with-hidden-recipient!
     (fn [{:keys [id alice bob carol]}]
       (is (= 200 (:status (put! :crowberto id #(update-in % [0 :recipients] conj (user-recipient carol))))))
       (t2/update! :model/User :id carol {:is_active false})
       (testing "premise: all three are stored"
         (is (= #{alice bob carol} (stored-user-ids id))))
       (let [answer (put! alice id #(assoc-in % [0 :recipients] [(user-recipient alice)]))]
         (is (= 200 (:status answer)))
         (is (= #{alice} (shown-user-ids (:body answer))))
         (is (= #{alice bob carol} (stored-user-ids id))))
       (t2/update! :model/User :id carol {:is_active true})))))

(deftest update-without-handler-id-keeps-hidden-recipients-test
  (testing "PUT /api/notification/:id that sends the email destination back without its id keeps the recipients the writer
            may not see"
    (do-with-hidden-recipient!
     (fn [{:keys [id alice bob]}]
       (testing "control: with the id of the destination"
         (is (= 200 (:status (put! alice id identity))))
         (is (= #{alice bob} (stored-user-ids id))))
       (is (= 200 (:status (put! alice id (partial mapv #(dissoc % :id))))))
       (is (= #{alice bob} (stored-user-ids id)))))))

(deftest update-keeps-the-hidden-recipients-of-each-destination-test
  (testing "PUT /api/notification/:id by a writer who may not see some recipients leaves each of two email destinations its
            own"
    (do-with-hidden-recipient!
     (fn [{:keys [id alice bob carol]}]
       (let [stored #(into {} (for [handler-id (handler-ids id)]
                                [handler-id (t2/select-fn-set :user_id :model/NotificationRecipient
                                                              :notification_handler_id handler-id)]))]
         (is (= 200 (:status (put! :crowberto id #(conj % (email-handler alice carol))))))
         (let [before (stored)]
           (testing "premise: one destination holds Bob, the other Carol"
             (is (= #{#{alice bob} #{alice carol}} (set (vals before)))))
           (is (= 200 (:status (put! alice id identity))))
           (is (= before (stored)))))))))

(deftest create-answer-holds-the-named-recipients-test
  (testing "the answer to POST /api/notification shows a writer with a narrowed view the recipient that the request named"
    (let [check (fn [user-id coll-id]
                  (do-with-each-kind!
                   coll-id
                   (fn [{:keys [body]}]
                     (let [answer (request user-id :post "notification" (body [(email-handler user-id)]))]
                       (is (= 200 (:status answer)))
                       (is (= #{user-id} (shown-user-ids (:body answer))))))))]
      (testing "a tenant user"
        (do-with-two-tenants! (fn [{:keys [alice coll-id]}] (check alice coll-id))))
      (testing "a sandboxed user"
        (met/with-gtaps! {:gtaps {:venues {}}}
          (check (mt/user->id :rasta) nil))))))

;;; -------------------------------- an answer does not tell who the hidden recipients are -------------------------------

(deftest update-by-a-stranger-gets-one-answer-test
  (testing "PUT /api/notification/:id by a user who may not read the notification gets the same answer whatever the request
            names, so the answer tells nothing about its recipients, or about what exists"
    (do-with-hidden-recipient!
     (fn [{:keys [id body alice bob carol]}]
       (let [handler-id     (first (handler-ids id))
             put-as         (fn [user change]
                              (refusal (request user :put (url id)
                                                (change (body [(assoc (email-handler alice) :id handler-id)])))))
             recipient      (fn [user-id] #(assoc-in % [:handlers 0 :recipients] [(user-recipient user-id)]))
             missing        Integer/MAX_VALUE
             plain-refusal  {:status 403 :body "You don't have permissions to do that."}]
         (testing "premise: Rasta may not read it"
           (mt/user-http-request :rasta :get 403 (url id)))
         (testing "control: the same request succeeds for the creator"
           (is (= {:status 200} (put-as alice identity))))
         (doseq [[label change] {"nothing that is refused by itself"     identity
                                 "a user who is a hidden recipient"      (recipient bob)
                                 "a hidden user who is no recipient"     (recipient carol)
                                 "a user who does not exist"             (recipient missing)
                                 "a template that does not exist"        #(assoc-in % [:handlers 0 :template_id] missing)
                                 "another creator"                       #(assoc % :creator_id (mt/user->id :rasta))
                                 "a question or dashboard that does not exist"
                                 #(update % :payload (fn [payload]
                                                       (cond-> payload
                                                         (:card_id payload)      (assoc :card_id missing)
                                                         (:dashboard_id payload) (assoc :dashboard_id missing))))}]
           (testing label
             (is (= plain-refusal (put-as :rasta change))))))))))

(deftest update-that-names-a-hidden-user-gets-one-answer-test
  (testing "PUT /api/notification/:id by the creator that names a user the creator may not see gets the same answer whether
            that user is a recipient or not"
    (do-with-hidden-recipient!
     (fn [{:keys [id alice bob carol]}]
       (let [put-recipients! (fn [& user-ids]
                               (refusal (put! alice id #(assoc-in % [0 :recipients] (mapv user-recipient user-ids)))))]
         (testing "control: an update that names only the creator succeeds, and keeps the hidden recipient"
           (is (= {:status 200} (put-recipients! alice)))
           (is (= #{alice bob} (stored-user-ids id))))
         (is (= (put-recipients! alice carol)
                (put-recipients! alice bob))))))))

(deftest mcp-update-that-names-a-hidden-user-gets-one-answer-test
  (testing "MCP alert_write and subscription_write, update by the creator"
    (do-with-hidden-recipient!
     (fn [{:keys [id tool alice bob carol]}]
       (mt/with-fake-inbox
         (let [update! #(mcp! alice tool (merge {:method "update" :id id} %))]
           (testing "an update that names no hidden user succeeds, and keeps the hidden recipient"
             (doseq [args [{:schedule {:schedule_type "daily" :schedule_hour 11}}
                           {:channel "email"}
                           {:recipients [alice]}]]
               (testing (pr-str (keys args))
                 (let [{:keys [error? text]} (update! args)]
                   (is (not error?) text))
                 (is (= #{alice bob} (stored-user-ids id))))))
           (testing "a user the creator may not see gets the same answer whether that user is a recipient or not"
             (let [answer-for (fn [user-id]
                                ;; each answer is wrapped in a boundary of its own
                                (-> (update! {:recipients [user-id]})
                                    (update :text str/replace #"boundary=\"\w+\"" "boundary")
                                    (update :text str/replace (str "user " user-id) "user <id>")))]
               (is (= (answer-for carol) (answer-for bob)))))))))))

;;; ----------------------------------------------- the recipient filter -------------------------------------------

(deftest recipient-filter-of-a-sandboxed-reader-test
  (testing "GET /api/notification: a sandboxed reader, who sees only themselves among recipients, learns nothing by the
            filters `recipient_id` and `creator_or_recipient_id` with another user's id"
    (let [[rasta lucky] (map mt/user->id [:rasta :lucky])]
      (do-with-each-kind!
       nil
       (fn [{:keys [body]}]
         (let [create!  (fn [user & user-ids]
                          (:id (mt/user-http-request user :post 200 "notification" (body [(apply email-handler user-ids)]))))
               names    {(create! :crowberto rasta lucky) :lucky-receives-it
                         (create! :lucky rasta)           :lucky-created-it}
               listed   (fn [user & params]
                          (into #{} (keep (comp names :id)) (apply mt/user-http-request user :get 200 "notification" params)))
               both     #{:lucky-receives-it :lucky-created-it}]
           (met/with-gtaps! {:gtaps {:venues {}}}
             (testing "premise: the reader is sandboxed, and reads both"
               (is (true? (perms/sandboxed-or-impersonated-user?)))
               (is (= both (listed :rasta))))
             (testing "control: the reader's own id matches"
               (is (= both (listed :rasta :recipient_id rasta))))
             (testing "control: an admin's filter matches the other user"
               (is (= #{:lucky-receives-it} (listed :crowberto :recipient_id lucky))))
             (testing "recipient_id of another user matches nothing"
               (is (= #{} (listed :rasta :recipient_id lucky))))
             (testing "creator_or_recipient_id of another user matches only what that user created"
               (is (= #{:lucky-created-it} (listed :rasta :creator_or_recipient_id lucky)))))))))))

;;; ------------------------------------------------- a stored Slack target ----------------------------------------

(deftest restricted-user-cannot-move-the-slack-destination-of-an-alert-test
  (testing "A user whom Metabase keeps from Slack cannot point the Slack destination that an admin gave their alert at
            another channel, by its name or by its id, which a send prefers to the name"
    (let [slack-handler (fn [details]
                          {:channel_type "channel/slack"
                           :recipients   [{:type "notification-recipient/raw-value" :details details}]})
          general       {:value "#general" :channel_id "C1"}
          check         (fn [user coll-id]
                          (mt/with-dynamic-fn-redefs
                            [channel.settings/slack-configured?                  (constantly true)
                             channel.settings/slack-cached-channels-and-usernames
                             (constantly {:channels [{:type "channel" :name "general" :display-name "#general" :id "C1"}
                                                     {:type "channel" :name "finance" :display-name "#finance" :id "C2"}]})]
                            (notification.tu/with-notification-cleanup!
                              (mt/with-temp [:model/Card {card-id :id} {:collection_id coll-id}]
                                (let [id      (:id (mt/user-http-request
                                                    user :post 200 "notification"
                                                    {:payload_type  "notification/card"
                                                     :active        true
                                                     :payload       {:card_id card-id :send_condition "has_result" :send_once false}
                                                     :subscriptions [{:type          "notification-subscription/cron"
                                                                      :cron_schedule "0 0 9 * * ? *"}]
                                                     :handlers      [(email-handler user)]}))
                                      move!   (fn [details]
                                                (:status (put! user id (partial mapv #(cond-> %
                                                                                        (= "channel/slack" (:channel_type %))
                                                                                        (assoc-in [:recipients 0 :details] details))))))
                                      details #(into #{} (keep :details)
                                                     (t2/select :model/NotificationRecipient
                                                                :notification_handler_id [:in (handler-ids id)]))]
                                  (testing "premise: an admin adds the Slack destination"
                                    (is (= 200 (:status (put! :crowberto id #(conj % (slack-handler general)))))))
                                  (testing "control: an update that keeps the destination is accepted"
                                    (is (= 200 (move! general))))
                                  (testing "another name"
                                    (is (= 403 (move! {:value "#finance" :channel_id "C2"}))))
                                  (testing "another id"
                                    (is (= 403 (move! {:value "#general" :channel_id "C2"}))))
                                  (is (= #{general} (details))))))))]
      (testing "a tenant user"
        (do-with-two-tenants! (fn [{:keys [alice coll-id]}] (check alice coll-id))))
      (testing "a sandboxed user"
        (met/with-gtaps! {:gtaps {:venues {}}}
          (check (mt/user->id :rasta) nil))))))

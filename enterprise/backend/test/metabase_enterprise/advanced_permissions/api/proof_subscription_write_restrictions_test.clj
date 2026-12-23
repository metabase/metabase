(ns metabase-enterprise.advanced-permissions.api.proof-subscription-write-restrictions-test
  "Checks that every dashboard-subscription write path must run for users whose view of Metabase is narrowed:
  sandboxed users, users under connection impersonation, and tenant users. The paths are `POST /api/notification`,
  `PUT /api/notification/:id`, `POST /api/notification/send`, Metabot `create_dashboard_subscription` and MCP
  `subscription_write`. Each test asserts the correct behavior: the write is refused, nothing is stored, and nothing is
  sent."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.impersonation.util-test :as impersonation.util-test]
   [metabase-enterprise.test :as met]
   [metabase.api-scope.core :as api-scope]
   [metabase.channel.settings :as channel.settings]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.mcp.v2.registry :as registry]
   [metabase.mcp.v2.test-util :as v2.tu]
   [metabase.mcp.v2.tools.subscription :as tools.subscription]
   [metabase.metabot.tools.core :as tools.core]
   [metabase.metabot.tools.create-alert :as tools.create-alert]
   [metabase.metabot.tools.runtime :as tools.runtime]
   [metabase.metabot.tools.subscriptions :as agent-subscriptions]
   [metabase.notification.test-util :as notification.tu]
   [metabase.permissions.core :as perms]
   [metabase.permissions.models.permissions-group-membership :as perms-group-membership]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(comment tools.subscription/keep-me)

(use-fixtures :once (fixtures/initialize :test-users-personal-collections :notifications))

;;; ------------------------------------------------------ helpers -------------------------------------------------

(defmacro ^:private with-slack
  "Run `body` with Slack connected and `#general` and `#finance` as the channels in Metabase's Slack cache."
  [& body]
  `(mt/with-dynamic-fn-redefs [channel.settings/slack-configured?                  (constantly true)
                               channel.settings/slack-cached-channels-and-usernames
                               (constantly {:channels [{:type "channel" :name "general" :display-name "#general" :id "C1"}
                                                       {:type "channel" :name "finance" :display-name "#finance" :id "C2"}]})]
     ~@body))

(defn- venues-count-query []
  (let [mp (mt/metadata-provider)]
    (lib/aggregate (lib/query mp (lib.metadata/table mp (mt/id :venues))) (lib/count))))

(defn- user-id [user]
  (if (keyword? user) (mt/user->id user) user))

(defn- email-handler [& users]
  {:channel_type "channel/email"
   :recipients   (mapv (fn [user] {:type "notification-recipient/user" :user_id (user-id user)}) users)})

(defn- slack-handler [details]
  {:channel_type "channel/slack" :recipients [{:type "notification-recipient/raw-value" :details details}]})

(def ^:private general (slack-handler {:value "#general" :channel_id "C1"}))

(defn- subscription-body [{:keys [dash-id card-id dashcard-id]} handlers]
  {:payload_type  "notification/dashboard"
   :active        true
   :payload       {:dashboard_id                     dash-id
                   :parameters                       []
                   :skip_if_empty                    false
                   :dashboard_subscription_dashcards [{:card_id card-id :dashboard_card_id dashcard-id
                                                       :include_csv false :include_xls false}]}
   :subscriptions [{:type "notification-subscription/cron" :cron_schedule "0 0 9 * * ? *"}]
   :handlers      handlers})

(defn- request
  "Issue a request as `user` and return `{:status .. :body ..}` without asserting a status."
  [user method url body]
  (select-keys (mt/user-http-request-full-response user method url body) [:status :body]))

(defn- create! [user body] (request user :post "notification" body))

(defn- update!
  "`PUT` of the subscription `id` as `user` reads it, with its handlers changed by `f`."
  [user id f]
  (let [url (str "notification/" id)]
    (request user :put url (-> (mt/user-http-request user :get 200 url)
                               (dissoc :creator :creator_id)
                               (update :handlers (fn [handlers] (f (mapv #(update % :recipients vec) handlers))))))))

(defn- test-send!
  "`POST /api/notification/send` of `body` as `user`: the answer, with the messages sent, by channel type, as `:sent`."
  [user body]
  (let [response (atom nil)
        sent     (notification.tu/with-channel-fixtures [:channel/email :channel/slack]
                   (notification.tu/with-captured-channel-send!
                     (reset! response (request user :post "notification/send" body))))]
    (assoc @response :sent sent)))

(defn- client-error? [{:keys [status]}]
  (and (int? status) (<= 400 status 499)))

(defn- subscription-count [dash-id]
  (t2/count :model/NotificationDashboard :dashboard_id dash-id))

(defn- handler-ids [id]
  (t2/select-pks-vec :model/NotificationHandler :notification_id id))

(defn- channel-types [id]
  (t2/select-fn-set :channel_type :model/NotificationHandler :notification_id id))

(defn- recipient-user-ids [id]
  (into #{} (keep :user_id) (t2/select :model/NotificationRecipient :notification_handler_id [:in (handler-ids id)])))

(defn- mcp-write!
  "Call MCP `subscription_write` as `user`. Returns `{:error? .. :text ..}`."
  [user args]
  (let [{:keys [result error]} (mt/with-current-user (user-id user)
                                 (registry/call-tool v2.tu/all-scopes nil "subscription_write" args))]
    {:error? (boolean (or error (:isError result)))
     :text   (or (some-> error :message str) (-> result :content first :text))}))

(defn- metabot-subscribe!
  "Call the Chat profile's Metabot `create_dashboard_subscription` as `user`. Returns its result, with the message of
  the refusal behind it, which the tool replaces by a text of its own, as `:refusal`."
  [user args]
  (let [refusal         (atom nil)
        do-with-refusal (mt/original-fn #'tools.create-alert/do-with-refusal)]
    (mt/with-dynamic-fn-redefs
      [tools.create-alert/do-with-refusal (fn [code user-message thunk]
                                            (do-with-refusal code user-message
                                                             #(try
                                                                (thunk)
                                                                (catch Throwable e
                                                                  (reset! refusal (ex-message e))
                                                                  (throw e)))))]
      (mt/with-current-user (user-id user)
        (assoc (tools.runtime/invoke (tools.core/entries [agent-subscriptions/create-dashboard-subscription-tool])
                                     {:profile-id :internal
                                      :metabot    nil
                                      :user-scope api-scope/unrestricted
                                      :tool-names #{"create_dashboard_subscription"}}
                                     "create_dashboard_subscription"
                                     args)
               :refusal @refusal)))))

(defn- do-with-dashboard
  "Call `f` with `:dash-id`, `:card-id` and `:dashcard-id` of a dashboard in `collection-id` that holds one card, and
  `:id`, an email subscription to it that `user` created through the API with themselves as the only recipient."
  [user collection-id f]
  (notification.tu/with-notification-cleanup!
    (mt/with-temp [:model/Card          {card-id :id}     {:collection_id collection-id :dataset_query (venues-count-query)}
                   :model/Dashboard     {dash-id :id}     {:collection_id collection-id
                                                           :parameters    [{:id "p1" :name "P" :slug "p" :type "category"}]}
                   :model/DashboardCard {dashcard-id :id} {:dashboard_id dash-id :card_id card-id}]
      (let [ids                   {:dash-id dash-id :card-id card-id :dashcard-id dashcard-id}
            {:keys [status body]} (create! user (subscription-body ids [(email-handler user)]))]
        (testing "premise: the user may subscribe to the dashboard by email"
          (is (= 200 status) (pr-str body)))
        (f (assoc ids :id (:id body)))))))

;;; ---------------------------------------------- narrowed-view users ---------------------------------------------

(defn- do-as-sandboxed [f]
  (met/with-gtaps! {:gtaps {:venues {}}}
    (f :rasta nil)))

(defn- do-as-impersonated [f]
  (mt/with-premium-features #{:advanced-permissions}
    (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "role"}]
                                                   :attributes     {"role" "reader"}}
      (f :rasta nil))))

(defn- do-as-tenant-user
  "Call `f` with a tenant user, their tenant collection, and a user of another tenant."
  [f]
  (mt/with-premium-features #{:tenants}
    (mt/with-temporary-setting-values [use-tenants true]
      (mt/with-temp [:model/Tenant {tenant-a :id coll-a :tenant_collection_id} {:name "Tenant A" :slug "tenant-a"}
                     :model/Tenant {tenant-b :id}                             {:name "Tenant B" :slug "tenant-b"}
                     :model/User   {alice :id}                                {:tenant_id tenant-a}
                     :model/User   {bob :id}                                  {:tenant_id tenant-b}]
        ;; `with-temp` puts a User in no group, where `user/create-users!` puts a tenant user in All tenant users
        (perms/allow-changing-all-external-users-group-members
         (perms-group-membership/add-users-to-groups!
          [{:user alice :group (:id (perms/all-external-users-group))}
           {:user bob :group (:id (perms/all-external-users-group))}]))
        (f alice coll-a bob)))))

;;; ------------------------------------------------ Slack destinations --------------------------------------------

(def ^:private slack-refusal "You cannot send to Slack.")

(defn- names-slack-refusal? [answer]
  (str/includes? (pr-str answer) slack-refusal))

(defn- check-slack-refused-on-every-path
  "Assert that `user` cannot add a Slack destination to a subscription of a dashboard in `collection-id`, and that Slack
  is the reason each path gives."
  [user collection-id]
  (with-slack
    (do-with-dashboard
     user collection-id
     (fn [{:keys [dash-id id] :as ids}]
       (testing "premise: GET /api/channel/form-input hides Slack from the user"
         (is (not (contains? (:channels (mt/user-http-request user :get 200 "channel/form-input")) :slack))))
       (let [before (subscription-count dash-id)]
         (testing "POST /api/notification"
           (is (= {:status 403 :body slack-refusal} (create! user (subscription-body ids [general]))))
           (is (= before (subscription-count dash-id))))
         (testing "PUT /api/notification/:id"
           (is (= {:status 403 :body slack-refusal} (update! user id #(conj % general))))
           (is (= #{:channel/email} (channel-types id))))
         (testing "POST /api/notification/send"
           (is (= {:status 403 :body slack-refusal :sent {}} (test-send! user (subscription-body ids [general])))))
         (testing "Metabot create_dashboard_subscription"
           (let [result (metabot-subscribe! user {:dashboard_id  dash-id
                                                  :slack_channel "#general"
                                                  :schedule      {:frequency "daily" :hour 9}})]
             (is (some? (:error result)))
             (is (names-slack-refusal? result) (pr-str result)))
           (is (= before (subscription-count dash-id))))
         (testing "MCP subscription_write create"
           (let [result (mcp-write! user {:method        "create"
                                          :dashboard_id  dash-id
                                          :schedule      {:schedule_type "daily" :schedule_hour 9}
                                          :channel       "slack"
                                          :slack_channel "general"})]
             (is (:error? result))
             (is (names-slack-refusal? result) (pr-str result)))
           (is (= before (subscription-count dash-id))))
         (testing "MCP subscription_write update"
           (let [result (mcp-write! user {:method "update" :id id :channel "slack" :slack_channel "general"})]
             (is (:error? result))
             (is (names-slack-refusal? result) (pr-str result)))
           (is (= #{:channel/email} (channel-types id)))))))))

(deftest slack-control-test
  (testing "control: a user with an unrestricted view adds a Slack destination on every path"
    (with-slack
      (do-with-dashboard
       :lucky nil
       (fn [{:keys [dash-id id] :as ids}]
         (is (contains? (:channels (mt/user-http-request :lucky :get 200 "channel/form-input")) :slack))
         (is (= 200 (:status (create! :lucky (subscription-body ids [general])))))
         (is (= 200 (:status (update! :lucky id #(conj % general)))))
         (is (= 1 (count (:channel/slack (:sent (test-send! :lucky (subscription-body ids [general])))))))
         (is (nil? (:error (metabot-subscribe! :lucky {:dashboard_id  dash-id
                                                       :slack_channel "#general"
                                                       :schedule      {:frequency "daily" :hour 9}}))))
         (is (not (:error? (mcp-write! :lucky {:method        "create"
                                               :dashboard_id  dash-id
                                               :schedule      {:schedule_type "daily" :schedule_hour 9}
                                               :channel       "slack"
                                               :slack_channel "general"}))))
         (is (not (:error? (mcp-write! :lucky {:method "update" :id id :channel "slack" :slack_channel "general"})))))))))

(deftest sandboxed-user-cannot-add-slack-test
  (testing "A sandboxed user cannot create a Slack destination (docs/permissions/notifications.md)"
    (do-as-sandboxed check-slack-refused-on-every-path)))

(deftest impersonated-user-cannot-add-slack-test
  (testing "A user under connection impersonation cannot create a Slack destination (docs/permissions/notifications.md)"
    (do-as-impersonated check-slack-refused-on-every-path)))

(deftest tenant-user-cannot-add-slack-test
  (testing "A tenant user cannot create a Slack destination: Metabase's form hides Slack from any user with a tenant"
    (do-as-tenant-user (fn [user coll _] (check-slack-refused-on-every-path user coll)))))

(deftest restricted-user-cannot-move-a-stored-slack-destination-test
  (testing "A user kept from Slack cannot point the Slack destination that an admin gave their subscription at another
            channel, by its name or by its id, which a send prefers to the name"
    (doseq [[label do-as] {"a sandboxed user" do-as-sandboxed "a tenant user" do-as-tenant-user}]
      (testing label
        (do-as
         (fn [user coll & _]
           (with-slack
             (do-with-dashboard
              user coll
              (fn [{:keys [id]}]
                (testing "premise: an admin adds the Slack destination"
                  (is (= 200 (:status (update! :crowberto id #(conj % general))))))
                (let [move!   (fn [details]
                                (:status (update! user id (partial mapv #(cond-> %
                                                                           (= "channel/slack" (:channel_type %))
                                                                           (assoc-in [:recipients 0 :details] details))))))
                      details #(into #{} (keep (comp :value :details))
                                     (t2/select :model/NotificationRecipient :notification_handler_id [:in (handler-ids id)]))]
                  (testing "control: an update that keeps the destination is accepted"
                    (is (= 200 (move! {:value "#general" :channel_id "C1"}))))
                  (is (= 403 (move! {:value "#finance" :channel_id "C2"})))
                  (is (= 403 (move! {:value "#general" :channel_id "C2"})))
                  (is (= #{"#general"} (details)))))))))))))

;;; ---------------------------------------------- invisible recipients --------------------------------------------

(defn- check-invisible-recipient-refused-on-every-path
  "Assert that `user` cannot add `hidden-id`, a user the read path hides from them, as a recipient of a subscription
  to a dashboard in `collection-id`, and that no answer discloses the hidden user's email address."
  [user collection-id hidden-id]
  (let [hidden-email (t2/select-one-fn :email :model/User :id hidden-id)
        discloses?   (fn [answer] (str/includes? (pr-str answer) hidden-email))]
    (mt/with-fake-inbox
      (do-with-dashboard
       user collection-id
       (fn [{:keys [dash-id id] :as ids}]
         (testing "premise: the read path hides the user"
           (is (= 200 (:status (update! :crowberto id #(update-in % [0 :recipients] conj
                                                                  {:type "notification-recipient/user" :user_id hidden-id})))))
           (is (contains? (recipient-user-ids id) hidden-id))
           (is (not (discloses? (mt/user-http-request user :get 200 (str "notification/" id)))))
           (is (= 200 (:status (update! :crowberto id (constantly [(email-handler user)])))))
           (is (not (contains? (recipient-user-ids id) hidden-id))))
         (testing "POST /api/notification"
           (let [before (subscription-count dash-id)
                 answer (create! user (subscription-body ids [(email-handler user hidden-id)]))]
             (testing "the write is refused"
               (is (client-error? answer) (str "status " (:status answer)))
               (is (= before (subscription-count dash-id))))
             (testing "the answer does not disclose the hidden user"
               (is (not (discloses? answer))))))
         (testing "PUT /api/notification/:id"
           (let [answer (update! user id (constantly [(email-handler user hidden-id)]))]
             (testing "the write is refused"
               (is (client-error? answer) (str "status " (:status answer)))
               (is (not (contains? (recipient-user-ids id) hidden-id))))
             (testing "the answer does not disclose the hidden user"
               (is (not (discloses? answer))))))
         (testing "POST /api/notification/send"
           (let [{:keys [sent] :as answer} (test-send! user (subscription-body ids [(email-handler hidden-id)]))]
             (testing "the send is refused, and the hidden user gets no email"
               (is (client-error? answer) (str "status " (:status answer)))
               (is (not-any? #(contains? (set (:recipients %)) hidden-email) (:channel/email sent))))
             (testing "the answer does not disclose the hidden user"
               (is (not (discloses? (dissoc answer :sent)))))))
         (testing "MCP subscription_write create"
           (let [before (subscription-count dash-id)
                 answer (mcp-write! user {:method       "create"
                                          :dashboard_id dash-id
                                          :schedule     {:schedule_type "daily" :schedule_hour 9}
                                          :recipients   [(user-id user) hidden-id]})]
             (testing "the write is refused"
               (is (:error? answer))
               (is (= before (subscription-count dash-id))))
             (testing "the answer does not disclose the hidden user"
               (is (not (discloses? answer))))))
         (testing "MCP subscription_write update"
           (update! :crowberto id (constantly [(email-handler user)]))
           (let [answer (mcp-write! user {:method "update" :id id :recipients [(user-id user) hidden-id]})]
             (testing "the write is refused"
               (is (:error? answer))
               (is (not (contains? (recipient-user-ids id) hidden-id))))
             (testing "the answer does not disclose the hidden user"
               (is (not (discloses? answer)))))))))))

(deftest tenant-user-cannot-add-other-tenant-recipient-test
  (testing "A tenant user cannot add a user of another tenant as a recipient"
    (do-as-tenant-user (fn [user coll other] (check-invisible-recipient-refused-on-every-path user coll other)))))

(deftest sandboxed-user-cannot-add-other-user-recipient-test
  (testing "A sandboxed user cannot add another user as a recipient: the read path shows them only themselves"
    (do-as-sandboxed (fn [user coll] (check-invisible-recipient-refused-on-every-path user coll (mt/user->id :lucky))))))

(deftest update-without-handler-id-keeps-hidden-recipients-test
  (testing "An update that sends the email destination back without its id keeps the recipients the writer may not see"
    (do-as-tenant-user
     (fn [user coll other]
       (do-with-dashboard
        user coll
        (fn [{:keys [id]}]
          (testing "premise: an admin adds the hidden user"
            (is (= 200 (:status (update! :crowberto id (constantly [(email-handler user other)])))))
            (is (= #{user other} (recipient-user-ids id))))
          (testing "control: with the id of the destination"
            (is (= 200 (:status (update! user id identity))))
            (is (= #{user other} (recipient-user-ids id))))
          (testing "without it"
            (is (= 200 (:status (update! user id (partial mapv #(dissoc % :id))))))
            (is (= #{user other} (recipient-user-ids id))))))))))

;;; ----------------------------------------------- unknown parameters ---------------------------------------------

(deftest unknown-subscription-parameter-is-refused-test
  (testing "With `dashboard-subscription-filters`, a parameter id the dashboard lacks is ignored at send time, so a
            write that sets it is refused with a 400, as MCP `subscription_write` refuses it"
    (mt/with-premium-features #{:dashboard-subscription-filters}
      (do-with-dashboard
       :rasta nil
       (fn [{:keys [dash-id id] :as ids}]
         (let [unknown {:id "no-such-param" :name "X" :slug "x" :type "category" :value ["a"]}
               known   {:id "p1" :name "P" :slug "p" :type "category" :value ["a"]}
               url     (str "notification/" id)
               body    (assoc-in (subscription-body ids [(email-handler :rasta)]) [:payload :parameters] [unknown])
               put!    (fn [parameters]
                         (:status (request :rasta :put url (-> (mt/user-http-request :rasta :get 200 url)
                                                               (dissoc :creator :creator_id)
                                                               (assoc-in [:payload :parameters] parameters)))))
               stored  #(mapv :id (t2/select-one-fn :parameters :model/NotificationDashboard
                                                    :id (t2/select-one-fn :payload_id :model/Notification :id id)))]
           (testing "control: a parameter the dashboard has is accepted"
             (is (= 200 (put! [known])))
             (is (= ["p1"] (stored))))
           (testing "POST /api/notification"
             (let [before (subscription-count dash-id)]
               (is (= 400 (:status (create! :rasta body))))
               (is (= before (subscription-count dash-id)))))
           (testing "PUT /api/notification/:id"
             (is (= 400 (put! [unknown])))
             (is (= ["p1"] (stored))))
           (testing "POST /api/notification/send"
             (is (= 400 (:status (test-send! :rasta body)))))))))))

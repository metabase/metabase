(ns metabase-enterprise.pulse.subscription-write-checks-test
  "Checks that every dashboard-subscription write path must run for users whose view of Metabase is narrowed:
  sandboxed users, users under connection impersonation, and tenant users. The paths are `POST /api/pulse`,
  `PUT /api/pulse/:id`, `POST /api/pulse/test`, Metabot `create_dashboard_subscription` and MCP
  `subscription_write`. Each test asserts the correct behavior: the write is refused, nothing is stored, and
  nothing is sent."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.impersonation.util-test :as impersonation.util-test]
   [metabase-enterprise.test :as met]
   [metabase.api-scope.core :as api-scope]
   [metabase.channel.settings :as channel.settings]
   [metabase.mcp.v2.registry :as registry]
   [metabase.mcp.v2.test-util :as v2.tu]
   [metabase.mcp.v2.tools.subscription :as tools.subscription]
   [metabase.metabot.tools.core :as tools.core]
   [metabase.metabot.tools.runtime :as tools.runtime]
   [metabase.metabot.tools.subscriptions :as agent-subscriptions]
   [metabase.pulse.test-util :as pulse.test-util]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(comment tools.subscription/keep-me)

;;; ------------------------------------------------------ helpers -------------------------------------------------

(defmacro ^:private with-slack
  "Run `body` with Slack connected and `#general` as the only channel in Metabase's Slack cache."
  [& body]
  `(mt/with-dynamic-fn-redefs [channel.settings/slack-configured?                  (constantly true)
                               channel.settings/slack-cached-channels-and-usernames
                               (constantly {:channels [{:type "channel" :name "general" :display-name "#general"
                                                        :id "C3MJRZ9EUVA"}]})]
     ~@body))

(defn- email-channel [recipients]
  {:enabled true :channel_type "email" :schedule_type "daily" :schedule_hour 9 :recipients recipients})

(def ^:private slack-channel
  {:enabled true :channel_type "slack" :schedule_type "daily" :schedule_hour 9
   :details {:channel "#general"} :recipients []})

(defn- subscription-body [dash-id card-id channels]
  {:name         (mt/random-name)
   :dashboard_id dash-id
   :cards        [{:id card-id :include_csv false :include_xls false :dashboard_card_id nil}]
   :channels     channels})

(defn- request
  "Issue a request as `user` and return `{:status .. :body ..}` without asserting a status."
  [user method url body]
  (select-keys (mt/user-http-request-full-response user method url body) [:status :body]))

(defn- client-error? [{:keys [status]}]
  (and (int? status) (<= 400 status 499)))

(defn- user-id [user]
  (if (keyword? user) (mt/user->id user) user))

(defn- channel-types [pulse-id]
  (t2/select-fn-set :channel_type :model/PulseChannel :pulse_id pulse-id))

(defn- recipient-user-ids [pulse-id]
  (t2/select-fn-set :user_id :model/PulseChannelRecipient
                    {:join  [:pulse_channel [:= :pulse_channel.id :pulse_channel_recipient.pulse_channel_id]]
                     :where [:= :pulse_channel.pulse_id pulse-id]}))

(defn- mcp-write!
  "Call MCP `subscription_write` as `user`. Returns `{:error? .. :text ..}`."
  [user args]
  (let [{:keys [result error]} (mt/with-current-user (user-id user)
                                 (registry/call-tool v2.tu/all-scopes nil "subscription_write" args))]
    {:error? (boolean (or error (:isError result)))
     :text   (or (some-> error :message str) (-> result :content first :text))}))

(defn- metabot-subscribe!
  "Call the Chat profile's Metabot `create_dashboard_subscription` as `user`."
  [user args]
  (mt/with-current-user (user-id user)
    (tools.runtime/invoke (tools.core/entries [agent-subscriptions/create-dashboard-subscription-tool])
                          {:profile-id :internal
                           :metabot    nil
                           :user-scope api-scope/unrestricted
                           :tool-names #{"create_dashboard_subscription"}}
                          "create_dashboard_subscription"
                          args)))

(defn- do-with-dashboard
  "Call `f` with the ids of a dashboard in `collection-id` that holds one card, and of an email subscription to it
  that `user` created through `POST /api/pulse` with themselves as the only recipient."
  [user collection-id f]
  (mt/with-model-cleanup [:model/Pulse]
    (mt/with-temp [:model/Card          {card-id :id} {:collection_id collection-id
                                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}
                   :model/Dashboard     {dash-id :id} {:collection_id collection-id
                                                       :parameters    [{:id "p1" :name "P" :slug "p" :type "category"}]}
                   :model/DashboardCard _             {:dashboard_id dash-id :card_id card-id}]
      (let [own (mt/user-http-request user :post 200 "pulse"
                                      (subscription-body dash-id card-id [(email-channel [{:id (user-id user)}])]))]
        (f {:dash-id dash-id :card-id card-id :pulse-id (:id own)})))))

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
        (f alice coll-a bob)))))

;;; ------------------------------------------------ Slack destinations --------------------------------------------

(defn- check-slack-refused-on-every-path
  "Assert that `user` cannot add a Slack destination to a subscription of a dashboard in `collection-id`."
  [user collection-id]
  (with-slack
    (do-with-dashboard
     user collection-id
     (fn [{:keys [dash-id card-id pulse-id]}]
       (testing "premise: GET /api/pulse/form_input hides Slack from the user"
         (is (not (contains? (:channels (mt/user-http-request user :get 200 "pulse/form_input")) :slack))))
       (testing "POST /api/pulse"
         (let [body (subscription-body dash-id card-id [slack-channel])]
           (is (= 403 (:status (request user :post "pulse" body))))
           (is (zero? (t2/count :model/Pulse :name (:name body))))))
       (testing "PUT /api/pulse/:id"
         (is (= 403 (:status (request user :put (str "pulse/" pulse-id)
                                      {:channels [(email-channel [{:id (user-id user)}]) slack-channel]}))))
         (is (= #{:email} (channel-types pulse-id))))
       (testing "POST /api/pulse/test"
         (let [sent (pulse.test-util/with-captured-channel-send-messages!
                      (is (= 403 (:status (request user :post "pulse/test"
                                                   (subscription-body dash-id card-id [slack-channel]))))))]
           (is (empty? (:channel/slack sent)))))
       (testing "Metabot create_dashboard_subscription"
         (let [before (t2/count :model/Pulse :dashboard_id dash-id)
               result (metabot-subscribe! user {:dashboard_id  dash-id
                                                :slack_channel "#general"
                                                :schedule      {:frequency "daily" :hour 9}})]
           (is (some? (:error result)))
           (is (= before (t2/count :model/Pulse :dashboard_id dash-id)))))
       (testing "MCP subscription_write create"
         (let [before (t2/count :model/Pulse :dashboard_id dash-id)]
           (is (:error? (mcp-write! user {:method        "create"
                                          :dashboard_id  dash-id
                                          :schedule      {:schedule_type "daily" :schedule_hour 9}
                                          :channel       "slack"
                                          :slack_channel "general"})))
           (is (= before (t2/count :model/Pulse :dashboard_id dash-id)))))
       (testing "MCP subscription_write update"
         (is (:error? (mcp-write! user {:method        "update"
                                        :id            pulse-id
                                        :channel       "slack"
                                        :slack_channel "general"
                                        :schedule      {:schedule_type "daily" :schedule_hour 9}})))
         (is (= #{:email} (channel-types pulse-id))))))))

(deftest slack-control-test
  (testing "control: a user with an unrestricted view adds a Slack destination on every path"
    (with-slack
      (do-with-dashboard
       :lucky nil
       (fn [{:keys [dash-id card-id pulse-id]}]
         (is (contains? (:channels (mt/user-http-request :lucky :get 200 "pulse/form_input")) :slack))
         (is (= 200 (:status (request :lucky :post "pulse" (subscription-body dash-id card-id [slack-channel])))))
         (is (nil? (:error (metabot-subscribe! :lucky {:dashboard_id  dash-id
                                                       :slack_channel "#general"
                                                       :schedule      {:frequency "daily" :hour 9}}))))
         (is (not (:error? (mcp-write! :lucky {:method        "update"
                                               :id            pulse-id
                                               :channel       "slack"
                                               :slack_channel "general"
                                               :schedule      {:schedule_type "daily" :schedule_hour 9}})))))))))

(deftest sandboxed-user-cannot-add-slack-test
  (testing "A sandboxed user cannot create a Slack destination (docs/permissions/notifications.md; `GET
            /api/pulse/form_input` hides Slack from them)"
    (do-as-sandboxed check-slack-refused-on-every-path)))

(deftest impersonated-user-cannot-add-slack-test
  (testing "A user under connection impersonation cannot create a Slack destination (docs/permissions/notifications.md;
            `GET /api/pulse/form_input` hides Slack from them)"
    (do-as-impersonated check-slack-refused-on-every-path)))

(deftest tenant-user-cannot-add-slack-test
  (testing "A tenant user cannot create a Slack destination (`GET /api/pulse/form_input` hides Slack from any user
            with a tenant)"
    (do-as-tenant-user (fn [user coll _] (check-slack-refused-on-every-path user coll)))))

;;; ---------------------------------------------- invisible recipients --------------------------------------------

(defn- check-invisible-recipient-refused-on-every-path
  "Assert that `user` cannot add `hidden-id`, a user the read path hides from them, as a recipient of a subscription
  to a dashboard in `collection-id`. The status class is 4xx: no path enforces this today."
  [user collection-id hidden-id]
  (let [hidden-email (t2/select-one-fn :email :model/User :id hidden-id)]
    (mt/with-fake-inbox
      (do-with-dashboard
       user collection-id
       (fn [{:keys [dash-id card-id pulse-id]}]
         (testing "premise: the read path hides the user"
           (t2/insert! :model/PulseChannelRecipient
                       {:pulse_channel_id (t2/select-one-pk :model/PulseChannel :pulse_id pulse-id)
                        :user_id          hidden-id})
           (is (not (str/includes? (pr-str (mt/user-http-request user :get 200 (str "pulse/" pulse-id)))
                                   hidden-email)))
           (t2/delete! :model/PulseChannelRecipient :user_id hidden-id))
         (testing "POST /api/pulse"
           (let [body (subscription-body dash-id card-id [(email-channel [{:id (user-id user)} {:id hidden-id}])])
                 resp (request user :post "pulse" body)]
             (is (client-error? resp) (str "status " (:status resp)))
             (is (not (str/includes? (pr-str (:body resp)) hidden-email))
                 "the response must not disclose the hidden user")
             (is (zero? (t2/count :model/Pulse :name (:name body))))))
         (testing "PUT /api/pulse/:id"
           (let [resp (request user :put (str "pulse/" pulse-id)
                               {:channels [(email-channel [{:id (user-id user)} {:id hidden-id}])]})]
             (is (client-error? resp) (str "status " (:status resp)))
             (is (not (str/includes? (pr-str (:body resp)) hidden-email))
                 "the response must not disclose the hidden user")
             (is (not (contains? (recipient-user-ids pulse-id) hidden-id)))))
         (testing "POST /api/pulse/test"
           (let [sent (pulse.test-util/with-captured-channel-send-messages!
                        (let [resp (request user :post "pulse/test"
                                            (subscription-body dash-id card-id
                                                               [(email-channel [{:id hidden-id :email hidden-email}])]))]
                          (is (client-error? resp) (str "status " (:status resp)))))]
             (is (not-any? #(contains? (set (:recipients %)) hidden-email) (:channel/email sent)))))
         (testing "MCP subscription_write create"
           (let [before (t2/count :model/Pulse :dashboard_id dash-id)
                 result (mcp-write! user {:method       "create"
                                          :dashboard_id dash-id
                                          :schedule     {:schedule_type "daily" :schedule_hour 9}
                                          :recipients   [(user-id user) hidden-id]})]
             (is (:error? result))
             (is (not (str/includes? (str (:text result)) hidden-email)))
             (is (= before (t2/count :model/Pulse :dashboard_id dash-id)))))
         (testing "MCP subscription_write update"
           (let [result (mcp-write! user {:method     "update"
                                          :id         pulse-id
                                          :recipients [(user-id user) hidden-id]})]
             (is (:error? result))
             (is (not (str/includes? (str (:text result)) hidden-email)))
             (is (not (contains? (recipient-user-ids pulse-id) hidden-id))))))))))

(deftest tenant-user-cannot-add-other-tenant-recipient-test
  (testing "A tenant user cannot add a user of another tenant as a recipient"
    (do-as-tenant-user (fn [user coll other] (check-invisible-recipient-refused-on-every-path user coll other)))))

(deftest sandboxed-user-cannot-add-other-user-recipient-test
  (testing "A sandboxed user cannot add another user as a recipient: the read path shows them only themselves"
    (do-as-sandboxed (fn [user coll] (check-invisible-recipient-refused-on-every-path user coll (mt/user->id :lucky))))))

;;; ----------------------------------------------- unknown parameters ---------------------------------------------

(deftest unknown-subscription-parameter-is-refused-test
  (testing "With `dashboard-subscription-filters`, a parameter id the dashboard lacks is ignored at send time, so a
            write that sets it is refused with a 400, as MCP `subscription_write` refuses it"
    (mt/with-premium-features #{:dashboard-subscription-filters}
      (do-with-dashboard
       :rasta nil
       (fn [{:keys [dash-id card-id pulse-id]}]
         (let [params [{:id "no-such-param" :name "X" :slug "x" :type "category" :value ["a"]}]
               email  (email-channel [{:id (mt/user->id :rasta)}])]
           (testing "control: a parameter the dashboard has is accepted"
             (is (= 200 (:status (request :rasta :put (str "pulse/" pulse-id)
                                          {:parameters [{:id "p1" :name "P" :slug "p" :type "category"
                                                         :value ["a"]}]})))))
           (testing "POST /api/pulse"
             (let [body (assoc (subscription-body dash-id card-id [email]) :parameters params)]
               (is (= 400 (:status (request :rasta :post "pulse" body))))
               (is (zero? (t2/count :model/Pulse :name (:name body))))))
           (testing "PUT /api/pulse/:id"
             (is (= 400 (:status (request :rasta :put (str "pulse/" pulse-id) {:parameters params}))))
             (is (= ["p1"] (map :id (t2/select-one-fn :parameters :model/Pulse :id pulse-id)))))
           (testing "POST /api/pulse/test"
             (pulse.test-util/with-captured-channel-send-messages!
               (is (= 400 (:status (request :rasta :post "pulse/test"
                                            (assoc (subscription-body dash-id card-id [email])
                                                   :parameters params)))))))))))))

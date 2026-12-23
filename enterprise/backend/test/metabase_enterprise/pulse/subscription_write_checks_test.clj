(ns metabase-enterprise.pulse.subscription-write-checks-test
  "Checks that every dashboard-subscription write path must run for users whose view of Metabase is narrowed:
  sandboxed users, users under connection impersonation, and tenant users. The paths are `POST /api/pulse`,
  `PUT /api/pulse/:id`, `POST /api/pulse/test`, Metabot `create_dashboard_subscription` and MCP
  `subscription_write`. Each test asserts the correct behavior: the write is refused, nothing is stored, and
  nothing is sent. Also: a write is judged on what it adds, a missing user id is answered like a hidden one, and a
  scheduled send skips only the addresses that the allow-list excludes."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.impersonation.util-test :as impersonation.util-test]
   [metabase-enterprise.test :as met]
   [metabase.api-scope.core :as api-scope]
   [metabase.audit-app.core :as audit]
   [metabase.channel.email.messages :as messages]
   [metabase.channel.settings :as channel.settings]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.mcp.v2.registry :as registry]
   [metabase.mcp.v2.test-util :as v2.tu]
   [metabase.mcp.v2.tools.subscription :as tools.subscription]
   [metabase.metabot.tools.core :as tools.core]
   [metabase.metabot.tools.runtime :as tools.runtime]
   [metabase.metabot.tools.subscriptions :as agent-subscriptions]
   [metabase.notification.test-util :as notification.tu]
   [metabase.permissions.core :as perms]
   [metabase.permissions.models.permissions-group-membership :as perms-group-membership]
   [metabase.pulse.models.pulse :as models.pulse]
   [metabase.pulse.send :as pulse.send]
   [metabase.pulse.test-util :as pulse.test-util]
   [metabase.test :as mt]
   [metabase.util.recognitum :as u.rec]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(comment tools.subscription/keep-me)

;;; ------------------------------------------------------ helpers -------------------------------------------------

(defmacro ^:private with-slack
  "Run `body` with Slack connected, and `#general` and `#finance` as the channels in Metabase's Slack cache."
  [& body]
  `(mt/with-dynamic-fn-redefs [channel.settings/slack-configured?                  (constantly true)
                               channel.settings/slack-cached-channels-and-usernames
                               (constantly {:channels [{:type "channel" :name "general" :display-name "#general"
                                                        :id "C3MJRZ9EUVA"}
                                                       {:type "channel" :name "finance" :display-name "#finance"
                                                        :id "C4FINANCE00"}]})]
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

(defn- venues-count-query []
  (let [mp (mt/metadata-provider)]
    (lib/aggregate (lib/query mp (lib.metadata/table mp (mt/id :venues))) (lib/count))))

(defn- do-with-dashboard!
  "Call `f` with the ids of a dashboard in `collection-id` that holds one card, and of an email subscription to it
  that `user` created through `POST /api/pulse` with themselves as the only recipient."
  [user collection-id f]
  (mt/with-model-cleanup [:model/Pulse]
    (mt/with-temp [:model/Card          {card-id :id} {:collection_id collection-id
                                                       :dataset_query (venues-count-query)}
                   :model/Dashboard     {dash-id :id} {:collection_id collection-id
                                                       :parameters    [{:id "p1" :name "P" :slug "p" :type "category"}]}
                   :model/DashboardCard _             {:dashboard_id dash-id :card_id card-id}]
      (let [own (mt/user-http-request user :post 200 "pulse"
                                      (subscription-body dash-id card-id [(email-channel [{:id (user-id user)}])]))]
        (f {:dash-id dash-id :card-id card-id :pulse-id (:id own)})))))

;;; ---------------------------------------------- narrowed-view users ---------------------------------------------

(defn- do-as-sandboxed! [f]
  (met/with-gtaps! {:gtaps {:venues {}}}
    (f :rasta nil)))

(defn- do-as-impersonated! [f]
  (mt/with-premium-features #{:advanced-permissions}
    (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "role"}]
                                                   :attributes     {"role" "reader"}}
      (f :rasta nil))))

(defn- do-as-tenant-user!
  "Call `f` with a tenant user, their tenant collection, and a user of another tenant."
  [f]
  (mt/with-premium-features #{:tenants}
    (mt/with-temporary-setting-values [use-tenants true]
      (mt/with-temp [:model/Tenant {tenant-a :id coll-a :tenant_collection_id} {:name "Tenant A" :slug "tenant-a"}
                     :model/Tenant {tenant-b :id}                             {:name "Tenant B" :slug "tenant-b"}
                     :model/User   {alice :id}                                {:tenant_id tenant-a}
                     :model/User   {bob :id}                                  {:tenant_id tenant-b}]
        ;; `with-temp` puts a User in no group; without All tenant users, Alice may use no MCP tool
        (perms/allow-changing-all-external-users-group-members
         (perms-group-membership/add-users-to-groups!
          [{:user alice :group (:id (perms/all-external-users-group))}
           {:user bob :group (:id (perms/all-external-users-group))}]))
        (f alice coll-a bob)))))

;;; ------------------------------------------------ Slack destinations --------------------------------------------

(defn- check-slack-refused-on-every-path!
  "Assert that `user` cannot add a Slack destination to a subscription of a dashboard in `collection-id`."
  [user collection-id]
  (with-slack
    (do-with-dashboard!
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
      (do-with-dashboard!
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
    (do-as-sandboxed! check-slack-refused-on-every-path!)))

(deftest impersonated-user-cannot-add-slack-test
  (testing "A user under connection impersonation cannot create a Slack destination (docs/permissions/notifications.md;
            `GET /api/pulse/form_input` hides Slack from them)"
    (do-as-impersonated! check-slack-refused-on-every-path!)))

(deftest tenant-user-cannot-add-slack-test
  (testing "A tenant user cannot create a Slack destination (`GET /api/pulse/form_input` hides Slack from any user
            with a tenant)"
    (do-as-tenant-user! (fn [user coll _] (check-slack-refused-on-every-path! user coll)))))

(defn- put-answer
  "The answer to `user`'s `PUT` of `body` to subscription `pulse-id`: the status, and the body of a refusal."
  [user pulse-id body]
  (let [response (request user :put (str "pulse/" pulse-id) body)]
    (select-keys response (if (= 200 (:status response)) [:status] [:status :body]))))

(defn- slack-targets-of-next-send!
  "The Slack channels that the scheduled send of subscription `pulse-id` posts to."
  [pulse-id]
  (notification.tu/with-channel-fixtures [:channel/slack]
    (->> (notification.tu/with-captured-channel-send!
           (pulse.send/send-pulse! (models.pulse/retrieve-pulse pulse-id)))
         :channel/slack
         (map :channel)
         set)))

(defn- check-stored-slack-target-is-kept!
  "Assert that `user`, who may add no Slack target, cannot change the one that an admin added to the user's subscription
  of a dashboard in `collection-id`, by its name or by its id."
  [user collection-id]
  (with-slack
    (do-with-dashboard!
     user collection-id
     (fn [{:keys [pulse-id]}]
       (let [stored      {:channel "#general" :channel_id "C3MJRZ9EUVA"}
             _           (mt/user-http-request :crowberto :put 200 (str "pulse/" pulse-id)
                                               {:channels [(assoc slack-channel :details stored)]})
             channel-id  (t2/select-one-pk :model/PulseChannel :pulse_id pulse-id)
             put-target! (fn [details]
                           (:status (put-answer user pulse-id
                                                {:channels [(assoc slack-channel :id channel-id :details details)]})))]
         (testing "control: the subscription posts to the stored channel, and an update that keeps the target is accepted"
           (is (= #{"C3MJRZ9EUVA"} (slack-targets-of-next-send! pulse-id)))
           (is (= 200 (put-target! stored))))
         (testing "control: an update to another name is refused"
           (is (= 403 (put-target! {:channel "#finance" :channel_id "C4FINANCE00"}))))
         (testing "an update to another channel_id under the stored name is refused"
           (is (= 403 (put-target! (assoc stored :channel_id "C4FINANCE00")))))
         (testing "the next send goes to the stored channel"
           (is (= #{"C3MJRZ9EUVA"} (slack-targets-of-next-send! pulse-id)))))))))

(deftest tenant-user-cannot-change-stored-slack-channel-test
  (testing "A tenant user cannot point the Slack destination of their subscription at another channel"
    (do-as-tenant-user! (fn [user coll _] (check-stored-slack-target-is-kept! user coll)))))

(deftest sandboxed-user-cannot-change-stored-slack-channel-test
  (testing "A sandboxed user cannot point the Slack destination of their subscription at another channel"
    (do-as-sandboxed! check-stored-slack-target-is-kept!)))

;;; ---------------------------------------------- invisible recipients --------------------------------------------

(defn- check-invisible-recipient-refused-on-every-path!
  "Assert that `user` cannot add `hidden-id`, a user the read path hides from them, as a recipient of a subscription
  to a dashboard in `collection-id`: each path answers with a 4xx."
  [user collection-id hidden-id]
  (let [hidden-email (t2/select-one-fn :email :model/User :id hidden-id)]
    (mt/with-fake-inbox
      (do-with-dashboard!
       user collection-id
       (fn [{:keys [dash-id card-id pulse-id]}]
         (testing "premise: the read path hides the user"
           (u.rec/with-unproven-write [:model/PulseChannelRecipient]
             "test setup: a recipient the actor may not see, stored as an earlier write could have stored it"
             (t2/insert! :model/PulseChannelRecipient
                         {:pulse_channel_id (t2/select-one-pk :model/PulseChannel :pulse_id pulse-id)
                          :user_id          hidden-id}))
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
    (do-as-tenant-user! (fn [user coll other] (check-invisible-recipient-refused-on-every-path! user coll other)))))

(deftest sandboxed-user-cannot-add-other-user-recipient-test
  (testing "A sandboxed user cannot add another user as a recipient: the read path shows them only themselves"
    (do-as-sandboxed! (fn [user coll] (check-invisible-recipient-refused-on-every-path! user coll (mt/user->id :lucky))))))

(defn- do-with-hidden-recipient-subscription!
  "Call `f` with a subscription that Alice created and an admin added Bob to. Alice may see neither Bob nor Carol, of
  another tenant; Carol is not a recipient. `f` gets `{:pulse-id .. :channel-id .. :alice .. :bob .. :carol ..}`, with
  the users' ids."
  [f]
  (do-as-tenant-user!
   (fn [alice collection-id bob]
     (mt/with-temp [:model/User {carol :id} {:tenant_id (t2/select-one-fn :tenant_id :model/User :id bob)}]
       (do-with-dashboard!
        alice collection-id
        (fn [{:keys [pulse-id]}]
          (let [channel-id (t2/select-one-pk :model/PulseChannel :pulse_id pulse-id)]
            (mt/user-http-request :crowberto :put 200 (str "pulse/" pulse-id)
                                  {:channels [(assoc (email-channel [{:id alice} {:id bob}]) :id channel-id)]})
            (testing "premise: Bob is stored as a recipient, and Alice is shown only herself"
              (is (= #{alice bob} (recipient-user-ids pulse-id)))
              (is (= [alice] (->> (mt/user-http-request alice :get 200 (str "pulse/" pulse-id))
                                  :channels
                                  (mapcat :recipients)
                                  (map :id)))))
            (f {:pulse-id pulse-id :channel-id channel-id :alice alice :bob bob :carol carol}))))))))

(defn- user-email [id]
  (t2/select-one-fn :email :model/User :id id))

(deftest update-by-a-stranger-gets-one-answer-test
  (testing "PUT /api/pulse/:id by a user who may neither read nor edit the subscription gets the same answer whatever
            the request says about a user the caller may not see"
    (do-with-hidden-recipient-subscription!
     (fn [{:keys [pulse-id channel-id alice bob carol]}]
       (let [put-recipient! (fn [user recipient]
                              (put-answer user pulse-id {:channels [(assoc (email-channel [recipient]) :id channel-id)]}))]
         (testing "premise: Rasta may not read the subscription"
           (mt/user-http-request :rasta :get 403 (str "pulse/" pulse-id)))
         (testing "control: the same request succeeds for the subscription's creator"
           (is (= {:status 200} (put-recipient! alice {:id alice}))))
         (testing "control: a request that names only Rasta is a plain 403"
           (is (= {:status 403 :body "You don't have permissions to do that."}
                  (put-recipient! :rasta {:id (mt/user->id :rasta)}))))
         (testing "a user who is a recipient, and a user who is not"
           (is (= (put-recipient! :rasta {:id bob})
                  (put-recipient! :rasta {:id carol}))))
         (testing "a recipient's own address, and another address"
           (is (= (put-recipient! :rasta {:id bob :email (user-email bob)})
                  (put-recipient! :rasta {:id bob :email "another@example.com"})))))))))

(deftest update-that-names-a-hidden-user-gets-one-answer-test
  (testing "PUT /api/pulse/:id by the creator that names a user the creator may not see gets the same answer whether
            that user is a recipient or not"
    (do-with-hidden-recipient-subscription!
     (fn [{:keys [pulse-id channel-id alice bob carol]}]
       (let [put-recipients! (fn [& ids]
                               (put-answer alice pulse-id
                                           {:channels [(assoc (email-channel (mapv #(hash-map :id %) ids)) :id channel-id)]}))]
         (testing "control: an update that names only the creator succeeds, and keeps the hidden recipient"
           (is (= {:status 200} (put-recipients! alice)))
           (is (= #{alice bob} (recipient-user-ids pulse-id))))
         (is (= (put-recipients! alice carol)
                (put-recipients! alice bob))))))))

(deftest update-with-the-address-of-a-hidden-recipient-gets-one-answer-test
  (testing "PUT /api/pulse/:id by the creator gets the same answer whether the address it gives for a recipient the
            creator may not see is that recipient's or not"
    (do-with-hidden-recipient-subscription!
     (fn [{:keys [pulse-id channel-id alice bob]}]
       (let [put-recipient! (fn [recipient]
                              (put-answer alice pulse-id
                                          {:channels [(assoc (email-channel [recipient]) :id channel-id)]}))]
         (testing "control: the address of a recipient the creator may see is checked"
           (is (= {:status 200} (put-recipient! {:id alice :email (user-email alice)})))
           (is (= {:status 403 :body (format "Wrong email address for User %d." alice)}
                  (put-recipient! {:id alice :email "another@example.com"}))))
         (is (= (put-recipient! {:id bob :email (user-email bob)})
                (put-recipient! {:id bob :email "another@example.com"}))))))))

(deftest slack-channel-that-names-a-hidden-user-gets-one-answer-test
  (testing "PUT /api/pulse/:id by the creator that names, on a stored Slack channel, a user the creator may not see gets the
            same answer whether the address it gives is that user's or not"
    (do-with-hidden-recipient-subscription!
     (fn [{:keys [pulse-id channel-id alice bob]}]
       (with-slack
         (let [email (assoc (email-channel [{:id alice}]) :id channel-id)
               _     (mt/user-http-request :crowberto :put 200 (str "pulse/" pulse-id) {:channels [email slack-channel]})
               slack (assoc slack-channel :id (t2/select-one-pk :model/PulseChannel :pulse_id pulse-id :channel_type :slack))
               put!  (fn [recipients]
                       (put-answer alice pulse-id {:channels [email (assoc slack :recipients recipients)]}))]
           (testing "control: the stored Slack channel, sent back without recipients"
             (is (= {:status 200} (put! []))))
           (is (= (put! [{:id bob :email (user-email bob)}])
                  (put! [{:id bob :email "another@example.com"}])))))))))

(deftest mcp-update-that-names-a-hidden-user-gets-one-answer-test
  (testing "MCP subscription_write by the creator"
    (do-with-hidden-recipient-subscription!
     (fn [{:keys [pulse-id alice bob carol]}]
       (let [update! #(mcp-write! alice (merge {:method "update" :id pulse-id} %))]
         (testing "an update that names no hidden user succeeds, and keeps the hidden recipient"
           (doseq [args [{:schedule {:schedule_type "daily" :schedule_hour 11}}
                         {:recipients [alice]}]]
             (testing (pr-str args)
               (is (=? {:error? false} (update! args)))
               (is (= #{alice bob} (recipient-user-ids pulse-id))))))
         (testing "a user the creator may not see gets the same answer whether that user is a recipient or not"
           (let [recipient (update! {:recipients [bob]})
                 other     (update! {:recipients [carol]})]
             (is (:error? recipient))
             (is (= (str/replace (:text recipient) (str bob) "<id>")
                    (str/replace (:text other) (str carol) "<id>"))))))))))

(defn- recipient-ids-by-channel
  "A map of the id of each channel of subscription `pulse-id` to the set of its recipients' user ids."
  [pulse-id]
  (into {}
        (map (fn [channel-id]
               [channel-id (t2/select-fn-set :user_id :model/PulseChannelRecipient :pulse_channel_id channel-id)]))
        (t2/select-pks-set :model/PulseChannel :pulse_id pulse-id)))

(defn- save-as-shown!
  "Send the channels that `GET /api/pulse/:id` shows `user` back in a `PUT`, unchanged."
  [user pulse-id]
  (mt/user-http-request user :put 200 (str "pulse/" pulse-id)
                        (select-keys (mt/user-http-request user :get 200 (str "pulse/" pulse-id)) [:channels])))

(deftest update-keeps-the-hidden-recipients-of-each-channel-test
  (testing "PUT /api/pulse/:id by a creator who may not see some recipients leaves each email channel its own"
    (do-as-tenant-user!
     (fn [alice collection-id bob]
       (mt/with-temp [:model/User {carol :id} {:tenant_id (t2/select-one-fn :tenant_id :model/User :id bob)}]
         (do-with-dashboard!
          alice collection-id
          (fn [{:keys [dash-id card-id]}]
            (let [morning  (email-channel [{:id alice}])
                  {:keys [id channels]} (mt/user-http-request alice :post 200 "pulse"
                                                              (subscription-body dash-id card-id
                                                                                 [morning (assoc morning :schedule_hour 20)]))
                  [first-id second-id] (map :id (sort-by :schedule_hour channels))
                  expected {first-id #{alice bob} second-id #{alice carol}}]
              (mt/user-http-request :crowberto :put 200 (str "pulse/" id)
                                    {:channels [(assoc (email-channel [{:id alice} {:id bob}]) :id first-id)
                                                (assoc (email-channel [{:id alice} {:id carol}])
                                                       :id second-id :schedule_hour 20)]})
              (testing "premise: each channel stores its own recipients"
                (is (= expected (recipient-ids-by-channel id))))
              (testing "control: an admin, who is shown every recipient"
                (save-as-shown! :crowberto id)
                (is (= expected (recipient-ids-by-channel id))))
              (testing "the creator, who is shown only herself"
                (save-as-shown! alice id)
                (is (= expected (recipient-ids-by-channel id))))))))))))

;;; ----------------------------------------------- unknown parameters ---------------------------------------------

(deftest unknown-subscription-parameter-is-refused-test
  (testing "With `dashboard-subscription-filters`, a parameter id the dashboard lacks is ignored at send time, so a
            write that sets it is refused with a 400, as MCP `subscription_write` refuses it"
    (mt/with-premium-features #{:dashboard-subscription-filters}
      (do-with-dashboard!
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

(deftest added-filter-needs-read-access-to-the-dashboard-test
  (testing "A creator who may edit a subscription and not read its dashboard, as for a usage-analytics dashboard while the
            plan has no usage analytics, adds no filter value and learns no filter id. Other edits work."
    (mt/with-premium-features #{:dashboard-subscription-filters}
      (mt/with-temp [:model/Collection {coll-id :id :as coll} {}]
        (perms/grant-collection-read-permissions! (perms/all-users-group) coll)
        (do-with-dashboard!
         :rasta coll-id
         (fn [{:keys [dash-id pulse-id]}]
           (let [filter-value #(hash-map :id % :name "P" :slug "p" :type "category" :value ["a"])
                 put          #(request :rasta :put (str "pulse/" pulse-id) %)
                 mcp-update   #(mcp-write! :rasta (merge {:method "update" :id pulse-id} %))
                 forbidden    {:status 403 :body "You don't have permissions to do that."}
                 hidden       {:audit-collection-id coll-id :custom-reports-collection-id nil}]
             (testing "control: a creator who can read the dashboard is told which filter is unknown"
               (is (= {:status 400 :body "The dashboard has no parameter guess."} (put {:parameters [(filter-value "guess")]})))
               (is (re-find #"p1" (:text (mcp-update {:parameters [{:id "guess" :value ["a"]}]})))))
             (mt/with-dynamic-fn-redefs [audit/audit-collection-ids (constantly hidden)]
               (testing "premise: the dashboard is hidden from its reader"
                 (mt/user-http-request :rasta :get 403 (str "dashboard/" dash-id)))
               (testing "PUT /api/pulse/:id"
                 (is (= forbidden (put {:parameters [(filter-value "p1")]})))
                 (is (= forbidden (put {:parameters [(filter-value "guess")]}))))
               (testing "MCP subscription_write"
                 (let [known   (mcp-update {:parameters [{:id "p1" :value ["a"]}]})
                       unknown (mcp-update {:parameters [{:id "guess" :value ["a"]}]})]
                   (is (:error? known))
                   (is (= known unknown))
                   (is (not (re-find #"p1" (:text unknown))))))
               (testing "other edits"
                 (is (= 200 (:status (put {:name "New name"}))))
                 (is (= 200 (:status (put {:channels [(assoc (email-channel [{:id (mt/user->id :rasta)}]) :schedule_hour 11)]}))))
                 (is (=? {:error? false} (mcp-update {:archived true}))))))))))))

;;; ------------------------------------------------- added values -------------------------------------------------

(deftest missing-user-id-answers-like-a-hidden-user-test
  (testing "A user id that names no user gets the answer of the id of a tenant user the actor may not see"
    (mt/with-premium-features #{:tenants}
      (mt/with-temporary-setting-values [use-tenants true]
        (mt/with-temp [:model/Tenant {tenant-id :id} {:name "Tenant A" :slug "tenant-a"}
                       :model/User   {bob-id :id}    {:tenant_id tenant-id}]
          (do-with-dashboard!
           :rasta nil
           (fn [{:keys [dash-id card-id pulse-id]}]
             (let [forbidden? #(= 403 (:status %))]
               (pulse.test-util/with-captured-channel-send-messages!
                 (doseq [[path answer-for refused?]
                         [["POST /api/pulse"
                           #(request :rasta :post "pulse" (subscription-body dash-id card-id [(email-channel [{:id %}])]))
                           forbidden?]
                          ["PUT /api/pulse/:id"
                           #(request :rasta :put (str "pulse/" pulse-id) {:channels [(email-channel [{:id %}])]})
                           forbidden?]
                          ["POST /api/pulse/test"
                           #(request :rasta :post "pulse/test"
                                     (subscription-body dash-id card-id [(email-channel [{:id % :email "guess@example.com"}])]))
                           forbidden?]
                          ["MCP subscription_write create"
                           #(mcp-write! :rasta {:method       "create"
                                                :dashboard_id dash-id
                                                :schedule     {:schedule_type "daily" :schedule_hour 9}
                                                :recipients   [%]})
                           :error?]
                          ["MCP subscription_write update"
                           #(mcp-write! :rasta {:method "update" :id pulse-id :recipients [%]})
                           :error?]]]
                   (testing path
                     (let [hidden (answer-for bob-id)]
                       (testing "premise: a tenant user is hidden from Rasta, who has no tenant"
                         (is (refused? hidden) (pr-str hidden)))
                       (testing "a missing user id, apart from the id that the request gave"
                         (is (= (str/replace (pr-str hidden) (str bob-id) "2147483000")
                                (pr-str (answer-for 2147483000)))))))))))))))))

(deftest stored-address-outside-the-allow-list-is-not-judged-again-test
  (testing "A subscription with a stored address outside the allow-list can still be edited, but an edit that adds
            such an address is refused"
    (mt/with-premium-features #{:email-allow-list}
      (mt/with-temporary-setting-values [subscription-allowed-domains "metabase.com"]
        (do-with-dashboard!
         :rasta nil
         (fn [{:keys [dash-id card-id]}]
           (let [pulse (pulse.test-util/create-pulse!
                        (subscription-body dash-id card-id [(email-channel [{:email "old@disallowed-domain.com"}])]))
                 url   (str "pulse/" (:id pulse))]
             (is (= 200 (:status (request :crowberto :put url {:name "New name"}))))
             (is (= {:status 403 :body "The following email addresses are not allowed: new@disallowed-domain.com"}
                    (request :crowberto :put url
                             {:channels [(email-channel [{:email "old@disallowed-domain.com"}
                                                         {:email "new@disallowed-domain.com"}])]}))))))))))

(defn- emailed-addresses!
  "The addresses that the scheduled send of subscription `pulse-id` emails."
  [pulse-id]
  (notification.tu/with-channel-fixtures [:channel/email]
    (->> (notification.tu/with-captured-channel-send!
           (pulse.send/send-pulse! (models.pulse/retrieve-pulse pulse-id)))
         :channel/email
         (mapcat :recipients)
         set)))

(deftest scheduled-send-skips-only-addresses-outside-the-allow-list-test
  (testing "After the allow-list is narrowed, the scheduled send of a subscription emails every recipient the list
            permits, and skips only the addresses it excludes"
    (do-with-dashboard!
     :rasta nil
     (fn [{:keys [dash-id card-id]}]
       (let [{pulse-id :id} (mt/user-http-request :rasta :post 200 "pulse"
                                                  (subscription-body dash-id card-id
                                                                     [(email-channel [{:id (mt/user->id :rasta)}
                                                                                      {:email "ok@metabase.com"}
                                                                                      {:email "no@disallowed.com"}])]))]
         (testing "control: with no allow-list the send reaches every address"
           (is (= #{"rasta@metabase.com" "ok@metabase.com" "no@disallowed.com"} (emailed-addresses! pulse-id))))
         (mt/with-premium-features #{:email-allow-list}
           (mt/with-temporary-setting-values [subscription-allowed-domains "metabase.com"]
             (is (= #{"rasta@metabase.com" "ok@metabase.com"} (emailed-addresses! pulse-id))))))))))

(deftest unsubscribe-and-undo-test
  (testing "Unsubscribing works while another stored address is outside the allow-list, and undoing the unsubscribe
            adds an address back only if the allow-list lets it in"
    (mt/with-premium-features #{:email-allow-list}
      (mt/with-temporary-setting-values [subscription-allowed-domains nil]
        (do-with-dashboard!
         :rasta nil
         (fn [{:keys [dash-id card-id]}]
           (let [pulse        (pulse.test-util/create-pulse!
                               (subscription-body dash-id card-id [(email-channel [{:email "old@disallowed-domain.com"}
                                                                                   {:email "new@disallowed-domain.com"}
                                                                                   {:email "a@metabase.com"}])]))
                 pulse-id     (:id pulse)
                 unsubscribe! (fn [email]
                                (:undo_token
                                 (mt/client :post 200 "pulse/unsubscribe"
                                            {:pulse-id pulse-id
                                             :email    email
                                             :hash     (messages/generate-pulse-unsubscribe-hash pulse-id email)})))
                 undo!        (fn [status token]
                                (mt/client :post status "pulse/unsubscribe/undo" {:undo_token token}))
                 emails       #(set (t2/select-one-fn (comp :emails :details) :model/PulseChannel :pulse_id pulse-id))]
             (mt/with-temporary-setting-values [subscription-allowed-domains "metabase.com"]
               (let [allowed-token    (unsubscribe! "a@metabase.com")
                     disallowed-token (unsubscribe! "new@disallowed-domain.com")]
                 (is (= #{"old@disallowed-domain.com"} (emails)))
                 (is (= "The following email addresses are not allowed: new@disallowed-domain.com"
                        (undo! 403 disallowed-token)))
                 (undo! 200 allowed-token)
                 (is (= #{"old@disallowed-domain.com" "a@metabase.com"} (emails))))))))))))

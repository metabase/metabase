(ns metabase-enterprise.advanced-permissions.api.alert-write-restrictions-test
  "Restrictions on alert writes by sandboxed, impersonated and tenant users. Each test asserts the
  restriction on every alert write path, so it fails on each path that skips it."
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
   [metabase.mcp.v2.tools.alert :as tools.alert]
   [metabase.metabot.tools.core :as tools.core]
   [metabase.metabot.tools.create-alert :as tools.create-alert]
   [metabase.metabot.tools.runtime :as tools.runtime]
   [metabase.notification.core :as notification]
   [metabase.notification.test-util :as notification.tu]
   [metabase.permissions.core :as perms]
   [metabase.permissions.models.permissions-group-membership :as perms-group-membership]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.json :as json]
   [toucan2.core :as t2]))

(comment tools.alert/keep-me)

(use-fixtures :once (fixtures/initialize :test-users-personal-collections :notifications))

(def ^:private daily-cron "0 0 9 * * ? *")

(defn- personal-collection-id
  [user-id]
  (t2/select-one-pk :model/Collection :personal_owner_id user-id))

(defn- user-recipient
  [user-id]
  {:type "notification-recipient/user" :user_id user-id})

(defn- email-handler
  [& recipients]
  {:channel_type "channel/email" :recipients (vec recipients)})

(def ^:private slack-handler
  {:channel_type "channel/slack"
   :recipients   [{:type "notification-recipient/raw-value" :details {:value "#data-team"}}]})

(defn- alert-body
  [card-id handlers]
  {:payload_type  "notification/card"
   :active        true
   :payload       {:card_id card-id :send_condition "has_result" :send_once false}
   :subscriptions [{:type "notification-subscription/cron" :cron_schedule daily-cron}]
   :handlers      handlers})

(defn- slack-handler-count
  "Number of Slack handlers on alerts for `card-id`."
  [card-id]
  (let [payload-ids      (t2/select-pks-set :model/NotificationCard :card_id card-id)
        notification-ids (when (seq payload-ids)
                           (t2/select-pks-set :model/Notification :payload_type :notification/card :payload_id [:in payload-ids]))]
    (if (seq notification-ids)
      (t2/count :model/NotificationHandler :channel_type :channel/slack :notification_id [:in notification-ids])
      0)))

(def ^:private fake-slack-channels
  {:channels [{:display-name "#data-team" :name "data-team" :id "C123"}
              {:display-name "#finance" :name "finance" :id "C456"}]})

(defmacro ^:private with-slack
  [& body]
  `(mt/with-dynamic-fn-redefs [channel.settings/slack-configured?                  (constantly true)
                               channel.settings/slack-cached-channels-and-usernames (constantly fake-slack-channels)]
     ~@body))

(defmacro ^:private with-no-delivery
  [[sends] & body]
  `(let [~sends (atom 0)]
     (mt/with-dynamic-fn-redefs [notification/send-notification! (fn [& _#] (swap! ~sends inc) :done)]
       ~@body)))

(defn- put-body
  [user-id id f]
  (-> (mt/user-http-request user-id :get 200 (format "notification/%d" id))
      (dissoc :creator_id :creator)
      (update :handlers f)))

(defn- mcp-alert-write!
  "Call MCP `alert_write` as `user-id`. Returns `{:error? bool :text string}`."
  [user-id args]
  (let [{:keys [result error]} (mt/with-current-user user-id
                                 (registry/call-tool v2.tu/all-scopes nil "alert_write"
                                                     (-> args json/encode json/decode+kw)))]
    {:error? (boolean (or error (:isError result)))
     :text   (or (some-> error :message str) (-> result :content first :text))}))

(defn- metabot-create-alert!
  "Run Metabot's `create_alert` as `user-id` from Slack conversation C123."
  [user-id card-id]
  (mt/with-current-user user-id
    (tools.runtime/invoke (tools.core/entries [tools.create-alert/create-alert-tool])
                          {:profile-id  :slackbot
                           :metabot     nil
                           :user-scope  api-scope/unrestricted
                           :tool-names  #{"create_alert" "search"}
                           :memory-atom (atom {:context {:slack_channel_id "C123"}})}
                          "create_alert"
                          {:card_id card-id :send_condition "has_result" :schedule {:frequency "daily" :hour 9}})))

(defn- check-every-path-refuses-slack!
  "Assert that each alert write path refuses a Slack destination to `user-id`, who can read `card-id`.
  `user-id` must be under the restriction when this is called."
  [user-id card-id]
  (with-slack
    (testing "control: the user may create an email alert"
      (mt/user-http-request user-id :post 200 "notification" (alert-body card-id [(email-handler (user-recipient user-id))])))
    (testing "POST /api/notification"
      (let [before (slack-handler-count card-id)]
        (mt/user-http-request user-id :post 403 "notification" (alert-body card-id [slack-handler]))
        (is (= before (slack-handler-count card-id)))))
    (testing "PUT /api/notification/:id"
      (let [{id :id} (mt/user-http-request user-id :post 200 "notification"
                                           (alert-body card-id [(email-handler (user-recipient user-id))]))
            before   (slack-handler-count card-id)]
        (mt/user-http-request user-id :put 403 (format "notification/%d" id)
                              (put-body user-id id #(conj (vec %) slack-handler)))
        (is (= before (slack-handler-count card-id)))))
    (testing "POST /api/notification/send"
      (with-no-delivery [sends]
        (mt/user-http-request user-id :post 403 "notification/send" (alert-body card-id [slack-handler]))
        (is (= 0 @sends))))
    (testing "Metabot create_alert"
      (let [before          (slack-handler-count card-id)
            {:keys [error]} (metabot-create-alert! user-id card-id)]
        (is (some? error))
        (is (= before (slack-handler-count card-id)))))
    (testing "MCP alert_write create"
      (let [before (slack-handler-count card-id)]
        (is (:error? (mcp-alert-write! user-id {:method        "create"
                                                :card_id       card-id
                                                :schedule      {:schedule_type "daily" :schedule_hour 9}
                                                :channel       "slack"
                                                :slack_channel "#data-team"})))
        (is (= before (slack-handler-count card-id)))))
    (testing "MCP alert_write update"
      (let [{id :id} (mt/user-http-request user-id :post 200 "notification"
                                           (alert-body card-id [(email-handler (user-recipient user-id))]))]
        (testing "premise: the user may make another update of their own alert"
          (let [{:keys [error? text]} (mcp-alert-write! user-id {:method "update" :id id :condition {:send_once true}})]
            (is (not error?) text)))
        (let [before (slack-handler-count card-id)]
          (is (:error? (mcp-alert-write! user-id {:method "update" :id id :channel "slack" :slack_channel "#data-team"})))
          (is (= before (slack-handler-count card-id))))))))

;;; ---------------------------------------------------- Slack ----------------------------------------------------

(deftest sandboxed-user-cannot-create-slack-alerts-test
  (testing "docs/permissions/notifications.md: sandboxed users cannot create Slack alerts"
    (mt/with-model-cleanup [:model/Notification]
      (met/with-gtaps! {:gtaps {:venues {}}}
        (mt/with-temp [:model/Card {card-id :id} {:collection_id (personal-collection-id (mt/user->id :rasta))}]
          (testing "premise: rasta is sandboxed"
            (is (true? (perms/sandboxed-or-impersonated-user?))))
          (check-every-path-refuses-slack! (mt/user->id :rasta) card-id))))))

(deftest impersonated-user-cannot-create-slack-alerts-test
  (testing "docs/permissions/notifications.md: users under connection impersonation cannot create Slack alerts"
    (mt/with-premium-features #{:advanced-permissions}
      (mt/with-model-cleanup [:model/Notification]
        (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr"}]
                                                       :attributes     {"impersonation_attr" "impersonation_role"}}
          (mt/with-temp [:model/Card {card-id :id} {:collection_id (personal-collection-id (mt/user->id :rasta))}]
            (testing "premise: rasta is under connection impersonation"
              (is (true? (perms/sandboxed-or-impersonated-user?))))
            (check-every-path-refuses-slack! (mt/user->id :rasta) card-id)))))))

(defmacro ^:private with-two-tenants
  "Two tenants, a user in each, and a card in tenant A's collection. Binds `ids` to
  `{:alice-id .. :bob-id .. :card-id ..}`; Alice is in tenant A, Bob in tenant B."
  [[ids] & body]
  `(mt/with-premium-features #{:tenants}
     (mt/with-temporary-setting-values [~'use-tenants true]
       (mt/with-temp [:model/Tenant {tenant-a-id# :id, tenant-a-coll-id# :tenant_collection_id} {:name "Tenant A" :slug "tenant-a"}
                      :model/Tenant {tenant-b-id# :id}                                          {:name "Tenant B" :slug "tenant-b"}
                      :model/User   {alice-id# :id} {:tenant_id tenant-a-id# :email "alice@tenant-a.example"}
                      :model/User   {bob-id# :id}   {:tenant_id tenant-b-id# :email "bob@tenant-b.example"}
                      :model/Card   {card-id# :id}  {:collection_id tenant-a-coll-id#}]
         ;; `with-temp` puts a User in no group, where `user/create-users!` puts a tenant user in All tenant users
         (perms/allow-changing-all-external-users-group-members
          (perms-group-membership/add-users-to-groups!
           [{:user alice-id# :group (:id (perms/all-external-users-group))}
            {:user bob-id# :group (:id (perms/all-external-users-group))}]))
         (let [~ids {:alice-id alice-id# :bob-id bob-id# :card-id card-id#}]
           ~@body)))))

(deftest tenant-user-cannot-create-slack-alerts-test
  (testing "GET /api/pulse/form_input hides Slack from tenant users; the alert write paths must refuse it too"
    (mt/with-model-cleanup [:model/Notification]
      (with-two-tenants [{:keys [alice-id card-id]}]
        (testing "premise: the tenant user is not served the Slack channel type"
          (is (not (contains? (:channels (mt/user-http-request alice-id :get 200 "pulse/form_input")) :slack))))
        (check-every-path-refuses-slack! alice-id card-id)))))

(defn- alert-owned-by!
  "Create an alert on `card-id` with `handlers` as an admin, make `owner-id` its creator, and return its id."
  [owner-id card-id handlers]
  (let [{id :id} (mt/user-http-request :crowberto :post 200 "notification" (alert-body card-id handlers))]
    (mt/user-http-request :crowberto :post 200 "notification/admin/bulk"
                          {:notification_ids [id] :action "change-creator" :creator_id owner-id})
    id))

(defn- put-answer
  "The answer to `user`'s `PUT` of alert `id` with `body`: the status, and the body of a refusal."
  [user id body]
  (let [response (mt/user-http-request-full-response user :put (format "notification/%d" id) body)]
    (select-keys response (if (= 200 (:status response)) [:status] [:status :body]))))

(defn- venues-count-query []
  (let [mp (mt/metadata-provider)]
    (lib/aggregate (lib/query mp (lib.metadata/table mp (mt/id :venues))) (lib/count))))

(defn- slack-targets-of-next-send!
  "The Slack channels that alert `id` posts to when `user` sends it now."
  [user id]
  (->> (notification.tu/with-captured-channel-send!
         (mt/user-http-request user :post 200 (format "notification/%d/send" id) {}))
       :channel/slack
       (map :channel)
       set))

(defn- check-stored-slack-target-is-kept!
  "Assert that `user-id`, who can read `card-id` and may add no Slack target, cannot change the Slack target of an
  alert they own, by its name or by its id."
  [user-id card-id]
  (with-slack
    (let [stored      {:value "#data-team" :channel_id "C123"}
          id          (alert-owned-by! user-id card-id [(assoc-in slack-handler [:recipients 0 :details] stored)])
          put-target! (fn [details]
                        (let [with-details (partial mapv #(assoc % :details details))]
                          (:status (put-answer user-id id (put-body user-id id
                                                                    (partial mapv #(update % :recipients with-details)))))))]
      (testing "control: the alert posts to the stored channel, and an update that keeps the target is accepted"
        (is (= #{"C123"} (slack-targets-of-next-send! user-id id)))
        (is (= 200 (put-target! stored))))
      (testing "control: an update to another name is refused"
        (is (= 403 (put-target! {:value "#finance" :channel_id "C456"}))))
      (testing "an update to another channel_id under the stored name is refused"
        (is (= 403 (put-target! (assoc stored :channel_id "C456")))))
      (testing "the next send goes to the stored channel"
        (is (= #{"C123"} (slack-targets-of-next-send! user-id id)))))))

(deftest tenant-user-cannot-change-stored-slack-channel-test
  (testing "A tenant user cannot point the Slack destination of their alert at another channel"
    (mt/with-model-cleanup [:model/Notification]
      (with-two-tenants [{:keys [alice-id card-id]}]
        (mt/with-restored-data-perms-for-group! (:id (perms/all-external-users-group))
          (perms/set-database-permission! (perms/all-external-users-group) (mt/id) :perms/view-data :unrestricted)
          (perms/set-database-permission! (perms/all-external-users-group) (mt/id) :perms/create-queries :query-builder)
          (mt/with-temp [:model/Card {card-id :id} {:collection_id (t2/select-one-fn :collection_id :model/Card :id card-id)
                                                    :dataset_query (venues-count-query)}]
            (check-stored-slack-target-is-kept! alice-id card-id)))))))

(deftest sandboxed-user-cannot-change-stored-slack-channel-test
  (testing "A sandboxed user cannot point the Slack destination of their alert at another channel"
    (mt/with-model-cleanup [:model/Notification]
      (met/with-gtaps! {:gtaps {:venues {}}}
        (mt/with-temp [:model/Card {card-id :id} {:collection_id (personal-collection-id (mt/user->id :rasta))
                                                  :dataset_query (venues-count-query)}]
          (check-stored-slack-target-is-kept! (mt/user->id :rasta) card-id))))))

;;; ------------------------------------------------ recipient visibility -----------------------------------------------

(defn- disclosed-user-rows
  "The hydrated User rows for `user-id` in a notification response."
  [response user-id]
  (->> (:handlers response)
       (mapcat :recipients)
       (keep :user)
       (filter #(= user-id (:id %)))))

(defn- recipient-row-count
  [user-id]
  (t2/count :model/NotificationRecipient :user_id user-id))

(defn- check-every-path-refuses-invisible-recipient!
  "Assert that each alert write path refuses `writer` a user recipient `hidden` whom the writer may not see, and
  that no response carries that user's row. `writer` and `hidden` are `{:id .. :email ..}`."
  [writer hidden card-id]
  (let [writer-id (:id writer)
        hidden-id (:id hidden)]
    (testing "control: the writer may add themselves"
      (mt/user-http-request writer-id :post 200 "notification" (alert-body card-id [(email-handler (user-recipient writer-id))])))
    (testing "POST /api/notification"
      (let [before   (recipient-row-count hidden-id)
            response (mt/user-http-request writer-id :post 403 "notification"
                                           (alert-body card-id [(email-handler (user-recipient hidden-id))]))]
        (testing "no recipient row is written"
          (is (= before (recipient-row-count hidden-id))))
        (testing "the response does not carry the hidden user's row"
          (is (empty? (disclosed-user-rows response hidden-id))))))
    (testing "PUT /api/notification/:id"
      (let [{id :id} (mt/user-http-request writer-id :post 200 "notification"
                                           (alert-body card-id [(email-handler (user-recipient writer-id))]))
            before   (recipient-row-count hidden-id)
            response (mt/user-http-request writer-id :put 403 (format "notification/%d" id)
                                           (put-body writer-id id (constantly [(email-handler (user-recipient writer-id)
                                                                                              (user-recipient hidden-id))])))]
        (testing "no recipient row is written"
          (is (= before (recipient-row-count hidden-id))))
        (testing "the response does not carry the hidden user's row"
          (is (empty? (disclosed-user-rows response hidden-id))))))
    (testing "POST /api/notification/send"
      (with-no-delivery [sends]
        (mt/user-http-request writer-id :post 403 "notification/send"
                              (alert-body card-id [(email-handler (user-recipient hidden-id))]))
        (is (= 0 @sends))))
    (testing "MCP alert_write create"
      (testing "control: the response to a visible recipient names that recipient's email"
        (let [{:keys [error? text]} (mcp-alert-write! writer-id {:method     "create"
                                                                 :card_id    card-id
                                                                 :schedule   {:schedule_type "daily" :schedule_hour 9}
                                                                 :recipients [writer-id]})]
          (is (not error?))
          (is (str/includes? (str text) (:email writer)))))
      (let [before                (recipient-row-count hidden-id)
            {:keys [error? text]} (mcp-alert-write! writer-id {:method     "create"
                                                               :card_id    card-id
                                                               :schedule   {:schedule_type "daily" :schedule_hour 9}
                                                               :recipients [hidden-id]})]
        (is error?)
        (testing "no recipient row is written"
          (is (= before (recipient-row-count hidden-id))))
        (testing "the response does not name the hidden user's email"
          (is (not (str/includes? (str text) (:email hidden)))))))
    (testing "MCP alert_write update"
      (let [{id :id} (mt/user-http-request writer-id :post 200 "notification"
                                           (alert-body card-id [(email-handler (user-recipient writer-id))]))]
        (testing "premise: the writer may make another update of their own alert"
          (let [{:keys [error? text]} (mcp-alert-write! writer-id {:method "update" :id id :condition {:send_once true}})]
            (is (not error?) text)))
        (let [before                (recipient-row-count hidden-id)
              {:keys [error? text]} (mcp-alert-write! writer-id {:method     "update"
                                                                 :id         id
                                                                 :recipients [writer-id hidden-id]})]
          (is error?)
          (testing "no recipient row is written"
            (is (= before (recipient-row-count hidden-id))))
          (testing "the response does not name the hidden user's email"
            (is (not (str/includes? (str text) (:email hidden))))))))))

(deftest tenant-user-cannot-add-another-tenants-user-test
  (testing "A tenant user cannot add a user of another tenant as a recipient, and is not shown that user's row"
    (mt/with-model-cleanup [:model/Notification]
      (with-two-tenants [{:keys [alice-id bob-id card-id]}]
        (check-every-path-refuses-invisible-recipient! {:id alice-id :email "alice@tenant-a.example"}
                                                       {:id bob-id :email "bob@tenant-b.example"}
                                                       card-id)))))

(deftest sandboxed-user-cannot-add-other-users-test
  (testing "A sandboxed user sees only themselves among recipients, so cannot add another user"
    (mt/with-model-cleanup [:model/Notification]
      (mt/with-temp [:model/User {other-id :id} {:email "other@internal.example"}]
        (met/with-gtaps! {:gtaps {:venues {}}}
          (mt/with-temp [:model/Card {card-id :id} {:collection_id (personal-collection-id (mt/user->id :rasta))}]
            (check-every-path-refuses-invisible-recipient! {:id (mt/user->id :rasta) :email "rasta@metabase.com"}
                                                           {:id other-id :email "other@internal.example"}
                                                           card-id)))))))

(defn- recipient-user-ids
  [notification]
  (set (keep :user_id (mapcat :recipients (:handlers notification)))))

(defn- mcp-get-alert
  "Read alert `id` through MCP `get_content` as `user-id`. Returns `{:error? bool :text string}`."
  [user-id id]
  (let [{:keys [result error]} (mt/with-current-user user-id
                                 (registry/call-tool v2.tu/all-scopes nil "get_content"
                                                     {:items [{:type "alert" :id id}]}))]
    {:error? (boolean (or error (:isError result)))
     :text   (or (some-> error :message str) (-> result :content first :text))}))

(deftest alert-reads-hide-recipients-the-reader-may-not-see-test
  (testing "Alert reads show a non-admin only the user recipients the subscription rule lets them see: a user with no
            tenant sees no tenant user"
    (mt/with-model-cleanup [:model/Notification]
      (with-two-tenants [{:keys [bob-id]}]
        (mt/with-temp [:model/Card {card-id :id} {:collection_id (personal-collection-id (mt/user->id :rasta))}]
          (let [rasta-id (mt/user->id :rasta)
                url      #(format "notification/%d" %)
                {id :id} (mt/user-http-request :crowberto :post 200 "notification"
                                               (alert-body card-id [(email-handler (user-recipient rasta-id)
                                                                                   (user-recipient bob-id))]))]
            (testing "control: an admin sees both recipients"
              (is (= #{rasta-id bob-id} (recipient-user-ids (mt/user-http-request :crowberto :get 200 (url id))))))
            (testing "GET /api/notification/:id"
              (is (= #{rasta-id} (recipient-user-ids (mt/user-http-request :rasta :get 200 (url id))))))
            (testing "GET /api/notification"
              (is (= #{rasta-id}
                     (->> (mt/user-http-request :rasta :get 200 "notification" :recipient_id rasta-id)
                          (filter #(= id (:id %)))
                          first
                          recipient-user-ids))))
            (testing "GET /api/alert/:id (deprecated)"
              (let [alert-recipient-ids (fn [user]
                                          (->> (mt/user-http-request user :get 200 (format "alert/%d" id))
                                               :channels
                                               (mapcat :recipients)
                                               (keep :id)
                                               set))]
                (testing "control: an admin sees both recipients"
                  (is (= #{rasta-id bob-id} (alert-recipient-ids :crowberto))))
                (is (= #{rasta-id} (alert-recipient-ids :rasta)))))
            (testing "MCP get_content"
              (testing "control: an admin's read names the tenant user"
                (let [{:keys [error? text]} (mcp-get-alert (mt/user->id :crowberto) id)]
                  (is (not error?) text)
                  (is (str/includes? (str text) "bob@tenant-b.example"))))
              (let [{:keys [error? text]} (mcp-get-alert rasta-id id)]
                (testing "premise: the read succeeds and names the reader"
                  (is (not error?) text)
                  (is (str/includes? (str text) "rasta@metabase.com")))
                (testing "a non-admin's read does not name the tenant user"
                  (is (not (str/includes? (str text) "bob@tenant-b.example"))))))
            (testing "the creator writes back what they were shown"
              (mt/user-http-request :crowberto :put 200 (url id)
                                    (assoc (mt/user-http-request :crowberto :get 200 (url id)) :creator_id rasta-id))
              (let [response (mt/user-http-request :rasta :put 200 (url id)
                                                   (dissoc (mt/user-http-request :rasta :get 200 (url id))
                                                           :creator :creator_id))]
                (testing "the response hides the tenant user"
                  (is (= #{rasta-id} (recipient-user-ids response))))
                (testing "the hidden recipient is kept"
                  (is (= #{rasta-id bob-id}
                         (recipient-user-ids (mt/user-http-request :crowberto :get 200 (url id))))))))))))))

(defn- listed
  "The names in `names` (alert id to name) of the alerts `user` gets from `GET /api/notification` with `params`."
  [names user & params]
  (set (keep (comp names :id) (apply mt/user-http-request user :get 200 "notification" params))))

(deftest recipient-filters-match-no-hidden-user-test
  (testing "GET /api/notification: a user with no tenant who filters by a tenant user's id gets nothing through the
            recipient half; a visible user's id and an admin's request are unchanged"
    (mt/with-model-cleanup [:model/Notification]
      (with-two-tenants [{:keys [bob-id]}]
        (mt/with-temp [:model/Card {card-id :id} {:collection_id (personal-collection-id (mt/user->id :rasta))}]
          (let [[rasta-id lucky-id] (map mt/user->id [:rasta :lucky])
                {id :id}            (mt/user-http-request :crowberto :post 200 "notification"
                                                          (alert-body card-id [(email-handler (user-recipient rasta-id)
                                                                                              (user-recipient lucky-id)
                                                                                              (user-recipient bob-id))]))
                listed-alerts       (partial listed {id :alert})]
            (testing "premise: the reader reads the alert"
              (is (= #{:alert} (listed-alerts :rasta))))
            (testing "control: an admin's filters match the tenant user"
              (is (= #{:alert} (listed-alerts :crowberto :recipient_id bob-id)))
              (is (= #{:alert} (listed-alerts :crowberto :creator_or_recipient_id bob-id))))
            (testing "control: a user the reader sees, and the reader, match"
              (is (= #{:alert} (listed-alerts :rasta :recipient_id lucky-id)))
              (is (= #{:alert} (listed-alerts :rasta :creator_or_recipient_id lucky-id)))
              (is (= #{:alert} (listed-alerts :rasta :recipient_id rasta-id))))
            (testing "recipient_id of the tenant user matches nothing"
              (is (= #{} (listed-alerts :rasta :recipient_id bob-id))))
            (testing "creator_or_recipient_id of the tenant user matches nothing"
              (is (= #{} (listed-alerts :rasta :creator_or_recipient_id bob-id))))))))))

(deftest sandboxed-reader-recipient-filters-test
  (testing "GET /api/notification: a sandboxed reader, who sees only themselves among recipients, filters by another
            user's id: the recipient half matches nothing, the creator half still matches"
    (mt/with-model-cleanup [:model/Notification]
      (mt/with-temp [:model/Card {card-id :id} {}]
        (let [[rasta-id lucky-id] (map mt/user->id [:rasta :lucky])
              {received :id}      (mt/user-http-request :crowberto :post 200 "notification"
                                                        (alert-body card-id [(email-handler (user-recipient rasta-id)
                                                                                            (user-recipient lucky-id))]))
              {created :id}       (mt/user-http-request :lucky :post 200 "notification"
                                                        (alert-body card-id [(email-handler (user-recipient rasta-id))]))
              listed-alerts       (partial listed {received :alert-lucky-receives created :alert-lucky-created})]
          (met/with-gtaps! {:gtaps {:venues {}}}
            (testing "premise: the reader is sandboxed and reads both alerts"
              (is (true? (perms/sandboxed-or-impersonated-user?)))
              (is (= #{:alert-lucky-receives :alert-lucky-created} (listed-alerts :rasta))))
            (testing "control: the reader's own id matches"
              (is (= #{:alert-lucky-receives :alert-lucky-created} (listed-alerts :rasta :recipient_id rasta-id))))
            (testing "control: an admin's filter matches the other user"
              (is (= #{:alert-lucky-receives} (listed-alerts :crowberto :recipient_id lucky-id))))
            (testing "recipient_id of another user matches nothing"
              (is (= #{} (listed-alerts :rasta :recipient_id lucky-id))))
            (testing "creator_or_recipient_id of another user matches what that user created"
              (is (= #{:alert-lucky-created} (listed-alerts :rasta :creator_or_recipient_id lucky-id))))))))))

(defn- stored-recipient-user-ids
  [notification-id]
  (t2/select-fn-set :user_id :model/NotificationRecipient
                    :notification_handler_id [:in (t2/select-pks-set :model/NotificationHandler
                                                                     :notification_id notification-id)]))

(deftest alert-update-keeps-hidden-recipients-test
  (testing "An update by a writer who may not see some recipients keeps them, active or deactivated, and its response
            does not show them"
    (mt/with-model-cleanup [:model/Notification]
      (with-two-tenants [{:keys [bob-id]}]
        (mt/with-temp [:model/Card {card-id :id}  {:collection_id (personal-collection-id (mt/user->id :rasta))}
                       :model/User {carol-id :id} {:tenant_id (t2/select-one-fn :tenant_id :model/User :id bob-id)}]
          (let [rasta-id (mt/user->id :rasta)
                url      #(format "notification/%d" %)
                {id :id} (mt/user-http-request :crowberto :post 200 "notification"
                                               (alert-body card-id [(email-handler (user-recipient rasta-id)
                                                                                   (user-recipient bob-id)
                                                                                   (user-recipient carol-id))]))]
            (mt/user-http-request :crowberto :put 200 (url id)
                                  (assoc (mt/user-http-request :crowberto :get 200 (url id)) :creator_id rasta-id))
            (t2/update! :model/User :id carol-id {:is_active false})
            (testing "premise: the alert stores all three recipients, and the writer is shown only themselves"
              (is (= #{rasta-id bob-id carol-id} (stored-recipient-user-ids id)))
              (is (= #{rasta-id} (recipient-user-ids (mt/user-http-request :rasta :get 200 (url id))))))
            (let [body     (-> (mt/user-http-request :rasta :get 200 (url id))
                               (dissoc :creator :creator_id)
                               (update :subscriptions (partial mapv #(assoc % :cron_schedule "0 0 10 * * ? *"))))
                  response (mt/user-http-request :rasta :put 200 (url id) body)]
              (testing "the response shows only the writer"
                (is (= #{rasta-id} (recipient-user-ids response))))
              (testing "the active and the deactivated hidden recipients are kept"
                (is (= #{rasta-id bob-id carol-id} (stored-recipient-user-ids id)))))))))))

(defn- post-alert-with-recipient
  "`POST /api/notification` as Rasta, an alert on `card-id` with the one user recipient `user-id`."
  [card-id user-id]
  (select-keys (mt/user-http-request-full-response :rasta :post "notification"
                                                   (alert-body card-id [(email-handler (user-recipient user-id))]))
               [:status :body]))

(defn- put-alert-with-recipient
  "`PUT /api/notification/:id` as Rasta, which makes `user-id` the one user recipient of Rasta's alert `id`."
  [id user-id]
  (let [url (format "notification/%d" id)]
    (select-keys (mt/user-http-request-full-response :rasta :put url
                                                     (-> (mt/user-http-request :rasta :get 200 url)
                                                         (dissoc :creator :creator_id)
                                                         (assoc :handlers [(email-handler (user-recipient user-id))])))
                 [:status :body])))

(deftest missing-user-id-answers-like-a-hidden-user-test
  (testing "A user id that names no user gets the same answer as the id of a user the actor may not see, so the
            answer does not tell whether the user exists. An id the actor may see but that is inactive stays a 400."
    (mt/with-model-cleanup [:model/Notification]
      (with-two-tenants [{:keys [bob-id]}]
        (mt/with-temp [:model/Card {card-id :id} {:collection_id (personal-collection-id (mt/user->id :rasta))}
                       :model/User {inactive-id :id} {:is_active false}]
          (let [rasta-id (mt/user->id :rasta)
                {id :id} (mt/user-http-request :rasta :post 200 "notification"
                                               (alert-body card-id [(email-handler (user-recipient rasta-id))]))]
            (doseq [[path answer-for refused?]
                    [["POST /api/notification" #(post-alert-with-recipient card-id %) #(= 403 (:status %))]
                     ["PUT /api/notification/:id" #(put-alert-with-recipient id %) #(= 403 (:status %))]
                     ["MCP alert_write create"
                      #(mcp-alert-write! rasta-id {:method     "create"
                                                   :card_id    card-id
                                                   :schedule   {:schedule_type "daily" :schedule_hour 9}
                                                   :recipients [%]})
                      :error?]]]
              (testing path
                (let [hidden  (answer-for bob-id)
                      missing (answer-for 2147483000)]
                  (testing "premise: a tenant user is hidden from Rasta, who has no tenant"
                    (is (refused? hidden) (pr-str hidden)))
                  (testing "a missing user id, apart from the id that the request gave"
                    (is (= (str/replace (pr-str hidden) (str bob-id) "2147483000")
                           (pr-str missing)))))))
            (testing "control: an inactive user Rasta may see"
              (is (= 400 (:status (post-alert-with-recipient card-id inactive-id)))))))))))

(defn- do-with-hidden-recipient-alert!
  "Call `f` with an alert that Alice created and an admin added Bob to. Alice may see neither Bob nor Carol, of another
  tenant; Carol is not a recipient. `f` gets `{:id .. :handler-id .. :card-id .. :alice-id .. :bob-id .. :carol-id ..}`."
  [f]
  (mt/with-model-cleanup [:model/Notification]
    (with-two-tenants [{:keys [alice-id bob-id card-id]}]
      (mt/with-temp [:model/User {carol-id :id} {:tenant_id (t2/select-one-fn :tenant_id :model/User :id bob-id)}]
        (let [{id :id} (mt/user-http-request alice-id :post 200 "notification"
                                             (alert-body card-id [(email-handler (user-recipient alice-id))]))]
          (mt/user-http-request :crowberto :put 200 (format "notification/%d" id)
                                (put-body :crowberto id (partial mapv #(update % :recipients conj (user-recipient bob-id)))))
          (testing "premise: Bob is stored as a recipient, and Alice is shown only herself"
            (is (= #{alice-id bob-id} (stored-recipient-user-ids id)))
            (is (= #{alice-id} (recipient-user-ids (mt/user-http-request alice-id :get 200 (format "notification/%d" id))))))
          (f {:id         id
              :handler-id (t2/select-one-pk :model/NotificationHandler :notification_id id)
              :card-id    card-id
              :alice-id   alice-id
              :bob-id     bob-id
              :carol-id   carol-id}))))))

(deftest update-by-a-stranger-gets-one-answer-test
  (testing "PUT /api/notification/:id by a user who may neither read nor edit the alert gets the same answer whether a
            user the request names is a recipient or not"
    (do-with-hidden-recipient-alert!
     (fn [{:keys [id handler-id card-id alice-id bob-id carol-id]}]
       (let [put-recipient! (fn [user recipient-id]
                              (put-answer user id (alert-body card-id [(assoc (email-handler (user-recipient recipient-id))
                                                                              :id handler-id)])))]
         (testing "premise: Rasta may not read the alert"
           (mt/user-http-request :rasta :get 403 (format "notification/%d" id)))
         (testing "control: the same request succeeds for the alert's creator"
           (is (= {:status 200} (put-recipient! alice-id alice-id))))
         (testing "control: a request that names only Rasta is a plain 403"
           (is (= {:status 403 :body "You don't have permissions to do that."}
                  (put-recipient! :rasta (mt/user->id :rasta)))))
         (is (= (put-recipient! :rasta bob-id)
                (put-recipient! :rasta carol-id))))))))

(deftest update-that-names-a-hidden-user-gets-one-answer-test
  (testing "PUT /api/notification/:id by the creator that names a user the creator may not see gets the same answer
            whether that user is a recipient or not"
    (do-with-hidden-recipient-alert!
     (fn [{:keys [id alice-id bob-id carol-id]}]
       (let [put-recipients! (fn [& user-ids]
                               (put-answer alice-id id
                                           (put-body alice-id id
                                                     (partial mapv #(assoc % :recipients (mapv user-recipient user-ids))))))]
         (testing "control: an update that names only the creator succeeds, and keeps the hidden recipient"
           (is (= {:status 200} (put-recipients! alice-id)))
           (is (= #{alice-id bob-id} (stored-recipient-user-ids id))))
         (is (= (put-recipients! alice-id carol-id)
                (put-recipients! alice-id bob-id))))))))

(deftest mcp-update-that-names-a-hidden-user-gets-one-answer-test
  (testing "MCP alert_write by the creator"
    (do-with-hidden-recipient-alert!
     (fn [{:keys [id alice-id bob-id carol-id]}]
       (with-no-delivery [_sends]
         (let [update! #(mcp-alert-write! alice-id (merge {:method "update" :id id} %))]
           (testing "an update that names no hidden user succeeds, and keeps the hidden recipient"
             (doseq [args [{:schedule {:schedule_type "daily" :schedule_hour 11}}
                           {:channel "email"}
                           {:recipients [alice-id]}]]
               (testing (pr-str args)
                 (is (=? {:error? false} (update! args)))
                 (is (= #{alice-id bob-id} (stored-recipient-user-ids id))))))
           (testing "a user the creator may not see gets the same answer whether that user is a recipient or not"
             (let [recipient (update! {:recipients [bob-id]})
                   other     (update! {:recipients [carol-id]})]
               (is (:error? recipient))
               (is (= (str/replace (:text recipient) (str bob-id) "<id>")
                      (str/replace (:text other) (str carol-id) "<id>")))))))))))

(deftest alert-update-without-handler-id-keeps-hidden-recipients-test
  (testing "An update that sends the email destination back without its id keeps the recipients the writer may not see"
    (do-with-hidden-recipient-alert!
     (fn [{:keys [id alice-id bob-id]}]
       (testing "control: with the id of the destination"
         (is (= {:status 200} (put-answer alice-id id (put-body alice-id id identity))))
         (is (= #{alice-id bob-id} (stored-recipient-user-ids id))))
       (is (= {:status 200} (put-answer alice-id id (put-body alice-id id (partial mapv #(dissoc % :id))))))
       (is (= #{alice-id bob-id} (stored-recipient-user-ids id)))))))

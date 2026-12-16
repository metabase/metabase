(ns metabase.channel.rest.api.channel-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.channel.core :as channel]
   [metabase.channel.impl.http-test :as channel.http-test]
   [metabase.channel.settings :as channel.settings]
   [metabase.config.core :as config]
   [metabase.notification.models :as models.notification]
   [metabase.notification.test-util :as notification.tu]
   [metabase.permissions.core :as perms]
   [metabase.premium-features.core :as premium-features]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.test :as mt]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(comment
  channel/keep-me)

(set! *warn-on-reflection* true)

(def default-test-channel notification.tu/default-can-connect-channel)

(deftest CRU-channel-test
  (mt/with-model-cleanup [:model/Channel]
    (let [channel (testing "can create a channel"
                    (mt/user-http-request :crowberto :post 200 "channel"
                                          default-test-channel))]
      (testing "can get the channel"
        (is (=? default-test-channel
                (mt/user-http-request :crowberto :get 200 (str "channel/" (:id channel))))))
      (testing "can update channel name"
        (mt/user-http-request :crowberto :put 200 (str "channel/" (:id channel))
                              {:name "New Name"})
        (is (= "New Name" (t2/select-one-fn :name :model/Channel :id (:id channel)))))
      (testing "can update channel details even if it fails to connect"
        (mt/user-http-request :crowberto :put 200 (str "channel/" (:id channel))
                              {:details {:return-type  "return-value"
                                         :return-value false}})
        (is (= {:return-type "return-value"
                :return-value false}
               (t2/select-one-fn :details :model/Channel :id (:id channel)))))
      (testing "can update channel description"
        (mt/user-http-request :crowberto :put 200 (str "channel/" (:id channel))
                              {:description "New description"})
        (is (= "New description" (t2/select-one-fn :description :model/Channel :id (:id channel)))))
      (testing "can disable a channel"
        (mt/user-http-request :crowberto :put 200 (str "channel/" (:id channel))
                              {:active false})
        (is (= false (t2/select-one-fn :active :model/Channel :id (:id channel))))))))

(deftest create-channel-with-existing-name-error-test
  (mt/with-temp [:model/Channel _chn default-test-channel]
    (is (= {:errors {:name "Channel with that name already exists"}}
           (mt/user-http-request :crowberto :post 409 "channel" default-test-channel)))))

(deftest can-create-channel-with-invalid-details-test
  ;; maybe we only want this for webhook because we don't know exactly what the connection check will do
  ;; a connection check can return 400 but maybe it's ok and we rely on the fact that users know what they're doing
  (mt/with-model-cleanup [:model/Channel]
    (is (some?
         (mt/user-http-request :crowberto :post 200 "channel"
                               (assoc default-test-channel :details {:return-type  "return-value"
                                                                     :return-value false}))))))

(defmacro with-disabled-subscriptions-permissions!
  [& body]
  `(try
     (perms/revoke-application-permissions! (perms/all-users-group) :subscription)
     ~@body
     (finally
       (perms/grant-application-permissions! (perms/all-users-group) :subscription))))

(deftest list-channels-test
  (mt/with-temp [:model/Channel chn-1 default-test-channel
                 :model/Channel chn-2 (assoc default-test-channel
                                             :active false
                                             :name "Channel 2")]
    (testing "return active channels only"
      (is (= [(update chn-1 :type u/qualified-name)]
             (mt/user-http-request :crowberto :get 200 "channel"))))
    (testing "return all if include_inactive is true"
      (is (= (map #(update % :type u/qualified-name) [chn-1 (assoc chn-2 :name "Channel 2")])
             (mt/user-http-request :crowberto :get 200 "channel" {:include_inactive true}))))))

(deftest list-channels-permissions-test
  (mt/with-temp [:model/Channel {chn-1 :id} default-test-channel]
    (let [get-channel  (fn [user status]
                         (mt/user-http-request user :get status (format "channel/%s" chn-1)))
          get-channels (fn [user]
                         (set (map :id (mt/user-http-request user :get 200 "channel"))))]
      (testing "admin can see all channels"
        (get-channel :crowberto 200)
        (is (= #{chn-1}
               (get-channels :crowberto))))
      (testing "non admin user cannot see channels of other users"
        (get-channel :rasta 403)
        (is (= #{}
               (get-channels :rasta))))
      (mt/when-ee-evailable
       (with-disabled-subscriptions-permissions!
         (mt/with-user-in-groups [group {:name "test notification perm"}
                                  user  [group]]
           (mt/with-premium-features #{:advanced-permissions}
             (testing "with advanced-permissions enabled"
               (testing "cannot see channels if they don't have settings permissions"
                 (is (= #{}
                        (get-channels (:id user))))
                 (get-channel user 403))
               (testing "can see channels if they have settings permissions"
                 (perms/grant-application-permissions! group :setting)
                 (get-channel user 200)
                 (is (= #{chn-1}
                        (get-channels (:id user)))))))))))))

(deftest channel-usage-info-test
  (notification.tu/with-notification-cleanup!
    (mt/with-temp [:model/Channel      {chn :id}      (assoc default-test-channel :name (mt/random-name))
                   :model/Channel      {other :id}    (assoc default-test-channel :name (mt/random-name))
                   :model/Pulse        {pulse :id}    {:name "Sends to the channel"}
                   :model/Pulse        {archived :id} {:name "Archived" :archived true}
                   :model/PulseChannel _              {:pulse_id pulse :channel_id chn :channel_type "http"}
                   :model/PulseChannel _              {:pulse_id archived :channel_id chn :channel_type "http"}]
      (let [handler (fn [channel-id] {:channel_type notification.tu/test-channel-type :channel_id channel-id})
            create! (fn [handlers & {:keys [active] :or {active true}}]
                      (models.notification/create-notifications!
                       [{:payload_type :notification/testing :active active :handlers handlers}]))
            usage   (fn [user status channel-id]
                      (mt/user-http-request user :get status (format "channel/%d/usage-info" channel-id)))]
        (create! [(handler chn)])
        (create! [(handler chn) (handler other)])
        (create! [(handler chn)] :active false)
        (testing (str "counts the active notifications that send to the channel, those that it is the only "
                      "destination of, and the unarchived dashboard subscriptions that send to it")
          (is (= {:notifications 2 :notifications_with_no_other_destination 1 :dashboard_subscriptions 1}
                 (usage :crowberto 200 chn)))
          (is (= {:notifications 1 :notifications_with_no_other_destination 0 :dashboard_subscriptions 0}
                 (usage :crowberto 200 other))))
        (testing "a user who cannot read the channel gets a 403"
          (usage :rasta 403 chn))))))

(deftest channel-usage-info-dashboard-subscriptions-test
  (mt/with-temp [:model/Channel      {chn :id}          (assoc default-test-channel :name (mt/random-name))
                 :model/Channel      {unused :id}       (assoc default-test-channel :name (mt/random-name))
                 :model/Dashboard    {dashboard :id}    {:name "Bird sightings"}
                 :model/Dashboard    {trashed :id}      {:name "Old bird sightings" :archived true}
                 :model/Pulse        {subscription :id} {:name "Daily sightings" :dashboard_id dashboard}
                 :model/Pulse        {disabled :id}     {:name "Paused sightings" :dashboard_id dashboard}
                 :model/Pulse        {in-trash :id}     {:name "Old daily sightings" :dashboard_id trashed}
                 :model/Pulse        {legacy-alert :id} {:name "Toucan alert" :alert_condition "rows"}
                 :model/PulseChannel _                  {:pulse_id subscription :channel_id chn :channel_type "http"}
                 :model/PulseChannel _                  {:pulse_id subscription :channel_id chn :channel_type "http"}
                 :model/PulseChannel _                  {:pulse_id disabled :channel_id chn :channel_type "http"
                                                         :enabled  false}
                 :model/PulseChannel _                  {:pulse_id in-trash :channel_id chn :channel_type "http"}
                 :model/PulseChannel _                  {:pulse_id legacy-alert :channel_id chn :channel_type "http"}]
    (let [subscriptions (fn [channel-id]
                          (:dashboard_subscriptions
                           (mt/user-http-request :crowberto :get 200 (format "channel/%d/usage-info" channel-id))))]
      (testing (str "counts each subscription once, and only an enabled one of a dashboard that is not in the Trash, "
                    "not the Pulses of alerts that the migration to notifications left in place")
        (is (= 1 (subscriptions chn))))
      (testing "a channel that no subscription sends to has 0"
        (is (= 0 (subscriptions unused)))))))

(deftest channel-is-not-changed-in-worktree-test
  (when config/ee-available?
    (mt/with-temp [:model/Channel {chn :id} (assoc default-test-channel :name (mt/random-name))]
      (worktree.tu/with-worktree [worktree-id]
        (let [opts (worktree.tu/worktree-request-options worktree-id)]
          (testing "the usage info returns a 400, so the delete dialog shows no count"
            (is (=? "Webhooks can only be changed in the default worktree."
                    (mt/user-http-request :crowberto :get 400 (format "channel/%d/usage-info" chn) opts))))
          (testing "a delete returns a 400 and leaves the channel active"
            (mt/user-http-request :crowberto :put 400 (format "channel/%d" chn) opts {:active false})
            (is (true? (t2/select-one-fn :active :model/Channel :id chn)))))))))

(deftest ensure-channel-is-namespaced-test
  (testing "POST /api/channel return 400 if channel type is not namespaced"
    (is (=? {:errors {:type "Must be a namespaced channel. E.g: channel/http"}}
            (mt/user-http-request :crowberto :post 400 "channel"
                                  (assoc default-test-channel :type "metabase-test"))))
    (is (=? {:errors {:type "Must be a namespaced channel. E.g: channel/http"}}
            (mt/user-http-request :crowberto :post 400 "channel"
                                  (assoc default-test-channel :type "metabase/metabase-test")))))
  (testing "PUT /api/channel return 400 if channel type is not namespaced"
    (mt/with-temp [:model/Channel chn-1 default-test-channel]
      (is (=? {:errors {:type "nullable Must be a namespaced channel. E.g: channel/http"}}
              (mt/user-http-request :crowberto :put 400 (str "channel/" (:id chn-1))
                                    (assoc chn-1 :type "metabase-test"))))
      (is (=? {:errors {:type "nullable Must be a namespaced channel. E.g: channel/http"}}
              (mt/user-http-request :crowberto :put 400 (str "channel/" (:id chn-1))
                                    (assoc chn-1 :type "metabase/metabase-test")))))))

(deftest test-cahnnel-permission-test
  (testing "only admin can test channel"
    (mt/user-http-request :crowberto :post 200 "channel/test"
                          (assoc default-test-channel :details {:return-type  "return-value"
                                                                :return-value true})))
  (testing "non-admin gets 403"
    (mt/user-http-request :rasta :post 403 "channel/test"
                          (assoc default-test-channel :details {:return-type  "return-value"
                                                                :return-value true}))))

(deftest test-channel-connection-test
  (testing "return 200 if channel connects successfully"
    (is (= {:ok true}
           (mt/user-http-request :crowberto :post 200 "channel/test"
                                 (assoc default-test-channel :details {:return-type  "return-value"
                                                                       :return-value true})))))
  (testing "returns text error message if the channel return falsy value"
    (is (= {:message "Unable to connect channel"
            :data    {:connection-result false}}
           (mt/user-http-request :crowberto :post 400 "channel/test"
                                 (assoc default-test-channel :details {:return-type  "return-value"
                                                                       :return-value false})))))
  (testing "return the exception message and client-facing data if the channel throws an exception"
    (is (= {:message "Test error"
            :data    {:errors {:email "Invalid email"}}}
           (mt/user-http-request :crowberto :post 400 "channel/test"
                                 (assoc default-test-channel :details {:return-type  "throw"
                                                                       :return-value {:errors {:email "Invalid email"}}}))))))

(deftest test-channel-http-test
  (mt/with-temp-env-var-value! [mb-http-channel-allowed-networks "allow-all"]
    (channel.http-test/with-server [url [channel.http-test/post-200 channel.http-test/post-400]]
      (testing "status-code=200 endpoint"
        (is (= {:ok true}
               (mt/user-http-request :crowberto :post 200 "channel/test"
                                     {:type    "channel/http"
                                      :details {:url          (str url (:path channel.http-test/post-200))
                                                :auth-method  "none"
                                                :auth-info    {}}}))))
      (testing "status-code=400 endpoint"
        (is (= {:message "Failed to connect to channel"
                :data    {:request-status 400
                          :request-body "Bad request"}}
               (mt/user-http-request :crowberto :post 400 "channel/test"
                                     {:type    "channel/http"
                                      :details {:url          (str url (:path channel.http-test/post-400))
                                                :auth-method  "none"
                                                :auth-info    {}}}))))
      (testing "status-code=404 endpoint"
        (is (= {:message "Failed to connect to channel"
                :data    {:request-status 404
                          :request-body "Not found."}}
               (mt/user-http-request :crowberto :post 400 "channel/test"
                                     {:type    "channel/http"
                                      :details {:url          (str url "/unknown42")
                                                :auth-method  "none"
                                                :auth-info    {}}})))))))

(deftest malformed-http-details-test
  (testing "the 400 of a channel with malformed details names what is wrong with them"
    (doseq [[method path] [[:post "channel"] [:post "channel/test"]]]
      (is (=? {:errors          {:details some?}
               :specific-errors {:details {:url some?}}}
              (mt/user-http-request :crowberto method 400 path
                                    {:name    (mt/random-name)
                                     :type    "channel/http"
                                     :details {:url "nope" :auth-method "none"}}))))))

(deftest test-channel-allowed-networks-test
  (let [channel-test (fn [url status-code]
                       (mt/user-http-request :crowberto :post status-code "channel/test"
                                             {:type    "channel/http"
                                              :details {:url          url
                                                        :auth-method  "none"
                                                        :auth-info    {}}}))]
    (testing "external-only strategy (default)"
      (testing "blocks localhost addresses"
        (is (= "URLs referring to hosts that supply internal hosting metadata are prohibited."
               (:message
                (channel-test "http://127.0.0.1:3000/api/health" 400)))))
      (testing "blocks private network addresses"
        (is (= "URLs referring to hosts that supply internal hosting metadata are prohibited."
               (:message
                (channel-test "http://192.168.1.100/api/health" 400)))))
      (testing "blocks link local addresses"
        (is (= "URLs referring to hosts that supply internal hosting metadata are prohibited."
               (:message
                (channel-test "http://169.254.1.100/api/health" 400))))))
    (testing "allow-private strategy"
      (mt/with-temp-env-var-value! [mb-http-channel-allowed-networks "allow-private"]
        (testing "still blocks localhost addresses"
          (is (= "URLs referring to hosts that supply internal hosting metadata are prohibited."
                 (:message
                  (channel-test "http://127.0.0.1:3000/api/health" 400)))))
        (testing "still blocks link local addresses"
          (is (= "URLs referring to hosts that supply internal hosting metadata are prohibited."
                 (:message
                  (channel-test "http://169.254.1.100/api/health" 400)))))))
    (mt/with-temp-env-var-value! [mb-http-channel-allowed-networks "allow-all"]
      (channel.http-test/with-server [url [channel.http-test/post-200 channel.http-test/post-400]]
        (testing "allow-all strategy allows localhost"
          (channel-test (str url (:path channel.http-test/post-200)) 200))))))

(deftest channel-audit-log-test
  (testing "audit log for channel apis"
    (mt/with-premium-features #{:audit-app}
      (mt/with-model-cleanup [:model/Channel]
        (mt/with-dynamic-fn-redefs [premium-features/enable-cache-granular-controls? (constantly true)]
          (let [id (:id (mt/user-http-request :crowberto :post 200 "channel" default-test-channel))]
            (testing "POST /api/channel"
              (is (= {:details  {:description "Test channel description"
                                 :id          id
                                 :name        "Test channel"
                                 :type        notification.tu/test-channel-type
                                 :active      true}
                      :model    "Channel"
                      :model_id id
                      :topic    :channel-create
                      :user_id  (mt/user->id :crowberto)}
                     (mt/latest-audit-log-entry :channel-create))))
            (testing "PUT /api/channel/:id"
              (mt/user-http-request :crowberto :put 200 (str "channel/" id) (assoc default-test-channel :name "Updated Name"))
              (is (= {:details  {:description "Test channel description"
                                 :id          id
                                 :name        "Updated Name"
                                 :type        notification.tu/test-channel-type
                                 :active      true
                                 :new         {:name "Updated Name"}
                                 :previous    {:name "Test channel"}}
                      :model    "Channel"
                      :model_id id
                      :topic    :channel-update
                      :user_id  (mt/user->id :crowberto)}
                     (mt/latest-audit-log-entry :channel-update))))))))))

(deftest form-input-test
  (testing "GET /api/channel/form-input"
    (mt/with-temporary-setting-values
      [channel.settings/slack-app-token "test-token"]
      (mt/with-temp [:model/Channel _ {:type :channel/http :details {:url "https://metabasetest.com" :auth-method "none"}}]
        (is (= {:channels {:email {:allows_recipients true
                                   :configured        false
                                   :name              "Email"
                                   :recipients        ["user" "email"]
                                   :schedules         ["hourly" "daily" "weekly" "monthly"]
                                   :type              "email"}
                           :http  {:allows_recipients false
                                   :configured        true
                                   :name              "Webhook"
                                   :schedules         ["hourly" "daily" "weekly" "monthly"]
                                   :type              "http"}
                           :slack {:allows_recipients false
                                   :configured        true
                                   :fields            [{:displayName "Post to"
                                                        :name        "channel"
                                                        :options     []
                                                        :required    true
                                                        :type        "select"}]
                                   :name             "Slack"
                                   :schedules        ["hourly" "daily" "weekly" "monthly"]
                                   :type             "slack"}}}
               (mt/user-http-request :rasta :get 200 "channel/form-input")))))))

(deftest form-input-slack-test
  (testing "GET /api/channel/form-input"
    (testing "Check that Slack channels come back when configured"
      (mt/with-temporary-setting-values [channel.settings/slack-channels-and-usernames-last-updated
                                         (t/zoned-date-time)
                                         channel.settings/slack-app-token "test-token"
                                         channel.settings/slack-cached-channels-and-usernames
                                         {:channels [{:type "channel"
                                                      :name "foo"
                                                      :display-name "#foo"
                                                      :id "CAAS3DD9XND"}
                                                     {:type "channel"
                                                      :name "general"
                                                      :display-name "#general"
                                                      :id "C3MJRZ9EUVA"}
                                                     {:type "user"
                                                      :name "user1"
                                                      :id "U1DYU9W3WZ2"
                                                      :display-name "@user1"}]}]
        (is (= [{:name "channel", :type "select", :displayName "Post to",
                 :options [{:displayName "#foo"     :id "CAAS3DD9XND"}
                           {:displayName "#general" :id "C3MJRZ9EUVA"}
                           {:displayName "@user1"   :id "U1DYU9W3WZ2"}], :required true}]
               (-> (mt/user-http-request :rasta :get 200 "channel/form-input")
                   (get-in [:channels :slack :fields]))))))
    (testing "Duplicate Slack channel display names are deduplicated"
      (mt/with-temporary-setting-values [channel.settings/slack-channels-and-usernames-last-updated
                                         (t/zoned-date-time)
                                         channel.settings/slack-app-token "test-token"
                                         channel.settings/slack-cached-channels-and-usernames
                                         {:channels [{:type "channel"
                                                      :name "channel"
                                                      :display-name "#channel"
                                                      :id "C001"}
                                                     {:type "channel"
                                                      :name "channel"
                                                      :display-name "#channel"
                                                      :id "C002"}
                                                     {:type "channel"
                                                      :name "general"
                                                      :display-name "#general"
                                                      :id "C003"}]}]
        (is (= [{:displayName "#channel" :id "C001"}
                {:displayName "#general" :id "C003"}]
               (-> (mt/user-http-request :rasta :get 200 "channel/form-input")
                   (get-in [:channels :slack :fields])
                   first
                   :options)))
        (is (apply distinct?
                   (map :displayName
                        (-> (mt/user-http-request :rasta :get 200 "channel/form-input")
                            (get-in [:channels :slack :fields])
                            first
                            :options))))))
    (testing "Duplicate Slack channel IDs are deduplicated, keeping the first entry"
      (mt/with-temporary-setting-values [channel.settings/slack-channels-and-usernames-last-updated
                                         (t/zoned-date-time)
                                         channel.settings/slack-app-token "test-token"
                                         channel.settings/slack-cached-channels-and-usernames
                                         {:channels [{:type "channel"
                                                      :name "old-name"
                                                      :display-name "#old-name"
                                                      :id "C001"}
                                                     {:type "channel"
                                                      :name "new-name"
                                                      :display-name "#new-name"
                                                      :id "C001"}
                                                     {:type "channel"
                                                      :name "general"
                                                      :display-name "#general"
                                                      :id "C003"}]}]
        (is (= [{:displayName "#old-name" :id "C001"}
                {:displayName "#general"  :id "C003"}]
               (-> (mt/user-http-request :rasta :get 200 "channel/form-input")
                   (get-in [:channels :slack :fields])
                   first
                   :options)))))
    (testing "When slack is not configured, `form-input` returns no channels"
      (mt/with-temporary-setting-values [channel.settings/slack-app-token nil]
        (is (empty?
             (-> (mt/user-http-request :rasta :get 200 "channel/form-input")
                 (get-in [:channels :slack :fields])
                 (first)
                 (:options))))))))

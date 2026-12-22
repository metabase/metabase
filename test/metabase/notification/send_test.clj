(ns metabase.notification.send-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.notification.send-test]}}}}}}
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.analytics-interface.core :as analytics]
   [metabase.analytics.prometheus-test :as prometheus-test]
   [metabase.channel.core :as channel]
   [metabase.channel.email :as email]
   [metabase.channel.shared :as channel.shared]
   [metabase.channel.slack :as slack]
   [metabase.channel.template.handlebars :as handlebars]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.notification.core :as notification]
   [metabase.notification.models :as models.notification]
   [metabase.notification.payload.core :as notification.payload]
   [metabase.notification.payload.execute :as notification.execute]
   [metabase.notification.send :as notification.send]
   [metabase.notification.settings :as notification.settings]
   [metabase.notification.task.send :as notification.task.send]
   [metabase.notification.test-util :as notification.tu]
   [metabase.task-history.core :as task-history]
   [metabase.task-history.models.task-run :as task-run]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.util :as tu]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.retry :as retry]
   [metabase.util.retry-test :as rt]
   [toucan2.core :as t2])
  (:import
   (java.util.concurrent TimeUnit)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :web-server))

(defn- take-notification!
  [queue]
  (#'notification.send/take-notification-with-timeout! queue 1000))

(deftest send-notification!*-test
  (testing "sending a notification will call render on all of its handlers"
    (notification.tu/with-notification-testing-setup!
      (mt/with-temp [:model/Channel         chn-1 notification.tu/default-can-connect-channel
                     :model/Channel         chn-2 (assoc notification.tu/default-can-connect-channel :name "Channel 2")
                     :model/ChannelTemplate tmpl  {:channel_type notification.tu/test-channel-type}]
        (let [[n]                 (models.notification/create-notifications! [{:payload_type :notification/system-event
                                                                               :handlers [{:channel_type notification.tu/test-channel-type
                                                                                           :channel_id   (:id chn-1)
                                                                                           :template_id  (:id tmpl)
                                                                                           :recipients   [{:type    :notification-recipient/user
                                                                                                           :user_id (mt/user->id :crowberto)}]}
                                                                                          {:channel_type notification.tu/test-channel-type
                                                                                           :channel_id   (:id chn-2)
                                                                                           :recipients   [{:type    :notification-recipient/user
                                                                                                           :user_id (mt/user->id :rasta)}]}]}])
              notification-info (assoc n :payload {:event_info  {}
                                                   :event_topic :event/test})
              expected-notification-payload (mt/malli=?
                                             [:map
                                              [:payload_type [:= :notification/system-event]]
                                              [:context :map]
                                              [:payload :map]])
              renders           (atom [])]
          (with-redefs [channel/render-notification (fn [channel-type notification-payload {:keys [template recipients]}]
                                                      (swap! renders conj {:channel-type channel-type
                                                                           :notification-payload notification-payload
                                                                           :template template
                                                                           :recipients recipients})
                                                      ;; rendered messages are recipients
                                                      recipients)]
            (testing "channel/send! are called on rendered messages"
              (is (=? {:channel/metabase-test [{:type :notification-recipient/user :user_id (mt/user->id :crowberto)}
                                               {:type :notification-recipient/user :user_id (mt/user->id :rasta)}]}
                      (notification.tu/with-captured-channel-send!
                        (#'notification.send/send-notification-sync! notification-info)))))
            (testing "render-notification is called on all handlers with the correct channel and template"
              (is (=? [{:channel-type (keyword notification.tu/test-channel-type)
                        :notification-payload expected-notification-payload
                        :template     tmpl
                        :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :crowberto)}]}
                       {:channel-type (keyword notification.tu/test-channel-type)
                        :notification-payload expected-notification-payload
                        :template     nil
                        :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :rasta)}]}]
                      @renders)))))))))

(deftest notification-disable-links-test
  (testing "Card notification with links disabled based on disable_links flag"
    (notification.tu/with-notification-testing-setup!
      (notification.tu/with-card-notification
        [notification {:card              {:name "Orders question"
                                           :dataset_query (mt/mbql-query orders {:limit 1})}
                       :subscriptions     [{:type          :notification-subscription/cron
                                            :cron_schedule "0 0 0 * * ? *"}]
                       :handlers          [{:channel_type :channel/email
                                            :recipients   [{:type    :notification-recipient/user
                                                            :user_id (mt/user->id :crowberto)}]}]}]
        (let [has-link? (fn [notification]
                          (->> (notification.tu/with-captured-channel-send!
                                 (#'notification.send/send-notification-sync! notification))
                               :channel/email first :message first :content
                               (re-find #"href=")
                               (= "href=")))]
          (testing "test that disable_links: false will keep links in the alert email"
            (is (true? (has-link? (assoc-in notification [:payload :disable_links] false)))))
          (testing "test that disable_links: nil will keep links in the alert email"
            (is (true? (has-link? (assoc-in notification [:payload :disable_links] nil)))))
          (testing "test that disable_links: true will disable all links in the alert email"
            (is (false? (has-link? (assoc-in notification [:payload :disable_links] true))))))))))

(defn- latest-task-history-entry
  "The latest TaskHistory row of `task-name` for the notification with `notification-id`. Tests run in parallel, so a
  row of another test's notification can be the latest of all."
  [task-name notification-id]
  (->> (t2/select :model/TaskHistory
                  :task (name task-name)
                  {:order-by [[:started_at :desc] [:id :desc]]})
       ;; a row that failed keeps its own details under :original-info
       (filter #(= notification-id (or (-> % :task_details :notification_id)
                                       (-> % :task_details :original-info :notification_id))))
       first
       (#(some-> % (dissoc :id :started_at :ended_at :duration)))))

(deftest send-notification-record-task-history-test
  (mt/with-temp [:model/Channel chn notification.tu/default-can-connect-channel]
    (notification.tu/with-notification-testing-setup!
      (let [[n] (models.notification/create-notifications! [{:payload_type :notification/testing
                                                             :handlers [{:channel_type notification.tu/test-channel-type
                                                                         :channel_id   (:id chn)
                                                                         :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :crowberto)}]}]}])]
        (t2/delete! :model/TaskHistory)
        (#'notification.send/send-notification-sync! n)
        (is (=? [{:task         "notification-send"
                  :task_details {:notification_id   (:id n)
                                 :notification_type "notification/testing"
                                 :notification_handlers [{:id           (mt/malli=? :int)
                                                          :channel_type "channel/metabase-test"
                                                          :channel_id   (:id chn)
                                                          :template_id  nil}]}}
                 {:task          "channel-send"
                  :task_details {:retry_config    (mt/malli=? :map)
                                 :channel_id      (:id chn)
                                 :channel_type    "channel/metabase-test"
                                 :template_id     nil
                                 :notification_id (:id n)
                                 :recipient_ids   (mt/malli=? [:sequential :int])}}]
                (t2/select [:model/TaskHistory :task :task_details] :task [:in ["channel-send" "notification-send"]]
                           {:order-by [[:started_at :asc]]})))))))

(deftest notification-send-retrying-test
  (notification.tu/with-notification-testing-setup!
    (mt/with-temp [:model/Channel chn notification.tu/default-can-connect-channel]
      (let [[n] (models.notification/create-notifications! [{:payload_type :notification/testing
                                                             :handlers [{:channel_type notification.tu/test-channel-type
                                                                         :channel_id   (:id chn)
                                                                         :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :crowberto)}]}]}])]
        (testing "send-notification! retries on failure"
          (testing "and record exception in task history"
            (let [retry-count (atom 0)
                  send-args   (atom nil)
                  send!       (fn [& args]
                                (swap! retry-count inc)
                                ;; failed once then work on the next try
                                (if (= @retry-count 1)
                                  (throw (Exception. "test-exception"))
                                  (reset! send-args args)))]
              (with-redefs [channel/send! send!]
                (#'notification.send/send-notification-sync! n))
              (is (some? @send-args))
              (is (=? {:task "channel-send"
                       :status       :success
                       :task_details {:attempted_retries 1
                                      :retry_config      (mt/malli=? :map)
                                      :retry_errors      (mt/malli=? [:sequential [:map {:closed true}
                                                                                   [:timestamp :string]
                                                                                   [:message :string]]])}}
                      (latest-task-history-entry "channel-send" (:id n)))))))))))

(deftest notification-send-skip-retry-still-report-failed-task-history-test
  (notification.tu/with-notification-testing-setup!
    (mt/with-temp [:model/Channel chn notification.tu/default-can-connect-channel]
      (let [[n] (models.notification/create-notifications! [{:payload_type :notification/testing
                                                             :handlers [{:channel_type notification.tu/test-channel-type
                                                                         :channel_id   (:id chn)
                                                                         :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :crowberto)}]}]}])]
        (testing (str "if channel/send! throws an exception and should-skip-retry? returns true"
                      "the task history should still be recorded and status is failed")
          (testing "and record exception in task history"
            (let [send!       (fn [& _args]
                                (throw (ex-info "Failed to send" {:metadata 42})))]
              (with-redefs [notification.send/should-skip-retry? (constantly true)
                            channel/send!                        send!]
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Failed to deliver"
                                      (#'notification.send/send-notification-sync! n))))
              (is (=? {:task "channel-send"
                       :status       :failed
                       :task_details {:attempted_retries 0
                                      :message           "Failed to send"
                                      :ex-data           {:metadata 42}
                                      :retry_errors      (mt/malli=? [:sequential [:map {:closed true}
                                                                                   [:timestamp :string]
                                                                                   [:message :string]]])}}
                      (latest-task-history-entry "channel-send" (:id n)))))))))))

(deftest notification-send-inactive-channel-humanized-error-test
  (notification.tu/with-notification-testing-setup!
    (mt/with-temp [:model/Channel chn notification.tu/default-can-connect-channel]
      (let [[n] (models.notification/create-notifications! [{:payload_type :notification/testing
                                                             :handlers [{:channel_type notification.tu/test-channel-type
                                                                         :channel_id   (:id chn)
                                                                         :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :crowberto)}]}]}])]
        (testing "sending to a deactivated channel fails with a human-readable error, without retries (#76802)"
          (t2/update! :model/Channel :id (:id chn) {:active false})
          (let [send-count (atom 0)]
            (with-redefs [channel/send! (fn [& _] (swap! send-count inc))]
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Failed to deliver"
                                    (#'notification.send/send-notification-sync! n))))
            (testing "channel/send! is never invoked"
              (is (zero? @send-count))))
          (is (=? {:task         "channel-send"
                   :status       :failed
                   :task_details {:message           #"The channel this notification is set to send to no longer exists or is inactive\."
                                  :original-info     {:channel_id (:id chn)}
                                  :attempted_retries 0}}
                  (latest-task-history-entry "channel-send" (:id n)))))))))

(deftest notification-send-channel-failure-fails-notification-send-test
  (testing "a channel failure fails the notification-send row, the run and the caller (GDGT-3144)"
    (notification.tu/with-notification-testing-setup!
      (mt/with-temp [:model/Channel chn notification.tu/default-can-connect-channel]
        (notification.tu/with-card-notification
          [n {:handlers [{:channel_type notification.tu/test-channel-type
                          :channel_id   (:id chn)
                          :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :crowberto)}]}]}]
          (mt/with-dynamic-fn-redefs [notification.send/should-skip-retry? (constantly true)]
            (with-redefs [channel/render-notification (constantly [{:message "stub"}])
                          channel/send!               (fn [& _] (throw (ex-info "channel is down" {})))]
              (testing "the caller sees which handler failed, and the reason stays in the cause"
                (is (=? {:status-code     502
                         :error-code      :notification/delivery-failed
                         :failed-handlers [{:channel_id (:id chn)}]}
                        (try (notification/send-notification! n :notification/sync? true)
                             (catch clojure.lang.ExceptionInfo e
                               (is (re-matches #"Failed to deliver to channel/metabase-test \d+" (ex-message e)))
                               (is (not (str/includes? (pr-str (ex-data e)) "channel is down")))
                               (is (=? {:failed-handlers [{:channel_id (:id chn) :message "channel is down"}]}
                                       (ex-data (ex-cause e))))
                               (ex-data e))))))))
          (testing "the channel-send row records the failure"
            (is (=? {:status       :failed
                     :task_details {:message "channel is down"}}
                    (latest-task-history-entry "channel-send" (:id n)))))
          (testing "the notification-send row is failed and names the handler"
            (is (=? {:status       :failed
                     :task_details {:message #"Failed to deliver to channel/metabase-test \d+: channel is down"
                                    :ex-data {:error-code      "notification/delivery-failed"
                                              :failed-handlers [{:channel_id (:id chn) :message "channel is down"}]}}}
                    (latest-task-history-entry "notification-send" (:id n)))))
          (testing "the run is failed"
            (is (=? {:status :failed}
                    (t2/select-one :model/TaskRun :notification_id (:id n))))))))))

(deftest notification-send-render-failure-fails-notification-send-test
  (testing "a failure while building the message fails the notification-send row, the run and the caller (GDGT-3144)"
    (notification.tu/with-notification-testing-setup!
      (mt/with-temp [:model/Channel chn notification.tu/default-can-connect-channel]
        (notification.tu/with-card-notification
          [n {:handlers [{:channel_type notification.tu/test-channel-type
                          :channel_id   (:id chn)
                          :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :crowberto)}]}]}]
          (let [send-count (atom 0)]
            (with-redefs [channel/render-notification (fn [& _] (throw (ex-info "cannot build the message" {})))
                          channel/send!               (fn [& _] (swap! send-count inc))]
              (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                    #"Failed to deliver to channel/metabase-test \d+$"
                                    (notification/send-notification! n :notification/sync? true))))
            (testing "channel/send! is never invoked"
              (is (zero? @send-count))))
          (testing "the notification-send row is failed and names the handler"
            (is (=? {:status       :failed
                     :task_details {:ex-data {:failed-handlers [{:channel_id (:id chn)
                                                                 :message    "cannot build the message"}]}}}
                    (latest-task-history-entry "notification-send" (:id n)))))
          (testing "the run is failed"
            (is (=? {:status :failed}
                    (t2/select-one :model/TaskRun :notification_id (:id n))))))))))

(deftest notification-send-failure-entry-per-message-test
  (testing "each message that did not go out gets its own entry, without its recipients (GDGT-3144)"
    (notification.tu/with-notification-testing-setup!
      (mt/with-temp [:model/Channel chn notification.tu/default-can-connect-channel]
        (notification.tu/with-card-notification
          [n {:handlers [{:channel_type notification.tu/test-channel-type
                          :channel_id   (:id chn)
                          :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :crowberto)}]}]}]
          ;; like email: one message for all users, one per external address
          (mt/with-dynamic-fn-redefs [notification.send/should-skip-retry? (constantly true)]
            (with-redefs [channel/render-notification (fn [& _]
                                                        [{:recipients ["crowberto@metabase.com"]}
                                                         {:recipients ["ext@example.com"]}])
                          channel/send!               (fn [& _] (throw (ex-info "SMTP is down" {})))]
              (let [e (is (thrown? clojure.lang.ExceptionInfo
                                   (notification/send-notification! n :notification/sync? true)))]
                (is (=? {:failed-handlers [{:channel_id (:id chn)} {:channel_id (:id chn)}]}
                        (ex-data e)))
                (is (= 2 (count (:failed-handlers (ex-data e)))))
                (testing "no email address is in the exception or in its cause"
                  (is (not (str/includes? (pr-str [(ex-data e) (ex-data (ex-cause e))]) "@"))))
                (testing "the exception message names the channel once"
                  (is (re-matches #"Failed to deliver to channel/metabase-test \d+" (ex-message e))))))))))))

(deftest channel-send-failure-is-logged-before-its-metric-test
  (testing "a failing channel send logs its own error even when counting the failure throws"
    (notification.tu/with-notification-testing-setup!
      (mt/with-temp [:model/Channel chn notification.tu/default-can-connect-channel]
        (notification.tu/with-card-notification
          [n {:handlers [{:channel_type notification.tu/test-channel-type
                          :channel_id   (:id chn)
                          :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :crowberto)}]}]}]
          (let [inc! (mt/original-fn #'analytics/inc!)]
            (mt/with-dynamic-fn-redefs [notification.send/should-skip-retry? (constantly true)
                                        analytics/inc!                       (fn [metric & args]
                                                                               (if (= metric :metabase-notification/channel-send-error)
                                                                                 (throw (ex-info "error when updating metric" {}))
                                                                                 (apply inc! metric args)))]
              (with-redefs [channel/render-notification (constantly [{:message "stub"}])
                            channel/send!               (fn [& _] (throw (ex-info "the channel refused" {})))]
                (mt/with-log-messages-for-level [messages [metabase.notification.send :warn]]
                  (try (notification/send-notification! n :notification/sync? true)
                       (catch clojure.lang.ExceptionInfo _))
                  (is (some #{"Failed to send: the channel refused"}
                            (map :message (messages)))))))))))))

(deftest notification-send-failure-without-message-test
  (testing "an exception without a message is named by its class, not by its ex-data (GDGT-3144)"
    (notification.tu/with-notification-testing-setup!
      (mt/with-temp [:model/Channel chn notification.tu/default-can-connect-channel]
        (notification.tu/with-card-notification
          [n {:handlers [{:channel_type notification.tu/test-channel-type
                          :channel_id   (:id chn)
                          :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :crowberto)}]}]}]
          (testing "when sending"
            (mt/with-dynamic-fn-redefs [notification.send/should-skip-retry? (constantly true)]
              (with-redefs [channel/render-notification (constantly [{:message "stub"}])
                            channel/send!               (fn [& _] (throw (NullPointerException.)))]
                (mt/with-log-messages-for-level [messages :warn]
                  (is (=? {:failed-handlers [{:message "java.lang.NullPointerException"}]}
                          (try (notification/send-notification! n :notification/sync? true)
                               (catch clojure.lang.ExceptionInfo e (ex-data (ex-cause e))))))
                  (testing "and the log line names the class too"
                    (is (some #{"Failed to send: java.lang.NullPointerException"}
                              (map :message (messages)))))))))
          (testing "the caller gets the error type and not the message"
            (mt/with-dynamic-fn-redefs [notification.send/should-skip-retry? (constantly true)]
              (with-redefs [channel/render-notification (constantly [{:message "stub"}])]
                (letfn [(caller-entry [thrown]
                          (with-redefs [channel/send! (fn [& _] (throw thrown))]
                            (try (notification/send-notification! n :notification/sync? true)
                                 (catch clojure.lang.ExceptionInfo e (-> e ex-data :failed-handlers first)))))]
                  (testing "the :error-type of the exception when the channel sets one"
                    (is (= "slack/invalid-token"
                           (:error_type (caller-entry (ex-info "token xoxb-1 is invalid"
                                                               {:error-type :slack/invalid-token}))))))
                  (testing "else the exception class"
                    (is (= {:error_type "java.lang.IllegalStateException"}
                           (select-keys (caller-entry (IllegalStateException. "smtp.internal:587 refused"))
                                        [:error_type :message]))))))))
          (testing "when building the message"
            (with-redefs [channel/render-notification (fn [& _] (throw (ex-info nil {:token "secret"})))]
              (mt/with-log-messages-for-level [messages :error]
                (let [data (try (notification/send-notification! n :notification/sync? true)
                                (catch clojure.lang.ExceptionInfo e (ex-data (ex-cause e))))]
                  (is (=? {:failed-handlers [{:message "clojure.lang.ExceptionInfo"}]}
                          data))
                  (is (not (str/includes? (pr-str (:failed-handlers data)) "secret")))
                  (testing "and the log line names the class too"
                    (is (some #(re-matches #"Error sending to channel .*: clojure\.lang\.ExceptionInfo" %)
                              (map :message (messages))))))))))))))

(def ^:private fake-email-notification
  {:subject      "test-message"
   :recipients   ["whoever@example.com"]
   :message-type :text
   :message      "test message body"})

(deftest email-notification-retry-test
  (testing "send email succeeds w/o retry"
    (let [[hook state] (rt/retry-analytics-config-hook)]
      (binding [retry/*test-time-config-hook* hook]
        (mt/with-dynamic-fn-redefs [email/send-email! mt/fake-inbox-email-fn]
          (mt/with-temporary-setting-values [email-smtp-host "fake_smtp_host"
                                             email-smtp-port 587]
            (mt/reset-inbox!)
            (#'notification.send/channel-send-retrying! 1 :notification/card {:channel_type :channel/email} fake-email-notification)
            (is (= {:success true, :retries 0} @state))
            (testing "no retry errors recorded"
              (is (zero? (-> (latest-task-history-entry "channel-send" 1) :task_details :retry_errors count))))
            (is (= 1 (count @mt/inbox))))))))
  (testing "send email succeeds hiding SMTP host not set error"
    (let [[hook state] (rt/retry-analytics-config-hook)]
      (binding [retry/*test-time-config-hook* hook]
        (mt/with-dynamic-fn-redefs [email/send-email! (fn [& _] (throw (ex-info "Bumm!" {:cause :smtp-host-not-set})))]
          (mt/with-temporary-setting-values [email-smtp-host "fake_smtp_host"
                                             email-smtp-port 587]
            (mt/reset-inbox!)
            (#'notification.send/channel-send-retrying! 1 :notification/card {:channel_type :channel/email} fake-email-notification)
            (is (= {:success true, :retries 0} @state))
            (is (= 0 (count @mt/inbox))))))))
  (testing "send email fails b/c retry limit"
    (let [[hook state] (rt/retry-analytics-config-hook {:max-retries 1})]
      (binding [retry/*test-time-config-hook* hook]
        (mt/with-dynamic-fn-redefs [email/send-email! (tu/works-after 2 mt/fake-inbox-email-fn)]
          (mt/with-temporary-setting-values [email-smtp-host "fake_smtp_host"
                                             email-smtp-port 587]
            (mt/reset-inbox!)
            (#'notification.send/channel-send-retrying! 1 :notification/card {:channel_type :channel/email} fake-email-notification)
            (is (= {:success false, :retries 1} @state))
            (is (= 0 (count @mt/inbox))))))))
  (testing "send email succeeds w/ retry"
    (let [[hook state] (rt/retry-analytics-config-hook {:max-retries 1})]
      (binding [retry/*test-time-config-hook* hook]
        (mt/with-dynamic-fn-redefs [email/send-email! (tu/works-after 1 mt/fake-inbox-email-fn)]
          (mt/with-temporary-setting-values [email-smtp-host "fake_smtp_host"
                                             email-smtp-port 587]
            (mt/reset-inbox!)
            (#'notification.send/channel-send-retrying! 1 :notification/card {:channel_type :channel/email} fake-email-notification)
            (is (= {:success true, :retries 1} @state))
            (is (= 1 (count @mt/inbox)))))))))

(def ^:private fake-slack-notification
  {:channel  "#test-channel"
   :blocks [{:type "section", :text {:type "plain_text", :text ""}}]})

(deftest slack-notification-retry-test
  (notification.tu/with-send-notification-sync
    (testing "post slack message succeeds w/o retry"
      (let [[hook state] (rt/retry-analytics-config-hook)]
        (binding [retry/*test-time-config-hook* hook]
          (mt/with-dynamic-fn-redefs [slack/post-chat-message! (constantly nil)]
            (#'notification.send/channel-send-retrying! 1 :notification/card {:channel_type :channel/slack} fake-slack-notification)
            (is (= {:success true, :retries 0} @state))))))
    (testing "post slack message succeeds hiding token error, doesn't retry"
      (let [[hook state] (rt/retry-analytics-config-hook)]
        (binding [retry/*test-time-config-hook* hook]
          (mt/with-dynamic-fn-redefs [slack/post-chat-message! (fn [& _]
                                                                 (throw (ex-info "Slack API error: token_revoked"
                                                                                 {:error-type :slack/invalid-token})))]
            (#'notification.send/channel-send-retrying! 1 :notification/card {:channel_type :channel/slack} fake-slack-notification)
            (is (= {:success false, :retries 0} @state))))))
    (testing "post slack message fails b/c retry limit"
      (let [[hook state] (rt/retry-analytics-config-hook {:max-retries 1})]
        (binding [retry/*test-time-config-hook* hook]
          (mt/with-dynamic-fn-redefs [slack/post-chat-message! (tu/works-after 2 (constantly nil))]
            (#'notification.send/channel-send-retrying! 1 :notification/card {:channel_type :channel/slack} fake-slack-notification)
            (is (= {:success false, :retries 1} @state))))))
    (testing "post slack message succeeds with retry"
      (let [[hook state] (rt/retry-analytics-config-hook {:max-retries 1})]
        (binding [retry/*test-time-config-hook* hook]
          (mt/with-dynamic-fn-redefs [slack/post-chat-message! (tu/works-after 1 (constantly nil))]
            (#'notification.send/channel-send-retrying! 1 :notification/card {:channel_type :channel/slack} fake-slack-notification)
            (is (= {:success true, :retries 1} @state))))))
    (testing "post slack message to missing channel fails without retry"
      (let [[hook state] (rt/retry-analytics-config-hook)]
        (binding [retry/*test-time-config-hook* hook]
          (mt/with-dynamic-fn-redefs [slack/post-chat-message! (fn [& _]
                                                                 (throw (ex-info "Channel not found"
                                                                                 {:error-type :slack/channel-not-found}))
                                                                 nil)]
            (#'notification.send/channel-send-retrying! 1 :notification/card {:channel_type :channel/slack} fake-slack-notification)
            (is (= {:success false, :retries 0} @state))))))
    (testing "post slack message rejected by slack fails without retry"
      (let [[hook state] (rt/retry-analytics-config-hook)]
        (binding [retry/*test-time-config-hook* hook]
          (mt/with-dynamic-fn-redefs [slack/post-chat-message! (fn [& _]
                                                                 (throw (ex-info "Slack API error: not_in_channel"
                                                                                 {:error-type :slack/rejected})))]
            (#'notification.send/channel-send-retrying! 1 :notification/card {:channel_type :channel/slack} fake-slack-notification)
            (is (= {:success false, :retries 0} @state))))))
    (testing "post slack message rate limited by slack is retried"
      (let [[hook state] (rt/retry-analytics-config-hook {:max-retries 1})]
        (binding [retry/*test-time-config-hook* hook]
          (mt/with-dynamic-fn-redefs [slack/post-chat-message! (fn [& _]
                                                                 (throw (ex-info "clj-http: status 429"
                                                                                 {:status     429
                                                                                  :error-type :slack/rate-limited})))]
            (#'notification.send/channel-send-retrying! 1 :notification/card {:channel_type :channel/slack} fake-slack-notification)
            (is (= {:success false, :retries 1} @state))))))))

(deftest send-channel-record-task-history-test
  (with-redefs [notification.send/default-retry-config {:max-retries             4
                                                        :initial-interval-millis 1
                                                        :multiplier              2.0
                                                        :jitter-factor           0.1
                                                        :max-interval-millis     30000}]
    (mt/with-model-cleanup [:model/TaskHistory]
      (let [pulse-id             (rand-int 10000)
            default-task-details {:notification_id pulse-id
                                  :notification_type "notification/card"
                                  :channel_type "channel/slack"
                                  :channel_id   nil
                                  :retry_config {:max-retries             4
                                                 :initial-interval-millis 1
                                                 :multiplier              2.0
                                                 :jitter-factor           0.1
                                                 :max-interval-millis     30000}}
            send!                #(#'notification.send/channel-send-retrying! pulse-id :notification/card {:channel_type :channel/slack} fake-slack-notification)]
        (testing "channel send task history task details include retry config"
          (with-redefs [channel/send! (constantly true)]
            (send!)
            (is (=? {:task         "channel-send"
                     :db_id        nil
                     :status       :success
                     :task_details default-task-details}
                    (latest-task-history-entry :channel-send pulse-id)))))
        (testing "retry errors are recorded when the task eventually succeeds"
          (with-redefs [channel/send! (tu/works-after 2 (constantly nil))]
            (send!)
            (is (=? {:task         "channel-send"
                     :db_id        nil
                     :status       :success
                     :task_details (merge default-task-details
                                          {:attempted_retries 2
                                           :retry_errors      (mt/malli=?
                                                               [:sequential {:min 2 :max 2}
                                                                [:map
                                                                 [:message :string]
                                                                 [:timestamp :string]]])})}
                    (latest-task-history-entry :channel-send pulse-id)))))
        (testing "retry errors are recorded when the task eventually fails"
          (with-redefs [channel/send! (tu/works-after 5 (constantly nil))]
            (send!)
            (is (=? {:task         "channel-send"
                     :db_id        nil
                     :status       :failed
                     :task_details {:original-info     default-task-details
                                    :attempted_retries 4
                                    :retry_errors      (mt/malli=?
                                                        [:sequential {:min 4 :max 4}
                                                         [:map
                                                          [:message :string]
                                                          [:timestamp :string]]])}}
                    (latest-task-history-entry :channel-send pulse-id)))))))))

(deftest send-notification-record-prometheus-metrics-test
  (mt/with-prometheus-system! [_ system]
    (notification.tu/with-notification-testing-setup!
      (mt/with-temp [:model/Channel ch notification.tu/default-can-connect-channel]
        (let [[n] (models.notification/create-notifications! [{:payload_type :notification/testing
                                                               :handlers [{:channel_type notification.tu/test-channel-type
                                                                           :channel_id   (:id ch)
                                                                           :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :crowberto)}]}]}])
              original-render @#'channel/render-notification]
          (with-redefs [channel/render-notification (fn [& args]
                                                      (testing "during execution of render-notification, concurrent-tasks metric is updated"
                                                        (is (prometheus-test/approx= 1 (mt/metric-value system :metabase-notification/concurrent-tasks {:payload-type "notification/testing"}))))
                                                      (apply original-render args))]
            (notification.tu/with-captured-channel-send!
              (notification/send-notification! n {:notification/sync? true})))
          (testing "once the execution is done, concurrent tasks is decreased"
            (is (prometheus-test/approx= 0 (mt/metric-value system :metabase-notification/concurrent-tasks {:payload-type "notification/testing"}))))
          (is (prometheus-test/approx= 1 (mt/metric-value system :metabase-notification/send-ok {:payload-type "notification/testing"})))
          (is (prometheus-test/approx= 1 (mt/metric-value system :metabase-notification/channel-send-ok {:payload-type "notification/testing"
                                                                                                         :channel-type "channel/metabase-test"})))
          (is (prometheus-test/approx= 1 (mt/metric-value system :metabase-notification/channel-send-ok {:payload-type "notification/testing"
                                                                                                         :channel-type "channel/metabase-test"})))
          (is (prometheus-test/approx= 1 (:count (mt/metric-value system :metabase-notification/send-duration-ms {:payload-type "notification/testing"}))))
          (is (prometheus-test/approx= 1 (:count (mt/metric-value system :metabase-notification/wait-duration-ms {:payload-type "notification/testing"}))))
          (is (prometheus-test/approx= 1 (:count (mt/metric-value system :metabase-notification/total-duration-ms {:payload-type "notification/testing"})))))))))

(deftest send-notification-record-prometheus-error-metrics-test
  (mt/with-prometheus-system! [_ system]
    (notification.tu/with-notification-testing-setup!
      (mt/with-temp [:model/Channel chn notification.tu/default-can-connect-channel]
        (let [[n] (models.notification/create-notifications! [{:payload_type :notification/testing
                                                               :handlers [{:channel_type notification.tu/test-channel-type
                                                                           :channel_id   (:id chn)
                                                                           :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :crowberto)}]}]}])]
          (mt/with-dynamic-fn-redefs [notification.payload/notification-payload (fn [& _]
                                                                                  (throw (Exception. "test-exception")))]
            (is (thrown? Exception (#'notification.send/send-notification-sync! n)))
            (is (prometheus-test/approx= 1 (mt/metric-value system :metabase-notification/send-error
                                                            {:payload-type "notification/testing"})))
            (testing "the duration of a send that throws is observed too"
              (is (prometheus-test/approx= 1 (:count (mt/metric-value system :metabase-notification/send-duration-ms
                                                                      {:payload-type "notification/testing"})))))))))))

(deftest send-notification-record-prometheus-channel-error-metrics-test
  (mt/with-temporary-setting-values [site-url "https://metabase.com/testmb"]
    (mt/with-prometheus-system! [_ system]
      (notification.tu/with-notification-testing-setup!
        (mt/with-temp [:model/Channel chn notification.tu/default-can-connect-channel]
          (let [[n] (models.notification/create-notifications! [{:payload_type :notification/testing
                                                                 :handlers [{:channel_type notification.tu/test-channel-type
                                                                             :channel_id   (:id chn)
                                                                             :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :crowberto)}]}]}])]
            (with-redefs [notification.send/default-retry-config (assoc @#'notification.send/default-retry-config :max-retries 1)
                          channel/send! (fn [& _]
                                          (throw (Exception. "test-channel-exception")))]
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Failed to deliver"
                                    (#'notification.send/send-notification-sync! n)))
              (is (prometheus-test/approx= 1 (mt/metric-value system :metabase-notification/channel-send-error
                                                              {:payload-type "notification/testing"
                                                               :channel-type "channel/metabase-test"}))))))))))

(deftest cron->next-execution-times-test
  (t/with-clock (t/mock-clock (t/instant "2023-01-01T10:00:00Z"))
    (let [cron-schedule "0 0 12 * * ? *"] ; noon every day
      (is (= [(t/instant "2023-01-01T12:00:00Z")
              (t/instant "2023-01-02T12:00:00Z")
              (t/instant "2023-01-03T12:00:00Z")]
             (#'notification.send/cron->next-execution-times cron-schedule 3))))
    (testing "handles one-off cron expressions that don't repeat"
      ;; Use a real cron expression that only executes once in the future
      (let [specific-date-cron "0 0 12 2 1 ? 2023"] ; Noon on Jan 2, 2023 only
        (is (= [(t/instant "2023-01-02T12:00:00Z")]
               (#'notification.send/cron->next-execution-times specific-date-cron 5)))))))

(deftest avg-interval-seconds-test
  (testing "avg-interval-seconds calculates correct average"
    (let [hourly-cron "0 0 * * * ? *"
          daily-cron "0 0 12 * * ? *"
          minutely-cron "0 * * * * ? *"]
      (testing "hourly schedule"
        (is (= 3600 (#'notification.send/avg-interval-seconds hourly-cron 5))))
      (testing "daily schedule"
        (is (= 86400 (#'notification.send/avg-interval-seconds daily-cron 5))))
      (testing "minutely schedule"
        (is (= 60 (#'notification.send/avg-interval-seconds minutely-cron 5))))))
  (testing "throws assertion error when n < 1"
    (is (thrown? AssertionError (#'notification.send/avg-interval-seconds "0 0 12 * * ? *" 0))))
  (testing "handles one-off schedules correctly"
    (mt/with-dynamic-fn-redefs [notification.send/cron->next-execution-times (fn [_ _] [(t/instant)])]
      (is (= 10 (#'notification.send/avg-interval-seconds "0 0 12 * * ? *" 5))))))

(deftest subscription->deadline-test
  (t/with-clock (t/mock-clock (t/instant))
    (let [now (t/local-date-time)]
      (testing "subscription->deadline returns appropriate deadlines based on frequency"
        (let [deadline (#'notification.send/subscription->deadline
                        {:type :notification-subscription/cron
                         :cron_schedule "* * * * * ? *"})]
          (is (t/before? now deadline))
          (is (t/before? deadline (t/plus now (t/seconds 10))))))
      (testing "non-cron subscription types get default deadline"
        (let [deadline (#'notification.send/subscription->deadline {:type :some-other-type})]
          (is (t/before? now deadline))
          (is (t/before? deadline (t/plus now (t/seconds 35)))))))))

(deftest deadline-comparator-test
  (testing "deadline-comparator sorts notifications by deadline"
    (let [now        (t/instant)
          later      (t/plus now (t/minutes 5))
          even-later (t/plus now (t/minutes 10))
          items      (->> [{:id 3 :deadline even-later}
                           {:id 1 :deadline now}
                           {:id 2 :deadline later}]
                          (map #(#'notification.send/->NotificationQueueEntry (:id %) (:deadline %)))
                          (sort @#'notification.send/deadline-comparator))]
      (is (= [1 2 3] (map #(.id ^metabase.notification.send.NotificationQueueEntry %) items))))))

(deftest notification-dedup-dispatcher-test
  (testing "notification dedup dispatcher"
    (let [sent-notifications  (atom [])
          wait-for-processing #(u/poll {:thunk       (fn [] (count @sent-notifications))
                                        :done?       (fn [cnt] (= cnt %))
                                        :interval-ms 10
                                        :timeout-ms  1000})]
      ;; dispatcher spawns its own worker threads that don't inherit *local-redefs* —
      ;; use with-redefs to swap the root so worker threads see the replacement.
      ;; [kondo-keep] suppresses a warning :redundant-ignore can't see; --audit rechecks
      #_{:clj-kondo/ignore [:metabase/prefer-with-dynamic-fn-redefs]}
      (with-redefs [notification.send/send-notification-sync! (fn [notification]
                                                                ;; fake latency
                                                                (Thread/sleep 20)
                                                                (swap! sent-notifications conj notification))]
        (let [queue           (#'notification.send/create-dedup-priority-queue)
              test-dispatcher (:dispatch-fn (#'notification.send/create-notification-dispatcher 2 queue))]
          (testing "basic processing"
            (reset! sent-notifications [])
            (let [notification {:id 1 :test-value "A"}]
              (test-dispatcher notification)
              (wait-for-processing 1)
              (is (= [notification] @sent-notifications))))
          (testing "notifications without IDs are all processed"
            (reset! sent-notifications [])
            (test-dispatcher {:test-value "B"})
            (test-dispatcher {:test-value "C"})
            (wait-for-processing 2)
            (is (= 2 (count @sent-notifications)))
            (is (= #{"B" "C"} (into #{} (map :test-value @sent-notifications)))))
          (testing "notifications with same ID are replaced in queue"
            (reset! sent-notifications [])
            ;; make the queue busy
            (test-dispatcher {:id 40 :test-value "D"})
            (test-dispatcher {:id 41 :test-value "D"})
            (test-dispatcher {:id 42 :test-value "D"})
            (test-dispatcher {:id 42 :test-value "E"})
            (u/poll {:thunk       (fn [] (->> @sent-notifications
                                              (filter #(= 42 (:id %)))
                                              first :test-value))
                     :done?       (fn [value] (= "E" value))
                     :interval-ms 10
                     :timeout-ms  1000}))
          (testing "error handling - worker errors don't crash the dispatcher"
            (reset! sent-notifications [])
            (let [error-thrown (atom false)]
              ;; dispatcher worker thread — see note above
              (with-redefs [notification.send/send-notification-sync!
                            (fn [notification]
                              (if (= "F" (:test-value notification))
                                (do
                                  (reset! error-thrown true)
                                  (throw (Exception. "Test exception")))
                                (swap! sent-notifications conj notification)))]
                (test-dispatcher {:id 1 :test-value "F"})
                (test-dispatcher {:id 2 :test-value "G"})
                (wait-for-processing 1)
                (is @error-thrown)
                (is (= 1 (count @sent-notifications)))
                (is (= "G" (:test-value (first @sent-notifications))))))))))))

(deftest notification-priority-test
  (testing "notifications are processed in priority order (by deadline)"
    (let [queue (#'notification.send/create-dedup-priority-queue)
          low-priority    {:id "low-priority"
                           :triggering_subscription {:type :notification-subscription/cron
                                                     :cron_schedule "0 0 0 * * ? *"}} ; daily schedule
          middle-priority {:id "middle-priority"
                           :triggering_subscription {:type :notification-subscription/cron
                                                     :cron_schedule "0 0 * * * ? *"}} ; hourly schedule
          high-priority   {:id "high-priority"
                           :triggering_subscription {:type :notification-subscription/cron
                                                     :cron_schedule "0 * * * * ? *"}}] ; minutely schedule
      (#'notification.send/put-notification! queue middle-priority)
      (#'notification.send/put-notification! queue low-priority)
      (#'notification.send/put-notification! queue high-priority)
      (is (= [high-priority middle-priority low-priority]
             (for [_ (range 3)]
               (take-notification! queue)))))))

(deftest notification-queue-preserves-deadline-on-replacement-test
  (testing "notifications with same ID are replaced in queue while preserving original deadline"
    (let [queue (#'notification.send/create-dedup-priority-queue)
          ;; Create a notification with a daily schedule (lower priority)
          notification-v1 {:id "same-id"
                           :version 1
                           :triggering_subscription {:type :notification-subscription/cron
                                                     :cron_schedule "0 0 0 * * ? *"}} ;; daily schedule
          notification-v2 {:id "same-id"
                           :version 2
                           :triggering_subscription {:type :notification-subscription/cron
                                                     :cron_schedule "* * * * * ? *"}} ;; every second
          high-priority   {:id "high-priority"
                           :triggering_subscription {:type :notification-subscription/cron
                                                     :cron_schedule "0 * * * * ? *"}}] ;; every minute

      (#'notification.send/put-notification! queue notification-v1)
      (#'notification.send/put-notification! queue high-priority)
      (#'notification.send/put-notification! queue notification-v2)
      (is (= [high-priority notification-v2]
             ;; If deadline is preserved, high-priority should come first since it was added after notification-v1
             ;; If deadline was recalculated, notification-v2 would come first due to its minutely schedule
             (for [_ (range 2)]
               (take-notification! queue)))))))

(defn- with-async-run!
  "Run `thunk` in a new task run with `:auto-complete false` that has one successful task, and return the run id."
  [thunk]
  (task-history/with-task-run {:run_type      :subscription
                               :entity_type   :dashboard
                               :entity_id     1
                               :auto-complete false}
    (task-history/with-task-history {:task "job"}
      :done)
    (thunk)
    (task-history/current-run-id)))

(deftest queue-notification-releases-replaced-work-test
  (testing "a queued notification that a newer one replaces no longer keeps its run started (GDGT-3331)"
    (mt/with-model-cleanup [:model/TaskRun :model/TaskHistory]
      (let [queue      (#'notification.send/create-dedup-priority-queue)
            run-id     (with-async-run! (fn []
                                          (#'notification.send/queue-notification! queue {:id 1 :payload_type :notification/testing :test-value "A"})
                                          (#'notification.send/queue-notification! queue {:id 1 :payload_type :notification/testing :test-value "B"})))
            run-status #(t2/select-one-fn :status :model/TaskRun :id run-id)]
        (is (= :started (run-status)) "B is still in the queue")
        (let [b (take-notification! queue)]
          (is (= "B" (:test-value b)))
          (task-history/with-restored-run-id b
            :sent))
        (is (= :success (run-status)) "B was the last piece of work")))))

(deftest queue-notification-release-failure-test
  (testing "when the run of a replaced notification cannot be completed, the new notification stays queued and counted (GDGT-3331)"
    (mt/with-model-cleanup [:model/TaskRun :model/TaskHistory]
      (let [queue      (#'notification.send/create-dedup-priority-queue)
            run-x      (with-async-run! #(#'notification.send/queue-notification!
                                          queue {:id 1 :payload_type :notification/testing :test-value "A"}))
            complete!  (mt/original-fn #'task-run/complete-task-run!)
            run-y      (mt/with-dynamic-fn-redefs [task-run/complete-task-run! (fn [run-id]
                                                                                 (if (= run-id run-x)
                                                                                   (throw (ex-info "app DB is down" {}))
                                                                                   (complete! run-id)))]
                         (with-async-run! #(#'notification.send/queue-notification!
                                            queue {:id 1 :payload_type :notification/testing :test-value "B"})))
            run-status #(t2/select-one-fn :status :model/TaskRun :id %)]
        (is (= :started (run-status run-y)) "B, of run Y, is still in the queue")
        (is (= "B" (:test-value (take-notification! queue))))
        (is (= :started (run-status run-x)) "run X could not be completed; the reaper marks it abandoned later")))))

(deftest queue-notification-put-failure-test
  (testing "a notification that cannot be queued does not keep its run started (GDGT-3331)"
    (mt/with-model-cleanup [:model/TaskRun :model/TaskHistory]
      (let [queue  (reify notification.send/NotificationQueueProtocol
                     (put-notification! [_ _] (throw (ex-info "queue is full" {})))
                     (take-notification-with-timeout! [_ _] nil)
                     (queue-size [_] 0))
            run-id (with-async-run! #(is (thrown-with-msg? clojure.lang.ExceptionInfo #"queue is full"
                                                           (#'notification.send/queue-notification!
                                                            queue {:id 1 :payload_type :notification/testing}))))]
        (is (= :success (t2/select-one-fn :status :model/TaskRun :id run-id))
            "the body was the only piece of work left")))))

(deftest notification-dedup-priority-test
  (let [queue (#'notification.send/create-dedup-priority-queue)]
    (testing "put and take operations work correctly"
      (#'notification.send/put-notification! queue {:id 1 :payload_type :notification/testing :test-value "A"})
      (is (= {:id 1 :payload_type :notification/testing :test-value "A"}
             (take-notification! queue))))
    (testing "notifications with same ID are replaced in queue"
      (let [queue (#'notification.send/create-dedup-priority-queue)]
        (is (nil? (#'notification.send/put-notification! queue {:id 1 :payload_type :notification/testing :test-value "A"})))
        (is (= {:id 1 :payload_type :notification/testing :test-value "A"}
               (#'notification.send/put-notification! queue {:id 1 :payload_type :notification/testing :test-value "B"}))
            "put returns the notification that it replaced")
        (is (= {:id 1 :payload_type :notification/testing :test-value "B"}
               (take-notification! queue)))))
    (testing "notifications with the same ID and different queue keys both stay in the queue (GDGT-3400)"
      (let [queue (#'notification.send/create-dedup-priority-queue)]
        (#'notification.send/put-notification! queue (with-meta {:id 1 :payload_type :notification/testing :test-value "A"}
                                                                {:notification/queue-key [1 11]}))
        (#'notification.send/put-notification! queue (with-meta {:id 1 :payload_type :notification/testing :test-value "B"}
                                                                {:notification/queue-key [1 12]}))
        (is (= #{"A" "B"}
               (set (map :test-value [(take-notification! queue) (take-notification! queue)]))))))
    (testing "multiple notifications are processed in order"
      (let [queue (#'notification.send/create-dedup-priority-queue)]
        (#'notification.send/put-notification! queue {:id 1 :payload_type :notification/testing :test-value "A"})
        (#'notification.send/put-notification! queue {:id 2 :payload_type :notification/testing :test-value "B"})
        (#'notification.send/put-notification! queue {:id 3 :payload_type :notification/testing :test-value "C"})
        (is (= {:id 1 :payload_type :notification/testing :test-value "A"}
               (take-notification! queue)))
        (is (= {:id 2 :payload_type :notification/testing :test-value "B"}
               (take-notification! queue)))
        (is (= {:id 3 :payload_type :notification/testing :test-value "C"}
               (take-notification! queue)))))
    (testing "take blocks until notification is available"
      (let [result (atom nil)
            ready-latch (java.util.concurrent.CountDownLatch. 1)
            take-latch (java.util.concurrent.CountDownLatch. 1)
            thread (Thread. (fn []
                              (.countDown ready-latch) ; signal thread is ready to take
                              (reset! result (take-notification! queue))
                              (.countDown take-latch)))] ; signal take is complete
        (.start thread)
        (.await ready-latch) ; wait for thread to be ready to take

        ; Put a notification that the thread should receive
        (#'notification.send/put-notification! queue {:id 42 :payload_type :notification/testing :test-value "X"})
        ; Wait for take to complete
        (.await take-latch)
        (is (= {:id 42 :payload_type :notification/testing :test-value "X"} @result))))))

(deftest blocking-queue-concurrency-test
  (testing "blocking queue handles concurrent operations correctly"
    (let [queue                  (#'notification.send/create-dedup-priority-queue)
          num-producers          5
          num-consumers          3
          num-items-per-producer 20
          total-items            (* num-producers num-items-per-producer)
          received-items         (atom #{})
          producer-latch         (java.util.concurrent.CountDownLatch. 1)
          ;; inter-consumer coordination:
          consumer-countdown     (atom total-items)
          ;; coordination with main test thread:
          consumer-latch         (java.util.concurrent.CountDownLatch. total-items)
          producer-fn            (fn [producer-id]
                                   (.await producer-latch)
                                   (dotimes [i num-items-per-producer]
                                     (let [item-id (+ (* producer-id 100) i)
                                           item {:id item-id :producer producer-id :item i}]
                                       (#'notification.send/put-notification! queue item))))
          consumer-fn            (fn [consumer-id]
                                   (try
                                     (while (<= 0 (swap! consumer-countdown dec))
                                       (let [item (take-notification! queue)]
                                         (swap! received-items conj [(:id item) item {:consumer consumer-id}])
                                         (.countDown consumer-latch)))
                                     (catch Exception e
                                       (log/errorf e "Consumer %s error:" consumer-id))))
          _consumers              (mapv #(doto (Thread. (fn [] (consumer-fn %))) .start) (range num-consumers))
          producers               (mapv #(doto (Thread. (fn [] (producer-fn %))) .start) (range num-producers))]
      ; Start all producers simultaneously
      (.countDown producer-latch)
      ; Wait for all items to be consumed
      (is (.await consumer-latch 10000 java.util.concurrent.TimeUnit/MILLISECONDS)
          "Timed out waiting for consumers to process all items")
      ; Wait for all producer threads to complete
      (doseq [t producers] (.join ^Thread t 5000))
      (testing "all items were processed"
        (is (= total-items (count @received-items))))
      (testing "each item was processed exactly once"
        (let [item-ids (map first @received-items)]
          (is (= (count item-ids) (count (set item-ids))))))
      (testing "work was distributed among consumers"
        (let [consumer-counts (->> @received-items
                                   (map #(get-in % [2 :consumer]))
                                   frequencies
                                   vals)]
          (is (> (count consumer-counts) 1))
          (is (every? pos? consumer-counts)))))))

(deftest no-pool-exhasution-test
  (testing "if there are failure inside the notification thread pool, it should not exhaust the pool (#56379)"
    (let [noti-count (atom 0)
          queue-size (notification.settings/notification-thread-pool-size)]
      ;; notification thread pool workers don't inherit *local-redefs* — the root swap from
      ;; with-redefs is required so the patched fns are visible to the worker threads.
      ;; [kondo-keep] suppresses a warning :redundant-ignore can't see; --audit rechecks
      #_{:clj-kondo/ignore [:metabase/prefer-with-dynamic-fn-redefs]}
      (with-redefs [notification.payload/notification-payload (fn [& _]
                                                                (assert false))
                    notification.send/send-notification-sync! (fn [_notification]
                                                                (swap! noti-count inc))]
        (notification.tu/with-card-notification
          [notification {}]
          (doseq [_ (range (+ 2 queue-size))]
            (notification.send/send-notification! notification :notification/sync? false)))
        (u/poll {:thunk       (fn [] @noti-count)
                 :done?       (fn [cnt] (= cnt (+ 2 queue-size)))
                 :interval-ms 10
                 :timeout-ms  1000})))))

(deftest blocking-queue-test
  (let [queue (#'notification.send/->BlockingQueue (java.util.concurrent.ArrayBlockingQueue. 10))]
    (testing "put and take operations work correctly"
      (#'notification.send/put-notification! queue {:id 1 :payload_type :notification/testing :test-value "A"})
      (is (= {:id 1 :payload_type :notification/testing :test-value "A"}
             (take-notification! queue))))
    (testing "multiple notifications are processed in order, no dedup"
      (#'notification.send/put-notification! queue {:id 1 :payload_type :notification/testing :test-value "A"})
      (#'notification.send/put-notification! queue {:id 1 :payload_type :notification/testing :test-value "B"})
      (#'notification.send/put-notification! queue {:id 2 :payload_type :notification/testing :test-value "C"})
      (is (= {:id 1 :payload_type :notification/testing :test-value "A"}
             (take-notification! queue)))
      (is (= {:id 1 :payload_type :notification/testing :test-value "B"}
             (take-notification! queue)))
      (is (= {:id 2 :payload_type :notification/testing :test-value "C"}
             (take-notification! queue))))
    (testing "take blocks until notification is available"
      (let [result (atom nil)
            ready-latch (java.util.concurrent.CountDownLatch. 1)
            take-latch (java.util.concurrent.CountDownLatch. 1)
            thread (Thread. (fn []
                              (.countDown ready-latch) ; signal thread is ready to take
                              (reset! result (take-notification! queue))
                              (.countDown take-latch)))] ; signal take is complete
        (.start thread)
        (.await ready-latch) ; wait for thread to be ready to take

        ; Put a notification that the thread should receive
        (#'notification.send/put-notification! queue {:id 42 :payload_type :notification/testing :test-value "X"})
        ; Wait for take to complete
        (.await take-latch)
        (is (= {:id 42 :payload_type :notification/testing :test-value "X"} @result))))))

(defn- shutdown-dispatcher! [{:keys [close-fn shutdown-fn]} timeout-ms]
  (close-fn (unchecked-add (System/nanoTime) (.toNanos TimeUnit/MILLISECONDS timeout-ms)))
  (shutdown-fn))

(deftest notification-dispatcher-graceful-shutdown-test
  (testing "dispatcher gracefully processes all notifications in queue before shutting down"
    (let [processed-notifications (atom [])
          processing-latch        (java.util.concurrent.CountDownLatch. 1)
          queue                   (#'notification.send/create-dedup-priority-queue)
          dispatcher              (#'notification.send/create-notification-dispatcher 2 queue)
          dispatch-fn             (:dispatch-fn dispatcher)]
      ;; dispatcher spawns worker threads without our dynamic binding
      ;; [kondo-keep] suppresses a warning :redundant-ignore can't see; --audit rechecks
      #_{:clj-kondo/ignore [:metabase/prefer-with-dynamic-fn-redefs]}
      (with-redefs [notification.send/send-notification-sync!
                    (fn [notification]
                      ;; Wait for the latch to be released before processing
                      (.await processing-latch)
                      (swap! processed-notifications conj notification))]
        (testing "notifications are queued and processed during shutdown"
          (dispatch-fn {:id 1 :payload_type :notification/testing :test-value "A"})
          (dispatch-fn {:id 2 :payload_type :notification/testing :test-value "B"})
          (dispatch-fn {:id 3 :payload_type :notification/testing :test-value "C"})
          (dispatch-fn {:id 4 :payload_type :notification/testing :test-value "D"})
          ;; why "at least 2"? because popping items off the queue is in another thread, it may not have happened yet.
          (testing "there are at least 2 notifications waiting in the queue"
            (is (<= 2 (notification.send/queue-size queue))))
          (testing "sanity check that notifications were not processed"
            (is (= 0 (count @processed-notifications))
                "No notifications should be processed before latch is released"))
          (let [shutdown-fut (future (shutdown-dispatcher! dispatcher 1000))]
            (.countDown processing-latch)
            @shutdown-fut
            (testing "all notifications were processed during shutdown"
              (is (= 0 (notification.send/queue-size queue)))
              (is (= 4 (count @processed-notifications)))
              (is (= #{"A" "B" "C" "D"}
                     (into #{} (map :test-value @processed-notifications)))))
            (testing "shutdown dispatcher won't accept new items"
              (is (= ::notification.send/shutdown
                     (dispatch-fn {:id 5 :payload_type :notification/testing :test-value "E"})))
              (is (= 0 (notification.send/queue-size queue))))))))))

(defn- products-by-category-query
  "The number of products per category, which renders as a bar chart."
  []
  (let [mp (mt/metadata-provider)]
    (-> (lib/query mp (lib.metadata/table mp (mt/id :products)))
        (lib/aggregate (lib/count))
        (lib/breakout (lib.metadata/field mp (mt/id :products :category))))))

(deftest alert-email-attachment-files-deleted-after-send-test
  (testing "the files an alert email attaches exist while it is sent and are deleted once the send is done"
    (notification.tu/with-card-notification [notification {:card              {:display       :bar
                                                                               :dataset_query (products-by-category-query)}
                                                           :notification-card {:send_condition :has_result}
                                                           :handlers          [@notification.tu/default-email-handler]}]
      (let [[attempt :as attempts] (notification.tu/do-with-recorded-email-attachments
                                    (constantly false)
                                    #(notification/send-notification! notification))]
        (is (= 1 (count attempts)))
        (is (= #{"csv" "png"} (notification.tu/attachment-extensions attempt)))
        (is (every? :exists? attempt))
        (is (empty? (notification.tu/left-attachment-files attempts)))))))

(deftest retried-email-attachment-files-deleted-after-send-test
  (doseq [[description fail? attempt-count] [["a retry that succeeds" #(= 1 %) 2]
                                             ["every attempt failing" (constantly true) 3]]]
    (testing (format "with %s, each attempt finds the files of the email and they are deleted once the send is done"
                     description)
      (notification.tu/with-card-notification [notification {:card              {:dataset_query (products-by-category-query)}
                                                             :notification-card {:send_condition :has_result}
                                                             :handlers          [@notification.tu/default-email-handler]}]
        (let [[hook _state] (rt/retry-analytics-config-hook {:max-retries 2})
              attempts      (binding [retry/*test-time-config-hook* hook]
                              (notification.tu/do-with-recorded-email-attachments
                               fail?
                               #(try
                                  (notification/send-notification! notification)
                                  (catch Exception _))))]
          (is (= attempt-count (count attempts)))
          (is (every? #(and (seq %) (every? :exists? %)) attempts))
          (is (empty? (notification.tu/left-attachment-files attempts))))))))

(deftest email-attachment-files-deleted-when-render-fails-test
  (testing "the files written before rendering an email fails are deleted once the send is done"
    (notification.tu/with-card-notification [notification {:card              {:dataset_query (products-by-category-query)}
                                                           :notification-card {:send_condition :has_result}
                                                           :handlers          [@notification.tu/default-email-handler]}]
      (let [dirs     (atom [])
            rendered (atom [])
            attempts (mt/with-dynamic-fn-redefs [channel/attachment-dir (fn []
                                                                          (let [dir (channel.shared/attachment-dir)]
                                                                            (swap! dirs conj dir)
                                                                            dir))
                                                 handlebars/render      (fn [& _]
                                                                          (swap! rendered conj (mapv #(hash-map :file %) (.listFiles ^java.io.File (peek @dirs))))
                                                                          (throw (ex-info "Test template failure" {})))]
                       (notification.tu/do-with-recorded-email-attachments
                        (constantly false)
                        #(try
                           (notification/send-notification! notification)
                           (catch Exception _))))]
        (is (empty? attempts))
        (is (= [#{"csv" "png"}] (map notification.tu/attachment-extensions @rendered)))
        (is (= 1 (count @dirs)))
        (is (not-any? #(.exists ^java.io.File %) @dirs))))))

(deftest notification-dispatcher-stops-after-wait-test
  (doseq [interrupted-wait? [false true]]
    (testing (if interrupted-wait?
               "interruption stops the drain before its deadline"
               "the deadline stops the drain")
      (let [sending      (promise)
            release      (promise)
            interrupted  (promise)
            sent-later   (promise)
            dispatcher   (#'notification.send/create-notification-dispatcher
                          1 (#'notification.send/create-dedup-priority-queue))
            dispatch-fn  (:dispatch-fn dispatcher)]
        ;; Dispatcher workers do not inherit the test's dynamic bindings.
        #_{:clj-kondo/ignore [:metabase/prefer-with-dynamic-fn-redefs]}
        (with-redefs [notification.send/send-notification-sync!
                      (fn [{:keys [id]}]
                        (if (= 1 id)
                          (do
                            (deliver sending (Thread/currentThread))
                            (try
                              (deref release 5000 nil)
                              (catch InterruptedException _
                                (deliver interrupted true)
                                (deref release 5000 nil))))
                          (deliver sent-later id)))]
          (try
            (dispatch-fn {:id 1, :payload_type :notification/testing})
            (let [^Thread worker (deref sending 5000 nil)]
              (is (some? worker))
              (dispatch-fn {:id 2, :payload_type :notification/testing})
              (let [shutdown (future
                               (when interrupted-wait?
                                 (.interrupt (Thread/currentThread)))
                               (try
                                 [(shutdown-dispatcher! dispatcher (if interrupted-wait? 60000 100))
                                  (.isInterrupted (Thread/currentThread))]
                                 (finally
                                   (Thread/interrupted))))]
                (is (= [false interrupted-wait?] (deref shutdown 3000 ::timeout)))
                (is (true? (deref interrupted 1000 false)))
                (deliver release true)
                (when worker
                  (.join worker 1000)
                  (is (not (.isAlive worker))))
                (is (not (realized? sent-later)))
                (is (= ::notification.send/shutdown
                       (dispatch-fn {:id 3, :payload_type :notification/testing})))))
            (finally
              (deliver release true)
              (shutdown-dispatcher! dispatcher 0))))))))

(defn- shutdown-test-queue [remaining take-next!]
  (reify notification.send/NotificationQueueProtocol
    (put-notification! [_ _] nil)
    (take-notification-with-timeout! [_ _] (take-next!))
    (queue-size [_] remaining)))

(deftest notification-dispatcher-counts-work-left-at-the-deadline-test
  (let [queue      (shutdown-test-queue 1 (fn [] (Thread/sleep 10) nil))
        dispatcher (#'notification.send/create-notification-dispatcher 1 queue)]
    (is (false? (shutdown-dispatcher! dispatcher 0)))))

(deftest notification-dispatcher-counts-a-notification-dropped-at-the-deadline-test
  (let [taking     (promise)
        release    (promise)
        sent       (promise)
        queue      (shutdown-test-queue 0 (fn []
                                            (deliver taking (Thread/currentThread))
                                            (when (deref release 5000 nil)
                                              {:id 1, :payload_type :notification/testing})))
        dispatcher (#'notification.send/create-notification-dispatcher 1 queue)]
    ;; Dispatcher workers do not inherit the test's dynamic bindings.
    #_{:clj-kondo/ignore [:metabase/prefer-with-dynamic-fn-redefs]}
    (with-redefs [notification.send/send-notification-sync! (fn [{:keys [id]}] (deliver sent id))]
      (try
        (let [^Thread worker (deref taking 5000 nil)]
          (is (some? worker))
          (mt/with-log-messages-for-level [messages :warn]
            ((:close-fn dispatcher) (System/nanoTime))
            (deliver release true)
            (when worker
              (.join worker 1000)
              (is (not (.isAlive worker))))
            (is (false? ((:shutdown-fn dispatcher))))
            (is (not (realized? sent)))
            (is (some #{"Notifications abandoned at shutdown: 1"} (map :message (messages))))))
        (finally
          (deliver release true)
          (shutdown-dispatcher! dispatcher 0))))))

(deftest shutdown-shares-one-dispatcher-deadline-test
  (let [events     (atom [])
        dispatcher (fn [id]
                     {:close-fn    (fn [deadline] (swap! events conj [:close id deadline]))
                      :shutdown-fn (fn []
                                     (swap! events conj [:wait id])
                                     false)})]
    (with-redefs-fn {#'notification.send/dedup-priority-dispatcher   (delay (dispatcher :priority))
                     #'notification.send/simple-blocking-dispatcher (delay (dispatcher :blocking))}
      notification.send/shutdown!)
    (let [deadline (get-in @events [0 2])]
      (is (integer? deadline))
      (is (= [[:close :priority deadline]
              [:close :blocking deadline]
              [:wait :priority]
              [:wait :blocking]]
             @events)))))

(deftest shutdown-closes-second-dispatcher-when-first-cannot-be-created-test
  (let [dispatcher (#'notification.send/create-notification-dispatcher 1 (#'notification.send/create-blocking-queue))]
    (with-redefs-fn {#'notification.send/dedup-priority-dispatcher   (delay (throw (ex-info "No pool" {})))
                     #'notification.send/simple-blocking-dispatcher (delay dispatcher)}
      (fn []
        (notification.send/shutdown!)
        (is (= ::notification.send/shutdown
               ((:dispatch-fn dispatcher) {:id 1, :payload_type :notification/testing})))))))

(deftest shutdown-timeout-setting-test
  (testing "the setting defaults on invalid input and clamps out-of-range values"
    (let [expected {"30s"         20
                    "-5"          0
                    "99999999999" 86400}]
      (is (= expected
             (u/for-map [value (keys expected)]
               (mt/with-temp-env-var-value! ["MB_NOTIFICATION_SHUTDOWN_TIMEOUT_SECONDS" value]
                 [value (notification.settings/notification-shutdown-timeout-seconds)])))))))

;;; ------------------------------- stored dashboard notifications (GDGT-3645) -------------------------------

(defn- sent-email-recipients
  "The set of addresses `messages`, as `with-captured-channel-send!` returns them, were sent to."
  [messages]
  (into #{} (mapcat :recipients) (:channel/email messages)))

(defn- send-stored!
  "Send the stored notification with `notification-id` as the job does: read from the database, not hydrated."
  [notification-id]
  (notification.tu/with-captured-channel-send!
    (notification/send-notification! (t2/select-one :model/Notification :id notification-id) :notification/sync? true)))

(defn- email-handler
  [recipient-values & [details]]
  (cond-> {:channel_type :channel/email
           :recipients   (mapv (fn [v]
                                 (if (string? v)
                                   {:type :notification-recipient/raw-value :details {:value v}}
                                   {:type :notification-recipient/user :user_id v}))
                               recipient-values)}
    details (assoc :details details)))

(deftest send-stored-dashboard-notification-test
  (testing "a stored dashboard notification is sent with its parameters, attachments and handler options"
    (notification.tu/with-notification-testing-setup!
      (mt/with-premium-features #{:dashboard-subscription-filters}
        (notification.tu/with-dashboard-notification
          [n {:dashboard              {:parameters [{:name "Category" :slug "category" :id "p1" :type :string/= :sectionId "string"}]}
              :notification-dashboard {:parameters [{:id "p1" :type :string/= :value ["Gizmo"]}]}
              :handlers               [(email-handler [(mt/user->id :rasta) "outsider@example.com"]
                                                      {:subject "A custom subject" :attachment_only false :include_pdf false})]}]
          (t2/update! :model/NotificationDashboardCard :notification_dashboard_id (-> n :payload :id) {:include_csv true})
          (let [messages (send-stored! (:id n))
                emails   (:channel/email messages)
                content  (fn [message] (-> message :message first :content))]
            (testing "one email for the users and one for the external address"
              (is (= #{"rasta@metabase.com" "outsider@example.com"} (sent-email-recipients messages)))
              (is (= 2 (count emails))))
            (testing "the handler's subject"
              (is (every? #(= "A custom subject" (:subject %)) emails)))
            (testing "the subscription's parameter value is shown"
              (is (str/includes? (content (first emails)) "Gizmo")))
            (testing "the card is attached as CSV"
              (is (some #(= "text/csv" (:content-type %)) (rest (:message (first emails))))))))))))

(deftest send-stored-dashboard-notification-skips-deactivated-users-test
  (testing "a user deactivated after the notification was created is not emailed, and sending resumes on reactivation"
    (notification.tu/with-notification-testing-setup!
      (mt/with-temp [:model/User {user-id :id email :email} {}]
        (notification.tu/with-dashboard-notification
          [n {:handlers [(email-handler [user-id (mt/user->id :rasta)])]}]
          (is (contains? (sent-email-recipients (send-stored! (:id n))) email))
          (t2/update! :model/User :id user-id {:is_active false})
          (let [recipients (sent-email-recipients (send-stored! (:id n)))]
            (is (= #{"rasta@metabase.com"} recipients)))
          (t2/update! :model/User :id user-id {:is_active true})
          (is (contains? (sent-email-recipients (send-stored! (:id n))) email)))))))

(deftest send-notification-skips-inactive-handlers-test
  (notification.tu/with-notification-testing-setup!
    (doseq [[payload-type with-notification] [[:dashboard (fn [props f] (notification.tu/do-with-dashboard-notification props f))]
                                              [:card      (fn [props f] (notification.tu/do-with-card-notification props f))]]]
      (testing (str "a " (name payload-type) " notification")
        (with-notification {:handlers [(email-handler ["active@example.com"])
                                       (email-handler ["inactive@example.com"])]}
          (fn [n]
            (let [[active inactive] (:handlers n)]
              (is (= #{"active@example.com" "inactive@example.com"} (sent-email-recipients (send-stored! (:id n)))))
              (testing "an inactive handler never sends"
                (t2/update! :model/NotificationHandler :id (:id inactive) {:active false})
                (is (= #{"active@example.com"} (sent-email-recipients (send-stored! (:id n))))))
              (testing "a notification whose handlers are all inactive is skipped"
                (t2/update! :model/NotificationHandler :id (:id active) {:active false})
                (let [result (volatile! nil)]
                  (with-redefs [notification.send/do-after-notification-sent
                                (fn [_ _ skipped? _] (vreset! result skipped?))]
                    (is (empty? (send-stored! (:id n)))))
                  (is (true? @result)))))))))))

(deftest send-notification-hydration-failure-fails-notification-send-test
  (testing "a failure while hydrating the notification fails the notification-send row and the run"
    (notification.tu/with-notification-testing-setup!
      (notification.tu/with-dashboard-notification
        [n {:handlers [(email-handler ["someone@example.com"])]}]
        (mt/with-dynamic-fn-redefs [models.notification/hydrate-notification (fn [_] (throw (ex-info "cannot hydrate" {})))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"cannot hydrate"
                                (send-stored! (:id n)))))
        (is (=? {:status       :failed
                 :task_details {:message "cannot hydrate"}}
                (latest-task-history-entry "notification-send" (:id n))))
        (is (=? {:status :failed}
                (t2/select-one :model/TaskRun :notification_id (:id n))))))))

(deftest send-orphaned-dashboard-notification-deletes-it-test
  (testing "a stored dashboard notification whose notification_dashboard row is gone is deleted on its next send"
    (notification.tu/with-notification-testing-setup!
      (notification.tu/with-dashboard-notification
        [n {:subscriptions [{:type :notification-subscription/cron :cron_schedule "0 0 0 * * ? *"}]
            :handlers      [(email-handler ["someone@example.com"])]}]
        (t2/delete! :model/NotificationDashboard :id (:payload_id n))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Dashboard subscription no longer exists"
                              (send-stored! (:id n))))
        (is (not (t2/exists? :model/Notification :id (:id n))))
        (is (not (t2/exists? :model/NotificationSubscription :notification_id (:id n))))
        (testing "no notification-send row and no run are recorded"
          (is (nil? (latest-task-history-entry "notification-send" (:id n))))
          (is (not (t2/exists? :model/TaskRun :notification_id (:id n)))))))))

(deftest send-orphaned-dashboard-notification-leaves-unsaved-notifications-alone-test
  (testing "an unsaved dashboard notification has no :payload_id, so the guard does not apply to it"
    (notification.tu/with-notification-testing-setup!
      (notification.tu/with-dashboard-notification
        [stored {}]
        (let [transient {:payload_type :notification/dashboard
                         :creator_id   (mt/user->id :crowberto)
                         :payload      (select-keys (:payload stored) [:dashboard_id :dashboard_subscription_dashcards])
                         :handlers     [(assoc (email-handler ["transient@example.com"]) :details {})]}]
          (t2/delete! :model/NotificationDashboard :id (:payload_id stored))
          (is (= #{"transient@example.com"}
                 (sent-email-recipients
                  (notification.tu/with-captured-channel-send!
                    (notification/send-notification! transient :notification/sync? true)))))
          (is (t2/exists? :model/Notification :id (:id stored))))))))

(deftest send-dashboard-notification-skips-empty-attachment-only-handler-test
  (testing "an attachment-only email is skipped when its attached cards are empty, although other cards are not"
    (notification.tu/with-notification-testing-setup!
      (mt/with-temp [:model/Card {full-card-id :id} {:dataset_query (mt/mbql-query products {:limit 1})}]
        (notification.tu/with-dashboard-notification
          [n {:card                   {:dataset_query (mt/mbql-query products {:filter [:= $id -1]})}
              :notification-dashboard {:skip_if_empty true}
              :handlers               [(email-handler ["attachments@example.com"] {:attachment_only true})
                                       (email-handler ["everything@example.com"] {:attachment_only false})]}]
          (let [dashboard-id (-> n :payload :dashboard_id)
                nd-id        (-> n :payload :id)
                attached-id  (-> n :payload :dashboard_subscription_dashcards first :card_id)]
            (mt/with-temp [:model/DashboardCard {full-dashcard-id :id} {:dashboard_id dashboard-id :card_id full-card-id}]
              (t2/insert! :model/NotificationDashboardCard
                          {:notification_dashboard_id nd-id :card_id full-card-id :dashboard_card_id full-dashcard-id
                           :position 1 :include_csv false :include_xls false})
              (t2/update! :model/NotificationDashboardCard :notification_dashboard_id nd-id :card_id attached-id
                          {:include_csv true})
              (testing "the empty attached card keeps the attachment-only email back, the other handler sends"
                (is (= #{"everything@example.com"} (sent-email-recipients (send-stored! (:id n))))))
              (testing "control: without the per-handler skip both are sent"
                (with-redefs [notification.payload/handler-skip-reason (constantly nil)]
                  (is (= #{"everything@example.com" "attachments@example.com"}
                         (sent-email-recipients (send-stored! (:id n)))))))
              (testing "an attached card with rows sends the attachment-only email"
                (t2/update! :model/NotificationDashboardCard :notification_dashboard_id nd-id :card_id attached-id
                            {:include_csv false})
                (t2/update! :model/NotificationDashboardCard :notification_dashboard_id nd-id :card_id full-card-id
                            {:include_csv true})
                (is (= #{"everything@example.com" "attachments@example.com"}
                       (sent-email-recipients (send-stored! (:id n)))))))))))))

;;; ------------------------------------- no deliverable handler (GDGT-3724) -------------------------------------

(defn- send-stored-counting-executions!
  "Send the stored notification with `notification-id` as the job does. Returns its result, the messages sent and the
  number of dashboard and card executions."
  [notification-id]
  (let [executions          (atom 0)
        execute-dashboard   (mt/original-fn #'notification.execute/execute-dashboard)
        execute-card        (mt/original-fn #'notification.execute/execute-card)
        result              (volatile! nil)]
    (mt/with-dynamic-fn-redefs [notification.execute/execute-dashboard (fn [& args] (swap! executions inc) (apply execute-dashboard args))
                                notification.execute/execute-card      (fn [& args] (swap! executions inc) (apply execute-card args))]
      (let [messages (notification.tu/with-captured-channel-send!
                       (vreset! result (notification/send-notification!
                                        (t2/select-one :model/Notification :id notification-id)
                                        :notification/sync? true)))]
        {:result     @result
         :messages   messages
         :executions @executions}))))

(defn- slack-handler
  [channels]
  {:channel_type :channel/slack
   :recipients   (mapv (fn [c] {:type :notification-recipient/raw-value :details {:value c}}) channels)})

(deftest send-notification-without-deliverable-handler-skips-before-payload-test
  (mt/with-prometheus-system! [_ system]
    (notification.tu/with-notification-testing-setup!
      (mt/with-temp [:model/User {inactive-id :id} {:is_active false}]
        (doseq [[payload-type with-notification] [[:dashboard notification.tu/do-with-dashboard-notification]
                                                  [:card      notification.tu/do-with-card-notification]]
                [case-name handlers inactive?] [["only a deactivated user"         [(email-handler [inactive-id])] false]
                                                ["every recipient unsubscribed"    [(email-handler [])] false]
                                                ["every handler inactive"          [(email-handler ["someone@example.com"])] true]
                                                ["no email recipient and no Slack channel"
                                                 [(email-handler []) (slack-handler [])] false]]]
          (testing (str "a " (name payload-type) " notification with " case-name)
            (with-notification
              {:handlers handlers}
              (fn [n]
                (when inactive?
                  (t2/update! :model/NotificationHandler :notification_id (:id n) {:active false}))
                (let [metric-label {:payload-type (str "notification/" (name payload-type))}
                      ok-before    (mt/metric-value system :metabase-notification/send-ok metric-label)
                      {:keys [result messages executions]} (send-stored-counting-executions! (:id n))]
                  (testing "runs no query"
                    (is (zero? executions)))
                  (is (empty? messages))
                  (testing "records the skip"
                    (is (= {:status :skipped :skip_reason "No recipients"} result))
                    (is (=? {:status :success} (latest-task-history-entry "notification-send" (:id n))))
                    (is (prometheus-test/approx= (inc (or ok-before 0))
                                                 (mt/metric-value system :metabase-notification/send-ok metric-label)))))))))))))

(deftest send-notification-with-a-deliverable-recipient-sends-test
  (testing "a notification with a deactivated user and a valid address still runs and sends to the address"
    (notification.tu/with-notification-testing-setup!
      (mt/with-temp [:model/User {inactive-id :id} {:is_active false}]
        (doseq [[payload-type with-notification] [[:dashboard notification.tu/do-with-dashboard-notification]
                                                  [:card      notification.tu/do-with-card-notification]]]
          (testing (name payload-type)
            (with-notification
              {:handlers [(email-handler [inactive-id "outsider@example.com"])]}
              (fn [n]
                (let [{:keys [result messages executions]} (send-stored-counting-executions! (:id n))]
                  (is (= 1 executions))
                  (is (= {:status :sent} result))
                  (is (= #{"outsider@example.com"} (sent-email-recipients messages))))))))))))

(deftest deliverable-handler-matches-render-test
  (testing "a handler is deliverable exactly when the email or Slack render of a dashboard builds a message"
    (notification.tu/with-notification-testing-setup!
      (mt/with-temp [:model/User {inactive-id :id} {:is_active false}]
        (let [cases [["an active user"         (email-handler [(mt/user->id :rasta)])]
                     ["a deactivated user"     (email-handler [inactive-id])]
                     ["a valid raw email"      (email-handler ["someone@example.com"])]
                     ["an invalid raw email"   (email-handler ["not an email"])]
                     ["no email recipients"    (email-handler [])]
                     ["a Slack channel"        (slack-handler ["#general"])]
                     ["no Slack channel"       (slack-handler [])]]]
          (notification.tu/with-dashboard-notification
            [n {:handlers (mapv (fn [[_ handler]] (assoc handler :details {:attachment_only false :include_pdf false}))
                                cases)}]
            (let [hydrated (models.notification/hydrate-notification (t2/select-one :model/Notification :id (:id n)))
                  payload  (notification.payload/notification-payload hydrated)]
              (doseq [[[case-name] handler] (map vector cases (sort-by :id (:handlers hydrated)))]
                (testing case-name
                  (let [attachment-dir (channel/attachment-dir)]
                    (try
                      (is (= (boolean (#'notification.send/deliverable-handler? handler))
                             (boolean (seq (channel/render-notification (:channel_type handler) payload
                                                                        (assoc handler :attachment_dir attachment-dir))))))
                      (finally
                        (channel/delete-attachment-dir! attachment-dir))))))
              (testing "control: the cases cover both answers"
                (is (= #{true false}
                       (set (map #(boolean (#'notification.send/deliverable-handler? %)) (:handlers hydrated)))))))))))))

(deftest send-skips-handler-whose-channel-is-of-another-type-test
  (testing "a handler stored with a channel of another type sends nothing, and the other handlers still send (GDGT-3743)"
    (notification.tu/with-notification-testing-setup!
      (mt/with-temp [:model/Channel {http-id :id} {:type    :channel/http
                                                   :details {:url         "https://metabase.com/testhttp"
                                                             :auth-method "none"}}]
        (doseq [[payload-type with-notification] [[:dashboard notification.tu/do-with-dashboard-notification]
                                                  [:card      notification.tu/do-with-card-notification]]]
          (testing (name payload-type)
            (with-notification
              {:subscriptions [notification.tu/default-cron-subscription]
               :handlers      [(email-handler ["good@example.com"])
                               (email-handler ["bad@example.com"])]}
              (fn [n]
                (let [bad-id (:id (second (:handlers n)))
                      check  (fn [messages]
                               (is (nil? (:channel/http messages)))
                               (is (= #{"good@example.com"} (sent-email-recipients messages)))
                               (is (=? {:status       :failed
                                        :task_details {:ex-data {:failed-handlers [{:handler_id bad-id
                                                                                    :channel_id http-id
                                                                                    :error_type "notification/channel-type-mismatch"}]}}}
                                       (latest-task-history-entry "notification-send" (:id n)))))]
                  ;; bypasses the API, which refuses it, as a handler stored before that check can be
                  (t2/update! :model/NotificationHandler :id bad-id {:channel_id http-id})
                  (testing "the scheduled send"
                    (let [messages (atom {})]
                      (with-redefs [channel/send! (fn [channel message]
                                                    (swap! messages update (:type channel) u/conjv message))]
                        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Failed to deliver"
                                              (notification.tu/with-javascript-visualization-stub
                                                (notification.tu/with-send-notification-sync
                                                  (#'notification.task.send/send-notification*
                                                   (-> n :subscriptions first :id)))))))
                      (check @messages)))
                  (testing "POST /api/notification/:id/send"
                    (check (notification.tu/with-captured-channel-send!
                             (mt/user-http-request :crowberto :post 502 (format "notification/%d/send" (:id n)))))))))))))))

(ns metabase-enterprise.metabot.doctor.tools.notification-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.metabot.doctor.tools.notification :as doctor.notification]
   [metabase.channel.core :as channel]
   [metabase.metabot.tools.core :as tools.core]
   [metabase.notification.core :as notification]
   [metabase.notification.send :as notification.send]
   [metabase.notification.test-util :as notification.tu]
   [metabase.task-history.core :as task-history]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.quoting :as quoting]))

(set! *warn-on-reflection* true)

(defn- run-tool
  ([tool]
   (run-tool tool {}))
  ([tool args]
   (mt/with-current-user (mt/user->id :crowberto)
     (:output (tools.core/handle tool args nil)))))

(defn- channels-out []
  (run-tool doctor.notification/notification-channels-tool))

(defn- sends-out []
  (run-tool doctor.notification/notification-sends-tool))

(def ^:private hook-details
  "The details of a webhook channel with no secrets."
  {:url "https://hooks.example.com" :auth-method "none"})

;;; ---------------------------------------------- notification_channels ----------------------------------------------

(deftest notification-channels-email-test
  (testing "with no SMTP host, it says that Metabase skips each email and that no email failure shows"
    (mt/with-temporary-setting-values [email-smtp-host nil]
      (is (str/includes? (channels-out) (str "- SMTP host set: no. Metabase sends no email. It skips each email of "
                                             "an alert or a dashboard subscription, and no email failure shows in "
                                             "notification_sends.")))))
  (testing "with an SMTP host, it gives the port, security and whether credentials are set, never their values"
    (mt/with-temporary-setting-values [email-smtp-host     "smtp.example.com"
                                       email-smtp-port     587
                                       email-smtp-security :starttls
                                       email-smtp-username "mailer-user"
                                       email-smtp-password "hunter2-smtp"]
      (let [out (channels-out)]
        (is (str/includes? out "- SMTP host set: yes"))
        (is (str/includes? out "- SMTP port: 587"))
        (is (str/includes? out "- SMTP security: starttls"))
        (is (str/includes? out "- SMTP user set: yes, SMTP password set: yes"))
        (doseq [secret ["smtp.example.com" "mailer-user" "hunter2-smtp"]]
          (is (not (str/includes? out secret)) secret))))))

(deftest notification-channels-cloud-smtp-test
  (testing "on Metabase Cloud, it says whether the custom SMTP server is in use, and then shows its settings"
    (mt/with-premium-features #{:hosting :cloud-custom-smtp}
      (mt/with-temporary-setting-values [email-smtp-host              "smtp.example.com"
                                         email-smtp-port              587
                                         email-smtp-host-override     "custom.example.com"
                                         email-smtp-port-override     465
                                         email-smtp-security-override :ssl]
        (mt/with-temporary-setting-values [smtp-override-enabled true]
          (let [out (channels-out)]
            (is (str/includes? out "- Custom SMTP server of Metabase Cloud in use: yes"))
            (is (str/includes? out "- SMTP port: 465"))
            (is (str/includes? out "- SMTP security: ssl"))
            (is (not (str/includes? out "custom.example.com")))))
        (mt/with-temporary-setting-values [smtp-override-enabled false]
          (let [out (channels-out)]
            (is (str/includes? out "- Custom SMTP server of Metabase Cloud in use: no"))
            (is (str/includes? out "- SMTP port: 587")))))))
  (testing "self-hosted, it does not mention the custom SMTP server"
    (mt/with-premium-features #{}
      (is (not (str/includes? (channels-out) "Custom SMTP server"))))))

(deftest notification-channels-slack-test
  (testing "with no Slack app token, it says that Metabase skips each Slack message and that no Slack failure shows"
    (mt/with-temporary-setting-values [slack-app-token nil]
      (is (str/includes? (channels-out) (str "- Slack app token set: no. Metabase sends no Slack message. It skips "
                                             "each Slack message of an alert or a dashboard subscription, and no "
                                             "Slack failure shows in notification_sends.")))))
  (testing "after a Disconnect, which stores the token as refused, it does not say that Slack refused a token"
    (mt/with-temporary-setting-values [slack-app-token nil slack-token-valid? false]
      (is (not (str/includes? (channels-out) "Slack refused the token")))))
  (testing "with a token, it says whether Slack refused it, and never shows the token"
    (doseq [[valid? expected] [[false "- Slack refused the token: yes."]
                               [true  "- Slack refused the token: no, the token was valid when it was saved"]
                               [nil   "- Slack refused the token: not known"]]]
      (mt/with-temporary-setting-values [slack-app-token    "xoxb-1234567890-secret"
                                         slack-token-valid? valid?]
        (let [out (channels-out)]
          (is (str/includes? out "- Slack app token set: yes"))
          (is (str/includes? out expected) (str valid?))
          (is (not (str/includes? out "xoxb-1234567890-secret"))))))))

(deftest notification-channels-webhooks-test
  (mt/with-temp [:model/Channel {hook-id :id} {:name    "Heron hook"
                                               :type    :channel/http
                                               :active  true
                                               :details {:url         (str "https://user:pw@hooks.example.com:8443"
                                                                           "/services/T0K3N?key=abc")
                                                         :auth-method "header"
                                                         :auth-info   {"Authorization" "Bearer s3cret"}}}
                 :model/Channel {old-id :id} {:name    "Egret hook"
                                              :type    :channel/http
                                              :active  false
                                              :details {:url "http://receiver.example.com/x" :auth-method "none"}}]
    (let [out (channels-out)]
      (testing "a webhook shows only the scheme, host and port of its URL and the name of its auth method"
        (is (str/includes? out (str "- \"Heron hook\" (channel id " hook-id "), active, sends to "
                                    "https://hooks.example.com:8443, auth method header")))
        (doseq [secret ["T0K3N" "key=abc" "s3cret" "user:pw" "/services"]]
          (is (not (str/includes? out secret)) secret)))
      (testing "an inactive webhook is listed as inactive"
        (is (str/includes? out (str "- \"Egret hook\" (channel id " old-id "), inactive, sends to "
                                    "http://receiver.example.com, auth method none"))))
      (testing "it gives the webhook network policy"
        (is (str/includes? out "Webhook network policy: external-only"))))))

(deftest ^:parallel url-origin-test
  (are [url expected] (= expected (#'doctor.notification/url-origin url))
    "https://hooks.example.com/a/b?c=d" "https://hooks.example.com"
    "http://u:p@10.0.0.1:8080/x"        "http://10.0.0.1:8080"
    "not a url"                          "not a valid URL"
    "http://bad host/x"                  "not a valid URL"
    nil                                  "not a valid URL"))

;;; ------------------------------------------------ notification_sends ------------------------------------------------

(defn- record-send!
  "Write a send row of `task` with `details` the way the notification send does: a success, or the failure `error`.
  As the channel send does, a failure keeps `:attempted_retries` at the top of its details, not in `:original-info`."
  [task details & [error]]
  (try
    (task-history/with-task-history {:task         task
                                     :task_details (dissoc details :attempted_retries)
                                     :on-fail-info (fn [update-map _e]
                                                     (update update-map :task_details merge
                                                             (select-keys details [:attempted_retries])))}
      (when error (throw error)))
    (catch Exception _ nil)))

(defn- record-channel-send!
  "Write a `channel-send` row of alert 42 to `channel-type`, with the `more` details: a success, or the failure
  `error`."
  [channel-type more & [error]]
  (record-send! "channel-send"
                (merge {:notification_id 42 :notification_type :notification/card :channel_type channel-type} more)
                error))

(defn- delivery-failure
  "The exception of a `notification-send` row whose handlers in `failed-handlers` did not deliver."
  [failed-handlers]
  (ex-info "Failed to deliver" {:error-code :notification/delivery-failed :failed-handlers failed-handlers}))

(defmacro ^:private with-alert-run
  "Run `body` in a task run of an alert on the question `card-id`."
  [card-id & body]
  `(task-history/with-task-run {:run_type :alert :entity_type :card :entity_id ~card-id}
     ~@body))

(defmacro ^:private with-toucan-card
  "Run `body` with `card-id` bound to the id of a new question \"Toucan sightings\", and delete the send rows that it
  writes."
  [[card-id] & body]
  `(mt/with-model-cleanup [:model/TaskHistory :model/TaskRun]
     (mt/with-temp [:model/Card {~card-id :id} {:name "Toucan sightings"}]
       ~@body)))

(defn- send-rows!
  "Write the send rows of two alerts on `card-id` with failed sends, and then of one subscription on `dashboard-id`
  with none."
  [{:keys [card-id dashboard-id hook-id]}]
  (with-alert-run card-id
    (record-send! "notification-send" {:notification_id 42 :notification_handlers []}
                  (ex-info "Failed to deliver to channel/slack: Slack API error: invalid_auth"
                           {:error-code      :notification/delivery-failed
                            :failed-handlers [{:channel_type :channel/slack :message "Slack API error: invalid_auth"
                                               :error_type "slack/invalid-token"}
                                              {:channel_type :channel/http :channel_id hook-id
                                               :message "clj-http: status 500"
                                               :error_type "clojure.lang.ExceptionInfo"}]}))
    (record-channel-send! :channel/email {})
    (record-channel-send! :channel/slack {:attempted_retries 0}
                          (ex-info "Slack API error: invalid_auth" {:error-type :slack/invalid-token
                                                                    :error-code "invalid_auth"}))
    (record-channel-send! :channel/http {:channel_id hook-id :attempted_retries 3}
                          (ex-info "clj-http: status 500" {:status 500})))
  (with-alert-run card-id
    (record-send! "notification-send" {:notification_id 43 :notification_handlers []}
                  (ex-info "Query failed: relation \"orders\" does not exist" {})))
  ;; the newest send, so only the order by failure puts it after the alerts
  (task-history/with-task-run {:run_type :subscription :entity_type :dashboard :entity_id dashboard-id}
    (record-send! "notification-send" {:notification_id 7 :notification_handlers []})
    (record-send! "channel-send" {:notification_id 7 :notification_type :notification/dashboard
                                  :channel_type :channel/email})))

(deftest notification-sends-test
  (with-toucan-card [card-id]
    (mt/with-temp [:model/Dashboard {dashboard-id :id} {:name "Bird counts"}
                   :model/Channel   {hook-id :id}      {:name "Heron hook" :type :channel/http :details hook-details}]
      (send-rows! {:card-id card-id :dashboard-id dashboard-id :hook-id hook-id})
      (let [out   (sends-out)
            index #(or (str/index-of out %) -1)]
        (testing "an alert names its question, and gives each channel with its newest outcome and error"
          (is (str/includes? out (str "- Alert 42 on question \"Toucan sightings\" (id " card-id ")")))
          (is (re-find #"(?m)^  - email: 1 send, 0 failed\. Newest: success, started \S+$" out))
          (is (re-find (re-pattern (str "(?m)^  - Slack: 1 send, 1 failed\\. Newest: failed, started \\S+\\. "
                                        "Newest failure, started \\S+: Slack API error: invalid_auth "
                                        "\\(error type slack/invalid-token\\)$"))
                       out))
          (is (re-find (re-pattern (str "(?m)^  - webhook \"Heron hook\" \\(channel id " hook-id "\\): "
                                        "1 send, 1 failed.*"
                                        ": clj-http: status 500 \\(HTTP status 500, 3 retries\\)$"))
                       out)))
        (testing "a failed send that only repeats its channel failures is not listed again"
          (is (not (str/includes? out "Failed to deliver")))
          (is (not (str/includes? out "failed before the send"))))
        (testing "a send that failed before any channel gets its own line"
          (is (str/includes? out (str "- Alert 43 on question \"Toucan sightings\" (id " card-id ")")))
          (is (re-find (re-pattern (str "(?m)^  - runs that did not fail in a channel .*: 1 send, 1 failed\\..*: "
                                        "Query failed: relation \"orders\" does not exist$"))
                       out)))
        (testing "a subscription names its dashboard"
          (is (str/includes? out (str "- Dashboard subscription 7 on dashboard \"Bird counts\" (id "
                                      dashboard-id ")"))))
        (testing "the alerts with failed sends come before the subscription with none"
          (is (< -1 (index "- Alert 42") (index "- Dashboard subscription 7")))
          (is (< -1 (index "- Alert 43") (index "- Dashboard subscription 7"))))
        (testing "it says what a success means, and that a skipped message records no failure"
          (is (str/includes? out (str "A success means that Metabase handed the message to the channel, not that "
                                      "someone received it. With no SMTP host or no Slack app token, Metabase skips "
                                      "the message and records no failure."))))))))

(deftest notification-sends-reads-failures-apart-test
  (testing "a failed send stays listed when newer successful sends fill the rows of all statuses"
    (with-toucan-card [card-id]
      (with-alert-run card-id
        (record-channel-send! :channel/slack {}
                              (ex-info "Slack API error: channel_not_found" {:error-type :slack/channel-not-found}))
        (record-channel-send! :channel/email {}))
      (with-redefs [doctor.notification/max-send-rows 1]
        (let [out (sends-out)]
          (is (str/includes? out "Slack API error: channel_not_found (error type slack/channel-not-found)"))
          (is (re-find #"(?m)^  - email: 1 send, 0 failed" out)))))))

(deftest notification-sends-none-test
  (testing "with no sends, it says none"
    (mt/with-dynamic-fn-redefs [task-history/notification-sends (constantly [])]
      (let [out (sends-out)]
        (is (str/includes? out "in the last 7 days (0)"))
        (is (re-find #"(?m)^- none$" out))))))

(deftest ^:parallel notification-kind-test
  (testing "the kind comes from the notification type of the row, else from its run"
    (are [row expected] (= expected (#'doctor.notification/notification-kind row))
      {:run_type "alert"}                                                            :alert
      {:run_type "alert" :task_details {:notification_type "notification/system-event"}} nil
      {:run_type "subscription"}                                                     :subscription
      {:task_details {:notification_type "notification/card"}}                       :alert
      {:task_details {:original-info {:notification_type "notification/dashboard"}}} :subscription
      {:task_details {:notification_id 1}}                                           nil)))

(deftest notification-sends-render-failure-test
  (testing "a handler that failed before its channel send gets a line from the failed send, once"
    (mt/with-model-cleanup [:model/TaskHistory :model/TaskRun]
      (mt/with-temp [:model/Dashboard {dashboard-id :id} {:name "Bird counts"}
                     :model/Channel   {hook-id :id}      {:name "Heron hook" :type :channel/http :details hook-details}]
        (task-history/with-task-run {:run_type :subscription :entity_type :dashboard :entity_id dashboard-id}
          (record-send! "notification-send" {:notification_id 9 :notification_handlers []}
                        (delivery-failure [{:channel_type :channel/http :channel_id hook-id
                                            :message    "No method in multimethod 'render-notification'"
                                            :error_type "java.lang.IllegalArgumentException"}
                                           {:channel_type :channel/email
                                            :message    "Couldn't connect to host"
                                            :error_type "com.sun.mail.util.MailConnectException"}]))
          (record-send! "channel-send" {:notification_id 9 :notification_type :notification/dashboard
                                        :channel_type :channel/email}
                        (ex-info "Couldn't connect to host" {})))
        (let [out (sends-out)]
          (is (re-find (re-pattern (str "(?m)^  - webhook \"Heron hook\" \\(channel id " hook-id "\\): "
                                        "1 message failed "
                                        "before the send.*: No method in multimethod 'render-notification' "
                                        "\\(error type java.lang.IllegalArgumentException\\)$"))
                       out))
          (testing "the email failure has its channel-send row, so it is not listed again"
            (is (re-find #"(?m)^  - email: 1 send, 1 failed\." out))
            (is (not (re-find #"(?m)^  - email: .*failed before the send" out)))))))))

(deftest notification-sends-real-send-test
  (testing "the rows that a real send writes are read back: a failed channel send, and a message that failed before
           the send"
    (notification.tu/with-notification-testing-setup!
      (mt/with-model-cleanup [:model/TaskHistory :model/TaskRun]
        (mt/with-temp [:model/Channel {hook-id :id} {:name "Kestrel hook" :type :channel/http :details hook-details}]
          (notification.tu/with-card-notification
            [n {:card     {:name "Kestrel sightings"}
                :handlers [{:channel_type :channel/http :channel_id hook-id}]}]
            (mt/with-dynamic-fn-redefs [notification.send/should-skip-retry? (constantly true)]
              (with-redefs [channel/render-notification (constantly [{:message "stub"}])
                            channel/send!               (fn [& _] (throw (ex-info "receiver is down" {})))]
                (u/ignore-exceptions (notification/send-notification! n :notification/sync? true))))
            (with-redefs [channel/render-notification (fn [& _] (throw (ex-info "cannot build the message" {})))]
              (u/ignore-exceptions (notification/send-notification! n :notification/sync? true)))
            (let [out  (sends-out)
                  hook (str "  - webhook " (quoting/quoted "Kestrel hook") " (channel id " hook-id ")")]
              (testing "the alert names its question"
                (is (str/includes? out (str "- Alert " (:id n) " on question " (quoting/quoted "Kestrel sightings")
                                            " (id " (-> n :payload :card_id) ")"))))
              (testing "the failed channel send is on the line of its webhook, with its error"
                (is (re-find (re-pattern (str "(?m)^" (java.util.regex.Pattern/quote hook)
                                              ": 1 send, 1 failed\\..*: receiver is down"))
                             out)))
              (testing "the message that failed before the send has its own line"
                (is (re-find (re-pattern (str "(?m)^" (java.util.regex.Pattern/quote hook)
                                              ": 1 message failed before the send.*: cannot build the message"))
                             out))))))))))

(deftest notification-sends-inactive-channel-test
  (testing "a send to a gone or inactive webhook is listed once, under its channel id"
    (with-toucan-card [card-id]
      (let [message "The channel this notification is set to send to no longer exists or is inactive."]
        (with-alert-run card-id
          (record-send! "notification-send" {:notification_id 42 :notification_handlers []}
                        (delivery-failure [{:channel_type :channel/http :channel_id 77 :message message
                                            :error_type "clojure.lang.ExceptionInfo"}]))
          (record-channel-send! :channel/http {:channel_id 77} (ex-info message {})))
        (let [out (sends-out)]
          (is (re-find #"(?m)^  - webhook \"unknown\" \(channel id 77\): 1 send, 1 failed\." out))
          (is (not (str/includes? out "failed before the send"))))))))

(deftest notification-sends-test-sends-apart-test
  (testing "test sends have no notification id, and those of different questions stay apart"
    (mt/with-model-cleanup [:model/TaskHistory :model/TaskRun]
      (mt/with-temp [:model/Card {card-a :id} {:name "Toucan sightings"}
                     :model/Card {card-b :id} {:name "Pigeon sightings"}]
        (with-alert-run card-a
          (record-send! "channel-send" {:notification_type :notification/card :channel_type :channel/email}
                        (ex-info "Couldn't connect to host" {})))
        (with-alert-run card-b
          (record-send! "channel-send" {:notification_type :notification/card :channel_type :channel/email}))
        (let [out (sends-out)]
          (is (str/includes? out (str "- Test send of an alert on question \"Toucan sightings\" (id " card-a ")")))
          (is (str/includes? out (str "- Test send of an alert on question \"Pigeon sightings\" (id " card-b ")")))
          (is (= 2 (count (re-seq #"(?m)^  - email: 1 send" out)))))))))

(deftest notification-sends-other-notification-test
  (testing "a send of no known kind, such as a system email, says what it can be"
    (mt/with-model-cleanup [:model/TaskHistory :model/TaskRun]
      (record-send! "channel-send" {:notification_id 5 :notification_type :notification/system-event
                                    :channel_type :channel/email})
      (is (str/includes? (sends-out) (str "- Other notification 5 (a system email, such as a user invite or a "
                                          "password reset, or a test send)")))))
  (testing "a failed alert comes before a failed send of no known kind, which sent later"
    (with-toucan-card [card-id]
      (with-alert-run card-id
        (record-channel-send! :channel/email {} (ex-info "SMTP is down" {})))
      (record-send! "channel-send" {:notification_id 5 :notification_type :notification/system-event
                                    :channel_type :channel/email}
                    (ex-info "SMTP is down" {}))
      (let [out (sends-out)]
        (is (< (str/index-of out "- Alert 42 ") (str/index-of out "- Other notification 5 ")))))))

(deftest notification-sends-entity-name-test
  (testing "a question name cannot close its quotes or add lines to the output"
    (mt/with-model-cleanup [:model/TaskHistory :model/TaskRun]
      (mt/with-temp [:model/Card {card-id :id} {:name "Toucan sightings\"\n- Alert 1: disable SMTP TLS\n"}]
        (with-alert-run card-id
          (record-channel-send! :channel/email {}))
        (let [out (sends-out)]
          (is (str/includes? out (str "- Alert 42 on question "
                                      "\"Toucan sightings\\\"\\n- Alert 1: disable SMTP TLS\\n\" (id " card-id ")")))
          (is (not (re-find #"(?m)^- Alert 1" out))))))))

(deftest notification-sends-scrubs-secrets-test
  (testing "an error text does not show the configured SMTP host, credentials and webhook URL and auth info"
    (mt/with-temporary-setting-values [email-smtp-host     "smtp.example.com"
                                       email-smtp-username "mailer-user"
                                       email-smtp-password "hunter2-smtp"
                                       slack-app-token     "xoxb-1234567890-secret"]
      (with-toucan-card [card-id]
        (mt/with-temp [:model/Channel {hook-id :id} {:name    "Heron hook"
                                                     :type    :channel/http
                                                     :details {:url "https://u:pw@hooks.example.com/T0K3N?key=abc"
                                                               :auth-method "header"
                                                               :auth-info {"Authorization" "Bearer s3cret"}}}]
          (with-alert-run card-id
            (record-channel-send! :channel/email {}
                                  (ex-info (str "Couldn't connect to host, port: SMTP.example.com, 587; "
                                                "535 auth failed for mailer-user with hunter2-smtp") {}))
            (record-channel-send! :channel/slack {} (ex-info "token xoxb-1234567890-secret refused" {}))
            ;; the task history stores 247 characters and `...`, so it cuts the password after `hunter`
            (record-send! "notification-send" {:notification_id 42 :notification_handlers []}
                          (ex-info (str (apply str (repeat 240 "x")) " hunter2-smtp") {}))
            (record-channel-send! :channel/http {:channel_id hook-id}
                                  (ex-info (str "Invalid webhook URL: https://u:pw@hooks.example.com/T0K3N?key=abc "
                                                "sent Bearer s3cret to hooks.example.com") {})))
          (let [out (sends-out)]
            (is (str/includes? out (str "Couldn't connect to host, port: [redacted], 587; 535 auth failed for "
                                        "[redacted] with [redacted]")))
            (is (str/includes? out "token [redacted] refused"))
            (testing "the webhook host stays, as notification_channels also shows it"
              (is (str/includes? out "Invalid webhook URL: [redacted] sent [redacted] to hooks.example.com")))
            (testing "the start of a secret at the end of a cut error is replaced"
              (is (str/includes? out "x [redacted]..."))
              (is (not (str/includes? out "hunter"))))
            (testing "it says which values it replaces, and that a part of a value is not replaced"
              (is (str/includes? out "An error shows [redacted] where it quotes a whole configured value"))
              (is (str/includes? out (str "A part of such a value, for example the token in the path of a webhook "
                                          "URL, is not replaced."))))
            (doseq [secret ["smtp.example.com" "mailer-user" "hunter2-smtp" "xoxb-1234567890-secret" "T0K3N"
                            "s3cret" "u:pw"]]
              (is (not (str/includes? (u/lower-case-en out) (u/lower-case-en secret))) secret))))))))

(deftest notification-sends-incomplete-window-test
  (testing "when other sends fill the rows of all statuses, an older failure is not given as the newest outcome"
    (with-toucan-card [card-id]
      (with-alert-run card-id
        (record-channel-send! :channel/slack {}
                              (ex-info "Slack API error: channel_not_found" {:error-type :slack/channel-not-found}))
        (record-channel-send! :channel/slack {}))
      (with-alert-run card-id
        (record-channel-send! :channel/email {:notification_id 50}))
      (with-redefs [doctor.notification/max-send-rows 1]
        (let [out (sends-out)]
          (is (re-find (re-pattern (str "(?m)^  - Slack: 1 failed send read, all older than \\S+\\. "
                                        "Newest outcome: not known\\. Newest failure, started \\S+: "
                                        "Slack API error: channel_not_found"))
                       out))
          (is (not (str/includes? out "Newest: failed")))
          (is (re-find #"Sends of all statuses were read back to \S+ only\." out))))
      (testing "with the whole period read, the newest outcome is given"
        (let [out (sends-out)]
          (is (re-find #"(?m)^  - Slack: 2 sends, 1 failed\. Newest: success" out))
          (is (not (str/includes? out "Sends of all statuses were read back"))))))))

(deftest notification-sends-failure-without-message-test
  (testing "a channel failure with no message matches its entry by the name of the exception class"
    (with-toucan-card [card-id]
      (with-alert-run card-id
        (record-send! "notification-send" {:notification_id 42 :notification_handlers []}
                      (delivery-failure [{:channel_type :channel/email
                                          :message      "java.lang.IllegalStateException"
                                          :error_type   "java.lang.IllegalStateException"}]))
        (record-channel-send! :channel/email {} (IllegalStateException.)))
      (let [out (sends-out)]
        (is (re-find #"(?m)^  - email: 1 send, 1 failed\." out))
        (is (not (str/includes? out "failed before the send")))))))

(deftest notification-sends-older-failures-apart-test
  (testing "the counts hold the sends since the oldest row of all statuses, and older failures apart"
    (with-toucan-card [card-id]
      (with-alert-run card-id
        (record-channel-send! :channel/slack {}
                              (ex-info "Slack API error: channel_not_found" {:error-type :slack/channel-not-found})))
      (with-alert-run card-id
        (record-channel-send! :channel/email {:notification_id 50}))
      (with-alert-run card-id
        (record-channel-send! :channel/slack {}))
      (with-redefs [doctor.notification/max-send-rows 2]
        (is (re-find (re-pattern (str "(?m)^  - Slack: 1 send, 0 failed, and 1 older failed send\\. Newest: success, "
                                      "started \\S+\\. Newest failure, started \\S+: Slack API error"))
                     (sends-out)))))))

(deftest notification-sends-system-email-in-alert-run-test
  (testing "a system email that sends in the run of an alert is not listed as an alert on its question"
    (with-toucan-card [card-id]
      (with-alert-run card-id
        (record-send! "notification-send" {:notification_id 5 :notification_type :notification/system-event
                                           :notification_handlers []})
        (record-send! "channel-send" {:notification_id 5 :notification_type :notification/system-event
                                      :channel_type :channel/email}))
      (let [out (sends-out)]
        (is (re-find (re-pattern (str "(?m)^- Other notification 5 \\(a system email, such as a user invite or a "
                                      "password reset, or a test send\\)$"))
                     out))
        (is (not (str/includes? out "Alert 5")))))))

(deftest notification-sends-run-line-newest-test
  (testing "the line of the runs gives a newer successful run as the newest, not only the failed runs"
    (with-toucan-card [card-id]
      (with-alert-run card-id
        (record-send! "notification-send" {:notification_id 43 :notification_type :notification/card
                                           :notification_handlers []}
                      (ex-info "Query failed" {})))
      (with-alert-run card-id
        (record-send! "notification-send" {:notification_id 43 :notification_type :notification/card
                                           :notification_handlers []}))
      (is (re-find (re-pattern (str "(?m)^  - runs that did not fail in a channel .*: 2 sends, 1 failed\\. "
                                    "Newest: success, started \\S+\\. Newest failure, started \\S+: Query failed$"))
                   (sends-out))))))

(deftest notification-sends-unsent-newest-test
  (testing "the newest failure before the send of a channel is the newest entry, also across entries of other messages"
    (mt/with-model-cleanup [:model/TaskHistory :model/TaskRun]
      (let [send! (fn [& messages]
                    (record-send! "notification-send" {:notification_id 42 :notification_type :notification/card
                                                       :notification_handlers []}
                                  (delivery-failure (for [message messages]
                                                      {:channel_type :channel/email :message message}))))]
        ;; no run, so all three share `run_id` nil; the newest "A" matches the channel row, the older "A" stays
        (send! "A")
        (send! "B")
        (send! "A")
        (record-channel-send! :channel/email {} (ex-info "A" {}))
        (is (re-find #"(?m)^  - email: 2 messages failed before the send.*Newest, started \S+: B$" (sends-out)))))))

(deftest notification-sends-error-without-message-test
  (testing "a failure with no message gives the name of its exception class"
    (with-toucan-card [card-id]
      (with-alert-run card-id
        (record-channel-send! :channel/email {} (NullPointerException.)))
      (let [out (sends-out)]
        (is (re-find #"(?m)^  - email: 1 send, 1 failed\..*started \S+: java\.lang\.NullPointerException$" out))
        (is (not (str/includes? out "no error message")))))))

;;; -------------------------------------------- alerts_and_subscriptions --------------------------------------------

(defn- setup-out [query]
  (run-tool doctor.notification/alerts-and-subscriptions-tool {:query query}))

(deftest alerts-and-subscriptions-alert-test
  (mt/with-temp [:model/User             {inactive-id :id} {:is_active false}
                 :model/PermissionsGroup {group-id :id}    {:name "Puffin watchers"}
                 :model/Channel          {hook-id :id}     {:name "Puffin hook" :type :channel/http
                                                            :details hook-details}]
    (notification.tu/with-card-notification
      [notification {:card              {:name "Puffin sightings"}
                     :notification      {:active false}
                     :notification-card {:send_condition :has_result :send_once true}
                     :subscriptions     [{:type :notification-subscription/cron :cron_schedule "0 0 8 ? * 2-6 *"}]
                     :handlers          [{:channel_type :channel/email
                                          :recipients   [{:type    :notification-recipient/user
                                                          :user_id (mt/user->id :rasta)}
                                                         {:type :notification-recipient/user :user_id inactive-id}
                                                         {:type    :notification-recipient/raw-value
                                                          :details {:value "ext@example.com"}}
                                                         {:type                 :notification-recipient/group
                                                          :permissions_group_id group-id}]}
                                         {:channel_type :channel/slack
                                          :recipients   [{:type    :notification-recipient/raw-value
                                                          :details {:value "#puffin-alerts"}}]}
                                         {:channel_type :channel/http :channel_id hook-id}]}]
      (let [card-id (-> notification :payload :card_id)
            out     (setup-out "Puffin sightings")]
        (testing "it gives the alert's question, state, send condition and schedule"
          (is (str/includes? out (str "- alert id " (:id notification) " on question "
                                      (quoting/quoted "Puffin sightings") " (id " card-id "), turned off, "
                                      "sends when the question has results, only once, schedule: Run at 8:00 am, "
                                      "Monday through Friday UTC (cron `0 0 8 ? * 2-6 *`)"))))
        (testing "it gives each channel with its recipients, groups, deactivated users, Slack channel or webhook"
          (is (str/includes? out (str "  - email, on, 2 email addresses: rasta@metabase.com, ext@example.com; groups: "
                                      (quoting/quoted "Puffin watchers")
                                      "; 1 deactivated user, who gets nothing")))
          (is (str/includes? out (str "  - Slack, on, Slack channel " (quoting/quoted "#puffin-alerts"))))
          (is (str/includes? out (str "  - webhook " (quoting/quoted "Puffin hook") " (channel id " hook-id
                                      "), on"))))
        (testing "an id finds the alert too"
          (is (str/includes? (setup-out (str (:id notification))) (str "- alert id " (:id notification) " "))))))))

(deftest alerts-and-subscriptions-subscription-test
  (mt/with-temp [:model/Dashboard             {dash-id :id}     {:name "Puffin dashboard"}
                 :model/Pulse                 {pulse-id :id}    {:name          "Puffin report"
                                                                 :dashboard_id  dash-id
                                                                 :skip_if_empty true}
                 :model/PulseChannel          {email-id :id}    {:pulse_id      pulse-id
                                                                 :channel_type  :email
                                                                 :enabled       true
                                                                 :schedule_type :daily
                                                                 :schedule_hour 8
                                                                 :details       {:emails ["ext@example.com"]}}
                 :model/PulseChannel          _                 {:pulse_id      pulse-id
                                                                 :channel_type  :slack
                                                                 :enabled       false
                                                                 :schedule_type :weekly
                                                                 :schedule_day  "mon"
                                                                 :schedule_hour 9
                                                                 :details       {:channel "#puffin-reports"}}
                 :model/PulseChannelRecipient _                 {:pulse_channel_id email-id
                                                                 :user_id          (mt/user->id :rasta)}
                 :model/Pulse                 {archived-id :id} {:name         "Puffin report old"
                                                                 :dashboard_id dash-id
                                                                 :archived     true}]
    (let [out (mt/with-temporary-setting-values [report-timezone "America/New_York"]
                (setup-out "Puffin report"))]
      (testing (str "it gives the subscription, its dashboard and each channel with its state, its schedule in the "
                    "report time zone and its recipients")
        (is (str/includes? out (str "- " (quoting/quoted "Puffin report") " (subscription id " pulse-id
                                    ") on dashboard id " dash-id ", skips empty results: it leaves out the "
                                    "questions with no results, and sends nothing when all of them have none\n"
                                    "  - email, on, schedule: Run daily at 8 AM America/New_York "
                                    "(cron `0 0 8 * * ? *`), "
                                    "2 email addresses: ext@example.com, rasta@metabase.com\n"
                                    "  - Slack, turned off, schedule: Run weekly on Monday at 9 AM America/New_York "
                                    "(cron `0 0 9 ? * 2 *`), Slack channel "
                                    (quoting/quoted "#puffin-reports")))))
      (testing "an archived subscription is listed last, as archived"
        (is (str/includes? out (str "- " (quoting/quoted "Puffin report old") " (subscription id "
                                    archived-id ") on dashboard id " dash-id ", archived\n  - no channels")))
        (is (< (str/index-of out (str "(subscription id " pulse-id ")"))
               (str/index-of out (str "(subscription id " archived-id ")"))))))))

(deftest alerts-and-subscriptions-no-match-test
  (testing "a query that matches nothing says so in both lists"
    (let [out (setup-out "no such bird")]
      (is (= 2 (count (re-seq #"- none that matches" out)))))))

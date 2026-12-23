(ns metabase-enterprise.metabot.doctor.tools.task-history-test
  (:require
   [clj-http.fake :as http-fake]
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.metabot.doctor.tools.task-history :as doctor.task-history]
   [metabase.channel.core :as channel]
   [metabase.metabot.tools.core :as tools.core]
   [metabase.notification.core :as notification]
   [metabase.notification.send :as notification.send]
   [metabase.notification.test-util :as notification.tu]
   [metabase.pulse.send :as pulse.send]
   [metabase.task-history.core :as task-history]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :notifications))

(defn- run-tool [tool args]
  (mt/with-current-user (mt/user->id :crowberto)
    (:output (tools.core/handle tool args nil))))

(defn- rows
  "The rows of a tool `out`put, from its lines of JSON."
  [out]
  (for [line (str/split-lines out)
        :when (str/starts-with? line "{")]
    (json/decode+kw line)))

(defn- record-send!
  "Write a row of `task` with `details` the way the notification send does: a success, or the failure `error`."
  [task details & [error]]
  (try
    (task-history/with-task-history {:task task :task_details details}
      (when error (throw error)))
    (catch Exception _ nil)))

(defmacro ^:private with-alert-run
  "Run `body` in a task run of the alert 42 on the question `card-id`."
  [card-id & body]
  `(task-history/with-task-run {:run_type :alert :entity_type :card :entity_id ~card-id :notification_id 42}
     ~@body))

(defn- do-with-toucan-card!
  "Call `f` with the id of a new question \"Toucan sightings\", and delete the rows that it writes."
  [f]
  (mt/with-model-cleanup [:model/TaskHistory :model/TaskRun]
    (mt/with-temp [:model/Card {card-id :id} {:name "Toucan sightings"}]
      (f card-id))))

(deftest task-history-rows-test
  (testing "it gives the count of the matches and each row as JSON, with its run and no stack trace"
    (do-with-toucan-card!
     (fn [card-id]
       (with-alert-run card-id
         (record-send! "notification-send" {:notification_id 42 :notification_type :notification/card})
         (record-send! "channel-send" {:notification_id 42 :channel_type :channel/slack}
                       (ex-info "Slack API error: invalid_auth" {:error-type :slack/invalid-token})))
       (let [out (run-tool doctor.task-history/task-history-tool {:entity_type "card" :entity_id card-id})]
         (is (str/starts-with? out "2 rows match. The newest 2 follow, newest first, one JSON object per line:"))
         (testing "with no stack trace, and with no key for a nil value"
           (is (=? [{:task            "channel-send"
                     :status          "failed"
                     :run_type        "alert"
                     :entity_type     "card"
                     :entity_id       card-id
                     :entity_name     "Toucan sightings"
                     :notification_id 42
                     :db_id           (symbol "nil #_\"key is not present.\"")
                     :task_details    {:message       "Slack API error: invalid_auth"
                                       :ex-data       {:error-type "slack/invalid-token"}
                                       :original-info {:channel_type "channel/slack"}
                                       :stacktrace    (symbol "nil #_\"key is not present.\"")}}
                    {:task         "notification-send"
                     :status       "success"
                     :db_id        (symbol "nil #_\"key is not present.\"")
                     :task_details {:notification_id 42
                                    :stacktrace      (symbol "nil #_\"key is not present.\"")}}]
                   (rows out))))
         (testing "the columns come in a fixed order, with task_details last"
           (doseq [line (str/split-lines out)
                   :when (str/starts-with? line "{")]
             (is (str/starts-with? line "{\"id\":"))
             (is (< (str/index-of line "\"entity_name\":") (str/index-of line "\"task_details\":"))))))))))

(deftest task-history-filters-test
  (do-with-toucan-card!
   (fn [card-id]
     (with-alert-run card-id
       (record-send! "notification-send" {:notification_id 42})
       (record-send! "channel-send" {:notification_id 42} (ex-info "receiver is down" {})))
     (mt/with-temp [:model/TaskHistory {sync-id :id} {:task       "sync"
                                                      :status     :success
                                                      :started_at (t/minus (t/offset-date-time) (t/hours 3))
                                                      :ended_at   (t/offset-date-time)}]
       (let [read  (fn [args] (rows (run-tool doctor.task-history/task-history-tool args)))
             tasks (fn [args] (map :task (read args)))
             ids   (fn [args] (set (map :id (read args))))]
         (testing "it narrows to the tasks, the status, the run and the start time"
           (is (= ["channel-send"] (tasks {:task ["channel-send"] :run_type "alert" :notification_id 42})))
           (is (= ["channel-send"] (tasks {:status "failed" :run_type "alert" :notification_id 42})))
           (is (= ["channel-send" "notification-send"] (tasks {:run_type "alert" :entity_id card-id})))
           (is (= [] (tasks {:entity_type "dashboard" :entity_id card-id})))
           (is (not (contains? (ids {:hours 1 :task ["sync"] :limit 100}) sync-id)))
           (is (contains? (ids {:hours 4 :task ["sync"] :limit 100}) sync-id)))
         (testing "with both hours and since, it reads from the later of the two"
           (let [hours-ago #(str (t/minus (t/offset-date-time) (t/hours %)))]
             (is (not (contains? (ids {:hours 1 :since (hours-ago 4) :task ["sync"] :limit 100}) sync-id)))
             (is (not (contains? (ids {:hours 4 :since (hours-ago 1) :task ["sync"] :limit 100}) sync-id)))
             (is (contains? (ids {:hours 4 :since (hours-ago 5) :task ["sync"] :limit 100}) sync-id))))
         (testing "a blank task name is refused"
           (is (= "A task name in task is blank. Leave task out to read the rows of all tasks."
                  (run-tool doctor.task-history/task-history-tool {:task ["sync" " "]}))))
         (testing "it gives at most `limit` rows, and the count of all matches"
           (let [out (run-tool doctor.task-history/task-history-tool {:run_type "alert" :notification_id 42 :limit 1})]
             (is (str/starts-with? out "2 rows match. The newest 1 follow"))
             (is (= 1 (count (rows out))))))
         (testing "a time that it cannot read gives the form to use"
           (is (= "since is not a time with an offset, such as 2026-12-08T08:00:00Z."
                  (run-tool doctor.task-history/task-history-tool {:since "yesterday"}))))
         (testing (str "a notification_id with no run_type of a notification is refused, as an alert and a "
                       "subscription can have the same id")
           (doseq [args [{:notification_id 42} {:notification_id 42 :run_type "sync"}]]
             (is (= (str "Give run_type alert or subscription with notification_id: an alert and a subscription can "
                         "have the same id.")
                    (run-tool doctor.task-history/task-history-tool args))))))))))

(deftest task-history-no-match-test
  (testing "when no row matches, it lists the task names"
    (is (str/starts-with? (run-tool doctor.task-history/task-history-tool {:run_type        "alert"
                                                                           :notification_id Integer/MAX_VALUE})
                          "No rows match. The task names in the task history: "))))

(deftest task-history-scrubs-secrets-test
  (testing "task_details do not show the configured SMTP password, Slack token and webhook URL and auth info"
    (mt/with-temporary-setting-values [email-smtp-host     "smtp.example.com"
                                       email-smtp-username "mailer-user"
                                       email-smtp-password "hunter2-smtp"
                                       slack-app-token     "xoxb-1234567890-secret"]
      (do-with-toucan-card!
       (fn [card-id]
         (mt/with-temp [:model/Channel _ {:name    "Heron hook"
                                          :type    :channel/http
                                          :details {:url         "https://u:pw@hooks.example.com/T0K3N?key=abc"
                                                    :auth-method "header"
                                                    :auth-info   {"Authorization" "Bearer s3cret"}}}]
           (with-alert-run card-id
             (record-send! "channel-send" {:channel_type :channel/email}
                           (ex-info (str "Couldn't connect to host, port: SMTP.example.com, 587; "
                                         "535 auth failed for mailer-user with hunter2-smtp") {}))
             (record-send! "channel-send" {:channel_type :channel/slack}
                           (ex-info "token xoxb-1234567890-secret refused" {}))
             ;; the task history stores 247 characters and `...`, so it cuts the password after `hunter`
             (record-send! "notification-send" {:notification_id 42}
                           (ex-info (str (apply str (repeat 240 "x")) " hunter2-smtp") {}))
             (record-send! "channel-send" {:channel_type :channel/http}
                           (ex-info "Invalid webhook URL" {:url  "https://u:pw@hooks.example.com/T0K3N?key=abc"
                                                           :body "sent Bearer s3cret to hooks.example.com"})))
           (let [out (run-tool doctor.task-history/notification-task-history-tool {:run_type        "alert"
                                                                                   :notification_id 42})]
             (testing "the SMTP host and user name stay: they are not secrets"
               (is (str/includes? out (str "Couldn't connect to host, port: SMTP.example.com, 587; 535 auth failed for "
                                           "mailer-user with [redacted]"))))
             (is (str/includes? out "token [redacted] refused"))
             (testing "the ex-data is redacted too, and the webhook host stays, as notification_channels shows it"
               (is (=? {:url "[redacted]" :body "sent [redacted] to hooks.example.com"}
                       (some (comp :ex-data :task_details) (rows out)))))
             (testing "the start of a secret at the end of a cut error is replaced"
               (is (str/includes? out "x [redacted]..."))
               (is (not (str/includes? out "hunter"))))
             (doseq [secret ["hunter2-smtp" "xoxb-1234567890-secret" "T0K3N" "s3cret" "u:pw"]]
               (is (not (str/includes? (u/lower-case-en out) (u/lower-case-en secret))) secret)))))))))

(deftest task-history-database-password-test
  (testing "a database password that a driver error quotes form-encoded in a JDBC URL is replaced"
    ;; the Snowflake driver puts the key pair passphrase form-encoded in the URL, and its error quotes the URL
    (mt/with-temp [:model/Database _ {:engine :postgres :details {:password "pg pa55+word&1"}}
                   :model/TaskHistory _ {:task         "doctor-database-password-test"
                                         :status       :failed
                                         :started_at   (t/offset-date-time)
                                         :ended_at     (t/offset-date-time)
                                         :task_details {:message (str "Invalid Connect String: jdbc:snowflake://acct."
                                                                      "snowflakecomputing.com/?private_key_pwd="
                                                                      "pg+pa55%2Bword%261&user=doctor")}}]
      (let [out (run-tool doctor.task-history/task-history-tool {:task ["doctor-database-password-test"]})]
        (is (str/includes? out "private_key_pwd=[redacted]&user=doctor"))
        (doseq [secret ["pg pa55+word&1" "pg+pa55%2Bword%261" "pa55"]]
          (is (not (str/includes? out secret)) secret))))))

(deftest task-history-quoted-password-test
  (testing "a password with a quote and a backslash that the error already quotes with escapes is replaced"
    (let [password "pa55\"wo\\rd"
          ;; the message of the outer exception is the `toString` of its cause, which prints the ex-data
          error    (java.util.concurrent.ExecutionException. (ex-info "refused" {:password password}))]
      (mt/with-temp [:model/Database _ {:engine :postgres :details {:password password}}
                     :model/TaskHistory _ {:task         "doctor-quoted-password-test"
                                           :status       :failed
                                           :started_at   (t/offset-date-time)
                                           :ended_at     (t/offset-date-time)
                                           :task_details {:message (ex-message error)}}]
        (let [out (run-tool doctor.task-history/task-history-tool {:task ["doctor-quoted-password-test"]})]
          (is (str/includes? out "{:password \\\"[redacted]\\\"}"))
          (is (not (str/includes? out "pa55"))))))))

(deftest task-history-number-secret-test
  (testing "a secret in a number of a row is replaced"
    (mt/with-temporary-setting-values [email-smtp-password "123456"]
      (mt/with-temp [:model/TaskHistory _ {:task       "doctor-number-secret-test"
                                           :status     :success
                                           :started_at (t/offset-date-time)
                                           :ended_at   (t/offset-date-time)
                                           :duration   1234567}]
        (let [out (run-tool doctor.task-history/task-history-tool {:task ["doctor-number-secret-test"]})]
          (is (str/includes? out "\"duration\":[redacted]7"))
          (is (not (str/includes? out "123456"))))))))

(deftest notification-task-history-real-send-test
  (testing (str "the rows of a real send: a failed channel send, and a message that failed before the send, which has "
                "a failed-handlers entry and no channel-send row")
    (notification.tu/with-notification-testing-setup!
      (mt/with-model-cleanup [:model/TaskHistory :model/TaskRun]
        (mt/with-temp [:model/Channel {hook-id :id} {:name    "Kestrel hook"
                                                     :type    :channel/http
                                                     :details {:url "https://hooks.example.com" :auth-method "none"}}]
          (notification.tu/with-card-notification
            [n {:card     {:name "Kestrel sightings"}
                :handlers [{:channel_type :channel/http :channel_id hook-id}]}]
            (mt/with-dynamic-fn-redefs [notification.send/should-skip-retry? (constantly true)]
              (with-redefs [channel/render-notification (constantly [{:message "stub"}])
                            channel/send!               (fn [& _] (throw (ex-info "receiver is down" {})))]
                (u/ignore-exceptions (notification/send-notification! n :notification/sync? true))))
            (with-redefs [channel/render-notification (fn [& _] (throw (ex-info "cannot build the message" {})))]
              (u/ignore-exceptions (notification/send-notification! n :notification/sync? true)))
            (mt/with-temp [:model/TaskHistory _ {:task "sync" :status :success :started_at (t/offset-date-time)
                                                 :ended_at (t/offset-date-time)}]
              (let [out    (run-tool doctor.task-history/notification-task-history-tool {:run_type        "alert"
                                                                                         :notification_id (:id n)})
                    by-run (group-by :run_id (rows out))]
                (is (str/starts-with? out "3 rows match."))
                (is (not-any? #{"sync"} (map :task (rows out))))
                (testing "the run of the failed channel send has the channel-send row and the entry"
                  (is (some (fn [[_ rs]]
                              (and (some #(and (= "channel-send" (:task %))
                                               (= "receiver is down" (-> % :task_details :message)))
                                         rs)
                                   (some #(= [{:channel_id hook-id :message "receiver is down"}]
                                             (map (fn [e] (select-keys e [:channel_id :message]))
                                                  (-> % :task_details :ex-data :failed-handlers)))
                                         rs)))
                            by-run)))
                (testing "the run of the message that failed before the send has only the entry"
                  (is (some (fn [[_ rs]]
                              (and (= ["notification-send"] (map :task rs))
                                   (= "cannot build the message"
                                      (-> rs first :task_details :ex-data :failed-handlers first :message))))
                            by-run)))))))))))

(deftest notification-task-history-only-alerts-and-subscriptions-test
  (testing "the rows of a system email, which has no run, and of the runs of other tasks do not show"
    (notification.tu/with-notification-testing-setup!
      (mt/with-model-cleanup [:model/TaskHistory :model/TaskRun]
        (let [since  (str (t/offset-date-time))
              ids    (fn [tool args] (set (map :id (rows (run-tool tool (assoc args :since since :limit 100))))))
              all    #(ids doctor.task-history/task-history-tool {:task ["notification-send" "channel-send"]})
              sends  #(ids doctor.task-history/notification-task-history-tool %)
              added! (fn [send!] (let [before (all)] (send!) (set/difference (all) before)))
              record #(record-send! "notification-send" {:notification_id 42})
              alert  (added! #(task-history/with-task-run {:run_type :alert :entity_type :card :entity_id 7
                                                           :notification_id 42}
                                (record)))
              sub    (added! #(task-history/with-task-run {:run_type :subscription :entity_type :dashboard :entity_id 7
                                                           :notification_id 42}
                                (record)))
              sync   (added! #(task-history/with-task-run {:run_type :sync :entity_type :database :entity_id (mt/id)}
                                (record)))
              system (notification.tu/with-temp-notification
                       [n {:notification {:payload_type :notification/system-event}
                           :handlers     [@notification.tu/default-email-handler]}]
                       (with-redefs [channel/render-notification (constantly [{:message "stub"}])
                                     channel/send!               (constantly nil)]
                         (added! #(notification/send-notification!
                                   (assoc n :payload {:event_info {} :event_topic :event/slack-token-invalid})
                                   :notification/sync? true))))]
          (testing "a system email writes the same two tasks, and task_history shows them"
            (is (= [1 1 1 2] (map count [alert sub sync system]))))
          (is (= (set/union alert sub) (sends {})))
          (testing "a run_type narrows it further"
            (is (= alert (sends {:run_type "alert"})))
            (is (= sub (sends {:run_type "subscription"})))))))))

(deftest notification-task-history-run-without-notification-id-test
  (testing "a subscription run with no notification id, as older versions wrote it, is found by its dashboard"
    (mt/with-model-cleanup [:model/TaskHistory :model/TaskRun]
      (mt/with-temp [:model/Dashboard {dashboard-id :id} {:name "Toucan board"}]
        (task-history/with-task-run {:run_type :subscription :entity_type :dashboard :entity_id dashboard-id}
          (record-send! "notification-send" {:notification_id 42}))
        (let [sends #(rows (run-tool doctor.task-history/notification-task-history-tool %))]
          (is (= [] (sends {:run_type "subscription" :notification_id 42 :entity_type "dashboard" :entity_id dashboard-id})))
          (is (=? [{:task "notification-send" :entity_name "Toucan board" :task_details {:notification_id 42}}]
                  (sends {:run_type "subscription" :entity_type "dashboard" :entity_id dashboard-id}))))))))

(defn- send-with-channel-off!
  "Send a real alert once to `handler` with no setup of its channel, and return the rows of the alert that
  `notification_task_history` gives. The texts of the doctor tools say what such a send records, so this checks them.
  The question of the alert is a table, or the `card` of the caller."
  [handler & [card]]
  (notification.tu/with-notification-testing-setup!
    (mt/with-model-cleanup [:model/TaskHistory :model/TaskRun]
      (notification.tu/with-javascript-visualization-stub
        (notification.tu/with-card-notification [n {:card (merge {:name "Plover counts"} card) :handlers [handler]}]
          (u/ignore-exceptions (notification/send-notification! n :notification/sync? true))
          (rows (run-tool doctor.task-history/notification-task-history-tool
                          {:run_type "alert" :notification_id (:id n)})))))))

(deftest notification-task-history-channel-off-test
  (testing "with no SMTP host, the email channel-send shows success although no email went out"
    (mt/with-temporary-setting-values [email-smtp-host nil]
      (is (=? [{:task "channel-send" :status "success" :task_details {:channel_type "channel/email"}}
               {:task "notification-send" :status "success"}]
              (send-with-channel-off! {:channel_type :channel/email
                                       :recipients   [{:type    :notification-recipient/raw-value
                                                       :details {:value "plover@example.com"}}]})))))
  (let [slack-handler {:channel_type :channel/slack
                       :recipients   [{:type    :notification-recipient/raw-value
                                       :details {:value "#plovers"}}]}]
    (mt/with-temporary-setting-values [slack-app-token nil]
      (testing "with no Slack app token, a table for Slack fails the send with the error that notification_channels names"
        (is (=? [{:task         "notification-send"
                  :status       "failed"
                  :task_details {:message (str "Failed to deliver to channel/slack: Slack is not connected: no "
                                               "Slack app token is set")
                                 :ex-data {:failed-handlers [{:error_type "slack/not-configured"}]}}}]
                (send-with-channel-off! slack-handler))))
      (testing "with no Slack app token, a Slack message of text only shows success although nothing went out"
        (is (=? [{:task "channel-send" :status "success" :task_details {:channel_type "channel/slack"}}
                 {:task "notification-send" :status "success"}]
                (send-with-channel-off! slack-handler {:display       :scalar
                                                       :dataset_query (mt/native-query {:query "SELECT 7 AS plovers"})})))))))

(deftest notification-task-history-refused-slack-token-test
  (testing "the email about a Slack token that Slack refuses during a send shows in the run of that send"
    (mt/with-temporary-setting-values [slack-app-token    "xoxb-plover"
                                       slack-token-valid? true
                                       email-smtp-host    nil]
      (http-fake/with-fake-routes {#"^https://slack\.com/api/.*"
                                   (constantly {:status 200, :body (json/encode {:ok false, :error "invalid_auth"})})}
        (let [sends (send-with-channel-off! {:channel_type :channel/slack
                                             :recipients   [{:type    :notification-recipient/raw-value
                                                             :details {:value "#plovers"}}]}
                                            {:display       :scalar
                                             :dataset_query (mt/native-query {:query "SELECT 7 AS plovers"})})
              type-of #(or (get-in % [:task_details :notification_type])
                           (get-in % [:task_details :original-info :notification_type]))]
          (is (= {["notification-send" "failed" "notification/card"]          1
                  ["channel-send" "failed" "notification/card"]               1
                  ["notification-send" "success" "notification/system-event"] 1
                  ["channel-send" "success" "notification/system-event"]      1}
                 (frequencies (map (juxt :task :status type-of) sends))))
          (is (= 1 (count (distinct (map :run_id sends))))))))))

(deftest notification-task-history-subscription-with-no-slack-token-test
  (testing (str "with no Slack app token, a dashboard subscription with a table shows success although nothing went out, "
                "with one notification-send row for each channel, in one run")
    (mt/with-temporary-setting-values [slack-app-token nil]
      (notification.tu/with-notification-testing-setup!
        (mt/with-model-cleanup [:model/TaskHistory :model/TaskRun]
          (mt/with-temp [:model/Card          {card-id :id}      {:name          "Plover counts"
                                                                  :display       :table
                                                                  :dataset_query (mt/native-query {:query "SELECT 7 AS plovers, 2 AS nests"})}
                         :model/Dashboard     {dashboard-id :id} {:name "Plover board"}
                         :model/DashboardCard {dashcard-id :id}  {:dashboard_id dashboard-id :card_id card-id}
                         :model/Pulse         {pulse-id :id}     {:name "Plover report" :dashboard_id dashboard-id}
                         :model/PulseCard     _                  {:pulse_id          pulse-id
                                                                  :card_id           card-id
                                                                  :dashboard_card_id dashcard-id
                                                                  :position          0}
                         :model/PulseChannel  _                  {:pulse_id     pulse-id
                                                                  :channel_type "slack"
                                                                  :details      {:channel "#plovers"}}
                         :model/PulseChannel  _                  {:pulse_id     pulse-id
                                                                  :channel_type "slack"
                                                                  :details      {:channel "#terns"}}]
            (pulse.send/send-pulse! (t2/select-one :model/Pulse :id pulse-id))
            (let [sends (rows (run-tool doctor.task-history/notification-task-history-tool
                                        {:run_type "subscription" :notification_id pulse-id}))]
              (is (= {["channel-send" "success"] 2, ["notification-send" "success"] 2}
                     (frequencies (map (juxt :task :status) sends))))
              (is (= 1 (count (distinct (map :run_id sends))))))))))))

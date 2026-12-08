(ns metabase-enterprise.metabot.doctor.tools.notification
  "The doctor tools that read how this instance sends alerts and dashboard subscriptions: `notification_channels` for
  the email, Slack and webhook setup, `notification_sends` for the recent sends and their errors, and
  `alerts_and_subscriptions` for the alerts and subscriptions that are set up.

  Of the settings, an output holds whether the SMTP host, user and password and the Slack app token are set (never
  their values), the SMTP port and security, whether Metabase Cloud's custom SMTP server is in use, whether Slack
  refused the token, and the network policy of webhooks. Of a webhook channel, it holds the name, the scheme, host and
  port of its URL (never the path or query, which can hold a token) and the name of its auth method (never the auth
  info). It also holds the error text of failed sends as the channel writes it, with each of the [[secret-values]]
  replaced. Of an alert or a subscription, it holds the name of its question or dashboard, its schedule, and for each
  channel the email addresses and group names of its recipients, its Slack channel or its webhook channel.
  [[metabase-enterprise.metabot.doctor.redact]] tells which data is not redacted, and why."
  (:require
   [clojure.string :as str]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase-enterprise.metabot.doctor.tools.common :as doctor.common]
   [metabase.channel.models.channel :as models.channel]
   [metabase.channel.settings :as channel.settings]
   [metabase.metabot.tools.core :as tools]
   [metabase.notification.api :as notification.api]
   [metabase.premium-features.core :as premium-features]
   [metabase.pulse.models.pulse :as models.pulse]
   [metabase.task-history.core :as task-history]
   [metabase.util :as u]
   [metabase.util.cron :as u.cron]
   [metabase.util.quoting :as quoting]
   [metabase.util.string :as u.str])
  (:import
   (java.net URI)))

(set! *warn-on-reflection* true)

;;; ---------------------------------------------- notification_channels ----------------------------------------------

(defn- yes-no [x]
  (if x "yes" "no"))

(defn- email-lines
  "The SMTP setup: the Metabase Cloud custom server when it is in use, else the standard settings."
  []
  (let [override? (channel.settings/smtp-override-active?)]
    (concat
     ["Email:"
      (if (channel.settings/email-configured?)
        "- SMTP host set: yes"
        (str "- SMTP host set: no. Metabase sends no email. It skips each email of an alert or a dashboard "
             "subscription, and no email failure shows in notification_sends."))]
     (when (premium-features/is-hosted?)
       [(str "- Custom SMTP server of Metabase Cloud in use: " (yes-no override?))])
     (let [[port security user password]
           (if override?
             [channel.settings/email-smtp-port-override channel.settings/email-smtp-security-override
              channel.settings/email-smtp-username-override channel.settings/email-smtp-password-override]
             [channel.settings/email-smtp-port channel.settings/email-smtp-security
              channel.settings/email-smtp-username channel.settings/email-smtp-password])]
       [(str "- SMTP port: " (or (port) "not set"))
        (str "- SMTP security: " (name (security)))
        (str "- SMTP user set: " (yes-no (user)) ", SMTP password set: " (yes-no (password)))]))))

(defn- slack-lines
  "The Slack setup. The refused state is given only with a token: a Disconnect also stores it as refused."
  []
  (cons
   "Slack:"
   (if (channel.settings/slack-configured?)
    ["- Slack app token set: yes"
     (str "- Slack refused the token: "
          (case (channel.settings/slack-token-valid?)
            false (str "yes. A Slack request answered that the token is invalid or revoked, and Metabase does not "
                       "retry such a send. Only a token saved in Admin > Settings > Slack clears this, so it can be "
                       "about an earlier token when the token comes from the MB_SLACK_APP_TOKEN environment variable.")
            true  "no, the token was valid when it was saved"
            nil   "not known, no request has said so"))]
    [(str "- Slack app token set: no. Metabase sends no Slack message. It skips each Slack message of an alert or a "
          "dashboard subscription, and no Slack failure shows in notification_sends.")])))

(defn- parse-uri
  "`url` as a URI, or nil when it is not a valid URI."
  ^URI [url]
  (try
    (URI. (str url))
    (catch Exception _
      nil)))

(defn- url-origin
  "The scheme, host and port of `url`, without its user info, path and query, which can hold a token."
  [url]
  (let [uri (parse-uri url)]
    (if (some-> uri .getHost)
      (str (.getScheme uri) "://" (.getHost uri) (when (pos? (.getPort uri)) (str ":" (.getPort uri))))
      "not a valid URL")))

(def ^:private max-name-length
  "The longest name of a question, a dashboard or a channel that an output shows."
  100)

(defn- quoted-name
  "`entity-name`, cut at [[max-name-length]] characters, as [[quoting/quoted]] quotes it. Users other than admins write
  the names of questions and dashboards, so a name cannot close its quotes or add lines to the output."
  [entity-name]
  (quoting/quoted (u.str/elide (str entity-name) max-name-length)))

(defn- webhook-line [{channel-name :name :keys [id active details]}]
  (str "- " (quoted-name channel-name) " (channel id " id "), " (if active "active" "inactive")
       ", sends to " (url-origin (:url details))
       ", auth method " (or (:auth-method details) "none")))

(defn- webhook-lines []
  (let [webhooks (sort-by :id (filter #(= :channel/http (:type %)) (models.channel/channels)))]
    (concat
     [(str "Webhook channels (" (count webhooks) "):")]
     (or (seq (map webhook-line webhooks)) ["- none"])
     [(str "Webhook network policy: " (name (channel.settings/http-channel-allowed-networks))
           ". `external-only` refuses hosts on a private network or on the Metabase server. The environment "
           "variable MB_HTTP_CHANNEL_ALLOWED_NETWORKS sets it.")])))

(defn- notification-channels
  "The email, Slack and webhook setup of this instance, as text for the model."
  []
  (str/join "\n" (concat (email-lines) (slack-lines) (webhook-lines))))

(defrecord NotificationChannelsTool []
  tools/Tool
  (declaration [_]
    {:name        "notification_channels"
     :description (str "Read how this instance sends alerts and dashboard subscriptions: whether email (SMTP) is set "
                       "up, with its port and security and whether the custom SMTP server of Metabase Cloud is in use; "
                       "whether Slack is connected and refused its token; the webhook channels with their host, auth "
                       "method and whether they are active; and the webhook network policy. Call this when an alert "
                       "or a subscription does not arrive.")
     :scope       doctor.common/agent-doctor-read
     :args        [:map {:closed true}]})
  (handle [_ _args _ctx]
    (doctor.common/tool-output (notification-channels))))

(def notification-channels-tool
  "The `notification_channels` tool."
  (->NotificationChannelsTool))

;;; ------------------------------------------------ notification_sends ------------------------------------------------

(def ^:private send-days
  "How many days back `notification_sends` reads."
  7)

(def ^:private max-send-rows
  "The most send rows of all statuses that `notification_sends` reads."
  500)

(def ^:private max-failed-rows
  "The most failed send rows that `notification_sends` reads in addition, so that many successful sends do not push
  the failures out."
  100)

(defn- url-secrets
  "The parts of a webhook `url` that `notification_sends` replaces in error texts: the URL and its user info. The host
  stays, as `notification_channels` also shows it."
  [url]
  (cons url (when-let [uri (parse-uri url)]
              [(.getRawUserInfo uri) (.getUserInfo uri)])))

(defn- secret-values
  "The configured values that error texts can quote and that the output does not show: the SMTP host, user and
  password, also those of the custom SMTP server of Metabase Cloud, the Slack app token, and the [[url-secrets]] and
  the auth info values of each webhook of `channels`. It keeps only strings."
  [channels]
  (filterv
   string?
   (concat
    [(channel.settings/email-smtp-host) (channel.settings/email-smtp-username) (channel.settings/email-smtp-password)
     (channel.settings/email-smtp-host-override) (channel.settings/email-smtp-username-override)
     (channel.settings/email-smtp-password-override) (channel.settings/unobfuscated-slack-app-token)]
    (for [{channel-type :type :keys [details]} channels
          :when (= :channel/http channel-type)
          value (concat (url-secrets (:url details))
                        (when (map? (:auth-info details)) (vals (:auth-info details))))]
      value))))

(def ^:private max-notifications
  "The most alerts and subscriptions that `notification_sends` lists. It lists the ones with failed sends first."
  30)

(defn- detail
  "The value of `k` in the `task_details` of a task history row. A failed row keeps the details of its start under
  `:original-info`."
  [task-details k]
  (or (get task-details k) (get-in task-details [:original-info k])))

(defn- notification-kind
  "`:alert` or `:subscription` for a send row: from the notification type of the row, else from its run. A system
  email, such as the email about a token that Slack refused, can send in the run of an alert, so the run type tells the
  kind only of a row that records no notification type."
  [{:keys [run_type task_details]}]
  (case (if-let [notification-type (detail task_details :notification_type)]
          (u/qualified-name notification-type)
          run_type)
    ("alert" "notification/card")             :alert
    ("subscription" "notification/dashboard") :subscription
    nil))

(defn- notification-key
  "What groups the send rows of one alert or subscription: its kind, its id and the question or dashboard of its run.
  The `notification_id` of a subscription's rows is the id of the subscription (a pulse), and of an alert's rows the id
  of the alert. A test send has no id, so its question or dashboard keeps the test sends of each apart. A send of no
  known kind has no question or dashboard: the run that it sent in is of an other notification."
  [{:keys [entity_type entity_id] :as row}]
  (let [kind (notification-kind row)]
    [kind (detail (:task_details row) :notification_id) (when kind entity_type) (when kind entity_id)]))

(defn- delivery-failure?
  "Whether a failed `notification-send` row failed because handlers did not deliver. Its `:failed-handlers` hold one
  entry for each message that did not go out: a failed channel send, which has a `channel-send` row of its own, or a
  failure before the channel send, for example when the channel cannot render the notification."
  [{:keys [task task_details]}]
  (and (= "notification-send" task)
       (= "notification/delivery-failed" (some-> task_details :ex-data :error-code u/qualified-name))))

(defn- message-text [message]
  (doctor.common/error-text (or message "no error message")))

(defn- row-message
  "The message of the `task_details` of a failed row as its `:failed-handlers` entry gives it: the exception message,
  else the name of the exception class."
  [{:keys [message exception]}]
  (or message (some-> exception str (str/replace #"^class " ""))))

(defn- send-error
  "The error of a failed send row: its [[row-message]], the error type of the channel (for example
  `slack/invalid-token`), the HTTP status of a webhook and the number of retries."
  [{:keys [task_details]}]
  (let [{:keys [attempted_retries] error-data :ex-data} task_details
        error-type (some-> (:error-type error-data) u/qualified-name)
        status     (:status error-data)]
    (str (message-text (row-message task_details))
         (when-let [parts (seq (cond-> []
                                 error-type                   (conj (str "error type " error-type))
                                 status                       (conj (str "HTTP status " status))
                                 (pos-int? attempted_retries) (conj (str attempted_retries " retries"))))]
           (str " (" (str/join ", " parts) ")")))))

(defn- channel-label
  "A channel by its type, and for a webhook by its name and id."
  [webhook-names channel-type channel-id]
  (let [channel-type (some-> channel-type u/qualified-name)]
    (case channel-type
      "channel/email" "email"
      "channel/slack" "Slack"
      "channel/http"  (if channel-id
                        (str "webhook " (quoted-name (get webhook-names channel-id "unknown"))
                             " (channel id " channel-id ")")
                        "webhook with no channel id recorded")
      (or channel-type "unknown channel"))))

(defn- row-channel
  "The channel type and id of a `channel-send` row."
  [{:keys [task_details]}]
  [(detail task_details :channel_type) (detail task_details :channel_id)])

(defn- failed-row? [row]
  (= :failed (:status row)))

(defn- failing? [rows]
  (some failed-row? rows))

(def ^:private row-order
  "The order of the send rows: by start, and by id for the same start."
  (juxt :started_at :id))

(defn- older?
  "Whether `row` is older than `oldest-complete`, the oldest row of the read of all statuses. Of the rows older than
  that, only failed rows were read."
  [oldest-complete row]
  (and oldest-complete (neg? (compare (row-order row) (row-order oldest-complete)))))

(defn- n-of
  "`n` and `word`, in the plural when `n` is not 1."
  [n word]
  (str n " " (u/format-plural n word)))

(defn- outcome-line
  "One line for the `rows` of one channel, or of the runs that did not fail in a channel, newest first. It counts
  the rows from `oldest-complete` on, and gives the failed rows before it apart. When all rows are older, the newest
  outcome is not known."
  [{:keys [oldest-complete]} label rows]
  (let [[complete older] (split-with #(not (older? oldest-complete %)) rows)
        newest        (first complete)
        failed        (filter failed-row? complete)
        newest-failed (when-let [row (first (filter failed-row? rows))]
                        (str "Newest failure, started " (doctor.common/format-time (:started_at row)) ": "
                             (send-error row)))]
    (str "  - " label ": "
         (if newest
           (str (n-of (count complete) "send") ", " (count failed) " failed"
                (when (seq older)
                  (str ", and " (n-of (count older) "older failed send")))
                ". Newest: " (name (:status newest))
                ", started " (doctor.common/format-time (:started_at newest)))
           (str (n-of (count older) "failed send") " read, all older than "
                (doctor.common/format-time (:started_at oldest-complete)) ". Newest outcome: not known"))
         (when newest-failed
           (str ". " newest-failed)))))

(defn- handler-key
  "What matches an entry of `:failed-handlers` with the `channel-send` row of the same message."
  [channel-type channel-id message]
  [(some-> channel-type u/qualified-name) channel-id message])

(defn- unsent-handler-lines
  "The lines of the failures before the channel send: the entries of the `:failed-handlers` of `delivery-rows` that
  have no failed `channel-send` row of the same run, channel and message among `channel-rows`."
  [{:keys [webhook-names]} delivery-rows channel-rows]
  (let [sent    (frequencies
                 (for [{:keys [run_id task_details] :as row} (filter failed-row? channel-rows)
                       :let [[channel-type channel-id] (row-channel row)]]
                   [run_id (handler-key channel-type channel-id (row-message task_details))]))
        ;; the rows are newest first, so the newest entries of a key are the ones that the channel rows match
        entries (for [{:keys [run_id task_details] :as row} delivery-rows
                      {:keys [channel_type channel_id message] :as entry} (-> task_details :ex-data :failed-handlers)]
                  (assoc entry
                         ::row (select-keys row [:started_at :id])
                         ::key [run_id (handler-key channel_type channel_id message)]))
        unsent  (mapcat (fn [[k entries]] (drop (get sent k 0) entries)) (group-by ::key entries))]
    (for [[label entries] (sort-by key (group-by #(channel-label webhook-names (:channel_type %) (:channel_id %))
                                                 unsent))
          ;; `unsent` puts the entries of a label in the order of their keys, not by time
          :let [{:keys [message error_type] {:keys [started_at]} ::row}
                (first (sort-by (comp row-order ::row) u/reverse-compare entries))]]
      (str "  - " label ": " (n-of (count entries) "message")
           " failed before the send, for example when the channel cannot render it. Newest, started "
           (doctor.common/format-time started_at) ": " (message-text message)
           (when error_type (str " (error type " error_type ")"))))))

(defn- notification-title
  "The first line of one alert or subscription: what it is, its id, and its question or dashboard. A send with no id
  is a test send. A send of no known kind is a system email, such as a user invite, or a test send."
  [[kind id] {:keys [entity_type entity_id entity_name]}]
  (str "- "
       (case kind
         :alert        (if id (str "Alert " id) "Test send of an alert")
         :subscription (if id (str "Dashboard subscription " id) "Test send of a dashboard subscription")
         (str "Other notification" (when id (str " " id))
              " (a system email, such as a user invite or a password reset, or a test send)"))
       (when (and kind entity_id)
         (str " on " (case entity_type :card "question" :dashboard "dashboard" (name entity_type))
              " " (if entity_name (quoted-name entity_name) "(deleted)") " (id " entity_id ")"))))

(def ^:private run-label
  "The label of the line of the runs that did not fail in a channel, so a failure among them is before any channel."
  (str "runs that did not fail in a channel (a failure here is before any channel, for example when its query "
       "failed)"))

(defn- notification-lines
  "The lines of one alert or subscription, from its send `rows`, newest first."
  [{:keys [webhook-names] :as opts} [k rows]]
  (let [{channel-rows "channel-send" send-rows "notification-send"} (group-by :task rows)
        {delivery-rows true run-rows false} (group-by delivery-failure? send-rows)]
    (concat
     [(notification-title k (first rows))]
     (for [[label rows] (sort-by key (group-by #(apply channel-label webhook-names (row-channel %)) channel-rows))]
       (outcome-line opts label rows))
     (unsent-handler-lines opts delivery-rows channel-rows)
     (when (failing? run-rows)
       [(outcome-line opts run-label run-rows)]))))

(defn- send-rows
  "A map of the send rows of the last [[send-days]] days. `:rows` holds the newest rows of all statuses and the newest
  failed rows, newest first. `:oldest-complete` is the oldest row of all statuses when that read is full: before it,
  only failed rows were read. `:oldest-complete` is nil when the rows of all statuses of the whole period were read."
  []
  (let [since    (t/minus (t/offset-date-time) (t/days send-days))
        all-rows (task-history/notification-sends since nil max-send-rows)
        full?    (>= (count all-rows) max-send-rows)]
    {:rows            (if full?
                        (->> (concat all-rows (task-history/notification-sends since :failed max-failed-rows))
                             (m/distinct-by :id)
                             (sort-by row-order u/reverse-compare))
                        all-rows)
     :oldest-complete (when full?
                        (last all-rows))}))

(defn- redact-row
  "`row` with its error messages put through `redactor`, before [[doctor.common/error-text]] shortens them and can cut
  a secret in two."
  [redactor row]
  (let [redact #(some-> % redactor)]
    (-> row
        (m/update-existing-in [:task_details :message] redact)
        (m/update-existing-in [:task_details :ex-data :failed-handlers]
                              (partial mapv #(m/update-existing % :message redact))))))

(defn- notification-sends
  "The alerts and subscriptions that sent in the last [[send-days]] days, the ones with failed sends first, with the
  outcome of each channel and the newest error, as text for the model."
  []
  (let [{:keys [rows oldest-complete]} (send-rows)
        channels      (models.channel/channels)
        redactor      (doctor.common/redactor (secret-values channels))
        opts          {:webhook-names   (into {} (map (juxt :id :name)) channels)
                       :oldest-complete oldest-complete}
        groups        (->> rows
                           (map #(redact-row redactor %))
                           (group-by notification-key)
                           ;; the rows are newest first, so the first row of a group is its newest; `sort-by` is
                           ;; stable, so each part keeps the order by the newest send
                           (sort-by (comp :started_at first val) u/reverse-compare)
                           (sort-by (comp not failing? val)))
        listed        (take max-notifications groups)]
    (str/join
     "\n"
     (concat
      [(str "Alerts, dashboard subscriptions and other notifications that sent in the last " send-days " days ("
            (count groups) "), the ones with failed sends first. Each line under one gives a channel with its sends:")]
      (or (seq (mapcat #(notification-lines opts %) listed))
          ["- none"])
      (when (> (count groups) max-notifications)
        [(str "(" (- (count groups) max-notifications) " more alerts and subscriptions are not listed.)")])
      [(str "It reads the newest " max-send-rows " sends and the newest " max-failed-rows " failed sends."
            (when oldest-complete
              (str " Sends of all statuses were read back to "
                   (doctor.common/format-time (:started_at oldest-complete))
                   " only. Before that, only failed sends were read.")))
       (str "An error shows [redacted] where it quotes a whole configured value: the SMTP host, user or password, the "
            "Slack app token, or the URL, user info or an auth info value of a webhook. A part of such a value, for "
            "example the token in the path of a webhook URL, is not replaced.")
       (str "A success means that Metabase handed the message to the channel, not that someone received it. With no "
            "SMTP host or no Slack app token, Metabase skips the message and records no failure. Call "
            "notification_channels to check.")
       (str "An alert or subscription that did not run in the last " send-days " days is not listed, and a run that "
            "sent to no channel, for example an alert whose question had no results, has no channel line. Call "
            "alerts_and_subscriptions to read whether one is turned off or archived, and its schedule.")
       (str "For the log lines of a send, call read_logs with level warn for the time of the send and the namespace "
            "metabase.notification (\"Failed to send\", \"Error sending to channel\"), or metabase.pulse.send for a "
            "dashboard subscription (\"Error sending to ... channel\"). An error outside one send, such as \"Error in "
            "notification worker\", shows only in the logs.")
       (str "When sends are late or missing for many alerts and subscriptions at once, long-running queries can block "
            "the notification queue. Read troubleshooting-guide/notifications.md for the fix.")
       "Call read_resource to read the question or dashboard of one."]))))

(defrecord NotificationSendsTool []
  tools/Tool
  (declaration [_]
    {:name        "notification_sends"
     :description (str "List the alerts and dashboard subscriptions that sent in the last " send-days " days, the "
                       "ones with failed sends first. For each, it gives its question or dashboard and, for each "
                       "channel (email, Slack or a webhook), the number of sends and failures, the newest outcome, "
                       "and the newest error with its error type and retries. Call this when an alert or a "
                       "subscription does not arrive.")
     :scope       doctor.common/agent-doctor-read
     :args        [:map {:closed true}]})
  (handle [_ _args _ctx]
    (doctor.common/tool-output (notification-sends))))

(def notification-sends-tool
  "The `notification_sends` tool."
  (->NotificationSendsTool))

;;; -------------------------------------------- alerts_and_subscriptions --------------------------------------------

(def ^:private max-listed
  "The most subscriptions, and the most alerts, that `alerts_and_subscriptions` lists."
  30)

(def ^:private max-recipients
  "The most email addresses of one channel that `alerts_and_subscriptions` lists."
  10)

(defn- on-off [on?]
  (if on? "on" "turned off"))

(defn- time-text [hour minute]
  (if hour (format "%02d:%02d" (long hour) (long (or minute 0))) "an unset time"))

(defn- schedule-text
  "A schedule map (`:schedule_type`, `:schedule_hour`, `:schedule_minute`, `:schedule_day`, `:schedule_frame`) as
  words."
  [{:keys [schedule_type schedule_hour schedule_minute schedule_day schedule_frame]}]
  (let [day  (some-> schedule_day name)
        time (time-text schedule_hour schedule_minute)]
    (case (some-> schedule_type name)
      "hourly"  "every hour"
      "daily"   (str "daily at " time)
      "weekly"  (str "weekly on " (or day "an unset day") " at " time)
      "monthly" (str "monthly on the "
                     (case (some-> schedule_frame name)
                       "first" (str "first " (or day "day"))
                       "mid"   "15th"
                       "last"  (str "last " (or day "day"))
                       "unset day")
                     " at " time)
      "an unknown schedule")))

(defn- cron-text
  "The schedule of an alert: its cron string as words when it has a usual form, and the cron string."
  [cron]
  (str (try
         (schedule-text (u.cron/cron-string->schedule-map cron))
         (catch Exception _
           "a custom schedule"))
       " (cron `" cron "`)"))

(defn- recipients-text
  "The email addresses of a channel, at most [[max-recipients]], and the names of its groups."
  [emails groups]
  (let [emails (distinct emails)
        n      (count emails)]
    (str n " " (u/format-plural n "email address" "email addresses")
         (when (pos? n)
           (str ": " (str/join ", " (take max-recipients emails))))
         (when (> n max-recipients)
           (str " and " (- n max-recipients) " more"))
         (when (seq groups)
           (str "; groups: " (str/join ", " (map quoted-name groups)))))))

(defn- slack-text [channel-names]
  (str "Slack channel " (if (seq channel-names) (str/join ", " (map quoted-name channel-names)) "not set")))

(defn- channel-line
  "One channel of an alert or a subscription: its `label`, whether it is on, and the `parts` that are not nil."
  [label on? & parts]
  (str/join ", " (list* (str "  - " label) (on-off on?) (remove nil? parts))))

(defn- channel-lines
  "The lines of `channels`, by id, with `->line`."
  [->line channels]
  (or (seq (map ->line (sort-by :id channels)))
      ["  - no channels"]))

(defn- subscription-channel-line
  "One channel of a dashboard subscription."
  [{:keys [channel_type enabled details recipients] :as channel}]
  (if (= :slack channel_type)
    (channel-line "Slack" enabled (schedule-text channel) (slack-text (some-> (:channel details) vector)))
    (channel-line (name channel_type) enabled (schedule-text channel) (recipients-text (keep :email recipients) nil))))

(defn- subscription-lines
  "A dashboard subscription and its channels."
  [{subscription-name :name :keys [id dashboard_id archived skip_if_empty channels]}]
  (cons (str "- " (quoted-name subscription-name) " (subscription id " id ")"
             (if dashboard_id (str " on dashboard id " dashboard_id) ", with no dashboard")
             (when archived ", archived")
             (when skip_if_empty
               (str ", skips empty results: it leaves out the questions with no results, and sends nothing when "
                    "all of them have none")))
        (channel-lines subscription-channel-line channels)))

(def ^:private send-condition-text
  {:has_result "when the question has results"
   :goal_above "when the result goes above the goal"
   :goal_below "when the result goes below the goal"})

(defn- alert-channel-line
  "One channel (handler) of an alert. A user recipient that is deactivated has no `:user`, and gets nothing."
  [{:keys [channel_type active channel recipients]}]
  (let [by-type     (group-by :type recipients)
        users       (:notification-recipient/user by-type)
        raw-values  (keep (comp :value :details) (:notification-recipient/raw-value by-type))
        groups      (keep (comp :name :permissions_group) (:notification-recipient/group by-type))
        deactivated (count (remove :user users))]
    (channel-line (channel-label {(:id channel) (:name channel)} channel_type (:id channel))
                  active
                  (case channel_type
                    :channel/email (str (recipients-text (concat (keep (comp :email :user) users) raw-values) groups)
                                        (when (pos? deactivated)
                                          (str "; " (n-of deactivated "deactivated user") ", who "
                                               (u/format-plural deactivated "gets" "get") " nothing")))
                    :channel/slack (slack-text raw-values)
                    nil))))

(defn- alert-lines
  "An alert on a question and its channels."
  [{:keys [id active payload subscriptions handlers]}]
  (let [{:keys [card send_condition send_once]} payload
        crons (keep :cron_schedule subscriptions)]
    (cons (str "- alert id " id " on question "
               (if card (str (quoted-name (:name card)) " (id " (:id card) ")") "that no longer exists")
               ", " (on-off active)
               ", sends " (get send-condition-text send_condition "on a condition")
               (when send_once ", only once")
               ", " (if (seq crons) (str/join "; " (map cron-text crons)) "with no schedule"))
          (channel-lines alert-channel-line handlers))))

(defn- matches?
  "Whether `query` is one of the `ids`, or a part of one of the `names`, ignoring case."
  [query ids names]
  (let [lower (u/lower-case-en query)]
    (or (some #(= query (str %)) ids)
        (some #(some-> % u/lower-case-en (str/includes? lower)) names))))

(defn- section
  "The lines of a list of `items`, at most [[max-listed]] of them."
  [title items ->lines query]
  (concat
   [(str title " (" (count items) "):")]
   (if (empty? items)
     [(str "- none" (when query (str " that matches " (quoted-name query))))]
     (mapcat ->lines (take max-listed items)))
   (when (> (count items) max-listed)
     [(str "(" (- (count items) max-listed) " more are not listed. Call again with a name or an id in `query`.)")])))

(defn- alerts-and-subscriptions
  "The dashboard subscriptions and the alerts on questions, or those that match `query`, as text for the model."
  [query]
  (let [query         (some-> query str/trim not-empty)
        subscriptions (cond->> (concat (models.pulse/retrieve-pulses {:archived? false})
                                       (models.pulse/retrieve-pulses {:archived? true}))
                        query (filter #(matches? query [(:id %) (:dashboard_id %)] [(:name %)])))
        alerts        (cond->> (sort-by :id (notification.api/list-notifications
                                             {:payload_type     :notification/card
                                              :include_inactive true}))
                        query (filter #(matches? query [(:id %) (-> % :payload :card :id)]
                                                 [(-> % :payload :card :name)])))]
    (str/join
     "\n"
     (concat
      (section "Dashboard subscriptions, the archived ones last" subscriptions subscription-lines query)
      (section "Alerts on questions" alerts alert-lines query)
      [(str "A subscription, an alert or a channel that is turned off sends nothing. An alert that sends only once "
            "turns itself off after it sends.")
       (str "An archived subscription sends nothing. Metabase archives a subscription when a change to its dashboard "
            "removes a filter that the subscription uses, and it emails the creators of the subscription and of the "
            "dashboard. A subscription of a dashboard in the trash is not listed.")
       (str "Metabase deletes the alerts of a question when the question goes to the trash, or when a change to its "
            "display or goal no longer fits the alert, and it emails their recipients. A deleted alert is not listed.")
       (str "Call notification_sends for the sends of the last " send-days " days.")]))))

(defrecord AlertsAndSubscriptionsTool []
  tools/Tool
  (declaration [_]
    {:name        "alerts_and_subscriptions"
     :description (str "List the dashboard subscriptions and the alerts on questions that are set up, also those "
                       "that are turned off or archived, or only those that match `query`. For each, it gives whether "
                       "it is on, its schedule, the send condition of an alert, whether a subscription skips empty "
                       "results, and each channel with its email "
                       "recipients and groups, its Slack channel or its webhook. Call this when an alert or a "
                       "subscription does not arrive, also when notification_sends does not list it.")
     :scope       doctor.common/agent-doctor-read
     :args        [:map {:closed true}
                   [:query {:optional true}
                    [:maybe [:string {:description (str "The name or the id of a subscription, an alert, a dashboard "
                                                        "or a question. Only those that match are listed.")}]]]]})
  (handle [_ {:keys [query]} _ctx]
    (doctor.common/tool-output (alerts-and-subscriptions query))))

(def alerts-and-subscriptions-tool
  "The `alerts_and_subscriptions` tool."
  (->AlertsAndSubscriptionsTool))

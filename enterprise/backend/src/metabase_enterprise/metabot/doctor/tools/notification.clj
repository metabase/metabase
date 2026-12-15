(ns metabase-enterprise.metabot.doctor.tools.notification
  "The doctor tools that read how this instance sends alerts and dashboard subscriptions: `notification_channels` for
  the email, Slack and webhook setup, and `alerts_and_subscriptions` for the alerts and subscriptions that are set up.
  `notification_task_history` reads their sends.

  Of the settings, an output holds the SMTP host, port and security, whether the SMTP user and password and the Slack
  app token are set (never their values), whether Metabase Cloud's custom SMTP server is in use, whether Slack refused
  the token, and the network policy of webhooks. Of a webhook channel, it holds the name, the scheme, host and
  port of its URL (never the path or query, which can hold a token) and the name of its auth method (never the auth
  info). Of an alert or a subscription, it holds the name of its question or dashboard, its schedule, and for each
  channel the email addresses and group names of its recipients, its Slack channel or its webhook channel.
  [[metabase-enterprise.metabot.doctor.redact]] tells which data is not redacted, and why."
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [metabase-enterprise.metabot.doctor.tools.common :as doctor.common]
   [metabase.channel.core :as channel]
   [metabase.channel.models.channel :as models.channel]
   [metabase.channel.settings :as channel.settings]
   [metabase.metabot.tools.core :as tools]
   [metabase.notification.api :as notification.api]
   [metabase.premium-features.core :as premium-features]
   [metabase.pulse.models.pulse :as models.pulse]
   [metabase.util :as u]
   [metabase.util.cron :as u.cron]
   [metabase.util.malli :as mu]
   [metabase.util.quoting :as quoting]
   [metabase.util.string :as u.str])
  (:import
   (java.net URL URLDecoder)
   (java.nio.charset StandardCharsets)))

(set! *warn-on-reflection* true)

;;; ---------------------------------------------- notification_channels ----------------------------------------------

(defn- yes-no [x]
  (if x "yes" "no"))

(defn- email-lines
  "The SMTP setup: the Metabase Cloud custom server when it is in use, else the standard settings."
  []
  (let [override? (channel.settings/smtp-override-active?)
        [host port security user password]
        (if override?
          [channel.settings/email-smtp-host-override channel.settings/email-smtp-port-override
           channel.settings/email-smtp-security-override channel.settings/email-smtp-username-override
           channel.settings/email-smtp-password-override]
          [channel.settings/email-smtp-host channel.settings/email-smtp-port channel.settings/email-smtp-security
           channel.settings/email-smtp-username channel.settings/email-smtp-password])]
    (concat
     ["Email:"
      (if-let [smtp-host (host)]
        (str "- SMTP host set: yes, " (quoting/quoted smtp-host))
        (str "- SMTP host set: no. Metabase sends no email, but its task history still shows each email of an "
             "alert or a dashboard subscription as a successful channel-send."))]
     (when (premium-features/is-hosted?)
       [(str "- Custom SMTP server of Metabase Cloud in use: " (yes-no override?))])
     [(str "- SMTP port: " (or (port) "not set"))
      (str "- SMTP security: " (name (security)))
      (str "- SMTP user set: " (yes-no (user)) ", SMTP password set: " (yes-no (password)))])))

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
     [(str "- Slack app token set: no. Metabase sends no Slack message. Each send of an alert or a dashboard "
           "subscription with a Slack channel fails, and its notification-send row has the error \"Assert failed: "
           "(channel.settings/slack-configured?)\". The send stops there, so its channels after the Slack one get "
           "nothing either.")])))

(defn- parse-url
  "`url` as a `java.net.URL`, or nil when it is not a URL. The webhook send reads the URL the same way, so a host that
  `java.net.URI` refuses, such as one with an underscore, is read here too."
  ^URL [url]
  (try
    (some-> url io/as-url)
    (catch Exception _
      nil)))

(defn- url-origin
  "The scheme, host and port of `url`, without its user info, path and query, which can hold a token."
  [url]
  (let [url (parse-url url)]
    (if (seq (some-> url .getHost))
      (str (.getProtocol url) "://" (.getHost url) (when (pos? (.getPort url)) (str ":" (.getPort url))))
      "not a valid URL")))

(def ^:private max-name-length
  "The longest name of a question, a dashboard or a channel that an output shows."
  100)

(defn- quoted-name
  "`entity-name`, cut at [[max-name-length]] characters, as [[quoting/quoted]] quotes it. Users other than admins write
  the names of questions and dashboards, so a name cannot close its quotes or add lines to the output."
  [entity-name]
  (quoting/quoted (u.str/elide (str entity-name) max-name-length)))

(defn- auth-method-name
  "The auth method of a webhook, by its name in the webhook form. The form stores Basic, Bearer and API Key all as the
  `auth-method` `header`, and the choice of the admin in `fe-form-type`. The send reads only `auth-method`, so that
  value shows when it is not `header`, or when the form did not set up the webhook."
  [{:keys [auth-method fe-form-type]}]
  (or (when (= "header" auth-method)
        (get {"basic" "Basic", "bearer" "Bearer", "api-key" "API Key"} fe-form-type))
      auth-method
      "none"))

(defn- webhook-line [{channel-name :name :keys [id active details]}]
  (str "- " (quoted-name channel-name) " (channel id " id "), " (if active "active" "inactive")
       ", sends to " (url-origin (:url details))
       ", auth method " (auth-method-name details)))

(defn- webhook-lines []
  (let [webhooks (sort-by :id (filter #(= :channel/http (:type %)) (models.channel/channels)))]
    (concat
     [(str "Webhook channels (" (count webhooks) "):")]
     (or (seq (map webhook-line webhooks)) ["- none"])
     (when (some (complement :active) webhooks)
       [(str "An inactive webhook was deleted in Admin > Settings > Webhooks, which no longer lists it, so it cannot "
             "be turned back on there. Metabase adds DEACTIVATED_<id> to its name. The admin adds the webhook again, "
             "and sets each alert that sent to the old one to send to the new one.")])
     [(str "Webhook network policy: " (name (channel.settings/http-channel-allowed-networks))
           ". `external-only` refuses hosts on a private network and on the Metabase server (localhost). "
           "`allow-private` refuses only hosts on the Metabase server. `allow-all` refuses no host. The environment "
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
                       "up, with its host, port and security and whether the custom SMTP server of Metabase Cloud is "
                       "in use; whether Slack is connected and refused its token; the webhook channels with their "
                       "host, auth method and whether they are active; and the webhook network policy. Call this when "
                       "an alert or a subscription does not arrive.")
     :scope       doctor.common/agent-doctor-read
     :args        [:map {:closed true}]})
  (handle [_ _args _ctx]
    (doctor.common/tool-output (notification-channels))))

(def notification-channels-tool
  "The `notification_channels` tool."
  (->NotificationChannelsTool))

;;; ----------------------------------------------------- Secrets ------------------------------------------------------

(defn- url-secrets
  "The parts of a webhook `url` that the doctor replaces in error texts: the URL and its user info. The host
  stays, as `notification_channels` also shows it."
  [url]
  (cons url (when-let [user-info (some-> (parse-url url) .getUserInfo)]
              [user-info (URLDecoder/decode user-info StandardCharsets/UTF_8)])))

(defn- auth-info-values
  "The strings and the numbers, as text, anywhere in the webhook `auth-info`. The API stores only string values, but
  a webhook saved by an older version can hold a number or a nested map."
  [auth-info]
  (for [value (tree-seq coll? #(if (map? %) (vals %) (seq %)) auth-info)
        :when (or (string? value) (number? value))]
    (str value)))

(mu/defn secret-values :- [:vector :string]
  "The configured values that error texts can quote and that the doctor does not show: the SMTP user and password, also
  those of the custom SMTP server of Metabase Cloud, the Slack app token, and the [[url-secrets]] and the
  [[auth-info-values]] of each webhook of `channels`. It keeps only strings. The SMTP host is not one of them, as
  `notification_channels` shows it."
  [channels :- [:sequential :map]]
  (filterv
   string?
   (concat
    [(channel.settings/email-smtp-username) (channel.settings/email-smtp-password)
     (channel.settings/email-smtp-username-override) (channel.settings/email-smtp-password-override)
     (channel.settings/unobfuscated-slack-app-token)]
    (for [{channel-type :type :keys [details]} channels
          :when (= :channel/http channel-type)
          value (concat (url-secrets (:url details))
                        (when (map? (:auth-info details)) (auth-info-values (:auth-info details))))]
      value))))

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

(defn- n-of
  "`n` and `word`, in the plural when `n` is not 1."
  [n word]
  (str n " " (u/format-plural n word)))

(def ^:private max-listed
  "The most subscriptions, and the most alerts, that `alerts_and_subscriptions` lists."
  30)

(def ^:private max-recipients
  "The most email addresses of one channel that `alerts_and_subscriptions` lists."
  10)

(defn- on-off [on?]
  (if on? "on" "turned off"))

(defn- cron-text
  "A cron schedule as the words of the alert email, with the time zone that it runs in, and the cron string."
  [cron]
  (str "schedule: " (or (try (channel/friendly-cron-description cron) (catch Exception _ nil))
                        "a custom schedule")
       " (cron `" cron "`)"))

(defn- subscription-cron-text
  "The schedule of a subscription channel, from its schedule map, as [[cron-text]] gives it."
  [channel]
  (try
    (cron-text (u.cron/schedule-map->cron-string
                (update-vals (select-keys channel u.cron/schedule-keys) #(cond-> % (keyword? %) name))))
    (catch Exception _
      "schedule: an unknown schedule")))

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
  "One channel of a dashboard subscription. `webhook-names` maps the id of each webhook channel to its name."
  [webhook-names {:keys [channel_type channel_id enabled details recipients] :as channel}]
  (case channel_type
    :slack (channel-line "Slack" enabled (subscription-cron-text channel) (slack-text (some-> (:channel details) vector)))
    :http  (channel-line (channel-label webhook-names :channel/http channel_id) enabled (subscription-cron-text channel))
    (channel-line (name channel_type) enabled (subscription-cron-text channel)
                  (recipients-text (keep :email recipients) nil))))

(defn- subscription-lines
  "A dashboard subscription and its channels. `webhook-names` maps the id of each webhook channel to its name."
  [webhook-names {subscription-name :name :keys [id dashboard_id archived skip_if_empty channels]}]
  (cons (str "- " (quoted-name subscription-name) " (subscription id " id ")"
             (if dashboard_id (str " on dashboard id " dashboard_id) ", with no dashboard")
             (when archived ", archived")
             (when skip_if_empty
               (str ", skips empty results: it leaves out the questions with no results, and sends nothing when "
                    "all of them have none")))
        (channel-lines (partial subscription-channel-line webhook-names) channels)))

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
      (section "Dashboard subscriptions, the archived ones last" subscriptions
               (partial subscription-lines (into {}
                                                 (comp (filter #(= :channel/http (:type %))) (map (juxt :id :name)))
                                                 (models.channel/channels)))
               query)
      (section "Alerts on questions" alerts alert-lines query)
      [(str "A subscription, an alert or a channel that is turned off sends nothing. An alert that sends only once "
            "turns itself off after it sends.")
       (str "An archived subscription sends nothing. Metabase archives a subscription when a change to its dashboard "
            "removes a filter that the subscription uses, and it emails the creators of the subscription and of the "
            "dashboard. A subscription of a dashboard in the trash is not listed.")
       (str "Metabase deletes the alerts of a question when the question goes to the trash, or when a change to its "
            "display or goal no longer fits the alert, and it emails their recipients. A deleted alert is not listed.")
       (str "Call notification_task_history with the notification_id of one, and run_type alert or subscription, "
            "for its sends.")]))))

(defrecord AlertsAndSubscriptionsTool []
  tools/Tool
  (declaration [_]
    {:name        "alerts_and_subscriptions"
     :description (str "List the dashboard subscriptions and the alerts on questions that are set up, also those "
                       "that are turned off or archived, or only those that match `query`. For each, it gives whether "
                       "it is on, its schedule, the send condition of an alert, whether a subscription skips empty "
                       "results, and each channel with its email "
                       "recipients and groups, its Slack channel or its webhook. Call this when an alert or a "
                       "subscription does not arrive.")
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

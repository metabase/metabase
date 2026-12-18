(ns metabase-enterprise.metabot.doctor.tools.task-history
  "The doctor tools that read TaskHistory rows as they are stored: `task_history` for the rows of any task, and
  `notification_task_history` for the rows of the sends of alerts and dashboard subscriptions. The model gets the rows
  as JSON, and the tool descriptions tell it how the rows are laid out.

  An output holds the columns of each row, the TaskRun of the row with the name of its question, dashboard or
  database, and the `task_details` as the task stored them, also error messages and their `ex-data`. Each of the
  configured values of [[secret-values]] in the `task_details` shows as `[redacted]`, and the stack
  trace is left out. [[metabase-enterprise.metabot.doctor.redact]] tells which data is not redacted, and why."
  (:require
   [clojure.string :as str]
   [clojure.walk :as walk]
   [java-time.api :as t]
   [metabase-enterprise.metabot.doctor.tools.common :as doctor.common]
   [metabase.channel.core :as channel]
   [metabase.channel.settings :as channel.settings]
   [metabase.metabot.tools.core :as tools]
   [metabase.task-history.core :as task-history]
   [metabase.util.json :as json]
   [metabase.util.malli :as mu])
  (:import
   (java.net URL URLDecoder URLEncoder)
   (java.nio.charset StandardCharsets)))

(set! *warn-on-reflection* true)

(def ^:private default-limit 20)

(def ^:private max-limit 100)

(def ^:private notification-tasks
  "The task names that the send of an alert or a dashboard subscription writes. The send of a system email, such as an
  invitation, writes them too, but with no run: [[notification-run-types]] leaves it out. The email about a refused
  Slack token is not left out: Slack refuses the token during a send, and the email gets the run of that send."
  ["notification-send" "channel-send"])

(def ^:private notification-run-types
  "The run types of the sends of alerts and dashboard subscriptions."
  #{"alert" "subscription"})

(def ^:private row-keys
  "The keys of a row that the output shows, in this order."
  [:id :task :status :started_at :ended_at :duration :db_id :run_id :run_type :entity_type :entity_id :entity_name
   :notification_id :task_details])

(defn- parse-time
  "The time of the `arg` named `arg-name`, or an exception that tells the model the form to use."
  [arg-name arg]
  (when arg
    (try
      (t/offset-date-time arg)
      (catch Exception _
        (throw (ex-info (str arg-name " is not a time with an offset, such as 2026-12-08T08:00:00Z: " arg)
                        {::bad-arg true}))))))

(defn- filters
  "The filters of [[task-history/matching-rows]] from the tool `args`. With no `run_type`, only the rows of runs of
  the `:default-run-types` match, when the tool adds them to `args`."
  [{run-id :run_id, run-type :run_type, entity-type :entity_type, entity-id :entity_id,
    notification-id :notification_id, :keys [task status hours since until default-run-types]}]
  ;; alert ids come from the notification table and subscription ids from the pulse table, so one id can name both
  (when (and notification-id (not (notification-run-types run-type)))
    (throw (ex-info (str "Give run_type alert or subscription with notification_id: an alert and a subscription can "
                         "have the same id.")
                    {::bad-arg true})))
  (when (some str/blank? task)
    (throw (ex-info "A task name in task is blank. Leave task out to read the rows of all tasks." {::bad-arg true})))
  (let [since (parse-time "since" since)
        hours (when hours (t/minus (t/offset-date-time) (t/hours hours)))]
    {:tasks           (some-> task set)
     :status          (some-> status keyword)
     :since           (if (and since hours) (t/max since hours) (or since hours))
     :until           (parse-time "until" until)
     :run-id          run-id
     :run-types       (some->> (if run-type [run-type] default-run-types) (into #{} (map keyword)))
     :entity-type     (some-> entity-type keyword)
     :entity-id       entity-id
     :notification-id notification-id}))

(defn- url-secrets
  "The parts of a webhook `url` that the doctor replaces in error texts: the URL and its user info. The host
  stays, as `notification_channels` also shows it."
  [url]
  (let [^URL parsed (doctor.common/parse-url url)]
    (cons url (when-let [user-info (some-> parsed .getUserInfo)]
                [user-info (URLDecoder/decode user-info StandardCharsets/UTF_8)]))))

(defn- auth-info-values
  "The strings and the numbers, as text, anywhere in the webhook `auth-info`, and the URL-encoded form of each that is
  different. The API stores only string values, but a webhook saved by an older version can hold a number or a nested
  map. The send puts a `query-param` auth value URL-encoded in the URL, and the receiver can quote it in its error."
  [auth-info]
  (distinct
   (for [value   (tree-seq coll? #(if (map? %) (vals %) (seq %)) auth-info)
         :when   (or (string? value) (number? value))
         variant [(str value) (URLEncoder/encode (str value) StandardCharsets/UTF_8)]]
     variant)))

(mu/defn- secret-values :- [:vector :string]
  "The configured values that error texts can quote and that the doctor does not show: the SMTP user and password, also
  those of the custom SMTP server of Metabase Cloud, the Slack app token, and the [[url-secrets]] and the
  [[auth-info-values]] of each webhook. It keeps only strings."
  []
  ;; not the SMTP host: `notification_channels` shows it
  (filterv
   string?
   (concat
    [(channel.settings/email-smtp-username) (channel.settings/email-smtp-password)
     (channel.settings/email-smtp-username-override) (channel.settings/email-smtp-password-override)
     (channel.settings/unobfuscated-slack-app-token)]
    (for [{channel-type :type :keys [details]} (channel/channels)
          :when (= :channel/http channel-type)
          value (concat (url-secrets (:url details))
                        (when (map? (:auth-info details)) (auth-info-values (:auth-info details))))]
      value))))

(defn- row-json
  "One row as a line of JSON, with each string of its `task_details` put through `redactor`, and with no stack trace and
  no nil value."
  [redactor row]
  (let [row (update row :task_details #(walk/postwalk (fn [x] (if (string? x) (redactor x) x))
                                                      (dissoc % :stacktrace)))]
    ;; `apply array-map` keeps the order at any size; `into` makes a hash map past 8 entries
    (json/encode (apply array-map (mapcat (fn [k] (when (some? (get row k)) [k (get row k)])) row-keys)))))

(defn- rows-text
  "The rows that match the tool `args`, as text for the model."
  [args]
  (let [limit                (min max-limit (or (:limit args) default-limit))
        {:keys [total rows]} (task-history/matching-rows (filters args) limit)]
    (if (zero? total)
      (str "No rows match. The task names in the task history: " (str/join ", " (task-history/unique-tasks)) ".")
      (let [redactor (doctor.common/redactor (secret-values))]
        (str/join
         "\n"
         (concat
          [(str total " rows match. The newest " (count rows) " follow, newest first, one JSON object per line:")]
          (map #(row-json redactor %) rows)
          [(str "In task_details, each configured SMTP user and password, Slack app token, and webhook URL, user "
                "info and auth info value shows as [redacted]. A part of such a value, for example the token in the "
                "path of a webhook URL, is not replaced. The stack traces are left out.")]))))))

(defn- output
  "The tool result for `args`: the rows, or the error of an argument that cannot be read."
  [args]
  (try
    (doctor.common/tool-output (rows-text args))
    (catch clojure.lang.ExceptionInfo e
      (if (::bad-arg (ex-data e))
        (doctor.common/tool-output (ex-message e))
        (throw e)))))

(def ^:private filter-args
  "The arguments of both tools, but `task`."
  [[:status {:optional true}
    [:maybe [:enum {:description "Only rows with this status."} "started" "success" "failed" "unknown"]]]
   [:hours {:optional true}
    [:maybe [:int {:min 1, :description "Only rows that started in the last this many hours."}]]]
   [:since {:optional true}
    [:maybe [:string {:description "Only rows that started at this time or later, such as 2026-12-08T08:00:00Z."}]]]
   [:until {:optional true}
    [:maybe [:string {:description "Only rows that started before this time, such as 2026-12-08T09:00:00Z."}]]]
   [:run_id {:optional true}
    [:maybe [:int {:min 1, :description "Only the rows of this run."}]]]
   [:run_type {:optional true}
    [:maybe (into [:enum {:description "Only the rows of runs of this type."}] (sort (map name task-history/run-types)))]]
   [:entity_type {:optional true}
    [:maybe (into [:enum {:description "Only the rows of runs for this kind of entity. A card is a question."}]
                  (sort (map name task-history/entity-types)))]]
   [:entity_id {:optional true}
    [:maybe [:int {:min 1, :description "Only the rows of runs for the entity with this id. Give entity_type too."}]]]
   [:notification_id {:optional true}
    [:maybe [:int {:min 1, :description (str "Only the rows of runs of the alert or subscription with this id. Give "
                                             "run_type alert or subscription too. The run of a test send of a "
                                             "subscription has no id, and the run of a scheduled send from an older "
                                             "Metabase version can have none: find these by entity_type and "
                                             "entity_id.")}]]]
   [:limit {:optional true}
    [:maybe [:int {:min 1, :max max-limit, :description (str "The most rows to give, newest first. Default "
                                                             default-limit ".")}]]]])

(def ^:private rows-description
  (str "Each row is one run of a task; a failed row has its error in task_details.message and task_details.ex-data. "
       "Rows of one scheduled run share run_id. The output starts with the count of matching rows: narrow the filters "
       "when it is more than you got. To read the log lines that the task of a row kept, call read_task_logs with "
       "the id of the row."))

(defrecord TaskHistoryTool []
  tools/Tool
  (declaration [_]
    {:name        "task_history"
     :description (str "Read the rows that Metabase writes for its background tasks, such as syncs, scans and "
                       "model cache refreshes. " rows-description " When no row matches, it lists the task names. For "
                       "the sends of alerts and subscriptions, call notification_task_history.")
     :scope       doctor.common/agent-doctor-read
     :args        (into [:map {:closed true}
                         [:task {:optional true}
                          [:maybe [:sequential {:description "Only the rows of these task names."} :string]]]]
                        filter-args)})
  (handle [_ args _ctx]
    (output args)))

(def task-history-tool
  "The `task_history` tool."
  (->TaskHistoryTool))

(defrecord NotificationTaskHistoryTool []
  tools/Tool
  (declaration [_]
    {:name        "notification_task_history"
     :description (str "Read the task history rows of the sends of alerts and dashboard subscriptions. The "
                       "sends of system emails, such as invitations, are only in task_history, but for one: when Slack "
                       "refuses the app token, the run of that send also has the rows of the email that tells the "
                       "admins, with the notification_type notification/system-event. Their success is not a success "
                       "of the alert or subscription. "
                       rows-description
                       " A send of an alert has one notification-send row, and a send of a subscription has one for "
                       "each of its channels; when messages failed, its "
                       "task_details.ex-data.failed-handlers lists them. Each message that Metabase tried to deliver "
                       "has a channel-send row in the same run, so a failed handler with no channel-send row failed "
                       "before the send. A success means the channel accepted the message, not that it arrived: with "
                       "no SMTP host, an email channel-send shows success although no email went out. With no Slack "
                       "app token, an alert with a chart or a table for Slack fails with \"Slack is not connected: "
                       "no Slack app token is set\", and a dashboard subscription, or an alert of text only, shows "
                       "success although nothing went out. notification_channels shows both. Errors outside one send "
                       "show only in read_logs, namespace metabase.notification.")
     :scope       doctor.common/agent-doctor-read
     :args        (into [:map {:closed true}] filter-args)})
  (handle [_ args _ctx]
    (output (assoc args :task notification-tasks :default-run-types notification-run-types))))

(def notification-task-history-tool
  "The `notification_task_history` tool."
  (->NotificationTaskHistoryTool))

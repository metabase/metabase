(ns metabase-enterprise.metabot.doctor.tools.logs
  "The doctor tools that read logs:
  - `read_logs` reads the recent logs of this Metabase node from the in-memory log buffer of [[metabase.logger.core]].
    It filters them here on the server, and returns at most [[max-entries]] events.
  - `read_task_logs` reads the log lines that one task history row keeps, from any node, with the same limits. It hides
    the configured secrets that the `task_history` tool hides in the same row.

  Their output holds log messages and the stack traces of their exceptions, as the buffer or the task history row
  keeps them. A log message can hold data of the instance, for example a table name, a query, a setting value or a
  driver error. A driver error can quote a password, and a request log line can hold an embedding token. The tools
  redact them as each tool does, and their text filter searches the redacted text, so that a search cannot tell that a
  secret is in the logs.
  [[metabase-enterprise.metabot.doctor.redact]] tells which data is not redacted, and why."
  (:require
   [clojure.string :as str]
   [java-time.api :as t]
   [metabase-enterprise.metabot.doctor.redact :as redact]
   [metabase-enterprise.metabot.doctor.tools.common :as doctor.common]
   [metabase.config.core :as config]
   [metabase.logger.core :as logger]
   [metabase.metabot.tools.core :as tools]
   [metabase.task-history.core :as task-history]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]])
  (:import
   (java.util.regex Pattern)
   (org.apache.logging.log4j Level)))

(set! *warn-on-reflection* true)

(def ^:private max-entries
  "How many matching events a log tool returns at most."
  50)

(def ^:private max-output-chars
  "How many characters of events a log tool returns at most."
  30000)

(defn- log-level-presets
  "The display names of the presets of the Log levels page, in the locale of the user, as `GET /api/logger/presets`
  gives them."
  []
  ;; the same msgids as `metabase.logger.rest.api/presets`, so the same translations; a test checks that they match
  [(tru "Sync issue troubleshooting") (tru "Linked filters troubleshooting") (tru "Serialization troubleshooting")])

;; a test checks that this path matches the route `monitorLogLevels` of `metabase/urls/monitor.ts`
(def ^:private log-levels-path
  "The path of the Log levels page."
  "/monitor/logs/levels")

(defn- min-level-pred
  "A predicate that is true for an event at `level` or more severe."
  [level]
  (let [min-level (Level/toLevel ^String level)]
    (fn [{event-level :level}] (.isMoreSpecificThan ^Level event-level min-level))))

(defn- since-pred
  "A predicate that is true for an event of the last `minutes` minutes."
  [minutes]
  (let [since (t/minus (t/instant) (t/minutes minutes))]
    (fn [{:keys [timestamp]}] (not (t/before? (t/instant timestamp) since)))))

(defn- event-text
  "The message and the exception lines of an event, the text that the text filter searches."
  [{:keys [msg exception]}]
  (str/join "\n" (cons msg exception)))

(defn- text-pred
  "A predicate that is true for an event whose message or exception holds `text`, in any case, after the redaction:
  `redacted-text` gives the redacted [[event-text]] of an event. The search after the redaction keeps a search from
  finding a secret. Unless a match of `text` can hold a part of what the redaction adds
  ([[redact/match-can-hold-marker?]]), the predicate first searches the text before the redaction: that is fast, and
  it keeps the redaction from running on each event of the buffer. Such a `text`, as a tool output showed it, for
  example `redacted] refused`, can match only after the redaction, so then each event is redacted."
  [text redacted-text]
  ;; a case-insensitive pattern, so the search makes no lower-case copy of each event
  (let [pattern          (re-pattern (str "(?iu)" (Pattern/quote text)))
        can-hold-marker? (redact/match-can-hold-marker? text)]
    (fn [event]
      (boolean (and (or can-hold-marker? (re-find pattern (event-text event)))
                    (re-find pattern (redacted-text event)))))))

(defn- namespace-pred
  "A predicate that is true for an event of the namespace `ns-name` or of a namespace under it. It compares whole name
  parts, so `metabase.task` does not match `metabase.task-history`."
  [ns-name]
  (fn [{:keys [fqns]}]
    (logger/ns-under? ns-name fqns)))

(defn- database-pred
  "A predicate that is true for an event whose log context names the database with `database-id`, as its `db-id` or
  as its `destination-db-id`. Connection tests, syncs and queries set `db-id`, through
  [[metabase.driver.util/with-database-log-context]]. A query that database routing sent to a destination database
  also has `destination-db-id`."
  [database-id]
  (let [database-id (str database-id)]
    (fn [{:keys [context]}]
      (or (= database-id (get context "db-id"))
          (= database-id (get context "destination-db-id"))))))

(defn- filters
  "A pair of a predicate and its description for each filter of `args` that the call gives. A namespace with no name
  part, for example only dots, is no filter. The text filter searches the text that `redacted-text` gives. It is the
  last filter, as it is the slowest. Its description does not quote the text: a quoted text that showed as
  `[redacted]` would tell that it is a secret."
  [{:keys [level minutes text], ns-name :namespace, database-id :database_id} redacted-text]
  (let [ns-name (some-> ns-name str/trim (str/replace #"\.+$" ""))]
    (cond-> []
      level
      (conj [(min-level-pred level) (str "level " (u/upper-case-en level) " and above")])

      minutes
      (conj [(since-pred minutes) (str "the last " minutes " minutes")])

      (not (str/blank? ns-name))
      (conj [(namespace-pred ns-name) (str "namespace " ns-name " and the namespaces under it")])

      database-id
      (conj [(database-pred database-id) (str "database " database-id)])

      (not (str/blank? text))
      (conj [(text-pred text redacted-text) "the text of the call"]))))

(defn- coverage-lines
  "What the buffer of this node covers: the node, the time range, and the levels that it records. `snapshot` is what
  [[logger/buffer-snapshot]] gives."
  [{:keys [events dropped max-chars], buffer-max-entries :max-entries}]
  [(str "Logs of this Metabase node only (process " config/local-process-uuid "). Each node of a cluster keeps its "
        "own logs, and another call can reach another node.")
   (if (seq events)
     (str "The buffer holds " (count events) " events, from " (:timestamp (last events)) " to "
          (:timestamp (first events)) ". "
          (if (pos? dropped)
            (str "Older events went out of the buffer, which keeps at most " buffer-max-entries " events and "
                 max-chars " characters of messages and stack traces.")
            "It holds each event since this node started."))
     "The buffer holds no events.")
   ;; the name of the Level object, so a custom Log4j level shows too
   (str "The metabase logger records " (.getLevel (logger/effective-ns-logger 'metabase)) " and above. "
        "A namespace can have a level of its own. An admin sets levels on the Log levels page (" log-levels-path "), "
        "which has the presets " (str/join ", " (map #(str "\"" % "\"") (log-level-presets))) ".")])

(defn- context-text
  "The log context of an event as text, for example ` [db-id=\"1\" db-name=\"Sample Database\"]`, or an empty string
  when it has none. Each value is a quoted string with escapes, so it cannot hold a line break."
  [context]
  (if (seq context)
    (str " [" (str/join " " (map (fn [[k v]] (str k "=" (pr-str v))) (sort-by key context))) "]")
    ""))

(defn- event-lines
  "An event as text: its timestamp, level, logger, log context and message on the first line. The next lines are the
  other lines of its message and the lines of its exception, each with an indent of two spaces. The message and the
  exception are the text that `redacted-text` gives, the same text that the text filter searches, so a search for a
  text of the message or the exception in the output finds its event. The text splits at each line end with
  [[logger/text-lines]], and each line after the first gets the indent. So only the first line of an event starts
  with a timestamp, and a log message cannot look like a line of the tool output."
  [redacted-text {:keys [timestamp level fqns context], :as event}]
  (let [[first-line & other-lines] (logger/text-lines (str timestamp " " level " " fqns (context-text context) ": "
                                                           (redacted-text event)))]
    (str/join "\n" (cons first-line (map #(str "  " %) other-lines)))))

(defn- shown-events
  "The newest of `matches` (newest first) that fit in [[max-entries]] events and [[max-output-chars]] characters,
  oldest first, each as [[event-lines]] with `redacted-text`. It always keeps the newest match, cut to
  [[max-output-chars]] characters."
  [matches redacted-text]
  (let [texts  (map (partial event-lines redacted-text) (take max-entries matches))
        fitted (count (take-while #(<= % max-output-chars) (reductions + (map count texts))))]
    (if (zero? fitted)
      ;; the newest event alone is too long; the `...` right after the cut lets the redaction find the start of a
      ;; secret there
      [(str (subs (first texts) 0 max-output-chars) "...\n  the rest of this event is cut")]
      (reverse (take fitted texts)))))

(defn- match-count-line
  "The line that tells how many events match and how many the output shows."
  [match-count shown-count]
  (cond
    (zero? match-count)          "No event matches."
    (< shown-count match-count)  (str match-count " events match. These are the newest " shown-count
                                      ", oldest first. Narrow the filters to see others.")
    (= 1 match-count)            "1 event matches."
    :else                        (str match-count " events match, oldest first.")))

(defn- filtered-lines
  "The lines for the events of `events` (newest first) that match all filters of `args`: the filters, how many events
  match, and the newest of them, oldest first. The text filter and the shown events use the text after `redact-text`.
  Each event is redacted once."
  [events args redact-text]
  (let [redacted-text (memoize (comp redact-text event-text))
        active        (filters args redacted-text)
        matches       (filterv (fn [event] (every? (fn [[pred]] (pred event)) active)) events)
        shown         (shown-events matches redacted-text)]
    (concat [(str "Filters: " (if (seq active) (str/join ", " (map second active)) "none"))
             (match-count-line (count matches) (count shown))]
            shown)))

(defn- logs-text
  "The events of the log buffer `snapshot` that match all filters of `args`, with what the buffer covers, as text for
  the model. `snapshot` is what [[logger/buffer-snapshot]] gives. The text filter searches the events after
  `redact-text`. Each event is redacted once, and the filter and the output use that text."
  [{:keys [events], :as snapshot} args redact-text]
  (str/join "\n" (concat (coverage-lines snapshot) (filtered-lines events args redact-text))))

(def ^:private namespace-arg
  "The `namespace` argument of the log tools."
  [:namespace {:optional true}
   [:maybe [:string {:description (str "Only events of this namespace and of the namespaces under it, for example "
                                       "'metabase.sync'. It compares whole name parts: 'metabase.task' does not "
                                       "match 'metabase.task-history'.")}]]])

(def ^:private text-arg
  "The `text` argument of the log tools."
  [:text {:optional true}
   [:maybe [:string {:description (str "Only events whose message or stack trace holds this text, in any case. It "
                                       "searches the text as the output shows it, with each stored secret as "
                                       "[redacted], so a search for a secret finds no event: search for another part "
                                       "of the message.")}]]])

(defrecord ReadLogsTool []
  tools/Tool
  (declaration [_]
    {:name        "read_logs"
     :description (str "Read the recent logs of this Metabase node from its in-memory buffer. It returns the newest "
                       "events that match all filters, oldest first: at most " max-entries " events and about "
                       max-output-chars " characters of events. Each event starts with a line that has its "
                       "timestamp, level, logger, its log context in brackets when it has one, and its message. The "
                       "log context of most connection tests, syncs and queries names the database as db-id and "
                       "db-name. The connection test of a database that is not saved yet has only db-name. The other "
                       "lines of the event have an indent: the rest of the message, and the stack trace of its "
                       "exception: the outer exception, its innermost cause and the causes nearest to it, each with "
                       "its 'Caused by:' line. The buffer cuts long messages, long lines and long stack traces, and "
                       "marks each cut with '...'. The output says which node, which time range and which levels the "
                       "buffer covers. Call it with filters, for example level 'error' and the last 30 minutes, and "
                       "again after the admin reproduces the problem.")
     :scope       doctor.common/agent-doctor-read
     :args        [:map {:closed true}
                   [:level {:optional true}
                    [:maybe (into [:enum {:description "Only events at this level or more severe."}]
                                  (comp (remove #{:off :fatal}) (map name))
                                  logger/levels)]]
                   [:minutes {:optional true}
                    [:maybe [:int {:min         1
                                   :max         1440
                                   :description "Only events of the last N minutes, for example 30."}]]]
                   namespace-arg
                   text-arg
                   [:database_id {:optional true}
                    [:maybe [:int {:min 1, :description (str "Only events whose log context has this id as db-id or "
                                                             "as destination-db-id: the events of a connection test, "
                                                             "a sync or a query of this database. With database "
                                                             "routing, the events of a query have the router "
                                                             "database as db-id and the destination database that "
                                                             "the query ran on as destination-db-id, so the id of "
                                                             "each of the two finds them. The event of a query "
                                                             "timeout has only the router database. Other events "
                                                             "about the database, for example a request log line, "
                                                             "have no db-id, so read also without this filter.")}]]]]})
  (handle [_ args _ctx]
    (let [redact-text (redact/instance-redactor)]
      (doctor.common/tool-output redact-text (logs-text (logger/buffer-snapshot) args redact-text)))))

(def read-logs-tool
  "The `read_logs` tool."
  (->ReadLogsTool))

;;; ------------------------------------------------ read_task_logs -------------------------------------------------

(def ^:private task-log-levels
  "The levels that `read_task_logs` filters at, from the least severe. A row keeps lines at INFO, WARN, ERROR and
  FATAL, and no DEBUG line. Level error also shows FATAL lines."
  ["info" "warn" "error"])

(defn- task-events
  "The kept log lines of `logs`, the logs of a task history row, as events of the log buffer: newest first, with each
  level as a Log4j `Level`. The truncation entry is not a log line, so it is not an event."
  [logs]
  ;; a row keeps its lines oldest first
  (->> (remove :trunc logs)
       reverse
       (map (fn [entry]
              (update entry :level #(Level/toLevel ^String (name %)))))))

(defn- dropped-lines-line
  "The line that tells how many older log lines the row with the truncation entry `trunc` does not keep, at each level,
  or nil when it keeps all its lines. Each step of a sync operation keeps its own newest lines in its own row, so for a
  task on the database `db-id` the line also tells how to find these rows."
  [{:keys [levels]} db-id]
  (when (seq levels)
    (str (reduce + (vals levels)) " older log lines of this task are not kept ("
         (str/join ", " (for [[level n] (sort-by (comp - val) levels)]
                          (str n " " (u/upper-case-en (name level)))))
         ")."
         (when db-id
           (str " If this task is a sync operation, the row of one of its steps can still have them: find the steps "
                "with task_history, entity_type database and entity_id " db-id ", since the start of this task.")))))

(defn- no-logs-line
  "The line that tells why the task history row with `status` and `logs` has no log lines, or nil when it stored its
  lines, also when it stored none because the task logged nothing.
  - A task stores its log lines only when it ends, so a `:started` row has none. The row stays `:started` when its node
    stops: for about an hour when it has a run, and for good when it has none, as a `persist-refresh` row.
  - A cleanup job sets a row to `:unknown` when the node of its run stopped, and also when the run started more than 24
    hours ago and still goes on.
  - The `logs` of an ended row are nil when the row is older than the column, or when the code that ran the task does
    not store them."
  [status logs]
  (let [read-instead " Read the rows of its steps that ended, or call read_logs."]
    (case status
      :started (str "This task has no recorded end: it still runs, or the node that ran it stopped. So it has no log "
                    "lines." read-instead)
      :unknown (str "This task has no recorded end: the node that ran it stopped, or its run took more than 24 hours "
                    "and can still go on. So it has no log lines." read-instead)
      (when (nil? logs)
        "This row has no stored log lines, so it does not tell whether the task logged a warning or an error."))))

(defn- log-context-line
  "The line that tells which database the log lines of a task history row with `db-id` are about. The stored lines have
  no log context."
  [db-id]
  (str "These lines have no log context. "
       (if db-id
         (str "They all belong to this task, on database " db-id ".")
         "This task has no database, so a line shows a database only when its message names it.")))

(defn- task-header-lines
  "The lines that tell which task the task history row `row` is, and which log lines it covers."
  [{:keys [id task db_id status started_at ended_at logs]}]
  (let [node (some :process_uuid logs)]
    (concat
     [(str "Task " id ": " task (when db_id (str " of database " db_id)) ", " (name status)
           ", started " (doctor.common/format-time started_at)
           ;; the cleanup job sets the end time of an unknown row
           (if (= :unknown status) ", marked unknown " ", ended ") (doctor.common/format-time ended_at) ".")
      (str "A task keeps the last " task-history/max-captured-log-lines " log lines at level INFO and above that "
           "Metabase code logged while it ran, on the node that ran it" (when node (str " (process " node ")"))
           ". It stores them when it ends. A line below the level of its namespace at that time was not logged, so "
           "it is not kept. A sync operation also keeps the lines of its steps. The lines that Java libraries log "
           "directly, such as a JDBC driver or the connection pool, are not kept: read_logs can have them for a "
           "recent run on this node.")
      (log-context-line db_id)]
     (remove nil? [(no-logs-line status logs)
                   (dropped-lines-line (some :trunc logs) db_id)]))))

(defn- task-logs-text
  "The log lines of the task history row `row` that match all filters of `args`, with what the row covers, as text for
  the model. `redact-text` hides the secrets in the events."
  [row args redact-text]
  (str/join "\n" (concat (task-header-lines row) (filtered-lines (task-events (:logs row)) args redact-text))))

(defn- task-logs-output
  "The output of `read_task_logs` for the task history row with `task-id` and the filters `args`, with the secrets
  in the events hidden by `redact-text`."
  [task-id args redact-text]
  (if-let [row (task-history/task-history-with-logs task-id)]
    (task-logs-text row args redact-text)
    (str "There is no task " task-id ". Call database_status, task_history or notification_task_history for task "
         "ids.")))

(defrecord ReadTaskLogsTool []
  tools/Tool
  (declaration [_]
    {:name        "read_task_logs"
     :description (str "Read the log lines that one task kept, by its task id from database_status or the id of a "
                       "row of task_history or notification_task_history. A task keeps the lines that Metabase code "
                       "logged while it ran, on the node that ran it, so they also cover other nodes and older runs "
                       "than read_logs. It does not keep the lines that Java libraries log directly, such as a JDBC "
                       "driver or the connection pool. A sync operation keeps the lines of its steps too, also of a "
                       "step that failed for one table while the sync says success. A task stores its lines when it "
                       "ends, so a task with no recorded end (status started or unknown) has none: it still runs, or "
                       "its node stopped. It returns the newest events that match all filters, oldest first: at "
                       "most " max-entries " events (a log line with its stack trace) and about " max-output-chars
                       " characters, in the format of read_logs but with no log context: the first line of the "
                       "output names the database of the task.")
     :scope       doctor.common/agent-doctor-read
     :args        [:map {:closed true}
                   [:task_id [:int {:min         1
                                    :description (str "The task id from database_status, or the id of a row of "
                                                      "task_history or notification_task_history.")}]]
                   [:level {:optional true}
                    [:maybe (into [:enum {:description "Only events at this level or more severe. The default is warn."}]
                                  task-log-levels)]]
                   namespace-arg
                   text-arg]})
  (handle [_ {:keys [task_id] :as args} _ctx]
    (let [redact-text (redact/instance-redactor)
          args        (update args :level #(or % "warn"))]
      (doctor.common/tool-output redact-text (task-logs-output task_id args redact-text)))))

(def read-task-logs-tool
  "The `read_task_logs` tool."
  (->ReadTaskLogsTool))

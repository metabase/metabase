(ns metabase-enterprise.metabot.doctor.tools.logs
  "The doctor tool that reads the recent logs of this Metabase node: `read_logs`. It reads the in-memory log buffer of
  [[metabase.logger.core]], filters it here on the server, and returns at most [[max-entries]] events.

  Its output holds log messages and the stack traces of their exceptions, as the buffer keeps them. A log message can
  hold data of the instance, for example a table name, a query, a setting value or a driver error. A driver error can
  quote a password.
  [[metabase-enterprise.metabot.doctor.redact]] tells which data is not redacted, and why."
  (:require
   [clojure.string :as str]
   [java-time.api :as t]
   [metabase-enterprise.metabot.doctor.tools.common :as doctor.common]
   [metabase.config.core :as config]
   [metabase.logger.core :as logger]
   [metabase.metabot.tools.core :as tools]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]])
  (:import
   (java.util.regex Pattern)
   (org.apache.logging.log4j Level)))

(set! *warn-on-reflection* true)

(def ^:private max-entries
  "How many matching events `read_logs` returns at most."
  50)

(def ^:private max-output-chars
  "How many characters of events `read_logs` returns at most."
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
  "A predicate that is true for an event whose message or exception holds `text`, in any case."
  [text]
  ;; a case-insensitive pattern, so the search makes no lower-case copy of each event
  (let [pattern (re-pattern (str "(?iu)" (Pattern/quote text)))]
    (fn [event] (boolean (re-find pattern (event-text event))))))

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
  part, for example only dots, is no filter."
  [{:keys [level minutes text], ns-name :namespace, database-id :database_id}]
  (let [ns-name (some-> ns-name str/trim (str/replace #"\.+$" ""))]
    (cond-> []
      level
      (conj [(min-level-pred level) (str "level " (u/upper-case-en level) " and above")])

      minutes
      (conj [(since-pred minutes) (str "the last " minutes " minutes")])

      (not (str/blank? ns-name))
      (conj [(namespace-pred ns-name) (str "namespace " ns-name " and the namespaces under it")])

      (not (str/blank? text))
      (conj [(text-pred text) (str "text \"" text "\"")])

      database-id
      (conj [(database-pred database-id) (str "database " database-id)]))))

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
  other lines of its message and the lines of its exception, each with an indent of two spaces. The message splits at
  each line end with [[logger/text-lines]], and [[logger/exception-lines]] gives lines with no line ends. So only the
  first line of an event starts with a timestamp, and a log message cannot look like a line of the tool output."
  [{:keys [timestamp level fqns context msg exception]}]
  (let [[first-line & other-lines] (logger/text-lines (str timestamp " " level " " fqns (context-text context) ": "
                                                           msg))]
    (str/join "\n" (cons first-line (map #(str "  " %) (concat other-lines exception))))))

(defn- cut-text
  "`text` cut to [[max-output-chars]] characters, with a last line that tells that it is cut."
  [text]
  (if (> (count text) max-output-chars)
    (str (subs text 0 max-output-chars) "\n  ... the rest of this event is cut")
    text))

(defn- shown-events
  "The newest of `matches` (newest first) that fit in [[max-entries]] events and [[max-output-chars]] characters,
  oldest first. It always keeps the newest match, cut to [[max-output-chars]] characters."
  [matches]
  (let [texts  (map event-lines (take max-entries matches))
        fitted (count (take-while #(<= % max-output-chars) (reductions + (map count texts))))]
    (reverse (if (zero? fitted)
               (map cut-text (take 1 texts))
               (take fitted texts)))))

(defn- match-count-line
  "The line that tells how many events match and how many the output shows."
  [match-count shown-count]
  (cond
    (zero? match-count)          "No event matches."
    (< shown-count match-count)  (str match-count " events match. These are the newest " shown-count
                                      ", oldest first. Narrow the filters to see others.")
    (= 1 match-count)            "1 event matches."
    :else                        (str match-count " events match, oldest first.")))

(defn- logs-text
  "The events of the log buffer `snapshot` that match all filters of `args`, with what the buffer covers, as text for
  the model. `snapshot` is what [[logger/buffer-snapshot]] gives."
  [{:keys [events], :as snapshot} args]
  (let [active  (filters args)
        matches (filterv (fn [event] (every? (fn [[pred]] (pred event)) active)) events)
        shown   (shown-events matches)]
    (str/join "\n" (concat (coverage-lines snapshot)
                           [(str "Filters: " (if (seq active) (str/join ", " (map second active)) "none"))
                            (match-count-line (count matches) (count shown))]
                           shown))))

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
                   [:namespace {:optional true}
                    [:maybe [:string {:description (str "Only events of this namespace and of the namespaces "
                                                        "under it, for example 'metabase.sync'. It compares whole "
                                                        "name parts: 'metabase.task' does not match "
                                                        "'metabase.task-history'.")}]]]
                   [:text {:optional true}
                    [:maybe [:string {:description (str "Only events whose message or stack trace holds this text, "
                                                        "in any case.")}]]]
                   [:database_id {:optional true}
                    [:maybe [:int {:min 1, :description (str "Only events whose log context has this id as db-id or "
                                                             "as destination-db-id: the events of a connection test, "
                                                             "a sync or a query of this database. With database "
                                                             "routing, the events of a query have the router "
                                                             "database as db-id and the destination database that "
                                                             "the query ran on as destination-db-id, so the id of "
                                                             "each of the two finds them. Other events about the "
                                                             "database, for example a request log line, have no "
                                                             "db-id, so read also without this filter.")}]]]]})
  (handle [_ args _ctx]
    (doctor.common/tool-output (logs-text (logger/buffer-snapshot) args))))

(def read-logs-tool
  "The `read_logs` tool."
  (->ReadLogsTool))

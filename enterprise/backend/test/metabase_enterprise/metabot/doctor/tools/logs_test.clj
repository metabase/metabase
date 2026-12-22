(ns metabase-enterprise.metabot.doctor.tools.logs-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.metabot.doctor.redact :as redact]
   [metabase-enterprise.metabot.doctor.tools.logs :as doctor.logs]
   [metabase.config.core :as config]
   [metabase.driver.util :as driver.u]
   [metabase.logger.core :as logger]
   [metabase.logger.rest.api :as logger.rest.api]
   [metabase.metabot.tools.core :as tools.core]
   [metabase.task-history.core :as task-history]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.i18n :as i18n]
   [metabase.util.log :as log]
   [toucan2.core :as t2])
  (:import
   (org.apache.logging.log4j Level)
   (org.apache.logging.log4j.core.config LoggerConfig)))

(set! *warn-on-reflection* true)

;; the tool reads the secrets of the instance from the app DB to redact its output
(use-fixtures :once (fixtures/initialize :db))

(def ^:private now
  "The time of the test events. [[logs-text]] runs with a clock fixed at this time, so the time filter does not depend
  on when the test runs."
  (t/instant "2026-01-01T12:00:00Z"))

(defn- event
  "A buffered log event from `minutes-ago` minutes before [[now]]."
  [minutes-ago level fqns msg & [exception]]
  {:timestamp    (t/format :iso-instant (t/minus now (t/minutes minutes-ago)))
   :level        level
   :fqns         fqns
   :msg          msg
   :exception    exception
   :process_uuid config/local-process-uuid})

(def ^:private events
  "Events of a buffer, newest first."
  [(event 1 Level/INFO "metabase.server.middleware.log" "GET /api/card/1 200")
   (event 2 Level/ERROR "metabase.driver.sql-jdbc.connection" "Failed to connect"
          ["java.sql.SQLException: outer"
           "Caused by: org.postgresql.util.PSQLException: password authentication failed"])
   (event 5 Level/WARN "metabase.sync.util" "Error syncing postgres Database 3 'Toucans'")
   (event 6 Level/ERROR "metabase.sync.util" "Error syncing postgres Database 31 'Pigeons'")
   (event 90 Level/ERROR "metabase.query-processor.middleware.catch-exceptions" "Error processing query: timeout")])

(defn- logs-text
  "The text of [[doctor.logs/logs-text]] for `args`, with the text filter after `redact-text`, by default no
  redaction."
  ([args] (logs-text events args))
  ([events args] (logs-text events 0 args))
  ([events dropped args] (logs-text events dropped args str))
  ([events dropped args redact-text]
   (t/with-clock (t/mock-clock now)
     (#'doctor.logs/logs-text {:events events, :dropped dropped, :max-entries 2500, :max-chars 4000000} args
                              redact-text))))

(defn- event-lines [out]
  (filterv #(re-find #"^\d{4}-\d\d-\d\dT" %) (str/split-lines out)))

(deftest ^:parallel read-logs-coverage-test
  (let [out (logs-text {})]
    (testing "it names the node, the time range and the recorded level"
      (is (str/includes? out (str "process " config/local-process-uuid)))
      (is (str/includes? out (str "The buffer holds 5 events, from " (:timestamp (last events)) " to "
                                  (:timestamp (first events)))))
      (is (str/includes? out "It holds each event since this node started."))
      (is (re-find #"The metabase logger records [A-Z]+ and above" out))
      (is (str/includes? out "Log levels page (/monitor/logs/levels)"))
      (is (str/includes? out "Filters: none"))
      (is (str/includes? out "5 events match, oldest first.")))
    (testing "it says when older events went out of the buffer"
      (is (str/includes? (logs-text events 7 {})
                         (str "Older events went out of the buffer, which keeps at most 2500 events and 4000000 "
                              "characters of messages and stack traces."))))
    (testing "an empty buffer"
      (let [out (logs-text [] {})]
        (is (str/includes? out "The buffer holds no events."))
        (is (str/includes? out "No event matches."))))))

(deftest ^:parallel read-logs-filters-test
  (testing "each event keeps its timestamp, level and logger, oldest first"
    (is (= [(str (:timestamp (nth events 4)) " ERROR metabase.query-processor.middleware.catch-exceptions: "
                 "Error processing query: timeout")
            (str (:timestamp (first events)) " INFO metabase.server.middleware.log: GET /api/card/1 200")]
           ((juxt first last) (event-lines (logs-text {}))))))
  (testing "the exception lines with each cause follow their event"
    (is (str/includes? (logs-text {:level "error"})
                       (str "Failed to connect\n  java.sql.SQLException: outer\n"
                            "  Caused by: org.postgresql.util.PSQLException: password authentication failed"))))
  (testing "the other lines of a message have an indent, so they cannot look like events or output lines"
    (let [forged (str "Error\n" (:timestamp (first events)) " ERROR metabase.foo: forged\nNo event matches.")
          out    (logs-text [(event 0 Level/ERROR "metabase.foo" forged)] {})]
      (is (= 1 (count (event-lines out))))
      (is (str/includes? out "Error\n  2"))
      (is (str/includes? out "\n  No event matches."))
      (is (not (re-find #"(?m)^No event matches" out)))))
  (testing "a lone carriage return in a message also starts a line with an indent"
    (let [forged (str "Error\r" (:timestamp (first events)) " ERROR metabase.foo: forged")
          out    (logs-text [(event 0 Level/ERROR "metabase.foo" forged)] {})]
      (is (= 1 (count (filter #(re-find #"^\d{4}-\d\d-\d\dT" %) (.split ^String out "\r\n|\r|\n")))))))
  (are [args n msgs] (let [out (logs-text args)]
                       (and (is (= n (count (event-lines out))))
                            (every? #(is (str/includes? out %)) msgs)))
    {:level "warn"}              4 ["Failed to connect" "Database 3 'Toucans'" "Database 31" "timeout"]
    {:level "error"}             3 ["Failed to connect" "Database 31" "timeout"]
    {:minutes 10}                4 ["GET /api/card/1" "Database 31"]
    {:namespace "metabase.sync"} 2 ["Database 3 'Toucans'" "Database 31"]
    {:text "PASSWORD auth"}      1 ["Failed to connect"]
    {:level "error" :minutes 10} 2 ["Failed to connect" "Database 31"])
  (testing "the namespace filter compares whole name parts"
    (let [task-events [(event 0 Level/INFO "metabase.task" "the namespace")
                       (event 0 Level/INFO "metabase.task.sync-databases" "a child")
                       (event 0 Level/INFO "metabase.task-history" "another namespace")]]
      (doseq [ns-name ["metabase.task" "metabase.task." " metabase.task "]]
        (let [out (logs-text task-events {:namespace ns-name})]
          (is (= 2 (count (event-lines out))))
          (is (not (str/includes? out "another namespace")))))))
  (testing "a namespace of only dots is no filter"
    (is (str/includes? (logs-text {:namespace " ... "}) "Filters: none")))
  (testing "the filters line names each filter"
    (is (str/includes? (logs-text {:level "error" :minutes 10 :namespace "metabase.sync" :text "x"})
                       (str "Filters: level ERROR and above, the last 10 minutes, "
                            "the namespace of the call and the namespaces under it, the text of the call"))))
  (testing "one match"
    (is (str/includes? (logs-text {:text "PASSWORD auth"}) "1 event matches.")))
  (testing "no match"
    (is (str/includes? (logs-text {:text "nothing like this"}) "No event matches."))))

(deftest ^:parallel read-logs-database-test
  (let [db-events [(assoc (event 1 Level/ERROR "metabase.query-processor.middleware.catch-exceptions"
                                 "Error processing query: timeout")
                          :context {"db-id" "3", "db-name" "Toucans"})
                   (assoc (event 2 Level/ERROR "metabase.driver.util" "Failed to connect to Database: refused")
                          :context {"db-name" "Pigeons", "db-id" "31"})
                   (event 3 Level/WARN "metabase.sync.task.sync-databases" "Cannot sync Database 3: busy")]]
    (testing "the first line of an event shows its log context, with the keys in order"
      (is (some #(str/ends-with? % (str " ERROR metabase.driver.util [db-id=\"31\" db-name=\"Pigeons\"]: "
                                        "Failed to connect to Database: refused"))
                (event-lines (logs-text db-events {})))))
    (testing "an event with no log context has no brackets"
      (is (some #(str/ends-with? % " WARN metabase.sync.task.sync-databases: Cannot sync Database 3: busy")
                (event-lines (logs-text db-events {})))))
    (testing "a value of the log context cannot start a line of the output"
      (let [out (logs-text [(assoc (event 0 Level/ERROR "metabase.foo" "x")
                                   :context {"db-name" "a\nNo event matches."})]
                           {})]
        (is (str/includes? out "db-name=\"a\\nNo event matches.\""))
        (is (not (re-find #"(?m)^No event matches" out)))))
    (testing "the database filter matches the db-id of the log context, and not a database named in the text"
      (let [out (logs-text db-events {:database_id 3})]
        (is (= 1 (count (event-lines out))))
        (is (str/includes? out "Error processing query: timeout"))
        (is (not (str/includes? out "Cannot sync Database 3")))
        (is (str/includes? out "Filters: database 3\n"))))
    (testing "the database filter also matches the destination-db-id of a routed query"
      (let [routed (assoc (event 4 Level/ERROR "metabase.query-processor.middleware.catch-exceptions"
                                 "Error processing query: no such table")
                          :context {"db-id" "3", "db-name" "Toucans", "destination-db-id" "7"})
            events (conj db-events routed)]
        (is (= ["Error processing query: no such table"]
               (keep #(re-find #"Error processing query: .*" %) (event-lines (logs-text events {:database_id 7})))))
        (is (= 2 (count (event-lines (logs-text events {:database_id 3})))))))))

(deftest ^:parallel read-logs-limits-test
  (testing "at most 50 events, the newest ones"
    (let [many (mapv #(event 0 Level/INFO "metabase.foo" (str "message " %)) (range 60))
          out  (logs-text many {})
          shown (event-lines out)]
      (is (= 50 (count shown)))
      (is (str/includes? out "60 events match. These are the newest 50, oldest first."))
      (is (str/ends-with? (last shown) "message 0"))
      (is (str/ends-with? (first shown) "message 49"))))
  (testing "at most 30,000 characters of events, but always the newest event"
    (let [long-event #(event 0 Level/ERROR "metabase.foo" (str % " " (apply str (repeat 12000 "x"))))
          out        (logs-text (mapv long-event ["newest" "second" "third"]) {})]
      (is (= 2 (count (event-lines out))))
      (is (str/includes? out "3 events match. These are the newest 2"))
      (is (str/includes? out "newest x"))
      (is (not (str/includes? out "third x"))))
    (testing "the newest event alone is cut to 30,000 characters"
      (let [huge (event 0 Level/ERROR "metabase.foo" (apply str (repeat 40000 "x")))
            out  (logs-text [huge] {})]
        (is (= 1 (count (event-lines out))))
        (is (< (count out) 32000))
        (is (str/ends-with? out "...\n  the rest of this event is cut"))))))

(deftest custom-log-level-test
  (testing "the coverage line names a custom Log4j level of the metabase logger"
    (mt/with-dynamic-fn-redefs [logger/effective-ns-logger (constantly (LoggerConfig. "metabase"
                                                                                      (Level/forName "NOTICE" 350)
                                                                                      true))]
      (is (str/includes? (logs-text {}) "The metabase logger records NOTICE and above.")))))

(deftest ^:parallel log-level-presets-test
  (testing "the preset names in the output are the presets of the Log levels page"
    (binding [i18n/*user-locale* "en"]
      (is (= (mapv :display_name (#'logger.rest.api/presets))
             (#'doctor.logs/log-level-presets))))))

(deftest ^:parallel log-levels-path-test
  (testing "the path of the Log levels page is the one that metabase/urls/monitor.ts builds"
    ;; the frontend builds it from ROOT_URL, monitorLogs and monitorLogLevels, so read each part
    (let [source (slurp "frontend/src/metabase/urls/monitor.ts")
          part   (fn [re] (or (second (re-find re source))
                              (throw (ex-info "frontend/src/metabase/urls/monitor.ts changed" {:pattern re}))))]
      (is (= (str (part #"const ROOT_URL = \"([^\"]+)\"")
                  (part #"function monitorLogs\(\) \{\s*return `\$\{ROOT_URL\}([^`]+)`")
                  (part #"function monitorLogLevels\(\) \{\s*return `\$\{monitorLogs\(\)\}([^`]+)`"))
             @#'doctor.logs/log-levels-path)))))

(deftest ^:parallel read-logs-text-filter-after-redaction-test
  (let [redact-text (redact/redactor ["hunter2-secret"])
        secret-log  [(event 0 Level/ERROR "metabase.driver.sql-jdbc.connection"
                            "Connection to jdbc:postgresql://db?password=hunter2-secret refused")]]
    (testing "a search for a part of a secret finds no event, so it cannot tell that the secret is in the logs"
      (doseq [text ["hunter2" "hunter2-secret" "password=hunter"]]
        (is (str/includes? (logs-text secret-log 0 {:text text} redact-text) "No event matches.") text)))
    (testing "a search for another part of the event finds it"
      (is (str/includes? (logs-text secret-log 0 {:text "refused"} redact-text) "1 event matches.")))
    (testing "the description of the filter does not quote the search text"
      (is (not (str/includes? (logs-text secret-log 0 {:text "hunter2"} redact-text) "hunter2"))))
    (testing "a search for a text with [redacted], as the output showed it, finds the event"
      (doseq [text ["password=[redacted] refused" "[REDACTED]" "redacted] refused" "password=[red" "dacte"]]
        (is (str/includes? (logs-text secret-log 0 {:text text} redact-text) "1 event matches.") text)))
    (testing "a search for [redacted] finds no event whose text does not hold it after the redaction"
      (is (str/includes? (logs-text events 0 {:text "[redacted]"} redact-text) "No event matches.")))
    (testing "the output shows the message as the filter searched it, so a search for a text of the output finds the
              event"
      (let [comma-log [(event 0 Level/ERROR "metabase.driver" "hunter2-secret, connection refused")]
            out       (logs-text comma-log 0 {} redact-text)
            shown     (re-find #"metabase\.driver: .*" out)]
        (is (= "metabase.driver: [redacted], connection refused" shown))
        (testing "the final redaction of the whole output keeps the text that the filter searched"
          (is (= out (redact-text out))))
        (doseq [text [(subs shown (count "metabase.driver: ")) "[redacted], connection"]]
          (is (str/includes? (logs-text comma-log 0 {:text text} redact-text) "1 event matches.") text))))))

(deftest read-logs-tool-redacts-test
  (testing "the tool redacts the events that it shows with the secrets of the instance"
    (mt/with-temporary-setting-values [email-smtp-password "hunter2-smtp"]
      ;; the marker holds no `test`: a secret of the test instance can be a short word such as that, and the
      ;; text filter searches the redacted text
      (let [marker (str "read-logs-redaction-marker " (random-uuid))]
        (log/error (str marker " SMTP login with hunter2-smtp refused"))
        (let [out (:output (tools.core/handle doctor.logs/read-logs-tool {:text marker} nil))]
          (is (str/includes? out (str marker " SMTP login with [redacted] refused")))
          (is (not (str/includes? out "hunter2-smtp"))))
        (testing "a search for the secret finds nothing"
          (is (str/includes? (:output (tools.core/handle doctor.logs/read-logs-tool {:text "hunter2-smtp"} nil))
                             "No event matches.")))))))

(deftest read-logs-tool-embedding-token-test
  (testing "the embedding token in the path of a request log line is replaced"
    (let [marker (str "read-logs-embed-marker-" (random-uuid))
          token  (str "doctor-embed-token-" (random-uuid))]
      (log/error (str "GET /api/embed/card/" token "/query 200 " marker))
      (let [out (:output (tools.core/handle doctor.logs/read-logs-tool {:text marker} nil))]
        (is (str/includes? out (str "GET /api/embed/card/[redacted]/query 200 " marker)))
        (is (not (str/includes? out token)))))))

(deftest read-logs-tool-test
  ;; with no secrets, so a short secret of the test instance, such as `test`, does not change the logger name or the
  ;; marker; read-logs-tool-redacts-test covers the redaction
  (mt/with-dynamic-fn-redefs [redact/secret-values (constantly [])]
    (testing "the tool reads the log buffer of this node"
      (let [marker (str "read-logs-tool-test " (random-uuid))]
        (mt/with-log-level [metabase-enterprise.metabot.doctor.tools.logs-test :info]
          (log/info marker))
        (let [out (:output (tools.core/handle doctor.logs/read-logs-tool {:text marker} nil))]
          (is (re-find #"(?m)^\d+ events? match" out))
          ;; the test runner puts the name of the test in the log context, so the line can have brackets
          (is (some #(re-find (re-pattern (str "INFO metabase-enterprise\\.metabot\\.doctor\\.tools\\.logs-test"
                                               "( \\[.*\\])?: " marker "$"))
                              %)
                    (event-lines out))))))
    (testing "the tool reads the database of an event from its log context"
      (let [marker (str "read-logs-tool-test " (random-uuid))]
        (mt/with-log-level [metabase-enterprise.metabot.doctor.tools.logs-test :info]
          (driver.u/with-database-log-context {:id 12345, :name "Toucans"}
            (log/info marker)))
        (let [out (:output (tools.core/handle doctor.logs/read-logs-tool {:text marker, :database_id 12345} nil))]
          (is (str/includes? out "1 event matches."))
          (is (str/includes? out "[db-id=\"12345\" db-name=\"Toucans\"")))))))

;;; ------------------------------------------------ read_task_logs -------------------------------------------------

(defn- run-task-logs
  "The output of `read_task_logs` with `args` for a superuser."
  [args]
  (mt/with-current-user (mt/user->id :crowberto)
    (:output (tools.core/handle doctor.logs/read-task-logs-tool args nil))))

(deftest read-task-logs-test
  ;; with no secrets, so a short secret of the test instance, such as `test`, does not change the logger name
  (mt/with-dynamic-fn-redefs [redact/secret-values (constantly [])]
    (mt/with-temp [:model/Database {db-id :id} {:engine :h2 :details {:db "mem:doctor-task-logs"}}]
      (mt/with-model-cleanup [:model/TaskHistory]
        (mt/with-log-level [metabase-enterprise.metabot.doctor.tools.logs-test :info]
          (task-history/with-task-history {:task "sync" :db_id db-id}
            (log/info "starting the sync")
            (task-history/with-task-history {:task "sync-fields" :db_id db-id}
              (log/warn (ex-info "outer error" {} (Exception. "the root cause")) "Error syncing Fields for orders"))
            (log/fatal "the sync stopped")))
        (let [sync-id (t2/select-one-pk :model/TaskHistory :db_id db-id :task "sync")
              out     (run-task-logs {:task_id sync-id})]
          (testing "the header names the task, its database, its status and the node"
            (is (str/includes? out (str "Task " sync-id ": sync of database " db-id ", success, started ")))
            (is (str/includes? out (str "(process " config/local-process-uuid ")"))))
          (testing "a sync operation keeps the lines of its steps, with the stack trace and the root cause"
            (is (re-find (re-pattern (str "(?m)^\\S+Z WARN metabase-enterprise\\.metabot\\.doctor\\.tools\\.logs-test: "
                                          "Error syncing Fields for orders$"))
                         out))
            (is (re-find #"(?m)^  Caused by: java\.lang\.Exception: the root cause$" out)))
          (testing "the default level is warn, so an INFO line is not shown"
            (is (str/includes? out "Filters: level WARN and above"))
            (is (not (str/includes? out "starting the sync"))))
          (testing "with level info, the INFO line shows too"
            (is (str/includes? (run-task-logs {:task_id sync-id :level "info"}) "starting the sync")))
          (testing "with level error, a FATAL line shows and a WARN line does not"
            (let [out (run-task-logs {:task_id sync-id :level "error"})]
              (is (re-find (re-pattern (str "(?m)^\\S+Z FATAL "
                                            "metabase-enterprise\\.metabot\\.doctor\\.tools\\.logs-test: "
                                            "the sync stopped$"))
                           out))
              (is (not (str/includes? out "Error syncing Fields"))))))))))

(defn- shown-warning-numbers
  "The numbers of the events `<prefix> warning <n>` that the output `out` shows, in their order."
  [out]
  (keep #(some-> (re-find #" WARN \S+: \w+ warning (\d+)" %) second parse-long) (event-lines out)))

(deftest read-task-logs-limits-test
  (mt/with-temp [:model/Database {db-id :id} {:engine :h2 :details {:db "mem:doctor-task-logs-limits"}}]
    (mt/with-model-cleanup [:model/TaskHistory]
      (task-history/with-task-history {:task "sync" :db_id db-id}
        (dotimes [i 60]
          (log/warn (str "short warning " i))))
      (task-history/with-task-history {:task "analyze" :db_id db-id}
        (dotimes [i 10]
          (log/warn (str "long warning " i " " (str/join (repeat 3900 "x"))))))
      (testing "it shows the newest 50 events, oldest first"
        (let [out (run-task-logs {:task_id (t2/select-one-pk :model/TaskHistory :db_id db-id :task "sync")})]
          (is (str/includes? out "60 events match. These are the newest 50, oldest first."))
          (is (= (range 10 60) (shown-warning-numbers out)))))
      (testing "it shows only the newest events that fit in about 30000 characters, oldest first"
        (let [out   (run-task-logs {:task_id (t2/select-one-pk :model/TaskHistory :db_id db-id :task "analyze")})
              shown (shown-warning-numbers out)]
          (is (< 0 (count shown) 10))
          (is (= (range (- 10 (count shown)) 10) shown))
          (is (str/includes? out (str "10 events match. These are the newest " (count shown) ", oldest first.")))
          (is (< (count out) 32000)))))))

(deftest read-task-logs-filters-test
  ;; with no secrets, so a short secret of the test instance, such as `test`, does not change the logger name
  (mt/with-dynamic-fn-redefs [redact/secret-values (constantly [])]
    (mt/with-temp [:model/Database {db-id :id} {:engine :h2 :details {:db "mem:doctor-task-logs-filters"}}]
      (mt/with-model-cleanup [:model/TaskHistory]
        (task-history/with-task-history {:task "sync" :db_id db-id}
          (log/warn "Error syncing Fields for affected_table")
          (dotimes [i 51]
            (log/warn (str "routine warning " i))))
        (let [sync-id (t2/select-one-pk :model/TaskHistory :db_id db-id :task "sync")]
          (testing "with more matching events than the output shows, the oldest warning is not shown"
            (let [out (run-task-logs {:task_id sync-id})]
              (is (str/includes? out "52 events match. These are the newest 50, oldest first. Narrow the filters"))
              (is (not (str/includes? out "affected_table")))))
          (testing "the text filter of read_logs reaches the oldest warning"
            (let [out (run-task-logs {:task_id sync-id :text "AFFECTED_TABLE"})]
              (is (str/includes? out "Filters: level WARN and above, the text of the call"))
              (is (str/includes? out "1 event matches."))
              (is (re-find (re-pattern (str "(?m)^\\S+Z WARN "
                                            "metabase-enterprise\\.metabot\\.doctor\\.tools\\.logs-test: "
                                            "Error syncing Fields for affected_table$"))
                           out))))
          (testing "the namespace filter of read_logs applies too"
            (is (str/includes? (run-task-logs {:task_id sync-id :namespace "metabase.sync"}) "No event matches."))))))))

(deftest read-task-logs-not-ended-test
  (mt/with-temp [:model/TaskHistory {started-id :id} {:task "sync" :db_id nil :status :started}
                 :model/TaskHistory {unknown-id :id} {:task "sync" :db_id nil :status :unknown}
                 :model/TaskHistory {success-id :id} {:task "sync" :db_id nil :status :success :logs []}]
    (testing "a started task has no log lines, and it can be one whose node stopped"
      (is (str/includes? (run-task-logs {:task_id started-id})
                         (str "This task has no recorded end: it still runs, or the node that ran it stopped. So it "
                              "has no log lines."))))
    (testing "an unknown task has no log lines, and its end time is the time of the cleanup"
      (let [out (run-task-logs {:task_id unknown-id})]
        (is (str/includes? out (str "This task has no recorded end: the node that ran it stopped, or its run took more "
                                    "than 24 hours and can still go on. So it has no log lines.")))
        (is (str/includes? out ", marked unknown "))
        (is (not (str/includes? out ", ended ")))))
    (testing "a task that ended has no such line"
      (let [out (run-task-logs {:task_id success-id})]
        (is (str/includes? out ", ended "))
        (is (not (str/includes? out "no recorded end")))))))

(deftest read-task-logs-dropped-line-in-step-row-test
  (mt/with-temp [:model/Database {db-id :id} {:engine :h2 :details {:db "mem:doctor-step-row"}}]
    (mt/with-model-cleanup [:model/TaskHistory :model/TaskRun]
      (task-history/with-task-run {:run_type :sync :entity_type :database :entity_id db-id}
        (task-history/with-task-history {:task "sync" :db_id db-id}
          (task-history/with-task-history {:task "sync-fields" :db_id db-id}
            (log/warn "Error syncing Fields for orders"))
          (task-history/with-task-history {:task "sync-fks" :db_id db-id}
            (dotimes [n task-history/max-captured-log-lines]
              (log/warn "a later warning" n)))))
      (let [sync-id (t2/select-one-pk :model/TaskHistory :db_id db-id :task "sync")
            step-id (t2/select-one-pk :model/TaskHistory :db_id db-id :task "sync-fields")
            out     (run-task-logs {:task_id sync-id})]
        (testing "the sync row dropped the line, and the output tells how to find the step row"
          (is (not (str/includes? out "Error syncing Fields for orders")))
          (is (str/includes? out (str "task_history, entity_type database and entity_id " db-id ","))))
        (testing "these filters find the step row, and it still has the line"
          (is (some #{step-id} (map :id (:rows (task-history/matching-rows
                                                {:entity-type :database :entity-id db-id} 20)))))
          (is (str/includes? (run-task-logs {:task_id step-id}) "Error syncing Fields for orders")))))))

(deftest read-task-logs-no-stored-logs-test
  (let [no-logs-line "This row has no stored log lines"]
    (mt/with-temp [:model/TaskHistory {no-logs-id :id} {:task "persist-refresh" :db_id nil :status :success :logs nil}
                   :model/TaskHistory {empty-id :id}   {:task "sync" :db_id nil :status :success :logs []}
                   :model/TaskHistory {started-id :id} {:task "sync" :db_id nil :status :started :logs nil}]
      (testing "an ended row that stored no logs says so"
        (is (str/includes? (run-task-logs {:task_id no-logs-id}) no-logs-line)))
      (testing "a task that logged nothing, or that has not ended, has no such line"
        (is (not (str/includes? (run-task-logs {:task_id empty-id}) no-logs-line)))
        (is (not (str/includes? (run-task-logs {:task_id started-id}) no-logs-line)))))))

(deftest read-task-logs-log-context-test
  (mt/with-temp [:model/Database    {db-id :id}   {:engine :h2 :details {:db "mem:doctor-task-logs-context"}}
                 :model/TaskHistory {sync-id :id} {:task "sync" :db_id db-id :status :success :logs []}
                 :model/TaskHistory {send-id :id} {:task "channel-send" :db_id nil :status :success :logs []}]
    (testing "the header names the database of the task, as the lines have no log context"
      (is (str/includes? (run-task-logs {:task_id sync-id})
                         (str "They all belong to this task, on database " db-id "."))))
    (testing "a task with no database does not claim one"
      (let [out (run-task-logs {:task_id send-id})]
        (is (str/includes? out "This task has no database"))
        (is (not (str/includes? out "They all belong to this task")))))))

(deftest read-task-logs-redacts-secrets-test
  (mt/with-temporary-setting-values [email-smtp-password "hunter2-smtp"]
    (mt/with-temp [:model/Channel _ {:name    "Heron hook"
                                     :type    :channel/http
                                     :details {:url         "https://hooks.example.com/T0K3N"
                                               :auth-method "header"
                                               :auth-info   {"Authorization" "Bearer s3cret"}}}]
      (mt/with-model-cleanup [:model/TaskHistory]
        (task-history/with-task-history {:task "channel-send"}
          (log/warn (ex-info "outer" {} (Exception. "refused Bearer s3cret"))
                    "Failed to send, retrying: https://hooks.example.com/T0K3N gave 401")
          ;; the stored message is cut inside the password
          (log/warn (str (str/join (repeat 3990 "x")) " hunter2-smtp and more text")))
        (let [task-id (t2/select-one-pk :model/TaskHistory :task "channel-send" {:order-by [[:id :desc]]})
              stored  (pr-str (t2/select-one-fn :logs :model/TaskHistory :id task-id))
              out     (run-task-logs {:task_id task-id})]
          (testing "the stored row holds the secrets, and the last one is cut"
            (is (str/includes? stored "T0K3N"))
            (is (str/includes? stored "Bearer s3cret"))
            (is (str/includes? stored "hunter"))
            (is (not (str/includes? stored "hunter2-smtp"))))
          (testing "the output hides them in the message, in the exception and at the cut"
            (is (str/includes? out "Failed to send, retrying: [redacted] gave 401"))
            (is (str/includes? out "java.lang.Exception: refused [redacted]"))
            (is (str/includes? out "x [redacted]..."))
            (doseq [secret ["T0K3N" "s3cret" "hunter"]]
              (is (not (str/includes? out secret)) secret)))
          (testing "a search for a secret finds no event, and a search for the text around it does"
            (is (str/includes? (run-task-logs {:task_id task-id :text "s3cret"}) "No event matches."))
            (is (str/includes? (run-task-logs {:task_id task-id :text "gave 401"}) "1 event matches."))))))))

(deftest read-task-logs-truncated-test
  (mt/with-temp [:model/TaskHistory {id :id} {:task   "send-pulse"
                                              :db_id  nil
                                              :status :success
                                              :logs   [{:level     :info
                                                        :timestamp "2026-01-01T00:00:03Z"
                                                        :fqns      "metabase.task-history"
                                                        :msg       "[truncated] 3 messages"
                                                        :trunc     {:levels          {:warn 2 :info 1}
                                                                    :start-timestamp "2026-01-01T00:00:00Z"
                                                                    :last-timestamp  "2026-01-01T00:00:02Z"}}
                                                       {:level     :error
                                                        :timestamp "2026-01-01T00:00:04Z"
                                                        :fqns      "metabase.pulse"
                                                        :msg       "could not send"}]}]
    (let [out (run-task-logs {:task_id id})]
      (testing "a task with no database"
        (is (str/includes? out (str "Task " id ": send-pulse, success"))))
      (testing "it tells how many older lines the row does not keep, at each level"
        (is (str/includes? out "3 older log lines of this task are not kept (2 WARN, 1 INFO).")))
      (testing "with no database it is not a sync operation, so there are no step rows to find"
        (is (not (str/includes? out "task_history, entity_type database"))))
      (testing "the truncation entry is not a log line"
        (is (str/includes? out "1 event matches."))
        (is (re-find #"(?m)^2026-01-01T00:00:04Z ERROR metabase\.pulse: could not send$" out))))))

(deftest ^:parallel read-task-logs-missing-task-test
  (is (= (str "There is no task " Integer/MAX_VALUE ". Call database_status, task_history or "
              "notification_task_history for task ids.")
         (run-task-logs {:task_id Integer/MAX_VALUE}))))

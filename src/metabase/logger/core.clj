(ns metabase.logger.core
  "Configures the logger system for Metabase. Keeps the recent log events in an in-memory buffer, which the Logs page
  and other readers of [[messages]] show. Other logging options are set in [[metabase.core.bootstrap]]: the context
  locator for log4j2 and ensuring log4j2 is the logger that clojure.tools.logging uses."
  (:require
   [clojure.string :as str]
   ;; this ns wires tools.logging to log4j2 and reads *logger-factory*; util.log sits on top of it
   ^{:clj-kondo/ignore [:discouraged-namespace]}
   [clojure.tools.logging :as log]
   [clojure.tools.logging.impl :as log.impl]
   [flatland.ordered.map :as ordered-map]
   [java-time.api :as t]
   [metabase.classloader.core :as classloader]
   [metabase.config.core :as config]
   [metabase.global-system.system :as system]
   [metabase.util.string :as u.str])
  (:import
   (java.lang AutoCloseable)
   (org.apache.commons.lang3.exception ExceptionUtils)
   (org.apache.logging.log4j LogManager Level)
   (org.apache.logging.log4j.core Appender LogEvent Logger LoggerContext)
   (org.apache.logging.log4j.core.appender AbstractAppender FileAppender OutputStreamAppender)
   (org.apache.logging.log4j.core.config AbstractConfiguration AppenderRef Configuration LoggerConfig Property)))

(set! *warn-on-reflection* true)

(def ^:private ^:const max-log-entries
  "How many log events the buffer keeps at most."
  2500)

(def ^:private ^:const max-log-chars
  "How many characters of messages and exception lines the buffer keeps at most, over all its events. The limit counts
  characters, not bytes."
  4000000)

(def ^:private ^:const max-message-length
  "The longest message that the buffer keeps for one event."
  4000)

(def ^:private ^:const max-exception-line-length
  "The longest line of an exception that the buffer keeps."
  500)

(def ^:private ^:const max-exception-chars
  "How many characters the lines of one exception, its causes included, hold at most. So a task-history row of 100 log
  entries holds at most about 1M characters of exception lines."
  10000)

(def ^:private ^:const max-context-value-length
  "The longest value of a log context entry that the buffer keeps."
  200)

(def ^:private ^:const max-exception-message-lines
  "How many lines of the message of one exception in a cause chain the buffer keeps at most."
  10)

(def ^:private ^:const max-middle-causes
  "How many causes between the outer exception and the innermost cause the buffer keeps at most. It keeps the causes
  that are nearest to the innermost cause."
  8)

(def ^:private ^:const max-outer-frames
  "How many frames of the outer exception of a cause chain the buffer keeps at most."
  10)

(def ^:private ^:const max-middle-frames
  "How many frames of each cause between the outer exception and the innermost cause the buffer keeps at most."
  3)

(def ^:private ^:const max-innermost-frames
  "How many frames of the innermost cause the buffer keeps at most. An exception without causes is its own innermost
  cause."
  20)

(def ^:private empty-buffer
  "A log buffer with no events: a map from the number of each event to the event, the number of characters that the
  events hold, and how many events went out of the buffer since the process started. The events have the numbers from
  `:dropped` (the oldest) up, with no gaps."
  ;; not a `PersistentQueue`: it keeps removed events in memory, up to as many as the events that it holds
  {:entries {}, :chars 0, :dropped 0})

;; The component holds an atom, and each log event swaps that atom. A swap of the component itself would write the
;; shared root map of the global system on each log event.
(def ^:private buffer
  "An atom that holds the log buffer, as [[empty-buffer]] describes it."
  (system/mutable-component-handle ::buffer #(atom empty-buffer)))

(defn- entry-chars
  "The characters of `entry` that count against [[max-log-chars]]."
  ^long [{:keys [msg exception context]}]
  (reduce + (count msg) (concat (map count exception) (map #(+ (count (key %)) (count (val %))) context))))

(defn- buffer-with
  "The log buffer with `entry` added as the newest event. It removes the oldest events while the buffer holds more than
  `max-entries` events or more than `max-chars` characters. It always keeps the newest event."
  [{:keys [entries dropped], buffer-chars :chars} entry max-entries max-chars]
  (loop [entries     (assoc entries (+ dropped (count entries)) entry)
         total-chars (+ buffer-chars (entry-chars entry))
         dropped     dropped]
    (if (and (> (count entries) 1)
             (or (> (count entries) max-entries)
                 (> total-chars max-chars)))
      (recur (dissoc entries dropped) (- total-chars (entry-chars (entries dropped))) (inc dropped))
      {:entries entries, :chars total-chars, :dropped dropped})))

(defn buffer-snapshot
  "The log buffer of this process, from one read: `:events`, its events from newest to oldest, `:dropped`, how many
  events went out of the buffer since the process started, and its limits `:max-entries` and `:max-chars`."
  []
  (let [{:keys [entries dropped]} @@buffer]
    {:events      (rseq (mapv entries (range dropped (+ dropped (count entries)))))
     :dropped     dropped
     :max-entries max-log-entries
     :max-chars   max-log-chars}))

(defn messages
  "Get the currently buffered log entries, from most-recent to oldest."
  []
  (:events (buffer-snapshot)))

(defn text-lines
  "The lines of `text`. It splits at each line end: `\\r\\n`, `\\r` or `\\n`."
  [text]
  (str/split (str text) #"\r\n|\r|\n"))

(defn- frames-in-common
  "How many of the last frames of `frames` are the same as the last frames of `enclosing-frames`, as Java counts them
  for the `... N more` line of a printed cause."
  ^long [frames enclosing-frames]
  (count (take-while true? (map = (rseq frames) (rseq enclosing-frames)))))

(defn- throwable-lines
  "The lines of `throwable` in its stack trace, cut to the limits of the buffer:
  - at most [[max-exception-message-lines]] lines of its message, with `prefix` before the first line;
  - at most `max-frames` of its frames, with no frames in common with `enclosing-frames`;
  - a line that tells how many lines it cut, when it cut lines;
  - the first line of each of its suppressed exceptions, at most `max-frames` of them."
  [^Throwable throwable prefix enclosing-frames max-frames]
  (let [frames                     (vec (.getStackTrace throwable))
        in-common                  (frames-in-common frames (vec enclosing-frames))
        own-frames                 (subvec frames 0 (- (count frames) in-common))
        [first-line & other-lines] (text-lines throwable)
        message-lines              (cons (str prefix first-line) other-lines)
        ;; text only for the frames that it can keep; the `... N more` line counts as a frame line
        frame-lines                (concat (map #(str "\tat " %) (take max-frames own-frames))
                                           (when (pos? in-common) [(str "\t... " in-common " more")]))
        frame-line-count           (cond-> (count own-frames) (pos? in-common) inc)
        suppressed-lines           (map #(str "\tSuppressed: " (first (text-lines %))) (.getSuppressed throwable))
        kept                       (concat (take max-exception-message-lines message-lines)
                                           (take max-frames frame-lines))
        kept-suppressed            (take max-frames suppressed-lines)
        cut                        (- (+ (count message-lines) frame-line-count (count suppressed-lines))
                                      (count kept)
                                      (count kept-suppressed))]
    (concat kept
            (when (pos? cut) [(str "\t... " cut " more lines cut")])
            kept-suppressed)))

(defn- count-within
  "How many of the first `lines` together hold at most `max-chars` characters."
  [lines max-chars]
  (count (take-while #(<= % max-chars) (rest (reductions + 0 (map count lines))))))

(defn- cut-to-max-chars
  "One vector of the lines of `blocks`, cut to [[max-exception-chars]] characters. Each block is a vector of lines: the
  first block is the outer exception and the last block is the innermost cause. It always keeps the first line of each
  block, which has the class of an exception and the start of its message. The innermost cause gets the characters that
  are left first, then the outer exception, then the other blocks, from the one nearest to the innermost cause. The
  innermost cause keeps its last lines, and each other block keeps its first lines. A line in each place where it cut
  lines tells how many. These lines do not count against the limit."
  [blocks]
  (let [total-chars (fn [lines] (transduce (map count) + lines))
        innermost   (dec (count blocks))
        cut-line    (fn [cut]
                      (when (pos? cut)
                        [(str "\t... " cut " more lines cut")]))
        cut-block   (fn [[result chars-left] i]
                      (let [block      (blocks i)
                            others     (subvec block 1)
                            innermost? (= i innermost)
                            kept-count (count-within (if innermost? (rseq others) others) chars-left)
                            cut        (- (count others) kept-count)
                            kept       (if innermost? (subvec others cut) (subvec others 0 kept-count))]
                        [(assoc result i (if innermost?
                                           (concat [(first block)] (cut-line cut) kept)
                                           (concat [(first block)] kept (cut-line cut))))
                         (- chars-left (total-chars kept))]))]
    ;; a new vector: a vector made from a `subvec` keeps all the lines of its source in memory, also the cut ones
    (into [] cat (if (<= (total-chars (eduction cat blocks)) max-exception-chars)
                   blocks
                   (first (reduce cut-block
                                  [blocks (- max-exception-chars (total-chars (map first blocks)))]
                                  (distinct (concat [innermost 0] (range (dec innermost) 0 -1)))))))))

(defn exception-lines
  "The lines of the stack trace of `throwable` that a stored log event keeps, in the log buffer and in task history.
  It keeps the outer exception, the innermost cause and at most [[max-middle-causes]] causes between them. A cause
  chain with a cycle ends before the cycle. The outer exception keeps [[max-outer-frames]] frames, each cause between
  [[max-middle-frames]] and the innermost cause [[max-innermost-frames]]. [[throwable-lines]] tells what each
  exception keeps. When it cuts causes, a line after the outer exception tells how many. It cuts each line to
  [[max-exception-line-length]] characters, and all the lines to [[max-exception-chars]] characters with
  [[cut-to-max-chars]]."
  [^Throwable throwable]
  (let [chain   (vec (ExceptionUtils/getThrowableList throwable))
        lines   (fn [i max-frames]
                  (mapv #(u.str/elide % max-exception-line-length)
                        (if (zero? i)
                          (throwable-lines (chain i) nil nil max-frames)
                          (throwable-lines (chain i) "Caused by: " (.getStackTrace ^Throwable (chain (dec i)))
                                           max-frames))))
        last-i  (dec (count chain))
        middles (range (max 1 (- last-i max-middle-causes)) last-i)
        cut     (- last-i 1 (count middles))
        ;; an exception without causes is its own innermost cause
        blocks  (cond-> []
                  (pos? last-i) (conj (lines 0 max-outer-frames))
                  (pos? cut)    (conj [(str "\t... " cut " more causes cut")])
                  true          (into (map #(lines % max-middle-frames)) middles)
                  true          (conj (lines last-i max-innermost-frames)))]
    (cut-to-max-chars blocks)))

(defn message-text
  "The text of the log message `msg` that a stored log event keeps, in the log buffer and in task history: cut to
  [[max-message-length]] characters."
  ^String [msg]
  (u.str/elide (str msg) max-message-length))

(def ^:private context-key-prefix
  "The prefix of the log context keys that [[metabase.util.log/with-context]] sets."
  "mb-")

(defn- event-context
  "The log context of `event` that Metabase set, as a map of its keys without the [[context-key-prefix]] to its values,
  for example `{\"db-id\" \"1\"}`, or nil when it has none. It cuts each value to [[max-context-value-length]]
  characters."
  [^LogEvent event]
  (let [context-data (.getContextData event)]
    ;; most events have no context, and this runs for each event
    (when-not (.isEmpty context-data)
      (not-empty
       (into {}
             (keep (fn [[^String k v]]
                     (when (.startsWith k context-key-prefix)
                       [(subs k (count context-key-prefix)) (elide-string (str v) max-context-value-length)])))
             (.toMap context-data))))))

(defn- event->log-data [^LogEvent event]
  {:timestamp    (t/format :iso-instant (t/instant (.getTimeMillis event)))
   :level        (.getLevel event)
   :fqns         (.getLoggerName event)
   :msg          (message-text (.getMessage event))
   :exception    (some-> (.getThrown event) exception-lines)
   :context      (event-context event)
   :process_uuid config/local-process-uuid})

(def ^:private buffer-appender-name
  "The name of the appender that adds each log event to [[buffer]]."
  "metabase-appender")

(defn- metabase-appender ^Appender []
  (let [^org.apache.logging.log4j.core.Filter filter                   nil
        ^org.apache.logging.log4j.core.Layout layout                   nil
        ^"[Lorg.apache.logging.log4j.core.config.Property;" properties nil]
    (proxy [org.apache.logging.log4j.core.appender.AbstractAppender]
           [buffer-appender-name filter layout false properties]
      (append [event]
        (swap! @buffer buffer-with (event->log-data event) max-log-entries max-log-chars)
        nil))))

(defonce ^:private has-added-appender? (atom false))

(defn- context
  "Get global logging context."
  ^LoggerContext []
  (LogManager/getContext (classloader/the-classloader) false))

(defn- configuration
  "Get global logging configuration"
  ^Configuration []
  (.getConfiguration (context)))

;; An event goes to the appenders of its logger, and then to the appenders of each parent while the logger passes it
;; on (additivity). So the buffer appender sits only on the root logger and on each logger that does not pass events
;; to its parent. Then each event reaches the buffer once.
(defn- takes-buffer-appender?
  "Does `logger-config` need the buffer appender, so that each event that goes through it reaches the buffer once?"
  [^LoggerConfig logger-config]
  (or (= LogManager/ROOT_LOGGER_NAME (.getName logger-config))
      (not (.isAdditive logger-config))))

(defn- buffer-appender?
  [^Appender appender]
  (= buffer-appender-name (.getName appender)))

(defn- update-loggers!
  "Put the buffer appender on each logger that [[takes-buffer-appender?]] names, with no level of its own, and take it
  off the other loggers. Then make the loggers use the changed configuration. Call it after each change that adds a
  logger or changes its additivity, so that the buffer gets each event once."
  []
  (let [config (configuration)]
    (when-let [appender (.getAppender config buffer-appender-name)]
      (doseq [^LoggerConfig logger-config (distinct (cons (.getRootLogger config) (vals (.getLoggers config))))
              :let [has-it? (.containsKey (.getAppenders logger-config) buffer-appender-name)
                    wants?  (takes-buffer-appender? logger-config)]
              :when (not= wants? has-it?)]
        (if wants?
          (.addAppender logger-config appender nil nil)
          (.removeAppender logger-config buffer-appender-name)))))
  (.updateLoggers (context)))

(when-not *compile-files*
  (when-not @has-added-appender?
    (reset! has-added-appender? true)
    (let [appender (metabase-appender)
          config   (configuration)]
      (.start appender)
      (.addAppender config appender)
      (update-loggers!))))

;;; Custom loggers

(defn- logger-name
  "Get string name from symbol or ns"
  ^String [a-namespace]
  (if (instance? clojure.lang.Namespace a-namespace)
    (name (ns-name a-namespace))
    (name a-namespace)))

(defn level-enabled?
  "Is logging at `level` enabled for `a-namespace`?"
  (^Boolean [level]
   (level-enabled? *ns* level))
  (^Boolean [a-namespace level]
   (let [^Logger logger (log.impl/get-logger log/*logger-factory* a-namespace)]
     (.isEnabled logger level))))

(defn effective-ns-logger
  "Get the logger that will be used for the namespace named by `a-namespace`."
  ^LoggerConfig [a-namespace]
  (let [^Logger logger (log.impl/get-logger log/*logger-factory* a-namespace)]
    (.get logger)))

(defn- find-logger-layout
  "Find any logger with a specified layout."
  [^LoggerConfig logger]
  (when logger
    (or (first (keep #(.getLayout ^AbstractAppender (val %)) (.getAppenders logger)))
        (recur (.getParent logger)))))

(defprotocol ^:private MakeAppender
  (^:private make-appender ^AbstractAppender [out layout]))

(extend-protocol MakeAppender
  java.io.File
  (make-appender [^java.io.File out layout]
    (.build
     (doto (FileAppender/newBuilder)
       (.setName "shared-appender-file")
       (.setLayout layout)
       (.setFileName (.getPath out)))))

  java.io.OutputStream
  (make-appender [^java.io.OutputStream out layout]
    (.build
     (doto (OutputStreamAppender/newBuilder)
       (.setName "shared-appender-os")
       (.setLayout layout)
       (.setTarget out)))))

(defn- add-ns-logger!
  "Add a logger for a given namespace to the configuration."
  [ns appender level additive]
  (let [logger-name (str ns)
        ns-logger   (LoggerConfig. logger-name level additive)]
    (.addAppender ns-logger appender level nil)
    (doto (configuration)
      ;; remove any existing loggers with this name
      (.removeLogger logger-name)
      (.addLogger logger-name ns-logger))
    ns-logger))

;;; TODO -- we should deprecated this and use a version of [[metabase.util.log.capture]] instead for this purpose.
(defn for-ns
  "Create separate logger for a given namespace(s) to fork out some logs."
  ^AutoCloseable [out nses & [{:keys [additive level]
                               :or   {additive true
                                      level    Level/INFO}}]]
  (let [nses     (if (vector? nses) nses [nses])
        config   (configuration)
        parents  (mapv effective-ns-logger nses)
        appender (make-appender out (find-logger-layout (first parents)))
        loggers  (vec (for [ns nses]
                        (add-ns-logger! ns appender level additive)))]
    (.start appender)
    (.addAppender config appender)
    (update-loggers!)
    (reify AutoCloseable
      (close [_]
        (let [^AbstractConfiguration config (configuration)]
          (doseq [^LoggerConfig logger loggers]
            (.removeLogger config (.getName logger)))
          (.stop appender)
          ;; this method is only present in AbstractConfiguration
          (.removeAppender config (.getName appender))
          (.updateLoggers (context)))))))

(def ^:private keyword->Level
  "Mapping from the log level keywords to the log level objects. The order is from least verbose to most verbose."
  (ordered-map/ordered-map
   :off   Level/OFF
   :fatal Level/FATAL
   :error Level/ERROR
   :warn  Level/WARN
   :info  Level/INFO
   :debug Level/DEBUG
   :trace Level/TRACE))

(def levels
  "The valid log levels, from least verbose to most verbose."
  (keys keyword->Level))

(defn ns-under?
  "True when `logger-name` names the namespace `ns-name` or a namespace under it. It compares whole name parts, so
  `metabase.task-history` is not under `metabase.task`."
  [ns-name logger-name]
  (let [ns-name     (str ns-name)
        logger-name (str logger-name)]
    (or (= logger-name ns-name)
        (str/starts-with? logger-name (str ns-name ".")))))

(defn- ->Level
  "Conversion from a keyword log level to the Log4J constance mapped to that log level. Not intended for use outside of
  the [[with-log-messages-for-level]] macro."
  ^Level [k]
  (or (when (instance? Level k)
        k)
      (get keyword->Level (keyword k))
      (throw (ex-info "Invalid log level" {:level k}))))

(defn- log-level->keyword
  [^Level level]
  (some (fn [[k a-level]]
          (when (= a-level level)
            k))
        keyword->Level))

(defn ns-log-level
  "Get the log level currently applied to the namespace named by symbol `a-namespace`. `a-namespace` may be a symbol
  that names an actual namespace, or a prefix such or `metabase` that applies to all 'sub' namespaces that start with
  `metabase.` (unless a more specific logger is defined for them).

    (mt/ns-log-level 'metabase.query-processor.middleware.cache) ; -> :info"
  [a-namespace]
  (log-level->keyword (.getLevel (effective-ns-logger a-namespace))))

(defn exact-ns-logger
  "Get the logger defined for `a-namespace` if it is an exact match; otherwise `nil` if a 'parent' logger will be used."
  ^LoggerConfig [a-namespace]
  (let [logger (effective-ns-logger a-namespace)]
    (when (= (.getName logger) (logger-name a-namespace))
      logger)))

(defn ensure-unique-logger!
  "Ensure that `a-namespace` has its own unique logger, e.g. it's not a parent logger like `metabase`. This way we can
  set the level for this namespace without affecting others."
  [a-namespace]
  {:post [(exact-ns-logger a-namespace)]}
  (when-not (exact-ns-logger a-namespace)
    (let [parent-logger (effective-ns-logger a-namespace)
          new-logger    (.build
                         (doto (LoggerConfig/newBuilder)
                           (.setAdditivity (.isAdditive parent-logger))
                           (.setLevel (.getLevel parent-logger))
                           (.setLoggerName (logger-name a-namespace))
                           (.setIncludeLocation (str (.isIncludeLocation parent-logger)))
                           (.setRefs (into-array AppenderRef (.getAppenderRefs parent-logger)))
                           (.setProperties (into-array Property (.getPropertyList parent-logger)))
                           (.setConfig (configuration))
                           (.setFilter (.getFilter parent-logger))))]
      ;; copy the appenders from the parent logger, but not the buffer appender: [[update-loggers!]] puts it where
      ;; [[takes-buffer-appender?]] says, with no level of its own
      (doseq [[_name ^Appender appender] (.getAppenders parent-logger)
              :when (not (buffer-appender? appender))]
        (.addAppender new-logger appender (.getLevel new-logger) (.getFilter new-logger)))
      (.addLogger (configuration) (logger-name a-namespace) new-logger)
      (update-loggers!)
      ;; deliberately bypasses log4j: this reports logger reconfiguration itself, so it must not depend on it
      #_{:clj-kondo/ignore [:discouraged-var]}
      (println "Created a new logger for" (logger-name a-namespace)))))

(defn set-ns-log-level!
  "Set the log level for the namespace named by `a-namespace`. For REPL usage and for tests
  use [[metabase.test.util.log/with-log-messages-for-level]] instead.
  `a-namespace` may be a symbol that names an actual namespace, or can be a prefix such as `metabase` that applies
  to all 'sub' namespaces that start with `metabase.` (unless a more specific logger is defined for them).

    (logger/set-ns-log-level! 'metabase.query-processor.middleware.cache :debug)"
  ([new-level]
   (set-ns-log-level! (ns-name *ns*) new-level))

  ([a-namespace new-level]
   (ensure-unique-logger! a-namespace)
   (let [logger    (exact-ns-logger a-namespace)
         new-level (->Level new-level)]
     (.setLevel logger new-level)
     ;; it seems like changing the level doesn't update the level for the appenders that
     ;; [[ensure-unique-logger!]] copies, so if we want the new level to be reflected there the only way I can
     ;; figure out to make it work is to remove the appender and then add it back with the updated level. The buffer
     ;; appender has no level of its own, so it stays. See JavaDoc
     ;; https://logging.apache.org/log4j/2.x/log4j-core/apidocs/org/apache/logging/log4j/core/config/LoggerConfig.html
     ;; for more info. There's probably a better way to do this, but I don't know what it is. -- Cam
     (doseq [[^String appender-name ^Appender appender] (.getAppenders logger)
             :when (not (buffer-appender? appender))]
       (.removeAppender logger appender-name)
       (.addAppender logger appender new-level (.getFilter logger)))
     (.updateLoggers
      (context)))))

(defn set-ns-additive!
  "Set whether the logger of the namespace named by `a-namespace` passes its events to the appenders of its parent.
  The namespace must have its own logger (see [[ensure-unique-logger!]])."
  [a-namespace additive?]
  (.setAdditive (exact-ns-logger a-namespace) (boolean additive?))
  (update-loggers!))

(defn remove-ns-logger!
  "Remove the logger for the namespace named by `a-namespace`."
  [a-namespace]
  (when-let [logger (exact-ns-logger a-namespace)]
    ;; in a normal world, this should happen automatically, but it shouldn't hurt removing the appenders explicitly
    (doseq [^String appender-name (keys (.getAppenders logger))]
      (.removeAppender logger appender-name))
    (.removeLogger (configuration) a-namespace)
    (.updateLoggers
     (context))))

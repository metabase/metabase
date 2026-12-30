(ns metabase.core.perf
  "Java Flight Recorder (JFR) performance monitoring support.
   When `MB_MONITOR_PERFORMANCE` is set, starts a JFR recording at startup
   that can be analyzed with JDK Mission Control or other JFR tools."
  (:require
   [clojure.string :as str]
   [medley.core :as m]
   [metabase.config.core :as config]
   [metabase.global-system.system :as global-system]
   [metabase.util :as u]
   [metabase.util.log :as log])
  (:import
   (java.nio.file Files LinkOption Path)
   (java.nio.file.attribute FileAttribute)
   (java.time LocalDateTime)
   (java.time.format DateTimeFormatter)
   (java.util.concurrent ScheduledThreadPoolExecutor TimeUnit)
   (jdk.jfr Configuration Recording)))

(set! *warn-on-reflection* true)

(defonce ^:private recording-atom (atom nil))
(defonce ^:private dump-executor-atom (atom nil))
(defonce ^:private rolling-dir-atom (atom nil))

(def ^:private sensitive-events
  "JFR events that may contain sensitive information and should be disabled."
  ["jdk.InitialEnvironmentVariable"
   "jdk.InitialSystemProperty"
   "jdk.SystemProcess"
   "jdk.JVMInformation"])

(def ^:private timestamp-formatter
  (DateTimeFormatter/ofPattern "yyyyMMdd_HHmmss"))

(defn- generate-timestamped-filename
  "Generate a timestamped JFR filename like `metabase-20260115_143000.jfr`."
  []
  (str "metabase-"
       (.format (LocalDateTime/now) timestamp-formatter)
       ".jfr"))

(defn- unused-output-file
  "The path in `dir-path` for a new timestamped JFR file, numbered if one from the same second exists."
  ^Path [^Path dir-path]
  (let [filename (generate-timestamped-filename)
        base     (str/replace filename #"\.jfr$" "")]
    (->> (cons filename (map #(str base "-" % ".jfr") (iterate inc 2)))
         (map (fn [^String candidate] (.resolve dir-path candidate)))
         (m/find-first (fn [^Path path] (not (Files/exists path (into-array LinkOption []))))))))

(defn- resolve-output-path
  "Determine the output path for the JFR recording file.
   - `\"true\"` generates a timestamped filename like `metabase-20260115_143000.jfr`
   - Any value ending in `.jfr` is used as-is"
  ^Path [setting-value]
  (let [filename (if (= "true" setting-value)
                   (generate-timestamped-filename)
                   setting-value)
        ^Path path (Path/of filename (into-array String []))]
    (.toAbsolutePath path)))

(defn- save-rate-minutes
  "Read the save rate from MB_MONITOR_PERFORMANCE_SAVE_RATE (in minutes), falling back to `default-minutes`.
  A value that is blank, as by default, or not a positive whole number also falls back."
  [default-minutes]
  (let [minutes (some-> (config/config-str :mb-monitor-performance-save-rate) str/trim parse-long)]
    (if (and minutes (pos? minutes))
      minutes
      default-minutes)))

(defn- directory-mode?
  "Returns true if the setting value should be treated as a directory for rolling JFR files.
   Directory mode is any value that is not \"true\", \"false\", blank, or ending in \".jfr\"."
  [setting-value]
  (and (not (str/blank? setting-value))
       (not= "false" setting-value)
       (not= "true" setting-value)
       (not (str/ends-with? setting-value ".jfr"))))

(defn- disable-sensitive-events!
  "Disable JFR events that may contain sensitive information."
  [^Recording recording]
  (doseq [^String event-name sensitive-events]
    (.disable recording event-name)))

(defn- start-periodic-dump!
  "Starts a background thread that periodically dumps the JFR recording to disk.
   This ensures data survives hard kills (SIGKILL, OOM) where shutdown hooks don't run."
  [^Recording recording ^Path output-path interval-minutes]
  (let [executor (ScheduledThreadPoolExecutor. 1 (u/thread-factory "jfr-periodic-dump"))]
    (.scheduleAtFixedRate executor
                          ;; an exception would cancel the dumps that follow
                          ^Runnable (fn []
                                      (try
                                        (.dump recording output-path)
                                        (catch Throwable e
                                          (log/warnf "Error during periodic performance dump: %s" (ex-message e)))))
                          interval-minutes
                          interval-minutes
                          TimeUnit/MINUTES)
    (reset! dump-executor-atom executor)))

(defn- create-recording!
  "Create and start a new JFR recording with standard settings."
  ^Recording []
  (let [config    (Configuration/getConfiguration "profile")
        recording (Recording. config)]
    (.setToDisk recording true)
    (.setMaxSize recording 0)
    (.setMaxAge recording nil)
    (disable-sensitive-events! recording)
    (.start recording)
    recording))

(defn- rotate-recording!
  "Replace the current recording with a new one, then dump the old one to a timestamped file in `dir-path`."
  [^Path dir-path]
  (let [new-recording                (create-recording!)
        ;; before the dump, so a dump that fails leaves the new recording as the one to rotate or stop next
        [^Recording old-recording _] (reset-vals! recording-atom new-recording)]
    (try
      (let [output-file (unused-output-file dir-path)]
        (.stop old-recording)
        (.dump old-recording output-file)
        (log/infof "Performance info written to: %s" (str output-file)))
      (finally
        (.close old-recording)))))

(defn- start-rolling-mode!
  "Start rolling directory mode. Every `interval-minutes`, dumps the current recording
   to a timestamped file in `dir-path` and starts a new recording. Data is only written
   to disk at the end of each interval."
  [^Path dir-path interval-minutes]
  (Files/createDirectories dir-path (into-array FileAttribute []))
  (let [recording (create-recording!)
        _         (reset! recording-atom recording)
        _         (reset! rolling-dir-atom dir-path)
        executor  (ScheduledThreadPoolExecutor. 1 (u/thread-factory "jfr-rolling-dump"))]
    (.scheduleAtFixedRate
     executor
     ^Runnable (fn []
                 (try
                   (rotate-recording! dir-path)
                   (catch Throwable e
                     (log/warnf "Error during rolling performance dump: %s" (ex-message e)))))
     interval-minutes
     interval-minutes
     TimeUnit/MINUTES)
    (reset! dump-executor-atom executor)))

(defn- stop-dump-executor!
  "Stop the scheduled dumps, waiting a few seconds for one that is running."
  []
  (when-let [^ScheduledThreadPoolExecutor executor (first (reset-vals! dump-executor-atom nil))]
    (.shutdown executor)
    (when-not (.awaitTermination executor 5 TimeUnit/SECONDS)
      (.shutdownNow executor))))

(defn- stop-recording!
  "Stops and closes the JFR recording if one is active."
  []
  ;; before the recording is read, since a rotation that is running can replace it
  (try
    (stop-dump-executor!)
    (catch Throwable e
      (log/warnf "Error stopping the performance dumps: %s" (ex-message e))))
  (let [[^Path dir-path _]       (reset-vals! rolling-dir-atom nil)
        [^Recording recording _] (reset-vals! recording-atom nil)]
    (when recording
      (try
        (.stop recording)
        ;; In rolling mode, dump the final partial recording before closing
        (when dir-path
          (.dump recording (unused-output-file dir-path)))
        (log/info "Performance monitoring stopped")
        (catch Throwable e
          (log/warnf "Error stopping performance monitoring: %s" (ex-message e)))
        (finally
          (.close recording))))))

(defn- start-recording!
  "Start a JFR recording as `setting` asks, and return it.
  If the start fails part way, stops what it started and rethrows."
  [^String setting]
  (try
    (if (directory-mode? setting)
      ;; Rolling directory mode: new file every 30 minutes
      (let [^Path dir-path (.toAbsolutePath (Path/of setting (into-array String [])))]
        (start-rolling-mode! dir-path (save-rate-minutes 30))
        (log/infof "Performance monitoring started in rolling mode. Output directory: %s" (str dir-path)))
      ;; Single file mode
      (let [output-path (resolve-output-path setting)
            parent-dir  (.getParent output-path)]
        (when parent-dir
          (Files/createDirectories parent-dir (into-array FileAttribute [])))
        (let [recording (create-recording!)]
          ;; recorded at once, so a failure below can stop it
          (reset! recording-atom recording)
          (.setDumpOnExit recording true)
          (.setDestination recording output-path)
          (start-periodic-dump! recording output-path (save-rate-minutes 5))
          (log/infof "Performance monitoring started. Output file: %s" (str output-path)))))
    (catch Throwable e
      (stop-recording!)
      (throw e)))
  @recording-atom)

;; The recording, as a global-system component, so halting the system stops it too.
;; Startup starts it before any other component, the web server included, so the halt, which stops components in
;; reverse start order unless their dependencies say otherwise, stops it after them, and it records the rest of the
;; shutdown.
(def ^:private recording-component
  (global-system/mutable-component-handle ::recording (constantly nil)))

(defn maybe-enable-monitoring!
  "If `MB_MONITOR_PERFORMANCE` is set, starts a JFR recording.
   - Value `\"true\"` auto-generates a timestamped filename (includes date+time)
   - Value ending in `.jfr` is used as the output filename
   - `\"\"` or `\"false\"` disables monitoring
   - Any other value is treated as a directory for rolling 30-minute JFR files"
  []
  (try
    (let [setting (config/config-str :mb-monitor-performance)]
      (when (and (not (str/blank? setting))
                 (not= "false" setting))
        (global-system/start! recording-component #(start-recording! setting) (fn [_] (stop-recording!)))))
    (catch Throwable e
      (log/warnf "Failed to start performance monitoring: %s" (ex-message e)))))

(defn stop-monitoring!
  "Stops and closes the JFR recording if one is active."
  []
  ;; a failed start registers nothing and stops what it began, but that stop can fail too and leave a recording set
  (when-not (global-system/stop! recording-component)
    (stop-recording!)))

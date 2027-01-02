(ns metabase-crac.launcher
  "Starts Metabase on a JDK with CRaC, saves the running process as an image, and brings up each copy restored from it.

  This is CI tooling, so neither the uberjar nor the shipped source contains it. Making an image:

    java -XX:CRaCCheckpointTo=<image> --add-opens java.desktop/sun.font=ALL-UNNAMED \\
      -cp <Metabase's classpath>:.github/crac/src clojure.main -m metabase-crac.launcher

  It starts Metabase, waits for a line or the end of its standard input, and makes the image.
  JVMs that made one exit with code 137, and any other code is a failure. Restoring a copy:

    METABASE_CRAC_COPY='{:number 1, :resume {:web-server {:port 3001}}}' java -XX:CRaCRestoreFrom=<image>

  where `:number`, from 1 to 16, differs for each copy that runs at the same time, and `:resume` is what [[metabase.core.core/resume!]] takes.
  Standard output is the copy's own. If the original process logs to files, as tests do, `:log-dir` is where the copy
  has files of the same names.
  An image holds the whole memory of the process, secrets included, so keep it private and delete it after use."
  (:gen-class)
  (:require
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [metabase.core.bootstrap :as bootstrap])
  (:import
   (java.util ArrayList Collection Collections Random)
   (java.util.concurrent ThreadLocalRandom)
   (jdk.crac Core Resource)
   (org.apache.logging.log4j LogManager)
   (org.apache.logging.log4j.core Appender LoggerContext)
   (org.apache.logging.log4j.core.appender FileAppender FileAppender$Builder)
   (org.apache.logging.log4j.core.config AppenderRef LoggerConfig)))

(set! *warn-on-reflection* true)

(def ^:private copy-variable "METABASE_CRAC_COPY")

(defn- log [& xs]
  (.println System/err (apply str "[crac] " xs)))

(defn- fail!
  "Print `e`, and exit at once, without the shutdown steps, which need what a suspend has stopped."
  [message ^Throwable e]
  (log message)
  ;; includes suppressed exceptions, which name each file or socket that blocked a checkpoint
  (.printStackTrace e)
  (.flush System/err)
  (.flush System/out)
  (.halt (Runtime/getRuntime) 1))

(def ^:private max-copy-number
  "Each copy's work before it resumes grows with its number."
  16)

(defn- diverge-random-state!
  "Every copy starts with the same state in every random number generator but `SecureRandom`.
  Draw from the shared ones a count of numbers that differs for each copy `number`, so that copies go on differently.
  The counts are far apart, because copies a few draws apart soon repeat each other's numbers. A copy that takes the
  number of one that has exited repeats that one's numbers."
  [number]
  (when-not (<= 1 number max-copy-number)
    (throw (ex-info (str "The :number of a copy must be from 1 to " max-copy-number) {:number number})))
  (let [two-items      (ArrayList. ^Collection (vector 0 1))
        ;; what tests draw from, when this process has loaded it
        test-generator (some-> (find-ns 'metabase.test.util.random) (ns-resolve '*generator*) deref)]
    (dotimes [_ (* 100003 (long number))]
      ;; behind `rand` and `rand-int`
      (Math/random)
      ;; behind `shuffle`
      (Collections/shuffle two-items)
      (.nextInt (ThreadLocalRandom/current))
      (some-> ^Random test-generator .nextInt))
    ;; each new thread takes the next seed for its own ThreadLocalRandom
    (dotimes [_ (* 100 (long number))]
      (doto (Thread. ^Runnable #(ThreadLocalRandom/current))
        .start
        .join))))

;;; ------------------------------------------------- Open files --------------------------------------------------

(defonce ^{:doc "What [[close-log-files!]] took off the loggers."
           :private true}
  closed-log-files
  (atom []))

(defn- logger-context ^LoggerContext []
  (LogManager/getContext (.getContextClassLoader (Thread/currentThread)) false))

(defn- close-log-files!
  []
  (let [context (logger-context)
        config  (.getConfiguration context)]
    (reset! closed-log-files
            (vec (for [^LoggerConfig logger (.values (.getLoggers config))
                       ^AppenderRef ref     (.getAppenderRefs logger)
                       :let                 [appender (.getAppender config (.getRef ref))]
                       :when                (instance? FileAppender appender)]
                   {:logger logger, :ref ref, :appender appender})))
    (doseq [{:keys [^LoggerConfig logger ^AppenderRef ref]} @closed-log-files]
      (.removeAppender logger (.getRef ref)))
    (.updateLoggers context)
    (run! #(.stop ^FileAppender %) (distinct (map :appender @closed-log-files)))))

(defn- file-appender
  ^Appender [^FileAppender closed log-dir]
  (let [file    (io/file log-dir (.getName (io/file (.getFileName closed))))
        builder (FileAppender/newBuilder)]
    (io/make-parents file)
    (.withFileName ^FileAppender$Builder builder (str file))
    (.setName ^FileAppender$Builder builder (.getName closed))
    (.setLayout ^FileAppender$Builder builder (.getLayout closed))
    (.setFilter ^FileAppender$Builder builder (.getFilter closed))
    (doto (.build ^FileAppender$Builder builder)
      (.start))))

(defn- open-log-files!
  [log-dir]
  (when (seq @closed-log-files)
    (when-not log-dir
      (throw (ex-info "The original process logs to files, so each copy needs a :log-dir of its own"
                      {:files (into #{} (map #(.getFileName ^FileAppender (:appender %))) @closed-log-files)})))
    (let [closed->open (into {}
                             (map (juxt identity #(file-appender % log-dir)))
                             (distinct (map :appender @closed-log-files)))]
      (doseq [{:keys [^LoggerConfig logger ^AppenderRef ref appender]} @closed-log-files]
        (.addAppender logger (closed->open appender) (.getLevel ref) (.getFilter ref)))
      (.updateLoggers (logger-context)))))

(defn- keep-temporary-fonts!
  "Java keeps each font that did not come from a file in a temporary one, and deletes those when the process exits.
  Every copy uses the same ones, so the first copy to exit must not delete them."
  []
  (let [read-field (fn [class-name field-name object]
                     (.get (doto (.getDeclaredField (Class/forName class-name) field-name)
                             (.setAccessible true))
                           object))]
    ;; there is no font manager until something draws text
    (when-let [font-manager (read-field "sun.font.FontManagerFactory" "instance" nil)]
      (some-> ^Collection (read-field "sun.font.SunFontManager" "tmpFontFiles" font-manager) .clear))))

(defn- set-open-file-policies!
  []
  (System/setProperty "jdk.crac.resource-policies"
                      (str (io/file (io/resource "metabase_crac/open-file-policies")))))

;;; ------------------------------------------- Checkpoint and restore --------------------------------------------

(defn- resource
  ^Resource []
  (reify Resource
    (beforeCheckpoint [_ _context]
      ((requiring-resolve 'metabase.core.core/suspend!))
      (keep-temporary-fonts!)
      (close-log-files!))
    (afterRestore [_ _context]
      ;; the JVM also calls this in the original process when a checkpoint fails, and that process has no copy to be
      (when-let [settings (System/getenv copy-variable)]
        (let [{:keys [number resume log-dir]} (edn/read-string settings)]
          (diverge-random-state! number)
          (open-log-files! log-dir)
          ((requiring-resolve 'metabase.core.core/resume!) resume)
          (log "copy " number " is running"))))))

;; The JVM holds only a weak reference, and skips a resource that was garbage collected.
(defonce ^:private registered-resource (resource))

(defn checkpoint!
  "Save this process as an image. Returns only in a copy restored from it, once that copy has resumed.
  If the checkpoint, the restore or the resume fails, prints why and exits with code 1."
  []
  (try
    (set-open-file-policies!)
    (.register (Core/getGlobalContext) registered-resource)
    (Core/checkpointRestore)
    (when-not (System/getenv copy-variable)
      (throw (ex-info (str copy-variable " is not set, so this copy has no settings") {})))
    (catch Throwable e
      (fail! "The checkpoint or restore failed:" e))))

(defn -main
  "Start Metabase, wait for standard input, make the image, and keep each restored copy running."
  [& _]
  (bootstrap/-main)
  (log "ready")
  (.read System/in)
  (checkpoint!)
  @(promise))

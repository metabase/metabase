(ns metabase.task.secure-delegate.core
  "Metabase's Quartz `DriverDelegate`s and their installation.

  Quartz's stock delegate reads BLOB columns with a bare `ObjectInputStream`, which reconstructs any
  serializable class the bytes name. Job data is only ever EDN-shaped data in Quartz's own map/trigger
  classes, so we override `getObjectFromBlob` to read through a class allow-list
  ([[metabase.util.deserialization-allowlist]]) — everything outside that set is treated as unreadable.

  The override on the delegate is the only place to do this: `getObjectFromBlob` is `protected` and its
  `ObjectInputStream` is a local, so the filter can't be attached from outside. Scoping it here means
  nothing else in the JVM is touched (drivers, query cache).

  The delegate classes are `gen-class`. [[install!]] loads the one matching the app DB and sets it as
  Quartz's `driverDelegateClass`; it must run before the scheduler initializes (see
  `metabase.app-db.quartz`)."
  (:require
   [metabase.classloader.core :as classloader]
   [metabase.config.core :as config]
   [metabase.global-system.mutable-component :as mc]
   [metabase.global-system.system :as system]
   [metabase.util.deserialization-allowlist :as deserialization-allowlist]
   [metabase.util.log :as log])
  (:import
   (java.io ByteArrayInputStream ByteArrayOutputStream IOException ObjectOutputStream)
   (java.lang.reflect InvocationTargetException Method)
   (java.sql Blob Connection ResultSet SQLException)
   (org.quartz JobKey)
   (org.quartz.impl.jdbcjobstore DriverDelegate)
   (org.quartz.spi ClassLoadHelper)))

(set! *warn-on-reflection* true)

(def ^:private delete-guard
  (system/mutable-component-handle ::delete-guard (constantly nil)))

(defn with-delete-guard
  "Call `thunk` with `guard` bound on this thread for Quartz's deletion transaction.
  Quartz calls `guard` with its delegate, connection, job key and class loader.
  A false result aborts deletion."
  [guard thunk]
  ;; Quartz invokes the delegate on this thread inside its deletion transaction.
  #_{:clj-kondo/ignore [:discouraged-var]}
  (mc/with-bindings {delete-guard guard}
    (thunk)))

(defn check-delete-guard!
  "Check the thread's deletion guard; throw SQLException to roll back if it does not permit deletion."
  [^DriverDelegate delegate ^Connection conn ^JobKey job-key ^ClassLoadHelper loader]
  (when-let [guard @delete-guard]
    (when-not (guard delegate conn job-key loader)
      (throw (SQLException. "Quartz job could not be verified for startup cleanup")))))

;;; ------------------------------------------------ the blob reads ------------------------------------------------

(def blob-allowed-prefixes
  "Classes job data serializes to: the EDN value space plus Quartz's own wrappers (`org.quartz.*`,
  e.g. `JobDataMap`)."
  ;; Widening this list needs care in a cluster. A node that refuses a class fails trigger acquisition on job data
  ;; holding it, and at startup ([[metabase.task.impl]]) deletes jobs and sets triggers to ERROR over it. Ship the
  ;; wider reader in one release before anything writes the new class. The same goes for the reader's array-length and
  ;; depth limits: raise a limit in one release, and write job data past the old limit only in a later one.
  (conj deserialization-allowlist/clojure-data-prefixes "org.quartz."))

(defn- read-job-data [^bytes bs]
  (try
    (deserialization-allowlist/read-object-bytes bs blob-allowed-prefixes)
    (catch ClassNotFoundException e
      ;; Quartz also throws ClassNotFoundException for a missing job class. Startup removes those jobs.
      (throw (IOException. "Missing class in Quartz job data" e)))))

(defn object-from-blob-std
  "`getObjectFromBlob` for `StdJDBCDelegate` (H2/MySQL) — reads via `getBlob` like the base class, but
  through the allow-list."
  [^ResultSet rs ^String col]
  (let [^Blob blob (.getBlob rs col)]
    (when (and blob (pos? (.length blob)))
      ;; Read the bytes first, so a database failure is a `SQLException` and every `IOException` comes from the bytes.
      (read-job-data (.getBytes blob 1 (int (.length blob)))))))

(defn object-from-blob-postgres
  "`getObjectFromBlob` for `PostgreSQLDelegate` — reads via `getBytes` like the base class, but through
  the allow-list."
  [^ResultSet rs ^String col]
  (read-job-data (.getBytes rs col)))

;;; ------------------------------------------------ installation ------------------------------------------------
;;;
;;; The invariant: a jar contains everything. From a jar the gen-class is AOT-compiled and present, so we
;;; never compile at runtime — a missing class there is a build failure we throw on. From source (dev,
;;; test) there's no AOT, so we compile the gen-class on demand ([[dev-compile-delegate!]]) — the only
;;; runtime bytecode/classpath work here, fenced to source only. Jar-vs-source is [[config/jar?]], not
;;; `run-mode` (e2e runs a jar but isn't prod).

(def driver-delegate-property
  "The system property that names Quartz's `DriverDelegate` class."
  "org.quartz.jobStore.driverDelegateClass")

;; Postgres uses PostgreSQLDelegate (byte-based BLOB handling); everything else uses StdJDBCDelegate.
(def ^:private delegate
  {:postgres {:class "metabase.task.secure_delegate.SecurePostgresDelegate"
              :ns    'metabase.task.secure-delegate.postgres}
   :default  {:class "metabase.task.secure_delegate.SecureStdDelegate"
              :ns    'metabase.task.secure-delegate.std}})

(defn- find-class
  "The class named `class-name` from Metabase's classloader, without initializing it.
  Returns nil when there is none, or when `class-name` is nil."
  ^Class [^String class-name]
  (when class-name
    (try
      (Class/forName class-name false (classloader/the-classloader))
      (catch ClassNotFoundException _ nil))))

(defn guarded-deletion-supported?
  "Whether the delegate named by Quartz's system property checks the startup deletion guard.
  Returns nil when the property is absent or its class cannot be found."
  []
  (try
    (when-let [^Class delegate-class (find-class (System/getProperty driver-delegate-property))]
      (let [method (.getMethod delegate-class "selectTriggerKeysForJob" (into-array Class [Connection JobKey]))
            owner  (.getName (.getDeclaringClass method))]
        (contains? #{"metabase.mq.QueueAffinityPostgresDelegate"
                     "metabase.mq.QueueAffinityStdDelegate"
                     "metabase.task.secure_delegate.SecurePostgresDelegate"
                     "metabase.task.secure_delegate.SecureStdDelegate"}
                   owner)))
    (catch Exception _ false)
    (catch LinkageError _ false)))

(defn class-loadable?
  "Whether the class named `class-name` can be found by Metabase's classloader, without initializing it."
  [^String class-name]
  (some? (find-class class-name)))

(defn- dev-compile-delegate!
  "SOURCE-ONLY. Compile the gen-class `ns-sym` with [[classloader/compile-to-temp-dir!]], so that
  `the-classloader`, and so Quartz, can find the class by name.
  Asserts we're not in a jar, so this never compiles bytecode or mutates the classpath in a shipped uberjar (there the
  class is AOT-compiled)."
  [ns-sym]
  (assert (not (config/jar?)) "dev-compile-delegate! must not run from a jar")
  (classloader/compile-to-temp-dir! "mb-quartz-secure-delegate" ns-sym))

(defn- blob-reader-method
  "The `getObjectFromBlob(ResultSet, String)` that `klass` uses, its own or inherited, made callable."
  ^Method [^Class klass]
  (loop [^Class k klass]
    (when k
      (if-let [^Method m (try
                           (.getDeclaredMethod k "getObjectFromBlob" (into-array Class [ResultSet String]))
                           (catch NoSuchMethodException _ nil))]
        (doto m (.setAccessible true))
        (recur (.getSuperclass k))))))

(defn- unlisted-probe-bytes []
  (let [baos (ByteArrayOutputStream.)]
    (with-open [oos (ObjectOutputStream. baos)]
      (.writeObject oos (java.net.URI. "probe:unlisted")))
    (.toByteArray baos)))

(defn- probe-result-set
  "A `ResultSet` holding `bs` for either way a delegate reads a BLOB column, `getBlob` or `getBytes`."
  ^ResultSet [^bytes bs]
  (reify ResultSet
    (^Blob getBlob [_ ^String _col]
      (reify Blob
        (length [_] (alength bs))
        (getBinaryStream [_] (ByteArrayInputStream. bs))
        (getBytes [_ pos len] (java.util.Arrays/copyOfRange bs (int (dec pos)) (int (+ (dec pos) len))))))
    (^bytes getBytes [_ ^String _col] bs)))

(defn- allow-list-refusal-of-probe?
  "Whether `e` is the allow-list's own refusal of the probe's class, as [[deserialization-allowlist/read-object]]
  throws it."
  [e]
  ;; A JVM-wide serialization filter also throws `InvalidClassException`, with \"filter status: REJECTED\", and it
  ;; may refuse the probe while letting other unlisted classes through.
  (= "java.net.URI" (deserialization-allowlist/refused-class-name e)))

(defn- class-refuses-unlisted-classes?
  "Whether a new instance of `klass`, a `DriverDelegate`, refuses a serialized `java.net.URI` in `getObjectFromBlob`
  through [[deserialization-allowlist/read-object]].
  False when it reads that class, refuses it some other way, or cannot be built or called; the last two log why."
  [^Class klass]
  ;; Asked of the delegate's behaviour rather than of where its method is declared: an override that calls Quartz's
  ;; own read, or reads with a bare stream, declares the method too.
  (try
    (let [delegate (.newInstance (.getDeclaredConstructor klass (into-array Class [])) (object-array 0))]
      (.invoke (blob-reader-method klass) delegate (object-array [(probe-result-set (unlisted-probe-bytes)) "probe"]))
      false)
    (catch InvocationTargetException e
      (let [cause (ex-cause e)]
        (or (allow-list-refusal-of-probe? cause)
            (do (log/warnf cause "Quartz delegate %s failed its allow-list probe" (.getName klass))
                false))))
    ;; Throwable, not Exception: a class whose static initializer fails throws an Error, and that is not a delegate to
    ;; keep either.
    (catch Throwable t
      (log/warnf t "Could not build Quartz delegate %s to probe it" (.getName klass))
      false)))

(defn refuses-unlisted-classes?
  "Whether the `DriverDelegate` class named `class-name` refuses a serialized `java.net.URI` in `getObjectFromBlob`
  through Metabase's allow-list reader.
  It checks that one method with that one class, not every way the delegate reads BLOBs.
  False when the class cannot be loaded, built or called, reads that class, or refuses it some other way."
  [^String class-name]
  (try
    (boolean (some-> (find-class class-name) class-refuses-unlisted-classes?))
    (catch LinkageError e
      (log/warnf e "Could not link Quartz delegate %s to probe it" class-name)
      false)))

(defn install!
  "Set Quartz's `driverDelegateClass` to the secure delegate for `db-type`, and return its class name.
  Must run before the scheduler initializes.
  From a jar the class is AOT-compiled; from source it is compiled on demand ([[dev-compile-delegate!]]).
  Throws when the class is missing from a jar, or still cannot be loaded after compiling from source."
  [db-type]
  (let [{:keys [class ns]} (get delegate db-type (:default delegate))]
    (when-not (class-loadable? class)
      ;; missing from a jar is an AOT build problem, so throw rather than compile at runtime
      (when (config/jar?)
        (throw (ex-info (str "Quartz secure delegate " class " is missing from the jar; it should be "
                             "AOT-compiled at build time. This is a build problem.")
                        {:class class})))
      (log/infof "Compiling Quartz secure delegate %s (running from source, no AOT)" class)
      (dev-compile-delegate! ns)
      (when-not (class-loadable? class)
        (throw (ex-info (str "Compiled " ns ", but " class " still cannot be loaded") {:class class}))))
    (System/setProperty driver-delegate-property class)
    class))

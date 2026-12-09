(ns metabase.task.bootstrap
  (:require
   [metabase.classloader.core :as classloader]
   [metabase.task.secure-delegate :as secure-delegate]
   [metabase.util.log :as log]))

(set! *warn-on-reflection* true)

;; Optional interceptor for wrapping JDBC connections before Quartz uses them.
;; Set by task.tracing to add SQL-level tracing. nil means no interception.
(defonce ^:private connection-interceptor (atom nil))

(defn set-connection-interceptor!
  "Set an optional function to wrap JDBC connections before Quartz uses them.
   Called by task.tracing to add SQL-level tracing. Pass nil to remove."
  [f]
  (reset! connection-interceptor f))

(defn intercept-connection
  "Wrap `conn` with the interceptor set by [[set-connection-interceptor!]], if any."
  [conn]
  (if-let [interceptor @connection-interceptor]
    (interceptor conn)
    conn))

(defn- load-class ^Class [^String class-name]
  (Class/forName class-name true (classloader/the-classloader)))

(defrecord ^:private ClassLoadHelper []
  org.quartz.spi.ClassLoadHelper
  (initialize [_])
  (getClassLoader [_]
    (classloader/the-classloader))
  (loadClass [_ class-name]
    (load-class class-name))
  (loadClass [_ class-name _]
    (load-class class-name)))

(when-not *compile-files*
  (System/setProperty "org.quartz.scheduler.classLoadHelper.class" (.getName ClassLoadHelper)))

(defonce ^:private jdbc-property-setters
  ;; Extra fns (of db-type) run by set-jdbc-backend-properties! right before the scheduler initializes.
  ;; Lets a higher-level module (e.g. `mq`, which installs its node-affinity Quartz DriverDelegate)
  ;; hook in without `task` depending on it — `task` cannot depend on the modules that depend on it.
  (atom []))

(defn register-jdbc-property-setter!
  "Register `f` (a fn of the app-db `db-type`) to run when Quartz's JDBC backend properties are set,
  just before the scheduler initializes. Used by the `mq` module to install its node-affinity
  `DriverDelegate` — registering here inverts the dependency so `task` never references `mq`."
  [f]
  (swap! jdbc-property-setters conj f))

(defn set-jdbc-backend-properties!
  "Set the appropriate system properties needed so Quartz can connect to the JDBC backend. (Since we don't know our DB
  connection properties ahead of time, we'll need to set these at runtime rather than Setting them in the
  `quartz.properties` file.)

  Installs Metabase's per-DB `DriverDelegate` (see [[metabase.task.secure-delegate]]): a
  `StdJDBCDelegate`/`PostgreSQLDelegate` subclass that reads BLOB columns through a class allow-list, so
  Quartz reconstructs only the plain-data classes Metabase's job data is made of. Then runs any setters
  registered via [[register-jdbc-property-setter!]]. A registered setter that throws is logged and
  skipped so the scheduler still gets a working delegate.

  A setter may replace the delegate.
  If the one it leaves does not refuse a serialized `java.net.URI` through Metabase's allow-list reader in
  `getObjectFromBlob`, the secure delegate is installed again.
  That checks one method with one class, so a setter's delegate must not override Quartz's other BLOB reads."
  [db-type]
  ;; outside the `try` below on purpose: if the secure delegate cannot be installed, the scheduler does not start
  (secure-delegate/install! db-type)
  (doseq [setter @jdbc-property-setters]
    (try
      (setter db-type)
      (catch Throwable t
        (log/warnf "A registered Quartz JDBC property setter failed; continuing: %s" (ex-message t)))))
  (let [installed (System/getProperty secure-delegate/driver-delegate-property)]
    (when-not (secure-delegate/refuses-unlisted-classes? installed)
      ;; installed before logging: a log call evaluates its arguments only when its level is enabled
      (let [reinstalled (secure-delegate/install! db-type)]
        (log/errorf (str "Quartz delegate %s cannot be loaded, or its getObjectFromBlob did not refuse a serialized"
                         " java.net.URI through Metabase's allow-list reader; using %s")
                    installed reinstalled)))))

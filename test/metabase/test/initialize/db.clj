(ns metabase.test.initialize.db
  (:require
   [metabase.app-db.connection :as mdb.connection]
   [metabase.app-db.core :as mdb]
   [metabase.app-db.quartz :as app-db.quartz]
   [metabase.app-db.snapshot-test-util :as snapshot]
   [metabase.audit-app.task.partitions :as partitions]
   [metabase.global-system.mutable-component :as mc]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [next.jdbc :as next.jdbc]
   [next.jdbc.result-set :as jdbc.rs]
   [toucan2.core :as t2])
  (:import
   (com.mchange.v2.c3p0 PoolBackedDataSource)
   (java.lang Thread$State)))

(set! *warn-on-reflection* true)

;; A Postgres snapshot attaches its `query_execution` partitions with the bounds they had on the day it was dumped, and
;; only the Quartz job creates later ones, which tests never run. Without this, a DB loaded from a snapshot refuses
;; every query execution dated past the snapshot's last partition.
;; `partitions-to-create` takes the newest month from the partition names, so the catch-all is named for its last month.
;; Should `manage-partitions` ever run on this DB, it then adds nothing before December 2098, and January 2099 after.
(def ^:private catch-all-partition
  {:name "query_execution_2098_12"
   :to   "2099-01-01"})

(defn- create-catch-all-partition!
  "Create one `query_execution` partition from the upper bound of the newest one to 2099, on Postgres only."
  [conn db-type]
  (when (= db-type :postgres)
    (let [newest (last (sort (partitions/current-partitions conn)))
          ;; e.g. "FOR VALUES FROM ('1970-01-01 00:00:00+00') TO ('2027-01-01 00:00:00+00')"
          bound  (:bound (next.jdbc/execute-one! conn
                                                 ["SELECT pg_get_expr(relpartbound, oid) AS bound
                                                     FROM pg_class
                                                    WHERE oid = ?::regclass" newest]
                                                 {:builder-fn jdbc.rs/as-unqualified-maps}))
          [_ to] (re-find #"TO \('([^']+)'\)" bound)]
      (partitions/create-partition conn (assoc catch-all-partition :from to)))))

(defn load-snapshot-if-empty!
  "Seed a not-yet-migrated test app DB from the pinned snapshot, so the Liquibase run that follows only applies
  what the snapshot does not record.
  It does nothing when the DB already has tables (a reused app DB), when no snapshot is available for this server's
  dialect, for example without network (see [[snapshot/loadable?]]), or when this JVM does not set up an app DB the
  way the snapshot was made (see [[snapshot/matches-environment?]]).
  On Postgres it then creates one `query_execution` partition from the end of the snapshot's newest one to 2099."
  ([]
   (load-snapshot-if-empty! (mdb/db-type) (mdb/data-source)))
  ([db-type ^javax.sql.DataSource data-source]
   (with-open [conn (.getConnection data-source)]
     (when (and (snapshot/matches-environment?)
                (empty? (snapshot/user-tables conn db-type))
                (snapshot/loadable? conn db-type))
       (log/info (u/format-color 'blue "Loading %s app DB snapshot %s (migrated through %s)..."
                                 (snapshot/flavor conn db-type) snapshot/snapshot-version
                                 (snapshot/through-changeset-id)))
       (snapshot/load-snapshot! conn db-type)
       (create-catch-all-partition! conn db-type)))))

(defn- stall-thread-kind [[^Thread thread frames]]
  (let [classes (map #(.getClassName ^StackTraceElement %) frames)]
    (cond
      (some (fn [^StackTraceElement frame]
              (and (= "com.mchange.v2.resourcepool.BasicResourcePool" (.getClassName frame))
                   (= "awaitAvailable" (.getMethodName frame))))
            frames) :checkout
      (some #(.startsWith ^String % "com.mchange.v2.async.") classes) :c3p0-helper
      (or (= Thread$State/BLOCKED (.getState thread))
          (some #(.startsWith ^String % "toucan2.jdbc.") classes)) :possible-blocker
      :else :other)))

(defn- print-stall-diagnostic! [^PoolBackedDataSource pool waiters]
  (let [threads (group-by stall-thread-kind (Thread/getAllStackTraces))]
    (.print System/err
            (apply str "Presto CI app DB stall "
                   {:total         (.getNumConnectionsDefaultUser pool)
                    :busy          (.getNumBusyConnectionsDefaultUser pool)
                    :idle          (.getNumIdleConnectionsDefaultUser pool)
                    :waiters       waiters
                    :pending-tasks (.getThreadPoolNumTasksPending pool)}
                   "\n"
                   (for [[kind limit] [[:checkout 8] [:c3p0-helper 16] [:possible-blocker 16] [:other 8]]
                         [^Thread thread frames] (take limit (threads kind))]
                     (apply str (str kind " thread " (.threadId thread) " " (.getState thread) "\n")
                            (for [^StackTraceElement frame (take 32 frames)]
                              (format "  at %s.%s:%d%n"
                                      (.getClassName frame)
                                      (.getMethodName frame)
                                      (.getLineNumber frame)))))))))

(defn- watch-checkout-waiters! [^PoolBackedDataSource pool]
  (u/ignore-exceptions
    (loop [consecutive-polls 0]
      (Thread/sleep 1000)
      (let [waiters (.getNumThreadsAwaitingCheckoutDefaultUser pool)
            consecutive-polls (if (pos? waiters) (inc consecutive-polls) 0)]
        (if (= 3 consecutive-polls)
          (print-stall-diagnostic! pool waiters)
          (recur consecutive-polls))))))

(defn- start-presto-stall-watcher! []
  (u/ignore-exceptions
    (when (= (System/getenv "GITHUB_JOB") "be-tests-presto-jdbc-ee")
      (let [pool (mdb/data-source)]
        (when (instance? PoolBackedDataSource pool)
          (doto (Thread. #(watch-checkout-waiters! pool) "presto-ci-app-db-stall")
            (.setDaemon true)
            (.start)))))))

;; The initialized marker is global, so setting up a temporarily bound DB (e.g. inside `with-temp-empty-app-db`) would
;; leave the shared one empty for every later test.
(defn init!
  "Set up the shared test app DB, which is always the root app DB, whatever this thread has bound."
  []
  ;; Read the root once and bind it, so a root replaced on another thread mid-setup cannot split setup across two DBs.
  (mdb/with-application-db (mc/without-binding (mdb.connection/application-db-handle)
                                               mdb.connection/current-application-db)
    (log/info (u/format-color 'blue "Setting up %s test DB and running migrations..." (mdb/db-type)))
    (app-db.quartz/set-jdbc-backend-properties! (mdb/db-type))
    (load-snapshot-if-empty!)
    (mdb/setup-db! :create-sample-content? false) ; skip sample content for speed. this doesn't reflect production
    (log/info (t2/with-connection [^java.sql.Connection conn]
                (let [metadata (.getMetaData conn)]
                  (u/format-color 'blue "Application DB is %s %s"
                                  (.getDatabaseProductName metadata)
                                  (.getDatabaseProductVersion metadata)))))
    (start-presto-stall-watcher!)))

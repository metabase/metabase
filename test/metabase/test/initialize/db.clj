(ns metabase.test.initialize.db
  (:require
   [java-time.api :as t]
   [metabase.app-db.connection :as mdb.connection]
   [metabase.app-db.core :as mdb]
   [metabase.app-db.quartz :as app-db.quartz]
   [metabase.app-db.snapshot-test-util :as snapshot]
   [metabase.audit-app.task.partitions :as partitions]
   [metabase.global-system.mutable-component :as mc]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

;; A Postgres snapshot attaches its `query_execution` partitions with the bounds they had on the day it was dumped, and
;; only the Quartz job creates later ones, which tests never run. Without this, a DB loaded from a snapshot refuses
;; every query execution dated past the snapshot's last partition.
(defn- create-current-partitions!
  "Create each monthly `query_execution` partition after the newest one through next month, on Postgres only."
  [conn db-type]
  (when (= db-type :postgres)
    (let [newest (apply t/max (map #'partitions/start-date-for-partition (partitions/current-partitions conn)))]
      ;; `manage-partitions` adds only the month it is given and the next, so step it through every month since the
      ;; newest partition, or the months between would have none. No retention period, so nothing is dropped.
      (doseq [month (take-while #(not (t/after? % (t/local-date)))
                                (iterate #(t/plus % (t/months 1)) newest))]
        (partitions/manage-partitions conn month nil)))))

(defn- load-snapshot-if-empty!
  "Seed a not-yet-migrated test app DB from the pinned snapshot, so the Liquibase run that follows only applies
  what the snapshot does not record.
  It does nothing when the DB already has tables (a reused app DB), when no snapshot is checked in for this server's
  dialect, or when this JVM does not set up an app DB the way the snapshot was made (see
  [[snapshot/matches-environment?]]).
  On Postgres it then creates the `query_execution` partitions from the snapshot's newest one through next month."
  []
  (let [db-type (mdb/db-type)]
    (with-open [conn (.getConnection (mdb/data-source))]
      (when (and (snapshot/matches-environment?)
                 (empty? (snapshot/user-tables conn db-type))
                 (snapshot/loadable? conn db-type))
        (log/info (u/format-color 'blue "Loading %s app DB snapshot %s (migrated through %s)..."
                                  (snapshot/flavor conn db-type) snapshot/snapshot-version
                                  (snapshot/through-changeset-id)))
        (snapshot/load-snapshot! conn db-type)
        (create-current-partitions! conn db-type)))))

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
                                  (.getDatabaseProductVersion metadata)))))))

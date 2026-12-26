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
   [toucan2.core :as t2]))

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
       ;; Partition queries use the bound app DB's SQL dialect, which may differ from the target's.
       (mdb/with-application-db (mdb/application-db db-type data-source)
         (create-catch-all-partition! conn db-type))))))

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

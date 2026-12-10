(ns metabase.search.task.search-index
  (:require
   [clojurewerkz.quartzite.jobs :as jobs]
   [clojurewerkz.quartzite.schedule.simple :as simple]
   [clojurewerkz.quartzite.triggers :as triggers]
   [metabase.app-db.cluster-lock :as cluster-lock]
   [metabase.queue-listener.core :as queue-listener]
   [metabase.search.core :as search]
   [metabase.search.engine :as search.engine]
   [metabase.search.ingestion :as ingestion]
   [metabase.settings.core :as setting]
   [metabase.startup.core :as startup]
   [metabase.task.core :as task]
   [metabase.tracing.core :as tracing])
  (:import
   (java.time Instant)
   (java.util Date)))

(set! *warn-on-reflection* true)

(def ^:private init-stem "metabase.task.search-index.init")
(def ^:private reindex-stem "metabase.task.search-index.reindex")
(def ^:private cluster-lock-name ::search-index-lock)

(def init-job-key
  "Key used to define and trigger a job that ensures there is an active index."
  (jobs/key (str init-stem ".job")))

(def reindex-job-key
  "Key used to define and trigger a job that rebuilds the entire index from scratch."
  (jobs/key (str reindex-stem ".job")))

;; We define the job bodies outside the defrecord, so that we can redefine them live from the REPL

(defn- do-with-index-lock [thunk]
  ;; Keep the cluster lock on a separate connection, so the rebuild's writes commit as they go rather than waiting in
  ;; the lock's transaction:
  ;; - MySQL index DDL commits implicitly, which would end that transaction and release the lock.
  ;; - On Postgres, `search_index_metadata` rows and DDL left uncommitted there block any other index writer that
  ;;   holds the index slot lock, while the rebuild waits for that slot lock. Neither the JVM nor Postgres sees that
  ;;   deadlock.
  ;; On Postgres and MySQL a rebuild then holds three app DB connections at once: the lock's, the transaction that
  ;; streams source rows, and the one that writes batches. With a pool smaller than that, the rebuild times out waiting
  ;; for a connection.
  (cluster-lock/with-detached-cluster-lock {:lock cluster-lock-name}
    (thunk)))

(defn- refresh-settings!
  "Reload the settings cache if another node changed a setting, since a job triggered by that change can run here before
  the cache's next check, and ingestion reads settings such as the remote sync one that decides what is curated."
  []
  (setting/restore-cache-if-needed! :force-check? true))

(defn init!
  "Create a new index, if necessary"
  []
  (when (search/supports-index?)
    (tracing/with-span :search "search.task.init" {}
      (do-with-index-lock #(search/init-index! {:force-reset? false, :re-populate? false})))))

(task/defjob SearchIndexReindex
  "Populate a new Search Index"
  {:saved-class "metabase.search.task.search_index.SearchIndexReindex"
   :concurrent? false
   :worktree-scope :main}
  [_ctx]
  (refresh-settings!)
  (do-with-index-lock #(search/reindex! {:async? false})))

(task/defjob SearchIndexInit
  "Ensure indexes exist for the active engines"
  {:saved-class "metabase.search.task.search_index.SearchIndexInit"
   :concurrent? false
   :worktree-scope :main}
  [_ctx]
  (refresh-settings!)
  (init!))

;; Atom holding a promise that is delivered when the background init thread finishes.
;; nil when no init has been started — [[wait-for-init!]] returns immediately in that case.
(defonce ^:private init-promise (atom nil))

(defn wait-for-init!
  "Block until the background search index initialization has completed.
   No-op if init has not been started (e.g. in unit tests)."
  []
  (some-> @init-promise deref))

(defmethod startup/def-startup-logic! ::SearchIndexInit [_]
  (let [p (promise)]
    (reset! init-promise p)
    (doto (Thread. ^Runnable (fn []
                               (try
                                 (init!)
                                 (finally
                                   (deliver p true)))))
      .start)))

(defn trigger-init-for-newly-active-engines!
  "Trigger the init job if any engine beyond `before` is now active.
  A newly activated engine needs its index initialized before it can serve; already-active engines are
  skipped because semantic init re-gates every searchable document.
  No-op when the init job is not registered, i.e. the scheduler is not running (tests)."
  [before]
  (when (and (seq (remove before (search.engine/active-engines)))
             (task/job-exists? init-job-key))
    (task/trigger-now! init-job-key)))

(defn trigger-reindex!
  "Rebuild every engine's index now rather than at its next scheduled run, for a change that the index stores but no
  row's change touches. Runs the reindex job, and the init job too, since the semantic engine has no reindex and its
  init re-gates every document. No-op for a job that is not registered, i.e. when the scheduler is not running (tests)."
  []
  (doseq [job-key [reindex-job-key init-job-key]
          :when   (task/job-exists? job-key)]
    (task/trigger-now! job-key)))

;; A durable job with no schedule: triggered on demand when an engine is activated at runtime,
;; e.g. by the additional-search-engines setter.
(defmethod task/init! ::SearchIndexInit [_]
  (task/add-job! (jobs/build
                  (jobs/of-type SearchIndexInit)
                  (jobs/store-durably)
                  (jobs/with-identity init-job-key))))

(defmethod task/init! ::SearchIndexReindex [_]
  (let [job         (jobs/build
                     (jobs/of-type SearchIndexReindex)
                     (jobs/store-durably)
                     (jobs/with-identity reindex-job-key))
        trigger-key (triggers/key (str reindex-stem ".trigger"))
        trigger     (triggers/build
                     (triggers/with-identity trigger-key)
                     (triggers/for-job reindex-job-key)
                     (triggers/start-at (Date/from (.plusSeconds (Instant/now) 3600)))
                     (triggers/with-schedule
                      (simple/schedule
                       (simple/with-interval-in-hours 1)
                       (simple/repeat-forever))))]
    (task/schedule-task! job trigger)))

(defmethod queue-listener/init-listener! ::SearchIndexUpdate [_]
  (ingestion/start-listener!))

(comment
  (task/job-exists? reindex-job-key)
  (task/trigger-now! reindex-job-key))

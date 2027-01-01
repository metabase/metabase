(ns metabase.search.worktree
  "The search indexes of remote sync worktrees other than the default one.
  A worktree's index is built when the worktree is created, and after the default worktree's index is initialized, as
  after an upgrade. A search that finds no index of its worktree also requests the build.
  Once built, the writes made in the worktree, and the writes to Tables and Databases made in any worktree, keep its
  index current; see [[metabase.search.events]]. Each rebuild of the default worktree's index, hourly and on request,
  and each change of the site locale rebuilds the worktrees' indexes too: as the default worktree's does, the rebuild
  repairs what incremental updates miss, such as a failed batch, and refreshes view counts, which are written without
  an event."
  (:require
   [metabase.app-db.cluster-lock :as cluster-lock]
   [metabase.app-db.core :as mdb]
   [metabase.global-system.mutable-component :as mc]
   [metabase.global-system.system :as system]
   [metabase.lib-be.core :as lib-be]
   [metabase.search.db :as search.db]
   [metabase.search.engine :as search.engine]
   [metabase.tracing.core :as tracing]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.util.quick-task :as quick-task])
  (:import
   (java.util.concurrent Executors ExecutorService)))

(set! *warn-on-reflection* true)

;; Builds queue on an executor of their own: on the quick-task one they would wait behind database syncs, which can
;; take hours, and hold them up in turn.
(def ^:private build-executor-component
  (system/mutable-component-handle ::build-executor (constantly nil)))

(defn- build-executor
  ^ExecutorService []
  (system/ensure-started! build-executor-component
                          #(Executors/newSingleThreadExecutor (u/thread-factory "search-index-build-%d"))
                          #(.shutdownNow ^ExecutorService %)))

;; Rebuilds of every worktree's index queue on another, so that the first build of a worktree with no index does not
;; wait behind them. Each worktree's build lock lets one node at a time build that worktree's index.
(def ^:private rebuild-executor-component
  (system/mutable-component-handle ::rebuild-executor (constantly nil)))

(defn- rebuild-executor
  ^ExecutorService []
  (system/ensure-started! rebuild-executor-component
                          #(Executors/newSingleThreadExecutor (u/thread-factory "search-index-rebuild-%d"))
                          #(.shutdownNow ^ExecutorService %)))

;; The ids of the worktrees whose indexes this node is building, under `:building`, and under `:retry-at` the deadline,
;; from `u/deadline-in`, before which it requests no build of each worktree whose last build failed or found the lock
;; held. Without the delay, every search in such a worktree would request the build again.
;; Under `:failures`, the number of builds of each worktree that have failed in a row, which double its delay, so a
;; failure that lasts costs a few builds an hour rather than one each 30 seconds. `:retry-at` can't hold the count,
;; since a claim clears it.
;; Under `:rebuild-queued`, the ids of the worktrees whose rebuild this node has queued and not yet started. Another
;; request then adds nothing, so the queue holds at most one rebuild of each worktree, however long a round takes.
(def ^:private builds-component
  (system/mutable-component-handle ::builds (constantly {:building #{}, :retry-at {}, :failures {}, :rebuild-queued #{}})))

(def ^:private build-retry-delay-ms (u/seconds->ms 30))

(def ^:private max-build-retry-delay-ms (u/minutes->ms 60))

(defn- build-lock
  "The cluster lock that builds of the index of the worktree with `worktree-id` take.
  Each worktree has a lock of its own, so a node's rebuilds of other worktrees never hold up the first build of a new
  one, which tries the lock only once."
  [worktree-id]
  (keyword (namespace ::index-build-lock) (str (name ::index-build-lock) "-" worktree-id)))

(defn- do-with-build-lock
  "Call `thunk` holding the cluster lock that builds of the index of the worktree this thread works in take, so that
  one node at a time builds it.
  Throws an ex-info with `:lock-names` in its ex-data when another build of that index holds the lock."
  [rebuild? thunk]
  ;; The lock stays on a connection of its own, so the build's writes commit as they go, as a rebuild of the default
  ;; worktree's index does, see `metabase.search.task.search-index`. The build writes its batches on other connections,
  ;; which could not see a table and metadata row left uncommitted in the lock's transaction, and MySQL index DDL
  ;; commits implicitly, which would end that transaction and release the lock.
  ;; Searches can request a missing index again. Give a scheduled or explicit rebuild time to acquire the lock.
  (cluster-lock/with-detached-cluster-lock (cond-> {:lock (build-lock (mdb/worktree-id))}
                                             (not rebuild?) (assoc :retry-config {:max-retries 0}))
    (thunk)))

(defn served?
  "Whether an active engine serves searches in the remote sync worktree this thread works in from an index of it."
  []
  (boolean (some search.engine/serves-worktree? (search.engine/active-engines))))

(defn- sync-tracking!
  "Sync what each active engine tracks of the indexes of the remote sync worktree this thread works in with the app DB."
  []
  (run! search.engine/sync-worktree-tracking! (search.engine/active-engines)))

(defn build-worktree-index!
  "Build the indexes of the remote sync worktree, other than the default one, that this thread works in, for
  each active engine that implements [[search.engine/build-worktree-index!]], making each active once it is complete.
  Returns the most documents any engine indexed in each model, or nil in the default worktree, when no active engine
  indexes worktrees, or when none indexed a document."
  []
  (when (mdb/non-default-worktree?)
    (tracing/with-span :search "search.build-worktree-index" {}
      (lib-be/with-metadata-provider-cache
        (let [timer  (u/start-timer)
              report (reduce (partial merge-with max)
                             nil
                             (for [e (search.engine/active-engines)]
                               (search.engine/build-worktree-index! e)))]
          (when report
            (log/infof "Built the search index of worktree %d in %.0fms %s"
                       (mdb/worktree-id) (u/since-ms timer) (sort-by (comp - val) report)))
          report)))))

(defn- claimable?
  "Whether the state `builds` lets this node start a build of the worktree with `worktree-id` now: it is not
  building it, and the delay after its last failed build has passed."
  [{:keys [building retry-at]} worktree-id]
  (and (not (contains? building worktree-id))
       (u/deadline-passed? (get retry-at worktree-id))))

(defn- claim-build!
  "Claim the build of the worktree with `worktree-id`, and return whether this call claimed it."
  [worktree-id]
  (let [[old new] (mc/swap-vals! builds-component
                                 #(cond-> %
                                    (claimable? % worktree-id)
                                    (-> (update :building conj worktree-id)
                                        (update :retry-at dissoc worktree-id))))]
    ;; compares the states, since the deadline can pass between the swap and a second `claimable?`
    (and (contains? (:building new) worktree-id)
         (not (contains? (:building old) worktree-id)))))

(defn- queue-rebuild!
  "Mark a rebuild of the worktree with `worktree-id` queued, and return whether none was queued already."
  [worktree-id]
  (let [[old] (mc/swap-vals! builds-component update :rebuild-queued (fnil conj #{}) worktree-id)]
    (not (contains? (:rebuild-queued old) worktree-id))))

(defn- unqueue-rebuild!
  "Mark the rebuild of the worktree with `worktree-id` no longer queued, as when it starts, so a request made while it
  runs queues another."
  [worktree-id]
  (mc/swap! builds-component update :rebuild-queued disj worktree-id))

(defn- release-build!
  "Release the claim on the build of the worktree with `worktree-id`, which ended with `outcome`:
  - `:built`: it left the worktree served, so the next build waits for no delay.
  - `:failed`: it threw, or left the worktree unserved, so the next one waits 30 seconds, doubled for each further
    failure in a row, up to an hour.
  - `:lock-held`: another build held the lock, so the next one waits 30 seconds.
  - `:not-run`: its task never ran, so the next one may start at once."
  [worktree-id outcome]
  (mc/swap! builds-component
            (fn [builds]
              (let [builds   (update builds :building disj worktree-id)
                    failures (inc (get-in builds [:failures worktree-id] 0))
                    retry-at #(assoc-in %1 [:retry-at worktree-id] (u/deadline-in %2))]
                (case outcome
                  :built     (update builds :failures dissoc worktree-id)
                  :failed    (-> builds
                                 (assoc-in [:failures worktree-id] failures)
                                 ;; the shift is capped, since a long one would wrap around to a negative delay
                                 (retry-at (min max-build-retry-delay-ms
                                                (* build-retry-delay-ms (bit-shift-left 1 (min (dec failures) 16))))))
                  :lock-held (retry-at builds build-retry-delay-ms)
                  :not-run   builds)))))

(defn request-index-build!
  "Start building the indexes of the remote sync worktree, other than the default one, that this thread works in, on
  another thread, unless this node is building them already, or the delay after a build that failed, or left the
  worktree unserved, has not passed.
  With `:rebuild? true`, queue a fresh build on the rebuild executor even if another is running or an active index
  exists, unless one is queued already. A build already running may have started before the change that prompted the
  rebuild, or under a different site locale.
  Returns the `Future` of the build, or nil, as after logging that its executor rejected it."
  [& {:keys [rebuild?]}]
  (when (mdb/non-default-worktree?)
    (let [worktree-id (mdb/worktree-id)]
      (when (if rebuild? (queue-rebuild! worktree-id) (claim-build! worktree-id))
        (try
          ;; a quick task runs outside any transaction of the caller, on a connection of its own
          ;; A build takes as long as the worktree's rows take to index. Cut short, it would fail and start again.
          (quick-task/submit-task-on!
           (if rebuild? (rebuild-executor) (build-executor))
           {:timeout-ms Long/MAX_VALUE}
           (fn []
             (when rebuild?
               (unqueue-rebuild! worktree-id))
             (let [outcome (volatile! :failed)]
               (try
                 (do-with-build-lock rebuild?
                                     (fn []
                                       ;; An engine may track the worktree's indexes from a read minutes old, which after a change of the
                                       ;; site locale still names the index in the old one.
                                       (sync-tracking!)
                                       ;; A worktree deleted while its build waited has nothing to index.
                                       (when (and (or rebuild? (not (served?)))
                                                  (search.db/worktree-exists? worktree-id))
                                         (build-worktree-index!))))
                 ;; A build that leaves the worktree unserved, as when no active engine indexes worktrees, waits as a
                 ;; failed one does, or each search would request another.
                 (when (served?)
                   (vreset! outcome :built))
                 (catch Exception e
                   (if (and (not rebuild?) (:lock-names (ex-data e)))
                     (do (vreset! outcome :lock-held)
                         (log/debugf "Another build holds the lock; the index of worktree %d is built later" worktree-id))
                     (log/errorf e "Failed to build the search index of worktree %d" worktree-id)))
                 (finally
                   (when-not rebuild?
                     (release-build! worktree-id @outcome)))))))
          (catch Exception e
            ;; The task never ran, so its `finally` cannot release the claim. A failed submission, as when the executor
            ;; has shut down, says nothing of the build, so the next request may claim it at once.
            (if rebuild?
              (unqueue-rebuild! worktree-id)
              (release-build! worktree-id :not-run))
            ;; Callers request a build on the way to other work, such as a search or the creation of the worktree, which
            ;; must not fail with it.
            (log/errorf e "Failed to submit the build of the search index of worktree %d" worktree-id)
            nil))))))

(defn request-index-builds!
  "Request, with [[request-index-build!]], the build of the indexes of every remote sync worktree but the default one.
  With `:rebuild? true`, replace existing indexes too.
  Logs and returns nil when the worktrees cannot be read, and logs a failed request and goes on to the next worktree."
  [& {:as opts}]
  (when-let [worktree-ids (try
                            (search.db/non-default-worktree-ids)
                            (catch Exception e
                              (log/error e "Failed to read the remote sync worktrees whose search indexes to build")
                              nil))]
    (doseq [worktree-id worktree-ids]
      (try
        (mdb/with-worktree-scope worktree-id
          (request-index-build! opts))
        (catch Exception e
          (log/errorf e "Failed to request the build of the search index of worktree %d" worktree-id))))))

(defn index-not-found-exception
  "The exception a search throws in a remote sync worktree whose index is still being built."
  []
  (ex-info (tru "Search is unavailable in this worktree until its search index is built. Try again shortly.")
           {:search/index-not-found? true
            :status-code             503
            :worktree-id             (mdb/worktree-id)}))

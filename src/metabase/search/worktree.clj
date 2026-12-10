(ns metabase.search.worktree
  "The search indexes of remote sync worktrees other than the default one, which are built on demand: when a worktree
  is searched and has no index for this spec version and locale, as after its first pull, an upgrade or a change of
  the site locale. Once built, the writes made in the worktree keep its index current."
  (:require
   [metabase.app-db.cluster-lock :as cluster-lock]
   [metabase.app-db.core :as mdb]
   [metabase.global-system.mutable-component :as mc]
   [metabase.global-system.system :as system]
   [metabase.lib-be.core :as lib-be]
   [metabase.search.engine :as search.engine]
   [metabase.tracing.core :as tracing]
   [metabase.util :as u]
   [metabase.util.log :as log]))

(set! *warn-on-reflection* true)

;; The ids of the worktrees whose indexes this node is building.
(def ^:private building-component
  (system/mutable-component-handle ::building (constantly #{})))

(def ^:private build-lock ::index-build-lock)

(defn- do-with-build-lock
  "Call `thunk` holding the cluster lock that worktree index builds take, so that the nodes build one at a time."
  [thunk]
  ;; The lock stays on a connection of its own, so the build's writes commit as they go, as a rebuild of the default
  ;; worktree's index does, see `metabase.search.task.search-index`. The build writes its batches on other connections,
  ;; which could not see a table and metadata row left uncommitted in the lock's transaction, and MySQL index DDL
  ;; commits implicitly, which would end that transaction and release the lock.
  (cluster-lock/with-detached-cluster-lock {:lock build-lock}
    (thunk)))

(defn served?
  "Whether an active engine serves searches in the remote sync worktree this thread works in from an index of it."
  []
  (boolean (some search.engine/serves-worktree? (search.engine/active-engines))))

(defn build-worktree-index!
  "Build the indexes of the remote sync worktree, other than the default one, that this thread works in, for each
  active engine that indexes worktrees, and make each active once it holds every document.
  Returns the peak number of documents indexed in each model, or nil in the default worktree, when no active engine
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

(defn request-index-build!
  "Start building the indexes of the remote sync worktree, other than the default one, that this thread works in, on
  another thread, unless this node is building them already. The build waits for those of other worktrees, and does
  nothing when another node has built the indexes meanwhile. Returns the future of the build, or nil."
  []
  (when (mdb/non-default-worktree?)
    (let [worktree-id (mdb/worktree-id)
          [building]  (mc/swap-vals! building-component conj worktree-id)]
      (when-not (contains? building worktree-id)
        (future
          (try
            (do-with-build-lock
             #(when-not (served?)
                (build-worktree-index!)))
            (catch Exception e
              (log/errorf e "Failed to build the search index of worktree %d" worktree-id))
            (finally
              (mc/swap! building-component disj worktree-id))))))))

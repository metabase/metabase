(ns metabase.transforms.execute
  (:require
   [metabase.app-db.core :as mdb]
   [metabase.indexes.models.table-index :as table-index]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.transforms-base.interface :as transforms-base.i]
   [metabase.transforms-base.schema :as transforms-base.schema]
   [metabase.transforms-base.util :as transforms-base.u]
   [metabase.transforms.db :as transforms.db]
   [metabase.transforms.interface :as transforms.i]
   [metabase.transforms.schema :as transforms.schema]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]))

(set! *warn-on-reflection* true)

(mu/defn- resolve-target :- ::transforms-base.schema/transform
  "Apply the workspace target-rewrite hook before dispatch. On a workspaced child
  instance for `(:database target)`, the hook rewrites `:db`, `:schema` and `:name` to the
  workspace copy, and the canonical target is stashed as `:workspace-canonical-target`.
  Nothing is recorded here: the run records the TableRemapping only once its write has
  returned (see [[transforms-base.u/record-workspace-target-remapping!]]).
  Off-workspace and OSS: no-op pass-through.

  Lives at the dispatch wrapper so every transform type (`:query`, `:python`, and
  any future kind registered via `transforms.i/execute!`) inherits the gate. The
  hook must run before per-type execution begins, since callees consume
  `(:target transform)` to decide where to write.

  When `target-db-id` returns nil (no per-type impl, or transform shape doesn't
  identify a target DB), the rewrite is skipped — workspace rewriting requires a
  known DB id to look up `db-workspace-namespace`.

  Also hydrates the declared indexes and their request ids onto the target so the base reads them off
  `(:indexes target)` and `(:index-request-ids target)` at every table-creation seam, and stashes
  `:full-incremental-run?` so that (DB-backed) decision is made once and stays stable for the whole run. A replacement
  table gets no indexes."
  [transform :- ::transforms-base.schema/transform]
  (let [requests (when-not (:remapped-target? transform)
                   (table-index/select-applicable-for-transform (:id transform)))]
    (-> (transforms-base.u/resolve-workspace-target transform)
        (assoc-in [:target :indexes] (mapv :structured requests))
        (assoc-in [:target :index-request-ids] (into [] (keep :id) requests))
        (assoc :full-incremental-run? (transforms-base.u/full-incremental-run? transform)))))

(mu/defn- resolve-replacement! :- ::transforms-base.schema/transform
  "`transform` with the replacement of its target table as its `:target`, marked with `:remapped-target?`, in a remote
  sync worktree other than the default one. Records the replacement when the worktree has none for that table. There
  an incremental transform loses its incremental settings, so each run writes every row and neither reads nor changes
  the checkpoint."
  [{:keys [target] :as transform} :- ::transforms.schema/transform]
  (if-not (mdb/non-default-worktree?)
    transform
    (let [replacement (or (some-> (transforms-base.i/target-db-id transform)
                                  (remote-sync/ensure-replacement! target))
                          (throw (ex-info (tru "Transforms can''t run in this worktree.") {:status-code 400})))]
      (-> transform
          (update :target #(-> (merge % (select-keys replacement [:schema :name]) {:type "table"})
                               (dissoc :target-incremental-strategy)))
          (update :source dissoc :source-incremental-strategy)
          (assoc :remapped-target? true)))))

(mu/defn- check-worktree :- :nil
  "Throws when `transform` belongs to a remote sync worktree other than the one this thread works in: the thread's
  worktree, not the transform's, decides which tables a run reads and writes. A thread that works in every worktree can
  run only the transforms of the default one."
  [{:keys [id]} :- ::transforms.schema/transform]
  (when (transforms.db/transform-in-other-worktree? id (or (mdb/worktree-id) mdb/default-worktree-id))
    (throw (ex-info "A transform can only run in its own worktree." {:transform-id id}))))

(mu/defn execute! :- :nil
  "Run `transform` and sync its target table. In a remote sync worktree other than the default one, the run writes
  every row to the replacement of the target table, also when the transform is incremental, and syncs nothing; it
  throws a 400 when the settings of the target database don't allow a replacement.

  Executes synchronously, but the start is observable: once the run row is booked in the database,
  `:on-start` is called with the transform run id and `:start-promise` (if any) is delivered
  `[:started run-id]`. A throw before that point delivers the throwable to the promise instead, so
  callers awaiting the start never hang."
  ([transform :- ::transforms.schema/transform]
   (execute! transform nil))
  ([transform :- ::transforms.schema/transform
    {:keys [start-promise on-start] :as opts} :- [:maybe ::transforms.schema/execute-options]]
   (let [opts (merge opts
                     {:on-start (fn [run-id]
                                  (when start-promise
                                    (deliver start-promise [:started run-id]))
                                  (when on-start
                                    (on-start run-id)))})]
     (try
       (check-worktree transform)
       (transforms.i/execute! (try (resolve-target (resolve-replacement! transform))
                                   (catch Throwable t
                                     ;; the executors log their own failures at ERROR; this failure happens before
                                     ;; any executor runs
                                     (log/errorf "Could not start transform %s: %s"
                                                 (pr-str (:id transform)) (ex-message t))
                                     (throw t)))
                              opts)
       (catch Throwable t
         ;; so a caller awaiting the start isn't left hanging on a pre-start failure;
         ;; a no-op when the run had already started and the promise was delivered
         (when start-promise (deliver start-promise t))
         (throw t)))
     nil)))

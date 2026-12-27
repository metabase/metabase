(ns metabase.transforms.execute
  (:require
   [metabase.app-db.core :as mdb]
   [metabase.indexes.models.table-index :as table-index]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.table-remapping.core :as table-remapping]
   [metabase.transforms-base.interface :as transforms-base.i]
   [metabase.transforms-base.schema :as transforms-base.schema]
   [metabase.transforms-base.util :as transforms-base.u]
   [metabase.transforms.interface :as transforms.i]
   [metabase.transforms.schema :as transforms.schema]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]))

(set! *warn-on-reflection* true)

(mu/defn- create-worktree-replacement! :- [:map {:closed true} [:schema [:maybe :string]] [:name :string]]
  "Create a remapping of the target of `transform`, which has none, in the current worktree, and clear the stored
  checkpoint, because it describes another table. Returns the replacement table. Throws a 400 when the settings of the
  Database allow no remapping."
  [{{:keys [schema], table-name :name} :target, :keys [id], :as transform} :- ::transforms.schema/transform]
  (let [replacement (or (remote-sync/create-transform-remapping! (transforms-base.i/target-db-id transform)
                                                                 schema table-name)
                        (throw (ex-info
                                (tru "A transform can only run in a worktree when its target table has a remapping.")
                                {:status-code 400})))]
    (when (:last_checkpoint_value transform)
      (transforms-base.u/save-watermark! id nil))
    replacement))

(mu/defn- resolve-remapped-target! :- ::transforms-base.schema/transform
  "`transform` with the replacement of its target table, if it has one, as its `:target`.

  In the default worktree a target without a remapping stays as it is. The stored checkpoint describes that target, so
  a run that writes to the replacement neither uses nor changes it, and rebuilds the replacement in full.

  In any other worktree the target always becomes a replacement, see [[create-worktree-replacement!]]. The checkpoint
  describes the replacement there."
  [{{:keys [schema], table-name :name} :target, :as transform} :- ::transforms.schema/transform]
  (let [database-id (transforms-base.i/target-db-id transform)
        existing    (when database-id
                      (get (table-remapping/replacements [database-id]) [database-id schema table-name]))
        worktree?   (mdb/non-default-worktree?)
        replacement (or existing
                        (when worktree?
                          (create-worktree-replacement! transform)))]
    (cond-> transform
      replacement                                      (-> (update :target merge replacement)
                                                           (assoc :remapped-target? true))
      (and replacement (not worktree?))                (assoc :ignore-checkpoint? true)
      (and replacement (not (and worktree? existing))) (assoc :last_checkpoint_value nil))))

(mu/defn- resolve-target! :- ::transforms-base.schema/transform
  "Apply [[resolve-remapped-target!]], then the workspace target-rewrite hook, before dispatch. On a workspaced child
  instance for `(:database target)`, the hook rewrites `:db`, `:schema` and `:name` to the
  workspace copy, and the canonical target is stashed as `:workspace-canonical-target`.
  The WorkspaceTableRemapping is not recorded here: the run records it only once its write has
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
  `:full-incremental-run?` so that (DB-backed) decision is made once and stays stable for the whole run."
  [transform :- ::transforms.schema/transform]
  (let [requests (table-index/select-applicable-for-transform (:id transform))
        resolved (transforms-base.u/resolve-workspace-target (resolve-remapped-target! transform))]
    (-> resolved
        (assoc-in [:target :indexes] (mapv #(transforms-base.u/physical-index resolved (:structured %)) requests))
        (assoc-in [:target :index-request-ids] (into [] (keep :id) requests))
        (assoc :full-incremental-run? (transforms-base.u/full-incremental-run? resolved)))))

(mu/defn execute! :- :nil
  "Run `transform` and sync its target table.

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
       ;; the executors log their own failures at ERROR; this one happens before any executor runs
       (transforms.i/execute! (try (resolve-target! transform)
                                   (catch Throwable t
                                     (log/errorf "Could not resolve the target of transform %s: %s"
                                                 (pr-str (:id transform)) (ex-message t))
                                     (throw t)))
                              opts)
       (catch Throwable t
         ;; so a caller awaiting the start isn't left hanging on a pre-start failure;
         ;; a no-op when the run had already started and the promise was delivered
         (when start-promise (deliver start-promise t))
         (throw t)))
     nil)))

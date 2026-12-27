(ns metabase.transforms.execute
  (:require
   [metabase.indexes.models.table-index :as table-index]
   [metabase.transform-table-remapping.core :as transform-table-remapping]
   [metabase.transforms-base.interface :as transforms-base.i]
   [metabase.transforms-base.schema :as transforms-base.schema]
   [metabase.transforms-base.util :as transforms-base.u]
   [metabase.transforms.interface :as transforms.i]
   [metabase.transforms.schema :as transforms.schema]
   [metabase.transforms.util :as transforms.u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]))

(set! *warn-on-reflection* true)

(mu/defn- resolve-remapped-target! :- ::transforms-base.schema/transform
  "`transform` with the replacement of its target table as its `:target`, when the current worktree uses table
  remapping. Creates the remapping when there is none. Throws a 400 when it can't be created, and whenever the settings
  of the target Database don't allow replacements. Marks the transform with `:remapped-target?`, and clears its
  checkpoint, which describes the original table, so that an incremental run rebuilds the replacement in full."
  [{{:keys [schema], table-name :name} :target, :as transform} :- ::transforms.schema/transform]
  (if-not (transform-table-remapping/enabled?)
    transform
    (let [replacement (or (transform-table-remapping/transform-target-replacement!
                           (transforms-base.i/target-db-id transform) schema table-name)
                          (throw (ex-info
                                  (tru "This transform can''t run, because table remapping isn''t set up for the target database. The database must support schemas. An admin can turn on table remapping and choose a schema for replacement tables in the settings of the database.")
                                  {:status-code 400})))]
      (-> transform
          (update :target merge replacement)
          (assoc :remapped-target? true, :last_checkpoint_value nil)))))

(mu/defn- resolve-target! :- ::transforms-base.schema/transform
  "Apply [[resolve-remapped-target!]], then the workspace target-rewrite hook, before dispatch. On a workspaced child
  instance for `(:database target)`, the hook rewrites `:db`, `:schema` and `:name` to the
  workspace copy, and the canonical target is stashed as `:workspace-canonical-target`.
  The WorkspaceTableRemapping is not recorded here: the run records it only once its write has
  returned (see [[transforms-base.u/record-workspace-target-remapping!]]).
  Off-workspace and in OSS, the hook changes nothing.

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
       ;; the executors log their own failures at ERROR; these happen before any executor runs
       (transforms.i/execute! (try
                                ;; Before the run row is booked, so that a manual refusal surfaces as a 403 on the
                                ;; request that asked for the run rather than as a failed run. Before the target is
                                ;; resolved, because that creates a remapping, which sends queries to a table that
                                ;; only a run creates.
                                (transforms.u/check-run-permissions! transform opts)
                                (resolve-target! transform)
                                (catch Throwable t
                                  (log/errorf "Could not start transform %s: %s" (pr-str (:id transform)) (ex-message t))
                                  (throw t)))
                              opts)
       (catch Throwable t
         ;; so a caller awaiting the start isn't left hanging on a pre-start failure;
         ;; a no-op when the run had already started and the promise was delivered
         (when start-promise (deliver start-promise t))
         (throw t)))
     nil)))

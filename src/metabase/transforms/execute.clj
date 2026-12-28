(ns metabase.transforms.execute
  (:require
   [metabase.app-db.core :as mdb]
   [metabase.driver.util :as driver.u]
   [metabase.indexes.models.table-index :as table-index]
   [metabase.lib-be.core :as lib-be]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.transforms-base.interface :as transforms-base.i]
   [metabase.transforms-base.schema :as transforms-base.schema]
   [metabase.transforms-base.util :as transforms-base.u]
   [metabase.transforms.db :as transforms.db]
   [metabase.transforms.interface :as transforms.i]
   [metabase.transforms.schema :as transforms.schema]
   [metabase.transforms.util :as transforms.u]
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
  `:full-incremental-run?` so that (DB-backed) decision is made once and stays stable for the whole run."
  [transform :- ::transforms-base.schema/transform]
  (let [requests (table-index/select-applicable-for-transform (:id transform))]
    (-> (transforms-base.u/resolve-workspace-target transform)
        (assoc-in [:target :indexes] (mapv #(transforms-base.u/physical-index transform (:structured %)) requests))
        (assoc-in [:target :index-request-ids] (into [] (keep :id) requests))
        (assoc :full-incremental-run? (transforms-base.u/full-incremental-run? transform)))))

(mu/defn- resolve-replacement! :- ::transforms-base.schema/transform
  "`transform` with the replacement of its target table as its `:target`, marked with `:remapped-target?`, in a remote
  sync worktree other than the default one. Creates the replacement when there is none. That changes the ids in the
  content of the worktree, so this reads the transform again."
  [transform :- ::transforms.schema/transform]
  (if-not (mdb/non-default-worktree?)
    transform
    (let [{:keys [schema], table-name :name} (or (some-> (transforms-base.u/ensure-target-table! transform)
                                                         remote-sync/ensure-replacement!)
                                                 (throw (ex-info (tru "Transforms can''t run in this worktree.")
                                                                 {:status-code 400})))]
      (-> (transforms.db/transform (:id transform))
          (update :target assoc :schema schema :name table-name)
          (assoc :remapped-target? true)))))

(mu/defn- prepare-run! :- ::transforms-base.schema/transform
  "Check that the run may start, and return `transform` with its target resolved and a Table for that target.
  Comes before the run row is booked, so that a manual refusal surfaces as a 403 on the request that asked for the run
  rather than as a failed run, and a run that is refused for permissions or for database routing creates no Table."
  [transform :- ::transforms.schema/transform
   opts      :- [:maybe ::transforms.schema/execute-options]]
  ;; In a worktree, an earlier transform of the same run with dependents can have replaced ids in the stored query since
  ;; the caller read `transform`.
  (let [transform (or (when (mdb/non-default-worktree?)
                        (transforms.db/transform (:id transform)))
                      transform)]
    (transforms.u/check-run-permissions! transform opts)
    ;; Before the Table, so that a run that is refused for database routing creates none.
    (when-let [db-id (transforms-base.i/target-db-id transform)]
      (transforms-base.u/throw-if-db-routing-enabled! transform (driver.u/lib-database db-id)))
    (doto (resolve-target (resolve-replacement! transform))
      transforms-base.u/ensure-target-table!)))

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
       ;; A run changes metadata: it syncs its target, and in a worktree it can replace ids. The cache of the caller, such
       ;; as an API request, would keep the metadata from before.
       (lib-be/with-existing-metadata-provider-cache nil
         (transforms.i/execute! (try (prepare-run! transform opts)
                                     (catch Throwable t
                                       (log/errorf "Could not start transform %s: %s"
                                                   (pr-str (:id transform)) (ex-message t))
                                       (throw t)))
                                opts))
       (catch Throwable t
         ;; so a caller awaiting the start isn't left hanging on a pre-start failure;
         ;; a no-op when the run had already started and the promise was delivered
         (when start-promise (deliver start-promise t))
         (throw t)))
     nil)))

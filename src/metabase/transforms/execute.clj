(ns metabase.transforms.execute
  (:require
   [metabase.indexes.models.table-index :as table-index]
   [metabase.transforms-base.schema :as transforms-base.schema]
   [metabase.transforms-base.util :as transforms-base.u]
   [metabase.transforms.interface :as transforms.i]
   [metabase.transforms.schema :as transforms.schema]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]))

(set! *warn-on-reflection* true)

(mu/defn- resolve-target :- ::transforms-base.schema/transform
  "`transform` with what its run writes to resolved, before dispatch: see [[transforms-base.u/resolve-output]].

  Lives at the dispatch wrapper so every transform type (`:query`, `:python`, and any future kind registered via
  `transforms.i/execute!`) gets it. It must come before per-type execution begins, since callees consume
  `(:target transform)` to decide where to write.

  Throws a 400 first in a remote sync worktree that has no workspace for the target's Database, so that no run is
  booked and no statement reaches the warehouse.

  Also hydrates the declared indexes and their request ids onto the target so the base reads them off
  `(:indexes target)` and `(:index-request-ids target)` at every table-creation seam, and stashes
  `:full-incremental-run?` so that (DB-backed) decision is made once and stays stable for the whole run."
  [transform :- ::transforms.schema/transform]
  (transforms-base.u/check-target-writable! transform)
  (let [requests (table-index/select-applicable-for-transform (:id transform))]
    (-> (transforms-base.u/resolve-output transform)
        (assoc-in [:target :indexes] (mapv :structured requests))
        (assoc-in [:target :index-request-ids] (into [] (keep :id) requests))
        (assoc :full-incremental-run? (transforms-base.u/full-incremental-run? transform)))))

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
       (transforms.i/execute! (try (resolve-target transform)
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

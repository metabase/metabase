(ns metabase.transforms.execute
  (:require
   [metabase.app-db.core :as mdb]
   [metabase.indexes.models.table-index :as table-index]
   [metabase.transforms-base.interface :as transforms-base.i]
   [metabase.transforms-base.schema :as transforms-base.schema]
   [metabase.transforms-base.util :as transforms-base.u]
   [metabase.transforms.interface :as transforms.i]
   [metabase.transforms.schema :as transforms.schema]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]))

(set! *warn-on-reflection* true)

(mu/defn- resolve-target :- ::transforms-base.schema/transform
  "`transform` with its target redirected to a copy in a remote sync worktree, with its declared indexes and their
  request ids on its target, so the base reads them off `(:indexes target)` and `(:index-request-ids target)` at every
  table-creation seam, and with `:full-incremental-run?`, so that (DB-backed) decision is made once and stays stable
  for the whole run."
  [transform :- ::transforms.schema/transform]
  (when (and (transforms-base.u/python-transform? transform) (mdb/non-default-worktree?))
    (throw (ex-info (tru "Python transforms can only run in the default worktree.") {:status-code 400})))
  (let [requests  (table-index/select-applicable-for-transform (:id transform))
        target    (-> (transforms-base.u/redirect-target (transforms-base.i/target-db-id transform) (:target transform))
                      (assoc :indexes           (mapv :structured requests)
                             :index-request-ids (into [] (keep :id) requests)))
        transform (assoc transform :target target)]
    ;; whether the run is full depends on the redirected target
    (assoc transform :full-incremental-run? (transforms-base.u/full-incremental-run? transform))))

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

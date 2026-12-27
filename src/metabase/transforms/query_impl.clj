(ns metabase.transforms.query-impl
  (:require
   [clojure.core.async :as a]
   [metabase.driver :as driver]
   [metabase.driver.connection :as driver.conn]
   [metabase.driver.util :as driver.u]
   [metabase.tracing.core :as tracing]
   [metabase.transforms-base.interface :as transforms-base.i]
   [metabase.transforms-base.schema :as transforms-base.schema]
   [metabase.transforms-base.util :as transforms-base.u]
   [metabase.transforms.instrumentation :as transforms.instrumentation]
   [metabase.transforms.interface :as transforms.i]
   [metabase.transforms.schema :as transforms.schema]
   [metabase.transforms.util :as transforms.u]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]))

(set! *warn-on-reflection* true)

(mu/defn- run-mbql-transform! :- :nil
  ([transform :- ::transforms-base.schema/transform]
   (run-mbql-transform! transform nil))
  ([{:keys [id source target] :as transform} :- ::transforms-base.schema/transform
    {:keys [run-method on-start parent-run] :as opts} :- [:maybe ::transforms.schema/execute-options]]
   ;; `:target` is already workspace-rewritten — `resolve-target!` runs in
   ;; `metabase.transforms.execute/execute!` before dispatch.
   (try
     (let [db          (driver.u/lib-database (get-in source [:query :database]))
           driver      (:engine db)
           _           (transforms-base.u/throw-if-db-routing-enabled! transform db)
           {run-id :id} (transforms.u/try-start-unless-already-running id run-method
                                                                       (transforms.u/run-user-id transform opts)
                                                                       :parent-run parent-run)]
       (when on-start (on-start run-id))
       (driver.conn/with-transform-write-connection
         (log/info "Executing transform" id "with target" (pr-str target)
                   "using" (driver.conn/connection-telemetry-info))
         (let [target-type (keyword (:type target))]
           (tracing/with-span :tasks "task.transform.query"
             {:transform/id                   id
              :transform/target-type          (name target-type)
              :transform/incremental          (transforms-base.u/incremental-target? transform)
              :transform/full-incremental-run (transforms-base.u/full-incremental-run? transform)
              :db/id                          (:id db)
              :db/engine                      (name driver)}
             (let [conn-spec         (driver/connection-spec driver db)
                   transform-details {:db-id (:id db) :conn-spec conn-spec :output-schema (:schema target)}
                   _exec-result
                   (transforms.instrumentation/with-stage-timing [run-id [:computation :mbql-query]]
                     (transforms.u/run-cancelable-transform!
                      run-id transform driver transform-details
                      (fn [cancel-chan source-range-params]
                        (let [result (transforms-base.i/execute-base!
                                      transform
                                      {:cancelled?           #(boolean (a/poll! cancel-chan))
                                       :run-id               run-id
                                       :source-range-params  source-range-params
                                       :with-stage-timing-fn (fn [rid stage thunk]
                                                               (transforms.instrumentation/with-stage-timing [rid stage]
                                                                 (thunk)))})]
                          ;; Bridge result-map to exception-based flow for run-cancelable-transform!
                          (when-not (= :succeeded (:status result))
                            (throw (or (:error result) (ex-info "Transform failed" {:status (:status result)}))))
                          result))))]
               ;; Post-processing: sync, transform_id, events
               (transforms-base.u/complete-execution! transform {})))))
       nil)
     (catch Throwable t
       (if (= :already-running (:error (ex-data t)))
         (log/warnf "Transform %d is already running" id)
         (log/errorf "Error executing transform %d: %s" id (ex-message t)))
       (throw t)))))

(defmethod transforms.i/execute! :query [transform opts]
  (run-mbql-transform! transform opts))

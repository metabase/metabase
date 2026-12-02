(ns metabase-enterprise.dependencies.task.serialization
  "Implements a task that keeps the SerializedEntities of the rows remote sync syncs current, see
  [[metabase-enterprise.dependencies.serialization]]."
  (:require
   [metabase-enterprise.dependencies.serialization :as deps.serialization]
   [metabase-enterprise.dependencies.settings :as deps.settings]
   [metabase-enterprise.dependencies.task.util :as task.util]
   [metabase.premium-features.core :as premium-features]
   [metabase.task.core :as task]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms])
  (:import (org.quartz JobExecutionContext)))

(set! *warn-on-reflection* true)

(declare ^:private job)

(mu/defn- run-batch! :- [:maybe ms/PositiveInt]
  "Export a batch of stale rows, returning when to run again: a second from now when it took any, or nil."
  []
  (when (premium-features/has-feature? :remote-sync)
    (let [taken (deps.serialization/export-serialized-entities! (deps.settings/dependency-serialization-batch-size))]
      (when (pos? taken)
        (log/debug "Processed" taken "entities for serialization")
        1))))

(task/defjob SerializeEntities
  "Export the rows remote sync syncs whose SerializedEntity is missing or not current, and delete those of other rows."
  {:saved-class    "metabase_enterprise.dependencies.task.serialization.SerializeEntities"
   :concurrent?    false
   :worktree-scope :each}
  [ctx]
  (log/debug "Executing SerializeEntities job...")
  (task.util/run-and-reschedule! (.getScheduler ^JobExecutionContext ctx) job))

(def ^:private job
  {:job-type         SerializeEntities
   :job-key          "metabase.dependencies.task.serialization.job"
   :trigger-key      "metabase.dependencies.task.serialization.trigger"
   :job-name         "Serialize Entities"
   :batch-size       deps.settings/dependency-serialization-batch-size
   :delay-minutes    deps.settings/dependency-serialization-delay-minutes
   :variance-minutes deps.settings/dependency-serialization-variance-minutes
   :run-batch!       #'run-batch!})

(mu/defn run-batch-in-place! :- ::task.util/batch-outcome
  "Run a batch of the SerializeEntities job now rather than on its schedule."
  []
  (task.util/run-batch-in-place! job))

(mu/defn trigger-serialization-job! :- :nil
  "Trigger the SerializeEntities job, unless a MB_DEPENDENCY_SERIALIZATION_BATCH_SIZE that isn't positive disables it."
  []
  (task.util/trigger-run! job)
  nil)

(defmethod task/init! ::SerializeEntities [_]
  (task.util/init-job! job))

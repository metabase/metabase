(ns metabase-enterprise.sandbox.task.sweep-sandbox-questions
  (:require
   [clojurewerkz.quartzite.jobs :as jobs]
   [clojurewerkz.quartzite.schedule.cron :as cron]
   [clojurewerkz.quartzite.triggers :as triggers]
   [metabase-enterprise.sandbox.models.sandbox :as sandbox]
   [metabase.task.core :as task]))

(set! *warn-on-reflection* true)

(task/defjob SweepSandboxQuestions
  "Delete the sandbox questions that no sandbox uses and that are more than a day old."
  {:saved-class    "metabase_enterprise.sandbox.task.sweep_sandbox_questions.SweepSandboxQuestions"
   :concurrent?    false
   :worktree-scope :main}
  [_ctx]
  (sandbox/delete-unused-sandbox-questions!))

(def ^:private job
  (jobs/build
   (jobs/with-description "Delete the sandbox questions that no sandbox uses")
   (jobs/of-type SweepSandboxQuestions)
   (jobs/with-identity (jobs/key "metabase-enterprise.sandbox.sweep-sandbox-questions.job"))
   (jobs/store-durably)))

(def ^:private trigger
  (triggers/build
   (triggers/with-identity (triggers/key "metabase-enterprise.sandbox.sweep-sandbox-questions.trigger"))
   (triggers/start-now)
   (triggers/with-schedule
    ;; once an hour, at 30 minutes past
    (cron/cron-schedule "0 30 * * * ? *"))))

(defmethod task/init! ::SweepSandboxQuestions [_]
  (task/schedule-task! job trigger))

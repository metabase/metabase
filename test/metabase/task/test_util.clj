(ns metabase.task.test-util
  "Helpers for tests that run the body of a Quartz job."
  (:import
   (org.quartz Job JobDataMap JobExecutionContext)))

(set! *warn-on-reflection* true)

(defn job-context
  "A job execution context whose merged job data is `job-data`, a map with string keys."
  ^JobExecutionContext [job-data]
  (reify JobExecutionContext
    (getMergedJobDataMap [_] (JobDataMap. ^java.util.Map job-data))
    (getTrigger [_] nil)))

(defn execute-job!
  "Runs the body of `job`, a Quartz job, as a trigger with `job-data`, a map with string keys, would fire it."
  ([job]
   (execute-job! job {}))
  ([^Job job job-data]
   (.execute job (job-context job-data))))

(defn worktree-job-data
  "The job data of a trigger scheduled in the remote sync worktree with `worktree-id`."
  [worktree-id]
  {"worktree-id" worktree-id})

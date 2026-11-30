(ns metabase.task.test-util
  "Helpers for tests that run the body of a Quartz job."
  (:import
   (org.quartz Job JobBuilder JobDataMap JobExecutionContext)))

(set! *warn-on-reflection* true)

(defn job-context
  "A context for executing `job`, a Quartz job, whose merged job data is `job-data`, a map with string keys, and that
  has no trigger or scheduler."
  ^JobExecutionContext [^Job job job-data]
  (let [job-detail (.build (.withIdentity (JobBuilder/newJob (class job)) (.getName (class job))))]
    (reify JobExecutionContext
      (getJobDetail [_] job-detail)
      (getMergedJobDataMap [_] (JobDataMap. ^java.util.Map job-data))
      (getTrigger [_] nil)
      (getScheduler [_] nil))))

(defn execute-job!
  "Runs the body of `job`, a Quartz job, as a trigger with `job-data`, a map with string keys, would fire it."
  ([job]
   (execute-job! job {}))
  ([^Job job job-data]
   (.execute job (job-context job job-data))))

(defn worktree-job-data
  "The job data of a trigger scheduled in the remote sync worktree with `worktree-id`."
  [worktree-id]
  {"worktree-id" worktree-id})

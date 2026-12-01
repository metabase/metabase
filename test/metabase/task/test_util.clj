(ns metabase.task.test-util
  "Helpers for tests that run the body of a Quartz job."
  (:import
   (org.quartz Job JobBuilder JobDataMap JobExecutionContext)))

(set! *warn-on-reflection* true)

(defn- job-context
  "A context for executing `job`, a Quartz job, with no job data, trigger or scheduler."
  ^JobExecutionContext [^Job job]
  (let [job-detail (.build (.withIdentity (JobBuilder/newJob (class job)) (.getName (class job))))]
    (reify JobExecutionContext
      (getJobDetail [_] job-detail)
      (getMergedJobDataMap [_] (JobDataMap.))
      (getTrigger [_] nil)
      (getScheduler [_] nil))))

(defn execute-job!
  "Runs the body of `job`, a Quartz job, as a trigger with no job data would fire it."
  [^Job job]
  (.execute job (job-context job)))

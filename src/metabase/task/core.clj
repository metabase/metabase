(ns metabase.task.core
  (:require
   [metabase.task.impl]
   [potemkin :as p]))

(comment metabase.task.impl/keep-me)

(p/import-vars
 [metabase.task.impl
  add-job!
  add-job-listener!
  add-trigger!
  add-trigger-listener!
  defjob
  defjob-type
  delete-all-triggers-of-job!
  delete-task!
  delete-trigger!
  do-without-scheduler
  existing-triggers
  init!
  init-scheduler!
  job-exists?
  job-info
  metrics-job-name-key
  rerun-on-error
  run-in-each-worktree
  reschedule-trigger!
  schedule-once!
  schedule-task!
  scheduler
  scheduler-disabled?
  scheduler-info
  standby-scheduler!
  start-scheduler!
  stop-scheduler!
  trigger-now!])

(ns metabase.task-history.core
  (:require
   [metabase.task-history.db]
   [metabase.task-history.models.task-history]
   [metabase.task-history.models.task-run]
   [metabase.task-history.schema]
   [potemkin :as p]))

(comment metabase.task-history.db/keep-me
         metabase.task-history.models.task-history/keep-me
         metabase.task-history.models.task-run/keep-me)

(p/import-vars
 [metabase.task-history.db
  database-failed-task-histories
  database-task-histories
  task-history-logs
  task-history-with-logs]
 [metabase.task-history.models.task-history
  matching-rows
  max-captured-log-lines
  sync-summaries-for-databases
  unique-tasks
  with-task-history]
 [metabase.task-history.models.task-run
  current-run-id
  end-run-work!
  track-run-work!
  with-restored-run-id
  with-task-run]
 [metabase.task-history.schema
  entity-types
  run-types])

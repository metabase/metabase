(ns metabase.task.secure-delegate.std
  "Quartz `DriverDelegate` for H2/MySQL, with allow-listed reads and guarded startup deletion.
  Keep this in sync with [[metabase.task.secure-delegate.postgres]], which uses a different base class."
  (:gen-class :extends org.quartz.impl.jdbcjobstore.StdJDBCDelegate
              :name metabase.task.secure_delegate.SecureStdDelegate
              :exposes {classLoadHelper {:get getDelegateClassLoadHelper}}
              :exposes-methods {selectTriggerKeysForJob superSelectTriggerKeysForJob})
  (:require
   [metabase.task.secure-delegate.core :as secure-delegate]))

(set! *warn-on-reflection* true)

(defn -getObjectFromBlob
  "gen-class override — see [[metabase.task.secure-delegate.core/object-from-blob-std]]."
  [_this rs col-name]
  (secure-delegate/object-from-blob-std rs col-name))

(set! *warn-on-reflection* false)

(defn -selectTriggerKeysForJob
  "Check startup cleanup before Quartz deletes the job's triggers."
  [this conn job-key]
  (secure-delegate/check-delete-guard! this conn job-key (.getDelegateClassLoadHelper this))
  (.superSelectTriggerKeysForJob this conn job-key))

(set! *warn-on-reflection* true)

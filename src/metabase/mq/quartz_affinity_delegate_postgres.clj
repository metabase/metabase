(ns metabase.mq.quartz-affinity-delegate-postgres
  "Affinity `DriverDelegate` for Postgres: a `PostgreSQLDelegate` subclass (Metabase uses `PostgreSQLDelegate` on
  Postgres for BLOB handling) that overrides three methods.
  Its `selectTriggerToAcquire` re-issues the acquire query with this node's queue capability spliced into its
  `WHERE` clause, its `getObjectFromBlob` reads job data through the allow-list, and its
  `selectTriggerKeysForJob` checks the startup deletion guard; see
  [[metabase.mq.quartz-affinity]] for why.

  Keep in sync with [[metabase.mq.quartz-affinity-delegate-std]].
  The two differ in their base class and in the BLOB reader each calls, which matches how its base class reads."
  (:gen-class :extends org.quartz.impl.jdbcjobstore.PostgreSQLDelegate
              :name metabase.mq.QueueAffinityPostgresDelegate
              :exposes {classLoadHelper {:get getDelegateClassLoadHelper}}
              :exposes-methods {rtp                     superRtp
                                selectTriggerKeysForJob superSelectTriggerKeysForJob})
  (:require
   [metabase.mq.quartz-affinity :as quartz-affinity]
   [metabase.task.secure-delegate.core :as secure-delegate]))

(set! *warn-on-reflection* true)

(defn -getObjectFromBlob
  "gen-class override: read job data with [[metabase.task.secure-delegate.core/object-from-blob-postgres]]."
  [_this rs col-name]
  (secure-delegate/object-from-blob-postgres rs col-name))

;; `-selectTriggerToAcquire` makes one call that can only be reflective; see the comment inside it.
(set! *warn-on-reflection* false)

(defn -selectTriggerKeysForJob
  "Check startup cleanup before Quartz deletes the job's triggers."
  [this conn job-key]
  (secure-delegate/check-delete-guard! this conn job-key (.getDelegateClassLoadHelper this))
  (.superSelectTriggerKeysForJob this conn job-key))

(defn -selectTriggerToAcquire
  "gen-class override: acquire triggers with this node's queue-affinity predicate baked into the query
  (see [[metabase.mq.quartz-affinity/select-trigger-to-acquire]]), rather than Quartz's unfiltered scan."
  ;; `(.superRtp this ...)` is a reflective call: `superRtp` is the gen-class's own exposed super
  ;; method, so it only exists on the class this very namespace generates — `this` can't be type-hinted
  ;; with that class at its own compile time (it isn't defined yet). The reflection is therefore
  ;; unavoidable here and harmless (one call per trigger-acquire query), so warnings are off around this
  ;; one form.
  [this conn no-later no-earlier max-count]
  (quartz-affinity/select-trigger-to-acquire conn no-later no-earlier max-count
                                             (fn [sql] (.superRtp this sql))))

(set! *warn-on-reflection* true)

(ns metabase-enterprise.sandbox.upgrade
  "The startup backfill that gives each sandbox made before sandbox questions copies of the questions its card reads."
  (:require
   [metabase-enterprise.sandbox.db :as sandbox.db]
   [metabase-enterprise.sandbox.models.sandbox :as sandbox]
   [metabase-enterprise.sandbox.schema :as sandbox.schema]
   [metabase.app-db.cluster-lock :as cluster-lock]
   [metabase.app-db.core :as mdb]
   [metabase.collections.core :as collections]
   [metabase.queries.core :as queries]
   [metabase.queries.models.card :as queries.card]
   [metabase.query-processor.error-type :as qp.error-type]
   [metabase.request.core :as request]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- convert-sandbox!
  [{sandbox-id :id, card-id :card_id}]
  (t2/with-transaction [_conn]
    (let [{:keys [copies]} (queries/copy-questions! [card-id] nil)]
      (queries.card/update-cards! (mapv (fn [{:keys [id]}] {:id id, :sandbox_id sandbox-id}) copies)
                                  {:writer :cascade})
      (sandbox/update-sandboxes! [{:id sandbox-id, :card_id (:id (first copies))}]))))

(def ^:private reasons (set sandbox.schema/upgrade-failure-reasons))

(defn- failure
  [card-id ^Throwable e]
  (let [{:keys [reason type] :as data} (ex-data e)]
    (merge {:reason             (cond
                                  (reasons reason)                       reason
                                  (= type qp.error-type/bad-configuration) :column-types-mismatch
                                  :else                                  :unexpected-error)
            :message            (or (ex-message e) (.getName (class e)))
            :source_question_id card-id}
           (when (reasons reason)
             (u/remove-nils {:card_id    (:card-id data)
                             :card_ids   (:card-ids data)
                             :tag_name   (:tag-name data)
                             :snippet_id (:snippet-id data)})))))

(defn- fail-sandbox!
  [{sandbox-id :id, card-id :card_id} ^Throwable e]
  (log/warnf e "Sandbox %d could not copy its card %d into sandbox questions, and denies its group access to its table until an admin repairs it: %s"
             sandbox-id card-id (ex-message e))
  (try
    (sandbox/update-sandboxes! [{:id sandbox-id, :card_id nil, :upgrade_failure (failure card-id e)}])
    (catch Exception e
      (log/errorf e "Could not record the failed upgrade of sandbox %d" sandbox-id))))

(defn- convert-or-fail! [sandbox]
  (try
    (convert-sandbox! sandbox)
    (catch Exception e
      (fail-sandbox! sandbox e))
    (catch StackOverflowError e
      (fail-sandbox! sandbox e))))

(def ^:private lock-wait-seconds
  "The longest a node waits, in one try, for another node's conversion to finish. When the converting node dies, the
  app DB ends its session and frees the lock. The wait can end sooner with an error: on MySQL at the app DB's lock
  wait timeout (50 seconds by default), and on Postgres and MySQL when two nodes take the lock for the first time at
  once. A node whose wait ends logs the error and serves requests, and each sandbox that is still unconverted denies
  its group access to its table until a later start converts it."
  (* 6 60 60))

(defn convert-card-sandboxes!
  "Give each sandbox whose card is not a sandbox question copies of its card and of what the card reads, and point it
  at the copy of its card, leaving the card itself as it is. A sandbox whose copy fails is put in the failed state with
  the reason stored and logged, and the others go on. Each sandbox's conversion commits on its own, so a run that
  stops part-way keeps the sandboxes it finished, and the next run converts the rest. Never contacts a warehouse; a
  second run changes nothing."
  []
  (mdb/with-default-worktree-scope
    (cluster-lock/with-detached-cluster-lock {:lock            ::convert-card-sandboxes
                                              :timeout-seconds lock-wait-seconds
                                              :retry-config    {:max-retries 0}}
      (when-let [collection-id (collections/sandbox-questions-collection-id)]
        (request/as-admin
          (run! convert-or-fail! (sandbox.db/unconverted-card-sandboxes collection-id)))))))

(defn upgrade-failure
  "Why `sandbox` failed its upgrade, with the question it read before as `:source_question`, its `:id` and `:name`, or
  nil once that question is deleted; nil when the sandbox did not fail."
  [{failure :upgrade_failure}]
  (when failure
    (-> failure
        (dissoc :source_question_id)
        (assoc :source_question (some-> (sandbox.db/card-name (:source_question_id failure))
                                        (select-keys [:id :name]))))))

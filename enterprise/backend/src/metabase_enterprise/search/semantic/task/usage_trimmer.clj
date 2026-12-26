(ns metabase-enterprise.search.semantic.task.usage-trimmer
  (:require
   [clojurewerkz.quartzite.jobs :as jobs]
   [clojurewerkz.quartzite.schedule.cron :as cron]
   [clojurewerkz.quartzite.triggers :as triggers]
   [metabase-enterprise.search.semantic.models.token-tracking :as semantic.models.token-tracking]
   [metabase-enterprise.search.semantic.util :as semantic.u]
   [metabase.task.core :as task]
   [metabase.util.log :as log])
  (:import
   (java.sql Timestamp)))

(set! *warn-on-reflection* true)

(def ^:private trimmer-job-key (jobs/key "metabase.task.semantic-search.usage-trimmer.job"))
(def ^:private trimmer-trigger-key (triggers/key "metabase.task.semantic-search.usage-trimmer.trigger"))

(def ^:private storage-months 2)

(defn- trim-old-token-data!
  []
  (when (semantic.u/semantic-search-available?)
    (log/info "Attempting to delete old semantic search usage data.")
    (let [t (Timestamp/valueOf (.minusMonths (java.time.LocalDateTime/now) storage-months))]
      (semantic.models.token-tracking/delete-token-tracking-for-cleanup! t))
    (log/info "Semantic search old data cleanup successful.")))

(task/defjob SemanticSearchUsageTrimmer
  "Clean up inactive semantic search index tables"
  {:saved-class "metabase_enterprise.semantic_search.task.usage_trimmer.SemanticSearchUsageTrimmer"
   :concurrent? false
   :worktree-scope :main}
  [_ctx]
  (trim-old-token-data!))

(defmethod task/init! ::SemanticSearchUsageTrimmer
  [_]
  (when (semantic.u/semantic-search-configured?)
    (let [job (jobs/build
               (jobs/of-type SemanticSearchUsageTrimmer)
               (jobs/with-identity trimmer-job-key))
          trigger (triggers/build
                   (triggers/with-identity trimmer-trigger-key)
                   (triggers/start-now)
                   (triggers/with-schedule
                    ;; daily at 22:59:42
                    (cron/cron-schedule "42 59 22 * * ?")))]
      (task/schedule-task! job trigger))))

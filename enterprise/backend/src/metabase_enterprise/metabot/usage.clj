(ns metabase-enterprise.metabot.usage
  "Enterprise implementation of metabot usage logging and limit checking."
  (:require
   [clojure.core.memoize :as memoize]
   [metabase-enterprise.metabot.db :as metabot.db]
   [metabase-enterprise.metabot.models.metabot-group-limit :as group-limit]
   [metabase-enterprise.metabot.models.metabot-instance-limit :as instance-limit]
   [metabase-enterprise.metabot.settings :as metabot.settings]
   [metabase.api.common :as api]
   [metabase.metabot.agent.profiles :as profiles]
   [metabase.metabot.core :as metabot]
   [metabase.metabot.models.ai-usage-log :as ai-usage-log]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.util.log :as log])
  (:import
   (java.time DayOfWeek LocalDate YearMonth ZoneOffset)
   (java.time.temporal TemporalAdjusters)))

(set! *warn-on-reflection* true)

;; Keep these in sync with the CASE branches in the LATEST version of:
;;   resources/migrations/instance_analytics_views/ai_usage_log/v7/{h2,mysql,postgres}-ai_usage_log.sql
;;   resources/migrations/instance_analytics_views/metabot_conversations/v9/{h2,mysql,postgres}-metabot_conversations.sql
;; When adding a value here, or registering a new Metabot profile (see `known-profile-ids`), create a new view version
;; (vN+1) with the extra CASE branches plus a migration that reinstalls the views, so users see a nicer name in ai
;; analytics. Parity is enforced by
;; `metabase-enterprise.metabot.usage-test/known-sources-and-profiles-have-view-case-branches-test`.
(def ^:private known-sources
  #{"metabot_agent"
    "contextual_interestingness"
    "conversation_title"
    "custom_expression_generate"
    "document_generate_content"
    "example_question_generation_batch"
    "exploration"
    "slack"
    "slackbot"
    "oss-sql-gen"
    "sql-gen"
    "unknown"
    "user-intent-classification"})

(def ^:private message-sources
  "The sources whose agent loops count as messages under a message limit: a chat turn, a Slack turn, a document
  generation and a custom expression generation, each a prompt the user sent. Every other source runs through the
  limit check but never adds to the count."
  #{"metabot_agent" "slackbot" "document_generate_content" "custom_expression_generate"})

(def ^:private retired-profile-ids
  "Profile ids that `ai_usage_log` rows hold, but that no registered profile has any more."
  #{"transforms_codegen"})

(def ^:private unlogged-profile-ids
  "Registered profiles whose ids `ai_usage_log` does not hold: `internal-sql` exists only for evals, and
  `nlq-fallback` serves `:nlq` requests under the id `nlq`."
  #{"internal-sql" "nlq-fallback"})

(defn- known-profile-ids
  "The profile ids that `ai_usage_log` can hold: each registered profile, Enterprise profiles included, and the
  retired ones. It reads the registry at call time, because Enterprise modules register their profiles at init."
  []
  (into retired-profile-ids
        (comp (map name) (remove unlogged-profile-ids))
        (profiles/registered-profile-ids)))

(defenterprise valid-usage-profile-id
  "Return `profile-id` when it can be persisted to `ai_usage_log`, otherwise nil."
  :feature :none
  [profile-id]
  (when (contains? (known-profile-ids) (some-> profile-id name))
    profile-id))

(defenterprise log-ai-usage!
  "Record an LLM API call in the ai_usage_log table. Returns the id of the AiUsageLog, or nil when none was recorded:
  the `user-intent-classification` source is not logged, and a failed insert is only logged."
  :feature :none
  [{:keys [source model provider model-name prompt-tokens completion-tokens cache-creation-tokens
           cache-read-tokens user-id tenant-id conversation-id profile-id request-id ai-proxied]}]
  ;; A registered one-call feature is checked before its call, and analytics show it under its raw source.
  (when-not (or (contains? known-sources source)
                (contains? (metabot/ai-feature-sources) source))
    (throw (ex-info (str "Unknown ai_usage_log source " (pr-str source))
                    {:source source})))
  (when-let [pid (some-> profile-id name)]
    (when-not (contains? (known-profile-ids) pid)
      (throw (ex-info (str "Unknown ai_usage_log profile-id " (pr-str pid))
                      {:profile-id pid}))))
  (when-not (= "user-intent-classification" source)
    (try
      (let [cache-creation (or cache-creation-tokens 0)
            cache-read     (or cache-read-tokens 0)
            total-tokens   (+ prompt-tokens completion-tokens)]
        (-> (ai-usage-log/create-ai-usage-logs!
             [{:source                 source
               :model                  model
               :provider               provider
               :model_name             model-name
               :prompt_tokens          prompt-tokens
               :completion_tokens      completion-tokens
               :total_tokens           total-tokens
               :cache_creation_tokens  cache-creation
               :cache_read_tokens      cache-read
               :user_id                (or user-id api/*current-user-id*)
               :tenant_id              (or tenant-id (some-> api/*current-user* deref :tenant_id))
               :conversation_id        conversation-id
               :profile_id             (some-> profile-id name)
               :request_id             request-id
               :ai_proxied             ai-proxied}])
            first
            :id))
      (catch Exception e
        (log/warnf "Failed to log LLM usage to ai_usage_log: %s" (ex-message e))))))

(defn- period-start
  "Return the start of the current billing period as an Instant, based on the reset rate setting."
  []
  (let [rate  (metabot.settings/metabot-limit-reset-rate)
        today (LocalDate/now ZoneOffset/UTC)]
    (.toInstant
     (.atStartOfDay
      (case rate
        :daily   today
        :weekly  (.with today (TemporalAdjusters/previousOrSame DayOfWeek/MONDAY))
        :monthly (.atDay (YearMonth/from today) 1)))
     ZoneOffset/UTC)))

(defn- usage-query
  "Query ai_usage_log for current-period usage, narrowed by the optional `user-id` and `tenant-id`.
  Returns a token sum or a message count depending on `metabot-limit-unit`. A token sum leaves out the tokens read
  from the provider prompt cache, see [[metabot.db/usage-token-sum]]. A message count leaves out the agent
  loop that asks, `request-id`, see [[metabot.db/usage-message-count]]."
  [& {:keys [user-id tenant-id request-id]}]
  (let [limit-type (metabot.settings/metabot-limit-unit)
        start      (period-start)]
    (case limit-type
      :tokens
      (quot (or (:sum (metabot.db/usage-token-sum start user-id tenant-id))
                0)
            1000000)

      :messages
      (:cnt (metabot.db/usage-message-count start (into message-sources (metabot/ai-feature-message-sources))
                                            request-id user-id tenant-id)))))

(defn- check-instance-limit
  "Check the instance-wide limit. Returns an error message string if exceeded, nil otherwise."
  [request-id]
  (when-let [max-usage (:max_usage (instance-limit/instance-limit nil))]
    (let [usage (usage-query :request-id request-id)]
      (when (>= usage max-usage)
        (metabot.settings/metabot-quota-reached-message)))))

(defn- check-tenant-limit
  "Check the tenant-level limit. Returns an error message string if exceeded, nil otherwise."
  [tenant-id request-id]
  (when tenant-id
    (when-let [max-usage (:max_usage (instance-limit/instance-limit tenant-id))]
      (let [usage (usage-query :tenant-id tenant-id :request-id request-id)]
        (when (>= usage max-usage)
          (metabot.settings/metabot-quota-reached-message))))))

(defn- check-user-limit
  "Check the user-level limit (max across all their groups). Returns an error message if exceeded, nil otherwise."
  [user-id request-id]
  (when user-id
    (when-let [max-usage (group-limit/limit-for-user user-id)]
      (let [usage (usage-query :user-id user-id :request-id request-id)]
        (when (>= usage max-usage)
          (metabot.settings/metabot-quota-reached-message))))))

(def ^:private ^:const cache-ttl-ms
  "Cache TTL in milliseconds."
  (* 10 1000))

(def ^:private check-instance-limit*
  (memoize/ttl
   check-instance-limit
   :ttl/threshold cache-ttl-ms))

(def ^:private check-tenant-limit*
  (memoize/ttl
   check-tenant-limit
   :ttl/threshold cache-ttl-ms))

(def ^:private check-user-limit*
  (memoize/ttl
   check-user-limit
   :ttl/threshold cache-ttl-ms))

(defn clear-limit-cache!
  "Clear all cached limit check results. Useful for tests."
  []
  (memoize/memo-clear! check-instance-limit*)
  (memoize/memo-clear! check-tenant-limit*)
  (memoize/memo-clear! check-user-limit*))

(defenterprise check-usage-limits!
  "Check all usage limits for the current user. Returns nil if all limits are within bounds,
  or a user-friendly error message string if any limit is exceeded.

  `request-id` is the id of the agent loop the call belongs to. A message limit does not count that loop's earlier
  calls, so a turn that fits when it starts runs to its end. Without it, every loop counts.

  Results are cached for `cache-ttl-ms`, per `request-id`."
  :feature :none
  ([]
   (check-usage-limits! nil))
  ([request-id]
   (let [user-id   api/*current-user-id*
         tenant-id (some-> api/*current-user* deref :tenant_id)]
     (or (check-instance-limit* request-id)
         (check-tenant-limit* tenant-id request-id)
         (check-user-limit* user-id request-id)))))

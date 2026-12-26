(ns metabase.metabot.usage
  "LLM usage logging and limit enforcement.

  Logging: [[log-ai-usage!]] records each LLM call to the `ai_usage_log` table (EE only).

  Limit checking: [[check-usage-limits!]] checks instance, tenant, and user limits.
  In OSS, no limits are enforced and no usage is logged."
  (:require
   [metabase.api.common :as api]
   [metabase.internal-stats.core :as internal-stats]
   [metabase.llm.provider :as llm.provider]
   [metabase.metabot.settings :as metabot.settings]
   [metabase.premium-features.core :as premium-features :refer [defenterprise defenterprise-schema]]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli.schema :as ms]))

(def ^:private usage-map-schema
  [:map
   [:source                :string]
   [:model                 :string]
   [:provider              {:optional true} [:maybe :string]]
   [:model-name            {:optional true} [:maybe :string]]
   [:prompt-tokens         [:int {:min 0}]]
   [:completion-tokens     [:int {:min 0}]]
   [:cache-creation-tokens {:optional true} [:maybe [:int {:min 0}]]]
   [:cache-read-tokens     {:optional true} [:maybe [:int {:min 0}]]]
   [:user-id               {:optional true} [:maybe ms/PositiveInt]]
   [:tenant-id             {:optional true} [:maybe ms/PositiveInt]]
   [:conversation-id       {:optional true} [:maybe :string]]
   [:profile-id            {:optional true} [:maybe :keyword]]
   [:request-id            {:optional true} [:maybe :string]]
   [:ai-proxied            {:optional true} [:maybe :boolean]]])

(defenterprise-schema log-ai-usage! :- :any
  "Record an LLM API call in the ai_usage_log table. Returns the id of the AiUsageLog, or nil when none was recorded.
  In OSS, this is a no-op."
  metabase-enterprise.metabot.usage
  [_usage-map :- usage-map-schema]
  nil)

(defenterprise valid-usage-profile-id
  "Return `profile-id` when usage logging accepts it, otherwise nil.
  OSS accepts every profile because usage logging is disabled."
  metabase-enterprise.metabot.usage
  [profile-id]
  profile-id)

(defenterprise check-usage-limits!
  "Check all usage limits for the current user. Returns nil if all limits are within bounds,
  or a user-friendly error message string if any limit is exceeded. `request-id` is the id of the agent loop the
  call belongs to; a message limit does not count that loop's earlier calls.

  In OSS, always returns nil (no limits enforced)."
  metabase-enterprise.metabot.usage
  ([] nil)
  ([_request-id] nil))

(defn managed-meter
  "The managed AI meter entry of `token-status`: `:meter-value`, `:meter-free-units`, `:meter-updated-at` and
  `:is-locked`. It is the same meter whichever managed model is in use, see
  [[metabase.internal-stats.core/managed-meter-name]]."
  [token-status]
  (get (:meters token-status) (keyword internal-stats/managed-meter-name)))

(defn- managed-meter-locked?
  [token-status]
  (:is-locked (managed-meter token-status)))

(defn managed-free-limit-reached?
  "True when `model-ref` is on the managed Metabase provider and its free tier is locked."
  ([] (managed-free-limit-reached? (metabot.settings/llm-metabot-provider)))
  ([model-ref]
   (boolean (and (llm.provider/managed-model-ref? model-ref)
                 (some-> (premium-features/token-status) managed-meter-locked?)))))

(defn managed-free-limit-message
  "The message for a used-up free-tier allowance on the managed Metabase provider."
  []
  (tru "You''ve used all of your included AI service tokens. To keep using AI features, end your trial early and start your subscription, or add your own AI provider API key."))

(defn check-metabase-managed-free-limit!
  "Throw a 402 with the free-trial lock message when `model-ref` is on the locked managed Metabase provider.

  `model-ref` defaults to the Metabot model."
  ([] (check-metabase-managed-free-limit! (metabot.settings/llm-metabot-provider)))
  ([model-ref]
   (api/check (not (managed-free-limit-reached? model-ref))
              [402 {:message    (managed-free-limit-message)
                    :error-code "metabase_ai_managed_locked"}])))

(ns metabase.metabot.tenant-settings
  "The AI settings of the current user's tenant."
  ;; The getters in `metabase.metabot.settings` read this, so this namespace must not require other Metabot namespaces.
  (:require
   [metabase.premium-features.core :refer [defenterprise]]))

(defenterprise current-tenant-settings
  "The AI settings of the current user's tenant, a map of `:default_model`, `:mini_model` and `:disabled_tools`, or nil
  when there are none. A nil value means that the tenant has not set it.
  Always nil on OSS, which has no tenants."
  metabase-enterprise.metabot.tenant-settings
  []
  nil)

(defenterprise current-tenant-prompts
  "The prompt instructions of the current user's tenant, a map of `:chat_system_prompt`, `:nlq_system_prompt` and
  `:sql_system_prompt`, or nil when there are none. A nil value means that the tenant has not set it.
  Always nil on OSS, which has no tenants."
  metabase-enterprise.metabot.tenant-settings
  []
  nil)

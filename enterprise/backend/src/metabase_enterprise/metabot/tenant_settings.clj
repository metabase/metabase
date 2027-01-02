(ns metabase-enterprise.metabot.tenant-settings
  "Enterprise implementation of the lookup of the current user's tenant AI settings."
  (:require
   [clojure.core.memoize :as memoize]
   [metabase-enterprise.metabot.db :as metabot.db]
   [metabase.api.common :as api]
   [metabase.premium-features.core :refer [defenterprise]]))

(def ^:private ^:const cache-ttl-ms
  "Cache TTL in milliseconds. A change made on another node shows after at most this time."
  (* 10 1000))

(def ^:private tenant-settings*
  (memoize/ttl
   (fn [tenant-id]
     (some-> (metabot.db/tenant-settings tenant-id)
             (select-keys [:default_model :mini_model :chat_system_prompt :nlq_system_prompt :sql_system_prompt
                           :disabled_tools])))
   :ttl/threshold cache-ttl-ms))

(defn clear-tenant-settings-cache!
  "Forget the cached settings of every tenant on this node."
  []
  (memoize/memo-clear! tenant-settings*))

(defn- all-current-tenant-settings
  []
  (when-let [tenant-id (some-> api/*current-user* deref :tenant_id)]
    (tenant-settings* tenant-id)))

(defenterprise current-tenant-settings
  "The AI settings of the current user's tenant, a map of `:default_model`, `:mini_model` and `:disabled_tools`, or nil
  when there is no user, no tenant, or no settings. A nil value means that the tenant has not set it."
  ;; :none, so that a lapsed license does not move the data of a tenant to the provider of the instance, or give back
  ;; a tool that an admin took away
  :feature :none
  []
  (some-> (all-current-tenant-settings)
          (select-keys [:default_model :mini_model :disabled_tools])))

(defenterprise current-tenant-prompts
  "The prompt instructions of the current user's tenant, a map of `:chat_system_prompt`, `:nlq_system_prompt` and
  `:sql_system_prompt`, or nil when there is no user, no tenant, or no settings. A nil value means that the tenant has
  not set it."
  :feature :ai-controls
  []
  (some-> (all-current-tenant-settings)
          (select-keys [:chat_system_prompt :nlq_system_prompt :sql_system_prompt])))

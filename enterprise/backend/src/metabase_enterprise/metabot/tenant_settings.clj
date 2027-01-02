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
             (select-keys [:default_model :mini_model])))
   :ttl/threshold cache-ttl-ms))

(defn clear-tenant-settings-cache!
  "Forget the cached settings of every tenant on this node."
  []
  (memoize/memo-clear! tenant-settings*))

(defenterprise current-tenant-settings
  "The AI settings of the current user's tenant, a map of `:default_model` and `:mini_model`, or nil when there is no
  user, no tenant, or no settings. A nil value means that the tenant has not set it."
  ;; :none, so that a lapsed license does not move the data of a tenant to the provider of the instance
  :feature :none
  []
  (when-let [tenant-id (some-> api/*current-user* deref :tenant_id)]
    (tenant-settings* tenant-id)))

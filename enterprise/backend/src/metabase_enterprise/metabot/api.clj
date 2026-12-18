(ns metabase-enterprise.metabot.api
  "Enterprise-only Metabot API routes."
  (:require
   [metabase.api.macros :as api.macros]
   [metabase.metabot.usage :as metabot.usage]
   [metabase.permissions.core :as perms]
   [metabase.premium-features.core :as premium-features]))

(def ^:private metabot-usage-response-schema
  [:map
   [:is_locked [:maybe boolean?]]
   [:tokens [:maybe int?]]
   [:updated_at [:maybe :string]]])

(api.macros/defendpoint :get "/usage"
  :- metabot-usage-response-schema
  "Fetch current Metabot token usage for the current billing period."
  [_route-params
   _query-params]
  (perms/check-has-application-permission :setting)
  (let [meter (some-> (premium-features/token-status)
                      metabot.usage/managed-meter)]
    {:is_locked   (:is-locked meter)
     :tokens      (:meter-value meter)
     :free_tokens (:meter-free-units meter)
     :updated_at  (:meter-updated-at meter)}))

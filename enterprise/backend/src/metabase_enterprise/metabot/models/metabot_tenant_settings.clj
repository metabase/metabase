(ns metabase-enterprise.metabot.models.metabot-tenant-settings
  "The AI settings of a tenant. For the users of the tenant, its models replace those of the instance, its prompt
  instructions follow those of the instance, and its disabled tools are not available."
  (:require
   [metabase-enterprise.metabot.db :as metabot.db]
   [metabase-enterprise.metabot.schema :as metabot-ee.schema]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.models.interface :as mi]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(methodical/defmethod t2/table-name :model/MetabotTenantSettings [_model] :metabot_tenant_settings)

(doto :model/MetabotTenantSettings
  (derive :metabase/model)
  (derive ::mi/read-policy.superuser)
  (derive ::mi/write-policy.superuser)
  (derive ::mi/create-policy.superuser))

(t2/deftransforms :model/MetabotTenantSettings
  {:chat_system_prompt (mi/transform-encrypted-text "metabot_tenant_settings.chat_system_prompt")
   :nlq_system_prompt  (mi/transform-encrypted-text "metabot_tenant_settings.nlq_system_prompt")
   :sql_system_prompt  (mi/transform-encrypted-text "metabot_tenant_settings.sql_system_prompt")
   :disabled_tools     mi/transform-json})

;;; ---------------------------------------------------- Writes ------------------------------------------------------

(mu/defn set-tenant-settings! :- ::metabot-ee.schema/metabot-tenant-settings
  "Set the columns in `settings` for the tenant with `tenant-id`, and return the stored row. A nil value empties the
  column, and an absent key changes nothing."
  [tenant-id :- ms/PositiveInt
   settings  :- ::metabot-ee.schema/metabot-tenant-settings.update]
  (metabot.db/upsert-tenant-settings! tenant-id settings)
  (metabot.db/tenant-settings tenant-id))

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/MetabotTenantSettings [_model]
  {:skip? false})

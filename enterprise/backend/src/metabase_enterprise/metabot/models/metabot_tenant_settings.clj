(ns metabase-enterprise.metabot.models.metabot-tenant-settings
  "The AI settings of a tenant, which replace the instance settings for the users of the tenant."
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

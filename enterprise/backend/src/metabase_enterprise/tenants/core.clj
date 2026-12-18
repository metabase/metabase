(ns metabase-enterprise.tenants.core
  (:require
   [metabase-enterprise.tenants.api :as tenants.api]
   [metabase-enterprise.tenants.auth-provider]
   [metabase-enterprise.tenants.db :as tenants.db]
   [metabase.permissions.core :as perms]
   [metabase.premium-features.core :refer [defenterprise]]))

(defenterprise login-attributes
  "EE version of `login-attributes` - a map of tenant attributes that should be merged into the user's login
  attributes."
  :feature :tenants
  [{:keys [tenant_id] :as _user}]
  (or (when (and (perms/use-tenants) tenant_id)
        (when-let [{:keys [slug attributes]} (tenants.db/tenant tenant_id)]
          (merge attributes {"@tenant.slug" slug})))
      {}))

(defenterprise login-attribute-keys
  "The set of tenant attribute keys that attempt to be merged into tenant users' attributes"
  :feature :tenants
  []
  (if (perms/use-tenants)
    (into #{"@tenant.slug"}
          (comp
           (mapcat keys)
           (distinct))
          (tenants.db/tenant-attributes-reducible))
    #{}))

(defenterprise tenant-is-active?
  "Whether the tenant with this ID is active or not."
  :feature :tenants
  [tenant-id]
  (or (nil? tenant-id)
      (tenants.db/active-tenant-exists? tenant-id)))

(defenterprise tenants-by-ids
  "A map from the id of each Tenant with an id in `tenant-ids` to its `:name` and `:is_active`."
  :feature :tenants
  [tenant-ids]
  (tenants.db/tenant-names-and-states (set tenant-ids)))

(defenterprise create-tenant!
  "Creates a tenant"
  :feature :tenants
  [tenant]
  (tenants.api/create-tenant! tenant))

(defenterprise user->tenant
  "EE version of `user->tenant`"
  :feature :tenants
  [user]
  (when-let [tenant-id (:tenant_id user)]
    (tenants.db/tenant tenant-id)))

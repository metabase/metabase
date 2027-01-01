(ns metabase-enterprise.sso.integrations.ldap
  "The Enterprise version of the LDAP integration is basically the same but also supports syncing user attributes."
  (:require
   [metabase-enterprise.sso.integrations.sso-utils :as sso-utils]
   [metabase-enterprise.sso.settings :as ee.sso.settings]
   [metabase.premium-features.core :refer [defenterprise-schema defenterprise]]
   [metabase.sso.core :as sso]
   [metabase.util :as u]
   [metabase.util.malli.schema :as ms])
  (:import
   (com.unboundid.ldap.sdk LDAPConnectionPool)))

(def ^:private EEUserInfo
  [:merge sso/LDAPUserInfo
   [:map [:attributes [:maybe [:map-of :string :any]]]]])

(defn- allowed-attribute-names
  "The lower-case names of the directory attributes to sync, or nil when attribute sync is off."
  []
  (when (ee.sso.settings/ldap-sync-user-attributes)
    (let [blocked (into #{"objectclass"} (map u/lower-case-en) (ee.sso.settings/ldap-sync-user-attributes-blacklist))]
      (into #{} (comp (map u/lower-case-en) (remove blocked)) (ee.sso.settings/ldap-sync-user-attributes-allowlist)))))

(defenterprise-schema lookup-policy :- sso/LDAPLookupPolicy
  "The configured group membership filter, and the directory attributes that the attribute sync settings allow."
  :feature :sso-ldap
  []
  {:membership-filter (ee.sso.settings/ldap-group-membership-filter)
   :sync-attributes   (allowed-attribute-names)})

(defn- syncable-user-attributes [allowed attributes]
  (when allowed
    (->> attributes
         (filter (fn [[k _]] (contains? allowed (u/lower-case-en (name k)))))
         sso-utils/stringify-valid-attributes)))

(defenterprise-schema find-user :- [:maybe EEUserInfo]
  "Get user information for the supplied username."
  :feature :sso-ldap
  [ldap-connection :- (ms/InstanceOfClass LDAPConnectionPool)
   username        :- ms/NonBlankString
   settings        :- sso/LDAPSettings]
  (when-let [result (sso/ldap-search ldap-connection username settings)]
    (when-let [user-info (sso/ldap-search-result->user-info
                          ldap-connection
                          result
                          settings
                          (:membership-filter settings))]
      (assoc user-info :attributes (syncable-user-attributes (:sync-attributes settings) result)))))

(defenterprise check-provision-ldap
  "Throw if creating new users from ldap is disallowed."
  :feature :sso-ldap
  []
  (sso-utils/check-user-provisioning :ldap))

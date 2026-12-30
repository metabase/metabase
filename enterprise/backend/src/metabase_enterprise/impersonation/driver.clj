(ns metabase-enterprise.impersonation.driver
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [metabase-enterprise.impersonation.db :as impersonation.db]
   [metabase-enterprise.sandbox.api.util :as sandbox.api.util]
   [metabase.api.common :as api]
   [metabase.driver :as driver]
   [metabase.driver.sql :as driver.sql]
   [metabase.driver.util :as driver.u]
   [metabase.premium-features.core :as premium-features :refer [defenterprise]]
   ;; per-run cache of the impersonation lookup; the same legacy usage as the impersonation middleware
   ^{:clj-kondo/ignore [:deprecated-namespace :discouraged-namespace]} [metabase.query-processor.store :as qp.store]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log])
  (:import
   (java.sql Connection)))

(set! *warn-on-reflection* true)

(defn- sandboxed?
  [database-or-id]
  (when api/*current-user-id*
    (sandbox.api.util/sandboxed-user-for-db? (u/id database-or-id))))

(defn enforce-impersonations?
  "Given a list of Connection Impersonation policies and a list of permission group IDs that the current user is in,
  returns a Boolean indicating whether the policies should be enforced. They are not enforced if any of the *other*
  groups the user is in provide unrestricted data access to the DB."
  [db-or-id impersonations group-ids]
  (let [non-impersonated-group-ids (set/difference (set group-ids)
                                                   (set (map :group_id impersonations)))
        perm-values                (when (seq non-impersonated-group-ids)
                                     (impersonation.db/view-data-permission-values (u/the-id db-or-id) non-impersonated-group-ids))]
    ;; Just check if any other non-impersonated groups have unrestricted access to the DB. We don't need to worry
    ;; about block permissions here because it would have been enforced earlier in the QP middleware stack.
    (not (contains? perm-values :unrestricted))))

(defn impersonation-enabled-for-db?
  "Is impersonation enabled for the given database, for any groups?"
  [db-or-id]
  (boolean
   (when (and db-or-id (premium-features/enable-advanced-permissions?))
     (let [db-id  (u/id db-or-id)
           lookup #(impersonation.db/impersonation-exists-for-database? db-id)]
       (if (qp.store/initialized?)
         ;; once per query run: a query that references other cards preprocesses each of them, and every preprocess
         ;; asks again. The QP store holds one run, including the compiles of referenced cards.
         #_{:clj-kondo/ignore [:deprecated-var]}
         (qp.store/cached-fn [::impersonation-exists-for-db db-id] lookup)
         (lookup))))))

(defn- impersonations-for-current-user-and-db
  "The current user's group IDs and their ConnectionImpersonations on the Database with `db-id`."
  [db-id]
  (when-let [user-id api/*current-user-id*]
    (let [lookup (fn []
                   (let [group-ids (impersonation.db/group-ids-for-user user-id)]
                     {:group-ids           group-ids
                      :conn-impersonations (when (seq group-ids)
                                             (impersonation.db/impersonations-for-groups-and-database group-ids db-id))}))]
      (if (qp.store/initialized?)
        ;; once per query run, like [[impersonation-enabled-for-db?]]; the key holds the user because a caller that
        ;; binds the QP store itself can run several queries in it
        #_{:clj-kondo/ignore [:deprecated-var]}
        (qp.store/cached-fn [::impersonations-for-user-and-db db-id user-id] lookup)
        (lookup)))))

(defn enforced-impersonations-for-db
  "Returns the connection impersonation policies which should be enforced for the provided DB for the current user, if
  one exists. Returns `nil` if no policies exist, or none should be enforced for the current user.

  Throws if an enforced sandbox conflicts with any impersonations.

  Note: this returns a list of policies. Typically a user should only be in one group with an impersonation policy at a time,
  but there may be policies in multiple groups if they use the same user attribute."
  [db-or-id]
  (let [{:keys [group-ids conn-impersonations]} (impersonations-for-current-user-and-db (u/the-id db-or-id))]
    (when (and (seq conn-impersonations) (sandboxed? db-or-id))
      (throw (ex-info (tru "Conflicting sandboxing and impersonation policies found.")
                      {:user-id              api/*current-user-id*
                       :access-policy-error? true
                       :database-id          (u/id db-or-id)})))
    (when (and (seq conn-impersonations)
               (enforce-impersonations? db-or-id conn-impersonations group-ids))
      conn-impersonations)))

(defn connection-impersonation-role
  "Fetches the database role that should be used for the current user, if connection impersonation is in effect.
  Returns `nil` if connection impersonation should not be used for the current user. Throws an exception if multiple
  conflicting connection impersonation policies are found, or the role is not a single string.

  Each error about the role has `:conn-impersonations` in its data, and its message does not hold the value of the user
  attribute: the permission check shows that message to an admin and to an LLM."
  [database-or-id]
  (when (and database-or-id (not api/*is-superuser?*))
    (let [conn-impersonations  (enforced-impersonations-for-db database-or-id)
          role-attributes      (set (map :attribute conn-impersonations))]
      (when conn-impersonations
        (when (> (count role-attributes) 1)
          (throw (ex-info (tru "Multiple conflicting connection impersonation policies found for current user")
                          {:user-id              api/*current-user-id*
                           :access-policy-error? true
                           :conn-impersonations  conn-impersonations})))
        (when (not-empty role-attributes)
          (let [conn-impersonation (first conn-impersonations)
                role-attribute     (:attribute conn-impersonation)
                user-attributes    (api/current-user-attributes)
                role               (get user-attributes role-attribute)
                database           (if (map? database-or-id)
                                     database-or-id
                                     (driver.u/lib-database (u/the-id database-or-id)))
                default-role       (driver.sql/default-database-role (driver.u/database->driver database) database)]
            (cond
              (nil? role)
              (throw (ex-info (tru "User does not have attribute required for connection impersonation.")
                              {:user-id               api/*current-user-id*
                               :access-policy-error? true
                               :conn-impersonations   conn-impersonations}))

              (or (not (string? role))
                  (str/blank? role))
              (throw (ex-info (tru "Connection impersonation attribute is invalid: role must be a single non-empty string.")
                              {:user-id               api/*current-user-id*
                               :access-policy-error? true
                               :conn-impersonations   conn-impersonations}))

              (and default-role
                   (= (u/lower-case-en role) (u/lower-case-en default-role)))
              (throw (ex-info (tru "Connection impersonation attribute is invalid: role must not be the database default role.")
                              {:user-id               api/*current-user-id*
                               :access-policy-error? true
                               :conn-impersonations   conn-impersonations}))

              :else
              role)))))))

(defenterprise hash-input-for-impersonation
  "The hash input for the FieldValues of the Database with `db-id` when the current user is impersonated there,
  holding the role so that each role caches its own values, with a nil role while the `:advanced-permissions` feature
  is unavailable."
  :feature :none
  [db-id]
  (when-let [role (and api/*current-user-id*
                       (impersonation.db/impersonation-exists-for-database? db-id)
                       (connection-impersonation-role db-id))]
    {:impersonation-role (when (premium-features/has-feature? :advanced-permissions) role)}))

(defenterprise impersonation-token-for-db
  "Connection-impersonation fingerprint for the current user on `db-id` (the resolved database
  role), or nil when not impersonated (including admins)."
  :feature :none
  [db-id]
  (when-let [role (and api/*current-user-id* (connection-impersonation-role db-id))]
    {:role role}))

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *impersonation-role*
  "Set by Impersonation middleware, via the query processor, to define the role that should be used by
  `set-role-if-supported!`. If not set (for example, when we're not in the context of a query) we'll compute it
  ourselves with `connection-impersonation-role`."
  nil)

(defenterprise set-role-if-supported!
  "Executes a `USE ROLE` or similar statement on the given connection, if connection impersonation is enabled for the
  given driver. For these drivers, the role is set to either the default role, or to a specific role configured for
  the current user, depending on the connection impersonation settings; a routing destination uses its router's
  impersonation policies, and a connection that should get a specific role is refused while the `:advanced-permissions`
  feature is unavailable. This is a no-op for databases that do not support connection impersonation, or for non-EE
  instances."
  :feature :none
  [driver ^Connection conn database]
  (when (driver.u/supports? driver :connection-impersonation database)
    (try
      (let [policy-database    (if-let [router-id (:router-database-id database)]
                                 (driver.u/lib-database router-id)
                                 database)
            enabled?           (impersonation-enabled-for-db? policy-database)
            default-role       (driver.sql/default-database-role driver database)
            ;; *impersonation-role* is bound by middleware in the context of a query - otherwise, we can calculate it ourselves.
            impersonation-role (or *impersonation-role*
                                   (connection-impersonation-role policy-database))]
        (when impersonation-role
          (premium-features/assert-has-feature :advanced-permissions (tru "Advanced Permissions")))
        (when (and enabled? (not default-role))
          (throw (ex-info (tru "Connection impersonation is enabled for this database, but no default role is found")
                          {:user-id api/*current-user-id*
                           :database-id (u/id database)})))
        (when-let [role (or impersonation-role default-role)]
          ;; If impersonation is not enabled for any groups but we have a default role, we should still set it, just
          ;; in case impersonation used to be enabled and the connection still uses an impersonated role.
          (driver/set-role! driver conn role)))
      (catch Throwable e
        (log/debugf "Error setting role on connection: %s" (ex-message e))
        (throw e)))))

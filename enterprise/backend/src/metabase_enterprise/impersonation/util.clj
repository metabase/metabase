(ns metabase-enterprise.impersonation.util
  (:require
   [metabase-enterprise.impersonation.db :as impersonation.db]
   [metabase-enterprise.impersonation.driver :as impersonation.driver]
   [metabase.api.common :refer [*current-user-id* *is-superuser?*]]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.util.i18n :refer [tru]]))

(defenterprise impersonation-enforced-for-db?
  "Returns a boolean if the current user has a connection impersonation policy which should be enforced for the provided
  database, even while the `:advanced-permissions` feature is unavailable, so callers fail closed. Will throw an error
  if [[api/*current-user-id*]] is not bound."
  :feature :none
  [db-or-id]
  (boolean
   (when-not *is-superuser?*
     (if *current-user-id*
       (seq (impersonation.driver/enforced-impersonations-for-db db-or-id))
       ;; If no *current-user-id* is bound we can't check for impersonations, so we should throw in this case to avoid
       ;; returning `false` for users who should actually be using impersonation.
       (throw (ex-info (str (tru "No current user found"))
                       {:status-code 403}))))))

(defenterprise impersonation-enabled-for-db?
  "Whether any group has a connection impersonation policy on the Database `db-or-id`, with the `:advanced-permissions`
  feature available: the condition on which the query processor holds every native query there to one statement."
  :feature :none
  [db-or-id]
  (impersonation.driver/impersonation-enabled-for-db? db-or-id))

(defenterprise enforced-impersonations-for-groups
  "Enterprise version. Those of `impersonations`, ConnectionImpersonations of the groups with `group-ids`, that are
  enforced for a user in exactly those groups, who is not an admin: on each Database, none when another of the groups,
  one without a ConnectionImpersonation there, gives unrestricted View data on the Database."
  :feature :none
  [impersonations group-ids]
  (into #{}
        (mapcat (fn [[db-id db-impersonations]]
                  (when (impersonation.driver/enforce-impersonations? db-id db-impersonations group-ids)
                    db-impersonations)))
        (group-by :db_id impersonations)))

;; TODO: this function should only return true if an impersonation policy is enforced for the user
(defenterprise impersonated-user?
  "Returns a boolean if the current user is in a group that has a connection impersonation in place for any database.
  Note: this function does not check whether the impersonation is *enforced* for the current user, since another group's
  permissions may supersede it. Will throw an error if [[api/*current-user-id*]] is not bound. Uses `:feature :none` so
  callers can recognize an impersonated user even when the `:advanced-permissions` feature is temporarily unavailable
  (e.g. during a transient token-check failure) and fail closed instead of leaking data."
  :feature :none
  []
  (cond
    *is-superuser?*   false
    *current-user-id* (impersonation.db/impersonation-exists-for-user? *current-user-id*)
    :else             (throw (ex-info (str (tru "No current user found")) {:status-code 403}))))

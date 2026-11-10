(ns metabase-enterprise.impersonation.util
  (:require
   [metabase-enterprise.impersonation.db :as impersonation.db]
   [metabase-enterprise.impersonation.driver :as impersonation.driver]
   [metabase.api.common :refer [*current-user-id* *is-superuser?*]]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.util.i18n :refer [tru]]))

(defenterprise user-group-ids-and-impersonations
  "The IDs of the groups of the user with `user-id`, and the connection impersonations of those groups, as
  `{:group-ids #{...} :impersonations [...]}`. Uses `:feature :none` so that sandbox and impersonation checks see the
  policies even while the `:advanced-permissions` feature is unavailable, and fail closed."
  :feature :none
  [user-id]
  (let [group-ids (impersonation.db/group-ids-for-user user-id)]
    {:group-ids      group-ids
     :impersonations (when (seq group-ids)
                       (impersonation.db/impersonations-for-groups group-ids))}))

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

;; TODO: this function should only return true if an impersonation policy is enforced for the user
(defenterprise impersonated-user?
  "Returns a boolean if the current user is in a group that has a connection impersonation in place for any database.
  Note: this function does not check whether the impersonation is *enforced* for the current user, since another group's
  permissions may supersede it. Will throw an error if [[api/*current-user-id*]] is not bound. Uses `:feature :none` so
  callers can recognize an impersonated user even when the `:advanced-permissions` feature is temporarily unavailable
  (e.g. during a transient token-check failure) and fail closed instead of leaking data. `rows`, a delay of the
  current user's [[user-group-ids-and-impersonations]], saves reading them again."
  :feature :none
  ([]
   (impersonated-user? nil))
  ([rows]
   (boolean
    (when-not *is-superuser?*
      (if *current-user-id*
        (seq (:impersonations (if rows @rows (user-group-ids-and-impersonations *current-user-id*))))
        ;; If no *current-user-id* is bound we can't check for impersonations, so we should throw in this case to avoid
        ;; returning `false` for users who should actually be using impersonation.
        (throw (ex-info (str (tru "No current user found"))
                        {:status-code 403})))))))

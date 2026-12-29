(ns metabase.sso.common
  "Shared functionality used by different integrations."
  (:require
   [clojure.data :as data]
   [clojure.set :as set]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.permissions.core :as perms]
   [metabase.permissions.models.permissions-group-membership :as perms-group-membership]
   [metabase.settings.core :as setting]
   [metabase.sso.db :as sso.db]
   [metabase.sso.ldap :as ldap]
   [metabase.sso.ldap.default-implementation :as ldap.impl]
   [metabase.sso.ldap.settings :as ldap.settings]
   [metabase.sso.settings :as sso.settings]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]))

(defn- excluded-group-ids
  []
  #{(u/the-id (perms/all-users-group))
    (u/the-id (perms/all-external-users-group))})

(defn- add-to-each-group!
  "Add the user to each of the groups `to-add` on its own, logging rather than throwing the refusal of one, except a
  tenant mismatch, so that one bad group does not block the login."
  [user-or-id to-add]
  (doseq [group-or-id to-add]
    (log/debugf "Adding user %s to group %s" (u/the-id user-or-id) (u/the-id group-or-id))
    (try
      (perms-group-membership/add-users-to-groups! [{:user user-or-id :group group-or-id}])
      (catch Throwable e
        ;; A tenant/group mismatch means the user landed in the wrong space (e.g. an SSO login whose
        ;; tenant assignment was lost); swallowing it would silently wedge the account (UXW-4898),
        ;; so fail the login loudly instead. A nil :group-is-tenant? means the group doesn't exist —
        ;; that stays on the log-and-continue path like any other bogus group id.
        (if (some (comp some? :group-is-tenant?) (:bad-user-group-pairs (ex-data e)))
          (throw e)
          (log/errorf "Error adding user %s to group %s: %s" (u/the-id user-or-id) (u/the-id group-or-id) (ex-message e)))))))

(defn- sync-group-memberships*!
  "Remove the user from the groups `to-remove` and add them to `to-add`, logging rather than throwing the refusal to
  remove the last admin, so that the sync does not block the login."
  [user-or-id to-remove to-add]
  (when (seq to-remove)
    (log/debugf "Removing user %s from group(s) %s" (u/the-id user-or-id) to-remove)
    (try
      (perms-group-membership/remove-users-from-groups! [user-or-id] (vec to-remove))
      (catch clojure.lang.ExceptionInfo e
        (if (= (ex-message e) (str perms/fail-to-remove-last-admin-msg))
          (log/warn "Attempted to remove the last admin during group sync!"
                    "Check your SSO group mappings and make sure the Administrators group is mapped correctly.")
          ;; Raise an error rather than swallowing it since it's worse to leave a user with more permissions than we expect them have
          (throw e)))))
  (when (seq to-add)
    (log/debugf "Adding user %s to group(s) %s" (u/the-id user-or-id) to-add)
    (try
      (perms-group-membership/add-users-to-groups! (for [group-or-id to-add] {:user user-or-id :group group-or-id}))
      (catch Throwable _
        (add-to-each-group! user-or-id to-add)))))

(defn sync-group-memberships!
  "Update the PermissionsGroups a User belongs to, adding or deleting membership entries as needed so that Users is
   only in `new-groups-or-ids`. Ignores special groups like `all-users`, and only optionally only touches groups with mappings set."
  ([user-or-id new-groups-or-ids]
   (let [excluded           (excluded-group-ids)
         current-group-ids  (sso.db/user-group-ids-excluding (u/the-id user-or-id) excluded)
         [to-remove to-add] (data/diff current-group-ids (set/difference (set (map u/the-id new-groups-or-ids))
                                                                         excluded))]
     (sync-group-memberships*! user-or-id to-remove to-add)))
  ([user-or-id new-groups-or-ids mapped-groups-or-ids]
   (let [excluded           (excluded-group-ids)
         mapped-group-ids   (set (map u/the-id mapped-groups-or-ids))
         current-group-ids  (when (seq mapped-group-ids)
                              (sso.db/user-group-ids-among (u/the-id user-or-id) mapped-group-ids excluded))
         new-group-ids      (-> (set (map u/the-id new-groups-or-ids))
                                (set/intersection mapped-group-ids)
                                (set/difference excluded))
         [to-remove to-add] (data/diff current-group-ids new-group-ids)]
     (sync-group-memberships*! user-or-id to-remove to-add))))

(mu/defn ldap-directory-user :- [:maybe ldap.impl/UserInfo]
  "The directory entry of `username` when LDAP is enabled and its directory finds `username`, or nil, so that callers
  treat `username` as a local user, also when the lookup fails (for example, when the LDAP server is unavailable)."
  [username :- :string]
  (setting/with-grouped-read
    (when (ldap.settings/ldap-enabled)
      (try
        (ldap/find-user username)
        (catch Throwable e
          (log/warnf "LDAP user lookup failed: %s" (ex-message e))
          nil)))))

(mu/defn sso-source-only? :- :boolean
  "Whether a User with `sso-source` signs in only through their SSO provider: the provider is enabled and the User
  has no used password (`used-password?`). [[sso-only-user?]] also counts a User that the LDAP directory finds."
  [sso-source     :- [:maybe [:or :keyword :string]]
   used-password? :- :boolean]
  (and (sso.settings/sso-source-enabled? sso-source)
       (not used-password?)))

(mu/defn forced-reset-emails-link? :- :boolean
  "Whether a password reset that an admin forces emails a reset link to a User with `sso-source`. A User whose SSO
  provider is enabled gets none, also when they have used a password: the link would let them bypass the provider."
  [sso-source :- [:maybe [:or :keyword :string]]]
  (not (sso.settings/sso-source-enabled? sso-source)))

(mu/defn sso-only-user? :- :boolean
  "Whether the User with `user-id`, `email` and `sso-source` signs in only through SSO: their SSO provider is enabled
  and they have no used password, or their LDAP directory finds them."
  [user-id    :- ::lib.schema.id/user
   email      :- :string
   sso-source :- [:maybe [:or :keyword :string]]]
  (boolean (or (and (some? sso-source)
                    (sso-source-only? sso-source (sso.db/used-password-exists? user-id)))
               (ldap-directory-user email))))

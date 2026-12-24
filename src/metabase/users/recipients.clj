(ns metabase.users.recipients
  "The Users that the current caller may see as recipients of a notification. Apart from [[metabase.users.core]], whose
  namespaces load the notification models, so that the notification module can use it."
  (:require
   [metabase.api.common :as api]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.permissions.core :as perms]
   [metabase.users.db :as users.db]
   [metabase.util.malli :as mu]))

(defn recipient-tenant-filter
  "The `:tenant-filter` (see [[metabase.users.schema/user-filters]]) of the Users the current caller may pick as
  recipients: a non-superuser's own tenant (nil for an internal user), nil for a superuser without tenants, `:all`
  otherwise."
  []
  (cond
    (not api/*is-superuser?*) (:tenant_id @api/*current-user*)
    (not (perms/use-tenants)) nil
    :else                     :all))

(mu/defn visible-user-ids :- [:set ::lib.schema.id/user]
  "The ids among `user-ids` of the Users the current caller may see as recipients: a superuser sees everyone, a
  sandboxed or impersonated caller only themselves, any other caller the Users of their own tenant (internal Users
  only see internal ones). Deactivated Users are judged like active ones."
  [user-ids :- [:maybe [:sequential ::lib.schema.id/user]]]
  (cond
    (empty? user-ids)   #{}
    api/*is-superuser?* (set user-ids)
    :else               (users.db/matching-user-ids {:user-ids      user-ids
                                                     :tenant-filter (recipient-tenant-filter)})))

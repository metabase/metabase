(ns metabase-enterprise.permission-debug.stand-in
  "The hidden stand-in user that a group preview runs as: one per group, a real inactive user of type
  `:permission-preview` in that group and All Users only, so that every permission check reads real memberships."
  (:require
   [metabase-enterprise.permission-debug.db :as permission-debug.db]
   [metabase.api.common :as api]
   [metabase.permissions.core :as perms]
   [metabase.session.core :as session]
   [metabase.users.models.user :as user]
   [metabase.users.schema :as users.schema]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]))

(set! *warn-on-reflection* true)

(mu/defn- check-previewable-group! :- [:map [:id ms/PositiveInt]]
  "The group with `group-id`, or a 404 when there is none and a 400 for a group that can't be previewed:
  Administrators, whose stand-in would become an admin, and tenant groups, which are previewed through a tenant's
  users."
  [group-id :- ms/PositiveInt]
  (let [group (api/check-404 (first (perms/groups-by-ids #{group-id})))]
    (api/check (not= group-id (:id (perms/admin-group)))
               400 (tru "Admins can''t be previewed: they see everything."))
    (api/check (not (:is_tenant_group group))
               400 (tru "Preview a tenant through one of its users."))
    group))

(defn- stand-in-email
  "The email that identifies the stand-in user of the group with `group-id`."
  [group-id]
  (format "permission-preview-group-%d@%s" group-id user/stand-in-email-domain))

(defn- create-stand-in!
  "Create the stand-in user of the group with `group-id` and return it."
  [group-id]
  (first (user/create-users! [{:email      (stand-in-email group-id)
                               :first_name "Permission preview"
                               :last_name  (str "group " group-id)
                               :type       :permission-preview
                               :is_active  false}])))

(defn- find-or-create-stand-in!
  "The stand-in user of the group with `group-id`, with its `:id`, created when the group has none."
  [group-id]
  (or (permission-debug.db/stand-in (stand-in-email group-id))
      (try
        (create-stand-in! group-id)
        ;; Another request may have created it since we looked. The email is unique, so ours failed: use theirs.
        (catch Throwable e
          (or (permission-debug.db/stand-in (stand-in-email group-id))
              (throw e))))))

(defn- prepare-stand-in!
  "Make the stand-in user of `group` a member of the group and All Users only, with `attributes` as its login
  attributes, and return its id. The writes are made with no current user, so that no Activity log row records them."
  [{group-id :id} attributes]
  (binding [api/*current-user-id* nil]
    (let [{stand-in-id :id} (find-or-create-stand-in! group-id)]
      (user/set-permissions-groups! stand-in-id [(perms/all-users-group) group-id])
      (user/update-users! [{:id stand-in-id :login_attributes (or attributes {})}])
      stand-in-id)))

(mu/defn start-group-preview! :- [:map {:closed true}
                                  [:id         ms/PositiveInt]
                                  [:token      :string]
                                  [:expires_at ms/TemporalInstant]
                                  [:user_id    ms/PositiveInt]]
  "Start a preview as the group `group-id` for the admin `admin-user-id`, whose live Session has the hashed key
  `admin-session-key-hash`, through the group's stand-in user, created when the group has none. The picked
  `attributes` replace the ones the last preview of the group set. Returns the preview as `session/start-preview!`
  does, with the stand-in's `:user_id`. Throws a 404 for a group that doesn't exist and a 400 for one that can't be
  previewed."
  [{:keys [group-id attributes admin-user-id admin-session-key-hash]}
   :- [:map {:closed true}
       [:group-id               ms/PositiveInt]
       [:attributes             {:optional true} [:maybe users.schema/LoginAttributes]]
       [:admin-user-id          ms/PositiveInt]
       [:admin-session-key-hash :string]]]
  (let [group       (check-previewable-group! group-id)
        stand-in-id (prepare-stand-in! group attributes)]
    (assoc (session/start-preview! {:user-id                stand-in-id
                                    :admin-user-id          admin-user-id
                                    :admin-session-key-hash admin-session-key-hash
                                    :group-id               group-id})
           :user_id stand-in-id)))

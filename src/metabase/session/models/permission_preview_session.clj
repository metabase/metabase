(ns metabase.session.models.permission-preview-session
  "The state of a read-only preview: an admin running requests as another user with a token of the preview's own. The
  token is not a Session key, so neither the session cookie nor `X-Metabase-Session` accepts it: only the
  `X-Metabase-Preview-Token` header does."
  (:require
   [clojure.string :as str]
   [java-time.api :as t]
   [metabase.api.common :as api]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.app-db.core :as app-db]
   [metabase.events.core :as events]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.interface :as mi]
   [metabase.premium-features.core :as premium-features]
   [metabase.session.db :as session.db]
   [metabase.session.models.session :as models.session]
   [metabase.session.query :as session.query]
   [metabase.session.schema :as session.schema]
   [metabase.settings.core :as setting]
   [metabase.users.schema :as users.schema]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(methodical/defmethod t2/table-name :model/PermissionPreviewSession [_model] :permission_preview_session)

(doto :model/PermissionPreviewSession
  (derive :metabase/model))

(t2/deftransforms :model/PermissionPreviewSession
  {:attributes mi/transform-json-no-keywordization})

(def ^:private token-prefix
  "What every preview token starts with. A Session key is a UUID, so a preview token is never one."
  "mbpv_")

(def ^:private lifetime-minutes
  "How long a preview lasts, never renewed."
  10)

(defn- generate-token []
  (str token-prefix (random-uuid)))

(defn- hash-token
  "Hash a preview token the way a Session key is hashed, so the token is never stored."
  [token]
  (models.session/hash-session-key token))

;;; ---------------------------------------------------- Writes ------------------------------------------------------
;; The rows only: batched, no checks, no events.

(mu/defn create-permission-preview-sessions! :- [:sequential ::session.schema/permission-preview-session]
  "Insert the previews `rows` and return them as stored. Publishes no event."
  [rows :- [:sequential ::session.schema/permission-preview-session.create]]
  (app-db/create-batched! :model/PermissionPreviewSession rows {}))

(mu/defn delete-permission-preview-sessions! :- :nil
  "Delete the previews with `ids`. Publishes no event."
  [ids :- [:sequential ms/PositiveInt]]
  (app-db/delete-batched! :model/PermissionPreviewSession ids {}))

;;; ------------------------------------------- Starting and ending a preview ----------------------------------------
;; What a request does with those rows: check the person can be previewed, mint the token, write the row.

(defn- check-previewable-user
  "Throw a 404 when there is no User with `user-id`, and a 400 unless they can be previewed."
  [user-id]
  (let [user (api/check-404 (session.db/previewable-user user-id))]
    ;; Not the internal user or an API key: they aren't people.
    (api/check (= :personal (:type user))
               400 (tru "Only people can be previewed, not API keys or the stand-in users of group previews."))
    ;; An admin sees everything, so there is nothing to preview.
    (api/check (not (:is_superuser user))
               400 (tru "Admins can''t be previewed: they see everything."))
    ;; A deactivated user can't use the app.
    (api/check (:is_active user)
               400 (tru "Only active users who aren''t admins can be previewed."))
    ;; A tenant user needs tenants on and an active tenant, or they couldn't sign in.
    (when-let [tenant-id (:tenant_id user)]
      (api/check (and (premium-features/enable-tenants?)
                      (setting/get :use-tenants)
                      (session.db/tenant-active? tenant-id))
                 400 (tru "This user''s tenant can''t sign in, so they can''t be previewed.")))))

(defn- check-stand-in
  "Throw a 404 when there is no User with `user-id`, and a 400 unless it is the stand-in user of a group preview."
  [user-id]
  (api/check (= :permission-preview (:type (api/check-404 (session.db/previewable-user user-id))))
             400 (tru "Only a stand-in user can be previewed this way.")))

(mu/defn start-preview! :- [:map {:closed true}
                            [:id         ms/PositiveInt]
                            [:token      :string]
                            [:expires_at ms/TemporalInstant]]
  "Start a preview as the User `user-id` for the admin `admin-user-id`, whose live Session has the hashed key
  `admin-session-key-hash`, and publish the audit event. Returns the preview's `:id`, its `:token`, which is shown only
  here, and its `:expires_at`.

  With `group-id`, the User must be a stand-in user (not checked to be that group's), `attributes` are the values
  picked for this preview, and the event names the group. Without it, the User must be a person, and `attributes` have
  no effect."
  [{:keys [user-id group-id attributes admin-user-id admin-session-key-hash]}
   :- [:map {:closed true}
       [:user-id                ::lib.schema.id/user]
       [:group-id               {:optional true} ms/PositiveInt]
       [:attributes             {:optional true} [:maybe users.schema/UserAttributes]]
       [:admin-user-id          ::lib.schema.id/user]
       [:admin-session-key-hash :string]]]
  (if group-id
    (check-stand-in user-id)
    (check-previewable-user user-id))
  (let [admin-session-id (api/check-404 (session.db/live-session-id admin-session-key-hash
                                                                    (session.query/liveness-params)))
        token            (generate-token)
        expires-at       (t/plus (t/offset-date-time) (t/minutes lifetime-minutes))
        [{:keys [id]}]   (create-permission-preview-sessions! [{:user_id          user-id
                                                                :token_hash       (hash-token token)
                                                                :admin_user_id    admin-user-id
                                                                :admin_session_id admin-session-id
                                                                :expires_at       expires-at
                                                                :attributes       attributes}])]
    (events/publish-event! :event/permission-preview-start
                           {:user-id  admin-user-id
                            :model    (if group-id :model/PermissionsGroup :model/User)
                            :model-id (or group-id user-id)})
    {:id id, :token token, :expires_at expires-at}))

(mu/defn end-preview! :- ms/IntGreaterThanOrEqualToZero
  "End the preview with `id` if the admin `admin-user-id` started it, and return the number ended."
  [id            :- ms/PositiveInt
   admin-user-id :- ::lib.schema.id/user]
  (let [ids (session.db/admin-permission-preview-session-ids [id] admin-user-id)]
    (delete-permission-preview-sessions! ids)
    (count ids)))

(mu/defn preview-attributes :- [:maybe users.schema/UserAttributes]
  "The attribute values picked for the preview with `id`, nil when the start gave none. Throws a 404 unless the preview
  runs as the User `user-id` and the admin `admin-user-id` started it. An expired preview still answers."
  [id            :- ms/PositiveInt
   user-id       :- ::lib.schema.id/user
   admin-user-id :- ::lib.schema.id/user]
  (:attributes (api/check-404 (session.db/admin-permission-preview-session id user-id admin-user-id))))

;;; -------------------------------------------------- Authenticating ------------------------------------------------

(mu/defn preview-user-info
  "The user info of a request that carries the preview token `token`. `:previewing-admin-id` is the admin, and
  `:preview-attributes` the attribute values picked for a group preview, nil when the start gave none.

  Returns nil when there is no such live preview:
  unknown or expired; its person gone, deactivated (a group's stand-in is inactive and exempt), promoted to admin, or in
  a tenant that can't sign in; its admin's Session ended; its admin demoted; or the instance without advanced
  permissions. Metabase's clock decides that a preview has expired, not the database's, which may be in another time
  zone. A lookup never extends the preview."
  [token :- :string]
  (when (and (str/starts-with? token token-prefix)
             (premium-features/enable-advanced-permissions?))
    (when-let [{:keys [expires-at] :as info} (session.db/permission-preview-user-info (hash-token token)
                                                                                      (session.query/liveness-params))]
      (when (t/after? (t/offset-date-time expires-at) (t/offset-date-time))
        (-> info
            (dissoc :expires-at)
            (update :is-group-manager? boolean)
            (update :preview-attributes mi/json-out-without-keywordization)
            (assoc :embedding/auth-method "preview"))))))

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/PermissionPreviewSession [_model]
  {:skip? true})

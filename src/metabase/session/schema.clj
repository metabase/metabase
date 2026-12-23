(ns metabase.session.schema
  (:require
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.users.schema :as users.schema]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(def SessionSchema
  "Schema for a Session."
  [:and
   [:map-of :keyword :any]
   [:map
    [:key string?]
    [:type [:enum :normal :full-app-embed]]]])

(def ^:private end-reasons
  "Why a session can end (`core_session.end_reason`), one value per path that ends sessions: an admin's revocation,
  the user's own logout, a password change, an admin forcing a password reset, the user's or their tenant's
  deactivation, an SSO logout, a support-access grant's revocation, expiry (its own `expires_at` or
  `max-session-age`, one reason), or the idle timeout."
  ["admin" "logout" "password-change" "forced-password-change" "user-deactivated" "tenant-deactivated" "sso-logout"
   "support-grant-revoked" "expired" "timed-out"])

(mr/def ::end-reason
  (into [:enum] end-reasons))

(mr/def ::end-conditions
  "Which Sessions [[metabase.session.models.session/end-sessions!]] ends: the ones with these ids, of this user or these
  users, or with this hashed key."
  [:map {:closed true}
   [:id         {:optional true} [:sequential :string]]
   [:user_id    {:optional true} [:or ::lib.schema.id/user [:sequential {:min 1} ::lib.schema.id/user]]]
   [:key_hashed {:optional true} :string]])

(mr/def ::ended-by
  "Who ended a session, for [[metabase.session.models.session/end-sessions!]]: the id of the person who did, `:self` for the
  session's own user (a logout), or nil when no person did (expiry, a deactivation)."
  [:maybe [:or ::lib.schema.id/user [:= :self]]])

(def ^:private session-properties
  "The schema of each property of a Session."
  {:id                   :string
   :key                  :string
   :type                 [:enum :normal :full-app-embed]
   :mfa_auth_identity_id ms/PositiveInt
   :user_id              ::lib.schema.id/user
   :created_at           ms/TemporalInstant
   :anti_csrf_token      :string
   :key_hashed           :string
   :auth_identity_id     ms/PositiveInt
   :expires_at           ms/TemporalInstant
   :last_active_at       ms/TemporalInstant
   :saml_session_index   :string
   :saml_name_id         :string
   :saml_name_id_format  :string
   :ended_at             ms/TemporalInstant
   :end_reason           ::end-reason
   :ended_by_user_id     ::lib.schema.id/user
   :session_key          :string})

(mr/def ::session
  "A Session as selected from the app DB: every column of `:core_session`."
  (mu/map-of
   session-properties
   {:required         [:id]
    :optional         [:mfa_auth_identity_id :user_id :created_at :anti_csrf_token :key_hashed :auth_identity_id
                       :expires_at :last_active_at :saml_session_index :saml_name_id :saml_name_id_format :ended_at
                       :end_reason :ended_by_user_id]
    :optional-not-nil [:key :type]}))

(mr/def ::session.create
  "What [[metabase.session.models.session/create-session!]] takes: the columns of a new Session a caller gives. The
  hooks store the hash of `session_key`, never the key itself."
  (mu/map-of
   session-properties
   {:required [:id :user_id :session_key]
    :optional [:mfa_auth_identity_id :auth_identity_id :expires_at :saml_session_index :saml_name_id
               :saml_name_id_format]}))

(mr/def ::liveness-params
  "The instance-wide inputs to [[metabase.session.query/live-session-conditions]]."
  [:map {:closed true}
   [:db-type                 :keyword]
   [:max-age-minutes         [:maybe :int]]
   [:enable-tenants?         :boolean]
   [:session-timeout-seconds [:maybe :int]]])

(def ^:private permission-preview-session-properties
  "The schema of each property of a PermissionPreviewSession."
  {:id               ms/PositiveInt
   :user_id          ::lib.schema.id/user
   :token_hash       :string
   :admin_user_id    ::lib.schema.id/user
   :admin_session_id :string
   :expires_at       ms/TemporalInstant
   :created_at       ms/TemporalInstant
   :attributes       users.schema/UserAttributes})

(mr/def ::permission-preview-session
  "A PermissionPreviewSession as selected from the app DB: every column of `:permission_preview_session`."
  (mu/map-of
   permission-preview-session-properties
   {:required         [:id :user_id :token_hash :admin_user_id :admin_session_id :expires_at]
    :optional         [:attributes]
    :optional-not-nil [:created_at]}))

(mr/def ::permission-preview-session.create
  "One row of what [[metabase.session.models.permission-preview-session/create-permission-preview-sessions!]] takes."
  (mu/map-of
   permission-preview-session-properties
   {:required [:user_id :token_hash :admin_user_id :admin_session_id :expires_at]
    :optional [:attributes]}))

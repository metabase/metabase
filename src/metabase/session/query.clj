(ns metabase.session.query
  "The HoneySQL the session module builds but does not run: which `core_session` rows are still live.
  `metabase.server.db` compiles [[live-session-conditions]] into its per-request authentication query, and the
  `session-management` enterprise module builds its listing and revocation queries on the same predicates, so a
  session that stops authenticating also stops being listed."
  (:require
   [honey.sql.helpers :as sql.helpers]
   [metabase.app-db.core :as mdb]
   [metabase.config.core :as config]
   [metabase.funnysql.schema :as funnysql.schema]
   [metabase.premium-features.core :as premium-features]
   [metabase.request.core :as request]
   [metabase.session.schema :as session.schema]
   [metabase.settings.core :as setting]
   [metabase.util.malli :as mu]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(def mcp-provider
  "The `auth_identity.provider` stamped on `core_session` rows created for MCP clients. [[live-session-conditions]]
  treats a row carrying it as not live, so such rows neither authenticate a request nor appear in session management."
  "mcp")

(def not-mcp-session
  "The HoneySQL predicate for \"this `core_session` row was not created for an MCP client\", for a query using
  [[session-from-and-joins]]."
  ;; null-safe: a null provider is a normal session (a password reset, or a row predating the v58
  ;; `auth_identity_id` column), and `provider <> 'mcp'` alone would drop those, since NULL <> 'mcp' is NULL
  [:or [:= :auth_identity.provider nil]
   [:not= :auth_identity.provider [:literal mcp-provider]]])

(defn session-left-joins
  "The `:left-join`s from a `core_session` row aliased `session` that [[live-session-conditions]] needs: they bind
  the aliases `user`, `tenant` and `auth_identity`. For a query that starts from another table and joins `session`
  itself; a query that starts from `core_session` uses [[session-from-and-joins]]."
  ;; all LEFT joins: a session whose user row, tenant, or auth identity is missing must still be *considered* (and
  ;; then rejected, or bucketed as `unknown`) rather than silently dropped by an inner join
  []
  [[(t2/table-name :model/User) :user]                   [:= :session.user_id :user.id]
   [:tenant :tenant]               [:= :tenant.id :user.tenant_id]
   [(t2/table-name :model/AuthIdentity) :auth_identity] [:= :auth_identity.id :session.auth_identity_id]])

(defn session-from-and-joins
  "The `:from`/`:left-join` a query must use for [[live-session-conditions]] to resolve. Binds the aliases `session`,
  `user`, `tenant` and `auth_identity`."
  []
  {:from      [[(t2/table-name :model/Session) :session]]
   :left-join (session-left-joins)})

(mu/defn liveness-params :- ::session.schema/liveness-params
  "The [[live-session-conditions]] inputs for this instance right now."
  ;; the tenant flag mirrors what `metabase.server.middleware.session` passes for the per-request lookup: if a
  ;; tenant's sessions can't authenticate, they mustn't be listed as live either
  []
  {:db-type                 (mdb/db-type)
   :max-age-minutes         (config/config-int :max-session-age)
   :enable-tenants?         (boolean (and (premium-features/enable-tenants?)
                                          (setting/get :use-tenants)))
   :session-timeout-seconds (request/enabled-session-timeout-seconds)})

(def mfa-supported-methods
  "The sign-in providers that support multi-factor authentication."
  ;; Hard-coded rather than `(descendants :metabase.auth-identity.provider/supports-mfa)` so the session queries do
  ;; not depend on load order of the provider namespaces.
  ;; [[metabase.server.middleware.session-test/mfa-providers-list-test]] keeps this in sync with the hierarchy.
  #{:provider/password :provider/ldap})

(defn tenant-allows-sign-in
  "The HoneySQL predicate that holds when the user's tenant lets the user sign in: the user has no tenant or, when
  `enable-tenants?`, an active one. `id-column` and `active-column` are the joined tenant's id and `is_active`."
  [id-column active-column enable-tenants?]
  (if enable-tenants?
    [:or [:= id-column nil] active-column]
    [:= id-column nil]))

(mu/defn liveness-predicates :- [:map-of :keyword :any]
  "The HoneySQL predicates a `core_session` row must satisfy to be *live*, keyed by what each one checks, so that a
  caller can name which one a row fails (the nightly sweep records that as the session's end reason). Pure, for the
  same reason as [[live-session-conditions]]."
  [{:keys [max-age-minutes enable-tenants? session-timeout-seconds]}
   :- ::session.schema/liveness-params]
  (let [now [:current-timestamp]]
    (cond-> {;; a recorded ending is final, whatever the predicates below would say now
             :not-ended     [:= :session.ended_at nil]
             ;; deactivating a user does not delete their session rows, but those rows are dead
             :user-active   [:= :user.is_active true]
             ;; when tenants are off, an external user's session is dead no matter what the tenant row says
             :tenant-active (tenant-allows-sign-in :tenant.id :tenant.is_active enable-tenants?)
             ;; the session's own hard expiry and, below, the instance-wide maximum age: one end reason, `expired`
             :not-expired   (cond-> [:and [:or [:= :session.expires_at nil] [:> :session.expires_at now]]]
                              max-age-minutes
                              (conj [:> :session.created_at
                                     [:date-add now (- max-age-minutes) :minute]]))
             :not-mcp       not-mcp-session}
      session-timeout-seconds
      (assoc :not-timed-out [:> [:coalesce :session.last_active_at :session.created_at]
                             [:date-add now (- session-timeout-seconds) :second]]))))

(mu/defn live-session-conditions :- [:sequential :any]
  "The HoneySQL predicates a `core_session` row must satisfy to be *live* — i.e. to still authenticate a request."
  [liveness :- ::session.schema/liveness-params]
  ;; session middleware calls and memoizes this per distinct combo of arguments, so it must be pure: the same
  ;; arguments must give the same result every time. `enable-tenants?`, for one, is passed in rather than derived
  ;; from the current setting value.
  (let [predicates (liveness-predicates liveness)]
    ;; a fixed order, so the compiled SQL is the same for the same inputs
    (into [] (keep predicates) [:not-ended :user-active :tenant-active :not-expired :not-mcp :not-timed-out])))

(mu/defn sign-in-conditions :- [:sequential :any]
  "The [[live-session-conditions]] of a Session that may still sign a request in: when `mfa-required?`, a Session of a
  provider that supports multi-factor authentication must also have passed a second factor."
  [liveness      :- ::session.schema/liveness-params
   mfa-required? :- :boolean]
  (cond-> (live-session-conditions liveness)
    mfa-required? (conj [:or
                         [:not= :session.mfa_auth_identity_id nil]
                         (into [:and]
                               (map (fn [provider]
                                      [:not= :auth_identity.provider [:literal (name provider)]]))
                               mfa-supported-methods)])))

(defn user-info-columns
  "The `:select` columns of the user a request runs as, whose id is `id-column` and whose row is aliased `user-alias`."
  [id-column user-alias]
  (letfn [(column [column-name]
            (keyword (str (name user-alias) "." column-name)))]
    [[id-column :metabase-user-id]
     [(column "is_superuser") :is-superuser?]
     [(column "is_data_analyst") :is-data-analyst?]
     [(column "locale") :user-locale]]))

(defn select-group-manager
  "`query` also selecting whether the user with the id `user-id-column` manages a group, when
  `enable-advanced-permissions?`."
  [query user-id-column enable-advanced-permissions?]
  (cond-> query
    enable-advanced-permissions?
    (-> (sql.helpers/select [:pgm.is_group_manager :is-group-manager?])
        (sql.helpers/left-join [(t2/table-name :model/PermissionsGroupMembership) :pgm]
                               [:and [:= :pgm.user_id user-id-column] [:is :pgm.is_group_manager true]]))))

(mu/defn live-expr :- ::funnysql.schema/expr
  "1 when the `core_session` row is live, 0 when it has ended, whether or not the ending has been recorded yet. 1/0
  rather than a boolean, since MySQL has no boolean type. For a query using [[session-from-and-joins]] or
  [[session-left-joins]]."
  [liveness :- ::session.schema/liveness-params]
  [:case (into [:and] (live-session-conditions liveness)) [:inline 1] :else [:inline 0]])

(ns metabase-enterprise.sso.db
  "Application database queries for the sso module. Every function here is a direct Toucan 2 call with no
  additional logic, so no other namespace in the module runs a query itself."
  (:require
   [metabase.app-db.core :as mdb]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(mu/defn session-user-email-and-source
  "The email and SSO source of the Session with `session-key-hashed`, plus the identifiers the IdP
  used for it, or nil.

  The `saml_*` columns are NULL for non-SAML sessions and for SAML sessions created before we
  started recording them."
  [session-key-hashed :- :string]
  (when-not (string? session-key-hashed)
    (throw (ex-info "session-key-hashed must be a string" {:session-key-hashed session-key-hashed})))
  (t2/query-one {:select [:u.email :u.sso_source :session.saml_session_index
                          :session.saml_name_id :session.saml_name_id_format]
                 :from   [[(t2/table-name :model/User) :u]]
                 :join   [[(t2/table-name :model/Session) :session] [:= :u.id :session.user_id]]
                 :where  [:= :key_hashed session-key-hashed]}))

(mu/defn user-tenant-id :- [:maybe ms/PositiveInt]
  "The id of the Tenant of the User with `user-id`, or nil."
  [user-id :- ms/PositiveInt]
  (t2/select-one-fn :tenant_id :model/User :id user-id))

(mu/defn group-ids-by-name
  "The IDs of the PermissionsGroups named one of `group-names`."
  [group-names :- [:set :string]]
  (when-not (every? string? group-names)
    (throw (ex-info "group names must be strings" {:group-names group-names})))
  (mdb/select-batched-set #(t2/select-pks-set :model/PermissionsGroup :name [:in %]) group-names))

(mu/defn expires-at-clause
  "A HoneySQL form for the database's now plus `seconds`, the expiry the before-insert hook gives a new SsoRelayState."
  [seconds :- ms/PositiveInt]
  [:date-add [:current-timestamp] seconds :second])

(mu/defn insert-relay-state!
  "Insert the SsoRelayState `row`, returning the number inserted."
  [row :- [:map {:closed true}
           [:id           :string]
           [:continue_url [:maybe :string]]
           [:origin       [:maybe :string]]
           [:embedding    :boolean]
           [:expires_at   {:optional true} ms/TemporalInstant]]]
  (when-not (and (string? (:id row))
                 (every? #(or (nil? %) (string? %)) (map row [:continue_url :origin])))
    (throw (ex-info "relay state values must be strings" {:row row})))
  (t2/insert! :model/SsoRelayState row))

(mu/defn unexpired-relay-state
  "The SsoRelayState with `hashed-key` expiring after the database's now, the clock its expiry is set by, or nil."
  [hashed-key :- :string]
  (when-not (string? hashed-key)
    (throw (ex-info "hashed-key must be a string" {:hashed-key hashed-key})))
  (t2/select-one :model/SsoRelayState :id hashed-key :expires_at [:> [:current-timestamp]]))

(mu/defn delete-relay-state!
  "Delete the SsoRelayState with `hashed-key`, returning the number deleted."
  [hashed-key :- :string]
  (when-not (string? hashed-key)
    (throw (ex-info "hashed-key must be a string" {:hashed-key hashed-key})))
  (t2/delete! :model/SsoRelayState :id hashed-key))

(mu/defn delete-relay-states-expired-at!
  "Delete the SsoRelayStates expired at or before `now`, returning the number deleted."
  [now :- ms/TemporalInstant]
  (t2/delete! :model/SsoRelayState :expires_at [:<= now]))

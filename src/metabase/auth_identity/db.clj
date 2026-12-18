(ns ^{:instrument/args true} metabase.auth-identity.db
  "Application database queries for the auth identity module. Every function here is a direct Toucan 2 call with no
  additional logic, so no other namespace in the module runs a query itself (model definitions still use `toucan2.core`)."
  (:require
   [metabase.app-db.core :as mdb]
   [metabase.auth-identity.schema :as auth-identity.schema]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(mu/defn auth-identity
  "The AuthIdentity of the User with `user-id` at `provider`, or nil."
  [user-id  :- ::lib.schema.id/user
   provider :- :string]
  (when-not (string? provider)
    (throw (ex-info "provider must be a string" {:provider provider})))
  (t2/select-one :model/AuthIdentity :user_id (long user-id) :provider provider))

(mu/defn auth-identity-id
  "The id of the AuthIdentity of the User with `user-id` at `provider`, or nil."
  [user-id  :- ::lib.schema.id/user
   provider :- :string]
  (when-not (string? provider)
    (throw (ex-info "provider must be a string" {:provider provider})))
  (t2/select-one-pk :model/AuthIdentity :user_id (long user-id) :provider provider))

(mu/defn auth-identity-expiry
  "The id and expiry of the AuthIdentity of the User with `user-id` at `provider`, or nil."
  [user-id  :- ::lib.schema.id/user
   provider :- :string]
  (when-not (string? provider)
    (throw (ex-info "provider must be a string" {:provider provider})))
  (t2/select-one [:model/AuthIdentity :id :expires_at] :user_id (long user-id) :provider provider))

(mu/defn auth-identity-exists?
  "Whether the User with `user-id` has an AuthIdentity at `provider`."
  [user-id  :- ::lib.schema.id/user
   provider :- :string]
  (when-not (string? provider)
    (throw (ex-info "provider must be a string" {:provider provider})))
  (t2/exists? :model/AuthIdentity :user_id (long user-id) :provider provider))

(mu/defn auth-identity-times-of-users :- [:sequential [:map {:closed true}
                                                       [:user_id      ::lib.schema.id/user]
                                                       [:provider     :string]
                                                       [:created_at   ms/TemporalInstant]
                                                       [:last_used_at [:maybe ms/TemporalInstant]]
                                                       [:confirmed_at [:maybe ms/TemporalInstant]]]]
  "The user id, provider and times of each AuthIdentity of the Users with `user-ids`, without the credentials and the
  metadata."
  [user-ids :- [:set ::lib.schema.id/user]]
  (mdb/select-batched #(t2/select [:model/AuthIdentity :user_id :provider :created_at :last_used_at :confirmed_at]
                                  :user_id [:in %]
                                  {:order-by [[:id :asc]]})
                      user-ids))

(mu/defn user-ids-with-used-password :- [:set ::lib.schema.id/user]
  "The ids among `user-ids` of the Users whose `password` AuthIdentity has been used to log in."
  [user-ids :- [:set ::lib.schema.id/user]]
  (into #{} (mdb/select-batched #(t2/select-fn-set :user_id [:model/AuthIdentity :user_id]
                                                   :user_id      [:in %]
                                                   :provider     "password"
                                                   :last_used_at [:not= nil])
                                user-ids)))

(mu/defn user-ids-with-expired-password-and-no-support-access-grant :- [:set ::lib.schema.id/user]
  "The ids among `user-ids` of the Users whose `password` AuthIdentity expired before `now`, and who have no
  `support-access-grant` AuthIdentity, one statement per partition of the ids."
  [user-ids :- [:set ::lib.schema.id/user]
   now      :- ms/TemporalInstant]
  (let [table (t2/table-name :model/AuthIdentity)]
    (into #{} (mdb/select-batched
               #(t2/select-fn-set :user_id [:model/AuthIdentity :user_id]
                                  {:where [:and
                                           [:in :user_id %]
                                           [:= :provider "password"]
                                           [:< :expires_at now]
                                           [:not [:exists ^:allow-subquery
                                                  {:select [1]
                                                   :from   [[table :sag]]
                                                   :where  [:and
                                                            [:= :sag.user_id (u/qualified-key table :user_id)]
                                                            [:= :sag.provider "support-access-grant"]]}]]]})
               user-ids))))

(mu/defn insert-auth-identity!
  "Insert the AuthIdentity `row`, returning the number inserted."
  [row :- ::auth-identity.schema/auth-identity.create]
  (t2/insert! :model/AuthIdentity row))

(mu/defn select-or-insert-auth-identity! :- ::auth-identity.schema/auth-identity
  "The AuthIdentity of the User with `user-id` at `provider`, inserting one with no credentials when there is none."
  [user-id  :- ::lib.schema.id/user
   provider :- :string]
  (when-not (string? provider)
    (throw (ex-info "provider must be a string" {:provider provider})))
  (mdb/select-or-insert! :model/AuthIdentity {:user_id user-id :provider provider} (constantly {})))

(mu/defn update-auth-identities!
  "Apply each of `rows`, the `:id` of a AuthIdentity and the columns to set, one statement per distinct change, but a
  statement of its own for each row that sets `:credentials`."
  [rows :- [:sequential ::auth-identity.schema/auth-identity.update]]
  (let [{credential-rows true other-rows false} (group-by #(contains? % :credentials) rows)]
    (doseq [{:keys [id] :as row} credential-rows]
      (t2/update! :model/AuthIdentity :id id (dissoc row :id)))
    (mdb/update-grouped! :model/AuthIdentity other-rows)))

(mu/defn touch-auth-identity!
  "Set `last_used_at` of the AuthIdentity with `id` to now, returning the number updated. `id` may be nil (no
  matching AuthIdentity), which updates nothing."
  [id :- [:maybe ms/PositiveInt]]
  (t2/update! :model/AuthIdentity :id id {:last_used_at [:now]}))

(mu/defn auth-identity-ids :- [:sequential ms/PositiveInt]
  "The ids of every AuthIdentity of the User with `user-id` at `provider`."
  [user-id  :- ::lib.schema.id/user
   provider :- :string]
  (when-not (string? provider)
    (throw (ex-info "provider must be a string" {:provider provider})))
  (vec (t2/select-pks-vec :model/AuthIdentity :user_id (long user-id) :provider provider)))

(mu/defn auth-identities-for-users :- [:sequential [:map {:closed true}
                                                    [:id      ms/PositiveInt]
                                                    [:user_id ::lib.schema.id/user]]]
  "The `:id` and `:user_id` of every AuthIdentity at `provider` of the Users with `user-ids`, one statement per
  partition of the ids."
  [user-ids :- [:sequential ::lib.schema.id/user]
   provider :- :string]
  (when-not (string? provider)
    (throw (ex-info "provider must be a string" {:provider provider})))
  (mdb/select-batched #(t2/select [:model/AuthIdentity :id :user_id]
                                  :user_id  [:in %]
                                  :provider provider)
                      user-ids))

(mu/defn user
  "The User with `user-id`, or nil."
  [user-id :- ::lib.schema.id/user]
  (t2/select-one :model/User :id user-id))

(mu/defn user-by-email
  "The User whose email matches `email` case-insensitively, or nil."
  [email :- :string]
  (when-not (string? email)
    (throw (ex-info "email must be a string" {:email email})))
  (t2/select-one :model/User {:where [:= [:lower :email] (u/lower-case-en email)]}))

(mu/defn user-login-columns
  "Return login details for the user with `user-id`, or nil.

  The details include the user's ID, active flag, last login, tenant ID, and type."
  [user-id :- ::lib.schema.id/user]
  (t2/select-one [:model/User :id :is_active :last_login :tenant_id :type] :id (long user-id)))

(mu/defn user-login-columns-by-email
  "Return login details for the user whose email matches `email`, or nil.

  The match is case-insensitive. The details include the user's ID, active flag, last login, tenant ID, and type."
  [email :- :string]
  (when-not (string? email)
    (throw (ex-info "email must be a string" {:email email})))
  (t2/select-one [:model/User :id :is_active :last_login :tenant_id :type] {:where [:= [:lower :email] (u/lower-case-en email)]}))

(mu/defn user-login-status
  "The id, active flag, and last login of the User with `user-id`, or nil."
  [user-id :- ::lib.schema.id/user]
  (t2/select-one [:model/User :id :is_active :last_login] :id user-id))

(mu/defn user-active?
  "Whether the User with `user-id` is active."
  [user-id :- ::lib.schema.id/user]
  (t2/select-one-fn :is_active :model/User :id (long user-id)))

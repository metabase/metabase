(ns ^{:instrument/args true} metabase.oauth-server.db
  "Application database queries for the OAuth server module. Every function here is a direct Toucan 2 call with no
  additional logic, so no other namespace in the module runs a query itself (model definitions still use
  `toucan2.core`)."
  (:require
   [malli.util :as mut]
   [metabase.app-db.core :as mdb]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.oauth-server.schema :as oauth-server.schema]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(defn- client-event-where
  "The `:where` clause for OAuthClientEvents narrowed by `client-id` and/or `event-type`, or nil for no
  narrowing."
  [client-id event-type]
  (let [clauses (cond-> []
                  client-id  (conj [:= :c.client_id client-id])
                  event-type (conj [:= :e.event_type event-type]))]
    (when (seq clauses)
      (into [:and] clauses))))

(mu/defn client-event-count
  "The number of OAuthClientEvents matching `client-id` and/or `event-type` (all of them when both nil)."
  [client-id  :- [:maybe :string]
   event-type :- [:maybe :string]]
  (let [where (client-event-where client-id event-type)]
    (t2/query (cond-> {:select    [[[:count :*] :count]]
                       :from      [[(t2/table-name :model/OAuthClientEvent) :e]]
                       :left-join [[(t2/table-name :model/OAuthClient) :c] [:= :e.oauth_client_id :c.id]]}
                where (assoc :where where)))))

(mu/defn client-events
  "Up to `limit` OAuthClientEvents from `offset` matching `client-id` and/or `event-type` (all of them when
  both nil), newest first, with their client and deciding user."
  [client-id  :- [:maybe :string]
   event-type :- [:maybe :string]
   limit      :- ms/PositiveInt
   offset     :- ms/IntGreaterThanOrEqualToZero]
  (let [where (client-event-where client-id event-type)]
    (t2/query (cond-> {:select     [:e.id :e.oauth_client_id :e.user_id :e.event_type :e.created_at
                                    [:c.client_id :client_id]
                                    [:c.client_name :client_name]
                                    [:c.client_uri :client_uri]
                                    [:c.registration_type :registration_type]
                                    [:c.application_type :application_type]
                                    [:c.redirect_uris :redirect_uris]
                                    [:u.email :user_email]
                                    [:u.first_name :user_first_name]
                                    [:u.last_name :user_last_name]]
                       :from       [[(t2/table-name :model/OAuthClientEvent) :e]]
                       :left-join  [[(t2/table-name :model/OAuthClient) :c] [:= :e.oauth_client_id :c.id]
                                    [(t2/table-name :model/User) :u]    [:= :e.user_id :u.id]]
                       :order-by   [[:e.created_at :desc] [:e.id :desc]]
                       :limit      limit
                       :offset     offset}
                where (assoc :where where)))))

(mu/defn active-user-exists?
  "Whether an active User with `user-id` exists."
  [user-id :- ::lib.schema.id/user]
  (when-not (pos-int? user-id)
    (throw (ex-info "user-id must be a positive integer" {:user-id user-id})))
  (t2/exists? :model/User :id user-id :is_active true))

(mu/defn personal-user?
  "Whether the User with `user-id` is a `:personal` user."
  [user-id :- ::lib.schema.id/user]
  (t2/exists? :model/User :id user-id :type :personal))

(mu/defn active-oauth-client-exists?
  "Whether an OAuthClient with `client-id` exists and has not been revoked."
  [client-id :- :string]
  (when-not (string? client-id)
    (throw (ex-info "client-id must be a string" {:client-id client-id})))
  (t2/exists? :model/OAuthClient :client_id client-id :revoked_at nil))

(mu/defn revoke-access-tokens-for-users!
  "Revoke the unrevoked OAuthAccessTokens of the Users with `user-ids`, returning the number revoked."
  [user-ids :- [:sequential {:min 1} ::lib.schema.id/user]]
  (mdb/sum-batched mdb/update-partition-size #(t2/update! :model/OAuthAccessToken {:user_id [:in %], :revoked_at nil} {:revoked_at [:now]}) user-ids))

(mu/defn revoke-refresh-tokens-for-users!
  "Revoke the unrevoked OAuthRefreshTokens of the Users with `user-ids`, returning the number revoked."
  [user-ids :- [:sequential {:min 1} ::lib.schema.id/user]]
  (mdb/sum-batched mdb/update-partition-size #(t2/update! :model/OAuthRefreshToken {:user_id [:in %], :revoked_at nil} {:revoked_at [:now]}) user-ids))

(def ^:private grant-token-models [:model/OAuthAccessToken :model/OAuthRefreshToken])

(def ^:private grant-clause
  "The `:where` clause for the tokens that make up grants: those of every client but the built-in JWT bearer one, which
  no user consents to. In SQL, so it compares client ids as the rest of the statement does."
  [:not= :client_id oauth-server.schema/jwt-bearer-client-id])

(defn- unexpired-at
  "The `:where` clause for the tokens that have not expired at `now`, the epoch millisecond."
  [now]
  [:or [:= :expiry nil] [:> :expiry now]])

(defn- revocations-in-force
  "The query for the `grant_revoked` OAuthClientEvents of the User `user-id` for the client `client-id` that no later
  `approved` event of theirs for the client follows. Each argument is a value or a column of an enclosing statement. The
  User's grant to the client is revoked while this has a row."
  [user-id client-id]
  ;; Later by id, the insert order, as two events can share a `created_at`.
  ^:allow-subquery
  {:select [:revocation.id]
   :from   [[(t2/table-name :model/OAuthClientEvent) :revocation]]
   :join   [[(t2/table-name :model/OAuthClient) :revoked_client] [:= :revocation.oauth_client_id :revoked_client.id]]
   :where  [:and
            [:= :revocation.user_id user-id]
            [:= :revoked_client.client_id client-id]
            [:= :revocation.event_type "grant_revoked"]
            [:not [:exists ^:allow-subquery {:select [:approval.id]
                                             :from   [[(t2/table-name :model/OAuthClientEvent) :approval]]
                                             :where  [:and
                                                      [:= :approval.oauth_client_id :revocation.oauth_client_id]
                                                      [:= :approval.user_id :revocation.user_id]
                                                      [:= :approval.event_type "approved"]
                                                      [:> :approval.id :revocation.id]]}]]]})

(defn- in-unrevoked-grant
  "The `:where` clause for the rows of the token model `model` whose user has not revoked their grant to its client."
  [model]
  (let [table (name (t2/table-name model))]
    [:not [:exists (revocations-in-force (keyword table "user_id") (keyword table "client_id"))]]))

(mu/defn grant-revoked? :- :boolean
  "Whether the User with `user-id` has revoked their grant to the client `client-id` and not approved the client since."
  [user-id   :- ::lib.schema.id/user
   client-id :- :string]
  (boolean (seq (t2/query (assoc (revocations-in-force user-id client-id) :limit 1)))))

(mu/defn client-approved-by-user? :- :boolean
  "Whether the User with `user-id` has ever approved the client `client-id`."
  [user-id   :- ::lib.schema.id/user
   client-id :- :string]
  (boolean (seq (t2/query {:select [:e.id]
                           :from   [[(t2/table-name :model/OAuthClientEvent) :e]]
                           :join   [[(t2/table-name :model/OAuthClient) :c] [:= :e.oauth_client_id :c.id]]
                           :where  [:and
                                    [:= :e.user_id user-id]
                                    [:= :c.client_id client-id]
                                    [:= :e.event_type "approved"]]
                           :limit  1}))))

(mu/defn live-grant-tokens-of-user :- [:sequential [:map {:closed true}
                                                    [:client_id  :string]
                                                    [:scope      [:sequential :string]]
                                                    [:created_at ms/TemporalInstant]]]
  "The `client_id`, `scope` and `created_at` of the OAuthAccessTokens and OAuthRefreshTokens of the grants of the User
  with `user-id` that are unrevoked and unexpired at `now`, the epoch millisecond, leaving out the grants the User has
  revoked."
  [user-id :- ::lib.schema.id/user
   now     :- ms/PositiveInt]
  (into [] (mapcat #(t2/select [% :client_id :scope :created_at]
                               :user_id user-id :revoked_at nil
                               {:where [:and grant-clause (unexpired-at now) (in-unrevoked-grant %)]}))
        grant-token-models))

(mu/defn oauth-clients-with-client-ids :- [:sequential [:map {:closed true}
                                                        [:client_id     :string]
                                                        [:client_name   [:maybe :string]]
                                                        [:redirect_uris [:sequential :string]]]]
  "The `client_id`, `client_name` and `redirect_uris` of the OAuthClients with `client-ids` that are not revoked."
  [client-ids :- [:sequential :string]]
  (mdb/select-batched #(t2/select [:model/OAuthClient :client_id :client_name :redirect_uris]
                                  :client_id [:in %] :revoked_at nil)
                      client-ids))

(mu/defn latest-approval-times-by-client-id :- [:map-of :string ms/TemporalInstant]
  "The time of the latest `approved` OAuthClientEvent of the User with `user-id`, by the client id of each of the
  OAuthClients with `client-ids` that has one."
  [user-id    :- ::lib.schema.id/user
   client-ids :- [:sequential :string]]
  (mdb/select-batched-map
   #(into {}
          (map (juxt :client_id :approved_at))
          (t2/query {:select   [:c.client_id [[:max :e.created_at] :approved_at]]
                     :from     [[(t2/table-name :model/OAuthClientEvent) :e]]
                     :join     [[(t2/table-name :model/OAuthClient) :c] [:= :e.oauth_client_id :c.id]]
                     :where    [:and
                                [:= :e.user_id user-id]
                                [:= :e.event_type "approved"]
                                [:in :c.client_id %]]
                     :group-by [:c.client_id]}))
   client-ids))

(mu/defn revoke-access-tokens-of-grant! :- ms/IntGreaterThanOrEqualToZero
  "Revoke the unrevoked OAuthAccessTokens of the grant of the User with `user-id` to the client `client-id`, returning
  the number revoked."
  [user-id   :- ::lib.schema.id/user
   client-id :- :string]
  (t2/update! :model/OAuthAccessToken {:user_id user-id, :client_id client-id, :revoked_at nil} {:revoked_at [:now]}))

(mu/defn revoke-refresh-tokens-of-grant! :- ms/IntGreaterThanOrEqualToZero
  "Revoke the unrevoked OAuthRefreshTokens of the grant of the User with `user-id` to the client `client-id`, returning
  the number revoked."
  [user-id   :- ::lib.schema.id/user
   client-id :- :string]
  (t2/update! :model/OAuthRefreshToken {:user_id user-id, :client_id client-id, :revoked_at nil} {:revoked_at [:now]}))

(mu/defn authorization-code-ids-of-grant :- [:sequential ms/PositiveInt]
  "The ids of the OAuthAuthorizationCodes of the User with `user-id` issued to the client `client-id`."
  [user-id   :- ::lib.schema.id/user
   client-id :- :string]
  (vec (t2/select-pks-vec :model/OAuthAuthorizationCode :user_id user-id :client_id client-id)))

(mu/defn authorization-code-ids-of-users :- [:sequential ms/PositiveInt]
  "The ids of every OAuthAuthorizationCode of the Users with `user-ids`."
  [user-ids :- [:sequential {:min 1} ::lib.schema.id/user]]
  (mdb/select-batched #(t2/select-pks-vec :model/OAuthAuthorizationCode :user_id [:in %]) user-ids))

(mu/defn oauth-client-pk
  "The primary key of the OAuthClient with `client-id`, or nil."
  [client-id :- :string]
  (when-not (string? client-id)
    (throw (ex-info "client-id must be a string" {:client-id client-id})))
  (t2/select-one-pk :model/OAuthClient :client_id client-id))

(mu/defn insert-client-event!
  "Insert the OAuthClientEvent `row`, returning the number inserted."
  [row :- (mut/optional-keys ::oauth-server.schema/oauth-client-event.update [:id])]
  (t2/insert! :model/OAuthClientEvent row))

(mu/defn insert-client-events!
  "Insert the OAuthClientEvent `rows`, at most [[mdb/create-partition-size]] per statement, returning the number
  inserted."
  [rows :- [:sequential (mut/optional-keys ::oauth-server.schema/oauth-client-event.update [:id])]]
  (transduce (map #(t2/insert! :model/OAuthClientEvent (vec %))) + 0 (partition-all mdb/create-partition-size rows)))

(mu/defn oauth-client
  "The OAuthClient with `client-id`, or nil."
  [client-id :- :string]
  (when-not (string? client-id)
    (throw (ex-info "client-id must be a string" {:client-id client-id})))
  (t2/select-one :model/OAuthClient :client_id client-id))

(mu/defn insert-oauth-client!
  "Insert the OAuthClient `row`, returning the number inserted."
  [row :- ::oauth-server.schema/oauth-client.create]
  (when-not (every? #(or (nil? %) (string? %))
                    (map row [:client_id :client_secret_hash :client_name :client_uri :logo_uri :registration_access_token_hash]))
    (throw (ex-info "OAuth client values must be strings" {:row row})))
  (t2/insert! :model/OAuthClient row))

(mu/defn set-client-last-used-at!
  "Set `last_used_at` of the OAuthClient with `client-id` to now, returning the number updated."
  [client-id :- :string]
  ;; not `t2/update!`: the model's `:hook/timestamped?` would bump `updated_at`
  (t2/query-one {:update (t2/table-name :model/OAuthClient)
                 :set    {:last_used_at [:now]}
                 :where  [:= :client_id client-id]}))

(mu/defn insert-authorization-code!
  "Insert the OAuthAuthorizationCode `row`, returning the number inserted."
  [row :- (mut/dissoc ::oauth-server.schema/oauth-authorization-code.update :id)]
  (t2/insert! :model/OAuthAuthorizationCode row))

(mu/defn authorization-code
  "The OAuthAuthorizationCode `code`, or nil."
  [code :- :string]
  (when-not (string? code)
    (throw (ex-info "code must be a string" {:code code})))
  (t2/select-one :model/OAuthAuthorizationCode :code code))

(mu/defn lock-authorization-code
  "The OAuthAuthorizationCode `code` locked for update, or nil."
  [code :- :string]
  (when-not (string? code)
    (throw (ex-info "code must be a string" {:code code})))
  (t2/select-one :model/OAuthAuthorizationCode :code code {:for :update}))

(mu/defn authorization-code-ids-with-code :- [:sequential ms/PositiveInt]
  "The ids of every OAuthAuthorizationCode `code`."
  [code :- :string]
  (when-not (string? code)
    (throw (ex-info "code must be a string" {:code code})))
  (vec (t2/select-pks-vec :model/OAuthAuthorizationCode :code code)))

(mu/defn insert-access-token!
  "Insert the OAuthAccessToken `row`, returning the number inserted."
  [row :- (mut/dissoc ::oauth-server.schema/oauth-access-token.update :id)]
  (t2/insert! :model/OAuthAccessToken row))

(mu/defn unrevoked-access-token
  "The OAuthAccessToken `token` if neither it nor its user's grant to its client is revoked, else nil."
  [token :- :string]
  (when-not (string? token)
    (throw (ex-info "token must be a string" {:token token})))
  (t2/select-one :model/OAuthAccessToken :token token :revoked_at nil
                 {:where (in-unrevoked-grant :model/OAuthAccessToken)}))

(mu/defn unrevoked-access-token-client-id :- [:maybe :string]
  "The `client_id` of the OAuthAccessToken with `id` if neither it nor its user's grant to its client is revoked, else
  nil."
  [id :- ms/PositiveInt]
  (t2/select-one-fn :client_id [:model/OAuthAccessToken :client_id] :id id :revoked_at nil
                    {:where (in-unrevoked-grant :model/OAuthAccessToken)}))

(mu/defn insert-refresh-token!
  "Insert the OAuthRefreshToken `row`, returning the number inserted."
  [row :- (mut/dissoc ::oauth-server.schema/oauth-refresh-token.update :id)]
  (t2/insert! :model/OAuthRefreshToken row))

(mu/defn unrevoked-refresh-token
  "The OAuthRefreshToken `token` if neither it nor its user's grant to its client is revoked, else nil."
  [token :- :string]
  (when-not (string? token)
    (throw (ex-info "token must be a string" {:token token})))
  (t2/select-one :model/OAuthRefreshToken :token token :revoked_at nil
                 {:where (in-unrevoked-grant :model/OAuthRefreshToken)}))

(mu/defn revoke-access-token!
  "Revoke the OAuthAccessToken `token`, returning the number revoked."
  [token :- :string]
  (when-not (string? token)
    (throw (ex-info "token must be a string" {:token token})))
  (t2/update! :model/OAuthAccessToken {:token token} {:revoked_at [:now]}))

(mu/defn revoke-refresh-token!
  "Revoke the OAuthRefreshToken `token`, returning the number revoked."
  [token :- :string]
  (when-not (string? token)
    (throw (ex-info "token must be a string" {:token token})))
  (t2/update! :model/OAuthRefreshToken {:token token} {:revoked_at [:now]}))

(mu/defn authorization-code-ids-expired-before :- [:sequential ms/PositiveInt]
  "The ids of the OAuthAuthorizationCodes that expired before `now`."
  [now :- ms/PositiveInt]
  (vec (t2/select-pks-vec :model/OAuthAuthorizationCode :expiry [:< now])))

(mu/defn access-token-ids-expired-before :- [:sequential ms/PositiveInt]
  "The ids of the OAuthAccessTokens that expired before `now`."
  [now :- ms/PositiveInt]
  (vec (t2/select-pks-vec :model/OAuthAccessToken :expiry [:< now])))

(mu/defn revoked-access-token-ids :- [:sequential ms/PositiveInt]
  "The ids of the revoked OAuthAccessTokens."
  []
  (vec (t2/select-pks-vec :model/OAuthAccessToken :revoked_at [:not= nil])))

(mu/defn refresh-token-ids-expired-before :- [:sequential ms/PositiveInt]
  "The ids of the OAuthRefreshTokens that expired before `now`."
  [now :- ms/PositiveInt]
  (vec (t2/select-pks-vec :model/OAuthRefreshToken :expiry [:< now])))

(mu/defn revoked-refresh-token-ids :- [:sequential ms/PositiveInt]
  "The ids of the revoked OAuthRefreshTokens."
  []
  (vec (t2/select-pks-vec :model/OAuthRefreshToken :revoked_at [:not= nil])))

(mu/defn active-clients
  "The id, `client_id` and `client_name` of the OAuthClients among `client-ids` that have not been revoked."
  [client-ids :- [:sequential :string]]
  (mdb/select-batched #(t2/select [:model/OAuthClient :id :client_id :client_name] :client_id [:in %] :revoked_at nil)
                      client-ids))

(mu/defn clients-revoked-by
  "The id, `client_id` and `client_name` of the OAuthClients among `client-ids` that `actor-id` revoked."
  [client-ids :- [:sequential :string]
   actor-id   :- ::lib.schema.id/user]
  (mdb/select-batched #(t2/select [:model/OAuthClient :id :client_id :client_name]
                                  :client_id [:in %] :revoked_by_user_id actor-id)
                      client-ids))

(mu/defn access-token-holders
  "The `client_id` and `user_id` of every unrevoked OAuthAccessToken held by one of `client-ids`, one row per token."
  [client-ids :- [:sequential :string]]
  (mdb/select-batched #(t2/select [:model/OAuthAccessToken :client_id :user_id] :client_id [:in %] :revoked_at nil)
                      client-ids))

(mu/defn refresh-token-holders
  "The `client_id` and `user_id` of every unrevoked OAuthRefreshToken held by one of `client-ids`, one row per token."
  [client-ids :- [:sequential :string]]
  (mdb/select-batched #(t2/select [:model/OAuthRefreshToken :client_id :user_id] :client_id [:in %] :revoked_at nil)
                      client-ids))

(mu/defn mark-clients-revoked!
  "Stamp `revoked_at` and `revoked_by_user_id` on the unrevoked OAuthClients among `client-ids`, returning the number
  stamped."
  [client-ids :- [:sequential :string]
   actor-id   :- ::lib.schema.id/user]
  (mdb/sum-batched mdb/update-partition-size
                   #(t2/update! :model/OAuthClient {:client_id [:in %], :revoked_at nil}
                                {:revoked_at         [:now]
                                 :revoked_by_user_id actor-id})
                   client-ids))

(mu/defn authorization-code-ids-of-clients :- [:sequential ms/PositiveInt]
  "The ids of every OAuthAuthorizationCode of `client-ids`."
  [client-ids :- [:sequential :string]]
  (mdb/select-batched #(t2/select-pks-vec :model/OAuthAuthorizationCode :client_id [:in %]) client-ids))

(mu/defn revoke-access-tokens-for-clients!
  "Revoke the unrevoked OAuthAccessTokens of `client-ids`, returning the number revoked."
  [client-ids :- [:sequential :string]]
  (mdb/sum-batched mdb/update-partition-size
                   #(t2/update! :model/OAuthAccessToken {:client_id [:in %], :revoked_at nil} {:revoked_at [:now]})
                   client-ids))

(mu/defn revoke-refresh-tokens-for-clients!
  "Revoke the unrevoked OAuthRefreshTokens of `client-ids`, returning the number revoked."
  [client-ids :- [:sequential :string]]
  (mdb/sum-batched mdb/update-partition-size
                   #(t2/update! :model/OAuthRefreshToken {:client_id [:in %], :revoked_at nil} {:revoked_at [:now]})
                   client-ids))

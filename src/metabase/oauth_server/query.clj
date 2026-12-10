(ns metabase.oauth-server.query
  "HoneySQL fragments over the OAuth tables, so that no other module names those tables itself."
  (:require
   [toucan2.core :as t2]))

(defn client-from-and-joins
  "`oauth_client` as `c`, left-joined to the admin who revoked it as `revoker`."
  []
  {:from      [[(t2/table-name :model/OAuthClient) :c]]
   :left-join [[(t2/table-name :model/User) :revoker] [:= :c.revoked_by_user_id :revoker.id]]})

(def client-last-used-expr
  "`last_used_at`, coalesced to `created_at` for a client whose bearer token has never authenticated a request."
  [:coalesce :c.last_used_at :c.created_at])

(def client-status-expr
  "A client's status — `active` or `revoked` — derived in SQL from `revoked_at`."
  [:case [:= :c.revoked_at nil] [:literal "active"] :else [:literal "revoked"]])

(defn revocations-in-force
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

(defn grant-unrevoked-expr
  "Whether the User `user-id` has not revoked their grant to the client `client-id`, the arguments of
  [[revocations-in-force]]."
  [user-id client-id]
  [:not [:exists (revocations-in-force user-id client-id)]])

(defn- live-token-aggregate-expr
  [aggregate now-ms]
  ^:allow-subquery {:select [[aggregate]]
                    :from   [[(t2/table-name :model/OAuthAccessToken) :t]]
                    :where  [:and
                             [:= :t.client_id :c.client_id]
                             ;; a token saved after its client was revoked authenticates nothing
                             [:= :c.revoked_at nil]
                             [:= :t.revoked_at nil]
                             [:> :t.expiry now-ms]
                             ;; nor does one saved after its user revoked their grant
                             (grant-unrevoked-expr :t.user_id :t.client_id)]})

(defn live-token-count-expr
  "How many access tokens of the `c` client row still work at `now-ms`."
  [now-ms]
  (live-token-aggregate-expr [:count [:inline 1]] now-ms))

(defn live-token-user-count-expr
  "How many distinct users can still use the `c` client row at `now-ms`: those holding an access token or a refresh
  token of it that is neither revoked nor expired, and who have not revoked their grant to it."
  [now-ms]
  [:+
   (live-token-aggregate-expr [:count [:distinct :t.user_id]] now-ms)
   ;; the users whose only live token is a refresh token, so that nobody is counted twice
   ^:allow-subquery {:select [[[:count [:distinct :r.user_id]]]]
                     :from   [[(t2/table-name :model/OAuthRefreshToken) :r]]
                     :where  [:and
                              [:= :r.client_id :c.client_id]
                              [:= :c.revoked_at nil]
                              [:= :r.revoked_at nil]
                              [:or [:= :r.expiry nil] [:> :r.expiry now-ms]]
                              (grant-unrevoked-expr :r.user_id :r.client_id)
                              [:not [:exists ^:allow-subquery {:select [[[:inline 1]]]
                                                               :from   [[(t2/table-name :model/OAuthAccessToken) :a]]
                                                               :where  [:and
                                                                        [:= :a.client_id :r.client_id]
                                                                        [:= :a.user_id :r.user_id]
                                                                        [:= :a.revoked_at nil]
                                                                        [:> :a.expiry now-ms]]}]]]}])

(defn- live-token-exists-expr
  [table user-id now-ms]
  [:exists ^:allow-subquery {:select [[[:inline 1]]]
                             :from   [[table :ut]]
                             :where  [:and
                                      [:= :ut.client_id :c.client_id]
                                      [:= :c.revoked_at nil]
                                      [:= :ut.user_id user-id]
                                      [:= :ut.revoked_at nil]
                                      [:or [:= :ut.expiry nil] [:> :ut.expiry now-ms]]
                                      (grant-unrevoked-expr :ut.user_id :ut.client_id)]}])

(defn user-holds-token-expr
  "Whether `user-id` can still use the `c` client row at `now-ms`: they hold an access token or a refresh token of it
  that is neither revoked nor expired, and have not revoked their grant to it. The users
  [[live-token-user-count-expr]] counts."
  [user-id now-ms]
  [:or
   (live-token-exists-expr (t2/table-name :model/OAuthAccessToken) user-id now-ms)
   (live-token-exists-expr (t2/table-name :model/OAuthRefreshToken) user-id now-ms)])

(defn- last-approved-expr
  []
  ^:allow-subquery {:select [[[:max :e.created_at]]]
                    :from   [[(t2/table-name :model/OAuthClientEvent) :e]]
                    :where  [:and
                             [:= :e.oauth_client_id :c.id]
                             [:= :e.user_id :u.id]
                             [:= :e.event_type "approved"]]})

(defn- user-live-token-count-expr
  [table now-ms]
  ^:allow-subquery {:select [[[:count [:inline 1]]]]
                    :from   [[table :ut]]
                    :where  [:and
                             [:= :ut.client_id :c.client_id]
                             [:= :ut.user_id :u.id]
                             [:= :ut.revoked_at nil]
                             [:or [:= :ut.expiry nil] [:> :ut.expiry now-ms]]]})

(defn- client-live-token-user-ids
  [table client-id now-ms]
  ^:allow-subquery {:select [:ht.user_id]
                    :from   [[table :ht]]
                    :where  [:and
                             [:= :ht.client_id client-id]
                             [:= :ht.revoked_at nil]
                             [:or [:= :ht.expiry nil] [:> :ht.expiry now-ms]]
                             (grant-unrevoked-expr :ht.user_id :ht.client_id)]})

(defn client-token-holders-query
  "A query for the users who can still use `client-id` at `now-ms`, the users [[live-token-user-count-expr]] counts:
  each with how many live access tokens and live refresh tokens of the client they hold, and their last consent. A
  revoked client has none."
  [client-id now-ms]
  {:select   [[:u.id :id]
              [:u.email :email]
              [:u.first_name :first_name]
              [:u.last_name :last_name]
              [(user-live-token-count-expr (t2/table-name :model/OAuthAccessToken) now-ms) :live_access_tokens]
              [(user-live-token-count-expr (t2/table-name :model/OAuthRefreshToken) now-ms) :live_refresh_tokens]
              [(last-approved-expr) :last_approved_at]]
   :from     [[(t2/table-name :model/User) :u]]
   :join     [[(t2/table-name :model/OAuthClient) :c] [:and [:= :c.client_id client-id] [:= :c.revoked_at nil]]]
   ;; the holders are found from the token tables, so that the user table is not scanned
   :where    [:or
              [:in :u.id (client-live-token-user-ids (t2/table-name :model/OAuthAccessToken) client-id now-ms)]
              [:in :u.id (client-live-token-user-ids (t2/table-name :model/OAuthRefreshToken) client-id now-ms)]]
   :order-by [[:u.email :asc]]})

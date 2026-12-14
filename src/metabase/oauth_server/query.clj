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
  "`last_used_at`, coalesced to `created_at` for a client that has never presented a token."
  [:coalesce :c.last_used_at :c.created_at])

(def client-status-expr
  "A client's status — `active` or `revoked` — derived in SQL from `revoked_at`."
  [:case [:= :c.revoked_at nil] [:literal "active"] :else [:literal "revoked"]])

(defn- live-token-aggregate-expr
  [aggregate now-ms]
  ^:allow-subquery {:select [[aggregate]]
                    :from   [[(t2/table-name :model/OAuthAccessToken) :t]]
                    :where  [:and
                             [:= :t.client_id :c.client_id]
                             [:= :t.revoked_at nil]
                             [:> :t.expiry now-ms]]})

(defn live-token-count-expr
  "How many access tokens of the `c` client row still work at `now-ms`."
  [now-ms]
  (live-token-aggregate-expr [:count [:inline 1]] now-ms))

(defn live-token-user-count-expr
  "How many distinct users hold an access token of the `c` client row that still works at `now-ms`."
  [now-ms]
  (live-token-aggregate-expr [:count [:distinct :t.user_id]] now-ms))

(defn- unrevoked-token-exists-expr
  [table user-id]
  [:exists ^:allow-subquery {:select [[[:inline 1]]]
                             :from   [[table :ut]]
                             :where  [:and
                                      [:= :ut.client_id :c.client_id]
                                      [:= :ut.user_id user-id]
                                      [:= :ut.revoked_at nil]]}])

(defn user-holds-token-expr
  "Whether `user-id` holds an unrevoked access or refresh token on the `c` client row."
  [user-id]
  [:or
   (unrevoked-token-exists-expr (t2/table-name :model/OAuthAccessToken) user-id)
   (unrevoked-token-exists-expr (t2/table-name :model/OAuthRefreshToken) user-id)])
(def ^:private last-approved-expr
  ^:allow-subquery {:select [[[:max :e.created_at]]]
                    :from   [[(t2/table-name :model/OAuthClientEvent) :e]]
                    :where  [:and
                             [:= :e.oauth_client_id :c.id]
                             [:= :e.user_id :u.id]
                             [:= :e.event_type "approved"]]})

(defn client-token-holders-query
  "A query for the users holding a live access token of `client-id` at `now-ms`, with each one's token count and last
  consent."
  [client-id now-ms]
  {:select   [[:u.id :id]
              [:u.email :email]
              [:u.first_name :first_name]
              [:u.last_name :last_name]
              [[:count [:inline 1]] :live_tokens]
              [last-approved-expr :last_approved_at]]
   :from     [[(t2/table-name :model/OAuthAccessToken) :t]]
   :join     [[(t2/table-name :model/OAuthClient) :c] [:= :t.client_id :c.client_id]
              [(t2/table-name :model/User) :u]        [:= :t.user_id :u.id]]
   :where    [:and
              [:= :c.client_id client-id]
              [:= :t.revoked_at nil]
              [:> :t.expiry now-ms]]
   :group-by [:u.id :u.email :u.first_name :u.last_name :c.id]
   :order-by [[:u.email :asc]]})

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

(defn- live-token-aggregate-expr
  [aggregate now-ms]
  ^:allow-subquery {:select [[aggregate]]
                    :from   [[(t2/table-name :model/OAuthAccessToken) :t]]
                    :where  [:and
                             [:= :t.client_id :c.client_id]
                             ;; a token saved after its client was revoked authenticates nothing
                             [:= :c.revoked_at nil]
                             [:= :t.revoked_at nil]
                             [:> :t.expiry now-ms]]})

(defn live-token-count-expr
  "How many access tokens of the `c` client row still work at `now-ms`."
  [now-ms]
  (live-token-aggregate-expr [:count [:inline 1]] now-ms))

(defn live-token-user-count-expr
  "How many distinct users can still use the `c` client row at `now-ms`: those holding an access token or a refresh
  token of it that is neither revoked nor expired."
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
                                      [:or [:= :ut.expiry nil] [:> :ut.expiry now-ms]]]}])

(defn user-holds-token-expr
  "Whether `user-id` can still use the `c` client row at `now-ms`: they hold an access token or a refresh token of it
  that is neither revoked nor expired. The users [[live-token-user-count-expr]] counts."
  [user-id now-ms]
  [:or
   (live-token-exists-expr (t2/table-name :model/OAuthAccessToken) user-id now-ms)
   (live-token-exists-expr (t2/table-name :model/OAuthRefreshToken) user-id now-ms)])

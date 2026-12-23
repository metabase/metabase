(ns metabase.oauth-server.grants
  "A user's grants to OAuth clients. A grant has no row of its own: it is the live access and refresh tokens one user
  holds for one client, other than the JWT bearer client. The user's latest `approved` or `grant_revoked` client event
  for the client says whether the grant is revoked; while it is, every token of the grant is refused."
  (:require
   [metabase.events.core :as events]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.oauth-server.db :as oauth-server.db]
   [metabase.oauth-server.models.oauth-access-token :as oauth-access-token]
   [metabase.oauth-server.models.oauth-authorization-code :as oauth-authorization-code]
   [metabase.oauth-server.models.oauth-client-event :as client-event]
   [metabase.oauth-server.models.oauth-refresh-token :as oauth-refresh-token]
   [metabase.oauth-server.schema :as oauth-server.schema]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(mr/def ::grant
  "One client a user has a grant to: its client id, name and registered redirect URIs, the union of the scopes of the
  live tokens, and when the user connected it."
  [:map {:closed true}
   [:client_id     :string]
   [:client_name   [:maybe :string]]
   [:redirect_uris [:maybe [:sequential :string]]]
   [:scopes        [:set :string]]
   [:connected_at  ms/TemporalInstant]])

(mr/def ::revocation
  "What revoking a grant did: `:revoked` is 1 when this call revoked the grant and 0 when there was none to revoke."
  [:map {:closed true}
   [:revoked [:enum 0 1]]])

(defn- connected-at
  "When the user connected the client of `tokens`: their latest approval, else the creation of the oldest token."
  [approved-at tokens]
  (or approved-at (first (sort (map :created_at tokens)))))

(mu/defn grants-for-user :- [:sequential ::grant]
  "The grants of the User with `user-id`, most recently connected first."
  [user-id :- ::lib.schema.id/user]
  (let [client-id->tokens (group-by :client_id (oauth-server.db/live-grant-tokens-of-user user-id (u/now-epoch-ms)))
        client-ids        (vec (keys client-id->tokens))
        approvals         (oauth-server.db/latest-approval-times-by-client-id user-id client-ids)]
    (->> (oauth-server.db/oauth-clients-with-client-ids client-ids)
         (map (fn [{:keys [client_id client_name redirect_uris]}]
                (let [tokens (client-id->tokens client_id)]
                  {:client_id     client_id
                   :client_name   client_name
                   :redirect_uris redirect_uris
                   :scopes        (into (sorted-set) (mapcat :scope) tokens)
                   :connected_at  (connected-at (approvals client_id) tokens)})))
         (sort-by (juxt :connected_at :client_id) #(compare %2 %1))
         vec)))

(defn- revoke-tokens!
  "Revoke the unrevoked refresh and access tokens of the grant of the User with `user-id` to `client-id`, returning the
  number revoked."
  [user-id client-id]
  (+ (oauth-refresh-token/revoke-oauth-refresh-tokens-of-grant! user-id client-id)
     (oauth-access-token/revoke-oauth-access-tokens-of-grant! user-id client-id)))

(defn- revoke-grant!
  "Revoke the grant of the User with `user-id` to the client `client-id`: revoke its tokens, delete its authorization
  codes, and record and publish the revoke when the grant was not revoked already. Returns whether this call revoked it."
  [user-id client-id]
  ;; The event and the writes commit together, so from then on the token lookups refuse every token of the grant, also
  ;; one that a refresh or code exchange which read its token or code before the commit writes after it.
  (t2/with-transaction [_conn]
    (let [revoked-before? (oauth-server.db/grant-revoked? user-id client-id)
          code-ids        (oauth-server.db/authorization-code-ids-of-grant user-id client-id)
          tokens-revoked  (revoke-tokens! user-id client-id)
          ;; An approval counts with nothing found: a first code exchange deletes its code before it writes its tokens,
          ;; so a revoke between the two finds neither.
          revoked-now?    (and (not revoked-before?)
                               (or (pos? (+ tokens-revoked (count code-ids)))
                                   (oauth-server.db/client-approved-by-user? user-id client-id)))]
      (oauth-authorization-code/delete-oauth-authorization-codes! code-ids)
      (when revoked-now?
        (client-event/record-grant-revocation! user-id client-id)
        (events/publish-event! :event/oauth-grant-revoked {:user-id user-id, :details {:client-id client-id}}))
      revoked-now?)))

(mu/defn revoke-grant-for-user! :- ::revocation
  "Revoke the grant of the User with `user-id` to the client `client-id`. Its tokens stop working until the user
  approves the client again. Revokes nothing for an unknown client, the JWT bearer client, or a grant that the user does
  not have or has already revoked."
  [user-id   :- ::lib.schema.id/user
   client-id :- :string]
  ;; The app DB may match `client-id` however it compares strings, so the checks, the log and the audit event use the
  ;; stored one.
  (let [stored-client-id (:client_id (oauth-server.db/oauth-client client-id))]
    (if (or (nil? stored-client-id) (= oauth-server.schema/jwt-bearer-client-id stored-client-id))
      {:revoked 0}
      (let [revoked? (revoke-grant! user-id stored-client-id)]
        (when revoked?
          (log/infof "User %s revoked their OAuth grant to client %s" user-id stored-client-id))
        {:revoked (if revoked? 1 0)}))))

(mu/defn approve-grant!
  "Record that the User with `user-id` approved the client `client-id`. When they had revoked their grant to it, first
  revoke every token of that grant, so no token a refresh wrote during the revoke works again."
  [user-id   :- ::lib.schema.id/user
   client-id :- :string]
  ;; They commit together, so no request sees the grant approved while its old tokens are still unrevoked.
  (t2/with-transaction [_conn]
    (when (oauth-server.db/grant-revoked? user-id client-id)
      (revoke-tokens! user-id client-id))
    (client-event/record-approval! user-id client-id)))

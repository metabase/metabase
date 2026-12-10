(ns metabase.oauth-server.models.oauth-client
  (:require
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.app-db.core :as app-db]
   [metabase.events.core :as events]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.interface :as mi]
   [metabase.oauth-server.db :as oauth-server.db]
   [metabase.oauth-server.models.oauth-access-token :as oauth-access-token]
   [metabase.oauth-server.models.oauth-authorization-code :as oauth-authorization-code]
   [metabase.oauth-server.models.oauth-client-event :as oauth-client-event]
   [metabase.oauth-server.models.oauth-refresh-token :as oauth-refresh-token]
   [metabase.oauth-server.schema :as oauth-server.schema]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(methodical/defmethod t2/table-name :model/OAuthClient [_model] :oauth_client)

(doto :model/OAuthClient
  (derive :metabase/model)
  (derive :hook/timestamped?))

(t2/deftransforms :model/OAuthClient
  {:redirect_uris  mi/transform-json
   :grant_types    mi/transform-json
   :response_types mi/transform-json
   :scopes         mi/transform-json
   :contacts       mi/transform-json})

;;; ---------------------------------------------------- Writes ------------------------------------------------------

(mu/defn create-oauth-client!
  "Insert the OAuthClient `row`, returning the number inserted."
  [row :- ::oauth-server.schema/oauth-client.create]
  (oauth-server.db/insert-oauth-client! row))

(mu/defn update-oauth-clients! :- :nil
  "Apply `updates`, each the primary key of an OAuthClient and the columns to set, in one transaction."
  [updates :- [:sequential ::oauth-server.schema/oauth-client.update]]
  (app-db/update-batched! :model/OAuthClient updates {}))

(mu/defn revoke-oauth-clients!
  "Stamp `revoked_at` and `revoked_by_user_id` on the unrevoked OAuthClients among `client-ids`, as `actor-id`,
  returning the number revoked."
  [client-ids :- [:sequential :string]
   actor-id   :- ::lib.schema.id/user]
  (oauth-server.db/mark-clients-revoked! client-ids actor-id))

(mu/defn set-oauth-client-last-used-at!
  "Set `last_used_at` of the OAuthClient with `client-id` to now, returning the number updated."
  [client-id :- :string]
  (oauth-server.db/set-client-last-used-at! client-id))

(def ^:private empty-revocation
  {:revoked 0, :tokens-revoked 0, :user-ids [], :clients []})

(defn- token-holders
  [client-ids]
  (into (oauth-server.db/access-token-holders client-ids)
        (oauth-server.db/refresh-token-holders client-ids)))

(defn- revocation-report
  [clients tokens revoked stamped]
  (let [by-client (group-by :client_id tokens)]
    {:revoked        revoked
     :tokens-revoked stamped
     :user-ids       (vec (distinct (keep :user_id tokens)))
     :clients        (mapv (fn [{:keys [id client_id client_name]}]
                             (let [held (get by-client client_id)]
                               {:id             id
                                :client-id      client_id
                                :client-name    client_name
                                :tokens-revoked (count held)
                                :user-ids       (vec (distinct (keep :user_id held)))}))
                           clients)}))

(defn- end-client-grants!
  [client-ids]
  (oauth-authorization-code/delete-oauth-authorization-codes!
   (oauth-server.db/authorization-code-ids-of-clients client-ids))
  (+ (oauth-access-token/revoke-oauth-access-tokens-for-clients! client-ids)
     (oauth-refresh-token/revoke-oauth-refresh-tokens-for-clients! client-ids)))

(defn- publish-revocations!
  [clients actor-id]
  (events/publish-event! :event/oauth-client-revoked
                         {:user-id actor-id
                          :objects (for [client clients]
                                     {:id      (:id client)
                                      :details {:client_id      (:client-id client)
                                                :client_name    (:client-name client)
                                                :tokens_revoked (:tokens-revoked client)
                                                :user_ids       (:user-ids client)}})}))

(defn- end-revoked-clients!
  [clients tokens revoked actor-id]
  (let [stamped (end-client-grants! (mapv :client_id clients))
        report  (revocation-report clients tokens revoked stamped)]
    (oauth-client-event/record-revocations! (mapv :id clients) actor-id)
    (publish-revocations! (:clients report) actor-id)
    report))

(defn- revoke-matched-clients!
  [clients actor-id]
  (let [ids     (mapv :client_id clients)
        ;; read before `end-client-grants!`, which takes the token rows out of `revoked_at nil`
        tokens  (token-holders ids)
        revoked (revoke-oauth-clients! ids actor-id)]
    (if (= revoked (count clients))
      (end-revoked-clients! clients tokens revoked actor-id)
      (do
        (log/infof "Revoke matched %d OAuth client(s) but revoked %d; the rest were revoked in between"
                   (count clients) revoked)
        ;; Report and record the clients this actor stamped. Note that this may result in multiple audit log
        ;; entries for a single stamp in the case of concurrent requests by a single user - but that's ok, fixing
        ;; this isn't really worth the extra machinery.
        (let [mine (oauth-server.db/clients-revoked-by ids actor-id)]
          (if (empty? mine)
            empty-revocation
            (end-revoked-clients! mine (filter (comp (set (map :client_id mine)) :client_id) tokens)
                                  revoked actor-id)))))))

(mu/defn revoke-clients! :- ::oauth-server.schema/client-revocation
  "Revoke the active clients among `client-ids` as `actor-id`, in one transaction: stamp the client rows, delete their
  pending authorization codes, revoke their access and refresh tokens, and record a `revoked` event for each client.
  Unknown and already-revoked ids are ignored; a static client's id is revoked like any other. Returns `:revoked`
  (clients stamped), `:tokens-revoked` (token rows stamped, expired ones included), `:user-ids` of the token holders,
  and per-client `:clients`."
  [client-ids :- [:sequential :string]
   actor-id   :- ::lib.schema.id/user]
  (t2/with-transaction [_conn]
    (let [clients (when (seq client-ids)
                    (oauth-server.db/active-clients client-ids))]
      (if (empty? clients)
        empty-revocation
        (revoke-matched-clients! clients actor-id)))))

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/OAuthClient [_model]
  {:skip? false})

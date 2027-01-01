(ns metabase.oauth-server.models.oauth-client-event
  "Append-only audit trail for the OAuth dynamic client registration (DCR) lifecycle.

   A `registered` event is recorded when a client registers via `POST /oauth/register` (which is
   unauthenticated, so it has no `user_id`). A separate `approved` or `denied` event is recorded for
   each decision a user makes via `POST /oauth/authorize/decision`, stamped with the deciding user's
   `user_id`. A `grant_revoked` event is recorded when a user revokes their own grant to a client. A `revoked` event
   is recorded when an admin revokes the client, stamped with that admin's `user_id`.

   The `grant_revoked` and `approved` rows are not only history: a user's latest of them for a client decides whether
   that grant's tokens work (`oauth-server.query/revocations-in-force`), so no retention or cleanup job may delete them."
  (:require
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.oauth-server.db :as oauth-server.db]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(methodical/defmethod t2/table-name :model/OAuthClientEvent [_model] :oauth_client_event)

(doto :model/OAuthClientEvent
  (derive :metabase/model))

(defn- client-pk
  "Look up the numeric `oauth_client.id` primary key for the given OAuth `client-id` (UUID)."
  [client-id]
  (oauth-server.db/oauth-client-pk client-id))

;;; ---------------------------------------------------- Writes ------------------------------------------------------

(defn- record-event!
  "Record an `event-type` event for `client-id` (the OAuth UUID), made by `user-id` when a user made it. No-op (with a
  warning) if the client row cannot be found."
  [user-id client-id event-type]
  (if-let [oauth-client-id (client-pk client-id)]
    (oauth-server.db/insert-client-event! (cond-> {:oauth_client_id oauth-client-id, :event_type event-type}
                                            user-id (assoc :user_id user-id)))
    (log/warnf "Cannot record OAuth %s event: no client found for client_id %s" event-type client-id)))

(mu/defn record-registration!
  "Record a `registered` event for the freshly-registered client identified by `client-id` (the OAuth UUID)."
  [client-id :- :string]
  (record-event! nil client-id "registered"))

(mu/defn record-approval!
  "Record an `approved` event for `client-id` (the OAuth UUID), approved by `user-id`. It records only the event: an
  approval goes through [[metabase.oauth-server.grants/approve-grant!]]."
  [user-id   :- ::lib.schema.id/user
   client-id :- :string]
  (record-event! user-id client-id "approved"))

(mu/defn record-denial!
  "Record a `denied` event for `client-id` (the OAuth UUID), denied by `user-id`."
  [user-id   :- ::lib.schema.id/user
   client-id :- :string]
  (record-event! user-id client-id "denied"))

(mu/defn record-grant-revocation!
  "Record a `grant_revoked` event for `client-id` (the OAuth UUID), the User `user-id` revoking their own grant."
  [user-id   :- ::lib.schema.id/user
   client-id :- :string]
  (record-event! user-id client-id "grant_revoked"))

(mu/defn record-revocations!
  "Record a `revoked` event for each OAuthClient with a primary key in `oauth-client-ids`, revoked by `user-id`."
  [oauth-client-ids :- [:sequential ms/PositiveInt]
   user-id          :- ::lib.schema.id/user]
  (when (seq oauth-client-ids)
    (oauth-server.db/insert-client-events! (mapv (fn [oauth-client-id]
                                                   {:oauth_client_id oauth-client-id
                                                    :user_id         user-id
                                                    :event_type      "revoked"})
                                                 oauth-client-ids))))

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/OAuthClientEvent [_model]
  {:skip? false})

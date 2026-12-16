(ns metabase.notification.api.unsubscribe
  "Unauthenticated `/api/notification/unsubscribe` endpoints to allow non-logged-in people to unsubscribe from
  Alerts/DashboardNotifications, by notification handler or by the id of the Pulse a DashboardNotification came from."
  (:require
   [medley.core :as m]
   [metabase.api.macros :as api.macros]
   [metabase.channel.email.messages :as messages]
   [metabase.config.core :as config]
   [metabase.events.core :as events]
   [metabase.notification.db :as notification.db]
   [metabase.notification.models :as models.notification]
   [metabase.request.core :as request]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli.schema :as ms]
   [throttle.core :as throttle]
   [toucan2.core :as t2]))

(def ^:private throttling-disabled? (config/config-bool :mb-disable-session-throttle))

(def ^:private unsubscribe-throttler (throttle/make-throttler :notification-unsubscribe, :attempts-threshold 50))

(def ^:private undo-token-audience "notification-unsubscribe-undo")

(defn- check-throttle! [request]
  (when-not throttling-disabled?
    (throttle/check unsubscribe-throttler (request/ip-address request))))

(defn- notification-name-by-handler-id
  [notification-handler-id]
  (let [notification (t2/hydrate (notification.db/notification-for-handler notification-handler-id) :payload)]
    (case (:payload_type notification)
      ;; use the card name
      :notification/card (->> notification :payload :card_id notification.db/card-name)
      ;; use the dashboard name
      :notification/dashboard (->> notification :payload :dashboard_id notification.db/dashboard-name)
      (name (:payload_type notification)))))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
(defn- unsubscribe-by-handler!
  "Delete the raw-value recipient `email` of the handler `handler-id`, returning the ids of the handlers that lost it."
  [handler-id email]
  (t2/with-transaction [_conn]
    (let [recipients         (notification.db/raw-value-recipients-for-handler handler-id)
          matching-recipient (m/find-first #(= email (-> % :details :value)) recipients)]
      (if matching-recipient
        (models.notification/delete-notification-recipients! [(:id matching-recipient)])
        (throw (ex-info (tru "Email doesn''t exist.") {:status-code 400})))))
  [handler-id])

(defn- unsubscribe-by-pulse-id!
  "Delete the raw-value recipient `email` from the email handlers of every Notification migrated from the Pulse
  `pulse-id`, returning the ids of the handlers that lost it."
  [pulse-id email]
  (t2/with-transaction [_conn]
    (let [notification-ids (notification.db/notification-ids-for-legacy-pulse pulse-id)]
      (when (empty? notification-ids)
        (throw (ex-info (tru "Not found.") {:status-code 404})))
      (let [handler-ids (->> (notification.db/handlers-for-notifications (vec notification-ids))
                             (filter #(= :channel/email (:channel_type %)))
                             (mapv :id))
            matching    (->> (notification.db/recipients-for-handlers handler-ids)
                             (filter #(and (= :notification-recipient/raw-value (:type %))
                                           (= email (-> % :details :value)))))]
        (when (empty? matching)
          (throw (ex-info (tru "Email doesn''t exist.") {:status-code 400})))
        (models.notification/delete-notification-recipients! (mapv :id matching))
        (vec (sort (distinct (map :notification_handler_id matching))))))))

#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :post "/"
  "Allow non-users to unsubscribe from notifications, with the hash given through email. Takes the id of the
  notification handler, or the id of the Pulse that an old email link was built from, but not both."
  [_route-params
   _query-params
   {:keys [email hash notification-handler-id pulse-id]} :- [:map {:closed true}
                                                             [:notification-handler-id {:optional true} ms/PositiveInt]
                                                             [:pulse-id                {:optional true} ms/PositiveInt]
                                                             [:email                   :string]
                                                             [:hash                    :string]]
   request]
  (check-throttle! request)
  (when-not (= 1 (count (filter some? [notification-handler-id pulse-id])))
    (throw (ex-info (tru "Provide exactly one of notification-handler-id and pulse-id.") {:status-code 400})))
  (when (not= hash (if pulse-id
                     (messages/generate-pulse-unsubscribe-hash pulse-id email)
                     (messages/generate-notification-unsubscribe-hash notification-handler-id email)))
    (throw (ex-info (tru "Invalid hash.") {:status-code 400})))
  (let [handler-ids (if pulse-id
                      (unsubscribe-by-pulse-id! pulse-id email)
                      (unsubscribe-by-handler! notification-handler-id email))
        first-id    (first handler-ids)]
    (doseq [handler-id handler-ids]
      (events/publish-event! :event/notification-unsubscribe-ex
                             {:details (cond-> {:email email}
                                         pulse-id (assoc :legacy_pulse_id pulse-id))
                              :object  {:id handler-id}}))
    {:status     :success
     :title      (notification-name-by-handler-id first-id)
     :undo_token (if pulse-id
                   (messages/unsubscribe-undo-token undo-token-audience first-id email handler-ids)
                   (messages/unsubscribe-undo-token undo-token-audience first-id email))}))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :post "/undo"
  "Restore a notification recipient using the token returned by a successful unsubscribe."
  [_route-params
   _query-params
   {undo-token :undo_token} :- [:map {:closed true} [:undo_token :string]]
   request]
  (check-throttle! request)
  (let [{:keys [email handler_ids] notification-handler-id :id} (messages/unsubscribe-undo-claims undo-token-audience undo-token)
        handler-ids (vec (or handler_ids [notification-handler-id]))
        restored    (t2/with-transaction [_conn]
                      (let [existing  (filterv (partial contains? (notification.db/existing-handler-ids handler-ids)) handler-ids)
                            _         (when (empty? existing)
                                        (throw (ex-info (tru "Not found.") {:status-code 404})))
                            has-email (into #{} (comp (filter #(and (= :notification-recipient/raw-value (:type %))
                                                                    (= email (-> % :details :value))))
                                                      (map :notification_handler_id))
                                            (notification.db/recipients-for-handlers existing))
                            restored  (into [] (remove has-email) existing)]
                        (when (empty? restored)
                          (throw (ex-info (tru "Email already exist.") {:status-code 400})))
                        (models.notification/create-notification-recipients!
                         (mapv (fn [handler-id] {:type                    :notification-recipient/raw-value
                                                 :details                 {:value email}
                                                 :notification_handler_id handler-id})
                               restored))
                        restored))]
    (doseq [handler-id restored]
      (events/publish-event! :event/notification-unsubscribe-undo-ex {:details {:email email}
                                                                      :object  {:id handler-id}}))
    {:status :success :title (notification-name-by-handler-id (first restored))}))

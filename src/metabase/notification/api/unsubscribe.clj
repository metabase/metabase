(ns metabase.notification.api.unsubscribe
  "Unauthenticated `/api/notification/unsubscribe` endpoints to allow non-logged-in people to unsubscribe from
  Alerts/DashboardNotifications."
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
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :post "/"
  "Allow non-users to unsubscribe from notifications, with the hash given through email."
  [_route-params
   _query-params
   {:keys [email hash notification-handler-id]} :- [:map {:closed true}
                                                    [:notification-handler-id ms/PositiveInt]
                                                    [:email                   :string]
                                                    [:hash                    :string]]
   request]
  (check-throttle! request)
  (when (not= hash (messages/generate-notification-unsubscribe-hash notification-handler-id email))
    (throw (ex-info (tru "Invalid hash.") {:status-code 400})))
  (t2/with-transaction [_conn]
    (let [recipients (notification.db/raw-value-recipients-for-handler notification-handler-id)
          matching-recipient (m/find-first #(= email (-> % :details :value)) recipients)]
      (if matching-recipient
        (models.notification/delete-notification-recipients! [(:id matching-recipient)])
        (throw (ex-info (tru "Email doesn''t exist.") {:status-code 400})))))
  (events/publish-event! :event/notification-unsubscribe-ex {:details {:email email}
                                                             :object {:id notification-handler-id}})
  {:status     :success
   :title      (notification-name-by-handler-id notification-handler-id)
   :undo_token (messages/unsubscribe-undo-token undo-token-audience notification-handler-id email)})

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
  (let [{:keys [email] notification-handler-id :id} (messages/unsubscribe-undo-claims undo-token-audience undo-token)]
    (t2/with-transaction [_conn]
      (let [recipients         (notification.db/raw-value-recipients-for-handler notification-handler-id)
            matching-recipient (m/find-first #(= email (-> % :details :value)) recipients)]
        (if-not matching-recipient
          (models.notification/create-notification-recipients! [{:type                    :notification-recipient/raw-value
                                                                 :details                 {:value email}
                                                                 :notification_handler_id notification-handler-id}])
          (throw (ex-info (tru "Email already exist.") {:status-code 400})))))
    (events/publish-event! :event/notification-unsubscribe-undo-ex {:details {:email email}
                                                                    :object {:id notification-handler-id}})
    {:status :success :title (notification-name-by-handler-id notification-handler-id)}))

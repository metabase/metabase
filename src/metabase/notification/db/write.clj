(ns metabase.notification.db.write
  "Writes of notification rows. Each function is a gate: it takes only a sealed value of its type."
  (:require
   [metabase.models.util.spec-update :as models.u.spec-update]
   [metabase.notification.db :as notification.db]
   [metabase.notification.models :as models]
   [metabase.notification.write :as notification.write]
   [metabase.util.recognitum :as u.rec]
   [metabase.util.recognitum.malli :as mrec]
   [toucan2.core :as t2])
  (:import
   (metabase.notification.models NotificationRow StoredNotification)
   (metabase.notification.write RecipientRestore)))

(set! *warn-on-reflection* true)

(mrec/defn create-notification!
  "Insert the stored notification `stored`, and return the new Notification."
  [stored :- StoredNotification]
  (t2/with-transaction [_conn]
    (let [payload-id      (some->> (::models/payload stored) u.rec/row-columns (t2/insert-returning-pk! :model/NotificationCard))
          instance        (t2/insert-returning-instance! :model/Notification
                                                         (cond-> (u.rec/row-columns (::models/notification stored))
                                                           payload-id (assoc :payload_id payload-id)))
          notification-id (:id instance)]
      (when-let [subscriptions (seq (::models/subscriptions stored))]
        (t2/insert! :model/NotificationSubscription (map #(assoc (u.rec/row-columns %) :notification_id notification-id) subscriptions)))
      (doseq [{::models/keys [handler recipients template]} (::models/handlers stored)]
        (let [handler-id (t2/insert-returning-pk! :model/NotificationHandler
                                                  (cond-> (assoc (u.rec/row-columns handler) :notification_id notification-id)
                                                    template (assoc :template_id (notification.db/insert-channel-template! template))))]
          (when (seq recipients)
            (t2/insert! :model/NotificationRecipient (map #(assoc (u.rec/row-columns %) :notification_handler_id handler-id) recipients)))))
      instance)))

(mrec/defn update-notification!
  "Write the stored notification `stored` over `existing-notification`, a hydrated notification. Rows of
  `existing-notification` that `stored` does not hold, by id, are deleted."
  [existing-notification stored :- StoredNotification]
  (models.u.spec-update/do-update! existing-notification (models/stored-notification->map stored) models/notification-update-spec))

(mrec/defn insert-recipient!
  "Insert the recipient that the sealed `restore` adds into the NotificationHandler with `handler-id`."
  [restore :- RecipientRestore handler-id]
  (t2/insert! :model/NotificationRecipient
              (assoc (u.rec/row-columns (notification.write/restored-recipient restore)) :notification_handler_id handler-id)))

(mrec/defn update-creators!
  "Write the `creator_id` of each Notification row value in `notifications` to the row with its id."
  [notifications :- [:sequential NotificationRow]]
  (doseq [[creator-id rows] (group-by ::models/creator_id notifications)]
    (t2/update! :model/Notification :id [:in (mapv ::models/id rows)] {:creator_id creator-id})))

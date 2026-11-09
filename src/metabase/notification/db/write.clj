(ns metabase.notification.db.write
  "Writes of notifications. Each function is a gate: it takes only sealed values of a recognitum type, and writes the
  rows they hold."
  (:require
   [metabase.models.util.spec-update :as models.u.spec-update]
   [metabase.notification.db :as notification.db]
   [metabase.notification.models :as models]
   [metabase.notification.write :as notification.write]
   [metabase.util.recognitum.malli :as mrec]
   [toucan2.core :as t2])
  (:import
   (metabase.notification.models StoredNotification)
   (metabase.notification.write CreatorChange RecipientRestore)))

(set! *warn-on-reflection* true)

(defn- columns
  "The columns of `row`, a row of a stored notification, without its id and the rows it nests: those of an insert."
  [row & nested]
  (apply dissoc row :id nested))

(mrec/defn create-notification!
  "Insert the stored notification `stored`, and return the new Notification."
  [stored :- StoredNotification]
  (t2/with-transaction [_conn]
    (let [{:keys [payload subscriptions handlers] :as notification} (models/stored-notification->map stored)
          payload-id      (some->> payload columns (t2/insert-returning-pk! :model/NotificationCard))
          instance        (t2/insert-returning-instance! :model/Notification
                                                         (cond-> (columns notification :payload :subscriptions :handlers)
                                                           payload-id (assoc :payload_id payload-id)))
          notification-id (:id instance)]
      (when (seq subscriptions)
        (t2/insert! :model/NotificationSubscription (map #(assoc (columns %) :notification_id notification-id) subscriptions)))
      (doseq [{:keys [recipients template] :as handler} handlers]
        (let [handler-id (t2/insert-returning-pk! :model/NotificationHandler
                                                  (cond-> (assoc (columns handler :recipients :template :channel) :notification_id notification-id)
                                                    template (assoc :template_id (notification.db/insert-channel-template! template))))]
          (when (seq recipients)
            (t2/insert! :model/NotificationRecipient (map #(assoc (columns %) :notification_handler_id handler-id) recipients)))))
      instance)))

(mrec/defn update-notification!
  "Write the stored notification `stored` over `existing-notification`, a hydrated notification. Rows of
  `existing-notification` that `stored` does not hold, by id, are deleted."
  [existing-notification stored :- StoredNotification]
  (models.u.spec-update/do-update! existing-notification (models/stored-notification->map stored) models/notification-update-spec))

(mrec/defn insert-recipient!
  "Insert the raw email recipient that the sealed `restore` adds into the NotificationHandler with `handler-id`."
  [restore :- RecipientRestore handler-id]
  (t2/insert! :model/NotificationRecipient
              {:type                    :notification-recipient/raw-value
               :details                 {:value (::notification.write/email restore)}
               :notification_handler_id handler-id}))

(mrec/defn update-creators!
  "Write the creator of each change in `changes` to its Notification."
  [changes :- [:sequential CreatorChange]]
  (doseq [[creator-id changes] (group-by ::notification.write/creator_id changes)]
    (t2/update! :model/Notification :id [:in (mapv ::notification.write/id changes)] {:creator_id creator-id})))

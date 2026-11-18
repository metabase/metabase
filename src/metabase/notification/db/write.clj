(ns metabase.notification.db.write
  "Writes of notifications: [[u.rec/Write]] extended to the notification write types. Write a value with
  [[u.rec/write!]]."
  (:require
   [metabase.events.core :as events]
   [metabase.models.util.spec-update :as models.u.spec-update]
   [metabase.notification.db :as notification.db]
   [metabase.notification.models :as models]
   [metabase.notification.stored :as stored]
   [metabase.notification.write :as notification.write]
   [metabase.util.recognitum :as u.rec]
   [metabase.util.recognitum.toucan]
   [toucan2.core :as t2])
  (:import
   (metabase.notification.write CreatorChanges NotificationWrite RecipientRestore SystemNotification)))

(set! *warn-on-reflection* true)

(doseq [model [:model/Notification :model/NotificationCard :model/NotificationSubscription
               :model/NotificationHandler :model/NotificationRecipient]]
  (u.rec/proven-model! model NotificationWrite))
(doseq [model [:model/Notification :model/NotificationSubscription :model/NotificationHandler
               :model/NotificationRecipient]]
  (u.rec/proven-model! model SystemNotification))
(u.rec/proven-model! :model/NotificationRecipient RecipientRestore)
(u.rec/proven-model! :model/Notification CreatorChanges)

(defn- insert-rows!
  "Insert the stored notification `stored`, and return the new Notification."
  [stored]
  (events/with-batched-events
    (let [{:keys [payload subscriptions handlers] :as notification} (stored/stored-notification->map stored)
          payload-id      (some->> payload u.rec/insert-columns (t2/insert-returning-pk! :model/NotificationCard))
          instance        (t2/insert-returning-instance!
                           :model/Notification
                           (cond-> (u.rec/insert-columns notification :payload :subscriptions :handlers)
                             payload-id (assoc :payload_id payload-id)))
          notification-id (:id instance)]
      (when (seq subscriptions)
        (t2/insert! :model/NotificationSubscription
                    (map #(assoc (u.rec/insert-columns %) :notification_id notification-id) subscriptions)))
      (doseq [{:keys [recipients template] :as handler} handlers]
        (let [handler-id (t2/insert-returning-pk!
                          :model/NotificationHandler
                          (cond-> (assoc (u.rec/insert-columns handler :recipients :template :channel)
                                         :notification_id notification-id)
                            template (assoc :template_id (notification.db/insert-channel-template! template))))]
          (when (seq recipients)
            (t2/insert! :model/NotificationRecipient
                        (map #(assoc (u.rec/insert-columns %) :notification_handler_id handler-id) recipients)))))
      instance)))

(defn- update-rows!
  "Write the stored notification `stored` over `existing`, a hydrated notification. Rows of `existing` that `stored`
  does not hold, by id, are deleted."
  [existing stored]
  (events/with-batched-events
    (models.u.spec-update/do-update! existing (stored/stored-notification->map stored) models/notification-update-spec)))

(extend-protocol u.rec/Write
  NotificationWrite
  (-write! [write]
    (if-let [existing (notification.write/existing write)]
      (update-rows! existing (notification.write/stored write))
      (insert-rows! (notification.write/stored write))))

  SystemNotification
  (-write! [system]
    (insert-rows! (notification.write/stored system)))

  RecipientRestore
  (-write! [{::notification.write/keys [email handler-id]}]
    (t2/insert! :model/NotificationRecipient
                {:type                    :notification-recipient/raw-value
                 :details                 {:value email}
                 :notification_handler_id handler-id}))

  CreatorChanges
  (-write! [{::notification.write/keys [changes]}]
    (events/with-batched-events
      (doseq [[creator-id changes] (group-by ::notification.write/creator_id changes)]
        (t2/update! :model/Notification :id [:in (mapv ::notification.write/id changes)] {:creator_id creator-id})))))

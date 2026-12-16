(ns ^{:instrument/args true} metabase.notification.db.write
  "Writes of notifications: [[u.rec/Write]] extended to the notification write types, each written through a write
  function of [[metabase.notification.models]]. Write a value with [[u.rec/write!]]."
  (:require
   [metabase.notification.models :as models]
   [metabase.notification.status :as notification.status]
   [metabase.notification.stored :as stored]
   [metabase.notification.write :as notification.write]
   [metabase.util.recognitum :as u.rec]
   [metabase.util.recognitum.toucan])
  (:import
   (metabase.notification.status NotificationStatusChanges)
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
(u.rec/proven-model! :model/Notification NotificationStatusChanges)

(defn- create-row
  "The notification that the sealed stored notification `stored` holds, as [[models/create-notifications!]] takes it:
  without the ids of its rows, and without the inline `:channel` of a handler, which only its checks read."
  [stored]
  (let [notification (stored/stored-notification->map stored)
        without-id   #(dissoc % :id)]
    (cond-> (-> (dissoc notification :id :payload_id)
                (update :subscriptions #(mapv without-id %))
                (update :handlers (fn [handlers]
                                    (mapv (fn [handler]
                                            (-> (dissoc handler :id :channel)
                                                (update :recipients #(mapv without-id %))))
                                          handlers))))
      (:payload notification) (update :payload without-id))))

(defn- update-row
  "The notification that the sealed stored notification `stored` holds, as [[models/update-notification!]] takes it:
  each subscription with nil for the one of `:cron_schedule` and `:event_name` that its type has no value for, which a
  stored notification leaves out, so that an update that changes the type of a subscription clears the other column."
  [stored]
  (update (stored/stored-notification->map stored) :subscriptions
          (fn [subscriptions] (mapv #(merge {:cron_schedule nil :event_name nil} %) subscriptions))))

(defn- create-stored!
  "Create the notification that the sealed stored notification `stored` holds, and return the new Notification."
  [stored]
  (first (models/create-notifications! [(create-row stored)])))

(extend-protocol u.rec/Write
  NotificationWrite
  (-write! [write]
    (let [stored (notification.write/stored write)]
      (if-let [existing (notification.write/existing write)]
        (models/update-notification! (:id existing) (update-row stored) {:notifications [existing]})
        (create-stored! stored))))

  SystemNotification
  (-write! [system]
    (create-stored! (notification.write/stored system)))

  RecipientRestore
  (-write! [{::notification.write/keys [email handler-id]}]
    (models/create-notification-recipients! [{:type                    :notification-recipient/raw-value
                                               :details                 {:value email}
                                               :notification_handler_id handler-id}]))

  CreatorChanges
  (-write! [{::notification.write/keys [changes]}]
    (models/update-notifications! (mapv (fn [change]
                                          {:id         (::notification.write/id change)
                                           :creator_id (::notification.write/creator_id change)})
                                        changes)))

  NotificationStatusChanges
  (-write! [{::notification.status/keys [updates]}]
    (models/update-notifications! updates)))

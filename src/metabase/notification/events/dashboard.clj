(ns metabase.notification.events.dashboard
  "Handler of the update event of a Dashboard, which appends the Cards of its new dashcards to its dashboard
  Notifications. Tabs and series do not matter, nor does a Notification's `:active`. Removal is not handled here."
  (:require
   [metabase.events.core :as events]
   [metabase.notification.db :as notification.db]
   [metabase.notification.models :as notification.models]
   [metabase.notification.write :as notification.write]
   [metabase.util.events :as u.events]
   [methodical.core :as methodical]))

(set! *warn-on-reflection* true)

(defn- dashboard-id-of
  "The id of the Dashboard whose Notifications the `change` calls to sync, or nil."
  [change]
  (when (= :update (u.events/operation change))
    (:id (:object change))))

(defn- new-dashboard-cards
  "The rows to append so that each Notification in `existing`, rows of
  [[notification.db/dashboard-notification-cards-for-dashboards]], shows the Cards of the `dashcards`, rows in id
  order, of its Dashboard. A Card on several dashcards is added once, for the last of them, and each Notification
  appends after the position in `max-positions`, by NotificationDashboard id."
  [existing dashcards max-positions]
  (let [dashboard-id->dashcards (group-by :dashboard_id dashcards)]
    (for [[notification-dashboard-id rows] (group-by :notification-dashboard-id existing)
          :let  [{:keys [dashboard-id notification-id]} (first rows)
                 present        (into #{} (keep :card-id) rows)
                 card->dashcard (reduce (fn [m {:keys [id card_id]}] (assoc m card_id id))
                                        {}
                                        (get dashboard-id->dashcards dashboard-id))
                 to-add         (->> (get dashboard-id->dashcards dashboard-id)
                                     (map :card_id)
                                     distinct
                                     (remove present))
                 start          (if-some [m (get max-positions notification-dashboard-id)] (inc m) 0)]
          [position card-id] (map-indexed (fn [i card-id] [(+ start i) card-id]) to-add)]
      {:notification_id           notification-id
       :notification_dashboard_id notification-dashboard-id
       :card_id                   card-id
       :dashboard_card_id         (card->dashcard card-id)
       :position                  position})))

(defn- sync-dashboard-notifications!
  "Append the Cards of the dashcards of the Dashboards that the lifecycle `event` updates to their dashboard
  Notifications, with a number of reads that does not grow with the Dashboards."
  [{:keys [changes]}]
  (when-let [dashboard-ids (not-empty (into [] (comp (keep dashboard-id-of) (distinct)) changes))]
    (when-let [existing (not-empty (notification.db/dashboard-notification-cards-for-dashboards dashboard-ids))]
      (let [dashcards (notification.db/dashcards-with-cards-for-dashboards (vec (distinct (map :dashboard-id existing))))
            nd-ids    (vec (distinct (map :notification-dashboard-id existing)))
            rows      (vec (new-dashboard-cards existing dashcards (notification.db/max-notification-dashboard-card-positions nd-ids)))]
        (notification.models/append-dashboard-cards! (notification.write/appended-cards rows))))))

(events/derive! :event/dashboard-update ::dashboard-notifications)

(methodical/defmethod events/publish-event! ::dashboard-notifications
  [_topic event]
  (sync-dashboard-notifications! event))

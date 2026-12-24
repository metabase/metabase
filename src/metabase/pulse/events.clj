(ns metabase.pulse.events
  "Handler of the update event of a Dashboard, which keeps its subscriptions in step with its dashcards, its name and
  its Collection. The subscriptions follow the Cards of the dashcards, so Tabs and series do not matter."
  (:require
   [clojure.set :as set]
   [metabase.api.common :as api]
   [metabase.events.core :as events]
   [metabase.pulse.db :as pulse.db]
   [metabase.pulse.models.pulse :as models.pulse]
   [metabase.pulse.stored :as stored]
   [metabase.util.events :as u.events]
   [metabase.util.log :as log]
   [metabase.util.recognitum :as u.rec]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- dashboard-id-of
  "The id of the Dashboard whose subscriptions the `change` of a Dashboard calls to sync, or nil."
  [change]
  (when (= :update (u.events/operation change))
    (:id (:object change))))

(defn- new-pulse-cards
  "The PulseCards to add so that the `subscriptions` of each Dashboard, rows of
  [[pulse.db/subscriptions-for-dashboards]], show the Cards of its `dashcards`, by Dashboard id, each Pulse taking them
  after its last position, from `max-positions`, by Pulse id."
  [subscriptions dashcards max-positions]
  (for [[dashboard-id rows] (group-by :dashboard-id subscriptions)
        :let  [card-id->dashcard-id (into {} (map (juxt :card_id :id)) (get dashcards dashboard-id))
               cards-to-add         (set/difference (set (keys card-id->dashcard-id)) (set (keep :card-id rows)))
               to-add               (filter (comp cards-to-add key) card-id->dashcard-id)]
        pulse-id                         (distinct (map :pulse-id rows))
        [[card-id dashcard-id] position] (map vector
                                              to-add
                                              (drop (or (some-> (get max-positions pulse-id) inc) 0) (range)))]
    {:pulse_id          pulse-id
     :card_id           card-id
     :dashboard_card_id dashcard-id
     :position          position}))

(defn- failed-check?
  [e]
  (some? (:failures (ex-data e))))

(defn- sync-dashboards!
  "Copy to the subscriptions of each dashboard of `changes`, a map from dashboard id to `{:name .. :collection_id ..}`,
  that name and collection. A value that fails a check is logged and not copied: a failed sync must not fail the
  dashboard save."
  [changes]
  (when (seq changes)
    (try
      (models.pulse/update-pulses-for-dashboards! (u.rec/seal! (stored/dashboard-sync-draft changes) stored/messages))
      (catch clojure.lang.ExceptionInfo e
        (if (failed-check? e)
          (log/warnf "Not copying the name and collection of dashboards %s to their subscriptions: %s"
                     (vec (keys changes)) (ex-message e))
          (throw e))))))

(defn- add-cards!
  "Add `cards` to their subscriptions. When a card fails a check, log it and add none of `cards`."
  [cards]
  (when (seq cards)
    (try
      (models.pulse/append-pulse-cards! (u.rec/seal! (stored/synced-cards-draft cards) stored/messages))
      (catch clojure.lang.ExceptionInfo e
        (if (failed-check? e)
          (log/warnf "Not adding cards to subscriptions %s: %s" (vec (distinct (map :pulse_id cards))) (ex-message e))
          (throw e))))))

(defn- sync-subscriptions!
  "Update the names and Collection ids of the Pulses of the Dashboards that the lifecycle `event` updates, and sync their
  PulseCards with the dashcards those Dashboards have, with a number of reads that does not grow with the Dashboards."
  [{:keys [changes]}]
  (when-let [dashboard-ids (not-empty (into [] (comp (keep dashboard-id-of) (distinct)) changes))]
    (when-let [subscriptions (not-empty (pulse.db/subscriptions-for-dashboards dashboard-ids))]
      (let [dashboards    (into {} (map (juxt :id identity))
                                (pulse.db/dashboards-by-id (distinct (map :dashboard-id subscriptions))))
            subscriptions (filter #(contains? dashboards (:dashboard-id %)) subscriptions)
            dashcards     (when (seq subscriptions)
                            (group-by :dashboard_id
                                      (pulse.db/dashcards-with-cards-for-dashboards (keys dashboards))))
            pulse-ids     (vec (distinct (map :pulse-id subscriptions)))
            max-positions (when (seq pulse-ids) (pulse.db/max-pulse-card-positions pulse-ids))
            stale         (into []
                                (comp (filter (fn [{:keys [dashboard-id name collection-id]}]
                                                (let [dashboard (get dashboards dashboard-id)]
                                                  (or (not= name (:name dashboard))
                                                      (not= collection-id (:collection_id dashboard))))))
                                      (map :dashboard-id)
                                      (distinct))
                                subscriptions)
            new-cards     (new-pulse-cards subscriptions dashcards max-positions)]
        (when (or (seq stale) (seq new-cards))
          (t2/with-transaction [_conn]
            (binding [api/*current-user-id* nil]
              (sync-dashboards!
               (into {}
                     (map (fn [dashboard-id]
                            (let [dashboard (get dashboards dashboard-id)]
                              [dashboard-id {:name          (:name dashboard)
                                             :collection_id (:collection_id dashboard)}])))
                     stale))
              (add-cards! new-cards))))))))

(events/derive! :event/dashboard-update ::dashboard-subscriptions)

(methodical/defmethod events/publish-event! ::dashboard-subscriptions
  [_topic event]
  (sync-subscriptions! event))

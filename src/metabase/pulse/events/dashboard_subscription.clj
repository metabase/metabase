(ns metabase.pulse.events.dashboard-subscription
  (:require
   [clojure.set :as set]
   [metabase.events.core :as events]
   [metabase.pulse.db :as pulse.db]
   [metabase.pulse.db.write :as pulse.db.write]
   [metabase.pulse.models.pulse :as models.pulse]
   [metabase.pulse.models.pulse-card :as pulse-card]
   [metabase.pulse.stored :as stored]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.recognitum :as u.rec]
   [methodical.core :as m]
   [toucan2.core :as t2]))

(events/derive! ::dashboard-update :metabase/event)
(events/derive! :event/dashboard-update ::dashboard-update)

(defn- failed-check?
  [e]
  (some? (:failures (ex-data e))))

(defn- sync-dashboard!
  "Copy the name and collection of `dashboard` to its subscriptions. A value that fails a check is logged and not
  copied: a failed sync must not fail the dashboard save."
  [dashboard]
  (try
    (pulse.db.write/sync-dashboard-pulses! (u.rec/seal! (stored/dashboard-sync-draft dashboard) stored/messages))
    (catch clojure.lang.ExceptionInfo e
      (if (failed-check? e)
        (log/warnf "Not copying the name and collection of dashboard %s to its subscriptions: %s" (u/the-id dashboard) (ex-message e))
        (throw e)))))

(defn- add-cards!
  "Add the cards `cards` to the subscription `pulse-id`. When a card fails a check, log it and add none of `cards`."
  [pulse-id cards]
  (try
    (pulse.db.write/add-pulse-cards! pulse-id (u.rec/seal-all! (mapv stored/card-row-draft cards) stored/messages))
    (catch clojure.lang.ExceptionInfo e
      (if (failed-check? e)
        (log/warnf "Not adding cards to subscription %s: %s" pulse-id (ex-message e))
        (throw e)))))

(m/defmethod events/publish-event! ::dashboard-update
  "Updates the pulses' names and collection IDs, and syncs the PulseCards"
  [_ {dashboard :object}]
  (let [dashboard-id (u/the-id dashboard)
        affected     (pulse.db/pulse-card-pairs-for-dashboard dashboard-id)]
    (when-let [pulse-ids (seq (distinct (map :pulse-id affected)))]
      (let [correct-card-ids     (set (pulse.db/dashboard-card-ids-for-dashboard dashboard-id))
            stale-card-ids       (->> affected
                                      (keep :card-id)
                                      set)
            cards-to-add         (set/difference correct-card-ids stale-card-ids)
            card-id->dashcard-id (when (seq cards-to-add)
                                   (pulse.db/dashcard-ids-by-card dashboard-id cards-to-add))
            positions-for        (fn [pulse-id] (drop (pulse-card/next-position-for pulse-id)
                                                      (range)))
            new-pulse-cards      (fn [pulse-id]
                                   (for [[[card-id dashcard-id] position] (map vector
                                                                               card-id->dashcard-id
                                                                               (positions-for pulse-id))]
                                     {:card_id           card-id
                                      :dashboard_card_id dashcard-id
                                      :position          position
                                      :include_csv       false
                                      :include_xls       false
                                      :format_rows       false
                                      :pivot_results     false}))]
        (t2/with-transaction [_conn]
          (binding [models.pulse/*allow-moving-dashboard-subscriptions* true]
            ;; TODO we probably don't need this anymore
            ;; pulse.name is no longer used for generating title.
            ;; pulse.collection_id is a thing for the old "Pulse" feature, but it was removed
            (sync-dashboard! dashboard)
            (doseq [pulse-id pulse-ids]
              (add-cards! pulse-id (new-pulse-cards pulse-id)))))))))

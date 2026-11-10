(ns metabase.pulse.db.write
  "Writes of pulse rows. Each function is a gate: it takes only sealed values of a recognitum type, and writes the
  rows they hold."
  (:require
   [clojure.set :as set]
   [metabase.pulse.db :as pulse.db]
   [metabase.pulse.models.pulse-channel :as pulse-channel]
   [metabase.pulse.stored :as stored]
   [metabase.pulse.write :as pulse.write]
   [metabase.util :as u]
   [metabase.util.recognitum :as u.rec]
   [metabase.util.recognitum.malli :as mrec]
   [toucan2.core :as t2])
  (:import
   (metabase.pulse.stored DashboardSync StoredPulse SyncedCard)
   (metabase.pulse.write ChannelEmailChange)))

(set! *warn-on-reflection* true)

(defn- user-ids
  [recipients]
  (into #{} (map :user_id) recipients))

(defn- channel-unchanged?
  "Whether `channel`, a stored channel row, holds what `existing-row`, the hydrated channel before the write, held: its
  columns and its recipients."
  [existing-row {:keys [recipients] :as channel}]
  (let [normalize (fn [k v] (if (= :details k) (into {} (remove (comp nil? val)) v) v))]
    (and (every? (fn [[k v]] (= (normalize k v) (normalize k (get existing-row k))))
                 (u.rec/insert-columns channel :recipients))
         (= (user-ids recipients) (into #{} (keep :id) (:recipients existing-row))))))

(defn- cards-differ?
  [pulse-id cards]
  (let [old (pulse.db/pulse-card-rows pulse-id)
        new (map u.rec/insert-columns cards)]
    (or (not= (count old) (count new))
        (some (fn [[o n]] (not= n (select-keys o (keys n)))) (map vector old new)))))

(mrec/defn ^:private write-cards-and-channels!
  "Write the cards and the channels of the stored subscription `stored` to the Pulse with `pulse-id`, over `existing`,
  the hydrated subscription before the write, or nil on create. The cards are written when they differ from the
  stored ones. A channel of `existing` that `stored` does not hold, by id, is deleted."
  [stored :- StoredPulse pulse-id existing]
  (letfn [(insert-recipients! [channel-id recipients]
            (when (seq recipients)
              (t2/insert! :model/PulseChannelRecipient
                          (map #(assoc (u.rec/insert-columns %) :pulse_channel_id channel-id) recipients))))
          (insert-channel! [channel]
            (insert-recipients! (t2/insert-returning-pk! :model/PulseChannel
                                                         (assoc (u.rec/insert-columns channel :recipients)
                                                                :pulse_id pulse-id))
                                (:recipients channel)))
          (update-channel! [{:keys [id recipients] :as channel}]
            (t2/update! :model/PulseChannel :id id
                        (merge {:schedule_hour nil :schedule_day nil :schedule_frame nil}
                               (u.rec/insert-columns channel :recipients :channel_type :channel_id)))
            (let [old (pulse.db/pulse-channel-recipient-user-ids id)]
              (insert-recipients! id (remove #(contains? old (:user_id %)) recipients))
              (when-let [removed (seq (set/difference old (user-ids recipients)))]
                (pulse.db/delete-pulse-channel-recipients-raw! id (set removed)))))]
    (let [{:keys [cards channels]} (::stored/pulse stored)
          existing-channels        (u/index-by :id (:channels existing))
          kept?                    (comp existing-channels :id)]
      (when (or (nil? existing) (cards-differ? pulse-id cards))
        (when existing
          (pulse.db/delete-pulse-cards-for-pulse! pulse-id))
        (when (seq cards)
          (t2/insert! :model/PulseCard (map #(assoc (u.rec/insert-columns %) :pulse_id pulse-id) cards))))
      (run! insert-channel! (remove kept? channels))
      ;; rewriting an unchanged channel would undo the `enabled` flag that archiving sets
      (run! update-channel! (remove #(channel-unchanged? (existing-channels (:id %)) %) (filter kept? channels)))
      (when-let [deleted (seq (set/difference (set (keys existing-channels)) (into #{} (keep :id) channels)))]
        (binding [pulse-channel/*archive-parent-pulse-when-last-channel-is-deleted* false]
          (pulse.db/delete-pulse-channels! (vec deleted)))))))

(mrec/defn create-pulse!
  "Insert the stored subscription `stored`, and return the id of the new Pulse."
  [stored :- StoredPulse]
  (t2/with-transaction [_conn]
    (let [pulse-id (t2/insert-returning-pk! :model/Pulse
                                            (u.rec/insert-columns (::stored/pulse stored) :cards :channels))]
      (write-cards-and-channels! stored pulse-id nil)
      pulse-id)))

(defn- changed-columns
  [existing new-row]
  (into {} (remove (fn [[k v]] (= v (get existing k)))) new-row))

(mrec/defn update-pulse!
  "Write the stored subscription `stored` over `existing`, a hydrated subscription: the columns that differ, the cards
  when they differ, and the channels. A channel of `existing` that `stored` does not hold, by id, is deleted."
  [existing stored :- StoredPulse]
  (t2/with-transaction [_conn]
    (let [pulse-id (:id existing)
          changes  (changed-columns existing (u.rec/insert-columns (::stored/pulse stored) :cards :channels))]
      (when (seq changes)
        (t2/update! :model/Pulse :id pulse-id changes))
      (write-cards-and-channels! stored pulse-id existing))))

(mrec/defn add-pulse-cards!
  "Insert the cards `cards`, sealed [[SyncedCard]]s, into the Pulse with `pulse-id`, without attachments."
  [pulse-id cards :- [:sequential SyncedCard]]
  (when (seq cards)
    (t2/insert! :model/PulseCard
                (for [{::stored/keys [card_id dashboard_card_id position]} cards]
                  {:pulse_id pulse-id :card_id card_id :dashboard_card_id dashboard_card_id :position position
                   :include_csv false :include_xls false :format_rows false :pivot_results false}))))

(mrec/defn set-channel-emails!
  "Write the raw email addresses of the PulseChannel in `change`, a sealed change of its address list."
  [change :- ChannelEmailChange]
  (let [{::pulse.write/keys [channel-id after]} change]
    (t2/update! :model/PulseChannel :id channel-id
                {:details (assoc (pulse.db/pulse-channel-details channel-id) :emails after)})))

(mrec/defn sync-dashboard-pulses!
  "Copy the dashboard name and collection in `sync` to the subscriptions of the dashboard, leaving their `updated_at`
  as it is."
  [sync :- DashboardSync]
  (let [{::stored/keys [dashboard_id name collection_id]} sync]
    (t2/update! :model/Pulse {:dashboard_id dashboard_id}
                {:name name :collection_id collection_id :updated_at :updated_at})))

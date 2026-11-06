(ns metabase.pulse.db.write
  "Writes of pulse rows. Each function is a gate: it takes only a sealed value of its type."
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
   (metabase.pulse.stored DashboardSync PulseCardRow PulseChannelRecipientRow StoredChannel StoredPulse)
   (metabase.pulse.write ChannelEmailChange)))

(set! *warn-on-reflection* true)

(defn- row
  [value]
  (dissoc (u.rec/row value) :id))

(defn- user-ids
  [recipients]
  (into #{} (map (comp :user_id u.rec/row)) recipients))

(mrec/defn ^:private insert-recipients!
  "Insert the recipient row values `recipients` into the PulseChannel with `channel-id`."
  [channel-id recipients :- [:sequential PulseChannelRecipientRow]]
  (when (seq recipients)
    (t2/insert! :model/PulseChannelRecipient (map #(assoc (row %) :pulse_channel_id channel-id) recipients))))

(mrec/defn ^:private insert-channel!
  "Insert the stored channel `channel` into the Pulse with `pulse-id`, with its recipients."
  [pulse-id channel :- StoredChannel]
  (let [id (t2/insert-returning-pk! :model/PulseChannel (assoc (row (::stored/channel channel)) :pulse_id pulse-id))]
    (insert-recipients! id (::stored/recipients channel))))

(def ^:private schedule-columns
  {:schedule_hour nil :schedule_day nil :schedule_frame nil})

(mrec/defn ^:private update-channel!
  "Write the details, the enabled flag and the schedule of the PulseChannel with `id` from the stored channel
  `channel`, and make its recipients those of `channel`."
  [id channel :- StoredChannel]
  (t2/update! :model/PulseChannel :id id
              (-> (merge schedule-columns (row (::stored/channel channel)))
                  (select-keys [:details :enabled :schedule_type :schedule_hour :schedule_day :schedule_frame])))
  (let [old (pulse.db/pulse-channel-recipient-user-ids id)
        new (user-ids (::stored/recipients channel))]
    (insert-recipients! id (remove #(contains? old (:user_id (u.rec/row %))) (::stored/recipients channel)))
    (when-let [removed (seq (set/difference old new))]
      (pulse.db/delete-pulse-channel-recipients-raw! id (set removed)))))

(mrec/defn ^:private insert-cards!
  "Insert the card row values `cards` into the Pulse with `pulse-id`."
  [pulse-id cards :- [:sequential PulseCardRow]]
  (when (seq cards)
    (t2/insert! :model/PulseCard (map #(assoc (row %) :pulse_id pulse-id) cards))))

(mrec/defn create-pulse!
  "Insert the stored subscription `stored`, and return the id of the new Pulse."
  [stored :- StoredPulse]
  (t2/with-transaction [_conn]
    (let [pulse-id (t2/insert-returning-pk! :model/Pulse (row (::stored/pulse stored)))]
      (insert-cards! pulse-id (::stored/cards stored))
      (run! #(insert-channel! pulse-id %) (::stored/channels stored))
      pulse-id)))

(defn- channel-unchanged?
  "Whether the stored channel `channel` holds what `existing-row`, the hydrated channel before the write, held: its row
  columns and its recipients. A channel that is not rewritten keeps what the Pulse write did to it."
  [existing-row {::stored/keys [channel recipients]}]
  (let [normalize (fn [k v] (if (= :details k) (into {} (remove (comp nil? val)) v) v))]
    (and (every? (fn [[k v]] (= (normalize k v) (normalize k (get existing-row k)))) (row channel))
         (= (user-ids recipients) (into #{} (keep :id) (:recipients existing-row))))))

(defn- changed-columns
  [existing new-row]
  (into {} (remove (fn [[k v]] (= v (get existing k)))) new-row))

(defn- cards-differ?
  [pulse-id cards]
  (let [old (pulse.db/pulse-card-rows pulse-id)
        new (map row cards)]
    (or (not= (count old) (count new))
        (some (fn [[o n]] (not= n (select-keys o (keys n)))) (map vector old new)))))

(mrec/defn update-pulse!
  "Write the stored subscription `stored` over `existing`, a hydrated subscription: the columns that differ, the cards
  when they differ, and the channels. A channel of `existing` that `stored` does not hold, by id, is deleted."
  [existing stored :- StoredPulse]
  (t2/with-transaction [_conn]
    (let [pulse-id (:id existing)
          changes  (changed-columns existing (row (::stored/pulse stored)))
          cards    (::stored/cards stored)]
      (when (seq changes)
        (t2/update! :model/Pulse :id pulse-id changes))
      (when (cards-differ? pulse-id cards)
        (pulse.db/delete-pulse-cards-for-pulse! pulse-id)
        (insert-cards! pulse-id cards))
      (let [channels     (::stored/channels stored)
            existing-rows (u/index-by :id (:channels existing))
            id-of        (comp :id u.rec/row ::stored/channel)
            kept?        (comp existing-rows id-of)]
        (run! #(insert-channel! pulse-id %) (remove kept? channels))
        (run! #(update-channel! (id-of %) %) (remove #(channel-unchanged? (existing-rows (id-of %)) %) (filter kept? channels)))
        (when-let [deleted (seq (set/difference (set (keys existing-rows)) (into #{} (keep id-of) channels)))]
          (binding [pulse-channel/*archive-parent-pulse-when-last-channel-is-deleted* false]
            (pulse.db/delete-pulse-channels! (vec deleted))))))))

(mrec/defn set-channel-emails!
  "Write the raw email addresses of the PulseChannel in `change`, a sealed change of its address list."
  [change :- ChannelEmailChange]
  (let [channel-id (pulse.write/email-change-channel-id change)]
    (t2/update! :model/PulseChannel :id channel-id
                {:details (assoc (pulse.db/pulse-channel-details channel-id) :emails (pulse.write/email-change-after change))})))

(mrec/defn sync-dashboard-pulses!
  "Copy the name and collection of a dashboard in `sync` to the subscriptions of the dashboard, leaving their
  `updated_at` as it is."
  [sync :- DashboardSync]
  (let [{:keys [dashboard_id] :as columns} (u.rec/row sync)]
    (t2/update! :model/Pulse {:dashboard_id dashboard_id}
                (assoc (dissoc columns :dashboard_id) :updated_at :updated_at))))

(mrec/defn add-pulse-cards!
  "Insert the PulseCard row values `cards` into the Pulse with `pulse-id`."
  [pulse-id cards :- [:sequential PulseCardRow]]
  (insert-cards! pulse-id cards))

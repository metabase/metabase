(ns ^{:instrument/args true} metabase.pulse.db.write
  "Writes of pulse rows: [[u.rec/Write]] extended to the subscription write types, each written through a write
  function of [[metabase.pulse.models.pulse]]. Write a value with [[u.rec/write!]]."
  (:require
   [metabase.pulse.db :as pulse.db]
   [metabase.pulse.models.pulse :as models.pulse]
   [metabase.pulse.stored :as stored]
   [metabase.pulse.write :as pulse.write]
   [metabase.util.recognitum :as u.rec]
   [metabase.util.recognitum.toucan])
  (:import
   (metabase.pulse.stored DashboardSync SyncedCards)
   (metabase.pulse.write ChannelEmailChange PulseStatusChanges SubscriptionWrite)))

(set! *warn-on-reflection* true)

(doseq [model [:model/Pulse :model/PulseCard :model/PulseChannel :model/PulseChannelRecipient]]
  (u.rec/proven-model! model SubscriptionWrite))
(u.rec/proven-model! :model/Pulse DashboardSync)
(u.rec/proven-model! :model/PulseCard SyncedCards)
(u.rec/proven-model! :model/PulseChannel ChannelEmailChange)
;; archiving a Pulse enables or disables its channels in the same write
(doseq [model [:model/Pulse :model/PulseChannel]]
  (u.rec/proven-model! model PulseStatusChanges))

(def ^:private create-columns
  "The keys of a stored subscription that [[models.pulse/create-pulses!]] takes."
  [:name :creator_id :cards :channels :skip_if_empty :collection_id :collection_position :dashboard_id :parameters
   :disable_links])

(def ^:private update-columns
  "The keys of a stored subscription that [[models.pulse/update-pulse!]] takes."
  [:name :cards :channels :skip_if_empty :collection_id :collection_position :archived :parameters])

(defn- subscription-row
  "The subscription that the sealed stored subscription `stored` holds, with `columns` only and card references for its
  cards."
  [stored columns]
  (-> (stored/stored->map stored)
      (update :cards (fn [cards] (mapv #(models.pulse/card->ref (dissoc % :position)) cards)))
      (select-keys columns)))

(defn- with-archive-enabling
  "`row`, a subscription [[models.pulse/update-pulse!]] takes, over `existing`: when it archives or restores the
  subscription, every channel enabled exactly when the subscription is not archived. The update enables or disables the
  channels for the change of `archived`, and then writes the channels of `row`, which would otherwise undo that."
  [row existing]
  (if (= (boolean (:archived row)) (boolean (:archived existing)))
    row
    (update row :channels (fn [channels] (mapv #(assoc % :enabled (not (:archived row))) channels)))))

(defn- without-unchanged-columns
  "`row`, a subscription [[models.pulse/update-pulse!]] takes, without the columns whose value `existing` holds. Its
  `:cards` and `:channels` stay."
  [row existing]
  (into {} (remove (fn [[k v]] (and (not (#{:cards :channels} k)) (= v (get existing k))))) row))

(defn- write-stored!
  "Write the sealed stored subscription `stored` over `existing`, the hydrated subscription it replaces, or as a new
  subscription when `existing` is nil. An update writes only the columns that differ from `existing`, so that it does
  not write back a column that another writer changed since `existing` was read. Returns the id of the new
  subscription, or nil on update."
  [stored existing]
  (if existing
    (models.pulse/update-pulse! (:id existing) (-> (subscription-row stored update-columns)
                                                   (with-archive-enabling existing)
                                                   (without-unchanged-columns existing)))
    (:id (first (models.pulse/create-pulses! [(subscription-row stored create-columns)])))))

(extend-protocol u.rec/Write
  SubscriptionWrite
  (-write! [write]
    (write-stored! (pulse.write/stored write) (pulse.write/existing write)))

  SyncedCards
  (-write! [{::stored/keys [cards]}]
    (models.pulse/append-pulse-cards! cards))

  ChannelEmailChange
  (-write! [{::pulse.write/keys [channel-id after]}]
    (let [channel (pulse.db/pulse-channel channel-id)]
      (models.pulse/update-pulse-channel-details! channel (assoc (:details channel) :emails after))))

  DashboardSync
  (-write! [{::stored/keys [changes]}]
    (models.pulse/update-pulses-for-dashboards! changes))

  PulseStatusChanges
  (-write! [{::pulse.write/keys [updates opts]}]
    (models.pulse/update-pulses! updates opts)))

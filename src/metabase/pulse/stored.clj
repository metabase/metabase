(ns metabase.pulse.stored
  "The sealed values of a dashboard subscription as it is stored. A row type describes one row of a pulse table: its
  fields are the columns that writers set, and its checks read only the row and reference data, so a row that a
  writer stored before cannot fail them. [[StoredPulse]] is a whole subscription: its row, its card rows, and its
  channels, each with its recipient rows. Production code inserts and updates these tables only in the gates of
  [[metabase.pulse.db.write]] (lint: `:metabase/unproven-write`), except the status-only updates of `archived` and
  `enabled`."
  (:require
   [clojure.string :as str]
   [metabase.pulse.db :as pulse.db]
   [metabase.pulse.models.pulse-channel :as pulse-channel]
   [metabase.pulse.schema :as pulse.schema]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.recognitum :as u.rec]
   [metabase.util.recognitum.malli :as mrec]
   [recognitum.core :as rec]))

(set! *warn-on-reflection* true)

;;; ------------------------------------------------- Row types -------------------------------------------------

(mrec/defproven PulseRow {:columns-of ::pulse.schema/pulse}
  [^:optional id
   creator_id
   name
   ^:optional skip_if_empty
   ^:optional collection_id
   ^:optional collection_position
   ^:optional archived
   ^:optional dashboard_id
   ^:optional parameters
   ^:optional disable_links]
  rec/checks
  (name [] (not (str/blank? name))))

(mrec/defproven PulseCardRow {:columns-of ::pulse.schema/pulse-card}
  [^:optional id
   card_id
   ^:optional position
   ^:optional include_csv
   ^:optional include_xls
   ^:optional dashboard_card_id
   ^:optional format_rows
   ^:optional pivot_results])

(mrec/defproven PulseChannelRow {:columns-of ::pulse.schema/pulse-channel}
  [^:optional id
   channel_type
   ^:optional channel_id
   ^:optional details
   schedule_type
   ^:optional schedule_hour
   ^:optional schedule_day
   ^:optional schedule_frame
   enabled]
  rec/checks
  (channel_type [] (contains? #{:email :slack :http} (keyword channel_type)))
  (schedule_type [] (contains? #{:hourly :daily :weekly :monthly} (keyword schedule_type)))
  (schedule-valid []
    "the schedule has the fields its type needs"
    (pulse-channel/valid-schedule? (keyword schedule_type)
                                   (when (rec/extant? schedule_hour) schedule_hour)
                                   (when (rec/extant? schedule_day) schedule_day)
                                   (when (rec/extant? schedule_frame) (some-> schedule_frame keyword)))))

(mrec/defproven PulseChannelRecipientRow {:columns-of ::pulse.schema/pulse-channel-recipient}
  [^:optional id
   user_id])

;;; --------------------------------------------- Stored subscription ---------------------------------------------

(rec/defproven StoredChannel
               [channel recipients]
  rec/checks
  (channel [] (u.rec/sealed-row-of? PulseChannelRow channel))
  (recipients [] (and (sequential? recipients) (every? #(u.rec/sealed-row-of? PulseChannelRecipientRow %) recipients)))
  (channel-matches-channel-type []
    "the channel row's channel is of the row's channel type"
    (let [id (::channel_id channel)]
      (or (nil? id)
          ;; a channel that does not exist is the foreign key's to refuse
          (let [channel-type (rec/fetch pulse.db/channel-types id)]
            (or (nil? channel-type)
                (= (name channel-type) (name (::channel_type channel)))))))))

(rec/defproven StoredPulse
               [pulse cards channels]
  rec/checks
  (pulse [] (u.rec/sealed-row-of? PulseRow pulse))
  (cards [] (and (sequential? cards) (every? #(u.rec/sealed-row-of? PulseCardRow %) cards)))
  (channels [] (and (sequential? channels) (every? #(u.rec/sealed-row-of? StoredChannel %) channels))))

;;; ----------------------------------------------- Dashboard sync -----------------------------------------------

(mrec/defproven DashboardSync {:columns-of ::pulse.schema/pulse}
  [dashboard_id
   name
   collection_id]
  rec/checks
  (dashboard_id [] (pos-int? dashboard_id))
  (name [] (not (str/blank? name))))

;;; --------------------------------------------------- Drafts ---------------------------------------------------

(def ^:private keyword-columns #{:channel_type :schedule_type :schedule_frame})

(defn- row-draft
  [type m]
  (u.rec/row-draft type keyword-columns m))

(defn recipient-key
  "The key of `recipient`, a recipient in the API's shape: its user id, or else its email address."
  [recipient]
  (or (:id recipient) (:email recipient)))

(defn- channel-draft
  "A draft of a [[StoredChannel]] from `channel`, a channel in the API's shape: its columns and its `:recipients`,
  each `{:id user-id}` or `{:email address}`. The raw addresses go into the row's `details`; the user ids become
  recipient rows. The schedule fields its type does not read are left out."
  [{:keys [id channel_type channel_id details recipients schedule_type schedule_day schedule_hour schedule_frame
           enabled]}]
  (let [channel-type  (keyword channel_type)
        schedule-type (keyword schedule_type)
        by-kind       (group-by integer? (filter some? (map recipient-key recipients)))]
    (assoc (rec/draft StoredChannel)
           ::channel (row-draft PulseChannelRow
                                (cond-> {:channel_type  channel-type
                                         :schedule_type schedule-type
                                         :enabled       enabled
                                         :details       (cond-> (or details {})
                                                          (= :email channel-type) (assoc :emails (get by-kind false)))}
                                  id                                (assoc :id id)
                                  channel_id                        (assoc :channel_id channel_id)
                                  (not= :hourly schedule-type)      (assoc :schedule_hour schedule_hour)
                                  (#{:weekly :monthly} schedule-type) (assoc :schedule_day schedule_day)
                                  (= :monthly schedule-type)        (assoc :schedule_frame schedule_frame)))
           ::recipients (if (= :email channel-type)
                          (mapv #(row-draft PulseChannelRecipientRow {:user_id %}) (distinct (get by-kind true)))
                          []))))

(def ^:private pulse-columns
  [:id :creator_id :name :skip_if_empty :collection_id :collection_position :archived :dashboard_id :parameters
   :disable_links])

(def ^:private card-columns
  [:include_csv :include_xls :dashboard_card_id :format_rows :pivot_results])

(defn stored-pulse-draft
  "A draft of a [[StoredPulse]] from `pulse`, a subscription in the API's shape: its columns, `:cards` (each a card
  reference with the card's `:id`), and `:channels` (see [[channel-draft]])."
  [{:keys [cards channels] :as pulse}]
  (assoc (rec/draft StoredPulse)
         ;; a subscription with no filters stores `[]`
         ::pulse    (row-draft PulseRow (cond-> (select-keys pulse pulse-columns)
                                          (contains? pulse :parameters) (update :parameters #(or % []))))
         ::cards    (vec (map-indexed (fn [i card]
                                        (row-draft PulseCardRow (assoc (select-keys card card-columns)
                                                                       :card_id  (:id card)
                                                                       :position i)))
                                      cards))
         ::channels (mapv channel-draft channels)))

(defn dashboard-sync-draft
  "A draft of the [[DashboardSync]] of `dashboard`'s name and collection to its subscriptions."
  [{:keys [id name collection_id]}]
  (row-draft DashboardSync {:dashboard_id id :name name :collection_id collection_id}))

(defn card-row-draft
  "A draft of a [[PulseCardRow]] from `card`, a map with `:card_id`, `:position`, `:dashboard_card_id` and the card
  options."
  [card]
  (row-draft PulseCardRow (select-keys card (into [:card_id :position :dashboard_card_id] card-columns))))

;;; ----------------------------------------------- Stored to map -----------------------------------------------

(defn stored->map
  "The sealed [[StoredPulse]] `stored` as a subscription map shaped like `retrieve-pulse`'s result: rows with their
  ids, `:cards` as card references, and `:channels` with `:recipients`."
  [stored]
  (assoc (u.rec/row (::pulse stored))
         :cards    (mapv (fn [card]
                           (let [row (u.rec/row card)]
                             (-> row (assoc :id (:card_id row)) (dissoc :card_id))))
                         (::cards stored))
         :channels (mapv (fn [{::keys [channel recipients]}]
                           (let [row (u.rec/row channel)]
                             (assoc row :recipients
                                    (into (mapv (fn [email] {:email email}) (get-in row [:details :emails]))
                                          (map (comp (fn [row] {:id (:user_id row)}) u.rec/row))
                                          recipients))))
                         (::channels stored))))

;;; -------------------------------------------------- Messages --------------------------------------------------

(def messages
  "Translated messages for the checks of the stored subscription types, by check id: each a fn of the check's failure
  data."
  (merge (u.rec/shape-messages [PulseRow PulseCardRow PulseChannelRow PulseChannelRecipientRow DashboardSync])
         {::schedule-valid
          (fn [_] (tru "The schedule is missing a field its type needs."))

          ::channel-matches-channel-type
          (fn [_] (tru "The destination''s channel type does not match its channel."))}))

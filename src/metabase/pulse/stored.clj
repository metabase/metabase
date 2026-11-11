(ns metabase.pulse.stored
  "The sealed values of a dashboard subscription as it is stored. [[StoredPulse]] holds a whole subscription as nested
  maps in the shape of its tables: the Pulse columns, `:cards` (card rows), and `:channels` (channel rows, each with
  `:recipients`, recipient rows, when its type owns them). Its checks read only the subscription and reference data,
  so a subscription that a writer stored before cannot fail them. [[DashboardSync]] and [[SyncedCards]] are what the
  dashboard-update event writes. Production code inserts and updates these tables only through
  [[metabase.util.recognitum/write!]] of a sealed value, except the status-only updates of `archived` and `enabled`."
  (:require
   [clojure.string :as str]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.pulse.models.pulse-channel :as pulse-channel]
   [metabase.pulse.schema :as pulse.schema]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [metabase.util.recognitum :as u.rec]
   [metabase.util.recognitum.malli :as mrec]
   [recognitum.core :as rec]))

(set! *warn-on-reflection* true)

;;; --------------------------------------------- Stored subscription ---------------------------------------------

(def ^:private stored-columns
  "The columns of each row of a stored subscription, by row: the columns its writers set."
  {:pulse     {:required [:creator_id :name]
               :optional [:id :skip_if_empty :collection_id :collection_position :archived :dashboard_id :parameters
                          :disable_links]}
   :card      {:required [:card_id]
               :optional [:id :position :include_csv :include_xls :dashboard_card_id :format_rows :pivot_results]}
   :channel   {:required [:channel_type :schedule_type :enabled]
               :optional [:id :channel_id :details :schedule_hour :schedule_day :schedule_frame]}
   :recipient {:required [:user_id] :optional [:id]}})

(def ^:private keyword-columns #{:channel_type :schedule_type :schedule_frame})

(defn- row-schema
  [row table-schema & children]
  (apply u.rec/row-schema (stored-columns row) table-schema children))

(mr/def ::StoredPulse
  "A subscription as a [[StoredPulse]] holds it: its columns, `:cards`, and `:channels`, each with `:recipients` when
  its type owns recipient rows."
  (row-schema :pulse ::pulse.schema/pulse
              [:cards [:sequential (row-schema :card ::pulse.schema/pulse-card)]]
              [:channels
               [:sequential
                (row-schema :channel ::pulse.schema/pulse-channel
                            [:recipients {:optional true}
                             [:sequential (row-schema :recipient ::pulse.schema/pulse-channel-recipient)]])]]))

(def ^:private schedule-types #{:hourly :daily :weekly :monthly})

(defn- owns-recipients?
  "Whether a channel of `channel-type` owns its recipient rows and its raw addresses: true only for a type that allows
  recipients."
  [channel-type]
  (true? (get-in pulse-channel/channel-types [(keyword channel-type) :allows_recipients])))

(defn- recipients-where-owned?
  "Whether `channel`, a stored channel, holds `:recipients` exactly when its type owns recipient rows."
  [channel]
  (= (owns-recipients? (:channel_type channel)) (contains? channel :recipients)))

(mrec/defproven StoredPulse [pulse :- ::StoredPulse]
  rec/checks
  (name-not-blank []
    "the name is not blank"
    (not (str/blank? (:name pulse))))

  (channel-types-known []
    "each channel's type is known"
    (every? #(contains? pulse-channel/channel-types (keyword (:channel_type %))) (:channels pulse)))

  (schedule-types-known []
    "each channel's schedule type is known"
    (every? #(contains? schedule-types (keyword (:schedule_type %))) (:channels pulse)))

  (schedule-valid [schedule-types-known]
    "the schedule has the fields its type needs"
    (every? (fn [{:keys [schedule_type schedule_hour schedule_day schedule_frame]}]
              (pulse-channel/valid-schedule? (keyword schedule_type) schedule_hour schedule_day
                                             (some-> schedule_frame keyword)))
            (:channels pulse)))

  (recipients-where-owned [channel-types-known]
    "a channel holds recipients exactly when its type owns recipient rows"
    (every? recipients-where-owned? (:channels pulse))))

;;; ----------------------------------------------- Dashboard sync -----------------------------------------------

(mrec/defproven DashboardSync [dashboard_id  :- ::lib.schema.id/dashboard
                               name          :- ms/NonBlankString
                               collection_id :- [:maybe ::lib.schema.id/collection]])

(mrec/defproven SyncedCards [pulse_id :- ::lib.schema.id/pulse
                             cards    :- [:sequential [:map {:closed true}
                                                       [:card_id ::lib.schema.id/card]
                                                       [:dashboard_card_id [:maybe ::lib.schema.id/dashcard]]
                                                       [:position :int]]]])

;;; --------------------------------------------------- Drafts ---------------------------------------------------

(defn- stored-row
  [row m]
  (u.rec/stored-row (stored-columns row) keyword-columns m))

(defn recipient-key
  "The key of `recipient`, a recipient in the API's shape: its user id, or else its email address."
  [recipient]
  (or (:id recipient) (:email recipient)))

(defn- stored-channel
  "`channel`, a channel in the API's shape, as a [[StoredPulse]] holds it: its columns, and, when its type owns
  recipient rows, its `:recipients`, each `{:id user-id}` or `{:email address}`. The raw addresses go into the row's
  `details`; the user ids become recipient rows. A channel of another type holds no `:recipients`, and the recipients
  the request gives for it are dropped. The schedule fields its type does not read are left out."
  [{:keys [id channel_type channel_id details recipients schedule_type schedule_day schedule_hour schedule_frame
           enabled]}]
  (let [channel-type  (keyword channel_type)
        schedule-type (keyword schedule_type)
        owns?         (owns-recipients? channel-type)
        by-kind       (group-by integer? (filter some? (map recipient-key recipients)))]
    (cond-> (stored-row :channel
                        (cond-> {:channel_type  channel-type
                                 :schedule_type schedule-type
                                 :enabled       enabled
                                 :details       (cond-> (or details {})
                                                  owns? (assoc :emails (get by-kind false)))}
                          id                                  (assoc :id id)
                          channel_id                          (assoc :channel_id channel_id)
                          (not= :hourly schedule-type)        (assoc :schedule_hour schedule_hour)
                          (#{:weekly :monthly} schedule-type) (assoc :schedule_day schedule_day)
                          (= :monthly schedule-type)          (assoc :schedule_frame schedule_frame)))
      owns? (assoc :recipients (mapv (fn [user-id] {:user_id user-id}) (distinct (get by-kind true)))))))

(defn stored-pulse-draft
  "A draft of a [[StoredPulse]] from `pulse`, a subscription in the API's shape: its columns, `:cards` (each a card
  reference with the card's `:id`), and `:channels` (see [[stored-channel]])."
  [{:keys [cards channels] :as pulse}]
  (assoc (rec/draft StoredPulse)
         ::pulse
         ;; a subscription with no filters stores `[]`
         (assoc (stored-row :pulse (cond-> pulse
                                     (contains? pulse :parameters) (update :parameters #(or % []))))
                :cards    (vec (map-indexed (fn [i card]
                                              (stored-row :card (-> card
                                                                    (dissoc :id)
                                                                    (assoc :card_id (:id card) :position i))))
                                            cards))
                :channels (mapv stored-channel channels))))

(defn dashboard-sync-draft
  "A draft of the [[DashboardSync]] of `dashboard`'s name and collection to its subscriptions."
  [{:keys [id name collection_id]}]
  (assoc (rec/draft DashboardSync) ::dashboard_id id ::name name ::collection_id collection_id))

(defn synced-cards-draft
  "A draft of the [[SyncedCards]] that add `cards` to the subscription `pulse-id`: each card the card `card_id` on the
  dashboard card `dashboard_card_id`, at `position`."
  [pulse-id cards]
  (assoc (rec/draft SyncedCards)
         ::pulse_id pulse-id
         ::cards    (mapv #(select-keys % [:card_id :dashboard_card_id :position]) cards)))

;;; ----------------------------------------------- Stored to map -----------------------------------------------

(defn- channel-recipients
  "The recipients of `channel`, a stored channel, in the API's shape: `{:email address}` for each raw address in its
  `details`, then `{:id user-id}` for each of its recipient rows."
  [{:keys [details recipients]}]
  (into (mapv (fn [email] {:email email}) (:emails details))
        (map (fn [row] {:id (:user_id row)}))
        recipients))

(defn stored->map
  "The sealed [[StoredPulse]] `stored` as a subscription map shaped like `retrieve-pulse`'s result: rows with their
  ids, `:cards` as card references, and `:channels` with `:recipients`."
  [stored]
  (let [{:keys [cards channels] :as pulse} (::pulse stored)]
    (assoc pulse
           :cards    (mapv (fn [card] (-> card (assoc :id (:card_id card)) (dissoc :card_id))) cards)
           :channels (mapv #(assoc % :recipients (channel-recipients %)) channels))))

;;; -------------------------------------------------- Messages --------------------------------------------------

(def messages
  "Translated messages for the checks of the stored subscription types, by check id: each a fn of the check's failure
  data."
  (merge (u.rec/shape-messages [DashboardSync SyncedCards])
         {::pulse                (fn [data] (tru "Invalid subscription: {0}" (u.rec/explanation-text data)))
          ::name-not-blank       (fn [_] (tru "The subscription needs a name."))
          ::channel-types-known  (fn [_] (tru "A destination has an unknown type."))
          ::schedule-types-known (fn [_] (tru "A schedule has an unknown type."))
          ::schedule-valid       (fn [_] (tru "The schedule is missing a field its type needs."))
          ::recipients-where-owned (fn [_] (tru "A destination''s recipients do not fit its type."))}))

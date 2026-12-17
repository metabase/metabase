(ns metabase.pulse.schema
  "Malli schemas for the pulse module."
  (:require
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.parameters.schema :as parameters.schema]
   [metabase.util.cron :as u.cron]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::pulse.parameter
  "One entry of the `:parameters` column of a Pulse, decoded. A dashboard subscription stores only the
  filter values it overrides (`:id`/`:value`), not the dashboard's own parameter declaration, so `:type`
  is not always present."
  ::parameters.schema/parameter-with-optional-type)

(def ^:private dashboard-subscription-columns
  "The columns a dashboard subscription leaves nil."
  [:collection_position :alert_condition :alert_first_only :alert_above_goal])

(defn- check-dashboard-subscription
  "Returns `pulse`, throwing a 400 when it holds `:dashboard_id` and every column of a dashboard subscription and is a
  dashboard subscription with a column of an alert or a collection position."
  [pulse]
  (when (and (map? pulse)
             (every? #(contains? pulse %) (cons :dashboard_id dashboard-subscription-columns))
             (some? (:dashboard_id pulse))
             (some #(some? (get pulse %)) dashboard-subscription-columns))
    (throw (ex-info (tru "A dashboard subscription cannot have the columns of an alert or a collection position.")
                    {:status-code 400})))
  pulse)

(mr/def ::pulse
  "A Pulse as selected from the app DB: every column of `:pulse`."
  ::pulse.update)

(def ^:private pulse-properties
  "The schema of each property of a Pulse."
  {:id                  ::lib.schema.id/pulse
   :creator_id          ::lib.schema.id/user
   :name                :string
   :created_at          ms/TemporalInstant
   :updated_at          ms/TemporalInstant
   :skip_if_empty       :boolean
   :alert_condition     :string
   :alert_first_only    :boolean
   :alert_above_goal    :boolean
   :collection_id       ::lib.schema.id/collection
   :collection_position :int
   :archived            :boolean
   :archived_directly   :boolean
   :dashboard_id        ::lib.schema.id/dashboard
   :parameters          [:sequential ::pulse.parameter]
   :entity_id           ms/NanoIdString
   :disable_links       :boolean})

(mr/def ::pulse.update
  "What an update of a Pulse takes: its `:id` and the columns to change, every column of `:pulse` except `id`, all
  optional, a dashboard subscription leaving the alert columns and the collection position nil when it holds them all."
  [:merge
   [:map {:closed true :decode/normalize {:leave check-dashboard-subscription}}]
   (mu/map-of
    pulse-properties
    {:required [:id]
     :optional [:creator_id :name :created_at :updated_at :skip_if_empty :alert_condition :alert_first_only
                :alert_above_goal :collection_id :collection_position :archived :archived_directly :dashboard_id
                :parameters :entity_id :disable_links]})])

(mr/def ::pulse-card.position
  ms/IntGreaterThanOrEqualToZero)

(mr/def ::pulse-card
  "A PulseCard as selected from the app DB: every column of `:pulse_card`."
  ::pulse-card.update)

(def ^:private pulse-card-properties
  "The schema of each property of a PulseCard."
  {:id                ms/PositiveInt
   :pulse_id          ::lib.schema.id/pulse
   :card_id           ::lib.schema.id/card
   :position          ::pulse-card.position
   :include_csv       :boolean
   :include_xls       :boolean
   :dashboard_card_id ::lib.schema.id/card
   :entity_id         ms/NanoIdString
   :format_rows       :boolean
   :pivot_results     :boolean})

(mr/def ::pulse-card.update
  "What an update of a PulseCard takes: its `:id` and the columns to change, each optional."
  (mu/map-of
   pulse-card-properties
   {:required         [:id]
    :optional         [:pulse_id :card_id :include_csv :include_xls :dashboard_card_id :entity_id :format_rows
                       :pivot_results]
    :optional-not-nil [:position]}))

(mr/def ::pulse-card.create
  "What a caller gives to create a PulseCard."
  (mu/map-of
   (assoc pulse-card-properties :dashboard_card_id ::lib.schema.id/dashcard)
   {:required [:pulse_id :card_id :position]
    :optional [:include_csv :include_xls :dashboard_card_id :format_rows :pivot_results]}))

(def ^:private subject-max-length
  "Inboxes truncate long before this; it bounds what a client can store."
  255)

(mr/def ::email-subject
  "A dashboard subscription email subject: one line, not blank, at most 255 characters."
  [:and
   ms/NonBlankString
   [:string {:max subject-max-length}]
   ;; the value becomes a mail header, so a line break would let it inject headers
   [:re {:error/message "a single line"} #"\A[^\r\n]*\z"]])

(mr/def ::pulse-channel.details
  "The `:details` column of a PulseChannel, decoded. Shape varies by `:channel_type` (email carries
  `:emails` and `:subject`; slack carries `:channel`/`:channels`/`:channel_id`; both may carry `:include_pdf`/
  `:attachment_only`), so every key is optional here rather than modeled as a `:channel_type`-dispatched
  `:multi`."
  [:map {:closed true}
   [:channel         {:optional true} [:maybe :string]]
   [:channels        {:optional true} [:maybe :string]]
   [:channel_id      {:optional true} [:maybe :string]]
   [:include_pdf     {:optional true} [:maybe :boolean]]
   [:attachment_only {:optional true} [:maybe :boolean]]
   [:subject         {:optional true} [:maybe ::email-subject]]
   [:emails          {:optional true} [:maybe [:sequential :string]]]])

(mr/def ::pulse-channel.channel-type
  [:or [:enum "email" "slack" "http"] [:enum :email :slack :http]])

(mr/def ::pulse-channel.schedule-type-name
  [:enum "hourly" "daily" "weekly" "monthly"])

(mr/def ::pulse-channel.schedule-type
  [:or ::pulse-channel.schedule-type-name [:enum :hourly :daily :weekly :monthly]])

(mr/def ::pulse-channel.schedule-hour
  [:int {:min 0 :max 23}])

(mr/def ::pulse-channel.schedule-day
  [:enum "sun" "mon" "tue" "wed" "thu" "fri" "sat"])

(mr/def ::pulse-channel.schedule-frame-name
  [:enum "first" "mid" "last"])

(mr/def ::pulse-channel.schedule-frame
  [:or ::pulse-channel.schedule-frame-name [:enum :first :mid :last]])

(defn schedule-fits-type?
  "Whether the hour, day and frame of the PulseChannel `channel` are those its `:schedule_type` takes."
  [{:keys [schedule_type schedule_hour schedule_day schedule_frame]}]
  (let [frame (some-> schedule_frame keyword)
        hour? (and (integer? schedule_hour) (<= 0 schedule_hour 23))
        day?  (contains? #{"sun" "mon" "tue" "wed" "thu" "fri" "sat"} schedule_day)]
    (case (some-> schedule_type keyword)
      :hourly  true
      :daily   hour?
      :weekly  (and hour? day?)
      :monthly (and hour?
                    (contains? #{:first :mid :last} frame)
                    (or (not= :mid frame) (nil? schedule_day)))
      false)))

(defn pulse-channel-schedule-map
  "The schedule of `pulse-channel`: its schedule columns, with each keyword value as its name."
  [pulse-channel]
  (update-vals (select-keys pulse-channel u.cron/schedule-keys) #(cond-> % (keyword? %) name)))

(defn pulse-channel-cron-string
  "The cron string of the schedule of `pulse-channel`."
  [pulse-channel]
  (u.cron/schedule-map->cron-string (pulse-channel-schedule-map pulse-channel)))

(defn check-schedule
  "Returns `channel`, throwing a 400 when it holds every schedule column and its hour, day and frame are not those its
  schedule type takes."
  [channel]
  (when (and (map? channel)
             (every? #(contains? channel %) [:schedule_type :schedule_hour :schedule_day :schedule_frame])
             (not (schedule-fits-type? channel)))
    (throw (ex-info (tru "Invalid schedule: the schedule type does not take this hour, day or week of the month.")
                    {:status-code 400})))
  channel)

(mr/def ::pulse-channel
  "A PulseChannel as selected from the app DB: every column of `:pulse_channel`."
  ::pulse-channel.update)

(def ^:private pulse-channel-properties
  "The schema of each property of a PulseChannel."
  {:id             ms/PositiveInt
   :pulse_id       ::lib.schema.id/pulse
   :channel_type   ::pulse-channel.channel-type
   :details        ::pulse-channel.details
   :schedule_type  ::pulse-channel.schedule-type
   :schedule_hour  ::pulse-channel.schedule-hour
   :schedule_day   ::pulse-channel.schedule-day
   :created_at     ms/TemporalInstant
   :updated_at     ms/TemporalInstant
   :schedule_frame ::pulse-channel.schedule-frame
   :enabled        :boolean
   :entity_id      ms/NanoIdString
   :channel_id     ms/PositiveInt
   :recipients     [:sequential ::pulse-channel.recipient]})

(mr/def ::pulse-channel.update
  "What an update of a PulseChannel takes: its `:id` and the columns to change, each optional, its schedule fitting its
  type when it holds every schedule column."
  [:merge
   [:map {:closed true :decode/normalize {:leave check-schedule}}]
   (mu/map-of
    pulse-channel-properties
    {:required         [:id]
     :optional         [:pulse_id :details :schedule_hour :schedule_day :created_at :updated_at :schedule_frame :enabled
                        :entity_id :channel_id]
     :optional-not-nil [:channel_type :schedule_type]})])

(mr/def ::pulse-channel-recipient
  "A PulseChannelRecipient as selected from the app DB: every column of `:pulse_channel_recipient`."
  ::pulse-channel-recipient.update)

(def ^:private pulse-channel-recipient-properties
  "The schema of each property of a PulseChannelRecipient."
  {:id               ms/PositiveInt
   :pulse_channel_id ms/PositiveInt
   :user_id          ::lib.schema.id/user})

(mr/def ::pulse-channel-recipient.update
  "What an update of a PulseChannelRecipient takes: its `:id` and the columns to change, each optional."
  (mu/map-of
   pulse-channel-recipient-properties
   {:required [:id]
    :optional [:pulse_channel_id :user_id]}))

(mr/def ::pulse-channel-recipient.create
  "What a caller gives to create a PulseChannelRecipient."
  (mu/map-of
   pulse-channel-recipient-properties
   {:required [:pulse_channel_id :user_id]}))

(mr/def ::pulse-channel.recipient
  "A recipient of a PulseChannel: a raw email address, a User by id, or a User."
  [:or
   [:map {:closed true}
    [:id    {:optional true} ms/PositiveInt]
    [:email {:optional true} :string]]
   :metabase.users.schema/user])

(mr/def ::pulse-channel.create
  "What a caller gives to create a PulseChannel together with its recipients."
  (mu/map-of
   (assoc pulse-channel-properties
          :id             :int
          :channel_type   [:or :keyword :string]
          :schedule_type  [:or :keyword :string]
          :schedule_hour  :int
          :schedule_day   :string
          :schedule_frame [:or :keyword :string])
   {:required         [:pulse_id :enabled]
    :optional         [:schedule_hour :schedule_day :schedule_frame :entity_id :channel_id :recipients]
    :optional-not-nil [:id :channel_type :details :schedule_type :created_at :updated_at]}))

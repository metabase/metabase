(ns metabase.notification.schema
  "Malli schemas for the notification module."
  (:require
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.parameters.schema :as parameters.schema]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(def ^:private notification-properties
  "The schema of each property of a Notification."
  {:id           ms/PositiveInt
   :payload_type [:or :keyword :string]
   :active       :boolean
   :created_at   ms/TemporalInstant
   :updated_at   ms/TemporalInstant
   :internal_id  :string
   :payload_id   ms/PositiveInt
   :creator_id   ::lib.schema.id/user
   :payload      [:or ::notification-card.create ::notification-dashboard.create :metabase.notification.models/SystemEventPayload.request]})

(mr/def ::notification
  "A Notification as selected from the app DB: every column of `:notification`."
  (mu/map-of
   notification-properties
   {:required [:id]
    :optional [:payload_type :active :created_at :updated_at :internal_id :payload_id :creator_id]}))

(mr/def ::notification.update
  "What an update of a Notification takes: its `:id` and the columns to change, every column of `:notification`."
  ::notification)

(def ^:private notification-card-properties
  "The schema of each property of a NotificationCard."
  {:card_id        ::lib.schema.id/card
   :send_once      :boolean
   :send_condition [:or :keyword :string]
   :created_at     ms/TemporalInstant
   :updated_at     ms/TemporalInstant
   :disable_links  :boolean
   :id             ms/PositiveInt})

(mr/def ::notification-card
  "A NotificationCard as selected from the app DB: every column of `:notification_card`."
  (mu/map-of
   notification-card-properties
   {:required [:id]
    :optional [:card_id :send_once :send_condition :created_at :updated_at :disable_links]}))

(mr/def ::notification-card.update
  "What an update (or insert) of a NotificationCard accepts: every column of `:notification_card` except `id`, all optional."
  (mu/map-of
   notification-card-properties
   {:optional [:card_id :send_once :send_condition :created_at :updated_at :disable_links]}))

(def ^:private notification-handler-properties
  "The schema of each property of a NotificationHandler."
  {:id              ms/PositiveInt
   :channel_type    [:or :keyword :string]
   :notification_id ms/PositiveInt
   :channel_id      ms/PositiveInt
   :template_id     ms/PositiveInt
   :active          :boolean
   :details         ::notification-handler.details
   :created_at      ms/TemporalInstant
   :updated_at      ms/TemporalInstant
   :template        :metabase.channel.schema/channel-template.create
   :recipients      [:sequential ::notification-recipient.create]})

(mr/def ::notification-handler.subject
  "A handler's email subject: one line, not blank, at most 255 characters, the rule of a dashboard subscription's."
  [:and
   ms/NonBlankString
   [:string {:max 255}]
   ;; the value becomes a mail header, so a line break would let it inject headers
   [:re {:error/message "a single line"} #"\A[^\r\n]*\z"]])

(mr/def ::notification-handler.details
  "The `:details` column of a NotificationHandler, decoded: the options of a dashboard subscription. Absent booleans
  mean false."
  [:map {:closed true}
   [:subject         {:optional true} [:maybe ::notification-handler.subject]]
   [:attachment_only {:optional true} :boolean]
   [:include_pdf     {:optional true} :boolean]])

(mr/def ::notification-handler
  "A notification handler. The id is absent before insertion."
  (mu/map-of
   (assoc notification-handler-properties
          :channel_type [:fn {:decode/json keyword, :json-schema {:type "string"}}
                         #(= "channel" (-> % keyword namespace))]
          :created_at   [:or ms/TemporalInstant ms/TemporalString]
          :updated_at   [:or ms/TemporalInstant ms/TemporalString])
   {:required         [:channel_type]
    :optional         [:channel_id :template_id :active :details :created_at :updated_at]
    :optional-not-nil [:id :notification_id]}))

(mr/def ::notification-handler.hydrated
  "A notification handler with optional hydrated template, channel and recipients."
  [:merge
   ::notification-handler
   [:map {:closed true}
    [:template        {:optional true} [:maybe :metabase.channel.models.channel/ChannelTemplate]]
    [:channel         {:optional true} [:maybe :metabase.channel.models.channel/Channel]]
    [:recipients      {:optional true} [:sequential :metabase.notification.models/NotificationRecipient]]]])

(mr/def ::notification-handler.update
  "What an update (or insert) of a NotificationHandler accepts: every column of `:notification_handler` except `id`, all optional."
  (mu/map-of
   notification-handler-properties
   {:optional [:channel_type :notification_id :channel_id :template_id :active :details :created_at :updated_at]}))

(mr/def ::notification-recipient.details
  "The `:details` column of a NotificationRecipient, decoded."
  [:or
   [:map {:closed true}]
   [:map {:closed true}
    [:value                    :string]
    [:channel_id {:optional true} [:maybe :string]]]
   [:map {:closed true}
    [:pattern                  :string]
    [:is_optional {:optional true} :boolean]]])

(def ^:private notification-recipient-properties
  "The schema of each property of a NotificationRecipient."
  {:notification_handler_id ms/PositiveInt
   :type                    [:or :keyword :string]
   :user_id                 ::lib.schema.id/user
   :permissions_group_id    ms/PositiveInt
   :details                 ::notification-recipient.details
   :created_at              ms/TemporalInstant
   :updated_at              ms/TemporalInstant
   :id                      ms/PositiveInt})

(mr/def ::notification-recipient
  "A NotificationRecipient as selected from the app DB: every column of `:notification_recipient`."
  (mu/map-of
   notification-recipient-properties
   {:required [:id]
    :optional [:notification_handler_id :type :user_id :permissions_group_id :details :created_at :updated_at]}))

(mr/def ::notification-recipient.update
  "What an update (or insert) of a NotificationRecipient accepts: every column of `:notification_recipient` except `id`, all optional."
  (mu/map-of
   notification-recipient-properties
   {:optional [:notification_handler_id :type :user_id :permissions_group_id :details :created_at :updated_at]}))

(def ^:private notification-subscription-properties
  "The schema of each property of a NotificationSubscription."
  {:notification_id ms/PositiveInt
   :type            [:or :keyword :string]
   :event_name      [:or :keyword :string]
   :created_at      ms/TemporalInstant
   :cron_schedule   :string
   :ui_display_type [:or :keyword :string]
   :id              ms/PositiveInt})

(mr/def ::notification-subscription
  "A NotificationSubscription as selected from the app DB: every column of `:notification_subscription`."
  (mu/map-of
   notification-subscription-properties
   {:required [:id]
    :optional [:notification_id :type :event_name :created_at :cron_schedule :ui_display_type]}))

(mr/def ::notification-subscription.update
  "What an update (or insert) of a NotificationSubscription accepts: every column of `:notification_subscription` except `id`, all optional."
  (mu/map-of
   notification-subscription-properties
   {:optional [:notification_id :type :event_name :created_at :cron_schedule :ui_display_type]}))

(mr/def ::notification-card.create
  "What a caller gives to create a NotificationCard."
  (mu/map-of
   notification-card-properties
   {:required [:card_id]
    :optional [:send_once :send_condition :disable_links]}))

(mr/def ::notification-dashboard-card.create
  "What a caller gives to create a NotificationDashboardCard, one card of a dashboard notification, in the
  `:dashboard_subscription_dashcards` of its payload: `:card_id` is required, and a row's position is its index."
  [:map {:closed true}
   [:card_id           ::lib.schema.id/card]
   [:dashboard_card_id {:optional true} [:maybe ms/PositiveInt]]
   [:include_csv       {:optional true} [:maybe :boolean]]
   [:include_xls       {:optional true} [:maybe :boolean]]
   [:format_rows       {:optional true} [:maybe :boolean]]
   [:pivot_results     {:optional true} [:maybe :boolean]]])

(mr/def ::notification-dashboard.create
  "What a caller gives to create a NotificationDashboard, with the ordered `:dashboard_subscription_dashcards` it
  sends."
  [:map {:closed true}
   [:dashboard_id                      ::lib.schema.id/dashboard]
   [:parameters                        {:optional true} [:maybe [:sequential ::parameters.schema/parameter-with-optional-type]]]
   [:skip_if_empty                     {:optional true} [:maybe :boolean]]
   [:disable_links                     {:optional true} [:maybe :boolean]]
   [:dashboard_subscription_dashcards  {:optional true} [:maybe [:sequential ::notification-dashboard-card.create]]]])

(mr/def ::notification.create
  "What a caller gives to create a Notification, with the NotificationCard `:payload` of a card notification or the
  NotificationDashboard `:payload` of a dashboard notification."
  (mu/map-of
   notification-properties
   {:required [:payload_type]
    :optional [:active :internal_id :creator_id :payload]}))

(mr/def ::notification-subscription.create
  "What a caller gives to create a NotificationSubscription."
  (mu/map-of
   notification-subscription-properties
   {:required [:type]
    :optional [:notification_id :event_name :cron_schedule :ui_display_type]}))

(mr/def ::notification-recipient.create
  "What a caller gives to create a NotificationRecipient."
  (mu/map-of
   notification-recipient-properties
   {:required [:type]
    :optional [:notification_handler_id :user_id :permissions_group_id :details]}))

(mr/def ::notification-handler.create
  "What a caller gives to create a NotificationHandler, with its `:recipients` and optionally the `:template` to create
  for it."
  (mu/map-of
   notification-handler-properties
   {:required [:channel_type]
    :optional [:notification_id :channel_id :template_id :active :details :template :recipients]}))

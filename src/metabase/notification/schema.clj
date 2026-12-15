(ns metabase.notification.schema
  "Malli schemas for the notification module."
  (:require
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.parameters.schema :as parameters.schema]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::notification
  "A Notification as selected from the app DB: every column of `:notification`."
  [:merge
   ::notification.update
   [:map {:closed true}
    [:id           ms/PositiveInt]]])

(mr/def ::notification.update
  "What an update of a Notification takes: its `:id` and the columns to change, every column of `:notification`."
  [:map {:closed true}
   [:id           ms/PositiveInt]
   [:payload_type {:optional true} [:maybe [:or :keyword :string]]]
   [:active       {:optional true} [:maybe :boolean]]
   [:created_at   {:optional true} [:maybe ms/TemporalInstant]]
   [:updated_at   {:optional true} [:maybe ms/TemporalInstant]]
   [:internal_id  {:optional true} [:maybe :string]]
   [:payload_id   {:optional true} [:maybe ms/PositiveInt]]
   [:creator_id   {:optional true} [:maybe ::lib.schema.id/user]]])

(mr/def ::notification-card
  "A NotificationCard as selected from the app DB: every column of `:notification_card`."
  [:merge
   ::notification-card.update
   [:map {:closed true}
    [:id             ms/PositiveInt]]])

(mr/def ::notification-card.update
  "What an update (or insert) of a NotificationCard accepts: every column of `:notification_card` except `id`, all optional."
  [:map {:closed true}
   [:card_id        {:optional true} [:maybe ::lib.schema.id/card]]
   [:send_once      {:optional true} [:maybe :boolean]]
   [:send_condition {:optional true} [:maybe [:or :keyword :string]]]
   [:created_at     {:optional true} [:maybe ms/TemporalInstant]]
   [:updated_at     {:optional true} [:maybe ms/TemporalInstant]]
   [:disable_links  {:optional true} [:maybe :boolean]]])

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
  [:map {:closed true}
   [:id              {:optional true} ms/PositiveInt]
   [:notification_id {:optional true} ms/PositiveInt]
   [:channel_type    {:decode/json keyword} [:fn {:json-schema {:type "string"}} #(= "channel" (-> % keyword namespace))]]
   [:channel_id      {:optional true} [:maybe ms/PositiveInt]]
   [:template_id     {:optional true} [:maybe ms/PositiveInt]]
   [:active          {:optional true} [:maybe :boolean]]
   [:details         {:optional true} [:maybe ::notification-handler.details]]
   [:created_at      {:optional true} [:maybe [:or ms/TemporalInstant ms/TemporalString]]]
   [:updated_at      {:optional true} [:maybe [:or ms/TemporalInstant ms/TemporalString]]]])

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
  [:map {:closed true}
   [:channel_type    {:optional true} [:maybe [:or :keyword :string]]]
   [:notification_id {:optional true} [:maybe ms/PositiveInt]]
   [:channel_id      {:optional true} [:maybe ms/PositiveInt]]
   [:template_id     {:optional true} [:maybe ms/PositiveInt]]
   [:active          {:optional true} [:maybe :boolean]]
   [:details         {:optional true} [:maybe ::notification-handler.details]]
   [:created_at      {:optional true} [:maybe ms/TemporalInstant]]
   [:updated_at      {:optional true} [:maybe ms/TemporalInstant]]])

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

(mr/def ::notification-recipient
  "A NotificationRecipient as selected from the app DB: every column of `:notification_recipient`."
  [:merge
   ::notification-recipient.update
   [:map {:closed true}
    [:id                      ms/PositiveInt]]])

(mr/def ::notification-recipient.update
  "What an update (or insert) of a NotificationRecipient accepts: every column of `:notification_recipient` except `id`, all optional."
  [:map {:closed true}
   [:notification_handler_id {:optional true} [:maybe ms/PositiveInt]]
   [:type                    {:optional true} [:maybe [:or :keyword :string]]]
   [:user_id                 {:optional true} [:maybe ::lib.schema.id/user]]
   [:permissions_group_id    {:optional true} [:maybe ms/PositiveInt]]
   [:details                 {:optional true} [:maybe ::notification-recipient.details]]
   [:created_at              {:optional true} [:maybe ms/TemporalInstant]]
   [:updated_at              {:optional true} [:maybe ms/TemporalInstant]]])

(mr/def ::notification-subscription
  "A NotificationSubscription as selected from the app DB: every column of `:notification_subscription`."
  [:merge
   ::notification-subscription.update
   [:map {:closed true}
    [:id              ms/PositiveInt]]])

(mr/def ::notification-subscription.update
  "What an update (or insert) of a NotificationSubscription accepts: every column of `:notification_subscription` except `id`, all optional."
  [:map {:closed true}
   [:notification_id {:optional true} [:maybe ms/PositiveInt]]
   [:type            {:optional true} [:maybe [:or :keyword :string]]]
   [:event_name      {:optional true} [:maybe [:or :keyword :string]]]
   [:created_at      {:optional true} [:maybe ms/TemporalInstant]]
   [:cron_schedule   {:optional true} [:maybe :string]]
   [:ui_display_type {:optional true} [:maybe [:or :keyword :string]]]])

(mr/def ::notification-card.create
  "What a caller gives to create a NotificationCard."
  [:map {:closed true}
   [:card_id        ::lib.schema.id/card]
   [:send_once      {:optional true} [:maybe :boolean]]
   [:send_condition {:optional true} [:maybe [:or :keyword :string]]]
   [:disable_links  {:optional true} [:maybe :boolean]]])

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
  [:map {:closed true}
   [:payload_type [:or :keyword :string]]
   [:active       {:optional true} [:maybe :boolean]]
   [:internal_id  {:optional true} [:maybe :string]]
   [:creator_id   {:optional true} [:maybe ::lib.schema.id/user]]
   [:payload      {:optional true} [:maybe [:or ::notification-card.create ::notification-dashboard.create :metabase.notification.models/SystemEventPayload.request]]]])

(mr/def ::notification-subscription.create
  "What a caller gives to create a NotificationSubscription."
  [:map {:closed true}
   [:type            [:or :keyword :string]]
   [:notification_id {:optional true} [:maybe ms/PositiveInt]]
   [:event_name      {:optional true} [:maybe [:or :keyword :string]]]
   [:cron_schedule   {:optional true} [:maybe :string]]
   [:ui_display_type {:optional true} [:maybe [:or :keyword :string]]]])

(mr/def ::notification-recipient.create
  "What a caller gives to create a NotificationRecipient."
  [:map {:closed true}
   [:type                    [:or :keyword :string]]
   [:notification_handler_id {:optional true} [:maybe ms/PositiveInt]]
   [:user_id                 {:optional true} [:maybe ::lib.schema.id/user]]
   [:permissions_group_id    {:optional true} [:maybe ms/PositiveInt]]
   [:details                 {:optional true} [:maybe ::notification-recipient.details]]])

(mr/def ::notification-handler.create
  "What a caller gives to create a NotificationHandler, with its `:recipients` and optionally the `:template` to create
  for it."
  [:map {:closed true}
   [:channel_type    [:or :keyword :string]]
   [:notification_id {:optional true} [:maybe ms/PositiveInt]]
   [:channel_id      {:optional true} [:maybe ms/PositiveInt]]
   [:template_id     {:optional true} [:maybe ms/PositiveInt]]
   [:active          {:optional true} [:maybe :boolean]]
   [:details         {:optional true} [:maybe ::notification-handler.details]]
   [:template        {:optional true} [:maybe :metabase.channel.schema/channel-template.create]]
   [:recipients      {:optional true} [:maybe [:sequential ::notification-recipient.create]]]])

(ns metabase.notification.payload.core
  (:require
   [malli.util :as mut]
   [metabase.appearance.core :as appearance]
   [metabase.notification.db :as notification.db]
   [metabase.notification.models :as models.notification]
   [metabase.notification.payload.execute :as notification.payload.execute]
   [metabase.notification.payload.temp-storage :as notification.payload.temp-storage]
   [metabase.notification.schema :as notification.schema]
   [metabase.parameters.schema :as parameters.schema]
   [metabase.premium-features.core :as premium-features]
   [metabase.system.core :as system]
   [metabase.util.i18n :refer [deferred-tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [metabase.util.match :as match]
   [potemkin :as p]))

(p/import-vars
 [notification.payload.execute
  cleanup-parts!
  dashcard-link-card->part
  execute-dashboard
  execute-dashboard-subscription-card
  link-card-entities
  process-virtual-dashcard
  virtual-card-of-type?]
 [notification.payload.temp-storage
  cleanup!
  cleanable?])

(def ^:private RowTimestamp
  "A `created_at`/`updated_at` column: a `java.time` value on the way out, and -- because clients echo the
  notification they were handed back at us on update -- the ISO string it was encoded as on the way back in."
  [:maybe [:or ms/TemporalInstant ms/TemporalString]])

(def ^:private notification-common-entries
  "Entries every notification map has, whatever its `:payload_type`."
  [[:payload_type                   (into [:enum] notification.schema/notification-types)]
   ;; allow unsaved notification to be sent
   [:id                      {:optional true} [:maybe ms/PositiveInt]]
   [:creator_id              {:optional true} [:maybe ms/PositiveInt]]
   [:active                  {:optional true} :boolean]
   [:created_at              {:optional true} RowTimestamp]
   [:updated_at              {:optional true} RowTimestamp]
   [:subscriptions           {:optional true} [:sequential ::models.notification/NotificationSubscription]]
   ;;  the subscription that triggered this notification
   [:triggering_subscription {:optional true} ::models.notification/NotificationSubscription]
   [:creator                 {:optional true} [:maybe :metabase.users.schema/user]]
   [:handlers                {:optional true}
    [:maybe [:sequential ::notification.schema/notification-handler.hydrated]]]
   [:payload_id              {:optional true} [:maybe ms/PositiveInt]]])

(def ^:private NotificationBase
  "The common notification entries as a closed map, for `[:notification/system-event]` and the other payload types."
  (into [:map {:closed true}] notification-common-entries))

(mr/def ::Notification
  "Schema for the notification."
  [:multi {:dispatch :payload_type}
   ;; system event is a bit special in that part of the payload comes from the event itself
   [:notification/system-event
    (mut/merge NotificationBase [:map {:closed true} [:payload ::models.notification/SystemEventPayload]])]
   [:notification/card
    (mut/merge NotificationBase [:map {:closed true}
                                 [:payload    {:optional true} ::models.notification/NotificationCard]
                                 [:creator_id                  ms/PositiveInt]])]
   [:notification/dashboard
    (mut/merge NotificationBase
               [:map {:closed true}
                [:creator_id ms/PositiveInt]
                ;; replacement of pulse. A stored notification has only `:payload_id` until the send hydrates it.
                [:payload {:optional true}
                 [:map {:closed true}
                  [:id             {:optional true} [:maybe ms/PositiveInt]]
                  [:dashboard_id ms/PositiveInt]
                  [:disable_links  {:optional true} [:maybe :boolean]]
                  [:skip_if_empty  {:optional true} :boolean]
                  [:parameters {:optional true} [:maybe [:sequential ::parameters.schema/parameter-with-optional-type]]]
                  [:dashboard_subscription_dashcards {:optional true}
                   [:sequential [:map {:closed true}
                                 [:card_id                            [:maybe ms/PositiveInt]]
                                 [:dashboard_card_id {:optional true} [:maybe ms/PositiveInt]]
                                 [:include_csv       {:optional true} [:maybe ms/BooleanValue]]
                                 [:include_xls       {:optional true} [:maybe ms/BooleanValue]]
                                 [:format_rows       {:optional true} [:maybe ms/BooleanValue]]
                                 [:pivot_results     {:optional true} [:maybe ms/BooleanValue]]]]]]]])]
   ;; for testing only
   [:notification/testing
    (mut/merge NotificationBase [:map {:closed true}
                                 [:payload {:optional true} [:maybe ::models.notification/SystemEventPayload]]])]])

(mr/def ::NotificationPayload
  "Schema for the notification payload."
  ;; TODO: how do we make this schema closed after :merge?
  [:merge
   [:map
    [:payload_type (into [:enum] notification.schema/notification-types)]
    [:context      [:map]]]
   [:multi {:dispatch :payload_type}
    ;; override payload to add extra-context key
    [:notification/system-event
     [:map
      ;; override the payload with extra context
      [:payload
       [:map {:closed true}
        [:event_topic                   [:fn #(= "event" (-> % keyword namespace))]]
        [:event_info                    [:maybe :map]]
        [:custom       {:optional true} [:maybe :map]]]]]]
    [:notification/dashboard
     [:map
      [:payload [:map
                 [:dashboard_parts             [:sequential ::notification.payload.execute/Part]]
                 [:dashboard                   :map]
                 [:dashboard_subscription      :map]
                 [:style                       :map]
                 [:parameters {:optional true} [:maybe [:sequential :map]]]
                 [:top_level_parameters {:optional true} [:maybe [:sequential :map]]]]]]]
    [:notification/card
     [:map
      [:payload [:map
                 [:card_part         [:maybe ::notification.payload.execute/Part]]
                 [:card              :map]
                 [:style             :map]
                 [:notification_card ::models.notification/NotificationCard]
                 [:subscriptions     [:sequential ::models.notification/NotificationSubscription]]]]]]
    [:notification/testing   :map]]])

(defn- logo-url
  "Return the URL for the application logo. If the logo is the default, return a URL to the Metabase logo.
   For data URIs, returns the raw data URI - the email channel will convert it to an attachment."
  []
  (let [url (appearance/application-logo-url)]
    (if (= url "app/assets/img/logo.svg")
      "http://static.metabase.com/email_logo.png"
      url)))

(defn- button-style
  "Return a CSS style string for a button with the given color."
  [color]
  (str "display: inline-block; "
       "box-sizing: border-box; "
       "padding: 0.5rem 1.375rem; "
       "font-size: 1.063rem; "
       "font-weight: bold; "
       "text-decoration: none; "
       "cursor: pointer; "
       "color: #fff; "
       "border: 1px solid " color "; "
       "background-color: " color "; "
       "border-radius: 4px;"))

(defn- default-context
  []
  ;; DO NOT delete or rename these fields, they are used in the notification templates
  {:application_name     (appearance/application-name)
   :application_color    (appearance/application-color)
   :application_logo_url (logo-url)
   :include_branding     (not (premium-features/enable-whitelabeling?))
   :site_name            (appearance/site-name)
   :site_url             (system/site-url)
   :admin_email          (system/admin-email)
   :style                {:button (button-style (appearance/application-color))}})

(defmulti payload
  "Given a notification info, return the notification payload."
  {:arglists '([notification-info])}
  :payload_type)

(mu/defn notification-payload :- ::NotificationPayload
  "Realize notification-info with :context and :payload."
  [notification :- ::Notification]
  (assoc (select-keys notification [:payload_type :creator_id])
         :creator (notification.db/user-summary (:creator_id notification))
         :payload (match/replace-all (payload notification)
                    {:lib/metadata _} (dissoc &match :lib/metadata))
         :context (default-context)))

(defmulti skip-reason
  "Determine whether a notification should be sent. Default to nil."
  {:arglists '([notification-payload])}
  :payload_type)

(defmethod skip-reason :default
  [_notification-payload]
  nil)

(defmulti handler-skip-reason
  "Determine whether the send to one `handler` should be skipped although the notification as a whole is sent. Default
  to nil. The handler is hydrated, and `notification-payload` is the output of [[notification-payload]]."
  {:arglists '([notification-payload handler])}
  (fn [notification-payload _handler]
    (:payload_type notification-payload)))

(defmethod handler-skip-reason :default
  [_notification-payload _handler]
  nil)

(def skip-reason->message
  "Warning message for why a notification send was skipped"
  {:empty         (deferred-tru "No results")
   :archived      (deferred-tru "Archived")
   :goal-not-met  (deferred-tru "Goal not met")
   :no-access     (deferred-tru "The creator cannot read the dashboard")
   :no-recipients (deferred-tru "No recipients")})

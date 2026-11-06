(ns metabase.notification.models
  "A notification have:
  - a payload
  - more than one subscriptions
  - more than one handlers where each handler has a channel, optionally a template, and more than one recpients."
  (:require
   [clojure.string :as str]
   [malli.core :as mc]
   [malli.util :as mut]
   [medley.core :as m]
   [metabase.api.common :as api]
   [metabase.channel.models.channel :as models.channel]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.models.interface :as mi]
   [metabase.models.util.spec-update :as models.u.spec-update]
   [metabase.notification.db :as notification.db]
   [metabase.notification.schema :as notification.schema]
   [metabase.notification.task.send-trigger :as notification.task.send-trigger]
   [metabase.permissions.core :as perms]
   [metabase.permissions.schema :as permissions.schema]
   [metabase.premium-features.core :as premium-features :refer [defenterprise]]
   [metabase.queries.schema :as queries.schema]
   [metabase.users.schema :as users.schema]
   [metabase.util :as u]
   [metabase.util.cron :as u.cron]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [metabase.util.recognitum :as u.rec]
   [metabase.util.recognitum.malli :as mrec]
   [methodical.core :as methodical]
   [recognitum.core :as rec]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(methodical/defmethod t2/table-name :model/Notification             [_model] :notification)
(methodical/defmethod t2/table-name :model/NotificationSubscription [_model] :notification_subscription)
(methodical/defmethod t2/table-name :model/NotificationHandler      [_model] :notification_handler)
(methodical/defmethod t2/table-name :model/NotificationRecipient    [_model] :notification_recipient)
(methodical/defmethod t2/table-name :model/NotificationCard         [_model] :notification_card)

(doseq [model [:model/Notification
               :model/NotificationSubscription
               :model/NotificationHandler
               :model/NotificationRecipient
               :model/NotificationCard]]
  (doto model
    (derive :metabase/model)
    (derive (if (= model :model/NotificationSubscription)
              :hook/created-at-timestamped?
              :hook/timestamped?))))

;; ------------------------------------------------------------------------------------------------;;
;;                                       :model/Notification                                       ;;
;; ------------------------------------------------------------------------------------------------;;

(def ^:private RowTimestamp
  "A `created_at`/`updated_at` column: a `java.time` value on the way out, and -- because clients echo the
  notification they were handed back at us on update -- the ISO string it was encoded as on the way back in."
  [:maybe [:or ms/TemporalInstant ms/TemporalString]])

(mr/def ::EchoedUser
  "A hydrated User as a client hands it back on update: a `::users.schema/user` whose timestamps may be the ISO strings
  they were encoded as on the way out."
  [:merge
   ::users.schema/user
   [:map {:closed true}
    [:date_joined {:optional true} RowTimestamp]
    [:last_login  {:optional true} RowTimestamp]]])

(def notification-types
  "Set of valid notification types."
  #{:notification/system-event
    :notification/dashboard
    :notification/card
    ;; for testing only
    :notification/testing})

(t2/deftransforms :model/Notification
  {:payload_type (mi/transform-validator mi/transform-keyword (partial mi/assert-enum notification-types))})

(t2/define-after-select :model/Notification
  [notification]
  (dissoc notification :internal_id))

(methodical/defmethod t2/batched-hydrate [:model/Notification :subscriptions]
  "Batch hydration NotificationSubscriptions for a list of Notifications."
  [_model k notifications]
  (mi/instances-with-hydrated-data
   notifications k
   #(group-by :notification_id
              (notification.db/subscriptions-for-notifications (map :id notifications)))
   :id
   {:default []}))

(methodical/defmethod t2/batched-hydrate [:default :payload]
  "Batch hydration payloads for a list of Notifications."
  [_model k notifications]
  (let [payload-type->ids        (u/group-by :payload_type :payload_id
                                             conj #{}
                                             notifications)
        payload-type+id->payload (into {}
                                       (for [[payload-type payload-ids] payload-type->ids]
                                         (case payload-type
                                           :notification/card
                                           (let [notification-cards (t2/hydrate (notification.db/notification-cards payload-ids) :card)]
                                             (into {} (for [nc notification-cards]
                                                        [[:notification/card (:id nc)] nc])))
                                           {[payload-type nil] nil})))]
    (for [notification notifications]
      (assoc notification k
             (get payload-type+id->payload [(:payload_type notification)
                                            (:payload_id notification)])))))

(methodical/defmethod t2/batched-hydrate [:model/Notification :handlers]
  "Batch hydration NotificationHandlers for a list of Notifications"
  [_model k notifications]
  (mi/instances-with-hydrated-data
   notifications k
   #(group-by :notification_id
              (notification.db/handlers-for-notifications (map :id notifications)))
   :id
   {:default []}))

(defn- notification-entries
  "Entries every notification map has, whatever its `:payload_type`."
  [{:keys [with-id?]}]
  (cond->> [[:payload_type                  (ms/enum-decode-keyword notification-types)]
            [:active       {:optional true} [:maybe :boolean]]
            [:internal_id  {:optional true} [:maybe :string]]
            [:creator_id   {:optional true} [:maybe ms/PositiveInt]]
            [:created_at   {:optional true} RowTimestamp]
            [:updated_at   {:optional true} RowTimestamp]]
    with-id? (into [[:id {:optional true} ms/PositiveInt]])))

(def ^:private notification-by-payload-type
  "The columns of a notification that depend on its `:payload_type`."
  [:multi {:decode/normalize lib.schema.common/normalize-map-no-kebab-case
           :dispatch         (comp keyword :payload_type)}
   [:notification/system-event
    [:map [:payload_id {:optional true} nil?]]]
   [:notification/card
    ;; both optional during creation
    [:map
     [:payload_id {:optional true} int?]
     [:creator_id {:optional true} int?]]]
   [:notification/testing :any]])

(mr/def ::Notification
  [:merge
   (into [:map {:closed true}] (notification-entries {:with-id? true}))
   notification-by-payload-type])

;; ------------------------------------------------------------------------------------------------;;
;;                               :model/NotificationSubscription                                   ;;
;; ------------------------------------------------------------------------------------------------;;

(def ^:private subscription-types
  #{:notification-subscription/system-event
    :notification-subscription/cron})

(def ^:private subscription-ui-display-types
  #{:cron/raw
    :cron/builder
    nil})

(t2/deftransforms :model/NotificationSubscription
  {:type            (mi/transform-validator mi/transform-keyword (partial mi/assert-enum subscription-types))
   :event_name      (mi/transform-validator mi/transform-keyword (partial mi/assert-namespaced "event"))
   :ui_display_type (mi/transform-validator mi/transform-keyword (partial mi/assert-enum subscription-ui-display-types))})

(def ^:private subscription-by-type
  "The columns of a subscription that depend on its `:type`."
  [:multi {:decode/normalize lib.schema.common/normalize-map-no-kebab-case
           :dispatch         (comp keyword :type)}
   [:notification-subscription/system-event
    [:map
     [:event_name                     [:or :keyword :string]]
     [:cron_schedule {:optional true} nil?]]]
   [:notification-subscription/cron
    [:map
     [:cron_schedule                    :string]
     [:event_name      {:optional true} nil?]
     ;; enum values can change depending on UI
     [:ui_display_type {:optional true} [:maybe (into [:enum] subscription-ui-display-types)]]]]])

(defn- notification-subscription-schema
  [{:keys [with-id?]}]
  [:merge
   (into [:map {:closed true}]
         (cond->> [[:type                             (ms/enum-decode-keyword subscription-types)]
                   [:notification_id {:optional true} ms/PositiveInt]
                   [:ui_display_type {:optional true} [:maybe [:or :keyword :string]]]
                   [:created_at      {:optional true} RowTimestamp]]
           with-id? (into [[:id {:optional true} :int]])))
   subscription-by-type])

(mr/def ::NotificationSubscription
  "Schema for :model/NotificationSubscription."
  (notification-subscription-schema {:with-id? true}))

(mr/def ::CreateNotificationSubscriptionParams
  "Schema for :model/NotificationSubscription on a create request."
  (notification-subscription-schema {:with-id? false}))

;; ------------------------------------------------------------------------------------------------;;
;;                                  :model/NotificationHandler                                     ;;
;; ------------------------------------------------------------------------------------------------;;

(t2/deftransforms :model/NotificationHandler
  {:channel_type (mi/transform-validator mi/transform-keyword (partial mi/assert-namespaced "channel"))})

(methodical/defmethod t2/batched-hydrate [:default :channel]
  "Batch hydration Channels for a list of NotificationHandlers"
  [_model k notification-handlers]
  (mi/instances-with-hydrated-data
   notification-handlers k
   #(when-let [channel-ids (seq (keep :channel_id notification-handlers))]
      (notification.db/active-channels-by-id channel-ids))
   :channel_id
   {:default nil}))

(methodical/defmethod t2/batched-hydrate [:default :template]
  "Batch hydration ChannelTemplates for a list of NotificationHandlers"
  [_model k notification-handlers]
  (mi/instances-with-hydrated-data
   notification-handlers k
   #(when-let [template-ids (seq (keep :template_id notification-handlers))]
      (notification.db/channel-templates-by-id template-ids))
   :template_id
   {:default nil}))

(methodical/defmethod t2/batched-hydrate [:model/NotificationHandler :recipients]
  "Batch hydration NotificationRecipients for a list of NotificationHandlers"
  [_model k notification-handlers]
  (mi/instances-with-hydrated-data
   notification-handlers
   k
   #(group-by :notification_handler_id
              (notification.db/recipients-for-handlers (map :id notification-handlers)))
   :id
   {:default []}))

(methodical/defmethod t2/batched-hydrate [:default :recipients-detail]
  "Batch hydration of details (user, group members) for NotificationRecipients.
  Only active users are attached as :user; deactivated users get :user nil so they
  don't receive notifications (GDGT-1927)."
  [_model _k recipients]
  (-> (group-by :type recipients)
      (m/update-existing :notification-recipient/user
                         (fn [recipients]
                           (let [id->user (when (seq recipients)
                                            (notification.db/active-users-by-id (map :user_id recipients)))]
                             (mapv #(assoc % :user (id->user (:user_id %))) recipients))))
      (m/update-existing :notification-recipient/group
                         (fn [recipients]
                           (t2/hydrate recipients [:permissions_group :members])))
      vals
      flatten))

(defn- notification-handler-schema
  [{:keys [with-id?]}]
  (into [:map {:closed true}]
        (cond->> [;; optional during insertion
                  [:notification_id {:optional true}       ms/PositiveInt]
                  [:channel_type    {:decode/json keyword} [:fn {:json-schema {:type "string"}} #(= "channel" (-> % keyword namespace))]]
                  [:channel_id      {:optional true}       [:maybe ms/PositiveInt]]
                  [:template_id     {:optional true}       [:maybe ms/PositiveInt]]
                  [:active          {:optional true}       [:maybe :boolean]]
                  [:created_at      {:optional true}       RowTimestamp]
                  [:updated_at      {:optional true}       RowTimestamp]]
          with-id? (into [[:id {:optional true} ms/PositiveInt]]))))

(mr/def ::NotificationHandler
  (notification-handler-schema {:with-id? true}))

(mr/def ::CreateNotificationHandlerParams
  "Schema for :model/NotificationHandler on a create request."
  (notification-handler-schema {:with-id? false}))

;; ------------------------------------------------------------------------------------------------;;
;;                                   :model/NotificationRecipient                                  ;;
;; ------------------------------------------------------------------------------------------------;;

(def ^:private notification-recipient-types
  #{:notification-recipient/user
    :notification-recipient/group
    :notification-recipient/raw-value
    :notification-recipient/template})

(t2/deftransforms :model/NotificationRecipient
  {:type    (mi/transform-validator mi/transform-keyword (partial mi/assert-enum notification-recipient-types))
   :details (mi/transform-encrypted-json "notification_recipient.details")})

(def ^:private recipient-by-type
  "The columns of a recipient that depend on its `:type`."
  [:multi {:decode/normalize lib.schema.common/normalize-map-no-kebab-case
           :dispatch         (comp keyword :type)}
   [:notification-recipient/user
    [:map
     [:user_id                               ms/PositiveInt]
     [:permissions_group_id {:optional true} :nil]
     [:details              {:optional true} [:fn {:json-schema {:anyOf [{:type "null"} {:type "object" :maxProperties 0}]}} empty?]]
     [:user                 {:optional true} [:maybe ::EchoedUser]]]]
   [:notification-recipient/group
    [:map
     [:permissions_group_id                  ms/PositiveInt]
     [:user_id              {:optional true} :nil]
     [:details              {:optional true} [:fn {:json-schema {:anyOf [{:type "null"} {:type "object" :maxProperties 0}]}} empty?]]
     [:permissions_group    {:optional true} [:maybe [:merge
                                                      ::permissions.schema/permissions-group
                                                      [:map {:closed true}
                                                       [:members {:optional true} [:sequential ::permissions.schema/permissions-group.member]]]]]]]]
   [:notification-recipient/raw-value
    [:map
     [:details                               [:map {:closed true}
                                              [:value :string]
                                              [:channel_id {:optional true} [:maybe :string]]]]
     [:user_id              {:optional true} :nil]
     [:permissions_group_id {:optional true} :nil]]]
   [:notification-recipient/template
    [:map
     [:details                               [:map {:closed true}
                                              [:pattern                      :string]
                                              [:is_optional {:optional true} :boolean]]]
     [:user_id              {:optional true} :nil]
     [:permissions_group_id {:optional true} :nil]]]])

(defn- notification-recipient-schema
  [{:keys [with-id?]}]
  [:merge
   (into [:map {:closed true}]
         (cond->> [[:type                                    (ms/enum-decode-keyword notification-recipient-types)]
                   [:notification_handler_id {:optional true} ms/PositiveInt]
                   [:created_at              {:optional true} RowTimestamp]
                   [:updated_at              {:optional true} RowTimestamp]]
           with-id? (into [[:id {:optional true} ms/PositiveInt]])))
   recipient-by-type])

(mr/def ::NotificationRecipient
  "Schema for :model/NotificationRecipient."
  (notification-recipient-schema {:with-id? true}))

(mr/def ::CreateNotificationRecipientParams
  "Schema for :model/NotificationRecipient on a create request."
  (notification-recipient-schema {:with-id? false}))

(defenterprise validate-email-domains!
  "Check that whether `email-addresses` are allowed based on the value of the [[subscription-allowed-domains]] Setting,
  if set. This function no-ops if `subscription-allowed-domains` is unset or if we do not have a premium token with the
  `:email-allow-list` feature." metabase-enterprise.advanced-config.models.notification
  [_email-addresses]
  nil)

;; ------------------------------------------------------------------------------------------------;;
;;                                     :model/NotificationCard                                     ;;
;; ------------------------------------------------------------------------------------------------;;

(def card-subscription-send-conditions
  "Set of valid send conditions for NotificationCard."
  #{:has_result
    :goal_above
    :goal_below})

(t2/deftransforms :model/NotificationCard
  {:send_condition (mi/transform-validator mi/transform-keyword (partial mi/assert-enum card-subscription-send-conditions))})

(def ^:private notification-card-entries
  [[:card_id                          ms/PositiveInt]
   [:notification_id {:optional true} [:maybe ms/PositiveInt]]
   ;; the hydrated Card, echoed back by clients on update; nothing here reads it
   [:card            {:optional true} [:maybe [:merge
                                               ::queries.schema/card.update
                                               [:map {:closed true}
                                                [:id                     ms/PositiveInt]
                                                ;; a metric's Card row describes its query on the way out of the database
                                                [:query_description      {:optional true} [:maybe :string]]
                                                [:created_at             {:optional true} RowTimestamp]
                                                [:updated_at             {:optional true} RowTimestamp]
                                                [:last_used_at           {:optional true} RowTimestamp]
                                                [:cache_invalidated_at   {:optional true} RowTimestamp]
                                                [:initially_published_at {:optional true} RowTimestamp]]]]]
   [:send_condition  {:optional true} (ms/enum-decode-keyword card-subscription-send-conditions)]
   [:send_once       {:optional true} :boolean]
   [:disable_links   {:optional true} [:maybe :boolean]]
   [:created_at      {:optional true} RowTimestamp]
   [:updated_at      {:optional true} RowTimestamp]])

(defn- notification-card-schema
  [{:keys [with-id?]}]
  (into [:map {:closed true}]
        (cond->> notification-card-entries
          ;; nil on an unsaved notification, e.g. the one POST /api/pulse/test builds to send a test alert
          with-id? (into [[:id {:optional true} [:maybe ms/PositiveInt]]]))))

(mr/def ::NotificationCard
  "Schema for :model/NotificationCard."
  (notification-card-schema {:with-id? true}))

(mr/def ::CreateNotificationCardParams
  "Schema for :model/NotificationCard on a create request."
  (notification-card-schema {:with-id? false}))

;; ------------------------------------------------------------------------------------------------;;
;;                                      Proven rows and trees                                      ;;
;; ------------------------------------------------------------------------------------------------;;

;; Each table has a row type whose checks read only the row and reference data. A field's schema is its entry in the
;; table's Malli schema above; the entries that depend on the row's type are one ordinary check. The parent keys
;; `notification_id` and `notification_handler_id` are not fields: persistence assigns them. Production code writes
;; these tables only in the gates below, which take sealed values (lint: `:metabase/unproven-write`).

(defn- entry-schemas
  "A map from each entry's key to its schema, for the entries of a `[:map props & entries]` schema."
  [[_map _props & entries]]
  (into {} (map (juxt first peek)) entries))

(def ^:private notification-column
  (entry-schemas (into [:map {}] (notification-entries {:with-id? true}))))

(def ^:private notification-card-column
  (entry-schemas (notification-card-schema {:with-id? true})))

(def ^:private subscription-column
  (entry-schemas (second (notification-subscription-schema {:with-id? true}))))

(def ^:private handler-column
  (entry-schemas (notification-handler-schema {:with-id? true})))

(def ^:private recipient-column
  (entry-schemas (second (notification-recipient-schema {:with-id? true}))))

(mrec/defproven NotificationRow
                [^:optional id           :- (notification-column :id)
                 payload_type            :- (notification-column :payload_type)
                 ^:optional active       :- (notification-column :active)
                 ^:optional creator_id   :- (notification-column :creator_id)
                 ^:optional internal_id  :- (notification-column :internal_id)
                 ^:optional payload_id]
  rec/checks
  (payload-type-columns []
    "the notification's columns fit its payload type"
    (mrec/schema-check notification-by-payload-type (u.rec/row-entries [payload_type] [creator_id payload_id]))))

(mrec/defproven NotificationCardRow
                [^:optional id             :- (notification-card-column :id)
                 card_id                   :- (notification-card-column :card_id)
                 ^:optional send_condition :- (notification-card-column :send_condition)
                 ^:optional send_once      :- (notification-card-column :send_once)
                 ^:optional disable_links  :- (notification-card-column :disable_links)])

(mrec/defproven SubscriptionRow
                [^:optional id              :- (subscription-column :id)
                 type                       :- (subscription-column :type)
                 ^:optional event_name
                 ^:optional cron_schedule
                 ^:optional ui_display_type :- (subscription-column :ui_display_type)]
  ^{:when-extant cron_schedule}
  u.cron/schedule
  (cron [] cron_schedule)
  rec/checks
  (type-columns []
    "the subscription's columns fit its type"
    (mrec/schema-check subscription-by-type
                       (u.rec/row-entries [type] [event_name cron_schedule ui_display_type]))))

(mrec/defproven HandlerRow
                [^:optional id          :- (handler-column :id)
                 channel_type           :- (handler-column :channel_type)
                 ^:optional channel_id  :- (handler-column :channel_id)
                 ^:optional template_id :- (handler-column :template_id)
                 ^:optional active      :- (handler-column :active)]
  rec/checks
  (template-matches-channel-type []
    "the handler's template is for the handler's channel type"
    (rec/when-extant template_id
                     (or (nil? template_id)
                         (= channel_type (:channel_type (rec/fetch notification.db/channel-templates-by-id template_id))))))
  (channel-matches-channel-type []
    "the handler's channel is of the handler's channel type"
    (rec/when-extant channel_id
                     (or (nil? channel_id)
                         ;; a channel that does not exist is the foreign key's to refuse
                         (let [channel-type (rec/fetch notification.db/channel-types channel_id)]
                           (or (nil? channel-type)
                               (= channel_type channel-type)))))))

(mrec/defproven RecipientRow
                [^:optional id :- (recipient-column :id)
                 type          :- (recipient-column :type)
                 ^:optional user_id
                 ^:optional permissions_group_id
                 ^:optional details]
  rec/checks
  (type-columns []
    "the recipient's columns fit its type"
    (mrec/schema-check recipient-by-type (u.rec/row-entries [type] [user_id permissions_group_id details])))
  ^::u.rec/permission
  (email-domain-allowed [type-columns]
                        "an email address recipient is in a domain the instance allows"
                        (let [value (when (and (= :notification-recipient/raw-value (keyword type)) (rec/extant? details))
                                      (:value details))]
                          (if (u/email? value)
                            (try
                              (validate-email-domains! [value])
                              true
                              (catch clojure.lang.ExceptionInfo e
                                {:message (ex-message e)}))
                            true))))

(defn- sealed-row-of?
  "Whether `x` is a sealed value of `class`."
  [^Class class x]
  (and (instance? class x) (rec/sealed? x)))

(rec/defproven StoredHandler
               [handler recipients ^:optional template ^:optional channel]
  rec/checks
  (handler [] (sealed-row-of? HandlerRow handler))
  (recipients [] (and (sequential? recipients) (every? #(sealed-row-of? RecipientRow %) recipients)))
  (template [] (map? template))
  (channel [] (map? channel))
  (email-recipients-are-addresses []
    "an email handler's raw-value recipients are email addresses"
    (or (not= :channel/email (keyword (::channel_type handler)))
        (let [values (keep (fn [r] (when (= :notification-recipient/raw-value (keyword (::type r)))
                                     (:value (::details r))))
                           recipients)]
          (or (every? u/email? values)
              {:not-addresses (vec (remove u/email? values))}))))
  (inline-template-matches-channel-type []
    "the handler's inline template is for the handler's channel type"
    (rec/when-extant template
                     (= (keyword (::channel_type handler)) (keyword (:channel_type template))))))

(rec/defproven StoredNotification
               [notification ^:optional payload subscriptions handlers]
  rec/checks
  (notification [] (sealed-row-of? NotificationRow notification))
  (payload [] (sealed-row-of? NotificationCardRow payload))
  (subscriptions [] (and (sequential? subscriptions) (every? #(sealed-row-of? SubscriptionRow %) subscriptions)))
  (handlers [] (and (sequential? handlers) (every? #(sealed-row-of? StoredHandler %) handlers)))
  (payload-matches-payload-type []
    "a card notification has card settings, and no other notification has them"
    (= (= :notification/card (keyword (::payload_type notification)))
       (rec/extant? payload))))

(def ^:private row-types
  "The row type of each notification model."
  {:model/Notification             NotificationRow
   :model/NotificationCard         NotificationCardRow
   :model/NotificationSubscription SubscriptionRow
   :model/NotificationHandler      HandlerRow
   :model/NotificationRecipient    RecipientRow})

(def ^:private keyword-columns
  #{:payload_type :send_condition :type :event_name :ui_display_type :channel_type})

(defn- row-draft
  "A draft of the row type `type` from `m`, a row in the API's shape: the type's columns that `m` holds, enum columns
  as keywords. A nil `:cron_schedule` is left out, since only a cron subscription has one."
  [type m]
  (rec/clean
   (into (rec/draft type)
         (keep (fn [[k v]]
                 (when (simple-keyword? k)
                   [(keyword "metabase.notification.models" (name k))
                    (if (and (keyword-columns k) (string? v)) (keyword v) v)])))
         (cond-> m
           (nil? (:cron_schedule m)) (dissoc :cron_schedule)))))

(defn- handler-draft
  [templated-handler-ids {:keys [template channel recipients] :as handler}]
  (cond-> (assoc (rec/draft StoredHandler)
                 ::handler    (row-draft HandlerRow
                                         (cond
                                           ;; an inline template's id is assigned when it is written
                                           (map? template)
                                           (dissoc handler :template_id)

                                           ;; [[notification-update-spec]] deletes the template of a stored handler
                                           ;; whose new body has none, and clears its id
                                           (and (nil? template) (contains? templated-handler-ids (:id handler)))
                                           (assoc handler :template_id nil)

                                           :else
                                           handler))
                 ::recipients (mapv #(row-draft RecipientRow %) recipients))
    (map? template) (assoc ::template template)
    (map? channel)  (assoc ::channel channel)))

(defn stored-notification-draft
  "A draft of a [[StoredNotification]] from `notification`, a notification map in the API's shape: its own columns,
  plus `:payload` (a card notification's settings), `:subscriptions`, and `:handlers`, each with `:recipients` and an
  optional inline `:template` or `:channel`. `existing` is the hydrated notification an update writes over."
  ([notification]
   (stored-notification-draft notification nil))
  ([{:keys [payload subscriptions handlers] :as notification} existing]
   (let [templated-handler-ids (into #{} (comp (filter :template) (keep :id)) (:handlers existing))]
     (cond-> (assoc (rec/draft StoredNotification)
                    ::notification  (row-draft NotificationRow notification)
                    ::subscriptions (mapv #(row-draft SubscriptionRow %) subscriptions)
                    ::handlers      (mapv #(handler-draft templated-handler-ids %) handlers))
       (= :notification/card (keyword (:payload_type notification)))
       (assoc ::payload (row-draft NotificationCardRow (or payload {})))))))

(def messages
  "Translated messages for the checks of the stored notification types, for [[u.rec/seal!]]."
  (merge u.cron/schedule-messages
         ;; the shape check of each column is named after it
         (into {}
               (for [type  (vals row-types)
                     check (rec/checks-of rec/shape type)]
                 [check (fn [data] (tru "Invalid {0}: {1}" (name check) (pr-str data)))]))
         {::template-matches-channel-type        (fn [_] (tru "Channel type and template type mismatch"))
          ::inline-template-matches-channel-type (fn [_] (tru "Channel type and template type mismatch"))
          ::channel-matches-channel-type         (fn [_] (tru "The handler''s channel type does not match its channel."))
          ::email-domain-allowed                 (fn [{:keys [message]}] message)
          ::email-recipients-are-addresses       (fn [{:keys [not-addresses]}]
                                                   (tru "Not an email address: {0}" (str/join ", " not-addresses)))
          ::payload-matches-payload-type         (fn [_] (tru "A card notification needs its card settings."))
          ::payload-type-columns                 (fn [data] (tru "Invalid notification: {0}" (pr-str data)))
          ::type-columns                         (fn [data] (tru "Invalid notification row: {0}" (pr-str data)))}))

(defn seal-stored-notification
  "Seal [[stored-notification-draft]] of `notification`, or throw an HTTP error for the first failed check."
  [notification]
  (u.rec/seal-all! (stored-notification-draft notification) messages))

(defn row-value
  "A row value of `model`'s row type from `attributes`, a row on its way to the app DB; throws an HTTP error
  when a check fails."
  [model attributes]
  (u.rec/seal! (row-draft (row-types model) attributes) messages))

;; ------------------------------------------------------------------------------------------------;;
;;                                              Hooks                                              ;;
;; ------------------------------------------------------------------------------------------------;;

(t2/define-before-update :model/Notification
  [instance]
  (when (contains? (t2/changes instance) :active)
    (let [subscriptions (notification.db/cron-subscriptions-for-notification (:id instance))]
      (doseq [subscription subscriptions]
        (if (:active instance)
          (notification.task.send-trigger/update-subscription-trigger! subscription)
          (notification.task.send-trigger/delete-trigger-for-subscription! (:id subscription))))))
  instance)

(t2/define-before-delete :model/Notification
  [instance]
  (doseq [subscription-id (notification.db/cron-subscription-ids-for-notification (:id instance))]
    (notification.task.send-trigger/delete-trigger-for-subscription! subscription-id))
  (when-let [payload-id (:payload_id instance)]
    (case (:payload_type instance)
      :notification/card (notification.db/delete-notification-card! payload-id)))
  instance)

(t2/define-after-insert :model/NotificationSubscription
  [instance]
  (notification.task.send-trigger/update-subscription-trigger! instance)
  instance)

(t2/define-before-update :model/NotificationSubscription
  [instance]
  (notification.task.send-trigger/update-subscription-trigger! instance)
  instance)

(t2/define-before-delete :model/NotificationSubscription
  [instance]
  (notification.task.send-trigger/delete-trigger-for-subscription! (:id instance))
  instance)

(t2/define-before-insert :model/NotificationCard
  [instance]
  (merge {:send_condition :has_result
          :send_once      false}
         instance))

;; ------------------------------------------------------------------------------------------------;;
;;                                          Update Spec                                            ;;
;; ------------------------------------------------------------------------------------------------;;

(models.u.spec-update/define-spec notification-update-spec
  "Spec for updating a notification."
  {:model        :model/Notification
   ;; `:creator_id` is here so PUT can flow ownership reassignment through the same spec write as
   ;; the rest of the row. Authorization is the write's `creator-change-allowed` check.
   :compare-cols [:active :creator_id]
   :extra-cols   [:payload_type :internal_id :payload_id]
   :nested-specs [[:payload       {:model        :model/NotificationCard
                                   :compare-cols [:send_condition :send_once]
                                   :extra-cols   [:card_id]}]
                  [:subscriptions {:model        :model/NotificationSubscription
                                   :fk-column    :notification_id
                                   :compare-cols [:notification_id :type :event_name :cron_schedule :ui_display_type]
                                   :multi-row?   true}]
                  [:handlers      {:model        :model/NotificationHandler
                                   :fk-column    :notification_id
                                   :compare-cols [:notification_id :channel_type :channel_id :template_id :active]
                                   :multi-row?   true
                                   :nested-specs [[:recipients {:model        :model/NotificationRecipient
                                                                :fk-column    :notification_handler_id
                                                                :compare-cols [:notification_handler_id :type :user_id :permissions_group_id :details]
                                                                :multi-row?   true}]
                                                  [:template   {:model         :model/ChannelTemplate
                                                                :ref-in-parent :template_id
                                                                :compare-cols  [:channel_type :name :details]}]]}]]})

(defn- update-input-entries
  "Entries from `entries` whose key `spec` uses on update."
  [entries {:keys [compare-cols extra-cols nested-specs multi-row? id-col]}]
  (let [allowed (into (set (concat compare-cols extra-cols (map first nested-specs)))
                      ;; multi-row rows are matched by their body-supplied id, so keep the id entry
                      (when multi-row? [id-col]))]
    (filterv (comp allowed first) entries)))

(mr/def ::NotificationCardUpdate
  "::NotificationCard restricted to what the update spec writes - `:id` comes from the URL's notification."
  (into [:map {:closed true}]
        (update-input-entries notification-card-entries
                              (second (m/find-first (comp #{:payload} first)
                                                    (:nested-specs notification-update-spec))))))

;; ------------------------------------------------------------------------------------------------;;
;;                                            Helpers                                              ;;
;; ------------------------------------------------------------------------------------------------;;

(defn validate-email-handlers!
  "Validate the domains of external emails for email handlers."
  [handlers]
  ;; validate email domain of all the external email recipients
  (some->> handlers
           (filter #(= :channel/email (:channel_type %)))
           (mapcat :recipients)
           (filter #(= :notification-recipient/raw-value (:type %)))
           (map #(get-in % [:details :value]))
           validate-email-domains!))

;; ------------------------------------------------------------------------------------------------;;
;;                                         Permissions                                             ;;
;; ------------------------------------------------------------------------------------------------;;

(defn may-subscribe?
  "Whether the current user holds the subscription permission, where advanced permissions ask for it."
  []
  (or (not (premium-features/enable-advanced-permissions?))
      (perms/current-user-has-application-permissions? :subscription)))

(defn payload-readable?
  "Whether the current user can read the payload of `notification`; `card` is its card, nil when it has none or the
  card is not on file."
  [notification card]
  (case (keyword (:payload_type notification))
    :notification/card         (boolean (some-> card mi/can-read?))
    :notification/system-event (mi/superuser?)
    :notification/testing      true))

(defn current-user-can-read-payload?
  "Check if the current user can read the payload of a notification."
  [notification]
  (let [card-id (-> notification :payload :card_id)]
    (payload-readable? notification (when card-id (get (notification.db/cards-by-id [card-id]) card-id)))))

(defn visible-recipient?
  "Whether `viewer` may see the user `recipient` among the recipients of an alert or a subscription. Superusers see
  every user. Sandboxed and impersonated users see only themselves. Other users see the users of their own tenant;
  a user with no tenant sees the users with no tenant.

  `viewer` holds `:id`, `:is_superuser`, `:tenant_id` and `:sandboxed-or-impersonated?`; `recipient` holds `:id` and
  `:tenant_id`."
  [{viewer-id :id :keys [is_superuser tenant_id sandboxed-or-impersonated?]} recipient]
  (cond
    is_superuser               true
    sandboxed-or-impersonated? (= viewer-id (:id recipient))
    :else                      (= tenant_id (:tenant_id recipient))))

(defn- current-viewer
  "The current user as the `viewer` of [[visible-recipient?]]."
  []
  (let [superuser? (boolean api/*is-superuser?*)]
    {:id                         api/*current-user-id*
     :is_superuser               superuser?
     :tenant_id                  (:tenant_id @api/*current-user*)
     :sandboxed-or-impersonated? (and (not superuser?) (perms/sandboxed-or-impersonated-user?))}))

(defn recipient-visibility
  "A predicate on user ids: whether the current user may see that user among recipients ([[visible-recipient?]]). A
  nil id, a recipient that is not a user, is visible. `user-ids` are the ids it will be asked about: their tenants
  are read in one query, and none when the current user is a superuser or sandboxed or impersonated.
  `known-tenant-ids` maps ids whose tenant the caller already has to that tenant; those are not read."
  ([user-ids]
   (recipient-visibility user-ids {}))
  ([user-ids known-tenant-ids]
   (let [{:keys [is_superuser sandboxed-or-impersonated?] :as viewer} (current-viewer)
         unknown    (vec (distinct (remove #(contains? known-tenant-ids %) user-ids)))
         tenant-ids (merge known-tenant-ids
                           (when-not (or is_superuser sandboxed-or-impersonated? (empty? unknown))
                             (update-vals (notification.db/users-by-id unknown) :tenant_id)))]
     (fn [user-id]
       (or (nil? user-id)
           (visible-recipient? viewer {:id user-id :tenant_id (get tenant-ids user-id)}))))))

(defn filter-visible-recipients
  "`notifications`, hydrated, with the user recipients the current user may not see removed from each handler."
  [notifications]
  (let [visible? (recipient-visibility (into [] (comp (mapcat :handlers) (mapcat :recipients) (keep :user_id))
                                             notifications))]
    (for [notification notifications]
      (update notification :handlers
              (fn [handlers]
                (mapv #(cond-> % (contains? % :recipients) (update :recipients (partial filterv (comp visible? :user_id))))
                      handlers))))))

(defn current-user-is-recipient?
  "Check if the current user is a recipient of a notification."
  [notification]
  (->> (:handlers (t2/hydrate notification [:handlers :recipients]))
       (mapcat :recipients)
       (map :user_id)
       distinct
       (some #{(mi/current-user-id)})
       boolean))

(defn current-user-is-creator?
  "Check if the current user is the creator of a notification."
  [notification]
  (= (:creator_id notification) (mi/current-user-id)))

(defmethod mi/can-read? :model/Notification
  ([notification]
   (or
    (mi/superuser?)
    (current-user-is-creator? notification)
    (current-user-is-recipient? notification)))
  ([_ pk]
   (mi/can-read? (notification.db/notification pk))))

(defmethod mi/can-write? :model/Notification
  ;; superuser, or the creator with subscription permissions who can read the payload (as the write's `may-write`)
  ([notification]
   (or
    (mi/superuser?)
    (and
     (current-user-is-creator? notification)
     (may-subscribe?)
     (current-user-can-read-payload? notification))))
  ([_model pk]
   (mi/can-write? (notification.db/notification pk))))

;; ------------------------------------------------------------------------------------------------;;
;;                                         Public APIs                                             ;;
;; ------------------------------------------------------------------------------------------------;;

(mr/def ::event-topic
  "One of the event topics a `:notification/system-event` notification can be triggered for."
  [:enum
   :event/user-invited
   :event/notification-create
   :event/slack-token-invalid
   :event/comment-created
   :event/support-access-grant-created
   :event/transform-failed
   :event/transform-failure-digest
   :event/security-advisory-match])

(mr/def ::event-info.user-invited
  "The `:event_info` of an `:event/user-invited` system event: the invited User instance, plus the extra keys
  `create-and-invite-user!` stamps on it. `:object` is typed by instance, not by shape, since the extra keys are
  `assoc`ed onto the real Toucan row rather than replacing it."
  [:map {:closed true}
   [:object  [:merge
              ::users.schema/user
              [:map {:closed true}
               [:is_from_setup {:optional true} [:maybe :boolean]]
               [:invite_method {:optional true} [:maybe :string]]
               [:invite_target {:optional true} [:maybe users.schema/InviteTarget]]
               [:sso_source    {:optional true} [:maybe [:or :keyword :string]]]]]]
   [:details {:optional true}
    [:map {:closed true}
     [:invitor [:map {:closed true}
                [:email                       ms/Email]
                [:first_name {:optional true} [:maybe :string]]]]]]])

(mr/def ::event-info.security-advisory-match
  "The `:event_info` of an `:event/security-advisory-match` system event."
  [:map {:closed true}
   [:object [:map {:closed true}
             [:advisory_id       [:string {:min 1}]]
             [:severity          [:or :keyword :string]]
             [:title             :string]
             [:description       :string]
             [:match_status      [:or :keyword :string]]
             [:advisory_url      [:maybe :string]]
             [:remediation       :string]
             [:affected_versions [:sequential [:map {:closed true}
                                               [:min   [:re #"^\d+(?:\.\d+)*$"]]
                                               [:fixed [:re #"^\d+(?:\.\d+)*$"]]]]]]]])

(mr/def ::event-info.notification-create
  "The `:event_info` of an `:event/notification-create` system event."
  [:map {:closed true}
   [:object  [:ref ::FullyHydratedNotification]]
   [:user-id [:maybe ms/PositiveInt]]])

(mr/def ::event-info.comment-created
  "The `:event_info` of an `:event/comment-created` system event."
  [:map {:closed true}
   [:entity_type    :string]
   [:entity_title   [:maybe :string]]
   [:comment_href   :string]
   [:entity_href    :string]
   [:created_at     [:maybe ms/TemporalInstant]]
   [:author         [:maybe :string]]
   [:comment        [:maybe :string]]
   [:parent_author  [:maybe :string]]
   [:parent_comment [:maybe :string]]
   [:style          [:map {:closed true}
                     [:color_text_dark   :string]
                     [:color_text_light  :string]
                     [:color_text_medium :string]]]
   [:email          ms/Email]])

(mr/def ::event-info.support-access-grant-created
  "The `:event_info` of an `:event/support-access-grant-created` system event."
  [:map {:closed true}
   [:support_email      [:maybe ms/Email]]
   [:ticket_number      [:maybe :string]]
   [:duration_minutes   :int]
   [:grant_end_time     ms/TemporalInstant]
   [:password_reset_url :string]
   [:notes              [:maybe :string]]])

(mr/def ::event-info.transform-failed
  "The `:event_info` of an `:event/transform-failed` system event."
  [:map {:closed true}
   [:email         ms/Email]
   [:job_name      [:maybe :string]]
   [:job_href      :string]
   [:failure_count :int]
   [:skipped_count :int]
   [:failures      [:sequential [:map {:closed true}
                                 [:transform_name [:maybe :string]]
                                 [:transform_href :string]
                                 [:message        [:map {:closed true}
                                                   [:first_line :string]
                                                   [:details    [:sequential :string]]]]]]]])

(mr/def ::event-info.transform-failure-digest
  "The `:event_info` of an `:event/transform-failure-digest` system event."
  [:map {:closed true}
   [:job_count     :int]
   [:failure_count :int]
   [:jobs          [:sequential [:map {:closed true}
                                 [:job_name      [:maybe :string]]
                                 [:job_href      :string]
                                 [:failure_count :int]
                                 [:first_failed  [:maybe :string]]
                                 [:latest_error  [:maybe :string]]]]]])

(def event-topic->event-info-schema
  "The `:event_info` schema published for each supported system event topic (a literal keyword, not a `require`,
  to avoid a dependency cycle with the module that publishes each event)."
  {:event/user-invited                 ::event-info.user-invited
   :event/notification-create          ::event-info.notification-create
   :event/slack-token-invalid          [:map {:closed true}]
   :event/comment-created              ::event-info.comment-created
   :event/support-access-grant-created ::event-info.support-access-grant-created
   :event/transform-failed             ::event-info.transform-failed
   :event/transform-failure-digest     ::event-info.transform-failure-digest
   :event/security-advisory-match      ::event-info.security-advisory-match})

(mr/def ::SystemEventPayload.request
  "The `:payload` of a system event notification as a client may send it: the event topic, plus the `:disable_links`
  `POST /api/notification` stamps on. The event map itself is the server's to supply, so a request carries none."
  [:map {:closed true}
   [:event_topic   {:optional true} ::event-topic]
   [:disable_links {:optional true} [:maybe :boolean]]])

(mr/def ::SystemEventPayload
  "The `:payload` of a system event notification on its way to being sent: the event topic, plus the `:disable_links`
  `POST /api/notification` stamps on, plus the event map published under the topic, keyed the way
  [[metabase.events.core/publish-event!]] was handed it. A `:notification/testing` notification's payload is empty."
  (into [:multi {:dispatch :event_topic}]
        (concat
         (for [[topic info-schema] event-topic->event-info-schema]
           [topic [:map {:closed true}
                   [:event_topic   [:= topic]]
                   [:disable_links {:optional true} [:maybe :boolean]]
                   [:event_info    {:optional true} [:maybe info-schema]]]])
         [[::mc/default
           [:map {:closed true}
            [:event_topic   [:fn {:json-schema {:type "string"}} #(= "event" (-> % keyword namespace))]]
            [:disable_links {:optional true} [:maybe :boolean]]
            [:event_info    {:optional true} [:maybe [:map {:closed true}]]]]]])))

(defn hydrated-notification-schema
  "Schema for a notification hydrated with its creator, subscriptions and handlers, where each handler matches
  `handler-schema`. Callers supply the handler schema because API input accepts a narrower set of templates than what
  we hand back out. `:update-input? true` keeps only the entries `notification-update-spec` uses."
  ([handler-schema]
   (hydrated-notification-schema handler-schema {:with-id? true}))
  ([handler-schema {:keys [with-id? update-input?] :as opts}]
   (let [entries (into (notification-entries opts)
                       (cond->> [[:subscriptions {:optional true} [:sequential [:ref (if with-id?
                                                                                       ::NotificationSubscription
                                                                                       ::CreateNotificationSubscriptionParams)]]]
                                 [:handlers      {:optional true} [:sequential handler-schema]]]
                         with-id? (into [;; the hydrated User a saved notification is read with. Create and send
                                         ;; requests don't declare it, so the API drops a client-sent copy.
                                         [:creator                 {:optional true} [:maybe ::EchoedUser]]
                                         [:payload_id              {:optional true} [:maybe int?]]
                                         [:triggering_subscription {:optional true} [:maybe ::NotificationSubscription]]])))
         entries (cond-> entries
                   update-input? (update-input-entries notification-update-spec))]
     [:merge
      (into [:map {:closed true}] entries)
      [:multi {:decode/normalize lib.schema.common/normalize-map-no-kebab-case
               :dispatch         (comp keyword :payload_type)}
       [:notification/card [:map {:closed true}
                            [:payload [:ref (cond
                                              update-input? ::NotificationCardUpdate
                                              with-id?      ::NotificationCard
                                              :else         ::CreateNotificationCardParams)]]]]
       [::mc/default       [:map {:closed true}
                            [:payload {:optional true} [:maybe (if (or update-input? (not with-id?))
                                                                 ::SystemEventPayload.request
                                                                 ::SystemEventPayload)]]]]]])))

(mr/def ::FullyHydratedNotification
  "Fully hydrated notification."
  (hydrated-notification-schema
   [:merge
    ::NotificationHandler
    [:map
     [:template        {:optional true} [:maybe ::models.channel/ChannelTemplate]]
     [:channel         {:optional true} [:maybe ::models.channel/Channel]]
     [:recipients      {:optional true} [:sequential ::NotificationRecipient]]
     [:attachment_only {:optional true} [:maybe :boolean]]
     [:include_pdf     {:optional true} [:maybe :boolean]]]]))

(def ^:private NotificationWithInlinePayload
  "A Notification row as `send-notification!` is handed it before hydration: with the system event `:payload`
  `metabase.notification.events.notification` assocs on, or the `:triggering_subscription`
  `metabase.notification.task.send` assocs on."
  (mut/merge ::notification.schema/notification
             [:map {:closed true}
              [:payload                 {:optional true} [:maybe ::SystemEventPayload]]
              [:triggering_subscription {:optional true} [:maybe ::notification.schema/notification-subscription]]]))

(def ^:private NotificationWithRawHandlers
  "An unsaved Notification as `POST /api/notification/send` hands it to `send-notification!`: no id or timestamps of
  its own, but the raw (pre-hydration) `:handlers` and `:subscriptions` straight off the request body."
  (hydrated-notification-schema
   [:merge
    ::CreateNotificationHandlerParams
    [:map {:closed true}
     [:template   {:optional true} [:maybe ::models.channel/ChannelTemplateUserProvided]]
     [:channel    {:optional true} [:maybe ::models.channel/Channel]]
     [:recipients {:optional true} [:sequential ::CreateNotificationRecipientParams]]]]
   {:with-id? false}))

(mu/defn hydrate-notification :- [:or ::FullyHydratedNotification [:sequential ::FullyHydratedNotification]]
  "Fully hydrate notifictitons."
  [notification-or-notifications :- [:or NotificationWithInlinePayload
                                     NotificationWithRawHandlers
                                     [:ref ::FullyHydratedNotification]
                                     [:sequential ::notification.schema/notification]]]
  (t2/hydrate notification-or-notifications :creator :payload :subscriptions [:handlers :channel :template [:recipients :recipients-detail]]))

(mu/defn notifications-for-card :- [:sequential ::FullyHydratedNotification]
  "Find all active card notifications for a given card-id."
  [card-id :- pos-int?]
  (hydrate-notification (notification.db/active-card-notifications-for-card card-id)))

(defn notifications-for-event
  "Find all active notifications for a given event."
  [event-name]
  (notification.db/active-system-event-notifications (u/qualified-name event-name)))

(defn- row
  [value]
  (dissoc (u.rec/row value) :id))

(mrec/defn create-notification!
  "Insert the stored notification `stored`, and return the new Notification."
  [stored :- StoredNotification]
  (t2/with-transaction [_conn]
    (let [payload-id      (some->> (::payload stored) row (t2/insert-returning-pk! :model/NotificationCard))
          instance        (t2/insert-returning-instance! :model/Notification
                                                         (cond-> (row (::notification stored))
                                                           payload-id (assoc :payload_id payload-id)))
          notification-id (:id instance)]
      (when-let [subscriptions (seq (::subscriptions stored))]
        (t2/insert! :model/NotificationSubscription (map #(assoc (row %) :notification_id notification-id) subscriptions)))
      (doseq [{::keys [handler recipients template]} (::handlers stored)]
        (let [handler-id (t2/insert-returning-pk! :model/NotificationHandler
                                                  (cond-> (assoc (row handler) :notification_id notification-id)
                                                    template (assoc :template_id (notification.db/insert-channel-template! template))))]
          (when (seq recipients)
            (t2/insert! :model/NotificationRecipient (map #(assoc (row %) :notification_handler_id handler-id) recipients)))))
      instance)))

(defn stored-notification->map
  "The sealed [[StoredNotification]] `stored` as a notification map in the API's shape, rows with their ids."
  [stored]
  (cond-> (assoc (u.rec/row (::notification stored))
                 :subscriptions (mapv u.rec/row (::subscriptions stored))
                 :handlers      (mapv (fn [{::keys [handler recipients template channel]}]
                                        (cond-> (assoc (u.rec/row handler) :recipients (mapv u.rec/row recipients))
                                          template (assoc :template template)
                                          channel  (assoc :channel channel)))
                                      (::handlers stored)))
    (::payload stored) (assoc :payload (u.rec/row (::payload stored)))))

(mrec/defn update-notification!
  "Write the stored notification `stored` over `existing-notification`, a hydrated notification. Rows of
  `existing-notification` that `stored` does not hold, by id, are deleted."
  [existing-notification stored :- StoredNotification]
  (models.u.spec-update/do-update! existing-notification (stored-notification->map stored) notification-update-spec))

(mrec/defn insert-recipient!
  "Insert the recipient row value `recipient` into the NotificationHandler with `handler-id`."
  [recipient  :- RecipientRow
   handler-id :- ms/PositiveInt]
  (t2/insert! :model/NotificationRecipient (assoc (row recipient) :notification_handler_id handler-id)))

(mrec/defn update-creators!
  "Write the `creator_id` of each Notification row value in `notifications` to the row with its id."
  [notifications :- [:sequential NotificationRow]]
  (doseq [[creator-id rows] (group-by ::creator_id notifications)]
    (t2/update! :model/Notification :id [:in (mapv ::id rows)] {:creator_id creator-id})))

(defn unsubscribe-user!
  "Unsubscribe a user from a notification."
  [notification-id user-id]
  (notification.db/delete-user-recipients-for-notification! notification-id user-id))

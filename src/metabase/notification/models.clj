(ns metabase.notification.models
  "A notification have:
  - a payload
  - more than one subscriptions
  - more than one handlers where each handler has a channel, optionally a template, and more than one recpients."
  (:require
   [malli.core :as mc]
   [malli.util :as mut]
   [medley.core :as m]
   [metabase.api.common :as api]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.change-log.core :as change-log]
   [metabase.channel.models.channel :as models.channel]
   [metabase.events.core :as events]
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
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [metabase.util.recognitum :as u.rec]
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
    (derive :hook/events)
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

(defn notification-entries
  "Entries every notification map has, whatever its `:payload_type`."
  [{:keys [with-id?]}]
  (cond->> [[:payload_type                  (ms/enum-decode-keyword notification-types)]
            [:active       {:optional true} :boolean]
            [:internal_id  {:optional true} [:maybe :string]]
            [:creator_id   {:optional true} [:maybe ms/PositiveInt]]
            [:created_at   {:optional true} RowTimestamp]
            [:updated_at   {:optional true} RowTimestamp]]
    with-id? (into [[:id {:optional true} ms/PositiveInt]])))

(def notification-by-payload-type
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

;;; ---------------------------------------------- Permissions ----------------------------------------------

(defn- payload-readable-fn
  "A function of a notification, whether the current user can read its payload, with the Cards of the payloads of
  `notifications` read together."
  [notifications]
  (let [card-ids       (into #{}
                             (comp (filter #(= :notification/card (:payload_type %)))
                                   (keep #(-> % :payload :card_id)))
                             notifications)
        readable-cards (into #{} (map :id) (when (seq card-ids) (mi/readable (notification.db/cards card-ids))))]
    (fn [notification]
      (case (:payload_type notification)
        :notification/card
        (contains? readable-cards (-> notification :payload :card_id))

        :notification/system-event
        (mi/superuser?)

        :notification/testing
        true))))

(defn current-user-can-read-payload?
  "Check if the current user can read the payload of a notification."
  [notification]
  (boolean ((payload-readable-fn [notification]) notification)))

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

(methodical/defmethod t2/batched-hydrate [:model/Notification :can_read]
  "Whether the current user reads each of `notifications`: a superuser, the creator or a recipient, the recipients
  answered together."
  [_model _k notifications]
  (let [rows          (remove nil? notifications)
        candidates    (when-not (mi/superuser?) (remove current-user-is-creator? rows))
        recipient-ids (into #{}
                            (comp (filter (fn [notification]
                                            (some #(some #{(mi/current-user-id)} (map :user_id (:recipients %)))
                                                  (:handlers notification))))
                                  (map :id))
                            (when (seq candidates) (t2/hydrate (vec candidates) [:handlers :recipients])))]
    (for [notification notifications]
      (when notification
        (vary-meta notification assoc :can_read
                   (boolean (or (mi/superuser?)
                                (current-user-is-creator? notification)
                                (contains? recipient-ids (:id notification)))))))))

(methodical/defmethod t2/batched-hydrate [:model/Notification :can_write]
  "Whether the current user writes each of `notifications`: a superuser, or the creator with subscription permissions
  who can read the payload, the payloads answered together."
  [_model _k notifications]
  (let [rows          (remove nil? notifications)
        candidates    (when-not (mi/superuser?) (filter current-user-is-creator? rows))
        subscription? (or (empty? candidates)
                          (not (premium-features/enable-advanced-permissions?))
                          (perms/current-user-has-application-permissions? :subscription))
        readable?     (payload-readable-fn (when subscription? candidates))]
    (for [notification notifications]
      (when notification
        (assoc notification :can_write
               (boolean (or (mi/superuser?)
                            (and (current-user-is-creator? notification)
                                 subscription?
                                 (readable? notification)))))))))

;;; ---------------------------------------------- Hydration ----------------------------------------------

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

(def subscription-by-type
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

(defn notification-subscription-schema
  "The schema of a NotificationSubscription row, with an optional `:id` when `with-id?`."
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

(defn notification-handler-schema
  "The schema of a NotificationHandler row, with an optional `:id` when `with-id?`."
  [{:keys [with-id?]}]
  (into [:map {:closed true}]
        (cond->> [;; optional during insertion
                  [:notification_id {:optional true}       ms/PositiveInt]
                  [:channel_type    {:decode/json keyword} [:fn {:json-schema {:type "string"}} #(= "channel" (-> % keyword namespace))]]
                  [:channel_id      {:optional true}       [:maybe ms/PositiveInt]]
                  [:template_id     {:optional true}       [:maybe ms/PositiveInt]]
                  [:active          {:optional true}       :boolean]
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

(def recipient-by-type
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

(defn notification-recipient-schema
  "The schema of a NotificationRecipient row, with an optional `:id` when `with-id?`."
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

(defn disallowed-email-problem
  "`true` when `addresses` pass the instance's allow-list ([[validate-email-domains!]]), else `{:message ..}`: the
  allow-list's own message."
  [addresses]
  (try
    (validate-email-domains! addresses)
    true
    (catch clojure.lang.ExceptionInfo e
      {:message (ex-message e)})))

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
                                               ::queries.schema/card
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

(defn notification-card-schema
  "The schema of a NotificationCard row, with an optional `:id` when `with-id?`."
  [{:keys [with-id?]}]
  (into [:map {:closed true}]
        (cond->> notification-card-entries
          with-id? (into [[:id {:optional true} ms/PositiveInt]]))))

(mr/def ::NotificationCard
  "Schema for :model/NotificationCard."
  (notification-card-schema {:with-id? true}))

(mr/def ::CreateNotificationCardParams
  "Schema for :model/NotificationCard on a create request."
  (notification-card-schema {:with-id? false}))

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

(defn without-disallowed-email-recipients
  "`handlers` without the external email recipients that the allow-list refuses ([[disallowed-email-problem]]). Other
  recipients and handlers are unchanged."
  [handlers]
  (letfn [(allowed? [{:keys [type details]}]
            (or (not= :notification-recipient/raw-value type)
                (true? (disallowed-email-problem [(:value details)]))))]
    (mapv (fn [handler]
            (cond-> handler
              (= :channel/email (:channel_type handler)) (update :recipients (partial filterv allowed?))))
          handlers)))

;; ------------------------------------------------------------------------------------------------;;
;;                                         Permissions                                             ;;
;; ------------------------------------------------------------------------------------------------;;

(defn may-subscribe?
  "Whether the current user holds the subscription permission, where advanced permissions ask for it."
  []
  (or (not (premium-features/enable-advanced-permissions?))
      (perms/current-user-has-application-permissions? :subscription)))

(defn new-row-writable?
  "Whether the current user may write a new row of `model`, as its `:can_write` hydration answers."
  [model]
  (mi/can-write? (t2/hydrate (t2/instance model {}) :can_write)))

(defn payload-readable?
  "Whether the current user can read the payload of `notification`; `card` is its card, nil when it has none or the
  card is not on file."
  [notification card]
  (case (keyword (:payload_type notification))
    :notification/card         (boolean (some-> card (t2/hydrate :can_read) mi/can-read?))
    :notification/system-event (mi/superuser?)
    :notification/testing      true))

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

(mr/def ::Viewer
  "The value of [[current-viewer]]."
  [:map {:closed true}
   [:id                         ms/PositiveInt]
   [:is_superuser               :boolean]
   [:tenant_id                  [:maybe ms/PositiveInt]]
   [:sandboxed-or-impersonated? :boolean]])

(defn current-viewer
  "The current user as the `viewer` of [[visible-recipient?]], and as the `actor` of a write. Use the value only in the
  current user's block."
  []
  (let [superuser? (boolean api/*is-superuser?*)]
    {:id                         api/*current-user-id*
     :is_superuser               superuser?
     :tenant_id                  (:tenant_id @api/*current-user*)
     :sandboxed-or-impersonated? (and (not superuser?) (perms/sandboxed-or-impersonated-user?))}))

(rec/defchecks acting [actor]
  rec/checks
  ^::u.rec/permission
  (actor-is-current-user []
                         "the actor is the current user, whom the checks that read the request's user judge"
                         (or (and (= (:id actor) api/*current-user-id*)
                                  (= (boolean (:is_superuser actor)) (boolean api/*is-superuser?*)))
                             {:current-user-id api/*current-user-id*})))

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

(defn unsubscribe-user!
  "Unsubscribe a user from a notification."
  [notification-id user-id]
  (notification.db/delete-user-recipients-for-notification! notification-id user-id))

;;; ------------------------------------------------ Specs ------------------------------------------------

(defmethod events/spec :model/Notification
  [_model]
  {:create :event/notification-row-create
   :update :event/notification-row-update
   :delete :event/notification-row-delete})

(defmethod app-db-copy/spec :model/Notification [_model]
  {:skip? false})

(defmethod change-log/spec :model/Notification [_model]
  {:track [:payload_type :active :internal_id :payload_id :creator_id]
   :skip  []})

(defmethod events/spec :model/NotificationSubscription
  [_model]
  {:create :event/notification-subscription-create
   :update :event/notification-subscription-update
   :delete :event/notification-subscription-delete})

(defmethod app-db-copy/spec :model/NotificationSubscription [_model]
  {:skip? false})

(defmethod change-log/spec :model/NotificationSubscription [_model]
  {:track [:notification_id :type :event_name :cron_schedule :ui_display_type]
   :skip  []})

(defmethod events/spec :model/NotificationHandler
  [_model]
  {:create :event/notification-handler-create
   :update :event/notification-handler-update
   :delete :event/notification-handler-delete})

(defmethod app-db-copy/spec :model/NotificationHandler [_model]
  {:skip? false})

(defmethod change-log/spec :model/NotificationHandler [_model]
  {:track [:channel_type :notification_id :channel_id :template_id :active]
   :skip  []})

(defmethod events/spec :model/NotificationRecipient
  [_model]
  {:create :event/notification-recipient-create
   :update :event/notification-recipient-update
   :delete :event/notification-recipient-delete})

(defmethod app-db-copy/spec :model/NotificationRecipient [_model]
  {:skip? false})

(defmethod change-log/spec :model/NotificationRecipient [_model]
  {:track [:notification_handler_id :type :user_id :permissions_group_id :details]
   :skip  []})

(defmethod events/spec :model/NotificationCard
  [_model]
  {:create :event/notification-card-create
   :update :event/notification-card-update
   :delete :event/notification-card-delete})

(defmethod app-db-copy/spec :model/NotificationCard [_model]
  {:skip? false})

(defmethod change-log/spec :model/NotificationCard [_model]
  {:track [:card_id :send_once :send_condition :disable_links]
   :skip  []})

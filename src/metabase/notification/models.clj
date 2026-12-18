(ns metabase.notification.models
  "A notification have:
  - a payload
  - more than one subscriptions
  - more than one handlers where each handler has a channel, optionally a template, and more than one recpients."
  (:require
   [malli.core :as mc]
   [malli.util :as mut]
   [medley.core :as m]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.app-db.core :as mdb]
   [metabase.change-log.core :as change-log]
   [metabase.channel.models.channel :as models.channel]
   [metabase.events.core :as events]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.interface :as mi]
   [metabase.notification.db :as notification.db]
   [metabase.notification.schema :as notification.schema]
   [metabase.notification.task.send-trigger :as notification.task.send-trigger]
   [metabase.parameters.core :as parameters]
   [metabase.parameters.schema :as parameters.schema]
   [metabase.permissions.core :as perms]
   [metabase.permissions.schema :as permissions.schema]
   [metabase.premium-features.core :as premium-features :refer [defenterprise]]
   [metabase.queries.schema :as queries.schema]
   [metabase.users.schema :as users.schema]
   [metabase.util :as u]
   [metabase.util.cron :as u.cron]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [methodical.core :as methodical]
   [toucan2.core :as t2]
   [toucan2.realize :as t2.realize]))

(set! *warn-on-reflection* true)

(methodical/defmethod t2/table-name :model/Notification             [_model] :notification)
(methodical/defmethod t2/table-name :model/NotificationSubscription [_model] :notification_subscription)
(methodical/defmethod t2/table-name :model/NotificationHandler      [_model] :notification_handler)
(methodical/defmethod t2/table-name :model/NotificationRecipient    [_model] :notification_recipient)
(methodical/defmethod t2/table-name :model/NotificationCard         [_model] :notification_card)
(methodical/defmethod t2/table-name :model/NotificationDashboard    [_model] :notification_dashboard)
(methodical/defmethod t2/table-name :model/NotificationDashboardCard [_model] :notification_dashboard_card)

(doseq [model [:model/Notification
               :model/NotificationSubscription
               :model/NotificationHandler
               :model/NotificationRecipient
               :model/NotificationCard
               :model/NotificationDashboard
               :model/NotificationDashboardCard]]
  (doto model
    (derive :metabase/model)
    (derive :hook/worktree-id)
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

(mr/def ::Notification
  [:merge
   (into [:map {:closed true}] (notification-entries {:with-id? true}))
   [:multi {:decode/normalize lib.schema.common/normalize-map-no-kebab-case
            :dispatch         (comp keyword :payload_type)}
    [:notification/system-event
     [:map [:payload_id {:optional true} nil?]]]
    [:notification/card
     ;; both optional during creation
     [:map
      [:payload_id {:optional true} int?]
      [:creator_id {:optional true} int?]]]
    [:notification/dashboard
     ;; both optional during creation
     [:map
      [:payload_id {:optional true} int?]
      [:creator_id {:optional true} int?]]]
    [:notification/testing :any]]])

(def ^:private dashboard-payload-columns
  "The columns of a NotificationDashboard in the payload of a dashboard Notification: what the send schema of
  `metabase.notification.payload.core` holds."
  [:id :dashboard_id :parameters :skip_if_empty :disable_links])

(def ^:private dashboard-update-columns
  "The columns of the NotificationDashboard payload that an update writes."
  [:dashboard_id :parameters :skip_if_empty :disable_links])

(def ^:private dashcard-columns
  "The columns of a NotificationDashboardCard in the `:dashboard_subscription_dashcards` of a payload."
  [:card_id :dashboard_card_id :include_csv :include_xls :format_rows :pivot_results])

(defn- validate-notification
  [notification]
  (mu/validate-throw ::Notification notification))

;;; ---------------------------------------------- Hooks ----------------------------------------------

(t2/define-before-insert :model/Notification
  [instance]
  (mdb/check-default-worktree (tru "Notifications can only be created in the default worktree."))
  (validate-notification instance)
  instance)

(t2/define-before-update :model/Notification
  [instance]
  (validate-notification instance)
  (let [changes (t2/changes instance)]
    (when-let [unallowed-key (some #{:payload_type :payload_id} (keys changes))]
      (throw (ex-info (format "Update %s is not allowed." (name unallowed-key))
                      {:status-code 400
                       :changes     changes}))))
  instance)

;;; ---------------------------------------------- Permissions ----------------------------------------------

(defn payload-readable-fn
  "A function of a notification, whether the current user can read its payload, with the Cards of the payloads of
  `notifications` read together."
  [notifications]
  (let [card-ids            (into #{}
                                  (comp (filter #(= :notification/card (:payload_type %)))
                                        (keep #(-> % :payload :card_id)))
                                  notifications)
        readable-cards      (into #{} (map :id) (when (seq card-ids) (mi/readable (notification.db/cards card-ids))))
        dashboard-ids       (into #{}
                                  (comp (filter #(= :notification/dashboard (:payload_type %)))
                                        (keep #(-> % :payload :dashboard_id)))
                                  notifications)
        readable-dashboards (into #{} (map :id)
                                  (when (and (seq dashboard-ids) (not (mi/superuser?)))
                                    (mi/readable (notification.db/dashboards dashboard-ids))))]
    (fn [notification]
      (case (:payload_type notification)
        :notification/card
        (contains? readable-cards (-> notification :payload :card_id))

        ;; a payload that is missing (no notification_dashboard row) is readable by a superuser only
        :notification/dashboard
        (or (mi/superuser?)
            (contains? readable-dashboards (-> notification :payload :dashboard_id)))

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

(defn- dashcards-permitted?
  "Whether the current user can read the Card of each of `dashcards`, and download the results of those that attach
  a CSV or XLSX, the Cards read together."
  [dashcards]
  (let [card-ids (into #{} (keep :card_id) dashcards)]
    (or (empty? card-ids)
        (let [cards    (notification.db/cards card-ids)
              readable (mi/readable cards)
              id->card (m/index-by :id cards)
              queries  (into [] (comp (filter #(or (:include_csv %) (:include_xls %)))
                                      (map #(:dataset_query (id->card (:card_id %)))))
                             dashcards)]
          (and (= (count readable) (count card-ids))
               (every? #(and % (not= % :no))
                       (perms/download-perms-levels queries (mi/current-user-id))))))))

(defn- added-dashcards
  "The `:dashboard_subscription_dashcards` of the dashboard payload of `merged` that its `existing` notification does
  not hold, by card and attachments."
  [existing merged]
  (when (= :notification/dashboard (:payload_type merged))
    (let [dashcard-key (fn [dashcard] (-> dashcard (select-keys [:card_id :include_csv :include_xls])
                                          (update :include_csv boolean) (update :include_xls boolean)))
          held         (into #{} (map dashcard-key) (-> existing :payload :dashboard_subscription_dashcards))]
      (into [] (remove #(contains? held (dashcard-key %))) (-> merged :payload :dashboard_subscription_dashcards)))))

(defmethod mi/can-create? :model/Notification
  [_ notification]
  (or (mi/superuser?)
      (and (current-user-can-read-payload? notification)
           (dashcards-permitted? (when (= :notification/dashboard (:payload_type notification))
                                   (-> notification :payload :dashboard_subscription_dashcards)))
           ;; if advanced-permissions is enabled, we require users to have subscription permissions.
           (or (not (premium-features/enable-advanced-permissions?))
               (perms/current-user-has-application-permissions? :subscription)))))

(defmethod mi/can-update? :model/Notification
  [instance changes]
  (mi/can-update-all? :model/Notification [instance] changes))

(defmethod mi/can-update-all? :model/Notification
  [_model notifications changes]
  (let [allowed?  (fn [instance]
                    (and (or (not (contains? changes :creator_id))
                             (= (:creator_id changes) (:creator_id instance))
                             (mi/superuser?))
                         (mi/can-write? instance)))
        readable? (payload-readable-fn (when-not (mi/superuser?)
                                         (into [] (comp (filter allowed?) (map #(merge % changes))) notifications)))]
    (and (every? #(and (allowed? %)
                       (or (mi/superuser?) (readable? (merge % changes))))
                 notifications)
         (or (mi/superuser?)
             (not (contains? changes :payload))
             (dashcards-permitted? (mapcat #(added-dashcards % (merge % changes)) notifications))))))

(methodical/defmethod t2/batched-hydrate [:model/Notification :can_write]
  "Whether the current user writes each of `notifications`: a superuser, or the creator with subscription permissions
  who can read the payload, as [[mi/can-update?]] asks, the payloads answered together."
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
                                           :notification/dashboard
                                           (let [dashboards (notification.db/notification-dashboards (disj payload-ids nil))
                                                 dashcards  (group-by :notification_dashboard_id
                                                                      (notification.db/notification-dashboard-cards (into #{} (map :id) dashboards)))]
                                             (into {} (for [nd dashboards]
                                                        [[:notification/dashboard (:id nd)]
                                                         (assoc (select-keys nd dashboard-payload-columns)
                                                                :dashboard_subscription_dashcards
                                                                (mapv #(select-keys % dashcard-columns) (get dashcards (:id nd) [])))])))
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

(defn- notification-subscription-schema
  [{:keys [with-id?]}]
  [:merge
   (into [:map {:closed true}]
         (cond->> [[:type                             (ms/enum-decode-keyword subscription-types)]
                   [:notification_id {:optional true} ms/PositiveInt]
                   [:ui_display_type {:optional true} [:maybe [:or :keyword :string]]]
                   [:created_at      {:optional true} RowTimestamp]]
           with-id? (into [[:id {:optional true} :int]])))
   [:multi {:decode/normalize lib.schema.common/normalize-map-no-kebab-case
            :dispatch         (comp keyword :type)}
    [:notification-subscription/system-event
     [:map
      [:event_name                     [:or :keyword :string]]
      [:cron_schedule {:optional true} nil?]]]
    [:notification-subscription/cron
     [:map
      [:cron_schedule                    ::u.cron/CronScheduleString]
      [:event_name      {:optional true} nil?]
      ;; enum values can change depending on UI
      [:ui_display_type {:optional true} [:maybe (into [:enum] subscription-ui-display-types)]]]]]])

(mr/def ::NotificationSubscription
  "Schema for :model/NotificationSubscription."
  (notification-subscription-schema {:with-id? true}))

(mr/def ::CreateNotificationSubscriptionParams
  "Schema for :model/NotificationSubscription on a create request."
  (notification-subscription-schema {:with-id? false}))

(defn- validate-subscription
  "Validate a NotificationSubscription."
  [subscription]
  (mu/validate-throw ::NotificationSubscription subscription))

(t2/define-before-insert :model/NotificationSubscription
  [instance]
  (validate-subscription instance)
  instance)

(t2/define-before-update :model/NotificationSubscription
  [instance]
  (validate-subscription instance)
  instance)

;; ------------------------------------------------------------------------------------------------;;
;;                                  :model/NotificationHandler                                     ;;
;; ------------------------------------------------------------------------------------------------;;

(t2/deftransforms :model/NotificationHandler
  {:channel_type (mi/transform-validator mi/transform-keyword (partial mi/assert-namespaced "channel"))
   :details      mi/transform-json})

(mr/def ::CreateNotificationHandlerParams
  "Schema for :model/NotificationHandler on a create request."
  [:select-keys ::notification.schema/notification-handler
   [:notification_id :channel_type :channel_id :template_id :active :details :created_at :updated_at]])

(defn- validate-notification-handler
  [notification-handler]
  (mu/validate-throw ::notification.schema/notification-handler notification-handler))

(t2/define-before-insert :model/NotificationHandler
  [instance]
  (validate-notification-handler instance)
  instance)

(t2/define-before-update :model/NotificationHandler
  [instance]
  (validate-notification-handler instance)
  instance)

;;; ---------------------------------------------- Hydration ----------------------------------------------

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

(defn- notification-recipient-schema
  [{:keys [with-id?]}]
  [:merge
   (into [:map {:closed true}]
         (cond->> [[:type                                    (ms/enum-decode-keyword notification-recipient-types)]
                   [:notification_handler_id {:optional true} ms/PositiveInt]
                   [:created_at              {:optional true} RowTimestamp]
                   [:updated_at              {:optional true} RowTimestamp]]
           with-id? (into [[:id {:optional true} ms/PositiveInt]])))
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
      [:permissions_group_id {:optional true} :nil]]]]])

(mr/def ::NotificationRecipient
  "Schema for :model/NotificationRecipient."
  (notification-recipient-schema {:with-id? true}))

(mr/def ::CreateNotificationRecipientParams
  "Schema for :model/NotificationRecipient on a create request."
  (notification-recipient-schema {:with-id? false}))

(defn- check-valid-recipient
  [recipient]
  (mu/validate-throw ::NotificationRecipient recipient))

(defenterprise validate-email-domains!
  "Check that whether `email-addresses` are allowed based on the value of the [[subscription-allowed-domains]] Setting,
  if set. This function no-ops if `subscription-allowed-domains` is unset or if we do not have a premium token with the
  `:email-allow-list` feature." metabase-enterprise.advanced-config.models.notification
  [_email-addresses]
  nil)

(defenterprise subscription-allowed-domains-set
  "The domains allowed for external notification recipients, or nil when the allow-list is unset, empty, or unavailable."
  metabase-enterprise.advanced-config.models.notification
  []
  nil)

(defn- validate-raw-value-email-domain!
  "Enforce the `subscription-allowed-domains` allow-list on any write of a raw-value email recipient. Must run on both
  insert and update so no write path (e.g. the unauthenticated unsubscribe-undo endpoint) can skip it."
  [instance]
  (when (and (= :notification-recipient/raw-value (:type instance))
             (u/email? (get-in instance [:details :value])))
    (validate-email-domains! [(get-in instance [:details :value])])))

(t2/define-before-insert :model/NotificationRecipient
  [instance]
  (check-valid-recipient instance)
  (validate-raw-value-email-domain! instance)
  instance)

(t2/define-before-update :model/NotificationRecipient
  [instance]
  (check-valid-recipient instance)
  (validate-raw-value-email-domain! instance)
  instance)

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

(defn- notification-card-schema
  [{:keys [with-id?]}]
  (into [:map {:closed true}]
        (cond->> notification-card-entries
          ;; nil on an unsaved notification, e.g. one sent by POST /api/notification/send
          with-id? (into [[:id {:optional true} [:maybe ms/PositiveInt]]]))))

(mr/def ::NotificationCard
  "Schema for :model/NotificationCard."
  (notification-card-schema {:with-id? true}))

(mr/def ::CreateNotificationCardParams
  "Schema for :model/NotificationCard on a create request."
  (notification-card-schema {:with-id? false}))

(t2/define-before-insert :model/NotificationCard
  [instance]
  (merge {:send_condition :has_result
          :send_once      false}
         instance))

;; ------------------------------------------------------------------------------------------------;;
;;                                  :model/NotificationDashboard                                   ;;
;; ------------------------------------------------------------------------------------------------;;

(t2/deftransforms :model/NotificationDashboard
  {:parameters parameters/transform-parameters-with-optional-types})

(t2/define-before-insert :model/NotificationDashboard
  [instance]
  (merge {:parameters    []
          :skip_if_empty false}
         instance))

(defn- with-dashcard-defaults
  "The NotificationDashboardCard `row` with `:format_rows` true when it has none, and the other options false when nil."
  [row]
  (-> (merge {:format_rows true} row)
      (update :include_csv boolean)
      (update :include_xls boolean)
      (update :format_rows boolean)
      (update :pivot_results boolean)))

(t2/define-before-insert :model/NotificationDashboardCard
  [instance]
  (with-dashcard-defaults instance))

(def ^:private notification-dashboard-card-entries
  [[:card_id           ms/PositiveInt]
   [:dashboard_card_id {:optional true} [:maybe ms/PositiveInt]]
   [:include_csv       {:optional true} [:maybe ms/BooleanValue]]
   [:include_xls       {:optional true} [:maybe ms/BooleanValue]]
   [:format_rows       {:optional true} [:maybe ms/BooleanValue]]
   [:pivot_results     {:optional true} [:maybe ms/BooleanValue]]])

(def ^:private notification-dashboard-entries
  [[:dashboard_id                     ms/PositiveInt]
   [:parameters                       {:optional true} [:maybe [:sequential ::parameters.schema/parameter-with-optional-type]]]
   [:skip_if_empty                    {:optional true} [:maybe :boolean]]
   [:disable_links                    {:optional true} [:maybe :boolean]]
   [:dashboard_subscription_dashcards {:optional true} [:sequential (into [:map {:closed true}]
                                                                          notification-dashboard-card-entries)]]])

(defn- notification-dashboard-schema
  [{:keys [with-id?]}]
  (into [:map {:closed true}]
        (cond->> notification-dashboard-entries
          ;; nil on an unsaved notification, as for a NotificationCard
          with-id? (into [[:id {:optional true} [:maybe ms/PositiveInt]]]))))

(mr/def ::NotificationDashboard
  "Schema for the payload of a dashboard notification: a NotificationDashboard with its ordered cards."
  (notification-dashboard-schema {:with-id? true}))

(mr/def ::CreateNotificationDashboardParams
  "Schema for the payload of a dashboard notification on a create request."
  (notification-dashboard-schema {:with-id? false}))

;; ------------------------------------------------------------------------------------------------;;
;;                                          Update Spec                                            ;;
;; ------------------------------------------------------------------------------------------------;;

(def ^:private update-columns
  "The keys of a Notification that an update of it uses."
  #{:active :creator_id :payload_type :internal_id :payload_id :payload :subscriptions :handlers})

(def ^:private card-update-columns
  "The columns of the NotificationCard payload that an update writes."
  [:send_condition :send_once :card_id])

(def ^:private subscription-columns
  "The columns of a NotificationSubscription that an update writes."
  [:notification_id :type :event_name :cron_schedule :ui_display_type])

(def ^:private handler-columns
  "The columns of a NotificationHandler that an update writes."
  [:notification_id :channel_type :channel_id :template_id :active :details])

(def ^:private recipient-columns
  "The columns of a NotificationRecipient that an update writes."
  [:notification_handler_id :type :user_id :permissions_group_id :details])

(def ^:private template-columns
  "The columns of a ChannelTemplate that an update writes."
  [:channel_type :name :details])

(mr/def ::NotificationDashboardUpdate
  "::NotificationDashboard restricted to what the update writes - `:id` comes from the URL's notification."
  (notification-dashboard-schema {:with-id? false}))

(defn- update-input-entries
  "Entries from `entries` whose key an update of a Notification uses."
  [entries]
  (filterv (comp update-columns first) entries))

(mr/def ::NotificationCardUpdate
  "::NotificationCard restricted to what the update writes - `:id` comes from the URL's notification."
  (into [:map {:closed true}]
        (filterv (comp (set card-update-columns) first) notification-card-entries)))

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

(mu/defn remove-disallowed-email-recipients :- [:sequential ::notification.schema/notification-handler.hydrated]
  "Removes the external recipients of email handlers whose addresses [[subscription-allowed-domains]] does not allow."
  [handlers :- [:maybe [:sequential ::notification.schema/notification-handler.hydrated]]]
  (if-let [allowed-domains (subscription-allowed-domains-set)]
    (mapv (fn [handler]
            (cond-> handler
              (= :channel/email (:channel_type handler))
              (update :recipients
                      (fn [recipients]
                        (let [allowed (filterv #(or (not= :notification-recipient/raw-value (:type %))
                                                    (contains? allowed-domains (u/email->domain (get-in % [:details :value]))))
                                               recipients)
                              skipped (- (count recipients) (count allowed))]
                          (when (pos? skipped)
                            (log/warnf "Skipping %d email recipients not allowed by subscription-allowed-domains" skipped))
                          allowed)))))
          handlers)
    (vec handlers)))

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
  we hand back out. `:update-input? true` keeps only the entries an update uses."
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
                                         [:triggering_subscription {:optional true} [:maybe ::NotificationSubscription]]
                                         ;; what the API tells a caller about the recipients, hidden ones included
                                         [:caller_is_recipient     {:optional true} :boolean]
                                         [:has_other_recipients    {:optional true} :boolean]
                                         [:can_write               {:optional true} :boolean]])))
         entries (cond-> entries
                   update-input? update-input-entries)]
     [:merge
      (into [:map {:closed true}] entries)
      [:multi {:decode/normalize lib.schema.common/normalize-map-no-kebab-case
               :dispatch         (comp keyword :payload_type)}
       [:notification/card [:map {:closed true}
                            [:payload [:ref (cond
                                              update-input? ::NotificationCardUpdate
                                              with-id?      ::NotificationCard
                                              :else         ::CreateNotificationCardParams)]]]]
       [:notification/dashboard [:map {:closed true}
                                 [:payload [:ref (cond
                                                   update-input? ::NotificationDashboardUpdate
                                                   with-id?      ::NotificationDashboard
                                                   :else         ::CreateNotificationDashboardParams)]]]]
       [::mc/default       [:map {:closed true}
                            [:payload {:optional true} [:maybe (if (or update-input? (not with-id?))
                                                                 ::SystemEventPayload.request
                                                                 ::SystemEventPayload)]]]]]])))

(mr/def ::FullyHydratedNotification
  "Fully hydrated notification."
  (hydrated-notification-schema ::notification.schema/notification-handler.hydrated))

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

(mu/defn readable-notifications :- [:sequential ::FullyHydratedNotification]
  "The Notifications that match `filters`, as [[notification.db/notifications-matching]] takes them, and that the
  current user can read, fully hydrated."
  [filters :- :map]
  (->> (notification.db/notifications-matching filters)
       (into [] (map t2.realize/realize))
       mi/readable
       hydrate-notification))

(defn assoc-payload-dashboards
  "`notifications` with `[:payload :dashboard]`, the `dashboard-keys` of its Dashboard, on each dashboard notification,
  with one query for all their Dashboards."
  [notifications dashboard-keys]
  (let [dashboard-ids (into #{} (keep #(when (= :notification/dashboard (:payload_type %))
                                         (get-in % [:payload :dashboard_id])))
                            notifications)
        dashboards    (when (seq dashboard-ids)
                        (into {} (map (juxt :id #(select-keys % dashboard-keys)))
                              (notification.db/dashboards dashboard-ids)))]
    (mapv (fn [{:keys [payload] :as notification}]
            (if-let [dashboard (get dashboards (:dashboard_id payload))]
              (assoc-in notification [:payload :dashboard] dashboard)
              notification))
          notifications)))

(mu/defn notifications-for-cards :- [:map-of ::lib.schema.id/card [:sequential ::FullyHydratedNotification]]
  "The active card notifications of the Cards with `card-ids`, fully hydrated, by the id of their Card."
  [card-ids :- [:sequential ::lib.schema.id/card]]
  (let [notifications (when (seq card-ids)
                        (notification.db/active-card-notifications-for-cards card-ids))]
    (if (seq notifications)
      (group-by (comp :card_id :payload) (hydrate-notification notifications))
      {})))

(defn notifications-for-event
  "Find all active notifications for a given event."
  [event-name]
  (notification.db/active-system-event-notifications (u/qualified-name event-name)))

(defn- notification-ids-without-delivery
  "Returns the ids of the Notifications in `notification-ids` that have no handler left after the Channels in
  `removed-channel-ids` are removed.

  Removing a Channel deletes its NotificationHandlers. This can leave a Notification with no handler, so it can no
  longer send, and the caller deactivates it. A handler on an inactive Channel counts as no handler, because it sends
  nothing."
  [notification-ids removed-channel-ids]
  (let [handlers          (notification.db/handlers-for-notifications notification-ids)
        other-channel-ids (into [] (comp (keep :channel_id) (remove removed-channel-ids) (distinct)) handlers)
        id->active        (if (seq other-channel-ids) (notification.db/active-channels-by-id other-channel-ids) {})
        can-send?         (fn [{:keys [channel_id]}]
                            (or (nil? channel_id) (contains? id->active channel_id)))
        sending           (into #{} (comp (filter can-send?) (map :notification_id)) handlers)]
    (into [] (remove sending) notification-ids)))

(defn- channel-removal
  "What deactivating the Channels with `channel-ids` does to Notifications: `:handlers`, the NotificationHandlers that
  send to them; `:notification-ids`, the active Notifications of those handlers; `:stopping-ids`, the ones among them
  left with no NotificationHandler that can deliver."
  [channel-ids]
  (let [handlers         (notification.db/handlers-for-channels channel-ids)
        notification-ids (when (seq handlers)
                           (into [] (comp (filter :active) (map :id))
                                 (notification.db/notifications-by-id
                                  (into [] (comp (map :notification_id) (distinct)) handlers))))]
    {:handlers         handlers
     :notification-ids notification-ids
     :stopping-ids     (when (seq notification-ids)
                         (notification-ids-without-delivery notification-ids (set channel-ids)))}))

(mr/def ::channel-usage
  "The counts of the active Notifications that send to a Channel."
  [:map {:closed true}
   [:notifications                           ms/IntGreaterThanOrEqualToZero]
   [:notifications_with_no_other_destination ms/IntGreaterThanOrEqualToZero]])

(mu/defn channel-usage :- ::channel-usage
  "How many active Notifications send to the Channel with `channel-id`, and for how many of them it is the only
  destination that can deliver, so that deactivating the Channel deactivates them."
  [channel-id :- ms/PositiveInt]
  (let [{:keys [notification-ids stopping-ids]} (channel-removal [channel-id])]
    {:notifications                           (count notification-ids)
     :notifications_with_no_other_destination (count stopping-ids)}))

(mu/defn dashboard-subscription-count-for-channel :- ms/IntGreaterThanOrEqualToZero
  "The number of active dashboard subscriptions of an unarchived Dashboard that send to the Channel with `channel-id`."
  [channel-id :- ms/PositiveInt]
  (notification.db/dashboard-notification-count-for-channel channel-id))

;;; ---------------------------------------------- Writes ----------------------------------------------

(defn- throw-template-mismatch!
  "Throws the 400 for a handler of `channel-type` that has a template of `template-type`."
  [channel-type template-type]
  (throw (ex-info "Channel type and template type mismatch"
                  {:status-code   400
                   :channel-type  channel-type
                   :template-type template-type})))

(defn- check-handler-templates
  "Throw a 400 unless every one of `handlers`, rows with their `:template_id` and `:channel_type`, satisfies this rule:

  - its channel type matches the type of its ChannelTemplate"
  [handlers]
  (when-let [template-ids (not-empty (into #{} (keep :template_id) handlers))]
    (let [template-types (update-vals (notification.db/channel-templates-by-id (vec template-ids)) :channel_type)]
      (doseq [{:keys [template_id channel_type]} handlers
              :when template_id
              :let  [channel-type  (keyword channel_type)
                     template-type (some-> (get template-types template_id) keyword)]]
        (when (not= channel-type template-type)
          (throw-template-mismatch! channel-type template-type))))))

(defn- update-subscription-triggers!
  "Add, move or remove the Quartz trigger of each of the NotificationSubscriptions `subscriptions` of a Notification
  that is `active?`: inactive Notifications have none."
  [active? subscriptions]
  (doseq [subscription (filter #(= :notification-subscription/cron (:type %)) subscriptions)]
    (if active?
      (notification.task.send-trigger/update-subscription-trigger! subscription)
      (notification.task.send-trigger/delete-trigger-for-subscription! (:id subscription)))))

(mu/defn- create-notification-subscriptions! :- [:sequential ::notification.schema/notification-subscription]
  "Insert the NotificationSubscription `rows` and add the Quartz triggers of the cron ones, and return the inserted
  subscriptions."
  [rows :- [:sequential ::notification.schema/notification-subscription.create]]
  (if (seq rows)
    (let [subscriptions (notification.db/insert-subscriptions! rows)]
      (doseq [subscription subscriptions]
        (notification.task.send-trigger/update-subscription-trigger! subscription))
      subscriptions)
    []))

(mu/defn- create-notification-handlers! :- [:sequential ::notification.schema/notification-handler]
  "Insert the NotificationHandler `rows`, which must have the channel type of their templates, and return the inserted
  instances in the order of the rows."
  [rows :- [:sequential ::notification.schema/notification-handler.create]]
  (if (seq rows)
    (do
      (check-handler-templates rows)
      (notification.db/insert-handlers! rows))
    []))

(mu/defn create-notification-recipients! :- :nil
  "Insert the NotificationRecipient `rows`, publishing no event as a recipient joining is upkeep, not a change of its
  Notification."
  [rows :- [:sequential ::notification.schema/notification-recipient.create]]
  (when (seq rows)
    (notification.db/insert-recipients! rows))
  nil)

(defn- recipient-key
  "What tells two recipients of a handler apart: the same key sends to the same address."
  [recipient]
  [(some-> (:type recipient) keyword) (:user_id recipient) (:permissions_group_id recipient) (not-empty (:details recipient))])

(defn- dedupe-recipients
  "`handlers` with the first of each set of equal recipients of a handler, by [[recipient-key]]."
  [handlers]
  (some->> handlers (mapv #(m/update-existing % :recipients (fn [rs] (some->> rs (m/distinct-by recipient-key) vec))))))

(defn- check-template-maps
  "Throws a 400 unless the inline `:template` of each of `handlers` is a map."
  [handlers]
  (doseq [{:keys [template]} handlers]
    (when (and template (not (map? template)))
      (throw (ex-info "Channel template must be a map" {:status-code 400})))))

(defn- check-new-notifications
  "Throws what inserting the Notifications of `rows` with their parts would throw for the first of them that is invalid,
  checking the parts of each in the order they are inserted: the Notification, its subscriptions, the templates of its
  handlers, its handlers, and their recipients."
  [rows]
  (let [template-ids   (into [] (comp (mapcat :handlers) (remove :template) (keep :template_id) (distinct)) rows)
        template-types (if (seq template-ids)
                         (update-vals (notification.db/channel-templates-by-id template-ids) :channel_type)
                         {})]
    (doseq [{:keys [subscriptions handlers] :as row} rows]
      (validate-notification (-> row
                                 (dissoc :subscriptions :handlers :payload)
                                 (assoc :payload_id (when (#{:notification/card :notification/dashboard} (:payload_type row)) 1))))
      (run! #(validate-subscription (assoc % :notification_id 1)) subscriptions)
      (models.channel/check-channel-templates (into [] (keep :template) handlers))
      (doseq [{:keys [template template_id channel_type]} handlers
              :when (or template template_id)
              :let  [channel-type  (keyword channel_type)
                     template-type (some-> (if template (:channel_type template) (get template-types template_id)) keyword)]]
        (when (not= channel-type template-type)
          (throw-template-mismatch! channel-type template-type)))
      (doseq [handler handlers]
        (validate-notification-handler (-> handler
                                           (dissoc :recipients :template)
                                           (assoc :notification_id 1
                                                  :template_id (if (:template handler) 1 (:template_id handler))))))
      (doseq [{:keys [recipients]} handlers
              recipient            recipients
              :let                 [recipient (assoc recipient :notification_handler_id 1)]]
        (check-valid-recipient recipient)
        (validate-raw-value-email-domain! recipient)))))

(mr/def ::notification-with-parts.create
  [:merge
   ::notification.schema/notification.create
   [:map {:closed true}
    [:subscriptions {:optional true} [:maybe [:sequential ::notification.schema/notification-subscription.create]]]
    [:handlers      {:optional true} [:maybe [:sequential ::notification.schema/notification-handler.create]]]]])

(defn- dashboard-row
  "The NotificationDashboard row of the `payload` of a dashboard Notification, with every column, so that the rows of a
  batch insert together."
  [payload]
  {:dashboard_id  (:dashboard_id payload)
   :parameters    (or (:parameters payload) [])
   :skip_if_empty (boolean (:skip_if_empty payload))
   :disable_links (boolean (:disable_links payload))})

(defn- dashcard-rows
  "The NotificationDashboardCard rows that put `dashcards` on the NotificationDashboard with `notification-dashboard-id`,
  in order, with every column, so that the rows of a batch insert together."
  [notification-dashboard-id dashcards]
  (vec (map-indexed (fn [i dashcard]
                      (-> (with-dashcard-defaults dashcard)
                          (as-> row (into {} (map (fn [column] [column (get row column)])) dashcard-columns))
                          (assoc :notification_dashboard_id notification-dashboard-id
                                 :position                  i)))
                    dashcards)))

(defn- create-batch!
  "Insert the Notifications of `rows` with their parts, with one insert for each kind of row, and return them in order."
  [rows]
  (let [card-rows      (into [] (keep #(when (= :notification/card (:payload_type %)) (:payload %))) rows)
        cards          (when (seq card-rows) (notification.db/insert-notification-cards! card-rows))
        dashboard-rows (into [] (keep #(when (= :notification/dashboard (:payload_type %)) (:payload %))) rows)
        dashboards     (when (seq dashboard-rows)
                         (notification.db/insert-notification-dashboards! (mapv dashboard-row dashboard-rows)))
        payload-ids    (volatile! {:notification/card      (map :id cards)
                                   :notification/dashboard (map :id dashboards)})
        payload-id!    (fn [row]
                         (let [payload-type (:payload_type row)]
                           (when (seq (get @payload-ids payload-type))
                             (u/prog1 (first (get @payload-ids payload-type))
                               (vswap! payload-ids update payload-type rest)))))
        instances      (notification.db/insert-notifications!
                        (mapv #(-> %
                                   (dissoc :subscriptions :handlers :payload)
                                   (assoc :payload_id (payload-id! %)))
                              rows))
        _              (when-let [dashcards (not-empty (vec (mapcat (fn [dashboard-payload dashboard]
                                                                      (dashcard-rows (:id dashboard)
                                                                                     (:dashboard_subscription_dashcards dashboard-payload)))
                                                                    dashboard-rows dashboards)))]
                         (notification.db/insert-notification-dashboard-cards! dashcards))
        handlers      (vec (mapcat (fn [row instance]
                                     (map #(assoc % :notification_id (:id instance)) (:handlers row)))
                                   rows instances))
        _             (create-notification-subscriptions!
                       (vec (mapcat (fn [row instance]
                                      (map #(assoc % :notification_id (:id instance)) (:subscriptions row)))
                                    rows instances)))
        templates     (models.channel/create-channel-templates! (into [] (keep :template) handlers))
        template-ids  (zipmap (keep-indexed (fn [i handler] (when (:template handler) i)) handlers)
                              (map :id templates))
        created       (create-notification-handlers!
                       (vec (map-indexed (fn [i handler]
                                           (-> handler
                                               (dissoc :recipients :template)
                                               (assoc :template_id (or (get template-ids i) (:template_id handler)))))
                                         handlers)))]
    (create-notification-recipients!
     (vec (mapcat (fn [handler created-handler]
                    (map #(assoc % :notification_handler_id (:id created-handler)) (:recipients handler)))
                  handlers created)))
    instances))

(mu/defn create-notifications! :- [:sequential (ms/InstanceOf :model/Notification)]
  "Insert the Notifications of `rows`, each with the `:subscriptions` and `:handlers` (with their recipients and
  templates) it has, in batches with one insert for each kind of row across a batch, in one transaction, publishing one
  create event for all, and return them in order."
  [rows :- [:sequential ::notification-with-parts.create]]
  (let [rows (mapv #(m/update-existing % :handlers dedupe-recipients) rows)]
    (doseq [{:keys [handlers]} rows]
      (validate-email-handlers! handlers)
      (check-template-maps handlers))
    (t2/with-transaction [_conn]
      (check-new-notifications rows)
      (let [instances (into [] (mapcat (comp create-batch! vec)) (partition-all mdb/create-partition-size rows))]
        (when (seq instances)
          (events/publish-event! :event/notification-row-create (events/create-event instances)))
        instances))))

(def ^:private part-models
  "The models of the parts of a Notification, which its update writes by its spec."
  [:model/NotificationCard :model/NotificationDashboard :model/NotificationDashboardCard
   :model/NotificationSubscription :model/NotificationHandler :model/NotificationRecipient])

(defn- parts
  "The rows of the parts of `notification`, as plain maps by id, by model."
  [notification]
  (let [notification-id (:id notification)
        payload-id      (:payload_id notification)
        payload-type    (:payload_type notification)
        handlers        (notification.db/handlers-for-notifications [notification-id])]
    (update-vals
     {:model/NotificationCard          (when (and payload-id (= :notification/card payload-type))
                                         (notification.db/notification-cards #{payload-id}))
      :model/NotificationDashboard     (when (and payload-id (= :notification/dashboard payload-type))
                                         (notification.db/notification-dashboards #{payload-id}))
      :model/NotificationDashboardCard (when (and payload-id (= :notification/dashboard payload-type))
                                         (notification.db/notification-dashboard-cards #{payload-id}))
      :model/NotificationSubscription (notification.db/subscriptions-for-notifications [notification-id])
      :model/NotificationHandler      handlers
      :model/NotificationRecipient    (when (seq handlers)
                                        (notification.db/recipients-for-handlers (mapv :id handlers)))}
     #(m/index-by :id (map (fn [row] (into {} row)) %)))))

(defn- log-part-changes!
  "Log to the change log the rows that an update of a Notification inserted, updated and deleted, from the `before` and
  `after` [[parts]] of the Notification."
  [before after]
  (doseq [model part-models
          :let  [old (get before model)
                 new (get after model)]]
    (change-log/log-changes! model :insert (vals (apply dissoc new (keys old))))
    (change-log/log-changes! model :update (for [[id row] new
                                                 :when    (and (contains? old id) (not= row (get old id)))]
                                             row))
    (change-log/log-changes! model :delete (vals (apply dissoc old (keys new))))))

(defn- replace-part-rows!
  "Make the rows of `model` that `existing` holds the `new-rows`, matched by id and compared on `columns`: one insert of
  the new rows, one delete of the missing ones, and one update for each distinct set of changes of the others."
  [model columns existing new-rows]
  (let [{:keys [to-create to-delete to-update]} (u/row-diff existing new-rows :to-compare #(select-keys % columns))]
    (when (seq to-create)
      (notification.db/insert-part-rows! model (mapv #(select-keys % columns) to-create)))
    (when (seq to-delete)
      (notification.db/delete-part-rows! model (mapv :id to-delete)))
    (notification.db/update-part-rows! model (map #(assoc (select-keys % columns) :id (:id %)) to-update))))

(defn- update-payload!
  "Make the NotificationCard `existing` the payload `new`: delete it when there is none, insert it when there was none or
  it has another id, update it when its columns differ."
  [existing new]
  (let [columns (select-keys new card-update-columns)]
    (cond
      (nil? new)                       (when existing
                                         (notification.db/delete-part-rows! :model/NotificationCard [(:id existing)]))
      (nil? existing)                  (notification.db/insert-part-rows! :model/NotificationCard [columns])
      (not= (:id new) (:id existing))  (do (notification.db/delete-part-rows! :model/NotificationCard [(:id existing)])
                                           (notification.db/insert-part-rows! :model/NotificationCard [columns]))
      (not= (select-keys new [:send_condition :send_once]) (select-keys existing [:send_condition :send_once]))
      (notification.db/update-part-rows! :model/NotificationCard [(assoc columns :id (:id existing))]))))

(defn- dashcard-ref
  "The values of the columns of `dashcard`, a NotificationDashboardCard row or what a caller gives to create one, that
  tell two cards of a payload apart, with the defaults a row is stored with."
  [dashcard]
  (let [dashcard (with-dashcard-defaults dashcard)]
    (mapv dashcard dashcard-columns)))

(defn- update-dashboard-payload!
  "Make the NotificationDashboard payload `existing` the payload `new`: its columns when they differ, and when `new` has
  `:dashboard_subscription_dashcards`, its cards, all deleted and inserted again with their index as position only when
  the ordered cards differ. Does nothing when either has no payload row, as `:payload_id` of a Notification cannot change."
  [existing new]
  (when (and existing new)
    (let [columns  (-> (select-keys new dashboard-update-columns)
                       ;; nil as on create, by [[dashboard-row]]
                       (m/update-existing :skip_if_empty boolean)
                       (m/update-existing :parameters #(or % [])))
          dashcards (:dashboard_subscription_dashcards new)]
      (when (not= columns (select-keys existing (keys columns)))
        (notification.db/update-part-rows! :model/NotificationDashboard [(assoc columns :id (:id existing))]))
      (when (and (some? dashcards)
                 (not= (map dashcard-ref dashcards)
                       (map dashcard-ref (:dashboard_subscription_dashcards existing))))
        (notification.db/delete-notification-dashboard-cards! [(:id existing)])
        (when (seq dashcards)
          (notification.db/insert-part-rows! :model/NotificationDashboardCard
                                             (dashcard-rows (:id existing) dashcards)))))))

(defn- template-write
  "What the template `new` of a handler asks of its `existing` template: `:delete` the id of one to delete, `:create` the
  columns of one to insert, `:update` the columns of one to update, and `:id` the id the handler keeps."
  [existing new]
  (let [columns (select-keys new template-columns)]
    (cond
      (nil? new)                       {:delete (:id existing)}
      (nil? existing)                  {:create columns}
      (not= (:id new) (:id existing))  {:delete (:id existing) :create columns}
      (not= columns (select-keys existing template-columns))
      {:update (assoc columns :id (:id existing)) :id (:id existing)}
      :else                            {:id (:id existing)})))

(defn- write-templates!
  "Apply `writes`, [[template-write]]s, with one delete, one insert and one update for each changed template, and return
  the id of the template each of them leaves its handler."
  [writes]
  (let [deletes (into [] (keep :delete) writes)
        creates (into [] (keep :create) writes)]
    (when (seq deletes)
      (notification.db/delete-part-rows! :model/ChannelTemplate deletes))
    (let [created-ids (volatile! (map :id (when (seq creates)
                                            (notification.db/insert-part-rows! :model/ChannelTemplate creates))))]
      (notification.db/update-part-rows! :model/ChannelTemplate (keep :update writes))
      (mapv (fn [{:keys [create id]}]
              (if create
                (u/prog1 (first @created-ids)
                  (vswap! created-ids rest))
                id))
            writes))))

(defn- update-handlers!
  "Make the NotificationHandlers `existing`, with their `:recipients` and `:template`, the `new-handlers`: matched by id,
  with one statement of each kind for all of them and their recipients and templates."
  [existing new-handlers]
  (let [{:keys [to-create to-delete to-update to-skip]} (u/row-diff existing new-handlers
                                                                    :to-compare #(select-keys % handler-columns))
        stored      (u/index-by :id existing)
        rows        (vec (concat to-create to-update to-skip))
        template-ids (write-templates! (mapv #(template-write (:template (stored (:id %))) (:template %)) rows))
        with-refs   (mapv #(assoc %1 :template_id %2) rows template-ids)
        created     (when (seq to-create)
                      (notification.db/insert-part-rows! :model/NotificationHandler
                                                         (mapv #(select-keys % handler-columns) (take (count to-create) with-refs))))
        handler-ids (into (mapv :id created) (map :id) (drop (count to-create) rows))]
    (when (seq to-delete)
      (notification.db/delete-part-rows! :model/NotificationHandler (mapv :id to-delete)))
    (notification.db/update-part-rows!
     :model/NotificationHandler
     (into []
           (keep-indexed (fn [i [row row-with-refs]]
                           (when (or (< i (count to-update))
                                     (not= (select-keys (merge (stored (:id row)) (select-keys row-with-refs [:template_id])) handler-columns)
                                           (select-keys row handler-columns)))
                             (assoc (select-keys row-with-refs handler-columns) :id (:id row)))))
           (drop (count to-create) (map vector rows with-refs))))
    (let [diffs (for [[row handler-id] (map vector rows handler-ids)
                      :when            (contains? row :recipients)]
                  (u/row-diff (:recipients (stored (:id row)))
                              (map #(assoc % :notification_handler_id handler-id) (:recipients row))
                              :to-compare #(select-keys % recipient-columns)))
          to-create-recipients (mapcat :to-create diffs)
          to-delete-recipients (mapcat :to-delete diffs)]
      (when (seq to-create-recipients)
        (notification.db/insert-part-rows! :model/NotificationRecipient (mapv #(select-keys % recipient-columns) to-create-recipients)))
      (when (seq to-delete-recipients)
        (notification.db/delete-part-rows! :model/NotificationRecipient (mapv :id to-delete-recipients)))
      (notification.db/update-part-rows! :model/NotificationRecipient
                                         (map #(assoc (select-keys % recipient-columns) :id (:id %)) (mapcat :to-update diffs))))))

(defn- update-parts!
  "Make the Notification `existing` the `new` one: its columns, its payload, its subscriptions, and its handlers with their
  recipients and templates, each part by id, so that the statements do not grow with the parts."
  [existing new]
  (let [notification-id (:id existing)
        columns         [:active :creator_id :payload_type :internal_id :payload_id]]
    (when (not= (select-keys new [:active :creator_id]) (select-keys existing [:active :creator_id]))
      (notification.db/update-notification-columns! notification-id (select-keys new columns)))
    (if (= :notification/dashboard (:payload_type existing))
      (update-dashboard-payload! (:payload existing) (:payload new))
      (update-payload! (:payload existing) (:payload new)))
    (replace-part-rows! :model/NotificationSubscription subscription-columns (:subscriptions existing)
                        (map #(assoc % :notification_id notification-id) (:subscriptions new)))
    (update-handlers! (:handlers existing)
                      (map #(assoc % :notification_id notification-id) (:handlers new)))))

(mr/def ::update-opts
  [:maybe [:map {:closed true}
           [:notifications {:optional true} [:maybe [:sequential ::FullyHydratedNotification]]]]])

(mu/defn update-notification! :- :nil
  "Make the Notification with `notification-id` the one `changes` describes, columns and all its parts, as a whole rather
  than a patch: the subscriptions and handlers it omits are deleted. Publishes its update event last, or its touch when
  only its parts changed. `:notifications` in `opts` holds the Notification as the caller already read and hydrated it."
  ([notification-id :- ms/PositiveInt
    changes         :- [:map {:closed false}]]
   (update-notification! notification-id changes nil))
  ([notification-id :- ms/PositiveInt
    changes         :- [:map {:closed false}]
    opts            :- ::update-opts]
   (let [existing-notification (or (first (filter #(= notification-id (:id %)) (:notifications opts)))
                                   (some-> (notification.db/notification notification-id) hydrate-notification))
         new-notification      (m/update-existing changes :handlers dedupe-recipients)]
     (validate-email-handlers! (:handlers new-notification))
     (when existing-notification
       (t2/with-transaction [_conn]
         (let [notification-before (notification.db/notification notification-id)
               active-before?      (:active notification-before)
               parts-before        (parts notification-before)
               subscriptions-old   (get parts-before :model/NotificationSubscription)
               handlers-old        (get parts-before :model/NotificationHandler)]
           (update-parts! existing-notification new-notification)
           (let [notification-after (notification.db/notification notification-id)
                 parts-after        (parts notification-after)
                 active-after?      (:active notification-after)
                 subscriptions-new  (get parts-after :model/NotificationSubscription)
                 handlers-new       (vals (get parts-after :model/NotificationHandler))
                 handler-key        (juxt :channel_type :channel_id :template_id)]
             (log-part-changes! parts-before parts-after)
             (check-handler-templates (remove #(= (handler-key %) (some-> (get handlers-old (:id %)) handler-key))
                                              handlers-new))
             (when (not= (boolean active-before?) (boolean active-after?))
               (update-subscription-triggers! active-after? (vals subscriptions-old)))
             (doseq [id (remove subscriptions-new (keys subscriptions-old))]
               (notification.task.send-trigger/delete-trigger-for-subscription! id))
             (doseq [[id subscription] subscriptions-new
                     :when             (not= subscription (get subscriptions-old id))]
               (notification.task.send-trigger/update-subscription-trigger! subscription))
             (let [event (events/update-event {notification-id notification-before}
                                              [{:id notification-id}]
                                              {:objects {notification-id notification-after}})]
               (cond
                 (seq (:changes event))              (events/publish-event! :event/notification-row-update event)
                 (not= parts-before parts-after)     (events/publish-event! :event/notification-row-update
                                                                            (events/touch-event [notification-after])))))))))
   nil))

(mu/defn append-dashboard-cards! :- :nil
  "Append the NotificationDashboardCard `rows` (with the `:notification_id` of their Notification, which is not stored)
  in one transaction, with the model defaults, publishing, last, the touch event of each Notification that gains one."
  [rows :- [:sequential [:map {:closed false}
                         [:notification_id           ms/PositiveInt]
                         [:notification_dashboard_id ms/PositiveInt]
                         [:card_id                   ms/PositiveInt]
                         [:dashboard_card_id         ms/PositiveInt]
                         [:position                  ms/IntGreaterThanOrEqualToZero]]]]
  (when (seq rows)
    (t2/with-transaction [_conn]
      (doseq [batch (partition-all mdb/create-partition-size rows)]
        (notification.db/insert-notification-dashboard-cards!
         (mapv #(dissoc % :notification_id) batch)))
      (events/publish-event! :event/notification-row-update
                             (events/touch-event (vec (notification.db/notifications-by-id
                                                       (vec (distinct (map :notification_id rows)))))))))
  nil)

(defn- flipped-ids
  "The ids of the Notifications of `stored` whose `:active` the changes in `requested`, a map from id, flip."
  [stored requested]
  (filterv (fn [id]
             (let [changes (requested id)]
               (and (contains? changes :active)
                    (not= (boolean (:active (stored id))) (boolean (:active changes))))))
           (keys requested)))

(defn- update-triggers-of-flipped!
  "Add or remove the Quartz triggers of the cron subscriptions of the Notifications that `requested` activates or
  deactivates."
  [stored requested]
  (doseq [[active ids] (group-by #(boolean (:active (requested %))) (flipped-ids stored requested))]
    (update-subscription-triggers! active (notification.db/subscriptions-for-notifications (vec ids)))))

(defn- publish-notification-updates!
  "Add or remove the Quartz triggers of the cron subscriptions of the Notifications of `id->stored` that `updates` activate
  or deactivate, then publish the update event of the Notifications."
  [updates id->stored _id->updated]
  (update-triggers-of-flipped! id->stored (into {} (map (juxt :id #(dissoc % :id))) updates))
  (events/publish-event! :event/notification-row-update (events/update-event id->stored updates)))

(mu/defn update-notifications! :- :nil
  "Apply the changes in each of `rows`, the id of a Notification and the columns to change, in one transaction,
  publishing their update event, a change of `:active` adding or removing the Quartz triggers of their cron
  subscriptions."
  [rows :- [:sequential ::notification.schema/notification.update]]
  (mdb/update-batched! :model/Notification rows
                       {:before-update (fn [rows id->stored] (filterv (comp id->stored :id) rows))
                        :after-update  publish-notification-updates!}))

(defn- delete-cascades-and-publish!
  "Delete the Quartz triggers of the cron subscriptions of `notifications` and their NotificationCards and
  NotificationDashboards, then publish their delete event."
  [notifications]
  (let [ids (mapv :id notifications)]
    (doseq [subscription (notification.db/subscriptions-for-notifications ids)
            :when        (= :notification-subscription/cron (:type subscription))]
      (notification.task.send-trigger/delete-trigger-for-subscription! (:id subscription)))
    (notification.db/delete-notification-cards-for-notifications! ids)
    (notification.db/delete-notification-dashboards-for-notifications! ids))
  (events/publish-event! :event/notification-row-delete (events/delete-event notifications)))

(mu/defn delete-notifications! :- :nil
  "Delete the Notifications with `notification-ids` along with the NotificationCards and NotificationDashboards they hold
  and the Quartz triggers of their cron subscriptions, in one transaction, publishing their delete event right before the first Notification
  statement."
  [notification-ids :- [:sequential ms/PositiveInt]]
  (mdb/delete-batched! :model/Notification notification-ids {:before-delete delete-cascades-and-publish!}))

(mu/defn delete-notifications-of-dashboards! :- :nil
  "Delete the dashboard Notifications of the Dashboards with `dashboard-ids`, as [[delete-notifications!]] does."
  [dashboard-ids :- [:sequential ::lib.schema.id/dashboard]]
  (when-let [notification-ids (seq (notification.db/dashboard-notification-ids-for-dashboards dashboard-ids))]
    (delete-notifications! (vec notification-ids))))

(mu/defn delete-notification-dashboard-cards-for-dashcards! :- :nil
  "Delete the NotificationDashboardCards of the DashboardCards with `dashcard-ids`, logging them to the change log and
  publishing no event."
  [dashcard-ids :- [:sequential ::lib.schema.id/dashcard]]
  (when (seq dashcard-ids)
    (notification.db/delete-notification-dashboard-cards-for-dashcards! dashcard-ids))
  nil)

(mu/defn log-notification-dashboard-cards-in-tabs! :- :nil
  "Log to the change log the deletion of the NotificationDashboardCards that the delete of the DashboardTabs with
  `tab-ids` cascades to."
  [tab-ids :- [:sequential ms/PositiveInt]]
  (notification.db/log-notification-dashboard-cards-in-tabs! tab-ids))

(mu/defn delete-notification-recipients! :- :nil
  "Delete the NotificationRecipients with `recipient-ids`, publishing no event as a recipient leaving is upkeep, not a
  change of its Notification."
  [recipient-ids :- [:sequential ms/PositiveInt]]
  (when (seq recipient-ids)
    (notification.db/delete-recipients! (vec recipient-ids)))
  nil)

(mu/defn delete-notification-recipients-for-users! :- :nil
  "Delete the NotificationRecipients of the Users with `user-ids`, as [[delete-notification-recipients!]] does."
  [user-ids :- [:sequential ::lib.schema.id/user]]
  (when (seq user-ids)
    (delete-notification-recipients! (mapv :id (notification.db/recipients-for-users user-ids))))
  nil)

(mu/defn remove-notification-handlers-for-channels! :- :nil
  "Delete the NotificationHandlers that send to the Channels with `channel-ids`, in one transaction, and deactivate
  each Notification left with no handler that can deliver, publishing its update event."
  [channel-ids :- [:sequential ms/PositiveInt]]
  (t2/with-transaction [_conn]
    ;; which Notifications stop is read before the delete, while their handlers still exist
    (let [{:keys [handlers stopping-ids]} (channel-removal channel-ids)]
      (when (seq handlers)
        (notification.db/delete-handlers! (mapv :id handlers)))
      ;; deactivating a Notification removes its trigger, so it no longer runs its query
      (when (seq stopping-ids)
        (update-notifications! (mapv #(hash-map :id % :active false) stopping-ids)))))
  nil)

(defmethod models.channel/delete-for-channels! :model/NotificationHandler
  [_model channel-ids _opts]
  (remove-notification-handlers-for-channels! channel-ids))

(defn unsubscribe-user!
  "Unsubscribe a user from a notification by deleting its NotificationRecipients, as [[delete-notification-recipients!]]
  does."
  [notification-id user-id]
  (delete-notification-recipients! (mapv :id (notification.db/user-recipients-for-notification notification-id user-id))))

;;; ------------------------------------------------ Specs ------------------------------------------------

(defmethod app-db-copy/spec :model/Notification [_model]
  {:skip? false})

(defmethod change-log/spec :model/Notification [_model]
  {:track [:payload_type :active :internal_id :payload_id :creator_id]
   :skip  []})

(defmethod app-db-copy/spec :model/NotificationSubscription [_model]
  {:skip? false})

(defmethod change-log/spec :model/NotificationSubscription [_model]
  {:track [:notification_id :type :event_name :cron_schedule :ui_display_type]
   :skip  []})

(defmethod app-db-copy/spec :model/NotificationHandler [_model]
  {:skip? false})

(defmethod change-log/spec :model/NotificationHandler [_model]
  {:track [:channel_type :notification_id :channel_id :template_id :active :details]
   :skip  []})

(defmethod app-db-copy/spec :model/NotificationRecipient [_model]
  {:skip? false})

(defmethod change-log/spec :model/NotificationRecipient [_model]
  {:track [:notification_handler_id :type :user_id :permissions_group_id :details]
   :skip  []})

(defmethod app-db-copy/spec :model/NotificationCard [_model]
  {:skip? false})

(defmethod change-log/spec :model/NotificationCard [_model]
  {:track [:card_id :send_once :send_condition :disable_links]
   :skip  []})

(defmethod app-db-copy/spec :model/NotificationDashboard [_model]
  {:skip? false})

(defmethod change-log/spec :model/NotificationDashboard [_model]
  {:track [:dashboard_id :parameters :skip_if_empty :disable_links :legacy_pulse_id]
   :skip  []})

(defmethod app-db-copy/spec :model/NotificationDashboardCard [_model]
  {:skip? false})

(defmethod change-log/spec :model/NotificationDashboardCard [_model]
  {:track [:notification_dashboard_id :card_id :dashboard_card_id :position :include_csv :include_xls :format_rows
           :pivot_results]
   :skip  []})

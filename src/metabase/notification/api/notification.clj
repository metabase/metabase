(ns metabase.notification.api.notification
  "/api/notification endpoints"
  (:require
   [clojure.data :refer [diff]]
   [clojure.string :as str]
   [malli.error :as me]
   [medley.core :as m]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.channel.email.messages :as messages]
   [metabase.channel.form-input :as channel.form-input]
   [metabase.channel.models.channel :as models.channel]
   [metabase.channel.settings :as channel.settings]
   [metabase.embedding.util :as embed.util]
   [metabase.events.core :as events]
   [metabase.models.interface :as mi]
   [metabase.notification.api.recipients :as recipients]
   [metabase.notification.core :as notification]
   [metabase.notification.db :as notification.db]
   [metabase.notification.models :as models.notification]
   [metabase.notification.schema :as notification.schema]
   [metabase.util :as u]
   [metabase.util.cron :as u.cron]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- handler-api-input
  [handler-schema recipient-schema]
  [:merge
   handler-schema
   [:map {:closed true}
    [:template   {:optional true} [:multi {:dispatch map?}
                                   [true ::models.channel/ChannelTemplateUserProvided]
                                   [false :nil]]]
    [:channel    {:optional true} [:maybe ::models.channel/Channel]]
    [:recipients {:optional true} [:sequential recipient-schema]]]])

(mr/def ::CreateNotificationParams
  "Notification schema for a create request, or for sending one that was never saved. Like
  FullyHydratedNotification but restricts templates to user-provided types only (no handlebars-resource),
  and carries no ids since the body has no row of its own."
  (models.notification/hydrated-notification-schema
   (handler-api-input ::models.notification/CreateNotificationHandlerParams
                      ::models.notification/CreateNotificationRecipientParams)
   {:with-id? false}))

(mr/def ::NotificationApiUpdateInput
  "Notification schema for an update request, restricted to what an update writes. On PUT
  the URL, not the body, identifies the target (RFC 9110 §9.3.4), so a client-sent id is stripped."
  (models.notification/hydrated-notification-schema
   (handler-api-input ::notification.schema/notification-handler
                      ::models.notification/NotificationRecipient)
   {:with-id? true :update-input? true}))

(mr/def ::send-status
  [:enum :sent :skipped])

(mr/def ::SendNotificationResponse
  "Response schema for the `send/` and `:id/send/` endpoints"
  [:map {:closed true}
   [:status ::send-status]
   [:skip_reason {:optional true} [:maybe string?]]])

(defn- check-no-resource-templates!
  "Validate that no handler uses handlebars-resource templates. That type is internal only."
  [handlers]
  (doseq [{:keys [template]} handlers
          :when template
          :let [template-type (some-> template :details :type keyword)]]
    (when (= :email/handlebars-resource template-type)
      (throw (ex-info "invalid template" {:status-code 400})))))

(defn- check-inline-channels!
  "Validate that an inline `:channel` or `:channel_id` handler requires the same permission as creating one."
  [handlers]
  (when (some #(or (:channel %) (:channel_id %)) handlers)
    (api/check-403 (mi/can-write? (t2/hydrate (t2/instance :model/Channel {}) :can_write)))))

(defn- handler-touches-template?
  [{:keys [template template_id]}]
  (or (map? template) (some? template_id)))

(defn- check-handler-templates!
  "Validate the templates carried by a notification request's `handlers`: reject internal-only
  handlebars-resource templates (400), and require the same permission as writing a `ChannelTemplate`
  directly (403) for any template the request creates, overwrites, or deletes. `existing-handlers`
  (nil on create) hold templates an update may overwrite or delete, so a template on either side
  gates the write."
  ([handlers] (check-handler-templates! handlers nil))
  ([handlers existing-handlers]
   (check-no-resource-templates! handlers)
   (when (or (some handler-touches-template? handlers)
             (some handler-touches-template? existing-handlers))
     (api/check-403 (mi/can-write? (t2/hydrate (t2/instance :model/ChannelTemplate {}) :can_write))))))

;; Dashboard notifications keep the options of the dashboard subscriptions they replace: user and raw-email
;; recipients, and the hourly, daily, weekly and monthly schedules. Card notifications and system events are unaffected.

(defn- dashboard-notification?
  [notification]
  (= :notification/dashboard (some-> (:payload_type notification) keyword)))

(defn- check-dashboard-recipients!
  "Throw a 400 if a handler of the dashboard notification `body` has a group recipient."
  [body]
  (when (and (dashboard-notification? body)
             (some #(= :notification-recipient/group (some-> (:type %) keyword))
                   (mapcat :recipients (:handlers body))))
    (throw (ex-info (tru "Dashboard notifications cannot have group recipients.") {:status-code 400}))))

(defn- check-dashboard-schedule!
  "Throw a 400 unless the dashboard notification `body` has exactly one cron subscription, and it is an hourly, daily,
  weekly or monthly schedule at minute 0."
  [body]
  (when (dashboard-notification? body)
    (let [crons (filter #(= :notification-subscription/cron (some-> (:type %) keyword)) (:subscriptions body))]
      (when-not (and (= 1 (count crons))
                     (u.cron/representable-schedule? (:cron_schedule (first crons))))
        (throw (ex-info (tru "Dashboard notifications need exactly one hourly, daily, weekly or monthly schedule.")
                        {:status-code 400}))))))

(defn- check-payload-type-unchanged!
  "Throw a 400 if `body` gives the notification `existing` another payload type."
  [body existing]
  (when (not= (some-> (:payload_type body) keyword) (some-> (:payload_type existing) keyword))
    (throw (ex-info (tru "The payload type of a notification cannot be changed.") {:status-code 400}))))

(defn- check-dashboard-id-unchanged!
  "Throw a 400 if `body` moves the dashboard notification `existing` to another dashboard."
  [body existing]
  (when (and (dashboard-notification? existing)
             (not= (get-in body [:payload :dashboard_id]) (get-in existing [:payload :dashboard_id])))
    (throw (ex-info (tru "The dashboard of a dashboard notification cannot be changed.") {:status-code 400}))))

(defn- check-dashboard-notification!
  "The checks of a dashboard notification request `body` that the shared schemas do not make."
  [body]
  (check-dashboard-recipients! body)
  (check-dashboard-schedule! body))

(defn- handler-type [handler] (some-> (:channel_type handler) keyword))

(defn- check-dashboard-shape!
  "Throw a 400 if the dashboard notification `body` has an http handler, a template recipient, a template of its own,
  or a subscription that is not a cron schedule."
  [{:keys [handlers subscriptions] :as body}]
  (when (dashboard-notification? body)
    (when (some #(= :channel/http (handler-type %)) handlers)
      (throw (ex-info (tru "Dashboard notifications cannot use an http channel.") {:status-code 400})))
    (when (some #(= :notification-recipient/template (some-> (:type %) keyword)) (mapcat :recipients handlers))
      (throw (ex-info (tru "Dashboard notifications cannot have template recipients.") {:status-code 400})))
    (when (some #(or (some? (:template_id %)) (some? (:template %))) handlers)
      (throw (ex-info (tru "Dashboard notifications cannot have a custom template.") {:status-code 400})))
    (when (some #(not= :notification-subscription/cron (some-> (:type %) keyword)) subscriptions)
      (throw (ex-info (tru "Dashboard notifications can only have cron subscriptions.") {:status-code 400})))))

(defn- recipient-type [recipient] (some-> (:type recipient) keyword))

(defn- recipient-fits-handler?
  "Whether `recipient` has a shape the handler of `channel-type` sends to: an email handler takes users and email
  addresses (and groups and templates, which the dashboard checks reject on their own), a Slack handler only names."
  [channel-type recipient]
  (let [{:keys [value channel_id]} (:details recipient)]
    (case channel-type
      :channel/email (case (recipient-type recipient)
                       :notification-recipient/raw-value (and (u/email? value) (nil? channel_id))
                       true)
      :channel/slack (and (= :notification-recipient/raw-value (recipient-type recipient))
                          (not (str/blank? value)))
      true)))

(defn- check-handler-channels!
  "Throw a 400 if a handler of `handlers` names a channel that does not exist, or one of another type than its
  `channel_type`, or has a recipient its channel type does not send to. Only recipients without an id are shape-checked,
  so that an update can echo the rows it has."
  [handlers]
  (let [channel-ids   (into [] (comp (keep :channel_id) (distinct)) handlers)
        channel-types (if (seq channel-ids) (notification.db/channel-types-by-id channel-ids) {})]
    (doseq [{:keys [channel_id channel recipients] :as handler} handlers
            :let [channel-type (handler-type handler)]]
      (when (and channel_id (not (contains? channel-types channel_id)))
        (throw (ex-info (tru "Channel {0} does not exist." channel_id) {:status-code 400})))
      (doseq [other-type [(when channel_id (get channel-types channel_id))
                          (some-> (:type channel) keyword)]
              :when (and other-type (not= other-type channel-type))]
        (throw (ex-info (tru "A {0} handler cannot send through a {1} channel." (name channel-type) (name other-type))
                        {:status-code 400})))
      (when-not (every? (partial recipient-fits-handler? channel-type) (remove :id recipients))
        (throw (ex-info (tru "A {0} handler has a recipient of the wrong kind." (name channel-type))
                        {:status-code 400}))))))

(defn- slack-handler? [handler] (= :channel/slack (handler-type handler)))

(defn- slack-recipient-keys [recipients]
  (into #{} (map (juxt recipient-type :user_id :permissions_group_id (comp not-empty :details))) recipients))

(defn- kept-slack-handler?
  "Whether the Slack `handler` of an update is the stored handler with its id as it is: the same channel, recipients and
  active flag, or the same but turned off. A key the handler leaves out keeps its stored value."
  [stored-by-id {:keys [id] :as handler}]
  (when-let [stored (and id (stored-by-id id))]
    (and (slack-handler? stored)
         (= (:channel_id stored) (get handler :channel_id (:channel_id stored)))
         (or (not (contains? handler :recipients))
             (= (slack-recipient-keys (:recipients stored)) (slack-recipient-keys (:recipients handler))))
         (not (and (:active handler) (false? (:active stored)))))))

(defn- check-slack-allowed!
  "Throw a 403 if a sandboxed, impersonated or tenant user would send to Slack through a Slack handler of `handlers`
  that `allowed?` does not accept."
  [handlers allowed?]
  (when (and (some #(and (slack-handler? %) (not (allowed? %))) handlers)
             (channel.form-input/slack-restricted-user?))
    (throw (ex-info (tru "You cannot send to Slack.") {:status-code 403}))))

(defn- check-slack-unarchive-allowed!
  "Throw a 403 if a sandboxed, impersonated or tenant user turns the `existing` notification back on by the update
  `body` while it keeps an active Slack handler."
  [body existing]
  (when (and (true? (:active body)) (false? (:active existing)))
    (let [stored-by-id (u/index-by :id (:handlers existing))]
      (check-slack-allowed! (if (contains? body :handlers) (:handlers body) (:handlers existing))
                            #(false? (get % :active (:active (stored-by-id (:id %)))))))))

(defn- check-no-system-event-subscriptions!
  "Throw a 400 if the card or dashboard notification `body` has a system-event subscription."
  [{:keys [subscriptions] :as body}]
  (when (and (contains? #{:notification/card :notification/dashboard} (some-> (:payload_type body) keyword))
             (some #(= :notification-subscription/system-event (some-> (:type %) keyword)) subscriptions))
    (throw (ex-info (tru "Card and dashboard notifications cannot have system-event subscriptions.")
                    {:status-code 400}))))

(defn- check-notification-shape!
  "The checks of a notification request `body` by its payload type, which for an update is the stored one: only a
  superuser makes a testing or system-event notification, and a card or dashboard notification keeps to the options of
  its kind."
  [body]
  (when (contains? #{:notification/testing :notification/system-event} (some-> (:payload_type body) keyword))
    (api/check-superuser))
  (check-dashboard-shape! body)
  (check-no-system-event-subscriptions! body))

(defn- check-request-shape
  "Throws a 400 unless `value` is valid for `schema`, the request schema of the endpoint that shares the entry function
  with the tools that call it directly."
  [schema value]
  (when-let [error (mr/explain schema value)]
    (throw (ex-info (tru "Invalid notification request.")
                    {:status-code 400
                     :errors      (me/humanize error)}))))

(defn fetch-notification
  "Get a notification by id with every recipient, as the checks, the sends and the update diff need it. Not for an API
  response: use [[get-notification]]."
  [id]
  (-> (notification.db/notification id)
      api/check-404
      models.notification/hydrate-notification))

(defn get-notification
  "Get a notification by id, without the recipients the current user may not see."
  [id]
  (first (recipients/for-caller [(fetch-notification id)])))

(defn- card-notification?
  [notification]
  (= :notification/card (:payload_type notification)))

(defn- assoc-caller-dashboards
  "`notifications` with the `id`, `name` and `archived` of its Dashboard on each dashboard notification, which every
  caller who may read the notification sees."
  [notifications]
  (models.notification/assoc-payload-dashboards notifications [:id :name :archived]))

(defn list-notifications
  "List notifications. See `GET /` for parameters."
  [{:keys [creator_id creator_or_recipient_id recipient_id card_id dashboard_id payload_type include_inactive]}]
  ;; filtering by a user the caller may not see as a recipient would reveal what that user receives
  (if-not (every? recipients/visible-user? (remove nil? [creator_or_recipient_id recipient_id]))
    []
    (->> (models.notification/readable-notifications
          {:creator-id               creator_id
           :creator-or-recipient-id  creator_or_recipient_id
           :recipient-id             recipient_id
           :card-id                  card_id
           :dashboard-id             dashboard_id
           :payload-type             payload_type
           :include-inactive?        include_inactive})
         recipients/for-caller
         assoc-caller-dashboards)))

;; TODO (Cam 10/28/25) -- fix this endpoint so it uses kebab-case for query parameters for consistency with the rest
;; of the REST API
;;
;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-query-params-use-kebab-case
                      :metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/"
  "List notifications.
  - `creator_id`: if provided returns only notifications created by this user
  - `recipient_id`: if provided returns only notification that has recipient_id as a recipient
  - `creator_or_recipient_id`: if provided returns only notification that has user_id as creator or recipient
  - `card_id`: if provided returns only notification that has card_id as payload
  - `dashboard_id`: if provided returns only notification that has dashboard_id as payload

  A dashboard notification's `payload.dashboard` has the `id`, `name` and `archived` of its dashboard."
  [_route-params
   {:keys [creator_id creator_or_recipient_id recipient_id card_id dashboard_id include_inactive payload_type]} :-
   [:map {:closed true}
    [:creator_id              {:optional true} ms/PositiveInt]
    [:recipient_id            {:optional true} ms/PositiveInt]
    [:creator_or_recipient_id {:optional true} ms/PositiveInt]
    [:card_id                 {:optional true} ms/PositiveInt]
    [:dashboard_id            {:optional true} ms/PositiveInt]
    [:include_inactive        {:optional true} ms/BooleanValue]
    [:payload_type            {:optional true} [:maybe (into [:enum] models.notification/notification-types)]]]]
  (list-notifications {:creator_id              creator_id
                       :recipient_id            recipient_id
                       :creator_or_recipient_id creator_or_recipient_id
                       :card_id                 card_id
                       :dashboard_id            dashboard_id
                       :include_inactive        include_inactive
                       :payload_type            payload_type}))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/:id"
  "Get a notification by id. A dashboard notification's `payload.dashboard` has the `id`, `name` and `archived` of its
  dashboard."
  [{:keys [id]} :- [:map {:closed true} [:id ms/PositiveInt]]]
  (-> (fetch-notification id)
      api/read-check
      vector
      recipients/for-caller
      assoc-caller-dashboards
      first))

(defn- email-recipients
  "The user and raw-value recipients of the email handlers of `notification`."
  [notification]
  (->> (:handlers notification)
       (filter #(= :channel/email ((comp keyword :channel_type) %)))
       (mapcat :recipients)
       (filter #(#{:notification-recipient/user :notification-recipient/raw-value} ((comp keyword :type) %)))))

(defn- user-recipient? [recipient]
  (= :notification-recipient/user ((comp keyword :type) recipient)))

(defn- deactivated-recipient-emails
  "A map of user ID to email of the user recipients of `notifications` whose hydrated `:user` has no email (a
  deactivated user), read at once."
  [notifications]
  (let [user-ids (into #{}
                       (comp (mapcat email-recipients)
                             (filter user-recipient?)
                             (remove (comp :email :user))
                             (keep :user_id))
                       notifications)]
    (when (seq user-ids)
      (notification.db/user-emails user-ids))))

(defn- all-email-recipients
  "The email addresses of the email recipients of `notification`,
  with `user-emails` from [[deactivated-recipient-emails]]."
  [notification user-emails]
  (->> (email-recipients notification)
       (map (fn [recipient]
              (if (user-recipient? recipient)
                (or (-> recipient :user :email) (get user-emails (:user_id recipient)))
                (-> recipient :details :value))))
       (remove nil?)
       set))

(defn- send-you-were-added-card-notification-email! [notification]
  (when (channel.settings/email-configured?)
    (let [current-user? #{(:email @api/*current-user*)}]
      (when-let [recipients-except-creator (->> (all-email-recipients notification
                                                                      (deactivated-recipient-emails [notification]))
                                                (remove current-user?)
                                                seq)]
        (messages/send-you-were-added-card-notification-email!
         (update notification :payload #(t2/hydrate % :card)) recipients-except-creator @api/*current-user*)))))

(mu/defn dashboard-subscription-dashcards :- [:sequential ::notification.schema/notification-dashboard-card.create]
  "The `:dashboard_subscription_dashcards` of a dashboard notification payload that sends `dashcards`, the
  DashboardCards of a dashboard: one row per dashcard with a card, in the order given, with no attachments."
  [dashcards :- [:sequential [:map [:id ms/PositiveInt] [:card_id {:optional true} [:maybe ms/PositiveInt]]]]]
  (into []
        (keep (fn [{:keys [id card_id]}]
                (when card_id
                  {:card_id           card_id
                   :dashboard_card_id id
                   :include_csv       false
                   :include_xls       false})))
        dashcards))

(mu/defn create-notification! :- ::models.notification/FullyHydratedNotification
  "Create a notification with permission checks, hydration, email notifications, and event publishing."
  [notification-info :- ::CreateNotificationParams]
  (check-request-shape ::CreateNotificationParams notification-info)
  (check-handler-templates! (:handlers notification-info))
  (check-handler-channels! (:handlers notification-info))
  (check-dashboard-notification! notification-info)
  (check-notification-shape! notification-info)
  (api/create-check :model/Notification notification-info)
  (check-slack-allowed! (:handlers notification-info) (constantly false))
  (let [notification (models.notification/hydrate-notification
                      (first (models.notification/create-notifications! [notification-info])))]
    (when (card-notification? notification)
      (send-you-were-added-card-notification-email! notification))
    notification))

(api.macros/defendpoint :post "/" :- ::models.notification/FullyHydratedNotification
  "Create a new notification, return the created notification."
  [_route _query body :- ::CreateNotificationParams request]
  (first
   (recipients/for-caller
    [(create-notification!
      (-> body
          (update :payload_type keyword)
          (assoc :creator_id api/*current-user-id*)
          (assoc-in [:payload :disable_links]
                    (embed.util/is-modular-embedding-or-modular-embedding-sdk-request? request))))])))

(defn- notify-notification-updates!
  "Send notification emails based on changes between updated and existing notification"
  [updated-notification existing-notification user-emails]
  (when (channel.settings/email-configured?)
    (let [was-active?  (:active existing-notification)
          is-active?   (:active updated-notification)
          current-user @api/*current-user*
          old-emails   (all-email-recipients existing-notification user-emails)
          new-emails   (all-email-recipients updated-notification user-emails)
          notification (update existing-notification :payload #(t2/hydrate % :card))]
      (cond
        ;; Notification was just archived - notify all users they were unsubscribed
        (and was-active? (not is-active?))
        (messages/send-you-were-removed-notification-card-email! notification old-emails current-user)

        ;; Notification was just unarchived - notify all users they were added
        (and (not was-active?) is-active?)
        (messages/send-you-were-added-card-notification-email! notification new-emails @api/*current-user*)

        (not= old-emails new-emails)
        (let [[removed-recipients added-recipients _] (diff old-emails new-emails)]
          (when (seq removed-recipients)
            (messages/send-you-were-removed-notification-card-email! notification removed-recipients current-user))
          (when (seq added-recipients)
            (messages/send-you-were-added-card-notification-email! notification added-recipients @api/*current-user*)))))))

(defn publish-notification-updates!
  "Send the recipient emails for the `:active` transition or the recipient changes of each `[updated existing]` pair
  of hydrated notifications in `pairs`, then publish one `:event/notification-update` for all of them, for the PUT
  endpoint and the admin bulk endpoint alike."
  [pairs]
  (let [card-pairs  (filter (comp card-notification? second) pairs)
        user-emails (when (and (seq card-pairs) (channel.settings/email-configured?))
                      (deactivated-recipient-emails (mapcat identity card-pairs)))]
    (doseq [[updated existing] card-pairs]
      (notify-notification-updates! updated existing user-emails)))
  (when (seq pairs)
    (events/publish-event! :event/notification-update
                           {:objects (mapv (fn [[updated existing]]
                                             {:object updated :previous-object existing})
                                           pairs)
                            :user-id api/*current-user-id*})))

(defn- body-with-authoritative-ids
  "Set the URL notification's `:id` on `body`, and its payload's `:id` when the body carries a payload, so that an update
  keeps the primary keys of the rows it matches."
  [body {:keys [id payload_id]}]
  (cond-> (assoc body :id id)
    (and (:payload body) payload_id) (assoc-in [:payload :id] payload_id)))

(mu/defn update-notification!
  "Update notification `id` from `body` with the permission and handler-template checks and
  post-update side effects, and return the updated hydrated notification. `body` is a whole
  notification, not a patch: the update deletes the subscription and handler rows it doesn't
  find there."
  [id   :- ms/PositiveInt
   body :- ::NotificationApiUpdateInput]
  (check-request-shape ::NotificationApiUpdateInput body)
  (let [existing-notification (api/write-check (fetch-notification id))]
    (check-payload-type-unchanged! body existing-notification)
    (api/update-check existing-notification body)
    (check-handler-templates! (:handlers body) (:handlers existing-notification))
    (check-handler-channels! (:handlers body))
    (check-slack-allowed! (:handlers body) (partial kept-slack-handler? (u/index-by :id (:handlers existing-notification))))
    (check-slack-unarchive-allowed! body existing-notification)
    (check-dashboard-notification! (assoc body :payload_type (:payload_type existing-notification)))
    (check-notification-shape! (assoc body :payload_type (:payload_type existing-notification)))
    (check-dashboard-id-unchanged! body existing-notification)
    (let [body (-> body
                   ;; set on create, from the request that made the notification, and not by an update
                   (m/update-existing :payload dissoc :disable_links)
                   (body-with-authoritative-ids existing-notification)
                   (recipients/restore-hidden-recipients existing-notification))]
      (models.notification/update-notification! id body {:notifications [existing-notification]})
      (let [updated (fetch-notification id)]
        (publish-notification-updates! [[updated existing-notification]])
        (first (recipients/for-caller [updated]))))))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :put "/:id"
  "Update a notification, can also update its subscriptions, handlers.
  Return the updated notification.

  `creator_id` (owner) can be reassigned here only by superusers (e.g. the admin 'Edit alert'
  modal's owner picker). `mi/can-update?` rejects a non-superuser reassignment attempt with 403.
  Echoing back the unchanged value is fine."
  [{:keys [id]} :- [:map {:closed true} [:id ms/PositiveInt]]
   _query
   body :- ::NotificationApiUpdateInput]
  (update-notification! id body))

(api.macros/defendpoint :post "/:id/send" :- ::SendNotificationResponse
  "Send a notification by id."
  [{:keys [id]} :- [:map {:closed true} [:id ms/PositiveInt]]
   _query
   {:keys [handler_ids]} :- [:map {:closed true} [:handler_ids {:optional true} [:sequential ms/PositiveInt]]]]
  (let [notification (cond-> (fetch-notification id)
                       (seq handler_ids)
                       (update :handlers (fn [handlers] (filter (comp (set handler_ids) :id) handlers))))]
    ;; sending runs the notification's payload as its creator, so gate on write access rather than read access
    (api/write-check notification)
    (check-slack-allowed! (:handlers notification) (comp false? :active))
    (notification/send-notification! notification :notification/sync? true)))

(defn- promote-to-t2-instance
  [notification]
  (->  (t2/instance :model/Notification notification)
       (m/update-existing :handlers #(map (fn [x]
                                            (-> (t2/instance :model/NotificationHandler x)
                                                (m/update-existing :channel (fn [c] (t2/instance :model/Channel) c))
                                                (m/update-existing :template (fn [t] (t2/instance :model/ChannelTemplate) t))
                                                (m/update-existing :recipients (fn [recipients] (map (fn [r] (t2/instance :model/NotificationRecipient r)) recipients)))))
                                          %))
       (m/update-existing :subscriptions #(map (fn [x] (t2/instance :model/NotificationSubscription x)) %))))

(api.macros/defendpoint :post "/send" :- ::SendNotificationResponse
  "Send an unsaved notification."
  [_route _query body :- ::CreateNotificationParams request]
  (check-handler-templates! (:handlers body))
  (check-inline-channels! (:handlers body))
  (check-handler-channels! (:handlers body))
  (check-dashboard-notification! body)
  (check-notification-shape! body)
  (api/create-check :model/Notification body)
  (check-slack-allowed! (:handlers body) (comp false? :active))
  (models.notification/validate-email-handlers! (:handlers body))
  (let [notification (-> body
                         (assoc :creator_id api/*current-user-id*)
                         (assoc-in [:payload :disable_links]
                                   (embed.util/is-modular-embedding-or-modular-embedding-sdk-request? request))
                         promote-to-t2-instance)]
    (notification/send-notification! notification :notification/sync? true)))

(defn unsubscribe-user!
  "Unsubscribe a user from a notification."
  [notification-id user-id]
  (let [notification (fetch-notification notification-id)]
    (api/check-403 (models.notification/current-user-is-recipient? notification))
    (models.notification/unsubscribe-user! notification-id user-id)
    (u/prog1 (fetch-notification notification-id)
      (when (card-notification? <>)
        (u/ignore-exceptions
          (messages/send-you-unsubscribed-notification-card-email!
           (update <> :payload #(t2/hydrate % :card))
           [(:email @api/*current-user*)])))
      (events/publish-event! :event/notification-unsubscribe {:object {:id notification-id}
                                                              :user-id api/*current-user-id*}))))

(api.macros/defendpoint :post "/:id/unsubscribe" :- ::api/generic-204-no-content
  "Unsubscribe current user from a notification."
  [{:keys [id]} :- [:map {:closed true} [:id ms/PositiveInt]]]
  (unsubscribe-user! id api/*current-user-id*)
  api/generic-204-no-content)

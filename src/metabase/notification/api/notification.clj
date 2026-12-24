(ns metabase.notification.api.notification
  "/api/notification endpoints"
  (:require
   [clojure.data :refer [diff]]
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
   [metabase.notification.api.recipients :as recipients]
   [metabase.notification.core :as notification]
   [metabase.notification.db :as notification.db]
   [metabase.notification.models :as models.notification]
   [metabase.notification.schema :as notification.schema]
   [metabase.notification.stored :as notification.stored]
   [metabase.notification.write :as notification.write]
   [metabase.users.recipients :as users.recipients]
   [metabase.util :as u]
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
  "List notifications. See `GET /` for parameters. A user whom the current user may not see is no recipient here."
  [{:keys [creator_id creator_or_recipient_id recipient_id card_id dashboard_id payload_type include_inactive]}]
  (let [visible? (users.recipients/visible-user-ids (filterv some? [creator_or_recipient_id recipient_id]))]
    (->> (models.notification/readable-notifications
          {:creator-id               creator_id
           :creator-or-recipient-id  creator_or_recipient_id
           :recipient-id             recipient_id
           :card-id                  card_id
           :dashboard-id             dashboard_id
           :payload-type             payload_type
           :include-inactive?        include_inactive})
         (filter #(or (nil? creator_or_recipient_id)
                      (= creator_or_recipient_id (:creator_id %))
                      (visible? creator_or_recipient_id)))
         (filter (constantly (or (nil? recipient_id) (visible? recipient_id))))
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
    [:payload_type            {:optional true} [:maybe (into [:enum] notification.schema/notification-types)]]]]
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
  "Create the notification `notification-info` as the current user, email its recipients, and return it hydrated. When
  a check of the write fails, throws `(->error report)` for the failure report, or an HTTP error when that is nil."
  ([notification-info :- ::CreateNotificationParams]
   (create-notification! notification-info nil))
  ([notification-info :- ::CreateNotificationParams
    ->error           :- [:maybe fn?]]
   (check-request-shape ::CreateNotificationParams notification-info)
   (let [write        (notification.write/new-notification notification-info ->error)
         notification (models.notification/hydrate-notification
                       (first (models.notification/create-notifications! [write])))]
     (when (card-notification? notification)
       (send-you-were-added-card-notification-email! notification))
     notification)))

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
  "Update notification `id` to `body` as the current user, with the post-update side effects, and return the updated
  hydrated notification. `body` is a whole notification, not a patch: the update deletes the subscription and handler
  rows it doesn't find there, but keeps the recipients of a handler that has no `:recipients` there, and the recipients
  that the current user may not see. When a check of the write fails, throws `(->error report)` for the failure report,
  or an HTTP error when that is nil."
  ([id   :- ms/PositiveInt
    body :- ::NotificationApiUpdateInput]
   (update-notification! id body nil))
  ([id      :- ms/PositiveInt
    body    :- ::NotificationApiUpdateInput
    ->error :- [:maybe fn?]]
   (check-request-shape ::NotificationApiUpdateInput body)
   ;; before the checks of the write, whose errors would tell a user who may not edit it what the notification holds
   (let [existing-notification (api/write-check (fetch-notification id))
         new-notification      (-> body
                                   ;; set on create, from the request that made the notification, and not by an update
                                   (m/update-existing :payload dissoc :disable_links)
                                   (body-with-authoritative-ids existing-notification)
                                   (recipients/restore-omitted-recipients existing-notification))]
     (models.notification/update-notification!
      (notification.write/notification-update new-notification existing-notification (:handlers body) ->error))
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
  modal's owner picker), to an active user who can read what the notification sends; a
  non-superuser's reassignment is a 403. Echoing back the unchanged value is fine."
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
    (when (and (some #(and (= :channel/slack (:channel_type %)) (not (false? (:active %)))) (:handlers notification))
               (channel.form-input/slack-restricted-user?))
      (throw (ex-info (tru "You cannot send to Slack.") {:status-code 403})))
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
  (-> body
      (assoc :creator_id api/*current-user-id*)
      (assoc-in [:payload :disable_links]
                (embed.util/is-modular-embedding-or-modular-embedding-sdk-request? request))
      notification.write/unsaved-send
      notification.write/stored
      notification.stored/->map
      promote-to-t2-instance
      (notification/send-notification! :notification/sync? true)))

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

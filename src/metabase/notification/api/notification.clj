(ns metabase.notification.api.notification
  "/api/notification endpoints"
  (:require
   [clojure.data :refer [diff]]
   [medley.core :as m]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.channel.email.messages :as messages]
   [metabase.channel.models.channel :as models.channel]
   [metabase.channel.settings :as channel.settings]
   [metabase.embedding.util :as embed.util]
   [metabase.events.core :as events]
   [metabase.notification.core :as notification]
   [metabase.notification.db :as notification.db]
   [metabase.notification.delivery :as delivery]
   [metabase.notification.models :as models.notification]
   [metabase.notification.recipients :as notification.recipients]
   [metabase.notification.schema :as notification.schema]
   [metabase.notification.stored :as notification.stored]
   [metabase.notification.write :as notification.write]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [metabase.util.recognitum :as u.rec]
   [toucan2.core :as t2])
  (:import
   (metabase.notification.write NotificationWrite)))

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

(defn get-notification
  "Get a notification by id."
  [id]
  (-> (notification.db/notification id)
      api/check-404
      models.notification/hydrate-notification))

(defn- card-notification?
  [notification]
  (= :notification/card (:payload_type notification)))

(defn- named-recipient-visible
  "A predicate for the `keep?` argument of [[notification.recipients/visible-notifications]]. It is false for a
  notification that matched only because the user whom `recipient_id` or `creator_or_recipient_id` names is a recipient,
  when `visible?` hides that user."
  [{:keys [recipient_id creator_or_recipient_id]}]
  (fn [visible? {:keys [creator_id]}]
    ;; `visible?` answers only for the recipients of the notification. The named user is one of them, because the query
    ;; matched the notification through its recipients, or that user created it, and then `visible?` is not asked.
    (and (or (nil? recipient_id) (visible? recipient_id))
         (or (nil? creator_or_recipient_id)
             (= creator_or_recipient_id creator_id)
             (visible? creator_or_recipient_id)))))

(defn list-notifications
  "List notifications, with the recipients `viewer` may not see removed. See `GET /` for parameters."
  [viewer {:keys [creator_id creator_or_recipient_id recipient_id card_id payload_type include_inactive legacy-active legacy-user-id]
           :as   filters}]
  (->> (models.notification/readable-notifications
        {:creator-id               creator_id
         :creator-or-recipient-id  creator_or_recipient_id
         :recipient-id             recipient_id
         :card-id                  card_id
         :payload-type             payload_type
         :include-inactive?        include_inactive
         ;; legacy-active and legacy-user-id only used by alert api, will be removed soon
         :legacy-active            legacy-active
         :legacy-user-id           legacy-user-id})
       (notification.recipients/visible-notifications viewer (named-recipient-visible filters))))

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
  - `creator_id`: only notifications that this user created
  - `recipient_id`: only notifications that have this user as a recipient
  - `creator_or_recipient_id`: only notifications that this user created or receives
  - `card_id`: only notifications about this card

  A caller who is not an admin may not see every user among the recipients. When a parameter names a user whom the
  caller may not see, `recipient_id` returns nothing, and `creator_or_recipient_id` returns only the notifications that
  the named user created."
  [_route-params
   {:keys [creator_id creator_or_recipient_id recipient_id card_id include_inactive payload_type]} :-
   [:map {:closed true}
    [:creator_id              {:optional true} ms/PositiveInt]
    [:recipient_id            {:optional true} ms/PositiveInt]
    [:creator_or_recipient_id {:optional true} ms/PositiveInt]
    [:card_id                 {:optional true} ms/PositiveInt]
    [:include_inactive        {:optional true} ms/BooleanValue]
    [:payload_type            {:optional true} [:maybe (into [:enum] notification.schema/notification-types)]]]]
  (list-notifications (models.notification/current-viewer)
                      {:creator_id              creator_id
                       :recipient_id            recipient_id
                       :creator_or_recipient_id creator_or_recipient_id
                       :card_id                 card_id
                       :include_inactive        include_inactive
                       :payload_type            payload_type}))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/:id"
  "Get a notification by id."
  [{:keys [id]} :- [:map {:closed true} [:id ms/PositiveInt]]]
  (->> (get-notification id)
       api/read-check
       vector
       (notification.recipients/visible-notifications (models.notification/current-viewer))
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

(mu/defn create-draft
  "A draft of `actor`'s write of the new notification `notification`. Throws an HTTP error when a check of the stored
  notification fails."
  [notification :- ::CreateNotificationParams
   actor        :- ::models.notification/Viewer]
  (notification.write/write-draft actor notification nil (:handlers notification)))

(defn- check-write!
  "Throws a 500 unless `write` is a sealed [[NotificationWrite]] that has an existing notification iff `existing?`."
  [write existing?]
  (u.rec/check-instance! NotificationWrite write)
  (notification.write/check-existing! write existing?))

(mu/defn create-notification! :- ::models.notification/FullyHydratedNotification
  "Create the notification of `write`, a sealed [[NotificationWrite]] with no existing notification. Email its added
  recipients, and return the notification hydrated. Throws a 500 for any other `write`."
  [write :- (ms/InstanceOfClass NotificationWrite)]
  (check-write! write false)
  (let [notification (models.notification/hydrate-notification
                      (first (models.notification/create-notifications! [write])))]
    (when (card-notification? notification)
      (send-you-were-added-card-notification-email! notification))
    notification))

(api.macros/defendpoint :post "/" :- ::models.notification/FullyHydratedNotification
  "Create a new notification, return the created notification."
  [_route _query body :- ::CreateNotificationParams request]
  (let [actor (models.notification/current-viewer)]
    (first (notification.recipients/visible-notifications
            actor
            [(-> body
                 (update :payload_type keyword)
                 (assoc :creator_id api/*current-user-id*)
                 (assoc-in [:payload :disable_links] (embed.util/is-modular-embedding-or-modular-embedding-sdk-request? request))
                 (create-draft actor)
                 notification.write/seal!
                 create-notification!)]))))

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
  "Set the URL notification's `:id` and `:payload_id` on `body`, and its payload's `:id` when the body carries a
  payload."
  [body {:keys [id payload_id]}]
  ;; the update matches the payload by its id: without the id it would delete the stored payload row and insert another
  (cond-> (assoc body :id id :payload_id payload_id)
    (and (:payload body) payload_id) (assoc-in [:payload :id] payload_id)))

(defn- with-recipients-added
  "`handler` with each recipient of `hidden` whose user it does not name appended to its recipients."
  [handler hidden]
  (let [present (into #{} (keep :user_id) (:recipients handler))
        missing (remove (comp present :user_id) hidden)]
    (cond-> handler
      (seq missing) (assoc :recipients (into (vec (:recipients handler)) missing)))))

(defn- with-omitted-recipients
  "`body` with the recipients of `existing-notification` in each handler of `body` that has the id of an existing
  handler and no `:recipients`."
  [body existing-notification]
  (let [recipients-by-handler (into {} (map (juxt :id :recipients)) (:handlers existing-notification))]
    (assoc body :handlers
           (for [{:keys [id] :as handler} (:handlers body)]
             (cond-> handler
               (and (contains? recipients-by-handler id) (not (contains? handler :recipients)))
               (assoc :recipients (recipients-by-handler id)))))))

(defn- with-hidden-recipients
  "`body` with the user recipients of `existing-notification` that a read hides from `viewer`
  ([[notification.recipients/hidden-user-ids]]) added back, as [[delivery/restore-hidden-recipients]] says. The update
  deletes the recipients `body` lacks."
  [body viewer existing-notification]
  (let [hidden (first (notification.recipients/hidden-user-ids
                       viewer [(notification.write/destinations existing-notification)]))]
    (update body :handlers delivery/restore-hidden-recipients
            (:handlers existing-notification)
            #(filter (comp hidden :user_id) (:recipients %))
            with-recipients-added)))

(mu/defn update-draft
  "A draft of `actor`'s update of `existing-notification`, as [[get-notification]] gives it, to `body`. `body` is a
  whole notification, not a patch: the update deletes the subscription and handler rows it doesn't find there, but
  keeps the recipients of a handler that has no `:recipients` there, and the user recipients `actor` may not see.
  A `body` that names a user whom `actor` may not see fails the draft's checks, also when that user is a recipient
  already. Throws an HTTP error when a check of the stored notification fails."
  [body                  :- ::NotificationApiUpdateInput
   existing-notification :- ::models.notification/FullyHydratedNotification
   actor                 :- ::models.notification/Viewer]
  (notification.write/write-draft actor
                                  (-> body
                                      (with-omitted-recipients existing-notification)
                                      (with-hidden-recipients actor existing-notification)
                                      (body-with-authoritative-ids existing-notification))
                                  existing-notification
                                  (:handlers body)))

(mu/defn update-notification! :- ::models.notification/FullyHydratedNotification
  "Write `write`, a sealed [[NotificationWrite]] of an existing notification, with post-update side effects, and
  return the updated hydrated notification. Throws a 500 for any other `write`."
  [write :- (ms/InstanceOfClass NotificationWrite)]
  (check-write! write true)
  (let [existing-notification (notification.write/existing write)]
    (models.notification/update-notification! write)
    (u/prog1 (get-notification (:id existing-notification))
      (publish-notification-updates! [[<> existing-notification]]))))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :put "/:id"
  "Update a notification, can also update its subscriptions, handlers.
  Return the updated notification.

  `creator_id` (owner) can be reassigned here only by superusers (e.g. the admin 'Edit alert'
  modal's owner picker), to an active user who can read the alert's card; a non-superuser's
  reassignment is a 403. Echoing back the unchanged value is fine."
  [{:keys [id]} :- [:map {:closed true} [:id ms/PositiveInt]]
   _query
   body :- ::NotificationApiUpdateInput]
  (let [actor    (models.notification/current-viewer)
        existing (get-notification id)]
    (first (notification.recipients/visible-notifications
            actor
            [(update-notification!
              (try
                (notification.write/seal! (update-draft body existing actor))
                (catch clojure.lang.ExceptionInfo e
                  (delivery/refuse-update! e existing (notification.write/actor-may-edit? actor existing)))))]))))

(api.macros/defendpoint :post "/:id/send" :- ::SendNotificationResponse
  "Send a notification by id."
  [{:keys [id]} :- [:map {:closed true} [:id ms/PositiveInt]]
   _query
   {:keys [handler_ids]} :- [:map {:closed true} [:handler_ids {:optional true} [:sequential ms/PositiveInt]]]]
  (let [notification (cond-> (get-notification id)
                       (seq handler_ids)
                       (update :handlers (fn [handlers] (filter (comp (set handler_ids) :id) handlers))))]
    ;; sending runs the notification's payload as its creator, so gate on write access rather than read access
    (api/write-check notification)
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

(defn send-unsaved-notification!
  "Send the notification of `write`, a sealed [[NotificationWrite]] with no existing notification, without storing
  it, and return the send's status. Throws a 500 for any other `write`."
  [write]
  (check-write! write false)
  (notification/send-notification!
   (promote-to-t2-instance (notification.stored/stored-notification->map (notification.write/stored write)))
   :notification/sync? true))

(api.macros/defendpoint :post "/send" :- ::SendNotificationResponse
  "Send an unsaved notification."
  [_route _query body :- ::CreateNotificationParams request]
  (->> (-> body
           (assoc :creator_id api/*current-user-id*)
           (assoc-in [:payload :disable_links] (embed.util/is-modular-embedding-or-modular-embedding-sdk-request? request)))
       (notification.write/send-draft (models.notification/current-viewer))
       notification.write/seal!
       send-unsaved-notification!))

(defn unsubscribe-user!
  "Unsubscribe a user from a notification."
  [notification-id user-id]
  (let [notification (get-notification notification-id)]
    (api/check-403 (models.notification/current-user-is-recipient? notification))
    (models.notification/unsubscribe-user! notification-id user-id)
    (u/prog1 (get-notification notification-id)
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

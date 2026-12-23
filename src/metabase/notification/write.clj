(ns metabase.notification.write
  "A user's write of a notification. [[NotificationWrite]] holds the actor, the stored notification, and the existing
  notification (nil on create). Its checks are the actor's rights; rules on what the write adds that later events can
  make false (Slack is configured, a handler has a recipient, the card has a goal line); and rules on what no user's
  write may do (change the payload type, name another handler's template, an internal template or an internal id).
  [[CreatorChange]] is a change of a notification's creator, which only an admin may make, and [[CreatorChanges]] a list
  of them. [[NotificationStatusChanges]] is a change of whether notifications are active, and nothing else.
  [[RecipientRestore]] adds back an email address that unsubscribed. [[SystemNotification]] is a notification that
  Metabase seeds."
  (:require
   [metabase.models.interface :as mi]
   [metabase.notification.db :as notification.db]
   [metabase.notification.delivery :as delivery]
   [metabase.notification.stored :as stored]
   [metabase.request.core :as request]
   [metabase.util :as u]
   [metabase.util.cron :as u.cron]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli.schema :as ms]
   [metabase.util.recognitum :as u.rec]
   [metabase.util.recognitum.malli :as mrec]
   [recognitum.core :as rek]
   [toucan2.core :as t2])
  (:import
   (metabase.notification.stored StoredNotification)))

(set! *warn-on-reflection* true)

;;; ------------------------------------------- What a write adds -------------------------------------------

(defn- recipient-key
  [recipient]
  (-> (select-keys recipient [:type :user_id :permissions_group_id :details])
      (update :type keyword)))

(defn destinations
  "The destinations, as [[delivery]] reads them, of the handlers of `notification`."
  [notification]
  (for [{:keys [id channel_type channel_id channel recipients]} (:handlers notification)
        :let [kind    (keyword (name (keyword channel_type)))
              by-type (group-by (comp keyword :type) recipients)
              value   (comp :value :details)
              ;; a send prefers the id of a Slack channel to its name
              slack   (comp (some-fn (comp u/not-blank :channel_id) (comp u/not-blank :value)) :details)
              ;; a blank Slack channel is no recipient
              blank?  #(and (= :slack kind) (= :notification-recipient/raw-value (keyword (:type %))) (nil? (slack %)))
              recipients (remove blank? recipients)]]
    {:id           id
     :channel_type kind
     :channel-id   channel_id
     :channel-ref  (or channel_id channel)
     :users        (keep :user_id (by-type :notification-recipient/user))
     :emails       (when (= :email kind) (keep value (by-type :notification-recipient/raw-value)))
     :slack        (when (= :slack kind) (keep slack recipients))
     :targets      (set (map recipient-key recipients))}))

(defn- group-ids
  "The ids of the permissions groups that `notification`'s handlers name as recipients."
  [notification]
  (for [{:keys [recipients]} (:handlers notification)
        recipient            recipients
        :when                (= :notification-recipient/group (keyword (:type recipient)))]
    (:permissions_group_id recipient)))

(defn- cron-schedules
  [notification]
  (keep :cron_schedule (:subscriptions notification)))

(defn- touches-template?
  [{:keys [template template_id]}]
  (or (map? template) (some? template_id)))

(defn- internal-template?
  [{:keys [template]}]
  (= :email/handlebars-resource (some-> template :details :type keyword)))

(defn- card-id
  [notification]
  (get-in notification [:payload :card_id]))

(defn- goal-line-problem
  "Why `card`'s chart has no goal line a goal alert can compare against, or nil when it has one."
  [card]
  (let [viz (:visualization_settings card)]
    (case (keyword (:display card))
      (:area :bar :line) (cond
                           (nil? (:graph.goal_value viz))    (if (:graph.show_goal viz) :goal-without-value :no-goal-line)
                           (< 1 (count (:graph.metrics viz))) :multi-series)
      :progress          nil
      :no-goal-display)))

(defn- one-user-card-readers
  "Whether the user `user-id` can read each card that `ks` names: a vector of `[k readable?]`, one for each
  `[user-id card-id card]` of `ks`. Every key names `user-id`. `cards` maps a card id to its card."
  [cards user-id ks]
  (request/with-current-user user-id
    (let [readable (into #{} (map :id) (mi/readable (keep (comp cards second) ks)))]
      (mapv (fn [[_ card-id :as k]] [k (contains? readable card-id)]) ks))))

(defn- card-readers
  "A source: for each `[user-id card-id card]`, whether that user can read the card with `card-id`. The card is read
  unless `card` is the card with that id."
  [ks]
  (let [held  (into {} (keep (fn [[_ _ card]] (when card [(:id card) card]))) ks)
        ids   (into [] (comp (map second) (distinct) (remove held)) ks)
        cards (cond-> held
                (seq ids) (merge (notification.db/cards-by-id ids)))]
    (into {}
          (mapcat (fn [[user-id user-ks]] (one-user-card-readers cards user-id user-ks)))
          (group-by first ks))))

;;; ---------------------------------------------- Creator change ----------------------------------------------

(rek/defchecks creator-change
  "Checks of a change of a notification's creator to `creator`, which is nil when the creator stays."
  [actor creator card-id card]
  rek/checks
  ^::u.rec/permission
  (creator-change-allowed []
                          "only an admin changes a notification's creator"
                          (or (nil? creator) (true? (:is_superuser actor))))

  (creator-active [creator-change-allowed]
    "the new creator is an active user"
    (or (nil? creator)
        (true? (:is_active (rek/fetch notification.db/users-by-id creator)))))

  (creator-can-read-card [creator-active]
    "the new creator can read the alert's card"
    (or (nil? creator)
        (nil? card-id)
        (true? (:is_superuser (rek/fetch notification.db/users-by-id creator)))
        (true? (rek/fetch card-readers [creator card-id card])))))

(mrec/defproven CreatorChange [actor id :- ms/PositiveInt creator_id :- ms/PositiveInt card_id card]
  delivery/acting
  (actor [] actor)

  creator-change
  (actor [] actor)
  (creator [] creator_id)
  (card-id [] card_id)
  (card [] card))

(defn creator-change-draft
  "A draft of `actor`'s change of the creator of `notification`, a card notification hydrated with its payload, to
  `creator-id`."
  [actor notification creator-id]
  (assoc (rek/draft CreatorChange)
         ::actor      actor
         ::id         (:id notification)
         ::creator_id creator-id
         ::card_id    (some-> notification :payload :card_id)
         ::card       (some-> notification :payload :card)))

(rek/defproven CreatorChanges [changes]
  rek/checks
  (changes [] (every? #(instance? CreatorChange %) changes)))

;;; ---------------------------------------------- Notification write ----------------------------------------------

(defn- payload-readable?
  "Whether the current user can read the payload of `notification`; `card` is its card, nil when it has none or the
  card is not on file."
  [notification card]
  (case (keyword (:payload_type notification))
    :notification/card         (boolean (some-> card (t2/hydrate :can_read) mi/can-read?))
    :notification/system-event (mi/superuser?)
    :notification/testing      true))

(defn- may-edit?
  "Whether `actor` may edit `existing`, a stored notification whose card is `card` (nil when it has none): an admin,
  or its creator with subscription permission who can read its payload."
  [actor existing card]
  (or (true? (:is_superuser actor))
      (and (= (:id actor) (:creator_id existing))
           (delivery/may-subscribe?)
           (payload-readable? existing card))))

(defn actor-may-edit?
  "Whether `actor` may edit `existing`, a stored notification. An edit also needs the new payload readable."
  [actor existing]
  (let [id (when-not (:is_superuser actor) (card-id existing))]
    (may-edit? actor existing (when id (get (notification.db/cards-by-id [id]) id)))))

(defn- new-creator
  "The creator `notification` names when it differs from `existing`'s, or nil."
  [notification existing]
  (let [creator (:creator_id notification)]
    (when (and existing creator (not= creator (:creator_id existing)))
      creator)))

(rek/defproven NotificationWrite [actor stored existing named-users]
  delivery/acting
  (actor [] actor)

  creator-change
  (actor [] actor)
  (creator [] (new-creator (stored/stored-notification->map stored) existing))
  (card-id [] (card-id (stored/stored-notification->map stored)))
  (card [] nil)

  delivery/delivery
  (actor [] actor)
  (destinations [] (destinations (stored/stored-notification->map stored)))
  (existing-destinations [] (some-> existing destinations))
  (named-users [] named-users)

  delivery/emails
  (added-emails [] (delivery/added-emails (destinations (stored/stored-notification->map stored)) (some-> existing destinations)))

  u.cron/schedule
  (crons [] (vec (delivery/added cron-schedules (stored/stored-notification->map stored) existing)))

  rek/checks
  (actor [] (and (map? actor) (pos-int? (:id actor))))
  (stored [] (instance? StoredNotification stored))
  (existing [] (or (nil? existing) (map? existing)))
  (named-users [] (every? pos-int? named-users))

  ^::u.rec/not-found
  (card-on-file []
                "the alert's card exists"
                (let [id (card-id (stored/stored-notification->map stored))]
                  (or (nil? id)
                      (some? (rek/fetch notification.db/cards-by-id id)))))

  ^::u.rec/permission
  (may-write [card-on-file]
             "the actor may create or edit this notification"
             (let [new       (stored/stored-notification->map stored)
                   cards     (rek/fetch-each notification.db/cards-by-id (vec (distinct (keep card-id [new existing]))))
                   readable? (fn [n] (payload-readable? n (get cards (card-id n))))]
               (or (true? (:is_superuser actor))
                   (if existing
                     (and (may-edit? actor existing (get cards (card-id existing)))
                          (readable? new))
                     (and (readable? new)
                          (delivery/may-subscribe?))))))

  (template-matches-channel-type []
    "each template that the write gives a handler, by id or inline, is for the handler's channel type"
    (let [handlers      (:handlers (stored/stored-notification->map stored))
          templates     (rek/fetch-each notification.db/channel-templates-by-id (vec (distinct (keep :template_id handlers))))
          template-type (fn [{:keys [template template_id]}]
                          (keyword (:channel_type (or template (get templates template_id)))))
          ;; a stored handler may name a template of another type; a write that keeps both types adds no mismatch
          kept?         (into #{}
                              (comp (filter template-type)
                                    (map (juxt :id (comp keyword :channel_type) template-type)))
                              (:handlers existing))]
      (u.rec/every-or-failing :handlers
                              (fn [{:keys [id channel_type] :as handler}]
                                (or (not (touches-template? handler))
                                    (= channel_type (template-type handler))
                                    (kept? [id channel_type (template-type handler)])))
                              handlers)))

  (payload-type-unchanged []
    "an edit keeps the notification's payload type"
    (or (nil? existing)
        (= (keyword (:payload_type existing))
           (:payload_type (stored/stored-notification->map stored)))))

  (own-templates-only []
    "a handler names no channel template by id but the one it already has"
    (let [own (into {} (map (juxt :id :template_id)) (:handlers existing))]
      (every? (fn [{:keys [id template_id]}] (or (nil? template_id) (= template_id (get own id))))
              (:handlers (stored/stored-notification->map stored)))))

  (no-internal-templates []
    "a handler's inline template is not one of Metabase's internal templates"
    (not-any? internal-template? (:handlers (stored/stored-notification->map stored))))

  (no-internal-id []
    "the write names no internal id, which only the notifications Metabase seeds carry"
    (nil? (:internal_id (stored/stored-notification->map stored))))

  ^::u.rec/permission
  (groups-admin-only []
                     "only an admin adds a permissions group as a recipient"
                     (or (true? (:is_superuser actor))
                         (empty? (delivery/added group-ids (stored/stored-notification->map stored) existing))))

  ^::u.rec/permission
  (templates-writable []
                      "the actor may write channel templates, when the new or the existing notification has one"
                      (or (not (or (some touches-template? (:handlers (stored/stored-notification->map stored)))
                                   (some touches-template? (:handlers existing))))
                          (delivery/new-row-writable? :model/ChannelTemplate)))

  (goal-line [card-on-file]
    "a goal condition or a card that the write sets makes a goal alert of a card whose chart has one goal line"
    (let [new       (stored/stored-notification->map stored)
          condition (some-> new :payload :send_condition keyword)
          old       (some-> existing :payload :send_condition keyword)]
      (or (not (#{:goal_above :goal_below} condition))
          (and (= condition old) (= (card-id new) (card-id existing)))
          (let [card (rek/fetch notification.db/cards-by-id (card-id new))]
            (if-let [problem (goal-line-problem card)]
              {:problem problem :card-id (:id card) :display (:display card)}
              true))))))

(def messages
  "Translated messages for the checks of the types of this namespace and of [[stored/StoredNotification]], by check id:
  each a fn of the check's failure data."
  (merge stored/messages
         delivery/messages
         u.cron/schedule-messages
         {::creator-change-allowed   (fn [_] (tru "Only admins can change a notification''s creator."))
          ::creator-active           (fn [_] (tru "The new creator must be an active user."))
          ::creator-can-read-card    (fn [_] (tru "The new creator must be able to view the alert''s question."))
          ::payload-type-unchanged   (fn [_] (tru "You can''t change the type of a notification."))
          ::own-templates-only       (fn [_] (tru "A destination can only name its own template. To use a copy of another one, send its content as the template."))
          ::no-internal-templates    (fn [_] (tru "A destination can''t use one of Metabase''s internal templates."))
          ::no-internal-id           (fn [_] (tru "A notification can''t set an internal id."))
          ::template-matches-channel-type (fn [_] (tru "The template doesn''t exist, or it is for a different channel than the destination."))
          ::goal-line                (fn [{:keys [problem]}]
                                       (case problem
                                         :goal-without-value (tru "The goal line on this chart has no saved value. Edit the goal value and save the question.")
                                         :multi-series       (tru "A goal alert needs a chart with a single series.")
                                         (tru "A goal alert needs a goal line on the question''s chart.")))}))

(defn seal!
  "The value of `draft`, a draft of [[NotificationWrite]]. When a check fails, throws `(->error report)` for the failure
  report, by default an HTTP error, and records a refusal for the actor's rights in the audit log."
  ([draft]
   (seal! draft #(u.rec/report->ex-info draft % messages)))
  ([draft ->error]
   (delivery/seal-write! draft :model/Notification (::existing draft) ->error)))

(defn creator-changes
  "The sealed [[CreatorChanges]] of `actor`'s change of the creator of each of `notifications` to `creator-id`, as
  [[creator-change-draft]] makes each. The changes are checked together; throws the HTTP error of the first, in order,
  that fails a check."
  [actor notifications creator-id]
  (u.rec/seal! (assoc (rek/draft CreatorChanges)
                      ::changes (u.rec/seal-all! (mapv #(creator-change-draft actor % creator-id) notifications) messages))
               messages))

(defn write-draft
  "A draft of `actor`'s write of `notification`, a notification map in the API's shape, over `existing`, the hydrated
  existing notification (nil on create). `request-handlers` are the handlers the request gives, whose user recipients
  must be users that `actor` may see. The stored notification in the draft is sealed: throws an HTTP error when it fails
  a check."
  [actor notification existing request-handlers]
  (assoc (rek/draft NotificationWrite)
         ::actor        actor
         ::stored       (u.rec/seal! (stored/stored-notification-draft notification existing) messages)
         ::existing     existing
         ::named-users  (into #{} (comp (mapcat :recipients) (keep :user_id)) request-handlers)))

(defn send-draft
  "A draft of `actor`'s write of the new notification `notification`, as [[write-draft]] makes it, for a send that
  stores nothing. A handler that names a channel template by id has a copy of that template as its inline one, since a
  write may not name another handler's template. The deactivated recipients that `actor` may see are left out, as a
  scheduled send leaves them out."
  [actor notification]
  (let [templates (notification.db/channel-templates-by-id
                   (into [] (comp (remove :template) (keep :template_id)) (:handlers notification)))
        inactive  (delivery/inactive-user-ids actor (destinations notification))]
    (write-draft actor
                 (update notification :handlers
                         (partial mapv (fn [{:keys [template template_id] :as handler}]
                                         (-> handler
                                             (assoc :template (or template (get templates template_id)))
                                             (update :recipients (partial remove (comp inactive :user_id)))))))
                 nil
                 (:handlers notification))))

(defn report->ex-info
  "The HTTP error for `report`, the failure report of a [[NotificationWrite]] draft."
  [report]
  (u.rec/report->ex-info NotificationWrite report messages))

(defn stored
  "The stored notification `write` writes."
  [write]
  (::stored write))

(defn existing
  "The existing notification `write` replaces, or nil when `write` creates one."
  [write]
  (::existing write))

(defn check-existing!
  "Throws a 500 unless `write`, a [[NotificationWrite]], has an existing notification iff `existing?`."
  [write existing?]
  (u.rec/check-existing! (existing write) existing? "notification"))

;;; ---------------------------------------------- Recipient restore ----------------------------------------------

(mrec/defproven RecipientRestore [email :- :string handler-id :- ms/PositiveInt]
  delivery/emails
  (added-emails [] [email]))

(defn recipient-restore
  "The sealed [[RecipientRestore]] of the raw email address `email` as a recipient of the NotificationHandler with
  `handler-id`, which a person who unsubscribed by email adds back. Throws an HTTP error when a check fails."
  [email handler-id]
  (u.rec/seal! (assoc (rek/draft RecipientRestore) ::email email ::handler-id handler-id) messages))

;;; ---------------------------------------------- System notification ----------------------------------------------

(rek/defproven SystemNotification [stored]
  rek/checks
  (stored [] (instance? StoredNotification stored))

  (system-event [stored]
    "a system notification's payload is a system event"
    (= :notification/system-event (:payload_type (stored/stored-notification->map stored))))

  (no-creator [stored]
    "a system notification has no creator"
    (nil? (:creator_id (stored/stored-notification->map stored))))

  (internal-templates [stored]
    "every handler of a system notification sends one of Metabase's internal templates, which no user's write may name, and the template is for the handler's channel type"
    (let [handlers (:handlers (stored/stored-notification->map stored))]
      (and (seq handlers)
           (every? internal-template? handlers)
           (every? #(= (:channel_type %) (keyword (:channel_type (:template %)))) handlers)))))

(defn system-notification
  "The sealed [[SystemNotification]] of `notification`, a notification map in the API's shape that Metabase defines
  and seeds. Throws an HTTP error when a check fails."
  [notification]
  (u.rec/seal! (assoc (rek/draft SystemNotification) ::stored (stored/seal-stored-notification notification))
               messages))

;;; ---------------------------------------------- Status changes ----------------------------------------------

(mrec/defproven NotificationStatusChanges [updates :- [:sequential [:map {:closed true}
                                                                    [:id     ms/PositiveInt]
                                                                    [:active :boolean]]]])

(defn status-changes
  "The sealed [[NotificationStatusChanges]] of `updates`, each the `:id` of a Notification with its new `:active` and
  nothing else. Throws when an update holds another column."
  [updates]
  (u.rec/seal! (assoc (rek/draft NotificationStatusChanges) ::updates (vec updates))
               (u.rec/shape-messages [NotificationStatusChanges])))

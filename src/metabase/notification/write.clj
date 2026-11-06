(ns metabase.notification.write
  "A user's write of a notification. [[NotificationWrite]] holds the actor, the stored notification, and the existing
  notification (nil on create). Its checks are the actor's rights, and rules on what the write adds that later events
  can make false (a Slack channel exists, a handler has a recipient, the card has a goal line). [[CreatorChange]] is
  a change of a notification's creator, which only an admin may make."
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [metabase.api.common :as api]
   [metabase.channel.settings :as channel.settings]
   [metabase.models.interface :as mi]
   [metabase.notification.db :as notification.db]
   [metabase.notification.models :as models]
   [metabase.permissions.core :as perms]
   [metabase.request.core :as request]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.recognitum :as u.rec]
   [recognitum.core :as rec])
  (:import
   (metabase.notification.models NotificationRow StoredNotification)))

(set! *warn-on-reflection* true)

;;; ------------------------------------------------- Actor -------------------------------------------------

(defn current-actor
  "The current user as the `actor` of a write."
  []
  {:id           api/*current-user-id*
   :is_superuser (boolean api/*is-superuser?*)})

;;; ------------------------------------------- What a write adds -------------------------------------------

(defn- recipient-key
  [recipient]
  (-> (select-keys recipient [:type :user_id :permissions_group_id :details])
      (update :type keyword)))

(defn- handlers-of
  [notification channel-type]
  (filter #(= channel-type (keyword (:channel_type %))) (:handlers notification)))

(defn- user-recipient-ids
  [notification]
  (into #{}
        (comp (mapcat :recipients)
              (filter #(= :notification-recipient/user (keyword (:type %))))
              (keep :user_id))
        (:handlers notification)))

(defn- slack-targets
  [notification]
  (into #{} (comp (mapcat :recipients) (keep (comp :value :details))) (handlers-of notification :channel/slack)))

(defn- channel-references
  "The channels `notification`'s handlers name: an id, or an inline channel."
  [notification]
  (into #{} (keep #(or (:channel_id %) (:channel %))) (:handlers notification)))

(defn- changed-handlers
  "The handlers of `notification` that `existing` does not hold with the same recipients."
  [notification existing]
  (let [existing-recipients (into {}
                                  (map (juxt :id #(set (map recipient-key (:recipients %)))))
                                  (:handlers existing))]
    (remove #(= (get existing-recipients (:id %) ::none)
                (set (map recipient-key (:recipients %))))
            (:handlers notification))))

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

(defn- card-readers
  "A source: for each `[user-id card-id]`, whether that user can read that card."
  [user+card-ids]
  (let [cards (notification.db/cards-by-id (vec (distinct (map second user+card-ids))))]
    (into {}
          (mapcat (fn [[user-id ks]]
                    (request/with-current-user user-id
                      (mapv (fn [[_ id :as k]] [k (boolean (some-> (get cards id) mi/can-read?))]) ks))))
          (group-by first user+card-ids))))

;;; ---------------------------------------------- Creator change ----------------------------------------------

(rec/defchecks creator-change
               [actor creator card-id]
  rec/checks
  ^::u.rec/permission
  (creator-change-allowed []
                          "only an admin changes a notification's creator"
                          (or (nil? creator) (true? (:is_superuser actor))))

  (creator-active [creator-change-allowed]
    "the new creator is an active user"
    (or (nil? creator)
        (true? (:is_active (rec/fetch notification.db/users-by-id creator)))))

  (creator-can-read-card [creator-active]
    "the new creator can read the alert's card"
    (or (nil? creator)
        (nil? card-id)
        (true? (:is_superuser (rec/fetch notification.db/users-by-id creator)))
        (true? (rec/fetch card-readers [creator card-id])))))

(rec/defproven CreatorChange
               [actor notification card_id]
  creator-change
  (actor [] actor)
  (creator [] (::models/creator_id notification))
  (card-id [] card_id)

  rec/checks
  (notification [] (and (instance? NotificationRow notification) (rec/sealed? notification))))

(defn creator-change-draft
  "A draft of the current user's change of the creator of `notification`, a card notification hydrated with its
  payload, to `creator-id`."
  [notification creator-id]
  (assoc (rec/draft CreatorChange)
         ::actor        (current-actor)
         ::notification (models/row-value :model/Notification (assoc notification :creator_id creator-id))
         ::card_id      (some-> notification :payload :card_id)))

(defn creator-change-row
  "The Notification row value that the [[CreatorChange]] `change` writes."
  [change]
  (::notification change))

;;; ---------------------------------------------- Notification write ----------------------------------------------

(defn- may-edit?
  "Whether `actor` may edit `existing`, a stored notification whose card is `card` (nil when it has none): an admin,
  or its creator with subscription permission who can read its payload."
  [actor existing card]
  (or (true? (:is_superuser actor))
      (and (= (:id actor) (:creator_id existing))
           (models/may-subscribe?)
           (models/payload-readable? existing card))))

(defn current-user-may-edit?
  "Whether the current user may edit `existing`, a stored notification. An edit also needs the new payload readable."
  [existing]
  (let [id (card-id existing)]
    (may-edit? (current-actor) existing (when id (get (notification.db/cards-by-id [id]) id)))))

(defn- new-creator
  "The creator `notification` names when it differs from `existing`'s, or nil."
  [notification existing]
  (let [creator (:creator_id notification)]
    (when (and existing creator (not= creator (:creator_id existing)))
      creator)))

(defn- added
  "The values `f` gives for `notification` and not for `existing` (nil on create)."
  [f notification existing]
  (set/difference (set (f notification)) (set (some-> existing f))))

(defn- every-or-failing
  "True when `ok?` holds for every element of `xs`, else `{k failing-elements}`."
  [k ok? xs]
  (let [failing (vec (remove ok? xs))]
    (or (empty? failing) {k failing})))

(rec/defchecks delivery
               [actor added-users added-slack added-channels channel-ids]
  rec/checks
  ^::u.rec/permission
  (channels-writable []
                     "the actor may write channels, when the write names a channel that the existing notification does not"
                     (or (empty? added-channels) (mi/can-write? :model/Channel)))

  ^::u.rec/not-found
  (channels-on-file [channels-writable]
                    "each channel a handler names by id exists"
                    (let [channels (rec/fetch-each notification.db/channel-types (vec channel-ids))]
                      (every? #(some? (get channels %)) channel-ids)))

  ^::u.rec/permission
  (slack-allowed []
                 "a sandboxed, impersonated or tenant user adds no Slack target"
                 (or (empty? added-slack)
                     (true? (:is_superuser actor))
                     (and (nil? (:tenant_id (rec/fetch notification.db/users-by-id (:id actor))))
                          (not (perms/sandboxed-or-impersonated-user?)))))

  ^::u.rec/permission
  (recipients-visible []
                      "each user the write adds as a recipient is one the actor may see"
                      (let [added (vec added-users)
                            users (rec/fetch-each notification.db/users-by-id (vec (distinct (conj added (:id actor)))))
                            actor (cond-> actor
                                    (and (seq added) (not (:is_superuser actor)))
                                    (assoc :tenant_id                  (:tenant_id (get users (:id actor)))
                                           :sandboxed-or-impersonated? (perms/sandboxed-or-impersonated-user?)))]
                        (every-or-failing :hidden #(models/visible-recipient? actor (or (get users %) {:id %})) added)))

  (recipients-active [recipients-visible]
    "each user the write adds as a recipient is an active user"
    (let [added (vec added-users)
          users (rec/fetch-each notification.db/users-by-id added)]
      (every-or-failing :inactive #(true? (:is_active (get users %))) added)))

  (slack-configured []
    "Slack is configured, when the write adds a Slack target"
    (or (empty? added-slack)
        (boolean (channel.settings/slack-configured?))))

  (slack-channels-known [slack-configured]
    "each Slack target the write adds is a channel or user Metabase knows"
    (every-or-failing :unknown #(some? (channel.settings/find-cached-slack-channel-or-username %)) added-slack)))

(rec/defproven NotificationWrite
               [actor notification existing]
  creator-change
  (actor [] actor)
  (creator [] (new-creator (models/stored-notification->map notification) existing))
  (card-id [] (card-id (models/stored-notification->map notification)))

  delivery
  (actor [] actor)
  (added-users [] (added user-recipient-ids (models/stored-notification->map notification) existing))
  (added-slack [] (added slack-targets (models/stored-notification->map notification) existing))
  (added-channels [] (added channel-references (models/stored-notification->map notification) existing))
  (channel-ids [] (vec (keep :channel_id (:handlers (models/stored-notification->map notification)))))

  rec/checks
  (actor [] (and (map? actor) (pos-int? (:id actor))))
  (notification [] (and (instance? StoredNotification notification) (rec/sealed? notification)))
  (existing [] (or (nil? existing) (map? existing)))

  ^::u.rec/not-found
  (card-on-file []
                "the alert's card exists"
                (let [id (card-id (models/stored-notification->map notification))]
                  (or (nil? id)
                      (some? (rec/fetch notification.db/cards-by-id id)))))

  ^::u.rec/permission
  (may-write [card-on-file]
             "the actor may create or edit this notification"
             (let [new       (models/stored-notification->map notification)
                   cards     (rec/fetch-each notification.db/cards-by-id (vec (distinct (keep card-id [new existing]))))
                   readable? (fn [n] (models/payload-readable? n (get cards (card-id n))))]
               (or (true? (:is_superuser actor))
                   (if existing
                     (and (may-edit? actor existing (get cards (card-id existing)))
                          (readable? new))
                     (and (readable? new)
                          (models/may-subscribe?))))))

  (payload-type-unchanged []
    "an edit keeps the notification's payload type"
    (or (nil? existing)
        (= (keyword (:payload_type existing))
           (::models/payload_type (::models/notification notification)))))

  (no-internal-templates []
    "a handler's inline template is not one of Metabase's internal templates"
    (not-any? internal-template? (:handlers (models/stored-notification->map notification))))

  ^::u.rec/permission
  (templates-writable []
                      "the actor may write channel templates, when the new or the existing notification has one"
                      (or (not (or (some touches-template? (:handlers (models/stored-notification->map notification)))
                                   (some touches-template? (:handlers existing))))
                          (mi/can-write? :model/ChannelTemplate)))

  (handlers-have-recipients []
    "each email or Slack handler the write adds or changes has a recipient"
    (every? #(or (not (#{:channel/email :channel/slack} (keyword (:channel_type %))))
                 (seq (:recipients %)))
            (changed-handlers (models/stored-notification->map notification) existing)))

  (goal-line [card-on-file]
    "a goal condition the write sets is on a card whose chart has one goal line"
    (let [new       (models/stored-notification->map notification)
          condition (some-> new :payload :send_condition keyword)
          old       (some-> existing :payload :send_condition keyword)]
      (or (not (#{:goal_above :goal_below} condition))
          (= condition old)
          (let [card (rec/fetch notification.db/cards-by-id (card-id new))]
            (if-let [problem (goal-line-problem card)]
              {:problem problem :card-id (:id card) :display (:display card)}
              true))))))

(def messages
  "Translated messages for the checks of [[NotificationWrite]], [[CreatorChange]] and the stored notification types, by
  check id: each a fn of the check's failure data."
  (merge models/messages
         {::creator-change-allowed   (fn [_] (tru "Only admins can change a notification''s creator."))
          ::creator-active           (fn [_] (tru "The new creator must be an active user."))
          ::creator-can-read-card    (fn [_] (tru "The new creator must be able to view the alert''s question."))
          ::payload-type-unchanged   (fn [_] (tru "You can''t change the type of a notification."))
          ::no-internal-templates    (fn [_] (tru "A destination can''t use one of Metabase''s internal templates."))
          ::channels-on-file         (fn [_] (tru "Channel not found."))
          ::slack-allowed            (fn [_] (tru "You can''t send to Slack."))
          ::recipients-visible       (fn [_] (tru "You can''t add one of these recipients."))
          ::recipients-active        (fn [_] (tru "A recipient is not an active user."))
          ::slack-configured         (fn [_] (tru "Slack is not configured."))
          ::slack-channels-known     (fn [{:keys [unknown]}] (tru "Unknown Slack channel: {0}" (str/join ", " unknown)))
          ::handlers-have-recipients (fn [_] (tru "An email or Slack destination needs at least one recipient."))
          ::goal-line                (fn [_] (tru "A goal alert needs a goal line on the question''s chart."))}))

(defn seal!
  "The value of `draft`, a draft of [[NotificationWrite]] or [[CreatorChange]]. Throws an HTTP error when a check
  fails."
  [draft]
  (u.rec/seal! draft messages))

(defn write-draft
  "A draft of the current user's write of `notification`, a notification map in the API's shape, over `existing`, the
  hydrated existing notification (nil on create). The stored notification in the draft is sealed: throws an HTTP
  error when it fails a check."
  [notification existing]
  (assoc (rec/draft NotificationWrite)
         ::actor        (current-actor)
         ::notification (u.rec/seal-all! (models/stored-notification-draft notification existing) messages)
         ::existing     existing))

(defn report->ex-info
  "The HTTP error for `report`, the failure report of a [[NotificationWrite]] draft."
  [report]
  (u.rec/report->ex-info (assoc report :type 'metabase.notification.write/NotificationWrite) messages))

(defn stored
  "The stored notification `write` writes."
  [write]
  (::notification write))

(defn existing
  "The existing notification `write` replaces, or nil when `write` creates one."
  [write]
  (::existing write))

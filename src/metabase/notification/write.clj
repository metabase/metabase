(ns metabase.notification.write
  "A user's write of a notification. [[NotificationWrite]] holds the acting user, the sealed stored notification, and
  the stored notification it replaces; its checks are the actor's rights, and the rules for what a write adds that
  later events can make untrue of a stored notification (a Slack channel that exists, a recipient on a handler, a
  goal line on the card). [[CreatorChange]] is an admin's change of a notification's creator.

  [[visible-recipient?]] is the one rule for which users an actor may see among recipients."
  (:require
   [clojure.set :as set]
   [metabase.api.common :as api]
   [metabase.channel.settings :as channel.settings]
   [metabase.models.interface :as mi]
   [metabase.notification.db :as notification.db]
   [metabase.notification.models :as models]
   [metabase.permissions.core :as perms]
   [metabase.premium-features.core :as premium-features]
   [metabase.request.core :as request]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.recognitum :as u.rec]
   [recognitum.core :as rec])
  (:import
   (metabase.notification.models NotificationRow StoredNotification)))

(set! *warn-on-reflection* true)

;;; ------------------------------------------------ Recipients ------------------------------------------------

(defn visible-recipient?
  "Whether `actor` may see the user `recipient` among the recipients of an alert or a subscription. Superusers see
  every user. Sandboxed and impersonated users see only themselves. Other users see the users of their own tenant;
  a user with no tenant sees the users with no tenant.

  `actor` holds `:id`, `:is_superuser`, `:tenant_id` and `:sandboxed-or-impersonated?`; `recipient` holds `:id` and
  `:tenant_id`."
  [{actor-id :id :keys [is_superuser tenant_id sandboxed-or-impersonated?]} recipient]
  (cond
    is_superuser               true
    sandboxed-or-impersonated? (= actor-id (:id recipient))
    :else                      (= tenant_id (:tenant_id recipient))))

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

(defn- slack-destinations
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

(defn- may-subscribe?
  "Whether the current user holds the subscription permission, where advanced permissions ask for it."
  []
  (or (not (premium-features/enable-advanced-permissions?))
      (perms/current-user-has-application-permissions? :subscription)))

(defn- payload-readable?
  [notification card]
  (case (keyword (:payload_type notification))
    :notification/card         (boolean (some-> card mi/can-read?))
    :notification/system-event (mi/superuser?)
    :notification/testing      true))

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
  "The sealed Notification row a sealed [[CreatorChange]] writes."
  [change]
  (::notification change))

;;; ---------------------------------------------- Notification write ----------------------------------------------

(defn- new-creator
  "The creator `notification` names when it differs from `existing`'s, or nil."
  [notification existing]
  (let [creator (:creator_id notification)]
    (when (and existing creator (not= creator (:creator_id existing)))
      creator)))

(rec/defproven NotificationWrite
               [actor notification ^:optional existing]
  ^{:when-extant existing}
  creator-change
  (actor [] actor)
  (creator [] (new-creator (models/stored-notification->map notification) existing))
  (card-id [] (card-id (models/stored-notification->map notification)))

  rec/checks
  (actor [] (and (map? actor) (pos-int? (:id actor))))
  (notification [] (and (instance? StoredNotification notification) (rec/sealed? notification)))
  (existing [] (map? existing))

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
                   old       (when (rec/extant? existing) existing)
                   cards     (rec/fetch-each notification.db/cards-by-id (vec (distinct (keep card-id [new old]))))
                   readable? (fn [n] (payload-readable? n (get cards (card-id n))))]
               (or (true? (:is_superuser actor))
                   (if old
                     (and (= (:id actor) (:creator_id old))
                          (may-subscribe?)
                          (readable? old)
                          (readable? new))
                     (and (readable? new)
                          (may-subscribe?))))))

  (payload-type-unchanged []
    "an edit keeps the notification's payload type"
    (or (not (rec/extant? existing))
        (= (keyword (:payload_type existing))
           (keyword (::models/payload_type (::models/notification notification))))))

  (no-internal-templates []
    "a handler's inline template is not one of Metabase's internal templates"
    (not-any? internal-template? (:handlers (models/stored-notification->map notification))))

  ^::u.rec/permission
  (templates-writable []
                      "the actor may write channel templates, when the write adds, changes or removes one"
                      (or (not (or (some touches-template? (:handlers (models/stored-notification->map notification)))
                                   (and (rec/extant? existing) (some touches-template? (:handlers existing)))))
                          (mi/can-write? :model/ChannelTemplate)))

  ^::u.rec/permission
  (channels-writable []
                     "the actor may write channels, when the write adds a handler that names one"
                     (or (empty? (set/difference (channel-references (models/stored-notification->map notification))
                                                 (when (rec/extant? existing) (channel-references existing))))
                         (mi/can-write? :model/Channel)))

  ^::u.rec/not-found
  (channels-on-file [channels-writable]
                    "each channel a handler names by id exists"
                    (let [ids      (vec (keep :channel_id (:handlers (models/stored-notification->map notification))))
                          channels (rec/fetch-each notification.db/channel-types ids)]
                      (every? #(some? (get channels %)) ids)))

  ^::u.rec/permission
  (slack-allowed []
                 "a user with row and column security, connection impersonation or a tenant adds no Slack destination"
                 (or (empty? (set/difference (slack-destinations (models/stored-notification->map notification))
                                             (when (rec/extant? existing) (slack-destinations existing))))
                     (true? (:is_superuser actor))
                     (and (nil? (:tenant_id (rec/fetch notification.db/users-by-id (:id actor))))
                          (not (perms/sandboxed-or-impersonated-user?)))))

  ^::u.rec/permission
  (recipients-visible []
                      "each user the write adds as a recipient is one the actor may see"
                      (let [added (vec (set/difference (user-recipient-ids (models/stored-notification->map notification))
                                                       (when (rec/extant? existing) (user-recipient-ids existing))))
                            users (rec/fetch-each notification.db/users-by-id (vec (distinct (conj added (:id actor)))))
                            actor (cond-> actor
                                    (and (seq added) (not (:is_superuser actor)))
                                    (assoc :tenant_id                  (:tenant_id (get users (:id actor)))
                                           :sandboxed-or-impersonated? (perms/sandboxed-or-impersonated-user?)))]
                        (or (every? #(visible-recipient? actor (or (get users %) {:id %})) added)
                            {:hidden (vec (remove #(visible-recipient? actor (or (get users %) {:id %})) added))})))

  (recipients-active [recipients-visible]
    "each user the write adds as a recipient is an active user"
    (let [added (vec (set/difference (user-recipient-ids (models/stored-notification->map notification))
                                     (when (rec/extant? existing) (user-recipient-ids existing))))
          users (rec/fetch-each notification.db/users-by-id added)]
      (or (every? #(true? (:is_active (get users %))) added)
          {:inactive (vec (remove #(true? (:is_active (get users %))) added))})))

  (slack-configured []
    "Slack is connected, when the write adds a Slack destination"
    (or (empty? (set/difference (slack-destinations (models/stored-notification->map notification))
                                (when (rec/extant? existing) (slack-destinations existing))))
        (boolean (channel.settings/slack-configured?))))

  (slack-channels-known [slack-configured]
    "each Slack destination the write adds is a channel or user Metabase knows"
    (let [added (set/difference (slack-destinations (models/stored-notification->map notification))
                                (when (rec/extant? existing) (slack-destinations existing)))
          known? #(some? (channel.settings/find-cached-slack-channel-or-username %))]
      (or (every? known? added)
          {:unknown (vec (remove known? added))})))

  (handlers-have-recipients []
    "each email or Slack handler the write adds or changes has a recipient"
    (let [changed (changed-handlers (models/stored-notification->map notification)
                                    (when (rec/extant? existing) existing))]
      (every? #(or (not (#{:channel/email :channel/slack} (keyword (:channel_type %))))
                   (seq (:recipients %)))
              changed)))

  (goal-line [card-on-file]
    "a goal condition the write sets is on a card whose chart has one goal line"
    (let [new       (models/stored-notification->map notification)
          condition (some-> new :payload :send_condition keyword)
          old       (when (rec/extant? existing) (some-> existing :payload :send_condition keyword))]
      (or (not (#{:goal_above :goal_below} condition))
          (= condition old)
          (let [card (rec/fetch notification.db/cards-by-id (card-id new))]
            (if-let [problem (goal-line-problem card)]
              {:problem problem :card-id (:id card) :display (:display card)}
              true))))))

(def messages
  "Translated messages for the checks of [[NotificationWrite]] and [[CreatorChange]], for [[u.rec/seal!]]."
  (merge models/messages
         {::card-on-file             (fn [_] (tru "Not found."))
          ::may-write                (fn [_] (tru "You don''t have permissions to do that."))
          ::creator-change-allowed   (fn [_] (tru "Only admins can change a notification''s creator."))
          ::creator-active           (fn [_] (tru "The new creator must be an active user."))
          ::creator-can-read-card    (fn [_] (tru "The new creator must be able to view the alert''s question."))
          ::payload-type-unchanged   (fn [_] (tru "Update payload_type is not allowed."))
          ::no-internal-templates    (fn [_] (tru "invalid template"))
          ::templates-writable       (fn [_] (tru "You don''t have permissions to do that."))
          ::channels-writable        (fn [_] (tru "You don''t have permissions to do that."))
          ::channels-on-file         (fn [_] (tru "Channel not found."))
          ::slack-allowed            (fn [_] (tru "You can''t send to Slack."))
          ::recipients-visible       (fn [_] (tru "You can''t add one of these recipients."))
          ::recipients-active        (fn [_] (tru "A recipient is not an active user."))
          ::slack-configured         (fn [_] (tru "Slack is not configured."))
          ::slack-channels-known     (fn [{:keys [unknown]}] (tru "Unknown Slack channel: {0}" (pr-str unknown)))
          ::handlers-have-recipients (fn [_] (tru "An email or Slack handler needs at least one recipient."))
          ::goal-line                (fn [_] (tru "A goal alert needs a goal line on the question''s chart."))}))

(defn write-draft
  "A draft of the current user's write of `notification`, a notification map in the API's shape, over `existing`, the
  hydrated notification it replaces (nil on create)."
  [notification existing]
  (cond-> (assoc (rec/draft NotificationWrite)
                 ::actor        (current-actor)
                 ::notification (models/stored-notification-draft notification existing))
    existing (assoc ::existing existing)))

(defn seal-write!
  "Seal [[write-draft]] of `notification` over `existing`, or throw an HTTP error naming the first failed check."
  [notification existing]
  (u.rec/seal-all! (write-draft notification existing) messages))

(defn stored
  "The sealed stored notification `write` writes."
  [write]
  (::notification write))

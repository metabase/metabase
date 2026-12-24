(ns metabase.notification.write
  "The sealed values that the write functions of [[metabase.notification.models]] take.
  - [[NotificationWrite]]: a user's create or update of a notification, or an unsaved send.
  - [[CreatorChanges]]: a change of the creator of several notifications, which only an admin may make.
  - [[NotificationStatusChanges]]: a change of whether notifications are active, and nothing else.
  - [[RecipientRestore]]: an email address that unsubscribed, back on its handlers.
  - [[AppendedCards]]: the cards that a change of a dashboard adds to its notifications.
  - [[SystemNotification]]: a notification that Metabase seeds.

  The checks of a [[NotificationWrite]] are the actor's rights; rules that a later event can break, which judge only
  what the write adds or changes; and rules on what no user's write may do. What a stored notification must be, whoever
  writes it, is in [[metabase.notification.stored]]."
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [metabase.api.common :as api]
   [metabase.channel.form-input :as channel.form-input]
   [metabase.channel.settings :as channel.settings]
   [metabase.events.core :as events]
   [metabase.models.interface :as mi]
   [metabase.notification.db :as notification.db]
   [metabase.notification.permissions :as notification.permissions]
   [metabase.notification.stored :as stored]
   [metabase.premium-features.core :as premium-features :refer [defenterprise]]
   [metabase.request.core :as request]
   [metabase.users.recipients :as users.recipients]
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

(defn- added
  "The values `f` gives for `new` and not for `existing` (nil on create)."
  [f new existing]
  (set/difference (set (f new)) (set (some-> existing f))))

(defn- user-ids [notification]
  (keep :user_id (mapcat :recipients (:handlers notification))))

(defn- group-ids [notification]
  (keep :permissions_group_id (mapcat :recipients (:handlers notification))))

(defn- raw-emails
  "The raw email addresses that the email handlers of `notification` send to."
  [notification]
  (for [{:keys [channel_type recipients]} (:handlers notification)
        :when                             (= :channel/email channel_type)
        recipient                         recipients
        :when                             (= :notification-recipient/raw-value (:type recipient))]
    (get-in recipient [:details :value])))

(defn- typed-recipients
  "The `[channel-type recipient-key recipient]` of each recipient of `notification`."
  [notification]
  (for [{:keys [channel_type recipients]} (:handlers notification)
        recipient                         recipients]
    [channel_type (stored/recipient-key recipient) recipient]))

(defn- slack-targets
  "The [[stored/recipient-key]]s of the recipients of the Slack handlers of `notification`."
  [notification]
  (for [[channel-type recipient-key] (typed-recipients notification)
        :when                        (= :channel/slack channel-type)]
    recipient-key))

(defn- channel-ref
  "The Channel that `handler` sends through: its id, else the inline channel map, else nil."
  [{:keys [channel_id channel]}]
  (or channel_id channel))

(defn- crons [notification]
  (keep :cron_schedule (:subscriptions notification)))

(defn- dashcard-key
  "What `dashcard`, a card of a dashboard notification, sends: its Card, and the results it attaches."
  [{:keys [card_id include_csv include_xls]}]
  [card_id (boolean include_csv) (boolean include_xls)])

(defn- added-dashcards
  "The cards of the dashboard notification `new` that `existing` does not hold, by [[dashcard-key]]."
  [new existing]
  (let [dashcards (comp :dashboard_subscription_dashcards :payload)
        held      (into #{} (map dashcard-key) (dashcards existing))]
    (into [] (remove (comp held dashcard-key)) (dashcards new))))

(defn- added-parameters
  "The `[parameter-id value]` of the filters of the dashboard notification `new` that `existing` does not hold."
  [new existing]
  (added #(map (juxt (comp u/qualified-name :id) :value) (get-in % [:payload :parameters])) new existing))

(defn- changed-handlers
  "The handlers of `new` that no handler of `existing` with the same id equals on what `f` gives."
  [f new existing]
  (let [held (into #{} (map (juxt :id f)) (:handlers existing))]
    (into [] (remove (comp held (juxt :id f))) (:handlers new))))

;;; ------------------------------------------------- Handlers -------------------------------------------------

(defn- new-row-writable?
  "Whether the current user may write a new row of `model`, as its `:can_write` hydration answers."
  [model]
  (mi/can-write? (t2/hydrate (t2/instance model {}) :can_write)))

(defn- fits-channel-type?
  "Whether a handler of `channel-type` sends to `recipient`: a Slack handler sends to names only, and a raw value of an
  email handler is an email address."
  [channel-type {:keys [type details]}]
  (let [{:keys [value channel_id]} details]
    (case channel-type
      :channel/email (or (not= :notification-recipient/raw-value type)
                         (and (u/email? value) (nil? channel_id)))
      :channel/slack (and (= :notification-recipient/raw-value type) (not (str/blank? value)))
      true)))

(defn- kept-slack-handler?
  "Whether the Slack `handler` of an update is the stored handler `old` as it is: the same channel and recipients, and
  not turned on. A write that `turns-on?` its notification keeps only a handler that is off."
  [turns-on? {old-active :active :as old} handler]
  (let [target #(vector (:channel_type %) (:channel_id %) (into #{} (map stored/recipient-key) (:recipients %)))
        active (:active handler old-active)]
    (and (some? old)
         (= (target old) (target (merge (select-keys old [:channel_id]) handler)))
         (or (false? active) (and (not turns-on?) (not (false? old-active)))))))

(defn- touches-template?
  [{:keys [template template_id]}]
  (or (map? template) (some? template_id)))

(defn- internal-template?
  [{:keys [template]}]
  (= :email/handlebars-resource (some-> template :details :type keyword)))

;;; ------------------------------------------------- Goal line -------------------------------------------------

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

;;; ----------------------------------------------- Email addresses -----------------------------------------------

(defenterprise validate-email-domains!
  "Check that whether `email-addresses` are allowed based on the value of the [[subscription-allowed-domains]] Setting,
  if set. This function no-ops if `subscription-allowed-domains` is unset or if we do not have a premium token with the
  `:email-allow-list` feature." metabase-enterprise.advanced-config.models.notification
  [_email-addresses]
  nil)

(rek/defchecks emails
  "The check of the raw email addresses that a write adds."
  [added-emails]
  rek/checks
  ^::u.rec/permission
  (email-domains-allowed []
                         "each raw email address the write adds is in a domain the instance allows"
                         (or (empty? added-emails)
                             (try
                               (validate-email-domains! added-emails)
                               true
                               (catch clojure.lang.ExceptionInfo e
                                 {:message (ex-message e)})))))

;;; ---------------------------------------------- Creator change ----------------------------------------------

(defn- payloads-readable-by?
  "Whether the user with `user-id` can read the payload of each of `notifications`."
  [user-id notifications]
  (request/with-current-user user-id
    (every? (notification.permissions/payload-readable-fn notifications) notifications)))

(rek/defchecks creator-change
  "Checks of a change of the creator of `notifications` to `creator`, which is nil when the creator stays."
  [creator notifications]
  rek/checks
  ^::u.rec/permission
  (creator-change-allowed []
                          "only an admin changes a notification's creator"
                          (or (nil? creator) (boolean (mi/superuser?))))

  (creator-active [creator-change-allowed]
    "the new creator is an active user"
    (or (nil? creator)
        (true? (:is_active (rek/fetch notification.db/users-by-id creator)))))

  (creator-can-read-payload [creator-active]
    "the new creator can read what each notification sends"
    (or (nil? creator)
        (payloads-readable-by? creator notifications))))

(rek/defchecks acting
  "The check of who acts: the write is judged for the user of the request."
  [actor-id]
  rek/checks
  ^::u.rec/permission
  (actor-is-current-user []
                         "the actor is the current user, whose rights the checks ask for"
                         (= actor-id api/*current-user-id*)))

(mrec/defproven CreatorChanges [actor-id      :- ms/PositiveInt
                                creator-id    :- ms/PositiveInt
                                notifications :- [:sequential [:map [:id ms/PositiveInt] [:payload_type :keyword]]]]
  acting
  (actor-id [] actor-id)

  creator-change
  (creator [] creator-id)
  (notifications [] notifications))

;;; ---------------------------------------------- Notification write ----------------------------------------------

(def ^:private card-id (comp :card_id :payload))
(def ^:private dashboard-id (comp :dashboard_id :payload))

(defn- new-creator
  "The creator that `notification` names, or nil when it is the creator of `existing`, or the actor on create."
  [{creator :creator_id} existing actor-id]
  (when (and creator (not= creator (if existing (:creator_id existing) actor-id)))
    creator))

(mrec/defproven NotificationWrite [actor-id    :- ms/PositiveInt
                                   stored      :- (ms/InstanceOfClass StoredNotification)
                                   existing    :- [:maybe :map]
                                   named-users :- [:set ms/PositiveInt]]
  acting
  (actor-id [] actor-id)

  creator-change
  (creator [] (new-creator (stored/->map stored) existing actor-id))
  (notifications [] [(stored/->map stored)])

  emails
  (added-emails [] (into [] (comp (remove (set (raw-emails existing))) (distinct)) (raw-emails (stored/->map stored))))

  u.cron/schedule
  (crons [] (vec (added crons (stored/->map stored) existing)))

  rek/checks
  ;; ------------------------------------ who may write, and what is sent ------------------------------------
  ^::u.rec/not-found
  (payload-on-file []
                   "the question or the dashboard that the notification sends exists"
                   (let [new          (stored/->map stored)
                         card-id      (card-id new)
                         dashboard-id (dashboard-id new)]
                     (and (or (nil? card-id) (some? (rek/fetch notification.db/cards-by-id card-id)))
                          (or (nil? dashboard-id)
                              (some? (rek/fetch notification.db/dashboard-parameters-by-id dashboard-id))))))

  ^::u.rec/permission
  (may-write [payload-on-file]
             "the actor may create or edit this notification, and can read what it sends"
             (let [new (stored/->map stored)]
               (or (boolean (mi/superuser?))
                   (and (contains? #{:notification/card :notification/dashboard} (:payload_type new))
                        (if existing
                          (mi/can-write? (t2/hydrate existing :can_write))
                          (notification.permissions/may-subscribe?))
                        (boolean ((notification.permissions/payload-readable-fn [new]) new))))))

  (payload-type-unchanged []
    "an edit keeps the notification's payload type"
    (or (nil? existing)
        (= (keyword (:payload_type existing)) (:payload_type (stored/->map stored)))))

  (dashboard-unchanged []
    "an edit keeps the dashboard of a dashboard notification"
    (or (nil? existing)
        (= (dashboard-id existing) (dashboard-id (stored/->map stored)))))

  (no-internal-id []
    "the write names no internal id, which only the notifications Metabase seeds carry"
    (nil? (:internal_id (stored/->map stored))))

  (goal-line [payload-on-file]
    "a goal condition or a card that the write sets makes a goal alert of a card whose chart has one goal line"
    (let [new       (stored/->map stored)
          condition (some-> new :payload :send_condition)
          old       (some-> existing :payload :send_condition keyword)]
      (or (not (#{:goal_above :goal_below} condition))
          (and (= condition old) (= (card-id new) (card-id existing)))
          (let [card (rek/fetch notification.db/cards-by-id (card-id new))]
            (if-let [problem (goal-line-problem card)]
              {:problem problem :card-id (:id card) :display (:display card)}
              true)))))

  ^::u.rec/not-found
  (dashcards-on-file []
                     "each card that the write adds to a dashboard notification exists"
                     (let [ids   (into [] (comp (map :card_id) (distinct))
                                       (added-dashcards (stored/->map stored) existing))
                           cards (rek/fetch-each notification.db/cards-by-id ids)]
                       (every? #(some? (get cards %)) ids)))

  ^::u.rec/permission
  (dashcards-permitted []
                       "the actor can read each card that the write adds, and download the results that it attaches"
                       (or (boolean (mi/superuser?))
                           (boolean (notification.permissions/dashcards-permitted?
                                     (added-dashcards (stored/->map stored) existing)))))

  (parameters-available []
    "the instance has filtered subscriptions, when the write adds a filter value"
    (or (empty? (added-parameters (stored/->map stored) existing))
        (boolean (premium-features/enable-dashboard-subscription-filters?))))

  (parameters-known [payload-on-file]
    "each filter that the write adds a value for is a filter of the dashboard"
    (let [new     (stored/->map stored)
          ids     (into #{} (map first) (added-parameters new existing))]
      (or (empty? ids)
          (let [known (into #{}
                            (map (comp u/qualified-name :id))
                            (rek/fetch notification.db/dashboard-parameters-by-id (dashboard-id new)))]
            (or (set/subset? ids known)
                {:unknown (sort (set/difference ids known)) :known (sort known)})))))

  ;; ------------------------------------------------ channels ------------------------------------------------
  ^::u.rec/permission
  (channels-writable []
                     "the actor may write channels, when the write names a channel that the notification does not have"
                     (or (empty? (added #(keep channel-ref (:handlers %)) (stored/->map stored) existing))
                         (new-row-writable? :model/Channel)))

  (channels-on-file [channels-writable]
    "each channel that the write names by id exists"
    (let [new      (stored/->map stored)
          ids      (vec (added #(keep :channel_id (:handlers %)) new existing))
          channels (rek/fetch-each notification.db/channel-types-by-id ids)]
      (u.rec/every-or-failing :missing #(some? (get channels %)) ids)))

  (channel-matches-channel-type [channels-on-file]
    "each handler that the write points at a channel has that channel's type"
    (let [handlers (filter channel-ref
                           (changed-handlers (juxt :channel_type :channel_id) (stored/->map stored) existing))
          types    (rek/fetch-each notification.db/channel-types-by-id (into [] (comp (keep :channel_id) (distinct)) handlers))]
      (u.rec/every-or-failing :mismatched
                              (fn [[channel-type other-type]] (= channel-type other-type))
                              (for [{:keys [channel_type channel_id channel]} handlers
                                    other-type                                [(get types channel_id) (keyword (:type channel))]
                                    :when                                     other-type]
                                [channel_type other-type]))))

  ^::u.rec/permission
  (slack-allowed []
                 "a sandboxed, impersonated or tenant user sends to Slack only as the notification already does"
                 (let [new       (stored/->map stored)
                       old       (u/index-by :id (:handlers existing))
                       turns-on? (and (true? (:active new)) (false? (:active existing)))]
                   (or (every? #(kept-slack-handler? turns-on? (old (:id %)) %)
                               (filter #(= :channel/slack (:channel_type %)) (:handlers new)))
                       (not (channel.form-input/slack-restricted-user?)))))

  (slack-configured []
    "Slack is configured, when the write adds a Slack recipient"
    (or (empty? (added slack-targets (stored/->map stored) existing))
        (boolean (channel.settings/slack-configured?))))

  ;; ------------------------------------------------ recipients ------------------------------------------------
  ^::u.rec/permission
  (recipients-visible []
                      "each user the write adds as a recipient, or the request names as one, is one the actor may see"
                      ;; a user whom the request names is judged even when the notification has that user already, so
                      ;; the answer does not tell the actor who the hidden recipients are
                      (let [others (disj (into (added user-ids (stored/->map stored) existing) named-users)
                                         actor-id)]
                        (u.rec/every-or-failing :hidden (users.recipients/visible-user-ids (vec others)) others)))

  (recipients-active [recipients-visible]
    "each user the write adds as a recipient is an active user"
    (let [ids   (vec (added user-ids (stored/->map stored) existing))
          users (rek/fetch-each notification.db/users-by-id ids)]
      (u.rec/every-or-failing :inactive #(true? (:is_active (get users %))) ids)))

  ^::u.rec/permission
  (groups-admin-only []
                     "only an admin adds a permissions group as a recipient"
                     (or (boolean (mi/superuser?))
                         (empty? (added group-ids (stored/->map stored) existing))))

  (recipients-fit-channel-type []
    "each recipient that the write adds, or moves to a handler of another type, is of a kind that the handler sends to"
    (let [held (into #{} (map pop) (typed-recipients existing))]
      (or (some (fn [[channel-type _ recipient :as typed]]
                  (when-not (or (held (pop typed)) (fits-channel-type? channel-type recipient))
                    {:channel-type channel-type :recipient recipient}))
                (typed-recipients (stored/->map stored)))
          true)))

  (handlers-have-recipients []
    "each email or Slack handler that the write adds or changes has a recipient"
    (->> (changed-handlers #(into #{} (map stored/recipient-key) (:recipients %)) (stored/->map stored) existing)
         (filter (comp #{:channel/email :channel/slack} :channel_type))
         (u.rec/every-or-failing :handlers (comp seq :recipients))))

  ;; ------------------------------------------------ templates ------------------------------------------------
  ^::u.rec/permission
  (templates-writable []
                      "the actor may write channel templates, when the new or the existing notification has one"
                      (or (not-any? touches-template? (mapcat :handlers [(stored/->map stored) existing]))
                          (new-row-writable? :model/ChannelTemplate)))

  (own-templates-only []
    "a handler names no channel template by id but the one it already has"
    (let [own (into {} (map (juxt :id :template_id)) (:handlers existing))]
      (every? (fn [{:keys [id template_id]}] (or (nil? template_id) (= template_id (get own id))))
              (:handlers (stored/->map stored)))))

  (no-internal-templates []
    "a handler's inline template is not one of Metabase's internal templates"
    (not-any? internal-template? (:handlers (stored/->map stored))))

  (template-matches-channel-type []
    "each inline template that the write gives a handler is for the handler's channel type"
    ;; a stored handler may hold a template of another type; a write that keeps both types adds no mismatch
    (->> (changed-handlers (juxt (comp keyword :channel_type) (comp keyword :channel_type :template))
                           (stored/->map stored)
                           existing)
         (filter :template)
         (u.rec/every-or-failing :handlers #(= (:channel_type %) (keyword (:channel_type (:template %))))))))

(def messages
  "Translated messages for the checks of the types of this namespace and of [[stored/StoredNotification]], by check id:
  each a fn of the check's failure data."
  (merge stored/messages
         u.cron/schedule-messages
         {::email-domains-allowed         (fn [{:keys [message]}] message)
          ::creator-change-allowed        (fn [_] (tru "Only admins can change a notification''s creator."))
          ::creator-active                (fn [_] (tru "The new creator must be an active user."))
          ::creator-can-read-payload      (fn [_] (tru "The new creator must be able to view what the notification sends."))
          ::payload-type-unchanged        (fn [_] (tru "The payload type of a notification cannot be changed."))
          ::dashboard-unchanged           (fn [_] (tru "The dashboard of a dashboard notification cannot be changed."))
          ::no-internal-id                (fn [_] (tru "A notification can''t set an internal id."))
          ::goal-line                     (fn [{:keys [problem]}]
                                            (case problem
                                              :goal-without-value (tru "The goal line on this chart has no saved value. Edit the goal value and save the question.")
                                              :multi-series       (tru "A goal alert needs a chart with a single series.")
                                              (tru "A goal alert needs a goal line on the question''s chart.")))
          ::parameters-available          (fn [_] (tru "This instance does not have filtered subscriptions."))
          ::parameters-known              (fn [{:keys [unknown]}]
                                            (tru "The dashboard has no filter {0}." (str/join ", " unknown)))
          ::channels-on-file              (fn [{:keys [missing]}] (tru "Channel {0} does not exist." (str (first missing))))
          ::channel-matches-channel-type  (fn [{[[channel-type other-type]] :mismatched}]
                                            (tru "A {0} handler cannot send through a {1} channel." (name channel-type) (name other-type)))
          ::slack-allowed                 (fn [_] (tru "You cannot send to Slack."))
          ::slack-configured              (fn [_] (tru "Slack is not configured."))
          ::recipients-visible            (fn [_] (tru "You can''t add one of these recipients."))
          ::recipients-active             (fn [_] (tru "A recipient is not an active user."))
          ::recipients-fit-channel-type   (fn [{:keys [channel-type]}]
                                            (tru "A {0} handler has a recipient of the wrong kind." (name channel-type)))
          ::handlers-have-recipients      (fn [_] (tru "An email or Slack handler needs at least one recipient."))
          ::own-templates-only            (fn [_] (tru "A handler can only name its own template. To use a copy of another one, send its content as the template."))
          ::no-internal-templates         (fn [_] (tru "A handler can''t use one of Metabase''s internal templates."))
          ::template-matches-channel-type (fn [_] (tru "Channel type and template type mismatch"))}))

(defn- write-draft
  "A draft of the current user's write of `notification`, a notification map in the API's shape, over `existing`, the
  hydrated existing notification (nil on create). `request-handlers` are the handlers the request gives, whose user
  recipients must be users that the actor may see. Throws an HTTP error when the stored notification fails a check."
  [notification existing request-handlers]
  (assoc (rek/draft NotificationWrite)
         ::actor-id     api/*current-user-id*
         ::stored       (u.rec/seal! (stored/stored-notification-draft notification existing) messages)
         ::existing     existing
         ::named-users  (into #{} (comp (mapcat :recipients) (keep :user_id)) request-handlers)))

(defn- seal!
  "The value of `draft`, a draft of [[NotificationWrite]]. When a check fails, throws `(->error report)` for the failure
  report, or an HTTP error when that is nil, and records a refusal for the actor's rights in the audit log."
  [draft ->error]
  (u.rec/seal-or-throw draft
                       (fn [report]
                         (when (u.rec/permission-failure? draft report)
                           (if-let [existing (::existing draft)]
                             (events/publish-event! :event/update-permission-failure {:user-id api/*current-user-id*
                                                                                      :object  existing})
                             (events/publish-event! :event/create-permission-failure {:user-id api/*current-user-id*
                                                                                      :model   :model/Notification})))
                         (or (when ->error (->error report))
                             (u.rec/report->ex-info draft report messages)))))

(defn new-notification
  "The sealed [[NotificationWrite]] in which the current user creates `notification`, a notification map in the API's
  shape. When a check fails, throws `(->error report)` for the failure report, or an HTTP error when
  that, or `->error`, is nil."
  [notification ->error]
  (seal! (write-draft notification nil (:handlers notification)) ->error))

(defn notification-update
  "The sealed [[NotificationWrite]] in which the current user makes `existing`, a hydrated notification, the whole
  notification `notification`, in the API's shape. `request-handlers` and `->error` are as in [[write-draft]] and
  [[new-notification]]."
  [notification existing request-handlers ->error]
  (seal! (write-draft notification existing request-handlers) ->error))

(defn unsaved-send
  "The sealed [[NotificationWrite]] of `notification`, as [[new-notification]] makes it, for a send that stores nothing.
  Inactive handlers, which send nothing, are left out.
  A handler that names a channel template by id has a copy of that template as its inline one, since a write may not name
  another handler's template. The deactivated recipients that the current user may see are left out, as a scheduled send
  leaves them out."
  [{:keys [handlers] :as notification}]
  (let [active    (remove (comp false? :active) handlers)
        templates (notification.db/channel-templates-by-id (into [] (comp (remove :template) (keep :template_id)) active))
        visible   (users.recipients/visible-user-ids (vec (distinct (user-ids notification))))
        users     (notification.db/users-by-id (vec visible))
        inactive? #(false? (:is_active (get users (:user_id %))))]
    (seal! (write-draft (assoc notification :handlers
                               (mapv (fn [{:keys [template template_id] :as handler}]
                                       (-> handler
                                           (assoc :template (or template (get templates template_id)))
                                           (update :recipients (partial remove inactive?))))
                                     active))
                        nil
                        handlers)
           nil)))

(defn stored
  "The stored notification `write` writes."
  [write]
  (::stored write))

(defn existing
  "The existing notification `write` replaces, or nil when `write` creates one."
  [write]
  (::existing write))

;;; --------------------------------------------- Writes of one column ---------------------------------------------

(defn creator-changes
  "The sealed [[CreatorChanges]] in which the current user makes the user with `creator-id` the creator of each of
  `notifications`, hydrated. Throws an HTTP error when a check fails."
  [notifications creator-id]
  (u.rec/seal! (assoc (rek/draft CreatorChanges)
                      ::actor-id      api/*current-user-id*
                      ::creator-id    creator-id
                      ::notifications (vec notifications))
               messages))

(mrec/defproven NotificationStatusChanges [active? :- :boolean
                                           ids     :- [:sequential ms/PositiveInt]])

(defn status-changes
  "The sealed [[NotificationStatusChanges]] that makes the Notifications with `ids` active, or inactive when `active?` is
  false."
  [active? ids]
  (u.rec/seal! (assoc (rek/draft NotificationStatusChanges) ::active? active? ::ids (vec ids))
               (u.rec/shape-messages [NotificationStatusChanges])))

;;; --------------------------------------------- Recipients and cards ---------------------------------------------

(mrec/defproven RecipientRestore [email       :- :string
                                  handler-ids :- [:sequential ms/PositiveInt]]
  emails
  (added-emails [] [email]))

(defn recipient-restore
  "The sealed [[RecipientRestore]] of the raw email address `email` as a recipient of each NotificationHandler with
  `handler-ids`, which a person who unsubscribed by email adds back. Throws an HTTP error when a check fails."
  [email handler-ids]
  (u.rec/seal! (assoc (rek/draft RecipientRestore) ::email email ::handler-ids (vec handler-ids))
               (merge messages (u.rec/shape-messages [RecipientRestore]))))

(mrec/defproven AppendedCards [rows :- [:sequential [:map {:closed true}
                                                     [:notification_id           ms/PositiveInt]
                                                     [:notification_dashboard_id ms/PositiveInt]
                                                     [:card_id                   ms/PositiveInt]
                                                     [:dashboard_card_id         ms/PositiveInt]
                                                     [:position                  ms/IntGreaterThanOrEqualToZero]]]])

(defn appended-cards
  "The sealed [[AppendedCards]] of `rows`, the NotificationDashboardCards that a change of a dashboard adds, each with
  the `:notification_id` of its Notification, which is not stored."
  [rows]
  (u.rec/seal! (assoc (rek/draft AppendedCards) ::rows (vec rows))
               (u.rec/shape-messages [AppendedCards])))

;;; ---------------------------------------------- System notification ----------------------------------------------

(mrec/defproven SystemNotification [stored :- (ms/InstanceOfClass StoredNotification)]
  rek/checks
  (system-event []
    "a system notification's payload is a system event"
    (= :notification/system-event (:payload_type (stored/->map stored))))

  (no-creator []
    "a system notification has no creator"
    (nil? (:creator_id (stored/->map stored))))

  (internal-templates []
    "every handler of a system notification sends one of Metabase's internal templates, which no user's write may name, and the template is for the handler's channel type"
    (let [handlers (:handlers (stored/->map stored))]
      (and (seq handlers)
           (every? internal-template? handlers)
           (every? #(= (:channel_type %) (keyword (:channel_type (:template %)))) handlers)))))

(defn system-notification
  "The sealed [[SystemNotification]] of `notification`, a notification map in the API's shape that Metabase defines
  and seeds. Throws an HTTP error when a check fails."
  [notification]
  (u.rec/seal! (assoc (rek/draft SystemNotification) ::stored (stored/seal-stored-notification notification))
               messages))

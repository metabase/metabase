(ns metabase.notification.delivery
  "The checks shared by the types that deliver content or name its recipients: the alert write
  ([[metabase.notification.write]]), the dashboard-subscription write and test send ([[metabase.pulse.write]]), and the
  view of a reader ([[metabase.notification.recipients]]). [[delivery]], [[emails]] and [[acting]] are the bundles.

  [[delivery]] reads two lists of destinations: those of the new value, and those of the existing value (nil on create).
  A destination is a map:
  - `:id`: the id of the stored destination, nil if new
  - `:channel_type`: `:email`, `:slack` or `:http`
  - `:channel-id`: the id of the channel it names, of any type, or nil
  - `:channel-ref`: the channel that the actor needs the right to use: a channel id, an inline channel map, or nil
  - `:users`, `:emails`: its user ids and raw email addresses
  - `:slack`: its Slack targets, each the id of a Slack channel, or its name when it has no id
  - `:targets`: the set of all its recipients
  A destination is changed when no existing destination has both its id and its `:targets`.

  [[delivery]] also reads the ids of the users that the request itself names: an update puts back the recipients that its
  author may not see, so the new value can hold users that the request does not name."
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [metabase.api.common :as api]
   [metabase.channel.settings :as channel.settings]
   [metabase.events.core :as events]
   [metabase.models.interface :as mi]
   [metabase.notification.db :as notification.db]
   [metabase.permissions.core :as perms]
   [metabase.premium-features.core :as premium-features :refer [defenterprise]]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.recognitum :as u.rec]
   [recognitum.core :as rek]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn may-subscribe?
  "Whether the current user holds the subscription permission, where advanced permissions ask for it."
  []
  (or (not (premium-features/enable-advanced-permissions?))
      (perms/current-user-has-application-permissions? :subscription)))

(defn new-row-writable?
  "Whether the current user may write a new row of `model`, as its `:can_write` hydration answers."
  [model]
  (mi/can-write? (t2/hydrate (t2/instance model {}) :can_write)))

(defn- visible-recipient?
  "Whether `viewer`, a value of [[metabase.notification.models/current-viewer]] with the user row `viewer-row`, may see
  the user row `recipient` among the recipients of an alert or a subscription. Superusers see every user. Sandboxed
  and impersonated users see only themselves. Other users see the users of their own tenant; a user with no tenant
  sees the users with no tenant."
  [viewer viewer-row recipient]
  (cond
    (:is_superuser viewer)               true
    @(:sandboxed-or-impersonated viewer) (= (:id viewer) (:id recipient))
    :else                                (= (:tenant_id viewer-row) (:tenant_id recipient))))

(defn inactive-user-ids
  "The ids of the deactivated users among `destinations`' `:users` that `viewer`, a value of
  [[metabase.notification.models/current-viewer]], may see."
  [viewer destinations]
  (let [ids   (into #{(:id viewer)} (mapcat :users) destinations)
        users (notification.db/users-by-id (vec ids))]
    (into #{}
          (keep (fn [[id user]]
                  (when (and (not (:is_active user)) (visible-recipient? viewer (get users (:id viewer)) user))
                    id)))
          users)))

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

(rek/defchecks acting
  "Checks of who acts: the write is judged for the user of the request."
  [actor]
  rek/checks
  ^::u.rec/permission
  (actor-is-current-user []
                         "the actor is the current user: some checks judge the actor, and some judge the current user"
                         (or (and (= (:id actor) api/*current-user-id*)
                                  (= (boolean (:is_superuser actor)) (boolean api/*is-superuser?*)))
                             {:current-user-id api/*current-user-id*})))

(defn added
  "The values `f` gives for `new` and not for `existing` (nil on create)."
  [f new existing]
  (set/difference (set (f new)) (set (some-> existing f))))

(defn- added-users [destinations existing] (added #(mapcat :users %) destinations existing))

(defn- added-slack [destinations existing] (added #(mapcat :slack %) destinations existing))

(defn- added-channels [destinations existing] (added #(keep :channel-ref %) destinations existing))

(defn added-emails
  "The raw email addresses of `destinations` that `existing` does not hold."
  [destinations existing]
  (added #(mapcat :emails %) destinations existing))

(defn- without-recipients
  "The email and Slack destinations of `destinations` that have no recipient and that `existing` does not hold with
  the same id and recipients."
  [destinations existing]
  (let [old (into {} (map (juxt :id :targets)) existing)]
    (into []
          (comp (remove #(= (get old (:id %) ::none) (:targets %)))
                (filter #(and (#{:email :slack} (:channel_type %)) (empty? (:targets %))))
                (map #(select-keys % [:id :channel_type])))
          destinations)))

(rek/defchecks delivery
  "Checks of the destinations of an alert or a subscription, and of their recipients, against the existing ones."
  [actor destinations existing-destinations named-users]
  rek/checks
  ^::u.rec/permission
  (channels-writable []
                     "the actor may write channels, when the write names a channel that the existing value does not"
                     (or (empty? (added-channels destinations existing-destinations)) (new-row-writable? :model/Channel)))

  ^::u.rec/not-found
  (channels-on-file [channels-writable]
                    "each channel a destination names by id exists"
                    (let [ids      (vec (remove map? (keep :channel-ref destinations)))
                          channels (rek/fetch-each notification.db/channel-types ids)]
                      (every? #(some? (get channels %)) ids)))

  (channel-matches-channel-type [channels-on-file]
    "each destination that the write points at a channel names one of the destination's channel type"
    (let [target (juxt :id :channel_type :channel-id)
          named  (remove (comp (into #{} (map target) existing-destinations) target) (filter :channel-id destinations))
          types  (rek/fetch-each notification.db/channel-types (vec (distinct (map :channel-id named))))]
      ;; an id with no channel gets here only from a subscription's email or Slack channel; the foreign key refuses it
      ;; when the subscription is stored
      (every? #(let [found (get types (:channel-id %))]
                 (or (nil? found) (= (name found) (name (:channel_type %)))))
              named)))

  ^::u.rec/permission
  (slack-allowed []
                 "a sandboxed, impersonated or tenant user adds no Slack target"
                 (or (empty? (added-slack destinations existing-destinations))
                     (true? (:is_superuser actor))
                     (and (not @(:sandboxed-or-impersonated actor))
                          (nil? (:tenant_id (rek/fetch notification.db/users-by-id (:id actor)))))))

  ^::u.rec/permission
  (recipients-visible []
                      "each user the write adds as a recipient, or the request names as one, is one the actor may see"
                      ;; a user whom the request names is judged even when the existing value holds that user, so the
                      ;; answer does not tell the actor who the hidden recipients are
                      (let [others (vec (disj (into (added-users destinations existing-destinations) named-users)
                                              (:id actor)))]
                        ;; an admin sees every user, and every user sees itself
                        (or (true? (:is_superuser actor))
                            (empty? others)
                            (let [users     (rek/fetch-each notification.db/users-by-id (conj others (:id actor)))
                                  actor-row (get users (:id actor))]
                              (u.rec/every-or-failing :hidden
                                                      ;; a user id with no user is judged like a user the actor may not
                                                      ;; see, so the answer does not tell the actor whether the user
                                                      ;; exists
                                                      #(some->> (get users %) (visible-recipient? actor actor-row))
                                                      others)))))

  (recipients-active [recipients-visible]
    "each user the write adds as a recipient is an active user"
    (let [added (vec (added-users destinations existing-destinations))
          users (rek/fetch-each notification.db/users-by-id added)]
      (u.rec/every-or-failing :inactive #(true? (:is_active (get users %))) added)))

  (destinations-have-recipients []
    "each email or Slack destination the write adds or changes has a recipient"
    (let [without (without-recipients destinations existing-destinations)]
      (or (empty? without) {:destinations without})))

  (slack-configured []
    "Slack is configured, when the write adds a Slack target"
    (or (empty? (added-slack destinations existing-destinations))
        (boolean (channel.settings/slack-configured?)))))

(rek/defchecks emails
  "Checks of the raw email addresses that a write adds."
  [added-emails]
  rek/checks
  (emails-are-addresses []
    "each raw email address the write adds is an email address"
    (u.rec/every-or-failing :not-addresses u/email? added-emails))

  ^::u.rec/permission
  (email-domains-allowed [emails-are-addresses]
                         "each raw email address the write adds is in a domain the instance allows"
                         (or (empty? added-emails)
                             (disallowed-email-problem (vec (sort added-emails))))))

(def messages
  "Translated messages for the checks of [[delivery]] and [[emails]], by check id: each a fn of the check's failure
  data."
  {::channels-on-file           (fn [_] (tru "Channel not found."))
   ::channel-matches-channel-type (fn [_] (tru "The destination''s channel type doesn''t match its channel."))
   ::slack-allowed              (fn [_] (tru "You can''t send to Slack."))
   ::recipients-visible         (fn [_] (tru "You can''t add one of these recipients."))
   ::recipients-active          (fn [_] (tru "A recipient is not an active user."))
   ::destinations-have-recipients (fn [_] (tru "An email or Slack destination needs at least one recipient."))
   ::slack-configured           (fn [_] (tru "Slack is not configured."))
   ::emails-are-addresses       (fn [{:keys [not-addresses]}] (tru "Not an email address: {0}" (str/join ", " not-addresses)))
   ::email-domains-allowed      (fn [{:keys [message]}] message)})

;;; ------------------------------------------------- Writing -------------------------------------------------

(defn- publish-refused-update!
  "Publish the event of a refused update of `existing`, a hydrated stored row, which the audit log records."
  [existing]
  (events/publish-event! :event/update-permission-failure {:user-id api/*current-user-id* :object existing}))

(defn seal-write!
  "The sealed value of `draft`, a draft of a user's write of a row of `model` over `existing`, the hydrated stored row
  (nil on create). When a check fails, throws `(->error report)` for the failure report; when a check of the actor's
  rights is among the failed ones, also publishes the permission-failure event, which the audit log records."
  [draft model existing ->error]
  (u.rec/seal-or-throw draft
                       (fn [report]
                         (when (u.rec/permission-failure? draft report)
                           (if existing
                             (publish-refused-update! existing)
                             (events/publish-event! :event/create-permission-failure {:user-id api/*current-user-id*
                                                                                      :model   model})))
                         (->error report))))

(defn refuse-update!
  "Rethrow `e`, the error of an update of `existing`, when the user `may-edit?` it. Otherwise throw a 403: another error
  would tell the user what the row holds."
  [e existing may-edit?]
  (when-not may-edit?
    ;; [[seal-write!]] has published the event of a 403
    (when-not (= 403 (:status-code (ex-data e)))
      (publish-refused-update! existing))
    (api/check-403 false))
  (throw e))

(defn restore-hidden-recipients
  "`channels`, the channels of an update, with the recipients that the update's author may not see and so could not send
  back. `(hidden channel)` gives those of a channel of `existing`, the stored channels, and `(restore channel
  recipients)` adds them to a channel of the update. They go to the channel with the id of their own. A client may leave
  the ids out: those of the stored channels that no id names go to the first email channel without an id, if any."
  [channels existing hidden restore]
  (let [named    (into #{} (keep :id) channels)
        id->them (into {} (map (juxt :id hidden)) existing)
        new-one  (u/seek #(and (nil? (:id %)) (= "email" (name (keyword (:channel_type %))))) channels)]
    (for [channel channels]
      (restore channel (if (and new-one (identical? channel new-one))
                         (mapcat hidden (remove (comp named :id) existing))
                         (id->them (:id channel)))))))

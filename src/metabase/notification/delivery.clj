(ns metabase.notification.delivery
  "The checks shared by every write that delivers content: the alert write ([[metabase.notification.write]]) and the
  dashboard-subscription write ([[metabase.pulse.write]]). [[delivery]] and [[emails]] are the bundles.

  Each write type converts its stored value, and its existing value (nil on create), to a list of destinations, each
  `{:id :channel_type :channel-id :channel-ref :users :emails :slack :targets}`: the id of the stored destination (nil
  if new); `:email`, `:slack` or `:http`; the id of the channel it names, of any type, or nil; the channel it names
  for the actor's right to use it (a channel id, or an inline channel map), or nil; the user ids, raw email addresses
  and Slack targets it adds; and every recipient of it, for change and emptiness. A destination is
  changed when no existing destination has its id and its `:targets`."
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [metabase.api.common :as api]
   [metabase.channel.settings :as channel.settings]
   [metabase.models.interface :as mi]
   [metabase.notification.db :as notification.db]
   [metabase.permissions.core :as perms]
   [metabase.premium-features.core :as premium-features :refer [defenterprise]]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.recognitum :as u.rec]
   [recognitum.core :as rec]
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

(defn- recipient-viewer
  "`actor`, a value of [[metabase.notification.models/current-viewer]], as the `viewer` of [[visible-recipient?]], with
  the tenant that `actor-row`, its user row, gives."
  [actor actor-row]
  {:id                         (:id actor)
   :is_superuser               (:is_superuser actor)
   :tenant_id                  (:tenant_id actor-row)
   :sandboxed-or-impersonated? @(:sandboxed-or-impersonated actor)})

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

(rec/defchecks acting [actor]
  rec/checks
  ^::u.rec/permission
  (actor-is-current-user []
                         "the actor is the current user, whom the checks that read the request's user judge"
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

(rec/defchecks delivery [actor destinations existing-destinations]
  rec/checks
  ^::u.rec/permission
  (channels-writable []
                     "the actor may write channels, when the write names a channel that the existing value does not"
                     (or (empty? (added-channels destinations existing-destinations)) (new-row-writable? :model/Channel)))

  ^::u.rec/not-found
  (channels-on-file [channels-writable]
                    "each channel a destination names by id exists"
                    (let [ids      (vec (remove map? (keep :channel-ref destinations)))
                          channels (rec/fetch-each notification.db/channel-types ids)]
                      (every? #(some? (get channels %)) ids)))

  (channel-matches-channel-type [channels-on-file]
    "each destination that names a channel names one of the destination's channel type"
    (let [named (filter :channel-id destinations)
          types (rec/fetch-each notification.db/channel-types (vec (distinct (map :channel-id named))))]
      ;; a channel that does not exist is the foreign key's to refuse
      (every? #(let [found (get types (:channel-id %))]
                 (or (nil? found) (= (name found) (name (:channel_type %)))))
              named)))

  ^::u.rec/permission
  (slack-allowed []
                 "a sandboxed, impersonated or tenant user adds no Slack target"
                 (or (empty? (added-slack destinations existing-destinations))
                     (true? (:is_superuser actor))
                     (and (not @(:sandboxed-or-impersonated actor))
                          (nil? (:tenant_id (rec/fetch notification.db/users-by-id (:id actor)))))))

  ^::u.rec/permission
  (recipients-visible []
                      "each user the write adds as a recipient is one the actor may see"
                      (let [others (vec (disj (added-users destinations existing-destinations) (:id actor)))]
                        ;; an admin sees every user, and every user sees itself
                        (or (true? (:is_superuser actor))
                            (empty? others)
                            (let [users  (rec/fetch-each notification.db/users-by-id (conj others (:id actor)))
                                  viewer (recipient-viewer actor (get users (:id actor)))]
                              (u.rec/every-or-failing :hidden
                                                      ;; a user id with no user is judged like a user the actor may not
                                                      ;; see, so the answer does not tell the actor whether the user
                                                      ;; exists
                                                      #(some->> (get users %) (visible-recipient? viewer))
                                                      others)))))

  (recipients-active [recipients-visible]
    "each user the write adds as a recipient is an active user"
    (let [added (vec (added-users destinations existing-destinations))
          users (rec/fetch-each notification.db/users-by-id added)]
      (u.rec/every-or-failing :inactive #(true? (:is_active (get users %))) added)))

  (destinations-have-recipients []
    "each email or Slack destination the write adds or changes has a recipient"
    (let [without (without-recipients destinations existing-destinations)]
      (or (empty? without) {:destinations without})))

  (slack-configured []
    "Slack is configured, when the write adds a Slack target"
    (or (empty? (added-slack destinations existing-destinations))
        (boolean (channel.settings/slack-configured?))))

  (slack-channels-known [slack-configured]
    "each Slack target the write adds is a channel or user Metabase knows"
    (u.rec/every-or-failing :unknown #(some? (channel.settings/find-cached-slack-channel-or-username %))
                            (added-slack destinations existing-destinations))))

(rec/defchecks emails [added-emails]
  rec/checks
  (emails-are-addresses []
    "each raw email address the write adds is an email address"
    (u.rec/every-or-failing :not-addresses u/email? added-emails))

  ^::u.rec/permission
  (email-domains-allowed [emails-are-addresses]
                         "each raw email address the write adds is in a domain the instance allows"
                         (or (empty? added-emails)
                             (disallowed-email-problem (vec (sort added-emails))))))

(def messages
  "Translated messages for the checks of [[delivery]], by check id: each a fn of the check's failure data."
  {::channels-on-file           (fn [_] (tru "Channel not found."))
   ::channel-matches-channel-type (fn [_] (tru "The destination''s channel type does not match its channel."))
   ::slack-allowed              (fn [_] (tru "You can''t send to Slack."))
   ::recipients-visible         (fn [_] (tru "You can''t add one of these recipients."))
   ::recipients-active          (fn [_] (tru "A recipient is not an active user."))
   ::destinations-have-recipients (fn [_] (tru "An email or Slack destination needs at least one recipient."))
   ::slack-configured           (fn [_] (tru "Slack is not configured."))
   ::slack-channels-known       (fn [{:keys [unknown]}] (tru "Unknown Slack channel: {0}" (str/join ", " unknown)))
   ::emails-are-addresses       (fn [{:keys [not-addresses]}] (tru "Not an email address: {0}" (str/join ", " not-addresses)))
   ::email-domains-allowed      (fn [{:keys [message]}] message)})

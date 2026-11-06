(ns metabase.notification.delivery
  "The checks shared by every write that delivers content: the alert write ([[metabase.notification.write]]) and the
  dashboard-subscription write ([[metabase.pulse.write]]). [[delivery]] and [[emails]] are the bundles; each write
  type binds them to its own shape of destinations, recipients and Slack targets."
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [metabase.api.common :as api]
   [metabase.channel.settings :as channel.settings]
   [metabase.models.interface :as mi]
   [metabase.notification.db :as notification.db]
   [metabase.notification.models :as models]
   [metabase.permissions.core :as perms]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.recognitum :as u.rec]
   [recognitum.core :as rec]))

(set! *warn-on-reflection* true)

(defn current-actor
  "The current user as the `actor` of a write."
  []
  {:id           api/*current-user-id*
   :is_superuser (boolean api/*is-superuser?*)})

(defn added
  "The values `f` gives for `new` and not for `existing` (nil on create)."
  [f new existing]
  (set/difference (set (f new)) (set (some-> existing f))))

(defn every-or-failing
  "True when `ok?` holds for every element of `xs`, else `{k failing-elements}`."
  [k ok? xs]
  (let [failing (vec (remove ok? xs))]
    (or (empty? failing) {k failing})))

(rec/defchecks delivery
               [actor added-users added-slack added-channels channel-ids without-recipients]
  rec/checks
  ^::u.rec/permission
  (channels-writable []
                     "the actor may write channels, when the write names a channel that the existing value does not"
                     (or (empty? added-channels) (mi/can-write? :model/Channel)))

  ^::u.rec/not-found
  (channels-on-file [channels-writable]
                    "each channel a destination names by id exists"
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
                        (every-or-failing :hidden
                                          ;; a user id with no user is judged like a user the actor may not see, so the
                                          ;; answer does not tell the actor whether the user exists
                                          #(if-let [user (get users %)]
                                             (models/visible-recipient? actor user)
                                             (true? (:is_superuser actor)))
                                          added)))

  (recipients-active [recipients-visible]
    "each user the write adds as a recipient is an active user"
    (let [added (vec added-users)
          users (rec/fetch-each notification.db/users-by-id added)]
      (every-or-failing :inactive #(true? (:is_active (get users %))) added)))

  (destinations-have-recipients []
    "each email or Slack destination the write adds or changes has a recipient"
    (or (empty? without-recipients) {:destinations (vec without-recipients)}))

  (slack-configured []
    "Slack is configured, when the write adds a Slack target"
    (or (empty? added-slack)
        (boolean (channel.settings/slack-configured?))))

  (slack-channels-known [slack-configured]
    "each Slack target the write adds is a channel or user Metabase knows"
    (every-or-failing :unknown #(some? (channel.settings/find-cached-slack-channel-or-username %)) added-slack)))

(rec/defchecks emails
               [added-emails]
  rec/checks
  (emails-are-addresses []
    "each raw email address the write adds is an email address"
    (let [not-addresses (vec (remove u/email? added-emails))]
      (or (empty? not-addresses) {:not-addresses not-addresses})))

  ^::u.rec/permission
  (email-domains-allowed [emails-are-addresses]
                         "each raw email address the write adds is in a domain the instance allows"
                         (or (empty? added-emails)
                             (models/disallowed-email-problem (vec (sort added-emails))))))

(def messages
  "Translated messages for the checks of [[delivery]], by check id: each a fn of the check's failure data."
  {::channels-on-file           (fn [_] (tru "Channel not found."))
   ::slack-allowed              (fn [_] (tru "You can''t send to Slack."))
   ::recipients-visible         (fn [_] (tru "You can''t add one of these recipients."))
   ::recipients-active          (fn [_] (tru "A recipient is not an active user."))
   ::destinations-have-recipients (fn [_] (tru "An email or Slack destination needs at least one recipient."))
   ::slack-configured           (fn [_] (tru "Slack is not configured."))
   ::slack-channels-known       (fn [{:keys [unknown]}] (tru "Unknown Slack channel: {0}" (str/join ", " unknown)))
   ::emails-are-addresses       (fn [{:keys [not-addresses]}] (tru "Not an email address: {0}" (str/join ", " not-addresses)))
   ::email-domains-allowed      (fn [{:keys [message]}] message)})

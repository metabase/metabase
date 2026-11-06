(ns metabase.pulse.write
  "A user's write of a dashboard subscription. [[SubscriptionWrite]] holds the actor, the stored subscription, and
  the existing subscription (nil on create). Its checks are the actor's rights, and rules on what the write adds that
  later events can make false (Metabase knows a Slack target, a channel has a recipient, the dashboard has a
  parameter). [[ChannelEmailChange]] is a change of the address list of one email channel, which a person makes by
  unsubscribing or by undoing an unsubscribe."
  (:require
   [clojure.set :as set]
   [metabase.collections.models.collection :as collection]
   [metabase.models.interface :as mi]
   [metabase.notification.delivery :as delivery]
   [metabase.notification.models :as models.notification]
   [metabase.permissions.core :as perms]
   [metabase.premium-features.core :as premium-features]
   [metabase.pulse.db :as pulse.db]
   [metabase.pulse.stored :as stored]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.recognitum :as u.rec]
   [recognitum.core :as rec])
  (:import
   (metabase.pulse.stored StoredPulse)))

(set! *warn-on-reflection* true)

;;; ------------------------------------------- What a write adds -------------------------------------------

(defn- channels-of
  [pulse channel-type]
  (filter #(= channel-type (keyword (:channel_type %))) (:channels pulse)))

(defn- recipient-key
  [recipient]
  (or (:id recipient) (:email recipient)))

(defn- user-ids
  [pulse]
  (for [channel (channels-of pulse :email)
        recipient (:recipients channel)
        :when (:id recipient)]
    (:id recipient)))

(defn- raw-emails
  [pulse]
  (for [channel (channels-of pulse :email)
        recipient (:recipients channel)
        :when (and (:email recipient) (not (:id recipient)))]
    (:email recipient)))

(defn- recipient-keys
  [pulse]
  (for [channel (channels-of pulse :email)
        recipient (:recipients channel)]
    (recipient-key recipient)))

(defn- slack-targets
  [pulse]
  (keep #(get-in % [:details :channel]) (channels-of pulse :slack)))

(defn- webhook-channel-ids
  [pulse]
  (keep :channel_id (channels-of pulse :http)))

(defn- card-keys
  [pulse]
  (for [card (:cards pulse)]
    {:id (:id card) :include_csv (boolean (:include_csv card)) :include_xls (boolean (:include_xls card))}))

(defn- parameter-ids
  [pulse]
  (map (comp str :id) (:parameters pulse)))

(defn- channel-key
  [channel]
  [(keyword (:channel_type channel)) (set (map recipient-key (:recipients channel))) (get-in channel [:details :channel])])

(defn- without-recipients
  "The channels of `pulse` that `existing` does not hold with the same recipients, and that are an email channel with
  no recipient or a Slack channel with no Slack target."
  [pulse existing]
  (let [old (into #{} (map channel-key) (:channels existing))]
    (into []
          (comp (remove #(contains? old (channel-key %)))
                (filter (fn [channel]
                          (case (keyword (:channel_type channel))
                            :email (empty? (:recipients channel))
                            :slack (empty? (get-in channel [:details :channel]))
                            false)))
                (map #(select-keys % [:id :channel_type])))
          (:channels pulse))))

(defn- may-use-collection?
  "Whether the current user may write the collection `id`, the root collection when nil."
  [id]
  (if id
    (mi/can-write? :model/Collection id)
    (mi/can-write? collection/root-collection)))

(defn- attachments-readable?
  "Whether the user `user-id` may download the results of `card` for the attachments that `card-key` asks for."
  [card {:keys [include_csv include_xls]} user-id]
  (if (or include_csv include_xls)
    (let [level (perms/download-perms-level (or (:dataset_query card) (pulse.db/card-query (:id card))) user-id)]
      (boolean (and level (not= level :no))))
    true))

(defn- may-subscribe-or-monitor?
  "Whether the current user may subscribe, or holds the monitoring permission."
  []
  (boolean (or (models.notification/may-subscribe?)
               (perms/current-user-has-application-permissions? :monitoring))))

;;; ------------------------------------------- Subscription write -------------------------------------------

(rec/defproven SubscriptionWrite
               [actor stored existing claimed-emails persist?]
  delivery/delivery
  (actor [] actor)
  (added-users [] (delivery/added user-ids (stored/stored->map stored) existing))
  (added-slack [] (delivery/added slack-targets (stored/stored->map stored) existing))
  (added-channels [] (delivery/added webhook-channel-ids (stored/stored->map stored) existing))
  (channel-ids [] (vec (webhook-channel-ids (stored/stored->map stored))))
  (without-recipients [] (without-recipients (stored/stored->map stored) existing))

  delivery/emails
  (added-emails [] (delivery/added raw-emails (stored/stored->map stored) existing))

  rec/checks
  (actor [] (and (map? actor) (pos-int? (:id actor))))
  (stored [] (and (instance? StoredPulse stored) (rec/sealed? stored)))
  (existing [] (or (nil? existing) (map? existing)))
  (claimed-emails [] (map? claimed-emails))
  (persist? [] (boolean? persist?))

  ^::u.rec/permission
  (may-subscribe []
                 "the actor holds the permission to subscribe, or to monitor when the write is an update"
                 (if existing
                   (may-subscribe-or-monitor?)
                   (boolean (models.notification/may-subscribe?))))

  ^::u.rec/permission
  (may-edit [may-subscribe]
            "the actor may edit the existing subscription"
            (or (nil? existing) (boolean (mi/can-write? existing))))

  ^::u.rec/not-found
  (dashboard-on-file []
                     "a new subscription's dashboard exists"
                     (let [id (:dashboard_id (stored/stored->map stored))]
                       (or (some? existing)
                           (not persist?)
                           (nil? id)
                           (some? (rec/fetch pulse.db/dashboards-by-id id)))))

  ^::u.rec/permission
  (dashboard-readable [dashboard-on-file]
                      "the actor can read a new subscription's dashboard"
                      (let [id (:dashboard_id (stored/stored->map stored))]
                        (or (some? existing)
                            (not persist?)
                            (nil? id)
                            (boolean (mi/can-read? (rec/fetch pulse.db/dashboards-by-id id))))))

  ^::u.rec/not-found
  (cards-on-file []
                 "each card the write adds exists"
                 (let [ids   (vec (distinct (map :id (delivery/added card-keys (stored/stored->map stored) existing))))
                       cards (rec/fetch-each pulse.db/cards-by-id ids)]
                   (every? #(some? (get cards %)) ids)))

  ^::u.rec/permission
  (cards-readable [cards-on-file]
                  "the actor can read each card the write adds, and the attachments it asks for"
                  (let [added (vec (delivery/added card-keys (stored/stored->map stored) existing))
                        cards (rec/fetch-each pulse.db/cards-by-id (vec (distinct (map :id added))))]
                    (delivery/every-or-failing :unreadable
                                               #(let [card (get cards (:id %))]
                                                  (and (mi/can-read? card) (attachments-readable? card % (:id actor))))
                                               added)))

  ^::u.rec/permission
  (collection-writable [dashboard-on-file]
                       "the actor may write the collection of a new subscription with no dashboard, and the old and the new collection
                       when an update moves one"
                       (let [pulse (stored/stored->map stored)]
                         (or (not persist?)
                             (some? (:dashboard_id pulse))
                             (if existing
                               (try
                                 (collection/check-allowed-to-change-collection existing (select-keys pulse [:collection_id]))
                                 true
                                 (catch clojure.lang.ExceptionInfo _
                                   false))
                               (may-use-collection? (:collection_id pulse))))))

  (dashboard-unchanged []
    "an update keeps the dashboard of a subscription, and its collection and position when it has a dashboard"
    (let [pulse (stored/stored->map stored)]
      (or (not persist?)
          (nil? existing)
          (and (= (:dashboard_id pulse) (:dashboard_id existing))
               (or (nil? (:dashboard_id pulse))
                   (and (= (:collection_id pulse) (:collection_id existing))
                        (= (:collection_position pulse) (:collection_position existing))))))))

  ^::u.rec/permission
  (recipients-addable []
                      "the actor may add recipients, where advanced permissions ask for the subscription permission"
                      (or (nil? existing)
                          (not (premium-features/enable-advanced-permissions?))
                          (empty? (delivery/added recipient-keys (stored/stored->map stored) existing))
                          (true? (:is_superuser actor))
                          (boolean (perms/current-user-has-application-permissions? :subscription))))

  ^::u.rec/permission
  (claimed-emails-match [delivery/recipients-visible]
                        "the address the request gives for a user is that user's address"
                        (let [ids (vec (keys claimed-emails))]
                          (or (empty? ids)
                              (let [emails (rec/fetch-each pulse.db/user-emails-by-id ids)]
                                (delivery/every-or-failing :mismatched #(= (get claimed-emails %) (get emails %)) ids)))))

  (parameters-need-feature []
    "the write adds subscription parameters only with the dashboard-subscription-filters feature"
    (or (empty? (delivery/added parameter-ids (stored/stored->map stored) existing))
        (boolean (premium-features/enable-dashboard-subscription-filters?))))

  (parameters-known [parameters-need-feature]
    "each parameter the write adds is a parameter of the subscription's dashboard"
    (let [pulse (stored/stored->map stored)
          added (vec (sort (delivery/added parameter-ids pulse existing)))
          id    (:dashboard_id pulse)]
      (or (empty? added)
          (nil? id)
          (let [known (into #{} (map (comp str :id)) (:parameters (rec/fetch pulse.db/dashboards-by-id id)))]
            (or (every? known added)
                {:unknown (vec (remove known added)) :known (vec (sort known))}))))))

;;; ------------------------------------------ Change of an address list ------------------------------------------

(rec/defproven ChannelEmailChange
               [channel-id before after]
  delivery/emails
  (added-emails [] (vec (sort (set/difference (set after) (set before)))))

  rec/checks
  (channel-id [] (pos-int? channel-id))
  (before [] (every? string? before))
  (after [] (every? string? after)))

;;; ---------------------------------------------------- Drafts ----------------------------------------------------

(def messages
  "Translated messages for the checks of [[SubscriptionWrite]], [[ChannelEmailChange]] and the stored subscription
  types, by check id: each a fn of the check's failure data."
  (merge stored/messages
         delivery/messages
         {::cards-on-file              (fn [_] (tru "A question in the subscription was not found."))
          ::cards-readable             (fn [_] (tru "You can''t view one of the subscription''s questions."))
          ::recipients-addable         (fn [_] (tru "Non-admin users without subscription permissions are not allowed to add recipients"))
          ::claimed-emails-match       (fn [{:keys [mismatched]}] (tru "Wrong email address for User {0}." (first mismatched)))
          ::parameters-need-feature    (fn [_] (tru "Filtered subscriptions need the dashboard-subscription-filters feature."))
          ::parameters-known           (fn [{:keys [unknown]}] (tru "The dashboard has no parameter {0}." (first unknown)))
          ::dashboard-unchanged        (fn [_] (tru "A dashboard subscription can''t change its dashboard or its collection."))}))

(defn claimed-emails
  "A map from user id to the email address that `channels`, channels in the API's shape, give for that user."
  [channels]
  (into {}
        (for [channel channels
              {:keys [id email]} (:recipients channel)
              :when (and id email)]
          [id email])))

(defn write-draft
  "A draft of the current user's write of `pulse`, a subscription in the API's shape (see
  [[metabase.pulse.stored/stored-pulse-draft]]), over `existing`, the hydrated existing subscription (nil on create).
  `persist?` is false for a test send. `claimed-emails` is [[claimed-emails]] of the request. The
  stored subscription in the draft is sealed: throws an HTTP error when it fails a check."
  [pulse existing {:keys [persist? claimed-emails]}]
  (assoc (rec/draft SubscriptionWrite)
         ::actor          (delivery/current-actor)
         ::stored         (u.rec/seal-all! (stored/stored-pulse-draft pulse) messages)
         ::existing       existing
         ::claimed-emails (or claimed-emails {})
         ::persist?       persist?))

(defn seal!
  "The sealed value of `draft`, a draft of [[SubscriptionWrite]]. Throws an HTTP error when a check fails."
  [draft]
  (u.rec/seal! draft messages))

(defn report->ex-info
  "The HTTP error for `report`, the failure report of a [[SubscriptionWrite]] draft."
  [report]
  (u.rec/report->ex-info (assoc report :type 'metabase.pulse.write/SubscriptionWrite) messages))

(defn current-user-may-edit?
  "Whether the current user may edit `existing`, a hydrated subscription."
  [existing]
  (boolean (and (may-subscribe-or-monitor?) (mi/can-write? existing))))

(defn stored
  "The stored subscription `write` writes."
  [write]
  (::stored write))

(defn existing
  "The existing subscription `write` replaces, or nil when `write` creates one."
  [write]
  (::existing write))

(defn email-change
  "The sealed [[ChannelEmailChange]] of the channel `channel-id` from the addresses `before` to `after`. Throws an
  HTTP error when a check fails."
  [channel-id before after]
  (u.rec/seal! (assoc (rec/draft ChannelEmailChange)
                      ::channel-id channel-id
                      ::before     (vec before)
                      ::after      (vec after))
               messages))

(defn email-change-channel-id
  "The channel that the [[ChannelEmailChange]] `change` writes."
  [change]
  (::channel-id change))

(defn email-change-after
  "The addresses that the [[ChannelEmailChange]] `change` leaves on its channel."
  [change]
  (::after change))

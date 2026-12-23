(ns metabase.pulse.write
  "A user's write of a dashboard subscription. [[SubscriptionWrite]] holds the actor, the stored subscription, and
  the existing subscription (nil on create). Its checks are the actor's rights, and rules on what the write adds that
  later events can make false (Metabase knows a Slack target, a channel has a recipient, the dashboard has a
  parameter). [[TestSend]] is a send of an unsaved subscription: it has the checks of a write that concern delivery,
  none of a stored subscription's, and the check that the actor can read the dashboard it names.
  [[ChannelEmailChange]] is a change of the address list of one email channel, which a person makes by unsubscribing
  or by undoing an unsubscribe."
  (:require
   [metabase.collections.models.collection :as collection]
   [metabase.models.interface :as mi]
   [metabase.notification.delivery :as delivery]
   [metabase.permissions.core :as perms]
   [metabase.premium-features.core :as premium-features]
   [metabase.pulse.db :as pulse.db]
   [metabase.pulse.stored :as stored]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli.schema :as ms]
   [metabase.util.recognitum :as u.rec]
   [metabase.util.recognitum.malli :as mrec]
   [recognitum.core :as rec]
   [toucan2.core :as t2])
  (:import
   (metabase.pulse.stored StoredPulse)))

(set! *warn-on-reflection* true)

;;; ------------------------------------------- What a write adds -------------------------------------------

(defn destinations
  "The destinations, as [[delivery]] reads them, of the channels of `pulse`. An email channel's recipients are its
  users and raw addresses, a Slack channel's is its Slack target. Only an HTTP channel names a channel for the
  actor's right to use it."
  [pulse]
  (for [{:keys [id channel_type channel_id recipients details]} (:channels pulse)
        :let [channel_type (keyword channel_type)
              email?       (= :email channel_type)
              ;; a send prefers the id of a Slack channel to its name
              slack        (when (= :slack channel_type) (or (:channel_id details) (:channel details)))]]
    {:id           id
     :channel_type channel_type
     :channel-id   channel_id
     :channel-ref  (when (= :http channel_type) channel_id)
     :users        (when email? (keep :id recipients))
     :emails       (when email? (keep #(when-not (:id %) (:email %)) recipients))
     :slack        (when slack [slack])
     :targets      (cond
                     email?      (set (map stored/recipient-key recipients))
                     (seq slack) #{slack}
                     :else       #{})}))

(defn- recipient-keys
  [pulse]
  (->> (:channels pulse)
       (filter #(= :email (:channel_type %)))
       (mapcat :recipients)
       (map stored/recipient-key)))

(defn- card-keys
  [pulse]
  (for [card (:cards pulse)
        ;; placeholder and iframe cards have no card to check
        :when (:id card)]
    {:id (:id card) :include_csv (boolean (:include_csv card)) :include_xls (boolean (:include_xls card))}))

(defn- parameter-ids
  [pulse]
  (map (comp str :id) (:parameters pulse)))

(defn- new-dashboard-id
  "The dashboard of the subscription that `stored` creates, or nil for an update or no dashboard."
  [stored existing]
  (when (nil? existing)
    (:dashboard_id (stored/stored->map stored))))

(defn- claimed-emails
  "A map from user id to the set of the email addresses that `channels`, channels in the API's shape, give for that
  user."
  [channels]
  (reduce (fn [emails {:keys [id email]}]
            (cond-> emails (and id email) (update id (fnil conj #{}) email)))
          {}
          (mapcat :recipients channels)))

(defn- card-download-level
  "The download permission level of the user `user-id` for the results of `card`, a card or a card reference."
  [card user-id]
  (perms/download-perms-level (or (:dataset_query card) (get (pulse.db/card-queries #{(:id card)}) (:id card))) user-id))

(defn- attachments-readable?
  "Whether the user `user-id` may download the results of `card` for the attachments that `card-key` asks for."
  [card {:keys [include_csv include_xls]} user-id]
  (if (or include_csv include_xls)
    (let [level (card-download-level card user-id)]
      (boolean (and level (not= level :no))))
    true))

(defn- may-subscribe-or-monitor?
  "Whether the current user may subscribe, or holds the monitoring permission."
  []
  (boolean (or (delivery/may-subscribe?)
               (perms/current-user-has-application-permissions? :monitoring))))

(defn- may-edit?
  "Whether the current user may edit `subscription`, a subscription row; false for nil."
  [subscription]
  (boolean (some-> subscription (t2/hydrate :can_write) mi/can-write?)))

(defn may-read-dashboard?
  "Whether the current user may read `dashboard`, a dashboard row; false for nil."
  [dashboard]
  (boolean (some-> dashboard (t2/hydrate :can_read) mi/can-read?)))

;;; ------------------------------------------ Checks of what a send reads ------------------------------------------

(rec/defchecks subscription-content
  "Checks of the cards, attachments and parameters that a subscription adds, and of the addresses given for users."
  [actor claimed-emails added-cards added-parameters dashboard-id]
  rec/checks
  ^::u.rec/not-found
  (cards-on-file []
                 "each card the write adds exists"
                 (let [ids   (vec (distinct (map :id added-cards)))
                       cards (rec/fetch-each pulse.db/cards-by-id ids)]
                   (every? #(some? (get cards %)) ids)))

  ^::u.rec/permission
  (claimed-emails-match []
                        "each address the request gives for a user is that user's address"
                        (let [ids (vec (keys claimed-emails))]
                          (or (empty? ids)
                              (let [emails (rec/fetch-each pulse.db/user-emails-by-id ids)]
                                (u.rec/every-or-failing :mismatched #(= (get claimed-emails %) #{(get emails %)}) ids)))))

  ^::u.rec/permission
  (cards-readable [cards-on-file]
                  "the actor can read each card the write adds, and the attachments it asks for"
                  (let [added    (vec added-cards)
                        cards    (rec/fetch-each pulse.db/cards-by-id (vec (distinct (map :id added))))
                        readable (into #{} (map :id) (mi/readable (vals cards)))]
                    (u.rec/every-or-failing :unreadable
                                            #(and (contains? readable (:id %))
                                                  (attachments-readable? (get cards (:id %)) % (:id actor)))
                                            added)))

  (parameters-need-feature []
    "the write adds subscription parameters only with the dashboard-subscription-filters feature"
    (or (empty? added-parameters)
        (boolean (premium-features/enable-dashboard-subscription-filters?))))

  (parameters-known [parameters-need-feature]
    "each parameter the write adds is a parameter of the subscription's dashboard"
    (let [added (vec (sort added-parameters))]
      (or (empty? added)
          (nil? dashboard-id)
          (let [known (into #{} (map (comp str :id)) (:parameters (rec/fetch pulse.db/dashboard-rows-by-id dashboard-id)))]
            (or (every? known added)
                {:unknown (vec (remove known added)) :known (vec (sort known))}))))))

;;; ------------------------------------------- Subscription write -------------------------------------------

(rec/defproven SubscriptionWrite [actor stored existing claimed-emails]
  delivery/acting
  (actor [] actor)

  delivery/delivery
  (actor [] actor)
  (destinations [] (destinations (stored/stored->map stored)))
  (existing-destinations [] (some-> existing destinations))

  delivery/emails
  (added-emails [] (delivery/added-emails (destinations (stored/stored->map stored)) (some-> existing destinations)))

  subscription-content
  (actor [] actor)
  (claimed-emails [] claimed-emails)
  (added-cards [] (delivery/added card-keys (stored/stored->map stored) existing))
  (added-parameters [] (delivery/added parameter-ids (stored/stored->map stored) existing))
  (dashboard-id [] (:dashboard_id (stored/stored->map stored)))

  rec/checks
  (actor [] (and (map? actor) (pos-int? (:id actor))))
  (stored [] (instance? StoredPulse stored))
  (existing [] (or (nil? existing) (map? existing)))
  (claimed-emails [] (map? claimed-emails))

  ^::u.rec/permission
  (may-subscribe []
                 "the actor holds the permission to subscribe, or to monitor when the write is an update"
                 (if existing
                   (may-subscribe-or-monitor?)
                   (boolean (delivery/may-subscribe?))))

  ^::u.rec/permission
  (may-edit [may-subscribe]
            "the actor may edit the existing subscription"
            (or (nil? existing) (may-edit? existing)))

  ^::u.rec/not-found
  (dashboard-on-file []
                     "a new subscription's dashboard exists"
                     (let [id (new-dashboard-id stored existing)]
                       (or (nil? id) (some? (rec/fetch pulse.db/dashboard-rows-by-id id)))))

  ^::u.rec/permission
  (dashboard-readable [dashboard-on-file]
                      "the actor can read a new subscription's dashboard"
                      (let [id (new-dashboard-id stored existing)]
                        (or (nil? id) (may-read-dashboard? (rec/fetch pulse.db/dashboard-rows-by-id id)))))

  ^::u.rec/permission
  (collection-writable [dashboard-on-file]
                       "the actor may write the collection of a new subscription with no dashboard, and the old and the new collection when an update moves one"
                       (let [{:keys [collection_id dashboard_id] :as pulse} (stored/stored->map stored)]
                         (or (some? dashboard_id)
                             (if existing
                               (collection/can-move? existing (select-keys pulse [:collection_id]))
                               (collection/can-write-collection-or-root? collection_id {:root-namespace nil})))))

  (in-dashboard-collection [dashboard-readable]
    "a new dashboard subscription has no collection position, and no collection but its dashboard's"
    (let [id                                         (new-dashboard-id stored existing)
          {:keys [collection_id collection_position]} (stored/stored->map stored)]
      (cond
        (nil? id)                   true
        (some? collection_position) {:collection_position collection_position}
        (nil? collection_id)        true
        :else                       (let [dashboard-collection-id (:collection_id (rec/fetch pulse.db/dashboard-rows-by-id id))]
                                      (or (= collection_id dashboard-collection-id)
                                          {:collection-id collection_id :dashboard-collection-id dashboard-collection-id})))))

  (dashboard-unchanged []
    "an update keeps the dashboard of a subscription, and its collection and position when it has a dashboard"
    (let [pulse (stored/stored->map stored)]
      (or (nil? existing)
          (and (= (:dashboard_id pulse) (:dashboard_id existing))
               (or (nil? (:dashboard_id pulse))
                   (and (= (:collection_id pulse) (:collection_id existing))
                        (= (:collection_position pulse) (:collection_position existing))))))))

  (channels-keep-type-and-webhook []
    "an update keeps the type and the webhook of each channel it keeps"
    (let [kind    (juxt (comp keyword :channel_type) :channel_id)
          before  (into {} (map (juxt :id kind)) (:channels existing))
          changed (vec (for [{:keys [id] :as channel} (:channels (stored/stored->map stored))
                             :when (and (contains? before id) (not= (before id) (kind channel)))]
                         id))]
      (or (empty? changed) {:changed changed})))

  ^::u.rec/permission
  (recipients-addable []
                      "the actor may add recipients, where advanced permissions ask for the subscription permission"
                      (or (nil? existing)
                          (not (premium-features/enable-advanced-permissions?))
                          (empty? (delivery/added recipient-keys (stored/stored->map stored) existing))
                          (true? (:is_superuser actor))
                          (boolean (perms/current-user-has-application-permissions? :subscription)))))

(def messages
  "Translated messages for the checks of [[SubscriptionWrite]], [[TestSend]], [[ChannelEmailChange]] and the stored
  subscription types, by check id: each a fn of the check's failure data."
  (merge stored/messages
         delivery/messages
         {::cards-on-file                  (fn [_] (tru "A question in the subscription was not found."))
          ::cards-readable                 (fn [_] (tru "You can''t view one of the subscription''s questions."))
          ::recipients-addable             (fn [_] (tru "Non-admin users without subscription permissions are not allowed to add recipients"))
          ::claimed-emails-match           (fn [{:keys [mismatched]}] (tru "Wrong email address for User {0}." (str (first mismatched))))
          ::parameters-need-feature        (fn [_] (tru "Filtered subscriptions need the dashboard-subscription-filters feature."))
          ::parameters-known               (fn [{:keys [unknown]}] (tru "The dashboard has no parameter {0}." (first unknown)))
          ::dashboard-unchanged            (fn [_] (tru "A dashboard subscription can''t change its dashboard or its collection."))
          ::channels-keep-type-and-webhook (fn [_] (tru "A destination can''t change its type or its webhook: remove it and add a new one."))
          ::in-dashboard-collection        (fn [{:keys [collection-id dashboard-collection-id] :as data}]
                                             (if (contains? data :collection_position)
                                               (tru "A dashboard subscription cannot have a collection position.")
                                               (tru "Mismatch detected between Dashboard''s `collection_id` ({0}) and `collection_id` ({1})"
                                                    dashboard-collection-id
                                                    collection-id)))}))

(defn write-draft
  "A draft of `actor`'s write of `pulse`, a subscription in the API's shape (see
  [[metabase.pulse.stored/stored-pulse-draft]]), over `existing`, the hydrated existing subscription (nil on create).
  `request-channels` are the channels the request gives, whose addresses for users are checked against the users' own.
  The stored subscription in the draft is sealed: throws an HTTP error when it fails a check."
  [actor pulse existing request-channels]
  (assoc (rec/draft SubscriptionWrite)
         ::actor          actor
         ::stored         (u.rec/seal! (stored/stored-pulse-draft pulse) messages)
         ::existing       existing
         ::claimed-emails (claimed-emails request-channels)))

(defn seal!
  "The sealed value of `draft`, a draft of [[SubscriptionWrite]] or [[TestSend]]. Throws an HTTP error when a check
  fails."
  [draft]
  (u.rec/seal! draft messages))

(defn report->ex-info
  "The HTTP error for `report`, the failure report of a [[SubscriptionWrite]] draft."
  [report]
  (u.rec/report->ex-info SubscriptionWrite report messages))

(defn current-user-may-edit?
  "Whether the current user may edit `existing`, a hydrated subscription."
  [existing]
  (and (may-subscribe-or-monitor?) (may-edit? existing)))

(defn stored
  "The stored subscription `write` writes."
  [write]
  (::stored write))

(defn existing
  "The existing subscription `write` replaces, or nil when `write` creates one."
  [write]
  (::existing write))

(defn check-existing!
  "Throws a 500 unless `write`, a [[SubscriptionWrite]], has an existing subscription iff `existing?`."
  [write existing?]
  (when-not (= existing? (some? (existing write)))
    (throw (ex-info (if existing?
                      "Expected a write of an existing subscription, not of a new one"
                      "Expected a write of a new subscription, not of an existing one")
                    {:status-code 500}))))

;;; ------------------------------------------------ Test send ------------------------------------------------

(rec/defproven TestSend [actor pulse]
  delivery/acting
  (actor [] actor)

  delivery/delivery
  (actor [] actor)
  (destinations [] (destinations pulse))
  (existing-destinations [] nil)

  delivery/emails
  (added-emails [] (delivery/added-emails (destinations pulse) nil))

  subscription-content
  (actor [] actor)
  (claimed-emails [] (claimed-emails (:channels pulse)))
  (added-cards [] (set (card-keys pulse)))
  (added-parameters [] (set (parameter-ids pulse)))
  (dashboard-id [] (:dashboard_id pulse))

  rec/checks
  (actor [] (and (map? actor) (pos-int? (:id actor))))
  (pulse [] (map? pulse))

  ;; a sent subscription with an id signs its unsubscribe link for the saved subscription of that id
  (unsaved [pulse]
    "the subscription has no id: it is not a saved one"
    (nil? (:id pulse)))

  ^::u.rec/permission
  (may-subscribe []
                 "the actor holds the permission to subscribe"
                 (boolean (delivery/may-subscribe?)))

  ;; the email renders the whole dashboard: its name, description, text cards, headings and tab names
  ^::u.rec/permission
  (dashboard-readable [may-subscribe]
                      "the actor can read the dashboard that `:dashboard_id` names; an id that names none fails alike"
                      (let [id (:dashboard_id pulse)]
                        (or (nil? id) (may-read-dashboard? (rec/fetch pulse.db/dashboard-rows-by-id id))))))

(defn test-draft
  "A draft of `actor`'s [[TestSend]] of `pulse`, a subscription in the API's shape. Cards without an id (placeholder
  and iframe cards) have no card to check."
  [actor pulse]
  (assoc (rec/draft TestSend)
         ::actor actor
         ::pulse pulse))

(defn tested-pulse
  "The subscription that the [[TestSend]] `send` sends."
  [send]
  (::pulse send))

;;; ------------------------------------------ Change of an address list ------------------------------------------

(rec/defproven ChannelEmailChange [channel-id before after]
  delivery/emails
  (added-emails [] (vec (sort (delivery/added identity after before))))

  rec/checks
  (channel-id [] (pos-int? channel-id))
  (before [] (every? string? before))
  (after [] (every? string? after)))

(defn email-change
  "The sealed [[ChannelEmailChange]] of the channel `channel-id` from the addresses `before` to `after`. Throws an
  HTTP error when a check fails."
  [channel-id before after]
  (u.rec/seal! (assoc (rec/draft ChannelEmailChange)
                      ::channel-id channel-id
                      ::before     (vec before)
                      ::after      (vec after))
               messages))

;;; ---------------------------------------------- Status changes ----------------------------------------------

(mrec/defproven PulseStatusChanges [updates :- [:sequential [:or
                                                             [:map {:closed true}
                                                              [:id       ms/PositiveInt]
                                                              [:archived :boolean]]
                                                             [:map {:closed true}
                                                              [:id                  ms/PositiveInt]
                                                              [:collection_position [:maybe ms/PositiveInt]]]]]
                                    opts    :- :metabase.events.schema/write-opts])

(defn status-changes
  "The sealed [[PulseStatusChanges]] of `updates`, each the `:id` of a Pulse with its new `:archived` or its new
  `:collection_position` and nothing else, written with the event options `opts`. Throws when an update holds another
  column."
  [updates opts]
  (u.rec/seal! (assoc (rec/draft PulseStatusChanges) ::updates (vec updates) ::opts opts)
               (u.rec/shape-messages [PulseStatusChanges])))

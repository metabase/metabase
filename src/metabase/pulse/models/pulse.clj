(ns metabase.pulse.models.pulse
  "Notifications are ways to deliver the results of Questions to users without going through the normal Metabase UI. At
  the time of this writing, there are two delivery mechanisms for Notifications -- email and Slack notifications;
  these destinations are known as 'Channels'. Notifications themselves are further divided into two categories --
  'Pulses', which are sent at specified intervals, and 'Alerts', which are sent when certain conditions are met (such
  as a query returning results).

  Because 'Pulses' were originally the only type of Notification, this name is still used for the model itself, and in
  some of the functions below. To keep things clear, try to make sure you use the term 'Notification' for things that
  work with either type.

  One more thing to keep in mind: this code is pretty old and doesn't follow the code patterns used in the other
  Metabase models. There is a plethora of CRUD functions for working with Pulses that IMO aren't really needed (e.g.
  functions for fetching a specific Pulse). At some point in the future, we can clean this namespace up and bring the
  code in line with the rest of the codebase, but for the time being, it probably makes sense to follow the existing
  patterns in this namespace rather than further confuse things.

  Legacy note: Currently Pulses are associated with a dashboard, but this is not always the case since there are legacy
  pulses that are a collection of cards, not dashboard."
  (:require
   [clojure.string :as str]
   [medley.core :as m]
   [metabase.api.common :as api]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.audit-app.core :as audit]
   [metabase.change-log.core :as change-log]
   [metabase.collection-items.spec :as collection-items]
   [metabase.collections.models.collection :as collection]
   [metabase.eid-translation.spec :as eid-translation]
   [metabase.events.core :as events]
   [metabase.lib.core :as lib]
   [metabase.models.interface :as mi]
   [metabase.notification.recipients :as notification.recipients]
   [metabase.parameters.schema :as parameters.schema]
   [metabase.permissions.core :as perms]
   [metabase.pulse.audit :as pulse.audit]
   [metabase.pulse.collection-items :as pulse.collection-items]
   [metabase.pulse.db :as pulse.db]
   [metabase.pulse.schema :as pulse.schema]
   [metabase.pulse.write :as pulse.write]
   [metabase.util :as u]
   [metabase.util.i18n :refer [deferred-tru tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

;;; ------------------------------------------------------- Setup ----------------------------------------------------------

(methodical/defmethod t2/table-name :model/Pulse [_model] :pulse)
(methodical/defmethod t2/model-for-automagic-hydration [:default :pulse]  [_original-model _k] :model/Pulse)

(doto :model/Pulse
  (derive :metabase/model)
  (derive :hook/timestamped?)
  (derive :hook/entity-id)
  (derive :hook/events))

(def ^:private transform-pulse-parameters
  "Toucan 2 transform for a Pulse's `:parameters`, normalized like a Dashboard's but with each `:type` optional."
  {:in  (comp mi/json-in #(lib/normalize ::parameters.schema/parameters-with-optional-types %))
   :out (comp (mi/catch-normalization-exceptions #(lib/normalize ::parameters.schema/parameters-with-optional-types %))
              mi/json-out-with-keywordization)})

(t2/deftransforms :model/Pulse
  {:parameters transform-pulse-parameters})

;;; ------------------------------------------------------- Hooks ----------------------------------------------------------

(defn- check-no-alert-columns
  "Throws a 400 when `pulse`, as an update leaves it beside its stored columns, is a dashboard subscription with a
  column of an alert."
  [{:keys [dashboard_id alert_condition alert_first_only alert_above_goal]}]
  (when (and dashboard_id (some some? [alert_condition alert_first_only alert_above_goal]))
    (throw (ex-info (tru "A dashboard subscription cannot have the columns of an alert.")
                    {:status-code 400}))))

(defn- new-pulse
  "`pulse`, a row an INSERT writes, without its nil columns, with the defaults of a Pulse, and filed in the Collection
  of its Dashboard when it is a dashboard subscription."
  [{:keys [dashboard_id] :as pulse}]
  (merge {:parameters []}
         (into {} (filter (comp some? val)) pulse)
         {:collection_id (if dashboard_id
                           (pulse.db/dashboard-collection-id dashboard_id)
                           (:collection_id pulse))}))

(t2/define-before-insert :model/Pulse
  [pulse]
  (u/prog1 (new-pulse pulse)
    (collection/check-collection-for :model/Pulse <>)))

(t2/define-before-update :model/Pulse
  [pulse]
  (let [changes (t2/changes pulse)]
    (when (contains? changes :collection_id)
      (collection/check-collection-for :model/Pulse pulse))
    (when (some #(contains? changes %) [:dashboard_id :alert_condition :alert_first_only :alert_above_goal])
      (check-no-alert-columns pulse))
    (when (contains? changes :archived)
      (pulse.db/set-pulse-channels-enabled! (u/the-id pulse) (not (:archived changes))))
    (cond-> pulse
      (contains? changes :archived) (assoc :archived_directly (mi/archived-directly pulse #(collection/archived? (:collection_id pulse)))))))

(t2/define-before-delete :model/Pulse
  [pulse]
  ;; to trigger deleting the scheduled jobs
  (pulse.db/delete-pulse-channels-for-pulse! (u/the-id pulse)))

;;; ---------------------------------------------------- Permissions -----------------------------------------------------

(defn is-alert?
  "Whether `notification` is an Alert (as opposed to a regular Pulse)."
  [notification]
  (boolean (:alert_condition notification)))

;;; Permissions to read or write an *Alert* are the same as those of its 'parent' *Card*. For all intents and purposes,
;;; an Alert cannot be put into a Collection.
;;;
;;; Permissions to read a *Dashboard Subscription* are more complex. A non-admin can read a Dashboard Subscription if
;;; they have read access to its parent *Collection*, and they are a creator or recipient of the subscription. A
;;; non-admin can write a Dashboard Subscription only if they are its creator. (Admins have full read and write
;;; permissions for all objects.) These checks are handled by the `can-read?` and `can-write?` methods below.

(defn- alert-cards
  "A map from the id of each of `alerts` to its Card, the Cards of those without one fetched together."
  [alerts]
  (let [missing (into [] (remove :card) alerts)]
    (into (into {} (keep #(when (:card %) [(:id %) (:card %)])) alerts)
          (map (fn [alert]
                 [(:id alert)
                  (or (first (:cards alert))
                      (throw (Exception. (tru "Invalid Alert: Alert does not have a Card associated with it"))))]))
          (when (seq missing) (t2/hydrate missing :cards)))))

(defn- check-collection-key
  "Throws a 500 unless `owner`, a Pulse or the Card of an Alert, has the `:collection_id` its permission checks read."
  [owner]
  (api/check-500 (contains? owner :collection_id) "No :collection_id is set for the Collection check of a Pulse."))

(defn- collection-ids-permitting
  "The ids among `collection-ids` of the Collections the current user has `permission` on, from one permission query."
  [collection-ids permission]
  (when (seq collection-ids)
    (let [permissions (perms/collection-permissions-for-user (api/current-user-info) (vec (distinct collection-ids))
                                                             {:root-namespace nil})]
      (into #{}
            (filter #(perms/collection-permission-at-least? (get permissions %) permission))
            (keys permissions)))))

(defn- collection-permits?
  "Whether the current user has `permission` on the Collection of `notification`: its Card's for an Alert, its own
  otherwise."
  [notification permission]
  (let [owner (if (is-alert? notification) (get (alert-cards [notification]) (:id notification)) notification)]
    (check-collection-key owner)
    (contains? (collection-ids-permitting [(:collection_id owner)] permission) (:collection_id owner))))

(defn- current-user-is-creator?
  [notification]
  (= api/*current-user-id* (:creator_id notification)))

(defn- recipient-pulse-ids
  "The ids among `pulses` of those the current user is a recipient of, their channels and recipients fetched together."
  [pulses]
  (into #{}
        (comp (filter (fn [pulse]
                        (some (fn [{:keys [recipients]}] (some #(= api/*current-user-id* (:id %)) recipients))
                              (:channels pulse))))
              (map :id))
        (when (seq pulses) (t2/hydrate (vec pulses) [:channels :recipients]))))

(methodical/defmethod t2/batched-hydrate [:model/Pulse :can_read]
  "Whether the current user reads each of `pulses`: an Alert as its Card, a Dashboard Subscription as its creator or
  recipient, answered together."
  [_model _k pulses]
  (let [rows          (remove nil? pulses)
        alerts        (filter is-alert? rows)
        cards         (alert-cards alerts)
        _             (run! check-collection-key (vals cards))
        readable      (collection-ids-permitting (map :collection_id (vals cards)) :read)
        candidates    (when-not api/*is-superuser?*
                        (remove #(or (is-alert? %) (current-user-is-creator? %)) rows))
        recipient-ids (recipient-pulse-ids candidates)]
    (for [pulse pulses]
      (when pulse
        (vary-meta pulse assoc :can_read
                   (boolean
                    (if (is-alert? pulse)
                      (contains? readable (:collection_id (get cards (:id pulse))))
                      (or api/*is-superuser?*
                          (current-user-is-creator? pulse)
                          (contains? recipient-ids (:id pulse))))))))))

;; Non-admins should be able to create subscriptions, and update subscriptions that they created, but not edit anyone
;; else's subscriptions (except for unsubscribing themselves, which uses a custom API).
(methodical/defmethod t2/batched-hydrate [:model/Pulse :can_write]
  "Whether the current user writes each of `pulses`: an Alert as the content of its Card's Collection, a Dashboard
  Subscription as its creator, answered together."
  [_model _k pulses]
  (let [rows          (remove nil? pulses)
        cards         (alert-cards (filter is-alert? rows))
        _             (run! check-collection-key (vals cards))
        writable      (collection/content-writable-collection-ids (map :collection_id (vals cards))
                                                                  {:root-namespace nil, :audit-rules? false})
        subscriptions (when-not api/*is-superuser?* (remove is-alert? rows))
        _             (run! check-collection-key subscriptions)
        readable      (collection-ids-permitting (map :collection_id subscriptions) :read)]
    (for [pulse pulses]
      (when pulse
        (assoc pulse :can_write
               (boolean
                (if (is-alert? pulse)
                  (contains? writable (:collection_id (get cards (:id pulse))))
                  (or api/*is-superuser?*
                      (and (contains? readable (:collection_id pulse))
                           (current-user-is-creator? pulse))))))))))

;;; ---------------------------------------------------- Schemas -----------------------------------------------------

(def AlertConditions
  "Schema for valid values of `:alert_condition` for Alerts."
  [:enum "rows" "goal"])

(def CardBase
  "Schema for the map we use to internally represent the base elements of a Card used for Notifications. id is not
  required since the card may be a placeholder."
  (mu/with-api-error-message
   [:map {:closed true}
    [:include_csv                        ms/BooleanValue]
    [:include_xls                        ms/BooleanValue]
    [:format_rows       {:optional true} [:maybe ms/BooleanValue]]
    [:pivot_results     {:optional true} [:maybe ms/BooleanValue]]
    [:dashboard_card_id {:optional true} [:maybe ms/PositiveInt]]]
   (deferred-tru "value must be a map with the keys `{0}`, `{1}`, and `{2}`." "include_csv" "include_xls" "dashboard_card_id")))

(def CardRef
  "Schema for the map we use to internally represent the fact that a Card is in a Notification and the details about its
  presence there."
  (mu/with-api-error-message
   [:merge CardBase
    [:map
     [:id ms/PositiveInt]]]
   (deferred-tru "value must be a map with the keys `{0}`, `{1}`, `{2}`, and `{3}`." "id" "include_csv" "include_xls" "dashboard_card_id")))

(def HybridPulseCard
  "This schema represents the cards that are included in a pulse. This is the data from the `PulseCard` and some
  additional information used by the UI to display it from `Card`. This is a superset of `CardRef` and is coercible to
  a `CardRef`"
  (mu/with-api-error-message
   [:merge CardRef
    [:map
     [:name               [:maybe string?]]
     [:description        [:maybe string?]]
     [:display            [:maybe ms/KeywordOrString]]
     [:collection_id      [:maybe ms/PositiveInt]]
     [:dashboard_id       [:maybe ms/PositiveInt]]
     [:parameter_mappings [:maybe ::parameters.schema/parameter-mappings]]
     [:pulse_id           {:optional true} [:maybe ms/PositiveInt]]]]
   (deferred-tru "value must be a map with the following keys `({0})`"
                 (str/join ", " ["collection_id" "description" "display" "id" "include_csv" "include_xls" "name"
                                 "dashboard_id" "parameter_mappings"]))))

(def CoercibleToCardRef
  "Schema for functions accepting either a `HybridPulseCard`, `CardRef`, or `CardBase`."
  [:or HybridPulseCard CardRef CardBase])

(def ^:private NotificationOrId
  "A Pulse id, or a Pulse row."
  [:or ms/PositiveInt ::pulse.schema/pulse])

;;; --------------------------------------------------- Hydration ----------------------------------------------------

(methodical/defmethod t2/batched-hydrate [:default :channels]
  [_model k pulses]
  (mi/instances-with-hydrated-data
   pulses k
   #(group-by :pulse_id (pulse.db/pulse-channels-for-pulses (map :id pulses)))
   :id
   {:default []}))

(mu/defn- cards* :- [:sequential HybridPulseCard]
  "The non-archived Cards of the Pulses with `pulse-ids`."
  [pulse-ids :- [:sequential ms/PositiveInt]]
  (pulse.db/pulse-cards-for-pulses pulse-ids))

(methodical/defmethod t2/batched-hydrate [:model/Pulse :cards]
  [_model k pulses]
  (mi/instances-with-hydrated-data
   pulses k
   #(update-vals (group-by :pulse_id (cards* (map :id pulses)))
                 (fn [cards] (map (fn [card] (dissoc card :pulse_id)) cards)))
   :id
   {:default []}))

;;; ---------------------------------------- Notification Fetching Helper Fns ----------------------------------------

(mu/defn hydrate-notification :- (ms/InstanceOf :model/Pulse)
  "Hydrate Pulse or Alert with the Fields needed for sending it."
  [notification :- (ms/InstanceOf :model/Pulse)]
  (-> notification
      (t2/hydrate :creator :cards [:channels :recipients])
      (m/dissoc-in [:details :emails])))

(mu/defn- notification->pulse :- (ms/InstanceOf :model/Pulse)
  "Take a generic `Notification`, and put it in the standard Pulse format the frontend expects. This really just
  consists of removing associated `Alert` columns."
  [notification :- (ms/InstanceOf :model/Pulse)]
  (dissoc notification :alert_condition :alert_above_goal :alert_first_only))

;; TODO - do we really need this function? Why can't we just use `t2/select` and `hydrate` like we do for everything
;; else?  (#40016)
(mu/defn retrieve-pulse :- [:maybe (ms/InstanceOf :model/Pulse)]
  "Fetch a single *Pulse*, and hydrate it with a set of 'standard' hydrations; remove Alert columns, since this is a
  *Pulse* and they will all be unset."
  [pulse-or-id :- NotificationOrId]
  (some-> (pulse.db/pulse (u/the-id pulse-or-id))
          hydrate-notification
          notification->pulse))

(mu/defn retrieve-notification :- [:maybe (ms/InstanceOf :model/Pulse)]
  "Fetch an Alert or Pulse, and do the 'standard' hydrations, adding `:channels` with `:recipients`, `:creator`, and
  `:cards`."
  [notification-or-id :- NotificationOrId
   & additional-conditions :- [:* [:or :keyword :boolean :nil]]]
  {:pre [(even? (count additional-conditions))]}
  (let [id   (u/the-id notification-or-id)
        opts (apply hash-map additional-conditions)]
    (some-> (cond
              (contains? opts :alert_condition) (pulse.db/unarchived-non-alert-pulse id)
              (contains? opts :archived)        (pulse.db/unarchived-pulse id)
              :else                             (pulse.db/pulse id))
            hydrate-notification)))

(mu/defn- notification->alert :- (ms/InstanceOf :model/Pulse)
  "Take a generic `Notification` and put it in the standard `Alert` format the frontend expects. This really just
  consists of collapsing `:cards` into a `:card` key with whatever the first Card is."
  [notification :- (ms/InstanceOf :model/Pulse)]
  (-> notification
      (assoc :card (first (:cards notification)))
      (dissoc :cards)
      ;; TODO (Kelvin 2025-12-19) Remove this once we support alerts on modular embedding,
      ;; as we only currently have `disable_links` column on Subscriptions.
      (dissoc :disable_links)
      (dissoc :archived_directly)))

(mu/defn retrieve-alert :- [:maybe (ms/InstanceOf :model/Pulse)]
  "Fetch a single Alert by its `id` value, do the standard hydrations, and put it in the standard `Alert` format."
  [alert-or-id :- NotificationOrId]
  (some-> (pulse.db/alert (u/the-id alert-or-id))
          hydrate-notification
          notification->alert))

(def ^:private RetrievePulsesOpts
  [:map {:closed true}
   [:archived?    {:optional true} [:maybe :boolean]]
   [:dashboard-id {:optional true} [:maybe ms/PositiveInt]]
   [:user-id      {:optional true} [:maybe ms/PositiveInt]]])

(mu/defn retrieve-pulses :- [:sequential (ms/InstanceOf :model/Pulse)]
  "Fetch all `Pulses`. When `user-id` is included, only fetches `Pulses` for which the provided user is the creator
  or a recipient."
  [{:keys [archived? dashboard-id user-id]
    :or   {archived? false}} :- RetrievePulsesOpts]
  (for [pulse (pulse.db/pulses archived? dashboard-id user-id)]
    (-> pulse
        (dissoc :lower-name)
        hydrate-notification
        notification->pulse)))

(defn- with-every-user
  "`destination`, the destination of `channel` as [[pulse.write/destinations]] gives it, with `:users` the ids of
  every user recipient of `channel`, whatever its type."
  [destination channel]
  (assoc destination :users (keep :id (:recipients channel))))

(defn- read-destinations
  "The destinations of `pulse`, hydrated, under which a read judges its recipients: every stored user recipient of
  every channel is among the `:users`."
  [pulse]
  (mapv with-every-user (pulse.write/destinations pulse) (:channels pulse)))

(defn- hidden-user-id-sets
  "For each of `pulses`, hydrated, the set of ids of its user recipients that `viewer`, a value of
  [[metabase.notification.models/current-viewer]], may not see, as the write's check `recipients-visible` judges
  them. Throws when the check cannot decide."
  [viewer pulses]
  (notification.recipients/hidden-user-ids viewer (map read-destinations pulses)))

(defn hidden-user-ids
  "The set of ids of the user recipients of `pulse`, hydrated, that [[maybe-filter-pulses-recipients]] removes for
  `viewer`. Throws when the check cannot decide."
  [viewer pulse]
  (first (hidden-user-id-sets viewer [pulse])))

(defn- shown-channel
  "`channel` with its `:recipients` reduced to those whose `:id` is not in `hidden`, as plain maps."
  [hidden channel]
  (assoc channel :recipients (into [] (comp (remove (comp hidden :id)) (map #(into {} %))) (:recipients channel))))

(defn- shown-pulse
  "`pulse` with the [[shown-channel]] of each of its channels."
  [pulse hidden]
  (assoc pulse :channels (mapv (partial shown-channel hidden) (:channels pulse))))

(defn maybe-filter-pulses-recipients
  "`pulses`, hydrated, with the user recipients removed that `viewer`, a value of
  [[metabase.notification.models/current-viewer]], may not see, as the write's check `recipients-visible` judges
  them, on a channel of any type, and every other recipient a plain map. Recipients that are plain email addresses
  stay. This is the one way to put the recipients of a subscription into a response: a response that holds a user row
  among a channel's `:recipients` is a 500. Throws when the check cannot decide."
  [viewer pulses]
  (mapv shown-pulse pulses (hidden-user-id-sets viewer pulses)))

(defn maybe-filter-pulse-recipients
  "[[maybe-filter-pulses-recipients]] for a single pulse."
  [viewer pulse]
  (first (maybe-filter-pulses-recipients viewer [pulse])))

(defn maybe-strip-sensitive-metadata
  "If the current user does not have collection read permissions for the pulse, but can still read the pulse due to
  being the creator or a recipient, we return it with some metadata removed."
  [pulse]
  (if (collection-permits? pulse :read)
    pulse
    (-> (dissoc pulse :cards)
        (update :channels
                (fn [channels]
                  (map #(dissoc % :recipients) channels))))))

(mu/defn card->ref :- CardRef
  "Create a card reference from a card or id"
  [card :- [:or CoercibleToCardRef :metabase.queries.schema/card]]
  {:id                (u/the-id card)
   :include_csv       (get card :include_csv false)
   :include_xls       (get card :include_xls false)
   :format_rows       (get card :format_rows true)
   :pivot_results     (get card :pivot_results false)
   :dashboard_card_id (get card :dashboard_card_id nil)})

;;; ------------------------------------------ Other Persistence Functions -------------------------------------------

(defn archive-pulse!
  "Archive the Pulse with `pulse-id`, and return the Pulse."
  [pulse-id]
  (events/with-batched-events
    (pulse.db/archive-pulse! pulse-id))
  (retrieve-pulse pulse-id))

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod events/spec :model/Pulse
  [_model]
  {:create :event/pulse-create
   :update :event/pulse-update
   :delete :event/pulse-delete})

(defmethod app-db-copy/spec :model/Pulse [_model]
  {:skip? false})

(defmethod change-log/spec :model/Pulse [_model]
  {:track [:creator_id :name :skip_if_empty :alert_condition :alert_first_only :alert_above_goal :collection_id
           :collection_position :archived :dashboard_id :parameters :entity_id :disable_links :archived_directly]
   :skip  []})

(defmethod audit/spec :model/Pulse [_model]
  {:track          []
   :track-redacted [:alert_above_goal :alert_condition :alert_first_only :archived :archived_directly :collection_id
                    :creator_id :dashboard_id :disable_links :name :parameters :skip_if_empty]
   :skip           [:collection_position :entity_id]
   :details        pulse.audit/details
   :state          pulse.audit/state
   :topics         {:create pulse.audit/create-topic
                    :update :subscription-update}})

(defmethod collection-items/spec :model/Pulse [_model]
  {"pulse" {:rank    2
            :items   pulse.db/collection-pulse-items
            :hydrate pulse.collection-items/hydrate}})

(defmethod eid-translation/spec :model/Pulse [_model]
  {:names [:pulse]})

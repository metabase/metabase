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
   [metabase.collections.models.collection :as collection]
   [metabase.events.core :as events]
   [metabase.lib.core :as lib]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.interface :as mi]
   [metabase.notification.models :as models.notification]
   [metabase.parameters.schema :as parameters.schema]
   [metabase.permissions.core :as perms]
   [metabase.pulse.db :as pulse.db]
   [metabase.pulse.schema :as pulse.schema]
   [metabase.util :as u]
   [metabase.util.i18n :refer [deferred-tru tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

;;; ----------------------------------------------- Entity & Lifecycle -----------------------------------------------

(methodical/defmethod t2/table-name :model/Pulse [_model] :pulse)
(methodical/defmethod t2/model-for-automagic-hydration [:default :pulse]  [_original-model _k] :model/Pulse)

(doto :model/Pulse
  (derive :metabase/model)
  (derive :hook/timestamped?)
  (derive :hook/entity-id)
  (derive ::mi/read-policy.full-perms-for-perms-set))

(def ^:private transform-pulse-parameters
  "Toucan 2 transform for a Pulse's `:parameters`, normalized like a Dashboard's but with each `:type` optional."
  {:in  (comp mi/json-in #(lib/normalize ::parameters.schema/parameters-with-optional-types %))
   :out (comp (mi/catch-normalization-exceptions #(lib/normalize ::parameters.schema/parameters-with-optional-types %))
              mi/json-out-with-keywordization)})

(t2/deftransforms :model/Pulse
  {:parameters transform-pulse-parameters})

(t2/define-before-insert :model/Pulse
  [notification]
  (let [defaults      {:parameters []}
        dashboard-id  (:dashboard_id notification)
        collection-id (if dashboard-id
                        (pulse.db/dashboard-collection-id dashboard-id)
                        (:collection_id notification))
        notification  (->> (for [[k v] notification
                                 :when (some? v)]
                             {k v})
                           (apply merge defaults {:collection_id collection-id}))]
    (u/prog1 notification
      (collection/check-allowed-content :model/Pulse (:collection_id notification))
      (collection/check-collection-namespace :model/Pulse (:collection_id notification)))))

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *allow-moving-dashboard-subscriptions*
  "If true, allows the collection_id on a dashboard subscription to be modified. This should
  only be done when the associated dashboard is being moved to a new collection."
  false)

(t2/define-before-update :model/Pulse
  [notification]
  (let [{:keys [collection_id dashboard_id]} (t2/original notification)
        changes                              (t2/changes notification)]
    (collection/check-allowed-content :model/Pulse (:collection_id changes))
    (when (and dashboard_id
               (contains? notification :collection_id)
               (not= (:collection_id notification) collection_id)
               (not *allow-moving-dashboard-subscriptions*))
      (throw (ex-info (tru "collection ID of a dashboard subscription cannot be directly modified") notification)))
    (when (contains? changes :archived)
      (if (:archived changes)
        (pulse.db/set-pulse-channels-enabled! (u/the-id notification) false)
        (pulse.db/set-pulse-channels-enabled! (u/the-id notification) true)))
    (when (and dashboard_id
               (contains? notification :dashboard_id)
               (not= (:dashboard_id notification) dashboard_id))
      (throw (ex-info (tru "dashboard ID of a dashboard subscription cannot be modified") notification))))
  (u/prog1 notification
    (collection/check-collection-namespace :model/Pulse (:collection_id notification))))

(t2/define-before-delete :model/Pulse
  [pulse]
  ;; to trigger deleting the scheduled jobs
  (pulse.db/delete-pulse-channels-for-pulse! (u/the-id pulse)))

(defn- alert->card
  "Return the Card associated with an Alert, fetching it if needed, for permissions-checking purposes."
  [alert]
  (or
   ;; if `card` is already present as a top-level key we can just use that directly
   (:card alert)
   ;; otherwise fetch the associated `:cards` (if not already fetched) and then pull the first one out, since Alerts
   ;; can only have one Card
   (-> (t2/hydrate alert :cards) :cards first)
   ;; if there's still not a Card, throw an Exception!
   (throw (Exception. (tru "Invalid Alert: Alert does not have a Card associated with it")))))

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

(defmethod mi/perms-objects-set :model/Pulse
  [notification read-or-write]
  (if (is-alert? notification)
    (mi/perms-objects-set (alert->card notification) read-or-write)
    (perms/perms-objects-set-for-parent-collection (:collection_id notification) read-or-write)))

(defn- current-user-is-creator?
  [notification]
  (= api/*current-user-id* (:creator_id notification)))

(defn- current-user-is-recipient?
  [notification]
  (let [channels (:channels (t2/hydrate notification [:channels :recipients]))
        recipient-ids (for [{recipients :recipients} channels
                            recipient recipients]
                        (:id recipient))]
    (boolean
     (some #{api/*current-user-id*} recipient-ids))))

(defmethod mi/can-read? :model/Pulse
  [notification]
  (if (is-alert? notification)
    (mi/current-user-has-full-permissions? :read notification)
    (or api/*is-superuser?*
        (current-user-is-creator? notification)
        (current-user-is-recipient? notification))))

;; Non-admins should be able to create subscriptions, and update subscriptions that they created, but not edit anyone
;; else's subscriptions (except for unsubscribing themselves, which uses a custom API).
(defmethod mi/can-write? :model/Pulse
  [notification]
  (if (is-alert? notification)
    (mi/current-user-has-full-permissions? :write notification)
    (or api/*is-superuser?*
        (and (mi/current-user-has-full-permissions? :read notification)
             (current-user-is-creator? notification)))))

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

(def ^:private RecipientInput
  "One entry of `PulseChannelInput`'s `:recipients`: either a Metabase User (by `:id`) or a raw email address."
  [:map {:closed true}
   [:id    {:optional true} ms/PositiveInt]
   [:email {:optional true} :string]])

(def ^:private PulseChannelInput
  "A PulseChannel as [[update-notification-channels!]]/[[create-pulse!]] accept it: a subset of `::pulse-channel`
  columns (`:id`/`:pulse_id` filled in server-side when absent) plus `:recipients`."
  [:map {:closed true}
   [:id             {:optional true} ms/PositiveInt]
   [:channel_type   {:optional true} [:or :keyword :string]]
   [:channel_id     {:optional true} [:maybe ms/PositiveInt]]
   [:details        {:optional true} ::pulse.schema/pulse-channel.details]
   [:enabled        {:optional true} :boolean]
   [:pulse_id       {:optional true} ::lib.schema.id/pulse]
   [:entity_id      {:optional true} [:maybe :string]]
   [:recipients     {:optional true} [:maybe [:sequential [:or RecipientInput :metabase.users.schema/user]]]]
   [:schedule_type  {:optional true} [:or :keyword :string]]
   [:schedule_day   {:optional true} [:maybe :string]]
   [:schedule_hour  {:optional true} [:maybe :int]]
   [:schedule_frame {:optional true} [:maybe [:or :keyword :string]]]
   [:created_at     {:optional true} ms/TemporalInstant]
   [:updated_at     {:optional true} ms/TemporalInstant]])

(def ^:private UpdateNotificationInput
  "What [[update-notification!]] accepts: the keys of a Pulse/Alert to update, all optional except `:id`."
  [:map {:closed true}
   [:id                    ms/PositiveInt]
   [:name                {:optional true} ms/NonBlankString]
   [:alert_condition     {:optional true} AlertConditions]
   [:alert_above_goal    {:optional true} boolean?]
   [:alert_first_only    {:optional true} boolean?]
   [:skip_if_empty       {:optional true} boolean?]
   [:collection_id       {:optional true} [:maybe ms/PositiveInt]]
   [:collection_position {:optional true} [:maybe ms/PositiveInt]]
   [:cards               {:optional true} [:sequential CoercibleToCardRef]]
   [:channels            {:optional true} [:sequential PulseChannelInput]]
   [:archived            {:optional true} boolean?]
   [:parameters          {:optional true} [:maybe [:sequential ::pulse.schema/pulse.parameter]]]])

(def ^:private NotificationOrId
  "A Pulse/Alert id, a full Pulse row, or [[update-notification!]]'s own argument map — the shapes
  [[u/the-id]] is called with below."
  [:or ms/PositiveInt ::pulse.schema/pulse UpdateNotificationInput])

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

(mu/defn- hydrate-notifications :- [:sequential (ms/InstanceOf :model/Pulse)]
  "Batched-hydrate multiple Pulses or Alerts."
  [notifications :- [:sequential (ms/InstanceOf :model/Pulse)]]
  (as-> notifications <>
    (t2/hydrate <> :creator :cards [:channels :recipients])
    (map #(m/dissoc-in % [:details :emails]) <>)))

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
      (dissoc :disable_links)))

(mu/defn retrieve-alert :- [:maybe (ms/InstanceOf :model/Pulse)]
  "Fetch a single Alert by its `id` value, do the standard hydrations, and put it in the standard `Alert` format."
  [alert-or-id :- NotificationOrId]
  (some-> (pulse.db/alert (u/the-id alert-or-id))
          hydrate-notification
          notification->alert))

(def ^:private RetrieveAlertsOpts
  [:map {:closed true}
   [:archived? {:optional true} [:maybe :boolean]]
   [:user-id   {:optional true} [:maybe ms/PositiveInt]]])

(mu/defn retrieve-alerts :- [:sequential (ms/InstanceOf :model/Pulse)]
  "Fetch all Alerts."
  ([]
   (retrieve-alerts nil))

  ([{:keys [archived? user-id]
     :or   {archived? false}} :- [:maybe RetrieveAlertsOpts]]
   (assert boolean? archived?)
   (for [alert (hydrate-notifications (pulse.db/alerts archived? user-id))
         :let  [alert (notification->alert alert)]
         ;; if for whatever reason the Alert doesn't have a Card associated with it (e.g. the Card was deleted) don't
         ;; return the Alert -- it's basically orphaned/invalid at this point. See #13575 -- we *should* be deleting
         ;; Alerts if their associated PulseCard is deleted, but that's not currently the case.
         :when (:card alert)]
     alert)))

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

(defn hidden-recipients
  "The Metabase-user recipients in `recipients` that [[maybe-filter-pulses-recipients]] hides from the current user.

  The write path uses this to restore recipients the caller was never shown; see
  [[metabase.pulse.api.pulse/maybe-add-recipients]]."
  [recipients]
  (let [visible? (models.notification/recipient-visibility (keep :id recipients))]
    (remove (comp visible? :id) recipients)))

(defn maybe-filter-pulses-recipients
  "`pulses` with the Metabase-user recipients the current user may not see removed
  ([[models.notification/visible-recipient?]]). Recipients that are plain email addresses stay."
  [pulses]
  (let [visible? (models.notification/recipient-visibility
                  (into [] (comp (mapcat :channels) (mapcat :recipients) (keep :id)) pulses))]
    (for [pulse pulses]
      (assoc pulse :channels
             (for [channel (:channels pulse)]
               (assoc channel :recipients (filter (comp visible? :id) (:recipients channel))))))))

(defn maybe-filter-pulse-recipients
  "[[maybe-filter-pulses-recipients]] for a single pulse."
  [pulse]
  (first (maybe-filter-pulses-recipients [pulse])))

(defn maybe-strip-sensitive-metadata
  "If the current user does not have collection read permissions for the pulse, but can still read the pulse due to
  being the creator or a recipient, we return it with some metadata removed."
  [pulse]
  (if (mi/current-user-has-full-permissions? :read pulse)
    pulse
    (-> (dissoc pulse :cards)
        (update :channels
                (fn [channels]
                  (map #(dissoc % :recipients) channels))))))

(mu/defn retrieve-user-alerts-for-card
  "Find all alerts for `card-id` that `user-id` is set to receive"
  [{:keys [archived? card-id user-id]
    :or   {archived? false}} :- [:map {:closed true}
                                 [:card-id pos-int?]
                                 [:user-id pos-int?]
                                 [:archived? {:optional true} boolean?]]]
  (assert boolean? archived?)
  (map (comp notification->alert hydrate-notification)
       (pulse.db/alerts-for-card-and-user card-id user-id archived?)))

(mu/defn retrieve-alerts-for-cards
  "Find all alerts for `card-ids`, used for admin users"
  [{:keys [archived? card-ids]
    :or   {archived? false}} :- [:map {:closed true}
                                 [:card-ids [:maybe [:or
                                                     [:sequential pos-int?]
                                                     [:set pos-int?]]]]
                                 [:archived? {:optional true} boolean?]]]
  (when (seq card-ids)
    (map (comp notification->alert hydrate-notification)
         (pulse.db/alerts-for-cards card-ids archived?))))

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
  "Archive the Pulse with `pulse-id`, and return it."
  [pulse-id]
  (pulse.db/archive-pulse! pulse-id)
  (u/prog1 (retrieve-pulse pulse-id)
    (events/publish-event! :event/subscription-update {:object <> :user-id api/*current-user-id*})))

(ns ^:deprecated metabase.pulse.api.pulse
  "`/api/pulse` endpoints. These are all authenticated. For unauthenticated `/api/pulse/unsubscribe` endpoints,
  see [[metabase.pulse.api.unsubscribe]].

  Deprecated: will soon be migrated to notification APIs."
  (:require
   [medley.core :as m]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.channel.settings :as channel.settings]
   [metabase.channel.slack :as channel.slack]
   [metabase.embedding.util :as embed.util]
   [metabase.events.core :as events]
   [metabase.models.interface :as mi]
   [metabase.notification.core :as notification]
   [metabase.parameters.schema :as parameters.schema]
   [metabase.permissions.core :as perms]
   [metabase.pulse.db :as pulse.db]
   [metabase.pulse.db.write :as pulse.db.write]
   [metabase.pulse.models.pulse :as models.pulse]
   [metabase.pulse.models.pulse-channel :as pulse-channel]
   [metabase.pulse.schema :as pulse.schema]
   [metabase.pulse.send :as pulse.send]
   [metabase.pulse.stored :as stored]
   [metabase.pulse.write :as pulse.write]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [metabase.util.recognitum.malli :as mrec]
   [toucan2.core :as t2])
  (:import
   (metabase.pulse.write SubscriptionWrite)))

(set! *warn-on-reflection* true)

(defn email-channel
  "Get email channel from an alert."
  [alert]
  (m/find-first #(= :email (keyword (:channel_type %))) (:channels alert)))

;; TODO (Cam 10/28/25) -- fix this endpoint so it uses kebab-case for query parameters for consistency with the rest
;; of the REST API
;;
;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-query-params-use-kebab-case
                      :metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/"
  "Fetch all dashboard subscriptions. By default, returns only subscriptions for which the current user has write
  permissions. For admins, this is all subscriptions; for non-admins, it is only subscriptions that they created.

  If `dashboard_id` is specified, restricts results to subscriptions for that dashboard.

  If `created_or_receive` is `true`, it specifically returns all subscriptions for which the current user
  created *or* is a known recipient of. Note that this is a superset of the default items returned for non-admins,
  and a subset of the default items returned for admins. This is used to power the /account/notifications page.
  This may include subscriptions which the current user does not have collection permissions for, in which case
  some sensitive metadata (the list of cards and recipients) is stripped out."
  [_route-params
   {:keys                [archived]
    dashboard-id         :dashboard_id
    creator-or-recipient :creator_or_recipient}
   :- [:map {:closed true}
       [:archived             {:default false} [:maybe ms/BooleanValue]]
       [:dashboard_id         {:optional true} [:maybe ms/PositiveInt]]
       [:creator_or_recipient {:default false} [:maybe ms/BooleanValue]]]]
  (let [creator-or-recipient creator-or-recipient
        archived?            archived
        pulses               (->> (models.pulse/retrieve-pulses {:archived?    archived?
                                                                 :dashboard-id dashboard-id
                                                                 :user-id      (when creator-or-recipient api/*current-user-id*)})
                                  (filter (if creator-or-recipient mi/can-read? mi/can-write?))
                                  models.pulse/maybe-filter-pulses-recipients)
        pulses               (if creator-or-recipient
                               (map models.pulse/maybe-strip-sensitive-metadata pulses)
                               pulses)]
    (mapv
     (fn [pulse]
       (update pulse :cards
               (fn [cards]
                 (mapv (fn [card] (assoc card :download_perms (case (perms/download-perms-level
                                                                     (or (:dataset_query card) (pulse.db/card-query (:id card)))
                                                                     api/*current-user-id*)
                                                                :no :none
                                                                :ten-thousand-rows :limited
                                                                :one-million-rows :full
                                                                :full :full))) cards))))
     (t2/hydrate pulses :can_write))))

(defn- without-collection-for-dashboard-subscription
  "Set `:collection_id` and `:collection_position` in `pulse-data` to nil when it is a dashboard subscription.

  `before-insert` takes `:collection_id` from the dashboard only when the request sends none. Without this step, the
  permission check would demand write access to the collection in the request, even when it is the collection of the
  dashboard. A user with view access only would get a 403. `check-dashboard-subscription-collection-keys!` rejects
  any other collection."
  [{:keys [dashboard_id] :as pulse-data}]
  (cond-> pulse-data
    dashboard_id (assoc :collection_id nil :collection_position nil)))

(defn- check-card-refs!
  "Throw a 400 when `cards` holds an entry that is not a card reference. The REST endpoints coerce `:cards`; the callers
  of the drafts, such as the agent API, do not."
  [cards]
  (when (and (some? cards) (not (mr/validate [:sequential models.pulse/CoercibleToCardRef] cards)))
    (throw (ex-info (tru "Invalid :cards: each entry must be a card reference.")
                    {:status-code 400}))))

(defn create-draft
  "A draft of the current user's write of the new subscription `pulse`, a map with the subscription's columns, its
  `:cards` and its `:channels`. A dashboard subscription ignores `:collection_id` and `:collection_position`. It goes in
  the collection of its dashboard, and it has no pin position. View access to the dashboard is enough to subscribe to
  it: https://github.com/metabase/metabase/pull/17722

  Throws an HTTP error when a check of the stored subscription fails."
  [pulse]
  (check-card-refs! (:cards pulse))
  (let [pulse (-> pulse
                  (update :cards #(mapv models.pulse/card->ref %))
                  without-collection-for-dashboard-subscription)]
    (pulse.write/write-draft pulse nil {:persist?        true
                                        :claimed-emails (pulse.write/claimed-emails (:channels pulse))})))

(mrec/defn create-pulse!
  "Create the subscription of `write`, a write with no existing subscription. Publishes the create events, and returns
  the new subscription."
  [write :- SubscriptionWrite]
  {:pre [(nil? (pulse.write/existing write))]}
  (let [stored (pulse.write/stored write)]
    (t2/with-transaction [_conn]
      ;; Adding a new pulse at `collection_position` could cause other pulses in this collection to change position,
      ;; check that and fix it if needed
      (api/maybe-reconcile-collection-position! (select-keys (stored/stored->map stored) [:collection_id :collection_position]))
      (let [pulse (models.pulse/retrieve-pulse (pulse.db.write/create-pulse! stored))]
        (events/publish-event! :event/subscription-create {:object pulse :user-id api/*current-user-id*})
        (events/publish-event! :event/pulse-create {:object pulse :user-id api/*current-user-id*})
        pulse))))

(def ^:private PulseChannelType
  [:enum "email" "slack" "http"])

(def ^:private PulseScheduleType
  [:enum "hourly" "daily" "weekly" "monthly"])

(def ^:private PulseScheduleDay
  [:enum "sun" "mon" "tue" "wed" "thu" "fri" "sat"])

(def ^:private PulseScheduleFrame
  [:enum "first" "mid" "last"])

(def ^:private PulseScheduleHour
  [:int {:min 0 :max 23}])

(def ^:private PulseChannelRecipient
  [:map {:closed true}
   [:id    {:optional true} [:maybe ms/PositiveInt]]
   [:email {:optional true} [:maybe ms/Email]]])

(def ^:private PulseChannelDetails
  [:map {:closed true}
   [:attachment_only {:optional true} [:maybe :boolean]]
   [:include_pdf     {:optional true} [:maybe :boolean]]
   [:subject         {:optional true} [:maybe ::pulse.schema/email-subject]]
   [:channel         {:optional true} [:maybe :string]]
   [:channels        {:optional true} [:maybe :string]]
   [:channel_id      {:optional true} [:maybe :string]]
   [:emails          {:optional true} [:maybe [:sequential ms/Email]]]])

(def ^:private PulseChannel
  "The fields [[metabase.pulse.models.pulse-channel/create-pulse-channel!]] reads off a channel."
  [:map {:closed true}
   [:id             {:optional true}   [:maybe ms/PositiveInt]]
   [:channel_type                      PulseChannelType]
   [:enabled        {:optional true}   [:maybe :boolean]]
   [:pulse_id       {:optional true}   [:maybe ms/PositiveInt]]
   [:channel_id     {:optional true}   [:maybe ms/PositiveInt]]
   [:details        {:optional true}   [:maybe PulseChannelDetails]]
   [:recipients     {:optional true}   [:sequential PulseChannelRecipient]]
   [:schedule_type  {:optional true}   [:maybe PulseScheduleType]]
   [:schedule_day   {:optional true}   [:maybe PulseScheduleDay]]
   [:schedule_hour  {:optional true}   [:maybe PulseScheduleHour]]
   [:schedule_frame {:optional true}   [:maybe PulseScheduleFrame]]])

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :post "/"
  "Create a new `Pulse`."
  [_route-params
   _query-params
   {:keys               [name cards channels parameters]
    skip-if-empty       :skip_if_empty
    collection-id       :collection_id
    collection-position :collection_position
    dashboard-id        :dashboard_id}
   :- [:map {:closed true}
       [:name                ms/NonBlankString]
       [:cards               [:+ models.pulse/CoercibleToCardRef]]
       [:channels            [:+ PulseChannel]]
       [:skip_if_empty       {:default false} [:maybe :boolean]]
       [:collection_id       {:optional true} [:maybe ms/PositiveInt]]
       [:collection_position {:optional true} [:maybe ms/PositiveInt]]
       [:dashboard_id        {:optional true} [:maybe ms/PositiveInt]]
       [:parameters          {:optional true} [:maybe [:sequential ::parameters.schema/parameter]]]]
   request]
  (-> {:name                name
       :cards               cards
       :channels            channels
       :creator_id          api/*current-user-id*
       :skip_if_empty       skip-if-empty
       :collection_id       collection-id
       :collection_position collection-position
       :dashboard_id        dashboard-id
       :parameters          parameters
       :disable_links       (embed.util/is-modular-embedding-or-modular-embedding-sdk-request? request)}
      create-draft
      pulse.write/seal!
      create-pulse!
      models.pulse/maybe-filter-pulse-recipients))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/:id"
  "Fetch `Pulse` with ID. If the user is a recipient of the Pulse but does not have read permissions for its collection,
  we still return it but with some sensitive metadata removed."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (api/let-404 [pulse (models.pulse/retrieve-pulse id)]
    (api/check-403 (mi/can-read? pulse))
    (-> pulse
        models.pulse/maybe-filter-pulse-recipients
        models.pulse/maybe-strip-sensitive-metadata
        (t2/hydrate :can_write))))

(defn- maybe-add-recipients
  "Merge back the recipients the current user was not allowed to see before writing `pulse-updates`.

  The `:channels` submitted to an update are authoritative — [[metabase.pulse.models.pulse/update-notification-channels!]]
  deletes any recipient not present — so every recipient hidden on the read path must be restored on
  the write path, or a caller who reads a pulse and submits it back silently deletes recipients it
  never saw ([[metabase.pulse.models.pulse/hidden-recipients]]).

  Only Metabase-user recipients are merged back. Raw email addresses stay visible, so they remain the
  caller's to add or remove."
  [pulse-updates pulse-before-update]
  (let [existing-recipients (:recipients (email-channel pulse-before-update))
        recipients-to-add   (models.pulse/hidden-recipients existing-recipients)]
    (if (and (seq recipients-to-add) (seq (:channels pulse-updates)))
      (assoc pulse-updates :channels
             (for [channel (:channels pulse-updates)]
               ;; normalize like [[email-channel]]: :channel_type is a string over REST but a
               ;; keyword when this is called directly with a hydrated pulse
               (if (= :email (keyword (:channel_type channel)))
                 (assoc channel :recipients
                        (m/distinct-by (some-fn :id :email)
                                       (concat (:recipients channel) recipients-to-add)))
                 channel)))
      pulse-updates)))

(defn- updated-pulse
  "`existing` with `updates` applied: the columns and `:cards` and `:channels` that `updates` holds. A nil `:name`,
  `:skip_if_empty`, `:parameters`, `:cards` or `:channels` leaves the existing value."
  [existing updates]
  (let [updates (maybe-add-recipients updates existing)]
    (-> (merge existing
               (select-keys updates [:collection_id :collection_position :archived])
               (into {} (filter (comp some? val)) (select-keys updates [:name :skip_if_empty :parameters])))
        (assoc :cards (mapv models.pulse/card->ref (or (:cards updates) (:cards existing)))
               :channels (or (:channels updates) (:channels existing))))))

(defn update-draft
  "A draft of the current user's update of subscription `id` with `updates`, a map of the columns to change and the new
  `:cards` and `:channels`, which replace the existing ones. A dashboard subscription stays in the collection of its
  dashboard, and it has no pin position: an update with another `:collection_id` or `:collection_position` fails the
  draft's checks. Values equal to the stored ones are accepted. Throws an HTTP error when a check of the stored
  subscription fails, or when there is no subscription."
  [id updates]
  (check-card-refs! (:cards updates))
  (let [existing (api/check-404 (models.pulse/retrieve-pulse id))]
    (pulse.write/write-draft (updated-pulse existing updates) existing
                             {:persist?       true
                              :claimed-emails (pulse.write/claimed-emails (:channels updates))})))

(mrec/defn update-pulse!
  "Write the update of `write`, a write with an existing subscription, publish the update event, and return the updated
  subscription."
  [write :- SubscriptionWrite]
  {:pre [(some? (pulse.write/existing write))]}
  (let [existing (pulse.write/existing write)
        stored   (pulse.write/stored write)
        id       (:id existing)]
    (t2/with-transaction [_conn]
      ;; If the collection or position changed with this update, we might need to fixup the old and/or new collection,
      ;; depending on what changed.
      (api/maybe-reconcile-collection-position! (select-keys existing [:collection_id :collection_position])
                                                (select-keys (stored/stored->map stored) [:collection_id :collection_position]))
      (pulse.db.write/update-pulse! existing stored))
    (u/prog1 (models.pulse/retrieve-pulse id)
      (events/publish-event! :event/subscription-update {:object <> :user-id api/*current-user-id*}))))

(defn- test-draft
  "A draft of the current user's test send of `pulse`, a subscription in the API's shape. Nothing is stored. Placeholder
  and iframe cards have no card to check."
  [pulse]
  (pulse.write/write-draft (-> pulse
                               (update :cards #(mapv models.pulse/card->ref (filter :id %)))
                               without-collection-for-dashboard-subscription)
                           nil
                           {:persist?       false
                            :claimed-emails (pulse.write/claimed-emails (:channels pulse))}))

(mrec/defn send-test-pulse!
  "Send `pulse`, the subscription of `write` as the request gave it, once and without storing it."
  [write :- SubscriptionWrite pulse]
  {:pre [(nil? (pulse.write/existing write))]}
  (notification/with-default-options {:notification/sync? true}
    (pulse.send/send-pulse! pulse)))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :put "/:id"
  "Update a Pulse with `id`."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]
   _query-params
   pulse-updates :- [:map {:closed true}
                     [:name          {:optional true} [:maybe ms/NonBlankString]]
                     [:cards         {:optional true} [:maybe [:+ models.pulse/CoercibleToCardRef]]]
                     [:channels      {:optional true} [:maybe [:+ PulseChannel]]]
                     [:skip_if_empty {:default false} [:maybe :boolean]]
                     [:collection_id {:optional true} [:maybe ms/PositiveInt]]
                     [:collection_position {:optional true} [:maybe ms/PositiveInt]]
                     [:archived      {:default false} [:maybe :boolean]]
                     [:parameters    {:optional true} [:maybe [:sequential ::parameters.schema/parameter]]]]]
  (-> (update-draft id pulse-updates)
      pulse.write/seal!
      update-pulse!
      models.pulse/maybe-filter-pulse-recipients))

;; TODO (Cam 10/28/25) -- fix this endpoint route to use kebab-case for consistency with the rest of our REST API
;;
;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-route-uses-kebab-case
                      :metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/form_input"
  "Provides relevant configuration information and user choices for creating/updating Pulses."
  []
  (perms/check-has-application-permission :subscription false)
  (let [chan-types (-> pulse-channel/channel-types
                       (assoc-in [:slack :configured] (channel.settings/slack-configured?))
                       (assoc-in [:email :configured] (channel.settings/email-configured?))
                       (assoc-in [:http :configured] (pulse.db/active-http-channel-exists?)))]
    {:channels (cond
                 (or (perms/sandboxed-or-impersonated-user?)
                     (some? (:tenant_id @api/*current-user*)))
                 (dissoc chan-types :slack)

                 ;; no Slack integration, so we are g2g
                 (not (get-in chan-types [:slack :configured]))
                 chan-types

                 ;; if we have Slack enabled return cached channels and users
                 :else
                 (try
                   (future (channel.slack/refresh-channels-and-usernames-when-needed!))
                   (assoc-in chan-types
                             [:slack :fields 0 :options]
                             (->> (channel.settings/slack-cached-channels-and-usernames)
                                  :channels
                                  (m/distinct-by :id)
                                  (m/distinct-by :display-name)
                                  (mapv (fn [{:keys [display-name id]}]
                                          {:displayName display-name :id id}))))
                   (catch Throwable e
                     (assoc-in chan-types [:slack :error] (.getMessage e)))))}))

(api.macros/defendpoint :post "/test" :- [:map {:closed true} [:ok [:= true]]]
  "Test send an unsaved pulse."
  [_route-params
   _query-params
   body :- [:map {:closed true}
            ;; the saved subscription this is a test send of, when there is one.
            ;; `send-pulse!` builds the non-user unsubscribe link out of it, and the
            ;; email template drops the whole "Unsubscribe" footer without a link
            [:id                  {:optional true} [:maybe ms/PositiveInt]]
            [:name                ms/NonBlankString]
            [:cards               [:+ models.pulse/CoercibleToCardRef]]
            [:channels            [:+ PulseChannel]]
            [:skip_if_empty       {:default false} [:maybe :boolean]]
            [:disable_links       {:default false} [:maybe :boolean]]
            [:collection_id       {:optional true} [:maybe ms/PositiveInt]]
            [:collection_position {:optional true} [:maybe ms/PositiveInt]]
            [:dashboard_id        {:optional true} [:maybe ms/PositiveInt]]
            [:parameters          {:optional true} [:maybe [:sequential ::parameters.schema/parameter-with-value]]]
            [:alert_condition     {:optional true} [:maybe models.pulse/AlertConditions]]
            [:alert_first_only    {:optional true} [:maybe :boolean]]
            [:alert_above_goal    {:optional true} [:maybe :boolean]]]
   request]
  (let [pulse (-> body
                  (assoc :creator_id api/*current-user-id*)
                  (assoc :disable_links
                         (embed.util/is-modular-embedding-or-modular-embedding-sdk-request? request)))]
    (-> (test-draft pulse)
        pulse.write/seal!
        (send-test-pulse! pulse)))
  {:ok true})

(api.macros/defendpoint :delete "/:id/subscription" :- ::api/generic-204-no-content
  "For users to unsubscribe themselves from a pulse subscription."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (api/let-404 [pulse-id (pulse.db/pulse-id id)
                pc-id    (pulse.db/email-pulse-channel-id pulse-id)
                pcr-id   (pulse.db/pulse-channel-recipient-id pc-id api/*current-user-id*)]
    (pulse.db/delete-pulse-channel-recipient! pcr-id))
  api/generic-204-no-content)

(def ^{:arglists '([request respond raise])} routes
  "`/api/pulse` endpoints."
  (api.macros/ns-handler *ns*))

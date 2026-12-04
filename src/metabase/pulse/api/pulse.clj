(ns ^:deprecated metabase.pulse.api.pulse
  "`/api/pulse` endpoints. These are all authenticated. For unauthenticated `/api/pulse/unsubscribe` endpoints,
  see [[metabase.pulse.api.unsubscribe]].

  Deprecated: will soon be migrated to notification APIs."
  (:require
   [clojure.set :refer [difference]]
   [medley.core :as m]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.channel.settings :as channel.settings]
   [metabase.channel.slack :as channel.slack]
   [metabase.classloader.core :as classloader]
   [metabase.collections.models.collection :as collection]
   [metabase.config.core :as config]
   [metabase.embedding.util :as embed.util]
   [metabase.events.core :as events]
   [metabase.models.interface :as mi]
   [metabase.notification.core :as notification]
   [metabase.parameters.schema :as parameters.schema]
   [metabase.permissions.core :as perms]
   [metabase.premium-features.core :as premium-features]
   [metabase.pulse.models.pulse :as models.pulse]
   [metabase.pulse.models.pulse-channel :as pulse-channel]
   [metabase.pulse.send :as pulse.send]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(when config/ee-available?
  (classloader/require 'metabase-enterprise.sandbox.api.util
                       'metabase-enterprise.advanced-permissions.common))

(defn email-channel
  "Get email channel from an alert."
  [alert]
  (m/find-first #(= :email (keyword (:channel_type %))) (:channels alert)))

(defn- tenant-scoped-caller?
  "True when the current user's recipient visibility is narrowed to their own tenant: every non-superuser
  sees only recipients with the same `:tenant_id` as themselves (nil for internal users)."
  []
  (not api/*is-superuser?*))

(defn- recipient-ids->tenant-ids
  "Map of user id -> `:tenant_id` for the Metabase-user recipients in `recipient-ids`. Recipient maps
  come from the `:recipients` batched-hydrate, which does not select `:tenant_id`, so tenant
  membership is looked up here rather than read off the map — reading it off the map compares nil to
  nil and filters nothing (or, once the caller has a tenant, drops every recipient)."
  [recipient-ids]
  (if (seq recipient-ids)
    (t2/select-pk->fn :tenant_id :model/User :id [:in recipient-ids])
    {}))

(defn- recipient-visible-to-tenant-caller?
  "Whether a tenant-scoped caller may see `recipient`. Plain-email recipients (no `:id`) are always
  visible; Metabase-user recipients are visible only when they belong to the caller's tenant.

  This predicate is the single definition of the tenant recipient filter: the read path uses it to
  hide recipients ([[filter-cross-tenant-recipients]]) and the write path uses it to merge the same
  hidden recipients back in, so a filtered read that is submitted back as a write cannot silently
  delete them."
  [id->tenant-id tenant-id recipient]
  (or (not (:id recipient))
      (= (id->tenant-id (:id recipient)) tenant-id)))

(defn- hidden-cross-tenant-recipients
  "The Metabase-user recipients in `recipients` that [[filter-cross-tenant-recipients]] would hide from
  the current user. Returns `nil` when the caller is not tenant-scoped, i.e. when nothing is hidden.

  The write path uses this to restore recipients the caller was never shown; see [[maybe-add-recipients]]."
  [recipients]
  (when (tenant-scoped-caller?)
    (let [tenant-id     (:tenant_id @api/*current-user*)
          id->tenant-id (recipient-ids->tenant-ids (into #{} (keep :id) recipients))]
      (remove #(recipient-visible-to-tenant-caller? id->tenant-id tenant-id %) recipients))))

(defn- filter-cross-tenant-recipients
  "Drop Metabase-user recipients that belong to a different tenant than the current (tenant-scoped)
  user."
  [pulses]
  (let [tenant-id     (:tenant_id @api/*current-user*)
        recipient-ids (into #{}
                            (comp (mapcat :channels) (mapcat :recipients) (keep :id))
                            pulses)
        id->tenant-id (recipient-ids->tenant-ids recipient-ids)]
    (for [pulse pulses]
      (assoc pulse :channels
             (for [channel (:channels pulse)]
               (assoc channel :recipients
                      (filter #(recipient-visible-to-tenant-caller? id->tenant-id tenant-id %)
                              (:recipients channel))))))))

(defn- maybe-filter-pulses-recipients
  "If the current user is sandboxed, remove all Metabase users from the `pulses` recipient lists that are not the user
  themselves. Recipients that are plain email addresses are preserved.

  If the current user is not a superuser, also filters the recipient lists down to users in the same
  tenant: tenant users see only their own tenant, internal users see only other internal users."
  [pulses]
  (cond->> pulses
    (perms/sandboxed-or-impersonated-user?)
    (map (fn [pulse]
           (assoc pulse :channels
                  (for [channel (:channels pulse)]
                    (assoc channel :recipients
                           (filter (fn [recipient]
                                     (or (not (:id recipient))
                                         (= (:id recipient) api/*current-user-id*)))
                                   (:recipients channel)))))))

    (tenant-scoped-caller?)
    filter-cross-tenant-recipients))

(defn- maybe-filter-pulse-recipients
  [pulse]
  (first (maybe-filter-pulses-recipients [pulse])))

(defn- maybe-strip-sensitive-metadata
  "If the current user does not have collection read permissions for the pulse, but can still read the pulse due to
  being the creator or a recipient, we return it with some metadata removed."
  [pulse]
  (if (mi/current-user-has-full-permissions? :read pulse)
    pulse
    (-> (dissoc pulse :cards)
        (update :channels
                (fn [channels]
                  (map #(dissoc % :recipients) channels))))))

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
   :- [:map
       [:archived             {:default false} [:maybe ms/BooleanValue]]
       [:dashboard_id         {:optional true} [:maybe ms/PositiveInt]]
       [:creator_or_recipient {:default false} [:maybe ms/BooleanValue]]]]
  (let [creator-or-recipient creator-or-recipient
        archived?            archived
        pulses               (->> (models.pulse/retrieve-pulses {:archived?    archived?
                                                                 :dashboard-id dashboard-id
                                                                 :user-id      (when creator-or-recipient api/*current-user-id*)})
                                  (filter (if creator-or-recipient mi/can-read? mi/can-write?))
                                  maybe-filter-pulses-recipients)
        pulses               (if creator-or-recipient
                               (map maybe-strip-sensitive-metadata pulses)
                               pulses)]
    (mapv
     (fn [pulse]
       (update pulse :cards
               (fn [cards]
                 (mapv (fn [card] (assoc card :download_perms (case (perms/download-perms-level
                                                                     (or (:dataset_query card) (t2/select-one-fn :dataset_query [:model/Card :dataset_query] :id (:id card)))
                                                                     api/*current-user-id*)
                                                                :no :none
                                                                :ten-thousand-rows :limited
                                                                :one-million-rows :full
                                                                :full :full))) cards))))
     (t2/hydrate pulses :can_write))))

(def ^:private PulseChannelType
  "Matches pulse-channel.clj's `channel-types` map: :email, :slack, :http."
  [:enum "email" "slack" "http"])

(def ^:private PulseScheduleType
  "Matches pulse-channel.clj's `schedule-types` set."
  [:enum "hourly" "daily" "weekly" "monthly"])

(def ^:private PulseScheduleDay
  "Matches pulse-channel.clj's `days-of-week` :id values (== frontend ScheduleDayType,
  frontend/src/metabase-types/api/settings.ts)."
  [:enum "sun" "mon" "tue" "wed" "thu" "fri" "sat"])

(def ^:private PulseScheduleFrame
  "Matches pulse-channel.clj's `schedule-frames` set (== frontend ScheduleFrameType,
  frontend/src/metabase-types/api/settings.ts)."
  [:enum "first" "mid" "last"])

(def ^:private PulseScheduleHour
  "Matches pulse-channel.clj's `hour-of-day?`."
  [:int {:min 0 :max 23}])

(def ^:private PulseChannelRecipient
  "A recipient is either a Metabase user (by id) or a plain email address -- see
  update-pulse-channel!/create-pulse-channel!'s `#(or (:id %) (:email %))`."
  [:map
   [:id    {:optional true} [:maybe ms/PositiveInt]]
   [:email {:optional true} [:maybe ms/Email]]])

(def ^:private PulseChannelDetails
  "The detail keys the send pipeline reads off a pulse channel: `attachment_only`/`include_pdf` for email
  channels, `channel`/`channel_id` for Slack channels, plus `channels` -- the legacy spelling of `channel` the FE
  still sends and reads back for Slack subscriptions. `emails` is populated server-side from `recipients` but
  legacy callers may send it directly."
  [:map
   [:attachment_only {:optional true} [:maybe :boolean]]
   [:include_pdf     {:optional true} [:maybe :boolean]]
   [:channel         {:optional true} [:maybe :string]]
   [:channels        {:optional true} [:maybe :string]]
   [:channel_id      {:optional true} [:maybe :string]]
   [:emails          {:optional true} [:maybe [:sequential ms/Email]]]])

(def ^:private PulseChannel
  "The fields [[metabase.pulse.models.pulse-channel/create-pulse-channel!]] reads off a channel."
  [:map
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
   :- [:map
       [:name                ms/NonBlankString]
       [:cards               [:+ models.pulse/CoercibleToCardRef]]
       [:channels            [:+ PulseChannel]]
       [:skip_if_empty       {:default false} [:maybe :boolean]]
       [:collection_id       {:optional true} [:maybe ms/PositiveInt]]
       [:collection_position {:optional true} [:maybe ms/PositiveInt]]
       [:dashboard_id        {:optional true} [:maybe ms/PositiveInt]]
       [:parameters          {:optional true} [:maybe [:sequential ::parameters.schema/parameter]]]]
   request]
  (perms/check-has-application-permission :subscription false)
  (let [pulse-data {:name                name
                    :creator_id          api/*current-user-id*
                    :skip_if_empty       skip-if-empty
                    :collection_id       collection-id
                    :collection_position collection-position
                    :dashboard_id        dashboard-id
                    :parameters          parameters
                    :disable_links       (embed.util/modular-embedding-or-modular-embedding-sdk-context?
                                          (get-in request [:headers "x-metabase-client"]))}]
    (api/create-check :model/Pulse (assoc pulse-data :cards cards))
    (t2/with-transaction [_conn]
      ;; Adding a new pulse at `collection_position` could cause other pulses in this collection to change position,
      ;; check that and fix it if needed
      (api/maybe-reconcile-collection-position! pulse-data)
      ;; ok, now create the Pulse
      (let [pulse (api/check-500
                   (models.pulse/create-pulse! (map models.pulse/card->ref cards) channels pulse-data))]
        (events/publish-event! :event/pulse-create {:object pulse :user-id api/*current-user-id*})
        pulse))))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/:id"
  "Fetch `Pulse` with ID. If the user is a recipient of the Pulse but does not have read permissions for its collection,
  we still return it but with some sensitive metadata removed."
  [{:keys [id]} :- [:map
                    [:id ms/PositiveInt]]]
  (api/let-404 [pulse (models.pulse/retrieve-pulse id)]
    (api/check-403 (mi/can-read? pulse))
    (-> pulse
        maybe-filter-pulse-recipients
        maybe-strip-sensitive-metadata
        (t2/hydrate :can_write))))

(defn- maybe-add-recipients
  "Sandboxed users, users using connection impersonation and tenant-scoped users can't read the full recipient list
  for a pulse, so we need to merge in existing recipients before writing the pulse updates to avoid them being deleted
  unintentionally. We only merge in recipients that are Metabase users, not raw email addresses, which these users can
  still view and modify."
  [pulse-updates pulse-before-update]
  (let [existing-recipients (:recipients (email-channel pulse-before-update))
        recipients-to-add   (concat
                             (when (perms/sandboxed-or-impersonated-user?)
                               (filter (fn [{id :id}] (and id (not= id api/*current-user-id*)))
                                       existing-recipients))
                             (hidden-cross-tenant-recipients existing-recipients))]
    (if (and (seq recipients-to-add) (seq (:channels pulse-updates)))
      (assoc pulse-updates :channels
             (for [channel (:channels pulse-updates)]
               (if (= "email" (:channel_type channel))
                 (assoc channel :recipients
                        (concat (:recipients channel) recipients-to-add))
                 channel)))
      pulse-updates)))

(defn check-card-read-permissions
  "Users can only create a pulse for `cards` they have access to."
  [cards]
  (doseq [card cards
          :let [card-id (u/the-id card)]]
    (assert (integer? card-id))
    (api/read-check :model/Card card-id)))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :put "/:id"
  "Update a Pulse with `id`."
  [{:keys [id]} :- [:map
                    [:id ms/PositiveInt]]
   _query-params
   {:keys [cards], :as pulse-updates} :- [:map
                                          [:name          {:optional true} [:maybe ms/NonBlankString]]
                                          [:cards         {:optional true} [:maybe [:+ models.pulse/CoercibleToCardRef]]]
                                          [:channels      {:optional true} [:maybe [:+ PulseChannel]]]
                                          [:skip_if_empty {:default false} [:maybe :boolean]]
                                          [:collection_id {:optional true} [:maybe ms/PositiveInt]]
                                          [:collection_position {:optional true} [:maybe ms/PositiveInt]]
                                          [:archived      {:default false} [:maybe :boolean]]
                                          [:parameters    {:optional true} [:maybe [:sequential ::parameters.schema/parameter]]]]]
  ;; do various perms checks
  (try
    (perms/check-has-application-permission :monitoring)
    (catch clojure.lang.ExceptionInfo _e
      (perms/check-has-application-permission :subscription false)))

  (let [pulse-before-update (api/write-check (models.pulse/retrieve-pulse id))]
    (check-card-read-permissions cards)
    (collection/check-allowed-to-change-collection pulse-before-update pulse-updates)

    ;; if advanced-permissions is enabled, only superuser or non-admin with subscription permission can
    ;; update pulse's recipients
    (when (premium-features/enable-advanced-permissions?)
      ;; key recipients the same way pulse-channel does: user recipients by :id, external recipients by
      ;; :email, so changes to external addresses are part of the diff too
      (let [recipient-key     (some-fn :id :email)
            to-add-recipients (difference (set (keep recipient-key (:recipients (email-channel pulse-updates))))
                                          (set (keep recipient-key (:recipients (email-channel pulse-before-update)))))
            current-user-has-application-permissions?
            (and (premium-features/enable-advanced-permissions?)
                 (resolve 'metabase-enterprise.advanced-permissions.common/current-user-has-application-permissions?))
            has-subscription-perms?
            (and current-user-has-application-permissions?
                 (current-user-has-application-permissions? :subscription))]
        (api/check (or api/*is-superuser?*
                       has-subscription-perms?
                       (empty? to-add-recipients))
                   [403 (tru "Non-admin users without subscription permissions are not allowed to add recipients")])))

    (let [pulse-updates (maybe-add-recipients pulse-updates pulse-before-update)]
      (t2/with-transaction [_conn]
        ;; If the collection or position changed with this update, we might need to fixup the old and/or new collection,
        ;; depending on what changed.
        (api/maybe-reconcile-collection-position! pulse-before-update pulse-updates)
        ;; ok, now update the Pulse
        (models.pulse/update-pulse!
         (assoc (select-keys pulse-updates [:name :cards :channels :skip_if_empty :collection_id :collection_position
                                            :archived :parameters])
                :id id)))))
  ;; return updated Pulse
  (models.pulse/retrieve-pulse id))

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
                       (assoc-in [:http :configured] (t2/exists? :model/Channel :type :channel/http :active true)))]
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
                                  (map :display-name)
                                  distinct))
                   (catch Throwable e
                     (assoc-in chan-types [:slack :error] (.getMessage e)))))}))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :post "/test"
  "Test send an unsaved pulse."
  [_route-params
   _query-params
   {:keys [cards channels] :as body} :- [:map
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
                                         [:parameters          {:optional true} [:maybe ::parameters.schema/parameter-values]]
                                         [:alert_condition     {:optional true} [:maybe models.pulse/AlertConditions]]
                                         [:alert_first_only    {:optional true} [:maybe :boolean]]
                                         [:alert_above_goal    {:optional true} [:maybe :boolean]]]
   request]
  (perms/check-has-application-permission :subscription false)
  (when-let [dashboard-id (:dashboard_id body)]
    (api/read-check :model/Dashboard dashboard-id))
  ;; Check permissions on cards that exist. Placeholders and iframes don't matter.
  (check-card-read-permissions
   (remove (fn [{:keys [id display]}]
             (and (nil? id)
                  (or (= "placeholder" display)
                      (= "iframe" display)))) cards))
  ;; make sure any email addresses that are specified are allowed before sending the test Pulse.
  (doseq [channel channels]
    (pulse-channel/validate-email-domains channel))
  (notification/with-default-options {:notification/sync? true}
    (pulse.send/send-pulse! (-> body
                                (dissoc :id)
                                (assoc :creator_id api/*current-user-id*)
                                (assoc :disable_links
                                       (embed.util/modular-embedding-or-modular-embedding-sdk-context?
                                        (get-in request [:headers "x-metabase-client"]))))))
  {:ok true})

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :delete "/:id/subscription"
  "For users to unsubscribe themselves from a pulse subscription."
  [{:keys [id]} :- [:map
                    [:id ms/PositiveInt]]]
  (api/let-404 [pulse-id (t2/select-one-pk :model/Pulse :id id)
                pc-id    (t2/select-one-pk :model/PulseChannel :pulse_id pulse-id :channel_type "email")
                pcr-id   (t2/select-one-pk :model/PulseChannelRecipient :pulse_channel_id pc-id :user_id api/*current-user-id*)]
    (t2/delete! :model/PulseChannelRecipient :id pcr-id))
  api/generic-204-no-content)

(def ^{:arglists '([request respond raise])} routes
  "`/api/pulse` endpoints."
  (api.macros/ns-handler *ns*))

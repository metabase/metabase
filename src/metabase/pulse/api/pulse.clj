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
   [metabase.collections.models.collection :as collection]
   [metabase.embedding.util :as embed.util]
   [metabase.models.interface :as mi]
   [metabase.notification.core :as notification]
   [metabase.parameters.schema :as parameters.schema]
   [metabase.permissions.core :as perms]
   [metabase.pulse.db :as pulse.db]
   [metabase.pulse.models.pulse :as models.pulse]
   [metabase.pulse.models.pulse-channel :as pulse-channel]
   [metabase.pulse.schema :as pulse.schema]
   [metabase.pulse.send :as pulse.send]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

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
  (let [pulses  (->> (models.pulse/retrieve-pulses {:archived?    archived
                                                    :dashboard-id dashboard-id
                                                    :user-id      (when creator-or-recipient api/*current-user-id*)})
                     (#(if creator-or-recipient
                         (mi/readable %)
                         (mi/writable %)))
                     models.pulse/maybe-filter-pulses-recipients)
        pulses  (models.pulse/maybe-strip-pulses-sensitive-metadata pulses)
        pulses  (t2/hydrate pulses :can_write)
        ;; A card the user cannot read gets `:none`: a level computed from its query would describe data they cannot see.
        hidden  (models.pulse/unreadable-card-ids (into [] (comp (mapcat :cards) (keep :id)) pulses))
        shown   (into [] (comp (mapcat :cards) (remove (comp hidden :id))) pulses)
        queries (pulse.db/card-queries (into #{} (comp (remove :dataset_query) (map :id)) shown))
        card-query   (fn [card] (or (:dataset_query card) (get queries (:id card))))
        card-queries (into [] (comp (map card-query) (distinct)) shown)
        query->level (zipmap card-queries (perms/download-perms-levels card-queries api/*current-user-id*))]
    (mapv
     (fn [pulse]
       (update pulse :cards
               (fn [cards]
                 (mapv (fn [card] (assoc card :download_perms (if (hidden (:id card))
                                                                :none
                                                                (case (query->level (card-query card))
                                                                  :no :none
                                                                  :ten-thousand-rows :limited
                                                                  :one-million-rows :full
                                                                  :full :full)))) cards))))
     pulses)))

(defn- without-collection-for-dashboard-subscription
  "Set `:collection_id` and `:collection_position` in `pulse-data` to nil when it is a dashboard subscription.

  `before-insert` takes `:collection_id` from the dashboard only when the request sends none. Without this step, the
  permission check would demand write access to the collection in the request, even when it is the collection of the
  dashboard. A user with view access only would get a 403. `check-dashboard-subscription-collection-keys!` rejects
  any other collection."
  [{:keys [dashboard_id] :as pulse-data}]
  (cond-> pulse-data
    dashboard_id (assoc :collection_id nil :collection_position nil)))

(defn- check-dashboard-subscription-collection-keys!
  "Throw a 400 when the request is a dashboard subscription with a `:collection_position`, or with a non-nil
  `:collection_id` that is not the collection of its dashboard."
  [{:keys [dashboard_id collection_id collection_position]}]
  (when dashboard_id
    (api/check-400 (nil? collection_position)
                   (tru "A dashboard subscription cannot have a collection position."))
    (when (some? collection_id)
      (let [dashboard-collection-id (pulse.db/dashboard-collection-id dashboard_id)]
        (api/check-400 (= collection_id dashboard-collection-id)
                       (tru "Mismatch detected between Dashboard''s `collection_id` ({0}) and `collection_id` ({1})"
                            dashboard-collection-id
                            collection_id))))))

(defn- without-unreadable-dashboard-cards
  "When `dashboard-id` is non-nil, `cards` without those the current user cannot read; otherwise `cards`. A ref with no
  `:id`, or whose `:id` names no Card, is kept."
  [dashboard-id cards]
  (if dashboard-id
    (let [unreadable (models.pulse/unreadable-card-ids (keep :id cards))]
      (into [] (remove (comp unreadable :id)) cards))
    cards))

(defn create-pulse-with-perm-checks!
  "Create a new Pulse with permissions checks.

  A dashboard subscription goes in the collection of its dashboard, and it has no pin position. After the permission
  checks, throw a 400 when `requested` has a `:collection_position`, or a non-nil `:collection_id` that is not the
  dashboard's. View access to the dashboard is enough to subscribe to it:
  https://github.com/metabase/metabase/pull/17722

  A dashboard subscription may hold `cards` the current user cannot read: they are stored, the response shows only their
  id and options, and a send skips them while its creator cannot read them. Any other Pulse with such a card is
  refused."
  [cards channels requested]
  (perms/check-has-application-permission :subscription false)
  (let [pulse-data (without-collection-for-dashboard-subscription requested)]
    (api/create-check :model/Pulse (assoc pulse-data
                                          :cards (without-unreadable-dashboard-cards (:dashboard_id requested) cards)))
    ;; Check after the permission checks, so the error tells a caller nothing about a dashboard they cannot read.
    ;; Check `requested`, not `pulse-data`: for a dashboard subscription, `pulse-data` has both collection keys set
    ;; to nil.
    (check-dashboard-subscription-collection-keys! requested)
    (t2/with-transaction [_conn]
      ;; Adding a new pulse at `collection_position` could cause other pulses in this collection to change position,
      ;; check that and fix it if needed
      (collection/maybe-reconcile-collection-position! (select-keys pulse-data [:collection_id :collection_position]))
      ;; ok, now create the Pulse
      (api/check-500
       (first (models.pulse/hide-unreadable-cards
               (models.pulse/create-pulses! [(assoc pulse-data
                                                    :cards    (mapv models.pulse/card->ref cards)
                                                    :channels channels)])))))))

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

(def ^:private TestPulseChannel
  "The fields a test send reads off a channel, whose schedule it never runs on."
  [:map {:closed true}
   [:id             {:optional true}   [:maybe ms/PositiveInt]]
   [:channel_type                      ::pulse.schema/pulse-channel.channel-type]
   [:enabled        {:optional true}   [:maybe :boolean]]
   [:pulse_id       {:optional true}   [:maybe ms/PositiveInt]]
   [:channel_id     {:optional true}   [:maybe ms/PositiveInt]]
   [:details        {:optional true}   [:maybe PulseChannelDetails]]
   [:recipients     {:optional true}   [:sequential PulseChannelRecipient]]
   [:schedule_type  {:optional true}   [:maybe ::pulse.schema/pulse-channel.schedule-type]]
   [:schedule_day   {:optional true}   [:maybe ::pulse.schema/pulse-channel.schedule-day]]
   [:schedule_hour  {:optional true}   [:maybe ::pulse.schema/pulse-channel.schedule-hour]]
   [:schedule_frame {:optional true}   [:maybe ::pulse.schema/pulse-channel.schedule-frame]]])

(def ^:private PulseChannel
  "The fields [[metabase.pulse.models.pulse-channel/create-pulse-channels!]] reads off a channel."
  (into [:map {:closed true :decode/normalize {:leave pulse.schema/check-schedule}}]
        (drop 2 TestPulseChannel)))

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
  (create-pulse-with-perm-checks!
   cards
   channels
   {:name                name
    :creator_id          api/*current-user-id*
    :skip_if_empty       skip-if-empty
    :collection_id       collection-id
    :collection_position collection-position
    :dashboard_id        dashboard-id
    :parameters          parameters
    :disable_links       (embed.util/is-modular-embedding-or-modular-embedding-sdk-request? request)}))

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
    (api/check-403 (mi/can-read? (t2/hydrate pulse :can_read)))
    (-> pulse
        models.pulse/maybe-filter-pulse-recipients
        models.pulse/maybe-strip-sensitive-metadata
        (t2/hydrate :can_write))))

(defn- maybe-add-recipients
  "Merge back the recipients the current user was not allowed to see before writing `pulse-updates`.

  The `:channels` submitted to an update are authoritative — [[metabase.pulse.models.pulse/update-notification-channels*]]
  deletes any recipient not present — so every recipient hidden on the read path must be restored on
  the write path, or a caller who reads a pulse and submits it back silently deletes recipients it
  never saw. Two read filters hide recipients, and each is compensated here:

  * sandboxed and connection-impersonated users see only themselves
    (see [[metabase.pulse.models.pulse/maybe-filter-pulses-recipients]]);
  * tenant-scoped users see only same-tenant users
    (see [[metabase.pulse.models.pulse/hidden-cross-tenant-recipients]]).

  Only Metabase-user recipients are merged back. Raw email addresses stay visible to these users
  under both filters, so they remain the caller's to add or remove."
  [pulse-updates pulse-before-update]
  (let [existing-recipients (:recipients (email-channel pulse-before-update))
        recipients-to-add   (concat
                             (when (perms/sandboxed-or-impersonated-user?)
                               (filter (fn [{id :id}] (and id (not= id api/*current-user-id*)))
                                       existing-recipients))
                             (models.pulse/hidden-cross-tenant-recipients existing-recipients))]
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

(defn check-card-read-permissions
  "Users can only create a pulse for `cards` they have access to."
  [cards]
  (let [card-ids (mapv u/the-id cards)]
    (doseq [card-id card-ids]
      (assert (integer? card-id)))
    (let [id->card (into {} (map (juxt :id identity)) (t2/hydrate (pulse.db/cards card-ids) :can_read))]
      (doseq [card-id card-ids]
        (api/read-check (get id->card card-id))))))

(defn- drop-unchanged-collection-keys
  "Remove `:collection_id` and `:collection_position` from `pulse-updates` of a dashboard subscription.

  Throw a 400 when either key differs from its stored value in `pulse`."
  [pulse pulse-updates]
  (doseq [k [:collection_id :collection_position]
          :when (and (contains? pulse-updates k)
                     (not= (get pulse-updates k) (get pulse k)))]
    (throw (ex-info (tru "A dashboard subscription cannot change its {0}." (name k))
                    {:status-code 400})))
  (dissoc pulse-updates :collection_id :collection_position))

(defn update-pulse-with-perm-checks!
  "Apply `pulse-updates` to the Pulse with `id`, running the same permission checks `PUT /api/pulse/:id`
  runs: the subscription/monitoring application permission, `api/update-check` on the Pulse (write access and the
  advanced-permissions gate on adding recipients), read checks on any `:cards`, and the collection-change check.
  Returns the updated Pulse.

  A dashboard subscription stays in the collection of its dashboard, and it has no pin position. Throw a 400 when
  `pulse-updates` has a different `:collection_id` or `:collection_position`. Values equal to the stored ones are
  accepted and ignored.

  A dashboard subscription may be given `:cards` the current user cannot read, as for
  [[create-pulse-with-perm-checks!]]. Any other Pulse given such a card is refused."
  [id {:keys [cards] :as pulse-updates}]
  ;; Validate `:cards` up front so a bad card ref is a clean 400, not a 500. This fn is called
  ;; directly (e.g. from the agent API), not only through the PUT endpoint whose schema already
  ;; coerces `:cards` — without this, `check-card-read-permissions`'s `(assert (integer? card-id))`
  ;; throws a bare AssertionError (no :status-code) on a string id and surfaces as a 500.
  (when (some? cards)
    (when-not (mr/validate [:sequential models.pulse/CoercibleToCardRef] cards)
      (throw (ex-info (tru "Invalid :cards: each entry must be a card reference.")
                      {:status-code 400}))))
  (try
    (perms/check-has-application-permission :monitoring)
    (catch clojure.lang.ExceptionInfo _e
      (perms/check-has-application-permission :subscription false)))
  (let [pulse-before-update (api/check-404 (models.pulse/retrieve-pulse id))]
    (api/update-check pulse-before-update pulse-updates)
    (let [;; Drop the unchanged keys before every check below: the collection check would demand write access to the old
          ;; and the requested collection, and `before-update` throws on any change to `:collection_id`.
          pulse-updates (cond->> pulse-updates
                          (:dashboard_id pulse-before-update) (drop-unchanged-collection-keys pulse-before-update))]
      (check-card-read-permissions (without-unreadable-dashboard-cards (:dashboard_id pulse-before-update) cards))
      (let [pulse-updates (maybe-add-recipients pulse-updates pulse-before-update)]
        (t2/with-transaction [_conn]
          ;; If the collection or position changed with this update, we might need to fixup the old and/or new collection,
          ;; depending on what changed.
          (collection/maybe-reconcile-collection-position! (select-keys pulse-before-update [:collection_id :collection_position]) (select-keys pulse-updates [:collection_id :collection_position]))
          ;; ok, now update the Pulse
          (models.pulse/update-pulse! id (select-keys pulse-updates [:name :cards :channels :skip_if_empty :collection_id
                                                                     :collection_position :archived :parameters]))))))
  (first (models.pulse/hide-unreadable-cards [(models.pulse/retrieve-pulse id)])))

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
  (update-pulse-with-perm-checks! id pulse-updates))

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
   {:keys [cards channels] :as body} :- [:map {:closed true}
                                         ;; Callers can echo a saved subscription. Treat the send as a draft.
                                         [:id                  {:optional true} [:maybe ms/PositiveInt]]
                                         [:name                ms/NonBlankString]
                                         [:cards               [:+ models.pulse/CoercibleToCardRef]]
                                         [:channels            [:+ TestPulseChannel]]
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
  (perms/check-has-application-permission :subscription false)
  (when-let [dashboard-id (:dashboard_id body)]
    (api/read-check (pulse.db/dashboard dashboard-id)))
  ;; Check permissions on cards that exist. Placeholders and iframes don't matter.
  (check-card-read-permissions
   (remove (fn [{:keys [id display]}]
             (and (nil? id)
                  (or (= "placeholder" display)
                      (= "iframe" display))))
           (without-unreadable-dashboard-cards (:dashboard_id body) cards)))
  ;; make sure any email addresses that are specified are allowed before sending the test Pulse.
  (doseq [channel channels]
    (pulse-channel/validate-email-domains channel))
  (let [pulse (-> body
                  (dissoc :id)
                  (assoc :creator_id api/*current-user-id*)
                  (assoc :disable_links
                         (embed.util/is-modular-embedding-or-modular-embedding-sdk-request? request)))]
    (notification/with-default-options {:notification/sync? true}
      (pulse.send/send-pulse! pulse)))
  {:ok true})

(api.macros/defendpoint :delete "/:id/subscription" :- ::api/generic-204-no-content
  "For users to unsubscribe themselves from a pulse subscription."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (api/let-404 [pulse-id (pulse.db/pulse-id id)
                pc-id    (pulse.db/email-pulse-channel-id pulse-id)
                pcr-id   (pulse.db/pulse-channel-recipient-id pc-id api/*current-user-id*)]
    (binding [api/*current-user-id* nil]
      (models.pulse/delete-pulse-channel-recipients! [pcr-id])))
  api/generic-204-no-content)

(def ^{:arglists '([request respond raise])} routes
  "`/api/pulse` endpoints."
  (api.macros/ns-handler *ns*))

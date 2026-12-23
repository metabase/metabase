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
   [metabase.notification.delivery :as delivery]
   [metabase.notification.models :as models.notification]
   [metabase.parameters.schema :as parameters.schema]
   [metabase.permissions.core :as perms]
   [metabase.pulse.db :as pulse.db]
   [metabase.pulse.models.pulse :as models.pulse]
   [metabase.pulse.models.pulse-channel :as pulse-channel]
   [metabase.pulse.schema :as pulse.schema]
   [metabase.pulse.send :as pulse.send]
   [metabase.pulse.stored :as stored]
   [metabase.pulse.write :as pulse.write]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [metabase.util.recognitum :as u.rec]
   [toucan2.core :as t2])
  (:import
   (metabase.pulse.write SubscriptionWrite TestSend)))

(set! *warn-on-reflection* true)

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
                     (models.pulse/maybe-filter-pulses-recipients (models.notification/current-viewer)))
        pulses  (if creator-or-recipient
                  (models.pulse/maybe-strip-pulses-sensitive-metadata pulses)
                  pulses)
        pulses  (t2/hydrate pulses :can_write)
        queries (pulse.db/card-queries (into #{}
                                             (comp (mapcat :cards) (remove :dataset_query) (map :id))
                                             pulses))
        card-query   (fn [card] (or (:dataset_query card) (get queries (:id card))))
        card-queries (into [] (comp (mapcat :cards) (map card-query) (distinct)) pulses)
        query->level (zipmap card-queries (perms/download-perms-levels card-queries api/*current-user-id*))]
    (mapv
     (fn [pulse]
       (update pulse :cards
               (fn [cards]
                 (mapv (fn [card] (assoc card :download_perms (case (query->level (card-query card))
                                                                :no :none
                                                                :ten-thousand-rows :limited
                                                                :one-million-rows :full
                                                                :full :full))) cards))))
     pulses)))

(defn- check-card-refs!
  "Throw a 400 when `cards` holds an entry that is not a card reference: outside the REST endpoints, nothing coerces
  `:cards`."
  [cards]
  (when (and (some? cards) (not (mr/validate [:sequential models.pulse/CoercibleToCardRef] cards)))
    (throw (ex-info (tru "Invalid :cards: each entry must be a card reference.")
                    {:status-code 400}))))

(defn create-draft
  "A draft of `actor`'s write of the new subscription `pulse`, a map with the subscription's columns, its
  `:cards` and its `:channels`. A dashboard subscription goes in the collection of its dashboard, and it has no pin
  position: a `:collection_position`, or a `:collection_id` other than the dashboard's, fails the draft's checks. View
  access to the dashboard is enough to subscribe to it: https://github.com/metabase/metabase/pull/17722

  Throws an HTTP error when a check of the stored subscription fails."
  [pulse actor]
  (check-card-refs! (:cards pulse))
  (pulse.write/write-draft actor (update pulse :cards #(mapv models.pulse/card->ref %)) nil (:channels pulse)))

(defn create-pulse!
  "Create the subscription of `write`, a sealed [[SubscriptionWrite]] with no existing subscription, and return the new
  subscription. Throws a 500 for any other `write`."
  [write]
  (u.rec/check-instance! SubscriptionWrite write)
  (pulse.write/check-existing! write false)
  (let [stored (pulse.write/stored write)]
    (t2/with-transaction [_conn]
      ;; Adding a new pulse at `collection_position` could cause other pulses in this collection to change position,
      ;; check that and fix it if needed
      (collection/maybe-reconcile-collection-position! (select-keys (stored/stored->map stored) [:collection_id :collection_position]))
      (first (models.pulse/create-pulses! [write])))))

(def ^:private PulseChannelRecipient
  [:and
   [:map {:closed true}
    [:id    {:optional true} [:maybe ms/PositiveInt]]
    [:email {:optional true} [:maybe ms/Email]]]
   [:fn {:error/message "a recipient needs an id or an email"} (some-fn :id :email)]])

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
  "The fields of a channel that a subscription write reads."
  [:map {:closed true}
   [:id             {:optional true}   [:maybe ms/PositiveInt]]
   [:channel_type                      ::pulse.schema/pulse-channel.channel-type]
   [:enabled        {:default true}    :boolean]
   [:pulse_id       {:optional true}   [:maybe ms/PositiveInt]]
   [:channel_id     {:optional true}   [:maybe ms/PositiveInt]]
   [:details        {:optional true}   [:maybe PulseChannelDetails]]
   [:recipients     {:optional true}   [:sequential PulseChannelRecipient]]
   [:schedule_type  {:optional true}   [:maybe ::pulse.schema/pulse-channel.schedule-type]]
   [:schedule_day   {:optional true}   [:maybe ::pulse.schema/pulse-channel.schedule-day]]
   [:schedule_hour  {:optional true}   [:maybe ::pulse.schema/pulse-channel.schedule-hour]]
   [:schedule_frame {:optional true}   [:maybe ::pulse.schema/pulse-channel.schedule-frame]]])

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
  (let [actor (models.notification/current-viewer)]
    (->> (-> {:name                name
              :cards               cards
              :channels            channels
              :creator_id          api/*current-user-id*
              :skip_if_empty       skip-if-empty
              :collection_id       collection-id
              :collection_position collection-position
              :dashboard_id        dashboard-id
              :parameters          parameters
              :disable_links       (embed.util/is-modular-embedding-or-modular-embedding-sdk-request? request)}
             (create-draft actor)
             pulse.write/seal!
             create-pulse!)
         (models.pulse/maybe-filter-pulse-recipients actor))))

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
    (-> (models.pulse/maybe-filter-pulse-recipients (models.notification/current-viewer) pulse)
        models.pulse/maybe-strip-sensitive-metadata
        (t2/hydrate :can_write))))

(defn- maybe-add-recipients
  "Merge back the recipients the current user was not allowed to see before writing `pulse-updates`.

  The `:channels` submitted to an update are authoritative — [[metabase.pulse.models.pulse/update-pulse!]]
  deletes any recipient not present — so every recipient hidden on the read path must be restored on
  the write path, or a caller who reads a pulse and submits it back silently deletes recipients it
  never saw. The recipients merged back are the user recipients that
  [[metabase.pulse.models.pulse/maybe-filter-pulses-recipients]] removes for `viewer`, each in the channel that
  [[delivery/restore-hidden-recipients]] chooses.

  Only Metabase-user recipients are merged back. Raw email addresses stay visible, so they remain the
  caller's to add or remove."
  [pulse-updates pulse-before-update viewer]
  (let [hidden (models.pulse/hidden-user-ids viewer pulse-before-update)]
    (cond-> pulse-updates
      (and (seq hidden) (seq (:channels pulse-updates)))
      (update :channels delivery/restore-hidden-recipients
              (:channels pulse-before-update)
              #(filter (comp hidden :id) (:recipients %))
              (fn [channel recipients]
                (cond-> channel
                  (seq recipients) (assoc :recipients (m/distinct-by stored/recipient-key
                                                                     (concat (:recipients channel) recipients)))))))))

(defn- updated-pulse
  "`existing` with `updates` applied: the columns and `:cards` and `:channels` that `updates` holds. A nil `:name`,
  `:skip_if_empty`, `:archived`, `:parameters`, `:cards` or `:channels` leaves the existing value, without the stored
  keys that the API no longer accepts. The recipients `viewer` may not see stay."
  [existing updates viewer]
  (let [updates  (maybe-add-recipients updates existing viewer)
        existing (pulse.write/without-undeclared-keys existing)]
    (-> (merge existing
               (select-keys updates [:collection_id :collection_position])
               (into {} (filter (comp some? val)) (select-keys updates [:name :skip_if_empty :archived :parameters])))
        (assoc :cards (mapv models.pulse/card->ref (or (:cards updates) (:cards existing)))
               :channels (or (:channels updates) (:channels existing))))))

(defn update-draft
  "A draft of `actor`'s update of `existing`, a subscription as [[models.pulse/retrieve-pulse]] gives it, with
  `updates`, a map of the columns to change and the new `:cards` and `:channels`, which replace the existing ones but
  keep the recipients `actor` may not see. `updates` that name a user whom `actor` may not see fail the draft's checks,
  also when that user is a recipient already. A dashboard subscription stays in the collection of its dashboard, and it
  has no pin position: an update with another `:collection_id` or `:collection_position` fails the draft's checks.
  Values equal to the stored ones are accepted. Throws an HTTP error when a check of the stored subscription fails."
  [existing updates actor]
  (check-card-refs! (:cards updates))
  (pulse.write/write-draft actor (updated-pulse existing updates actor) existing (:channels updates)))

(mu/defn update-pulse! :- [:maybe (ms/InstanceOf :model/Pulse)]
  "Write the update of `write`, a sealed [[SubscriptionWrite]] with an existing subscription, and return the updated
  subscription. Throws a 500 for any other `write`."
  [write :- (ms/InstanceOfClass SubscriptionWrite)]
  (u.rec/check-instance! SubscriptionWrite write)
  (pulse.write/check-existing! write true)
  (let [existing (pulse.write/existing write)
        stored   (pulse.write/stored write)
        id       (:id existing)]
    (t2/with-transaction [_conn]
      ;; If the collection or position changed with this update, we might need to fixup the old and/or new collection,
      ;; depending on what changed.
      (collection/maybe-reconcile-collection-position! (select-keys existing [:collection_id :collection_position])
                                                       (select-keys (stored/stored->map stored) [:collection_id :collection_position]))
      (models.pulse/update-pulse! write))
    (models.pulse/retrieve-pulse id)))

(defn send-test-pulse!
  "Send the subscription of `test`, a sealed [[TestSend]], once and without storing it. Throws a 500 for anything
  else."
  [test]
  (u.rec/check-instance! TestSend test)
  (notification/with-default-options {:notification/sync? true}
    (pulse.send/send-pulse! (pulse.write/tested-pulse test))))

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
                     [:skip_if_empty {:optional true} [:maybe :boolean]]
                     [:collection_id {:optional true} [:maybe ms/PositiveInt]]
                     [:collection_position {:optional true} [:maybe ms/PositiveInt]]
                     [:archived      {:optional true} [:maybe :boolean]]
                     [:parameters    {:optional true} [:maybe [:sequential ::parameters.schema/parameter]]]]]
  (let [actor    (models.notification/current-viewer)
        existing (api/check-404 (models.pulse/retrieve-pulse id))]
    (->> (update-pulse!
          (try
            (pulse.write/seal! (update-draft existing pulse-updates actor))
            (catch clojure.lang.ExceptionInfo e
              (delivery/refuse-update! e existing (pulse.write/current-user-may-edit? existing)))))
         (models.pulse/maybe-filter-pulse-recipients actor))))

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
            ;; Callers can echo a saved subscription. Treat the send as a draft.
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
                  (dissoc :id)
                  (assoc :creator_id api/*current-user-id*)
                  (assoc :disable_links
                         (embed.util/is-modular-embedding-or-modular-embedding-sdk-request? request)))]
    (-> (pulse.write/test-draft (models.notification/current-viewer) pulse)
        pulse.write/seal-test!
        send-test-pulse!))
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

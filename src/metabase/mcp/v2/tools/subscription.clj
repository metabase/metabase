(ns metabase.mcp.v2.tools.subscription
  "The v2 MCP `subscription_write` tool: scheduled delivery of a dashboard — \"send me this
   dashboard every Monday morning\".

   Backed by `notification/dashboard` notifications, written through the same create/update fns
   `/api/notification` calls ([[metabase.notification.api/create-notification!]] and
   [[metabase.notification.api/update-notification!]]), so its permission rules, recipient
   restore, validation and audit events are inherited.

   The tool speaks one delivery target at a time — a channel type and a recipient list — while a
   dashboard notification is a list of handlers sharing one schedule. Writes therefore patch the
   one handler of the named type and leave the others alone, so a subscription the app created
   with both email and Slack survives an edit here. The update spec deletes the subscription and
   handler rows a body omits, so every update reads the stored notification first and writes its
   rows back whole, with only the caller's fields replaced."
  (:require
   [clojure.string :as str]
   [medley.core :as m]
   [metabase.api.common :as api]
   [metabase.channel.settings :as channel.settings]
   [metabase.mcp.db :as mcp.db]
   [metabase.mcp.scope :as mcp.scope]
   [metabase.mcp.v2.common :as common]
   [metabase.mcp.v2.message :as message]
   [metabase.mcp.v2.projections :as projections]
   [metabase.mcp.v2.recipients :as mcp.recipients]
   [metabase.mcp.v2.redaction :as redaction]
   [metabase.mcp.v2.registry :as registry]
   [metabase.mcp.v2.resolve :as v2.resolve]
   [metabase.mcp.v2.write :as v2.write]
   [metabase.metabot.scope :as metabot.scope]
   [metabase.models.interface :as mi]
   [metabase.notification.api :as notification.api]
   [metabase.premium-features.core :as premium-features]
   [metabase.util :as u]
   [metabase.util.cron :as u.cron]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

;;; ------------------------------------------------- Schedule -----------------------------------------------------

(def ^:private schedule-fields-used
  "The schedule fields [[metabase.util.cron/schedule-map->cron-string]] reads, per schedule type.
   Anything outside its type's set is dropped on the floor. Mirrors `alert_write`'s table over this
   tool's vocabulary, which has no `:schedule_minute`."
  {"hourly"  #{}
   "daily"   #{:schedule_hour}
   "weekly"  #{:schedule_hour :schedule_day}
   "monthly" #{:schedule_hour :schedule_frame :schedule_day}})

(def ^:private schedule-field-advice
  "What to do instead, per field a schedule type doesn't read."
  {:schedule_hour  (message/raw (str "an hourly schedule sends every hour — use \"daily\", \"weekly\", "
                                     "or \"monthly\" to send at one hour"))
   :schedule_day   (message/raw (str "use \"weekly\", or \"monthly\" with \"schedule_frame\" \"first\" or \"last\", "
                                     "to send on a weekday"))
   :schedule_frame (message/raw "only a monthly schedule sends on a frame of the month")})

(defn- check-ignored-schedule-fields!
  "Reject a schedule field the caller's `schedule_type` doesn't read. The cron compiler drops such
   a field silently, so the subscription would deliver on a schedule nobody asked for while the
   call reports success — `{hourly, schedule_hour 9}` sends 24 times a day, not once
   at nine. Only a non-nil value counts: the strict-client transform lists every property as
   required and spells \"no value\" as null, so a filled-in null is an omission, not a request."
  [{:keys [schedule_type] :as schedule}]
  (let [used    (get schedule-fields-used schedule_type #{})
        ignored (->> (keys schedule-field-advice)
                     (filter #(some? (get schedule %)))
                     (remove used)
                     sort
                     first)]
    (when ignored
      (common/throw-teaching-error
       (message/msg ["%s %s schedule doesn't use %s, so it would be ignored — %s."]
                    (message/raw (if (= "hourly" schedule_type) "An" "A"))
                    schedule_type (name ignored) (schedule-field-advice ignored))))))

(defn- check-schedule!
  "Reject a schedule the cron compiler would mis-encode: one missing a field its type needs, or one
   carrying a field its type doesn't read. The compiler would otherwise fill an omitted hour with
   midnight and drop a surplus field, silently picking a send time the caller never asked for.
   Kept in step with `alert_write`'s check of the same vocabulary, so an agent that has learned one
   tool's schedule has learned the other's."
  [{:keys [schedule_type schedule_hour schedule_day schedule_frame] :as schedule}]
  (letfn [(require! [v field explanation]
            (when (nil? v)
              (common/throw-teaching-error
               (message/msg ["A %s schedule needs %s — %s."]
                            schedule_type field explanation))))]
    (case schedule_type
      "hourly"  nil
      "daily"   (require! schedule_hour "schedule_hour" (message/raw "the hour of the day to send, 0-23"))
      "weekly"  (do (require! schedule_hour "schedule_hour" (message/raw "the hour of the day to send, 0-23"))
                    (require! schedule_day "schedule_day" (message/raw "the day of the week, e.g. \"mon\"")))
      "monthly" (do (require! schedule_hour "schedule_hour" (message/raw "the hour of the day to send, 0-23"))
                    (require! schedule_frame "schedule_frame" (message/raw "\"first\", \"mid\", or \"last\""))
                    (when (and (= "mid" schedule_frame) schedule_day)
                      (common/throw-teaching-error
                       (message/msg [(str "A monthly schedule with \"schedule_frame\" \"mid\" sends on the 15th, "
                                          "so it cannot also take a \"schedule_day\" — drop \"schedule_day\", "
                                          "or use \"schedule_frame\" \"first\" or \"last\" "
                                          "to send on a particular weekday.")]))))))
  (check-ignored-schedule-fields! schedule))

(defn- cron-subscriptions
  "The one cron subscription a dashboard notification sends on, compiled from `schedule`. Every
   schedule this tool accepts has minute 0, so it is one of the four kinds `/api/notification`
   allows on a dashboard."
  [schedule]
  (check-schedule! schedule)
  [{:type          :notification-subscription/cron
    :cron_schedule (u.cron/schedule-map->cron-string schedule)}])

;;; ------------------------------------------------- Handlers -----------------------------------------------------

(defn- email-recipients
  "The email-handler recipients of the tool's flat recipient list: an integer is a Metabase user,
   a string is a bare email address."
  [recipients]
  (mapv (fn [[kind value]]
          (case kind
            :user  {:type :notification-recipient/user :user_id value}
            :email {:type :notification-recipient/raw-value :details {:value value}}))
        (mcp.recipients/classify-all recipients)))

(defn- slack-recipient
  "The single raw-value recipient a Slack handler carries: the cached channel's display name plus
   its `channel_id`, which the sender prefers so that delivery survives a channel rename. An
   unknown name is rejected here rather than at send time, hours later."
  [slack-channel]
  (when-not (channel.settings/slack-configured?)
    (common/throw-teaching-error
     (message/msg [(str "Slack is not connected to this Metabase — ask an admin "
                        "to set it up in Admin settings, or use channel \"email\".")])))
  (when (str/blank? slack-channel)
    (common/throw-teaching-error
     (message/msg [(str "channel \"slack\" needs a slack_channel — the name "
                        "of the channel to post to, e.g. \"data-team\".")])))
  (let [entry        (channel.settings/find-cached-slack-channel-or-username slack-channel)
        display-name (:display-name entry)]
    (when-not display-name
      (common/throw-teaching-error
       (message/msg [(str "Metabase can't see a Slack channel or user named %s, so a subscription to it would "
                          "deliver nowhere — check the name, or invite the Metabase Slack app to the channel.")]
                    slack-channel)))
    {:type    :notification-recipient/raw-value
     :details {:value display-name :channel_id (:id entry)}}))

(defn- handler-channel-type
  "The tool's name for `handler`'s channel type: `channel/email` is \"email\"."
  [handler]
  (some-> (:channel_type handler) u/qualified-name (str/replace #"^channel/" "")))

(defn- build-handler
  "Merge the caller's delivery arguments onto `existing` (the subscription's current handler of
   this type, or nil when there isn't one yet). Only the arguments actually present change, so a
   caller who sends just a Slack channel keeps the handler's `details` (subject, attach PDF,
   attachment-only) that the app sets, and its row, since the preserved `:id` makes the update
   patch rather than recreate it."
  [existing channel-type {:keys [recipients slack_channel] :as args}]
  (when (and (= "slack" channel-type) (contains? args :recipients))
    (common/throw-teaching-error
     (message/msg [(str "A Slack subscription posts to a channel and has no recipient list "
                        "— drop recipients, or use channel \"email\" to send to people.")])))
  (when (and (= "email" channel-type) (contains? args :recipients) (empty? recipients))
    (common/throw-teaching-error
     (message/msg [(str "An empty recipients list would deliver this subscription to nobody — pass at least one "
                        "user id or email address, or omit recipients to leave the current recipients alone.")])))
  (when (and (= "email" channel-type) slack_channel)
    (common/throw-teaching-error
     (message/msg [(str "\"slack_channel\" only applies to a Slack subscription — pass channel "
                        "\"slack\" to post there, or drop slack_channel to keep delivering by email.")])))
  (case channel-type
    "email" (assoc existing
                   :channel_type :channel/email
                   :recipients   (cond
                                   (contains? args :recipients) (email-recipients recipients)
                                   (seq (:recipients existing)) (:recipients existing)
                                   :else [{:type    :notification-recipient/user
                                           :user_id api/*current-user-id*}]))
    "slack" (assoc existing
                   :channel_type :channel/slack
                   :recipients   (if (or slack_channel (empty? (:recipients existing)))
                                   [(slack-recipient slack_channel)]
                                   (:recipients existing)))
    ;; A handler of another type (an http webhook, say) is one `target-channel-type` reaches by
    ;; reading an existing subscription's only handler. Without this the `case` throws an
    ;; IllegalArgumentException that surfaces as a bare "Internal error".
    (common/throw-teaching-error
     (message/msg [(str "This subscription delivers over %s, which this tool cannot edit "
                        "— it handles \"email\" and \"slack\". Edit it in Metabase, or "
                        "create a separate email or Slack subscription for the dashboard.")]
                  channel-type))))

(defn- target-channel-type
  "Which of the subscription's handlers this call edits. Explicit `channel` wins; otherwise a
   subscription with exactly one handler is unambiguous. A subscription with several handlers has
   to be told, rather than have one picked for it."
  [channel existing-handlers]
  (or channel
      (when (= 1 (count existing-handlers))
        (handler-channel-type (first existing-handlers)))
      (common/throw-teaching-error
       (message/msg [(str "This subscription delivers to %d channels, so pass \"channel\" "
                          "(\"email\" or \"slack\") to say which one to change.")]
                    (count existing-handlers)))))

(defn- channel-affecting?
  "Does `args` ask for a change to the delivery channel at all? An update that only touches the
   schedule, `archived` or `parameters` writes the stored handlers back unchanged."
  [args]
  (boolean (some #(contains? args %) [:channel :slack_channel :recipients])))

(defn- patched-handlers
  "The subscription's full handler list with the targeted one replaced in place (or one appended). The
   update treats `:handlers` as definitive — anything omitted is deleted — so the handlers this call
   doesn't touch ride along unchanged. `handler-id` names the handler to edit; without it the only
   handler of the channel type is edited, and several of that type are a teaching error."
  [existing-handlers channel handler-id args]
  (let [target       (if handler-id
                       (or (m/find-first #(= handler-id (:id %)) existing-handlers)
                           (common/throw-teaching-error
                            (message/msg ["This subscription has no handler %s. Its handler ids are: %s."]
                                         handler-id
                                         (common/list-message (mapv :id existing-handlers)))))
                       (let [channel-type (target-channel-type channel existing-handlers)
                             of-type      (filterv #(= channel-type (handler-channel-type %)) existing-handlers)]
                         (when (< 1 (count of-type))
                           (common/throw-teaching-error
                            (message/msg [(str "This subscription has %d %s handlers, so pass \"handler_id\" "
                                               "to say which one to change. Their ids are: %s.")]
                                         (count of-type) channel-type (common/list-message (mapv :id of-type)))))
                         (or (first of-type) {:channel_type channel-type})))
        channel-type (handler-channel-type target)]
    (when (and channel (not= channel channel-type))
      (common/throw-teaching-error
       (message/msg ["Handler %s delivers over %s, not %s — drop \"channel\", or pass the id of a %s handler."]
                    (:id target) channel-type channel channel)))
    (let [patched (build-handler (when (:id target) target) channel-type args)]
      (if (:id target)
        (mapv #(if (= (:id target) (:id %)) patched %) existing-handlers)
        (conj (vec existing-handlers) patched)))))

;;; ------------------------------------------------ Parameters ----------------------------------------------------

(defn- resolve-parameters
  "Validate that every `{id, value}` names a parameter the dashboard actually has. A subscription
   stores only the id and value; the dashboard's own definition of the parameter is merged in at
   send time, so an id that matches nothing is stored and then silently ignored.

   Refused outright without the `dashboard-subscription-filters` feature: the send-time merge is the
   EE half of `notification.payload.impl.dashboard/the-parameters`, and the OSS one returns the
   dashboard's own parameters untouched. Storing the pairs there would report a filtered subscription
   that delivers unfiltered."
  [parameters dashboard-parameters]
  (when (and (seq parameters) (not (premium-features/enable-dashboard-subscription-filters?)))
    (common/throw-teaching-error
     (message/msg [(str "Filtered subscriptions need the dashboard-subscription-filters feature, which this "
                        "instance doesn't have — the filter values would be stored and then ignored at send "
                        "time. Omit \"parameters\" to subscribe to the dashboard's own default filter values.")])))
  (let [known (into #{} (map (comp u/qualified-name :id)) dashboard-parameters)]
    (doseq [{param-id :id} parameters]
      (when-not (contains? known param-id)
        (common/throw-teaching-error
         (message/msg ["The dashboard has no parameter %s. Its parameter ids are: %s."]
                      param-id
                      (if (seq known) (common/list-message (sort known)) (message/raw "(none)"))))))
    (mapv #(select-keys % [:id :value]) parameters)))

;;; -------------------------------------------------- Create ------------------------------------------------------

(defn- subscription-dashcards
  "The dashboard's card-backed dashcards, in layout order. Virtual dashcards (text, headings,
   links) have no card and are skipped. Each card is read-checked, since subscribing to it
   delivers its results. A dashboard with no cards is a teaching error."
  [dashboard]
  (let [dashcards (into []
                        (filter #(int? (:id (:card %))))
                        (sort-by (juxt #(or (:row %) 0) #(or (:col %) 0)) (:dashcards dashboard)))]
    (run! api/read-check (t2/hydrate (mapv :card dashcards) :can_read))
    (when (empty? dashcards)
      (common/throw-teaching-error
       (message/msg [(str "This dashboard has no cards to send — a subscription needs at "
                          "least one saved question, model, or metric on the dashboard.")])))
    dashcards))

(defn- subscription-response
  [notification]
  (projections/project :subscription :concise
                       (projections/notification-row
                        (redaction/hydrate-and-redact-notification notification))))

(defn- create!
  [{:keys [dashboard_id channel parameters skip_if_empty schedule] :as args}]
  (when (contains? args :handler_id)
    (common/throw-teaching-error
     (message/msg ["\"handler_id\" applies to method \"update\" only — a new subscription has no handlers yet."])))
  (let [dashboard (-> (v2.resolve/resolve-and-read :model/Dashboard dashboard_id)
                      (t2/hydrate [:dashcards :card]))
        dashcards (subscription-dashcards dashboard)]
    (subscription-response
     (notification.api/create-notification!
      {:payload_type  :notification/dashboard
       :active        true
       :creator_id    api/*current-user-id*
       :payload       {:dashboard_id                     (:id dashboard)
                       :skip_if_empty                    (boolean skip_if_empty)
                       :parameters                       (resolve-parameters parameters (:parameters dashboard))
                       :dashboard_subscription_dashcards (notification.api/dashboard-subscription-dashcards dashcards)}
       :subscriptions (cron-subscriptions schedule)
       :handlers      [(build-handler nil (or channel "email") args)]}))))

;;; -------------------------------------------------- Update ------------------------------------------------------

(defn- fetch-subscription
  "The stored subscription as the whole hydrated notification an update writes back. Notifications
   have no entity_id column, so a non-numeric id is a teaching error rather than a lookup.

   GHY-4217: unreadable, unwritable, and nonexistent all collapse to the same not-found. A
   recipient can read a subscription without being able to edit it, so answering that case with a
   403 would tell targets apart from strangers — an existence oracle. Checking write here, before
   [[update!]] resolves parameter ids against the dashboard, classifies recipients or names the
   handler topology, keeps those answers from a caller who only satisfies `can-read?`. Card alerts
   share the notification id space but have their own tool, so one collapses to not-found too."
  [id]
  (when-not (int? id)
    (common/throw-teaching-error (message/msg ["Subscriptions take a numeric id — they have no entity_id."])))
  (let [notification (some-> (mcp.db/notification-by-payload-type id :notification/dashboard) (t2/hydrate :payload))]
    (when-not (and notification
                   (mi/can-read? (t2/hydrate notification :can_read))
                   (mi/can-write? (t2/hydrate notification :can_write)))
      (common/throw-not-found :subscription id))
    (notification.api/fetch-notification id)))

(defn- update!
  [id {:keys [channel handler_id parameters skip_if_empty archived schedule] :as args}]
  (when (contains? args :dashboard_id)
    (common/throw-teaching-error
     (message/msg [(str "\"dashboard_id\" can't be changed on an existing subscription — "
                        "create a new subscription to the other dashboard instead.")])))
  (when-not (some #(contains? args %) [:schedule :channel :slack_channel :recipients
                                       :parameters :skip_if_empty :archived])
    (common/throw-teaching-error
     (message/msg [(str "Nothing to update — pass at least one of schedule, channel, "
                        "slack_channel, recipients, parameters, skip_if_empty, or archived.")])))
  (let [existing     (fetch-subscription id)
        dashboard-id (-> existing :payload :dashboard_id)]
    ;; The permission rejection [[fetch-subscription]] has to hide is already spent; any 403 from
    ;; here on is about the edit itself, and says so. Only the payload columns the caller changes
    ;; are sent: the update leaves the others, and the payload's dashcards, as they are.
    (subscription-response
     (notification.api/update-notification!
      id
      (cond-> {:payload_type  :notification/dashboard
               :payload       {:dashboard_id dashboard-id}
               :subscriptions (:subscriptions existing)
               :handlers      (:handlers existing)}
        (contains? args :archived)      (assoc :active (not archived))
        (contains? args :skip_if_empty) (assoc-in [:payload :skip_if_empty] (boolean skip_if_empty))
        (contains? args :parameters)    (assoc-in [:payload :parameters]
                                                  (resolve-parameters parameters
                                                                      (mcp.db/dashboard-parameters dashboard-id)))
        schedule                        (assoc :subscriptions (cron-subscriptions schedule))
        (channel-affecting? args)       (assoc :handlers (patched-handlers (:handlers existing) channel handler_id args)))))))

;;; -------------------------------------------------- Schema ------------------------------------------------------

(def ^:private schedule-schema
  [:map {:closed true
         :description "When to deliver. Metabase sends at the top of the hour, in the instance's report time zone."}
   [:schedule_type {:description "How often to send."}
    [:enum "hourly" "daily" "weekly" "monthly"]]
   [:schedule_hour {:optional true
                    :description "Hour of the day to send, 0-23. Required for daily, weekly, and monthly."}
    [:maybe [:int {:min 0 :max 23}]]]
   [:schedule_day {:optional true
                   :description (str "Day of the week. Required for weekly; with a monthly "
                                     "schedule_frame of \"first\" or \"last\" it picks that weekday "
                                     "of the month.")}
    [:maybe [:enum "sun" "mon" "tue" "wed" "thu" "fri" "sat"]]]
   [:schedule_frame {:optional true
                     :description (str "Which part of the month to send on. Required for monthly. "
                                       "\"mid\" is the 15th and takes no schedule_day.")}
    [:maybe [:enum "first" "mid" "last"]]]])

(def ^:private subscription-write-args-schema
  [:map {:closed true}
   [:method
    [:enum {:description (str "\"create\" subscribes to the dashboard named by `dashboard_id`; "
                              "\"update\" edits the subscription named by `id`.")}
     "create" "update"]]
   [:id {:optional true}
    [:maybe [:or
             [:int {:description "Numeric id of the subscription to update."}]
             [:string {:description "The same numeric id as a string. Subscriptions have no entity_id."}]]]]
   [:dashboard_id {:optional true}
    [:maybe [:or
             [:int {:description "Numeric id of the dashboard to deliver."}]
             [:string {:description "21-character entity_id of the dashboard to deliver."}]]]]
   [:schedule {:optional true} [:maybe schedule-schema]]
   [:channel {:optional true}
    [:maybe [:enum {:description (str "Where to deliver. Defaults to \"email\" on create; on update, "
                                      "to the subscription's channel when it has exactly one.")}
             "email" "slack"]]]
   [:handler_id {:optional true}
    [:maybe [:int {:description (str "Update only: numeric id of the handler (one delivery channel, from the "
                                     "subscription's handlers) to edit. Required when the subscription has "
                                     "more than one handler of that channel type.")}]]]
   [:slack_channel {:optional true}
    [:maybe [:string {:description "Slack channel or username to post to, e.g. \"data-team\". Required for channel \"slack\"."}]]]
   [:recipients {:optional true}
    [:maybe [:sequential {:description (str "Who gets the email: numeric user ids, or raw email "
                                            "addresses for people without a Metabase account. "
                                            "Defaults to you. On update this replaces the current list.")}
             [:or [:int {:description "Numeric id of a Metabase user."}]
              [:string {:min 1 :description "An email address."}]]]]]
   [:parameters {:optional true}
    [:maybe [:sequential {:description (str "Filter values applied to the dashboard before it is "
                                            "sent, making a filtered subscription. Only ids the "
                                            "dashboard actually has are accepted.")}
             [:map {:closed true}
              [:id [:string {:min 1 :description "Id of a dashboard parameter (from a dashboard read)."}]]
              [:value [:any {:description "Value to filter by: a scalar, or an array for a multi-select parameter."}]]]]]]
   [:skip_if_empty {:optional true}
    [:maybe [:boolean {:description "When true, no email is sent if every card comes back empty. Default false."}]]]
   [:archived {:optional true}
    [:maybe [:boolean {:description (str "Update only: true pauses the subscription, false resumes it. "
                                         "This is the only removal path.")}]]]])

(def ^:private subscription-write-entry
  {:create-required [:dashboard_id :schedule]})

(defn- check-query-execute-scope!
  "A subscription is a scheduled run of every question on its dashboard with the results delivered,
   so establishing one — or redirecting where one delivers — needs the same scope that seeing those
   results in-session would. The send itself happens later, tokenlessly, under the creator's
   permissions; this check at write time is the only place the token's scopes can bound that
   deferred execution. Mirrors alert_write's check of the same scope."
  [token-scopes action]
  (when-not (mcp.scope/matches? token-scopes metabot.scope/agent-query-run)
    (common/throw-insufficient-scope!
     (message/msg [(str "%s runs the dashboard's questions and delivers the results, which requires "
                        "the %s scope — this token can manage subscriptions but not execute queries.")]
                  action (message/raw metabot.scope/agent-query-run))
     metabot.scope/agent-query-run)))

(defn- execute-scope-trigger
  "The reason [[check-query-execute-scope!]] should refuse `updates` with, or nil when the update
   commits the subscription to nothing it wasn't already committed to. Every field that newly puts
   the dashboard in front of the scheduler counts, not just the delivery target: resuming a paused
   subscription restarts the sends, and a new schedule changes how often they happen. Pausing
   (`archived: true`) is deliberately absent — a kill switch must never need more scope than the
   thing it kills. The subscription's stored state is not consulted, so `archived: false` on a live
   subscription is refused too: telling that no-op from a real resume would take a read the token
   may not be entitled to. Mirrors alert_write's trigger set."
  [updates]
  (cond
    (some #(contains? updates %) [:channel :slack_channel :recipients])
    (message/raw "Changing where a subscription delivers")

    (false? (:archived updates))
    (message/raw "Resuming a paused subscription")

    (contains? updates :schedule)
    (message/raw "Changing a subscription's schedule")))

(registry/deftool subscription-write
  "Create or update a dashboard subscription — scheduled delivery of a whole dashboard, e.g. \"send me this dashboard
  every Monday morning\". method: \"create\" requires dashboard_id and schedule; method: \"update\" requires id and
  accepts archived (true pauses it, false resumes it — there is no hard delete). The server assembles what
  gets sent from the dashboard's own cards, so you never list them. schedule is {schedule_type: \"hourly\" | \"daily\"
  | \"weekly\" | \"monthly\", schedule_hour?, schedule_day?, schedule_frame?} — daily and up need schedule_hour,
  weekly also needs schedule_day, monthly needs schedule_frame. channel is \"email\" (default) or \"slack\"; Slack
  needs slack_channel, email takes recipients (user ids or raw email addresses, defaulting to you). parameters
  ({id, value} pairs naming the dashboard's own filters) makes a filtered subscription. On update, only the fields
  you pass change: a schedule-only update keeps the recipients, and a recipients list replaces the current one.
  A subscription that already delivers to both email and Slack needs channel to say which to edit, and one with
  two handlers of the same channel needs handler_id; the other handlers are kept as they are. Creating a
  subscription, changing its delivery or its schedule, or resuming a paused one additionally requires the
  agent:query:run scope — the subscription runs the dashboard's questions and delivers the results. Pausing one
  never does. This is for dashboards on a schedule — use alert_write for a
  question that fires on a condition. Requires read permission on the dashboard; only its creator (or an admin) can
  update it."
  {:name           "subscription_write"
   :default-access :allowed
   :scope          metabot.scope/agent-delivery-write
   ;; `destructiveHint`: `archived: true` pauses the subscription, and an update can replace the recipients.
   ;; `openWorldHint`: it sends to email addresses and Slack channels outside Metabase.
   :annotations    {:readOnlyHint false, :destructiveHint true, :openWorldHint true}
   :args           subscription-write-args-schema}
  [args {:keys [token-scopes]}]
  (let [[op a b] (v2.write/dispatch-write subscription-write-entry args)
        row      (case op
                   :create (do (check-query-execute-scope! token-scopes (message/raw "Creating a subscription"))
                               (create! a))
                   :update (do (when-let [reason (execute-scope-trigger b)]
                                 (check-query-execute-scope! token-scopes reason))
                               (update! a b)))]
    (common/success-content
     (v2.write/readback token-scopes [metabot.scope/agent-content-read] row nil))))

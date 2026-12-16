(ns metabase.app-db.custom-migrations.pulse-to-notification
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [clojurewerkz.quartzite.scheduler :as qs]
   [clojurewerkz.quartzite.triggers :as triggers]
   [metabase.app-db.connection :as mdb.connection]
   [metabase.app-db.custom-migrations.util :as custom-migrations.util]
   [metabase.util :as u]
   [metabase.util.encryption :as encryption]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [toucan2.core :as t2]
   [toucan2.execute :as t2.execute])
  (:import
   (java.sql Connection SQLException SQLNonTransientConnectionException SQLTimeoutException
             SQLTransientConnectionException Statement)))

(set! *warn-on-reflection* true)

(defn- cron-string
  "Build a cron string from key-value pair parts."
  [{:keys [seconds minutes hours day-of-month month day-of-week year]}]
  (str/join " " [(or seconds      "0")
                 (or minutes      "0")
                 (or hours        "*")
                 (or day-of-month "*")
                 (or month        "*")
                 (or day-of-week  "?")
                 (or year         "*")]))

(def ^:private day-of-week->cron
  {"sun"  1
   "mon"  2
   "tue"  3
   "wed"  4
   "thu"  5
   "fri"  6
   "sat"  7})

(defn- frame->cron [frame day-of-week]
  (if day-of-week
    ;; specific days of week like Mon or Fri
    (assoc {:day-of-month "?"}
           :day-of-week (case frame
                          "first" (str (day-of-week->cron day-of-week) "#1")
                          "last"  (str (day-of-week->cron day-of-week) "L")))
    ;; specific CALENDAR DAYS like 1st or 15th
    (assoc {:day-of-week "?"}
           :day-of-month (case frame
                           "first" "1"
                           "mid"   "15"
                           "last"  "L"))))

(defn- schedule-map->cron-string
  "Convert the frontend schedule map into a cron string."
  [{day-of-week :schedule_day, hour :schedule_hour, minute :schedule_minute,
    frame :schedule_frame,  schedule-type :schedule_type}]
  (cron-string (case (keyword schedule-type)
                 :hourly  {:minutes minute}
                 :daily   {:hours (or hour 0)}
                 :weekly  {:hours       hour
                           :day-of-week  (day-of-week->cron day-of-week)
                           :day-of-month "?"}
                 :monthly (assoc (frame->cron frame day-of-week)
                                 :hours hour))))

(defn- create-notification!
  "Create a new notification with `subscriptions`.
  Return the created notification."
  [notification subscriptions handlers+recipients]
  (let [notification-card-id (t2/insert-returning-pk! :notification_card (:payload notification))
        instance             (t2/insert-returning-instance! :notification (-> notification
                                                                              (dissoc :payload)
                                                                              (assoc :payload_id notification-card-id)))
        notification-id      (:id instance)]
    (when (seq subscriptions)
      (t2/insert! :notification_subscription (map #(assoc % :notification_id notification-id) subscriptions)))
    (doseq [handler handlers+recipients]
      (let [recipients (:recipients handler)
            handler    (-> handler
                           (dissoc :recipients)
                           (assoc :notification_id notification-id))
            handler-id (t2/insert-returning-pk! :notification_handler handler)]
        (when (seq recipients)
          (t2/insert! :notification_recipient (map #(assoc % :notification_handler_id handler-id) recipients)))))
    instance))

(defn- hydrate-recipients
  [pcs]
  (when (seq pcs)
    (let [pc-id->recipients (group-by :pulse_channel_id
                                      (t2/select :pulse_channel_recipient :pulse_channel_id [:in (map :id pcs)]))]
      (map (fn [pc]
             (assoc pc :recipients (get pc-id->recipients (:id pc))))
           pcs))))

(defn- send-pulse-trigger-key
  [pulse-id schedule-map]
  (triggers/key (format "metabase.task.send-pulse.trigger.%d.%s"
                        pulse-id (-> schedule-map
                                     schedule-map->cron-string
                                     (str/replace " " "_")))))

(defn- alert->notification!
  "Create a new notification with `subsciptions`.
  Return the created notifications."
  [scheduler pulse]
  (let [pulse-id   (:id pulse)
        pcs        (hydrate-recipients (t2/select :pulse_channel :pulse_id pulse-id :enabled true))
        ;; alerts have one pulse-card, but to be safe we select the latest one by id
        pulse-card (t2/select-one :pulse_card :pulse_id pulse-id {:order-by [[:id :desc]]})]
    ;; the old schema allow one alert to have multiple pulse-channels. Practically they all have the same schedule
    ;; but to be safe we group them by schedule and create a notification for each group
    (doall
     (for [pcs (vals (group-by (juxt :schedule_type :schedule_hour :schedule_day :schedule_frame) pcs))]
       (let [notification  {:payload_type "notification/card"
                            :payload      {:card_id        (:card_id pulse-card)
                                           :send_once      (true? (:alert_first_only pulse))
                                           :send_condition (if (= "goal" (:alert_condition pulse))
                                                             (if (:alert_above_goal pulse)
                                                               "goal_above"
                                                               "goal_below")
                                                             "has_result")
                                           :created_at     (:created_at pulse)
                                           :updated_at     (:updated_at pulse)}
                            :active       (not (:archived pulse))
                            :creator_id   (:creator_id pulse)
                            :created_at   (:created_at pulse)
                            :updated_at   (:updated_at pulse)}
             pc            (first pcs)
             subscriptions [{:type          "notification-subscription/cron"
                             :cron_schedule (schedule-map->cron-string pc)
                             :created_at    (:created_at (first pcs))}]
             handlers      (map (fn [pc]
                                  (merge
                                   {:active (:enabled pc)}
                                   (case (:channel_type pc)
                                     "email"
                                     {:channel_type "channel/email"
                                      :template_id  nil
                                      :recipients   (concat
                                                     (map (fn [recipient]
                                                            {:type "notification-recipient/user"
                                                             :user_id (:user_id recipient)})
                                                          (:recipients pc))
                                                     (map (fn [email]
                                                            {:type "notification-recipient/raw-value"
                                                             :details (json/encode {:value email})})
                                                          (some-> pc :details json/decode (get "emails"))))}
                                     "slack"
                                     {:channel_type "channel/slack"
                                      :template_id  nil
                                      :recipients   [{:type "notification-recipient/raw-value"
                                                      :details (json/encode {:value (-> pc :details json/decode (get "channel"))})}]}
                                     "http"
                                     {:channel_type "channel/http"
                                      :channel_id    (:channel_id pc)})))
                                pcs)]
         (qs/delete-trigger scheduler (send-pulse-trigger-key pulse-id pc))
         (create-notification! notification subscriptions handlers))))))

(defn migrate-alerts!
  "Migrate alerts from `pulse` to `notification`."
  []
  (custom-migrations.util/with-temp-schedule! [scheduler]
    (run! #(alert->notification! scheduler %)
          (t2/reducible-query {:select [:*]
                               :from   [:pulse]
                               :where  [:and [:in :alert_condition ["rows" "goal"]] [:not :archived]]}))))

;;; ------------------------------------------- Dashboard subscriptions -------------------------------------------
;;; Pulses with a dashboard and no alert condition become dashboard notifications, one per distinct schedule of their
;;; channels, all with the pulse id as `legacy_pulse_id`. The pulse rows stay as they are.

(def ^:private subscription-page-size 200)

(def ^:private in-partition-size 1000)

(defn- subscription-cron
  "The cron string of a pulse channel schedule: seconds and minute 0, which the `cron-string->schedule-map` of
  `metabase.util.cron` reads back as the same schedule. Nil for a schedule no legacy kind describes. A missing hour
  is kept as the legacy trigger had it: hour 0 for daily, any hour for the others."
  [{:keys [schedule_type schedule_hour schedule_day schedule_frame]}]
  (let [dow (day-of-week->cron schedule_day)]
    (case schedule_type
      "hourly"  (cron-string {})
      "daily"   (cron-string {:hours (or schedule_hour 0)})
      "weekly"  (when dow
                  (cron-string {:hours schedule_hour :day-of-week dow :day-of-month "?"}))
      "monthly" (if schedule_day
                  (when (and dow (#{"first" "last"} schedule_frame))
                    (cron-string (assoc (frame->cron schedule_frame schedule_day) :hours schedule_hour)))
                  (when (#{"first" "mid" "last"} schedule_frame)
                    (cron-string (assoc (frame->cron schedule_frame nil) :hours schedule_hour))))
      nil)))

(defn- dashboard-trigger-key
  [pulse-id cron]
  (triggers/key (format "metabase.task.send-pulse.trigger.%d.%s" pulse-id (str/replace cron " " "_"))))

(defn- decode-details
  "The decoded `details` of a pulse channel, which is encrypted at rest when there is a key. An empty map when it
  cannot be read."
  [pulse-id pc]
  (try
    (let [details (some-> (:details pc) encryption/maybe-decrypt-accepting-plaintext json/decode)]
      (if (map? details) details {}))
    (catch Throwable e
      (log/warnf "Pulse %d: cannot read the details of its channel %d, treating them as empty: %s"
                 pulse-id (:id pc) (ex-message e))
      {})))

(defn- clean-subject
  "The subject as the handler details schema accepts it: trimmed, line breaks as spaces, at most 255 characters.
  Nil when nothing is left. Logs a change."
  [pulse-id pc-id subject]
  (when (some? subject)
    (let [cleaned (when (string? subject)
                    (let [s (-> subject str/trim (str/replace #"\r\n|\r|\n" " "))]
                      (not-empty (str/trim (subs s 0 (min 255 (count s)))))))]
      (when-not (= subject cleaned)
        (log/infof "Pulse %d: the subject of its channel %d was changed from %s to %s"
                   pulse-id pc-id (pr-str subject) (pr-str cleaned)))
      cleaned)))

(defn- parameter-with-id?
  [p]
  (let [id (when (map? p) (get p "id"))]
    (and (string? id) (not (str/blank? id)))))

(defn- clean-parameters
  "The pulse parameters as a JSON string for a notification, without the entries that have no id."
  [pulse-id parameters]
  (let [decoded (try (some-> parameters json/decode)
                     (catch Throwable _ ::unreadable))]
    (if-not (sequential? decoded)
      (do (log/warnf "Pulse %d: its parameters are not a list, so none are migrated" pulse-id)
          "[]")
      (let [kept (filterv parameter-with-id? decoded)]
        (when (not= (count kept) (count decoded))
          (log/warnf "Pulse %d: dropped %d parameter(s) without an id" pulse-id (- (count decoded) (count kept))))
        (json/encode kept)))))

(defn- recipient-details
  [m]
  (encryption/maybe-encrypt (json/encode m)))

(defn- channel->handler
  "The handler of the pulse channel `pc`, with its recipients, or nil, with a log, when it cannot be migrated. The
  handler of an archived pulse is active, as archiving turned its channels off."
  [pulse pc user-ids]
  (let [pulse-id (:id pulse)
        details  (decode-details pulse-id pc)
        base     {:active     (if (:archived pulse) true (boolean (:enabled pc)))
                  :created_at (:created_at pc)
                  :updated_at (:updated_at pc)
                  :details    (json/encode
                               (let [subject (clean-subject pulse-id (:id pc) (get details "subject"))]
                                 (cond-> {:attachment_only (true? (get details "attachment_only"))
                                          :include_pdf     (true? (get details "include_pdf"))}
                                   subject (assoc :subject subject))))}]
    (case (:channel_type pc)
      "email"
      (let [emails     (distinct (filter #(and (string? %) (not (str/blank? %))) (get details "emails")))
            recipients (concat
                        (map (fn [user-id] {:type "notification-recipient/user" :user_id user-id}) user-ids)
                        (map (fn [email] {:type    "notification-recipient/raw-value"
                                          :details (recipient-details {:value email})})
                             emails))]
        (if (seq recipients)
          (assoc base :channel_type "channel/email" :recipients recipients)
          (log/infof "Pulse %d: skipped its email channel %d, it has no recipients" pulse-id (:id pc))))

      "slack"
      (let [channel    (get details "channel")
            channel-id (get details "channel_id")]
        (if (and (string? channel) (not (str/blank? channel)))
          (assoc base
                 :channel_type "channel/slack"
                 :recipients   [{:type    "notification-recipient/raw-value"
                                 :details (recipient-details (cond-> {:value channel}
                                                               (string? channel-id) (assoc :channel_id channel-id)))}])
          (log/infof "Pulse %d: skipped its Slack channel %d, it has no channel" pulse-id (:id pc))))

      (log/infof "Pulse %d: skipped its %s channel %d, only email and Slack subscriptions are migrated"
                 pulse-id (pr-str (:channel_type pc)) (:id pc)))))

(defn- pulse-groups
  "The schedule groups of a pulse: a vector of `{:cron .. :channels [[pc handler] ..]}`, one for each distinct
  schedule of its channels that can be migrated."
  [pulse pcs pc-id->user-ids]
  (let [pulse-id (:id pulse)]
    (into []
          (keep (fn [pcs+handlers]
                  (let [pc   (ffirst pcs+handlers)
                        cron (subscription-cron pc)]
                    (if cron
                      {:cron cron :channels pcs+handlers}
                      (log/infof "Pulse %d: skipped its channels %s, their schedule %s has no cron form"
                                 pulse-id (pr-str (mapv (comp :id first) pcs+handlers))
                                 (pr-str (select-keys pc [:schedule_type :schedule_hour :schedule_day :schedule_frame])))))))
          (vals (group-by (comp (juxt :schedule_type :schedule_hour :schedule_day :schedule_frame) first)
                          (keep (fn [pc]
                                  (when-let [handler (channel->handler pulse pc (get pc-id->user-ids (:id pc)))]
                                    [pc handler]))
                                pcs))))))

(defn- insert-group!
  "Insert the notification of one schedule `group` of `pulse` and what it holds."
  [pulse parameters dashcards {:keys [cron channels]}]
  (let [worktree-id (:worktree_id pulse)
        timestamps  {:created_at (:created_at pulse) :updated_at (:updated_at pulse)}
        payload-id  (t2/insert-returning-pk! :notification_dashboard
                                             (assoc timestamps
                                                    :dashboard_id    (:dashboard_id pulse)
                                                    :parameters      parameters
                                                    :skip_if_empty   (boolean (:skip_if_empty pulse))
                                                    :disable_links   (:disable_links pulse)
                                                    :legacy_pulse_id (:id pulse)
                                                    :worktree_id     worktree-id))
        _           (when (seq dashcards)
                      (t2/insert! :notification_dashboard_card
                                  (map #(assoc % :notification_dashboard_id payload-id :worktree_id worktree-id)
                                       dashcards)))
        id          (t2/insert-returning-pk! :notification
                                             (assoc timestamps
                                                    :payload_type "notification/dashboard"
                                                    :payload_id   payload-id
                                                    :active       (not (:archived pulse))
                                                    :creator_id   (:creator_id pulse)
                                                    :worktree_id  worktree-id))]
    (t2/insert! :notification_subscription {:notification_id id
                                            :type            "notification-subscription/cron"
                                            :cron_schedule   cron
                                            :created_at      (:created_at (ffirst channels))
                                            :worktree_id     worktree-id})
    (doseq [[_pc handler] channels]
      (let [handler-id (t2/insert-returning-pk! :notification_handler
                                                (-> handler
                                                    (dissoc :recipients)
                                                    (assoc :notification_id id :worktree_id worktree-id)))]
        (t2/insert! :notification_recipient
                    (map #(assoc % :notification_handler_id handler-id :worktree_id worktree-id)
                         (:recipients handler)))))))

(defn- dashcard-rows
  "The notification_dashboard_card rows of a pulse's cards, in their order, without the cards that do not exist."
  [pulse-id pulse-cards card-ids dashcard-ids]
  (into []
        (keep (fn [{:keys [card_id dashboard_card_id] :as pc}]
                (cond
                  (not (contains? card-ids card_id))
                  (log/infof "Pulse %d: skipped its card %d, it does not exist" pulse-id card_id)

                  :else
                  (do
                    (when (and dashboard_card_id (not (contains? dashcard-ids dashboard_card_id)))
                      (log/infof "Pulse %d: its card %d points to the missing dashboard card %d, which is cleared"
                                 pulse-id card_id dashboard_card_id))
                    (-> (select-keys pc [:card_id :position :include_csv :include_xls :format_rows :pivot_results])
                        (assoc :dashboard_card_id (when (contains? dashcard-ids dashboard_card_id)
                                                    dashboard_card_id)))))))
        (sort-by (juxt :position :id) pulse-cards)))

(defn- existing-ids
  "The ids among `ids` of `table`."
  [table ids]
  (into #{} (mapcat #(t2/select-fn-set :id table :id [:in %])) (partition-all in-partition-size (distinct ids))))

(defn- connection-failure?
  "Whether `e` is the app DB being unreachable, which stops the migration, not one pulse failing."
  [e]
  (boolean
   (some (fn [^Throwable t]
           (or (instance? SQLTransientConnectionException t)
               (instance? SQLNonTransientConnectionException t)
               (instance? SQLTimeoutException t)
               (and (instance? SQLException t)
                    (some-> ^SQLException t .getSQLState (str/starts-with? "08")))))
         (take-while some? (iterate ex-cause e)))))

(defn- migrate-pulse!
  "Migrate `pulse`, in one transaction, and return `{:outcome ..., :trigger-keys [..]}`. The outcome is `:migrated`,
  `:already-migrated`, a keyword for why it is `:skipped`, or `:failed`. The trigger keys are those of the SendPulse
  triggers of the schedule groups the pulse has as notifications."
  [pulse {:keys [pcs pc-id->user-ids pulse-cards dashboard-ids card-ids dashcard-ids migrated-pulse-ids]}]
  (let [pulse-id (:id pulse)]
    (cond
      (nil? (:dashboard_id pulse))
      (do (log/infof "Pulse %d: skipped, it has no dashboard" pulse-id)
          {:outcome :no-dashboard})

      (not (contains? dashboard-ids (:dashboard_id pulse)))
      (do (log/infof "Pulse %d: skipped, its dashboard %d does not exist" pulse-id (:dashboard_id pulse))
          {:outcome :missing-dashboard})

      :else
      (let [already? (contains? migrated-pulse-ids pulse-id)
            groups   (pulse-groups pulse pcs pc-id->user-ids)
            keys*    (mapv #(dashboard-trigger-key pulse-id (:cron %)) groups)]
        (cond
          already?
          {:outcome :already-migrated :trigger-keys keys*}

          (empty? groups)
          (do (log/infof "Pulse %d: skipped, it has no channel that can be migrated" pulse-id)
              {:outcome :no-channel})

          :else
          (try
            (let [parameters (clean-parameters pulse-id (:parameters pulse))
                  dashcards  (dashcard-rows pulse-id pulse-cards card-ids dashcard-ids)]
              (t2/with-transaction [_conn]
                (doseq [group groups]
                  (insert-group! pulse parameters dashcards group)))
              {:outcome :migrated :trigger-keys keys*})
            (catch Throwable e
              (when (connection-failure? e)
                (throw e))
              (log/errorf e "Pulse %d: not migrated, the failure rolled back its rows" pulse-id)
              {:outcome :failed})))))))

(def ^:private has-notification
  "Whether a notification_dashboard row has its notification. A restore deletes the notifications and keeps the rows."
  [:exists ^:allow-subquery {:select [1]
                             :from   [:notification]
                             :where  [:and
                                      [:= :notification.payload_id :notification_dashboard.id]
                                      [:= :notification.payload_type "notification/dashboard"]]}])

(defn- page-context
  "What `migrate-pulse!` reads about the pulses of a page, read for the whole page."
  [pulses]
  (let [pulse-ids   (mapv :id pulses)
        pcs         (t2/select :pulse_channel :pulse_id [:in pulse-ids] {:order-by [[:id :asc]]})
        pulse-cards (t2/select :pulse_card :pulse_id [:in pulse-ids])
        pcr         (when (seq pcs)
                      (t2/select :pulse_channel_recipient :pulse_channel_id [:in (map :id pcs)]))]
    {:pcs                 (group-by :pulse_id pcs)
     :pc-id->user-ids     (update-vals (group-by :pulse_channel_id pcr) #(vec (distinct (map :user_id %))))
     :pulse-cards         (group-by :pulse_id pulse-cards)
     :dashboard-ids       (existing-ids :report_dashboard (keep :dashboard_id pulses))
     :card-ids            (existing-ids :report_card (map :card_id pulse-cards))
     :dashcard-ids        (existing-ids :report_dashboardcard (keep :dashboard_card_id pulse-cards))
     :migrated-pulse-ids  (into #{} (mapcat #(t2/select-fn-set :legacy_pulse_id :notification_dashboard
                                                               {:where [:and [:in :legacy_pulse_id %] has-notification]}))
                                (partition-all in-partition-size pulse-ids))}))

(defn- migrate-subscriptions!
  "Migrate every dashboard subscription. Return the number of pulses by outcome and the keys of the SendPulse
  triggers to delete."
  []
  (loop [last-id 0, trigger-keys [], counts {}]
    (let [pulses (t2/select :pulse {:where    [:and [:= :alert_condition nil] [:> :id last-id]]
                                    :order-by [[:id :asc]]
                                    :limit    subscription-page-size})]
      (if (empty? pulses)
        {:counts counts :trigger-keys trigger-keys}
        (let [ctx     (page-context pulses)
              results (mapv (fn [pulse]
                              (migrate-pulse! pulse
                                              (-> ctx
                                                  (update :pcs get (:id pulse))
                                                  (update :pulse-cards get (:id pulse)))))
                            pulses)]
          (recur (:id (last pulses))
                 (into trigger-keys (mapcat :trigger-keys) results)
                 (reduce (fn [m {:keys [outcome]}] (update m outcome (fnil inc 0))) counts results)))))))

(defn migrate-dashboard-subscriptions!
  "Migrate the dashboard subscriptions of `pulse` to dashboard notifications, one transaction for each pulse, and
  delete the SendPulse triggers of the migrated schedules once they are all in. A pulse that cannot be migrated is
  logged and skipped; one already migrated, which has a notification with its `legacy_pulse_id`, only has its triggers
  deleted again."
  []
  (let [{:keys [counts trigger-keys]} (migrate-subscriptions!)]
    (when (seq trigger-keys)
      (custom-migrations.util/with-temp-schedule! [scheduler]
        (run! #(qs/delete-trigger scheduler %) trigger-keys)))
    (log/infof "Migrated dashboard subscriptions to notifications: %s" (pr-str counts))))

;;; ----------------------------------------- Restoring dashboard subscriptions -----------------------------------------
;;; On `migrate down` the pulse rows become what the dashboard notifications hold. A migrated pulse is rebuilt from its
;;; notifications, keeping its id and entity_id; a pulse the migration moved whose notifications were deleted is
;;; deleted; a notification made after the upgrade becomes a new pulse. What a pulse cannot hold is logged and dropped.
;;; The dashboard notifications are deleted, and their notification_dashboard rows stay for the rollback that drops
;;; the table, so a second run finds nothing to restore.

(def ^:private cron->day-of-week (set/map-invert day-of-week->cron))

(defn- cron->schedule
  "The pulse channel schedule of `cron`, or nil when `cron` is not one of the legacy schedule kinds exactly as
  [[subscription-cron]] writes it (an absent year counts as `*`)."
  [cron]
  (when (string? cron)
    (let [fields                (str/split (str/trim cron) #"\s+")
          [_ _ hours dom _ dow] fields
          hour                  (some->> hours (re-matches #"\d{1,2}") parse-long)
          day                   (fn [s] (some->> s (re-matches #"[1-7]") parse-long cron->day-of-week))
          schedule              (cond
                                  (= "*" hours)
                                  {:schedule_type "hourly"}

                                  (not (and hour (<= 0 hour 23)))
                                  nil

                                  (and (= "*" dom) (= "?" dow))
                                  {:schedule_type "daily" :schedule_hour hour}

                                  (and (= "?" dom) (day dow))
                                  {:schedule_type "weekly" :schedule_hour hour :schedule_day (day dow)}

                                  (= "?" dow)
                                  (when-let [frame (get {"1" "first" "15" "mid" "L" "last"} dom)]
                                    {:schedule_type "monthly" :schedule_hour hour :schedule_frame frame})

                                  (= "?" dom)
                                  (when-let [[_ d frame] (re-matches #"([1-7])(#1|L)" (str dow))]
                                    {:schedule_type  "monthly"
                                     :schedule_hour  hour
                                     :schedule_day   (day d)
                                     :schedule_frame (if (= "L" frame) "last" "first")}))]
      (when (and schedule
                 (#{6 7} (count fields))
                 (= (str/join " " (cond-> fields (= 6 (count fields)) (conj "*")))
                    (subscription-cron schedule)))
        (merge {:schedule_hour nil :schedule_day nil :schedule_frame nil} schedule)))))

(defn- migrated-channel?
  "Whether the migration made a handler of the pulse channel `pc`, whose recipients are the users `user-ids`: the
  conditions of [[channel->handler]] and [[pulse-groups]], without their logs."
  [pulse-id pc user-ids]
  (boolean
   (and (subscription-cron pc)
        (let [details (decode-details pulse-id pc)]
          (case (:channel_type pc)
            "email" (or (seq user-ids)
                        (some #(and (string? %) (not (str/blank? %))) (get details "emails")))
            "slack" (let [channel (get details "channel")]
                      (and (string? channel) (not (str/blank? channel))))
            false)))))

(defn- select-in
  "The rows of `table` whose `column` is one of `values`, read in parts."
  [table column values]
  (into [] (mapcat #(t2/select table column [:in %] {:order-by [[:id :asc]]}))
        (partition-all in-partition-size (distinct values))))

(defn- dashboard-notifications
  "The dashboard notifications of the notification_dashboard rows `nd-ids`, by notification id, each as
  `{:nd .. :notification .. :subscriptions [..] :handlers [.. each with :recipients] :cards [..]}`."
  [nd-ids]
  (let [nds           (into {} (map (juxt :id identity)) (select-in :notification_dashboard :id nd-ids))
        notifications (filter #(= "notification/dashboard" (:payload_type %))
                              (select-in :notification :payload_id nd-ids))
        n-ids         (map :id notifications)
        subscriptions (group-by :notification_id (select-in :notification_subscription :notification_id n-ids))
        handlers      (select-in :notification_handler :notification_id n-ids)
        recipients    (group-by :notification_handler_id
                                (select-in :notification_recipient :notification_handler_id (map :id handlers)))
        handlers      (group-by :notification_id (map #(assoc % :recipients (get recipients (:id %) [])) handlers))
        cards         (group-by :notification_dashboard_id
                                (select-in :notification_dashboard_card :notification_dashboard_id nd-ids))]
    (mapv (fn [{:keys [id payload_id] :as n}]
            {:nd            (get nds payload_id)
             :notification  n
             :subscriptions (get subscriptions id [])
             :handlers      (get handlers id [])
             :cards         (vec (sort-by (juxt :position :id) (get cards payload_id)))})
          (sort-by :id notifications))))

(defn- decoded-parameters
  [parameters]
  (try (some-> parameters json/decode)
       (catch Throwable _ ::unreadable)))

(def ^:private card-columns
  [:card_id :dashboard_card_id :position :include_csv :include_xls :format_rows :pivot_results])

(defn- card-values
  [cards]
  (mapv (apply juxt card-columns) cards))

(defn- payload-key
  "What a pulse holds of the payload of a dashboard notification. Notifications of one pulse with the same key go back
  to that pulse together."
  [{:keys [nd cards]}]
  [(:dashboard_id nd)
   (decoded-parameters (:parameters nd))
   (boolean (:skip_if_empty nd))
   (boolean (:disable_links nd))
   (card-values cards)])

(defn- recipient-value
  "The decoded details of the raw-value recipient `r` of the notification `notification-id`, or nil, with a log, when
  it has no value."
  [notification-id r]
  (let [details (try (some-> (:details r) encryption/maybe-decrypt-accepting-plaintext json/decode)
                     (catch Throwable e
                       (log/warnf "Dashboard notification %d: cannot read its recipient %d, which is dropped: %s"
                                  notification-id (:id r) (ex-message e))
                       nil))
        value   (when (map? details) (get details "value"))]
    (if (and (string? value) (not (str/blank? value)))
      details
      (log/warnf "Dashboard notification %d: dropped its recipient %d, it has no value" notification-id (:id r)))))

(defn- handler-details
  "The subject, attachment_only and include_pdf of the handler `h`, as pulse channel details, the flags only when true."
  [h]
  (let [details (try (some-> (:details h) json/decode)
                     (catch Throwable _ nil))
        subject (when (map? details) (get details "subject"))]
    (cond-> {}
      (and (string? subject) (not (str/blank? subject))) (assoc :subject subject)
      (true? (get details "attachment_only"))            (assoc :attachment_only true)
      (true? (get details "include_pdf"))                (assoc :include_pdf true))))

(defn- handler->channels
  "The pulse channels, without their schedule, of the handler `h` of the notification `n`: one for email, one for each
  Slack channel. The recipient user ids are under `:user-ids`. Logs and drops what a pulse channel cannot hold."
  [n h]
  (let [nid      (:id n)
        by-type  (group-by :type (:recipients h))
        users    (get by-type "notification-recipient/user")
        raws     (get by-type "notification-recipient/raw-value")
        extra    (handler-details h)
        base     {:enabled     (and (boolean (:active h)) (boolean (:active n)))
                  :created_at  (:created_at h)
                  :updated_at  (:updated_at h)
                  :worktree_id (:worktree_id h)}]
    (doseq [[recipient-type rs] (dissoc by-type "notification-recipient/user" "notification-recipient/raw-value")]
      (log/warnf "Dashboard notification %d: dropped %d %s recipient(s) of its handler %d, a pulse cannot hold them"
                 nid (count rs) recipient-type (:id h)))
    (when (:template_id h)
      (log/warnf "Dashboard notification %d: dropped the template %d of its handler %d, a pulse sends its own email"
                 nid (:template_id h) (:id h)))
    (case (:channel_type h)
      "channel/email"
      (let [user-ids (vec (distinct (keep :user_id users)))
            emails   (vec (distinct (keep #(get (recipient-value nid %) "value") raws)))]
        (if (or (seq user-ids) (seq emails))
          [(assoc base
                  :channel_type "email"
                  :details      (cond-> extra (seq emails) (assoc :emails emails))
                  :user-ids     user-ids)]
          (log/warnf "Dashboard notification %d: skipped its email handler %d, it has no recipient a pulse can hold"
                     nid (:id h))))

      "channel/slack"
      (let [channels (keep #(recipient-value nid %) raws)]
        (when (seq users)
          (log/warnf "Dashboard notification %d: dropped %d user recipient(s) of its Slack handler %d"
                     nid (count users) (:id h)))
        (if (seq channels)
          (mapv (fn [details]
                  (assoc base
                         :channel_type "slack"
                         :details      (cond-> (assoc extra :channel (get details "value"))
                                         (string? (get details "channel_id")) (assoc :channel_id (get details "channel_id")))
                         :user-ids     []))
                channels)
          (log/warnf "Dashboard notification %d: skipped its Slack handler %d, it has no channel" nid (:id h))))

      (log/warnf "Dashboard notification %d: dropped its %s handler %d, a pulse holds only email and Slack channels"
                 nid (pr-str (:channel_type h)) (:id h)))))

(defn- notification-channels
  "The pulse channels of the dashboard notification `dn`: one for each channel of its handlers and each of its
  schedules a pulse channel can hold. Logs and drops the rest."
  [{n :notification :keys [subscriptions handlers]}]
  (let [nid       (:id n)
        schedules (into []
                        (comp (keep (fn [s]
                                      (if (not= "notification-subscription/cron" (:type s))
                                        (log/warnf "Dashboard notification %d: dropped its %s subscription %d, a pulse has only schedules"
                                                   nid (pr-str (:type s)) (:id s))
                                        (or (cron->schedule (:cron_schedule s))
                                            (log/warnf "Dashboard notification %d: dropped its schedule %s (subscription %d), a pulse channel cannot express it"
                                                       nid (pr-str (:cron_schedule s)) (:id s))))))
                              (distinct))
                        subscriptions)]
    (if (empty? schedules)
      (log/warnf "Dashboard notification %d: has no schedule a pulse can hold, so none of its channels are restored" nid)
      (for [h        handlers
            channel  (handler->channels n h)
            schedule schedules]
        (merge channel schedule)))))

(defn- latest
  [xs]
  (reduce #(if (pos? (compare %1 %2)) %1 %2) (first xs) (rest xs)))

(defn- pulse-columns
  "The pulse columns the dashboard notifications `dns` give, which share a payload: archived when none is active, the
  creator of the first that has one, and the latest update."
  [dns]
  (let [nd            (:nd (first dns))
        notifications (map :notification dns)]
    {:dashboard_id  (:dashboard_id nd)
     :parameters    (:parameters nd)
     :skip_if_empty (boolean (:skip_if_empty nd))
     :disable_links (:disable_links nd)
     :archived      (not-any? (comp boolean :active) notifications)
     :creator_id    (some :creator_id notifications)
     :updated_at    (latest (map :updated_at notifications))}))

(defn- insert-cards!
  [pulse-id cards]
  (when (seq cards)
    (t2/insert! :pulse_card (map #(-> (select-keys % (conj card-columns :worktree_id))
                                      (assoc :pulse_id pulse-id :entity_id (u/generate-nano-id)))
                                 cards))))

(defn- insert-channels!
  [pulse-id channels]
  (doseq [{:keys [user-ids details worktree_id] :as channel} channels]
    (let [pc-id (t2/insert-returning-pk! :pulse_channel
                                         (-> channel
                                             (dissoc :user-ids)
                                             (assoc :pulse_id  pulse-id
                                                    :entity_id (u/generate-nano-id)
                                                    :details   (encryption/maybe-encrypt (json/encode details)))))]
      (when (seq user-ids)
        (t2/insert! :pulse_channel_recipient (map (fn [user-id] {:pulse_channel_id pc-id
                                                                 :user_id          user-id
                                                                 :worktree_id      worktree_id})
                                                  user-ids))))))

(defn- restore-pulse!
  "Make the pulse `pulse`, which the migration moved, what the dashboard notifications `dns` hold. Its id, entity_id
  and created_at stay, and so do its channels the migration skipped, which follow an archive or unarchive as a pulse's
  channels did. Its parameters stay when they differ only by the entries without id the migration dropped, and its
  cards when they hold the same values."
  [pulse {:keys [pcs pc-id->user-ids pulse-cards]} dns]
  (let [pulse-id   (:id pulse)
        columns    (pulse-columns dns)
        archived?  (:archived columns)
        flipped?   (not= archived? (boolean (:archived pulse)))
        stored     (decoded-parameters (:parameters pulse))
        same-params? (= (decoded-parameters (:parameters columns))
                        (if (sequential? stored) (filterv parameter-with-id? stored) []))
        cards      (:cards (first dns))
        migrated?  #(migrated-channel? pulse-id % (get pc-id->user-ids (:id %)))]
    (t2/update! :pulse :id pulse-id
                (cond-> (assoc (select-keys columns [:dashboard_id :skip_if_empty :disable_links :archived :updated_at])
                               :archived_directly (if flipped? archived? (boolean (:archived_directly pulse))))
                  (not same-params?)    (assoc :parameters (:parameters columns))
                  (:creator_id columns) (assoc :creator_id (:creator_id columns))))
    (when-not (= (card-values (sort-by (juxt :position :id) pulse-cards)) (card-values cards))
      (t2/delete! :pulse_card :pulse_id pulse-id)
      (insert-cards! pulse-id cards))
    (when-let [ids (seq (map :id (filter migrated? pcs)))]
      (t2/delete! :pulse_channel :id [:in ids]))
    (when-let [ids (and flipped? (seq (map :id (remove migrated? pcs))))]
      (t2/update! :pulse_channel :id [:in ids] {:enabled (not archived?)}))
    (insert-channels! pulse-id (mapcat notification-channels dns))))

(defn- insert-pulse!
  "Insert a pulse for the dashboard notifications `dns`, which share a payload, with the id `pulse-id` when given, and
  make it their `legacy_pulse_id`. Return its id, or nil, with a log, when they have no creator."
  [dns pulse-id]
  (let [columns (pulse-columns dns)
        nd      (:nd (first dns))]
    (if-not (:creator_id columns)
      (log/warnf "Dashboard notifications %s: not restored, they have no creator, which a pulse needs"
                 (pr-str (mapv (comp :id :notification) dns)))
      (let [pulse-id (t2/insert-returning-pk! :pulse (cond-> (assoc columns
                                                                    :created_at        (first (sort (map (comp :created_at :notification) dns)))
                                                                    :archived_directly (:archived columns)
                                                                    :entity_id         (u/generate-nano-id)
                                                                    :worktree_id       (:worktree_id nd))
                                                       pulse-id (assoc :id pulse-id)))]
        (insert-cards! pulse-id (:cards (first dns)))
        (insert-channels! pulse-id (mapcat notification-channels dns))
        ;; so a second restore counts the pulse as moved, and does not delete it
        (t2/update! :notification_dashboard :id [:in (distinct (map (comp :id :nd) dns))] {:legacy_pulse_id pulse-id})
        pulse-id))))

(defn- payload-groups
  "The dashboard notifications `dns` grouped by [[payload-key]], each group in notification id order, the group with
  the lowest notification id first."
  [dns]
  (sort-by (comp :id :notification first) (vals (group-by payload-key dns))))

(defn- restore-group!
  "Restore the pulse rows of one group of dashboard notifications: `[[kind id] nd-ids]`, where kind is `:pulse` for
  the notifications of the existing pulse `id`, and `:orphan` or `:new` for the notifications with no such pulse.
  An orphan's first payload group keeps the pulse id when it is in `claimed`. Return its outcome."
  [[[kind id] _] dns pulse ctx claimed]
  (let [[first-group & more] (payload-groups dns)
        log-new              #(log/warnf "Pulse %d: its dashboard notifications %s no longer share a payload with the others, so they become a new pulse %s"
                                         id (pr-str (mapv (comp :id :notification) %1)) (pr-str %2))]
    (case kind
      :pulse
      (do (restore-pulse! pulse ctx first-group)
          (doseq [group more]
            (log-new group (insert-pulse! group nil)))
          (cond-> {:restored 1} (seq more) (assoc :split-off (count more))))

      (let [keep-id? (and (= :orphan kind) (contains? claimed id))
            ids      (keep identity (cons (insert-pulse! first-group (when keep-id? id))
                                          (map #(insert-pulse! % nil) more)))]
        (when (= :orphan kind)
          (log/infof "Pulse %d: no longer exists, so its dashboard notifications become the pulse(s) %s"
                     id (pr-str (vec ids))))
        (let [no-creator (- (inc (count more)) (count ids))]
          (cond-> {}
            (seq ids)          (assoc :inserted (count ids))
            (pos? no-creator)  (assoc :no-creator no-creator)))))))

(defn- restore-groups!
  "Restore the pulse rows of a page of `groups`, as [[restore-group!]] takes them. Return the outcome counts."
  [groups claimed]
  (let [dns       (into {} (map (juxt (comp :id :nd) identity))
                        (dashboard-notifications (mapcat val groups)))
        pulses    (select-in :pulse :id (keep (fn [[[kind id]]] (when (= :pulse kind) id)) groups))
        ctx       (when (seq pulses) (page-context pulses))
        id->pulse (into {} (map (juxt :id identity)) pulses)]
    (transduce (map (fn [[[_ id] nd-ids :as group]]
                      (restore-group! group
                                      (sort-by (comp :id :notification) (keep dns nd-ids))
                                      (get id->pulse id)
                                      (-> ctx
                                          (update :pcs get id)
                                          (update :pulse-cards get id))
                                      claimed)))
               (partial merge-with +)
               {}
               groups)))

(def ^:private subscription-pulse
  [:and [:= :alert_condition nil] [:not= :dashboard_id nil]])

(defn- delete-deleted-pulses!
  "Delete the pulses of `pulse-ids` that the migration moved, as their notifications were deleted. Return the count."
  [pulse-ids]
  (transduce
   (map (fn [page]
          (let [pulses (select-in :pulse :id page)
                {:keys [pcs pc-id->user-ids dashboard-ids]} (page-context pulses)
                deleted (filterv (fn [{:keys [id dashboard_id]}]
                                   (and (contains? dashboard-ids dashboard_id)
                                        (some #(migrated-channel? id % (get pc-id->user-ids (:id %))) (get pcs id))))
                                 pulses)]
            (doseq [{:keys [id]} deleted]
              (log/infof "Pulse %d: deleted, its dashboard notifications were deleted" id))
            (when (seq deleted)
              (t2/delete! :pulse :id [:in (map :id deleted)]))
            (count deleted))))
   +
   (partition-all subscription-page-size pulse-ids)))

(defn- claimable-pulse-ids
  "The legacy pulse ids of the dashboard notifications that name no pulse row, which their restored pulse keeps, so old
  unsubscribe links still reach it."
  []
  (t2/select-fn-set :legacy_pulse_id :notification_dashboard
                    {:where [:and
                             has-notification
                             [:not= :legacy_pulse_id nil]
                             [:not [:exists ^:allow-subquery {:select [1]
                                                              :from   [:pulse]
                                                              :where  [:= :pulse.id :notification_dashboard.legacy_pulse_id]}]]]}))

(defn- execute-sql!
  [sql]
  (t2/with-connection [^Connection conn]
    (with-open [stmt (.createStatement conn)]
      (.execute ^Statement stmt sql))))

(defn- advance-pulse-id-sequence!
  "Make the pulse ids the database generates start above `id`, so the pulses inserted with an explicit id up to `id`
  collide with none. On H2, MySQL and MariaDB the statement commits the open transaction, so it runs before the
  restore writes anything."
  [id]
  (case (mdb.connection/db-type)
    :postgres (execute-sql! (format "SELECT setval(pg_get_serial_sequence('pulse', 'id'), GREATEST(%d, COALESCE((SELECT MAX(id) FROM pulse), 0)))"
                                    (long id)))
    :h2       (execute-sql! (format "ALTER TABLE pulse ALTER COLUMN id RESTART WITH GREATEST(%d, COALESCE((SELECT MAX(id) FROM pulse), 0)) + 1"
                                    (long id)))
    ;; InnoDB moves the counter to MAX(id) + 1 when the value is lower
    :mysql    (execute-sql! (format "ALTER TABLE pulse AUTO_INCREMENT = %d" (inc (long id))))))

(defn- restore-subscriptions-in-transaction!
  "The restore of [[restore-subscriptions!]] in one transaction, with the pulse ids `claimed` free to insert."
  [claimed]
  (t2/with-transaction [_conn]
    (let [live          (t2/select-fn-vec (juxt :id :legacy_pulse_id) :notification_dashboard
                                          {:where has-notification :order-by [[:id :asc]]})
          pulse-ids     (t2/select-fn-set :id :pulse {:where subscription-pulse})
          moved-ids     (set (t2/select-fn-set :legacy_pulse_id :notification_dashboard
                                               {:where [:not= :legacy_pulse_id nil]}))
          groups        (sort-by key
                                 (update-vals (group-by (fn [[nd-id legacy-id]]
                                                          (cond
                                                            (contains? pulse-ids legacy-id) [:pulse legacy-id]
                                                            legacy-id                       [:orphan legacy-id]
                                                            :else                           [:new nd-id]))
                                                        live)
                                              #(mapv first %)))
          counts        (transduce (map #(restore-groups! % claimed)) (partial merge-with +) {}
                                   (partition-all subscription-page-size groups))
          deleted       (delete-deleted-pulses! (sort (remove moved-ids pulse-ids)))
          trigger-keys  (mapv #(triggers/key (format "metabase.task.notification.trigger.subscription.%d" %))
                              (t2/select-fn-vec :id :notification_subscription
                                                {:where [:in :notification_id ^:allow-subquery {:select [:id]
                                                                                                :from   [:notification]
                                                                                                :where  [:= :payload_type "notification/dashboard"]}]}))]
      (t2.execute/query-one
       {:update :pulse
        :set    {:name          ^:allow-subquery {:select [:name] :from [:report_dashboard] :where [:= :report_dashboard.id :pulse.dashboard_id]}
                 :collection_id ^:allow-subquery {:select [:collection_id] :from [:report_dashboard] :where [:= :report_dashboard.id :pulse.dashboard_id]}}
        :where  [:and subscription-pulse
                 [:exists ^:allow-subquery {:select [1] :from [:report_dashboard] :where [:= :report_dashboard.id :pulse.dashboard_id]}]]})
      (t2/delete! :notification :payload_type "notification/dashboard")
      {:counts       (cond-> counts (pos? deleted) (assoc :deleted deleted))
       :trigger-keys trigger-keys})))

(defn- restore-subscriptions!
  "Rebuild the dashboard subscription pulses from the dashboard notifications, then delete those notifications, in
  one transaction, after moving the pulse id sequence past the legacy ids it reuses. Return the number of pulses by
  outcome and the keys of the SendNotification triggers to delete."
  []
  (let [claimed (claimable-pulse-ids)]
    (when (seq claimed)
      (advance-pulse-id-sequence! (apply max claimed)))
    (restore-subscriptions-in-transaction! claimed)))

(defn restore-dashboard-subscriptions!
  "Rebuild the dashboard subscription pulses from the dashboard notifications and delete those, with their
  SendNotification triggers. What a pulse cannot hold is logged and dropped."
  []
  (let [{:keys [counts trigger-keys]} (restore-subscriptions!)]
    (when (seq trigger-keys)
      (custom-migrations.util/with-temp-schedule! [scheduler]
        (run! #(qs/delete-trigger scheduler %) trigger-keys)))
    (log/infof "Restored dashboard subscriptions from notifications to pulses: %s" (pr-str counts))))

(comment
  (t2/delete! :model/Notification)
  (migrate-alerts!)
  (t2/hydrate (t2/select :model/Notification) :subscriptions
              [:handlers :recipients :template]))

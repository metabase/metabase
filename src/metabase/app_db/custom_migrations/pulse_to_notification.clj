(ns metabase.app-db.custom-migrations.pulse-to-notification
  (:require
   [clojure.string :as str]
   [clojurewerkz.quartzite.scheduler :as qs]
   [clojurewerkz.quartzite.triggers :as triggers]
   [metabase.app-db.custom-migrations.util :as custom-migrations.util]
   [metabase.util.encryption :as encryption]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [toucan2.core :as t2])
  (:import
   (java.sql SQLException SQLNonTransientConnectionException SQLTimeoutException SQLTransientConnectionException)))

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
;;; Pulses with a dashboard and no alert condition become dashboard notifications, one per distinct cron of their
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
  "`{:details m}`, the decoded `details` of a pulse channel, which is encrypted at rest when there is a key; nil or
  blank details are an empty map. When they cannot be read, `{:details {} :unreadable? true}`."
  [pulse-id pc]
  (let [raw (:details pc)]
    (if (or (nil? raw) (and (string? raw) (str/blank? raw)))
      {:details {}}
      (try
        (let [details (-> raw encryption/maybe-decrypt-accepting-plaintext json/decode)]
          (cond
            (map? details) {:details details}
            (nil? details) {:details {}}
            :else          {:details {} :unreadable? true}))
        (catch Throwable e
          (log/warnf "Pulse %d: cannot read the details of its channel %d: %s" pulse-id (:id pc) (.getName (class e)))
          {:details {} :unreadable? true})))))

(defn- clean-subject
  "The subject as the handler details schema accepts it: trimmed, line breaks as spaces, at most 255 characters.
  Nil when nothing is left. Logs a change."
  [pulse-id pc-id subject]
  (when (some? subject)
    (let [cleaned (when (string? subject)
                    (let [s (-> subject str/trim (str/replace #"\r\n|\r|\n" " "))]
                      (not-empty (str/trim (subs s 0 (min 255 (count s)))))))]
      (when-not (= subject cleaned)
        (log/infof "Pulse %d: the subject of its channel %d was cleaned, from %s to %d characters"
                   pulse-id pc-id (if (string? subject) (count subject) "a value that is not text,") (count cleaned)))
      cleaned)))

(def ^:private parameter-types
  "A frozen copy of the parameter types of `metabase.lib.schema.parameter/types`."
  #{"number" "text" "date" "boolean" "date/single" "id" "category" "location/city" "location/state"
    "location/zip_code" "location/country" "date/range" "date/month-year" "date/quarter-year" "date/relative"
    "date/all-options" "temporal-unit" "number/!=" "number/<=" "number/=" "number/>=" "number/between" "string/!="
    "string/=" "string/contains" "string/does-not-contain" "string/ends-with" "string/starts-with" "boolean/="})

(defn- parameter-value?
  "Whether `x` is a parameter value: a scalar or a list of scalars."
  [x]
  (or (not (coll? x))
      (and (sequential? x) (not-any? coll? x))))

(defn- parameter-id?
  "Whether the pulse parameter entry `p` has an id."
  [p]
  (and (map? p)
       (let [id (get p "id")]
         (and (string? id) (not (str/blank? id))))))

(defn- parameter-entry?
  "Whether the pulse parameter entry `p` can migrate: it has an id, and its value is a parameter value."
  [p]
  (and (parameter-id? p)
       (parameter-value? (get p "value"))))

(defn- parameter-key?
  "Whether a notification keeps the key `k` of a parameter entry with the value `v`: one of the keys the subscription
  UI saves, with a value the notification accepts."
  [k v]
  (case k
    ("id" "value")  true
    ("name" "slug") (string? v)
    "type"          (contains? parameter-types v)
    "default"       (parameter-value? v)
    false))

(defn- clean-parameters
  "`{:parameters json :off-reasons [..]}`: the entries that can migrate, with only the keys a notification keeps, and
  the drops that could make it send more, which turn it off. Logs the other drops."
  [pulse-id parameters]
  (let [decoded (if (or (nil? parameters) (and (string? parameters) (str/blank? parameters)))
                  nil
                  (try (json/decode parameters)
                       (catch Throwable _ ::unreadable)))]
    (cond
      (or (nil? decoded) (and (map? decoded) (empty? decoded)))
      {:parameters "[]"}

      (not (sequential? decoded))
      {:parameters "[]" :off-reasons ["its parameters cannot be read as a list"]}

      :else
      (let [entries      (filterv parameter-entry? decoded)
            kept         (mapv #(into {} (filter (fn [[k v]] (parameter-key? k v))) %) entries)
            id-less      (remove parameter-id? decoded)
            bad-values   (filterv #(and (parameter-id? %) (not (parameter-entry? %))) decoded)
            bad-defaults (filterv #(and (nil? (get % "value"))
                                        (contains? % "default")
                                        (not (parameter-key? "default" (get % "default"))))
                                  entries)
            dropped-keys (into (sorted-set) (mapcat #(remove (set (keys %2)) (keys %1)) entries kept))]
        (when (or (seq id-less) (seq dropped-keys))
          (log/warnf (str "Pulse %d: dropped %d parameter(s) without an id, and the parameter keys %s, which a "
                          "notification does not keep or whose values it refuses")
                     pulse-id (count id-less) (pr-str (vec dropped-keys))))
        {:parameters  (json/encode kept)
         :off-reasons (cond-> []
                        (seq bad-values)
                        (conj (format "the values of its filters %s cannot be converted"
                                      (pr-str (mapv #(get % "id") bad-values))))
                        (seq bad-defaults)
                        (conj (format "the defaults of its filters %s, which have no value, cannot be converted"
                                      (pr-str (mapv #(get % "id") bad-defaults)))))}))))

(defn- recipient-details
  [m]
  (encryption/maybe-encrypt (json/encode m)))

(defn- channel->handler
  "The handler of the pulse channel `pc`, with its recipients, or nil, with a log, when it cannot be migrated. The
  handler of an archived pulse is active, as archiving turned its channels off."
  [pulse pc details user-ids]
  (let [pulse-id (:id pulse)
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
  "`{:groups [..] :unreadable [..] :dropped [..]}`: the schedule groups of a pulse, `{:cron .. :channels [[pc handler]
  ..]}`, one for each distinct cron of its channels that can be migrated, as the SendPulse triggers were; the ids of
  its channels whose details cannot be read, and of those among them dropped for it."
  [pulse pcs pc-id->user-ids]
  (let [pulse-id (:id pulse)
        channels (mapv (fn [pc]
                         (let [{:keys [details unreadable?]} (decode-details pulse-id pc)]
                           {:pc          pc
                            :unreadable? unreadable?
                            :handler     (channel->handler pulse pc details (get pc-id->user-ids (:id pc)))}))
                       pcs)
        groups   (into []
                       (keep (fn [[cron pcs+handlers]]
                               (if cron
                                 {:cron cron :channels pcs+handlers}
                                 (log/infof "Pulse %d: skipped its channels %s, their schedules %s have no cron form"
                                            pulse-id (pr-str (mapv (comp :id first) pcs+handlers))
                                            (pr-str (mapv #(select-keys (first %) [:schedule_type :schedule_hour
                                                                                   :schedule_day :schedule_frame])
                                                          pcs+handlers))))))
                       (group-by (comp subscription-cron first)
                                 (keep (fn [{:keys [pc handler]}] (when handler [pc handler])) channels)))]
    {:groups     groups
     :unreadable (into [] (comp (filter :unreadable?) (map (comp :id :pc))) channels)
     :dropped    (into [] (comp (filter :unreadable?) (remove :handler) (map (comp :id :pc))) channels)}))

(defn- insert-group!
  "Insert the notification of one schedule `group` of `pulse` and what it holds, inactive unless `active?`."
  [pulse active? parameters dashcards {:keys [cron channels]}]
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
                                                    :active       active?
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
  `:turned-off` (migrated inactive, as it could send more than before), `:already-migrated`, a keyword for why it is
  `:skipped`, or `:failed`. The trigger keys are those of the SendPulse triggers of the schedule groups the pulse has
  as notifications."
  [pulse {:keys [pcs pc-id->user-ids pulse-cards dashboard-ids card-ids dashcard-ids migrated-pulse-ids]}]
  (let [pulse-id (:id pulse)
        dash-id  (:dashboard_id pulse)]
    (cond
      (nil? dash-id)
      (do (log/infof "Pulse %d: skipped, it has no dashboard" pulse-id)
          {:outcome :no-dashboard})

      (not (contains? dashboard-ids dash-id))
      (do (log/infof "Pulse %d: skipped, its dashboard %d does not exist" pulse-id dash-id)
          {:outcome :missing-dashboard})

      :else
      (try
        (let [already?                            (contains? migrated-pulse-ids pulse-id)
              {:keys [groups unreadable dropped]} (pulse-groups pulse pcs pc-id->user-ids)
              keys*                               (mapv #(dashboard-trigger-key pulse-id (:cron %)) groups)]
          (cond
            already?
            {:outcome :already-migrated :trigger-keys keys*}

            (and (empty? groups) (seq dropped))
            (do (log/errorf "Pulse %d (dashboard %d): not migrated, the details of its channels %s cannot be read, and they have no other recipient"
                            pulse-id dash-id (pr-str dropped))
                {:outcome :failed})

            (empty? groups)
            (do (log/infof "Pulse %d: skipped, it has no channel that can be migrated" pulse-id)
                {:outcome :no-channel})

            :else
            (let [{:keys [parameters off-reasons]} (clean-parameters pulse-id (:parameters pulse))
                  off-reasons (cond-> (vec off-reasons)
                                (seq unreadable)
                                (conj (format "the details of its channels %s cannot be read" (pr-str unreadable)))
                                (seq dropped)
                                (conj (format "its channels %s, left with no recipient, were dropped" (pr-str dropped))))
                  dashcards   (dashcard-rows pulse-id pulse-cards card-ids dashcard-ids)
                  active?     (and (not (:archived pulse)) (empty? off-reasons))]
              (t2/with-transaction [_conn]
                (doseq [group groups]
                  (insert-group! pulse active? parameters dashcards group)))
              (if (seq off-reasons)
                (do (log/errorf "Pulse %d (dashboard %d): migrated turned off, because %s"
                                pulse-id dash-id (str/join "; " off-reasons))
                    {:outcome :turned-off :trigger-keys keys*})
                {:outcome :migrated :trigger-keys keys*}))))
        (catch Throwable e
          (when (connection-failure? e)
            (throw e))
          (log/errorf e "Pulse %d (dashboard %d): not migrated, the failure rolled back its rows" pulse-id dash-id)
          {:outcome :failed})))))

(defn- migrated-pulse-ids
  "The ids among `pulse-ids` that have a dashboard notification. It joins `notification`, as a `notification_dashboard`
  row left without one by a raw delete would otherwise mark its pulse migrated forever."
  [pulse-ids]
  (into #{}
        (mapcat #(t2/select-fn-set :legacy_pulse_id :notification_dashboard
                                   {:join  [:notification [:and
                                                           [:= :notification.payload_type "notification/dashboard"]
                                                           [:= :notification.payload_id :notification_dashboard.id]]]
                                    :where [:in :notification_dashboard.legacy_pulse_id %]}))
        (partition-all in-partition-size pulse-ids)))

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
     :migrated-pulse-ids  (migrated-pulse-ids pulse-ids)}))

(defn- migrate-subscriptions!
  "Migrate every dashboard subscription. Return the number of pulses by outcome, the ids of the pulses that failed or
  were turned off, by outcome, and the keys of the SendPulse triggers to delete."
  []
  (loop [last-id 0, trigger-keys [], counts {}, attention {}]
    (let [pulses (t2/select :pulse {:where    [:and [:= :alert_condition nil] [:> :id last-id]]
                                    :order-by [[:id :asc]]
                                    :limit    subscription-page-size})]
      (if (empty? pulses)
        {:counts counts :trigger-keys trigger-keys :attention attention}
        (let [ctx     (page-context pulses)
              results (mapv (fn [pulse]
                              (assoc (migrate-pulse! pulse
                                                     (-> ctx
                                                         (update :pcs get (:id pulse))
                                                         (update :pulse-cards get (:id pulse))))
                                     :pulse-id (:id pulse)))
                            pulses)]
          (recur (:id (last pulses))
                 (into trigger-keys (mapcat :trigger-keys) results)
                 (reduce (fn [m {:keys [outcome]}] (update m outcome (fnil inc 0))) counts results)
                 (reduce (fn [m {:keys [outcome pulse-id]}]
                           (cond-> m
                             (#{:failed :turned-off} outcome) (update outcome (fnil conj []) pulse-id)))
                         attention results)))))))

(defn migrate-dashboard-subscriptions!
  "Migrate the dashboard subscriptions of `pulse` to dashboard notifications, one transaction for each pulse, and
  delete the SendPulse triggers of the migrated schedules once they are all in. A pulse that cannot be migrated is
  logged and skipped; one already migrated, which has a notification with its `legacy_pulse_id`, only has its triggers
  deleted again."
  []
  (let [{:keys [counts trigger-keys attention]} (migrate-subscriptions!)]
    (when (seq attention)
      (log/errorf "Dashboard subscriptions to check: %d not migrated, pulse ids %s; %d migrated turned off, pulse ids %s"
                  (count (:failed attention)) (pr-str (:failed attention [])) (count (:turned-off attention))
                  (pr-str (:turned-off attention []))))
    (when (seq trigger-keys)
      (custom-migrations.util/with-temp-schedule! [scheduler]
        (run! #(qs/delete-trigger scheduler %) trigger-keys)))
    (log/infof "Migrated dashboard subscriptions to notifications: %s" (pr-str counts))))

(comment
  (t2/delete! :model/Notification)
  (migrate-alerts!)
  (t2/hydrate (t2/select :model/Notification) :subscriptions
              [:handlers :recipients :template]))

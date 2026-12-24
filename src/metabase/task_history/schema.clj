(ns metabase.task-history.schema
  "Malli schemas for the task-history module."
  (:require
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::retry-error
  "One entry of a `:retry_errors` list: a retry attempt's error message and when it happened."
  [:map {:closed true}
   [:message   :string]
   [:timestamp ms/TemporalInstant]])

(mr/def ::task-details.channel-send
  [:map {:closed true}
   [:retry_config      {:optional true} [:map {:closed true}
                                         [:max-retries             :int]
                                         [:initial-interval-millis :int]
                                         [:multiplier              number?]
                                         [:jitter-factor           number?]
                                         [:max-interval-millis     :int]]]
   [:channel_id        {:optional true} [:maybe ms/PositiveInt]]
   [:channel_type      {:optional true} :keyword]
   [:template_id       {:optional true} [:maybe ms/PositiveInt]]
   [:notification_id   {:optional true} [:maybe ms/PositiveInt]]
   [:notification_type {:optional true} :keyword]
   [:recipient_ids     {:optional true} [:sequential [:maybe ms/PositiveInt]]]
   [:attempted_retries {:optional true} :int]
   [:retry_errors      {:optional true} [:sequential ::retry-error]]])

(mr/def ::task-details.notification-send
  [:map {:closed true}
   [:notification_id       [:maybe ms/PositiveInt]]
   [:notification_type     {:optional true} :keyword]
   [:notification_handlers [:sequential [:map {:closed true}
                                         [:id           {:optional true} [:maybe ms/PositiveInt]]
                                         [:channel_type {:optional true} [:maybe :keyword]]
                                         [:channel_id   {:optional true} [:maybe ms/PositiveInt]]
                                         [:template_id  {:optional true} [:maybe ms/PositiveInt]]]]]])

(mr/def ::task-details.notification-trigger
  [:map {:closed true}
   [:trigger_type                 [:enum :notification-subscription/cron :notification-subscription/system-event]]
   [:notification_ids             [:sequential ms/PositiveInt]]
   [:notification_subscription_id {:optional true} ms/PositiveInt]
   [:cron_schedule                {:optional true} [:maybe :string]]
   [:event_name                   {:optional true} :keyword]])

(mr/def ::task-details.send-pulse
  [:map {:closed true}
   [:pulse-id       ms/PositiveInt]
   [:channel-ids    [:maybe [:sequential ms/PositiveInt]]]
   [:skipped-reason {:optional true} :string]])

(mr/def ::task-details.run-transforms
  [:map {:closed true}
   [:job-id          ms/PositiveInt]
   [:run-method      [:= :cron]]
   [:skipped-reason  {:optional true} :string]])

(mr/def ::task-details.content-diagnostics-scan
  [:map {:closed true}
   [:scan-id        {:optional true} :string]
   [:skipped-reason {:optional true} :string]
   [:run-method     {:optional true} [:enum :cron :upgrade-backfill]]])

(mr/def ::task-details.remote-sync-auto-import
  [:map {:closed true}
   [:task-id ms/PositiveInt]])

(mr/def ::task-details.persist-refresh
  [:map {:closed true}
   [:success       :int]
   [:error         :int]
   [:skipped       {:optional true} :int]
   [:trigger       {:optional true} [:maybe (ms/InstanceOfClass org.quartz.Trigger)]]
   [:error-details {:optional true} [:sequential [:map {:closed true}
                                                  [:persisted-info-id ms/PositiveInt]
                                                  [:error {:optional true} [:maybe :string]]]]]])

(mr/def ::task-details.sync-step
  "The `:task_details` of a sync/analyze step: the union of the count/diagnostic keys any step
  (`metabase.sync.util/run-step-with-metadata`) can report."
  [:map {:closed true}
   [:version                {:optional true} [:maybe :string]]
   [:timezone-id            {:optional true} [:maybe :string]]
   [:default-schema         {:optional true} [:maybe :string]]
   [:total-tables           {:optional true} :int]
   [:updated-tables         {:optional true} :int]
   [:tables-classified      {:optional true} :int]
   [:total-fields           {:optional true} :int]
   [:updated-fields         {:optional true} :int]
   [:fields-classified      {:optional true} :int]
   [:fields-scored          {:optional true} :int]
   [:fields-scanned         {:optional true} :int]
   [:fields-labeled         {:optional true} :int]
   [:fields-failed          {:optional true} :int]
   [:total-fks              {:optional true} :int]
   [:updated-fks            {:optional true} :int]
   [:total-failed           {:optional true} :int]
   [:total-indexes          {:optional true} :int]
   [:added-indexes          {:optional true} :int]
   [:removed-indexes        {:optional true} :int]
   [:fingerprints-attempted {:optional true} :int]
   [:updated-fingerprints   {:optional true} :int]
   [:no-data-fingerprints   {:optional true} :int]
   [:failed-fingerprints    {:optional true} :int]
   [:created                {:optional true} :int]
   [:updated                {:optional true} :int]
   [:deleted                {:optional true} :int]
   [:errors                 {:optional true} :int]
   [:probed                 {:optional true} :int]
   [:queries                {:optional true} :int]
   [:too-large              {:optional true} :int]
   [:nested-field-tables    {:optional true} :int]
   [:query-call-ms          {:optional true} :int]
   [:query-calls            {:optional true} :int]
   [:query-rows             {:optional true} :int]
   [:flavor                 {:optional true} [:maybe :string]]
   [:semantic-version       {:optional true} [:or
                                              [:sequential :int]
                                              [:map {:closed true} [:major :int] [:minor :int]]]]
   [:cloud                  {:optional true} :boolean]
   [:single-node            {:optional true} :boolean]
   [:chained-ctes           {:optional true} :boolean]])

(mr/def ::task-details.empty
  [:map {:closed true}])

(mr/def ::task-details.failure
  "The `:task_details` `do-with-task-history` records when the task throws: the caller's own `:task_details` (any
  shape above) nested under `:original-info`, plus the exception."
  [:map {:closed true}
   [:status        [:enum :failed "failed"]]
   [:exception     {:optional true} [:or :string (ms/InstanceOfClass Class)]]
   [:message       {:optional true} [:maybe :string]]
   [:stacktrace    {:optional true} [:maybe [:sequential :string]]]
   [:ex-data       {:optional true} [:maybe ms/ExceptionData]]
   [:original-info {:optional true} [:maybe [:ref ::task-history.task-details]]]
   [:reason              {:optional true} :string]
   [:attempted_retries   {:optional true} :int]
   [:retry_errors        {:optional true} [:sequential ::retry-error]]])

(mr/def ::task-history.task-details
  "The `:task_details` column of a TaskHistory, decoded: the union of the shapes recorded for each task name (see
  the `with-task-history` call sites)."
  [:or
   ::task-details.channel-send
   ::task-details.notification-send
   ::task-details.notification-trigger
   ::task-details.send-pulse
   ::task-details.run-transforms
   ::task-details.content-diagnostics-scan
   ::task-details.remote-sync-auto-import
   ::task-details.persist-refresh
   ::task-details.sync-step
   ::task-details.failure
   ::task-details.empty])

(mr/def ::task-history.log.trunc
  "The `:trunc` entry of a [[task-history.log]]: bookkeeping for messages dropped once the in-memory log queue fills
  up."
  [:map {:closed true}
   [:levels          [:map {:closed true}
                      [:trace {:optional true} :int]
                      [:debug {:optional true} :int]
                      [:info  {:optional true} :int]
                      [:warn  {:optional true} :int]
                      [:error {:optional true} :int]
                      [:fatal {:optional true} :int]]]
   [:start-timestamp [:maybe :string]]
   [:last-timestamp  [:maybe :string]]])

(mr/def ::task-history.log
  "One entry of the `:logs` column of a TaskHistory, decoded."
  [:map {:closed true}
   [:level        {:optional true} [:enum :trace :debug :info :warn :error :fatal]]
   [:timestamp    {:optional true} :string]
   [:fqns         {:optional true} :string]
   [:msg          {:optional true} :string]
   [:process_uuid {:optional true} :string]
   [:exception    {:optional true} [:sequential :string]]
   [:trunc        {:optional true} ::task-history.log.trunc]])

(mr/def ::task-history.status
  [:enum {:decode/normalize keyword} :started :unknown :success :failed])

(mr/def ::database-sync-summary
  "The sync state of one Database from its TaskHistory rows: when its newest successful sync ended, and how many of its
  rows failed in a time window and when the newest of those started. A time is nil when no row has it."
  [:map {:closed true}
   [:last_sync_ended_at [:maybe ms/TemporalInstant]]
   [:failed_count       nat-int?]
   [:newest_failed_at   [:maybe ms/TemporalInstant]]])

(def run-types
  "The kinds of work that a TaskRun groups."
  #{:subscription :alert :sync :fingerprint})

(def entity-types
  "The kinds of entity that a TaskRun runs for."
  #{:database :card :dashboard})

(mr/def ::task-run.run-type
  "The kind of work that a TaskRun groups."
  (into [:enum] (sort run-types)))

(mr/def ::task-run.entity-type
  "The kind of entity that a TaskRun runs for."
  (into [:enum] (sort entity-types)))

(mr/def ::task-history.filters
  "What a read of TaskHistory rows narrows to. Each filter is optional, and the rows match all filters that are given.
  `:since` and `:until` bound the start time: `:since` included, `:until` excluded. The run filters match the TaskRun of
  a row, so a row with no run matches none of them. `:run-types` matches a run of any of its types. `:notification-id`
  needs `:run-types` of only `:alert` or only `:subscription`, as alert ids come from the notification table and
  subscription ids from the pulse table, so one id can name both."
  [:and
   [:map {:closed true}
    [:tasks           {:optional true} [:maybe [:set ms/NonBlankString]]]
    [:status          {:optional true} [:maybe ::task-history.status]]
    [:since           {:optional true} [:maybe ms/TemporalInstant]]
    [:until           {:optional true} [:maybe ms/TemporalInstant]]
    [:run-id          {:optional true} [:maybe ms/PositiveInt]]
    [:run-types       {:optional true} [:maybe [:set {:min 1} ::task-run.run-type]]]
    [:entity-type     {:optional true} [:maybe ::task-run.entity-type]]
    [:entity-id       {:optional true} [:maybe ms/PositiveInt]]
    [:notification-id {:optional true} [:maybe ms/PositiveInt]]]
   [:fn {:error/message ":notification-id needs :run-types #{:alert} or #{:subscription}"}
    (fn [{:keys [notification-id run-types]}]
      (or (nil? notification-id) (contains? #{#{:alert} #{:subscription}} run-types)))]])

(mr/def ::task-run.status
  [:enum {:decode/normalize keyword} :started :success :failed :abandoned])

(def ^:private task-history-properties
  "The schema of each property of a TaskHistory."
  {:task         :string
   :db_id        ::lib.schema.id/database
   :started_at   ms/TemporalInstant
   :ended_at     ms/TemporalInstant
   :duration     :int
   :task_details ::task-history.task-details
   :status       ::task-history.status
   :run_id       ms/PositiveInt
   :logs         [:sequential ::task-history.log]
   :id           ms/PositiveInt})

(mr/def ::task-history
  "A TaskHistory as selected from the app DB: every column of `:task_history`."
  (mu/map-of
   task-history-properties
   {:required         [:id]
    :optional         [:task :db_id :started_at :ended_at :duration :task_details :run_id :logs]
    :optional-not-nil [:status]}))

(mr/def ::task-history.update
  "What an update (or insert) of a TaskHistory accepts: every column of `:task_history` except `id`, all optional."
  (mu/map-of
   task-history-properties
   {:optional         [:task :db_id :started_at :ended_at :duration :task_details :run_id :logs]
    :optional-not-nil [:status]}))

(def ^:private task-run-properties
  "The schema of each property of a TaskRun."
  {:run_type        [:or :keyword :string]
   :entity_type     [:or :keyword :string]
   :entity_id       ms/PositiveInt
   :started_at      ms/TemporalInstant
   :ended_at        ms/TemporalInstant
   :status          ::task-run.status
   :process_uuid    :string
   :updated_at      ms/TemporalInstant
   :notification_id ms/PositiveInt
   :id              ms/PositiveInt})

(mr/def ::task-run
  "A TaskRun as selected from the app DB: every column of `:task_run`."
  (mu/map-of
   task-run-properties
   {:required         [:id]
    :optional         [:run_type :entity_type :entity_id :started_at :ended_at :process_uuid :updated_at
                       :notification_id]
    :optional-not-nil [:status]}))

(mr/def ::task-run.update
  "What an update (or insert) of a TaskRun accepts: every column of `:task_run` except `id`, all optional."
  (mu/map-of
   task-run-properties
   {:optional         [:run_type :entity_type :entity_id :started_at :ended_at :process_uuid :updated_at
                       :notification_id]
    :optional-not-nil [:status]}))

(mr/def ::task-run.create
  "What starting a TaskRun takes: the kind of run, the entity it runs for, and the notification it runs for, if any."
  (mu/map-of
   (assoc task-run-properties
          :run_type    ::task-run.run-type
          :entity_type ::task-run.entity-type)
   {:required [:run_type :entity_type :entity_id]
    :optional [:notification_id]}))

(ns metabase.notification.send
  (:require
   [clojure.string :as str]
   [java-time.api :as t]
   [metabase.analytics-interface.core :as analytics]
   [metabase.analytics.core :as analytics.core]
   [metabase.channel.core :as channel]
   [metabase.config.core :as config]
   [metabase.notification.db :as notification.db]
   [metabase.notification.models :as models.notification]
   [metabase.notification.payload.core :as notification.payload]
   [metabase.notification.permissions :as notification.permissions]
   [metabase.notification.settings :as notification.settings]
   [metabase.request.core :as request]
   [metabase.task-history.core :as task-history]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.retry :as retry]
   [toucan2.core :as t2])
  (:import
   (java.util.concurrent ArrayBlockingQueue Callable ExecutorService Executors ThreadPoolExecutor TimeUnit)
   (org.quartz CronExpression)))

(set! *warn-on-reflection* true)

(defn- handler-channel-id
  "The Channel id of a handler: its `:channel_id`, else the id of the Channel row under `:channel`."
  [handler]
  (or (:channel_id handler) (-> handler :channel :id)))

(defn- handler->channel-name
  [{:keys [channel_type] :as handler}]
  (if-let [channel-id (handler-channel-id handler)]
    (str (u/qualified-name channel_type) " " channel-id)
    (u/qualified-name channel_type)))

(def ^:private default-blocking-queue-size 1000)

(def ^:private default-retry-config
  {:max-retries             (if config/is-dev? 1 6)
   :initial-interval-millis 500
   :multiplier              2.0
   :jitter-factor           0.1
   :max-interval-millis     30000})

(defn- unretriable-error?
  [error]
  (let [unretriable-errors #{:slack/invalid-token :slack/channel-not-found :slack/rejected}]
    (contains? unretriable-errors error)))

(defn- should-skip-retry?
  [exception channel-type]
  (let [error (:error-type (ex-data exception))]
    (and (= :channel/slack channel-type)
         (unretriable-error? error))))

(defn- failure-message
  "The message of a failure entry: the exception message, else the name of the exception class."
  [^Throwable e]
  ;; not `(str e)`: for an `ex-info` that includes the ex-data
  (or (ex-message e) (.getName (class e))))

(defn- failure-error-type
  "The type of a failure: the `:error-type` of the exception when it has one, for example `slack/invalid-token`,
  else the name of the exception class."
  [^Throwable e]
  (if-let [error-type (:error-type (ex-data e))]
    (u/qualified-name error-type)
    (.getName (class e))))

(defn- failure-error
  "The error of a failure entry: `:message`, the raw reason, and `:error_type`."
  [e]
  {:message    (failure-message e)
   ;; holds no host name and no URL, so the caller gets it in place of the reason
   :error_type (failure-error-type e)})

(defn- channel-send-retrying!
  "Send `message` to the handler's channel, retrying per [[default-retry-config]]. Returns nil when the message was
  delivered, else the [[failure-error]] of the last attempt."
  [notification-id payload-type handler message]
  (let [channel      (or (:channel handler)
                         {:type (:channel_type handler)})
        channel-type (:type channel)]
    (try
      (let [retry-config default-retry-config
            retry-errors (volatile! [])
            retry-report (fn []
                           {:attempted_retries (count @retry-errors)
                            ;; we want the last retry to be the most recent
                            :retry_errors      (reverse @retry-errors)})]
        (log/debug "Started sending")
        (task-history/with-task-history {:task            "channel-send"
                                         :on-success-info (fn [update-map _result]
                                                            (cond-> update-map
                                                              (seq @retry-errors)
                                                              (update :task_details merge (retry-report))))
                                         :on-fail-info    (fn [update-map _result]
                                                            (update update-map :task_details merge (retry-report)))
                                         :task_details    {:retry_config      retry-config
                                                           :channel_id        (handler-channel-id handler)
                                                           :channel_type      (:type channel)
                                                           :template_id       (:template_id handler)
                                                           :notification_id   notification-id
                                                           :notification_type payload-type
                                                           :recipient_ids     (map :id (:recipients handler))}}
          (when (and (:channel_id handler) (nil? (:channel handler)))
            (throw (ex-info (tru "The channel this notification is set to send to no longer exists or is inactive.")
                            {:channel-id   (:channel_id handler)
                             :channel-type (:channel_type handler)})))
          (retry/with-retry (assoc retry-config
                                   :retry-on Exception
                                   :abort-if (fn [_ ex]
                                               (should-skip-retry? ex (:type channel)))
                                   :on-retry (fn [_ ex]
                                               (vswap! retry-errors conj {:message   (u/strip-error ex)
                                                                          :timestamp (t/offset-date-time)})
                                               (log/warnf "Failed to send, retrying: %s" (ex-message ex)))
                                   :on-failure (fn [_ ex]
                                                 (log/warnf "Failed to send, not retrying: %s" (ex-message ex))))
            (channel/send! channel message))
          (log/debugf "Sent with %d retries" (count @retry-errors))
          (log/info "Sent successfully")))
      (analytics/inc! :metabase-notification/channel-send-ok {:payload-type payload-type
                                                              :channel-type channel-type})
      nil
      (catch Throwable e
        (analytics/inc! :metabase-notification/channel-send-error {:payload-type payload-type
                                                                   :channel-type channel-type})
        (log/warnf "Failed to send: %s" (failure-message e))
        (failure-error e)))))

(defn- channel-type-mismatch?
  "Whether `handler`'s channel is of another type than its `:channel_type`, as a handler stored before the API checked
  this can be."
  [{:keys [channel channel_type]}]
  (and (some? channel) (not= (:type channel) channel_type)))

(defn- handler-failure
  "One entry of `:failed-handlers`: the handler and its [[failure-error]]. A handler can render several messages, for
  example one email for all users and one per external address; each message that did not go out gets its own entry.
  The entry has no recipients. Its `:message` is the raw reason, which can still quote an email address."
  [handler error]
  (merge {:handler_id   (:id handler)
          :channel_type (:channel_type handler)
          :channel_id   (handler-channel-id handler)}
         error))

(defn- throw-when-handlers-failed
  "Throws when at least one handler did not deliver. The exception has `:error-code :notification/delivery-failed`,
  `:status-code 502` and the entries under `:failed-handlers`; its message names each failure once, with its reason.
  The send replaces it with [[delivery-failure-for-caller]] before it leaves."
  [notification-id failures]
  (when (seq failures)
    (throw (ex-info (tru "Failed to deliver to {0}"
                         (str/join ", " (distinct (for [{:keys [message] :as failure} failures]
                                                    (str (handler->channel-name failure) ": " message)))))
                    {:status-code     502
                     :error-code      :notification/delivery-failed
                     :notification-id notification-id
                     :failed-handlers (vec failures)}))))

(defn- delivery-failure?
  "Whether `e` is the exception that [[throw-when-handlers-failed]] throws."
  [e]
  (= :notification/delivery-failed (:error-code (ex-data e))))

(defn- delivery-failure-for-caller
  "The exception that leaves the send in place of the delivery failure `e`: its message names the channels, its
  entries have no `:message`, and `e` is its cause."
  [e]
  ;; the API returns the message and the ex-data to the user, and a raw reason can name the mail host or a webhook URL
  (let [failures (:failed-handlers (ex-data e))]
    (ex-info (tru "Failed to deliver to {0}" (str/join ", " (distinct (map handler->channel-name failures))))
             (assoc (ex-data e)
                    :failed-handlers (mapv #(dissoc % :message) failures)
                    :response/keys   #{:failed-handlers})
             e)))

(defn- hydrate-notification
  [notification-info]
  (case (:payload_type notification-info)
    (:notification/system-event :notification/testing :notification/card :notification/dashboard)
    ;; Stored and unsaved sends are Toucan instances and are hydrated. A plain map, like the one the EE security
    ;; center sends, carries everything it needs and must not be hydrated.
    (cond-> notification-info
      (t2/instance? notification-info)
      models.notification/hydrate-notification)
    notification-info))

(defn- inactive-handler?
  "A handler without `:active` is active, as an unsaved notification's handlers may have none."
  [handler]
  (false? (:active handler)))

(defn- deliverable-handler?
  "Whether `handler` of a card or dashboard notification would render at least one message. Mirrors the renders:
  email goes to users with an email and to valid raw addresses (`recipients->emails` in
  [[metabase.channel.impl.email]]), Slack to each recipient, and other channels are always tried."
  [{:keys [channel_type recipients]}]
  (case channel_type
    :channel/email (some (fn [{:keys [type user details]}]
                           (case type
                             :notification-recipient/user      (u/email? (:email user))
                             :notification-recipient/raw-value (u/email? (:value details))
                             false))
                         recipients)
    :channel/slack (boolean (seq recipients))
    true))

(defn- no-deliverable-handler?
  "Whether the card or dashboard notification `notification` has no handler that would render a message, so building
  its payload would be wasted."
  [{:keys [payload_type handlers]}]
  (and (#{:notification/card :notification/dashboard} payload_type)
       (not-any? deliverable-handler? handlers)))

(defn archived-dashboard?
  "Whether `notification` is a dashboard notification, stored or unsaved, whose Dashboard is archived."
  [{:keys [payload_type payload_id payload]}]
  (boolean (when (= :notification/dashboard payload_type)
             (notification.db/dashboard-archived? (if payload_id
                                                    (notification.db/notification-dashboard-dashboard-id payload_id)
                                                    (:dashboard_id payload))))))

(defn- dashboard-hidden-from-creator?
  "Whether the hydrated `notification` is a dashboard notification whose creator cannot read its Dashboard. Its cards
  run as the creator, but the name, description and text of the Dashboard are sent as they are."
  [{:keys [payload_type creator_id] :as notification}]
  (and (= :notification/dashboard payload_type)
       (not (request/with-current-user creator_id
              ((notification.permissions/payload-readable-fn [notification]) notification)))))

(defmulti do-after-notification-sent
  "Runs after the handlers of a send, by `:payload_type`, also when the send was skipped or a message failed.
  `skipped?` is true when the send sent nothing and nothing failed: the payload gave a skip reason, or the handlers
  built no message. `delivery-status` is the value of [[delivery-status]]."
  {:arglists '([notification-info notification-payload skipped? delivery-status])}
  (fn [notification-info _notification-payload _skipped? _delivery-status]
    (:payload_type notification-info)))

(defmethod do-after-notification-sent :default [_notification-info _notification-payload _skipped? _delivery-status]
  nil)

(defn- delivery-status
  "The outcome of the messages of a send, from the `failures` of its handlers and the count of `delivered` messages:
  `:failed` when something failed and no message was delivered, `:partial` when something failed and at least one
  message was delivered, and `:delivered` otherwise."
  [failures delivered]
  (cond
    (empty? failures) :delivered
    (zero? delivered) :failed
    :else             :partial))

(def ^:private payload-labels         (for [payload-type (keys (methods notification.payload/payload))]
                                        {:payload-type payload-type}))
(def ^:private payload-channel-labels (for [[channel-type payload-type] (keys (methods channel/render-notification))]
                                        {:payload-type payload-type
                                         :channel-type channel-type}))

(defmethod analytics.core/known-labels :metabase-notification/send-ok [_] payload-labels)
(defmethod analytics.core/known-labels :metabase-notification/send-error [_] payload-labels)
(defmethod analytics.core/known-labels :metabase-notification/channel-send-ok [_] payload-channel-labels)
(defmethod analytics.core/known-labels :metabase-notification/channel-send-error [_] payload-channel-labels)

(defn- since-trigger-ms
  [notification-info]
  (some-> notification-info meta :notification/triggered-at-ns u/since-ms))

(mu/defn ^:private send-notification-sync!
  "Send the notification to all handlers synchronously. Do not use this directly, use *send-notification!* instead."
  [{:keys [id payload_type] :as notification-info} :- ::notification.payload/Notification]
  (log/with-context {:notification_id id
                     :payload_type    payload_type}
    (u/with-timer-ms
      [duration-ms-fn]
      (when-let [wait-time (since-trigger-ms notification-info)]
        (analytics/observe! :metabase-notification/wait-duration-ms {:payload-type payload_type} wait-time))
      (try
        (log/info "Sending")
        (analytics/inc! :metabase-notification/concurrent-tasks)
        ;; Guard against orphaned card and dashboard notifications whose payload record was cascade-deleted.
        ;; Only applies to stored notifications (with a non-nil :payload_id); unsaved notifications carry
        ;; their :payload and have no :payload_id.
        (when-let [[exists? message] (when (:payload_id notification-info)
                                       (case payload_type
                                         :notification/card      [notification.db/notification-card-exists?
                                                                  "Card no longer exists, notification deleted"]
                                         :notification/dashboard [notification.db/notification-dashboard-exists?
                                                                  "Dashboard subscription no longer exists, notification deleted"]
                                         nil))]
          (when-not (exists? (:payload_id notification-info))
            (log/warnf "Payload for notification %d no longer exists, deleting" id)
            (models.notification/delete-notifications! [id])
            (throw (ex-info message {:notification-id id}))))
        (let [failures       (volatile! [])
              delivered      (volatile! 0)
              history-handlers (volatile! [])
              ;; the handlers are known only once the notification is hydrated, inside the history
              record-handlers (fn [update-map path]
                                (assoc-in update-map path (mapv #(select-keys % [:id :channel_type :channel_id :template_id])
                                                                @history-handlers)))]
          (task-history/with-task-history {:task            "notification-send"
                                           :task_details    {:notification_id       id
                                                             :notification_type     payload_type
                                                             :notification_handlers []}
                                           :on-success-info (fn [update-map _result]
                                                              (record-handlers update-map [:task_details :notification_handlers]))
                                           :on-fail-info    (fn [update-map _error]
                                                              (record-handlers update-map [:task_details :original-info :notification_handlers]))}
            (let [hydrated-notification (-> (hydrate-notification notification-info)
                                            ;; an inactive handler never sends. Remove it before the payload is built,
                                            ;; since an impl can tailor the execution to the handlers.
                                            (update :handlers #(some->> % (into [] (remove inactive-handler?))))
                                            (update :handlers models.notification/remove-disallowed-email-recipients))
                  handlers              (:handlers hydrated-notification)
                  _                     (vreset! history-handlers handlers)
                  no-send-reason        (cond
                                          (archived-dashboard? notification-info)                :archived
                                          (no-deliverable-handler? hydrated-notification)        :no-recipients
                                          (dashboard-hidden-from-creator? hydrated-notification) :no-access)
                  ;; :handlers stays on the info so payload impls can tailor execution to them
                  ;; (e.g. attachment-only dashboard subscriptions skip non-attached cards)
                  notification-payload  (when-not no-send-reason
                                          (-> hydrated-notification
                                              notification.payload/notification-payload
                                              (dissoc :handlers)))
                  payload-skip-reason   (or no-send-reason
                                            (notification.payload/skip-reason notification-payload))
                  ;; per handler, for a handler that has nothing worth sending although the others do
                  handler-skip-reasons  (when-not payload-skip-reason
                                          (mapv #(notification.payload/handler-skip-reason notification-payload %) handlers))
                  sendable-handlers     (if (some some? handler-skip-reasons)
                                          (into [] (keep-indexed (fn [i handler]
                                                                   (when-not (nth handler-skip-reasons i)
                                                                     handler)))
                                                handlers)
                                          handlers)]
              (if payload-skip-reason
                (log/info "Skipping" {:skip-reason payload-skip-reason})
                (do
                  (log/debugf "Found %d handlers" (count handlers))
                  (when (< (count sendable-handlers) (count handlers))
                    (log/infof "Skipping %d handlers" (- (count handlers) (count sendable-handlers))))
                  (doseq [handler sendable-handlers
                          :let  [attachment-dir (channel/attachment-dir)]]
                    (log/with-context {:handler_id   (:id handler)
                                       :channel_type (:channel_type handler)}
                      (try
                        (if (channel-type-mismatch? handler)
                          ;; never send a handler's messages through a channel of another type, e.g. emails to a webhook
                          (do
                            (log/warnf "Not sending handler %s of notification %s: its channel is %s, not %s"
                                       (:id handler) id (-> handler :channel :type) (:channel_type handler))
                            (vswap! failures conj (handler-failure handler
                                                                   {:message    (tru "The channel of this handler is of another type.")
                                                                    :error_type "notification/channel-type-mismatch"})))
                          (let [channel-type (:channel_type handler)
                                messages     (channel/render-notification
                                              channel-type
                                              notification-payload
                                              (assoc handler :attachment_dir attachment-dir))]
                            (log/debugf "Got %d messages for channel %s with template %d"
                                        (count messages)
                                        (handler->channel-name handler)
                                        (-> handler :template :id))
                            (doseq [message messages]
                              (if-let [error (channel-send-retrying! id payload_type handler message)]
                                (vswap! failures conj (handler-failure handler error))
                                (vswap! delivered inc)))))
                        (catch Exception e
                          (log/errorf "Error sending to channel %s: %s" (handler->channel-name handler) (failure-message e))
                          (vswap! failures conj (handler-failure handler (failure-error e))))
                        (finally
                          (channel/delete-attachment-dir! attachment-dir)))))
                  (log/info "Done processing notification")))
              (let [skip-reason (or payload-skip-reason
                                    ;; the handlers built no message, for example because every email recipient was
                                    ;; removed, so nothing was sent and nothing failed
                                    (when (and (empty? @failures) (zero? @delivered))
                                      (or (first (filter some? handler-skip-reasons))
                                          :no-recipients)))]
                (when (and skip-reason (not payload-skip-reason))
                  (log/info "Skipping" {:skip-reason skip-reason}))
                ;; before the throw, so that a send that failed still gets its audit row. A skipped handler sent
                ;; nothing, so it is no recipient of the audit row.
                (do-after-notification-sent (assoc hydrated-notification :handlers sendable-handlers)
                                            notification-payload (some? skip-reason)
                                            (delivery-status @failures @delivered))
                (throw-when-handlers-failed id @failures)
                (analytics/inc! :metabase-notification/send-ok {:payload-type payload_type})
                (if skip-reason
                  {:status :skipped
                   :skip_reason (str (skip-reason notification.payload/skip-reason->message (name skip-reason)))}
                  {:status :sent})))))
        (catch Exception e
          (let [undelivered? (delivery-failure? e)]
            ;; a delivery failure is already logged per channel, and the caller or the notification worker logs it
            (when-not undelivered?
              (log/errorf "Failed to send: %s" (ex-message e)))
            (analytics/inc! :metabase-notification/send-error {:payload-type payload_type})
            (throw (if undelivered?
                     (delivery-failure-for-caller e)
                     e))))
        (finally
          (analytics/dec-gauge! :metabase-notification/concurrent-tasks)
          ;; observed here so a send that throws is counted too
          (analytics/observe! :metabase-notification/send-duration-ms {:payload-type payload_type} (duration-ms-fn))
          (when-let [total-time (since-trigger-ms notification-info)]
            (analytics/observe! :metabase-notification/total-duration-ms {:payload-type payload_type} total-time)))))))

(defn- cron->next-execution-times
  "Returns the next n fired times for a given cron schedule.

  If the cron schedule doesn't have n future executions (e.g., one-off schedules),
  returns as many execution times as available."
  [cron-schedule n]
  (let [cron-expression (CronExpression. ^String cron-schedule)
        now             (t/java-date)]
    (loop [times     []
           next-time now
           remaining n]
      (if (zero? remaining)
        times
        (if-let [next-execution (.getNextValidTimeAfter cron-expression next-time)]
          (recur (conj times (t/instant next-execution))
                 next-execution
                 (dec remaining))
          ;; No more executions available
          times)))))

(defn- avg-interval-seconds
  "Returns the average seconds between executions for a given cron schedule by sampling future execution times.

  Using the average across multiple executions (rather than mean interval) helps handle
  irregular schedules (like workday-only alerts) consistently, ensuring that the priority doesn't
  fluctuate based on seasonality (e.g., different priority on Friday vs. Monday).

  For one-off schedules that don't repeat, returns 10 seconds to give them reasonable priority."
  [cron-schedule n]
  (assert (pos? n) "Need at least 1 execution time to calculate average")
  (let [times (cron->next-execution-times cron-schedule n)]
    (if (< (count times) 2)
      ;; Handle one-off schedules that don't repeat or have only one execution
      10
      (/ (t/as (t/duration (first times) (last times)) :seconds)
         (dec (count times))))))

(defn- subscription->deadline
  "Calculates a deadline for notification execution with priority based on frequency.

  More frequent notifications (based on cron schedule) receive shorter deadlines,
  which results in higher priority when multiple notifications are scheduled at
  the same time."
  [{:keys [type cron_schedule]}]
  (let [deadline-bonus (case type
                         :notification-subscription/cron
                         (let [avg-interval-seconds (avg-interval-seconds cron_schedule 10)
                               interval-less-than   (fn [duration] (< avg-interval-seconds (t/as duration :seconds)))]
                           (cond
                             (interval-less-than (t/minutes 1))  (t/seconds 5)
                             (interval-less-than (t/minutes 5))  (t/seconds 10)
                             (interval-less-than (t/minutes 30)) (t/seconds 15)
                             (interval-less-than (t/hours 1))    (t/seconds 30)
                             :else                               (t/seconds 60)))
                         ;; default to 30 seconds for non-cron subscriptions
                         (t/seconds 30))]
    (t/plus (t/local-date-time) deadline-bonus)))

;; A notification that can be put into a queue but has equal checks based on its ID
(deftype NotificationQueueEntry [id deadline]
  Object
  (equals [this  other]
    (and (instance? NotificationQueueEntry other)
         (= (.id this) (.id ^NotificationQueueEntry other))))

  (hashCode [this]
    (hash (.id this)))
  Comparable
  (compareTo [this other]
    (compare (.id this) (.id ^NotificationQueueEntry other))))

(defn- deadline-comparator
  "Comparator for sorting notifications by deadline."
  [a b]
  (compare (.deadline ^NotificationQueueEntry a) (.deadline ^NotificationQueueEntry b)))

(defprotocol NotificationQueueProtocol
  "Protocol for notification queue implementations."
  (put-notification!  [this notification] "Add a notification to the queue. If a notification with the same queue key is already in the queue, replace it and return the replaced one. The queue key is `:notification/queue-key` in the notification's metadata, else its `:id`.")
  (take-notification-with-timeout! [this timeout-ms] "Take the next notification from the queue, returning nil if timeout is reached.")
  (queue-size [this] "Get the current size of the queue."))

;; A priority queue that deduplicates notifications by queue key: `:notification/queue-key` in the
;; notification's metadata, else its `:id`
(deftype ^:private DedupPriorityQueue
         [^java.util.PriorityQueue                  items-list
          ^java.util.concurrent.ConcurrentHashMap   id->notification
          ^java.util.concurrent.locks.ReentrantLock queue-lock
          ^java.util.concurrent.locks.Condition     not-empty-cond]
  NotificationQueueProtocol
  (put-notification! [_ notification]
    (let [id   (or (:notification/queue-key (meta notification)) (:id notification) (str (random-uuid)))
          item (NotificationQueueEntry. id (subscription->deadline (:triggering_subscription notification)))]
      (.lock queue-lock)
      (try
        (when-not (.containsKey id->notification id)
          (.offer items-list item))
        (let [replaced (.put id->notification id notification)]
          ;; Signal that a notification is available
          (.signal not-empty-cond)
          replaced)
        (finally
          (.unlock queue-lock)))))

  (take-notification-with-timeout! [_ timeout-ms]
    (.lock queue-lock)
    (try
      ;; Wait until there's at least one notification or timeout
      (loop []
        (if (.isEmpty items-list)
          (if (.await not-empty-cond timeout-ms java.util.concurrent.TimeUnit/MILLISECONDS)
            (recur)
            nil) ; timeout occurred
          (let [^NotificationQueueEntry entry (.poll items-list)
                id                            (.id entry)]
            (.remove id->notification id))))
      (finally
        (.unlock queue-lock))))

  (queue-size [_]
    (.lock queue-lock)
    (try
      (.size items-list)
      (finally
        (.unlock queue-lock)))))

(defn- create-dedup-priority-queue
  "A thread-safe, prioritized notification queue with the following properties:
  - Notifications are identified by their queue key: `:notification/queue-key` in the metadata, else `:id`
  - Prioritized by deadline
  - Adding a notification with a queue key already in the queue replaces the existing one
  - Taking from an empty queue blocks until a notification is available
  - Multiple threads can safely add and take from the queue concurrently"
  []
  (let [queue-lock     (java.util.concurrent.locks.ReentrantLock.)
        not-empty-cond (.newCondition queue-lock)]
    (->DedupPriorityQueue (java.util.PriorityQueue. ^java.util.Comparator deadline-comparator)
                          (java.util.concurrent.ConcurrentHashMap.)
                          queue-lock
                          not-empty-cond)))

;; A simple array blocking queue for notification
(deftype BlockingQueue [^java.util.concurrent.ArrayBlockingQueue items-list]
  NotificationQueueProtocol
  (put-notification! [_ notification]
    (.put items-list notification))
  (take-notification-with-timeout! [_ timeout-ms]
    (.poll items-list timeout-ms java.util.concurrent.TimeUnit/MILLISECONDS))
  (queue-size [_]
    (.size items-list)))

(defn- create-blocking-queue
  "Create a blocking queue for notifications."
  []
  (BlockingQueue. (ArrayBlockingQueue. default-blocking-queue-size)))

(defn- queue-notification!
  "Put `notification` in `queue`, with the log context and the current task run in its metadata."
  [queue notification]
  (let [tagged   (-> notification
                     log/with-context-meta
                     task-history/track-run-work!)
        replaced (try
                   (put-notification! queue tagged)
                   (catch Throwable e
                     ;; `tagged` is not in the queue, so it will never run
                     (task-history/end-run-work! tagged)
                     (throw e)))]
    ;; the replaced map will never run. Release it outside the queue lock, because the last piece of work of a run
    ;; writes the run status. A failure there belongs to the run of the replaced map, not to this send, which is queued.
    (when replaced
      (try
        (task-history/end-run-work! replaced)
        (catch Throwable e
          (log/warn e "Could not end the task run work of a replaced notification"))))))

(defn- remaining-drain-nanos [end]
  (max 0 (unchecked-subtract (long end) (System/nanoTime))))

(defn- drain-expired? [deadline]
  (when-let [end @deadline]
    (zero? (remaining-drain-nanos end))))

(defn- run-notification-worker! [queue deadline discarded]
  (while (and (not (Thread/interrupted))
              (not (drain-expired? deadline))
              (or (nil? @deadline) (pos? (queue-size queue))))
    (try
      (when-let [notification (take-notification-with-timeout! queue 1000)]
        (if (drain-expired? deadline)
          (do
            (swap! discarded inc)
            ;; A blocked take can return after shutdown has already reported the queue size.
            (log/warnf "Discarding notification %s taken after the shutdown deadline" (:id notification)))
          (log/with-restored-context-from-meta notification
            (task-history/with-restored-run-id notification
              (send-notification-sync! notification)))))
      (catch InterruptedException e
        (log/warn "Notification worker interrupted, shutting down")
        (throw e))
      (catch Throwable e
        (log/error e "Error in notification worker")))))

(defn- interrupt-notification-workers! [^ExecutorService executor queue deadline discarded]
  ;; A send can swallow the interrupt. The expired deadline stops its worker from taking another.
  (reset! deadline (System/nanoTime))
  (.shutdownNow executor)
  (log/warnf "Interrupted notification workers at shutdown. Still queued: %d. Discarded so far: %d"
             (queue-size queue) @discarded)
  false)

(defn- await-drain! [^ExecutorService executor queue deadline discarded]
  (try
    (if (.awaitTermination executor (remaining-drain-nanos @deadline) TimeUnit/NANOSECONDS)
      (let [abandoned (+ (queue-size queue) @discarded)]
        (if (zero? abandoned)
          (log/info "Notification worker shut down successfully")
          (log/warnf "Notifications abandoned at shutdown: %d" abandoned))
        (zero? abandoned))
      (interrupt-notification-workers! executor queue deadline discarded))
    (catch InterruptedException _
      (try
        (interrupt-notification-workers! executor queue deadline discarded)
        (finally
          ;; A later dispatcher must also stop waiting.
          (.interrupt (Thread/currentThread)))))))

(defn- create-notification-dispatcher
  "Create a thread pool for sending notifications.
  There can only be one notification with the same queue key in the queue. The queue key is
  `:notification/queue-key` in the notification's metadata, else its `:id`.
  - if a notification with the same queue key is already in the queue, then replace it
  (we keep the latest version because it likely contains the most up-to-date information
  such as: creator_id, active status, handlers info etc.)
  - if a notification has no queue key and no id, put it into the queue regardless (used to send unsaved notifications)

  `:dispatch-fn` queues a notification while the dispatcher is open.
  `:close-fn` refuses new work and sets the shared drain deadline in [[System/nanoTime]] units.
  Call `:shutdown-fn` after `:close-fn` to wait until the deadline.
  It returns true if the workers stop and drain the queue.
  It interrupts any remaining workers if the wait expires or is interrupted."
  [pool-size queue]
  (let [^ThreadPoolExecutor executor (Executors/newFixedThreadPool
                                      pool-size
                                      (u/thread-factory "send-notification-thread-pool-%d" :daemon? false))
        deadline      (atom nil)
        discarded     (atom 0)
        start-worker! #(.submit executor ^Callable (fn [] (run-notification-worker! queue deadline discarded)))
        close!        (fn [end]
                        (compare-and-set! deadline nil end)
                        (.shutdown executor))]
    (log/infof "Starting notification thread pool with %d threads" pool-size)
    (dotimes [_ pool-size]
      (start-worker!))
    {:dispatch-fn (fn [notification]
                    (if @deadline
                      (do
                        (log/infof "Rejecting notification with id %d as the workers are being shutdown" (:id notification))
                        ::shutdown)
                      (do
                        (dotimes [_ (- pool-size (.getActiveCount executor))]
                          (log/debug "Starting a replacement notification worker")
                          (start-worker!))
                        (queue-notification! queue notification)
                        ::ok)))
     :close-fn    close!
     :shutdown-fn #(await-drain! executor queue deadline discarded)}))

(defonce ^:private dedup-priority-dispatcher
  (delay (create-notification-dispatcher (notification.settings/notification-thread-pool-size) (create-dedup-priority-queue))))

(defonce ^:private simple-blocking-dispatcher
  (delay (create-notification-dispatcher (notification.settings/notification-system-event-thread-pool-size) (create-blocking-queue))))

(defn- dispatch!
  [notification]
  (let [{:keys [dispatch-fn]} (case (:payload_type notification)
                                :notification/system-event
                                @simple-blocking-dispatcher
                                ;; notification/card, notification/dashboard
                                @dedup-priority-dispatcher)]
    (dispatch-fn notification)))

(mu/defn ^:private send-notification-async!
  "Send a notification asynchronously."
  [notification :- ::notification.payload/Notification]
  (dispatch! notification)
  nil)

(def ^:private Options
  [:map {:closed true}
   [:notification/sync? :boolean]])

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *default-options*
  "The default options for sending a notification."
  {:notification/sync? false})

(defn notification->task-run-info
  "Extract task run info from a notification for use with [[metabase.task-history.core/with-task-run]].
   - Card notifications (alerts): run_type :alert, entity_type :card
   - Dashboard notifications (subscriptions): run_type :subscription, entity_type :dashboard
   - Returns nil for other notification types or if entity_id would be nil.
   Handles both hydrated notifications (with :payload) and non-hydrated (with :payload_id)."
  [{:keys [id payload_type payload payload_id]}]
  (case payload_type
    :notification/card      (when-let [card-id (or (:card_id payload)
                                                   (some->> payload_id
                                                            notification.db/notification-card-card-id))]
                              {:run_type        :alert
                               :entity_type     :card
                               :entity_id       card-id
                               :notification_id id})
    :notification/dashboard (when-let [dashboard-id (or (:dashboard_id payload)
                                                        (some-> payload_id
                                                                notification.db/notification-dashboard-dashboard-id))]
                              {:run_type        :subscription
                               :entity_type     :dashboard
                               :entity_id       dashboard-id
                               :notification_id id})
    nil))

(mu/defn send-notification!
  "The function to send a notification. Defaults to `notification.send/send-notification-async!`."
  [notification :- ::notification.payload/Notification
   & {:keys [] :as options} :- [:maybe Options]]
  (let [options (merge *default-options* options)
        sync?   (:notification/sync? options)]
    ;; with-task-run is a no-op if already nested (e.g., from scheduler)
    (task-history/with-task-run (some-> (notification->task-run-info notification)
                                        (assoc :auto-complete sync?))
      (log/with-context {:notification_id (:id notification)
                         :payload_type    (:payload_type notification)}
        (let [notification (vary-meta notification assoc :notification/triggered-at-ns (u/start-timer))]
          (log/debugf "Will be send %s" (if sync? "synchronously" "asynchronously"))
          (if sync?
            (send-notification-sync! notification)
            (send-notification-async! notification)))))))

(defn- realize-dispatcher [dispatcher]
  (try
    @dispatcher
    (catch Exception e
      (log/error e "Could not create a notification dispatcher")
      nil)))

(defn shutdown!
  "Stop both notification dispatchers, letting each send what it has queued.
  Waits up to [[notification.settings/notification-shutdown-timeout-seconds]] in all, then abandons what is left."
  []
  (let [workers (u/keepv realize-dispatcher [dedup-priority-dispatcher simple-blocking-dispatcher])]
    (log/with-context {:dispatcher-count (count workers)}
      (log/info "Shutting down notification dispatchers...")
      (try
        (let [timeout-s (notification.settings/notification-shutdown-timeout-seconds)
              deadline  (unchecked-add (System/nanoTime) (.toNanos TimeUnit/SECONDS timeout-s))
              _         (run! #((:close-fn %) deadline) workers)
              drained   (mapv #((:shutdown-fn %)) workers)]
          (when (every? true? drained)
            (log/info "All notification workers shut down successfully")))
        (catch Exception e
          (log/error e "Error shutting down notification workers"))))))

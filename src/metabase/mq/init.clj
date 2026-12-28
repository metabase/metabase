(ns metabase.mq.init
  "Initializes the mq subsystem at startup."
  (:require
   [metabase.mq.listener :as listener]
   [metabase.mq.publish-buffer :as publish-buffer]
   [metabase.mq.queue.backend :as q.backend]
   [metabase.mq.queue.concurrency :as q.concurrency]
   [metabase.mq.queue.memory :as q.memory]
   [metabase.mq.queue.polling :as q.polling]
   [metabase.mq.queue.quartz :as q.quartz]
   [metabase.mq.queue.registry :as q.registry]
   [metabase.mq.settings :as mq.settings]
   [metabase.mq.task.outbox]
   [metabase.mq.task.queue-reaper]
   [metabase.startup.core :as startup]
   [metabase.task.core :as task]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]))

(def ^:private queue-backends
  {q.quartz/backend-id q.quartz/backend
   q.memory/backend-id q.memory/backend})

(def ^:private valid-queue-backends (set (keys queue-backends)))

(defn- resolve-backend [label table kw-or-instance]
  (if (keyword? kw-or-instance)
    (or (get table kw-or-instance)
        (throw (ex-info (str "Unknown " label " backend: " kw-or-instance)
                        {:backend kw-or-instance :valid (set (keys table))})))
    kw-or-instance))

(defn start!
  "Initializes the MQ subsystem with the given backend. Returns a handle that must be
   passed to [[stop!]] to shut down and restore the previous backend state.

   `queue-be` may be either a keyword identifier (e.g. `:queue.backend/memory`)
   or a concrete backend instance.

   Called by [[startup/def-startup-logic!]] with production backends (handle discarded;
   production shutdown uses [[startup/def-shutdown-logic!]] instead) and by
   `metabase.mq.test-util/with-test-mq` with isolated memory backends.

   Backends are set globally via `alter-var-root`. For test isolation, bind
   `listener/*listeners*` and `publish-buffer/*publish-buffer*` with fresh atoms.

   The returned handle records whether THIS call started the global worker pool and
   publish-buffer flush executor (`:owns-worker-pool?`, `:owns-buffer-flush?`). The
   matching [[stop!]] only shuts those down if this call started them — so a test
   fixture running against an already-live server can no-op the global teardown."
  [queue-be]
  (let [queue-instance     (resolve-backend "queue" queue-backends queue-be)
        prev-queue-be      q.backend/*backend*]
    (alter-var-root #'q.backend/*backend* (constantly queue-instance))
    (log/infof "Queue backend: %s" queue-be)
    (q.registry/register-queues!)
    (listener/register-listeners!)
    (let [owns-buffer-flush? (publish-buffer/start-publish-buffer-flush!)
          owns-worker-pool?  (q.polling/start-worker-pool!)]
      (q.backend/start! queue-instance)
      {:prev-queue-be      prev-queue-be
       :queue-be           queue-instance
       :owns-buffer-flush? owns-buffer-flush?
       :owns-worker-pool?  owns-worker-pool?})))

(defn stop!
  "Shuts down the MQ subsystem.

   Called with no arguments (production): shuts down all services using the current backend vars.

   Called with a handle (the map returned by [[start!]]): additionally restores the previous
   backend state and only shuts down globals (worker pool, publish-buffer flush) if this call
   owned them. Used by `metabase.mq.test-util/with-test-mq` for test isolation — a test
   that borrows an already-running server's globals leaves them alone on teardown."
  ([]
   (publish-buffer/stop-publish-buffer-flush!)
   (when-let [qb q.backend/*backend*] (q.backend/shutdown! qb))
   (q.polling/shutdown-worker-pool!)
   (reset! listener/*listeners* {}))
  ([{:keys [prev-queue-be queue-be
            owns-buffer-flush? owns-worker-pool?]}]
   ;; Always force-drain the (currently bound) publish buffer so test fixtures that bound a
   ;; fresh `*publish-buffer*` don't lose buffered messages when their teardown runs without
   ;; owning the global flush executor. The executor itself is only shut down if THIS call
   ;; started it.
   (publish-buffer/flush-publish-buffer! true)
   (when owns-buffer-flush? (publish-buffer/stop-publish-buffer-flush!))
   (when queue-be (q.backend/shutdown! queue-be))
   (when owns-worker-pool? (q.polling/shutdown-worker-pool!))
   (reset! listener/*listeners* {})
   (alter-var-root #'q.backend/*backend* (constantly prev-queue-be))))

(mu/defn await-idle! :- :boolean
  "Publish every message still buffered, then wait up to `timeout-ms` for this process to finish the messages that only
  it has, and return whether it did. Those are the ones being handled, and with the in-memory backend also the queued
  ones. Any other backend keeps queued messages outside the process."
  [timeout-ms :- nat-int?]
  (publish-buffer/flush-now!)
  (let [backend q.backend/*backend*
        memory? (and backend (= q.memory/backend-id (q.backend/backend-id backend)))]
    (boolean (u/poll {:thunk       #(and (empty? @q.concurrency/*in-flight*)
                                         (or (not memory?)
                                             (every? (comp zero? :count) (q.backend/queue-depths backend))))
                      :done?       true?
                      :timeout-ms  timeout-ms
                      :interval-ms 10}))))

(defn- resolve-queue-be []
  (let [queue-be (or (some->> (mq.settings/queue-backend) (keyword "queue.backend"))
                     (if (task/scheduler-disabled?)
                       (do (log/warn (str "Task scheduler is disabled (MB_DISABLE_SCHEDULER); using the in-memory queue "
                                          "backend. Queue messages will not survive a restart and are not shared "
                                          "across nodes."))
                           :queue.backend/memory)
                       :queue.backend/quartz))]
    (when-not (contains? valid-queue-backends queue-be)
      (throw (ex-info (str "Invalid queue backend: " queue-be
                           ". Valid backends: " valid-queue-backends)
                      {:backend queue-be :valid valid-queue-backends})))
    queue-be))

;; Misconfigurations must abort the boot here: a throw from ::MqStart (startup *logic*) is logged and
;; swallowed, but a throw from a startup *validation* fails startup.
(defmethod startup/def-startup-validation! ::MqBackendValidation [_]
  (when-let [explicit (some->> (mq.settings/queue-backend) (keyword "queue.backend"))]
    (when-not (contains? valid-queue-backends explicit)
      (throw (ex-info (str "Invalid queue backend: " explicit
                           ". Valid backends: " valid-queue-backends)
                      {:backend explicit :valid valid-queue-backends})))
    (when (and (= explicit :queue.backend/quartz) (task/scheduler-disabled?))
      (throw (ex-info (str "The queue backend is explicitly set to `quartz` but the task scheduler is disabled "
                           "(MB_DISABLE_SCHEDULER). Quartz queue messages would be accepted but never delivered. "
                           "Unset MB_QUEUE_BACKEND to fall back to the in-memory backend, or re-enable the "
                           "scheduler.")
                      {:backend explicit :scheduler-disabled true})))))

(defmethod startup/def-startup-logic! ::MqStart [_]
  (start! (resolve-queue-be)))

;; Run after all other startup logic so listener registration, transports, and polling threads
;; only come up once the rest of the system is ready.
(defmethod startup/startup-priority ::MqStart [_] Long/MAX_VALUE)

(defmethod startup/def-shutdown-logic! ::MqShutdown [_]
  (stop!))

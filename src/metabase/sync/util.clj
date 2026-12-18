(ns metabase.sync.util
  "Utility functions and macros to abstract away some common patterns and operations across the sync processes, such
  as logging start/end messages."
  (:require
   [clojure.math.numeric-tower :as math]
   [clojure.string :as str]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase.analytics-interface.core :as analytics]
   [metabase.database-routing.core :as database-routing]
   [metabase.driver :as driver]
   [metabase.driver.util :as driver.u]
   [metabase.events.core :as events]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.models.interface :as mi]
   [metabase.premium-features.core :as premium-features]
   [metabase.query-processor.interface :as qp.i]
   [metabase.query-processor.pipeline :as qp.pipeline]
   [metabase.sync.db :as sync.db]
   [metabase.task-history.core :as task-history]
   [metabase.tracing.core :as tracing]
   [metabase.util :as u]
   [metabase.util.date-2 :as u.date]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [metabase.util.memory :as u.mem]
   [metabase.warehouses.models.database :as database]
   [toucan2.realize :as t2.realize])
  (:import
   (java.io InterruptedIOException)
   (java.nio.channels ClosedByInterruptException)
   (java.sql SQLTransientConnectionException)
   (java.time.temporal Temporal)))

(set! *warn-on-reflection* true)

(def ^:private transform-temp-table-prefix
  "Prefix used for temporary tables created during transforms."
  "mb_transform_temp_table")

(defn is-temp-transform-table?
  "Return true when `table` matches the transform temporary table naming pattern and transforms are enabled."
  [table]
  (boolean
   (when (and (premium-features/any-transforms-enabled?) (:name table))
     (str/starts-with? (u/lower-case-en (:name table)) transform-temp-table-prefix))))

(events/derive! ::event :metabase/event)

(def ^:private sync-event-topics
  #{:event/sync-begin
    :event/sync-end
    :event/analyze-begin
    :event/analyze-end
    :event/refingerprint-begin
    :event/refingerprint-end
    :event/cache-field-values-begin
    :event/cache-field-values-end
    :event/sync-metadata-begin
    :event/sync-metadata-end})

(doseq [topic sync-event-topics]
  (events/derive! topic ::event))

(def ^:private Topic
  [:and
   events/Topic
   [:fn
    {:error/message "Sync event deriving from :metabase.sync.util/event"}
    #(events/isa? % ::event)]])

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                          SYNC OPERATION "MIDDLEWARE"                                           |
;;; +----------------------------------------------------------------------------------------------------------------+

;; When using the `sync-operation` macro below the BODY of the macro will be executed in the context of several
;; different functions below that do things like prevent duplicate operations from being ran simultaneously and taking
;; care of things like event publishing, error handling, and logging.
;;
;; These basically operate in a middleware pattern, where the various different steps take a function, and return a
;; new function that will execute the original in whatever context or with whatever side effects appropriate for that
;; step.

;; This looks something like {:sync #{1 2}, :cache #{2 3}} when populated.
;; Key is a type of sync operation, e.g. `:sync` or `:cache`; vals are sets of DB IDs undergoing that operation.
;;
;; TODO - as @salsakran mentioned it would be nice to do this via the DB so we could better support multi-instance
;; setups in the future
(defonce ^:private operation->db-ids (atom {}))

;; In-JVM only, same scope as `operation->db-ids`.
(defonce ^:private external-busy-predicates (atom []))

(defn register-busy-predicate!
  "Register a 0-arity `pred` to be checked before each `do-sync-operation`.
  `pred` returns nil to permit the sync, or `{:reason \"...\"}` to skip it
  (logged at WARN by the caller)."
  [pred]
  (swap! external-busy-predicates conj pred))

(defn- external-busy []
  (some (fn [p] (p)) @external-busy-predicates))

(defn with-duplicate-ops-prevented
  "Run `f` in a way that will prevent it from simultaneously being ran more for a single database more than once for a
  given `operation`. This prevents duplicate sync-like operations from taking place for a given DB, e.g. if a user
  hits the `Sync` button in the admin panel multiple times.

    ;; Only one `sync-db!` for `database-id` will be allowed at any given moment; duplicates will be ignored
    (with-duplicate-ops-prevented
     :sync database-id
     #(sync-db! database-id))"
  {:style/indent [:form]}
  [operation database f]
  (fn []
    (when-not (contains? (@operation->db-ids operation) (u/the-id database))
      (try
        ;; mark this database as currently syncing so we can prevent duplicate sync attempts (#2337)
        (swap! operation->db-ids update operation #(conj (or % #{}) (u/the-id database)))
        (log/debug "Sync operations in flight:" (m/filter-vals seq @operation->db-ids))
        ;; do our work
        (f)
        ;; always take the ID out of the set when we are through
        (finally
          (swap! operation->db-ids update operation #(disj % (u/the-id database))))))))

(mu/defn- with-sync-events
  "Publish events related to beginning and ending a sync-like process, e.g. `:sync-database` or `:cache-values`, for a
  `database-id`. `f` is executed between the logging of the two events."
  {:style/indent [:form]}
  ;; we can do everyone a favor and infer the name of the individual begin and sync events
  ([event-name-prefix :- :keyword
    database    :- ::lib.schema.metadata/database
    f                 :- fn?]
   (letfn [(event-keyword [prefix suffix]
             (keyword (or (namespace event-name-prefix) "event")
                      (str (name prefix) suffix)))]
     (with-sync-events
      (event-keyword event-name-prefix "-begin")
      (event-keyword event-name-prefix "-end")
      database
      f)))

  ([begin-event-name :- Topic
    end-event-name   :- Topic
    database   :- ::lib.schema.metadata/database
    f                :- fn?]
   (fn []
     (let [start-time    (System/nanoTime)
           tracking-hash (str (random-uuid))]
       (events/publish-event! begin-event-name {:database_id (u/the-id database), :custom_id tracking-hash})
       (let [return        (f)
             total-time-ms (int (/ (- (System/nanoTime) start-time)
                                   1000000.0))]
         (events/publish-event! end-event-name {:database_id  (u/the-id database)
                                                :custom_id    tracking-hash
                                                :running_time total-time-ms})
         return)))))

(defn- with-start-and-finish-logging*
  "Logs start/finish messages using `log-fn`, timing `f`"
  {:style/indent [:form]}
  [log-fn message f]
  (let [start-time (System/nanoTime)
        _          (log-fn (u/format-color 'magenta "STARTING: %s (%s)" message (u.mem/pretty-usage-str)))
        result     (f)]
    (log-fn (u/format-color 'magenta "FINISHED: %s (%s) (%s)"
                            message
                            (u/format-nanoseconds (- (System/nanoTime) start-time))
                            (u.mem/pretty-usage-str)))
    result))

(defn- with-start-and-finish-logging
  "Log `message` about a process starting, then run `f`, and then log a `message` about it finishing.
   (The final message includes a summary of how long it took to run `f`.)"
  {:style/indent [:form]}
  [message f]
  (fn []
    (with-start-and-finish-logging* #(log/info %) message f)))

(defn- do-with-start-and-finish-debug-logging
  "Similar to `with-start-and-finish-logging except invokes `f` and returns its result and logs at the debug level"
  {:style/indent [:form]}
  [message f]
  (with-start-and-finish-logging* #(log/info %) message f))

(defn- with-db-logging-disabled
  "Disable all QP and DB logging when running BODY. (This should be done for *all* sync-like processes to avoid
  cluttering the logs.)"
  {:style/indent [:form]}
  [f]
  (fn []
    (binding [qp.i/*disable-qp-logging* true]
      (f))))

(defn- sync-in-context
  "Pass the sync operation defined by `body` to the `database`'s driver's implementation of `sync-in-context`.
  This method is used to do things like establish a connection or other driver-specific steps needed for sync
  operations."
  [database f]
  (fn []
    (driver/sync-in-context (driver.u/database->driver database) database
                            f)))

(defonce ^:private transient-exception-hierarchy
  (make-hierarchy))

(defn register-transient-exception
  "Register exception `klass` as a transient connection/environment-level failure — one that is expected to clear on a
  later sync. [[transient-exception?]] then returns true for `klass` and its subclasses, so sync aborts and retries
  the whole run later rather than treating the failure as permanent. Drivers may register driver-specific connection
  exceptions this way."
  [klass]
  (alter-var-root #'transient-exception-hierarchy derive klass ::transient-exception))

(doseq [klass [java.net.ConnectException
               java.net.NoRouteToHostException
               java.net.UnknownHostException
               com.mchange.v2.resourcepool.CannotAcquireResourceException
               javax.net.ssl.SSLHandshakeException]]
  (register-transient-exception klass))

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *log-exceptions-and-continue?*
  "Whether to log exceptions during a sync step and proceed with the rest of the sync process. This is the default
  behavior. You can disable this for debugging or test purposes."
  true)

(defn transient-exception?
  "True if `e` (or any of its causes) is a connection/environment-level failure — database unreachable, connection
  pool exhausted, SSL handshake failure, and similar — rather than a failure that says anything about the data being
  synced. Such failures are expected to clear on a later sync and should not be treated as a permanent failure of the
  entity being synced. Register additional classes with [[register-transient-exception]]."
  [e]
  (or (isa? transient-exception-hierarchy (class e) ::transient-exception)
      (and (instance? SQLTransientConnectionException e)
           (= "08006" (.getSQLState ^SQLTransientConnectionException e)))
      (some-> (ex-cause e) recur)))

(defn- customer-environment-sql-exception?
  [^java.sql.SQLException e]
  (let [state (.getSQLState e)]
    (or (some-> state (str/starts-with? "28"))                      ; invalid authorization specification
        (= state "42501")                                           ; insufficient privilege
        (and (= state "42000")                                      ; MySQL: access denied to a db, table, or column
             (contains? #{1044 1142 1143} (.getErrorCode e)))
        (some-> (ex-message e) (str/includes? "user mapping not found")))))  ; Postgres FDW

(defn- customer-environment-exception*?
  [e]
  (or (and (instance? java.sql.SQLException e)
           (customer-environment-sql-exception? e))
      ;; checked on every exception: a JDBC driver may put the AWS SDK's message in its own SQLException
      (some-> (ex-message e) (str/includes? "not authorized to perform:"))))  ; AWS IAM denial (Athena, Glue)

(defn customer-environment-exception?
  "True if `e` (or any of its causes) is a failure the customer has to fix in their own environment -- the connecting
  user lacks a login, a grant, a user mapping, or an IAM permission -- rather than a Metabase bug. Like
  [[transient-exception?]] failures, these are still logged, but not at ERROR."
  [e]
  (boolean (some customer-environment-exception*? (u/full-exception-chain e))))

(defn do-with-error-handling
  "Internal implementation of [[with-error-handling]]; use that instead of calling this directly."
  ([f]
   (do-with-error-handling "Error running sync step" f))

  ([message f]
   (try
     (f)
     (catch Throwable e
       (if (and *log-exceptions-and-continue?* (not (transient-exception? e)))
         (do
           (log/warn message (ex-message e))
           e)
         (throw e))))))

(defn fatal-exception?
  "Whether `e` is a Throwable with an Error or an interrupt in its chain, which no sync step retries past."
  [e]
  (boolean (and (instance? Throwable e)
                (some #(or (instance? Error %) (instance? InterruptedException %)) (u/full-exception-chain e)))))

(defn rethrow-fatal
  "Throw `result` when it is a [[fatal-exception?]], and return it otherwise."
  [result]
  (if (fatal-exception? result)
    (throw result)
    result))

(defn vm-error-or-interrupt?
  "Whether `e` is a Throwable after which this thread should not go on to the next table: a `VirtualMachineError` (such
  as out of memory) or an interrupt in its chain, or any Throwable while the thread's interrupt flag is set."
  [e]
  (boolean (and (instance? Throwable e)
                (or (.isInterrupted (Thread/currentThread))
                    (some #(or (instance? VirtualMachineError %)
                               (instance? InterruptedException %)
                               (instance? InterruptedIOException %)
                               (instance? ClosedByInterruptException %))
                          (u/full-exception-chain e))))))

(defmacro with-error-handling
  "Execute `body` in a way that catches and logs any Exceptions thrown, and returns the exception itself if they do so.
  Pass a `message` to help provide information about what failed for the log message.

  Exceptions classified as transient (see [[transient-exception?]]) are not swallowed: the sync is aborted, as the
  database could not be reached and the failure is expected to clear on a later sync."
  {:style/indent 1}
  [message & body]
  `(do-with-error-handling ~message (^:once fn* [] ~@body)))

(defn do-with-returning-throwable
  "Internal implementation of [[with-returning-throwable]]; use that instead of calling this directly."
  [message f]
  (try (f)
       (catch Throwable e
         (if *log-exceptions-and-continue?*
           (do
             (log/warn message (ex-message e))
             {:throwable e})
           (throw e)))))

(defmacro with-returning-throwable
  "Execute `body`, catching any exception and returning it as `{:throwable e}`"
  {:style/indent 1}
  [message & body]
  `(do-with-returning-throwable ~message (^:once fn* [] ~@body)))

(def ^:private operation->run-type
  "Map sync operation keywords to task run types."
  {:sync              :sync
   :sync-metadata     :sync
   :cache-field-values :sync
   :analyze           :fingerprint
   :refingerprint     :fingerprint})

(declare set-initial-database-sync-aborted!)

(defn- log-escaped-error
  "Logs `e`, which stopped the sync operation that `message` describes: at WARN when the cause is the connection or the
  customer's environment, else at ERROR."
  [message e]
  (if (or (transient-exception? e) (customer-environment-exception? e))
    (log/warnf "Error in %s: %s" message (ex-message e))
    (log/errorf "Error in %s: %s" message (ex-message e))))

(mu/defn- do-sync-operation*
  "Shared core of [[do-sync-operation]] and [[do-explicit-sync-operation]]. Runs the sync work `f`
  wrapped in the surrounding machinery (task-history, events, logging, duplicate-op prevention).
  Performs no eligibility gating itself — the public wrappers decide whether to call it."
  [operation :- :keyword                ; something like `:sync-metadata` or `:refingerprint`
   database  :- ::lib.schema.metadata/database
   message   :- ms/NonBlankString
   f         :- fn?]
  (driver.u/with-database-log-context database
    (if-let [busy (external-busy)]
      (log/warnf "Skipping %s for database %d: %s"
                 (name operation) (u/the-id database) (:reason busy))
      (let [run-type (operation->run-type operation)]
        (task-history/with-task-run (when run-type
                                      {:run_type    run-type
                                       :entity_type :database
                                       :entity_id   (u/the-id database)})
          (let [sync-fn (with-duplicate-ops-prevented
                         operation database
                         (with-sync-events
                          operation database
                          (with-start-and-finish-logging
                           message
                           (with-db-logging-disabled
                            (sync-in-context database
                                             (partial do-with-error-handling (format "Error in sync step %s" message) f))))))
                result (try
                         (database-routing/with-anonymous-router-access (sync-fn))
                         (catch Throwable e
                           (log-escaped-error message e)
                           (when (#{:sync :sync-metadata} operation)
                             (set-initial-database-sync-aborted! database e))
                           (throw e)))]
            (when (instance? Throwable result)
              (analytics/inc! :metabase-sync/failures {:driver (name (:engine database))}))
            result))))))

(mu/defn do-sync-operation
  "Internal implementation of [[sync-operation]]; use that instead of calling this directly. Runs
  only when the database is eligible for *automatic* sync (see
  [[metabase.warehouses.models.database/should-auto-sync?]]) — i.e. it is suppressed when the
  `disable-auto-sync` setting is on."
  [operation :- :keyword
   database  :- ::lib.schema.metadata/database
   message   :- ms/NonBlankString
   f         :- fn?]
  (when (database/should-auto-sync? (u/the-id database))
    (do-sync-operation* operation database message f)))

(mu/defn do-explicit-sync-operation
  "Internal implementation of [[explicit-sync-operation]]; use that instead of calling this directly.
  For explicit, user-requested syncs (e.g. the Sync-now button): runs whenever the database is
  syncable at all (see [[metabase.warehouses.models.database/should-sync?]]), ignoring the
  `disable-auto-sync` setting, which suppresses only automatically-triggered syncs."
  [operation :- :keyword
   database  :- ::lib.schema.metadata/database
   message   :- ms/NonBlankString
   f         :- fn?]
  (when (database/should-sync? (u/the-id database))
    (do-sync-operation* operation database message f)))

(defmacro sync-operation
  "Perform the operations in `body` as a sync operation, which wraps the code in several special macros that do things
  like error handling, logging, duplicate operation prevention, and event publishing. Intended for use with the
  various top-level sync operations, such as `sync-metadata` or `analyze`. Suppressed when
  `disable-auto-sync` is on; for explicit user-requested syncs use [[explicit-sync-operation]]."
  {:style/indent 3}
  [operation database message & body]
  `(do-sync-operation ~operation ~database ~message (fn [] ~@body)))

(defmacro explicit-sync-operation
  "Like [[sync-operation]], but for explicit, user-requested syncs: the work runs even when the
  `disable-auto-sync` setting is enabled (that setting suppresses only automatically-triggered syncs)."
  {:style/indent 3}
  [operation database message & body]
  `(do-explicit-sync-operation ~operation ~database ~message (fn [] ~@body)))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                              EMOJI PROGRESS METER                                              |
;;; +----------------------------------------------------------------------------------------------------------------+

;; This is primarily provided because it makes sync more fun to look at. The functions below make it fairly simple to
;; log a progress bar with a corresponding emoji when iterating over a sequence of objects during sync, e.g. syncing
;; all the Tables in a given Database.

(def ^:private ^:const ^Integer emoji-meter-width 50)

(def ^:private progress-emoji
  ["😱"   ; face screaming in fear
   "😢"   ; crying face
   "😞"   ; disappointed face
   "😒"   ; unamused face
   "😕"   ; confused face
   "😐"   ; neutral face
   "😬"   ; grimacing face
   "😌"   ; relieved face
   "😏"   ; smirking face
   "😋"   ; face savouring delicious food
   "😊"   ; smiling face with smiling eyes
   "😍"   ; smiling face with heart shaped eyes
   "😎"]) ; smiling face with sunglasses

(defn- percent-done->emoji [percent-done]
  (let [last-idx (dec (count progress-emoji))
        idx      (int (math/round (* percent-done last-idx)))]
    (progress-emoji (max 0 (min last-idx idx)))))

(defn emoji-progress-bar
  "Create a string that shows progress for something, e.g. a database sync process.

     (emoji-progress-bar 10 40)
       -> \"[************······································] 😒   25%"
  [completed total log-every-n]
  (let [percent-done (float (/ completed total))
        filleds      (int (* percent-done emoji-meter-width))
        blanks       (- emoji-meter-width filleds)]
    (when (or (zero? (mod completed log-every-n))
              (= completed total))
      (str "["
           (str/join (repeat filleds "*"))
           (str/join (repeat blanks "·"))
           (format "] %s  %3.0f%%" (u/emoji (percent-done->emoji percent-done)) (* percent-done 100.0))))))

(defmacro with-emoji-progress-bar
  "Run BODY with access to a function that makes using our amazing emoji-progress-bar easy like Sunday morning.
  Calling the function will return the appropriate string output for logging and automatically increment an internal
  counter as needed.

    (with-emoji-progress-bar [progress-bar 10]
      (dotimes [i 10]
        (println (progress-bar))))"
  {:style/indent 1}
  [[emoji-progress-fn-binding total-count] & body]
  `(let [finished-count#            (atom 0)
         total-count#               ~total-count
         log-every-n#               (Math/ceil (/ total-count# 10))
         ~emoji-progress-fn-binding (fn [] (emoji-progress-bar (swap! finished-count# inc) total-count# log-every-n#))]
     ~@body))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                            INITIAL SYNC STATUS                                                 |
;;; +----------------------------------------------------------------------------------------------------------------+

;; If this is the first sync of a database, we need to update the `initial_sync_status` field on individual tables
;; when they have finished syncing, as well as the corresponding field on the database itself when the entire sync
;; is complete (excluding analysis). This powers a UX that displays the progress of the initial sync to the admin who
;; added the database, and enables individual tables when they become usable for queries.

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *batch-size*
  "Size of table update partition."
  20000)

(defn set-initial-database-sync-complete!
  "Marks initial sync as complete for this database so that this is reflected in the UI, if not already set"
  [database]
  (when (not= (sync.db/database-initial-sync-status (u/the-id database)) "complete")
    (database/update-databases! [{:id (u/the-id database) :initial_sync_status "complete"
                                  :initial_sync_error  nil}])))

(defn set-initial-database-sync-aborted!
  "Marks initial sync as aborted for this database, recording the message of `error` (the Throwable that aborted it)
  so that the cause can be displayed on the UI"
  [database error]
  (when (not= (sync.db/database-initial-sync-status (u/the-id database)) "complete")
    (database/update-databases! [{:id (u/the-id database) :initial_sync_status "aborted"
                                  :initial_sync_error  (ex-message error)}])))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                          OTHER SYNC UTILITY FUNCTIONS                                          |
;;; +----------------------------------------------------------------------------------------------------------------+

(mu/defn reducible-sync-tables
  "Returns a reducible of all the Tables that should go through the sync processes for `database`.

  Returns tables ordered by `[schema name]` so results match the order expected by [[metabase.driver/describe-fks]]."
  [database                       :- ::lib.schema.metadata/database
   & {:keys [schema-names table-names]} :- [:maybe ::driver/describe-fks.options]]
  (eduction (map t2.realize/realize)
            (sync.db/sync-tables-reducible (u/the-id database) schema-names table-names)))

(defn sync-tables-count
  "The count of all tables that should be synced for `database`."
  [database]
  (sync.db/sync-tables-count (u/the-id database)))

(defn refingerprint-reducible-sync-tables
  "A reducible collection of all the Tables that should go through the sync processes for `database`, in the
   order they should be refingerprinted (by earliest last_analyzed timestamp)."
  [database]
  (eduction (map t2.realize/realize)
            (sync.db/sync-tables-by-earliest-analyzed-reducible (u/the-id database))))

(defn sync-schemas
  "Returns all the Schemas that have their metadata sync'd for `database`.
  Assumes the database supports schemas."
  [database]
  (vec (map :schema (sync.db/sync-table-schemas (u/the-id database)))))

(defmulti name-for-logging
  "Return an appropriate string for logging an object in sync logging messages. Should be something like

    \"postgres Database 'test-data'\"

  This function is used all over the sync code to make sure we have easy access to consistently formatted descriptions
  of various objects."
  {:arglists '([instance])}
  (fn [instance]
    (or (:lib/type instance) (mi/model instance))))

(defmethod name-for-logging :metadata/database
  [{database-name :name, id :id, engine :engine}]
  (format "%s Database %s ''%s''" (name engine) (str (or id "")) database-name))

(defn table-name-for-logging
  "Return an appropriate string for logging a table in sync logging messages."
  [& {:keys [id schema name]}]
  (format "Table %s ''%s''" (or (str id) "") (str (when (seq schema) (str schema ".")) name)))

(defmethod name-for-logging :model/Table [table]
  (table-name-for-logging table))

(defn field-name-for-logging
  "Return an appropriate string for logging a field in sync logging messages."
  [& {:keys [id name]}]
  (format "Field %s ''%s''" (or (str id) "") name))

(defmethod name-for-logging :model/Field [field]
  (field-name-for-logging field))

;;; this is used for result metadata stuff.
(defmethod name-for-logging :default [{field-name :name}]
  (format "Field ''%s''" field-name))

(mu/defn calculate-duration-str :- :string
  "Given two datetimes, calculate the time between them, return the result as a string"
  [begin-time :- (ms/InstanceOfClass Temporal)
   end-time   :- (ms/InstanceOfClass Temporal)]
  (u/format-nanoseconds (.toNanos (t/duration begin-time end-time))))

(def ^:private TimedSyncMetadata
  "Metadata common to both sync steps and an entire sync/analyze operation run"
  [:map {:closed true}
   [:start-time                  (ms/InstanceOfClass Temporal)]
   [:end-time   {:optional true} (ms/InstanceOfClass Temporal)]])

(def ^:private StepStats
  "Step-specific stats a `sync-fn` may add to its `StepRunMetadata`, across all of the sync/analyze steps."
  [:map {:closed true}
   [:added-indexes          {:optional true} :int]
   [:chained-ctes           {:optional true} :boolean]
   [:cloud                  {:optional true} :boolean]
   [:created                {:optional true} :int]
   [:default-schema         {:optional true} [:maybe :string]]
   [:deleted                {:optional true} :int]
   [:errors                 {:optional true} :int]
   [:failed-fingerprints    {:optional true} :int]
   [:fields-classified      {:optional true} :int]
   [:fields-failed          {:optional true} :int]
   [:fields-labeled         {:optional true} :int]
   [:fields-scanned         {:optional true} :int]
   [:fields-scored          {:optional true} :int]
   [:fingerprints-attempted {:optional true} :int]
   [:flavor                 {:optional true} :string]
   [:no-data-fingerprints   {:optional true} :int]
   [:probed                 {:optional true} :int]
   [:queries                {:optional true} :int]
   [:removed-indexes        {:optional true} :int]
   [:semantic-version       {:optional true} [:or
                                              [:sequential :int]
                                              [:map {:closed true} [:major :int] [:minor :int]]]]
   [:single-node            {:optional true} :boolean]
   [:tables-classified      {:optional true} :int]
   [:throwable              {:optional true} [:maybe (ms/InstanceOfClass Throwable)]]
   [:timezone-id            {:optional true} [:maybe :string]]
   [:too-large              {:optional true} :int]
   [:total-failed           {:optional true} :int]
   [:total-fields           {:optional true} :int]
   [:total-fks              {:optional true} :int]
   [:total-indexes          {:optional true} :int]
   [:total-tables           {:optional true} :int]
   [:updated                {:optional true} :int]
   [:updated-fields         {:optional true} :int]
   [:updated-fingerprints   {:optional true} :int]
   [:updated-fks            {:optional true} :int]
   [:updated-tables         {:optional true} :int]
   [:version                {:optional true} :string]
   [:nested-field-tables    {:optional true} :int]
   ;; added by [[do-with-call-stats]]: the queries the step ran in the warehouse
   [:query-call-ms          {:optional true} :int]
   [:query-calls            {:optional true} :int]
   [:query-rows             {:optional true} :int]])

(mr/def ::StepRunMetadata
  [:merge
   TimedSyncMetadata
   StepStats
   [:map
    [:log-summary-fn [:maybe [:=> [:cat [:ref ::StepRunMetadata]] :string]]]]])

(def ^:private StepRunMetadata
  "Map with metadata about the step. Contains both generic information like `start-time` and `end-time` and step
  specific information"
  [:ref ::StepRunMetadata])

(mr/def ::StepNameWithMetadata
  [:tuple
   ;; step name
   :string
   ;; step metadata
   StepRunMetadata])

(def StepNameWithMetadata
  "Pair with the step name and metadata about the completed step run"
  [:ref ::StepNameWithMetadata])

(def ^:private SyncOperationMetadata
  "Timing and step information for the entire sync or analyze run"
  [:merge
   TimedSyncMetadata
   [:map
    [:steps [:maybe [:sequential StepNameWithMetadata]]]]])

(def ^:private LogSummaryFunction
  "A log summary function takes a `StepRunMetadata` and returns a string with a step-specific log message"
  [:=> [:cat StepRunMetadata] :string])

(def ^:private StepDefinition
  "Defines a step. `:sync-fn` runs the step, returns a map that contains step specific metadata. `log-summary-fn`
  takes that metadata and turns it into a string for logging. `:essential?` marks a step whose failure leaves the
  database unusable (e.g. field sync), so initial sync should be reported as failed rather than complete."
  [:map {:closed true}
   [:sync-fn        [:=> [:cat StepRunMetadata] ::lib.schema.metadata/database]]
   [:step-name      :string]
   [:log-summary-fn [:maybe LogSummaryFunction]]
   [:essential?     :boolean]])

(defn create-sync-step
  "Creates and returns a step suitable for `run-step-with-metadata`. See `StepDefinition` for more info."
  ([step-name sync-fn]
   (create-sync-step step-name sync-fn nil false))
  ([step-name sync-fn log-summary-fn]
   (create-sync-step step-name sync-fn log-summary-fn false))
  ([step-name sync-fn log-summary-fn essential?]
   {:sync-fn        sync-fn
    :step-name      step-name
    :log-summary-fn (when log-summary-fn
                      (comp str log-summary-fn))
    :essential? (boolean essential?)}))

(defn- counting-execute
  "Wrap `execute`, a [[qp.pipeline/*execute*]], so that each warehouse query it runs adds itself to `counters`: one
  query, the rows the warehouse returned, and the time from the start of the query to the end of the reduction of its
  rows. Each query also adds itself to the Prometheus metrics of the step named `step-name`."
  [step-name counters execute]
  (fn [driver query respond]
    (let [timer (u/start-timer)
          rows  (volatile! 0)]
      (try
        (execute driver query
                 (fn [metadata reducible-rows]
                   (respond metadata (eduction (map (fn [row] (vswap! rows inc) row)) reducible-rows))))
        (finally
          (let [ms     (u/since-ms timer)
                labels {:driver (name driver) :step step-name}]
            (swap! counters #(merge-with + % {:query-calls   1
                                              :query-rows    @rows
                                              :query-call-ms ms}))
            (analytics/inc! :metabase-sync/step-query-rows labels @rows)
            (analytics/observe! :metabase-sync/step-query-duration-ms labels ms)))))))

(defn- do-with-call-stats
  "Call `thunk`, the body of a sync step, and add to the stats it returns the counters of the warehouse queries it ran
  through the query processor, as whole numbers. A step that ran none gets no keys:

  - `:query-calls`, `:query-rows`, `:query-call-ms`: the queries, the rows they returned, and their time. These are
    the reads of sample rows and of distinct values. A time is the time of the call as Metabase sees it: to get a
    connection, the round trips, and the work of the warehouse.

  The catalog reads of a step are tracing spans of their own (`sync.catalog.*`). The counters also become attributes
  of the tracing span of the step, `:sync/query-calls` and so on, and Prometheus metrics by driver and `step-name`
  (`metabase-sync/step-query-duration-ms`, whose count is the number of queries, and
  `metabase-sync/step-query-rows`)."
  [step-name thunk]
  (let [counters (atom {})
        result   (binding [qp.pipeline/*execute* (counting-execute step-name counters qp.pipeline/*execute*)]
                   (thunk))
        stats    (update-vals @counters #(long (Math/round (double %))))]
    (tracing/add-span-attrs! :sync (update-keys stats #(keyword "sync" (name %))))
    (cond-> result
      (and (seq stats)
           (or (nil? result) (map? result)))
      (merge stats))))

(mu/defn- run-step-with-metadata :- StepNameWithMetadata
  "Runs `step` on `database` returning metadata from the run"
  [database :- ::lib.schema.metadata/database
   {:keys [step-name sync-fn log-summary-fn] :as _step} :- StepDefinition]
  (let [start-time (t/zoned-date-time)
        results    (tracing/with-span :sync (str "sync.step." step-name) {:db/id (u/the-id database) :sync/step step-name}
                     (do-with-start-and-finish-debug-logging
                      (format "step ''%s'' for %s"
                              step-name
                              (name-for-logging database))
                      (fn [& args]
                        (with-returning-throwable (format "Error running step ''%s'' for %s" step-name (name-for-logging database))
                          (task-history/with-task-history
                            {:task            step-name
                             :db_id           (u/the-id database)
                             :on-success-info (fn [update-map result]
                                                (if (instance? Throwable result)
                                                  (throw result)
                                                  (assoc update-map :task_details (dissoc result :start-time :end-time :log-summary-fn))))}
                            (do-with-call-stats step-name #(apply sync-fn database args)))))))
        end-time   (t/zoned-date-time)]
    [step-name (assoc results
                      :start-time start-time
                      :end-time end-time
                      :log-summary-fn log-summary-fn)]))

(mu/defn- make-log-sync-summary-str
  "The logging logic from `log-sync-summary`. Separated for testing purposes as the `log/debug` macro won't invoke
  this function unless the logging level is at debug (or higher)."
  [operation :- :string
   database :- ::lib.schema.metadata/database
   {:keys [start-time end-time steps]} :- SyncOperationMetadata]
  (str
   (apply format
          (str "\n#################################################################\n"
               "# %s\n"
               "# %s\n"
               "# %s\n"
               "# %s\n")
          [(format "Completed %s on %s" operation (:name database))
           (format "Start: %s" (u.date/format start-time))
           (format "End: %s" (u.date/format end-time))
           (format "Duration: %s" (calculate-duration-str start-time end-time))])
   (apply str (for [[step-name {:keys [start-time end-time log-summary-fn] :as step-info}] steps]
                (apply format (str "# ---------------------------------------------------------------\n"
                                   "# %s\n"
                                   "# %s\n"
                                   "# %s\n"
                                   "# %s\n"
                                   (when log-summary-fn
                                     (format "# %s\n" (log-summary-fn step-info))))
                       [(format "Completed step ''%s''" step-name)
                        (format "Start: %s" (u.date/format start-time))
                        (format "End: %s" (u.date/format end-time))
                        (format "Duration: %s" (calculate-duration-str start-time end-time))])))
   "#################################################################\n"))

(mu/defn- log-sync-summary
  "Log a sync/analyze summary message with info from each step"
  [operation :- :string
   database :- ::lib.schema.metadata/database
   sync-metadata :- SyncOperationMetadata]
  ;; Note this needs to either stay nested in the `debug` macro call or be guarded by an log/enabled?
  ;; call. Constructing the log below requires some work, no need to incur that cost debug logging isn't enabled
  (log/debug (make-log-sync-summary-str operation database sync-metadata)))

(defn abandon-sync?
  "Given the results of a sync step, returns truthy if a non-recoverable exception occurred"
  [step-results]
  (when-let [caught-exception (:throwable step-results)]
    (transient-exception? caught-exception)))

(defn step-failed?
  "Given the results of a sync step, returns truthy if the step recorded an exception (transient or not). A failure of
  an essential step (e.g. field sync) leaves the database unusable, so initial sync should be reported as failed rather
  than complete."
  [step-results]
  (some? (:throwable step-results)))

(mu/defn run-sync-operation
  "Run `sync-steps` and log a summary message"
  [operation :- :string
   database :- ::lib.schema.metadata/database
   sync-steps :- [:maybe [:sequential StepDefinition]]]
  (task-history/with-task-history {:task  operation
                                   :db_id (u/the-id database)}
    (let [start-time    (t/zoned-date-time)
          step-metadata (loop [[step-defn & rest-defns] sync-steps
                               result                   []]
                          (let [[step-name r] (run-step-with-metadata database step-defn)
                                new-result    (conj result [step-name r])]
                            (cond (abandon-sync? r) new-result
                                  (not (seq rest-defns)) new-result
                                  :else (recur rest-defns new-result))))
          end-time      (t/zoned-date-time)
          sync-metadata {:start-time start-time
                         :end-time   end-time
                         :steps      step-metadata}]
      (log-sync-summary operation database sync-metadata)
      sync-metadata)))

(defn sum-numbers
  "Similar to a 2-arg call to `map`, but will add all numbers that result from the invocations of `f`. Used mainly for
  logging purposes, such as to count and log the number of Fields updated by a sync operation. See also
  `sum-for`, a `for`-style macro version."
  [f coll]
  (reduce + (for [item coll
                  :let [result (f item)]
                  :when (number? result)]
              result)))

(defn sum-for*
  "Impl for `sum-for` macro; see its docstring;"
  [results]
  (reduce + (filter number? results)))

(defmacro sum-for
  "Basically the same as `for`, but sums the results of each iteration of `body` that returned a number. See also
  `sum-numbers`.

  As an added bonus, unlike normal `for`, this wraps `body` in an implicit `do`, so you can have more than one form
  inside the loop. Nice"
  {:style/indent 1}
  [[item-binding coll & more-for-bindings] & body]
  `(sum-for* (for [~item-binding ~coll
                   ~@more-for-bindings]
               (do ~@body))))

(defn can-be-list?
  "Can this type be a list?"
  [base-type semantic-type]
  (not
   (or (isa? base-type :type/Temporal)
       (isa? base-type :type/Collection)
       (isa? base-type :type/Float)
       ;; Don't let IDs become list Fields (they already can't become categories, because they already have a semantic
       ;; type). It just doesn't make sense to cache a sequence of numbers since they aren't inherently meaningful
       (isa? semantic-type :type/PK)
       (isa? semantic-type :type/FK))))

(defn can-be-category?
  "Can this type be a category?"
  [base-type semantic-type]
  (and (or (isa? base-type :type/Text)
           (isa? base-type :type/TextLike))
       (can-be-list? base-type semantic-type)))

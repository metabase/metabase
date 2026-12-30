(ns metabase.search.lease
  "An app-db-backed lease for full search reindexes.

  Lease state is cross-process signal: each lifecycle operation commits before it returns, on the isolated
  one-connection coordination pool whenever the calling thread owns an ambient app-db transaction, so other
  nodes see it at once.
  Leases refuse to be acquired inside a caller's transaction (see [[do-with-lease]]); leased mutations
  therefore always fence ownership on their own connection, in the same transaction as the mutation (see
  [[do-with-mutation-connection]])."
  (:require
   [java-time.api :as t]
   [metabase.analytics-interface.core :as analytics]
   [metabase.app-db.core :as mdb]
   [metabase.app-db.sql-errors :as sql-errors]
   [metabase.app-db.transient-error :as transient-error]
   [metabase.global-system.mutable-component :as mc]
   [metabase.global-system.system :as system]
   [metabase.search.db :as search.db]
   [metabase.search.deadline :as search.deadline]
   [metabase.search.spec :as search.spec]
   [metabase.util :as u]
   [metabase.util.i18n :as i18n]
   [metabase.util.log :as log]
   [toucan2.connection :as t2.conn]
   [toucan2.core :as t2]
   [toucan2.jdbc.options :as jdbc.options])
  (:import
   (com.mchange.v2.c3p0 DataSources PoolBackedDataSource)
   (java.sql Connection)
   (java.util.concurrent ExecutionException TimeUnit)
   (java.util.concurrent.locks ReentrantReadWriteLock)))

(set! *warn-on-reflection* true)

(def ^:private default-timings
  "Lease timings; tests pass shorter ones through [[try-acquire!]] and [[do-with-lease]]."
  {;; How long a lease remains valid without a successful renewal.
   :lease-duration            (t/minutes 10)
   ;; How often an acquired lease is renewed while its reindex is running.
   :heartbeat-interval-ms     60000
   ;; How often a waiting caller retries a busy lease.
   :acquire-retry-interval-ms 1000
   ;; How long a waiting caller keeps retrying a busy lease before giving up.
   :acquire-timeout-ms        5000})

;; The leased reindex's dynamic extent, as `*transaction-state*` is a transaction's: the fences in index and
;; semantic-search code consult it without the lease being passed down every call path between them.
#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *lease-context*
  "The claim and local lost state for the reindex running on this thread.
  Nil outside a leased reindex."
  nil)

(defn leased?
  "Whether the current thread is executing inside [[do-with-lease]]."
  []
  (some? *lease-context*))

(def ^:private coordination-pool
  (system/mutable-component-handle ::coordination-pool (constantly nil)))

(defn- close-coordination-pool! [{:keys [^PoolBackedDataSource pool]}]
  (locking mdb/c3p0-pool-monitor
    (DataSources/destroy pool)))

(defn- configured-site-locale []
  (binding [i18n/*site-locale-override* nil]
    (i18n/site-locale-string)))

(defn coordinates
  "The serialization coordinate for `engine` at the current search specification and effective site locale."
  [engine]
  ;; Read the setting once, so a change between two reads cannot pair one locale's index with another's setting.
  (let [configured (configured-site-locale)]
    {:engine      (name engine)
     :version     (if (= engine :search.engine/semantic) "initialization-1" (search.spec/effective-index-version))
     :lang_code   (if (= engine :search.engine/semantic) "" (or i18n/*site-locale-override* configured))
     ;; Keep the configured locale separately so an intentional outer locale override is not mistaken for a setting
     ;; change while the rebuild is running.
     :site-locale configured}))

(defn- where-coordinate [coordinate]
  (select-keys coordinate [:engine :version :lang_code]))

(defn- coordination-data-source
  "Return the isolated one-slot pool for the current application database. The caller holds the slot lock."
  []
  (let [app-db-id   (mdb/unique-identifier)
        ;; Read here, since the start function sees no component bindings and so would read the root app DB.
        db-type     (mdb/db-type)
        data-source (mdb/data-source)
        start!      #(system/ensure-started!
                      coordination-pool
                      (fn [] {:app-db-id app-db-id, :pool (mdb/single-connection-pool-data-source db-type data-source)})
                      close-coordination-pool!)
        cached      (start!)]
    (if (= (:app-db-id cached) app-db-id)
      (:pool cached)
      (do
        (try
          (system/stop! coordination-pool)
          (catch Throwable e
            (log/warnf "Failed to close the previous search lease connection pool: %s" (ex-message e))))
        (:pool (start!))))))

(defn- do-with-lease-statement-timeout [thunk]
  (let [timeout (:timeout jdbc.options/*options*)]
    (binding [jdbc.options/*options* (assoc jdbc.options/*options*
                                            :timeout (cond-> 60 (pos-int? timeout) (min timeout)))]
      (thunk))))

(defn- with-autocommit-connection
  [source f]
  (t2/with-connection [^Connection conn source]
    (when-not (.getAutoCommit conn)
      (throw (ex-info "Search lease lifecycle connection unexpectedly has auto-commit disabled"
                      {:type ::non-autocommit-lifecycle-connection})))
    (do-with-lease-statement-timeout #(f conn))))

(defn- do-with-lifecycle-connection
  "Run a short lease lifecycle operation on a connection that starts in autocommit.
  The operation may open its own short transaction.

  An ambient app-db transaction already owns a main-pool connection, so use the isolated pool in that case.
  All SQL inside `f` resolves to the explicitly checked-out connection."
  ([f]
   (do-with-lifecycle-connection f nil))
  ([f lock-deadline]
   (do-with-lifecycle-connection f lock-deadline ::release-timeout))
  ([f lock-deadline timeout-type]
   (let [read-lock (.readLock ^ReentrantReadWriteLock (:lock (mdb/app-db)))]
     (if lock-deadline
       (when-not (.tryLock read-lock (long (u/deadline-remaining-ms lock-deadline)) TimeUnit/MILLISECONDS)
         (throw (ex-info "Search lease operation timed out waiting for restore" {:type timeout-type})))
       (.lockInterruptibly read-lock))
     (try
       ;; Keep the restore gate through the operation. Keep the auxiliary pool alive through checkout and use.
       (if (mdb/in-transaction?)
         (mc/with-slot-lock coordination-pool
           (with-autocommit-connection (coordination-data-source) f))
         (with-autocommit-connection nil f))
       (finally
         (.unlock read-lock))))))

(defn- lease-duration-millis [claim]
  (.toMillis ^java.time.Duration (:lease-duration claim)))

(defn- try-insert-claim!
  [conn claim]
  (try
    (search.db/insert-lease! conn (select-keys claim [:engine :version :lang_code :owner
                                                      :acquired_at :last_renewed_at :expires_at]))
    (catch Exception e
      (if (sql-errors/duplicate-key? e)
        false
        (throw e)))))

(defn- tighter-timeout-ms [configured limit]
  (when (or (zero? configured) (< limit configured))
    limit))

(defn- idle-limit-ms [claim]
  (min 60000 (max 1 (lease-duration-millis claim))))

(defn- limit-idle-time!
  "On PostgreSQL, let the transaction on `conn` sit idle no longer than `claim`'s `:lease-duration`, capped at a minute.
  A shorter server limit is kept."
  [conn claim]
  ;; A node that froze before committing would otherwise hold the lease row until its connection dies.
  (when (= :postgres (mdb/db-type))
    (let [{:keys [idle-ms]} (search.db/postgres-fence-timeouts-ms conn)]
      (search.db/set-local-postgres-fence-timeouts!
       conn {:idle-ms (tighter-timeout-ms idle-ms (idle-limit-ms claim))}))))

(defn- with-lease-transaction-limits
  "Call `thunk` with `conn`'s lock waits limited to `lock-ms`, and its idle time limited by [[limit-idle-time!]]."
  [conn lock-ms claim thunk]
  (mdb/do-with-lock-timeout conn lock-ms (fn []
                                           (limit-idle-time! conn claim)
                                           (thunk))))

(defn- with-remaining-lock-wait
  "Call `thunk` with `conn`'s lock waits limited to the time left before `deadline`.
  Returns nil without calling it once that time is up."
  [conn deadline thunk]
  (let [remaining (u/deadline-remaining-ms deadline)]
    (when (pos? remaining)
      (mdb/do-with-lock-timeout conn remaining thunk))))

(defn- write-claim! [conn coordinate owner lease-duration deadline written?]
  (let [attempt-start-ns (System/nanoTime)
        where            (where-coordinate coordinate)
        {:keys [now expires_at]} (search.db/lease-times conn (.toMillis ^java.time.Duration lease-duration))
        status           (search.db/lease-status conn where now)
        claim            (assoc where
                                :owner owner
                                :site-locale (or (:site-locale coordinate) (configured-site-locale))
                                :lease-duration lease-duration
                                :acquired_at now
                                :last_renewed_at now
                                :expires_at expires_at
                                :last-renewal-start-ns attempt-start-ns)
        row              (select-keys claim [:owner :acquired_at :last_renewed_at :expires_at])]
    (search.deadline/check!)
    ;; The reads above spend part of the budget, so bound the write's lock wait by what is left now.
    ;; Record the write inside the bound: restoring the limit can throw after the write.
    (when (with-remaining-lock-wait
            conn deadline
            #(when (case status
                     "expired" (pos? (search.db/take-over-expired-lease! conn where now row))
                     nil       (try-insert-claim! conn claim)
                     false)
               (vreset! written? true)))
      (cond-> claim (= status "expired") (assoc :taken-over? true)))))

(defn- confirm-owner! [conn {:keys [engine version lang_code owner] :as claim} deadline]
  ;; A lock wait can use up the acquisition budget or the new lease's lifetime before the write returns.
  (if (and (pos? (u/deadline-remaining-ms deadline))
           (search.db/live-lease? conn (where-coordinate claim) owner)
           (pos? (u/deadline-remaining-ms deadline)))
    claim
    (do
      (search.db/delete-lease! conn engine version lang_code owner)
      nil)))

(defn- acquire-claim! [coordinate owner lease-duration deadline written?]
  (do-with-lifecycle-connection
   (fn [conn]
     ;; Confirm after the write commits. On PostgreSQL each bounded call is its own transaction.
     (when-let [claim (with-remaining-lock-wait
                        conn deadline
                        (fn []
                          (limit-idle-time! conn {:lease-duration lease-duration})
                          (write-claim! conn coordinate owner lease-duration deadline written?)))]
       ;; Past the deadline, confirm-owner! only removes the claim, so it still runs, with the shortest wait.
       (with-lease-transaction-limits conn (max 1 (u/deadline-remaining-ms deadline)) claim
         #(confirm-owner! conn claim deadline))))
   deadline
   ::acquisition-timeout))

(defn- limit-postgres-lease-transaction!
  [conn claim]
  (let [{:keys [idle-ms lock-ms]} (search.db/postgres-fence-timeouts-ms conn)
        duration-ms              (lease-duration-millis claim)
        ;; Leave time to renew again after a lock timeout rolls back the transaction.
        lock-limit-ms            (min 60000 (max 1 (quot duration-ms 4)))]
    (search.db/set-local-postgres-fence-timeouts!
     conn {:idle-ms (tighter-timeout-ms idle-ms (idle-limit-ms claim))
           :lock-ms (tighter-timeout-ms lock-ms lock-limit-ms)})))

(defn- renew-under-lock! [conn {:keys [owner] :as claim}]
  (let [coordinate (where-coordinate claim)]
    ;; Read expiry using a fresh timestamp after any wait for the owner row.
    (and (some? (search.db/lock-lease-owner! conn coordinate owner))
         (do
           (search.deadline/check!)
           (pos? (search.db/renew-lease! conn coordinate owner (lease-duration-millis claim)))))))

(defn renew!
  "Renew `claim` by its `:lease-duration` in a short transaction. Join the transaction on `conn` when it already has one.
  Returns false if it expired or changed owner."
  ([claim]
   (search.deadline/check!)
   (do-with-lifecycle-connection (fn [conn] (renew! conn claim))))
  ([^Connection conn claim]
   (search.deadline/check!)
   (do-with-lease-statement-timeout
    #(if (.getAutoCommit conn)
       (mdb/do-with-independent-connection-transaction
        conn
        (fn [conn]
          (when (= :postgres (mdb/db-type))
            (limit-postgres-lease-transaction! conn claim))
          (renew-under-lock! conn claim)))
       (renew-under-lock! conn claim)))))

(defn release!
  "Release `claim` only if it still belongs to this owner, preserving interruption.
  Restore and DB lock waits share a five-second budget across interrupted retries.
  Database errors propagate."
  [{:keys [owner] :as claim}]
  (let [deadline     (u/deadline-in 5000)
        interrupted? (volatile! (Thread/interrupted))]
    (try
      (loop []
        (when (u/deadline-passed? deadline)
          (throw (ex-info "Search lease release exhausted its interruption retry budget" {:type ::release-timeout})))
        (let [result (try
                       (do-with-lifecycle-connection
                        (fn [conn]
                          (let [{:keys [engine version lang_code]} (where-coordinate claim)
                                remaining (u/deadline-remaining-ms deadline)]
                            (when-not (pos? remaining)
                              (throw (ex-info "Search lease release timed out" {:type ::release-timeout})))
                            (with-lease-transaction-limits
                              conn remaining claim
                              #(pos? (search.db/delete-lease! conn engine version lang_code owner)))))
                        deadline)
                       (catch InterruptedException _
                         (vreset! interrupted? true)
                         ::interrupted))]
          (if (= ::interrupted result)
            (recur)
            result)))
      (finally
        (when @interrupted?
          (.interrupt (Thread/currentThread)))))))

(defn try-acquire!
  "Try once to acquire `coordinate`. Return its owner claim, or nil on contention.
  The acquisition budget limits DB lock waits and waits for the restore lock.
  Connection checkout and network waits follow the app DB's configuration."
  ([coordinate]
   (try-acquire! coordinate {}))
  ([coordinate {:keys [lease-duration deadline]
                :or   {lease-duration (:lease-duration default-timings)}}]
   (search.deadline/check!)
   (let [deadline (or deadline (u/deadline-in (:acquire-timeout-ms default-timings)))
         owner    (str (random-uuid))
         written? (volatile! false)]
     (try
       (when (pos? (u/deadline-remaining-ms deadline))
         (acquire-claim! coordinate owner lease-duration deadline written?))
       (catch Throwable e
         (when-not (and (not @written?)
                        (or (= ::acquisition-timeout (:type (ex-data e)))
                            (transient-error/transient-error? (mdb/db-type) e)))
           ;; The write can commit the new owner before verification or JDBC cleanup throws.
           (search.deadline/clear-timeout-interrupt!)
           (try
             (release! (assoc coordinate :owner owner :lease-duration lease-duration))
             (catch Throwable cleanup-error
               (.addSuppressed e cleanup-error)))
           (throw e)))))))

(defn- record-event! [claim event]
  (try
    (analytics/inc! :metabase-search/reindex-lease-events {:engine (:engine claim), :event event})
    (catch Throwable e
      (log/warnf "Failed to record search lease event %s: %s" event (ex-message e)))))

(defn- observe-held-duration! [claim timer]
  (try
    (analytics/observe! :metabase-search/reindex-lease-held-duration-ms
                        {:engine (:engine claim)}
                        (u/since-ms timer))
    (catch Throwable e
      (log/warnf "Failed to record search lease duration: %s" (ex-message e)))))

(defn- mark-lost!
  [{:keys [claim lost?]}]
  (when (compare-and-set! lost? false true)
    (record-event! claim :lost)))

(defn- lost-ex [claim]
  (ex-info "Search reindex lease was lost; refusing to continue"
           {:type  ::lease-lost
            :lease (select-keys claim [:engine :version :lang_code :owner])}))

(defn expected-abort?
  "Whether `error` represents an expected lease safety abort rather than an index implementation failure."
  [error]
  (contains? #{::lease-lost ::coordinate-obsolete ::search.deadline/exceeded} (:type (ex-data error))))

(defn throw-if-lost!
  "Abort the current leased operation if its owner has been established as stale."
  []
  (search.deadline/check!)
  (when (some-> *lease-context* :lost? deref)
    (throw (lost-ex (:claim *lease-context*)))))

(defn assert-coordinate-current!
  "Abort if the configured site locale changed after the current lease was acquired.
  A claim with a blank `:lang_code`, as the semantic engine's has, is not compared: its coordinate names no locale."
  []
  (when-let [claim (:claim *lease-context*)]
    (when (seq (:lang_code claim))
      (let [current-locale (configured-site-locale)]
        (when (not= (:site-locale claim) current-locale)
          (record-event! claim :coordinate-obsolete)
          (throw (ex-info "Search reindex coordinate became obsolete after the site locale changed"
                          {:type ::coordinate-obsolete
                           :lease-site-locale (:site-locale claim)
                           :site-locale current-locale})))))))

(defn- assert-current-in-transaction!
  "Fence the caller's current mutation transaction by renewing and locking its lease row."
  [conn]
  (when-let [{:keys [claim last-renewal-start-ns] :as context} *lease-context*]
    (throw-if-lost!)
    (assert-coordinate-current!)
    ;; Only a renewal that ran and matched no row proves the lease is gone. A renewal that could not run (pool
    ;; timeout, dropped connection) fails this mutation but leaves the heartbeat to decide, as it does for its own
    ;; renewal errors.
    (let [attempt-start-ns (System/nanoTime)]
      (if (renew! conn claim)
        ;; A successful fence is a renewal too; let the heartbeat's fail-safe see it so a heartbeat that cannot reach
        ;; the database does not abort a lease the fences keep proving live.
        (some-> last-renewal-start-ns (swap! max attempt-start-ns))
        (do
          (mark-lost! context)
          (throw (lost-ex claim)))))))

(defn do-in-fenced-transaction!
  "Run `thunk` in a short transaction on the explicit mutation `conn`, fencing lease ownership first.

  The transaction is isolated from Toucan's ambient thread-local transaction state: a streaming source query
  or caller can appear transaction-bound even though `conn` is the independent batch-write connection."
  [^Connection conn thunk]
  (when-not (.getAutoCommit conn)
    (throw (ex-info "Search lease mutation connection unexpectedly has auto-commit disabled"
                    {:type ::non-autocommit-mutation-connection})))
  (mdb/do-with-independent-connection-transaction
   conn
   (fn [conn]
     ;; The server can release the lease row if the client goes idle or a statement waits for a lock.
     (when (and (leased?) (= :postgres (mdb/db-type)))
       (throw-if-lost!)
       (limit-postgres-lease-transaction! conn (:claim *lease-context*)))
     (assert-current-in-transaction! conn)
     (let [result (thunk conn)]
       (search.deadline/check!)
       result))))

(defn do-with-ddl-connection
  "Run an index-structure `thunk` -- DDL, or the metadata lifecycle rows that track it -- on its own fenced
  connection, never on a caller's ambient transaction.

  DDL commits implicitly on H2 and MySQL, which would durably commit a rollback-only test transaction the
  caller owns; and because tables created this way are always durable, the metadata rows tracking them must
  be equally durable or the index's structure ends up straddling two lifetimes (a table without its
  metadata after a test rollback).
  `thunk` must not drop or alter a table that the ambient transaction has read or written: it would wait for a lock
  that this same thread holds.
  Index content is the opposite: it follows [[do-with-mutation-connection]] so test writes roll back with
  their fixtures."
  [thunk]
  (t2/with-connection [conn (mdb/app-db)]
    (do-in-fenced-transaction! conn thunk)))

(defn do-with-mutation-connection
  "Run `thunk` with the connection a protected index mutation must use.

  A leased mutation always runs in its own short transaction on a fresh connection, fenced by renewing the
  lease row inside that same transaction.
  Leases cannot be acquired inside a caller's transaction (see [[do-with-lease]]), so a leased mutation
  never has an ambient transaction to worry about.

  An unleased mutation inside a caller's transaction joins it (as a nested transaction): forced-synchronous
  test runs need their index writes visible within, and rolled back with, the test's transaction.
  There is no fence to skip -- unleased runs never had one."
  [thunk]
  (if (and (nil? *lease-context*) (mdb/in-transaction?))
    (t2/with-connection [conn]
      (t2/with-transaction [conn conn]
        (thunk conn)))
    (t2/with-connection [conn (mdb/app-db)]
      (do-in-fenced-transaction! conn thunk))))

(defn assert-current!
  "Prove current ownership with a short lifecycle operation.
  Used only where no protected DB mutation follows."
  []
  (when *lease-context*
    (do-with-lifecycle-connection assert-current-in-transaction!)))

(defn- handle-heartbeat-error!
  "Record a failed renewal, and return whether the heartbeat should keep going."
  [{:keys [claim last-renewal-start-ns] :as context} error]
  (when-not (= ::search.deadline/exceeded (:type (ex-data error)))
    (record-event! claim :heartbeat-error))
  (cond
    (search.deadline/timed-out?)
    false

    (>= (- (System/nanoTime) @last-renewal-start-ns) (.toNanos ^java.time.Duration (:lease-duration claim)))
    (do
      ;; Database time remains authoritative. This monotonic deadline only stops local work once we can
      ;; no longer prove that the last successful database renewal could still be live.
      (mark-lost! context)
      (log/errorf "Search reindex lease could not be renewed for a full lease duration: %s" (ex-message error))
      false)

    :else
    (do
      (log/warnf "Failed to heartbeat search reindex lease for %s: %s"
                 (select-keys claim [:engine :version :lang_code])
                 (ex-message error))
      true)))

(defn- heartbeat-loop!
  [{:keys [claim last-renewal-start-ns] :as context} stopped heartbeat-interval-ms]
  (loop []
    (when-not (deref stopped heartbeat-interval-ms false)
      (let [attempt-start-ns (System/nanoTime)
            continue?
            (try
              (cond
                (renew! claim)
                (do
                  ;; Record the start, not the response time, so the local fail-safe never extends ownership beyond
                  ;; the database expiry established by this request.
                  (swap! last-renewal-start-ns max attempt-start-ns)
                  true)

                ;; The run has ended, so losing the lease no longer matters.
                (realized? stopped)
                false

                :else
                (do
                  (mark-lost! context)
                  (log/errorf "Search reindex lease expired or was lost for %s"
                              (select-keys claim [:engine :version :lang_code]))
                  false))
              (catch Throwable e
                ;; The run has ended, so a failed renewal no longer matters.
                (and (not (realized? stopped))
                     (handle-heartbeat-error! context e))))]
        (when continue?
          (recur))))))

(defn- wait-for-claim
  [coordinate {:keys [wait? acquire-timeout-ms acquire-retry-interval-ms lease-duration]}]
  (let [deadline (u/deadline-in acquire-timeout-ms)]
    (loop [reported-busy? false]
      (if-let [claim (try-acquire! coordinate {:lease-duration lease-duration, :deadline deadline})]
        claim
        (do
          (when-not reported-busy?
            (record-event! (where-coordinate coordinate) :busy))
          (let [remaining (u/deadline-remaining-ms deadline)]
            (when (and wait? (pos? remaining))
              (try
                (Thread/sleep (long (min remaining acquire-retry-interval-ms)))
                (catch InterruptedException e
                  (.interrupt (Thread/currentThread))
                  (throw e)))
              (recur true))))))))

(defn- collect-expired! [coordinate]
  (try
    (do-with-lifecycle-connection
     #(with-lease-transaction-limits % 1000 (select-keys default-timings [:lease-duration])
        (fn [] (search.db/collect-expired-leases! % (where-coordinate coordinate)))))
    (catch InterruptedException e
      (.interrupt (Thread/currentThread))
      (throw e))
    (catch Exception e
      (record-event! coordinate :cleanup-error)
      (log/warnf "Failed to collect expired search leases: %s" (ex-message e)))))

(defn- await-heartbeat! [heartbeat]
  ;; A cancelled future can be "done" while its SQL still runs. Stop through the loop's promise and join
  ;; the uncancelled future, retaining local admission even when the run timer interrupts this wait.
  (loop [interrupted? false]
    (if (try
          @heartbeat
          true
          (catch InterruptedException _ false)
          (catch ExecutionException e
            (log/warnf "Search lease heartbeat exited with an error: %s" (ex-message e))
            true))
      (when interrupted?
        (.interrupt (Thread/currentThread)))
      (recur true))))

(defn- do-with-lease-impl
  [coordinate thunk opts]
  (let [{:keys [heartbeat-interval-ms] :as opts} (merge {:wait? true} default-timings opts)]
    (if-let [claim (wait-for-claim coordinate opts)]
      (let [stopped               (promise)
            heartbeat             (volatile! nil)
            last-renewal-start-ns (atom (:last-renewal-start-ns claim))
            context               {:claim                 claim
                                   :lost?                 (atom false)
                                   :last-renewal-start-ns last-renewal-start-ns}
            timer                 (u/start-timer)]
        (try
          (search.deadline/check!)
          (record-event! claim (if (:taken-over? claim) :taken-over :acquired))
          ;; Never convey a caller-owned connection to the heartbeat thread. Acquisition is refused inside a
          ;; transaction, so the heartbeat never inherits transaction state either.
          (vreset! heartbeat (binding [t2.conn/*current-connectable* nil]
                               (future (heartbeat-loop! context stopped heartbeat-interval-ms))))
          (collect-expired! coordinate)
          (search.deadline/check!)
          {:acquired? true
           :result    (binding [*lease-context* context
                                i18n/*site-locale-override* (when (seq (:lang_code claim)) (:lang_code claim))]
                        (thunk))}
          (finally
            (deliver stopped true)
            (search.deadline/clear-timeout-interrupt!)
            (when-let [heartbeat @heartbeat]
              (await-heartbeat! heartbeat))
            (search.deadline/clear-timeout-interrupt!)
            (try
              (release! claim)
              (catch Throwable e
                (record-event! claim :release-error)
                (log/warnf "Failed to release search reindex lease for %s; it expires within %s of its last renewal: %s"
                           (select-keys claim [:engine :version :lang_code])
                           (:lease-duration claim)
                           (ex-message e))))
            (observe-held-duration! claim timer))))
      {:acquired? false})))

(defn do-with-lease
  "Acquire the lease for `coordinate` and run `thunk` synchronously with a heartbeat and deadline.
  Return `{:acquired? true, :result value}` on success.
  Stop the heartbeat before attempting to release the lease.
  A busy lease retries every second for up to five seconds by default.
  Use `:wait? false` for one attempt, or override the timings in [[default-timings]].
  That time covers restore and database lock waits. MySQL and MariaDB lock waits have one-second granularity.
  Connection checkout and network limits come from the app DB configuration.
  Return `{:acquired? false}` when acquisition fails due to contention.
  A rebuild already running in this process for the same application database, engine and locale rejects overlap
  immediately.
  Throw an exception of `:type` `:metabase.search.deadline/exceeded` when the run passes the deadline that
  [[metabase.search.settings/search-reindex-timeout-minutes]] sets, unless its result was already committed.
  Throw when attempting to acquire the database lease inside an application database transaction."
  ([coordinate thunk]
   (do-with-lease coordinate thunk {}))
  ([coordinate thunk options]
   (when (mdb/in-transaction?)
     (record-event! (where-coordinate coordinate) :refused-in-transaction)
     (throw (ex-info (str "Search reindex leases cannot be acquired inside an app-db transaction."
                          " Schedule the reindex with mdb/do-after-commit, or move it outside the transaction.")
                     {:type ::ambient-transaction, :coordinate (where-coordinate coordinate)})))
   ;; Include the locale, so that a rebuild for a new site locale is not refused while the old one's is running.
   (search.deadline/do-with-run (assoc (select-keys coordinate [:engine :lang_code]) :app-db-id (mdb/unique-identifier))
                                #(do-with-lease-impl coordinate thunk options))))

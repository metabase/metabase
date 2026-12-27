(ns metabase.settings.models.setting.cache
  "Settings cache. Cache is a 1:1 mapping of what's in the DB. Cached lookup time is ~60µs, compared to ~1800µs for DB
  lookup."
  (:require
   [clojure.core :as core]
   [metabase.app-db.core :as mdb]
   [metabase.app-db.setting :as mdb.setting]
   [metabase.config.core :as config]
   [metabase.settings.db :as settings.db]
   [metabase.util :as u]
   [metabase.util.encryption :as encryption]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [toucan2.pipeline :as t2.pipeline])
  (:import
   (java.util.concurrent TimeUnit)
   (java.util.concurrent.atomic AtomicLong)
   (java.util.concurrent.locks ReentrantLock)))

(set! *warn-on-reflection* true)

(defmulti call-on-change
  "Whenever something changes in the Settings cache it will invoke

    (call-on-change old-cache new-cache

  Actual implementation is provided in [[metabase.settings.models.setting]] rather than here (to prevent
  circular references)."
  {:arglists '([old new])}
  (constantly :default))

(defn- enqueue-change! [{:keys [handlers pending]} old new predecessor]
  (swap! pending inc)
  ;; The handler needs its own connection. The writer may still hold the transaction's connection.
  (mdb/call-outside-transaction
   #(send-off handlers (fn [_]
                         (try
                           (when predecessor
                             @predecessor)
                           (call-on-change old new)
                           (catch Throwable e
                             (log/error e "Error in a Setting's queued :on-change"))
                           (finally
                             (swap! pending dec)))
                         nil))))

(defn- swap-cache!
  "Publish and enqueue under the same lock. Atom watches alone can run in the opposite order from their swaps.
  With `enqueue?`, run the change handlers on another thread. Otherwise run them on the caller outside the lock, unless
  they would overtake pending changes."
  [{:keys [cache pending running] :as state} enqueue? f]
  (let [[old new done] (locking cache
                         (let [[old new] (swap-vals! cache f)
                               previous  @running]
                           (.incrementAndGet ^AtomicLong (:generation state))
                           (if (or enqueue? previous (pos? @pending))
                             (do (enqueue-change! state old new previous)
                                 [old new nil])
                             (let [done (promise)]
                               (vreset! running done)
                               [old new done]))))]
    (when done
      (try
        (call-on-change old new)
        (finally
          (locking cache
            (vreset! running nil)
            (deliver done true)))))
    new))

(defn- new-state
  "A fresh settings cache state for one application DB."
  []
  {:cache             (atom nil)
   :handlers          (agent nil)
   :pending           (atom 0)
   :running           (volatile! nil) ; completion of the synchronous handler, guarded by cache
   :last-update-check (AtomicLong. 0)
   :generation        (AtomicLong. 0) ; changes on every shared cache swap
   :last-success      (volatile! nil) ; accessed only under the restore lock
   :restore-lock      (ReentrantLock.)})

;; Each application DB has its own cache, with its own update-check clock and restore lock, so a test that binds
;; another app DB gets fresh state, and so does a bump from [[mdb/increment-app-db-unique-indentifier!]].
;; Keyed on the app DB's id, like every other per-app-DB cache, and never evicted.
(def ^:private ^{:arglists '([])} per-app-db
  (mdb/memoize-for-application-db new-state))

(defn current-state
  "The settings cache state for the application DB this thread sees.
  Pass it to the functions here that take one, so that a series of reads and writes uses one cache.
  The state carries no database identity: those functions read and write the app DB this thread sees, so the caller
  must keep the same app DB for the whole series."
  []
  (per-app-db))

(defn- cache*
  "The settings cache atom in `state`, by default the one for the application DB this thread sees."
  ([] (cache* (current-state)))
  ([state] (:cache state)))

(defn cache
  "Fetch the current contents of the Settings cache, a map of key (string) -> value (string)."
  ([] (cache (current-state)))
  ([state] @(cache* state)))

(defn update-cache!
  "Update the String value of a Setting in the Settings cache."
  [setting-name, ^String new-value]
  ;; A cache not loaded yet stays nil, so the next read restores all of it rather than trusting a partial map. A write
  ;; could reach one if the app DB got a new id partway through, as the testing API's snapshot restore gives it.
  (swap-cache! (current-state) false (fn [cache]
                                       (when cache
                                         (if (seq new-value)
                                           (assoc cache setting-name new-value)
                                           (dissoc cache setting-name))))))

;; WRITES INSIDE A TRANSACTION
;;
;; They stay out of the shared cache until the transaction commits. Until then the transaction reads the stored values
;; from a view of its own, kept in [[mdb/transaction-state]], which a nested rollback restores along with the callbacks
;; registered since. The view starts at the transaction's first write, so a transaction that writes no Setting reads
;; the shared cache.

(defn transaction-view
  "The stored values as the current transaction sees them, by setting name, or nil when it has written no Setting."
  []
  (some-> (mdb/transaction-state) deref ::view :values))

(defn- apply-writes [values writes]
  (reduce-kv (fn [m k v] (if (some? v) (assoc m k v) (dissoc m k))) values writes))

;; CACHE SYNCHRONIZATION
;;
;; Several Metabase instances can share one application DB, and each caches every Setting. Every write of a Setting
;; also stores a new value of the Setting `settings-last-updated`, the marker: the app DB's current timestamp as text.
;; The marker is cached with the other Settings, and an instance whose cached marker differs from the stored one
;; reloads its cache.
;;
;; Markers are compared for equality, never ordered. Their text depends on the session time zone of the connection
;; that wrote them, and on Postgres and H2 a transaction's `now()` is the time it began, so a later write can store a
;; marker that sorts lower. A cache takes its marker only from the read that loads its values, so that it never holds
;; the marker of a write whose value it lacks.
;;
;; The cache is shared by every thread, so it never takes a marker from inside a transaction: another thread's check
;; would read the committed marker, see that it differs, and reload the committed values, firing their `:on-change`
;; handlers. Once the transaction commits, the next check reloads.

(def ^String settings-last-updated-key
  "Internal key used to store the last updated timestamp for Settings."
  "settings-last-updated")

(defn- load-shared-values
  "Load the stored values for the shared cache. If `txn` has written a Setting, put them in its view instead, and
  return `:private`. Return `:not-checked` if `txn` ended or wrote a Setting while they loaded."
  [txn]
  (if-not txn
    (settings.db/setting-values-by-key)
    ;; Keep the original transaction even if the owner rolls back while the reader waits for the lock.
    (locking txn
      (if-not (identical? txn (mdb/transaction-state))
        :not-checked
        (let [before @txn
              loaded (settings.db/setting-values-by-key)]
          (cond
            (not (identical? txn (mdb/transaction-state))) :not-checked
            (not (identical? (::view before) (::view @txn))) :not-checked
            (::view before) (if (compare-and-set! txn before (assoc-in before [::view :values] loaded))
                              :private
                              :not-checked)
            :else loaded))))))

(defn restore-cache!
  "Load every Setting into the cache in `state`, on this thread's connection, and return the cached values. In a
  transaction that has written a Setting, refresh only the transaction's own view, and return `:private`. Return
  `:not-checked` if a concurrent change made the values obsolete, or the transaction has ended.
  Never attach a transaction's marker to the shared cache.
  Inside a transaction, change handlers run on another thread, so one that fails can't roll back the reader's work."
  ([] (restore-cache! (current-state)))
  ([state] (restore-cache! state (mdb/transaction-binding)))
  ([{:keys [^AtomicLong generation] :as state} txn]
   (log/debug "Refreshing Settings cache...")
   (let [before (.get generation)
         loaded (load-shared-values txn)
         stale? (volatile! false)]
     (if-not (map? loaded)
       loaded
       (let [result (swap-cache! state (some? txn)
                                 (fn [cache]
                                   (cond
                                     (not= before (.get generation))
                                     (do (vreset! stale? true)
                                         (dissoc cache settings-last-updated-key))

                                     (and txn
                                          (not= (core/get cache settings-last-updated-key)
                                                (core/get loaded settings-last-updated-key)))
                                     (dissoc loaded settings-last-updated-key)

                                     :else loaded)))]
         (if @stale? :not-checked result))))))

(defn- store-marker!
  "Store a new `settings-last-updated` marker, inserting its row if there is none."
  []
  (log/debug "Updating value of settings-last-updated in DB...")
  ;; Written raw, not through `:model/Setting`, so that `value` gets the plaintext timestamp a version predating
  ;; `value_with_aad` compares in SQL. `value_with_aad` is encrypted under the marker's AAD like any other setting's.
  (let [value          (settings.db/current-timestamp-string)
        value-with-aad (encryption/maybe-encrypt value {:aad (mdb.setting/setting-aad settings-last-updated-key)})]
    (settings.db/upsert-raw-setting! settings-last-updated-key value value-with-aad)))

(defn- publish!
  "Put the committed `writes`, a map of setting name to string or nil, in the cache in `state`, all at once.
  Runs after a commit, so it may not query the app DB."
  [state writes]
  ;; Commits can publish in another order than they committed, and over a reload that already has a later one. So drop
  ;; the marker, which makes the next check, due now, reload the committed values.
  (swap-cache! state true #(some-> % (apply-writes writes) (dissoc settings-last-updated-key)))
  (.set ^AtomicLong (:last-update-check state) 0))

(defn write-in-transaction!
  "Store one Setting's change inside the current transaction. Calls `write-rows!` with the stored values the transaction
  sees; it writes the rows, and returns the change as a map of setting name to string or nil.
  The shared cache takes all the transaction's changes together once it commits. With `cached?`, other instances reload
  theirs too."
  [write-rows! cached?]
  (let [txn (mdb/transaction-state)]
    ;; Futures can inherit the same connection. Keep row writes, view updates and callback registration in order.
    (locking txn
      ;; Install the view before writing. Writing a row reads Settings, and without a view a reload that such a read
      ;; sets off would put the rows written so far in the shared cache.
      (when-not (transaction-view)
        (swap! txn assoc-in [::view :values] (settings.db/setting-values-by-key)))
      (let [state                      (current-state)
            writes                     (write-rows! (transaction-view))
            {:keys [marker? publish?]} (::view @txn)]
        (swap! txn update ::view #(-> %
                                      (update :values apply-writes writes)
                                      (update :writes merge writes)))
        ;; A nested rollback restores the flags and callbacks together.
        (when (and cached? (not marker?))
          (swap! txn assoc-in [::view :marker?] true)
          (mdb/do-before-commit store-marker!))
        (when-not publish?
          (swap! txn assoc-in [::view :publish?] true)
          (mdb/do-after-commit #(publish! state (-> @txn ::view :writes))))))))

(defn update-settings-last-updated!
  "Store a new `settings-last-updated` marker, inserting its row if there is none. Then reload the cache for the
  application DB this thread sees. For a write outside a transaction: [[write-in-transaction!]] stores the marker of a
  transaction's writes."
  []
  (store-marker!)
  ;; The whole cache, not just the marker: the write above replaced the marker of any instance that committed since
  ;; this cache was loaded, so this cache would otherwise miss that instance's values until the marker next changes.
  (let [state (current-state)]
    ;; Overlapping writes can each make the other's reload obsolete, which leaves the cache without a marker and maybe
    ;; with the value that lost. So make a check due now.
    (when (= :not-checked (restore-cache! state))
      (.set ^AtomicLong (:last-update-check state) 0))))

(defn cached-marker
  "The `settings-last-updated` marker that the cache in `state` (by default, the state for the application DB this
  thread sees) was loaded with. Nil when the cache is not loaded or holds no marker."
  ([] (cached-marker (current-state)))
  ([state]
   (core/get (cache state) settings-last-updated-key)))

(mu/defn stored-marker :- [:maybe :string]
  "Read the `settings-last-updated` marker from the application DB, or return nil if it is absent."
  []
  (settings.db/setting-value settings-last-updated-key))

(defn- cache-out-of-date?
  "Whether the values this thread reads need a reload: they are not loaded, or the stored `settings-last-updated` marker
  differs from theirs. An absent marker differs from a present one.
  They are the current transaction's own view if it has written a Setting, and otherwise the cache in `state`, by
  default the state for the application DB this thread sees."
  ([] (cache-out-of-date? (current-state)))
  ([state]
   (log/debug "Checking whether settings cache is out of date (requires DB call)...")
   (let [current-cache (or (transaction-view) (cache state))]
     (boolean
      (or
       (not current-cache)
       (let [cached   (core/get current-cache settings-last-updated-key)
             stored   (stored-marker)
             changed? (not= stored cached)]
         (log/trace "cached Settings marker:" (pr-str cached))
         (log/trace "stored Settings marker:" (pr-str stored))
         (when changed?
           (log/info (u/format-color :red "Settings have changed since this cache was loaded and will be reloaded.")))
         changed?))))))

(def ^:const cache-update-check-interval-ms
  "How often we should check whether the Settings cache is out of date (which requires a DB call)?"
  (u/minutes->ms 1))

(def ^:private failed-check-retry-ms
  "How long to wait after a check that failed. The next read would fail the same way while the app DB is down, and a
  cache that is a little old is better than none."
  (u/seconds->ms 5))

(defn- time-for-another-update-check?
  "Has it been more than a minute since `last-update-check` was last set?"
  [^AtomicLong last-update-check]
  (> (quot (- (System/nanoTime) (.get last-update-check)) 1000000)
     cache-update-check-interval-ms))

(defn- restore-if-out-of-date!
  "Check the cache, and reload it if it is out of date. Return `:unchanged` or `:reloaded`, or `:not-checked` if
  concurrent changes made each of `attempts` reloads obsolete, or `txn` has ended."
  [state attempts txn]
  (loop [remaining attempts]
    (cond
      (not (identical? txn (mdb/transaction-state))) :not-checked
      (not (cache-out-of-date? state))               :unchanged
      (not= :not-checked (restore-cache! state txn)) :reloaded
      (> remaining 1)                                (recur (dec remaining))
      :else                                          :not-checked)))

(def ^:private forced-reload-attempts
  "How many reloads a forced check tries. Its caller may fail a request if none succeeds."
  3)

(mu/defn- check-and-release! :- [:enum :not-checked :unchanged :reloaded]
  [{:keys [^AtomicLong last-update-check last-success ^ReentrantLock restore-lock] :as state} :- :map
   requested-at :- [:maybe :int]
   txn :- [:maybe [:fn #(instance? clojure.lang.Atom %)]]]
  (try
    (let [in-transaction? (some? txn)]
      ;; A check started before this request may have missed the write that prompted it.
      (if (and requested-at
               (not in-transaction?)
               (when-let [started-at @last-success]
                 (pos? (unchecked-subtract (long started-at) (long requested-at)))))
        :unchanged
        (let [started-at (System/nanoTime)
              ;; A commit during the check resets the clock. Never stamp over that invalidation on return.
              previous   (.getAndSet last-update-check started-at)
              ;; An ordinary check that loses a race leaves the retry to the next read.
              attempts   (if requested-at forced-reload-attempts 1)
              status     (try
                           (if config/is-prod?
                             (restore-if-out-of-date! state attempts txn)
                             (binding [t2.pipeline/*call-count-thunk* nil]
                               (restore-if-out-of-date! state attempts txn)))
                           (catch Throwable e
                             ;; Counted from the failure, since a check can take longer than the wait to fail.
                             (.compareAndSet last-update-check started-at
                                             (- (System/nanoTime) (* 1000000 (- cache-update-check-interval-ms
                                                                                failed-check-retry-ms))))
                             (when-not (and (instance? Exception e)
                                            (not requested-at)
                                            ;; the failed statement may have aborted the transaction
                                            (not in-transaction?)
                                            (cache state)
                                            (not (.isInterrupted (Thread/currentThread))))
                               (throw e))
                             (log/errorf "Failed to check for changed Settings; using the cached values: %s"
                                         (ex-message e))
                             :not-checked))]
          (if (or (= status :not-checked)
                  ;; It checked the transaction's own view, so the shared cache's check is still due.
                  (transaction-view))
            (.compareAndSet last-update-check started-at previous)
            (when-not in-transaction?
              (vreset! last-success started-at)))
          status)))
    (finally
      (.unlock restore-lock))))

(def ^:private force-restore-lock-timeout-ms 1000)

(mu/defn force-restore-cache! :- [:enum :reloaded :unchanged :not-checked]
  "Check the DB marker regardless of the refresh interval. Return `:reloaded` if this call reloads the cache or
  `:unchanged` if the cache is current or another check satisfied this call while it waited. Return `:not-checked`
  if every reload raced with a write, the lock timed out, this thread already holds it, or its transaction has ended.
  In a transaction that has written a Setting, this refreshes the transaction's own view, not the shared cache.
  Defaults to the state for the application DB this thread sees."
  ([] (force-restore-cache! (current-state)))
  ([{:keys [^ReentrantLock restore-lock] :as state} :- :map]
   (let [requested-at (System/nanoTime)
         txn          (mdb/transaction-binding)]
     ;; Restoring the cache can run on-change handlers that read settings again.
     (if (and (not (.isHeldByCurrentThread restore-lock))
              (.tryLock restore-lock force-restore-lock-timeout-ms TimeUnit/MILLISECONDS))
       (check-and-release! state requested-at txn)
       :not-checked))))

(defn restore-cache-if-needed!
  "Check whether the settings cache is out of date and reload it if so. Return truthy only if a reload happened.
  Ordinary checks are nonblocking and throttled by `cache-update-check-interval-ms`. Pass `:force-check? true` for
  the bounded check in [[force-restore-cache!]], or `:state` to check a state the caller already holds.
  In dev and test its statements are left out of `t2/with-call-count`, so a hook that reads a Setting passes the hook
  statement guard of [[metabase.models.interface]]."
  [& {:keys [force-check? state]}]
  (let [{:keys [last-update-check ^ReentrantLock restore-lock] :as state} (or state (current-state))]
    (if force-check?
      (when (= :reloaded (force-restore-cache! state))
        true)
      (when (and (time-for-another-update-check? last-update-check)
                 (not (.isLocked restore-lock))
                 (.tryLock restore-lock))
        (when (= :reloaded (check-and-release! state nil (mdb/transaction-binding)))
          true)))))

(defn reloaded-values
  "The stored values in the cache for the application DB this thread sees, by setting name, when they are exactly what
  one reload read. Nil when they may not be: commits can publish in another order than they committed, so between
  a write and the next reload the cache can hold a combination that the application DB never did. It has no marker then."
  []
  (let [state (current-state)]
    (restore-cache-if-needed! :state state)
    (let [values (cache state)]
      (when (contains? values settings-last-updated-key)
        values))))

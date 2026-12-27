(ns metabase.settings.models.setting.cache
  "Settings cache. Cache is a 1:1 mapping of what's in the DB. Cached lookup time is ~60µs, compared to ~1800µs for DB
  lookup."
  (:require
   [clojure.core :as core]
   [clojure.string :as str]
   [metabase.app-db.core :as mdb]
   [metabase.app-db.setting :as mdb.setting]
   [metabase.config.core :as config]
   [metabase.settings.db :as settings.db]
   [metabase.util :as u]
   [metabase.util.encryption :as encryption]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [toucan2.connection :as t2.conn]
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

(defn- published-after-commit?
  "Whether [[publish!]] made the change from `old` to `new`, rather than a reload or a write outside a transaction."
  [old new]
  (let [commit (::commit (meta new))]
    (and (some? commit)
         ;; later changes to the map keep its metadata
         (not (identical? commit (::commit (meta old)))))))

(defn- on-cache-change
  "A watch that runs the change handlers. A commit's run on another thread, in the order the commits were published:
  they may query the app DB, and the committed transaction still holds its connection. Other changes run theirs at once,
  unless a commit's are still waiting; then they wait behind them, so that the last change's handler runs last."
  []
  (let [queue   (agent nil)
        waiting (atom 0)]
    (fn [_key _ref old new]
      (if (or (published-after-commit? old new)
              ;; inside a transaction the handlers may need its uncommitted writes
              (and (pos? @waiting) (not (mdb/in-transaction?))))
        (do
          (swap! waiting inc)
          ;; the queue's thread needs a connection of its own, not one that this thread is about to give back
          (binding [t2.conn/*current-connectable* nil]
            (send-off queue (fn [_]
                              (try
                                (call-on-change old new)
                                (catch Throwable e
                                  (log/errorf "Error in a Setting's :on-change after a commit: %s" (ex-message e)))
                                (finally
                                  (swap! waiting dec)))
                              nil))))
        (call-on-change old new)))))

(defn- new-state
  "A fresh settings cache state for one application DB."
  []
  {:cache             (doto (atom nil)
                        (add-watch :call-on-change (on-cache-change)))
   :last-update-check (AtomicLong. 0)
   :commits           (AtomicLong. 0) ; how many commits have been published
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
  (swap! (cache*) (fn [cache]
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
;; handlers. Once the transaction commits, or rolls back, the next check reloads.

(def ^String settings-last-updated-key
  "Internal key used to store the last updated timestamp for Settings."
  "settings-last-updated")

(defn restore-cache!
  "Load every setting into the cache in `state`, on this thread's connection. Inside a transaction the cache keeps the
  marker it holds, since the one this connection reads may never commit. When a commit is published during the load,
  the cache keeps the published values, and the next check reloads it."
  ([] (restore-cache! (current-state)))
  ([{:keys [^AtomicLong commits] :as state}]
   (log/debug "Refreshing Settings cache...")
   (let [commits-before (.get commits)
         loaded         (settings.db/setting-values-by-key)]
     (cond
       ;; this connection sees writes that haven't committed, so they go to the transaction's own view
       (transaction-view)
       (swap! (mdb/transaction-state) assoc-in [::view :values] loaded)

       (mdb/in-transaction?)
       (swap! (cache* state) (fn [cache]
                               (if-let [marker (core/get cache settings-last-updated-key)]
                                 (assoc loaded settings-last-updated-key marker)
                                 (dissoc loaded settings-last-updated-key))))

       :else
       (swap! (cache* state) (fn [cache]
                               (if (= commits-before (.get commits))
                                 loaded
                                 ;; `loaded` may lack that commit yet hold an equal marker, as two transactions that
                                 ;; begin in the same microsecond do. So no marker goes in with it.
                                 (dissoc (or cache loaded) settings-last-updated-key))))))))

(defn- store-marker!
  "Store a new `settings-last-updated` marker, inserting its row if there is none."
  []
  (log/debug "Updating value of settings-last-updated in DB...")
  ;; Written raw, not through `:model/Setting`, so that `value` gets the plaintext timestamp a version predating
  ;; `value_with_aad` compares in SQL. `value_with_aad` is encrypted under the marker's AAD like any other setting's.
  (let [value          (settings.db/current-timestamp-string)
        value-with-aad (encryption/maybe-encrypt value {:aad (mdb.setting/setting-aad settings-last-updated-key)})]
    ;; attempt to UPDATE the existing row. If no row exists, `t2/update!` will return 0...
    (or (pos? (settings.db/update-raw-setting-row! settings-last-updated-key value value-with-aad))
        ;; ...at which point we will try to INSERT a new row. Note that it is entirely possible two instances can both
        ;; try to INSERT it at the same time; one instance would fail because it would violate the PK constraint on
        ;; `key`, and throw a SQLException. As long as one instance updates the value, we are fine, so we can go ahead
        ;; and ignore that Exception if one is thrown.
        (try
          (settings.db/insert-raw-setting-row! settings-last-updated-key value value-with-aad)
          (catch java.sql.SQLException e
            ;; go ahead and log the whole SQLException message chain anyway on the off chance that it *wasn't* just a
            ;; race condition issue
            (log/errorf "Error updating Settings last updated value: %s"
                        (str/join "; " (keep ex-message (take-while some? (iterate #(.getNextException ^java.sql.SQLException %) e))))))))))

(defn- publish!
  "Put the committed `writes`, a map of setting name to string or nil, in the cache in `state`, all at once.
  Runs after a commit, so it may not query the app DB."
  [state writes]
  ;; before the cache changes, so that a reload under way either sees the new count or is overwritten below
  (.incrementAndGet ^AtomicLong (:commits state))
  ;; Commits can publish in another order than they committed, and over a reload that already has a later one. So drop
  ;; the marker, which makes the next check, due now, reload the committed values.
  (swap! (cache* state) (fn [cache]
                          (some-> cache
                                  (apply-writes writes)
                                  (dissoc settings-last-updated-key)
                                  (vary-meta assoc ::commit (Object.)))))
  (.set ^AtomicLong (:last-update-check state) 0))

(defn write-in-transaction!
  "Store one Setting's change inside the current transaction. Calls `write-rows!` with the stored values the transaction
  sees; it writes the rows, and returns the change as a map of setting name to string or nil.
  The shared cache takes all the transaction's changes together once it commits. With `cached?`, other instances reload
  theirs too."
  [write-rows! cached?]
  (let [txn    (mdb/transaction-state)
        state  (current-state)
        values (or (transaction-view) (settings.db/setting-values-by-key))
        writes (write-rows! values)
        {:keys [marker? publish?]} (::view @txn)]
    (swap! txn update ::view #(-> %
                                  (assoc :values (apply-writes values writes))
                                  (update :writes merge writes)))
    ;; A nested rollback drops the callbacks registered since its savepoint, and restores these flags with them.
    (when (and cached? (not marker?))
      (swap! txn assoc-in [::view :marker?] true)
      (mdb/do-before-commit store-marker!))
    (when-not publish?
      (swap! txn assoc-in [::view :publish?] true)
      (mdb/do-after-commit #(publish! state (-> @txn ::view :writes))))))

(defn update-settings-last-updated!
  "Store a new `settings-last-updated` marker, inserting its row if there is none. Then reload the cache for the
  application DB this thread sees. For a write outside a transaction: [[write-in-transaction!]] stores the marker of a
  transaction's writes."
  []
  (store-marker!)
  ;; The whole cache, not just the marker: the write above replaced the marker of any instance that committed since
  ;; this cache was loaded, so this cache would otherwise miss that instance's values until the marker next changes.
  (restore-cache!))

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
  "Whether the cache in `state` (by default, the state for the application DB this thread sees) needs a reload: it is
  not loaded, or the stored `settings-last-updated` marker differs from the cached one. An absent marker differs
  from a present one."
  ([] (cache-out-of-date? (current-state)))
  ([state]
   (log/debug "Checking whether settings cache is out of date (requires DB call)...")
   (let [current-cache (cache state)]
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

(defn- time-for-another-update-check?
  "Has it been more than a minute since `last-update-check` was last set?"
  [^AtomicLong last-update-check]
  (> (quot (- (System/nanoTime) (.get last-update-check)) 1000000)
     cache-update-check-interval-ms))

(defn- restore-if-out-of-date!
  "Reloads the cache in `state` when it is out of date, returning true when it did."
  [state]
  (when (cache-out-of-date? state)
    (restore-cache! state)
    true))

(mu/defn- check-and-release! :- [:maybe :boolean]
  [{:keys [^AtomicLong last-update-check last-success ^ReentrantLock restore-lock] :as state} :- :map
   requested-at :- [:maybe :int]]
  (try
    (let [in-transaction? (mdb/in-transaction?)]
      ;; A check started before this request may have missed the write that prompted it.
      (when-not (and requested-at
                     (not in-transaction?)
                     (when-let [started-at @last-success]
                       (pos? (unchecked-subtract (long started-at) (long requested-at)))))
        (let [started-at (System/nanoTime)]
          (.set last-update-check started-at)
          (u/prog1 (if config/is-prod?
                     (restore-if-out-of-date! state)
                     (binding [t2.pipeline/*call-count-thunk* nil]
                       (restore-if-out-of-date! state)))
            (when-not in-transaction?
              (vreset! last-success started-at))))))
    (finally
      (.unlock restore-lock))))

(def ^:private force-restore-lock-timeout-ms 1000)

(mu/defn force-restore-cache! :- [:enum :reloaded :unchanged :not-checked]
  "Check the DB marker regardless of the refresh interval. Return `:reloaded` if this call reloads the cache or
  `:unchanged` if the cache is current or another check satisfied this call while it waited. Return `:not-checked`
  if the lock could not be acquired within one second or this thread already holds it. Defaults to the state for
  the application DB this thread sees."
  ([] (force-restore-cache! (current-state)))
  ([{:keys [^ReentrantLock restore-lock] :as state} :- :map]
   (let [requested-at (System/nanoTime)]
     ;; Restoring the cache can run on-change handlers that read settings again.
     (if (and (not (.isHeldByCurrentThread restore-lock))
              (.tryLock restore-lock force-restore-lock-timeout-ms TimeUnit/MILLISECONDS))
       (if (check-and-release! state requested-at) :reloaded :unchanged)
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
        (check-and-release! state nil)))))

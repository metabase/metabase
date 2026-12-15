(ns metabase.search.appdb.index
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [metabase.analytics-interface.core :as analytics]
   [metabase.app-db.core :as mdb]
   [metabase.app-db.sql-errors :as sql-errors]
   [metabase.config.core :as config]
   [metabase.global-system.mutable-component :as mc]
   [metabase.global-system.system :as system]
   [metabase.search.appdb.specialization.api :as specialization]
   [metabase.search.appdb.specialization.h2 :as h2]
   [metabase.search.appdb.specialization.mysql :as mysql]
   [metabase.search.appdb.specialization.postgres :as postgres]
   [metabase.search.db :as search.db]
   [metabase.search.engine :as search.engine]
   [metabase.search.ingestion :as search.ingestion]
   [metabase.search.lease :as search.lease]
   [metabase.search.models.search-index-metadata :as search-index-metadata]
   [metabase.search.schema :as search.schema]
   [metabase.search.spec :as search.spec]
   [metabase.tracing.core :as tracing]
   [metabase.util :as u]
   [metabase.util.i18n :as i18n]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.string :as string]
   [toucan2.connection :as t2.conn]
   [toucan2.core :as t2])
  (:import
   (java.util.concurrent.atomic AtomicBoolean)))

(comment
  h2/keep-me
  mysql/keep-me
  postgres/keep-me)

(set! *warn-on-reflection* true)

(def ^:private insert-batch-size 150)

(def ^:private sync-tracking-period (long (* 5 #_minutes 60e9)))

;; The active and pending index tables, and `:next-sync-at`, the time after which a read syncs them with the database.
;; The time lives in the same value, so a binding or a reset of the state covers it too. A state without it syncs on
;; its next read. Writers that read the database before writing this state hold its slot lock. The exception is the
;; test-only guard in [[batch-update!]], which only clears a table that is still the tracked one.
(def ^:private indexes-component
  (system/mutable-component-handle ::indexes (constantly {:active nil, :pending nil})))

(defn indexes-handle
  "The [[metabase.global-system.mutable-component/MutableComponentHandle]] for the tracked index tables."
  []
  indexes-component)

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:private ^:dynamic *mocking-tables* false)

(defmethod search.engine/reset-tracking! :search.engine/appdb [_]
  (mc/reset! indexes-component nil))

(defn- track-tables!
  "Replace the tracked index tables with `tables`, keeping the time of the next sync."
  [tables]
  (mc/swap! indexes-component #(assoc tables :next-sync-at (:next-sync-at %))))

(defn index-version
  "The version every SearchIndexMetadata row for this engine is keyed by, and so the coordinate at
  which a node will reuse an existing index."
  []
  (or (some-> search.lease/*lease-context* :claim :version)
      (search.spec/effective-index-version)))

(mu/defn index-coordinate :- ::search.schema/index-coordinate
  "The engine, locale and version of the index this node serves."
  []
  {:engine    :appdb
   :lang-code (i18n/site-locale-string)
   :version   (index-version)})

(mu/defn rebuild-context :- ::search.schema/rebuild-context
  "Capture the identity and destination of an app-db rebuild."
  [table :- :keyword]
  {:coordinate (index-coordinate)
   :table      table})

(declare exists?)

(defn- sync-tracking-atoms!
  "Sync the tracked index tables with the current database metadata state."
  []
  ;; Locks the indexes so the reset! doesn't lose data written to the db by a different thread between the read and write
  (mc/with-slot-lock indexes-component
    (let [tracked (search-index-metadata/indexes nil :appdb (index-version))
          indexes (into {}
                        (for [[status table-name] tracked]
                          (if (exists? nil table-name)
                            [status (keyword table-name)]
                            ;; For debugging, make it clear why we are not tracking the given metadata.
                            [(keyword (name status) "not-found") (keyword table-name)])))]
      (log/debugf "Sync tracking atoms: %s" indexes)
      (track-tables! indexes))))

(defn sync-from-restored-db!
  "Re-sync the tracked index tables with the current database state.
   Used after snapshot restore where the index tables are already present."
  []
  (mc/swap! indexes-component assoc :next-sync-at nil)
  (sync-tracking-atoms!))

;; This exists only to be mocked.
(defn- now [] (System/nanoTime))

;; True while a thread is claiming a sync that has come due.
;; The claim is a write, so it waits for the slot lock.
;; A reindex can hold that lock for as long as its database work takes.
;; Only the thread that sets this flag waits, and it syncs once it has the lock.
;; The others read the state as it is.
;; The flag is one for the process, so a binding of the index state shares it with the root.
;; TODO (Chris 2026-11-13) -- This stands in for a write that gives up when the slot lock is held, which a monitor
;; cannot do. If a second component needs one, make the slot locks `ReentrantLock`s and drop this flag.
(defonce ^:private ^AtomicBoolean claiming-sync? (AtomicBoolean. false))

(defn- stale?
  "Whether the index state `state` is due a sync at `now-ns`."
  [now-ns {:keys [next-sync-at]}]
  (or (nil? next-sync-at) (> now-ns next-sync-at)))

(defn- claim-sync!
  "Claim the sync that is due at `now-ns`, and return whether this thread claimed it.
   Returns false at once while another thread is claiming, so only one thread waits for the slot lock.
   Of the threads that see a stale state, only the one whose swap moves the time on claims it."
  [now-ns]
  (and (.compareAndSet claiming-sync? false true)
       (try
         (let [[old] (mc/swap-vals! indexes-component
                                    (fn [state]
                                      (cond-> state
                                        (stale? now-ns state) (assoc :next-sync-at (+ now-ns sync-tracking-period)))))]
           (stale? now-ns old))
         (finally
           (.set claiming-sync? false)))))

(def ^:private unused-index-grace-millis
  "How long an index coordinate goes unused before another version's node deletes its metadata, and the sweep its tables.
  Longer than the 3 days after which init rebuilds an index anyway, so a rollback within the grace finds its index."
  (* 7 24 60 60 1000))

(def ^:private index-use-touch-millis
  "How stale a node lets the record of its active index's use get before refreshing it."
  (* 60 60 1000))

(defn- touch-active-index!
  "Record that this node still serves its active index, so another version's node does not delete it as unused.
  Best effort: a failure is logged and never propagates."
  []
  (try
    (search.lease/do-with-ddl-connection
     #(search.db/touch-active-index-metadata! % (index-coordinate) index-use-touch-millis))
    (catch Exception e
      (log/warnf "Failed to record use of the search index: %s" (ex-message e)))))

(defn- sync-tracking-atoms-if-stale! []
  (when-not *mocking-tables*
    (let [now-ns (now)]
      ;; A write waits for the slot lock, so a fresh state is read without one.
      (when (and (stale? now-ns @indexes-component)
                 (claim-sync! now-ns))
        (sync-tracking-atoms!)
        (touch-active-index!)))))

(defn active-table
  "The table against which we should currently make search queries."
  []
  (sync-tracking-atoms-if-stale!)
  (:active @indexes-component))

(defn- pending-table
  "A partially populated table that will take over from [[active-table]] when it is done."
  []
  (sync-tracking-atoms-if-stale!)
  (:pending @indexes-component))

(defn gen-table-name
  "Generate a unique table name to use as a search index table. If no suffix is provided, none will be used"
  ([]
   (gen-table-name ""))
  ([suffix]
   (keyword (str (str/replace (str "search_index__" (u/lower-case-en (u/generate-nano-id))) #"-" "_") suffix))))

(defn- table-name [kw]
  (cond-> (name kw)
    (= :h2 (mdb/db-type)) u/upper-case-en))

(defn exists?
  "Whether the given index `table` actually exists in the appdb (the tracked active/pending table can be
  briefly stale relative to what has been dropped)."
  ([table]
   (exists? nil table))
  ([conn table]
   (when table
     (search.db/table-exists? conn (table-name table)))))

(def ^:private late-initializations
  (system/mutable-component-handle ::late-initializations (constantly {})))

(defn- schedule-late-initialization!
  []
  (let [coordinate (search.lease/coordinates :search.engine/appdb)
        key        [(mdb/unique-identifier) coordinate]
        now-ns     (System/nanoTime)
        ;; A nil retry time marks an attempt still running.
        waiting?   (fn [[_ retry-at]] (or (nil? retry-at) (> retry-at now-ns)))
        [before]   (mc/swap-vals! late-initializations
                                  (fn [attempts]
                                    (let [recent (into {} (filter waiting?) attempts)]
                                      (if (contains? recent key)
                                        recent
                                        (assoc recent key nil)))))]
    (when-not (some-> (find before key) waiting?)
      (future
        (try
          (when-not (:active (sync-tracking-atoms!))
            (log/warn "Triggering a late initialization of the appdb search index.")
            (search.lease/do-with-lease coordinate
                                        #(search.engine/init! :search.engine/appdb {:force-reset? false})
                                        {:wait? false}))
          (catch Exception e
            (log/error e "The late initialization of the appdb search index failed"))
          (finally
            (mc/swap! late-initializations assoc key (+ (System/nanoTime) (* 5 1000000000)))))))))

(defn- index-not-found!
  "Throw because no search index can serve queries. `index-state` is the tracking state before the last sync, and
  `cause` is the query failure that showed the index was gone, if any. In prod, also start to build the index."
  [index-state cause]
  (when config/is-prod?
    (schedule-late-initialization!))
  (throw (ex-info "Search Index not found."
                  {:search/index-not-found? true
                   :search-engine           :search.engine/appdb
                   :db-type                 (mdb/db-type)
                   :version                 (index-version)
                   :lang_code               (i18n/site-locale-string)
                   :forced-init?            config/is-prod?
                   :index-state-before      index-state
                   :index-state-after       @indexes-component}
                  cause)))

(defn- synced-active-table!
  "The active table after a sync of the tracking state. Throws [[index-not-found!]] with `cause` when there is none."
  [cause]
  (let [index-state @indexes-component]
    (or (:active (sync-tracking-atoms!))
        (index-not-found! index-state cause))))

(defn- isolate-write!
  "Run `f` directly unless already in a transaction, in which case use a savepoint so the caller can catch an error
  without aborting the enclosing transaction."
  [f]
  (if (mdb/in-transaction?)
    (t2/with-transaction [_conn]
      (f))
    (f)))

(defn- isolate-read
  "[[isolate-write!]] on PostgreSQL, else `(f)`.
  Only PostgreSQL aborts the enclosing transaction when a statement fails."
  [f]
  (if (= :postgres (mdb/db-type))
    (isolate-write! f)
    (f)))

(defn do-with-active-table
  "Call `f` with the active index table and return its result.

  The tracking state syncs only every few minutes, so it can track no table after another node built the index, or a
  table that is gone. Then this syncs the tracking state and uses the table that the sync finds. When there is no
  index, it throws an ex-info with `:search/index-not-found?` in its ex-data.

  Inside a transaction, each call of `f` runs in its own savepoint on PostgreSQL, so a query of a missing table does not
  abort the caller's transaction before the sync and the retry."
  [f]
  (let [table (if (and config/is-prod? (nil? (:active @indexes-component)))
                ;; The builder can hold the tracking lock across DDL and ANALYZE. Fail fast instead of queueing behind it.
                (index-not-found! @indexes-component nil)
                (or (active-table)
                    (u/prog1 (synced-active-table! nil)
                      (log/warn "The appdb search index was found only after a sync of the tracking state."))))]
    (try
      (isolate-read #(f table))
      (catch Exception e
        ;; Rule out the error coming from stale index metadata. The sync keeps only tables that exist.
        (let [index-state @indexes-component
              active      (try
                            (:active (sync-tracking-atoms!))
                            (catch Exception sync-e
                              (.addSuppressed e sync-e)
                              (throw e)))]
          (cond
            (not (sql-errors/table-not-found? e))
            (throw e)

            (nil? active)
            (index-not-found! index-state e)

            (not= active table)
            (do (log/warnf "The appdb search index %s is gone; querying the new index %s." table active)
                (isolate-read #(f active)))

            :else
            (throw e)))))))

(defn- drop-table! [table]
  (boolean
   (when table
     (search.lease/do-with-ddl-connection
      #(search.db/drop-search-index-table-if-exists! % (keyword (table-name table)))))))

(defn- orphan-indexes []
  (map (comp keyword u/lower-case-en :table_name)
       (search.db/orphan-index-table-names)))

(defn- drop-orphan-index!
  "Drop the orphan index `table`, returning it, or nil if the drop failed.
  A failed drop is logged and never propagates."
  [table]
  (try
    (search.lease/do-with-ddl-connection
     #(search.db/drop-search-index-table! % table))
    table
    ;; Deletion could fail if it races with other instances
    (catch Exception e
      (log/warnf "Failed to drop orphan index %s: %s" table (ex-message e))
      nil)))

(defn- drop-orphan-indexes!
  "Drop every index table that has no metadata row, returning those dropped.
  Best effort: a failed drop is logged and never propagates."
  []
  (let [dropped (into [] (keep drop-orphan-index!) (orphan-indexes))]
    (log/infof "Dropped %d orphan indexes: %s" (count dropped) dropped)
    dropped))

(defn delete-obsolete-tables!
  "Delete the metadata of index coordinates no node has used for a week, then drop index tables with no metadata.
  Best effort: failures are logged and never propagate.
  Does nothing while mocking tables, where the pending table lives in the tracked index state with no metadata row.
  Skips the drops while the caller holds a transaction, leaving those tables to a later sweep."
  []
  (when-not *mocking-tables*
    (try
      ;; The drops run on their own DDL connection and commit there, so inside a caller's transaction they would
      ;; outlive its rollback on every database. A sweep outside the caller's transaction gets the rest.
      (if (mdb/in-transaction?)
        (log/debug "Deferring orphan index drops while the caller holds a transaction")
        (do
          (search.lease/do-with-ddl-connection
           #(search.db/delete-unused-index-metadata! % (index-coordinate) unused-index-grace-millis))
          (drop-orphan-indexes!)))
      (catch Exception e
        (log/warnf "Failed to clean up obsolete indexes: %s" (ex-message e))))))

(defn create-table!
  "Create an index table with the given name. Should fail if it already exists."
  [table-name]
  ;; Always a separate transaction: PostgreSQL needs the post-create indexes committed before returning, and DDL
  ;; must never run on a caller's ambient transaction (it would implicitly commit it on H2 and MySQL).
  (search.lease/do-with-ddl-connection
   (fn [conn]
     (t2/with-connection [_ conn]
       (specialization/with-table-creation-settings
         #(search.db/create-search-index-table! conn table-name))))))

(defn- create-fresh-leased-pending!
  []
  (let [table-name (gen-table-name)]
    (log/infof "Creating owner-isolated pending index %s for lang %s" table-name (i18n/site-locale-string))
    (try
      ;; Reserve the name before creating the table, so orphan cleanup can never see a newly created leased table as
      ;; unreferenced. If creation fails, the next owner atomically replaces this pending reservation.
      (search.lease/do-with-ddl-connection
       #(search-index-metadata/replace-pending!
         % :appdb (index-version) table-name))
      (create-table! table-name)
      (sync-tracking-atoms!)
      table-name
      (catch Throwable e
        ;; A table created just before ownership was lost is deliberately left unreferenced and will be collected by
        ;; the ordinary orphan cleanup. Never let a stale owner delete a table a replacement may have adopted.
        ;; An obsolete-locale owner must not sync either: its tracking would be for the old locale's tables.
        (when-not (= ::search.lease/coordinate-obsolete (:type (ex-data e)))
          (sync-tracking-atoms!))
        (throw e)))))

(defn- discard-abandoned!
  "The pending index `table-name`, or nil after dropping it and its metadata because its creation was abandoned."
  [table-name]
  (if-not (specialization/table-abandoned? table-name)
    table-name
    (do
      (log/warnf "Pending index %s was left without some indexes, dropping it to create it again" table-name)
      (t2/with-connection [conn (mdb/app-db)]
        (search-index-metadata/delete-search-index-metadata-for-index! conn (name table-name)))
      (drop-table! table-name)
      (sync-tracking-atoms!)
      nil)))

(defn maybe-create-pending!
  "Create a search index table if one doesn't exist. Record and return the name of the table, regardless."
  []
  (mc/with-slot-lock indexes-component
    (cond
      *mocking-tables*
      ;; In a test where the atoms are the source of truth, create a new table if necessary.
      (or (pending-table)
          (let [table-name (gen-table-name)]
            (create-table! table-name)
            (mc/swap! indexes-component assoc :pending table-name) table-name))

      (search.lease/leased?)
      ;; Never reuse a crashed or replaced owner's partially populated table. A stale worker captured its own table
      ;; name and transactional fencing prevents it from mutating or promoting this replacement.
      (create-fresh-leased-pending!)

      :else
      ;; The database is the source of truth
      (let [pending (some-> (:pending (sync-tracking-atoms!)) discard-abandoned!)]
        (or pending
            (let [table-name (gen-table-name)]
              (log/infof "Creating pending index %s for lang %s" table-name (i18n/site-locale-string))
              ;; We may fail to insert a new metadata row if we lose a race with another instance.
              (when (search.lease/do-with-ddl-connection
                     #(search-index-metadata/create-pending! % :appdb (index-version) table-name))
                (try
                  (create-table! table-name)
                  (catch Exception e
                    (log/errorf "Error creating pending index table, cleaning up metadata: %s" (ex-message e))
                    (try
                      (t2/with-connection [safe-conn (mdb/app-db)]
                        (search-index-metadata/delete-search-index-metadata-for-index! safe-conn (name table-name)))
                      (catch Exception del-e
                        (log/warnf "Error clearing out search metadata after failure: %s" (ex-message del-e))))
                    (sync-tracking-atoms!))))
              (let [pending (:pending (sync-tracking-atoms!))]
                (log/infof "New pending index %s" pending)
                pending)))))))

(defn- analyze-table!
  "Refresh the table's statistics so size estimates are accurate as soon as it becomes active.
  Best-effort: a failure here must never block activation."
  [table-name]
  (try
    (specialization/analyze-table! table-name)
    (catch InterruptedException e
      (.interrupt (Thread/currentThread))
      (throw e))
    (catch Exception e
      (log/warnf "Failed to analyze index table %s: %s" table-name (ex-message e)))))

(defn active-index-complete?
  "Whether the current active index has a recorded successful population."
  []
  (or *mocking-tables*
      (some? (search.db/active-index-completion (index-coordinate)))))

(defn- update-active-destination!
  [update! rebuild]
  (if *mocking-tables*
    true
    (search.lease/do-with-mutation-connection
     (fn [conn]
       (when-not (= 1 (update! conn rebuild))
         (throw (ex-info "Rebuild destination is no longer active" {:rebuild rebuild, :type ::destination-replaced})))
       true))))

(mu/defn invalidate-completion! :- :boolean
  "Invalidate prior completion before changing an already-active destination."
  [rebuild :- ::search.schema/rebuild-context]
  (update-active-destination! search.db/invalidate-active-completion! rebuild))

(mu/defn complete-rebuild! :- :boolean
  "Record successful initial or in-place population while verifying ownership and the active destination."
  [rebuild :- ::search.schema/rebuild-context]
  (update-active-destination! search.db/complete-rebuild! rebuild))

(defn- activate-pending-table!
  [{:keys [coordinate table] :as rebuild}]
  (when (and rebuild (mdb/in-transaction?) (not *mocking-tables*))
    (throw (ex-info "Cannot activate a staged search rebuild inside a caller transaction" {:rebuild rebuild})))
  (let [{:keys [lang-code version]} coordinate
        expected-table            table]
    ;; Check before syncing tracking state for the old locale.
    (search.lease/assert-coordinate-current!)
    (when (and rebuild (not= [version lang-code] [(index-version) (i18n/site-locale-string)]))
      (throw (ex-info "Rebuild coordinate changed before activation" {:rebuild rebuild})))
    (mc/with-slot-lock indexes-component
      (when (and expected-table
                 (not= expected-table (:pending (if *mocking-tables* @indexes-component (sync-tracking-atoms!)))))
        (throw (ex-info "Pending index was replaced before it could be activated"
                        {:type ::pending-replaced, :pending expected-table})))
      (if *mocking-tables*
        ;; The atoms are the only source of truth, we must not update the metadata.
        (boolean
         (when-let [pending (:pending @indexes-component)]
           (analyze-table! pending)
           (search.lease/assert-current!)
           (track-tables! {:active pending, :pending nil}) true))
        ;; Ensure the metadata is updated and pruned.
        (let [pending (or expected-table (:pending (sync-tracking-atoms!)))
              pending (when (and pending (specialization/table-complete? pending)) pending)]
          (log/infof "Activating pending index %s" pending)
          (when pending
            (analyze-table! pending)
            (let [active (search.lease/do-with-ddl-connection
                          (fn [conn]
                            (let [active (some-> (search-index-metadata/activate-named-pending!
                                                  conn :appdb (index-version) pending)
                                                 keyword)]
                              (when rebuild
                                (when-not (and (= active pending)
                                               (= 1 (search.db/complete-rebuild! conn rebuild)))
                                  (throw (ex-info "Rebuild destination is no longer pending" {:rebuild rebuild, :type ::destination-replaced}))))
                              active)))]
              (when-not (= active pending)
                ;; Another process replaced or retired our pending metadata between the sync and the fenced
                ;; transaction; the table we built is left for orphan cleanup.
                (sync-tracking-atoms!)
                (throw (ex-info "Pending index was replaced before it could be activated"
                                {:active active, :pending pending})))
              (track-tables! {:active active, :pending nil})
              (log/infof "Activated pending index %s" active)))
          ;; Did *we* do a rotation?
          (boolean pending))))))

(mu/defn activate-table! :- :boolean
  "Make the pending index active if it exists. Returns true if it did so.
  Callers sweep retired tables after releasing the tracking lock."
  ([] (activate-table! nil))
  ([rebuild :- [:maybe ::search.schema/rebuild-context]]
   (try
     (activate-pending-table! rebuild)
     (catch clojure.lang.ExceptionInfo e
       (when (= ::pending-replaced (:type (ex-data e)))
         ;; The tracking lock has been released. Check ownership before reporting a missing pending table.
         (search.lease/assert-current!))
       (throw e)))))

(defn- strip-junk-chars
  "Replace control characters (\\p{Cc}: C0 controls including \\t \\n \\r, DEL, C1 controls) and surrogate
   code points (\\p{Cs}) with a single space so they act as token boundaries for full-text indexing instead
   of accidentally fusing adjacent words. Postgres also outright rejects literal NUL (0x00) in text columns,
   so this is required to keep reindex batches from aborting. Non-string values pass through unchanged."
  [v]
  (cond-> v (string? v) (str/replace #"(?U)[\p{Cc}\p{Cs}]" " ")))

(defn- document->entry [entity]
  (let [entity (update-vals entity strip-junk-chars)]
    (-> entity
        (select-keys (conj search.spec/attr-columns :model :display_data :legacy_input))
        (set/rename-keys {:id :model_id
                          :created_at :model_created_at
                          :updated_at :model_updated_at})
        ;; The statement's own time, so a rebuild can tell a row written after it started even inside a transaction
        ;; that began earlier.
        (assoc :updated_at [:clock-timestamp])
        (update :display_data json/encode)
        ;; legacy_input is already JSON-encoded in ->document; encode only if it's still a map (e.g., in tests)
        (update :legacy_input #(if (string? %) % (json/encode %)))
        (dissoc :native_query)
        (merge (specialization/extra-entry-fields entity)))))

(defn- retry-upsert-ex [table-type table-name-before table-name-after e-before e-after]
  (ex-info "Failed retrying search index batch upsert"
           {:table-type                table-type
            :table-name-before-refresh table-name-before
            :table-name-after-refresh  table-name-after
            :initial-exception-class   (class e-before)
            :initial-exception-message (ex-message e-before)}
           e-after))

(defn- incremental-write-tables
  [conn]
  (if *mocking-tables*
    @indexes-component
    (let [{:keys [active pending] :as tables} (update-vals (search-index-metadata/indexes conn :appdb (index-version))
                                                           keyword)]
      ;; A lease reserves the pending name before creating its table. Its rebuild scans after that table exists.
      ;; An active row can outlive its table, and a write to it would throw before the pending table got the batch.
      (cond-> tables
        (and active (not (exists? conn active)))   (dissoc :active)
        (and pending (not (exists? conn pending))) (dissoc :pending)))))

(defn- safe-batch-upsert!
  "Upsert a batch into `table-name` with `upsert!`, calling `refresh-table-name!` once if that table is missing.

  Returns the table name written, or nil if no table is tracked or the batch is skipped.
  Throws when the tracked table is missing and the refresh names the same table, when the retry hits a missing
  table again, and on interruption.
  Strict rebuild population propagates every failure; otherwise other failures are logged and the batch is skipped."
  [conn table-type table-name refresh-table-name! upsert! entries]
  (when table-name
    (let [upsert! (fn [t]
                    ;; A failed statement aborts the surrounding transaction on PostgreSQL. Isolate every attempt in
                    ;; a savepoint so catching a skippable failure here does not roll back a successful write to the
                    ;; other index table, and so a stale-table retry can still issue SQL on the same connection.
                    (t2.conn/do-with-transaction
                     conn
                     {}
                     (fn [_]
                       (upsert! conn t entries)))
                    t)]
      (try
        (upsert! table-name)
        (catch InterruptedException ie
          (.interrupt (Thread/currentThread))
          (throw ie))
        (catch Exception e
          (when (true? search.ingestion/*fail-on-error*)
            (throw e))
          ;; If the failure is a legitimately non-existent table, refresh tracking and retry once.
          (if (and (sql-errors/table-not-found? e) (not (exists? conn table-name)))
            (when-let [refreshed-table-name (refresh-table-name!)]
              (if (= table-name refreshed-table-name)
                (throw (ex-info "Currently tracked index does not exist" {:table-name table-name} e))
                (try
                  (upsert! refreshed-table-name)
                  (catch InterruptedException ie
                    (.interrupt (Thread/currentThread))
                    (throw ie))
                  (catch Exception e2
                    (if (sql-errors/table-not-found? e2)
                      (throw (retry-upsert-ex table-type table-name refreshed-table-name e e2))
                      (do (analytics/inc! :metabase-search/appdb-index-batches-skipped {:table-type table-type})
                          (log/errorf "Error upserting search index batch into %s table %s after refresh; skipping batch and continuing: %s"
                                      (name table-type) refreshed-table-name (ex-message e2))
                          nil))))))
            ;; Any other failure - log and continue so reindex can still finish.
            (do (analytics/inc! :metabase-search/appdb-index-batches-skipped {:table-type table-type})
                (log/errorf "Error upserting search index batch into %s table %s; skipping batch and continuing: %s"
                            (name table-type) table-name (ex-message e))
                nil)))))))

(defn- stop-tracking!
  "Stop tracking `table` as the `status` index table.
  Leaves the state alone if another table has replaced it since the caller read it."
  [status table]
  (mc/swap! indexes-component #(cond-> % (= table (get % status)) (assoc status nil))))

(defn- missing-doc-ids
  "Those of `model`'s `ids` it no longer produces a document for, checked on the current connection."
  [model ids]
  (remove (search.ingestion/present-doc-ids model ids) ids))

(defn- attempt-cleanup
  "Call `f`, one search model's part of a rebuild's cleanup of `table`.
  Strict rebuild population propagates a failure; otherwise it is logged, and `f` returns nil and leaves that model's
  rows as written."
  [model table f]
  (try
    (f)
    (catch Exception e
      ;; A JDBC error that wraps an interrupt still stops the rebuild.
      (when-let [interruption (some #(when (instance? InterruptedException %) %) (u/full-exception-chain e))]
        (.interrupt (Thread/currentThread))
        (throw interruption))
      (when (true? search.ingestion/*fail-on-error*)
        (throw e))
      (log/warnf "Could not remove deleted %s documents from search index table %s: %s" model table (ex-message e))
      nil)))

(defn- remove-deleted-documents!
  "Delete the rows of `table` for those of the `candidates` ids, by search model, that a check on `conn` still finds
  gone.
  Each model's cleanup runs in a savepoint of its own, and leaves a row written after its check began, since that
  write saw the document exist again."
  [conn table candidates]
  ;; Bind `conn` so the checks run on it rather than checking out another connection.
  (t2/with-connection [_ conn]
    (doseq [[model ids] candidates]
      (attempt-cleanup
       model table
       #(t2.conn/do-with-transaction
         conn {}
         (fn [_]
           ;; Read the clock before checking: a document restored after the clock read keeps its newer row, and one
           ;; restored before it is found by the check.
           (let [checked-at (search.db/current-timestamp conn)
                 deleted    (missing-doc-ids model ids)]
             (when (seq deleted)
               (search.db/delete-index-rows-written-before! conn table model (set (map str deleted)) checked-at)))))))))

(defn- rebuild-batch-upsert!
  "Write a rebuild's `entries` to `table` on `conn`, leaving a row written at or after `since`.
  Returns what [[safe-batch-upsert!]] returns, and the `[model model_id]` keys of the rows it left."
  [conn table since entries]
  ;; One time for the whole batch tells its rows apart from those it left.
  (let [stamp   (search.db/current-timestamp conn)
        entries (map #(assoc % :updated_at stamp) entries)
        written (safe-batch-upsert! conn :pending table (constantly table)
                                    #(specialization/batch-upsert-unless-newer! %1 %2 %3 since)
                                    entries)]
    [written (when written (search.db/index-keys conn written entries [:<> :updated_at stamp]))]))

(defn- reread-left-rows!
  "Queue the documents behind `left`, the `[model model_id]` keys of rows a rebuild batch left, to be read again."
  [left]
  ;; A row a rebuild left may come from a write that read its document before the rebuild did, so only a fresh read
  ;; settles which version is current. Without an ingestion worker this runs here, so the batch must have committed
  ;; and released the lease row. A fresh connection keeps the reads out of the rebuild reader's transaction.
  (when (seq left)
    (t2/with-connection [_conn (mdb/app-db)]
      (search.ingestion/ingest-maybe-async!
       ;; The index holds ids as strings. A compound id stays one, and the selector splits it into its columns.
       (for [[model ids] (u/group-by first #(or (parse-long (second %)) (second %)) left)]
         (search.ingestion/reconcile model ids))))))

(defn- batch-update!
  "Create the given search index entries in bulk.
  Commits after each batch.

  A full reindex passes the `reindex-table` captured by [[index-docs!]] and writes only there, leaving any row an
  incremental update wrote at or after `since`, and queuing its document to be read again.
  Incremental updates pass nil and dual-write to the active and pending tables so an
  in-progress rebuild stays current."
  [reindex-table since documents]
  ;; Protect against tests that nuke the appdb
  (when config/is-test?
    (when-let [table (active-table)]
      (when (not (exists? table))
        (log/warnf "Unable to find table %s and no longer tracking it as active", table)
        (stop-tracking! :active table)))
    (when-let [table (pending-table)]
      (when (not (exists? table))
        (log/warnf "Unable to find table %s and no longer tracking it as pending", table)
        (stop-tracking! :pending table))))

  (let [reindexing? (some? reindex-table)
        leased?     (search.lease/leased?)
        left        (volatile! nil)
        do-writes   (fn [conn]
                      ;; Outside a leased rebuild this is a cheap no-op. During all rebuild modes (including in-place
                      ;; and force-sync) it stops a stale owner at the next batch boundary.
                      (search.lease/throw-if-lost!)
                      (let [entries (map document->entry documents)
                            updated (if reindexing?
                                      (let [[written kept] (rebuild-batch-upsert! conn reindex-table since entries)]
                                        (vreset! left kept)
                                        written)
                                      ;; Read both names together. If publication commits after this read, the
                                      ;; table it promotes is already one of the destinations.
                                      (let [{:keys [active pending]} (incremental-write-tables conn)
                                            write!                   (fn [table-type table]
                                                                       (safe-batch-upsert!
                                                                        conn table-type table
                                                                        #(table-type (incremental-write-tables conn))
                                                                        specialization/batch-upsert! entries))
                                            active-updated           (write! :active active)
                                            pending-updated          (write! :pending pending)]
                                        (or active-updated pending-updated)))]
                        (when updated
                          (u/prog1 (->> entries (map :model) frequencies)
                            (log/trace "indexed documents for " <>)))))]
    (letfn [(with-write-connection [f]
              (cond
                (or leased? search.ingestion/*force-sync*)
                ;; Reuse the batch writer for both the ownership fence and write. This covers staged, force-sync, and
                ;; in-place rebuilds without acquiring a third connection alongside the streaming reader and batch
                ;; writer.
                (search.lease/do-with-mutation-connection f)

                reindexing?
                ;; The ambient connection is the streaming reader's transaction, so write on a fresh connection to
                ;; keep each batch committing on its own.
                (t2/with-connection [conn (mdb/app-db)]
                  (f conn))

                :else
                (t2/with-connection [conn]
                  (f conn))))
            (with-check-connection [f]
              (if (and (not leased?) search.ingestion/*force-sync* (mdb/in-transaction?))
                ;; The batch joined the caller's transaction, so only its connection sees the batch's documents.
                ;; Isolate each query, so that a failure leaves the transaction usable.
                (t2/with-connection [_conn]
                  (f isolate-read))
                ;; The batch has committed, so any connection sees it. The ambient one may be the streaming reader's.
                (t2/with-connection [_conn (mdb/app-db)]
                  (f (fn [g] (g))))))]
      (u/prog1 (with-write-connection do-writes)
        (when reindexing?
          ;; A document deleted after the rebuild read it may have had its row removed before this batch wrote it
          ;; back. Its delete committed before that removal, so a check after this batch commits sees it.
          ;; Deletions are rare, so check without a write transaction, and take one only to delete.
          (let [candidates (with-check-connection
                             (fn [isolate]
                               (u/for-map [[model ids] (u/group-by :model :id documents)
                                           :let  [check   #(not-empty (isolate (fn [] (missing-doc-ids model ids))))
                                                  missing (attempt-cleanup model reindex-table check)]
                                           :when missing]
                                 [model missing])))]
            (when (seq candidates)
              (with-write-connection #(remove-deleted-documents! % reindex-table candidates)))
            (reread-left-rows! @left)))))))

(defn clear-active-table!
  "Delete the active table's contents on the lease's mutation connection."
  [table]
  (search.lease/do-with-mutation-connection
   (fn [conn]
     (when (and (search.lease/leased?)
                (not *mocking-tables*)
                (not= (name table) (search.db/active-index-name conn :appdb (index-version) (i18n/site-locale-string))))
       (throw (ex-info "Search rebuild destination is no longer active" {:table table, :type ::destination-replaced})))
     (search.db/delete-all-rows! conn table))))

(mu/defn index-docs! :- [:maybe [:map-of :string :int]]
  "Indexes the documents. The context should be :search/updating or :search/reindexing.
   Context should be :search/updating or :search/reindexing to help control how to manage the updates"
  ([context :- :keyword, document-reducible :- ::search.schema/document-source]
   (index-docs! context document-reducible nil))
  ([context :- :keyword, document-reducible :- ::search.schema/document-source
    rebuild :- [:maybe ::search.schema/rebuild-context]]
   (tracing/with-span :search "search.appdb.index-docs" {:search/context (name context)}
     (let [reindexing?   (and (= :search/reindexing context) (not search.ingestion/*force-sync*))
           ;; Capture the destination table once for the whole reindex: the pending table when a rebuild is staging
           ;; one, otherwise the active table (an initial build populates the freshly activated table directly).
           ;; Resolving it per batch is unsafe: a concurrent TTL resync can transiently blank :pending, which would
           ;; redirect writes to the live active table mid-rebuild and silently drop documents from the new index.
           reindex-table (or (:table rebuild) (when reindexing? (or (pending-table) (active-table))))
           ;; Read before the documents, so a row written at or after it is at least as new as the rebuild's copy.
           since         (when reindex-table (search.db/current-timestamp))]
       (transduce (comp (partition-all insert-batch-size)
                        (map (partial batch-update! reindex-table since)))
                  (partial merge-with +)
                  {}
                  document-reducible)))))

(defmethod search.engine/update! :search.engine/appdb [_engine document-reducible]
  (index-docs! :search/updating document-reducible))

(defmethod search.engine/delete! :search.engine/appdb [_engine search-model ids]
  (when (seq ids)
    (t2/with-connection [conn]
      (let [{:keys [active pending]} (incremental-write-tables conn)]
        (->> [active pending]
             (keep (fn [table-name]
                     (when table-name
                       ;; The table can disappear after we read its name, especially during tests.
                       {search-model (try (isolate-write!
                                           #(search.db/delete-index-rows! conn table-name search-model (set ids)))
                                          (catch Exception e (if (sql-errors/table-not-found? e) 0 (throw e))))})))
             (apply merge-with +)
             (into {}))))))

(defn when-index-created
  "Return creation time of the active index, or nil if there is none."
  []
  (search.db/active-index-created-at (index-version) (i18n/site-locale-string)))

(defn search
  "Use the index table to search for records."
  [search-term & [search-ctx]]
  (when-let [index-table (active-table)]
    (map (juxt :model :name)
         (search.db/search-index-rows index-table search-term (:search-native-query search-ctx) [:model :name]))))

(defn reset-index!
  "Ensure we have a blank slate; in case the table schema or stored data format has changed."
  []
  (log/infof "Resetting appdb index for version %s, active table: %s" (index-version)
             (pr-str (active-table)))
  (letfn [(reset-logic []
            ;; A leased reset atomically replaces pending metadata in maybe-create-pending!. Do not let a stale owner
            ;; pre-delete a replacement owner's metadata or clear the process-wide tracking atom.
            (when-let [table-name (and (not (search.lease/leased?)) (pending-table))]
              (when-not *mocking-tables*
                (let [deleted (search.lease/do-with-ddl-connection
                               #(search-index-metadata/delete-non-active-index! % :appdb (index-version) table-name))]
                  (when (pos? deleted)
                    (log/infof "Deleted %d non-active metadata rows for index %s" deleted table-name))))
              (mc/swap! indexes-component assoc :pending nil))
            (maybe-create-pending!)
            (activate-table!))]
    (if (or search.ingestion/*force-sync* (search.lease/leased?))
      (reset-logic)
      ;; Creates and tracks tables with a unique transaction so the empty tables are available to other threads
      ;; even while the initial startup and data load may be happening
      (t2/with-connection [_ (mdb/data-source)]
        (reset-logic)))))

(defn ensure-ready!
  "Ensure the index is ready to be populated. Return false if it was already ready."
  [& {:keys [force-reset?]}]
  ;; Be extra careful against races on initializing the setting
  (mc/with-slot-lock indexes-component
    (when-not *mocking-tables*
      ;; A rebuild writes to the table this returns, and checks the metadata says it is still active.
      ;; The tracked state can lag the metadata for minutes, so read the metadata.
      (sync-tracking-atoms!))
    (when (or force-reset? (not (exists? (active-table))))
      (reset-index!))))

(defn do-with-temp-index-table
  "Impl for [[with-temp-index-table]]."
  [thunk]
  (if *mocking-tables*
    (thunk)
    (let [table-name (gen-table-name "_temp")
          version    (str (string/random-string 8) "-temp")]
      (binding [*mocking-tables* true]
        ;; test support: only this thread, and threads that inherit its bindings, see the temporary table as the index
        #_{:clj-kondo/ignore [:discouraged-var]}
        (mc/with-bindings {indexes-component {:active table-name}}
          (try
            (search-index-metadata/create-search-index-metadata! {:engine     :appdb
                                                                  :version    version
                                                                  :lang_code  (i18n/site-locale-string)
                                                                  :status     :pending
                                                                  :index_name (name table-name)})
            (create-table! table-name)
            (thunk)
            (finally
              (drop-table! table-name)
              (search-index-metadata/delete-search-index-metadata-for-version! version))))))))

(defmacro with-temp-index-table
  "Create a temporary index table for the duration of the body. Uses the existing index if we're already mocking."
  [& body]
  `(do-with-temp-index-table (^:once fn* [] ~@body)))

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
   [metabase.search.worktree :as search.worktree]
   [metabase.tracing.core :as tracing]
   [metabase.util :as u]
   [metabase.util.i18n :as i18n]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [metabase.util.string :as string]
   [toucan2.connection :as t2.conn]
   [toucan2.core :as t2])
  (:import
   (java.util Set)
   (java.util.concurrent ConcurrentHashMap)))

(comment
  h2/keep-me
  mysql/keep-me
  postgres/keep-me)

(set! *warn-on-reflection* true)

(def ^:private insert-batch-size 150)

(def ^:private sync-tracking-period (long (* 5 #_minutes 60e9)))

;; A map from the id of a remote sync worktree to the state of its indexes: the active and pending index tables, and
;; `:next-sync-at`, the time after which a read syncs them with the database.
;; The time lives in the same value, so a binding or a reset of the state covers it too. A state without it syncs on
;; its next read. Writers that read the database before writing this state hold its slot lock, which covers every
;; worktree. The exception is the test-only guard in [[batch-update!]], which only clears a table that is still the
;; tracked one.
(def ^:private indexes-component
  (system/mutable-component-handle ::indexes (constantly {})))

(defn indexes-handle
  "The [[metabase.global-system.mutable-component/MutableComponentHandle]] for the tracked index tables."
  []
  indexes-component)

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:private ^:dynamic *mocking-tables* false)

(defmethod search.engine/reset-tracking! :search.engine/appdb [_]
  (mc/reset! indexes-component {}))

;; A thread that works in every worktree, such as a request made while only the default worktree exists, or setup and
;; the app DB copy, uses the default worktree's indexes. Code that reads or writes index metadata for such a thread
;; must also narrow its DB scope with `(mdb/with-worktree-scope (index-worktree-id) ...)`, or it acts on the metadata of
;; every worktree.
(defn- index-worktree-id
  "The id of the worktree whose indexes this thread uses: the one it works in, or the default one when it works in every
  worktree."
  []
  (or (mdb/worktree-id) mdb/default-worktree-id))

(defmacro ^:private with-index-worktree-scope
  "Run `body` in the DB scope of the worktree whose indexes this thread uses, see [[index-worktree-id]]."
  [& body]
  `(mdb/with-worktree-scope (index-worktree-id) ~@body))

(defn- tracked
  "The state of the indexes of the worktree this thread works in."
  []
  (get @indexes-component (index-worktree-id)))

(defn- swap-tracked-vals!
  "Apply `f` to the state of the indexes of the worktree this thread works in, and return `[old new]`."
  [f]
  (let [worktree-id (index-worktree-id)]
    (mapv #(get % worktree-id) (mc/swap-vals! indexes-component update worktree-id f))))

(defn- swap-tracked!
  "Apply `f` to the state of the indexes of the worktree this thread works in, and return the new state."
  [f]
  (second (swap-tracked-vals! f)))

(defn- track-tables!
  "Replace the tracked index tables with `tables`, keeping the time of the next sync. Returns the new state."
  [tables]
  (swap-tracked! #(assoc tables :next-sync-at (:next-sync-at %))))

(defn index-version
  "The version every SearchIndexMetadata row for this engine is keyed by, and so the coordinate at
  which a node will reuse an existing index."
  []
  (or (some-> search.lease/*lease-context* :claim :version)
      (search.spec/effective-index-version)))

(mu/defn- index-coordinate :- ::search.schema/index-coordinate
  "The engine, locale and version of the index this node serves."
  []
  {:engine    :appdb
   :lang-code (i18n/site-locale-string)
   :version   (index-version)})

(mu/defn rebuild-context :- ::search.schema/rebuild-context
  "Capture the identity and destination of an app-db rebuild.
  `since` is the app DB's time before `table` was created. Every row an incremental write puts in the table is then
  newer, also one from a statement that ran before the rebuild read its first document and commits after."
  ([table :- :keyword]
   {:coordinate (index-coordinate)
    :table      table})
  ([table :- :keyword
    since :- (ms/InstanceOfClass java.time.temporal.Temporal)]
   (assoc (rebuild-context table) :since since)))

(declare exists?)

(defn- database-indexes
  "The index tables of the worktree whose indexes this thread uses that the database metadata names, by status.
  A table missing from the database is keyed `:<status>/not-found`."
  []
  ;; read only the metadata of that worktree, also for a thread that works in every worktree
  (u/for-map [[status table-name] (mdb/with-worktree-scope (index-worktree-id)
                                    (search-index-metadata/indexes nil :appdb (index-version)))]
    (if (exists? nil table-name)
      [status (keyword table-name)]
      ;; For debugging, make it clear why we are not tracking the given metadata.
      [(keyword (name status) "not-found") (keyword table-name)])))

(defn sync-tracking-atoms!
  "Sync the tracked index tables of the worktree this thread works in with the current database metadata state.
  Returns the new state."
  []
  ;; Locks the indexes so the reset! doesn't lose data written to the db by a different thread between the read and write
  (mc/with-slot-lock indexes-component
    (let [indexes (database-indexes)]
      (log/debugf "Sync tracked index tables: %s" indexes)
      (track-tables! indexes))))

(defn sync-from-restored-db!
  "Mark the tracked index tables of every worktree stale, so each syncs on its next read, and sync those of the
  worktree this thread works in now. Until its sync, a worktree's writes go to the tables it tracked before.
  Used after a snapshot restore, where the index tables are already present."
  []
  (mc/swap! indexes-component update-vals #(assoc % :next-sync-at nil))
  (sync-tracking-atoms!))

;; This exists only to be mocked.
(defn- now [] (System/nanoTime))

;; True while a thread is claiming a sync that has come due, in any worktree.
;; The claim is a write, so it waits for the slot lock.
;; A reindex can hold that lock for as long as its database work takes.
;; Only the thread that adds its worktree's id to this set waits, and it syncs once it has the lock.
;; The others in that worktree read its state as it is. A thread of another worktree claims that worktree's sync.
;; The set is one for the process, so a binding of the index state shares it with the root.
;; TODO (Chris 2026-11-13) -- This stands in for a write that gives up when the slot lock is held, which a monitor
;; cannot do. If a second component needs one, make the slot locks `ReentrantLock`s and drop this set.
(defonce ^:private ^Set claiming-syncs (ConcurrentHashMap/newKeySet))

(defn- stale?
  "Whether the index state `state` is due a sync at `now-ns`."
  [now-ns {:keys [next-sync-at]}]
  (or (nil? next-sync-at) (> now-ns next-sync-at)))

(defn- claim-sync!
  "Claim the sync that is due at `now-ns`, and return whether this thread claimed it.
   Returns false at once while another thread is claiming the sync of the same worktree's indexes, so only one thread
   of each worktree waits for the slot lock.
   Of the threads that see a stale state, only the one whose swap moves the time on claims it."
  [now-ns]
  (let [worktree-id (index-worktree-id)]
    (and (.add claiming-syncs worktree-id)
         (try
           (let [[old] (swap-tracked-vals! #(cond-> %
                                              (stale? now-ns %) (assoc :next-sync-at (+ now-ns sync-tracking-period))))]
             (stale? now-ns old))
           (finally
             (.remove claiming-syncs worktree-id))))))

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
  ;; This writes on a connection of its own. In a transaction that wrote the same metadata row, it would wait for a lock
  ;; that this thread holds until MySQL gives up, 50 seconds later. A later read outside a transaction records the use.
  (when-not (mdb/in-transaction?)
    (try
      (search.lease/do-with-ddl-connection
       #(search.db/touch-active-index-metadata! % (index-coordinate) index-use-touch-millis))
      (catch Exception e
        (log/warnf "Failed to record use of the search index: %s" (ex-message e))))))

(defn- sync-tracking-atoms-if-stale! []
  (when-not *mocking-tables*
    (let [now-ns (now)]
      ;; A write waits for the slot lock, so a fresh state is read without one.
      (when (and (stale? now-ns (tracked))
                 (claim-sync! now-ns))
        (sync-tracking-atoms!)
        (touch-active-index!)))))

(defn active-table
  "The table against which we should currently make search queries."
  []
  (sync-tracking-atoms-if-stale!)
  (:active (tracked)))

(defn- database-active-table
  "The active index table that the database names now, or nil when it names none.
  This does not sync the tracking state, since a sync waits for the slot lock, which a rebuild can hold."
  []
  (if *mocking-tables*
    (:active (tracked))
    (some-> (with-index-worktree-scope
              (search.db/active-index-name nil :appdb (index-version) (i18n/site-locale-string)))
            keyword)))

(defn current-active-table
  "The active index table to search now, or nil when there is none.

  [[active-table]] can lag a rebuild on another node, or a change of the site locale, by minutes, and the table it then
  returns gets no more writes.
  The site locale comes from the settings cache, which can lag a change on another node by a minute."
  []
  ;; This also records that this node still uses its index.
  (sync-tracking-atoms-if-stale!)
  (database-active-table))

(defn existing-active-table
  "The active index table that the database names now, or nil when it names none or the table is gone.
  For callers that report no index rather than recover, as [[do-with-active-table]] does. Never waits for a rebuild."
  []
  (when-let [table (database-active-table)]
    (when (exists? table)
      table)))

(defn discard-locale-indexes!
  "Forget every index in the current site locale, in every worktree. A later sweep drops their tables.
  Also ends any rebuild in this locale, on any node, so that the caller can start another at once.

  Call this when the site locale changes. An index kept from an earlier use of the locale missed the writes made since."
  []
  (when-not *mocking-tables*
    (let [locale (i18n/site-locale-string)]
      (t2/with-transaction [_conn]
        ;; A running rebuild loses its pending index below, so it can never finish, but its lease would block a new one.
        ;; A rebuild locks its lease before it writes metadata. Delete in the same order, or the two could deadlock.
        (search.db/delete-leases-by-locale! "appdb" locale)
        (search-index-metadata/delete-search-index-metadata-for-locale! :appdb locale)))))

(defn- pending-table
  "A partially populated table that will take over from [[active-table]] when it is done."
  []
  (sync-tracking-atoms-if-stale!)
  (:pending (tracked)))

(defn tracks-a-table?
  "Whether there is an active or pending index table of the worktree this thread works in.
  When none is tracked, this reads the database first, since another node may have built one since the last sync."
  []
  (let [{:keys [active pending]} (tracked)]
    (boolean (or (when (or active pending)
                   (or (active-table) (pending-table)))
                 ;; Nothing is tracked, maybe because the state is stale or not loaded yet. Every worktree's writers share
                 ;; the slot lock and most worktrees have no index, so read without it, and sync only when the read finds a
                 ;; table. A test's temporary index stands in for the real ones.
                 (when-let [{:keys [active pending]} (when-not *mocking-tables* (database-indexes))]
                   (when (or active pending)
                     (sync-tracking-atoms!)
                     ;; the state is fresh now, so the reads that follow need not sync it again
                     (let [{:keys [active pending]} (swap-tracked! #(assoc % :next-sync-at (+ (now) sync-tracking-period)))]
                       (or active pending))))))))

(defn has-active-table?
  "Whether there is an active index table of the worktree this thread works in.
  When none is tracked, this reads the database first, since another node may have activated one since the last sync."
  []
  (boolean (or (when (:active (tracked))
                 (active-table))
               ;; as in [[tracks-a-table?]], without the slot lock unless there is one
               (when (and (not *mocking-tables*) (:active (database-indexes)))
                 (:active (sync-tracking-atoms!))))))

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

(def ^:private late-init-retry-ns
  "How long after a late initialization ends this process waits before it starts another."
  (long (* 5 1e9)))

(defn- request-late-init!
  "Sync the tracking state in the background, and build the default worktree's index if the sync finds none, unless
  another build holds its lease. Does nothing while this process is already trying, or within [[late-init-retry-ns]] of
  its last attempt."
  []
  (let [coordinate (search.lease/coordinates :search.engine/appdb)
        key        [(mdb/unique-identifier) coordinate]
        ;; A nil retry time marks an attempt still running.
        waiting?   (fn [now-ns [_ retry-at]] (or (nil? retry-at) (> retry-at now-ns)))]
    ;; A lease cannot be acquired inside a transaction, and a future inherits the caller's. Claim the attempt after the
    ;; commit too, or a rollback would leave it marked as running.
    (mdb/do-after-commit
     (fn []
       (let [now-ns   (now)
             [before] (mc/swap-vals! late-initializations
                                     (fn [attempts]
                                       (let [recent (into {} (filter #(waiting? now-ns %)) attempts)]
                                         (if (contains? recent key)
                                           recent
                                           (assoc recent key nil)))))]
         (when-not (some->> (find before key) (waiting? now-ns))
           (future
             (try
               ;; The future keeps this thread's scope, which may be every worktree. The indexes it builds hold only the
               ;; default worktree's rows, as in [[metabase.search.core/init-index!]].
               (mdb/with-default-worktree-scope
                 (when-not (:active (sync-tracking-atoms!))
                   (log/warn "Triggering a late initialization of the appdb search index.")
                   (search.lease/do-with-lease coordinate
                                               #(search.engine/init! :search.engine/appdb {:force-reset? false})
                                               {:wait? false})))
               (catch Exception e
                 (log/error e "The late initialization of the appdb search index failed"))
               (finally
                 (mc/swap! late-initializations assoc key (+ (now) late-init-retry-ns)))))))))))

(defn- index-not-found!
  "Throw because no search index can serve queries. `index-state` is the tracking state before the last sync, and
  `cause` is the query failure that showed the index was gone, if any. In prod, also request a build of the index,
  which starts none while one runs or soon after one ended."
  [index-state cause]
  (let [forced-init? (when config/is-prod?
                       (if (mdb/non-default-worktree?)
                         ;; A worktree's index becomes active only once it is complete, which a late initialization
                         ;; does not wait for. No build starts while one runs, or soon after one failed.
                         (some? (search.worktree/request-index-build!))
                         (do
                           (request-late-init!)
                           true)))]
    (throw (ex-info "Search Index not found."
                    {:search/index-not-found? true
                     :search-engine           :search.engine/appdb
                     :db-type                 (mdb/db-type)
                     :version                 (index-version)
                     :lang_code               (i18n/site-locale-string)
                     :forced-init?            (boolean forced-init?)
                     :index-state-before      index-state
                     :index-state-after       (tracked)}
                    cause))))

(defn- synced-active-table!
  "The active table after a sync of the tracking state. Throws [[index-not-found!]] with `cause` when there is none."
  [cause]
  (let [index-state (tracked)]
    (or (:active (sync-tracking-atoms!))
        (index-not-found! index-state cause))))

(defn- untracked-in-prod?
  "Whether this is a production node that tracks no active table of the default worktree."
  []
  (and config/is-prod? (not (mdb/non-default-worktree?)) (nil? (:active (tracked)))))

(defn queryable-table
  "The table that a search should query, or nil when there is none.
  This is [[active-table]], except that a production node which tracks none reads its name from the metadata. That read
  does not wait for the tracking lock, which a builder can hold across DDL and ANALYZE. The sync that needs the lock
  runs in the background."
  []
  (if (untracked-in-prod?)
    (when-let [table (when-not *mocking-tables* (:active (database-indexes)))]
      (request-late-init!)
      table)
    (active-table)))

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

  The table is the [[current-active-table]]. When there is none, or it is gone, this syncs the tracking state and uses
  the table that the sync finds. In prod, a node that tracks no table does not wait for that sync when there is none.
  When there is no index, it throws an ex-info with `:search/index-not-found?` in its ex-data.

  Inside a transaction, each call of `f` runs in its own savepoint on PostgreSQL, so a query of a missing table does not
  abort the caller's transaction before the sync and the retry."
  [f]
  (let [table (or (current-active-table)
                  (when (untracked-in-prod?)
                    (index-not-found! (tracked) nil))
                  (u/prog1 (synced-active-table! nil)
                    (log/warn "The appdb search index was found only after a sync of the tracking state.")))]
    (try
      (isolate-read #(f table))
      (catch Exception e
        ;; A worktree's search also queries the default worktree's index. When that one is missing, this one is not
        ;; stale, and a sync could wait for the builder.
        (when (:search/index-not-found? (ex-data e))
          (throw e))
        ;; Rule out the error coming from stale index metadata. The sync keeps only tables that exist.
        (let [index-state (tracked)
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
  Does neither while the caller holds a transaction, leaving both to a later sweep."
  []
  (when-not *mocking-tables*
    (try
      ;; Both steps run on their own DDL connection and commit there, so inside a caller's transaction they would
      ;; outlive its rollback on every database.
      (if (mdb/in-transaction?)
        (log/debug "Deferring the search index sweep while the caller holds a transaction")
        (do
          (search.lease/do-with-ddl-connection
           #(search.db/delete-unused-index-metadata! % (index-coordinate) unused-index-grace-millis))
          (drop-orphan-indexes!)))
      (catch Exception e
        (log/warnf "Failed to clean up obsolete indexes: %s" (ex-message e))))))

(defn- do-with-metadata-connection
  "Call `thunk` with the connection that writes the metadata of an index table.
  The default worktree's is a fenced connection of its own, since its tables are created on one and must outlive a
  caller's transaction. A worktree's build holds the cluster build lock rather than a lease, and its metadata names a
  worktree that a caller's transaction may not have committed, so it writes on the connection of the caller."
  [thunk]
  (if (mdb/non-default-worktree?)
    (t2/with-transaction [conn]
      (thunk conn))
    (search.lease/do-with-ddl-connection thunk)))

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
  (with-index-worktree-scope
    (mc/with-slot-lock indexes-component
      (cond
        *mocking-tables*
        ;; In a test where the tracked index state is the source of truth, create a new table if necessary.
        (or (pending-table)
            (let [table-name (gen-table-name)]
              (create-table! table-name)
              (swap-tracked! #(assoc % :pending table-name))
              table-name))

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
                (when (do-with-metadata-connection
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
                  pending))))))))

(defn discard-pending!
  "Drop the pending index of the worktree whose indexes this thread uses, and its metadata, so that the next
  [[maybe-create-pending!]] creates an empty one. Also drops the metadata of a pending index whose table is missing,
  which would otherwise keep [[maybe-create-pending!]] from creating one until it expires."
  []
  (with-index-worktree-scope
    (mc/with-slot-lock indexes-component
      (let [state (if *mocking-tables* (tracked) (sync-tracking-atoms!))]
        ;; as a crash between inserting a pending index's metadata and creating its table leaves it
        (when-let [orphan (:pending/not-found state)]
          (log/warnf "Discarding the metadata of pending index %s, whose table is missing" orphan)
          (do-with-metadata-connection
           #(search-index-metadata/delete-non-active-index! % :appdb (index-version) orphan))
          (swap-tracked! #(dissoc % :pending/not-found))))
      (when-let [table-name (:pending (tracked))]
        (log/infof "Discarding pending index %s" table-name)
        (when-not *mocking-tables*
          (do-with-metadata-connection
           #(search-index-metadata/delete-non-active-index! % :appdb (index-version) table-name)))
        (swap-tracked! #(assoc % :pending nil))
        ;; Without its metadata, a sweep outside the caller's transaction drops it, as [[delete-obsolete-tables!]] does.
        (when-not (mdb/in-transaction?)
          (drop-table! table-name))))))

(defn analyze-table!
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

(mu/defn active-index-complete? :- :boolean
  "Whether the current active index has a recorded successful population."
  []
  (or *mocking-tables*
      (some? (search.db/active-index-completion (index-coordinate)))))

(defn reusable?
  "Whether there is an active index that exists and is fully populated, so an initialization can keep it.
  Syncs the tracking state first, since another node may have replaced the index since the last sync."
  []
  (with-index-worktree-scope
    (when-not *mocking-tables*
      ;; Syncing under an obsolete locale would track the old locale's tables for the whole process. Hold the lock for
      ;; the check too, so a rebuild for a new locale cannot publish its tables in between.
      (mc/with-slot-lock indexes-component
        (search.lease/assert-coordinate-current!)
        (sync-tracking-atoms!)))
    (and (exists? (active-table))
         (active-index-complete?))))

(mu/defn- update-active-destination! :- :boolean
  "Call `update!` with a connection that holds the lease and `rebuild`. Returns true.
  Throws a `::destination-replaced` error, and rolls back, unless it updated the one row of the active table."
  [update! :- fn?
   rebuild :- ::search.schema/rebuild-context]
  (if *mocking-tables*
    true
    (search.lease/do-with-mutation-connection
     (fn [conn]
       (when-not (= 1 (update! conn rebuild))
         (throw (ex-info "Rebuild destination is no longer active" {:rebuild rebuild, :type ::destination-replaced})))
       true))))

(mu/defn invalidate-completion! :- :boolean
  "Clear the completion time of the active table of `rebuild`, before its rows change.
  Throws a `::destination-replaced` error when the table is no longer active."
  [rebuild :- ::search.schema/rebuild-context]
  (update-active-destination! search.db/invalidate-active-completion! rebuild))

(mu/defn complete-rebuild! :- :boolean
  "Record that the active table of `rebuild` is fully populated.
  Throws a `::destination-replaced` error when the table is no longer active."
  [rebuild :- ::search.schema/rebuild-context]
  (update-active-destination! search.db/record-active-completion! rebuild))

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
    (with-index-worktree-scope
      (mc/with-slot-lock indexes-component
        (when (and expected-table
                   (not= expected-table (:pending (if *mocking-tables* (tracked) (sync-tracking-atoms!)))))
          (throw (ex-info "Pending index was replaced before it could be activated"
                          {:type ::pending-replaced, :pending expected-table})))
        (if *mocking-tables*
          ;; The tracked index state is the only source of truth, we must not update the metadata.
          (boolean
           (when-let [pending (:pending (tracked))]
             (analyze-table! pending)
             (search.lease/assert-current!)
             (track-tables! {:active pending, :pending nil})
             true))
          ;; Ensure the metadata is updated and pruned.
          (let [pending (or expected-table (:pending (sync-tracking-atoms!)))
                ;; A rebuild outside the cluster lock can populate a young pending table whose creator then died, so
                ;; check its indexes here too. It stays pending until it counts as abandoned, and is then created again.
                pending (if (and pending (not (specialization/table-complete? pending)))
                          (do (log/warnf "Not activating pending index %s: it is missing indexes" pending)
                              nil)
                          pending)]
            (log/infof "Activating pending index %s" pending)
            (when pending
              (analyze-table! pending)
              (let [active (do-with-metadata-connection
                            (fn [conn]
                              (let [active (some-> (search-index-metadata/activate-named-pending!
                                                    conn :appdb (index-version) pending)
                                                   keyword)]
                                ;; Roll back rather than activate a table with no completion time.
                                (when (and rebuild
                                           (= active pending)
                                           (not= 1 (search.db/record-active-completion! conn rebuild)))
                                  (throw (ex-info "Could not record the completion of the search rebuild"
                                                  {:rebuild rebuild, :type ::destination-replaced})))
                                active)))]
                (when-not (= active pending)
                  ;; Another process replaced or retired our pending metadata between the sync and the fenced
                  ;; transaction; the table we built is left for orphan cleanup.
                  (sync-tracking-atoms!)
                  (throw (ex-info "Pending index was replaced before it could be activated"
                                  {:active active, :pending pending, :type ::destination-replaced})))
                (track-tables! {:active active, :pending nil})
                (log/infof "Activated pending index %s" active)))
            ;; Did *we* do a rotation?
            (boolean pending)))))))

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

(def ^:private max-fallback-title-bytes
  "The most title text to index after a vector overflow. The vector holds up to three copies of it, and PostgreSQL adds
  the parts of compound words, so this is far below the 1 MB limit."
  50000)

(defn- overflow-fallbacks
  "The reductions of `entity`'s text to try in turn when PostgreSQL rejects its text vectors as too large."
  [{:keys [name native_query] :as entity}]
  (let [limit #(string/limit-bytes (or % "") max-fallback-title-bytes)]
    (cond->> [{:kept "title"
               :text {:name            (limit name)
                      :searchable_text (limit (strip-junk-chars (search.ingestion/title-text entity)))}}]
      native_query (cons {:kept "text without its SQL", :text (select-keys entity [:name :searchable_text])}))))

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
        (merge (specialization/extra-entry-fields entity))
        ;; The entry holds only the vector expressions, so keep the text needed to build smaller ones.
        (vary-meta assoc ::overflow-fallbacks (overflow-fallbacks entity)))))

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
    (tracked)
    (let [{:keys [active pending] :as tables} (update-vals (mdb/with-worktree-scope (index-worktree-id)
                                                             (search-index-metadata/indexes conn :appdb (index-version)))
                                                           keyword)]
      ;; A lease reserves the pending name before creating its table. Its rebuild scans after that table exists.
      ;; An active row can outlive its table, and a write to it would throw before the pending table got the batch.
      (cond-> tables
        (and active (not (exists? conn active)))   (dissoc :active)
        (and pending (not (exists? conn pending))) (dissoc :pending)))))

(defn- upsert-entries!
  "Isolate a PostgreSQL vector overflow by halving the batch. Retry only the offending row with less text."
  [conn table write-batch! entries]
  ;; PostgreSQL aborts the transaction on failure. Roll back each attempt before retrying on the same connection.
  (let [write! (fn [rows]
                 (t2.conn/do-with-transaction
                  conn {}
                  (fn [_] (write-batch! conn table rows))))]
    (try
      (write! entries)
      (catch Exception e
        (when-not (and (= :postgres (mdb/db-type))
                       (sql-errors/program-limit-exceeded? e)
                       (some #(str/includes? (or (ex-message %) "") "tsvector")
                             (take-while some? (iterate ex-cause e))))
          (throw e))
        (if (next entries)
          (let [[left right] (split-at (quot (count entries) 2) entries)]
            ;; Without this transaction, a failure in the right half would leave the left half's rows.
            (t2.conn/do-with-transaction
             conn {}
             (fn [_]
               (upsert-entries! conn table write-batch! left)
               (upsert-entries! conn table write-batch! right))))
          (let [{:keys [model model_id] :as entry} (first entries)
                [{:keys [kept text]} & fallbacks]  (::overflow-fallbacks (meta entry))]
            (when-not text
              (throw e))
            (log/warnf "The PostgreSQL text vector of %s %s is too large. Indexing only its %s." model model_id kept)
            (upsert-entries! conn table write-batch!
                             [(-> (merge entry (specialization/extra-entry-fields text))
                                  (vary-meta assoc ::overflow-fallbacks fallbacks))])))))))

(defn- safe-batch-upsert!
  "Upsert a batch into `table-name` with `write-batch!`, calling `refresh-table-name!` once if that table is missing.

  Returns the table name written, or nil if no table is tracked or the batch is skipped.
  Throws when the tracked table is missing and the refresh names the same table, when the retry hits a missing
  table again, and on interruption.
  Strict rebuild population propagates every failure; otherwise other failures are logged and the batch is skipped."
  [conn table-type table-name refresh-table-name! write-batch! entries]
  (when table-name
    (let [upsert! (fn [t]
                    (upsert-entries! conn t write-batch! entries)
                    t)]
      (try
        (upsert! table-name)
        (catch Exception e
          (search.ingestion/rethrow-interruption! e)
          (when (true? search.ingestion/*fail-on-error*)
            (throw e))
          ;; If the failure is a legitimately non-existent table, refresh tracking and retry once.
          (if (and (sql-errors/table-not-found? e) (not (exists? conn table-name)))
            (when-let [refreshed-table-name (refresh-table-name!)]
              (if (= table-name refreshed-table-name)
                (throw (ex-info "Currently tracked index does not exist" {:table-name table-name} e))
                (try
                  (upsert! refreshed-table-name)
                  (catch Exception e2
                    (search.ingestion/rethrow-interruption! e2)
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
  (swap-tracked! #(cond-> % (= table (get % status)) (assoc status nil))))

(defn- missing-doc-ids
  "Those of `model`'s `ids` it no longer produces a document for, checked on the current connection."
  [model ids]
  (remove (search.ingestion/present-doc-ids model ids) ids))

(defn- attempt-cleanup
  "Call `thunk`, one search model's part of a rebuild's cleanup of `table`.
  Strict rebuild population propagates a failure. Otherwise it is logged, and this returns nil, which leaves that
  model's rows as written. An interrupt always stops the rebuild, also one that a JDBC error wraps."
  [model table thunk]
  (try
    (thunk)
    (catch Exception e
      (search.ingestion/rethrow-interruption! e)
      (when (true? search.ingestion/*fail-on-error*)
        (throw e))
      (log/warnf "Could not remove deleted %s documents from search index table %s: %s" model table (ex-message e))
      nil)))

(defn- remove-deleted-documents!
  "Delete the rows that the batch stamped `stamp` wrote to `table` for the `deleted` ids, by search model.
  A row with any other time came from an incremental write, which may have seen the document exist again.
  Each model's cleanup runs in a savepoint of its own."
  [conn table stamp deleted]
  (doseq [[model ids] deleted]
    (attempt-cleanup
     model table
     (fn []
       (t2.conn/do-with-transaction
        conn {}
        (fn [_]
          (specialization/delete-rows! conn table model (mapv str ids) [:= :updated_at stamp])))))))

(defn- rebuild-batch-upsert!
  "Write a rebuild's `entries` to `table` on `conn`, leaving a row written at or after `since`.
  Returns the table written, or nil if the batch was skipped, the `stamp` given to the rows it wrote, and the
  `[model model_id]` keys of the rows it `left`."
  [conn table since entries]
  ;; One time for the whole batch tells its rows apart from those it left.
  (let [stamp   (search.db/current-timestamp conn)
        entries (map #(assoc % :updated_at stamp) entries)
        written (safe-batch-upsert! conn :pending table (constantly table)
                                    #(specialization/batch-upsert-unless-newer! %1 %2 %3 since)
                                    entries)]
    {:written written
     :stamp   stamp
     :left    (when written
                (search.db/index-keys conn written entries [:<> :updated_at stamp]))}))

(defn- reread-left-rows!
  "Queue the documents behind `left`, the `[model model_id]` keys of rows a rebuild batch left, to be read again."
  [left]
  ;; A row a rebuild left may come from a write that read its document before the rebuild did, so only a fresh read
  ;; settles which version is current. Without an ingestion worker this runs here, so the batch must have committed
  ;; and released the lease row.
  (when (seq left)
    (search.ingestion/ingest-maybe-async!
     ;; The index holds ids as strings. A compound id stays one, and the selector splits it into its columns.
     (for [[model ids] (u/group-by first #(or (parse-long (second %)) (second %)) left)]
       (search.ingestion/reconcile model ids)))))

(defn- batch-update!
  "Create the given search index entries in bulk.
  Commits after each batch.

  A full reindex passes the `reindex-table` captured by [[index-docs!]] and writes only there, leaving any row an
  incremental update wrote at or after `since`, and queuing its document to be read again. Once the batch has
  committed, it also removes the rows it wrote for documents that have been deleted since the rebuild read them.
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
        ;; The batch joins a caller's transaction only in a forced-synchronous run without a lease.
        joined?     (and (not leased?) search.ingestion/*force-sync* (mdb/in-transaction?))
        rebuilt     (volatile! nil)
        do-writes   (fn [conn]
                      ;; Outside a leased rebuild this is a cheap no-op. During all rebuild modes (including in-place
                      ;; and force-sync) it stops a stale owner at the next batch boundary.
                      (search.lease/throw-if-lost!)
                      (let [entries (map document->entry documents)
                            updated (if reindexing?
                                      (:written (vreset! rebuilt
                                                         (rebuild-batch-upsert! conn reindex-table since entries)))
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
            (with-check-connection [thunk]
              (if joined?
                ;; Only the caller's connection sees the batch's documents.
                (t2/with-connection [_conn]
                  (thunk))
                ;; The batch has committed, so any connection sees it. The ambient one may be the streaming reader's.
                (t2/with-connection [_conn (mdb/app-db)]
                  (thunk))))]
      (u/prog1 (with-write-connection do-writes)
        (when-let [{:keys [stamp left]} (when (:written @rebuilt) @rebuilt)]
          ;; The lease or the deadline can run out while the batch commits.
          (search.lease/throw-if-lost!)
          ;; A document deleted after the rebuild read it may have had its row removed before this batch wrote it
          ;; back. Its delete committed before that removal, so a check after this batch commits sees it.
          ;; Deletions are rare, so check without a write transaction, and take one only to delete.
          (let [deleted (with-check-connection
                          (fn []
                            (u/for-map [[model ids] (u/group-by :model :id documents)
                                        :let  [check   #(not-empty (missing-doc-ids model ids))
                                               ;; Isolate the query, so that a failure leaves a caller's transaction
                                               ;; usable.
                                               missing (attempt-cleanup model reindex-table
                                                                        #(if joined? (isolate-read check) (check)))]
                                        :when missing]
                              [model missing])))]
            (when (seq deleted)
              (with-write-connection #(remove-deleted-documents! % reindex-table stamp deleted))))
          (with-check-connection #(reread-left-rows! left)))))))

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

(defn- document-rejected?
  "Whether `e` says that the app DB can never store a document, as when its text makes a `tsvector` over the limit of
  PostgreSQL, rather than that the write failed for a reason a retry could outlast."
  [e]
  (or (= ::specialization/document-rejected (:type (ex-data e)))
      (sql-errors/row-rejected? e)
      (sql-errors/program-limit-exceeded? e)))

(defn- strict-batch-update!
  "Write `documents` to `reindex-table`, propagating failures whatever policy the documents are built under.
  When the app DB rejects the batch, write each document alone and leave out those it rejects, adding their number to
  the volatile `rejected`. One of them would otherwise abort this build and every later one."
  [reindex-table since documents rejected]
  (binding [search.ingestion/*fail-on-error* true]
    (try
      (batch-update! reindex-table since documents)
      (catch Exception e
        (when-not (document-rejected? e)
          (throw e))
        (transduce (keep (fn [{:keys [model id] :as document}]
                           (try
                             (batch-update! reindex-table since [document])
                             (catch Exception e
                               (when-not (document-rejected? e)
                                 (throw e))
                               (vswap! rejected inc)
                               (log/warnf "Skipping search document %s %s, which the app DB rejected: %s"
                                          model id (ex-message e))))))
                   (partial merge-with +)
                   documents)))))

(defn- assert-few-left-out!
  "Throw when a rebuild left out more documents than it may, so it does not replace a fuller index.
  `built` counts the documents that were built, including the `rejected` ones. `build-failures` counts the others."
  [built rejected build-failures]
  (let [total (+ built build-failures)]
    (when (> (+ rejected build-failures) (search.ingestion/rebuild-failures-allowed total))
      (throw (ex-info (format "Search rebuild left out too many of %d documents: %d failed to build and the app DB rejected %d"
                              total build-failures rejected)
                      {:documents total, :failures build-failures, :rejected rejected})))))

(mu/defn index-docs! :- [:maybe [:map-of :string :int]]
  "Indexes the documents. The context should be :search/updating or :search/reindexing.
   Context should be :search/updating or :search/reindexing to help control how to manage the updates.
   `build-failures` is a volatile with the number of documents that failed to build, once `document-reducible` is
   reduced. A rebuild counts them with the documents the app DB rejects."
  ([context :- :keyword, document-reducible :- ::search.schema/document-source]
   (index-docs! context document-reducible nil))
  ([context :- :keyword, document-reducible :- ::search.schema/document-source
    rebuild :- [:maybe ::search.schema/rebuild-context]]
   (index-docs! context document-reducible rebuild (volatile! 0)))
  ([context :- :keyword, document-reducible :- ::search.schema/document-source
    rebuild :- [:maybe ::search.schema/rebuild-context]
    build-failures :- (ms/InstanceOfClass clojure.lang.Volatile)]
   (tracing/with-span :search "search.appdb.index-docs" {:search/context (name context)}
     (let [worktree-build? (and (= :search/reindexing context) (mdb/non-default-worktree?))
           reindexing?     (and (= :search/reindexing context) (not search.ingestion/*force-sync*))
           ;; Capture the destination table once for the whole reindex. A rebuild passes its own; the fallback is for
           ;; callers without one.
           ;; Resolving it per batch is unsafe: a concurrent TTL resync can transiently blank :pending, which would
           ;; redirect writes to the live active table mid-rebuild and silently drop documents from the new index.
           reindex-table   (cond
                             (:table rebuild) (:table rebuild)
                             worktree-build?  (or (pending-table)
                                                  (throw (ex-info "Missing pending worktree search index"
                                                                  {:worktree-id (mdb/worktree-id)})))
                             reindexing?      (or (pending-table) (active-table)))
           ;; Without the time from before the table existed, use one from before the first document is read. An
           ;; incremental write whose statement ran earlier, and commits later, then loses to the rebuild's copy.
           since           (or (:since rebuild) (when reindex-table (search.db/current-timestamp)))
           strict?         (true? search.ingestion/*fail-on-error*)
           built           (volatile! 0)
           rejected        (volatile! 0)]
       (u/prog1 (transduce (comp (partition-all insert-batch-size)
                                 (map (fn [batch]
                                        (vswap! built + (count batch))
                                        ;; A worktree with no index answers searches with a 503. Its build fails on
                                        ;; a lost write, which a retry can fix, but leaves out any number of
                                        ;; rejected documents, which would fail every retry too.
                                        (if (or strict? worktree-build?)
                                          (strict-batch-update! reindex-table since batch rejected)
                                          (batch-update! reindex-table since batch)))))
                           (partial merge-with +)
                           {}
                           document-reducible)
         (when strict?
           (assert-few-left-out! @built @rejected @build-failures)))))))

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
                                           #(specialization/delete-rows! conn table-name search-model ids))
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
  (with-index-worktree-scope
    (log/infof "Resetting appdb index for version %s, active table: %s" (index-version)
               (pr-str (active-table)))
    (letfn [(reset-logic []
              ;; A leased reset atomically replaces pending metadata in maybe-create-pending!. Do not let a stale owner
              ;; pre-delete a replacement owner's metadata or clear the process-wide tracking state.
              (when-let [table-name (and (not (search.lease/leased?)) (pending-table))]
                (when-not *mocking-tables*
                  (let [deleted (do-with-metadata-connection
                                 #(search-index-metadata/delete-non-active-index! % :appdb (index-version) table-name))]
                    (when (pos? deleted)
                      (log/infof "Deleted %d non-active metadata rows for index %s" deleted table-name))))
                (swap-tracked! #(assoc % :pending nil)))
              (maybe-create-pending!)
              (activate-table!))]
      (if (or search.ingestion/*force-sync* (search.lease/leased?))
        (reset-logic)
        ;; Creates and tracks tables with a unique transaction so the empty tables are available to other threads
        ;; even while the initial startup and data load may be happening
        (t2/with-connection [_ (mdb/data-source)]
          (reset-logic))))))

(defn ensure-ready!
  "Ensure the index is ready to be populated. Return false if it was already ready."
  [& {:keys [force-reset?]}]
  ;; Be extra careful against races on initializing the setting
  (with-index-worktree-scope
    (mc/with-slot-lock indexes-component
      (when-not *mocking-tables*
        ;; Syncing under an obsolete locale would track the old locale's tables for the whole process.
        (search.lease/assert-coordinate-current!)
        ;; A rebuild then writes to the active table, and checks the metadata says it is still active.
        ;; The tracked state can lag the metadata for minutes, so read the metadata.
        (sync-tracking-atoms!))
      (when (or force-reset? (not (exists? (active-table))))
        (reset-index!)))))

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
        (mc/with-bindings {indexes-component {(index-worktree-id) {:active table-name}}}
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

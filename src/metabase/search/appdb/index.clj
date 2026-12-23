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
   [metabase.search.models.search-index-metadata :as search-index-metadata]
   [metabase.search.spec :as search.spec]
   [metabase.search.worktree :as search.worktree]
   [metabase.tracing.core :as tracing]
   [metabase.util :as u]
   [metabase.util.i18n :as i18n]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.string :as string]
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

(declare exists?)

(defn- database-indexes
  "The index tables of the worktree whose indexes this thread uses that the database metadata names, by status.
  A table missing from the database is keyed `:<status>/not-found`."
  []
  ;; read only the metadata of that worktree, also for a thread that works in every worktree
  (u/for-map [[status table-name] (mdb/with-worktree-scope (index-worktree-id)
                                    (search-index-metadata/indexes :appdb (search.spec/index-version-hash)))]
    (if (exists? table-name)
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

(defn- sync-tracking-atoms-if-stale! []
  (when-not *mocking-tables*
    (let [now-ns (now)]
      ;; A write waits for the slot lock, so a fresh state is read without one.
      (when (and (stale? now-ns (tracked))
                 (claim-sync! now-ns))
        (sync-tracking-atoms!)))))

(defn active-table
  "The table against which we should currently make search queries."
  []
  (sync-tracking-atoms-if-stale!)
  (:active (tracked)))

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
  [table]
  (when table
    (search.db/table-exists? (table-name table))))

(defn- index-not-found!
  "Throw because no search index can serve queries. `index-state` is the tracking state before the last sync, and
  `cause` is the query failure that showed the index was gone, if any. In prod, also start to build the index."
  [index-state cause]
  (let [forced-init? (when config/is-prod?
                       (if (mdb/non-default-worktree?)
                         ;; A worktree's index becomes active only once it is complete, which a late initialization
                         ;; does not wait for. No build starts while one runs, or soon after one failed.
                         (some? (search.worktree/request-index-build!))
                         (do
                           (log/warn "Triggering a late initialization of the appdb search index.")
                           (future
                             (try
                               ;; The future keeps this thread's scope, which may be every worktree. The indexes it builds
                               ;; hold only the default worktree's rows, as in [[metabase.search.core/init-index!]].
                               (mdb/with-default-worktree-scope
                                 (search.engine/init! :search.engine/appdb {:force-reset? false}))
                               (catch Exception e
                                 (log/error e "The late initialization of the appdb search index failed"))))
                           true)))]
    (throw (ex-info "Search Index not found."
                    {:search/index-not-found? true
                     :search-engine           :search.engine/appdb
                     :db-type                 (mdb/db-type)
                     :version                 (search.spec/index-version-hash)
                     :lang_code               (i18n/site-locale-string)
                     :forced-init?            (boolean forced-init?)
                     :index-state-before      index-state
                     :index-state-after       (tracked)
                     ;; the same worktree as the tracking state, also for a thread that works in every worktree
                     :index-metadata          (mdb/with-worktree-scope (index-worktree-id)
                                                (search.db/index-metadata-for-engine :appdb))}
                    cause))))

(defn- synced-active-table!
  "The active table after a sync of the tracking state. Throws [[index-not-found!]] with `cause` when there is none."
  [cause]
  (let [index-state (tracked)]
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
  (let [table (or (active-table)
                  (u/prog1 (synced-active-table! nil)
                    (log/warn "The appdb search index was found only after a sync of the tracking state.")))]
    (try
      (isolate-read #(f table))
      (catch Exception e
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
     (search.db/drop-search-index-table-if-exists! (keyword (table-name table))))))

(defn- orphan-indexes []
  (map (comp keyword u/lower-case-en :table_name)
       (search.db/orphan-index-table-names)))

(defn- drop-orphan-index!
  "Drop the orphan index `table`, returning it, or nil if the drop failed.
  A failed drop is logged and never propagates."
  [table]
  (try
    (search.db/drop-search-index-table! table)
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

(defn- ddl-commits-caller-transaction?
  "Whether dropping a table here would commit the transaction the caller is holding."
  []
  ;; Dropping a table is DDL, which h2 and mysql commit implicitly.
  ;; Postgres keeps DDL inside the transaction, where it does no harm.
  (and (mdb/in-transaction?) (contains? #{:h2 :mysql} (mdb/db-type))))

(defn delete-obsolete-tables!
  "Prune obsolete index metadata, then drop the index tables that leaves unreferenced.
  Best effort: failures are logged and never propagate.
  Does nothing while mocking tables, where the pending table lives in the tracked index state with no metadata row.
  Skips the drops when they would commit the caller's transaction, leaving those tables to a later sweep."
  []
  (when-not *mocking-tables*
    (try
      ;; Delete metadata around indexes that are no longer needed.
      (search-index-metadata/delete-obsolete! (search.spec/index-version-hash))
      ;; Drop any indexes that are no longer referenced.
      ;; A sweep outside the caller's transaction gets the rest.
      (if (ddl-commits-caller-transaction?)
        (log/debug "Deferring orphan index drops: dropping here would commit the caller's transaction")
        (drop-orphan-indexes!))
      (catch Exception e
        (log/warnf "Failed to clean up obsolete indexes: %s" (ex-message e))))))

(defn create-table!
  "Create an index table with the given name. Should fail if it already exists."
  [table-name]
  ;; Create with a separate transaction so that postgresql will complete the index creations before returning,
  ;; even when already running in a transaction
  (t2/with-transaction [_ (mdb/app-db)]
    (specialization/with-table-creation-settings #(search.db/create-search-index-table! table-name))))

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

(defn- discard-missing!
  "Delete the metadata of the pending index `table-name`, whose table is gone, once the row is old enough.
  The row holds its worktree's only pending slot, so until it is deleted no new pending index can be created there."
  [table-name]
  (when (pos? (search-index-metadata/delete-pending-without-table! table-name))
    (log/warnf "Deleted the metadata of pending index %s, which has no table, to create it again" table-name)))

(defn maybe-create-pending!
  "Create a search index table if one doesn't exist. Record and return the name of the table, regardless."
  []
  (with-index-worktree-scope
    (mc/with-slot-lock indexes-component
      (if *mocking-tables*
        ;; In a test where the tracked index state is the source of truth, create a new table if necessary.
        (or (pending-table)
            (let [table-name (gen-table-name)]
              (create-table! table-name)
              (swap-tracked! #(assoc % :pending table-name))
              table-name))
        ;; The database is the source of truth
        (let [indexes (sync-tracking-atoms!)
              pending (some-> (:pending indexes) discard-abandoned!)]
          ;; A crash or a cancelled statement after inserting a pending row and before creating its table orphans
          ;; the row. A young row may belong to a node that is creating its table now, so only an old row is deleted.
          (some-> (:pending/not-found indexes) discard-missing!)
          (or pending
              (let [table-name (gen-table-name)]
                (log/infof "Creating pending index %s for lang %s" table-name (i18n/site-locale-string))
                ;; We may fail to insert a new metadata row if we lose a race with another instance.
                (when (search-index-metadata/create-pending! :appdb (search.spec/index-version-hash) table-name)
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
          (search-index-metadata/delete-non-active-index! :appdb (search.spec/index-version-hash) orphan)
          (swap-tracked! #(dissoc % :pending/not-found))))
      (when-let [table-name (:pending (tracked))]
        (log/infof "Discarding pending index %s" table-name)
        (when-not *mocking-tables*
          (search-index-metadata/delete-non-active-index! :appdb (search.spec/index-version-hash) table-name))
        (swap-tracked! #(assoc % :pending nil))
        ;; Without its metadata, a sweep outside the caller's transaction drops it, as [[delete-obsolete-tables!]] does.
        (when-not (ddl-commits-caller-transaction?)
          (drop-table! table-name))))))

(defn- analyze-table!
  "Refresh the table's statistics so size estimates are accurate as soon as it becomes active.
  Best-effort: a failure here must never block activation."
  [table-name]
  (try
    (specialization/analyze-table! table-name)
    (catch Exception e
      (log/warnf "Failed to analyze index table %s: %s" table-name (ex-message e)))))

(defn activate-table!
  "Make the pending index active if it exists. Returns true if it did so."
  []
  (with-index-worktree-scope
    (mc/with-slot-lock indexes-component
      (if *mocking-tables*
        ;; The tracked index state is the only source of truth, we must not update the metadata.
        (boolean
         (when-let [pending (:pending (tracked))]
           (analyze-table! pending)
           (track-tables! {:pending nil, :active pending})
           true))
        ;; Ensure the metadata is updated and pruned.
        (let [{:keys [pending]} (sync-tracking-atoms!)
              ;; A rebuild outside the cluster lock can populate a young pending table whose creator then died, so
              ;; check its indexes here too. It stays pending until it counts as abandoned, and is then created again.
              pending           (if (and pending (not (specialization/table-complete? pending)))
                                  (do (log/warnf "Not activating pending index %s: it is missing indexes" pending)
                                      nil)
                                  pending)]
          (log/infof "Activating pending index %s" pending)
          (when pending
            (analyze-table! pending)
            (let [active (keyword (search-index-metadata/active-pending! :appdb (search.spec/index-version-hash)))]
              (track-tables! {:pending nil, :active active})
              (log/infof "Activated pending index %s" active)))
          ;; Clean up while we're here
          ;; TODO (Chris 2026-11-13) -- This runs with the slot lock held, which a reader that syncs then waits for.
          ;; It could run once the lock is released, as the reindex's own call does.
          (delete-obsolete-tables!)
          ;; Did *we* do a rotation?
          (boolean pending))))))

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
        (assoc :updated_at [:now])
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

(defn- safe-batch-upsert!
  "Upsert a batch into the tracked table, refreshing stale tracking once when the table turns out to be missing.

  Returns the table name written, or nil if no table is tracked or the batch is skipped.
  Throws when the tracked table is missing and the refresh names the same table, when the retry hits a missing
  table again, and on interruption.
  Any other failure is logged and the batch is skipped, or rethrown when `rethrow?` is set."
  [table-type table-name-fn entries & {:keys [rethrow?]}]
  (when-let [table-name (table-name-fn)]
    (let [upsert! (fn [t]
                    (isolate-write! #(specialization/batch-upsert! t entries))
                    t)]
      (try
        (upsert! table-name)
        (catch InterruptedException ie
          (.interrupt (Thread/currentThread))
          (throw ie))
        (catch Exception e
          ;; If the failure is a legitimately non-existent table, refresh tracking and retry once.
          (if (and (sql-errors/table-not-found? e) (not (exists? table-name)))
            (when-let [refreshed-table-name (do (sync-tracking-atoms!) (table-name-fn))]
              (if (= table-name refreshed-table-name)
                (throw (ex-info "Currently tracked index does not exist" {:table-name table-name} e))
                (try
                  (upsert! refreshed-table-name)
                  (catch InterruptedException ie
                    (.interrupt (Thread/currentThread))
                    (throw ie))
                  (catch Exception e2
                    (cond
                      (sql-errors/table-not-found? e2)
                      (throw (retry-upsert-ex table-type table-name refreshed-table-name e e2))

                      rethrow?
                      (throw e2)

                      :else
                      (do (analytics/inc! :metabase-search/appdb-index-batches-skipped {:table-type table-type})
                          (log/errorf "Error upserting search index batch into %s table %s after refresh; skipping batch and continuing: %s"
                                      (name table-type) refreshed-table-name (ex-message e2))
                          nil))))))
            (if rethrow?
              (throw e)
              ;; Any other failure - log and continue so reindex can still finish.
              (do (analytics/inc! :metabase-search/appdb-index-batches-skipped {:table-type table-type})
                  (log/errorf "Error upserting search index batch into %s table %s; skipping batch and continuing: %s"
                              (name table-type) table-name (ex-message e))
                  nil))))))))

(defn- stop-tracking!
  "Stop tracking `table` as the `status` index table.
  Leaves the state alone if another table has replaced it since the caller read it."
  [status table]
  (swap-tracked! #(cond-> % (= table (get % status)) (assoc status nil))))

(defn- batch-update!
  "Create the given search index entries in bulk. Commits after each batch.

  `reindex-table`, when non-nil, is the destination captured once at the start of a full reindex (see
  [[index-docs!]]) -- the pending table when a rebuild is staging one, otherwise the active table for an
  initial build. During a reindex we write ONLY to that captured table, so a concurrent resync that
  transiently blanks the tracked tables can't redirect writes elsewhere mid-rebuild. For incremental and
  in-place updates (`reindex-table` nil) we dual-write to the active and pending tables so an in-progress
  rebuild stays current.

  With `rethrow?`, a reindex write that fails throws rather than skipping the batch."
  [reindex-table documents & {:keys [rethrow?]}]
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

  ;; TODO (Chris 2026-11-13) -- An incremental write reads the active and pending tables one after the other.
  ;; So does `delete!`.
  ;; An activation between the two reads leaves the entries out of the table it made active, until they change again
  ;; or the next reindex.
  (let [reindexing? (some? reindex-table)
        commit?     (and reindexing? (not search.ingestion/*force-sync*))
        do-writes   (fn []
                      (let [entries (map document->entry documents)
                            updated (if reindexing?
                                      ;; Full reindex: write only to the table captured for the whole run, so a
                                      ;; transiently-blanked tracked table can't redirect writes into the live
                                      ;; active table (which would silently drop documents from the new index).
                                      (safe-batch-upsert! :pending (constantly reindex-table) entries :rethrow? rethrow?)
                                      ;; Incremental / in-place: dual-write so an in-progress rebuild stays
                                      ;; current. Either table may legitimately be absent.
                                      (let [active-updated  (safe-batch-upsert! :active active-table entries)
                                            pending-updated (safe-batch-upsert! :pending pending-table entries)]
                                        (or active-updated pending-updated)))]
                        (when updated
                          (u/prog1 (->> entries (map :model) frequencies)
                            (when commit?
                              (search.db/commit!))
                            (log/trace "indexed documents for " <>)))))]
    (if commit?
      ;; New connection used for performing the updates which commit periodically without impacting any outer transactions.
      (t2/with-connection [_conn (mdb/data-source)]
        (do-writes))
      (do-writes))))

(defn- document-rejected?
  "Whether a failed write of one document was about that document: the app DB rejected its data, or it was over a fixed
  limit, such as PostgreSQL's 1 MB `tsvector`."
  [e]
  (or (sql-errors/row-rejected? e)
      (sql-errors/program-limit-exceeded? e)))

(defn- worktree-batch-row-by-row!
  "Write each of `documents`, a batch that a worktree index build failed to write, into `reindex-table` on its own, and
  return the count of documents written in each model.
  A document the app DB rejects every time would otherwise fail every build of the worktree, leaving it with no index
  and its searches with a 503 that never ends.
  So the build skips a document whose write fails with an error about the document, as [[document-rejected?]] reads
  it, and logs it.
  Any other error, such as a lost connection or a deadlock, is not about the document, so it fails the build, which is
  retried."
  [reindex-table documents]
  (let [write!  (fn [doc]
                  (try
                    (batch-update! reindex-table [doc] :rethrow? true)
                    (catch Exception e
                      (when-not (document-rejected? e)
                        (throw e)))))
        results (mapv (juxt identity write!) documents)
        written (keep second results)
        skipped (into [] (comp (remove second) (map (comp (juxt :model :id) first))) results)]
    (when (seq skipped)
      (log/errorf "Left %d documents that the app DB rejected out of the search index of worktree %d: %s"
                  (count skipped) (mdb/worktree-id) skipped))
    (apply merge-with + written)))

(defn index-docs!
  "Indexes the documents. The context should be :search/updating or :search/reindexing.
   Context should be :search/updating or :search/reindexing to help control how to manage the updates"
  [context document-reducible]
  (tracing/with-span :search "search.appdb.index-docs" {:search/context (name context)}
    (let [worktree-build? (and (= :search/reindexing context) (mdb/non-default-worktree?))
          reindexing?     (and (= :search/reindexing context) (not search.ingestion/*force-sync*))
          ;; Capture the destination table ONCE for the whole reindex: the pending table when a rebuild is
          ;; staging one, otherwise the active table (initial creation populates the freshly-activated table
          ;; directly, with no pending). Resolving this per batch is unsafe -- a concurrent TTL resync of the
          ;; tracked tables can transiently blank :pending, which would otherwise flip the write target to the
          ;; live active table mid-rebuild and silently drop documents from the index we are about to activate.
          reindex-table   (cond
                            worktree-build? (or (pending-table)
                                                (throw (ex-info "Missing pending worktree search index"
                                                                {:worktree-id (mdb/worktree-id)})))
                            reindexing?     (or (pending-table) (active-table)))]
      (transduce (comp (partition-all insert-batch-size)
                       (map (fn [batch]
                              (or (batch-update! reindex-table batch)
                                  (when worktree-build?
                                    (worktree-batch-row-by-row! reindex-table batch))))))
                 (partial merge-with +)
                 document-reducible))))

(defmethod search.engine/update! :search.engine/appdb [_engine document-reducible]
  (index-docs! :search/updating document-reducible))

(defmethod search.engine/delete! :search.engine/appdb [_engine search-model ids]
  (when (seq ids)
    (->> [(active-table) (pending-table)]
         (keep (fn [table-name]
                 (when table-name
                   ;; The table can disappear after we read its name, especially during tests.
                   {search-model (try (isolate-write!
                                       #(specialization/delete-rows! table-name search-model ids))
                                      (catch Exception e (if (sql-errors/table-not-found? e) 0 (throw e))))})))
         (apply merge-with +)
         (into {}))))

(defn when-index-created
  "Return creation time of the active index, or nil if there is none."
  []
  (search.db/active-index-created-at (search.spec/index-version-hash) (i18n/site-locale-string)))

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
    (log/infof "Resetting appdb index for version %s, active table: %s" (search.spec/index-version-hash)
               (pr-str (active-table)))
    (letfn [(reset-logic []
              ;; stop tracking any pending table
              (when-let [table-name (pending-table)]
                (when-not *mocking-tables*
                  (let [deleted (search-index-metadata/delete-non-active-index! :appdb
                                                                                (search.spec/index-version-hash)
                                                                                table-name)]
                    (when (pos? deleted)
                      (log/infof "Deleted %d non-active metadata rows for index %s" deleted table-name))))
                (swap-tracked! #(assoc % :pending nil)))
              (maybe-create-pending!)
              (activate-table!))]
      (if search.ingestion/*force-sync*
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
        (when (nil? (active-table))
          (sync-tracking-atoms!)))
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

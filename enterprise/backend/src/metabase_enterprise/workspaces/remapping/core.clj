(ns metabase-enterprise.workspaces.remapping.core
  "Data-access layer for workspace table remappings.

   Access methods are defined as a protocol ([[RemappingStore]]). The default implementation
   reads from the `table_remapping` app-DB table via Toucan2. Tests can bind
   [[*remapping-store*]] with a simple map-backed implementation to avoid DB access."
  (:require
   [metabase-enterprise.workspaces.db :as ws.db]
   [metabase-enterprise.workspaces.models.table-remapping :as table-remapping]
   [metabase.app-db.core :as app-db]
   [metabase.workspaces.core :as ws]))

(set! *warn-on-reflection* true)

;;; ------------------------------------------------- Protocol --------------------------------------------------

(defprotocol RemappingStore
  "Protocol for accessing workspace table remappings.

   Reads are pure functions of `db-id`. Writes take pre-normalized `::table-spec` maps
   (`{:db, :schema, :table}`) — callers should normalize `nil`/missing slots to the
   empty-string sentinel before invoking the store. The convenience writers in
   [[metabase-enterprise.workspaces.table-remapping]] do this normalization.

   Writes are idempotent on the `(database_id, from_db, from_schema, from_table_name)`
   unique key: duplicate inserts no-op, missing removes return 0."
  ;; reads
  (enabled-for-db?* [store db-id]
    "Returns true if `db-id` has any active workspace remappings.")
  (remappings-for-db* [store db-id]
    "Returns remappings for `db-id` as `{from-spec to-spec, ...}` where each value is a
     `::table-spec` map (`{:db, :schema, :table}`).

     Empty-string `\"\"` in `:db` / `:schema` is the sentinel for \"this driver doesn't
     emit this level\" — pruned before being handed to SQLGlot.")
  (get-mapping* [store db-id from-spec]
    "Targeted lookup: return the to-side `::table-spec` for `from-spec`, or nil if no
     matching remap exists. AppDB impl uses an indexed select-one (matches the unique
     constraint on `(database_id, from_db, from_schema, from_table_name)`); MapStore
     does a hash-map get. Hot path -- called per-table during sync, so stays O(1) per call.")
  ;; writes
  (insert-mapping!* [store db-id from-spec to-spec]
    "Idempotently ensure the remapping from `from-spec` points at `to-spec`, replacing one that
     points elsewhere. `from-spec` and `to-spec` are pre-normalized `::table-spec` maps. Returns
     truthy when the remapping is in place after the call (whether this call wrote it or it
     already existed). Handles the concurrent-insert race portably -- callers don't see SQL
     state codes. Spec slots must be all-string;
     use `\"\"` as the sentinel for slots a driver doesn't emit (nil slots are a contract
     violation).")
  (remove-mapping!* [store db-id from-spec]
    "Remove a single remapping by source `from-spec`. Returns the number of rows removed
     (0 or 1) as a long.")
  (clear-for-db!* [store db-id]
    "Remove all remappings for `db-id`. Returns the number of rows removed as a long."))

;;; -------------------------------------------- App-DB Implementation ---------------------------------------------

(defn- row->spec-pair
  "Project a `:model/TableRemapping` row into a `[from-spec to-spec]` pair."
  [row]
  [{:db (:from_db row) :schema (:from_schema row) :table (:from_table_name row)}
   {:db (:to_db row)   :schema (:to_schema row)   :table (:to_table_name row)}])

(defn- may-have-remappings?
  "False when this thread follows no TableRemapping, as far as it can tell without a query. Every QP run and every
  synced table asks, so on an instance without remappings the answer must cost no query.

  In a worktree other than the default one, it is whether that worktree has a remapping, in any Database, as the scope
  of this thread read it from the app DB ([[app-db/worktree-copies?]]). In the default worktree, it is whether the
  instance is in workspace mode, which can't change after the app DB is set up: outside it, the default worktree has
  no remapping and reads the real tables."
  []
  (if (app-db/non-default-worktree?)
    (app-db/worktree-copies?)
    (ws/workspace-mode?)))

(defmacro ^:private with-remappings-scope
  "Run `body` in the worktree whose TableRemappings this thread follows, or return nil when it follows none."
  [& body]
  `(when-let [worktree-id# (app-db/copies-worktree-id)]
     (app-db/with-worktree-scope worktree-id# ~@body)))

(defrecord AppDBRemappingStore []
  ;; reads follow the remappings of the worktree that [[app-db/copies-worktree-id]] gives, and find none when it
  ;; gives none; writes keep to the worktree of the thread
  RemappingStore
  (enabled-for-db?* [_ db-id]
    (boolean (and (may-have-remappings?)
                  (with-remappings-scope
                    (ws.db/table-remappings-exist? db-id)))))
  (remappings-for-db* [_ db-id]
    (if (may-have-remappings?)
      (into {} (map row->spec-pair) (with-remappings-scope
                                      (ws.db/table-remappings-of-database db-id)))
      {}))
  (get-mapping* [_ db-id {:keys [db schema table]}]
    (when (may-have-remappings?)
      (when-let [row (with-remappings-scope
                       (ws.db/table-remapping db-id {:db db :schema schema :table table}))]
        {:db (:to_db row) :schema (:to_schema row) :table (:to_table_name row)})))
  (insert-mapping!* [_ db-id from-spec to-spec]
    (table-remapping/upsert-table-remapping! db-id from-spec to-spec))
  (remove-mapping!* [_ db-id {:keys [db schema table]}]
    (long (table-remapping/delete-table-remapping! db-id {:db db :schema schema :table table})))
  (clear-for-db!* [_ db-id]
    (long (table-remapping/delete-table-remappings-of-database! db-id))))

(def app-db-store
  "Default remapping store backed by the `table_remapping` app-DB table."
  (->AppDBRemappingStore))

;;; ----------------------------------------- Map-backed Implementation --------------------------------------------

(defrecord MapRemappingStore [!mappings]
  ;; !mappings is an atom holding {db-id {from-spec to-spec, ...}}.
  ;; Atom-backed so test code can write through `insert-mapping!*` / `remove-mapping!*`
  ;; without going through the app DB.
  ;;
  ;; Specs MUST be `{:db, :schema, :table}` maps. The empty-string sentinel `""` is the
  ;; only allowed value for slots a driver doesn't emit -- the canonical shape across the
  ;; whole codebase. This impl does no normalization; tests get the same shape contract
  ;; as production.
  RemappingStore
  (enabled-for-db?* [_ db-id]
    (boolean (seq (get @!mappings db-id))))
  (remappings-for-db* [_ db-id]
    (get @!mappings db-id {}))
  (get-mapping* [_ db-id from-spec]
    (get-in @!mappings [db-id from-spec]))
  (insert-mapping!* [_ db-id from-spec to-spec]
    ;; Like the app-DB store: `from-spec` maps to `to-spec` afterwards, whatever it mapped to
    ;; before. Return the pair that's now in place so the caller sees a truthy result.
    (swap! !mappings update db-id (fnil assoc {}) from-spec to-spec)
    [from-spec (get-in @!mappings [db-id from-spec])])
  (remove-mapping!* [_ db-id from-spec]
    (if (contains? (get @!mappings db-id {}) from-spec)
      (do (swap! !mappings update db-id dissoc from-spec)
          1)
      0))
  (clear-for-db!* [_ db-id]
    (let [n (count (get @!mappings db-id {}))]
      (swap! !mappings dissoc db-id)
      n)))

(defn map-store
  "Create a mutable map-backed remapping store. For testing -- supports both reads and writes
   without app-DB access. **Single-threaded; not safe for concurrent writers** (the store
   reads-then-swaps to compute return values; multiple writers could race). Tests are
   single-threaded so this is fine; do not reach for this in production.

   `initial-mappings` is the seed value, consumed-into-an-atom (not held by reference).
   Specs MUST be `::table-spec` maps `{:db :schema :table}` with `\"\"` as the sentinel
   for slots a driver doesn't emit. This is the canonical shape used everywhere.

   Examples:
     (map-store {})
     (map-store {1 {{:db \"\" :schema \"public\" :table \"orders\"}
                    {:db \"\" :schema \"mb_iso\" :table \"orders\"}}})
     (map-store {1 {{:db \"proj\" :schema \"ds\" :table \"orders\"}
                    {:db \"proj\" :schema \"ws_ds\" :table \"orders\"}}})  ;; BigQuery"
  [initial-mappings]
  (->MapRemappingStore (atom initial-mappings)))

;;; ------------------------------------------------ Dynamic vars -------------------------------------------------

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *remapping-store*
  "The active remapping store. Defaults to [[app-db-store]]. Bind in tests to avoid DB access."
  app-db-store)

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *skip-remapping?*
  "When true, [[enabled-for-db?]] always returns false. Used by workspace execution contexts
   that need to query the isolation schema directly without remapping."
  false)

;;; ------------------------------------------------ Public API ---------------------------------------------------

(defn- follows-remappings?
  "Whether this thread follows the remappings of a worktree. A thread in the stored-rows scope follows none: it reads
  and writes the rows that describe the warehouse, and what it asks the warehouse is about the real tables. See
  [[app-db/copies-worktree-id]], which decides it."
  []
  (some? (app-db/copies-worktree-id)))

(defn enabled-for-db?
  "Returns true if database `db-id` has any active workspace remappings that this thread follows.
   Returns false when [[*skip-remapping?*]] is true."
  [db-id]
  (and (not *skip-remapping?*)
       (follows-remappings?)
       (enabled-for-db?* *remapping-store* db-id)))

(defn remappings-for-db
  "Returns a map of remappings for `db-id`:

     {from-spec to-spec, ...}

   where each spec is a `::table-spec` map `{:db :schema :table}`. Empty-string `\"\"`
   in `:db`/`:schema` is the sentinel for \"this driver doesn't emit this level.\"

   Returns empty map if no remappings exist, or if this thread follows none."
  [db-id]
  (if (follows-remappings?)
    (remappings-for-db* *remapping-store* db-id)
    {}))

(defn get-mapping
  "Targeted lookup: return the to-side `::table-spec` for `from-spec`, or nil if no
   matching remap exists, or if this thread follows none."
  [db-id from-spec]
  (when (follows-remappings?)
    (get-mapping* *remapping-store* db-id from-spec)))

(defn insert-mapping!
  "Idempotently ensure the remapping from `from-spec` points at `to-spec` in the active store. Specs MUST be
   pre-normalized `::table-spec` maps — `\"\"` (not nil) for slots a driver doesn't
   emit. The user-facing wrappers in `table-remapping` handle that normalization.

   Returns truthy when the remapping is in place after the call (written or already-existed)."
  [db-id from-spec to-spec]
  (insert-mapping!* *remapping-store* db-id from-spec to-spec))

(defn remove-mapping!
  "Remove a single remapping via the active store. Returns the number of rows removed."
  [db-id from-spec]
  (remove-mapping!* *remapping-store* db-id from-spec))

(defn clear-for-db!
  "Remove all remappings for `db-id` via the active store. Returns the number of rows removed."
  [db-id]
  (clear-for-db!* *remapping-store* db-id))

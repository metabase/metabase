(ns metabase-enterprise.workspaces.remapping.core
  "Data-access layer for workspace table remappings.

   Access methods are defined as a protocol ([[RemappingStore]]). The default implementation
   reads from the `table_remapping` app-DB table via Toucan2. Tests can bind
   [[*remapping-store*]] with a simple map-backed implementation to avoid DB access."
  (:require
   [metabase-enterprise.workspaces.db :as ws.db]
   [metabase-enterprise.workspaces.models.table-remapping :as table-remapping]
   [metabase.app-db.core :as app-db]))

(set! *warn-on-reflection* true)

;;; ------------------------------------------------- Protocol --------------------------------------------------

(defprotocol RemappingStore
  "Protocol for accessing the workspace table remappings of the worktree that the thread works in.
   Reads also follow those of the default worktree, for the tables that the worktree has none for; writes change only
   its own.

   Reads are pure functions of `db-id`. Writes take pre-normalized `::table-spec` maps
   (`{:schema, :table}`) — callers should normalize a `nil`/missing schema to the
   empty-string sentinel before invoking the store. The convenience writers in
   [[metabase-enterprise.workspaces.table-remapping]] do this normalization.

   Writes are idempotent on the `(database_id, from_schema, from_table_name, worktree_id)`
   unique key: duplicate inserts no-op, missing removes return 0."
  ;; reads
  (enabled-for-db?* [store db-id]
    "Returns true if `db-id` has any active workspace remappings.")
  (remappings-for-db* [store db-id]
    "Returns remappings for `db-id` as `{from-spec to-spec, ...}` where each value is a
     `::table-spec` map (`{:schema, :table}`).

     Empty-string `\"\"` in `:schema` is the sentinel for a table without a schema — pruned
     before being handed to SQLGlot.")
  (get-mapping* [store db-id from-spec]
    "Targeted lookup: return the to-side `::table-spec` for `from-spec`, or nil if no
     matching remap exists. AppDB impl uses an indexed select-one (matches the unique
     constraint on `(database_id, from_schema, from_table_name, worktree_id)`); MapStore
     does a hash-map get.")
  ;; writes
  (insert-mapping!* [store db-id from-spec to-spec]
    "Idempotently ensure the remapping from `from-spec` points at `to-spec`, replacing one that
     points elsewhere. `from-spec` and `to-spec` are pre-normalized `::table-spec` maps. Returns
     truthy when the remapping is in place after the call (whether this call wrote it or it
     already existed). Handles the concurrent-insert race portably -- callers don't see SQL
     state codes. Spec slots must be all-string;
     use `\"\"` as the sentinel for a table without a schema (nil slots are a contract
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
  [{:schema (:from_schema row) :table (:from_table_name row)}
   {:schema (:to_schema row)   :table (:to_table_name row)}])

(defn- worktree-has-remappings?
  "Whether the worktree this thread works in can have TableRemappings. Every QP run of every instance asks, so the
  answer costs no app DB statement."
  []
  (app-db/workspace-worktree?))

(defn- in-default-worktree
  "What `thunk` reads in the default worktree, for a worktree that shows the copies of that one where it has none of its
  own, or nil where there can be no such copies."
  [thunk]
  (when (and (app-db/non-default-worktree?) (app-db/transforms-require-workspace?))
    (app-db/with-default-worktree-scope (thunk))))

(defrecord AppDBRemappingStore []
  ;; writes keep to the worktree of the thread: the app DB sandbox puts its id into each row
  RemappingStore
  (enabled-for-db?* [_ db-id]
    (boolean (and (worktree-has-remappings?)
                  (or (ws.db/table-remappings-exist? db-id)
                      (in-default-worktree #(ws.db/table-remappings-exist? db-id))))))
  (remappings-for-db* [_ db-id]
    (if (worktree-has-remappings?)
      (into {}
            (map row->spec-pair)
            (concat (in-default-worktree #(ws.db/table-remappings-of-database db-id))
                    (ws.db/table-remappings-of-database db-id)))
      {}))
  (get-mapping* [_ db-id from-spec]
    (when (worktree-has-remappings?)
      (when-let [row (or (ws.db/table-remapping db-id from-spec)
                         (in-default-worktree #(ws.db/table-remapping db-id from-spec)))]
        (second (row->spec-pair row)))))
  (insert-mapping!* [_ db-id from-spec to-spec]
    (table-remapping/upsert-table-remapping! db-id from-spec to-spec))
  (remove-mapping!* [_ db-id from-spec]
    (long (table-remapping/delete-table-remapping! db-id from-spec)))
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
  ;; Specs MUST be `{:schema, :table}` maps. The empty-string sentinel `""` is the only
  ;; allowed value for an absent schema -- the canonical shape across the whole codebase. This impl does no
  ;; normalization; tests get the same shape contract as production.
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
   Specs MUST be `::table-spec` maps `{:schema :table}` with `\"\"` as the sentinel
   for a table without a schema. This is the canonical shape used everywhere.

   Examples:
     (map-store {})
     (map-store {1 {{:schema \"public\" :table \"orders\"}
                    {:schema \"mb_iso\" :table \"orders\"}}})"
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

(defn enabled-for-db?
  "Returns true if database `db-id` has any active workspace remappings.
   Returns false when [[*skip-remapping?*]] is true."
  [db-id]
  (and (not *skip-remapping?*)
       (enabled-for-db?* *remapping-store* db-id)))

(defn remappings-for-db
  "Returns a map of remappings for `db-id`:

     {from-spec to-spec, ...}

   where each spec is a `::table-spec` map `{:schema :table}`. Empty-string `\"\"`
   in `:schema` is the sentinel for a table without a schema.

   Returns empty map if no remappings exist."
  [db-id]
  (remappings-for-db* *remapping-store* db-id))

(defn get-mapping
  "Targeted lookup: return the to-side `::table-spec` for `from-spec`, or nil if no
   matching remap exists."
  [db-id from-spec]
  (get-mapping* *remapping-store* db-id from-spec))

(defn insert-mapping!
  "Idempotently ensure the remapping from `from-spec` points at `to-spec` in the active store. Specs MUST be
   pre-normalized `::table-spec` maps — `\"\"` (not nil) for an absent
   schema. The user-facing wrappers in `table-remapping` handle that normalization.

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

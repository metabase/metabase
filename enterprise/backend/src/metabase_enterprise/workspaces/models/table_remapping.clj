(ns metabase-enterprise.workspaces.models.table-remapping
  "Toucan 2 model for the `table_remapping` table.

   `from_schema` / `to_schema` use `\"\"` as a storage sentinel for a table
   without a schema — Postgres/MySQL/H2 treat NULL as not-equal-to-NULL in
   unique indexes, so the constraint
   `(database_id, from_schema, from_table_name, worktree_id)` needs non-null
   values. The model coerces nil (and, on writes, missing keys) to `\"\"` so
   app code can pass nil or omit the column. Reads return rows verbatim
   (`\"\"` shows up); callers wanting nil semantics translate locally.

   Writes invalidate the QP cache for the affected database —
   Phase 2's SQL rewriter doesn't run on cache hits, so a stale canonical-
   identifier result post-remap would silently breach workspace isolation.

   A row belongs to a remote sync worktree, and its reads and writes keep to the worktree of the thread."
  (:require
   [metabase-enterprise.workspaces.db :as ws.db]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.cache.models.cache-config :as cache-config]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(methodical/defmethod t2/table-name :model/TableRemapping [_model] :table_remapping)

(doto :model/TableRemapping
  (derive :metabase/model)
  (derive :hook/created-at-timestamped?)
  (derive :hook/worktree-id))

(def ^:private sentinel-columns
  "Columns that use `\"\"` as the empty-slot sentinel in storage."
  #{:from_schema :to_schema})

(defn- coerce-sentinels
  "Replace nil with `\"\"` on every sentinel column present in `m`. When `fill?`,
   also fill in missing sentinel columns with `\"\"` (used on writes — the unique
   constraint requires non-null values; absent ≠ valid). On selects we leave
   absent columns alone so broad lookups like `:database_id 7` don't gain
   spurious `from_schema = \"\"` predicates."
  [fill? m]
  (reduce (fn [acc k]
            (cond
              (and (contains? acc k) (nil? (get acc k))) (assoc acc k "")
              (and fill? (not (contains? acc k)))        (assoc acc k "")
              :else                                       acc))
          m
          sentinel-columns))

(t2/define-before-insert :model/TableRemapping [row]    (coerce-sentinels true  row))
(t2/define-before-update :model/TableRemapping [row]    (coerce-sentinels true  row))
(t2/define-before-select :model/TableRemapping [query]  (update query :kv-args #(coerce-sentinels false %)))

;;; ---------------------------------------------------- Writes ------------------------------------------------------

(defn- invalidate!
  "Invalidate the QP cache of the Databases with `database-ids`, once for all of them."
  [database-ids]
  (when (seq database-ids)
    (cache-config/invalidate! {:databases (vec database-ids)})))

(mu/defn upsert-table-remapping!
  "Make the TableRemapping of the Database with `database-id` from `from-spec` point at `to-spec`."
  [database-id :- ms/PositiveInt
   from-spec   :- ::ws.db/table-spec
   to-spec     :- ::ws.db/table-spec]
  (t2/with-transaction [_conn]
    (u/prog1 (ws.db/upsert-table-remapping! database-id from-spec to-spec)
      (invalidate! [database-id]))))

(mu/defn link-table-remapping! :- :boolean
  "Link the TableRemapping of the Database with `database-id` from `from-spec` to `to-spec` to the Tables with
  `from-table-id` and `to-table-id`, so that its worktree reads the copy under the ids of the table that it stands in
  for. Returns whether there is such a remapping."
  [database-id   :- ms/PositiveInt
   from-spec     :- ::ws.db/table-spec
   to-spec       :- ::ws.db/table-spec
   from-table-id :- ms/PositiveInt
   to-table-id   :- ms/PositiveInt]
  (t2/with-transaction [_conn]
    (u/prog1 (pos? (ws.db/link-table-remapping! database-id from-spec to-spec from-table-id to-table-id))
      (when <> (invalidate! [database-id])))))

(mu/defn delete-table-remapping!
  "Delete the TableRemapping of the Database with `database-id` whose source is `from-spec`, returning the number of
  rows deleted."
  [database-id :- ms/PositiveInt
   from-spec   :- ::ws.db/table-spec]
  (t2/with-transaction [_conn]
    (u/prog1 (ws.db/delete-table-remapping! database-id from-spec)
      (when (pos? <>) (invalidate! [database-id])))))

(mu/defn delete-table-remappings-of-database!
  "Delete the TableRemappings of the Database with `database-id`, returning the number of rows deleted."
  [database-id :- ms/PositiveInt]
  (t2/with-transaction [_conn]
    (u/prog1 (ws.db/delete-table-remappings-of-database! database-id)
      (when (pos? <>) (invalidate! [database-id])))))

(mu/defn delete-table-remappings-of-databases!
  "Delete the TableRemappings of the Databases with `database-ids` in one statement, returning the number of rows
  deleted."
  [database-ids :- [:sequential {:min 1} ms/PositiveInt]]
  (t2/with-transaction [_conn]
    (u/prog1 (ws.db/delete-table-remappings-of-databases! database-ids)
      (when (pos? <>) (invalidate! database-ids)))))

(mu/defn delete-all-table-remappings!
  "Delete every TableRemapping of the worktree this thread works in, or of every worktree in the scope of every
  worktree."
  []
  (t2/with-transaction [_conn]
    (let [database-ids (ws.db/table-remapping-database-ids)]
      (u/prog1 (ws.db/delete-all-table-remappings!)
        (invalidate! database-ids)))))

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/TableRemapping [_model]
  {:skip? false})

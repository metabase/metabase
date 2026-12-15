(ns metabase-enterprise.workspaces.models.table-remapping
  "Toucan 2 model for the `table_remapping` table.

   `from_db` / `from_schema` / `to_db` / `to_schema` use `\"\"` as a storage
   sentinel for an absent AST level — Postgres/MySQL/H2 treat NULL as
   not-equal-to-NULL in unique indexes, so the constraint
   `(database_id, from_db, from_schema, from_table_name)` needs non-null
   values. The model coerces nil (and, on writes, missing keys) to `\"\"` so
   app code can pass nil or omit the column. Reads return rows verbatim
   (`\"\"` shows up); callers wanting nil semantics translate locally.

   Inserts and deletes invalidate the QP cache for the affected database —
   Phase 2's SQL rewriter doesn't run on cache hits, so a stale canonical-
   identifier result post-remap would silently breach workspace isolation.
   They also drop this process's [[database-ids-with-remappings-in-any-worktree]] cache.

   A row belongs to a remote sync worktree; its reads and writes keep to the worktree of the thread. A row is linked
   when `from_table_id` and `to_table_id` hold the Tables of its target and its copy. Readers of its worktree outside
   the stored-rows scope then see the copy in the place of the target, as the link columns of the Table and Field rows
   of the copy say: `remapping_worktree_id`, `remapping_target_table_id` and `remapping_target_field_id`. Only the write
   functions here write the last two; a row of a copy gets `remapping_worktree_id` at its insert, from the copy-rows
   scope. A worktree has copies, for `app-db/read-copies?`, when it has a row here, and the default worktree only in
   workspace mode. The write functions tell the scope of the thread when it has them (`app-db/copies-written!`) and
   when it may have none any more (`app-db/copies-deleted!`)."
  (:require
   [java-time.api :as t]
   [metabase-enterprise.workspaces.db :as ws.db]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.app-db.core :as app-db]
   [metabase.cache.models.cache-config :as cache-config]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.sync.core :as sync]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [metabase.warehouse-schema.models.table :as table]
   [metabase.workspaces.core :as workspaces]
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
  #{:from_db :from_schema :to_db :to_schema})

(defn- coerce-sentinels
  "Replace nil with `\"\"` on every sentinel column present in `m`. When `fill?`,
   also fill in missing sentinel columns with `\"\"` (used on writes — the unique
   constraint requires non-null values; absent ≠ valid). On selects we leave
   absent columns alone so broad lookups like `:database_id 7` don't gain
   spurious `from_db = \"\"` predicates."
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

;; `:generation` counts invalidations, so a read that raced a write never caches what it read. `:read-at` is the
;; `System/nanoTime` of the read, so a cached value expires after [[database-ids-max-age-ns]].
(defonce ^:private database-ids-cache (atom {:generation 0, :database-ids nil, :read-at 0}))

(def ^:private database-ids-max-age-ns
  "How long a cached value is used. Bounds how long a node misses rows that another node inserted."
  (* 60 1000 1000 1000))

(defn invalidate-database-ids!
  "Drop this process's [[database-ids-with-remappings-in-any-worktree]] cache, so that the next call queries the app DB."
  []
  (swap! database-ids-cache (fn [{:keys [generation]}] {:generation (inc generation), :database-ids nil, :read-at 0})))

(defn database-ids-with-remappings-in-any-worktree
  "The set of Database ids that have a TableRemapping in any remote sync worktree, as this process last read it. Queries the app DB on first use,
  inside an app-DB transaction, at most once a minute, and after this process commits an insert or a delete or sees
  the `workspaces-enabled` setting change. Other calls cost no query.

  Inside a transaction it queries and leaves the cache alone: that transaction may have written rows it later rolls
  back, and a rollback runs no hook to drop what it cached.

  A write on another node does not drop it, so it can miss that node's rows for up to a minute."
  []
  (let [{:keys [generation database-ids read-at]} @database-ids-cache]
    (cond
      (app-db/in-transaction?)
      (ws.db/table-remapping-database-ids-of-all-worktrees)

      (and database-ids (< (- (System/nanoTime) (long read-at)) (long database-ids-max-age-ns)))
      database-ids

      :else
      (let [now (System/nanoTime)
            ids (ws.db/table-remapping-database-ids-of-all-worktrees)]
        (swap! database-ids-cache #(cond-> %
                                     (= generation (:generation %)) (assoc :database-ids ids, :read-at now)))
        ids))))

(defmethod app-db/read-copies? :metabase.app-db.worktree/copies
  [worktree-id]
  ;; the default worktree has a workspace only on an instance in workspace mode; elsewhere it writes the real tables
  (and (or (not= app-db/default-worktree-id worktree-id)
           (workspaces/workspace-mode?))
       (ws.db/worktree-has-table-remappings?)))

;;; ---------------------------------------------------- Writes ------------------------------------------------------

(defn- invalidate!
  "Invalidate the QP cache of the Databases with `database-ids`, once for all of them, and drop this process's
  [[database-ids-with-remappings-in-any-worktree]] cache after the commit, since another thread that read before the commit would
  otherwise cache the rows as they were before this write."
  [database-ids]
  (when (seq database-ids)
    (cache-config/invalidate! {:databases (vec database-ids)})
    (app-db/do-after-commit invalidate-database-ids!)))

(defn- linked?
  "Whether the TableRemapping `remapping` is linked."
  [{:keys [from_table_id to_table_id]}]
  (boolean (and from_table_id to_table_id)))

(defn- linked-table-remapping
  "The TableRemapping of the Database with `database-id` whose source is `from-spec`, when it is linked."
  [database-id from-spec]
  (let [remapping (ws.db/table-remapping database-id from-spec)]
    (when (linked? remapping)
      remapping)))

(defn- field-links
  "The link columns of the Fields of the copy of `link`, from `table-id->fields`, the stored Fields of its Tables: each
  top-level Field of the copy names the top-level Field of the target that sync matches to it by name, if any, and
  each Field of the copy carries the worktree of the TableRemapping and the Database of the copy."
  [{:keys [from_table_id to_table_id worktree_id]} table-id->fields]
  (let [top-level (fn [table-id order]
                    (sort-by order (remove :parent_id (table-id->fields table-id))))
        ;; the columns of the copy, in the order in which a run gives them to `sync/ensure-fields!`, so that both
        ;; find the same Field for a name that two Fields have in different case
        target-id (into {}
                        (map (fn [[copy-field field]] [(:id copy-field) (:id field)]))
                        (sync/match-fields (top-level to_table_id (juxt :database_position :id))
                                           (top-level from_table_id :id)))]
    (for [{field-id :id} (table-id->fields to_table_id)]
      {:id                        field-id
       :remapping_worktree_id     worktree_id
       :remapping_target_field_id (target-id field-id)})))

(defn- copy-table-ids
  "The ids of the Tables of the copies of `remappings`."
  [remappings]
  (into [] (comp (map :to_table_id) (distinct)) remappings))

(defn- clear-links!
  "Clear the rows of the targets on the Tables of the copies of `remappings` and on their Fields."
  [remappings]
  (let [ids (copy-table-ids remappings)]
    (ws.db/clear-table-links! ids)
    (ws.db/clear-field-links! ids)))

(defn- call-on-copies
  "Call `f` with the ids of the Tables with `table-ids` that are part of a copy of one worktree, once for each worktree,
  in the scope of the copies of that worktree, which alone reads and writes those rows."
  [table-ids f]
  (doseq [[worktree-id ids] (u/group-by val key (ws.db/copy-worktree-ids (vec table-ids)))]
    (app-db/with-copy-rows-scope worktree-id
      (f ids))))

(defn- write-links!
  "Write the link columns of the Tables of the copies of `links`, each with its `:worktree_id` and `:database_id`, and
  of the Fields that they have now, in place of what `earlier`, the earlier links of the same TableRemappings, wrote."
  [links earlier]
  (let [table-id->fields (group-by :table_id (ws.db/stored-fields-of-tables
                                              (into [] (comp (mapcat (juxt :from_table_id :to_table_id)) (distinct))
                                                    links)))]
    (clear-links! (concat earlier links))
    (ws.db/set-table-links! (mapv (fn [{:keys [from_table_id to_table_id worktree_id]}]
                                    {:id                        to_table_id
                                     :remapping_worktree_id     worktree_id
                                     :remapping_target_table_id from_table_id})
                                  links))
    (ws.db/set-field-links! (into [] (mapcat #(field-links % table-id->fields)) links))))

(defn- unlinked!
  "Follow the unlinking of `remappings`, linked TableRemappings as they were before the write that unlinked or deleted
  them: delete the Tables of their copies with their Fields, which nothing shows in the place of a target any more,
  and publish the update event of the Tables of their targets, which readers see as stored again."
  [remappings]
  (when (seq remappings)
    (call-on-copies (copy-table-ids remappings) table/delete-tables!)
    (table/touch-tables! (mapv :from_table_id remappings))))

(defn- call-deleting
  "Call `delete!`, which deletes TableRemappings, in a transaction, then follow the unlinking of the linked ones that
  `read-linked` returns before it, and return what `delete!` returns."
  [read-linked delete!]
  (t2/with-transaction [_conn]
    ;; read whatever the scope knows about copies: another node may have linked one, and only an unlink clears the
    ;; link columns of its rows
    (let [linked (read-linked)]
      (u/prog1 (delete!)
        (app-db/copies-deleted!)
        (unlinked! linked)))))

(mu/defn upsert-table-remapping!
  "Make the TableRemapping of the Database with `database-id` from `from-spec` point at `to-spec`. One that pointed at
  another copy is not linked afterwards."
  [database-id :- ms/PositiveInt
   from-spec   :- ::ws.db/table-spec
   to-spec     :- ::ws.db/table-spec]
  (t2/with-transaction [_conn]
    (app-db/copies-written!)
    (let [linked (linked-table-remapping database-id from-spec)]
      (u/prog1 (ws.db/upsert-table-remapping! database-id from-spec to-spec)
        (invalidate! [database-id])
        (when (and linked (empty? (ws.db/linked-table-remappings-by-ids [(:id linked)])))
          (unlinked! [linked]))))))

(mu/defn link-table-remappings! :- :nil
  "Link each TableRemapping of `links`, which holds its `:id`, the Table of its target as `:from_table_id` and the
  synced Table of its copy as `:to_table_id`, in one transaction: readers outside the stored-rows scope then see the
  copy in the place of the target. Records now as the time of the last sync of each copy, marks the Tables of the
  copies active, deletes the Table of a copy that a TableRemapping was linked to before and is not now, and publishes
  the update event of the Tables of the targets.

  Readers get the Fields that the two Tables have at the link: each top-level Field of the target shows the Field of
  the copy that sync matches to it by name, and a Field that either Table gets later reads as stored until the next
  link."
  [links :- [:sequential [:map {:closed true}
                          [:id            ms/PositiveInt]
                          [:from_table_id ::lib.schema.id/table]
                          [:to_table_id   ::lib.schema.id/table]]]]
  (when (seq links)
    (t2/with-transaction [_conn]
      (app-db/copies-written!)
      ;; locked, so that two links of one TableRemapping write its link columns one after the other, and the second
      ;; clears what the first wrote
      (let [locked   (ws.db/table-remappings-for-update (mapv :id links))
            id->row  (into {} (map (juxt :id identity)) locked)
            earlier  (filter linked? locked)
            copy-ids (into #{} (map :to_table_id) links)
            replaced (remove (comp copy-ids :to_table_id) earlier)]
        ;; the clock of this server: the app DB's now is the start of the transaction, the same for every link in it
        (ws.db/link-table-remappings! links (t/offset-date-time))
        (write-links! (mapv #(merge % (select-keys (id->row (:id %)) [:worktree_id :database_id])) links) earlier)
        (call-on-copies copy-ids (fn [ids] (table/update-tables! (mapv (fn [id] {:id id, :active true}) ids))))
        (call-on-copies (copy-table-ids replaced) table/delete-tables!)
        (table/touch-tables! (mapv :from_table_id links)))))
  nil)

(mu/defn unlink-table-remappings! :- :nil
  "Unlink the TableRemappings with `ids` in one transaction: readers see their targets as stored again. Deletes the
  Tables of their copies with their Fields, and publishes the update event of the Tables of their targets."
  [ids :- [:sequential ms/PositiveInt]]
  (when (seq ids)
    (t2/with-transaction [_conn]
      (let [linked (ws.db/linked-table-remappings-by-ids ids)]
        (ws.db/unlink-table-remappings! (mapv :id linked))
        (unlinked! linked))))
  nil)

(mu/defn delete-table-remapping!
  "Delete the TableRemapping of the Database with `database-id` whose source is `from-spec`, returning the number of
  rows deleted."
  [database-id :- ms/PositiveInt
   from-spec   :- ::ws.db/table-spec]
  (call-deleting
   #(some-> (linked-table-remapping database-id from-spec) vector)
   #(u/prog1 (ws.db/delete-table-remapping! database-id from-spec)
      (when (pos? <>) (invalidate! [database-id])))))

(mu/defn delete-table-remappings-of-database!
  "Delete the TableRemappings of the Database with `database-id`, returning the number of rows deleted."
  [database-id :- ms/PositiveInt]
  (call-deleting
   #(ws.db/linked-table-remappings-of-databases [database-id])
   #(u/prog1 (ws.db/delete-table-remappings-of-database! database-id)
      (when (pos? <>) (invalidate! [database-id])))))

(mu/defn delete-table-remappings-of-databases!
  "Delete the TableRemappings of the Databases with `database-ids` in one statement, returning the number of rows
  deleted."
  [database-ids :- [:sequential {:min 1} ms/PositiveInt]]
  (call-deleting
   #(ws.db/linked-table-remappings-of-databases database-ids)
   #(u/prog1 (ws.db/delete-table-remappings-of-databases! database-ids)
      (when (pos? <>) (invalidate! database-ids)))))

(mu/defn delete-table-remappings-into!
  "Delete the TableRemappings of the Database with `database-id` whose copy is in the `(to-db, to-schema)`
  namespace, returning the number of rows deleted."
  [database-id :- ms/PositiveInt
   to-db       :- :string
   to-schema   :- :string]
  (call-deleting
   #(ws.db/linked-table-remappings-into database-id to-db to-schema)
   #(u/prog1 (ws.db/delete-table-remappings-into! database-id to-db to-schema)
      (when (pos? <>) (invalidate! [database-id])))))

(mu/defn delete-all-table-remappings!
  "Delete every TableRemapping of the remote sync worktree this thread works in."
  []
  (call-deleting
   ws.db/all-linked-table-remappings
   #(let [database-ids (ws.db/table-remapping-database-ids-of-all-worktrees)]
      (u/prog1 (ws.db/delete-all-table-remappings!)
        (invalidate! database-ids)))))

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/TableRemapping [_model]
  {:skip? false})

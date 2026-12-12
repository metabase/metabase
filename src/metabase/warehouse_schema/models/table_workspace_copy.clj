(ns metabase.warehouse-schema.models.table-workspace-copy
  "Toucan 2 model for `metabase_table_workspace_copy`, and the writes of the copy records of a remote sync worktree.
  A transform run on a workspace writes a copy of its target table and leaves the target as it is. A Table record says
  that a worktree has such a copy; the records of [[metabase.warehouse-schema.models.field-workspace-copy]] say which
  columns the copy has, with their names, types and flags, and what analysis found in them. The stored Table and Field
  rows keep describing the warehouse, and the views that [[metabase.app-db.worktree]] chooses lay the records of the
  default worktree over them, in every worktree: the Table is active, and its top-level Fields are active only when
  the copy has them."
  (:require
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.app-db.core :as app-db]
   [metabase.events.core :as events]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [metabase.warehouse-schema.db :as warehouse-schema.db]
   [metabase.warehouse-schema.models.field-workspace-copy]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(comment metabase.warehouse-schema.models.field-workspace-copy/keep-me)

;;; --------------------------------------------------- Definition ---------------------------------------------------

(methodical/defmethod t2/table-name :model/TableWorkspaceCopy [_model] :metabase_table_workspace_copy)

(doto :model/TableWorkspaceCopy
  (derive :metabase/model)
  (derive :hook/worktree-id)
  (derive :hook/timestamped?))

;; the module that stores the records tells the app DB module, which picks the view of each query, how to find them
(app-db/set-copy-worktrees-reader! #'warehouse-schema.db/worktree-ids-with-workspace-copies)

;;; ----------------------------------------------------- Reads ------------------------------------------------------

;; [[replace-table-copies!]] inserts a new record for each run, so the id of a record names one state of the copy.
;; The views lay only the records of the default worktree over the Tables, in every worktree, so what depends on the
;; copy that a thread reads depends on those. A process that knows of no record asks the app DB nothing.

(mu/defn read-copy-ids :- [:map-of ::lib.schema.id/table pos-int?]
  "The id of the copy record of each of the Tables with `table-ids` that the default worktree reads a copy of, by Table
  id, in every scope. A later run that writes the copy again changes the id."
  [table-ids :- [:sequential ::lib.schema.id/table]]
  (if (and (seq table-ids) (app-db/default-worktree-copies?))
    (app-db/with-default-worktree-scope
      (warehouse-schema.db/table-workspace-copy-ids table-ids))
    {}))

(mu/defn read-copy-ids-in-database :- [:set pos-int?]
  "The ids of the copy records of the Tables of the Database with `database-id` that the default worktree reads a copy
  of, in every scope."
  [database-id :- ::lib.schema.id/database]
  (if (app-db/default-worktree-copies?)
    (app-db/with-default-worktree-scope
      (warehouse-schema.db/table-workspace-copy-ids-of-database database-id))
    #{}))

;;; ---------------------------------------------------- Writes ------------------------------------------------------

(defn- check-one-worktree
  "Throw a 400 unless this thread works in one remote sync worktree: in every worktree at once a write would reach the
  records of all of them."
  []
  (when-not (app-db/worktree-id)
    (throw (ex-info (tru "Copy records can only be changed in one worktree.") {:status-code 400}))))

(defn- insert-table-copies!
  "Insert the copy records `rows` of Tables, and return the id of each by Table id. Before the insert, in its
  transaction, tells this process that the worktree this thread works in has copy records, which changes what it reads
  when that is the default worktree."
  [rows]
  (app-db/add-copy-worktree! (app-db/worktree-id))
  (warehouse-schema.db/insert-table-workspace-copies! rows))

(mr/def ::field-copy
  "What the copy of a table has of one column: the shared Field row of the column, its name, types and flags in the
  copy, and the semantic type and kind of field values that follow from those."
  [:map {:closed true}
   [:field_id                   ::lib.schema.id/field]
   [:name                       :string]
   [:base_type                  :keyword]
   [:database_type              [:maybe :string]]
   [:database_position          [:maybe :int]]
   [:database_is_pk             {:optional true} [:maybe :boolean]]
   [:database_is_nullable       {:optional true} [:maybe :boolean]]
   [:database_is_generated      {:optional true} [:maybe :boolean]]
   [:database_is_auto_increment {:optional true} :boolean]
   [:database_required          {:optional true} :boolean]
   [:database_partitioned       {:optional true} [:maybe :boolean]]
   [:database_default           {:optional true} [:maybe :string]]
   [:semantic_type              {:optional true} [:maybe :keyword]]
   [:has_field_values           {:optional true} [:maybe :keyword]]])

(mr/def ::table-copy
  "The copy of one Table: the id of the Table, and what the copy has of each of its columns."
  [:map {:closed true}
   [:table_id ::lib.schema.id/table]
   [:fields   [:sequential ::field-copy]]])

(defn- check-field-copies
  "Throw a 400 unless every Field of `table-copies` is a top-level Field of its Table, by `table-id->field-ids`."
  [table-copies table-id->field-ids]
  (doseq [{table-id :table_id, field-copies :fields} table-copies]
    (when-let [others (not-empty (remove (table-id->field-ids table-id #{}) (map :field_id field-copies)))]
      (throw (ex-info (tru "The copy of a Table can only have Fields of that Table.")
                      {:status-code 400, :table-id table-id, :field-ids others})))))

;; The records of a Table are written whole, from one description of the copy, so a write replaces them all. Each write
;; first locks or deletes the Table record, and only then reads or writes the Field records, so that two writers of one
;; copy, such as a run and the analysis of the run before it, wait for each other in place of mixing their records.
;; A delete of Field records takes ids read before it, never a subquery on the Fields: while copy records exist, the
;; Fields are read through a view that joins the Field records, and MySQL refuses a delete from a table that its
;; subquery reads.

(mu/defn replace-table-copies! :- [:map-of ::lib.schema.id/table pos-int?]
  "Record that the remote sync worktree this thread works in has the copies `table-copies`, in place of its earlier
  records of their Tables and of the Fields of those, and return the id of each new Table record by Table id. Throws a
  400 when a Field of a copy is not a top-level Field of its Table."
  [table-copies :- [:sequential ::table-copy]]
  (check-one-worktree)
  (if (empty? table-copies)
    {}
    (let [table-ids             (mapv :table_id table-copies)
          table-id->database-id (warehouse-schema.db/table-database-ids (set table-ids))
          table-id->field-ids   (warehouse-schema.db/top-level-field-ids-by-table table-ids)]
      (check-field-copies table-copies table-id->field-ids)
      (t2/with-transaction [_conn]
        (warehouse-schema.db/delete-table-workspace-copies-of-tables! table-ids)
        (warehouse-schema.db/delete-field-workspace-copies-of-fields! (into [] (mapcat val) table-id->field-ids))
        (u/prog1 (insert-table-copies! (mapv #(hash-map :table_id %, :database_id (table-id->database-id %)) table-ids))
          (when-let [field-copies (not-empty (into [] (mapcat :fields) table-copies))]
            (warehouse-schema.db/insert-field-workspace-copies! field-copies)))))))

(mu/defn renew-table-copies! :- :nil
  "Give the copy record of each of the Tables with `table-ids` a new id in the remote sync worktree this thread works
  in. Skips a Table that has no record."
  [table-ids :- [:sequential ::lib.schema.id/table]]
  (check-one-worktree)
  (when (seq table-ids)
    (t2/with-transaction [_conn]
      (when-let [records (not-empty (warehouse-schema.db/lock-table-workspace-copies! (set table-ids)))]
        (warehouse-schema.db/delete-table-workspace-copies! (mapv :id records))
        (insert-table-copies! (mapv #(select-keys % [:table_id :database_id]) records)))))
  nil)

(mr/def ::analysis
  "The analysis of one Field of a copy: the id of the Field, and the columns that analysis finds in the values of a
  table."
  [:map {:closed true}
   [:id                        ::lib.schema.id/field]
   [:fingerprint               {:optional true} [:maybe :map]]
   [:fingerprint_version       {:optional true} [:maybe :int]]
   [:last_analyzed             {:optional true} [:maybe ms/TemporalInstant]]
   [:semantic_type             {:optional true} [:maybe :keyword]]
   [:has_field_values          {:optional true} [:maybe :keyword]]
   [:preview_display           {:optional true} [:maybe :boolean]]
   [:dimension_interestingness {:optional true} [:maybe number?]]])

(mu/defn update-analysis! :- :nil
  "Apply `updates` to the copy records of the remote sync worktree this thread works in. Skips a Field that has no
  record. `sampled-copy-id` is the id of the Table record of the copy that the analysis read, or nil when it read none
  in particular; when it is no longer the id of the record, does nothing: a later run wrote the copy again, and the
  analysis of that run describes it."
  [updates         :- [:sequential ::analysis]
   sampled-copy-id :- [:maybe pos-int?]]
  (check-one-worktree)
  (when (seq updates)
    (let [field-id->changes (reduce (fn [acc {:keys [id] :as update-row}]
                                      (update acc id merge (dissoc update-row :id)))
                                    {}
                                    updates)
          ;; outside the transaction, whose first read on MySQL decides which commits its later reads see
          table-ids         (warehouse-schema.db/table-ids-of-fields (vec (keys field-id->changes)))]
      (t2/with-transaction [_conn]
        (let [copy-ids (into #{} (map :id) (warehouse-schema.db/lock-table-workspace-copies! table-ids))]
          ;; with no record to lock, another writer can be about to insert the records
          (when (and (seq copy-ids)
                     (or (nil? sampled-copy-id) (contains? copy-ids sampled-copy-id)))
            ;; a nested Field has no record, since [[replace-table-copies!]] refuses one, and the delete of a workspace
            ;; deletes the records of its copies
            (let [copies (warehouse-schema.db/field-workspace-copies (vec (keys field-id->changes)))]
              (warehouse-schema.db/delete-field-workspace-copies! (mapv :id copies))
              (warehouse-schema.db/insert-field-workspace-copies!
               (mapv (fn [{field-id :field_id :as copy}]
                       (merge (dissoc (into {} copy) :id :created_at :updated_at) (field-id->changes field-id)))
                     copies))))))))
  nil)

(events/derive! ::delete :metabase/event)
(events/derive! :event/table-workspace-copy-delete ::delete)

(defn- publish-delete!
  "Publish the delete of the Table copy records `records`, before the delete, so that a consumer can still read them."
  [records]
  (when (seq records)
    (events/publish-event! :event/table-workspace-copy-delete (events/delete-event records))))

(mu/defn delete-copies-of-databases! :- :nil
  "Delete the copy records, in the remote sync worktree this thread works in, of the Tables of the Databases with
  `database-ids` and of their Fields, publishing `:event/table-workspace-copy-delete` with the Table records."
  [database-ids :- [:sequential ::lib.schema.id/database]]
  (check-one-worktree)
  (when (seq database-ids)
    (t2/with-transaction [_conn]
      (publish-delete! (warehouse-schema.db/table-workspace-copies-of-databases database-ids))
      ;; by Database, not by the records read above, so that a copy committed since that read is deleted too; the event
      ;; leaves out the record of such a copy
      (warehouse-schema.db/delete-table-workspace-copies-of-databases! database-ids)
      (warehouse-schema.db/delete-field-workspace-copies!
       (vec (warehouse-schema.db/field-workspace-copy-ids-of-databases database-ids)))))
  nil)

(mu/defn delete-all-copies! :- :nil
  "Delete every copy record of the remote sync worktree this thread works in, publishing
  `:event/table-workspace-copy-delete` with the Table records."
  []
  (check-one-worktree)
  (t2/with-transaction [_conn]
    (publish-delete! (warehouse-schema.db/all-table-workspace-copies))
    (warehouse-schema.db/delete-all-workspace-copies!))
  nil)

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/TableWorkspaceCopy [_model]
  {:skip? false})

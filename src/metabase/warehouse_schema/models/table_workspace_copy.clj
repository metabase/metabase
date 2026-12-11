(ns metabase.warehouse-schema.models.table-workspace-copy
  "Toucan 2 model for `metabase_table_workspace_copy`, and the writes of the copy records of a remote sync worktree.
  A transform run on a workspace writes a copy of its target table and leaves the target as it is. A Table record says
  that a worktree has such a copy; the records of [[metabase.warehouse-schema.models.field-workspace-copy]] say which
  columns the copy has, with their names, types and flags, and what analysis found in them. The stored Table and Field
  rows keep describing the warehouse, and the views that [[metabase.app-db.worktree]] chooses lay the records over
  them: the Table is active, and its top-level Fields are active only when the copy has them."
  (:require
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.app-db.core :as app-db]
   [metabase.events.core :as events]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.warehouse-schema.db :as warehouse-schema.db]
   [metabase.warehouse-schema.models.field-workspace-copy]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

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

;; [[replace-table-copy!]] inserts a new record for each run, so the id of a record names one state of the copy.

(mu/defn tables-with-copy-ids
  "The `:id`, `:schema` and `:name` of each of the Tables with `table-ids`, with the id of its copy record in the remote
  sync worktree this thread works in as `:copy_id`, or nil."
  [table-ids :- [:sequential ::lib.schema.id/table]]
  (warehouse-schema.db/table-workspace-copies table-ids))

;; The views lay only the records of the default worktree over the Tables, in every worktree, so what depends on the
;; copy that a thread reads depends on those. A process that knows of no record asks the app DB nothing.

(mu/defn read-copy-ids :- [:map-of ::lib.schema.id/table pos-int?]
  "The id of the copy record of each of the Tables with `table-ids` that this thread reads a copy of, by Table id. A
  later run that writes the copy again changes the id."
  [table-ids :- [:sequential ::lib.schema.id/table]]
  (if (and (seq table-ids) (app-db/default-worktree-copies?))
    (app-db/with-default-worktree-scope
      (into {}
            (keep (fn [{:keys [id copy_id]}] (when copy_id [id copy_id])))
            (tables-with-copy-ids table-ids)))
    {}))

(mu/defn read-copy-ids-in-database :- [:set pos-int?]
  "The ids of the copy records of the Tables of the Database with `database-id` that this thread reads a copy of."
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

(defn- insert-table-copy!
  "Insert the record of the copy of the Table with `table-id`, of the Database with `database-id`, and make this process
  read the records of its worktree."
  [table-id database-id]
  (let [worktree-id (app-db/worktree-id)]
    (app-db/add-copy-worktree! worktree-id)
    (app-db/do-after-commit #(app-db/add-copy-worktree! worktree-id))
    (warehouse-schema.db/insert-table-workspace-copies! [{:table_id table-id, :database_id database-id}])))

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

;; The records of a Table are written whole, from one description of the copy, so a write replaces them all. Each write
;; first locks or deletes the Table record, and only then reads or writes the Field records, so that two writers of one
;; copy, such as a run and the analysis of the run before it, wait for each other in place of mixing their records.

(mu/defn replace-table-copy! :- :nil
  "Record that the remote sync worktree this thread works in has a copy of the Table with `table-id`, with the columns
  `field-copies`, in place of its earlier records of the Table and its Fields. Throws a 400 when a Field of
  `field-copies` is not a Field of the Table."
  [table-id     :- ::lib.schema.id/table
   field-copies :- [:sequential ::field-copy]]
  (check-one-worktree)
  (let [database-id     (get (warehouse-schema.db/table-database-ids #{table-id}) table-id)
        table-field-ids (warehouse-schema.db/field-ids-for-table table-id)]
    (when-let [others (not-empty (remove table-field-ids (map :field_id field-copies)))]
      (throw (ex-info (tru "The copy of a Table can only have Fields of that Table.")
                      {:status-code 400, :table-id table-id, :field-ids others})))
    (t2/with-transaction [_conn]
      (warehouse-schema.db/delete-workspace-copies-of-table! table-id (vec table-field-ids))
      (insert-table-copy! table-id database-id)
      (when (seq field-copies)
        (warehouse-schema.db/insert-field-workspace-copies! field-copies))))
  nil)

(mu/defn renew-table-copy! :- :nil
  "Give the record of the copy of the Table with `table-id` a new id in the remote sync worktree this thread works in.
  Does nothing when there is no record. Takes one Table, like [[replace-table-copy!]], since a transform run writes
  one."
  [table-id :- ::lib.schema.id/table]
  (check-one-worktree)
  (let [database-id (get (warehouse-schema.db/table-database-ids #{table-id}) table-id)]
    (t2/with-transaction [_conn]
      (when (pos? (warehouse-schema.db/delete-table-workspace-copy-of-table! table-id))
        (insert-table-copy! table-id database-id))))
  nil)

(def ^:private analysis-columns
  "The columns of a Field that analysis finds in the values of a table, which a copy record has of the copy."
  #{:fingerprint :fingerprint_version :last_analyzed :semantic_type :has_field_values :preview_display
    :dimension_interestingness})

(defn- check-analysis-columns
  "Throw a 400 when one of `updates` changes a column that is not one of the [[analysis-columns]]."
  [updates]
  (when-let [others (not-empty (into #{} (comp (mapcat keys) (remove analysis-columns) (remove #{:id})) updates))]
    (throw (ex-info (tru "Only the analysis of the Fields of a copy can be changed.")
                    {:status-code 400, :columns others}))))

(mu/defn update-analysis! :- :nil
  "Apply `updates`, each the `:id` of a Field and the [[analysis-columns]] to change, to the copy records of the remote
  sync worktree this thread works in. Throws a 400 when an update has a column that is not one of these. Skips a Field
  that has no record: a nested Field never has one, and the delete of a workspace deletes those of its copies. Does
  nothing when `sampled-copy-id`, the id of the Table record of the copy that the analysis read, or nil when it read
  none in particular, is no longer that of the record: a later run wrote the copy again, and it is the analysis of that
  run that describes it. The number of statements does not grow with the Fields."
  [updates         :- [:sequential [:map [:id ::lib.schema.id/field]]]
   sampled-copy-id :- [:maybe pos-int?]]
  (check-one-worktree)
  (check-analysis-columns updates)
  (when (seq updates)
    (let [field-id->changes (reduce (fn [acc {:keys [id] :as update-row}]
                                      (update acc id merge (dissoc update-row :id)))
                                    {}
                                    updates)
          ;; outside the transaction, whose first read on MySQL decides which commits its later reads see
          table-ids         (warehouse-schema.db/table-ids-of-fields (vec (keys field-id->changes)))]
      (t2/with-transaction [_conn]
        (let [copy-ids (warehouse-schema.db/lock-table-workspace-copies! table-ids)]
          ;; with no record to lock, another writer can be about to insert the records
          (when (and (seq copy-ids)
                     (or (nil? sampled-copy-id) (contains? copy-ids sampled-copy-id)))
            (let [copies (warehouse-schema.db/field-workspace-copies (vec (keys field-id->changes)))]
              (warehouse-schema.db/delete-field-workspace-copies! (mapv :id copies))
              (warehouse-schema.db/insert-field-workspace-copies!
               (mapv (fn [{:keys [field_id] :as copy}]
                       (merge (dissoc (into {} copy) :id :created_at :updated_at) (field-id->changes field_id)))
                     copies))))))))
  nil)

(events/derive! ::delete :metabase/event)
(events/derive! :event/table-workspace-copy-delete ::delete)

(defn- publish-delete!
  "Publish that the worktree this thread works in reads the Tables with `table-ids` themselves again, not its copies."
  [table-ids]
  (when (seq table-ids)
    (events/publish-event! :event/table-workspace-copy-delete {:table-ids table-ids})))

(mu/defn delete-copies-of-databases! :- :nil
  "Delete the copy records, in the remote sync worktree this thread works in, of the Tables of the Databases with
  `database-ids` and of their Fields, and publish `:event/table-workspace-copy-delete` with the `:table-ids` of those
  Tables."
  [database-ids :- [:sequential ::lib.schema.id/database]]
  (check-one-worktree)
  (when (seq database-ids)
    (let [{:keys [table-ids table-copy-ids field-copy-ids]}
          (warehouse-schema.db/workspace-copy-ids-of-databases database-ids)]
      (t2/with-transaction [_conn]
        (warehouse-schema.db/delete-table-workspace-copies! (vec table-copy-ids))
        (warehouse-schema.db/delete-field-workspace-copies! (vec field-copy-ids))
        (publish-delete! table-ids))))
  nil)

(mu/defn delete-all-copies! :- :nil
  "Delete every copy record of the remote sync worktree this thread works in, and publish
  `:event/table-workspace-copy-delete` with the `:table-ids` of their Tables."
  []
  (check-one-worktree)
  (let [table-ids (warehouse-schema.db/table-ids-with-workspace-copies)]
    (t2/with-transaction [_conn]
      (warehouse-schema.db/delete-all-workspace-copies!)
      (publish-delete! table-ids)))
  nil)

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/TableWorkspaceCopy [_model]
  {:skip? false})

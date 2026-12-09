(ns metabase.warehouse-schema.models.table-workspace-copy
  "Toucan 2 model for `metabase_table_workspace_copy`, and the writes of the copy records of a remote sync worktree.
  A transform run in a worktree that is a workspace of its own writes a copy of its target table into the worktree's
  output schema. A Table record says that the worktree has the copy; the records of
  [[metabase.warehouse-schema.models.field-workspace-copy]] say which columns the copy has, with their names and
  types. `v_worktree_table` and `v_worktree_field` read them, so that in that worktree the Table is active, and its
  top-level Fields are active only when the copy has them. The Table and Field rows stay shared by every worktree."
  (:require
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.app-db.core :as app-db]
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

;;; ----------------------------------------------------- Reads ------------------------------------------------------

;; [[replace-table-copy!]] inserts a new record for each run, so the id of a record names one state of the copy.

(mu/defn tables-with-copy-ids
  "The `:id`, `:schema` and `:name` of each of the Tables with `table-ids`, with the id of its copy record in the remote
  sync worktree this thread works in as `:copy_id`, or nil."
  [table-ids :- [:sequential ::lib.schema.id/table]]
  (warehouse-schema.db/table-workspace-copies table-ids))

(mu/defn copy-ids-of-database :- [:set pos-int?]
  "The ids of the copy records, in the remote sync worktree this thread works in, of the Tables of the Database with
  `database-id`."
  [database-id :- ::lib.schema.id/database]
  (warehouse-schema.db/table-workspace-copy-ids-of-database database-id))

;;; ---------------------------------------------------- Writes ------------------------------------------------------

(defn- check-non-default-worktree
  "Throw a 400 unless this thread works in one remote sync worktree other than the default one: the default worktree's
  transforms write the canonical tables, and in every worktree at once a write would reach all of them."
  []
  (when-not (app-db/non-default-worktree?)
    (throw (ex-info (tru "Only a remote sync worktree other than the default one has copy records.")
                    {:status-code 400}))))

(mr/def ::field-copy
  "What the copy of a table has of one column: the shared Field row of the column, and its name and types in the copy."
  [:map {:closed true}
   [:field_id          ::lib.schema.id/field]
   [:name              :string]
   [:base_type         :keyword]
   [:database_type     [:maybe :string]]
   [:database_position [:maybe :int]]])

;; The records of a Table are written whole, from one description of the copy, so a write replaces them all.

(mu/defn replace-table-copy! :- :nil
  "Record that the remote sync worktree this thread works in, which must not be the default one, has a copy of the
  Table with `table-id`, with the columns `field-copies`, in place of its earlier records of the Table and its
  Fields. Throws a 400 when a Field of `field-copies` is not a Field of the Table."
  [table-id     :- ::lib.schema.id/table
   field-copies :- [:sequential ::field-copy]]
  (check-non-default-worktree)
  (let [table-field-ids (warehouse-schema.db/field-ids-for-table table-id)]
    (when-let [others (not-empty (remove table-field-ids (map :field_id field-copies)))]
      (throw (ex-info (tru "The copy of a Table can only have Fields of that Table.")
                      {:status-code 400, :table-id table-id, :field-ids others})))
    (t2/with-transaction [_conn]
      (warehouse-schema.db/delete-workspace-copies-of-table! table-id (vec table-field-ids))
      (warehouse-schema.db/insert-table-workspace-copies! [{:table_id table-id, :active true}])
      (when (seq field-copies)
        (warehouse-schema.db/insert-field-workspace-copies! (mapv #(assoc % :active true) field-copies)))))
  nil)

(mu/defn delete-copies-of-databases! :- :nil
  "Delete the copy records, in the remote sync worktree this thread works in, which must not be the default one, of
  the Tables of the Databases with `database-ids` and of their Fields."
  [database-ids :- [:sequential ::lib.schema.id/database]]
  (check-non-default-worktree)
  (when (seq database-ids)
    (let [{:keys [table-copy-ids field-copy-ids]} (warehouse-schema.db/workspace-copy-ids-of-databases database-ids)]
      (t2/with-transaction [_conn]
        (warehouse-schema.db/delete-field-workspace-copies! (vec field-copy-ids))
        (warehouse-schema.db/delete-table-workspace-copies! (vec table-copy-ids)))))
  nil)

(mu/defn delete-all-copies! :- :nil
  "Delete every copy record of the remote sync worktree this thread works in, which must not be the default one."
  []
  (check-non-default-worktree)
  (warehouse-schema.db/delete-all-workspace-copies!)
  nil)

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/TableWorkspaceCopy [_model]
  {:skip? false})

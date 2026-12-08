(ns metabase.warehouse-schema.models.workspace-copy
  "Toucan 2 models for the copy records of a remote sync worktree: `metabase_table_workspace_copy` and
  `metabase_field_workspace_copy`. A transform run in a worktree that is a workspace of its own writes a copy of its
  target table into the worktree's output schema. The records say that the worktree has the copy, and which columns
  the copy has, with their types. `v_worktree_table` and `v_worktree_field` read them, so that in that worktree the
  Table is active, and its Fields are active only when the copy has them. The Table and Field rows stay shared by
  every worktree."
  (:require
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.app-db.core :as app-db]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.interface :as mi]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.warehouse-schema.db :as warehouse-schema.db]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

;;; --------------------------------------------------- Definition ---------------------------------------------------

(methodical/defmethod t2/table-name :model/TableWorkspaceCopy [_model] :metabase_table_workspace_copy)

(methodical/defmethod t2/table-name :model/FieldWorkspaceCopy [_model] :metabase_field_workspace_copy)

(doseq [model [:model/TableWorkspaceCopy :model/FieldWorkspaceCopy]]
  (doto model
    (derive :metabase/model)
    (derive :hook/worktree-id)
    (derive :hook/timestamped?)))

(t2/deftransforms :model/FieldWorkspaceCopy
  {:base_type      mi/transform-keyword
   :effective_type mi/transform-keyword})

;;; ---------------------------------------------------- Writes ------------------------------------------------------

(defn- check-non-default-worktree
  "Throw a 400 in the default worktree, which has no copy records: its transforms write the canonical tables."
  []
  (when-not (app-db/non-default-worktree?)
    (throw (ex-info "Only a worktree other than the default one has copy records" {:status-code 400}))))

(mr/def ::field-copy
  "What the copy of a table has of one column: the shared Field row of the column, and its types in the copy."
  [:map {:closed true}
   [:field_id          ::lib.schema.id/field]
   [:base_type         :keyword]
   [:effective_type    [:maybe :keyword]]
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
      (throw (ex-info "The copy of a Table can only have Fields of that Table"
                      {:status-code 400, :table-id table-id, :field-ids others})))
    (t2/with-transaction [_conn]
      (warehouse-schema.db/delete-field-workspace-copies! (vec table-field-ids))
      (warehouse-schema.db/delete-table-workspace-copies! [table-id])
      (warehouse-schema.db/insert-table-workspace-copies! [{:table_id table-id, :active true}])
      (when (seq field-copies)
        (warehouse-schema.db/insert-field-workspace-copies! (mapv #(assoc % :active true) field-copies)))))
  nil)

(mu/defn delete-copies-of-databases! :- :nil
  "Delete the copy records of the Tables of the Databases with `database-ids`, and of their Fields, in the remote sync
  worktree this thread works in."
  [database-ids :- [:sequential ::lib.schema.id/database]]
  (when (seq database-ids)
    (let [table-ids (vec (warehouse-schema.db/table-ids-of-databases database-ids))]
      (t2/with-transaction [_conn]
        (warehouse-schema.db/delete-field-workspace-copies! (vec (warehouse-schema.db/field-ids-for-tables table-ids)))
        (warehouse-schema.db/delete-table-workspace-copies! table-ids))))
  nil)

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/TableWorkspaceCopy [_model]
  {:skip? false})

(defmethod app-db-copy/spec :model/FieldWorkspaceCopy [_model]
  {:skip? false})

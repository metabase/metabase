(ns metabase.warehouse-schema.models.field-workspace-copy
  "Toucan 2 model for `metabase_field_workspace_copy`: a column that a remote sync worktree's copy of a Table has, with
  its name, types and flags in the copy, and what analysis found in it. The records are written through
  [[metabase.warehouse-schema.models.table-workspace-copy]], with the record of their Table."
  (:require
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.models.interface :as mi]
   [metabase.warehouse-schema.models.field :as field]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

;;; --------------------------------------------------- Definition ---------------------------------------------------

(methodical/defmethod t2/table-name :model/FieldWorkspaceCopy [_model] :metabase_field_workspace_copy)

(doto :model/FieldWorkspaceCopy
  (derive :metabase/model)
  (derive :hook/worktree-id)
  (derive :hook/timestamped?))

(t2/deftransforms :model/FieldWorkspaceCopy
  {:base_type        mi/transform-keyword
   :semantic_type    field/transform-field-semantic-type
   :has_field_values mi/transform-keyword
   :fingerprint      field/transform-json-fingerprints})

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/FieldWorkspaceCopy [_model]
  {:skip? false})

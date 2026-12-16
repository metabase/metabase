(ns metabase.warehouse-schema.models.table-constraint
  "Toucan 2 model for `metabase_table_constraint`: primary, unique, foreign, and check constraints synced from
  warehouse system catalogs."
  (:require
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.models.interface :as mi]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(def constraint-types
  "Valid `constraint_type` values on `:model/TableConstraint`."
  #{"primary_key" "unique" "foreign_key" "check"})

(methodical/defmethod t2/table-name :model/TableConstraint [_model] :metabase_table_constraint)

(doto :model/TableConstraint
  (derive :metabase/model)
  (derive :hook/timestamped?))

(t2/deftransforms :model/TableConstraint
  {:columns        mi/transform-json
   :target_columns mi/transform-json})

(defmethod app-db-copy/spec :model/TableConstraint [_model]
  {:skip? true})

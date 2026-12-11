(ns metabase.warehouse-schema.models.database-internals
  "Toucan 2 models for Stage 1B zero-data-scan warehouse catalog internals:
  - `:model/DatabaseInternals` (`metabase_database_internals`): capability status per Database
  - `:model/TableInternals` (`metabase_table_internals`): 30-day usage, native lineage, governance, and physical stats
  - `:model/FieldInternals` (`metabase_field_internals`): precomputed optimizer column stats, native enums, and masking"
  (:require
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.models.interface :as mi]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

;;; -------------------------------------------- :model/DatabaseInternals --------------------------------------------

(methodical/defmethod t2/table-name :model/DatabaseInternals [_model] :metabase_database_internals)

(doto :model/DatabaseInternals
  (derive :metabase/model)
  (derive :hook/timestamped?))

(t2/deftransforms :model/DatabaseInternals
  {:capabilities mi/transform-json})

(defmethod app-db-copy/spec :model/DatabaseInternals [_model]
  {:skip? true})

;;; --------------------------------------------- :model/TableInternals ----------------------------------------------

(methodical/defmethod t2/table-name :model/TableInternals [_model] :metabase_table_internals)

(doto :model/TableInternals
  (derive :metabase/model)
  (derive :hook/timestamped?))

(t2/deftransforms :model/TableInternals
  {:table_stats         mi/transform-json
   :usage_metadata      mi/transform-json
   :lineage_metadata    mi/transform-json
   :governance_metadata mi/transform-json})

(defmethod app-db-copy/spec :model/TableInternals [_model]
  {:skip? true})

;;; --------------------------------------------- :model/FieldInternals ----------------------------------------------

(methodical/defmethod t2/table-name :model/FieldInternals [_model] :metabase_field_internals)

(doto :model/FieldInternals
  (derive :metabase/model)
  (derive :hook/timestamped?))

(t2/deftransforms :model/FieldInternals
  {:column_stats        mi/transform-json
   :governance_metadata mi/transform-json})

(defmethod app-db-copy/spec :model/FieldInternals [_model]
  {:skip? true})

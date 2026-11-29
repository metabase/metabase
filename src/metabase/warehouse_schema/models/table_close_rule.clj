(ns metabase.warehouse-schema.models.table-close-rule
  "A close rule: which Tables of the `PARTITION` Conformance Groups with one Name Template stay open, for one
  Database. Sync does not read a closed Table (`metabase_table.closed_at`). Only the Enterprise feature
  `:conformance-sync` reads a rule and closes Tables; without it,
  [[metabase.sync.sync-metadata.conformance/dissolve-groups!]] opens them again."
  (:require
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.app-db.core :as mdb]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [metabase.warehouse-schema.schema :as warehouse-schema.schema]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

;;; --------------------------------------------------- Definition ---------------------------------------------------

(methodical/defmethod t2/table-name :model/TableCloseRule [_model] :metabase_table_close_rule)

(doto :model/TableCloseRule
  (derive :metabase/model)
  (derive :hook/timestamped?))

;;; ----------------------------------------------------- Writes -----------------------------------------------------

(mu/defn create-table-close-rules! :- [:sequential ::warehouse-schema.schema/table-close-rule]
  "Insert the TableCloseRule `rows` and return the inserted rules. Publishes no event: a rule takes effect at the next
  sync, which no consumer of events reads."
  [rows :- [:sequential ::warehouse-schema.schema/table-close-rule.create]]
  (mdb/create-batched! :model/TableCloseRule rows {}))

(mu/defn update-table-close-rules! :- :nil
  "Apply `updates`, each the `:id` of a TableCloseRule and the columns to change."
  [updates :- [:sequential ::warehouse-schema.schema/table-close-rule.update]]
  (mdb/update-batched! :model/TableCloseRule updates {}))

(mu/defn delete-table-close-rules! :- :nil
  "Delete the TableCloseRules with `ids`."
  [ids :- [:sequential ms/PositiveInt]]
  (mdb/delete-batched! :model/TableCloseRule ids {}))

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/TableCloseRule [_model]
  {:skip? false})

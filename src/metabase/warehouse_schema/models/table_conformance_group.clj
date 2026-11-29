(ns metabase.warehouse-schema.models.table-conformance-group
  "A Conformance Group: a set of active Tables of one Database that share a Name Template and a Field Signature. Sync
  fingerprints and classifies only the Canonical Table of a group. Only the Enterprise feature `:conformance-sync`
  makes groups; without it, [[metabase.sync.sync-metadata.conformance/dissolve-groups!]] deletes them."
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

(methodical/defmethod t2/table-name :model/TableConformanceGroup [_model] :metabase_table_conformance_group)

(doto :model/TableConformanceGroup
  (derive :metabase/model)
  (derive :hook/timestamped?))

;;; ----------------------------------------------------- Writes -----------------------------------------------------

(mu/defn create-table-conformance-groups! :- [:sequential ::warehouse-schema.schema/table-conformance-group]
  "Insert the TableConformanceGroup `rows` and return the inserted groups. Publishes no event: the groups are sync
  bookkeeping."
  [rows :- [:sequential ::warehouse-schema.schema/table-conformance-group.create]]
  (mdb/create-batched! :model/TableConformanceGroup rows {}))

(mu/defn update-table-conformance-groups! :- :nil
  "Apply `updates`, each the `:id` of a TableConformanceGroup and the columns to change."
  [updates :- [:sequential ::warehouse-schema.schema/table-conformance-group.update]]
  (mdb/update-batched! :model/TableConformanceGroup updates {}))

(mu/defn delete-table-conformance-groups! :- :nil
  "Delete the TableConformanceGroups with `ids`. The Tables that point to them lose their `conformance_group_id`
  through the foreign key."
  [ids :- [:sequential ms/PositiveInt]]
  (mdb/delete-batched! :model/TableConformanceGroup ids {}))

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/TableConformanceGroup [_model]
  {:skip? false})

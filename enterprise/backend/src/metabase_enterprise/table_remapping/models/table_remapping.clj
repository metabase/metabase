(ns metabase-enterprise.table-remapping.models.table-remapping
  "The copy of a warehouse table that SQL run in a remote sync worktree reads instead of the table."
  (:require
   [clojure.set :as set]
   [metabase-enterprise.table-remapping.db :as table-remapping.db]
   [metabase-enterprise.table-remapping.schema :as table-remapping.schema]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.util.malli :as mu]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(methodical/defmethod t2/table-name :model/TableRemapping [_model] :table_remapping)

(doto :model/TableRemapping
  (derive :metabase/model)
  (derive :hook/worktree-id))

;;; ----------------------------------------------------- Writes -----------------------------------------------------

(mu/defn save-table-remapping! :- :nil
  "Make `row` the TableRemapping of its Table in the current worktree, inserting it when there is none, and `field-ids`
  the Fields of its columns."
  [{:keys [table_id] :as row} :- ::table-remapping.schema/table-remapping.create
   field-ids                  :- [:set ::lib.schema.id/field]]
  (t2/with-transaction [_conn]
    (let [remapping-id (or (:id (table-remapping.db/remapping table_id))
                           (table-remapping.db/insert-remapping! row))
          old-ids      (table-remapping.db/remapping-field-ids remapping-id)]
      (table-remapping.db/delete-remapping-fields! remapping-id (set/difference old-ids field-ids))
      (table-remapping.db/insert-remapping-fields! remapping-id (set/difference field-ids old-ids))))
  nil)

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/TableRemapping [_model]
  {:skip? true})

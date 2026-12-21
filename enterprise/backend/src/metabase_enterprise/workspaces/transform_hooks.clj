(ns metabase-enterprise.workspaces.transform-hooks
  "Enterprise hooks that integrate the transform execution path with workspace isolation."
  (:require
   [metabase-enterprise.workspaces.core :as ws]
   [metabase-enterprise.workspaces.db :as ws.db]
   [metabase-enterprise.workspaces.remapping.core :as ws.remapping]
   [metabase-enterprise.workspaces.table-copy :as table-copy]
   [metabase-enterprise.workspaces.table-remapping :as ws.table-remapping]
   [metabase.app-db.core :as app-db]
   [metabase.driver.util :as driver.u]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.transforms-base.output :as transforms-base.output]
   [metabase.util.i18n :refer [tru]]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defenterprise writable-database-ids
  "Enterprise impl: the Databases of the workspace of the remote sync worktree of this thread. Without the workspaces
   feature the OSS fallback says that there are none, so nothing runs in the worktree."
  :feature :workspaces
  []
  (when-let [workspace (ws/current-workspace)]
    (set (keys workspace))))

(declare workspace-output)

(defrecord ^:private WorkspaceCopy [database-id target copy]
  transforms-base.output/TransformOutput
  (write-target [_output]
    copy)
  (check-current! [output]
    (ws.db/lock-worktree! (app-db/worktree-id))
    (when-not (= output (workspace-output database-id target))
      (throw (ex-info (tru "The workspace of this worktree changed while the transform ran. Run the transform again.")
                      {:status-code 409, :database-id database-id}))))
  (written! [output]
    (t2/with-transaction [_conn]
      (transforms-base.output/check-current! output)
      (ws.table-remapping/add-transform-target-mapping! database-id target)))
  (sync! [_output]
    (table-copy/sync-copy! (driver.u/lib-database database-id)
                           (select-keys target [:schema :name])
                           (select-keys copy [:schema :name])))
  (dropped! [_output]
    (ws.table-remapping/remove-transform-target-mapping! database-id target)))

(defenterprise workspace-output
  "Enterprise impl: a copy in the schema of the workspace, with the name that
   [[ws.table-remapping/transform-target-remapping]] derives from the schema and name of `target`, so that two targets
   with one name in different schemas have a copy each. A run records the `TableRemapping` that sends the reads of
   `target` to the copy once its write has returned, so a run that fails before that changes no read.

   Deliberately ungated on premium features: a token expiry must not make the transforms of a worktree overwrite the
   real tables."
  :feature :none
  [db-id target]
  (when (ws/database-workspace db-id)
    (->WorkspaceCopy db-id target (merge target (ws.table-remapping/transform-target-remapping db-id target)))))

(defenterprise rewrite-native-sql-for-workspace
  "Workspace-isolation SQL rewrite for the native-transform exec path. Reuses the same
   `rewrite-sql` primitive as the QP's Phase 2 middleware, so canonical refs in a native
   transform's SQL resolve to the same isolation-schema names the QP would emit.

   Short-circuits when no remappings are active for `db-id`.

   Deliberately ungated on premium features. See [[workspace-output]] for the
   rationale -- if a worktree has `TableRemapping` rows, isolation must engage
   regardless of token state."
  :feature :none
  [driver db-id sql]
  (if-not (ws.remapping/enabled-for-db? db-id)
    sql
    (let [remappings (ws.remapping/remappings-for-db db-id)]
      (if (empty? remappings)
        sql
        (ws.table-remapping/rewrite-sql driver sql (ws.table-remapping/table-replacements
                                                    driver (ws.db/database db-id) remappings))))))

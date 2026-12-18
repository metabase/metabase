(ns metabase-enterprise.workspaces.transform-hooks
  "Enterprise hooks that integrate the transform execution path with workspace isolation."
  (:require
   [metabase-enterprise.workspaces.core :as ws]
   [metabase-enterprise.workspaces.db :as ws.db]
   [metabase-enterprise.workspaces.remapping.core :as ws.remapping]
   [metabase-enterprise.workspaces.table-remapping :as ws.table-remapping]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.util.i18n :refer [tru]]))

(set! *warn-on-reflection* true)

(defn- retarget
  "Point `target` at the workspace to-spec: its schema and name replace the target's."
  [target {to-schema :schema to-name :name}]
  (assoc target :schema to-schema :name to-name))

(defenterprise workspace-transform-target
  "Enterprise impl of the read-only transform-target hook.

   When a `WorkspaceDatabase` is provisioned for `db-id`, the transform writes to the
   workspace's output namespace rather than the canonical target. Returns the target with
   `:schema` and `:name` rewritten to the to-side
   [[ws.table-remapping/transform-target-remapping]] computes, without recording anything.
   The remapped table name is derived deterministically from the canonical `(schema, name)`
   so that two source tables sharing a name across different schemas land at distinct
   warehouse identifiers in the single workspace namespace, and so that the row
   [[record-workspace-target-remapping!]] records later points at the same place.

   On a non-workspace instance the canonical target passes through unchanged. On a
   workspace instance, throws a 400 when the database has no `database-workspace-schema`,
   so that no production table is used as a transform's target: written, checked for
   existence, or dropped.

   Deliberately ungated on premium features: a token expiry shouldn't silently cause
   workspace transforms to overwrite production tables. If a `WorkspaceDatabase` is
   provisioned, the rewrite must apply."
  :feature :none
  [db-id target]
  ;; Read the workspace schema once and decide from that read. A second read could see a schema cleared since the
  ;; first, and return the canonical target on a workspace instance.
  (let [workspace-ns (ws/db-workspace-namespace db-id)]
    (cond
      (some? workspace-ns)
      (retarget target (ws.table-remapping/transform-target-remapping db-id target))

      (ws/workspace-mode?)
      (throw (ex-info (tru "Database {0} has no workspace schema (`database-workspace-schema`), and this instance is a workspace, so its transforms have no safe target."
                           db-id)
                      {:status-code 400 :database-id db-id}))

      :else
      target)))

(defenterprise record-workspace-target-remapping!
  "Enterprise impl: record the `TableRemapping` from the canonical transform `target` to its
   workspace copy via [[ws.table-remapping/add-transform-target-mapping!]] (idempotent, so a row
   from an earlier successful run stays as it was). A run calls this only once its write has
   returned, so a run that fails before writing leaves the canonical table's remapping state
   unchanged.

   Subsequent reads of the canonical `(schema, name)` pair resolve to the workspace copy via
   the QP middleware (see `metabase-enterprise.workspaces.query-processor.middleware`).
   Deliberately ungated on premium features, like [[workspace-transform-target]]."
  :feature :none
  [db-id target]
  (when (some? (ws/db-workspace-namespace db-id))
    (ws.table-remapping/add-transform-target-mapping! db-id target))
  nil)

(defenterprise rewrite-native-sql-for-workspace
  "Workspace-isolation SQL rewrite for the native-transform exec path. Reuses the same
   `rewrite-sql` primitive as the QP's Phase 2 middleware, so canonical refs in a native
   transform's SQL resolve to the same isolation-schema names the QP would emit.

   Short-circuits when no remappings are active for `db-id`.

   Deliberately ungated on premium features. See [[workspace-transform-target]] for the
   rationale -- if a workspace child has `TableRemapping` rows, isolation must engage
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

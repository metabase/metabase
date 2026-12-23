(ns metabase-enterprise.table-remapping.core
  "Table remapping in the remote sync worktree the current thread works in, see [[metabase.table-remapping.core]]."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.table-remapping.db :as table-remapping.db]
   [metabase-enterprise.table-remapping.schema :as table-remapping.schema]
   [metabase-enterprise.table-remapping.sql :as table-remapping.sql]
   [metabase.app-db.core :as app-db]
   [metabase.driver.util :as driver.u]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.query-processor.error-type :as qp.error-type]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]))

(set! *warn-on-reflection* true)

(mu/defn- table->copy :- ::table-remapping.sql/copies
  "`copies` in the form the SQL rewriter takes."
  [copies :- [:sequential ::table-remapping.schema/copy]]
  (into {}
        (map (fn [{:keys [from_schema from_table to_schema to_table]}]
               [{:schema from_schema :table from_table} {:schema to_schema :table to_table}]))
        copies))

(defn- check-names-no-isolation-schema
  "Throws when `sql`, as the user wrote it, mentions an isolation schema, whose tables only a rewrite may point at."
  [sql]
  (when (str/includes? (u/lower-case-en sql) driver.u/workspace-isolated-prefix)
    (throw (ex-info (tru "SQL can''t name the schema of a worktree directly.")
                    {:type qp.error-type/invalid-query}))))

(defenterprise remap-sql
  "`sql`, to run on the Database with `database-id`, with each table that has a copy in the current worktree replaced by
  the copy. Throws when the SQL names the isolation schema of a worktree, or can't be parsed."
  :feature :none
  [database-id sql]
  (if-not (and (app-db/non-default-worktree?) (string? sql))
    sql
    (do
      (check-names-no-isolation-schema sql)
      (if-let [copies (not-empty (table-remapping.db/copies database-id))]
        (let [{driver :engine :as database} (table-remapping.db/database database-id)]
          (table-remapping.sql/rewrite-sql
           driver sql (table-remapping.sql/table-replacements driver database (table->copy copies))))
        sql))))

(defenterprise remapped-database?
  "Whether the current worktree has copies of tables of the Database with `database-id`."
  :feature :none
  [database-id]
  (and (app-db/non-default-worktree?)
       (boolean (seq (table-remapping.db/copies database-id)))))

(defenterprise remapped-table-ids
  "The ids of the Tables of the Database with `database-id` that have a copy in any worktree."
  :feature :none
  [database-id]
  (app-db/with-all-worktrees-scope
    (into #{} (map :table_id) (table-remapping.db/copies database-id))))

(defenterprise cache-key
  "The current worktree and the copies it has in the Database with `database-id`, or nil in the main app."
  :feature :none
  [database-id]
  (when (app-db/non-default-worktree?)
    (into [(app-db/worktree-id)]
          (map (juxt :from_schema :from_table :to_schema :to_table))
          (table-remapping.db/copies database-id))))

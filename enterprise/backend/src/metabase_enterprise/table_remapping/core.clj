(ns metabase-enterprise.table-remapping.core
  "Table remapping in the remote sync worktree the current thread works in, see [[metabase.table-remapping.core]]."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.table-remapping.db :as table-remapping.db]
   [metabase-enterprise.table-remapping.models.table-remapping :as table-remapping]
   [metabase-enterprise.table-remapping.schema :as table-remapping.schema]
   [metabase-enterprise.table-remapping.sql :as table-remapping.sql]
   [metabase.app-db.core :as app-db]
   [metabase.driver :as driver]
   [metabase.driver.connection :as driver.conn]
   [metabase.driver.util :as driver.u]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.query-processor.error-type :as qp.error-type]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.search.core :as search]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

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

(defn- current-worktree []
  (remote-sync/worktree (app-db/worktree-id)))

(defn- worktree-with-isolation-schema?
  "Whether the current worktree was created with an isolation schema, which its transforms write to."
  []
  (boolean (:use_isolation_schema (current-worktree))))

(defenterprise worktree-isolation-schema
  "The isolation schema of the current worktree, which its transforms write to, or nil when it has none, as in the main
  app."
  :feature :none
  []
  (when (app-db/non-default-worktree?)
    (:isolation_schema (current-worktree))))

(defenterprise can-run-transforms?
  "Whether transforms can run in the current worktree: the main app, or a worktree created with an isolation schema."
  :feature :none
  []
  (or (not (app-db/non-default-worktree?))
      (worktree-with-isolation-schema?)))

(defenterprise check-can-have-copies
  "Throws a 400 unless the current worktree can have copies of the tables of `schema` in `database`."
  :feature :none
  [{driver :engine :as database} schema]
  (when-not (worktree-with-isolation-schema?)
    (throw (ex-info (tru "Transforms can''t run in this worktree. Create a worktree that allows transform runs.")
                    {:status-code 400})))
  (when-not (and schema
                 (isa? driver/hierarchy driver :sql)
                 (driver.u/supports? driver :schemas database))
    (throw (ex-info (tru "Transforms that write to this database can''t run in a worktree.")
                    {:status-code 400}))))

(defenterprise copy-of-table
  "The `:schema` and `:name` of the copy of `table`, a Table, in the current worktree, new ones when it has none, and
  whether SQL reads it already as `:recorded?`."
  :feature :none
  [{table-id :id}]
  (if-let [{:keys [to_schema to_table]} (table-remapping.db/remapping table-id)]
    {:schema to_schema, :name to_table, :recorded? true}
    {:schema    (:isolation_schema (current-worktree))
     :name      (str/replace (str (random-uuid)) "-" "")
     :recorded? false}))

(defenterprise record-copy!
  "Make SQL that runs in the current worktree read `copy` instead of the Table with `table-id`, which search in the
  worktree finds from now on, and the Fields with `field-ids` those of the Table there."
  :feature :none
  [table-id {:keys [schema recorded?] table-name :name} field-ids]
  (table-remapping/save-table-remapping! {:table_id table-id, :to_schema schema, :to_table table-name} field-ids)
  (when-not recorded?
    (search/bulk-update! [(t2/instance :model/Table {:id table-id})])))

(mu/defn drop-isolation-schemas! :- :nil
  "Drop the schemas that the transforms of the worktrees with `worktree-ids` wrote to, with everything in them, in each
  Database where the worktrees have copies of tables. Throws when a schema can't be dropped."
  [worktree-ids :- [:sequential ms/PositiveInt]]
  (doseq [worktree-id                     worktree-ids
          {:keys [database_id to_schema]} (app-db/with-worktree-scope worktree-id
                                            (table-remapping.db/isolation-schemas))
          :let                            [{driver :engine :as database} (driver.u/lib-database database_id)]]
    (app-db/with-default-worktree-scope
      (driver.conn/with-write-connection
        (driver/drop-schema-if-exists! driver (driver/connection-spec driver database) to_schema)))))

(defenterprise remapped-table-ids
  "The ids of the Tables of the Database with `database-id` that have a copy in any worktree."
  :feature :none
  [database-id]
  (app-db/with-all-worktrees-scope
    (into #{} (map :table_id) (table-remapping.db/copies database-id))))

(defenterprise copy-only-table-ids
  "The ids of the Tables that the worktree with `worktree-id` has a copy of and that are inactive in the main app."
  :feature :none
  [worktree-id]
  (app-db/with-all-worktrees-scope
    (table-remapping.db/copy-only-table-ids worktree-id)))

(defenterprise cache-key
  "The current worktree and the copies it has in the Database with `database-id`, or nil in the main app."
  :feature :none
  [database-id]
  (when (app-db/non-default-worktree?)
    (into [(app-db/worktree-id)]
          (map (juxt :from_schema :from_table :to_schema :to_table))
          (table-remapping.db/copies database-id))))

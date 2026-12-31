(ns metabase-enterprise.remote-sync.table-remapping
  "Table remapping: in a remote sync worktree, a transform run writes to a replacement of its target table, and the
  queries of the worktree read the replacement in place of the original."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.remote-sync.db :as remote-sync.db]
   [metabase-enterprise.remote-sync.models.remote-sync-table-remapping :as remote-sync-table-remapping]
   [metabase-enterprise.remote-sync.schema :as remote-sync.schema]
   [metabase-enterprise.remote-sync.settings :as remote-sync.settings]
   [metabase-enterprise.table-remapping.core :as table-remapping]
   [metabase.api.common :as api]
   [metabase.app-db.core :as mdb]
   [metabase.driver.util :as driver.u]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.query-processor.error-type :as qp.error-type]
   [metabase.settings.core :as setting]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]))

;;; ---------------------------------------------------- Queries -----------------------------------------------------

(mu/defn- remappings :- [:sequential ::remote-sync.schema/table-remapping]
  "The remappings that the current worktree has for the Database with `database-id`, none in the default worktree."
  [database-id :- ::lib.schema.id/database]
  (if (mdb/non-default-worktree?)
    (remote-sync.db/table-remappings-of-database (mdb/worktree-id) database-id)
    []))

(mu/defn- remapped-sql :- :string
  "`sql` with the tables that `rows`, remappings of `database`, replace pointed at their replacements. Throws an
  `invalid-query` error when `sql` can't be parsed, a 400 with `sql` in its message, or when
  [[table-remapping/rewrite-sql]] refuses `sql`."
  [database :- (ms/InstanceOf :model/Database)
   sql      :- :string
   rows     :- [:sequential ::remote-sync.schema/table-remapping]]
  (let [driver      (:engine database)
        table-specs (u/index-by (fn [row] {:schema (:from_schema row), :table (:from_table_name row)})
                                (fn [row] {:schema (:to_schema row), :table (:to_table_name row)})
                                rows)]
    (try
      (table-remapping/rewrite-sql driver sql (table-remapping/table-replacements driver database table-specs))
      (catch clojure.lang.ExceptionInfo e
        (when-not (= qp.error-type/qp (:type (ex-data e)))
          (throw e))
        ;; without the cause, whose message is the parser's own text: a query would show that as its error
        (throw (ex-info (tru (str "Metabase can''t find the remapped tables in this SQL, so it didn''t run the SQL. "
                                  "Check it for syntax errors, or simplify it: {0}")
                             sql)
                        {:type qp.error-type/invalid-query, :status-code 400}))))))

(defenterprise remap-sql
  "`sql` with other table names, so that it reads the replacements of the tables of the Database with `database-id`
  that the current worktree remaps. `sql` as given when the worktree remaps no table of that Database, and without the
  remote sync feature. When the worktree remaps such a table, throws an `invalid-query` error if `sql` can't be parsed,
  names, without a schema, a table that may be a remapped one, or names a remapped table where its replacement can't
  stand."
  :feature :remote-sync
  [database-id sql]
  (if-let [rows (when (string? sql)
                  (seq (remappings database-id)))]
    (remapped-sql (remote-sync.db/database database-id) sql (vec rows))
    sql))

;;; ----------------------------------------------------- Names ------------------------------------------------------

(def ^:private replacement-schema
  "The schema of every new replacement table. Sync leaves it out."
  driver.u/isolation-schema-prefix)

(mu/defn- replacement-name :- :string
  "A new name for a replacement table: a random UUID without its hyphens."
  []
  (str/replace (str (random-uuid)) "-" ""))

(mu/defn- remapping-enabled? :- :boolean
  "Whether `database` has table remapping on."
  [database :- (ms/InstanceOf :model/Database)]
  (setting/with-database database
    (remote-sync.settings/database-table-remapping-enabled)))

;;; --------------------------------------------------- Replacements -------------------------------------------------

(defenterprise replaceable-database-ids
  "Those of `database-ids` whose settings let transforms write to replacement tables, as a set."
  :feature :remote-sync
  [database-ids]
  (into #{} (comp (filter remapping-enabled?) (map :id)) (remote-sync.db/databases database-ids)))

(defenterprise ensure-replacement!
  "The schema and name, as `{:schema :name}`, of the table that runs in the current worktree write to in place of the
  table `target`, a map with `:schema` and `:name`, of the Database with `database-id`. The first call records the
  replacement, which the first run that writes to it creates. Throws a 400 when the Database has table remapping off,
  or when the schema of `target` starts with `mb__isolation`, as the schema of a replacement does. Returns nil in the
  default worktree, in the scope of every worktree, and without the remote sync feature."
  :feature :remote-sync
  [database-id {:keys [schema], table-name :name}]
  (when (mdb/non-default-worktree?)
    (when-not (remapping-enabled? (remote-sync.db/database database-id))
      (throw (ex-info (tru (str "Running transforms in worktrees is turned off for this database. "
                                "Only databases with schemas support it."))
                      {:status-code 400})))
    (let [remapping (or (remote-sync.db/table-remapping-of-original
                         {:database_id database-id :schema schema :name table-name})
                        (first (remote-sync-table-remapping/create-remote-sync-table-remappings!
                                [{:database_id     database-id
                                  :from_schema     schema
                                  :from_table_name table-name
                                  :to_schema       replacement-schema
                                  :to_table_name   (replacement-name)
                                  :creator_id      api/*current-user-id*}])))]
      {:schema (:to_schema remapping) :name (:to_table_name remapping)})))

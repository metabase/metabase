(ns metabase-enterprise.remote-sync.table-remapping
  "Table remapping: in a remote sync worktree, a transform run writes to a replacement of its target table, and the
  queries of the worktree read the replacement in place of the original."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.remote-sync.db :as remote-sync.db]
   [metabase-enterprise.remote-sync.models.remote-sync-table-remapping :as remote-sync-table-remapping]
   [metabase-enterprise.remote-sync.replacement-tables :as replacement-tables]
   [metabase-enterprise.remote-sync.schema :as remote-sync.schema]
   [metabase-enterprise.remote-sync.settings :as remote-sync.settings]
   [metabase-enterprise.table-remapping.sql :as table-remapping.sql]
   [metabase.api.common :as api]
   [metabase.app-db.cluster-lock :as cluster-lock]
   [metabase.app-db.core :as mdb]
   [metabase.driver.impl :as driver.impl]
   [metabase.lib.core :as lib]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.settings.core :as setting]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

;;; ---------------------------------------------------- Queries -----------------------------------------------------

(mu/defn- remappings :- [:sequential ::remote-sync.schema/table-remapping]
  "The remappings that the current worktree has for the Database with `database-id`, none in the default worktree."
  [database-id :- ::lib.schema.id/database]
  (if (mdb/non-default-worktree?)
    (remote-sync.db/table-remappings-of-database (mdb/worktree-id) database-id)
    []))

(defenterprise remapped-tables
  "The names of the tables of the Database with `database-id` that have a replacement in the current worktree, each with
  the names of its replacement, as JSON-encodable data, or nil when there are none."
  :feature :none
  [database-id]
  (not-empty (mapv (juxt :from_schema :from_table_name :to_schema :to_table_name) (remappings database-id))))

(mu/defn- may-name? :- :boolean
  "Whether `sql` may name the table `table-name`, in upper or lower case. Always true when the name has a character
  other than an ASCII letter, a digit, an underscore, a space or a hyphen, and when `sql` has a name with Unicode
  escapes (`U&\"...\"`), because the name can then be written in another way."
  [sql        :- :string
   table-name :- :string]
  (or (not (re-matches #"[\w -]+" table-name))
      (some? (re-find #"(?i)U&\"" sql))
      (str/includes? (u/lower-case-en sql) (u/lower-case-en table-name))))

(defenterprise remap-sql
  "`sql` with the remapped tables of the Database with `database-id` that it names replaced."
  :feature :none
  [database-id sql]
  (let [rows (when (string? sql)
               (remappings database-id))]
    ;; the rewriter writes the whole SQL again, which can change more than the names, so SQL that can't name such a
    ;; table skips it
    (if (some #(may-name? sql (:from_table_name %)) rows)
      (let [{driver :engine :as database} (remote-sync.db/database database-id)
            table-specs                   (into {}
                                                (map (fn [row]
                                                       [{:schema (:from_schema row), :table (:from_table_name row)}
                                                        {:schema (:to_schema row), :table (:to_table_name row)}]))
                                                rows)]
        (table-remapping.sql/rewrite-sql driver sql
                                         (table-remapping.sql/table-replacements driver database table-specs)))
      sql)))

;;; ----------------------------------------------------- Names ------------------------------------------------------

(def ^:private min-branch-bytes
  "The fewest bytes of the branch that a replacement name keeps when it is shortened, however long the table name is."
  10)

(mu/defn- name-part :- :string
  "`s` with an underscore for each run of characters that are not ASCII letters or digits."
  [s :- :string]
  (str/replace s #"[^A-Za-z0-9]+" "_"))

(mu/defn- replacement-name :- :string
  "The name of the replacement table: <branch>_<schema>_<table>_<hash>, without the schema when it is nil. It has the
  branch and not the worktree id, because instances that share a schema, as in CI, can have the same ids. The hash
  keeps names apart that are otherwise the same, such as those of the branches `a-b` and `a_b`. A name has at most
  [[driver.impl/default-alias-max-length-bytes]] bytes, which every database allows. A longer one loses the end of
  the branch first, down to [[min-branch-bytes]], and then the end of the schema and table name.

  Only ASCII letters, digits and underscores are in the name: it goes into the SQL of queries, and the author of a
  transform chooses `table-name`."
  [branch     :- :string
   schema     :- [:maybe :string]
   table-name :- :string]
  (let [hash-part    (str "_" (lib/crc32-checksum (pr-str [branch schema table-name])))
        table-part   (str/join "_" (map name-part (remove nil? [schema table-name])))
        max-bytes    (- driver.impl/default-alias-max-length-bytes (count hash-part))
        branch-bytes (max min-branch-bytes (- max-bytes (u/string-byte-count table-part) 1))
        branch-part  (-> branch
                         u/lower-case-en
                         name-part
                         (u/truncate-string-to-byte-count branch-bytes))]
    (-> (str branch-part "_" table-part)
        (u/truncate-string-to-byte-count max-bytes)
        (str hash-part))))

(mu/defn- replacement-schema :- [:maybe :string]
  "The schema for new replacement tables in `database`, or nil when none is set or `database` has table remapping off."
  [database :- (ms/InstanceOf :model/Database)]
  (setting/with-database database
    (when (remote-sync.settings/database-transform-table-remapping-enabled)
      (u/not-blank (remote-sync.settings/database-transform-table-remapping-schema)))))

;;; --------------------------------------------------- Replacements -------------------------------------------------

(mu/defn- create-replacement! :- ::remote-sync.schema/table-remapping
  "Record a replacement in `to-schema` for the table `original` in the current worktree, and return the remapping. The
  replacement table is created by the first run that writes to it. Takes a cluster lock and looks for a remapping again
  under it, so that two runs at the same time get one replacement."
  [{database-id :database_id, :keys [schema], table-name :name, :as original} :- ::remote-sync.schema/table-name
   to-schema                                                    :- :string]
  (let [branch (remote-sync.db/worktree-branch (mdb/worktree-id))]
    (cluster-lock/with-cluster-lock ::create-replacement
      (or (remote-sync.db/table-remapping-of-original original)
          (first (remote-sync-table-remapping/create-remote-sync-table-remappings!
                  [{:database_id     database-id
                    :from_schema     schema
                    :from_table_name table-name
                    :to_schema       to-schema
                    :to_table_name   (replacement-name branch schema table-name)
                    :creator_id      api/*current-user-id*}]))))))

(defenterprise replaceable-database-ids
  "Those of `database-ids` whose settings let transforms write to replacement tables, as a set."
  :feature :remote-sync
  [database-ids]
  (into #{} (comp (filter replacement-schema) (map :id)) (remote-sync.db/databases database-ids)))

(defenterprise replacement-table
  "The stored Table of the replacement that the current worktree has for the table `schema`.`table-name` of the Database
  with `database-id`, or nil: before the first run has synced it, the replacement has no Table. Nil in the default
  worktree."
  :feature :remote-sync
  [database-id schema table-name]
  (when (mdb/non-default-worktree?)
    (when-let [remapping (remote-sync.db/table-remapping-of-original
                          {:database_id database-id :schema schema :name table-name})]
      (remote-sync.db/stored-table
       {:database_id database-id :schema (:to_schema remapping) :name (:to_table_name remapping)}))))

(defenterprise replaced-table?
  "Whether the table `schema`.`table-name` of the Database with `database-id` has a replacement in the current
  worktree."
  :feature :remote-sync
  [database-id schema table-name]
  (and (mdb/non-default-worktree?)
       (some? (remote-sync.db/table-remapping-of-original
               {:database_id database-id :schema schema :name table-name}))))

(mu/defn- replacement-schemas :- [:set [:tuple ::lib.schema.id/database :string]]
  "The Database id and schema pairs of the schemas for replacement tables of the Databases with `database-ids`."
  [database-ids :- [:sequential ::lib.schema.id/database]]
  (if (and (seq database-ids) (remote-sync.settings/worktrees-enabled?))
    (into #{}
          (keep (fn [database]
                  (when-let [schema (replacement-schema database)]
                    [(:id database) schema])))
          (remote-sync.db/databases database-ids))
    #{}))

(defenterprise remove-replacement-tables
  "`tables`, Tables or other maps with `:db_id` and `:schema`, without those in the schema for replacement tables of
  their Database."
  :feature :remote-sync
  [tables]
  (let [schemas (replacement-schemas (into [] (comp (keep :db_id) (distinct)) tables))]
    (cond->> tables
      (seq schemas) (remove (comp schemas (juxt :db_id :schema))))))

(defenterprise ensure-replacement!
  "The schema and name, as `{:schema :name}`, of the table that runs in the current worktree write to in place of the
  table `target`, a map with `:schema` and `:name`, of the Database with `database-id`. The first call records the
  replacement. Throws a 400 when the settings of the Database don't allow replacement tables, or when `target` is itself
  a replacement. Returns nil in the default worktree."
  :feature :remote-sync
  [database-id {:keys [schema], table-name :name}]
  (when (mdb/non-default-worktree?)
    (let [to-schema (replacement-schema (remote-sync.db/database database-id))
          original  {:database_id database-id :schema schema :name table-name}]
      (when-not to-schema
        (throw (ex-info (tru "Transforms can''t run in worktrees until table remapping is set up for this database.")
                        {:status-code 400})))
      (let [remapping (or (remote-sync.db/table-remapping-of-original original)
                          (create-replacement! original to-schema))]
        {:schema (:to_schema remapping) :name (:to_table_name remapping)}))))

(mu/defn delete-replacement! :- :nil
  "Delete `remapping`, one of the current worktree, so that queries in the worktree read the original table again; the
  next run of its transform there creates a new replacement. Then drops the replacement in the warehouse and deletes
  its Table. When the replacement can't be dropped, throws and keeps the remapping. Throws a 409 while a transform runs
  in the worktree."
  [{remapping-id :id, :as remapping} :- ::remote-sync.schema/table-remapping]
  (when (remote-sync.db/active-transform-run-exists?)
    (throw (ex-info (tru "A transform is running. Try again when it has finished.") {:status-code 409})))
  (t2/with-transaction [_conn]
    (remote-sync-table-remapping/delete-remote-sync-table-remappings! [remapping-id])
    (replacement-tables/delete-replacement-tables! [remapping])))

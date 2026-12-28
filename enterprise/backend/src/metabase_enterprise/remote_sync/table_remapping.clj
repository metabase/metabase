(ns metabase-enterprise.remote-sync.table-remapping
  "Table remapping: in a remote sync worktree, a transform run writes to a replacement of its target table, and the
  queries of the worktree read the replacement in place of the original."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.remote-sync.db :as remote-sync.db]
   [metabase-enterprise.remote-sync.models.remote-sync-table-remapping :as remote-sync-table-remapping]
   [metabase-enterprise.remote-sync.schema :as remote-sync.schema]
   [metabase-enterprise.remote-sync.settings :as remote-sync.settings]
   [metabase.api.common :as api]
   [metabase.app-db.cluster-lock :as cluster-lock]
   [metabase.app-db.core :as mdb]
   [metabase.driver.impl :as driver.impl]
   [metabase.lib.core :as lib]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.settings.core :as setting]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]))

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

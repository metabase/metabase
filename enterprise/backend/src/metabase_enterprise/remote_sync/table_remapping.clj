(ns metabase-enterprise.remote-sync.table-remapping
  "Table remapping: in a remote sync worktree, a transform run writes to a replacement of its target table, and the
  worktree shows the replacement in place of the original."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.remote-sync.db :as remote-sync.db]
   [metabase-enterprise.remote-sync.models.remote-sync-table-remapping :as remote-sync-table-remapping]
   [metabase-enterprise.remote-sync.replacement-tables :as replacement-tables]
   [metabase-enterprise.remote-sync.schema :as remote-sync.schema]
   [metabase-enterprise.remote-sync.settings :as remote-sync.settings]
   [metabase-enterprise.remote-sync.tasks :as remote-sync.tasks]
   [metabase-enterprise.table-remapping.sql :as table-remapping.sql]
   [metabase.api.common :as api]
   [metabase.app-db.core :as mdb]
   [metabase.driver.impl :as driver.impl]
   [metabase.driver.util :as driver.u]
   [metabase.lib.core :as lib]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.serialization.core :as serialization]
   [metabase.settings.core :as setting]
   [metabase.sync.core :as sync]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [metabase.warehouse-schema.models.field :as field]
   [metabase.warehouse-schema.models.field-user-settings :as field-user-settings]
   [metabase.warehouse-schema.models.table-user-settings :as table-user-settings]
   [metabase.warehouse-schema.schema :as warehouse-schema.schema]))

(set! *warn-on-reflection* true)

;;; ---------------------------------------------------- Queries -----------------------------------------------------

(mu/defn- table-names :- [:sequential ::remote-sync.schema/table-remapping.names]
  "The names of the remapped Tables of the Database with `database-id`, none in the default worktree."
  [database-id :- ::lib.schema.id/database]
  (if (mdb/non-default-worktree?)
    (remote-sync.db/table-remapping-names (mdb/worktree-id) database-id)
    []))

(defenterprise remapped-tables
  "The names of the Tables of the Database with `database-id` that have a replacement in the current worktree, each with
  the names of its replacement, as JSON-encodable data, or nil when there are none."
  :feature :none
  [database-id]
  (not-empty (mapv (juxt :from_schema :from_name :to_schema :to_name) (table-names database-id))))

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
  (let [remappings (when (string? sql)
                     (table-names database-id))]
    ;; the rewriter writes the whole SQL again, which can change more than the names, so SQL without such a name
    ;; skips it
    (if (some #(may-name? sql (:from_name %)) remappings)
      (let [{driver :engine :as database} (remote-sync.db/database database-id)
            table-specs                   (into {}
                                                (map (fn [{:keys [from_schema from_name to_schema to_name]}]
                                                       [{:schema from_schema, :table from_name}
                                                        {:schema to_schema, :table to_name}]))
                                                remappings)]
        (table-remapping.sql/rewrite-sql driver sql (table-remapping.sql/table-replacements driver database table-specs)))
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
  the branch first, down to [[min-branch-bytes]], and then the end of the table name.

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

;;; -------------------------------------------------- Replacing ids -------------------------------------------------

(mu/defn- worktree-entities :- [:map-of :any :map]
  "The entities of all rows of the models remote sync syncs in the current worktree, by key. Leaves out the rows that
  can't be exported, such as one that refers to something that was deleted or that the worktree doesn't show."
  []
  (into {}
        (mapcat (fn [model]
                  (let [rows (remote-sync.db/rows model)]
                    (keep (fn [[k entity]]
                            (if (instance? Throwable entity)
                              (log/warnf "Leaving %s as it is: %s" (pr-str k) (ex-message entity))
                              [k entity]))
                          (map vector (serialization/row-keys model rows) (serialization/export-batch model rows))))))
        (remote-sync/exported-models)))

(mu/defn- delete-user-settings! :- :nil
  "Delete the settings that the current worktree has for the Table with `table-id` and its Fields."
  [table-id :- ::lib.schema.id/table]
  (field-user-settings/delete-field-user-settings!
   (field-user-settings/ids-of-fields (mapv :id (remote-sync.db/fields-of-table table-id))))
  (table-user-settings/delete-table-user-settings! (table-user-settings/ids-of-tables [table-id])))

(defn- replace-ids!
  "Makes the content of the current worktree refer to the Table that has the name of the Table with `table-id` after
  `change-names!`, a function that gives the name to another Table, in place of the one with `table-id`. One
  transaction, which returns what `change-names!` returns."
  [table-id change-names!]
  (serialization/with-import-transaction
    (let [entities (worktree-entities)
          result   (change-names!)]
      (serialization/load-all (keys entities) #(mapv entities %))
      ;; settings are identified by their Table or Field, so the load added new ones and kept these
      (delete-user-settings! table-id)
      result)))

;;; --------------------------------------------------- Replacements -------------------------------------------------

(defn- copied-field
  "The row of an inactive copy of `field` in the Table with `table-id`. Has no fingerprint, since the data of
  the copy differs, and keeps the rest, such as the semantic type."
  [field table-id parent-id]
  (-> (into {} field)
      (dissoc :id :created_at :updated_at :unique_field_helper
              :fingerprint :fingerprint_version :fingerprint_origin :last_analyzed :dimension_interestingness)
      (assoc :table_id table-id, :parent_id parent-id, :active false)))

(mu/defn- copy-fields! :- :nil
  "Give the Table with `to-id` an inactive copy of each Field of the Table with `from-id` that it lacks. Defective duplicates
  get no copy."
  [from-id :- ::lib.schema.id/table
   to-id   :- ::lib.schema.id/table]
  (mdb/with-default-worktree-scope
    (let [location  (juxt :name :parent_id)
          by-parent (group-by :parent_id (remote-sync.db/fields-of-table from-id))]
      ;; parents first: `copies` has the id of the copy of each Field of the level above
      (loop [copies    {nil nil}
             known-ids (into {} (map (juxt location :id)) (remote-sync.db/fields-of-table to-id))]
        (let [rows (for [[parent-id copy-id] copies
                         field               (by-parent parent-id)]
                     [(:id field) (copied-field field to-id copy-id)])]
          (when (seq rows)
            (let [created   (field/create-fields! (into [] (comp (map second) (remove (comp known-ids location))) rows))
                  known-ids (into known-ids (map (juxt location :id)) created)]
              (recur (into {} (map (fn [[id row]] [id (known-ids (location row))])) rows)
                     known-ids))))))))

(mu/defn- create-replacement! :- ::warehouse-schema.schema/table
  "Create the replacement of the Table `original` in `to-schema` for the current worktree, and make the content of the
  worktree refer to it. Returns its Table as it is stored."
  [{original-id :id, database-id :db_id, :keys [schema], table-name :name} :- ::warehouse-schema.schema/table
   to-schema                                                               :- :string]
  (when (remote-sync.db/replacement-table? original-id)
    (throw (ex-info (tru "The table \"{0}\" is the replacement of another table. Choose another target." table-name)
                    {:status-code 400})))
  (let [branch (:branch (remote-sync.db/worktree-by-id (mdb/worktree-id)))]
    (replace-ids!
     original-id
     (fn []
       (let [replacement (sync/ensure-table! (driver.u/lib-database database-id)
                                             {:schema to-schema
                                              :name   (replacement-name branch schema table-name)})]
         ;; the hash in the name is short, and the author of a transform chooses the table name
         (when (or (:active replacement) (remote-sync.db/replacement-table? (:id replacement)))
           (throw (ex-info (tru "The table \"{0}\" exists already, so it can''t replace \"{1}\". Choose another target."
                                (:name replacement) table-name)
                           {:status-code 400})))
         (copy-fields! original-id (:id replacement))
         (remote-sync-table-remapping/create-remote-sync-table-remapping!
          {:from_table_id original-id
           :to_table_id   (:id replacement)
           :creator_id    api/*current-user-id*})
         replacement)))))

(defenterprise replaceable-database-ids
  "Those of `database-ids` whose settings let transforms write to replacement tables, as a set."
  :feature :remote-sync
  [database-ids]
  (into #{} (comp (filter replacement-schema) (map :id)) (remote-sync.db/databases database-ids)))

(defenterprise ensure-replacement!
  "The Table that runs in the current worktree write in place of `original`, a stored Table, as it is stored. The first
  call creates it and makes the content of the worktree refer to it. Throws a 400 when the settings of the Database
  don't allow replacement tables. Returns nil in the default worktree."
  :feature :remote-sync
  [original]
  (when (mdb/non-default-worktree?)
    (let [schema (or (replacement-schema (remote-sync.db/database (:db_id original)))
                     (throw (ex-info (tru "Transforms can''t run in worktrees until table remapping is set up for this database.")
                                     {:status-code 400})))]
      (or (remote-sync.db/replacement-table (:id original))
          (remote-sync.tasks/do-between-tasks
           #(or (remote-sync.db/replacement-table (:id original))
                (create-replacement! original schema)))))))

(mu/defn delete-replacement! :- :nil
  "Delete `remapping`, one of the current worktree, and make the content of the worktree refer to the original Table
  again. Then drops the replacement in the warehouse and deletes its Table. Throws a 409 while a transform runs in the
  worktree."
  [{remapping-id :id, replacement-id :to_table_id} :- ::remote-sync.schema/table-remapping]
  (remote-sync.tasks/do-between-tasks
   (fn []
     (when (remote-sync.db/active-transform-run-exists?)
       (throw (ex-info (tru "A transform is running. Try again when it has finished.") {:status-code 409})))
     (replace-ids!
      replacement-id
      (fn []
        (remote-sync-table-remapping/delete-remote-sync-table-remapping! remapping-id)
        (remote-sync.db/forget-target-table! replacement-id)
        nil))
     (replacement-tables/delete-replacement-tables! (vec (vals (remote-sync.db/stored-tables [replacement-id])))))))

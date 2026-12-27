(ns metabase-enterprise.transform-table-remapping.transforms
  "Replacements for the target tables of transforms, by the settings of their Database."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.transform-table-remapping.db :as transform-table-remapping.db]
   [metabase-enterprise.transform-table-remapping.models.transform-table-remapping :as transform-table-remapping]
   [metabase-enterprise.transform-table-remapping.schema :as transform-table-remapping.schema]
   [metabase.api.common :as api]
   [metabase.app-db.cluster-lock :as cluster-lock]
   [metabase.app-db.core :as app-db]
   [metabase.driver.impl :as driver.impl]
   [metabase.lib.core :as lib]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.settings.core :as setting]
   [metabase.transform-table-remapping.core :as transform-table-remapping.core]
   [metabase.transform-table-remapping.settings :as transform-table-remapping.settings]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]))

(set! *warn-on-reflection* true)

(mu/defn- replacement-schema :- [:maybe :string]
  "The schema for replacement tables in `database`, or nil when none is set or the Database has remapping off."
  [database :- (ms/InstanceOf :model/Database)]
  (setting/with-database database
    (when (transform-table-remapping.settings/database-transform-table-remapping-enabled)
      (u/not-blank (transform-table-remapping.settings/database-transform-table-remapping-schema)))))

(defenterprise transform-table-remapping-database-ids
  "Those of `database-ids` whose Database has table remapping on and a schema for it."
  :feature :transform-table-remapping
  [database-ids]
  (into #{} (comp (filter replacement-schema) (map :id)) (vals (transform-table-remapping.db/databases database-ids))))

(mu/defn- current-branch :- [:maybe :string]
  "The git branch of the current worktree. In the default one it is the `git-sync-branch` setting, which can be nil."
  []
  (if (app-db/non-default-worktree?)
    (transform-table-remapping.db/worktree-branch (app-db/worktree-id))
    (setting/get :git-sync-branch)))

(def ^:private min-branch-bytes
  "The fewest bytes of the branch that a replacement name keeps when it is shortened, however long the table name is."
  10)

(mu/defn- name-part :- :string
  "`s` with an underscore for each run of characters that are not ASCII letters or digits."
  [s :- :string]
  (str/replace s #"[^A-Za-z0-9]+" "_"))

(mu/defn- replacement-name :- ::transform-table-remapping.schema/replacement-table-name
  "The name of the replacement table: <branch>_<schema>_<table>_<hash>, without the parts that are nil. It has the
  branch and not the worktree ID, because instances that share a schema, as in CI, can have the same IDs. The hash
  keeps names apart that are otherwise the same, such as those of the branches `a-b` and `a_b`. A name has at most
  [[driver.impl/default-alias-max-length-bytes]] bytes, which every database allows. A longer one loses the end of
  the branch first, down to [[min-branch-bytes]], and then the end of the table name.

  Only ASCII letters, digits and underscores are in the name: it goes into the SQL of queries, and the author of a
  transform chooses `table-name`."
  [branch     :- [:maybe :string]
   schema     :- [:maybe :string]
   table-name :- :string]
  (let [hash-part    (str "_" (lib/crc32-checksum (pr-str [branch schema table-name])))
        table-part   (str/join "_" (map name-part (remove nil? [schema table-name])))
        max-bytes    (- driver.impl/default-alias-max-length-bytes (count hash-part))
        branch-bytes (max min-branch-bytes (- max-bytes (u/string-byte-count table-part) 1))
        branch-part  (some-> branch
                             u/lower-case-en
                             name-part
                             (u/truncate-string-to-byte-count branch-bytes))]
    (-> (str/join "_" (remove nil? [branch-part table-part]))
        (u/truncate-string-to-byte-count max-bytes)
        (str hash-part))))

(defenterprise transform-target-replacement!
  "The replacement of a table. Creates the remapping when there is none, with a replacement in the
  `database-transform-table-remapping-schema` of the Database. Returns nil when the Database has remapping off or has
  no such schema."
  :feature :transform-table-remapping
  [database-id schema table-name]
  (let [database (transform-table-remapping.db/database database-id)]
    (when-let [to-schema (some-> database replacement-schema)]
      ;; Transforms can run at once. The lock keeps two of them from remapping the same table twice, and from making
      ;; the replacement of one the original of the other.
      (cluster-lock/with-cluster-lock ::transform-target-replacement
        (or ((transform-table-remapping.core/replacements [database-id]) [database-id schema table-name])
            (let [to-name (replacement-name (current-branch) schema table-name)]
              (transform-table-remapping/create-transform-table-remappings! [{:database_id     database-id
                                                                              :from_schema     schema
                                                                              :from_table_name table-name
                                                                              :to_schema       to-schema
                                                                              :to_table_name   to-name
                                                                              :creator_id      api/*current-user-id*}])
              {:schema to-schema, :name to-name}))))))

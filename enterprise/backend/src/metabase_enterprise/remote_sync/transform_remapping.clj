(ns metabase-enterprise.remote-sync.transform-remapping
  "The enterprise side of [[metabase.remote-sync.transform-remapping]]: a transform that runs in a worktree gets a
  remapping of its target table, by the settings of its Database."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.remote-sync.db :as remote-sync.db]
   [metabase-enterprise.table-remapping.models.table-remapping :as table-remapping]
   [metabase.api.common :as api]
   [metabase.app-db.cluster-lock :as cluster-lock]
   [metabase.app-db.core :as mdb]
   [metabase.driver :as driver]
   [metabase.premium-features.core :as premium-features :refer [defenterprise]]
   [metabase.table-remapping.core :as table-remapping.core]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]))

(set! *warn-on-reflection* true)

(mu/defn- remapping-schema :- [:maybe :string]
  "The schema for replacement tables in `database`, or nil when none is set or transform remapping is off."
  [{{:keys [database-transform-remapping-enabled database-transform-remapping-schema]} :settings}
   :- (ms/InstanceOf :model/Database)]
  (when (and database-transform-remapping-enabled
             (not (str/blank? database-transform-remapping-schema))
             (premium-features/has-feature? :table-remapping))
    database-transform-remapping-schema))

(defenterprise transform-remapping-database-ids
  "Those of `database-ids` whose Database has transform remapping on and a schema for it."
  :feature :remote-sync
  [database-ids]
  (into #{} (comp (filter remapping-schema) (map :id)) (remote-sync.db/databases database-ids)))

(def ^:private min-branch-bytes
  "How much of the branch stays in a replacement name that is too long, however long the table name is."
  10)

(mu/defn- replacement-name :- :string
  "The name of the replacement table: <branch>_<schema>_<table>_<hash>. It has the branch and not the worktree ID,
  because instances that share a schema, as in CI, have the same IDs. The hash keeps names apart that are otherwise the
  same, such as those of the branches `a-b` and `a_b`. When the name is too long for `driver`, the branch is shortened."
  [driver     :- :keyword
   branch     :- :string
   schema     :- [:maybe :string]
   table-name :- :string]
  (let [hash-part    (format "_%08x" (hash [branch schema table-name]))
        table-part   (str "_" schema "_" table-name)
        max-bytes    (- (or (driver/table-name-length-limit driver) Integer/MAX_VALUE) (count hash-part))
        branch-bytes (max min-branch-bytes (- max-bytes (u/string-byte-count table-part)))]
    (-> (u/lower-case-en branch)
        (str/replace #"[^\p{L}\p{N}]+" "_")
        (u/truncate-string-to-byte-count branch-bytes)
        (str table-part)
        (u/truncate-string-to-byte-count max-bytes)
        (str hash-part))))

(defenterprise create-transform-remapping!
  "Remap a table to one in the `database-transform-remapping-schema` of its Database."
  :feature :remote-sync
  [database-id schema table-name]
  (let [{driver :engine :as database} (first (remote-sync.db/databases [database-id]))]
    (when-let [to-schema (some-> database remapping-schema)]
      ;; two transforms with the same target can run at once
      (cluster-lock/with-cluster-lock ::create-transform-remapping
        (or ((table-remapping.core/replacements [database-id]) [database-id schema table-name])
            (let [branch  (remote-sync.db/worktree-branch (mdb/worktree-id))
                  to-name (replacement-name driver branch schema table-name)]
              (table-remapping/create-table-remappings! [{:database_id     database-id
                                                          :from_schema     schema
                                                          :from_table_name table-name
                                                          :to_schema       to-schema
                                                          :to_table_name   to-name
                                                          :creator_id      api/*current-user-id*}])
              {:schema to-schema, :name to-name}))))))

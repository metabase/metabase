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

(mu/defn- replacement-name :- :string
  "The name of the replacement table: wt<worktree id>__<schema>__<table>. A name that is too long for `driver`, or
  `taken?`, ends with a hash of `schema` and `table-name`, and is shortened to fit."
  [driver     :- :keyword
   schema     :- [:maybe :string]
   table-name :- :string
   taken?     :- ifn?]
  (let [full-name (str "wt" (mdb/worktree-id) "__" schema "__" table-name)
        max-bytes (or (driver/table-name-length-limit driver) Integer/MAX_VALUE)
        suffix    (str "_" (Integer/toHexString (hash [schema table-name])))]
    (if (and (<= (u/string-byte-count full-name) max-bytes)
             (not (taken? full-name)))
      full-name
      (str (u/truncate-string-to-byte-count full-name (- max-bytes (count suffix))) suffix))))

(defenterprise create-transform-remapping!
  "Remap a table to one in the `database-transform-remapping-schema` of its Database."
  :feature :remote-sync
  [database-id schema table-name]
  (let [{driver :engine :as database} (first (remote-sync.db/databases [database-id]))]
    (when-let [to-schema (some-> database remapping-schema)]
      ;; two transforms with the same target can run at once
      (cluster-lock/with-cluster-lock ::create-transform-remapping
        (let [replacements (table-remapping.core/replacements [database-id])
              taken        (into #{} (map (juxt :schema :name)) (vals replacements))]
          (or (replacements [database-id schema table-name])
              (let [to-name (replacement-name driver schema table-name #(contains? taken [to-schema %]))]
                (table-remapping/create-table-remappings! [{:database_id     database-id
                                                            :from_schema     schema
                                                            :from_table_name table-name
                                                            :to_schema       to-schema
                                                            :to_table_name   to-name
                                                            :creator_id      api/*current-user-id*}])
                {:schema to-schema, :name to-name})))))))

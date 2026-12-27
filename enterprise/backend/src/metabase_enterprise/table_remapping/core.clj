(ns metabase-enterprise.table-remapping.core
  "The enterprise side of [[metabase.table-remapping.core]]."
  (:require
   [metabase-enterprise.table-remapping.db :as table-remapping.db]
   [metabase-enterprise.table-remapping.schema :as table-remapping.schema]
   [metabase-enterprise.table-remapping.sql :as table-remapping.sql]
   [metabase.app-db.core :as app-db]
   [metabase.driver.sql :as driver.sql]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]))

(set! *warn-on-reflection* true)

(mu/defn- table-specs :- [:map-of ::table-remapping.sql/table-spec ::table-remapping.sql/table-spec]
  "Map of original to replacement table for `remappings`, which are all of `database`."
  [driver     :- :keyword
   database   :- (ms/InstanceOf :model/Database)
   remappings :- [:sequential ::table-remapping.schema/table-names]]
  (let [db   (if (= :table-qualification-style/db-table (driver.sql/table-qualification-style driver))
               (driver.sql/db-slot-value driver database)
               "")
        spec (fn [schema table-name] {:db db, :schema (or schema ""), :table table-name})]
    (into {}
          (map (juxt #(spec (:from_schema %) (:from_table_name %))
                     #(spec (:to_schema %) (:to_table_name %))))
          remappings)))

(mu/defn- table-names :- [:sequential ::table-remapping.schema/table-names]
  "The remappings that queries on the Database with `database-id` use. The default worktree can't have any, so there
  this makes no query."
  [database-id :- ::lib.schema.id/database]
  (if (app-db/non-default-worktree?)
    (table-remapping.db/table-names database-id)
    []))

(defenterprise remap-sql
  "`sql` with each remapped table of the Database with `database-id` replaced."
  :feature :table-remapping
  [database-id sql]
  (let [remappings (when (string? sql)
                     (table-names database-id))]
    (if (seq remappings)
      (let [{driver :engine :as database} (table-remapping.db/database database-id)]
        (table-remapping.sql/rewrite-sql
         driver sql (table-remapping.sql/table-replacements driver database (table-specs driver database remappings))))
      sql)))

(defenterprise remapped-database?
  "Whether queries on the Database with `database-id` read a replacement for any of its tables."
  :feature :table-remapping
  [database-id]
  (boolean (seq (table-names database-id))))

(defenterprise remapped-in-any-worktree?
  "Whether any worktree remaps a table of the Database with `database-id`."
  :feature :table-remapping
  [database-id]
  (table-remapping.db/remapped-in-any-worktree? database-id))

(defenterprise cache-key
  "The replacements that queries on the Database with `database-id` read, or nil when there are none."
  :feature :table-remapping
  [database-id]
  (not-empty (mapv (juxt :from_schema :from_table_name :to_schema :to_table_name)
                   (table-names database-id))))

(defenterprise replacements
  "The replacement of each remapped table of the Databases with `database-ids`."
  :feature :table-remapping
  [database-ids]
  (u/index-by (juxt :database_id :from_schema :from_table_name)
              (fn [remapping] {:schema (:to_schema remapping), :name (:to_table_name remapping)})
              (table-remapping.db/table-remappings-of-databases database-ids)))

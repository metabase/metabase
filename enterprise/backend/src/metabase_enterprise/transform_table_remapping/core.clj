(ns metabase-enterprise.transform-table-remapping.core
  "The enterprise side of [[metabase.transform-table-remapping.core]]."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.transform-table-remapping.db :as transform-table-remapping.db]
   [metabase-enterprise.transform-table-remapping.schema :as transform-table-remapping.schema]
   [metabase-enterprise.transform-table-remapping.sql :as transform-table-remapping.sql]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.transform-table-remapping.core :as transform-table-remapping]
   [metabase.util :as u]
   [metabase.util.malli :as mu]))

(set! *warn-on-reflection* true)

(mu/defn- table-specs :- [:map-of ::transform-table-remapping.sql/table-spec ::transform-table-remapping.sql/table-spec]
  "Map of original to replacement table for `remappings`."
  [remappings :- [:sequential ::transform-table-remapping.schema/table-names]]
  (into {}
        (map (juxt (fn [{:keys [from_schema from_table_name]}] {:schema from_schema, :table from_table_name})
                   (fn [{:keys [to_schema to_table_name]}] {:schema to_schema, :table to_table_name})))
        remappings))

(mu/defn- table-names :- [:sequential ::transform-table-remapping.schema/table-names]
  "The remappings that queries on the Database with `database-id` use. When table remapping is off, there are none, and
  the app DB is not read."
  [database-id :- ::lib.schema.id/database]
  (if (transform-table-remapping/enabled?)
    (transform-table-remapping.db/table-names database-id)
    []))

(mu/defn- may-name? :- :boolean
  "Whether `sql` may name the table `table-name`, in upper or lower case. Always true when the name has a character
  other than an ASCII letter, a digit, an underscore, a space or a hyphen, and when `sql` has a name with Unicode
  escapes (`U&\"...\"`), because the name can then be written in another way."
  [sql        :- :string
   table-name :- ::transform-table-remapping.schema/table-name]
  (or (not (re-matches #"[\w -]+" table-name))
      (some? (re-find #"(?i)U&\"" sql))
      (str/includes? (u/lower-case-en sql) (u/lower-case-en table-name))))

(defenterprise remap-sql
  "`sql` with the remapped tables of the Database with `database-id` that it names replaced."
  :feature :transform-table-remapping
  [database-id sql]
  (let [remappings (when (string? sql)
                     (table-names database-id))]
    ;; the rewriter writes the whole SQL again, which can change more than the names, so SQL without such a name
    ;; skips it
    (if (some #(may-name? sql (:from_table_name %)) remappings)
      (let [{driver :engine :as database} (transform-table-remapping.db/database database-id)]
        (transform-table-remapping.sql/rewrite-sql
         driver sql (transform-table-remapping.sql/table-replacements driver database (table-specs remappings))))
      sql)))

(defenterprise remapped-database?
  "Whether queries on the Database with `database-id` read a replacement for any of its tables."
  :feature :transform-table-remapping
  [database-id]
  (boolean (seq (table-names database-id))))

(defenterprise remapped-in-any-worktree?
  "Whether any worktree remaps a table of the Database with `database-id`. Doesn't need the feature, because remappings
  outlive a license that had it."
  :feature :none
  [database-id]
  (transform-table-remapping.db/remapped-in-any-worktree? database-id))

(defenterprise cache-key
  "The replacements that queries on the Database with `database-id` read, or nil when there are none."
  :feature :transform-table-remapping
  [database-id]
  (not-empty (mapv (juxt :from_schema :from_table_name :to_schema :to_table_name)
                   (table-names database-id))))

(defenterprise replacements
  "The replacement of each table of the Databases with `database-ids` that the current worktree remaps. Empty while
  table remapping is off."
  :feature :transform-table-remapping
  [database-ids]
  (if (transform-table-remapping/enabled?)
    (u/index-by (juxt :database_id :from_schema :from_table_name)
                (fn [remapping] {:schema (:to_schema remapping), :name (:to_table_name remapping)})
                (transform-table-remapping.db/transform-table-remappings-of-databases database-ids))
    {}))

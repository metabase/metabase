(ns metabase.transform-table-remapping.core
  "Table remapping: transforms write to a replacement of their target table, and queries read the replacement in place
  of the table they name."
  (:require
   [metabase.app-db.core :as app-db]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.transform-table-remapping.settings :as transform-table-remapping.settings]
   [metabase.util.malli :as mu]))

(mu/defn enabled? :- :boolean
  "Whether transforms of the current worktree may write only to replacement tables: always in a worktree other than the
  default one, and by the `transform-table-remapping-enabled` setting in the default one. Also true in a worktree
  without the `:transform-table-remapping` feature, where no table has a replacement and transforms can't run."
  []
  (or (app-db/non-default-worktree?)
      (transform-table-remapping.settings/transform-table-remapping-enabled)))

(defenterprise remap-sql
  "`sql`, to run on the Database with `database-id`, with the remapped tables that it names replaced. Returns `sql` as
  given when it is not a string or holds no name of a remapped table. Throws when it may name a remapped table and
  can't be parsed, or when a table without a schema may be a remapped one. A table that the parser doesn't see, as in
  `EXPLAIN`, keeps its name. OSS has no remappings."
  metabase-enterprise.transform-table-remapping.core
  [_database-id sql]
  sql)

(defenterprise remapped-database?
  "Whether queries on the Database with `database-id` read a replacement for any of its tables. OSS has no remappings."
  metabase-enterprise.transform-table-remapping.core
  [_database-id]
  false)

(defenterprise remapped-in-any-worktree?
  "Whether any worktree remaps a table of the Database with `database-id`. OSS has no remappings."
  metabase-enterprise.transform-table-remapping.core
  [_database-id]
  false)

(defenterprise cache-key
  "The replacements that queries on the Database with `database-id` read, as JSON-encodable data, or nil when there are
  none. OSS has no remappings."
  metabase-enterprise.transform-table-remapping.core
  [_database-id]
  nil)

(defenterprise replacements
  "The tables of the Databases with `database-ids` that the current worktree remaps, as a map of
  `[database-id schema table-name]` to the `{:schema ... :name ...}` of the replacement. Empty while table remapping is
  off. OSS has no remappings."
  metabase-enterprise.transform-table-remapping.core
  [_database-ids]
  {})

(defenterprise transform-table-remapping-database-ids
  "Those of `database-ids` whose settings let transforms write to replacement tables. OSS has none."
  metabase-enterprise.transform-table-remapping.transforms
  [_database-ids]
  #{})

(defenterprise transform-target-replacement!
  "The replacement of the table `table-name` in `schema` of the Database with `database-id`, as
  `{:schema ... :name ...}`. Creates the remapping when there is none. Returns nil when the settings of the Database
  don't allow one. Only for callers that have checked [[enabled?]]. OSS returns nil."
  metabase-enterprise.transform-table-remapping.transforms
  [_database-id _schema _table-name]
  nil)

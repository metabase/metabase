(ns metabase.table-remapping.core
  "Table remapping: queries in a worktree read a replacement table in place of the table they name. The default worktree
  has no remappings."
  (:require
   [metabase.premium-features.core :refer [defenterprise]]))

(defenterprise remap-sql
  "`sql`, to run on the Database with `database-id`, with each remapped table replaced. Throws when it can't tell
  whether the SQL reads a remapped table. OSS has no remappings."
  metabase-enterprise.table-remapping.core
  [_database-id sql]
  sql)

(defenterprise remapped-database?
  "Whether queries on the Database with `database-id` read a replacement for any of its tables. OSS has no remappings."
  metabase-enterprise.table-remapping.core
  [_database-id]
  false)

(defenterprise remapped-in-any-worktree?
  "Whether any worktree remaps a table of the Database with `database-id`. OSS has no remappings."
  metabase-enterprise.table-remapping.core
  [_database-id]
  false)

(defenterprise cache-key
  "The replacements that queries on the Database with `database-id` read, as JSON-encodable data, or nil when there are
  none. OSS has no remappings."
  metabase-enterprise.table-remapping.core
  [_database-id]
  nil)

(defenterprise replacements
  "The remapped tables of the Databases with `database-ids`, as a map of `[database-id schema table-name]` to the
  `{:schema ... :name ...}` of the replacement, each schema nil in a database without schemas. OSS has no remappings."
  metabase-enterprise.table-remapping.core
  [_database-ids]
  {})

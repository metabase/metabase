(ns metabase.remote-sync.table-remapping
  "The replacement tables that a remote sync worktree has in place of warehouse tables. The enterprise remote sync
  module keeps them."
  (:require
   [metabase.premium-features.defenterprise :refer [defenterprise]]))

(defenterprise remapped-tables
  "The names of the Tables of the Database with `database-id` that have a replacement in the current worktree, each with
  the names of its replacement, as JSON-encodable data, or nil when there are none. OSS has no replacements."
  metabase-enterprise.remote-sync.table-remapping
  [_database-id]
  nil)

(defenterprise remap-sql
  "`sql`, to run on the Database with `database-id`, with the tables that have a replacement in the current worktree
  replaced. SQL that is written or compiled in a worktree has the names of the originals, so call this right before a
  driver runs it. Returns `sql` as given when it is not a string or can't name such a table; SQL that may name
  one is written again by the rewriter, also when it then names none. Throws when it may name one and can't be parsed,
  or when a table that it names without a schema may be one. A table that the parser doesn't see, as in
  `EXPLAIN`, keeps its name. OSS has no replacements."
  metabase-enterprise.remote-sync.table-remapping
  [_database-id sql]
  sql)

(defenterprise replaceable-database-ids
  "Those of `database-ids` whose settings let transforms write to replacement tables, as a set. OSS has no such
  settings."
  metabase-enterprise.remote-sync.table-remapping
  [_database-ids]
  #{})

(defenterprise replacement-table
  "The stored Table of the replacement that the current worktree has for the table `schema`.`table-name` of the Database
  with `database-id`, or nil. OSS has no replacements."
  metabase-enterprise.remote-sync.table-remapping
  [_database-id _schema _table-name]
  nil)

(defenterprise replaced-table?
  "Whether the table `schema`.`table-name` of the Database with `database-id` has a replacement in the current
  worktree. OSS has no replacements."
  metabase-enterprise.remote-sync.table-remapping
  [_database-id _schema _table-name]
  false)

(defenterprise remove-replacement-tables
  "`tables`, Tables or other maps with `:db_id` and `:schema`, without those in the schema for replacement tables of
  their Database. OSS has no such schemas."
  metabase-enterprise.remote-sync.table-remapping
  [tables]
  tables)

(defenterprise ensure-replacement!
  "The schema and name, as `{:schema :name}`, of the table that runs in the current worktree write to in place of the
  table `target`, a map with `:schema` and `:name`, of the Database with `database-id`. The first call records the
  replacement. Throws a 400 when the settings of the Database don't allow replacement tables, or when `target` is itself
  a replacement. Returns nil in the default worktree, and in OSS."
  metabase-enterprise.remote-sync.table-remapping
  [_database-id _target]
  nil)

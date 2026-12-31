(ns metabase.remote-sync.table-remapping
  "The replacement tables that a remote sync worktree has in place of warehouse tables. The enterprise remote sync
  module keeps them."
  (:require
   [metabase.premium-features.defenterprise :refer [defenterprise]]))

(defenterprise remap-sql
  "`sql`, to run on the Database with `database-id`, with the tables that have a replacement in the current worktree
  replaced. SQL that is written or compiled in a worktree has the names of the originals, so call this right before a
  driver runs it. Returns `sql` as given when it is not a string or the worktree has no replacement for a table of
  that Database; otherwise the rewriter writes it again, also when it names no such table. Throws an `invalid-query`
  error when it can't be parsed, or when it names, without a schema, a table that may be a replaced one. A table that
  the parser doesn't see, as in `EXPLAIN`, keeps its name. OSS has no replacements."
  metabase-enterprise.remote-sync.table-remapping
  [_database-id sql]
  sql)

(defenterprise replaceable-database-ids
  "Those of `database-ids` whose settings let transforms write to replacement tables, as a set. OSS has no such
  settings."
  metabase-enterprise.remote-sync.table-remapping
  [_database-ids]
  #{})

(defenterprise ensure-replacement!
  "The schema and name, as `{:schema :name}`, of the table that runs in the current worktree write to in place of the
  table `target`, a map with `:schema` and `:name`, of the Database with `database-id`. The first call records the
  replacement. Throws a 400 when the Database has table remapping off, or when the schema of `target` starts with
  `mb__isolation`, as the schema of a replacement does. Returns nil in the default worktree, in the scope of every
  worktree, in OSS, and without the remote sync feature."
  metabase-enterprise.remote-sync.table-remapping
  [_database-id _target]
  nil)

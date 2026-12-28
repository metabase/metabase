(ns metabase.remote-sync.table-remapping
  "The replacements that a remote sync worktree has for some Tables, which the enterprise remote sync module keeps."
  (:require
   [metabase.premium-features.defenterprise :refer [defenterprise]]))

(set! *warn-on-reflection* true)

(defenterprise remapped-tables
  "The names of the Tables of the Database with `database-id` that have a replacement in the current worktree, each with
  the names of its replacement, as JSON-encodable data, or nil when there are none. OSS has no replacements."
  metabase-enterprise.remote-sync.table-remapping
  [_database-id]
  nil)

(defenterprise remap-sql
  "`sql`, to run on the Database with `database-id`, with the tables that have a replacement in the current worktree
  replaced. SQL that is written or compiled in a worktree has the names of the originals, so call this right before a
  driver runs it. Returns `sql` as given when it is not a string or holds no name of such a table. Throws when it may
  name one and can't be parsed, or when a table without a schema may be one. A table that the parser doesn't see, as in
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

(defenterprise ensure-replacement!
  "The Table that runs in the current worktree write in place of `original`, a stored Table, as it is stored. The first
  call creates it and makes the content of the worktree refer to it. Throws a 400 when the settings of the Database
  don't allow replacement tables. Returns nil in the default worktree, and in OSS."
  metabase-enterprise.remote-sync.table-remapping
  [_original]
  nil)

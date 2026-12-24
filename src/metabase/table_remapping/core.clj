(ns metabase.table-remapping.core
  "Table remapping: SQL that runs in a remote sync worktree reads the copies of tables that the worktree's transforms
  wrote to its own schema, instead of the tables it names."
  (:require
   [metabase.premium-features.core :refer [defenterprise]]))

(defenterprise remap-sql
  "`sql`, to run on the Database with `database-id`, with each table that has a copy in the current worktree replaced by
  the copy. Throws when the SQL names the isolation schema of a worktree, or can't be parsed. The SQL as it is in the
  main app and without the enterprise code."
  metabase-enterprise.table-remapping.core
  [_database-id sql]
  sql)

(defenterprise remapped-database?
  "Whether the current worktree has copies of tables of the Database with `database-id`, which it never has in the main
  app or without the enterprise code."
  metabase-enterprise.table-remapping.core
  [_database-id]
  false)

(defenterprise can-run-transforms?
  "Whether transforms can run in the current worktree: the main app, or a worktree with an isolation schema to write to."
  metabase-enterprise.table-remapping.core
  []
  true)

(defenterprise check-can-have-copies
  "Throws a 400 unless the current worktree can have copies of the tables of `_schema` in `_database`."
  metabase-enterprise.table-remapping.core
  [_database _schema]
  nil)

(defenterprise copy-of-table
  "The `:schema` and `:name` of the copy of `_table`, a Table, in the current worktree, those it is to have when it has
  none, and whether SQL reads it already as `:recorded?`."
  metabase-enterprise.table-remapping.core
  [_table]
  nil)

(defenterprise record-copy!
  "Make SQL that runs in the current worktree read `_copy`, a result of [[copy-of-table]] that exists by now, instead of
  the Table with `_table-id`, whose Fields in the worktree are those with `_field-ids`, one for each column of the copy."
  metabase-enterprise.table-remapping.core
  [_table-id _copy _field-ids]
  nil)

(defenterprise remapped-table-ids
  "The ids of the Tables of the Database with `database-id` that have a copy in any worktree. Sync keeps their
  names and Fields, as the warehouse may have only the copy."
  metabase-enterprise.table-remapping.core
  [_database-id]
  #{})

(defenterprise copy-only-table-ids
  "The ids of the Tables that the worktree with `_worktree-id` has a copy of and that are inactive in the main app."
  metabase-enterprise.table-remapping.core
  [_worktree-id]
  #{})

(defenterprise cache-key
  "What tells the results of a query on the Database with `database-id` in the current worktree apart from its results
  elsewhere, or nil in the main app."
  metabase-enterprise.table-remapping.core
  [_database-id]
  nil)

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

(defenterprise remapped-table-ids
  "The ids of the Tables of the Database with `database-id` that have a copy in any worktree. Sync keeps their
  names and Fields, as the warehouse may have only the copy."
  metabase-enterprise.table-remapping.core
  [_database-id]
  #{})

(defenterprise cache-key
  "What tells the results of a query on the Database with `database-id` in the current worktree apart from its results
  elsewhere, or nil in the main app."
  metabase-enterprise.table-remapping.core
  [_database-id]
  nil)

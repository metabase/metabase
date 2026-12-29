(ns metabase.remote-sync.core
  "Remote sync: which rows of each model it syncs, and whether they can be written."
  (:require
   [metabase.remote-sync.db :as remote-sync.db]
   [metabase.remote-sync.spec :as remote-sync.spec]
   [metabase.remote-sync.synced :as remote-sync.synced]
   [metabase.remote-sync.table-remapping :as remote-sync.table-remapping]
   [metabase.remote-sync.worktrees :as remote-sync.worktrees]
   [metabase.util.namespaces :as shared.ns]))

(shared.ns/import-fns
 [remote-sync.db
  built-in-filter-clause
  synced-filter-clause
  synced-fk-clause
  synced-ids-clause]
 [remote-sync.spec
  spec]
 [remote-sync.synced
  after-pull-synced-opts
  current-worktree-read-only?
  exported-models
  library-synced?
  synced-changes?
  synced-content-official?
  synced-models
  synced-name
  transforms-synced?
  transforms-writable?]
 [remote-sync.table-remapping
  ensure-replacement!
  remap-sql
  remapped-tables
  remove-replacement-tables
  replaceable-database-ids
  replaced-table?
  replacement-table]
 [remote-sync.worktrees
  delete-checkouts!
  ensure-built-ins!
  user-worktree-id
  worktree
  worktrees
  worktrees-enabled?])

(ns metabase.remote-sync.core
  "Remote sync: which rows of each model it syncs, and whether they can be written."
  (:require
   [metabase.remote-sync.db :as remote-sync.db]
   [metabase.remote-sync.spec :as remote-sync.spec]
   [metabase.remote-sync.synced :as remote-sync.synced]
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
  exported-models
  synced-changes?
  synced-content-read-only?
  synced-models
  synced-name]
 [remote-sync.worktrees
  delete-checkouts!
  ensure-built-ins!
  non-default-worktree
  non-default-worktrees
  user-non-default-worktree-id
  worktrees-enabled?])

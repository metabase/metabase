(ns metabase.remote-sync.core
  "Remote sync: which rows of each model it syncs, and whether they can be written."
  (:require
   [metabase.remote-sync.spec :as remote-sync.spec]
   [metabase.remote-sync.synced :as remote-sync.synced]
   [metabase.remote-sync.worktrees :as remote-sync.worktrees]
   [metabase.util.namespaces :as shared.ns]))

(shared.ns/import-fns
 [remote-sync.spec
  spec
  synced-filter-clause
  synced-ids-query]
 [remote-sync.synced
  current-worktree-read-only?
  exported-models
  synced-changes?
  synced-models
  synced-name]
 [remote-sync.worktrees
  delete-checkouts!
  ensure-built-ins!
  user-worktree-id
  worktree
  worktrees
  worktrees-enabled?])

(ns metabase-enterprise.remote-sync.init
  (:require
   [metabase-enterprise.remote-sync.models.remote-sync-table-remapping]
   [metabase-enterprise.remote-sync.models.remote-sync-task :as remote-sync.task]
   [metabase-enterprise.remote-sync.models.remote-sync-worktree]
   [metabase-enterprise.remote-sync.models.remote-sync-worktree-user]
   [metabase-enterprise.remote-sync.settings]
   [metabase-enterprise.remote-sync.stats]
   [metabase-enterprise.remote-sync.task.auto-import]
   [metabase-enterprise.remote-sync.task.table-cleanup]
   [metabase.collections.core :as collections]
   [metabase.settings.core :as setting]
   [metabase.startup.core :as startup]
   [metabase.util.log :as log]))

(set! *warn-on-reflection* true)

(defn- remote-sync-init!
  "Ends the tasks that stopped sending heartbeats, and stops syncing every collection but the Library when remote sync
  is off."
  []
  (remote-sync.task/supersede-stale-tasks!)
  (when (and (nil? (setting/get-raw-value :git-sync-url))
             (collections/has-remote-synced-collection?))
    (log/info "Remote sync is off: no collection but the Library is synced any more")
    (collections/clear-remote-synced-collection!)))

(defmethod startup/def-startup-logic! ::remote-sync-setup
  [_]
  (remote-sync-init!))

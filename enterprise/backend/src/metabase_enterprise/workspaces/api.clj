(ns metabase-enterprise.workspaces.api
  (:require
   [metabase-enterprise.workspaces.api.workspace-manager]
   [metabase-enterprise.workspaces.api.worktree-workspace]
   [metabase.api.macros :as api.macros]
   [metabase.api.routes.common :refer [+auth]]))

(comment metabase-enterprise.workspaces.api.workspace-manager/keep-me
         metabase-enterprise.workspaces.api.worktree-workspace/keep-me)

(def ^{:arglists '([request respond raise])} manager-routes
  "`/api/ee/workspace-manager` routes. Authenticated."
  (+auth (api.macros/ns-handler 'metabase-enterprise.workspaces.api.workspace-manager)))

(def ^{:arglists '([request respond raise])} worktree-routes
  "The `/api/ee/remote-sync` routes for the workspace of a worktree. Authenticated."
  (+auth (api.macros/ns-handler 'metabase-enterprise.workspaces.api.worktree-workspace)))

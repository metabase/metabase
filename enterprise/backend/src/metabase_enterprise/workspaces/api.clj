(ns metabase-enterprise.workspaces.api
  (:require
   [metabase-enterprise.workspaces.api.worktree-workspace]
   [metabase.api.macros :as api.macros]
   [metabase.api.routes.common :refer [+auth]]))

(comment metabase-enterprise.workspaces.api.worktree-workspace/keep-me)

(def ^{:arglists '([request respond raise])} worktree-routes
  "The `/api/ee/remote-sync` routes for the workspace of a worktree. Authenticated."
  (+auth (api.macros/ns-handler 'metabase-enterprise.workspaces.api.worktree-workspace)))

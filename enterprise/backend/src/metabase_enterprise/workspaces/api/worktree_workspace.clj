(ns metabase-enterprise.workspaces.api.worktree-workspace
  "`/api/ee/remote-sync/worktree/:id/workspace` endpoints: the workspace that a remote sync worktree of this instance
  uses. [[metabase-enterprise.workspaces.api.workspace-manager]] has those that make workspaces."
  (:require
   [metabase-enterprise.workspaces.worktree-workspace :as worktree-workspace]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.premium-features.core :as premium-features]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli.schema :as ms]))

;;; ----------------------------------------------- Schemas ----------------------------------------------------

(def ^:private WorktreeRouteParams
  [:map {:closed true} [:id ms/PositiveInt]])

(def ^:private GiveWorkspaceParams
  [:map {:closed true}
   [:databases [:sequential {:min 1} ::worktree-workspace/given-database]]])

(def ^:private WorktreeWorkspace
  [:map {:closed true}
   [:worktree_id ms/PositiveInt]
   [:databases   [:sequential
                  [:map {:closed true}
                   [:database_id      ::lib.schema.id/database]
                   [:name             ms/NonBlankString]
                   [:engine           :keyword]
                   [:output_namespace ms/NonBlankString]
                   [:input_schemas    [:sequential ms/NonBlankString]]]]]])

;;; -------------------------------------------- Presentation --------------------------------------------------

(defn- present-worktree-workspace
  "`workspace`, the Workspace of a worktree, as the API returns it, without the login."
  [{:keys [worktree_id databases]}]
  {:worktree_id worktree_id
   :databases   (mapv (fn [{:keys [database] :as wsd}]
                        (merge (select-keys wsd [:database_id :output_namespace :input_schemas])
                               (select-keys database [:name :engine])))
                      databases)})

;;; ---------------------------------------------- Endpoints ---------------------------------------------------

(defn- check-access
  "Throws a 402 without the `:workspaces` feature, which the routes of remote sync do not ask for, and a 403 for a user
  who is not a superuser."
  []
  (premium-features/assert-has-feature :workspaces (tru "Workspaces"))
  (api/check-superuser))

(api.macros/defendpoint :get "/worktree/:id/workspace" :- WorktreeWorkspace
  "The workspace of the remote sync worktree with `id`, without the login. 404 when it has none."
  [{:keys [id]} :- WorktreeRouteParams]
  (check-access)
  (present-worktree-workspace (api/check-404 (worktree-workspace/worktree-workspace id))))

(api.macros/defendpoint :put "/worktree/:id/workspace" :- WorktreeWorkspace
  "Give the remote sync worktree with `id` a workspace, in place of the one it has. The body is the
  response of `GET /api/ee/workspace-manager/:id/worktree-workspace`, as it is.

  Each database is the one of this instance with the same name and engine, and 400 when there is none or several. 400
  for the default worktree, unless the instance runs with `MB_TRANSFORMS_REQUIRE_WORKSPACE`. No call to a warehouse
  checks the login or the schemas.

  The worktree keeps the copies that its transform runs wrote to a database whose `output_namespace` stays the same,
  so a new login changes nothing else. For any other database, it reads the real tables again until its next runs."
  [{:keys [id]} :- WorktreeRouteParams
   _query-params
   {:keys [databases]} :- GiveWorkspaceParams]
  (check-access)
  (present-worktree-workspace
   (worktree-workspace/set-worktree-workspace! id api/*current-user-id* databases)))

(api.macros/defendpoint :delete "/worktree/:id/workspace" :- :nil
  "Take the workspace of the remote sync worktree with `id` away, so the worktree reads the real tables again.
  The schemas and the login stay in the warehouse: the instance that made the workspace removes them. 204, also when
  the worktree has no workspace."
  [{:keys [id]} :- WorktreeRouteParams]
  (check-access)
  (worktree-workspace/delete-worktree-workspace! id)
  nil)

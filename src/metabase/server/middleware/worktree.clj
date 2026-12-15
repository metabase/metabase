(ns metabase.server.middleware.worktree
  "Runs a request in a remote sync worktree, the first of:
    - the worktree that its `X-Metabase-Worktree-Id` header names, which only superusers can send;
    - the default worktree, without a user, so that a health check or a public link reads no worktree row;
    - every worktree, while none but the default one exists, unless this instance is in workspace mode, in which the
      default worktree can have copies of tables in a workspace, which the scope of every worktree reads beside their
      targets;
    - the worktree that a superuser checked out;
    - the default worktree."
  (:require
   [metabase.api.common :as api]
   [metabase.app-db.core :as mdb]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.util.i18n :refer [tru]]
   [metabase.workspaces.core :as workspaces]))

(set! *warn-on-reflection* true)

(defn- text-response
  "A plain text response with `status` and `body`."
  [status body]
  {:status  status
   :headers {"Content-Type" "text/plain"}
   :body    body})

(defn- header-scope
  "The worktree the `X-Metabase-Worktree-Id` header `value` names, `0` or its id naming the default worktree, or an
  error response: 401 without a user, 403 for a user who is not an admin, 400 for a worktree that is not there, or that
  is not the default one while worktrees are not enabled."
  [value]
  (cond
    (nil? api/*current-user-id*) {:response (text-response 401 (tru "Unauthenticated"))}
    (not api/*is-superuser?*)    {:response (text-response 403 (tru "Only admins can choose a worktree."))}
    (= "0" value)                {:worktree-id mdb/default-worktree-id}
    :else                        (let [worktree (some-> value parse-long remote-sync/worktree)]
                                   (if (and worktree (or (:is_default worktree) (remote-sync/worktrees-enabled?)))
                                     {:worktree-id (:id worktree)}
                                     {:response (text-response 400 (tru "There is no worktree {0}." value))}))))

(defn- request-scope
  "The worktree a request with the `X-Metabase-Worktree-Id` header `value`, or none, runs in, `:all` for every worktree,
  or an error response."
  [value]
  (cond
    value                                       (header-scope value)
    (nil? api/*current-user-id*)                {:worktree-id mdb/default-worktree-id}
    (every? :is_default (remote-sync/worktrees)) {:worktree-id (if (workspaces/workspace-mode?)
                                                                 mdb/default-worktree-id
                                                                 :all)}
    (and api/*is-superuser?*
         (remote-sync/worktrees-enabled?))      {:worktree-id (remote-sync/user-worktree-id api/*current-user-id*)}
    :else                                       {:worktree-id mdb/default-worktree-id}))

(defn wrap-worktree
  "Middleware that runs a request in the remote sync worktree it works in."
  [handler]
  (fn [request respond raise]
    (let [{:keys [worktree-id response]} (request-scope (get-in request [:headers "x-metabase-worktree-id"]))]
      (cond
        response              (respond response)
        (= :all worktree-id) (mdb/with-all-worktrees-scope
                               (handler request respond raise))
        :else                 (mdb/with-worktree-scope worktree-id
                                (handler request respond raise))))))

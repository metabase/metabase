(ns metabase.server.middleware.worktree
  "Runs a request in a remote sync worktree: in the default worktree without a user, so that a health check or a public
  link reads no worktree row, in the worktree of its session when the sign-in named one, across every worktree while
  none but the default one exists, else in the worktree its `X-Metabase-Worktree-Id` header names, which only superusers
  can send, else in the one a superuser checked out, else in the default worktree."
  (:require
   [metabase.api.common :as api]
   [metabase.app-db.core :as mdb]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.util.i18n :refer [tru]]))

(set! *warn-on-reflection* true)

(defn- text-response
  "A plain text response with `status` and `body`."
  [status body]
  {:status  status
   :headers {"Content-Type" "text/plain"}
   :body    body})

(defn- no-worktree-response
  "The response to a request for the worktree `value`, which no request can work in."
  [value]
  (text-response 400 (tru "There is no worktree {0}." value)))

(defn- header-scope
  "The worktree the `X-Metabase-Worktree-Id` header `value` names, `0` or its id naming the default worktree, or an
  error response: 401 without a user, 403 for a user who is not an admin, 400 for a worktree that is not there, or that
  is not the default one while worktrees are not enabled."
  [value]
  (cond
    (nil? api/*current-user-id*) {:response (text-response 401 (tru "Unauthenticated"))}
    (not api/*is-superuser?*)    {:response (text-response 403 (tru "Only admins can choose a worktree."))}
    (= "0" value)                {:worktree-id mdb/default-worktree-id}
    :else                        (if-let [worktree (some-> value parse-long remote-sync/enabled-worktree)]
                                   {:worktree-id (:id worktree)}
                                   {:response (no-worktree-response value)})))

(defn- session-scope
  "The worktree `worktree-id` of the session of a request, or an error response: 403 when the `X-Metabase-Worktree-Id`
  header `value` names another one, 400 while worktrees are not enabled and it is not the default one."
  [worktree-id value]
  (cond
    (not (contains? (cond-> #{nil (str worktree-id)} (= mdb/default-worktree-id worktree-id) (conj "0")) value))
    {:response (text-response 403 (tru "This session works in another worktree."))}

    (or (= mdb/default-worktree-id worktree-id) (remote-sync/worktrees-enabled?))
    {:worktree-id worktree-id}

    :else
    {:response (no-worktree-response worktree-id)}))

(defn- request-scope
  "The worktree a request with the `X-Metabase-Worktree-Id` header `value`, or none, and a session of the worktree
  `session-worktree-id`, or of none, runs in, `:all` for every worktree, or an error response."
  [session-worktree-id value]
  (cond
    session-worktree-id                         (session-scope session-worktree-id value)
    value                                       (header-scope value)
    (nil? api/*current-user-id*)                {:worktree-id mdb/default-worktree-id}
    (every? :is_default (remote-sync/worktrees)) {:worktree-id :all}
    (and api/*is-superuser?*
         (remote-sync/worktrees-enabled?))      {:worktree-id (remote-sync/user-worktree-id api/*current-user-id*)}
    :else                                       {:worktree-id mdb/default-worktree-id}))

(defn wrap-worktree
  "Middleware that runs a request in the remote sync worktree it works in."
  [handler]
  (fn [request respond raise]
    (let [{:keys [worktree-id response]} (request-scope (:session-worktree-id request)
                                                        (get-in request [:headers "x-metabase-worktree-id"]))]
      (cond
        response              (respond response)
        (= :all worktree-id) (mdb/with-all-worktrees-scope
                               (handler request respond raise))
        :else                 (mdb/with-worktree-scope worktree-id
                                (handler request respond raise))))))

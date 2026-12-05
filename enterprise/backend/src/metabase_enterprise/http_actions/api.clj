(ns metabase-enterprise.http-actions.api
  "`/api/ee/http-action/` endpoints, and the data apps feature's side of `POST /api/action/:id/execute` for an HTTP
  action."
  (:require
   [metabase-enterprise.http-actions.execute :as execute]
   [metabase-enterprise.http-actions.limits :as limits]
   [metabase-enterprise.http-actions.providers :as providers]
   [metabase-enterprise.http-actions.resolve :as resolve]
   [metabase-enterprise.http-actions.schema :as http-actions.schema]
   [metabase.actions.core :as actions]
   [metabase.actions.schema :as actions.schema]
   [metabase.analytics.core :as analytics]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.api.routes.common :refer [+auth]]
   [metabase.data-apps.core :as data-apps]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.util.api-error :as api-error]
   [metabase.util.i18n :refer [tru]])
  (:import
   (clojure.lang ExceptionInfo)))

(set! *warn-on-reflection* true)

(defn- check-http-action-admin-request
  "Throws a 403 unless the current user is a superuser and `request` isn't a data app's, whose code would see what an
  admin-only HTTP action endpoint answers, and a 402 without the feature HTTP actions need."
  [request]
  (api/check-superuser)
  (when (data-apps/data-app-request? request)
    (api/throw-403))
  (actions/check-enabled))

(api.macros/defendpoint :get "/template" :- [:sequential ::http-actions.schema/provider]
  "The providers of the templates that HTTP actions of type `http_action_provider` use, each with its secret and env
  slots and its templates. Superusers only, with the data apps feature that HTTP actions need."
  [_route-params _query-params _body request]
  (check-http-action-admin-request request)
  (providers/all))

(defn- track-http-action-executed!
  "Send the Snowplow event of a run of the HTTP `action`, saved or a draft, under the grant `http-grant`, which is its
  source."
  [action http-grant]
  (analytics/track-event! :snowplow/action
                          (cond-> {:event  :action-executed
                                   :source http-grant
                                   :type   (keyword (:type action))}
                            (:id action) (assoc :action_id (:id action)))))

(defn- retry-after-response
  "The error response to `e`, an error of an HTTP action's call that says when to retry, with that as its `Retry-After`
  header, as the API's error handling would answer `e` otherwise."
  [^ExceptionInfo e]
  (let [{:keys [status-code retry-after] :as data} (ex-data e)]
    {:status  status-code
     :headers {"Retry-After" (str retry-after)}
     :body    (merge {:message (ex-message e)} (api-error/response-data data))}))

(defenterprise execute-http-action!
  "Run the HTTP `action`, which `request` names by `action-id`, its id or entity id, with `parameters` under the grant
  a data app's `request` gives, in place of the read check, since only admins read HTTP actions. The grant is checked
  first, so a caller without one gets a 403 for an archived action too; an archived action is a 404. An error that says
  when to retry, `:retry-after`, gets a 429 with a `Retry-After` header: a user who calls more often than
  [[limits/check-call!]] allows."
  :feature :data-apps
  [request action action-id parameters]
  (actions/check-enabled)
  (let [grant             (data-apps/http-action-grant request action action-id)
        _                 (api/check-404 (not (:archived action)))
        client-request-id (get-in request [:headers "x-metabase-request-id"])]
    (try
      (limits/check-call!)
      (track-http-action-executed! action (:http-grant grant))
      ;; a Ring response, as the result's fields come from the upstream: returned as they are, `status`, `body` and
      ;; `headers` fields would make the response
      {:status 200
       :body   (actions/execute-action! action parameters (assoc grant :client-request-id client-request-id))}
      (catch ExceptionInfo e
        (if (:retry-after (ex-data e))
          (retry-after-response e)
          (throw e))))))

(api.macros/defendpoint :post "/test" :- [:map {:closed                  true
                                                :openapi/response-schema ::http-actions.schema/http-action.test-run}
                                          [:status [:= 200]]
                                          [:body   ::http-actions.schema/http-action.test-run]]
  "Run an HTTP action, the saved one with `action_id` or the draft `action`, with `parameters`, and return the request
  as sent, the raw response and the result, or the error when the request failed once rendered, with secrets masked.
  Superusers only. A data app never calls it: its code would see raw responses."
  [_route-params
   _query-params
   {:keys [action_id action parameters]}
   :- [:map {:closed true}
       [:action_id  {:optional true} [:maybe ::actions.schema/id]]
       [:action     {:optional true} [:maybe ::http-actions.schema/http-action.draft]]
       [:parameters {:optional true} [:maybe ::actions.schema/execute-parameter-values]]]
   request]
  (check-http-action-admin-request request)
  (api/check-400 (= 1 (count (keep identity [action_id action]))) (tru "Give either action_id or action."))
  (let [action (if action_id
                 (api/check-404 (actions/select-action :id action_id :archived false))
                 action)]
    (api/check-400 (actions/http-type? action) (tru "Only an HTTP action can be tested."))
    (track-http-action-executed! action :admin-test)
    ;; a Ring response of its own, so that nothing of the upstream's answer, which the body holds, can be read as one
    {:status 200
     ;; the grant the superuser check above earns
     :body   (execute/test-http-action! action (update-keys parameters name) {:http-grant :admin-test})}))

(api.macros/defendpoint :post "/resolve" :- ::http-actions.schema/http-action.resolved
  "Resolve the HTTP action `action`, the map of a saved one or of a draft, to the `http_action` definition it runs as,
  with `env_defaults`, the defaults of the provider's env slots that the definition relies on, by env name. It backs the
  resolved request view of the editor and detaching a template action. A draft is checked as a save would check it, but
  for its name, and answers a 400 with `errors` by the key of their path. Superusers only. A data app never calls it."
  [_route-params
   _query-params
   {:keys [action]} :- [:map {:closed true}
                        [:action ::http-actions.schema/http-action.draft]]
   request]
  (check-http-action-admin-request request)
  (resolve/resolve-draft action))

(def routes
  "`/api/ee/http-action` routes."
  (api.macros/ns-handler *ns* +auth))

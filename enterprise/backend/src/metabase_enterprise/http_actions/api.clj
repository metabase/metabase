(ns metabase-enterprise.http-actions.api
  "`/api/ee/http-action/` endpoints, and the data apps feature's side of `POST /api/action/:id/execute` for an HTTP
  action."
  (:require
   [metabase-enterprise.http-actions.cache :as http-actions.cache]
   [metabase-enterprise.http-actions.impl :as impl]
   [metabase-enterprise.http-actions.providers :as providers]
   [metabase-enterprise.http-actions.schema :as http-actions.schema]
   [metabase.actions.core :as actions]
   [metabase.actions.models :as actions.models]
   [metabase.actions.schema :as actions.schema]
   [metabase.analytics.core :as analytics]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.api.routes.common :refer [+auth]]
   [metabase.data-apps.core :as data-apps]
   [metabase.eid-translation.core :as eid-translation]
   [metabase.global-system.system :as system]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.util.api-error :as api-error]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli.schema :as ms]
   [metabase.util.throttle :as u.throttle])
  (:import
   (clojure.lang ExceptionInfo)))

(set! *warn-on-reflection* true)

(defn new-http-action-throttle
  "A throttle of at most 120 calls of HTTP actions per user in any minute, those answered from a stored entry included,
  as each reads the app DB and the others can hold a request thread for up to their timeout."
  []
  (u.throttle/make-per-key-throttler :user-id :attempts-threshold 120 :attempt-ttl-ms 60000))

(def ^:private http-action-throttle
  (system/mutable-component-handle ::http-action-throttle new-http-action-throttle))

(defn http-action-throttle-handle
  "The [[metabase.global-system.mutable-component/MutableComponentHandle]] for the throttle on calls of HTTP actions, a
  [[new-http-action-throttle]]."
  []
  http-action-throttle)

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
  "Run the HTTP `action`, which `request` names by `action-id`, its id or entity id, with `parameters` and the body's
  `fresh` and `read` under the grant a data app's `request` gives, in place of the read check, since only admins read
  HTTP actions. The grant is checked first, so a caller without one gets a 403 for an archived action too; an archived
  action is a 404. A result of an action that caches answers `X-Metabase-Result-Age`,
  `X-Metabase-Result-TTL` and `Cache-Status`. A user who calls more often than [[http-action-throttle]] allows gets a
  429 `too-many-requests` with a `Retry-After` header, and the call goes no further. An error of the call that says
  when to retry, `:retry-after`, gets the header too: a refusal of the user's upstream budget or of the action's hold,
  an upstream 429, or an upstream 503 that sent `Retry-After`."
  :feature :data-apps
  [request action action-id parameters {:keys [fresh read]}]
  (actions/check-enabled)
  (let [grant     (data-apps/http-action-grant request action action-id)
        _         (api/check-404 (not (:archived action)))
        throttled (try
                    (u.throttle/check-per-key @http-action-throttle api/*current-user-id*)
                    nil
                    (catch ExceptionInfo e
                      e))]
    (if throttled
      (u.throttle/throttle-response
       throttled
       {:message    (tru "You made more than 120 calls of HTTP actions in a minute. Try again in {0} seconds."
                         (u.throttle/retry-after-seconds throttled))
        :error-code "too-many-requests"})
      (let [client-request-id (get-in request [:headers "x-metabase-request-id"])]
        (track-http-action-executed! action (:http-grant grant))
        (try
          ;; a Ring response, as the result's fields come from the upstream: returned as they are, `status`, `body` and
          ;; `headers` fields would make the response
          (let [result  (actions/execute-action! action parameters (assoc grant
                                                                          :client-request-id client-request-id
                                                                          :fresh?            fresh
                                                                          :read?             read))
                headers (http-actions.cache/cache-headers result)]
            (cond-> {:status 200 :body result}
              headers (assoc :headers headers)))
          (catch ExceptionInfo e
            (if (:retry-after (ex-data e))
              (retry-after-response e)
              (throw e))))))))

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
     :body   (impl/test-http-action! action (update-keys parameters name) {:http-grant :admin-test})}))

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
  (impl/resolve-draft action))

(api.macros/defendpoint :post "/:id/cache/invalidate" :- [:map {:closed true}
                                                          [:cache_invalidated_at ms/TemporalInstant]]
  "Clear the result cache of the HTTP action with `id`, its id or entity id, on every node, and answer the time from
  which results count: one stored before it isn't served again. An action that doesn't cache has nothing to clear.
  Superusers only, also where remote sync keeps HTTP actions read-only, since the time is runtime state that no
  export holds. A data app never calls it."
  [{:keys [id]} :- [:map {:closed true}
                    [:id [:or ::actions.schema/id ms/NanoIdString]]]
   _query-params
   _body
   request]
  (check-http-action-admin-request request)
  {:cache_invalidated_at (api/check-404 (actions.models/invalidate-http-action-cache!
                                         (eid-translation/->id-or-404 :action id)))})

(def routes
  "`/api/ee/http-action` routes."
  (api.macros/ns-handler *ns* +auth))

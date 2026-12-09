(ns metabase-enterprise.http-actions.api
  "`/api/ee/http-action/` endpoints, and the data apps feature's side of `POST /api/action/:id/execute` for an HTTP
  action."
  (:require
   [metabase-enterprise.http-actions.cache :as http-actions.cache]
   [metabase-enterprise.http-actions.execute :as execute]
   [metabase-enterprise.http-actions.limits :as limits]
   [metabase-enterprise.http-actions.resolve :as resolve]
   [metabase-enterprise.http-actions.schema :as http-actions.schema]
   [metabase.actions.core :as actions]
   [metabase.actions.models :as actions.models]
   [metabase.actions.schema :as actions.schema]
   [metabase.analytics.core :as analytics]
   [metabase.api-scope.data-app :as api-scope]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.api.routes.common :refer [+auth]]
   [metabase.data-apps.core :as data-apps]
   [metabase.eid-translation.core :as eid-translation]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.util.api-error :as api-error]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli.schema :as ms])
  (:import
   (clojure.lang ExceptionInfo)))

(set! *warn-on-reflection* true)

(defn- track-http-action-executed!
  "Send the Snowplow event of a run of the HTTP `action`, saved or a draft, under the grant `http-grant`, which is its
  source, a dev run's being a dev preview's."
  [action http-grant]
  (analytics/track-event! :snowplow/action
                          (cond-> {:event  :action-executed
                                   :source (get {:dev-run :dev-preview} http-grant http-grant)
                                   :type   (keyword (:type action))}
                            (:id action) (assoc :action_id (:id action)))))

(defn- retry-after-response
  "The error response to `e`, an error of an HTTP action's call that says when to retry, with that as its `Retry-After`
  header and as `retry-after` in its body, as the API's error handling would answer `e` otherwise."
  [^ExceptionInfo e]
  (let [{:keys [status-code retry-after] :as data} (ex-data e)]
    {:status  status-code
     :headers {"Retry-After" (str retry-after)}
     :body    (merge {:message (ex-message e) :retry-after retry-after} (api-error/response-data data))}))

(defn- http-action-response
  "The Ring response to a run of the HTTP `action` with `parameters` under `opts`, which hold the grant its endpoint
  checked: its result, with the headers of the result cache, or an error. An error with `:retry-after` gets a
  `Retry-After` header, and the same seconds as `retry-after` in its body."
  [request action parameters opts]
  (try
    (limits/check-call!)
    (track-http-action-executed! action (:http-grant opts))
    ;; a Ring response, as the result's fields come from the upstream: returned as they are, `status`, `body` and
    ;; `headers` fields would make the response
    (let [opts   (assoc opts :client-request-id (get-in request [:headers "x-metabase-request-id"]))
          result (actions/execute-action! action parameters opts)]
      {:status 200 :body result :headers (::http-actions.cache/headers (meta result))})
    (catch ExceptionInfo e
      (if (:retry-after (ex-data e))
        (retry-after-response e)
        (throw e)))))

(defenterprise execute-http-action!
  "Run the HTTP `action` with `parameters` and the body's `fresh` and `read` under the grant a data app's `request`
  gives, in place of the read check, which only admins pass, and answer [[http-action-response]]."
  :feature :data-apps
  [request action parameters {:keys [fresh read]}]
  (let [grant (data-apps/http-action-grant request action)]
    (http-action-response request action parameters (assoc grant :fresh? fresh :read? read))))

(api.macros/defendpoint :post "/test" :- [:map {:closed                  true
                                                :openapi/response-schema ::http-actions.schema/http-action.test-run}
                                          [:status [:= 200]]
                                          [:body   ::http-actions.schema/http-action.test-run]]
  "Run an HTTP action, the saved one with `action_id` or the draft `action`, with `parameters`, and return the request
  as sent, the raw response and the result, or the error when the request failed once rendered, with secrets masked. A
  draft is checked as a save would check it, but for its name, and its service must exist. Superusers only. A data app
  never calls it: its code would see raw responses."
  [_route-params
   _query-params
   {:keys [action_id parameters] draft :action}
   :- [:map {:closed true}
       [:action_id  {:optional true} [:maybe ::actions.schema/id]]
       [:action     {:optional true} [:maybe ::http-actions.schema/http-action.draft]]
       [:parameters {:optional true} [:maybe ::actions.schema/execute-parameter-values]]]]
  (api/check-superuser)
  (api/check-400 (not= (some? action_id) (some? draft)) (tru "Give either action_id or action, not both."))
  (let [action (or draft (api/check-404 (actions/select-action :id action_id :archived false)))]
    (api/check-400 (actions/http-type? action) (tru "Only an HTTP action can be tested."))
    (track-http-action-executed! action :admin-test)
    (some-> draft resolve/check-draft)
    ;; a Ring response of its own, so that nothing of the upstream's answer, which the body holds, can be read as one
    {:status 200
     ;; the grant the superuser check above earns
     :body   (execute/test-http-action! action (update-keys parameters name) {:http-grant :admin-test})}))

(api.macros/defendpoint :post "/:id/cache/invalidate" :- [:map {:closed true}
                                                          [:cache_invalidated_at ms/TemporalInstant]]
  "Clear the result cache of the HTTP action with `id`, its id or entity id, on every node, and answer the time of the
  clear. Superusers only, though HTTP actions are read-only, as the time is runtime state that no export holds."
  [{:keys [id]} :- [:map {:closed true}
                    [:id [:or ::actions.schema/id ms/NanoIdString]]]]
  (api/check-superuser)
  {:cache_invalidated_at (api/check-404 (actions.models/invalidate-http-action-cache!
                                         (eid-translation/->id-or-404 :action id)))})

(defn- admin-key-preview?
  "Whether `request` comes from a data app's dev preview that a superuser's API key authenticates, in a request the
  data-app scope middleware marked. A session takes precedence over a key, so a request that carries both has no
  `:api-key-id`."
  [request]
  (boolean (and (:data-app-scoped? request)
                (:api-key-id request)
                (:is-superuser? request)
                (data-apps/data-app-dev-request? request))))

(api.macros/defendpoint :post "/run" :- [:map {:closed true}
                                         [:status  ms/PositiveInt]
                                         [:headers {:optional true} [:maybe [:map-of :string :string]]]
                                         [:body    :any]]
  "Run the HTTP `action`, the keys of its YAML file but its collection, checked as `POST /test` checks a draft, with
  `parameters` and `read`, a read hook's call, and answer what `POST /api/action/:id/execute` answers for it once
  imported, but never from or into the result cache: a data app's dev preview runs the actions it lists before they are
  on the instance. Only a dev preview that a superuser's API key authenticates may call it."
  {:scope api-scope/data-app}
  [_route-params
   _query-params
   {:keys [action parameters read]}
   :- [:map {:closed true}
       [:action     ::http-actions.schema/http-action.definition]
       [:parameters {:optional true} [:maybe ::actions.schema/execute-parameter-values]]
       [:read       {:optional true} [:maybe :boolean]]]
   request]
  (when-not (admin-key-preview? request)
    (throw (execute/not-allowed)))
  (api/check-400 (actions/http-type? action) (tru "Only an HTTP action can be run."))
  (resolve/check-draft action)
  (http-action-response request
                        (update action :type keyword)
                        (update-keys parameters name)
                        {:http-grant :dev-run :data-app (data-apps/request-data-app request) :read? read}))

(def routes
  "`/api/ee/http-action` routes."
  (api.macros/ns-handler *ns* +auth))

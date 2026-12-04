(ns metabase.actions-rest.api
  "`/api/action/` endpoints."
  (:require
   [metabase.actions-rest.db :as actions-rest.db]
   [metabase.actions.core :as actions]
   [metabase.actions.models :as actions.models]
   [metabase.actions.schema :as actions.schema]
   [metabase.analytics.core :as analytics]
   [metabase.api-scope.data-app :as api-scope]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.data-apps.core :as data-apps]
   [metabase.eid-translation.core :as eid-translation]
   [metabase.global-system.system :as system]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.interface :as mi]
   [metabase.permissions.core :as perms]
   [metabase.public-sharing.validation :as public-sharing.validation]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli.schema :as ms]
   [metabase.util.throttle :as u.throttle]
   [throttle.core :as throttle]
   [toucan2.core :as t2])
  (:import
   (clojure.lang ExceptionInfo)))

(set! *warn-on-reflection* true)

(defn new-http-action-throttle
  "A throttle of at most 60 calls of HTTP actions per user in any minute, as each can hold a request thread for up to
  its timeout."
  []
  (throttle/make-throttler :user-id :attempts-threshold 60 :attempt-ttl-ms 60000))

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

(api.macros/defendpoint :get "/" :- [:sequential ::actions.schema/action]
  "Returns the actions the current user can read, unarchived unless `?archived=true`. Pass optional
  `?model-id=<model-id>` to limit to the actions of a particular model, and optional `?type=<type>` to limit to actions
  of that type. HTTP actions are listed only by their type, and never to a data app."
  {:scope api-scope/data-app}
  [_route-params
   {:keys [model-id archived]
    action-type :type} :- [:map {:closed true}
                           [:model-id {:optional true} [:maybe ::lib.schema.id/card]]
                           [:type     {:optional true} [:maybe ::actions.schema/type]]
                           [:archived {:default false} :boolean]]
   _body
   request]
  (when model-id
    (api/read-check :model/Card model-id))
  (when (actions/http-type? action-type)
    (actions/check-enabled))
  (let [action-ids (when-not (and (actions/http-type? action-type) (data-apps/data-app-request? request))
                     (actions-rest.db/action-ids-visible-to-user
                      (cond-> {:model-id model-id, :archived archived}
                        action-type       (assoc :type action-type)
                        (nil? action-type) (assoc :excluded-types (vec actions.schema/http-types)))))
        actions    (when (seq action-ids)
                     (actions/select-actions-for-ids action-ids))]
    (t2/hydrate (mi/readable actions) :creator :can_write)))

(api.macros/defendpoint :get "/public" :- [:sequential ::actions.schema/action]
  "Fetch a list of Actions with public UUIDs. These actions are publicly-accessible *if* public sharing is enabled."
  []
  (perms/check-has-application-permission :setting)
  (public-sharing.validation/check-public-sharing-enabled)
  (actions-rest.db/public-actions))

(api.macros/defendpoint :get "/:action-id" :- ::actions.schema/action
  "Fetch an Action. A data app never reads an HTTP action, whose definition names the hosts, secrets and env values it
  uses."
  {:scope api-scope/data-app}
  [{:keys [action-id]} :- [:map {:closed true}
                           [:action-id ms/PositiveInt]]
   _query-params
   _body
   request]
  (let [action (-> (actions/select-action :id action-id :archived false)
                   (t2/hydrate :creator :can_write)
                   api/read-check)]
    (when (actions/http-type? action)
      (when (data-apps/data-app-request? request)
        (api/throw-403))
      (actions/check-enabled))
    action))

(api.macros/defendpoint :delete "/:action-id" :- ::api/generic-204-no-content
  "Delete an Action."
  [{:keys [action-id]} :- [:map {:closed true}
                           [:action-id ms/PositiveInt]]]
  (let [action (api/write-check :model/Action action-id)]
    (when (actions/http-type? action)
      (actions/check-enabled))
    (analytics/track-event! :snowplow/action
                            {:event     :action-deleted
                             :type      (:type action)
                             :action_id action-id})
    (actions.models/delete-actions! [action-id]))
  api/generic-204-no-content)

(api.macros/defendpoint :post "/" :- ::actions.schema/action
  "Create a new action."
  [_route-params
   _query-params
   {:keys [parameters]
    action-type :type
    :as action} :- ::actions.schema/action.create-request]
  (api/create-check :model/Action action)
  (when (actions/http-type? action)
    (actions/check-enabled))
  (actions/check-implicit-actions-supported action)
  (actions/check-implicit-action-table-pk action)
  (actions/check-action-databases-enabled action)
  (let [action-id (:id (first (actions.models/create-actions! [(assoc action :creator_id api/*current-user-id*)])))]
    (analytics/track-event! :snowplow/action
                            {:event          :action-created
                             :type           action-type
                             :action_id      action-id
                             :num_parameters (count parameters)})
    (actions/select-action :id action-id)))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :put "/:id"
  "Update an Action."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ::actions.schema/id]]
   _query-params
   action :- ::actions.schema/action.update-request]
  (let [existing-action (api/write-check :model/Action id)
        action          (api/updates-without-collection-when-archiving existing-action action)]
    (when (actions/http-type? existing-action)
      (actions/check-enabled))
    (api/update-check existing-action action)
    (api/check-400 (not (and (:archived action) (get action :model_id (:model_id existing-action))))
                   (tru "A model''s action can''t be archived. Delete it instead."))
    (when (some #(contains? action %) [:dataset_query :database_id :type :kind :model_id :table_id])
      (let [merged (merge (actions/select-action :id id) action)]
        (actions/check-implicit-action-table-pk merged)
        (actions/check-action-databases-enabled merged)))
    (actions.models/update-action! id action nil))
  (let [{:keys [parameters type] :as action} (actions/select-action :id id)]
    (analytics/track-event! :snowplow/action
                            {:event          :action-updated
                             :type           type
                             :action_id      id
                             :num_parameters (count parameters)})
    action))

;; TODO (Cam 10/28/25) -- fix this endpoint route to use kebab-case for consistency with the rest of our REST API
;;
;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-route-uses-kebab-case
                      :metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :post "/:id/public_link"
  "Generate publicly-accessible links for this Action. Returns UUID to be used in public links. (If this
  Action has already been shared, it will return the existing public link rather than creating a new one.) Public
  sharing must be enabled."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ::actions.schema/id]]]
  (api/check-superuser)
  (public-sharing.validation/check-public-sharing-enabled)
  (let [action (api/read-check :model/Action id :archived false)]
    (api/check-400 (not (actions/http-type? action)) (tru "An HTTP action can''t be made public."))
    (actions/check-actions-enabled action)
    {:uuid (or (:public_uuid action)
               (let [uuid (str (random-uuid))]
                 (api/update-check action {:public_uuid uuid, :made_public_by_id api/*current-user-id*})
                 (actions.models/update-actions! [{:id id :public_uuid uuid :made_public_by_id api/*current-user-id*}] nil)
                 uuid))}))

;; TODO (Cam 10/28/25) -- fix this endpoint route to use kebab-case for consistency with the rest of our REST API
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-route-uses-kebab-case]}
(api.macros/defendpoint :delete "/:id/public_link" :- ::api/generic-204-no-content
  "Delete the publicly-accessible link to this Dashboard."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ::actions.schema/id]]]
  ;; check the /application/setting permission, not superuser because removing a public link is possible from
  ;; /admin/settings
  (perms/check-has-application-permission :setting)
  (public-sharing.validation/check-public-sharing-enabled)
  (api/check-exists? :model/Action :id id, :public_uuid [:not= nil], :archived false)
  (actions.models/update-actions! [{:id id :public_uuid nil :made_public_by_id nil}] nil)
  {:status 204, :body nil})

(api.macros/defendpoint :post "/:action-id/execute/values" :- [:map-of :string :any]
  "Fetches the values for filling in execution parameters. Pass PK parameters and values to select.

  Parameters are sent in the request body rather than the query string so their values stay out of URLs and logs."
  {:scope api-scope/data-app}
  [{:keys [action-id]} :- [:map {:closed true}
                           [:action-id ms/PositiveInt]]
   _query-params
   {:keys [parameters]} :- [:map {:closed true}
                            [:parameters ::actions.schema/prefetch-parameter-values]]
   request]
  (some-> (data-apps/request-data-app request) (data-apps/check-action action-id))
  (actions/check-actions-enabled action-id)
  (-> (actions/select-action :id action-id :archived false)
      api/read-check
      (actions/fetch-values parameters)))

(defn- remap-parameter-keys
  "Translate incoming `parameters` keys to the destination parameter `:id` the
   downstream executor expects.

   Query-action parameters have UUID `:id`s with human-readable `:slug` aliases;
   the FE typically sends keys by `:slug` (that's what shows up in the typed
   schema export and in the action editor UI). Implicit-action parameters use
   a slug-form value as their `:id`, so the keys already match.

   Resolution order per incoming key:
     1. Already matches a destination `:id` → passed through.
     2. Matches a destination `:slug` → remapped to that parameter's `:id`.
     3. No match → passed through unchanged so the downstream validator still
        reports it as 'no destination parameter found'."
  [{action-params :parameters} parameters]
  (let [valid-ids (into #{} (map :id) action-params)
        slug->id  (into {} (keep (fn [p] (when-let [s (:slug p)] [s (:id p)]))) action-params)]
    (update-keys parameters
                 (fn [k]
                   (cond
                     (contains? valid-ids k) k
                     (contains? slug->id k)  (get slug->id k)
                     :else                   k)))))

(api.macros/defendpoint :post "/execute" :- :map
  "Execute the ad-hoc `action`, without saving it. Superusers only."
  {:scope api-scope/data-app}
  [_route-params
   _query-params
   {:keys [action parameters]} :- [:map {:closed true}
                                   [:action ::actions.schema/action.adhoc]
                                   [:parameters {:optional true} [:maybe ::actions.schema/execute-parameter-values]]]
   request]
  (api/check-superuser)
  (when (actions/http-type? action)
    (let [message (tru "An HTTP action can''t be run ad hoc; save it first.")]
      (throw (ex-info message {:status-code 400 :error-code "invalid-parameters" :message message
                               :errors {:action message}}))))
  (some-> (data-apps/request-data-app request) (data-apps/check-adhoc-action action))
  (let [action (actions/adhoc-action action)]
    (actions/execute-action! action (remap-parameter-keys action (update-keys parameters name)))))

(defn- track-http-action-executed!
  "Send the Snowplow event of a run of the HTTP `action`, saved or a draft, under the grant `http-grant`, which is its
  source."
  [action http-grant]
  (analytics/track-event! :snowplow/action
                          (cond-> {:event  :action-executed
                                   :source http-grant
                                   :type   (keyword (:type action))}
                            (:id action) (assoc :action_id (:id action)))))

(defn- execute-http-action!
  "Run the HTTP `action`, archived or not, with `parameters` under the grant a data app's `request` gives, in place of
  the read check, since only admins read HTTP actions. A user who calls more often than [[http-action-throttle]] allows
  gets a 429 `too-many-requests` with a `Retry-After` header."
  [request action parameters]
  (actions/check-enabled)
  (let [grant     (data-apps/http-action-grant request action)
        _         (api/check-404 (not (:archived action)))
        throttled (try
                    (throttle/check @http-action-throttle api/*current-user-id*)
                    nil
                    (catch ExceptionInfo e
                      e))]
    (if throttled
      (u.throttle/throttle-response throttled {:message (ex-message throttled) :error-code "too-many-requests"})
      (let [client-request-id (get-in request [:headers "x-metabase-request-id"])]
        (track-http-action-executed! action (:http-grant grant))
        ;; a Ring response, as the result's fields come from the upstream: returned as they are, `status`, `body` and
        ;; `headers` fields would make the response
        {:status 200
         :body   (actions/execute-action! action parameters (assoc grant :client-request-id client-request-id))}))))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :post "/:id/execute"
  "Execute the Action.

   `parameters` should be the mapped dashboard parameters with values."
  {:scope api-scope/data-app}
  [{:keys [id]} :- [:map {:closed true}
                    [:id [:or ::actions.schema/id ms/NanoIdString]]]
   _query-params
   {:keys [parameters], :as _body} :- [:maybe [:map {:closed true}
                                               [:parameters {:optional true} [:maybe ::actions.schema/execute-parameter-values]]]]
   request]
  (let [data-app    (data-apps/request-data-app request)
        resolved-id (eid-translation/->id-or-404 :action id)
        ;; archived ones too, so the type decides who checks it
        action      (api/check-404 (actions/select-action :id resolved-id))]
    (if (actions/http-type? action)
      (execute-http-action! request action (update-keys parameters name))
      (let [_                         (some-> data-app (data-apps/check-action resolved-id))
            {:keys [type] :as action} (api/read-check (when-not (:archived action) action))]
        (analytics/track-event! :snowplow/action
                                {:event     :action-executed
                                 :source    :model_detail
                                 :type      type
                                 :action_id resolved-id})
        (actions/execute-action! action
                                 (remap-parameter-keys action
                                                       (update-keys parameters name)))))))

(api.macros/defendpoint :post "/test" :- [:map {:closed                  true
                                                :openapi/response-schema ::actions.schema/http-action.test-run}
                                          [:status [:= 200]]
                                          [:body   ::actions.schema/http-action.test-run]]
  "Run an HTTP action, the saved one with `action_id` or the draft `action`, with `parameters`, and return the request
  as sent, the raw response and the result, or the error when the request failed once rendered, with secrets masked.
  Superusers only. A data app never calls it: its code would see raw responses."
  [_route-params
   _query-params
   {:keys [action_id action parameters]}
   :- [:map {:closed true}
       [:action_id  {:optional true} [:maybe ::actions.schema/id]]
       [:action     {:optional true} [:maybe ::actions.schema/http-action.draft]]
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
     :body   (actions/test-http-action! action (update-keys parameters name) {:http-grant :admin-test})}))

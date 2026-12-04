(ns metabase.data-apps.core
  (:require
   [metabase.actions.schema :as actions.schema]
   [metabase.analytics.core :as analytics]
   [metabase.api-scope.data-app :as api-scope]
   [metabase.api.macros.scope :as scope]
   [metabase.data-apps.schema :as data-apps.schema]
   [metabase.lib-be.schema :as lib-be.schema]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.premium-features.core :refer [defenterprise defenterprise-schema]]
   [metabase.util.i18n :refer [tru]]))

(defenterprise visible-data-app-filter-select
  "A HoneySQL query of the ids of the data apps that the user described by `user-info` (`:user-id`, `:is-superuser?`)
  can read, or nil, meaning none, without the data apps feature."
  metabase-enterprise.data-apps.core
  [_user-info]
  nil)

(defn data-app-header?
  "Whether `request` carries the `X-Metabase-Client: data-app` header, which a data app sends both published and in its
  dev preview."
  [request]
  (analytics/data-app-client? (get-in request [:headers "x-metabase-client"])))

(defn data-app-slug
  "The slug of the data app that `request` names in its `X-Metabase-Client-Identifier` header, or nil."
  [request]
  (not-empty (get-in request [:headers "x-metabase-client-identifier"])))

(defn full-access?
  "Whether `token-scopes` grant the whole REST API: a session's nil scopes, an unrestricted credential, or a granted
  `\"*\"`, which [[metabase.api-scope.core/scope-matches?]] treats as satisfying every required scope."
  [token-scopes]
  (or (nil? token-scopes)
      (contains? token-scopes ::scope/unrestricted)
      (contains? token-scopes "*")))

(defn data-app-dev-request?
  "Whether `request` comes from a data app's dev preview, which runs the app's queries and actions without them existing
  on the instance; it says so with the `X-Metabase-Data-App-Dev: true` header."
  [request]
  (= "true" (get-in request [:headers "x-metabase-data-app-dev"])))

(defn data-app-request?
  "Whether `request` is confined to the data-app scope: marked by the data-app scope middleware, or authorized by a token
  whose scopes, short of full access, grant it."
  [{:keys [data-app-scoped? token-scopes]}]
  (boolean
   (or data-app-scoped?
       (and (not (full-access? token-scopes))
            (scope/scope-satisfied? (into #{} (filter string?) token-scopes) api-scope/data-app)))))

(defenterprise request-data-app
  "What a data-app `request` is checked as: the app its slug names by [[data-app-slug]], read-checked, or a dev preview
  of it; nil for a request that is not a data app's, or without the data-apps feature."
  metabase-enterprise.data-apps.checks
  [_request]
  nil)

(defenterprise-schema check-adhoc-query :- :nil
  "Throws a 400 unless `data-app` may run `query`, an MBQL or internal query as the `/api/dataset` endpoints take it;
  does nothing without the data-apps feature."
  metabase-enterprise.data-apps.checks
  [_data-app :- ::data-apps.schema/data-app-info
   _query    :- ::lib-be.schema/maybe-legacy-or-internal-query]
  nil)

(defenterprise-schema check-card :- :nil
  "Throws a 400 unless `data-app` may run the card with `card-id`, after a read check of the card; does nothing without
  the data-apps feature."
  metabase-enterprise.data-apps.checks
  [_data-app :- ::data-apps.schema/data-app-info
   _card-id  :- ::lib.schema.id/card]
  nil)

(defenterprise-schema goal-source-refusals :- [:map-of [:tuple :string :int] :string]
  "Refusal messages for the dynamic goal `sources` that `data-app` may not run, keyed by `[type id]`; none without the
  data-apps feature."
  metabase-enterprise.data-apps.checks
  [_data-app :- ::data-apps.schema/data-app-info
   _sources  :- [:sequential [:map [:type :string] [:id :int]]]]
  {})

(defenterprise-schema check-action :- :nil
  "Throws a 400 unless `data-app` may run the action with `action-id`, after a read check of the action; does nothing
  without the data-apps feature."
  metabase-enterprise.data-apps.checks
  [_data-app  :- ::data-apps.schema/data-app-info
   _action-id :- ::lib.schema.id/action]
  nil)

(defenterprise http-action-grant
  "The grant under which a data app's `request`, which names the HTTP `action` by `action-id`, its id or entity id, runs
  it, as options of [[metabase.actions.core/execute-action!]]: `{:http-grant :data-app :data-app app}`, or
  `{:http-grant :dev-preview :data-app {:slug slug}}` for a dev preview. Throws a 403 `not-allowed` unless the request
  is confined to the data-app scope and comes from a live app that the user can open and that lists the action, or
  from a dev preview that an admin's API key authenticated and that names the action by entity id, and a 404
  `action-missing` when the request may run the action but it is archived. Without the data-apps feature, it always
  throws."
  metabase-enterprise.data-apps.checks
  [_request _action _action-id]
  (throw (ex-info (tru "This action can''t be run here.") {:status-code 403 :error-code "not-allowed"})))

(defenterprise-schema check-listed-action-live :- :nil
  "Throws a 404 `action-missing` when `request`'s `data-app` lists the action with entity id `action-id` and no live HTTP
  action has it, or is a dev preview that may run HTTP actions and no action has it, as a lookup by entity id would only
  say it isn't found; does nothing for a numeric `action-id`, any other dev preview, or without the data-apps feature."
  metabase-enterprise.data-apps.checks
  [_request   :- :map
   _data-app  :- ::data-apps.schema/data-app-info
   _action-id :- [:or ::lib.schema.id/action :string]]
  nil)

(defenterprise-schema check-adhoc-action :- :nil
  "Throws a 400 unless `data-app` may run the ad-hoc `action`; does nothing without the data-apps feature."
  metabase-enterprise.data-apps.checks
  [_data-app :- ::data-apps.schema/data-app-info
   _action   :- ::actions.schema/action.adhoc]
  nil)

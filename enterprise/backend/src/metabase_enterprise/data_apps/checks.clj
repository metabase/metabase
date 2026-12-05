(ns metabase-enterprise.data-apps.checks
  "The checks on the requests through which a data app runs queries and actions. A dev preview, which has no app on the
  instance, builds on no card and runs ad-hoc implicit actions, and, with an admin's API key, any HTTP action; an app
  builds only on the cards and runs only the actions in its collection, and the HTTP actions it lists in its allowed
  actions."
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [metabase-enterprise.data-apps.db :as data-apps.db]
   [metabase.actions.core :as actions]
   [metabase.actions.schema :as actions.schema]
   [metabase.api.common :as api]
   [metabase.data-apps.core :as data-apps]
   [metabase.data-apps.schema :as data-apps.schema]
   [metabase.lib-be.schema :as lib-be.schema]
   [metabase.lib.core :as lib]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.premium-features.core :refer [defenterprise defenterprise-schema]]
   [metabase.util.i18n :refer [tru]]))

(set! *warn-on-reflection* true)

(defn- data-app-error
  "A 400 error for a data app's request that breaks a data app rule, with `message`."
  [message]
  (ex-info message {:status-code 400}))

(defn live-app-by-slug
  "The app with `slug`, read-checked. A disabled app is a 404 to non-superusers, like a missing one, so the app says it
  isn't live rather than that the user lacks access."
  [slug]
  (let [app (api/check-404 (some-> slug data-apps.db/data-app-by-slug))]
    (api/check-404 (or api/*is-superuser?* (:enabled app)))
    (api/read-check app)))

(defenterprise request-data-app
  "What a data-app `request` is checked as: the app its slug names by [[data-apps/data-app-slug]], checked by
  [[live-app-by-slug]], so a missing or disabled app is a 404 and an unreadable one a 403, or, for a superuser's dev
  preview request, a preview of the app its slug names, whether the app exists or not; nil for a request that is not
  a data app's."
  :feature :data-apps
  [request]
  (when (data-apps/data-app-request? request)
    (let [slug (data-apps/data-app-slug request)]
      (if (and api/*is-superuser?* (data-apps/data-app-dev-request? request))
        {:slug (api/check-404 slug)}
        (live-app-by-slug slug)))))

(defn- app-collection-id
  "The ID of the collection of the app `data-app`, or nil for a dev preview or an app without one."
  [data-app]
  (:resource_collection_id data-app))

(defn- preview?
  "Whether `data-app` is a dev preview, which has no ID."
  [data-app]
  (not (contains? data-app :id)))

(defn- format-ids
  "`ids` in order, for an error message."
  [ids]
  (str/join ", " (sort ids)))

(defn- in-app-collection?
  "Whether `entity` is in `data-app`'s collection."
  [data-app entity]
  (let [collection-id (app-collection-id data-app)]
    (and (some? collection-id) (= collection-id (:collection_id entity)))))

(defn- check-preview-query
  "Throws a 400 if `query`, a dev preview's MBQL query, builds on a card; its metrics, like everything else, may be any."
  [query]
  (when-let [card-ids (not-empty (set/difference (set (lib/all-source-card-ids query)) (set (lib/all-metric-ids query))))]
    (throw (data-app-error (tru "A data app''s dev preview cannot build on cards, not the cards {0}." (format-ids card-ids))))))

(defn- check-app-query
  "Throws a 400 unless `query`, an app's MBQL query, builds only on the cards in the app's collection, reading no table,
  segment, measure or metric."
  [data-app query]
  (when-let [ids (lib/all-source-table-ids query)]
    (throw (data-app-error (tru "A data app cannot read tables, not the tables {0}." (format-ids ids)))))
  (when-let [ids (lib/all-segment-ids query)]
    (throw (data-app-error (tru "A data app cannot use segments, not the segments {0}." (format-ids ids)))))
  (when-let [ids (lib/all-measure-ids query)]
    (throw (data-app-error (tru "A data app cannot use measures, not the measures {0}." (format-ids ids)))))
  (when-let [ids (lib/all-metric-ids query)]
    (throw (data-app-error (tru "A data app cannot use metrics, not the metrics {0}." (format-ids ids)))))
  (when-let [external (some->> (lib/all-source-card-ids query)
                               (data-apps.db/external-card-ids (app-collection-id data-app))
                               not-empty)]
    (throw (data-app-error (tru "A data app can use only the cards in its own collection, not the cards {0}."
                                (format-ids external))))))

(defenterprise-schema check-adhoc-query :- :nil
  "Throws a 400 unless `data-app` may run `query`, as the `/api/dataset` endpoints normalize it: no internal or native
  query, a dev preview's query that builds on no card, or an app's that builds only on the cards in its collection."
  :feature :data-apps
  [data-app :- ::data-apps.schema/data-app-info
   query    :- ::lib-be.schema/maybe-legacy-or-internal-query]
  (when (= :internal (keyword (:type query)))
    (throw (data-app-error (tru "A data app cannot run internal queries."))))
  (when (lib/any-native-stage? query)
    (throw (data-app-error (tru "A data app cannot run native queries."))))
  (if (preview? data-app)
    (check-preview-query query)
    (check-app-query data-app query))
  nil)

(defn- card-refusal
  "The message refusing `data-app` the card with `card-id`."
  [data-app card-id]
  (if (preview? data-app)
    (tru "A data app''s dev preview cannot run saved cards, not the card {0}." (str card-id))
    (tru "A data app can run only the cards in its own collection, not the card {0}." (str card-id))))

(defenterprise-schema check-card :- :nil
  "Throws a 400 unless `data-app` is an app and the card with `card-id` is in its collection, after a read check of the
  card; a dev preview runs no saved card."
  :feature :data-apps
  [data-app :- ::data-apps.schema/data-app-info
   card-id  :- ::lib.schema.id/card]
  (let [card (api/read-check :model/Card card-id)]
    (when (or (preview? data-app) (not (in-app-collection? data-app card)))
      (throw (data-app-error (card-refusal data-app card-id)))))
  nil)

(defenterprise-schema goal-source-refusals :- [:map-of [:tuple :string :int] :string]
  "Refusal messages for the dynamic goal `sources` that `data-app` may not run, keyed by `[type id]`: a dev preview runs
  no card, an app only the cards in its collection and no measure, as in [[check-adhoc-query]]."
  :feature :data-apps
  [data-app :- ::data-apps.schema/data-app-info
   sources  :- [:sequential [:map [:type :string] [:id :int]]]]
  (let [ids-of   (fn [source-type] (keep #(when (= source-type (:type %)) (:id %)) sources))
        {card-ids true, invalid-ids false} (group-by pos-int? (ids-of "card"))
        external (if (preview? data-app)
                   card-ids
                   (some->> (not-empty (set card-ids))
                            (data-apps.db/external-card-ids (app-collection-id data-app))))
        measures (when-not (preview? data-app) (ids-of "measure"))]
    (into {}
          (concat (map (fn [card-id] [["card" card-id] (card-refusal data-app card-id)]) (concat invalid-ids external))
                  (map (fn [measure-id]
                         [["measure" measure-id]
                          (tru "A data app cannot use measures, not the measure {0}." (str measure-id))])
                       measures)))))

(defenterprise-schema check-action :- :nil
  "Throws a 400 unless `data-app` is an app and the action with `action-id` is in its collection, after a read check of
  the action; a dev preview runs ad-hoc actions alone."
  :feature :data-apps
  [data-app  :- ::data-apps.schema/data-app-info
   action-id :- ::lib.schema.id/action]
  (when (preview? data-app)
    (throw (data-app-error (tru "A data app''s dev preview can run only ad-hoc actions, not the action {0}." (str action-id)))))
  (when-not (in-app-collection? data-app (api/read-check :model/Action action-id))
    (throw (data-app-error (tru "A data app can run only the actions in its own collection, not the action {0}."
                                (str action-id)))))
  nil)

(defn- not-allowed
  "A 403 `not-allowed` with `message`."
  [message]
  (ex-info message {:status-code 403 :error-code "not-allowed"}))

(defn- action-missing
  "A 404 `action-missing` for the action with entity id `action-entity-id`, which an app lists, or a dev preview names,
  but can't run, as it is archived, deleted, or not an HTTP action."
  [action-entity-id]
  (ex-info (tru "The action {0} no longer exists." action-entity-id) {:status-code 404 :error-code "action-missing"}))

(defn- unknown-action
  "A 404 `action-missing` for `action-entity-id`, an entity id that a dev preview names and no action has, which it may
  never have had."
  [action-entity-id]
  (ex-info (tru "No HTTP action has the entity id {0}." action-entity-id)
           {:status-code 404 :error-code "action-missing"}))

(defn- preview-runs-http-actions?
  "Whether a dev preview's `request`, which names the action by `action-id`, may run HTTP actions: it names it by entity
  id, the data-app scope middleware marked it, and an API key of a superuser authenticated it. A session takes
  precedence over a key, so a request that carries both has no `:api-key-id`."
  [request action-id]
  (boolean (and (string? action-id)
                (:data-app-scoped? request)
                (:api-key-id request)
                (:is-superuser? request))))

(defenterprise http-action-grant
  "The grant under which a data app's `request`, which names the HTTP `action` by `action-id`, runs it, when the request
  is confined to the data-app scope by the data-app scope middleware, its app is checked as [[request-data-app]] checks
  it, and the action isn't archived:

  - `{:http-grant :data-app :data-app app}`, when the app lists the action;
  - `{:http-grant :dev-preview :data-app {:slug slug}}` for a dev preview that an admin's API key authenticated and that
    names the action by entity id, with no list, as the app it previews needn't exist on the instance.

  A request whose token scopes alone grant the data-app scope, an OAuth, agent or MCP token's, is no app's. Otherwise
  throws a 403 `not-allowed`, or a 404 `action-missing` for an archived action that the request may run otherwise."
  :feature :data-apps
  [request action action-id]
  (let [app              (when (:data-app-scoped? request)
                           (request-data-app request))
        action-entity-id (:entity_id action)]
    (when-not app
      (throw (not-allowed (tru "This action can''t be run here."))))
    (if (preview? app)
      (when-not (preview-runs-http-actions? request action-id)
        (throw (not-allowed (tru "A data app''s dev preview runs HTTP actions only by entity id, with an admin''s API key."))))
      (when-not (and action-entity-id (data-apps.db/allows-action? (:id app) action-entity-id))
        (throw (not-allowed (tru "The data app {0} can''t run the action {1}: it isn''t among the app''s allowed actions."
                                 (:slug app) (str action-entity-id))))))
    (when (or (:archived action) (not (actions/http-type? action)))
      (throw (action-missing action-entity-id)))
    {:http-grant (if (preview? app) :dev-preview :data-app) :data-app app}))

(defenterprise-schema check-listed-action-live :- :nil
  "Throws a 404 `action-missing` when `request`'s `data-app`, an app, lists the action with entity id `action-id` and no
  live HTTP action has it: none, an archived one, or one of another type; or when `data-app` is a dev preview that may
  run HTTP actions as [[http-action-grant]] says, which has no list, and no action has it. Does nothing for a numeric
  `action-id`, or for any other dev preview."
  :feature :data-apps
  [request   :- :map
   data-app  :- ::data-apps.schema/data-app-info
   action-id :- [:or ::lib.schema.id/action :string]]
  (when (string? action-id)
    (if (preview? data-app)
      (when (and (preview-runs-http-actions? request action-id) (not (data-apps.db/action-exists? action-id)))
        (throw (unknown-action action-id)))
      (when (some #(= action-id (:action_entity_id %)) (data-apps.db/missing-allowed-actions [(:id data-app)]))
        (throw (action-missing action-id)))))
  nil)

(defenterprise-schema check-adhoc-action :- :nil
  "Throws a 400 unless `data-app` is a dev preview and the ad-hoc `action` is an implicit action of no model on a table."
  :feature :data-apps
  [data-app :- ::data-apps.schema/data-app-info
   action   :- ::actions.schema/action.adhoc]
  (when-not (preview? data-app)
    (throw (data-app-error (tru "A data app can run only the actions in its own collection, not ad-hoc ones."))))
  (when-not (and (= :implicit (keyword (:type action))) (nil? (:model_id action)) (:table_id action))
    (throw (data-app-error (tru "A data app''s dev preview can run only implicit actions on a table."))))
  nil)

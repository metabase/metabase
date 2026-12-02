(ns metabase.public-sharing-rest.api
  "Metabase API endpoints for viewing publicly-accessible Cards and Dashboards."
  (:require
   [hiccup.core :as hiccup]
   [medley.core :as m]
   [metabase.actions.core :as actions]
   [metabase.actions.schema :as actions.schema]
   [metabase.analytics.core :as analytics]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.api.routes.common :as routes.common]
   [metabase.dashboards-rest.api :as api.dashboard]
   [metabase.dashboards.schema :as dashboards.schema]
   [metabase.database-routing.core :as database-routing]
   [metabase.documents.prose-mirror :as prose-mirror]
   [metabase.dynamic-goals.core :as dynamic-goals]
   [metabase.events.core :as events]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.schema.constraints :as lib.schema.constraints]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.info :as lib.schema.info]
   [metabase.lib.schema.middleware-options :as lib.schema.middleware-options]
   [metabase.lib.schema.parameter :as lib.schema.parameter]
   [metabase.models.interface :as mi]
   [metabase.parameters.dashboard :as parameters.dashboard]
   [metabase.parameters.params :as params]
   [metabase.parameters.schema :as parameters.schema]
   [metabase.public-sharing-rest.api.refusal]
   [metabase.public-sharing-rest.db :as public-sharing-rest.db]
   [metabase.public-sharing.core :as public-sharing]
   [metabase.public-sharing.validation :as public-sharing.validation]
   [metabase.queries.core :as queries]
   [metabase.queries.schema :as queries.schema]
   [metabase.query-processor.card :as qp.card]
   [metabase.query-processor.dashboard :as qp.dashboard]
   [metabase.query-processor.error-type :as qp.error-type]
   [metabase.query-processor.middleware.constraints :as qp.constraints]
   [metabase.query-processor.middleware.permissions :as qp.perms]
   [metabase.query-processor.pipeline :as qp.pipeline]
   [metabase.query-processor.pivot :as qp.pivot]
   [metabase.query-processor.schema :as qp.schema]
   [metabase.query-processor.streaming :as qp.streaming]
   [metabase.request.core :as request]
   [metabase.tiles.api :as api.tiles]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [ring.util.codec :as codec]
   [throttle.core :as throttle]
   [toucan2.core :as t2])
  (:import
   (clojure.lang ExceptionInfo)))

(set! *warn-on-reflection* true)

(def ^:private ^:const ^Integer default-embed-max-height 800)
(def ^:private ^:const ^Integer default-embed-max-width 1024)

;;; -------------------------------------------------- Public Cards --------------------------------------------------

(defn combine-parameters-and-template-tags
  "Update `card.parameters` to include parameters from template-tags.

  On native queries parameters exists in 2 forms:
  - parameters
  - dataset_query.native.template-tags

  In most cases, these 2 are sync, meaning, if you have a template-tag, there will be a parameter.
  However, since card.parameters is a recently added feature, there may be instances where a template-tag
  is not present in the parameters.
  This function ensures that all template-tags are converted to parameters and added to card.parameters."
  [card]
  (assoc card :parameters (qp.card/combined-parameters-and-template-tags card)))

(defn- blank-dataset-query
  "Replace the contents of `query` with a blank query of the same type, so the query contents themselves (SQL,
  filters, aggregations, template tags, etc.) are never exposed to the general public. MBQL queries keep only their
  source table or source card, plus a placeholder `:count` aggregation per original aggregation, so the frontend can
  still tell MBQL and native queries apart (e.g. to use the pivot endpoints) and resolve `:aggregation` column refs, a
  source table being looked up in `id->table`, a map of table ids to their metadata."
  [query id->table]
  (if (lib/native? query)
    (lib/native-query query "-")
    (if-let [source (or (some->> (lib/primary-source-table-id query) (get id->table))
                        (some->> (lib/primary-source-card-id query) (lib.metadata/card query)))]
      (reduce lib/aggregate
              (lib/query query source)
              (repeatedly (count (lib/aggregations query -1)) lib/count))
      (lib/native-query query "-"))))

(defn keep-param-fields-for-parameters
  "Keep only the `:param_fields` entries keyed by the ids of the object's own `:parameters`. Entries keyed by anything
  else — e.g. a native card's template-tag id with no matching parameter — have no widget to power, so they fail
  closed."
  [card-or-dashboard]
  (m/update-existing card-or-dashboard :param_fields
                     #(select-keys % (into #{} (map :id) (:parameters card-or-dashboard)))))

(defn- table-metadata-by-id
  "A map of table ids to their metadata for the source tables of the queries of `cards`, loaded once per database."
  [cards]
  (into {}
        (mapcat (fn [[_database-id queries]]
                  (let [table-ids (into #{} (keep lib/primary-source-table-id) queries)]
                    (when (seq table-ids)
                      (map (juxt :id identity) (lib.metadata/bulk-metadata (first queries) :metadata/table table-ids))))))
        (group-by lib/database-id
                  (into []
                        (comp (keep :dataset_query) (filter seq) (remove lib/native?))
                        cards))))

(defn remove-card-non-public-columns
  "Remove everything from public `card` that shouldn't be visible to the general public.

  The `:dataset_query` is replaced with a blank query of the same type via [[blank-dataset-query]], whose source tables
  come from `id->table`, a map of table ids to their metadata, loaded for the card alone when not given.

  This function is used by both OSS (for public cards) and EE (for cards in public documents) to ensure
  consistent filtering of sensitive fields across all public sharing endpoints."
  ([card]
   (remove-card-non-public-columns card nil))
  ([card id->table]
   ;; We need to check this to resolve params - we set `request/as-admin` there
   (if qp.perms/*param-values-query*
     card
     (mi/instance
      :model/Card
      (-> card
          (select-keys [:id :name :description :display :visualization_settings :parameters :param_fields :entity_id
                        :dataset_query])
          (update :dataset_query (fn [query]
                                   (cond-> query
                                     (seq query) (blank-dataset-query (or id->table
                                                                          (table-metadata-by-id [card]))))))
          params/remove-param-fields-non-public-columns)))))

(defn public-card
  "Return the public Card with the given `card-id`, removing all columns that should not be visible to the general
  public. Throws a 404 if the Card doesn't exist. With `:enable-embedding? true`, additionally requires embedding
  to be enabled."
  [card-id & {:as options}]
  (binding [params/*ignore-current-user-perms-and-return-all-field-values* true]
    (-> (api/check-404 (public-sharing-rest.db/public-card card-id options))
        combine-parameters-and-template-tags
        (t2/hydrate :param_fields)
        keep-param-fields-for-parameters
        remove-card-non-public-columns)))

(defn- card-with-uuid [uuid] (public-card (public-sharing/public-uuid->id :model/Card uuid)))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/card/:uuid"
  "Fetch a publicly-accessible Card an return query results as well as `:card` information. Does not require auth
   credentials. Public sharing must be enabled."
  [{:keys [uuid]} :- [:map {:closed true}
                      [:uuid ms/UUIDString]]]
  (public-sharing.validation/check-public-sharing-enabled)
  (card-with-uuid uuid))

(defmulti ^:private transform-qp-result
  "Transform results to be suitable for a public endpoint"
  {:arglists '([results])}
  :status)

(defmethod transform-qp-result :default
  [x]
  x)

(defmethod transform-qp-result :completed
  [results]
  (u/select-nested-keys
   results
   [[:data :cols :rows :rows_truncated :insights :requested_timezone :results_timezone]
    [:json_query :parameters]
    :status]))

(defn error-response
  "Reduce a query `error` -- the QP's formatted error response, or the `Throwable->map` of an exception that escaped
  it -- to what public and embedded endpoints are allowed to return: the status and error type, and a generic message
  in place of the original unless the error type is EXPLICITLY allowed to be shown in embeds. Nothing about the query
  itself gets through.

  [[metabase.api-routes.routes]] applies this to every error written by a streaming response under the public and
  embedding routes."
  [{error-type :error_type, :as error}]
  (merge
   {:status :failed}
   (select-keys error [:status :error :error_type])
   (when-not (qp.error-type/show-in-embeds? error-type)
     {:error (tru "An error occurred while running the query.")})))

(defmethod transform-qp-result :failed
  [results]
  (error-response results))

(mr/def ::query-result
  "What [[transform-qp-result]] leaves of a completed query result for a public or embed endpoint: its rows and the
  column metadata needed to show them."
  [:map {:closed true}
   [:status     [:= :completed]]
   [:data       [:map {:closed true}
                 [:cols               ::qp.schema/result-metadata.columns]
                 [:rows               [:sequential [:sequential :any]]]
                 [:rows_truncated     {:optional true} :int]
                 [:insights           {:optional true} [:maybe [:sequential ::qp.schema/insight]]]
                 [:requested_timezone {:optional true} [:maybe :string]]
                 [:results_timezone   {:optional true} [:maybe :string]]]]
   [:json_query {:optional true} [:map {:closed true}
                                  [:parameters {:optional true} [:maybe [:sequential :map]]]]]])

(mr/def ::query-error
  "The body [[error-response]] builds for a failed public or embed query.
  It goes out with a 4XX or 5XX status, never as a streamed result."
  [:map {:closed true}
   [:status     [:= :failed]]
   [:error      {:optional true} [:maybe :string]]
   [:error_type {:optional true} :keyword]])

(mr/def ::query-result-response
  "Response schema for a public or embed endpoint that streams a query result through [[transform-qp-result]].
  A failed query is written as an error response instead, with a [[query-error]] body."
  (qp.streaming/response-schema ::query-result))

(defn- process-query-for-card-with-id-run-fn
  "Create the `:make-run` function used for [[process-query-for-card-with-id]] and [[process-query-for-dashcard]]."
  [qp export-format]
  (fn run [query info]
    (qp.streaming/streaming-response [rff export-format (qp.streaming/safe-filename-prefix (:card-name info))]
      (binding [qp.pipeline/*result* (comp qp.pipeline/*result* transform-qp-result)]
        (request/as-admin
          (qp (update query :info merge info) rff))))))

(mu/defn- export-format->context :- ::lib.schema.info/context
  [export-format :- [:maybe :keyword]]
  (case (keyword export-format)
    :csv  :public-csv-download
    :xlsx :public-xlsx-download
    :json :public-json-download
    :public-question))

(mu/defn process-query-for-card-with-id
  "Run the query for pre-loaded Card `card` with `parameters` and other query options (e.g. `:constraints`).
  Callers are responsible for resolving `card` themselves with a fresh `public-sharing-rest.db/active-card` call (each endpoint should
  select the Card exactly once and thread the loaded entity here). Returns a `StreamingResponse`."
  [card          :- ::queries.schema/card
   export-format :- [:maybe :keyword]
   parameters    :- [:maybe ::parameters.schema/api.parameter-values]
   & {:keys [qp]
      :or   {qp qp.card/process-query-for-card-default-qp}
      :as   options} :- [:maybe
                         [:map {:closed true}
                          [:qp             {:optional true} [:maybe ifn?]]
                          [:constraints    {:optional true} [:maybe ::lib.schema.constraints/constraints]]
                          [:context        {:optional true} [:maybe ::lib.schema.info/context]]
                          [:dashboard-id   {:optional true} [:maybe ::lib.schema.id/dashboard]]
                          [:dashcard       {:optional true} [:maybe ::dashboards.schema/dashboard-card]]
                          [:middleware     {:optional true} [:maybe ::lib.schema.middleware-options/middleware-options]]
                          [:ignore-cache   {:optional true} [:maybe :boolean]]
                          [:card-transform {:optional true} [:maybe ifn?]]]]]
  ;; run this query with full superuser perms
  ;;
  ;; we actually need to bind the current user perms here twice, once so `card-api` will have the full perms when it
  ;; tries to do the `read-check`, and a second time for when the query is ran (async) so the QP middleware will have
  ;; the correct perms
  (request/as-admin
    (m/mapply qp.card/process-query-for-card card export-format
              :parameters parameters
              :context    (export-format->context export-format)
              :qp         qp
              :make-run   process-query-for-card-with-id-run-fn
              options)))

;;; Chart context resolvers: one per public chart identity shape. A chart route and its `/goal-values` route resolve
;;; through the same fn with the same arguments, so a check added to a resolver guards both. A public link signs no
;;; parameter values, so `:signed-parameter-ids` is always empty.

(defn- resolve-public-card
  "`{:card card}` for the public Card with `uuid`. 400 when public sharing is disabled, 404 when no unarchived Card
  has the uuid."
  [uuid]
  (public-sharing.validation/check-public-sharing-enabled)
  {:card                 (api/check-404 (public-sharing/public-uuid->model :model/Card uuid))
   :signed-parameter-ids #{}})

(defn ^:private process-query-for-card-with-public-uuid
  "Run query for a *public* Card with UUID. If public sharing is not enabled, this throws an exception. Returns a
  `StreamingResponse` object that should be returned as the result of an API endpoint."
  [uuid export-format parameters & options]
  (let [{:keys [card]} (resolve-public-card uuid)]
    (apply process-query-for-card-with-id card export-format parameters options)))

#_{:clj-kondo/ignore [:metabase/validate-defendpoint-query-params-use-kebab-case]}
(api.macros/defendpoint :get "/card/:uuid/query"
  :- ::query-result-response
  "Fetch a publicly-accessible Card an return query results as well as `:card` information. Does not require auth
   credentials. Public sharing must be enabled."
  [{:keys [uuid]} :- [:map {:closed true}
                      [:uuid ms/UUIDString]]
   {:keys [parameters]} :- [:map {:closed true}
                            [:parameters   {:optional true} [:maybe ::parameters.schema/api.parameter-values]]
                            [:ignore_cache {:optional true} [:maybe ms/BooleanValue]]]]
  (process-query-for-card-with-public-uuid uuid :api parameters))

;; TODO (Cam 10/28/25) -- fix this endpoint so it uses kebab-case for query parameters for consistency with the rest
;; of the REST API
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-query-params-use-kebab-case]}
(api.macros/defendpoint :get "/card/:uuid/query/:export-format"
  :- (qp.streaming/export-response-schema ::query-result)
  "Fetch a publicly-accessible Card and return query results in the specified format. Does not require auth
  credentials. Public sharing must be enabled."
  [{:keys [uuid export-format]} :- [:map {:closed true}
                                    [:uuid          ms/UUIDString]
                                    [:export-format ::qp.schema/export-format]]
   {:keys [parameters format_rows pivot_results]} :- [:map {:closed true}
                                                      [:format_rows   {:default false} :boolean]
                                                      [:pivot_results {:default false} :boolean]
                                                      [:parameters    {:optional true} [:maybe ::parameters.schema/api.parameter-values]]
                                                      [:csv_include_bom {:optional true} [:maybe ms/BooleanValue]]]]
  (process-query-for-card-with-public-uuid
   uuid
   export-format
   parameters
   :constraints nil
   :middleware {:process-viz-settings? true
                :js-int-to-string?     false
                :format-rows?          format_rows
                :pivot?                pivot_results}))

;;; ----------------------------------------------- Public Dashboards ------------------------------------------------

(def ^:private action-public-keys
  "The only keys for an action that should be visible to the general public."
  #{:name
    :id
    :database_id ;; needed to check if the database has actions enabled on the frontend
    :visualization_settings
    :parameters})

(defn- public-action
  "Returns a public version of `action`, removing all data that should not be visible to the general public."
  [action]
  (let [hidden-parameter-ids (->> (get-in action [:visualization_settings :fields])
                                  vals
                                  (keep (fn [x]
                                          (when (true? (:hidden x))
                                            (:id x))))
                                  set)]
    (-> action
        (update :parameters (fn [parameters]
                              (remove #(contains? hidden-parameter-ids (:id %)) parameters)))
        (update-in [:visualization_settings :fields] (fn [fields]
                                                       (m/remove-keys hidden-parameter-ids fields)))
        (select-keys action-public-keys))))

(defn- public-dashcard-timeline-ids
  [{:keys [card] :as dashcard}]
  (when (and (pos-int? (:id card))
             (false? (:archived card))
             (not (queries/dashcard-hides-card-events? dashcard)))
    (not-empty (queries/card-exposed-timeline-ids card))))

(defn- public-timeline-events
  [timeline-ids]
  ;; A public dashboard authorizes its saved event selection without granting collection access.
  (when (seq timeline-ids)
    (when-let [active-ids (not-empty (public-sharing-rest.db/active-timeline-ids timeline-ids))]
      (public-sharing-rest.db/active-timeline-events active-ids))))

(defn- public-dashcard-timeline-events
  [{{settings :visualization_settings} :card, :as dashcard} events]
  (let [timeline-ids (public-dashcard-timeline-ids dashcard)
        excluded-ids (:timeline.excluded_timeline_event_ids settings)
        excluded-ids (if (sequential? excluded-ids) (set excluded-ids) #{})]
    (filterv #(and (contains? timeline-ids (:timeline_id %))
                   (not (contains? excluded-ids (:id %))))
             events)))

(defn- public-dashcards
  [dashcards]
  (let [events    (public-timeline-events (into #{} (mapcat public-dashcard-timeline-ids) dashcards))
        id->table (table-metadata-by-id (mapcat (fn [dashcard] (cons (:card dashcard) (:series dashcard))) dashcards))]
    (for [dashcard dashcards]
      (-> (select-keys dashcard [:id :card :card_id :dashboard_id :series :col :row :size_x :dashboard_tab_id
                                 :size_y :parameter_mappings :visualization_settings :action :inline_parameters])
          (assoc :timeline_events (public-dashcard-timeline-events dashcard events))
          (update :card remove-card-non-public-columns id->table)
          (update :series (fn [series]
                            (for [series series]
                              (remove-card-non-public-columns series id->table))))
          (m/update-existing :action public-action)))))

(mu/defn public-dashboard :- ::dashboards.schema/dashboard
  "Return the public Dashboard with the given `dashboard-id`, removing all columns that should not be visible to
  the general public. Throws a 404 if the Dashboard doesn't exist. With `:enable-embedding? true`, additionally
  requires embedding to be enabled."
  [dashboard-id :- [:maybe ::lib.schema.id/dashboard]
   & {:as options} :- [:maybe [:map {:closed true} [:enable-embedding? {:optional true} [:maybe :boolean]]]]]
  (binding [params/*ignore-current-user-perms-and-return-all-field-values* true
            params/*field-id-context* (atom params/empty-field-id-context)]
    (-> (api/check-404 (public-sharing-rest.db/public-dashboard dashboard-id options))
        (t2/hydrate [:dashcards :card :series :dashcard/action] :tabs :param_fields)
        keep-param-fields-for-parameters
        params/remove-param-fields-non-public-columns
        api.dashboard/add-query-average-durations
        (update :dashcards public-dashcards))))

(defn- dashboard-with-uuid [uuid] (public-dashboard (public-sharing/public-uuid->id :model/Dashboard uuid)))

(defn- dashboard-with-uuid-for-param-values
  "Light Dashboard fetch for the public param-value endpoints. Unlike [[dashboard-with-uuid]]/[[public-dashboard]] it
  skips the full hydration (dashcards/cards/series/tabs/param_fields/query-average-durations) -- `param-values` and
  `dashboard-param-remapped-value` only need `:resolved-params`, which they hydrate themselves. Matches how the embed
  param-value endpoints fetch the Dashboard."
  [uuid]
  (api/check-404 (public-sharing/public-uuid->model :model/Dashboard uuid)))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-query-params-use-kebab-case
                      :metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/dashboard/:uuid"
  "Fetch a publicly-accessible Dashboard. Does not require auth credentials. Public sharing must be enabled."
  [{:keys [uuid]} :- [:map {:closed true}
                      [:uuid ms/UUIDString]]
   _query-params :- [:map {:closed true}
                     [:dashboard_load_id {:optional true} [:maybe ms/NonBlankString]]]]
  (public-sharing.validation/check-public-sharing-enabled)
  (u/prog1 (dashboard-with-uuid uuid)
    (events/publish-event! :event/dashboard-read {:object-id (:id <>), :user-id api/*current-user-id*})))

(defn- resolve-public-dashcard
  "`{:dashboard :dashcard :card}` for Card `card-id` on DashboardCard `dashcard-id` of the public Dashboard with
  `uuid`. 400 when public sharing is disabled; 404 when the Card or Dashboard is missing or archived, the
  DashboardCard is missing, or they don't belong together."
  [uuid dashcard-id card-id]
  (public-sharing.validation/check-public-sharing-enabled)
  (let [card      (api/check-404 (public-sharing-rest.db/active-card card-id))
        dashboard (api/check-404 (public-sharing/public-uuid->model :model/Dashboard uuid))
        dashcard  (api/check-404 (public-sharing-rest.db/dashcard dashcard-id))]
    ;; [[qp.dashboard/process-query-for-dashcard]] checks this again for the chart routes
    (qp.dashboard/check-card-and-dashcard-are-in-dashboard (:id dashboard) card-id dashcard)
    {:dashboard dashboard, :dashcard dashcard, :card card, :signed-parameter-ids #{}}))

(defn process-query-for-dashcard
  "Return the results of running a query for pre-loaded Card `card` on pre-loaded DashboardCard `dashcard` belonging to
  pre-loaded Dashboard `dashboard`.

  Additional options:
  * `parameters`    - MBQL query parameters, already decoded and validated by the caller's endpoint schema
  * `export-format` - `:api` (default format with metadata), `:json` (results only), `:csv`, or `:xslx`. Default: `:api`
  * `qp`            - QP function to run the query with. Default [[qp/process-query]] + [[qp/userland-context]]

  Callers are responsible for 404-checking each entity before threading it here. Returns a `StreamingResponse`."
  {:arglists '([& {:keys [dashboard dashcard card export-format parameters] :as options}])}
  [& {:keys [export-format parameters qp dashboard dashcard card preview]
      :or   {qp            qp.card/process-query-for-card-default-qp
             export-format :api}
      :as   options}]
  (let [options (merge
                 {:context     :public-dashboard
                  :constraints (qp.constraints/default-query-constraints)}
                 (dissoc options :preview)
                 {:dashboard     dashboard
                  :dashcard      dashcard
                  :card          card
                  :parameters    parameters
                  :export-format export-format
                  :qp            qp
                  :executed-by   (when preview api/*current-user-id*)
                  :make-run      process-query-for-card-with-id-run-fn})]
    ;; Run this query with full superuser perms. We don't want the various perms checks failing because there are no
    ;; current user perms; if this Dashcard is public you're by definition allowed to run it without a perms check
    ;; anyway
    (request/as-admin
      ;; Even if we have a current user, we don't want this request associated with a particular user because it's
      ;; public. This also prevents setting user-specific parameters (for example, if a logged in user is visiting a
      ;; page that has locked parameters, we don't want them to get those same parameters next time they visit this
      ;; dashboard in Metabase proper.)
      (binding [api/*current-user-id* nil]
        (m/mapply qp.dashboard/process-query-for-dashcard options)))))

(defn process-tiles-query-for-dashcard
  "Like [[process-query-for-dashcard]], but renders a map tile for pre-loaded Card `card` on pre-loaded DashboardCard
  `dashcard` belonging to pre-loaded Dashboard `dashboard`. Runs with the same superuser perms and anonymized current
  user as [[process-query-for-dashcard]].

  Callers are responsible for 404-checking each entity before threading it here. Returns a Ring response."
  [dashboard dashcard card parameters zoom x y lat-field lon-field & [{:keys [preview]}]]
  (let [executed-by (when preview api/*current-user-id*)]
    (request/as-admin
      (binding [api/*current-user-id* nil]
        (api.tiles/process-tiles-query-for-dashcard dashboard dashcard card
                                                    parameters zoom x y lat-field lon-field
                                                    {:executed-by executed-by
                                                     :context (if preview :embedded-dashboard :map-tiles)})))))

#_{:clj-kondo/ignore [:metabase/validate-defendpoint-query-params-use-kebab-case]}
(api.macros/defendpoint :get "/dashboard/:uuid/dashcard/:dashcard-id/card/:card-id"
  :- ::query-result-response
  "Fetch the results for a Card in a publicly-accessible Dashboard. Does not require auth credentials. Public
   sharing must be enabled."
  [{:keys [uuid dashcard-id card-id]} :- [:map {:closed true}
                                          [:uuid        ms/UUIDString]
                                          [:dashcard-id ms/PositiveInt]
                                          [:card-id     ms/PositiveInt]]
   {:keys [parameters]} :- [:map {:closed true}
                            [:parameters   {:optional true} [:maybe ::parameters.schema/api.parameter-values]]
                            [:ignore_cache {:optional true} [:maybe ms/BooleanValue]]]]
  (let [{:keys [dashboard dashcard card]} (resolve-public-dashcard uuid dashcard-id card-id)]
    (process-query-for-dashcard
     :dashboard     dashboard
     :card          card
     :dashcard      dashcard
     :export-format :api
     :parameters    parameters)))

(api.macros/defendpoint :post ["/dashboard/:uuid/dashcard/:dashcard-id/card/:card-id/:export-format"
                               :export-format qp.schema/export-formats-regex]
  :- (qp.streaming/export-response-schema ::query-result)
  "Fetch the results of running a publicly-accessible Card belonging to a Dashboard and return the data in one of the
  export formats. Does not require auth credentials. Public sharing must be enabled."
  [{:keys [uuid dashcard-id card-id export-format]} :- [:map {:closed true}
                                                        [:uuid          ms/UUIDString]
                                                        [:dashcard-id   ms/PositiveInt]
                                                        [:card-id       ms/PositiveInt]
                                                        [:export-format ::qp.schema/export-format]]
   _query-parameters
   {:keys [format_rows pivot_results parameters]} :- [:map {:closed true}
                                                      [:parameters    {:optional true} [:maybe ::parameters.schema/api.parameter-values]]
                                                      [:format_rows   {:default false} ms/BooleanValue]
                                                      [:pivot_results {:default false} ms/BooleanValue]
                                                      [:csv_include_bom {:optional true} [:maybe ms/BooleanValue]]]]
  (let [{:keys [dashboard dashcard card]} (resolve-public-dashcard uuid dashcard-id card-id)]
    (u/prog1 (process-query-for-dashcard
              :dashboard     dashboard
              :card          card
              :dashcard      dashcard
              :export-format export-format
              :parameters    parameters
              :constraints   nil
              :middleware    {:process-viz-settings? true
                              :format-rows?          format_rows
                              :pivot?                pivot_results}))))

(api.macros/defendpoint :post "/dashboard/:uuid/dashcard/:dashcard-id/execute/values" :- [:map-of :string :any]
  "Fetches the values for filling in execution parameters. Pass PK parameters and values to select.

  Parameters are sent in the request body rather than the query string so their values stay out of URLs and logs."
  [{:keys [uuid dashcard-id]} :- [:map {:closed true}
                                  [:uuid        ms/UUIDString]
                                  [:dashcard-id ms/PositiveInt]]
   _query-params
   {:keys [parameters]} :- [:map {:closed true}
                            [:parameters ::actions.schema/prefetch-parameter-values]]]
  (public-sharing.validation/check-public-sharing-enabled)
  (let [dashboard-id (api/check-404 (public-sharing/public-uuid->id :model/Dashboard uuid))]
    (api/check-404 (public-sharing-rest.db/dashcard-id-in-dashboard dashcard-id dashboard-id))
    (request/with-current-user nil
      (actions/fetch-values
       (api/check-404 (actions/dashcard->action dashcard-id))
       parameters))))

(def ^:private dashcard-execution-throttle (throttle/make-throttler :dashcard-id :attempts-threshold 5000))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :post "/dashboard/:uuid/dashcard/:dashcard-id/execute"
  "Execute the associated Action in the context of a `Dashboard` and `DashboardCard` that includes it.

   `parameters` should be the mapped dashboard parameters with values."
  [{:keys [uuid dashcard-id]} :- [:map {:closed true}
                                  [:uuid        ms/UUIDString]
                                  [:dashcard-id ms/PositiveInt]]
   _query-params
   {:keys [parameters], :as _body} :- [:map {:closed true}
                                       [:parameters {:optional true} [:maybe ::actions.schema/execute-parameter-values]]
                                       [:modelId    {:optional true} [:maybe ms/PositiveInt]]]]
  (let [throttle-message (try
                           (throttle/check dashcard-execution-throttle dashcard-id)
                           nil
                           (catch ExceptionInfo e
                             (get-in (ex-data e) [:errors :dashcard-id])))
        throttle-time (when throttle-message
                        (second (re-find #"You must wait ([0-9]+) seconds" throttle-message)))]
    (if throttle-message
      (cond-> {:status 429
               :body throttle-message}
        throttle-time (assoc :headers {"Retry-After" throttle-time}))
      (do
        (public-sharing.validation/check-public-sharing-enabled)
        (let [dashboard-id (api/check-404 (public-sharing/public-uuid->id :model/Dashboard uuid))]
          ;; Run this query with full superuser perms. We don't want the various perms checks
          ;; failing because there are no current user perms; if this Dashcard is public
          ;; you're by definition allowed to run it without a perms check anyway
          (request/as-admin
            ;; Undo middleware string->keyword coercion
            (actions/execute-dashcard! dashboard-id dashcard-id (update-keys parameters name)
                                       ;; `as-admin` grants perms but leaves the user nil, so the audit row has no
                                       ;; executor; the context is what says the run came from a public link
                                       {:context :public-action-execute})))))))

(defn- iframe
  "Return an `<iframe>` HTML fragment to embed a public page."
  ^String [^String url width height]
  (hiccup/html [:iframe {:src         url
                         :width       width
                         :height      height
                         :frameborder 0}]))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/oembed"
  "oEmbed endpoint used to retrieve embed code and metadata for a (public) Metabase URL."
  [_route-params
   {:keys [url maxheight maxwidth]}
   :- [:map {:closed true}
       [:url       ms/NonBlankString]
       [:format    {:optional true} [:maybe
                                     {:description (str "The format param is not used by the API, but is required as"
                                                        " part of the oEmbed spec: http://oembed.com/#section2 just"
                                                        " return an error if `format` is specified and it's anything"
                                                        " other than `json`.")}
                                     [:enum "json"]]]
       [:maxheight {:default default-embed-max-height} pos-int?]
       [:maxwidth  {:default default-embed-max-width}  pos-int?]]]
  {:version "1.0"
   :type    "rich"
   :width   maxwidth
   :height  maxheight
   :html    (iframe url maxwidth maxheight)})

;;; ----------------------------------------------- Public Action ------------------------------------------------

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/action/:uuid"
  "Fetch a publicly-accessible Action. Does not require auth credentials. Public sharing must be enabled."
  [{:keys [uuid]} :- [:map {:closed true}
                      [:uuid ms/UUIDString]]]
  (public-sharing.validation/check-public-sharing-enabled)
  (let [action (api/check-404 (actions/select-action :id (public-sharing/public-uuid->id :model/Action uuid)))]
    (actions/check-actions-enabled action)
    (public-action action)))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                        FieldValues, Search, Remappings                                         |
;;; +----------------------------------------------------------------------------------------------------------------+

;;; ------------------------------------------------ Param Values -------------------------------------------------

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/card/:uuid/params/:param-key/values"
  "Fetch values for a parameter on a public card."
  [{:keys [uuid param-key]} :- [:map {:closed true}
                                [:uuid      ms/UUIDString]
                                [:param-key ms/NonBlankString]]]
  (public-sharing.validation/check-public-sharing-enabled)
  (let [card (public-sharing/public-uuid->model :model/Card uuid)]
    (request/as-admin
      (queries/card-param-values card param-key))))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/card/:uuid/params/:param-key/search/:query"
  "Fetch values for a parameter on a public card containing `query`."
  [{:keys [uuid param-key query]} :- [:map {:closed true}
                                      [:uuid      ms/UUIDString]
                                      [:param-key ms/NonBlankString]
                                      [:query     ms/NonBlankString]]]
  (public-sharing.validation/check-public-sharing-enabled)
  (let [card (public-sharing/public-uuid->model :model/Card uuid)]
    (request/as-admin
      (queries/card-param-values card param-key query))))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/card/:uuid/params/:param-key/remapping"
  "Fetch the remapped value for the given `value` of parameter with ID `:param-key` of card with UUID `uuid`."
  [{:keys [uuid param-key]} :- [:map {:closed true}
                                [:uuid      ms/UUIDString]
                                [:param-key ms/NonBlankString]]
   {:keys [value]}          :- [:map {:closed true} [:value :string]]]
  (public-sharing.validation/check-public-sharing-enabled)
  (let [card (public-sharing/public-uuid->model :model/Card uuid)]
    (request/as-admin
      (queries/card-param-remapped-value card param-key (codec/url-decode value)))))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/dashboard/:uuid/params/:param-key/values"
  "Fetch filter values for dashboard parameter `param-key`."
  [{:keys [uuid param-key]} :- [:map {:closed true}
                                [:uuid      ms/UUIDString]
                                [:param-key ms/NonBlankString]]
   constraint-param-key->value :- (ms/string-keyed-map [:ref ::lib.schema.parameter/parameter.value])]
  (public-sharing.validation/check-public-sharing-enabled)
  (let [dashboard (dashboard-with-uuid-for-param-values uuid)]
    (request/as-admin
      (binding [qp.perms/*param-values-query* true]
        (parameters.dashboard/param-values dashboard param-key constraint-param-key->value)))))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/dashboard/:uuid/params/:param-key/search/:query"
  "Fetch filter values for dashboard parameter `param-key`, containing specified `query`."
  [{:keys [uuid param-key query]} :- [:map {:closed true}
                                      [:uuid      ms/UUIDString]
                                      [:param-key ms/NonBlankString]
                                      [:query     ms/NonBlankString]]
   constraint-param-key->value :- (ms/string-keyed-map [:ref ::lib.schema.parameter/parameter.value])]
  (public-sharing.validation/check-public-sharing-enabled)
  (let [dashboard (dashboard-with-uuid-for-param-values uuid)]
    (request/as-admin
      (binding [qp.perms/*param-values-query* true]
        (parameters.dashboard/param-values dashboard param-key constraint-param-key->value query)))))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/dashboard/:uuid/params/:param-key/remapping"
  "Fetch the remapped value for the given `value` of parameter with ID `:param-key` of dashboard with UUID `uuid`."
  [{:keys [uuid param-key]} :- [:map {:closed true}
                                [:uuid      ms/UUIDString]
                                [:param-key ms/NonBlankString]]
   {:keys [value]}          :- [:map {:closed true} [:value :string]]]
  (public-sharing.validation/check-public-sharing-enabled)
  (let [dashboard (dashboard-with-uuid-for-param-values uuid)]
    (request/as-admin
      (binding [qp.perms/*param-values-query* true]
        (parameters.dashboard/dashboard-param-remapped-value dashboard param-key (codec/url-decode value))))))

;;; ----------------------------------------------------- Pivot Tables -----------------------------------------------

;; TODO -- why do these endpoints START with `/pivot/` whereas the version in Dash
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-query-params-use-kebab-case]}
(api.macros/defendpoint :get "/pivot/card/:uuid/query"
  :- ::query-result-response
  "Fetch a publicly-accessible Card an return query results as well as `:card` information. Does not require auth
   credentials. Public sharing must be enabled."
  [{:keys [uuid]} :- [:map {:closed true}
                      [:uuid ms/UUIDString]]
   {:keys [parameters]} :- [:map {:closed true}
                            [:parameters   {:optional true} [:maybe ::parameters.schema/api.parameter-values]]
                            [:ignore_cache {:optional true} [:maybe ms/BooleanValue]]]]
  (process-query-for-card-with-public-uuid uuid :api parameters
                                           :qp qp.pivot/run-pivot-query))

#_{:clj-kondo/ignore [:metabase/validate-defendpoint-query-params-use-kebab-case]}
(api.macros/defendpoint :get "/pivot/dashboard/:uuid/dashcard/:dashcard-id/card/:card-id"
  :- ::query-result-response
  "Fetch the results for a Card in a publicly-accessible Dashboard. Does not require auth credentials. Public
  sharing must be enabled."
  [{:keys [uuid dashcard-id card-id]} :- [:map {:closed true}
                                          [:uuid        ms/UUIDString]
                                          [:card-id     ms/PositiveInt]
                                          [:dashcard-id ms/PositiveInt]]
   {:keys [parameters]} :- [:map {:closed true}
                            [:parameters   {:optional true} [:maybe ::parameters.schema/api.parameter-values]]
                            [:ignore_cache {:optional true} [:maybe ms/BooleanValue]]]]
  (let [{:keys [dashboard dashcard card]} (resolve-public-dashcard uuid dashcard-id card-id)]
    (process-query-for-dashcard
     :dashboard     dashboard
     :card          card
     :dashcard      dashcard
     :export-format :api
     :parameters    parameters
     :qp            qp.pivot/run-pivot-query)))

(def ^:private action-execution-throttle
  "Rate limit at 10 actions per 1000 ms on a per action basis.
   The goal of rate limiting should be to prevent very obvious abuse, but it should
   be relatively lax so we don't annoy legitimate users."
  (throttle/make-throttler :action-uuid
                           :attempts-threshold 10
                           :initial-delay-ms 1000
                           :attempt-ttl-ms 1000
                           :delay-exponent 1))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :post "/action/:uuid/execute"
  "Execute the Action.

   `parameters` should be the mapped dashboard parameters with values."
  [{:keys [uuid]} :- [:map {:closed true}
                      [:uuid ms/UUIDString]]
   _query-params
   {:keys [parameters], :as _body} :- [:map {:closed true}
                                       [:parameters {:optional true} [:maybe ::actions.schema/execute-parameter-values]]]]
  (let [throttle-message (try
                           (throttle/check action-execution-throttle uuid)
                           nil
                           (catch ExceptionInfo e
                             (get-in (ex-data e) [:errors :action-uuid])))
        throttle-time (when throttle-message
                        (second (re-find #"You must wait ([0-9]+) seconds" throttle-message)))]
    (if throttle-message
      (cond-> {:status 429
               :body   throttle-message}
        throttle-time (assoc :headers {"Retry-After" throttle-time}))
      (do
        (public-sharing.validation/check-public-sharing-enabled)
        ;; Run this query with full superuser perms. We don't want the various perms checks
        ;; failing because there are no current user perms; if this Dashcard is public
        ;; you're by definition allowed to run it without a perms check anyway
        (request/as-admin
          (let [action (api/check-404 (actions/select-action :id (public-sharing/public-uuid->id :model/Action uuid)))]
            (actions/check-actions-enabled action)
            (analytics/track-event! :snowplow/action
                                    {:event     :action-executed
                                     :source    :public_form
                                     :type      (:type action)
                                     :action_id (:id action)})
            ;; Undo middleware string->keyword coercion
            (actions/execute-action! action (update-keys parameters name)
                                     ;; see the note on the public dashcard endpoint above
                                     {:context :public-action-execute})))))))

;;; ----------------------------------------------------- Map Tiles --------------------------------------------------

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/tiles/card/:uuid/:zoom/:x/:y"
  "Generates a single tile image for a publicly-accessible Card using the map visualization. Does not require auth
  credentials. Public sharing must be enabled."
  [{:keys [uuid zoom x y]}
   :- [:map {:closed true}
       [:uuid ms/UUIDString]
       [:zoom ms/Int]
       [:x ms/Int]
       [:y ms/Int]]
   {:keys [parameters latField lonField]}
   :- [:map {:closed true}
       [:parameters {:optional true} ::parameters.schema/api.parameter-values]
       [:latField ::api.tiles/legacy-ref]
       [:lonField ::api.tiles/legacy-ref]]]
  (public-sharing.validation/check-public-sharing-enabled)
  (let [card (api/check-404 (public-sharing/public-uuid->model :model/Card uuid))]
    (request/as-admin
      (api.tiles/process-tiles-query-for-card card parameters zoom x y latField lonField))))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/tiles/dashboard/:uuid/dashcard/:dashcard-id/card/:card-id/:zoom/:x/:y"
  "Generates a single tile image for a Card using the map visualization in a publicly-accessible Dashboard. Does not
  require auth credentials. Public sharing must be enabled."
  [{:keys [uuid dashcard-id card-id zoom x y]}
   :- [:map {:closed true}
       [:uuid        ms/UUIDString]
       [:dashcard-id ms/PositiveInt]
       [:card-id     ms/PositiveInt]
       [:zoom        ms/Int]
       [:x           ms/Int]
       [:y           ms/Int]]
   {:keys [parameters latField lonField]}
   :- [:map {:closed true}
       [:parameters {:optional true} ::parameters.schema/api.parameter-values]
       [:latField ::api.tiles/legacy-ref]
       [:lonField ::api.tiles/legacy-ref]]]
  (public-sharing.validation/check-public-sharing-enabled)
  (let [dashboard (api/check-404 (public-sharing/public-uuid->model :model/Dashboard uuid))
        dashcard  (api/check-404 (public-sharing-rest.db/dashcard dashcard-id))
        card      (api/check-404 (public-sharing-rest.db/active-card card-id))]
    (process-tiles-query-for-dashcard dashboard dashcard card
                                      parameters zoom x y latField lonField)))

;;; ------------------------------------------------ Public Documents -------------------------------------------------

(defn- remove-document-non-public-columns
  "Remove sensitive fields from a document before exposing it publicly.

  We filter out collection_id, creator_id, public_uuid, and other sensitive fields to prevent unauthenticated users
  from discovering internal organizational structure, permissions boundaries, or who created the document. Only the
  document content itself, basic metadata, and embedded cards are safe to expose publicly."
  [document]
  (select-keys document [:id :name :document :created_at :updated_at :cards]))

(defn- public-document
  "Fetch a public document with all embedded cards hydrated upfront.

  We hydrate cards eagerly (rather than requiring separate requests per card) to avoid N+1 queries and provide a
  consistent experience with public dashboards. This also allows us to filter sensitive fields from all cards at
  once before exposing them to unauthenticated users. The document and all cards must not be archived to be
  accessible publicly."
  [document-id]
  (let [document     (-> (api/check-404 (public-sharing-rest.db/public-document document-id))
                         ;; Hydrate cards via Toucan batched hydration to avoid N+1 queries
                         (t2/hydrate :cards))
        embedded-ids (set (prose-mirror/card-ids document))]
    (-> document
        ;; Filter sensitive fields from all cards before exposing publicly
        (update :cards #(-> (select-keys % embedded-ids)
                            (update-vals remove-card-non-public-columns)))
        (dissoc :content_type)
        remove-document-non-public-columns)))

(defn- validate-card-in-public-document
  "Ensure a card is actually embedded in the specified public document before running queries.

  We validate the document-card association to prevent users from querying arbitrary cards by guessing IDs. Only
  cards explicitly embedded in the public document (via document_id FK) are accessible through public document
  endpoints. This prevents bypassing collection permissions by accessing cards through public document routes.

  Returns the loaded `:model/Card` entity so the caller can thread it downstream without re-selecting it."
  [uuid card-id]
  (let [document (api/check-404 (public-sharing-rest.db/document-content (public-sharing/public-uuid->id :model/Document uuid)))]
    (api/check-404 (when (contains? (set (prose-mirror/card-ids document)) card-id)
                     (public-sharing-rest.db/active-card-in-document card-id (:id document))))))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/document/:uuid"
  "Fetch a publicly-accessible Document. Does not require auth credentials. Public sharing must be enabled.

  Returns a Document with sensitive fields removed (excludes collection_id, permissions, creator details, etc.).
  Includes all embedded Cards with their metadata hydrated so the frontend doesn't need to make separate
  requests for each card — just like public Dashboards do."
  [{:keys [uuid]} :- [:map {:closed true}
                      [:uuid ms/UUIDString]]]
  (public-sharing.validation/check-public-sharing-enabled)
  (let [document (public-document (public-sharing/public-uuid->id :model/Document uuid))]
    (events/publish-event! :event/document-read {:object-id (:id document), :user-id api/*current-user-id*})
    document))

(defn- resolve-public-document-card
  "`{:card card}` for Card `card-id` embedded in the public Document with `uuid`. 400 when public sharing is disabled,
  404 when the Document or Card is missing or archived, or the Card isn't embedded in the Document."
  [uuid card-id]
  (public-sharing.validation/check-public-sharing-enabled)
  {:card                 (validate-card-in-public-document uuid card-id)
   :signed-parameter-ids #{}})

(api.macros/defendpoint :get "/document/:uuid/card/:card-id"
  :- ::query-result-response
  "Run a query for a Card that's embedded in a public Document. Doesn't require auth credentials. Public sharing must
  be enabled."
  [{:keys [uuid card-id]} :- [:map {:closed true}
                              [:uuid    ms/UUIDString]
                              [:card-id ms/PositiveInt]]
   {:keys [parameters]} :- [:map {:closed true}
                            [:parameters {:optional true} [:maybe ::parameters.schema/api.parameter-values]]]]
  (let [{:keys [card]} (resolve-public-document-card uuid card-id)]
    ;; Run the query as admin since public documents are available to everyone anyway
    (u/prog1 (process-query-for-card-with-id
              card
              :api
              parameters
              :constraints (qp.constraints/default-query-constraints))
      (events/publish-event! :event/card-read {:object-id card-id :user-id api/*current-user-id* :context :question}))))

(api.macros/defendpoint :post "/document/:uuid/card/:card-id/:export-format"
  :- (qp.streaming/export-response-schema ::query-result)
  "Fetch a Card embedded in a public Document and return query results in the specified format.
  Does not require auth credentials. Public sharing must be enabled."
  [{:keys [uuid card-id export-format]} :- [:map {:closed true}
                                            [:uuid          ms/UUIDString]
                                            [:card-id       ms/PositiveInt]
                                            [:export-format ::qp.schema/export-format]]
   _query-params
   {:keys [parameters format_rows pivot_results]} :- [:map {:closed true}
                                                      [:parameters    {:optional true} [:maybe ::parameters.schema/api.parameter-values]]
                                                      [:format_rows   {:default false} ms/BooleanValue]
                                                      [:pivot_results {:default false} ms/BooleanValue]
                                                      [:csv_include_bom {:optional true} [:maybe ms/BooleanValue]]]]
  (let [{:keys [card]} (resolve-public-document-card uuid card-id)]
    (process-query-for-card-with-id
     card
     export-format
     parameters
     :constraints nil
     :middleware {:process-viz-settings? true
                  :js-int-to-string?     false
                  :format-rows?          format_rows
                  :pivot?                pivot_results})))

;;; ----------------------------------------------- Dynamic goal values ------------------------------------------------

(mr/def ::goal-values-response
  "Response schema for a public or embed `/goal-values` endpoint."
  (qp.streaming/response-schema ::dynamic-goals/goal-values))

(api.macros/defendpoint :get "/card/:uuid/goal-values"
  :- ::goal-values-response
  "Fetch the values of the dynamic goals of a publicly-accessible Card. Does not require auth credentials. Public
  sharing must be enabled."
  [{:keys [uuid]} :- [:map {:closed true}
                      [:uuid ms/UUIDString]]]
  (dynamic-goals/chart-context-goal-values-response (resolve-public-card uuid)))

(api.macros/defendpoint :get "/dashboard/:uuid/dashcard/:dashcard-id/card/:card-id/goal-values"
  :- ::goal-values-response
  "Fetch the values of the dynamic goals of a Card in a publicly-accessible Dashboard. Does not require auth
  credentials. Public sharing must be enabled."
  [{:keys [uuid dashcard-id card-id]} :- [:map {:closed true}
                                          [:uuid        ms/UUIDString]
                                          [:dashcard-id ms/PositiveInt]
                                          [:card-id     ms/PositiveInt]]]
  (dynamic-goals/chart-context-goal-values-response (resolve-public-dashcard uuid dashcard-id card-id)))

(api.macros/defendpoint :get "/document/:uuid/card/:card-id/goal-values"
  :- ::goal-values-response
  "Fetch the values of the dynamic goals of a Card embedded in a public Document. Does not require auth credentials.
  Public sharing must be enabled."
  [{:keys [uuid card-id]} :- [:map {:closed true}
                              [:uuid    ms/UUIDString]
                              [:card-id ms/PositiveInt]]]
  (dynamic-goals/chart-context-goal-values-response (resolve-public-document-card uuid card-id)))

;;; ----------------------------------------- Route Definitions & Complaints -----------------------------------------

;; TODO - a smart person would probably just parse the UUIDs automatically in middleware as appropriate for
;;`/dashboard` vs `/card`

;;; A public link has no user attributes to route by, so public queries use the router database when it grants anonymous
;;; access.

(defn- enforce-anonymous-database-routing
  "Ring middleware that runs a public request with database routing resolved for anonymous access (see above)."
  [handler]
  (fn [request respond raise]
    (database-routing/with-database-routing-off-if-granted
      (handler request respond raise))))

(def ^:private ^{:arglists '([handler])} +anonymous-database-routing
  (routes.common/wrap-middleware-for-open-api-spec-generation enforce-anonymous-database-routing))

(def ^{:arglists '([request respond raise])} routes
  "`/api/public` routes. Enforces public-sharing-enabled check via middleware, in addition to
  per-endpoint checks, and resolves database routing for anonymous access (see above)."
  (api.macros/ns-handler *ns*
                         public-sharing.validation/+public-sharing-enabled
                         +anonymous-database-routing))

(comment metabase.public-sharing-rest.api.refusal/keep-me)

(def ^{:arglists '([request respond raise])} refusal-routes
  "`/api/public-link-refusal` routes."
  (api.macros/ns-handler 'metabase.public-sharing-rest.api.refusal api/+check-superuser))

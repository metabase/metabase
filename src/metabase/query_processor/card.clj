(ns metabase.query-processor.card
  "Code for running a query in the context of a specific Card."
  (:refer-clojure :exclude [mapv select-keys not-empty])
  (:require
   [clojure.string :as str]
   [medley.core :as m]
   [metabase.api.common :as api]
   [metabase.cache.core :as cache]
   [metabase.events.core :as events]
   [metabase.lib.core :as lib]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.constraints :as lib.schema.constraints]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.info :as lib.schema.info]
   [metabase.lib.schema.middleware-options :as lib.schema.middleware-options]
   [metabase.lib.schema.parameter :as lib.schema.parameter]
   [metabase.lib.schema.template-tag :as lib.schema.template-tag]
   [metabase.parameters.schema :as parameters.schema]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.queries.models.query :as queries.query]
   [metabase.queries.schema :as queries.schema]
   [metabase.query-processor :as qp]
   [metabase.query-processor.error-type :as qp.error-type]
   [metabase.query-processor.middleware.constraints :as qp.constraints]
   [metabase.query-processor.middleware.permissions :as qp.perms]
   [metabase.query-processor.middleware.results-metadata :as qp.results-metadata]
   [metabase.query-processor.pivot :as qp.pivot]
   [metabase.query-processor.schema :as qp.schema]
   ;; the legacy QP pipeline still conveys the metadata provider via the ambient store; no MBQL 5 path yet
   ^{:clj-kondo/ignore [:deprecated-namespace]}
   [metabase.query-processor.store :as qp.store]
   [metabase.query-processor.streaming :as qp.streaming]
   [metabase.query-processor.util :as qp.util]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.match :as match]
   [metabase.util.performance :refer [mapv select-keys not-empty]]))

(set! *warn-on-reflection* true)

(defenterprise cache-strategy
  "Returns cache strategy for a card. In EE, this checks the hierarchy for the card, dashboard, or
  database (in that order). In OSS returns root configuration, taking card's :cache_invalidated_at
  into consideration."
  metabase-enterprise.cache.strategies
  [card _dashboard-id]
  (cache/card-strategy (cache/root-strategy) card))

(defn- enrich-strategy [strategy query]
  (case (:type strategy)
    :ttl (let [et (queries.query/average-execution-time-ms (qp.util/query-hash query))]
           (assoc strategy :avg-execution-ms (or et 0)))
    strategy))

(defn card-cache-strategy
  "The cache strategy for running `query`, a query of `card`, on the dashboard with `dashboard-id` (nil for none)."
  [card dashboard-id query]
  (enrich-strategy (cache-strategy card dashboard-id) query))

(mu/defn- explict-stage-references :- [:set :int]
  [parameters :- [:maybe ::parameters.schema/parameters]]
  (into #{}
        (keep (fn [{:keys [target]}]
                (some-> target lib/parameter-target-dimension-options :stage-number)))
        parameters))

(defn- point-parameters-to-last-stage
  "Points temporal-unit parameters to the last stage.
  This function is normally called for models or metrics, where the first and the last
  stages are the same. By using -1 as stage number we make sure that the expansion of
  models/metrics doesn't cause the filter to be added at the wrong stage."
  [parameters]
  (mapv (fn [{:keys [target], :as parameter}]
          (cond-> parameter
            (:stage-number (lib/parameter-target-dimension-options target))
            (update :target lib/update-parameter-target-dimension-options #(assoc % :stage-number -1))))
        parameters))

(mu/defn- last-stage-number
  [query :- ::lib.schema/query]
  (dec (count (:stages query))))

(mu/defn- add-stage-to-temporal-unit-parameters :- ::lib.schema.parameter/parameters
  "Points temporal-unit parameters to the penultimate stage unless the stage is specified."
  [parameters :- ::lib.schema.parameter/parameters]
  (mapv (fn [{param-type :type, :keys [target], :as parameter}]
          (cond-> parameter
            (and (= param-type :temporal-unit)
                 (lib/parameter-target-is-dimension? target)
                 (nil? (:stage-number (lib/parameter-target-dimension-options target))))
            (update :target lib/update-parameter-target-dimension-options #(assoc % :stage-number -2))))
        parameters))

(mu/defn query-for-card :- [:maybe ::lib.schema/query]
  "Generate a query for a saved Card"
  [{dataset-query :dataset_query
    card-type     :type
    :as           card} :- ::queries.schema/card
   parameters  :- [:maybe ::parameters.schema/parameters]
   constraints :- [:maybe ::lib.schema.constraints/constraints]
   middleware  :- [:maybe ::lib.schema.middleware-options/middleware-options]
   & [ids] :- [:* [:maybe [:map {:closed true}
                           [:dashboard-id {:optional true} [:maybe ::lib.schema.id/dashboard]]
                           [:dashcard-id  {:optional true} [:maybe ::lib.schema.id/dashcard]]]]]]
  (when (seq dataset-query)
    (let [stage-numbers           (explict-stage-references parameters)
          explicit-stage-numbers? (boolean (seq stage-numbers))
          parameters              (cond-> parameters
                                    ;; models are not transparent (questions and metrics are)
                                    (and explicit-stage-numbers? (= card-type :model))
                                    point-parameters-to-last-stage)
          ;; The FE might have "added" a stage so that a question with breakouts
          ;; at the last stage can be filtered on the summary results. We know
          ;; this happened if we get a reference to one above the last stage.
          filter-stage-added?     (and explicit-stage-numbers?
                                       (= (inc (last-stage-number dataset-query))
                                          (apply max stage-numbers)))
          query                   (cond-> dataset-query
                                    (and explicit-stage-numbers?
                                         (or
                                          ;; stage-number 0 means filtering the results of models and metrics
                                          (not= card-type :question)
                                          ;; the FE assumed an extra stage, so we add it
                                          filter-stage-added?))
                                    lib/append-stage)
          query                   (-> query
                                      (dissoc :constraints :middleware)
                                      (m/assoc-some :constraints (not-empty constraints)
                                                    :parameters  (not-empty (cond-> parameters
                                                                              filter-stage-added? add-stage-to-temporal-unit-parameters))
                                                    :middleware  (not-empty middleware)))
          cs                      (card-cache-strategy card (:dashboard-id ids) query)]
      (-> query
          (assoc :cache-strategy cs)
          (->> (lib/normalize ::lib.schema/query))))))

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *allow-arbitrary-mbql-parameters*
  "In 0.41.0+ you can no longer add arbitrary `:parameters` to a query for a saved question -- only parameters for
  template tags that are part of a /native/ query may be supplied (only native queries can have template tags); the
  type of the parameter has to agree with the type of the template tag as well. This variable controls whether or not
  this constraint is enforced.

  Normally, when running a query in the context of a /Card/, this is `false`, and the constraint is enforced. By
  binding this to a truthy value you can disable the checks. Currently this is only done
  by [[metabase.query-processor.dashboard]], which does its own parameter validation before handing off to the code
  here."
  false)

;;; These live here rather than in [[metabase.queries.models.card]] so the QP can use them without
;;; depending on the Card model.
(mu/defn parameter-template-tag? :- :boolean
  "Whether a parameter is created for this template tag, as opposed to tags that splice content into the query itself,
  like snippets, card references, and tables."
  [{tag-type :type, widget-type :widget-type} :- [:maybe ::lib.schema.template-tag/template-tag]]
  (boolean
   (and tag-type
        (or (contains? lib.schema.template-tag/raw-value-template-tag-types tag-type)
            (= tag-type :temporal-unit)
            (and (= tag-type :dimension) widget-type (not= widget-type :none))))))

;;; TODO -- move this to Lib so the logic can be shared between the backend and frontend (?)
;;;
;;; NOTE: this should mirror `getTemplateTagParameters` in frontend/src/metabase-lib/parameters/utils/template-tags.ts
;;; If this function moves you should update the comment that links to this one (#40013)
;;;
;;; TODO -- does this belong HERE or in the `parameters` module?
(mu/defn template-tag-parameters :- ::parameters.schema/parameters
  "Transforms native query's `template-tags` into `parameters`.
  An older style was to not include `:template-tags` onto cards as parameters. I think this is a mistake and they
  should always be there. Apparently lots of e2e tests are sloppy about this so this is included as a convenience."
  [card :- [:maybe ::queries.schema/card]]
  (for [{tag-type :type, widget-type :widget-type, :as tag} (some-> card :dataset_query not-empty lib/all-template-tags)
        :when                         (parameter-template-tag? tag)]
    {:id       (:id tag)
     :type     (or widget-type (case tag-type
                                 :temporal-unit :temporal-unit
                                 :date    :date/single
                                 :text    :string/=
                                 :number  :number/=
                                 :boolean :boolean/=
                                 ;; fallback; should be unreachable since :when filters
                                 ;; to raw-value-template-tag-types
                                 :string/=))
     :target   (if (contains? #{:dimension :temporal-unit} tag-type)
                 [:dimension [:template-tag (:name tag)]]
                 [:variable  [:template-tag (:name tag)]])
     :name     (:display-name tag)
     :slug     (:name tag)
     :default  (:default tag)
     :required (boolean (:required tag))}))

(mu/defn- card-template-tag-parameters
  "Template tag parameters that have been specified for the Card's `query` (`:dataset_query`), if any, returned as a map
  in the format

    {\"template_tag_parameter_name\" :parameter-type, ...}

  Template tag parameter name is the name of the parameter as it appears in the query, e.g. `{{id}}` has the `:name`
  `\"id\"`.

  Parameter type in this case is something like `:string` or `:number` or `:date/month-year`; parameters passed in as
  parameters to the API request must be allowed for this type (i.e. `:string/=` is allowed for a `:string` parameter,
  but `:number/=` is not)."
  [query :- [:maybe ::lib.schema/query]]
  (let [query (api/check-404 query)]
    (into
     {}
     (keep (fn [[param-name {widget-type :widget-type, tag-type :type}]]
             ;; Field Filter parameters have a `:type` of `:dimension` and the widget type that should be used is
             ;; specified by `:widget-type`. Non-Field-filter parameters just have `:type`. So prefer
             ;; `:widget-type` if available but fall back to `:type` if not.
             (cond
               (and (= tag-type :dimension)
                    (not= widget-type :none))
               [param-name widget-type]

               (or (contains? lib.schema.template-tag/raw-value-template-tag-types tag-type)
                   (= tag-type :temporal-unit))
               [param-name tag-type])))
     (lib/all-template-tags-map query))))

(mu/defn check-allowed-parameter-value-type
  "If a parameter (i.e., a template tag or Dashboard parameter) is specified with `widget-type` (e.g.
  `:date/all-options`), make sure a user is allowed to pass in parameters with value type `parameter-value-type` (e.g.
  `:date/range`) for it when running the query, otherwise throw an Exception.

  `parameter-name` is used only for the Exception message and data and can be a name or parameter ID (whichever is
  more appropriate; Dashboard stuff uses ID while Card stuff tends to use `:name` at this point).

  Background: some more-specific parameter types aren't allowed for certain types of parameters.
  See [[metabase.legacy-mbql.schema/parameter-types]] for details."
  [parameter-name       :- :string
   widget-type          :- ::lib.schema.parameter/widget-type
   parameter-value-type :- ::lib.schema.parameter/type]
  (when-not (lib.schema.parameter/parameter-type-and-widget-type-allowed-together? parameter-value-type widget-type)
    (let [allowed-types (lib.schema.parameter/allowed-parameter-types-for-template-tag-widget-type widget-type)]
      ;; if we're running into errors where `parameter-value-type` is `:text`, that might be because it's the
      ;; `:default` value in the schema these days
      (throw (ex-info (tru "Invalid parameter value type {0} for parameter {1} with widget type {2}. Parameter value must be one of: {3}"
                           parameter-value-type
                           (pr-str parameter-name)
                           widget-type
                           (str/join ", " (sort allowed-types)))
                      {:type              qp.error-type/invalid-parameter
                       :invalid-parameter parameter-name
                       :template-tag-type widget-type
                       :allowed-types     allowed-types})))))

(defn- infer-parameter-name
  "Attempt to infer the name of a parameter. Uses `:name` if explicitly specified, otherwise attempts to infer this by
  parsing `:target`. Parameters are matched up by name for validation purposes."
  [{parameter-name :name, :keys [target]}]
  (or
   parameter-name
   (match/match-one target
     [:template-tag tag-name]
     (name tag-name))))

(defn- target-template-tag-name
  [tag-id->name target]
  (match/match-one target
    [:template-tag (tag-name :guard string?)]
    tag-name

    [:template-tag (tag-ref :guard map?)]
    (get tag-id->name (:id tag-ref))))

(mu/defn- validate-card-parameters
  "Unless [[*allow-arbitrary-mbql-parameters*]] is truthy, check to make all supplied `parameters` actually match up
  with template tags in `dataset-query` (the query for the Card with `card-id`)."
  [card-id       :- ::lib.schema.id/card
   dataset-query :- [:maybe ::lib.schema/query]
   parameters    :- [:maybe [:ref ::lib.schema.parameter/parameters]]]
  (when-not *allow-arbitrary-mbql-parameters*
    (let [template-tags (card-template-tag-parameters dataset-query)
          tag-id->name  (into {} (map (fn [[nm tag]] [(:id tag) nm]))
                              (lib/all-template-tags-map dataset-query))]
      (doseq [request-parameter parameters
              :let              [parameter-name (or (target-template-tag-name tag-id->name (:target request-parameter))
                                                    (infer-parameter-name request-parameter))]]
        (let [matching-widget-type (or (get template-tags parameter-name)
                                       (throw (ex-info (tru "Invalid parameter: Card {0} does not have a template tag named {1}."
                                                            card-id
                                                            (pr-str parameter-name))
                                                       {:type               qp.error-type/invalid-parameter
                                                        :invalid-parameter  request-parameter
                                                        :allowed-parameters (keys template-tags)
                                                        :response/keys      #{:invalid-parameter :allowed-parameters}})))]
          ;; now make sure the type agrees as well
          (check-allowed-parameter-value-type parameter-name matching-widget-type (:type request-parameter)))))))

(mu/defn process-query-for-card-default-qp :- :some
  "Default value of the `:qp` option for [[process-query-for-card]]."
  [query :- ::qp.schema/any-query
   rff   :- [:maybe ::qp.schema/rff]]
  (qp/process-query (qp/userland-query query) rff))

(defn process-query-for-card-default-run-fn
  "Create the default `:make-run` function for [[process-query-for-card]]."
  [qp export-format]
  (mu/fn [query :- :map
          info :- [:maybe ::lib.schema.info/info]]
    (qp.streaming/streaming-response [rff export-format (qp.streaming/safe-filename-prefix (:card-name info))]
      (qp (update query :info merge info) rff))))

(mu/defn combined-parameters-and-template-tags :- [:maybe ::parameters.schema/parameters]
  "Enrich `card.parameters` to include parameters from template-tags.

  On native queries parameters exists in 2 forms:
  - parameters
  - dataset_query.native.template-tags

  In most cases, these 2 are sync, meaning, if you have a template-tag, there will be a parameter.
  However, since card.parameters is a recently added feature, there may be instances where a template-tag
  is not present in the parameters.
  This function ensures that all template-tags are converted to parameters and added to card.parameters."
  [{:keys [parameters] :as card} :- ::queries.schema/card]
  (let [tag-parameters              (template-tag-parameters card)
        id->template-tags-parameter (m/index-by :id tag-parameters)
        parameter-ids               (into #{} (map :id) parameters)
        ;; Preserve the order of card.parameters, merging in template-tag info
        merged-parameters           (mapv (fn [param]
                                            (if-let [tt-param (get id->template-tags-parameter (:id param))]
                                              ;; order importance: we want the info from `template-tag` to be merged last
                                              (merge param tt-param)
                                              param))
                                          parameters)]
    ;; Append any template-tag parameters not already present in card.parameters
    (into merged-parameters
          (remove #(contains? parameter-ids (:id %)))
          tag-parameters)))

(mu/defn- enrich-parameters-from-card :- ::parameters.schema/parameters
  "Allow the FE to omit type and target for parameters by adding them from the card."
  [parameters      :- [:maybe ::parameters.schema/parameters-with-optional-types]
   card-parameters :- [:maybe ::parameters.schema/parameters]]
  (let [id->card-param (->> card-parameters
                            (map #(select-keys % [:id :type :target]))
                            (m/index-by :id))]
    (into []
          (keep (fn [parameter]
                  (let [card-param (get id->card-param (:id parameter))
                        enriched   (merge card-param parameter)
                        target     (:target card-param)]
                    (if *allow-arbitrary-mbql-parameters*
                      enriched
                      (when (or target (not (:target parameter)))
                        (-> enriched
                            (dissoc :target)
                            (m/assoc-some :target target)))))))
          parameters)))

(defn- card-read-context
  "The context to use for tracking the view. Return nil if the view should not be tracked"
  [{:keys [context]}]
  (case context
    :public-dashboard       :dashboard
    :public-question        :question
    :embedded-dashboard     :dashboard
    :embedded-question      :question
    :csv-download           nil
    :public-csv-download    nil
    :embedded-csv-download  nil
    :json-download          nil
    :public-json-download   nil
    :embedded-json-download nil
    :xlsx-download          nil
    :public-xlsx-download   nil
    :embedded-xlsx-download nil
    :dashboard-subscription nil
    ;; Metabot reading a card for the user is not the user viewing it
    :metabot                nil
    :pulse                  nil
    :map-tiles              nil
    context))

(defn- dashcard-viz-settings-overrides
  "The `visualization_settings` of a dashcard as overrides of those of its card: a nil `:column_settings` or
  `:series_settings`, or a nil entry in them, overrides nothing."
  [dash-viz]
  ;; the frontend's `mergeSettings` merges these the same way, so downloads match what the dashboard shows
  (reduce (fn [viz k]
            (let [nested (get viz k)]
              (cond
                (map? nested) (assoc viz k (m/remove-vals nil? nested))
                (nil? nested) (dissoc viz k)
                :else         viz)))
          dash-viz
          [:column_settings :series_settings]))

(mu/defn process-query-for-card
  "Run the query for Card with `parameters` and `constraints`. By default, returns results in a
  `metabase.server.streaming_response.StreamingResponse` (see [[metabase.server.streaming-response]]) that should be
  returned as the result of an API endpoint fn, but you can return something different by passing a different `:make-run`
  option. `:make-run` has a signature.

    (make-run qp export-format) => (fn run [query info])

  The produced `run` fn has a signature, it should use the qp in to produce the results.

    (run query info) => results

  Will throw an Exception if preconditions (such as read perms) are not met *before* returning the
  `StreamingResponse`.

  `context` is a keyword describing the situation in which this query is being ran, e.g. `:question` (from a Saved
  Question) or `:dashboard` (from a Saved Question in a Dashboard). See [[metabase.legacy-mbql.schema/Context]] for
  all valid options.

  `card-transform` is applied after the Card read check and must preserve the Card's identity. Result metadata from a
  transformed query is returned but not persisted to the Card."
  [card :- ::queries.schema/card
   export-format :- ::qp.schema/export-format
   & {:keys [parameters constraints context dashboard-id dashcard middleware qp make-run ignore-cache card-transform executed-by]
      :or   {constraints (qp.constraints/default-query-constraints)
             context     :question
             ;; param `make-run` can be used to control how the query is ran, e.g. if you need to customize the `context`
             ;; passed to the QP
             make-run    process-query-for-card-default-run-fn}}
   :- [:maybe [:map {:closed true}
               [:parameters     {:optional true} [:maybe ::parameters.schema/parameters-with-optional-types]]
               [:constraints    {:optional true} [:maybe ::lib.schema.constraints/constraints]]
               [:context        {:optional true} [:maybe ::lib.schema.info/context]]
               [:dashboard-id   {:optional true} [:maybe ::lib.schema.id/dashboard]]
               [:dashcard       {:optional true} [:maybe [:ref :metabase.dashboards.schema/dashboard-card]]]
               [:middleware     {:optional true} [:maybe ::lib.schema.middleware-options/middleware-options]]
               [:qp             {:optional true} [:maybe ifn?]]
               [:make-run       {:optional true} [:maybe ifn?]]
               [:ignore-cache   {:optional true} [:maybe :boolean]]
               [:executed-by    {:optional true} [:maybe ::lib.schema.id/user]]
               [:card-transform {:optional true} [:maybe ifn?]]]]]
  {:pre [(map? card) (pos-int? (:id card)) (u/maybe? sequential? parameters)]}
  (let [card        (api/read-check card)
        stored-query (:dataset_query card)
        card        ((or card-transform identity) card)
        middleware  (cond-> middleware
                      (not= stored-query (:dataset_query card))
                      (assoc :skip-result-metadata-persistence? true))
        card-id     (:id card)
        dashcard-id (:id dashcard)
        parameters  (some->> parameters (lib/normalize ::parameters.schema/parameters-with-optional-types))
        parameters  (enrich-parameters-from-card parameters (combined-parameters-and-template-tags card))
        dash-viz    (when (and (not= context :question) dashcard)
                      (:visualization_settings dashcard))
        card-viz    (:visualization_settings card)
        merged-viz  (m/deep-merge card-viz (dashcard-viz-settings-overrides dash-viz))
        ;; We need to check this here because dashcards don't get selected until this point
        qp          (if (= :pivot (:display card))
                      qp.pivot/run-pivot-query
                      (or qp process-query-for-card-default-qp))
        runner      (make-run qp export-format)
        query       (-> (query-for-card card parameters constraints middleware {:dashboard-id dashboard-id})
                        (assoc :viz-settings merged-viz)
                        (update :middleware (fn [middleware]
                                              (merge
                                               {:js-int-to-string?      true
                                                :ignore-cached-results? ignore-cache
                                                ;; a visualizer dashcard renders as its own display, not the card's
                                                :display                (or (some-> dash-viz :visualization :display keyword)
                                                                            (:display card))}
                                               middleware))))
        info        (cond-> {:executed-by            (or executed-by api/*current-user-id*)
                             :context                context
                             :card-id                card-id
                             :card-name              (:name card)
                             :dashboard-id           dashboard-id
                             :visualization-settings merged-viz}
                      (and (= (:type card) :model) (seq (:result_metadata card)))
                      (assoc :metadata/model-metadata (:result_metadata card)
                             :metadata/own-model-query? true))]
    (when (seq parameters)
      (validate-card-parameters card-id (:dataset_query card) (lib/normalize ::lib.schema.parameter/parameters parameters)))
    (log/tracef "Running query for Card %d (dashcard %s)" card-id dashcard-id)
    (binding [qp.perms/*card-id* card-id]
      (when-let [context (card-read-context info)]
        (events/publish-event! :event/card-read {:object-id card-id
                                                 :user-id   api/*current-user-id*
                                                 :context   context}))
      (qp.store/with-metadata-provider (:database_id card)
        (qp.results-metadata/store-previous-result-metadata! card)
        (runner query info)))))

(ns metabase.embedding-rest.api.common
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [medley.core :as m]
   [metabase.api.common :as api]
   [metabase.dashboards.schema :as dashboards.schema]
   [metabase.dynamic-goals.core :as dynamic-goals]
   [metabase.eid-translation.core :as eid-translation]
   [metabase.embedding-rest.db :as embedding-rest.db]
   [metabase.embedding.jwt :as embed]
   [metabase.embedding.util :as embedding.util]
   [metabase.embedding.validation :as embedding.validation]
   [metabase.lib.schema.constraints :as lib.schema.constraints]
   [metabase.lib.schema.middleware-options :as lib.schema.middleware-options]
   [metabase.lib.schema.parameter :as lib.schema.parameter]
   [metabase.models.resolution :as models.resolution]
   [metabase.notification.payload.core :as notification.payload]
   [metabase.parameters.dashboard :as parameters.dashboard]
   [metabase.parameters.params :as params]
   [metabase.parameters.schema :as parameters.schema]
   [metabase.public-sharing-rest.api :as api.public]
   [metabase.queries.core :as queries]
   [metabase.queries.schema :as queries.schema]
   [metabase.query-processor.card :as qp.card]
   [metabase.query-processor.dashboard :as qp.dashboard]
   [metabase.query-processor.middleware.constraints :as qp.constraints]
   [metabase.query-processor.middleware.parameters.must-apply :as must-apply]
   [metabase.query-processor.parameters.operators :as params.ops]
   [metabase.request.core :as request]
   [metabase.tiles.api :as api.tiles]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(set! *warn-on-reflection* true)

(def EncodedToken
  "Malli schema for a JWT token"
  [:string {:api/regex #"[A-Za-z0-9-_=]+\.[A-Za-z0-9-_=]+\.?[A-Za-z0-9-_.+=]*"}])

(def SearchParams
  "Malli schema for route params of search paths"
  [:map {:closed true}
   [:token EncodedToken]
   [:param-key ms/NonBlankString]
   [:prefix ms/NonBlankString]])

(def QueryParams
  "Malli schema for the raw query-string parameter map of the embed query and param-values endpoints: dashboard/card
  parameter slugs (or parameter IDs, for the param-values endpoints) mapped to values exactly as they come off the
  query string, plus the optional `parameters` JSON blob (see [[parse-query-params]]). String-keyed: slugs are not
  ours to name, and some (e.g. ones starting with a digit) never read cleanly as keywords anyway (see
  [[normalize-query-params]])."
  (ms/string-keyed-map [:maybe [:or :string [:sequential :string]]]))

(def ParsedQueryParams
  "Schema for [[QueryParams]] after the `:parameters` JSON blob has been decoded into real JSON scalars."
  [:map-of :string [:maybe [:ref ::lib.schema.parameter/parameter.value]]])

(def ParamValue
  "A single dashboard/card parameter value, or a sequence of them."
  [:maybe [:ref ::lib.schema.parameter/parameter.value]])

(def SlugValueMap
  "A map of dashboard/card parameter slug to its value, slugs normalized to strings whether they came off a
  decoded JWT or the query string."
  [:map-of :string ParamValue])

(def ^:private ResourceId
  [:or ms/PositiveInt ms/NanoIdString])

(def UnsignedToken
  "The decoded, but not necessarily resource-id-translated, payload of an embedding JWT, whose other claims (`exp`, `iat`, ...) belong to the embedding application."
  [:map {:closed false, :description "embedding JWT claims"}
   [:resource          {:optional true} [:map {:closed true}
                                         [:question  {:optional true} ResourceId]
                                         [:dashboard {:optional true} ResourceId]]]
   [:params            {:optional true} SlugValueMap]
   [:_embedding_params {:optional true} SlugValueMap]])

(comment
  ;; load dynamic model resolution code... should already be loaded by [[metabase.core.init]] so this is mostly here for
  ;; the benefit of tests
  models.resolution/keep-me)

(defn- valid-param-value?
  "Is V a valid param value? (If it is a String, is it non-blank?)"
  [v]
  (or (not (string? v))
      (not (str/blank? v))))

(defn- check-locked-value!
  "Throw a 400 unless `value`, from the JWT, is a single value or a list of single values (`[]` turns the filter off).
  The list may also hold nils, as long as it holds a value too. The query processor reads a list of only nils, like
  `[nil]`, as no value at all, which would drop the locked filter."
  [param value]
  (when-not (or (must-apply/single-value? value)
                (and (sequential? value)
                     (every? #(or (nil? %) (must-apply/single-value? %)) value)
                     (or (empty? value)
                         (some must-apply/single-value? value))))
    (throw (ex-info (tru "Invalid value for locked parameter {0}." (name param))
                    {:status-code 400}))))

(defn- check-locked-param!
  "Throw a 400 unless the JWT `token-values` (keyed by slug string) has a valid value for locked parameter `param`."
  [token-values param]
  (let [value (get token-values (name param))]
    (api/check (some? value)
               [400 (tru "You must specify a value for {0} in the JWT." (keyword param))])
    (check-locked-value! param value)))

(defn- check-params-are-allowed
  "Check that the conditions specified by `object-embedding-params` are satisfied."
  [object-embedding-params token-params user-params]
  (let [param-names       (fn [params] (into #{} (map name) (keys params)))
        token-values      (update-keys token-params name)
        all-params        (param-names (merge token-params user-params))
        token-param-names (param-names token-params)
        user-param-names  (param-names user-params)
        duplicated-params (set/intersection token-param-names user-param-names)]
    (doseq [[param status] object-embedding-params]
      (case status
        ;; disabled means a param is not allowed to be specified by either token or user
        "disabled" (api/check (not (contains? all-params param))
                              [400 (tru "You''re not allowed to specify a value for {0}." param)])
        ;; enabled means either JWT *or* user can specify the param, but not both. Param is *not* required
        "enabled"  (api/check (not (contains? duplicated-params param))
                              [400 (tru "You can''t specify a value for {0} if it''s already set in the JWT." param)])
        ;; locked means JWT must specify param
        "locked"   (do
                     (check-locked-param! token-values param)
                     (api/check (not (contains? user-param-names param))
                                [400 (tru "You can only specify a value for {0} in the JWT." param)]))))))

(defn- check-params-exist
  "Make sure all the params specified are specified in `object-embedding-params`."
  [object-embedding-params all-params]
  (let [embedding-params (set (keys object-embedding-params))]
    (doseq [[k _] all-params]
      (api/check (contains? embedding-params (name k))
                 [400 (format "Unknown parameter %s." k)]))))

(defn- check-param-sets
  "Validate that sets of params passed as part of the JWT token and by the user (as query params, i.e. as part of the
  URL) are valid for the `object-embedding-params`. `token-params` and `user-params` should be sets of all valid param
  keys specified in the JWT or by the user, respectively."
  [object-embedding-params token-params user-params]
  (log/debug "Validating params for embedded object:\n"
             "object embedding params:" object-embedding-params
             "token params:"            token-params
             "user params:"             user-params)
  (check-params-are-allowed object-embedding-params token-params user-params)
  (check-params-exist object-embedding-params (merge token-params user-params)))

(defn check-embedding-enabled-for-object
  "Check that embedding is enabled, that the pre-loaded `object` exists, and embedding for `object` is enabled. Callers
  are responsible for selecting `object` (with at least `:enable_embedding` and `:archived`) exactly once per request
  and threading it here."
  [object]
  (embedding.validation/check-embedding-enabled)
  (api/check-404 object)
  (api/check-not-archived object)
  (api/check (:enable_embedding object)
             [400 (tru "Embedding is not enabled for this object.")]))

(def ^{:arglists '([card])} check-embedding-enabled-for-card
  "Runs check-embedding-enabled-for-object for a pre-loaded Card entity."
  check-embedding-enabled-for-object)

(def ^{:arglists '([dashboard])} check-embedding-enabled-for-dashboard
  "Runs check-embedding-enabled-for-object for a pre-loaded Dashboard entity."
  check-embedding-enabled-for-object)

(defn- locked-slugs
  "The slugs, as strings, of the parameters `embedding-params` marks \"locked\"."
  [embedding-params]
  (into #{}
        (keep (fn [[slug status]]
                (when (= status "locked")
                  (name slug))))
        embedding-params))

(defn- mark-must-apply
  "Mark `param` as must-apply if it is locked and has a value, so the query processor throws rather than skip it. A
  locked value of `[]` has become nil by now: it turns the filter off on purpose."
  [param locked slug value]
  (cond-> param
    (and (contains? locked slug) (some? value)) (assoc :lib/must-apply? true)))

(defn- resolve-card-parameters
  "Returns the combined `:parameters` (including template-tag parameters) for a pre-loaded `card` entity."
  [card]
  (-> card
      api.public/combine-parameters-and-template-tags
      :parameters))

(mu/defn- resolve-dashboard-parameters :- [:sequential [:map
                                                        [:id ms/NonBlankString]]]
  "Given a pre-loaded `dashboard` entity and parameters map in the format `slug->value`, return a sequence of
  parameters with `:id`s that can be passed to various functions in the [[metabase.dashboards-rest.api]] namespace such
  as [[metabase.dashboards-rest.api/process-query-for-dashcard]]."
  [dashboard        :- ::dashboards.schema/dashboard
   embedding-params :- [:maybe ms/EmbeddingParams]
   slug->value      :- SlugValueMap]
  (let [locked     (locked-slugs embedding-params)
        parameters (:parameters dashboard)
        slug->id (into {} (map (juxt :slug :id)) parameters)
        slug->type (into {} (map (juxt :slug :type)) parameters)]
    (vec (for [[slug value] slug->value
               :let [slug (u/qualified-name slug)
                     param-type (get slug->type slug)
                     default-options (params/param-type->default-options param-type)]]
           (-> {:slug  slug
                :id    (or (get slug->id slug)
                           (throw (ex-info (tru "No matching parameter with slug {0}. Found: {1}" (pr-str slug) (pr-str (keys slug->id)))
                                           {:status-code          400
                                            :slug                 slug
                                            :dashboard-parameters parameters})))
                :value value}
               (cond-> default-options (assoc :options default-options))
               (mark-must-apply locked slug value))))))

(mu/defn parse-query-params :- :map
  "Parses parameter values from the query string in a backward compatible way.

  Before (v50 and below) we passed parameter values as separate query string parameters \"?param1=A&param2=B\". The
  problem with this approach is that we cannot reliably distinguish between numbers and numeric strings, as well as
  booleans and boolean strings. To fix this issue we introduced another query string parameter `:parameters` which
  contains serialized JSON with parameter values. If this object cannot be found or parsed, we fallback to plain query
  string parameters."
  [query-params :- QueryParams]
  (let [parsed (when-let [parameters (some query-params [:parameters "parameters"])]
                 (try
                   (json/decode parameters)
                   (catch Throwable _
                     nil)))]
    (when (and (some? parsed)
               (not (mr/validate ParsedQueryParams parsed)))
      (throw (ex-info (tru "Invalid parameter values") {:status-code 400})))
    (or parsed query-params {})))

(mu/defn normalize-query-params :- [:map-of :string :any]
  "Take a map of `query-params` and make sure they're in the right format for the rest of our code. Our
  `wrap-keyword-params` middleware normally converts all query params keys to keywords, but only if they seem like
  ones that make sense as keywords. Some params, such as ones that start with a number, do not pass this test, and are
  not automatically converted. Thus we must do it ourselves here to make sure things are done as we'd expect.
  Also, any param values that are blank strings should be parsed as nil, representing the absence of a value."
  [query-params :- [:or QueryParams ParsedQueryParams]]
  (-> query-params
      (update-keys name)
      (update-vals (fn [v] (if (= v "") nil v)))))

(mu/defn validate-and-merge-params :- [:map-of :string :any]
  "Validate that the `token-params` passed in the JWT and the `user-params` (passed as part of the URL) are allowed, and
  that ones that are required are specified by checking them against a Card or Dashboard's `object-embedding-params`
  (the object's value of `:embedding_params`). Throws a 400 if any of the checks fail. If all checks are successful,
  returns a *merged* parameters map."
  [object-embedding-params :- ms/EmbeddingParams
   token-params            :- SlugValueMap
   user-params             :- SlugValueMap]
  (check-param-sets object-embedding-params
                    (m/filter-vals valid-param-value? token-params)
                    (m/filter-vals valid-param-value? user-params))
  ;; ok, everything checks out, now return the merged params map,
  ;; but first turn empty lists into nil
  (-> (merge user-params token-params)
      (update-vals (fn [v]
                     (if (and (not (string? v)) (seqable? v))
                       (not-empty v)
                       v)))))

(mu/defn- param-values-merged-params :- [:map-of ms/NonBlankString :any]
  [id->slug         :- [:map-of ms/NonBlankString ms/NonBlankString]
   slug->id         :- [:map-of ms/NonBlankString ms/NonBlankString]
   embedding-params :- ms/EmbeddingParams
   token-params     :- SlugValueMap
   id-query-params  :- [:or QueryParams ParsedQueryParams]]
  (let [slug-query-params  (into {}
                                 (for [[id v] id-query-params]
                                   [(or (get id->slug (name id))
                                        (throw (ex-info (tru "Invalid query params: could not determine slug for parameter with ID {0}"
                                                             (pr-str id))
                                                        {:id              (name id)
                                                         :id->slug        id->slug
                                                         :id-query-params id-query-params})))
                                    v]))
        slug-query-params  (normalize-query-params slug-query-params)
        merged-slug->value (validate-and-merge-params embedding-params token-params slug-query-params)]
    (into {} (for [[slug value] merged-slug->value
                   :when        value]
               [(or (get slug->id (name slug))
                    (throw (ex-info (tru "The parameter {0} does not exist on this dashboard." (name slug))
                                    {:status-code 400})))
                value]))))

;;; ---------------------------------------------- Other Param Util Fns ----------------------------------------------

(defn- param-id->slug
  "Build an id->slug lookup from `parameters`, skipping any without a `:slug` — such a parameter can never be
  looked up by slug, and a nil slug would wreck `set/map-invert`."
  [parameters]
  (into {} (comp (filter :slug) (map (juxt :id :slug))) parameters))

(defn- locked-slug->value
  "The `\"locked\"` parameter values carried by the signed JWT. These are supplied by the embedding server rather
  than the client, and are passed to the parameter value lookups as constraints so the values offered for the
  enabled parameters match the rows the locked values select."
  [embedding-params token-params]
  ;; these lookups skip [[check-params-are-allowed]], so check the locked values here: a missing or malformed one
  ;; would otherwise just leave its constraint out
  (let [token-values (update-keys token-params name)]
    (doseq [[param status] embedding-params
            :when (= status "locked")]
      (check-locked-param! token-values param)))
  (into {}
        (comp (filter (fn [[slug _value]] (= (get embedding-params (name slug)) "locked")))
              (map (fn [[slug value]] [(name slug) value])))
        token-params))

(defn- remove-token-parameters
  "Removes any parameters with slugs matching keys provided in `token-params`, as these should not be exposed to the
  user."
  [dashboard-or-card token-params]
  (let [token-slugs (set (keys token-params))]
    (update dashboard-or-card :parameters (partial remove #(contains? token-slugs (:slug %))))))

(defn- substitute-token-parameters-in-text
  "For any dashboard parameters with slugs matching keys provided in `token-params`, substitute their values from the
  token into any Markdown dashboard cards with linked variables. This needs to be done on the backend because we don't
  make these parameters visible at all to the frontend."
  [dashboard token-params]
  (let [params             (:parameters dashboard)
        dashcards          (:dashcards dashboard)
        params-with-values (reduce
                            (fn [acc param]
                              (if-let [value (get token-params (:slug param))]
                                (conj acc (assoc param :value value))
                                acc))
                            []
                            params)]
    (assoc dashboard
           :dashcards
           (map
            (fn [card]
              (if (-> card :visualization_settings :virtual_card)
                (notification.payload/process-virtual-dashcard card params-with-values)
                card))
            dashcards))))

(mu/defn- apply-slug->value :- [:maybe [:sequential
                                        [:map
                                         [:slug ms/NonBlankString]
                                         [:type :keyword]
                                         [:target :any]
                                         [:value :any]]]]
  "Adds `value` to parameters with `slug` matching a key in `merged-slug->value` and removes parameters without a
   `value`."
  [parameters       :- [:sequential ::parameters.schema/parameter]
   embedding-params :- [:maybe ms/EmbeddingParams]
   slug->value      :- SlugValueMap]
  (when (seq parameters)
    (let [locked (locked-slugs embedding-params)]
      (for [param parameters
            :let  [slug  (:slug param)
                   value (get slug->value slug)
                   ;; operator parameters expect a sequence of values so if we get a lone value (e.g. from a single URL
                   ;; query parameter) wrap it in a sequence
                   value (if (and (some? value)
                                  (params.ops/operator? (:type param)))
                           (u/one-or-many value)
                           value)]
            :when (contains? slug->value slug)]
        (-> (select-keys param [:type :target :slug :id])
            (assoc :value value)
            (mark-must-apply locked slug value))))))

;;; ---------------------------- Card Fns used by both /api/embed and /api/preview_embed -----------------------------

(defn unsigned-token->card-id
  "Get the Card ID from an unsigned token, translating an `entity_id` to a numeric id if necessary."
  [unsigned-token]
  (->> (embed/get-in-unsigned-token-or-throw unsigned-token [:resource :question])
       (eid-translation/->id :model/Card)))

(defn card-for-unsigned-token
  "Return the info needed for embedding about Card specified in `token`."
  [unsigned-token & {:keys [embedding-params enable-embedding?]}]
  (let [card-id      (unsigned-token->card-id unsigned-token)
        token-params (embed/get-in-unsigned-token-or-throw unsigned-token [:params])
        resolved-embedding-params (or embedding-params
                                      (embedding-rest.db/card-embedding-params card-id))]
    (-> (api.public/public-card card-id :enable-embedding? enable-embedding?)
        api.public/combine-parameters-and-template-tags
        (remove-token-parameters token-params)
        (update :parameters embedding.util/enabled-params resolved-embedding-params)
        api.public/keep-param-fields-for-parameters
        (assoc :embedding_params resolved-embedding-params))))

(defn- get-embed-card-context
  "If a certain export-format is given, return the correct embedded card context."
  [export-format]
  (case (keyword export-format)
    :csv  :embedded-csv-download
    :xlsx :embedded-xlsx-download
    :json :embedded-json-download
    :embedded-question))

(defn- sets-a-value?
  "Whether parameter value `v` sets anything. An empty value doesn't: `[]` turns a locked filter off."
  [v]
  (cond
    (nil? v)     false
    (string? v)  (valid-param-value? v)
    (seqable? v) (boolean (seq v))
    :else        true))

(defn- signed-parameter-ids
  "The ids of the `parameters` that `token-params` sign a value for."
  [parameters token-params]
  (let [signed-slugs (into #{} (keep (fn [[slug v]] (when (sets-a-value? v) (name slug)))) token-params)]
    (into #{} (keep (fn [{:keys [slug id]}] (when (signed-slugs slug) id))) parameters)))

;;; ------------------------------------------- Shared chart context resolvers -------------------------------------------
;;;
;;; A chart route and its `/goal-values` route resolve their context through the same family resolver (in `embed` and
;;; `preview-embed`), which ends in [[card-context]] or [[dashcard-context]]. A goal request carries no user params, so
;;; it passes `{}`; the token is validated against `embedding-params` exactly as for the chart.

(mr/def ::card-context
  [:map {:closed true}
   [:card                 ::queries.schema/card]
   [:parameters           [:maybe ::parameters.schema/parameter-values]]
   [:signed-parameter-ids [:set :string]]])

(mr/def ::dashcard-context
  [:map {:closed true}
   [:dashboard            ::dashboards.schema/dashboard]
   [:dashcard             ::dashboards.schema/dashboard-card]
   [:card                 ::queries.schema/card]
   [:parameters           ::parameters.schema/parameter-values]
   [:signed-parameter-ids [:set :string]]])

(mu/defn card-context :- ::card-context
  "Validate `token-params` and raw `query-params` against `embedding-params` for pre-loaded `card`. Throws a 400 on bad
  params. Returns the card, its query parameters, and the ids of the parameters the token signs a value for."
  [card             :- ::queries.schema/card
   embedding-params :- [:maybe ms/EmbeddingParams]
   token-params     :- SlugValueMap
   query-params     :- [:or QueryParams ParsedQueryParams]]
  (let [merged-slug->value (validate-and-merge-params embedding-params token-params (normalize-query-params query-params))
        card-parameters    (resolve-card-parameters card)]
    {:card                 card
     :parameters           (apply-slug->value card-parameters embedding-params merged-slug->value)
     :signed-parameter-ids (signed-parameter-ids card-parameters token-params)}))

(mu/defn dashcard-context :- ::dashcard-context
  "Validate `token-params` and raw `query-params` against `embedding-params` for pre-loaded `dashboard`, then check that
  `card` is on `dashcard` on `dashboard`. Throws a 400 on bad params, a 404 on a membership mismatch."
  [dashboard        :- ::dashboards.schema/dashboard
   dashcard         :- ::dashboards.schema/dashboard-card
   card             :- ::queries.schema/card
   embedding-params :- [:maybe ms/EmbeddingParams]
   token-params     :- SlugValueMap
   query-params     :- [:or QueryParams ParsedQueryParams]]
  (let [slug->value (validate-and-merge-params embedding-params token-params (normalize-query-params query-params))
        parameters  (resolve-dashboard-parameters dashboard embedding-params slug->value)]
    (qp.dashboard/check-card-and-dashcard-are-in-dashboard (:id dashboard) (:id card) dashcard)
    {:dashboard            dashboard
     :dashcard             dashcard
     :card                 card
     :parameters           parameters
     :signed-parameter-ids (signed-parameter-ids (:parameters dashboard) token-params)}))

(mr/def ::query-options
  "Extra options the embed card routes pass through to the card query."
  [:map {:closed true}
   [:qp          {:optional true} [:maybe ifn?]]
   [:constraints {:optional true} [:maybe ::lib.schema.constraints/constraints]]
   [:middleware  {:optional true} [:maybe ::lib.schema.middleware-options/middleware-options]]])

(mr/def ::card-context-options
  [:map {:closed true}
   [:export-format {:optional true} [:maybe :keyword]]
   [:qp            {:optional true} [:maybe ifn?]]
   [:constraints   {:optional true} [:maybe ::lib.schema.constraints/constraints]]
   [:options       {:optional true} [:maybe ::query-options]]])

(mu/defn process-query-for-card-context
  "Run the query of a [[card-context]] with additional query `options`. Returns a `StreamingResponse`."
  [{:keys [card parameters]} :- ::card-context
   & {:keys [export-format qp constraints options]
      :or   {qp qp.card/process-query-for-card-default-qp}} :- [:maybe ::card-context-options]]
  (m/mapply api.public/process-query-for-card-with-id
            card export-format parameters
            :context     (get-embed-card-context export-format)
            :constraints constraints
            :qp          qp
            options))

(mu/defn goal-values-response
  "The goal values of a resolved [[card-context]] or [[dashcard-context]]. Withheld when the token signs a parameter
  value. Returns a `StreamingResponse`."
  [context :- [:or ::card-context ::dashcard-context]]
  ;; goals run without parameter values
  (dynamic-goals/chart-context-goal-values-response (dissoc context :parameters)))

(defn- tile-slug->value
  [object-parameters parameter-values]
  (let [id->slug (param-id->slug object-parameters)]
    (into {}
          (map (fn [{:keys [id value]}]
                 [(or (get id->slug id)
                      (throw (ex-info (tru "Invalid query params: could not determine slug for parameter with ID {0}"
                                           (pr-str id))
                                      {:status-code 400})))
                  value]))
          parameter-values)))

(defn tile-parameters-for-card
  "The parameters an embedded Card's map tile should run with."
  [card token-params parameter-values]
  (let [parameters (resolve-card-parameters card)]
    (apply-slug->value parameters
                       (:embedding_params card)
                       (validate-and-merge-params (:embedding_params card)
                                                  token-params
                                                  (tile-slug->value parameters parameter-values)))))

(defn tile-parameters-for-dashboard
  "The parameters an embedded Dashboard's map tile should run with."
  [dashboard token-params parameter-values]
  (resolve-dashboard-parameters dashboard
                                (:embedding_params dashboard)
                                (validate-and-merge-params (:embedding_params dashboard)
                                                           token-params
                                                           (tile-slug->value (:parameters dashboard) parameter-values))))

(defn process-tiles-query-for-card
  "Runs [[metabase.tiles.api/process-tiles-query-for-card]] for the embed tiles endpoints. Returns a Ring response."
  [card parameters zoom x y lat-field lon-field]
  (api.tiles/process-tiles-query-for-card card parameters zoom x y lat-field lon-field))

;;; -------------------------- Dashboard Fns used by both /api/embed and /api/preview_embed --------------------------

(defn- remove-locked-parameters
  [dashboard embedding-params]
  (let [params                  (:parameters dashboard)
        param-slugs-to-keep    (embedding.util/enabled-param-slugs params embedding-params)
        param-ids-to-keep       (set (keep (fn [{:keys [slug id]}]
                                             (when (contains? param-slugs-to-keep (keyword slug)) id))
                                           params))
        keep-parameter-mappings (fn [dashcard]
                                  (update dashcard :parameter_mappings
                                          (fn [param-mappings]
                                            (filter (fn [{:keys [parameter_id]}]
                                                      (contains? param-ids-to-keep parameter_id)) param-mappings))))
        keep-inline-parameters  (fn [dashcard]
                                  (update dashcard :inline_parameters
                                          (fn [inline-params]
                                            (filter (fn [id] (contains? param-ids-to-keep id)) inline-params))))]
    (-> dashboard
        (update :dashcards #(map keep-parameter-mappings %))
        (update :dashcards #(map keep-inline-parameters %)))))

(defn unsigned-token->token-params
  "Get the signed `:params` map from an unsigned token. Throws a 400 when they are not a map."
  [unsigned-token]
  (let [token-params (embed/get-in-unsigned-token-or-throw unsigned-token [:params])]
    (api/check-400 (map? token-params) (tru "Token params must be a map."))
    token-params))

(defn unsigned-token->dashboard-id
  "Get the Dashboard ID from an unsigned token, translating an `entity_id` to a numeric id if necessary."
  [unsigned-token]
  (->> (embed/get-in-unsigned-token-or-throw unsigned-token [:resource :dashboard])
       (eid-translation/->id :model/Dashboard)))

(mu/defn dashboard-for-unsigned-token :- ::dashboards.schema/dashboard
  "Return the info needed for embedding about Dashboard specified in `token`."
  [unsigned-token :- UnsignedToken
   & {:keys [embedding-params enable-embedding?]} :- [:maybe [:map {:closed true}
                                                              [:embedding-params {:optional true} [:maybe ms/EmbeddingParams]]
                                                              [:enable-embedding? {:optional true} [:maybe :boolean]]]]]
  (let [dashboard-id (unsigned-token->dashboard-id unsigned-token)
        embedding-params (or embedding-params
                             (embedding-rest.db/dashboard-embedding-params dashboard-id))
        token-params (embed/get-in-unsigned-token-or-throw unsigned-token [:params])]
    (-> (api.public/public-dashboard dashboard-id :enable-embedding? enable-embedding?)
        (substitute-token-parameters-in-text token-params)
        (remove-locked-parameters embedding-params)
        (remove-token-parameters token-params)
        (update :parameters embedding.util/enabled-params embedding-params)
        api.public/keep-param-fields-for-parameters)))

(defn- get-embed-dashboard-context
  "If a certain export-format is given, return the correct embedded dashboard context."
  [export-format]
  (case (keyword export-format)
    :csv  :embedded-csv-download
    :xlsx :embedded-xlsx-download
    :json :embedded-json-download
    :embedded-dashboard))

(mr/def ::dashcard-context-options
  [:map {:closed true}
   [:export-format {:optional true} [:maybe :keyword]]
   [:middleware    {:optional true} [:maybe ::lib.schema.middleware-options/middleware-options]]
   [:constraints   {:optional true} [:maybe ::lib.schema.constraints/constraints]]
   [:qp            {:optional true} [:maybe ifn?]]])

(mu/defn process-query-for-dashcard-context
  "Run the query of a [[dashcard-context]]. Returns a `StreamingResponse`."
  [{:keys [dashboard dashcard card parameters]} :- ::dashcard-context
   & {:keys [export-format middleware constraints qp]
      :or   {constraints (qp.constraints/default-query-constraints)
             qp          qp.card/process-query-for-card-default-qp}} :- [:maybe ::dashcard-context-options]]
  (api.public/process-query-for-dashcard
   :dashboard     dashboard
   :card          card
   :dashcard      dashcard
   :export-format export-format
   :parameters    parameters
   :qp            qp
   :context       (get-embed-dashboard-context export-format)
   :constraints   constraints
   :middleware    middleware))

(defn process-tiles-query-for-dashcard
  "Runs [[metabase.public-sharing-rest.api/process-tiles-query-for-dashcard]] for the embed tiles endpoints. Callers
  select each entity exactly once and thread it here. Returns a Ring response."
  [dashboard dashcard card parameters zoom x y lat-field lon-field]
  (api.public/process-tiles-query-for-dashcard dashboard dashcard card
                                               parameters zoom x y lat-field lon-field))

(defn card-param-values
  "Search for card parameter values. Does security checks to ensure the parameter is on the card and then gets param
  values according to [[queries/card-param-values]]."
  [{:keys [unsigned-token card param-key search-prefix]}]
  (let [slug-token-params   (embed/get-in-unsigned-token-or-throw unsigned-token [:params])
        parameters          (or (seq (:parameters card))
                                (queries/card-template-tag-parameters card))
        id->slug            (param-id->slug parameters)
        slug->id            (set/map-invert id->slug)
        searched-param-slug (get id->slug param-key)
        embedding-params    (:embedding_params card)]
    (try
      (when-not (= (get embedding-params searched-param-slug) "enabled")
        (throw (ex-info (tru "Cannot search for values: {0} is not an enabled parameter."
                             (pr-str searched-param-slug))
                        {:status-code 400})))
      (when (get slug-token-params searched-param-slug)
        (throw (ex-info (tru "You can''t specify a value for {0} if it''s already set in the JWT." (pr-str searched-param-slug))
                        {:status-code 400})))
      (try
        (request/as-admin
          (queries/card-param-values card param-key search-prefix
                                     (queries/card-param-constraints
                                      card
                                      (locked-slug->value embedding-params slug-token-params))))
        (catch Throwable e
          (throw (ex-info (.getMessage e)
                          {:card-id       (u/the-id card)
                           :param-key     param-key
                           :search-prefix search-prefix}
                          e))))
      (catch Throwable e
        (let [e (ex-info (.getMessage e)
                         {:card-id (u/the-id card)
                          :card-params (:parameters card)
                          :allowed-param-slugs embedding-params
                          :slug->id            slug->id
                          :id->slug            id->slug
                          :param-id            param-key
                          :param-slug          searched-param-slug
                          :token-params        slug-token-params}
                         e)]
          (log/errorf "embedded card-param-values error for Card %s: %s" (u/the-id card) (ex-message e))
          (throw e))))))

(defn card-param-remapped-value
  "Get the remapped value of card parameter value. Does security checks to ensure the parameter is on the card,
  and then gets the remapped parameter value according to [[queries/card-param-remapped-value]]."
  [{:keys [unsigned-token card param-key value]}]
  (let [slug-token-params   (embed/get-in-unsigned-token-or-throw unsigned-token [:params])
        parameters          (or (seq (:parameters card))
                                (queries/card-template-tag-parameters card))
        id->slug            (param-id->slug parameters)
        slug->id            (set/map-invert id->slug)
        searched-param-slug (get id->slug param-key)
        embedding-params    (:embedding_params card)]
    (try
      (when-not (= (get embedding-params searched-param-slug) "enabled")
        (throw (ex-info (tru "Cannot get remapped value for parameter: {0} is not an enabled parameter."
                             (pr-str searched-param-slug))
                        {:status-code 400})))
      (when (get slug-token-params searched-param-slug)
        (throw (ex-info (tru "You can''t specify a value for {0} if it''s already set in the JWT."
                             (pr-str searched-param-slug))
                        {:status-code 400})))
      (try
        (request/as-admin
          (queries/card-param-remapped-value card param-key value
                                             (queries/card-param-constraints
                                              card
                                              (locked-slug->value embedding-params slug-token-params))))
        (catch Throwable e
          (throw (ex-info (.getMessage e)
                          {:card-id   (u/the-id card)
                           :param-key param-key
                           :value     value}
                          e))))
      (catch Throwable e
        (let [e (ex-info (.getMessage e)
                         {:card-id (u/the-id card)
                          :card-params (:parameters card)
                          :allowed-param-slugs embedding-params
                          :slug->id            slug->id
                          :id->slug            id->slug
                          :param-id            param-key
                          :param-slug          searched-param-slug
                          :token-params        slug-token-params}
                         e)]
          (log/errorf "embedded card-param-values error for Card %s: %s" (u/the-id card) (ex-message e))
          (throw e))))))

(defn dashboard-param-values
  "Common implementation for fetching parameter values for embedding and preview-embedding.
  Optionally pass a map with `:preview` containing `true` (or some non-falsy value) to disable checking
  if the dashboard is 'published'. This is intended to power the `preview_embed` api endpoints.
  The `:preview` key will default to `false`."
  [token searched-param-id prefix id-query-params
   & {:keys [preview] :or {preview false}}]
  (let [unsigned-token                                 (embed/unsign token)
        dashboard-id                                   (unsigned-token->dashboard-id unsigned-token)
        dashboard                                      (embedding-rest.db/dashboard dashboard-id)
        _                                              (when-not preview (check-embedding-enabled-for-dashboard dashboard))
        slug-token-params                              (embed/get-in-unsigned-token-or-throw unsigned-token [:params])
        {parameters                 :parameters
         published-embedding-params :embedding_params} dashboard
        ;; when previewing an embed, embedding-params should come from the token,
        ;; since a user may be changing them prior to publishing the Embed, which is what actually persists
        ;; the settings to the Appdb.
        embedding-params                               (if preview
                                                         (merge
                                                          published-embedding-params
                                                          (update-keys (get unsigned-token :_embedding_params) name))
                                                         published-embedding-params)
        id->slug                                       (param-id->slug parameters)
        slug->id                                       (set/map-invert id->slug)
        searched-param-slug                            (get id->slug searched-param-id)]
    (try
      ;; you can only search for values of a parameter if it is ENABLED and NOT PRESENT in the JWT.
      (when-not (= (get embedding-params searched-param-slug) "enabled")
        (throw (ex-info (tru "Cannot search for values: {0} is not an enabled parameter." (pr-str searched-param-slug))
                        {:status-code 400})))
      (when (get slug-token-params searched-param-slug)
        (throw (ex-info (tru "You can''t specify a value for {0} if it''s already set in the JWT." (pr-str searched-param-slug))
                        {:status-code 400})))
      ;; ok, at this point we can run the query
      (let [merged-id-params (param-values-merged-params id->slug slug->id embedding-params slug-token-params id-query-params)]
        (try
          (request/as-admin
            (parameters.dashboard/param-values dashboard searched-param-id merged-id-params prefix))
          (catch Throwable e
            (throw (ex-info (.getMessage e)
                            {:merged-id-params merged-id-params}
                            e)))))
      (catch Throwable e
        (let [e (ex-info (.getMessage e)
                         {:dashboard-id        dashboard-id
                          :dashboard-params    parameters
                          :allowed-param-slugs embedding-params
                          :slug->id            slug->id
                          :id->slug            id->slug
                          :param-id            searched-param-id
                          :param-slug          searched-param-slug
                          :token-params        slug-token-params}
                         e)]
          (log/errorf "Chain filter error for Dashboard %s: %s" dashboard-id (ex-message e))
          (throw e))))))

(defn dashboard-param-remapped-value
  "Fetch the remapped value for the given `value` of parameter with ID `:param-key` of `dashboard`."
  ([token param-key value]
   (dashboard-param-remapped-value token param-key value nil))
  ([token param-key value {:keys [preview] :or {preview false}}]
   (let [unsigned-token             (embed/unsign token)
         dashboard-id               (unsigned-token->dashboard-id unsigned-token)
         dashboard                  (embedding-rest.db/dashboard dashboard-id)
         _                          (when-not preview (check-embedding-enabled-for-dashboard dashboard))
         slug-token-params          (embed/get-in-unsigned-token-or-throw unsigned-token [:params])
         parameters                 (:parameters dashboard)
         id->slug                   (param-id->slug parameters)
         slug->id                   (set/map-invert id->slug)
         published-embedding-params (:embedding_params dashboard)
         ;; when previewing an embed, embedding-params should come from the token,
         ;; since a user may be changing them prior to publishing the Embed, which is what actually persists
         ;; the settings to the Appdb.
         embedding-params           (if preview
                                      (merge published-embedding-params
                                             (update-keys (get unsigned-token :_embedding_params) name))
                                      published-embedding-params)
         param-slug                 (get id->slug param-key)
         locked-param-ids           (into #{}
                                          (keep (fn [[param param-type]]
                                                  (when (= param-type "locked")
                                                    (-> param name slug->id))))
                                          embedding-params)]
     ;; you can only search for values of a parameter if it is ENABLED and NOT PRESENT in the JWT.
     (when (not= (get embedding-params param-slug) "enabled")
       (throw (ex-info (tru "Cannot get remapped value for parameter: {0} is not an enabled parameter." (pr-str param-slug))
                       {:status-code 400})))
     (when (get slug-token-params param-slug)
       (throw (ex-info (tru "You can''t specify a value for {0} if it''s already set in the JWT." (pr-str param-slug))
                       {:status-code 400})))
     (let [constraints (-> (param-values-merged-params id->slug slug->id embedding-params slug-token-params {})
                           (select-keys locked-param-ids))]
       (request/as-admin
         (parameters.dashboard/dashboard-param-remapped-value dashboard param-key value constraints))))))

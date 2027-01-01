(ns metabase.search.api
  (:require
   [clojure.string :as str]
   [java-time.api :as t]
   [metabase.analytics-interface.core :as analytics]
   [metabase.api-scope.data-app :as api-scope]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.api.open-api :as open-api]
   [metabase.config.core :as config]
   [metabase.permissions.core :as perms]
   [metabase.request.core :as request]
   [metabase.search.config :as search.config]
   [metabase.search.core :as search]
   [metabase.search.db :as search.db]
   [metabase.search.engine :as search.engine]
   [metabase.search.ingestion :as ingestion]
   [metabase.search.schema :as search.schema]
   [metabase.search.settings :as search.settings]
   [metabase.search.spec :as search.spec]
   [metabase.search.task.search-index :as task.search-index]
   [metabase.settings.core :as setting]
   [metabase.task.core :as task]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [ring.util.response :as response]))

(set! *warn-on-reflection* true)

(def ^:private reset-busy-error-code "search-index-busy")

(defn- +re-init-conflict-spec [handler]
  (open-api/handler-with-open-api-spec
   handler
   (fn [prefix]
     (assoc-in (open-api/open-api-spec handler prefix)
               [:paths (str prefix "/re-init") :post :responses "409"]
               {:description (str "A search index rebuild is already running. Retry the reset after it finishes. `engine` "
                                  "names the busy engine. The app-DB index is reset first, so when only the semantic "
                                  "engine is busy, the app-DB index has already been rebuilt.")
                :content     {"application/json"
                              {:schema {:type       :object
                                        :required   ["engine" "error-code" "message"]
                                        :properties {"engine"     {:type :string}
                                                     "error-code" {:type :string, :const reset-busy-error-code}
                                                     "message"    {:type :string}}}}}}))))

;; Renamed from metabase.SEARCH_ENGINE so long-lived cookies written before engine validation existed stay inert.
(def ^:private engine-cookie-name "metabase.SEARCH_ENGINE_OVERRIDE")

(defn- cookie-expiry []
  ;; 20 years should be long enough to trial an experimental search engine
  (t/format :rfc-1123-date-time (t/plus (t/zoned-date-time) (t/years 20))))

(defn- set-engine-cookie! [respond engine]
  (fn [response]
    (respond
     (response/set-cookie response
                          engine-cookie-name
                          engine
                          {:http-only true
                           :path      "/"
                           :expires   (cookie-expiry)}))))

(defn- clear-engine-cookie! [respond]
  (fn [response]
    (respond
     (response/set-cookie response
                          engine-cookie-name
                          ""
                          {:http-only true
                           :path      "/"
                           :max-age   0}))))

(defn- param->engine
  "Parse a search_engine param or cookie value into an engine keyword.
  Returns nil when the value is blank, or names a removed engine, after a warning.
  Malformed non-blank values parse to an unknown engine rather than nil, so explicit requests 400."
  [value]
  (when-not (str/blank? value)
    (let [engine (search.engine/canonical-engine value)]
      (if (search.engine/removed-engine? engine)
        (search.engine/warn-removed-engine-requested! engine)
        engine))))

(defn- check-engine-serves!
  "400 when an explicitly requested engine cannot serve searches, naming the cause."
  [engine]
  (case (search.engine/engine-status engine)
    :unknown
    (throw (ex-info (tru "Unknown search engine: {0}" (name engine)) {:status-code 400}))
    :unsupported
    (throw (ex-info (tru "Search engine {0} is not supported on this instance" (name engine)) {:status-code 400}))
    :inactive
    (throw (ex-info (tru "Search engine {0} is not enabled; add it to additional-search-engines to use it"
                         (name engine))
                    {:status-code 400}))
    :ok nil))

(defn- cookie-engine
  "The engine cookie's engine name when it can still serve, else nil.
  Cookies outlive configuration, so a stale value degrades to the default instead of erroring."
  [request]
  (when-let [engine (param->engine (get-in request [:cookies engine-cookie-name :value]))]
    (when (= :ok (search.engine/engine-status engine))
      (name engine))))

(defn- +engine-cookie [handler]
  (open-api/handler-with-open-api-spec
   (fn [request respond raise]
     ;; Endpoints read :query-params (string keys), so that is where the engine must be injected.
     (let [raw (get-in request [:query-params "search_engine"])]
       (cond
         ;; A repeated query param parses as a vector: pass it through for schema validation to reject.
         (and raw (not (string? raw)))
         (handler request respond raise)

         ;; An explicit blank unpins: delete the engine cookie and resolve the default.
         (and raw (str/blank? raw))
         (handler (assoc-in request [:query-params "search_engine"] nil)
                  (clear-engine-cookie! respond)
                  raise)

         :else
         (if-let [engine (param->engine raw)]
           (try
             (check-engine-serves! engine)
             (handler (assoc-in request [:query-params "search_engine"] (name engine))
                      (set-engine-cookie! respond (name engine))
                      raise)
             (catch Exception e
               (raise e)))
           ;; With no usable engine named, a pinned cookie applies; a removed engine's name is dropped, not forwarded.
           (let [cookie (cookie-engine request)]
             (handler (cond-> request
                        (or cookie raw) (assoc-in [:query-params "search_engine"] cookie))
                      respond
                      raise))))))
   (fn [prefix]
     (open-api/open-api-spec handler prefix))))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :post "/re-init"
  "Rebuild the search indexes. The current app DB index serves searches until its replacement is ready."
  []
  (api/check-superuser)
  (if (search/supports-index?)
    (try
      {:message (search/init-index! {:force-reset? true})}
      (catch clojure.lang.ExceptionInfo e
        (if (= ::search/index-busy (:type (ex-data e)))
          (throw (ex-info (ex-message e)
                          {:engine        (name (:engine (ex-data e)))
                           :error-code    reset-busy-error-code
                           :status-code   409
                           :response/keys #{:engine}}
                          e))
          (throw e))))
    (throw (ex-info "Search index is not supported for this installation." {:status-code 501}))))

(api.macros/defendpoint :post "/force-reindex" :- [:map {:closed true} [:message :string]]
  "This will trigger an immediate reindexing, if we are using search index."
  []
  (api/check-superuser)
  (if (search/supports-index?)
    ;; The job appears to wait on the main thread when run from tests, so, unfortunately, testing this branch is hard.
    (if (and (task/job-exists? task.search-index/reindex-job-key) (or (not ingestion/*force-sync*) config/is-test?))
      (do (task/trigger-now! task.search-index/reindex-job-key) {:message "task triggered"})
      (do (search/reindex!) {:message "reindex triggered"}))
    (throw (ex-info "Search index is not supported for this installation." {:status-code 501}))))

(mu/defn- set-weights!
  [context   :- :keyword
   overrides :- [:map-of ::search.config/scorer-key double?]]
  (api/check-superuser)
  (when (= context :all)
    (throw (ex-info "Cannot set weights for all context"
                    {:status-code 400})))
  (let [rankers         (into #{}
                              (map (fn [k]
                                     (if (namespace k)
                                       (keyword (namespace k))
                                       k)))
                              (keys overrides))
        unknown-rankers (not-empty (remove search.config/known-rankers rankers))]
    (when unknown-rankers
      (throw (ex-info (str "Unknown rankers: " (str/join ", " (map name (sort unknown-rankers))))
                      {:status-code 400})))
    (search.settings/experimental-search-weight-overrides!
     (merge-with merge (search.settings/experimental-search-weight-overrides) {context (update-keys overrides u/qualified-name)}))))

;; TODO (Cam 10/28/25) -- fix this endpoint so it uses kebab-case for query parameters for consistency with the rest
;; of the REST API
;;
;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-query-params-use-kebab-case
                      :metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/weights"
  "Return the current weights being used to rank the search results"
  [_route-params
   {:keys [context]} :- [:map {:closed true} [:context {:default :default} :keyword]]]
  ;; normalize so the reported weights match what search actually applies for this context
  (search.config/weights {:context (search.config/normalized-context context)}))

;; TODO (Cam 10/28/25) -- fix this endpoint so it uses kebab-case for query parameters for consistency with the rest
;; of the REST API
;;
;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-query-params-use-kebab-case
                      :metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :put "/weights"
  "Update the current weights being used to rank the search results"
  [_route-params
   overrides :- ::search.schema/weights.overrides]
  ;; remove cookie
  ;; normalize so overrides are stored under the same key search reads them from
  (let [context   (search.config/normalized-context (:context overrides))
        overrides (-> overrides (dissoc :search_engine :context) (update-vals parse-double))]
    (when (seq overrides)
      (set-weights! context overrides))
    (search.config/weights {:context context})))

;; TODO (Cam 10/28/25) -- fix this endpoint so it uses kebab-case for query parameters for consistency with the rest
;; of the REST API
;;
;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
(def ^:private search-request-schema
  "Query-parameter schema shared by `GET /api/search` and `GET /api/search/debug`."
  [:map {:closed true}
   [:q                                   {:optional true} [:maybe :string]]
   ;; no `:optional true`: default-value-transformer skips defaults for absent optional keys, so it's
   ;; what makes `:default :api` actually apply when the param is omitted
   [:context                             {:default :api} search.config/Context]
   [:archived                            {:default false} [:maybe :boolean]]
   [:collection                          {:optional true} [:maybe ms/PositiveInt]]
   [:table_db_id                         {:optional true} [:maybe ms/PositiveInt]]
   [:models                              {:optional true} [:maybe (ms/QueryVectorOf search/SearchableModel)]]
   [:filter_items_in_personal_collection {:optional true} [:maybe [:enum "all" "only" "only-mine" "exclude" "exclude-others"]]]
   [:created_at                          {:optional true} [:maybe ms/NonBlankString]]
   [:created_by                          {:optional true} [:maybe (ms/QueryVectorOf ms/PositiveInt)]]
   [:last_edited_at                      {:optional true} [:maybe ms/NonBlankString]]
   [:last_edited_by                      {:optional true} [:maybe (ms/QueryVectorOf ms/PositiveInt)]]
   [:search_engine                       {:optional true} [:maybe string?]]
   [:vector_search_strategy              {:optional true, :openapi/hidden true} [:maybe (into [:enum] (map name) search.config/vector-search-strategies)]]
   ;; bounded to pgvector's GUC ranges so out-of-range values get a 400 instead of erroring the
   ;; SET LOCAL mid-transaction (a 500)
   [:vector_search_ef_search             {:optional true, :openapi/hidden true} [:maybe [:int {:min 1 :max 1000}]]]
   [:vector_search_max_scan_tuples       {:optional true, :openapi/hidden true} [:maybe [:int {:min 1 :max 2147483647}]]]
   [:vector_search_explain               {:optional true, :openapi/hidden true} [:maybe :boolean]]
   [:search_native_query                 {:optional true} [:maybe :boolean]]
   [:verified                            {:optional true} [:maybe true?]]
   [:curated                             {:optional true} [:maybe true?]]
   [:calculate_available_models          {:optional true} [:maybe true?]]
   [:include_model_counts                {:optional true} [:maybe true?]]
   [:include_dashboard_questions         {:default false} [:maybe :boolean]]
   [:include_metadata                    {:default false} [:maybe :boolean]]])

(def ^:private search-debug-request-schema
  (conj search-request-schema
        [:expected_result_type                   search/SearchableModel]
        [:expected_result_id                     ms/PositiveInt]
        [:for_user_id          {:optional true} [:maybe ms/PositiveInt]]
        [:vector_selection     {:optional true} [:enum "cutoff" "floor"]]
        [:vector_k             {:optional true} ms/PositiveInt]))

(def ^:private http-only-params
  #{:expected_result_type :expected_result_id :for_user_id})

(def ^:private http-param-exceptions
  {:q                           [:search-string]
   :archived                    [:archived?]
   :collection                  [:filters :collection-id]
   :table_db_id                 [:filters :database-id]
   :created_by                  [:filters :creator-id]
   :last_edited_by              [:filters :last-editor-id]
   :search_native_query         [:search-native-query]
   :calculate_available_models  [:calculate-available-models?]
   :include_model_counts        [:model-counts?]
   :include_dashboard_questions [:include-dashboard-questions?]
   :include_metadata            [:include-metadata?]
   :vector_search_explain       [:vector-search :explain?]})

(defn- http-param->context-path [param]
  (or (http-param-exceptions param)
      (let [k (keyword (str/replace (name param) "_" "-"))]
        (cond
          (str/starts-with? (name k) "vector-search-")
          [:vector-search (keyword (subs (name k) (count "vector-search-")))]
          (contains? search.config/filters k) [:filters k]
          :else [k]))))

(defn- http-param-value [path value]
  (cond
    (= path [:search-string]) (some-> value str/trim not-empty)
    (= path [:models]) (not-empty (set value))
    (= path [:vector-search :strategy]) (some-> value keyword)
    (= path [:vector-selection]) (some-> value keyword)
    (and (= :filters (first path))
         (contains? #{:metabase.search.filter/list :metabase.search.filter/id-list}
                    (get-in search.config/filters [(second path) :type]))) (set value)
    :else value))

(defn- params->search-context
  "Build a search context from decoded search or debug query parameters."
  [{:keys [models], :as params}]
  ;; Model counts ignore the model filter, and diagnostics can probe outside it.
  (let [skip-policy-checks? (and (seq models)
                                 (not (:calculate_available_models params))
                                 (not (:expected_result_type params))
                                 (not-any? #(= :app-user (:visibility (search.spec/search-model-spec %))) models))]
    (search/search-context
     (reduce-kv (fn [options param value]
                  (if (http-only-params param)
                    options
                    (let [path (http-param->context-path param)]
                      (assoc-in options path (http-param-value path value)))))
                {:current-user-id       api/*current-user-id*
                 :is-superuser?         api/*is-superuser?*
                 :is-impersonated-user? (or skip-policy-checks? (perms/impersonated-user?))
                 :is-sandboxed-user?    (or skip-policy-checks? (perms/sandboxed-user?))
                 :is-routed-user?       (or skip-policy-checks? (perms/routed-user?))
                 :limit-int             (request/limit)
                 :offset-int            (request/offset)}
                params))))

(defn- check-removed-parameters! [query-params]
  ;; Endpoint decoding drops undeclared keys. Check the original request to avoid returning unfiltered results.
  (doseq [param ["ids" "display_type"]
          :when (contains? query-params param)]
    (throw (ex-info (tru "The search parameter {0} is no longer supported. Remove it from your request." param)
                    {:status-code 400}))))

#_{:clj-kondo/ignore [:metabase/validate-defendpoint-query-params-use-kebab-case
                      :metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/"
  "Search for items in Metabase.
  For the list of supported models, check [[metabase.search.config/all-models]].

  `context` identifies the surface issuing the search; it selects the ranking weights and filter defaults.
  It defaults to `api`, the value for programmatic callers. The `type-filter` context ignores paging and
  `models` and returns the matching types in `available_models`, with an empty `data` array.
  When `total_capped` is true, the total and any per-type counts are lower bounds.

  Filters:
  - `archived`: set to true to search archived items only, default is false
  - `table_db_id`: search for tables, cards, and models of a certain DB
  - `include_model_counts`: include per-type counts in `model_counts`. A capped search can also return
    `available_models` for types outside the ranked results.
  - `models`: only search for items of specific models. If not provided, search for all models
  - `filter_items_in_personal_collection`: only search for items in personal collections
  - `created_at`: search for items created at a specific timestamp
  - `created_by`: search for items created by a specific user
  - `last_edited_at`: search for items last edited at a specific timestamp
  - `last_edited_by`: search for items last edited by a specific user
  - `search_native_query`: set to true to search the content of native queries
  - `verified`: set to true to search for verified items only (requires the Content verification premium feature).
    Matches no items while Git sync marks synced content as official.
  - `curated`: set to true to search for Library content and the official content in effect. When Git sync marks
    synced content as official, synced collections supply the official content. Otherwise, verified items and
    Official collections do. Published tables qualify only at the `final` data layer.

  Supported item types vary by filter."
  {:paging [:limit :offset]
   :scope api-scope/data-app}
  [_route-params
   query-params :- search-request-schema
   _body-params :- nil
   raw-request]
  (search/with-operation :api
    (fn []
      (check-removed-parameters! (:query-params raw-request))
      (api/check-valid-page-params (request/limit) (request/offset))
      ;; tuning/diagnostic knobs are admin-only: explain re-executes the vector scan and counts the whole index
      ;; table per request, and the scan-budget knobs let a request inflate its own cost
      (when (some #(str/starts-with? (name %) "vector_search_") (keys query-params))
        (api/check-superuser))
      (try
        (let [types? (= :type-filter (:context query-params))
              params (cond-> query-params types? (dissoc :models))
              ctx    (assoc (params->search-context params) :telemetry-caller :api)]
          (u/prog1 (if types? (search/available-models ctx) (search/search ctx))
            (analytics/inc! :metabase-search/response-ok)
            (when-not types?
              (analytics/observe! :metabase-search/response-results (:total <>)))))
        (catch Exception e
          (let [status-code (:status-code (ex-data e))]
            (when (or (not status-code) (= 5 (quot status-code 100)))
              (analytics/inc! :metabase-search/response-error)))
          (throw e))))))

#_{:clj-kondo/ignore [:metabase/validate-defendpoint-query-params-use-kebab-case
                      :metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/debug"
  "Superuser-only. Explain why `expected_result_id` / `expected_result_type` does not appear in the results of
  the given search query. Accepts every `GET /api/search` parameter plus the two expected-result parameters, and
  returns `{:type ..., :details ...}` for the first stage that drops the item: `not-searchable`,
  `missing-from-index`, `not-permitted`, `filtered`, `not-matching`, or the terminal `matched` / `ranked-out`.

  - `vector_selection`: use `floor` to diagnose a semantic search that retains weak hits.
  - `vector_k`: minimum number of vector hits to keep under `floor`, when enough hits are available.
  With `context=metabot`, this endpoint uses Metabot's configured vector settings to diagnose one query and one page.
  On development and test instances with testing routes available, replay a full Metabot search tool call by passing
  its arguments to `POST /api/testing/metabot/retrieve` with `debug` set to `true`.

  - `for_user_id`: diagnose from another user's perspective (defaults to you). Permission and visibility checks run
    as that user, so a `not-permitted` result means *they* can't see the item.

  Not supported for `indexed-entity` (its id is compound)."
  {:paging [:limit :offset]}
  [_route-params
   {expected-result-type :expected_result_type
    expected-result-id   :expected_result_id
    for-user-id          :for_user_id
    vector-selection     :vector_selection
    vector-k             :vector_k
    :as                  query-params} :- search-debug-request-schema
   _body-params :- nil
   raw-request]
  (api/check-superuser)
  (check-removed-parameters! (:query-params raw-request))
  (api/check-valid-page-params (request/limit) (request/offset))
  (when (= "indexed-entity" expected-result-type)
    (throw (ex-info (tru "Search debug is not supported for the indexed-entity model.") {:status-code 400})))
  (letfn [(diagnose []
            (let [metabot? (and (= :metabot (:context query-params))
                                (setting/registered? :metabot-search-vector-selection))
                  rule     (or (keyword vector-selection) (when metabot? (setting/get :metabot-search-vector-selection)))
                  k        (or vector-k (when (and metabot? (= :floor rule)) (setting/get :metabot-search-vector-k)))]
              (search/diagnose (params->search-context (cond-> query-params
                                                         rule (assoc :vector_selection rule)
                                                         k    (assoc :vector_k k)))
                               expected-result-type expected-result-id)))]
    (if (and for-user-id (not= for-user-id api/*current-user-id*))
      ;; Build the context and run every permission/visibility check from the target user's perspective.
      (do (api/check-404 (search.db/user-exists? for-user-id))
          (request/with-current-user for-user-id (diagnose)))
      (diagnose))))

(def ^{:arglists '([request respond raise])} routes
  "`/api/search` routes."
  (+re-init-conflict-spec (api.macros/ns-handler *ns* +engine-cookie)))

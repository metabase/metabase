(ns metabase.actions.schema
  (:require
   [malli.core :as mc]
   [malli.util :as mut]
   [metabase.actions.types :as actions.types]
   [metabase.http-request.schema :as http-request.schema]
   [metabase.lib-be.schema :as lib-be.schema]
   [metabase.lib.schema.actions :as lib.schema.actions]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.parameter :as lib.schema.parameter]
   [metabase.lib.schema.visualization :as lib.schema.visualization]
   [metabase.models.schema :as models.schema]
   [metabase.parameters.schema :as parameters.schema]
   [metabase.users.schema :as users.schema]
   [metabase.util :as u]
   [metabase.util.i18n :refer [deferred-tru]]
   [metabase.util.json :as json]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::id
  "Valid Action ID"
  pos-int?)

(def ^:private prefetch-parameter-values-message
  (deferred-tru "value must be a JSON object mapping parameter ids to scalar values."))

(defn- decode-prefetch-parameter-values
  [x]
  (let [parsed (if (string? x)
                 (try
                   (json/decode x)
                   (catch Throwable _
                     (throw (ex-info (str prefetch-parameter-values-message) {:status-code 400}))))
                 x)]
    (when-not (map? parsed)
      (throw (ex-info (str prefetch-parameter-values-message) {:status-code 400})))
    parsed))

(defn- parameter-values-schema
  [{:keys [decoded-key-schema key-schema value-schema message decode]}]
  (let [strict [:map-of key-schema value-schema]]
    [:schema
     (cond-> {:description message}
       decode (assoc :decode/api decode))
     [:and
      [:map-of decoded-key-schema value-schema]
      [:fn {:error/fn (fn [_ _] message)}
       #(mr/validate strict %)]]]))

(mr/def ::prefetch-parameter-values
  (parameter-values-schema
   {:decoded-key-schema :string
    :key-schema         [:ref ::lib.schema.parameter/id]
    :value-schema       [:ref ::lib.schema.parameter/parameter.value.scalar]
    :message            prefetch-parameter-values-message
    :decode             decode-prefetch-parameter-values}))

(def ^:private execute-parameter-values-message
  (deferred-tru "value must map parameter ids to scalar values."))

(def ^:private execute-parameter-value
  "A parameter value on an execute request. [[::lib.schema.parameter/parameter.value]] would do, but its normalizer
  turns a collection into `nil` while the request is decoded, and the action would then run with the parameter missing
  instead of the request being rejected."
  [:or
   [:ref ::lib.schema.parameter/parameter.value.scalar]
   [:sequential [:ref ::lib.schema.parameter/parameter.value.scalar]]])

(mr/def ::execute-parameter-values
  "Parameter values for executing an action, keyed by the action's parameter names -- string-keyed, like every map whose
  keys are not ours to declare (see [[metabase.util.malli.schema/string-keyed-map]])."
  (parameter-values-schema
   {:decoded-key-schema :string
    :key-schema         :string
    :value-schema       execute-parameter-value
    :message            execute-parameter-values-message
    :decode             (fn [m] (cond-> m (map? m) (update-keys name)))}))

(mr/def ::execute-parameter-values.string-keys
  (parameter-values-schema
   {:decoded-key-schema :string
    :key-schema         [:ref ::lib.schema.parameter/id]
    :value-schema       execute-parameter-value
    :message            execute-parameter-values-message}))

(def http-types
  "The types of HTTP actions: `http_action`, whose request the action defines, and `http_action_provider`, which
  configures a template that Metabase ships."
  #{:http_action :http_action_provider})

(def http-type-names
  "The [[http-types]], as the `type` column of an Action stores them."
  (mapv name http-types))

(mr/def ::type
  [:enum
   {:decode/normalize keyword
    :description      (deferred-tru "Unsupported action type")}
   :implicit
   :query
   :http_action
   :http_action_provider])

(mr/def ::http-action.identifier
  "The name of an HTTP action or of one of its parameters, which the SDK's TypeScript types use as a key."
  ::http-request.schema/name)

(mr/def ::http-action.key
  "A key of a map of an HTTP action that names a parameter or a template's slot, as JSON decodes it."
  [:and
   ::http-request.schema/template-key
   [:fn {:error/message "must start with a letter and hold only letters, digits and underscores"}
    #(boolean (re-matches #"[A-Za-z][A-Za-z0-9_]*" (u/qualified-name %)))]])

(defn- http-action-parameter
  "The schema of a typed parameter of an HTTP action of `type-name`, with the `entries` that type adds."
  [type-name & entries]
  (into [:map {:closed true}
         [:slug        ::http-action.identifier]
         [:type        [:= type-name]]
         [:name        {:optional true} :string]
         [:description {:optional true} [:maybe :string]]
         [:required    {:optional true} :boolean]
         [:hidden      {:optional true} :boolean]]
        entries))

(mr/def ::http-action.parameter
  "A typed parameter of an HTTP action, which the server checks a value against before the call. `hidden` with a
  `default` makes a fixed value the caller can't set."
  [:multi {:dispatch (fn [parameter] (some-> (when (map? parameter) (:type parameter)) u/qualified-name))}
   ["string"   (http-action-parameter "string"
                                      [:default {:optional true} :string]
                                      [:max_length {:optional true} pos-int?])]
   ["integer"  (http-action-parameter "integer"
                                      [:default {:optional true} :int]
                                      [:min {:optional true} :int]
                                      [:max {:optional true} :int])]
   ["number"   (http-action-parameter "number"
                                      [:default {:optional true} number?]
                                      [:min {:optional true} number?]
                                      [:max {:optional true} number?])]
   ["boolean"  (http-action-parameter "boolean"
                                      [:default {:optional true} :boolean])]
   ["date"     (http-action-parameter "date"
                                      [:default {:optional true} :string])]
   ["datetime" (http-action-parameter "datetime"
                                      [:default {:optional true} :string])]
   ["enum"     (http-action-parameter "enum"
                                      [:values [:sequential {:min 1} :string]]
                                      [:default {:optional true} :string])]
   [::mc/default [:map
                  [:type [:enum "string" "integer" "number" "boolean" "date" "datetime" "enum"]]]]])

(mr/def ::http-action
  "The definition of an action of type `http_action`: its typed parameters, the names of the secrets and env values it
  uses, the request it sends and how it reads the response."
  [:map {:closed true}
   [:parameters {:optional true} [:sequential ::http-action.parameter]]
   [:secrets    {:optional true} [:sequential ::http-request.schema/name]]
   [:env        {:optional true} [:sequential ::http-request.schema/name]]
   [:request    ::http-request.schema/request-template]
   [:response   {:optional true} ::http-request.schema/response]])

(mr/def ::http-action-provider.parameter
  "How an action of type `http_action_provider` narrows a parameter of its template."
  [:map {:closed true}
   [:name        {:optional true} :string]
   [:description {:optional true} [:maybe :string]]
   [:required    {:optional true} :boolean]
   [:hidden      {:optional true} :boolean]
   [:default     {:optional true} [:or :string number? :boolean]]
   [:min         {:optional true} number?]
   [:max         {:optional true} number?]
   [:max_length  {:optional true} pos-int?]
   [:values      {:optional true} [:sequential {:min 1} :string]]])

(mr/def ::http-action-provider
  "The definition of an action of type `http_action_provider`: the template it uses, as `provider/template`, the values
  of the template's config, the secret and env value each of the template's slots reads when it isn't the one the slot
  names, how it narrows the template's parameters, and its timeout and identity overrides."
  [:map {:closed true}
   [:template      [:re {:error/message "must be provider/template"} #"^[A-Za-z0-9_-]+/[A-Za-z0-9_-]+(?![\s\S])"]]
   [:config        {:optional true} [:map-of ::http-action.key [:or :string number? :boolean]]]
   [:secrets       {:optional true} [:map-of ::http-action.key ::http-request.schema/name]]
   [:env           {:optional true} [:map-of ::http-action.key ::http-request.schema/name]]
   [:parameters    {:optional true} [:map-of ::http-action.key ::http-action-provider.parameter]]
   [:timeout_ms    {:optional true} [:int {:min 1 :max 30000}]]
   [:sign_identity {:optional true} :boolean]])

(mr/def ::implicit-action.kind
  [:enum
   {:decode/normalize keyword
    :description      (deferred-tru "Unsupported implicit action kind")}
   :row/create
   :row/update
   :row/delete])

(defn- native-query-on-database?
  "Whether `query`, legacy or MBQL 5, is a native query that names its Database."
  [query]
  (and (some? (:database query))
       (if (contains? query :stages)
         (and (= 1 (count (:stages query)))
              (= "mbql.stage/native" (some-> (get-in query [:stages 0 :lib/type]) u/qualified-name)))
         (= "native" (some-> (:type query) name)))))

(mr/def ::query-action.native-dataset-query
  "A native query that names its Database, the `:dataset_query` every write of a QueryAction gives."
  [:and
   ::lib-be.schema/maybe-legacy-query
   [:fn {:error/message "an action's query must be a native query on a database"}
    native-query-on-database?]])

(mr/def ::query-action.dataset-query
  "The `:dataset_query` column of a QueryAction, decoded: an empty query, which stored rows may hold, or a native query
  that names its Database."
  [:multi {:dispatch (fn [query] (boolean (and (map? query) (empty? query))))}
   [true  ::lib-be.schema/empty-query]
   [false ::query-action.native-dataset-query]])

(def ^:private implicit-action-entries
  [[:kind     {:optional true} ::implicit-action.kind]
   [:table_id {:optional true} [:maybe ::lib.schema.id/table]]])

(def ^:private query-action-entries
  [[:database_id   {:optional true} [:maybe ::lib.schema.id/database]]
   [:dataset_query {:optional true} ::query-action.dataset-query]])

(mr/def ::action.parameter
  "One entry of an Action's `:parameters`. An implicit action's are computed from the model's Fields rather than
  authored, and carry annotations `metabase.actions.models/implicit-action-parameters` adds and
  `select-actions-implicit-params` reads when it filters and orders them."
  [:merge
   ::parameters.schema/parameter
   [:map
    [:is-auto-increment                {:optional true} [:maybe :boolean]]
    [:metabase.actions.models/field-id {:optional true} [:maybe ::lib.schema.id/field]]
    [:metabase.actions.models/pk?      {:optional true} [:maybe :boolean]]]])

(mr/def ::action.parameters
  [:sequential [:ref ::action.parameter]])

(def ^:private http-action-entries
  "The definitions of an HTTP action, as JSON objects: the Action write functions check them against [[::http-action]]
  and [[::http-action-provider]], and say where they are wrong."
  [[:http_action          {:optional true} [:maybe ::lib.schema.common/open-json.object]]
   [:http_action_provider {:optional true} [:maybe ::lib.schema.common/open-json.object]]])

(mu/defn- action-columns [schema-type :- [:enum :select :update :insert]
                          request?    :- :boolean]
  ;; `required-for-insert` = you have to specify this when you insert a row
  ;;
  ;; `not-null-in-app-db` = this is `NOT NULL` in the app DB, and will always come back when you `SELECT` something,
  ;; but its value is populated automatically on `INSERT` or `UPDATE`.
  (let [required-for-insert (case schema-type
                              (:select :update) {:optional true}
                              :insert           {})
        common              (into
                             []
                             cat
                             [(case schema-type
                                :select [[:id ::id]
                                         [:creator {:optional true} [:maybe ::users.schema/user]]
                                         [:collection {:optional true} [:maybe :metabase.collections.schema/collection-or-root]]
                                         [:model {:optional true} [:maybe :metabase.queries.schema/card]]
                                         [:can_write {:optional true} :boolean]]
                                :update [[:id {:optional true} ::id]]
                                :insert nil)
                              [[:name                   required-for-insert :string]
                               [:type                   required-for-insert ::type]
                               [:model_id               {:optional true}    [:maybe ::lib.schema.id/card]]
                               [:collection_id          {:optional true}    [:maybe ::lib.schema.id/collection]]
                               [:archived               {:optional true}    :boolean]
                               [:archived_directly      {:optional true}    :boolean]
                               [:description            {:optional true}    [:maybe :string]]
                               [:parameters             {:optional true}    [:maybe [:sequential ::action.parameter]]]
                               [:parameter_mappings     {:optional true}    [:maybe ::parameters.schema/parameter-mappings]]
                               [:visualization_settings {:optional true}    [:maybe ::lib.schema.visualization/visualization-settings]]]
                              ;; a selected row has the definition columns whatever its type
                              (when (= :select schema-type)
                                http-action-entries)
                              (when-not request?
                                [[:database_id        {:optional true} [:maybe ::lib.schema.id/database]]
                                 [:created_at         {:optional true} (ms/InstanceOfClass java.time.temporal.Temporal)]
                                 [:updated_at         {:optional true} (ms/InstanceOfClass java.time.temporal.Temporal)]
                                 [:public_uuid        {:optional true} [:maybe ms/UUIDString]]
                                 [:public_uuid_prefix {:optional true} [:maybe :string]]
                                 [:made_public_by_id  {:optional true} [:maybe ::lib.schema.id/user]]
                                 [:creator_id         {:optional true} [:maybe ::lib.schema.id/user]]
                                 [:entity_id          {:optional true} [:maybe :string]]
                                 [:legacy_query       {:optional true} [:maybe :string]]])])]
    (into [:map {:closed true}] common)))

(mr/def ::action.columns
  "The columns of an Action selected from the app DB that every type of Action has."
  (action-columns :select false))

(defn- action-entries-type
  "Which entries of its type `action` has: `:implicit`, `:query`, `:http` for both HTTP types, or nil."
  [action]
  (let [action-type (some-> (:type action) keyword)]
    (cond
      (contains? http-types action-type)          :http
      (contains? #{:implicit :query} action-type) action-type)))

(mu/defn- action-schema [schema-type :- [:enum :select :update :insert]
                         request?    :- :boolean]
  (let [query-entries (cond->> query-action-entries
                        request?                     (remove (comp #{:database_id} first))
                        (not= schema-type :select)   (map (fn [[k opts schema]]
                                                            (if (= k :dataset_query)
                                                              [k opts ::query-action.native-dataset-query]
                                                              [k opts schema])))
                        (and request? (= schema-type :insert))
                        (map (fn [[k opts schema]]
                               (if (= k :dataset_query) [k (dissoc opts :optional) schema] [k opts schema]))))]
    [:merge
     (action-columns schema-type request?)
     [:multi {:decode/normalize lib.schema.common/normalize-map-no-kebab-case
              :dispatch         action-entries-type}
      [:implicit (into [:map {:closed true}] implicit-action-entries)]
      [:query    (into [:map {:closed true}] query-entries)]
      [:http     (into [:map {:closed true}] http-action-entries)]
      ;; a partial update need not repeat `:type`; accept every type's keys rather than dropping them
      [nil       (into [:map {:closed true}] cat [implicit-action-entries query-entries http-action-entries])]]]))

(mr/def ::action
  "An Action as it should appear when we `SELECT` it from the app DB."
  (action-schema :select false))

(mr/def ::action.for-insert
  "Schema for inserting a new Action internally."
  (action-schema :insert false))

(mr/def ::action.executable
  "An Action that can be executed: one selected from the app DB, or an ad-hoc one built without saving it."
  [:or ::action ::action.for-insert])

(mr/def ::action.for-update
  "Schema for updating an Action internally."
  (action-schema :update false))

(mr/def ::action.create-request
  "Schema for the REST API body that creates an Action, without the columns the server populates."
  (action-schema :insert true))

(mr/def ::action.adhoc
  "Schema for an ad-hoc Action, which runs without being saved, as its create request would describe it."
  ::action.create-request)

(mr/def ::action.update-request
  "Schema for the REST API body that updates an Action, without the columns the server populates."
  (action-schema :update true))

(mr/def ::http-action.draft
  "An HTTP action that isn't saved, as its editor tests it: its type and the definition of that type."
  (into [:map {:closed true}
         [:type ::type]]
        http-action-entries))

(mr/def ::http-action.test-run
  "What a test run of an HTTP action shows: the request as sent and, when one arrived, the raw response, and either the
  `result` fields or, when the request failed once rendered, the `error`."
  [:map {:closed true}
   [:request  [:map {:closed true}
               [:method  :string]
               [:url     :string]
               [:headers [:map-of :string :string]]
               [:body    [:maybe :string]]]]
   [:response {:optional true} [:map {:closed true}
                                [:status    :int]
                                [:headers   [:map-of :string :any]]
                                [:body      :string]
                                [:truncated :boolean]]]
   [:result   {:optional true} [:map-of :keyword :any]]
   [:error    {:optional true} [:map {:closed true}
                                [:message    :string]
                                [:error-code :string]]]])

(def ^:private action-write-entries
  "The Action columns a caller gives when it writes the Action row alone, without its QueryAction or ImplicitAction."
  [[:model_id               {:optional true} [:maybe ::lib.schema.id/card]]
   [:collection_id          {:optional true} [:maybe ::lib.schema.id/collection]]
   [:archived               {:optional true} :boolean]
   [:archived_directly      {:optional true} :boolean]
   [:description            {:optional true} [:maybe :string]]
   [:parameters             {:optional true} [:maybe [:sequential ::action.parameter]]]
   [:parameter_mappings     {:optional true} [:maybe ::parameters.schema/parameter-mappings]]
   [:visualization_settings {:optional true} [:maybe ::lib.schema.visualization/visualization-settings]]
   [:public_uuid            {:optional true} [:maybe ms/UUIDString]]
   [:made_public_by_id      {:optional true} [:maybe ::lib.schema.id/user]]
   [:creator_id             {:optional true} [:maybe ::lib.schema.id/user]]
   [:entity_id              {:optional true} [:maybe :string]]
   [:public_uuid_prefix     {:optional true} [:maybe :string]]
   [:created_at             {:optional true} (ms/InstanceOfClass java.time.temporal.Temporal)]
   [:updated_at             {:optional true} (ms/InstanceOfClass java.time.temporal.Temporal)]])

(def ^:private action-detail-entries
  "The columns of the QueryAction or ImplicitAction of an Action, or the definitions of an HTTP action, that a caller
  gives with the Action."
  (into [[:dataset_query {:optional true} ::query-action.dataset-query]
         [:database_id   {:optional true} [:maybe ::lib.schema.id/database]]
         [:legacy_query  {:optional true} [:maybe :string]]
         [:kind          {:optional true} ::implicit-action.kind]
         [:table_id      {:optional true} [:maybe ::lib.schema.id/table]]]
        http-action-entries))

(mr/def ::action.update
  "An Action by its `id` with the columns to change: those of the Action and those of its QueryAction or
  ImplicitAction, each optional."
  (-> [:map {:closed true}
       [:id   ::id]
       [:name {:optional true} :string]
       [:type {:optional true} ::type]]
      (into action-write-entries)
      (into action-detail-entries)))

(mr/def ::action.create
  "What a caller gives to create an Action: the columns of an update without the `:id`, and the name and type."
  [:merge
   (mut/dissoc ::action.update :id)
   [:map {:closed true}
    [:name :string]
    [:type ::type]]])

(mr/def ::query-action.update
  "A QueryAction by the id of its Action with the columns to change, each optional."
  [:map {:closed true}
   [:action_id     ::lib.schema.id/action]
   [:dataset_query {:optional true} ::query-action.dataset-query]
   [:database_id   {:optional true} [:maybe ::lib.schema.id/database]]
   [:legacy_query  {:optional true} [:maybe :string]]])

(mr/def ::query-action.create
  "What a caller gives to create a QueryAction: the columns of an update, and the query."
  [:map {:closed true}
   [:action_id     ::lib.schema.id/action]
   [:dataset_query ::query-action.dataset-query]
   [:database_id   {:optional true} [:maybe ::lib.schema.id/database]]
   [:legacy_query  {:optional true} [:maybe :string]]])

(mr/def ::implicit-action.update
  "An ImplicitAction by the id of its Action with the columns to change, each optional."
  [:map {:closed true}
   [:action_id ::lib.schema.id/action]
   [:kind      {:optional true} ::implicit-action.kind]
   [:table_id  {:optional true} [:maybe ::lib.schema.id/table]]])

(mr/def ::implicit-action.create
  "What a caller gives to create an ImplicitAction: the columns of an update."
  ::implicit-action.update)

(mr/def ::implicit-action
  "A ImplicitAction as selected from the app DB: every column of `:implicit_action`."
  [:map {:closed true}
   [:action_id ::lib.schema.id/action]
   [:kind      ::implicit-action.kind]
   [:table_id  {:optional true} [:maybe ::lib.schema.id/table]]])

(mr/def ::query-action
  "A QueryAction as selected from the app DB: every column of `:query_action`."
  [:map {:closed true}
   [:action_id     ::lib.schema.id/action]
   [:database_id   ::lib.schema.id/database]
   [:dataset_query ::query-action.dataset-query]
   [:legacy_query  [:maybe :string]]])

(mr/def ::execution.row-diff
  "One effect recorded against the `:effects` key of [[::execution-context]]: the before/after state of a row a
  perform-action!* method modified."
  [:map {:closed true}
   [:table-id ::lib.schema.id/table]
   [:db-id    ::lib.schema.id/database]
   [:before   [:maybe ::lib.schema.actions/row]]
   [:after    [:maybe ::lib.schema.actions/row]]])

(mr/def ::execution-context
  "The `context` map threaded through `metabase.actions.actions/perform-action!*` and its driver implementations."
  [:map {:closed true}
   [:user-id          {:optional true} [:maybe ms/PositiveInt]]
   [:scope            {:optional true} [:maybe ::actions.types/scope.hydrated]]
   [:driver           {:optional true} [:maybe :keyword]]
   [:invocation-id    {:optional true} [:maybe :string]]
   [:invocation-stack {:optional true} [:maybe [:sequential [:tuple qualified-keyword? :string]]]]
   [:effects          {:optional true} [:maybe [:sequential [:tuple qualified-keyword? ::execution.row-diff]]]]])

(mr/def ::external-action
  "An Action as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib-be.schema/external-registry}
   [:merge
    [:select-keys ::action.columns [:archived :archived_directly :description :entity_id :name :public_uuid :type
                                    :creator_id :made_public_by_id :collection_id :model_id :parameters
                                    :parameter_mappings :visualization_settings]]
    [:map {:closed true}
     [:serdes/meta          {:optional true} ::models.schema/external-meta]
     [:query                {:optional true} [:maybe [:sequential [:ref ::external-query-action]]]]
     [:implicit             {:optional true} [:maybe [:sequential [:ref ::external-implicit-action]]]]
     [:http_action          {:optional true} [:maybe [:ref ::http-action]]]
     [:http_action_provider {:optional true} [:maybe [:ref ::http-action-provider]]]]]])

(mr/def ::external-query-action
  "A QueryAction as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib-be.schema/external-registry}
   [:merge
    [:select-keys ::query-action [:database_id :dataset_query]]
    [:map {:closed true}
     [:serdes/meta {:optional true} ::models.schema/external-meta]]]])

(mr/def ::external-implicit-action
  "An ImplicitAction as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib-be.schema/external-registry}
   [:merge
    [:select-keys ::implicit-action [:kind :table_id]]
    [:map {:closed true}
     [:serdes/meta {:optional true} ::models.schema/external-meta]]]])

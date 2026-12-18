(ns metabase.actions.schema
  (:require
   [metabase.actions.types :as actions.types]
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

;; Any JSON value, as decoding would drop the entry of a value the schema refuses and run the action without it;
;; `execute-action!` checks the value. The JSON schema says what runs.
(mr/def ::execute-parameter-value
  "A parameter value on an execute request: a string, a number, a boolean, null or a list of them."
  (let [scalar {:anyOf [{:type "string"} {:type "number"} {:type "boolean"} {:type "null"}]}]
    [:maybe
     {:json-schema {:anyOf (conj (:anyOf scalar) {:type "array" :items scalar})}}
     [:ref ::lib.schema.common/open-json]]))

(mr/def ::execute-parameter-values
  "Parameter values for executing an action, keyed by the action's parameter names -- string-keyed, like every map whose
  keys are not ours to declare (see [[metabase.util.malli.schema/string-keyed-map]])."
  (parameter-values-schema
   {:decoded-key-schema :string
    :key-schema         :string
    :value-schema       [:ref ::execute-parameter-value]
    :message            execute-parameter-values-message
    :decode             (fn [m] (cond-> m (map? m) (update-keys name)))}))

(mr/def ::execute-parameter-values.string-keys
  (parameter-values-schema
   {:decoded-key-schema :string
    :key-schema         [:ref ::lib.schema.parameter/id]
    :value-schema       [:ref ::execute-parameter-value]
    :message            execute-parameter-values-message}))

(mr/def ::type
  [:enum
   {:decode/normalize keyword
    :description      (deferred-tru "Unsupported action type")}
   :implicit
   :query
   :http_action])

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

(defn- normalize-action-parameter
  [m]
  (when-let [m (lib.schema.common/normalize-map-no-kebab-case m)]
    ;; the namespaced annotations are computed from the Fields on read, and a stored or exported Field id breaks import
    (into {} (remove (comp qualified-keyword? key)) m)))

(mr/def ::action.parameter
  "One entry of an Action's `:parameters`. An implicit action's are computed from the model's Fields rather than
  authored, and carry namespaced annotations that `select-actions-implicit-params` reads when it filters and orders
  them. Normalizing drops every namespaced key, so they are never stored or exported."
  [:merge
   ::parameters.schema/parameter
   [:map
    {:decode/normalize normalize-action-parameter}
    [:is-auto-increment                {:optional true} [:maybe :boolean]]
    [:metabase.actions.models/field-id {:optional true} [:maybe ::lib.schema.id/field]]
    [:metabase.actions.models/pk?      {:optional true} [:maybe :boolean]]]])

(mr/def ::action.parameters
  [:sequential [:ref ::action.parameter]])

(mr/def ::http-action.status
  "Whether an HTTP action can run on this instance, and why not: `ok`; `needs-setup` when a secret or variable it uses
  has no value on its service, or it sends the user's identity and the instance can't sign it; `broken` when its
  service is missing, or its definition was stored unchecked, by an import without the data apps feature, and doesn't
  pass the checks."
  [:map {:closed true}
   [:status  [:enum {:decode/normalize keyword} :ok :needs-setup :broken]]
   [:reasons [:sequential :string]]])

(mr/def ::http-action.template-names
  "The names of the parameters, secrets and variables that the request of an HTTP action, merged with its service's,
  uses, each sorted."
  [:map {:closed true}
   [:params    [:sequential :string]]
   [:secrets   [:sequential :string]]
   [:variables [:sequential :string]]])

(def ^:private properties
  "The schema of each property of an Action, hydrated and serialized keys included."
  {:id                     ::id
   :name                   :string
   :type                   ::type
   :model_id               ::lib.schema.id/card
   :collection_id          ::lib.schema.id/collection
   :archived               [:boolean {:default false}]
   :archived_directly      [:boolean {:default false}]
   :description            :string
   :parameters             ::action.parameters
   :parameter_mappings     ::parameters.schema/parameter-mappings
   :visualization_settings ::lib.schema.visualization/visualization-settings
   :created_at             (ms/InstanceOfClass java.time.temporal.Temporal)
   :updated_at             (ms/InstanceOfClass java.time.temporal.Temporal)
   :cache_invalidated_at   (ms/InstanceOfClass java.time.temporal.Temporal)
   :public_uuid            ms/UUIDString
   :public_uuid_prefix     :string
   :made_public_by_id      ::lib.schema.id/user
   :creator_id             ::models.schema/creator-id
   :entity_id              ms/NanoIdString
   :action_id              ::lib.schema.id/action
   :dataset_query          ::query-action.dataset-query
   :database_id            ::lib.schema.id/database
   :legacy_query           :string
   :kind                   ::implicit-action.kind
   :table_id               ::lib.schema.id/table
   :creator                ::users.schema/user
   :collection             :metabase.collections.schema/collection-or-root
   :model                  :metabase.queries.schema/card
   :can_write              :boolean
   :status                 ::http-action.status
   :template_names         ::http-action.template-names
   :query                  [:sequential {:default []} [:ref ::external-query-action]]
   :implicit               [:sequential {:default []} [:ref ::external-implicit-action]]
   ;; an HTTP action's definition, which the write functions check with the data apps feature
   :http_action            ::lib.schema.common/open-json.object
   :serdes/meta            ::models.schema/external-meta})

(def ^:private request-properties
  "The [[properties]] of an Action as the REST API takes them: a request can't give an empty query."
  (assoc properties :dataset_query ::query-action.native-dataset-query))

(mr/def ::action
  "An Action from the app DB, with the columns of its QueryAction or ImplicitAction."
  (mu/map-of
   properties
   {:required         [:id]
    :optional         [:model_id :collection_id :description :parameters :parameter_mappings :visualization_settings
                       :public_uuid :public_uuid_prefix :made_public_by_id :creator_id :entity_id :database_id
                       :legacy_query :table_id :creator :collection :model :http_action :status :template_names
                       :cache_invalidated_at]
    :optional-not-nil [:name :type :archived :archived_directly :created_at :updated_at :dataset_query :kind
                       :can_write]}))

(mr/def ::action.update
  "An Action by its `id` with the columns to change: those of the Action and those of its QueryAction or
  ImplicitAction, each optional."
  (mu/map-of
   properties
   {:required         [:id]
    :optional         [:model_id :collection_id :description :parameters :parameter_mappings :visualization_settings
                       :public_uuid :public_uuid_prefix :made_public_by_id :creator_id :entity_id :database_id
                       :legacy_query :table_id :http_action]
    :optional-not-nil [:name :type :archived :archived_directly :created_at :updated_at :dataset_query :kind]}))

(mr/def ::action.create
  "What a caller gives to create an Action: the columns of an update without the `:id`, and the name and type."
  (mu/map-of
   properties
   {:required         [:name :type]
    :optional         [:model_id :collection_id :description :parameters :parameter_mappings :visualization_settings
                       :public_uuid :public_uuid_prefix :made_public_by_id :creator_id :entity_id :database_id
                       :legacy_query :table_id :http_action]
    :optional-not-nil [:archived :archived_directly :created_at :updated_at :dataset_query :kind]}))

(mr/def ::action.executable
  "An Action that can be executed: one selected from the app DB, or an ad-hoc one built without saving it."
  [:or ::action ::action.create])

(mr/def ::action.create-request
  "Schema for the REST API body that creates an Action, without the columns the server populates."
  (let [optional [:model_id :collection_id :description :parameters :parameter_mappings :visualization_settings :table_id
                  :http_action]]
    [:multi {:dispatch #(= :query (keyword (:type %)))}
     [true  (mu/map-of request-properties {:required         [:name :type :dataset_query]
                                           :optional         optional
                                           :optional-not-nil [:archived :archived_directly :kind]})]
     [false (mu/map-of request-properties {:required         [:name :type]
                                           :optional         optional
                                           :optional-not-nil [:archived :archived_directly :dataset_query :kind]})]]))

(mr/def ::action.adhoc
  "Schema for an ad-hoc Action, which runs without being saved, as its create request would describe it."
  ::action.create-request)

(mr/def ::action.update-request
  "Schema for the REST API body that updates an Action, without the columns the server populates."
  (mu/map-of
   request-properties
   {:optional         [:model_id :collection_id :description :parameters :parameter_mappings :visualization_settings
                       :table_id :http_action]
    :optional-not-nil [:id :name :type :archived :archived_directly :dataset_query :kind]}))

(mr/def ::query-action
  "A QueryAction as selected from the app DB: every column of `:query_action`."
  (mu/map-of
   properties
   {:required [:action_id :database_id :dataset_query]
    :optional [:legacy_query]}))

(mr/def ::query-action.update
  "A QueryAction by the id of its Action with the columns to change, each optional."
  (mu/map-of
   properties
   {:required         [:action_id]
    :optional         [:database_id :legacy_query]
    :optional-not-nil [:dataset_query]}))

(mr/def ::query-action.create
  "What a caller gives to create a QueryAction: the columns of an update, and the query."
  (mu/map-of
   properties
   {:required [:action_id :dataset_query]
    :optional [:database_id :legacy_query]}))

(mr/def ::implicit-action
  "An ImplicitAction as selected from the app DB: every column of `:implicit_action`."
  (mu/map-of
   properties
   {:required [:action_id :kind]
    :optional [:table_id]}))

(mr/def ::implicit-action.update
  "An ImplicitAction by the id of its Action with the columns to change, each optional."
  (mu/map-of
   properties
   {:required         [:action_id]
    :optional         [:table_id]
    :optional-not-nil [:kind]}))

(mr/def ::implicit-action.create
  "What a caller gives to create an ImplicitAction: the columns of an update."
  ::implicit-action.update)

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
  "An Action as serialization writes it, with portable references in place of ids. An HTTP action holds its definition
  in place of `query` and `implicit` entries, and none of the columns of the actions that run on a model."
  [:schema {:registry lib-be.schema/external-registry}
   [:multi {:dispatch #(if (= :http_action (some-> (:type %) keyword)) :http_action :details)}
    [:http_action (mu/map-of
                   properties
                   {:required [:name :type :archived :archived_directly :entity_id :http_action]
                    :optional [:collection_id :description :creator_id :serdes/meta]})]
    [:details (mu/map-of
               properties
               {:required [:name :type :archived :archived_directly :entity_id :query :implicit]
                :optional [:model_id :collection_id :description :parameters :parameter_mappings :visualization_settings
                           :public_uuid :made_public_by_id :creator_id :serdes/meta]})]]])

(mr/def ::external-query-action
  "A QueryAction as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib-be.schema/external-registry}
   (mu/map-of
    properties
    {:required [:database_id :dataset_query]
     :optional [:serdes/meta]})])

(mr/def ::external-implicit-action
  "An ImplicitAction as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib-be.schema/external-registry}
   (mu/map-of
    properties
    {:required [:kind]
     :optional [:table_id :serdes/meta]})])

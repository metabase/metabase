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

(mr/def ::prefetch-parameter-values
  [:schema {:description prefetch-parameter-values-message
            :decode/api  decode-prefetch-parameter-values}
   [:and
    [:map-of :string [:ref ::lib.schema.parameter/parameter.value.scalar]]
    [:fn {:error/fn (fn [_ _] prefetch-parameter-values-message)}
     #(mr/validate [:map-of [:ref ::lib.schema.parameter/id] [:ref ::lib.schema.parameter/parameter.value.scalar]]
                   %)]]])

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
  [:schema {:description execute-parameter-values-message
            :decode/api  (fn [m] (cond-> m (map? m) (update-keys name)))}
   [:and
    [:map-of :string execute-parameter-value]
    [:fn {:error/fn (fn [_ _] execute-parameter-values-message)}
     #(mr/validate [:map-of :string execute-parameter-value] %)]]])

(mr/def ::execute-parameter-values.string-keys
  [:schema {:description execute-parameter-values-message}
   [:and
    [:map-of :string execute-parameter-value]
    [:fn {:error/fn (fn [_ _] execute-parameter-values-message)}
     #(mr/validate [:map-of [:ref ::lib.schema.parameter/id] execute-parameter-value] %)]]])

(mr/def ::type
  [:enum
   {:decode/normalize keyword
    :description      (deferred-tru "Unsupported action type")}
   :implicit
   :query])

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

(mr/def ::implicit-action.row
  "Every column of an ImplicitAction, with its default if it has one. The schemas of an ImplicitAction select theirs
  from it and say which they require."
  [:map {:closed true}
   [:action_id ::lib.schema.id/action]
   [:kind      ::implicit-action.kind]
   [:table_id  [:maybe ::lib.schema.id/table]]])

(mr/def ::implicit-action
  "An ImplicitAction as selected from the app DB: every column of `:implicit_action`."
  [:require-only ::implicit-action.row [:action_id :kind]])

(mr/def ::implicit-action.update
  "An ImplicitAction by the id of its Action with the columns to change, each optional."
  [:partial
   [:select-keys ::implicit-action.row
    [:action_id :kind :table_id]]
   [:action_id]
   [:kind]])

(mr/def ::implicit-action.create
  "What a caller gives to create an ImplicitAction: the columns of an update."
  ::implicit-action.update)

(mr/def ::query-action.row
  "Every column of a QueryAction, with its default if it has one. The schemas of a QueryAction select theirs from it
  and say which they require."
  [:map {:closed true}
   [:action_id     ::lib.schema.id/action]
   [:dataset_query ::query-action.dataset-query]
   [:database_id   ::lib.schema.id/database]
   [:legacy_query  [:maybe :string]]])

(mr/def ::query-action
  "A QueryAction as selected from the app DB: every column of `:query_action`."
  [:require-only ::query-action.row [:action_id :database_id :dataset_query :legacy_query]])

(mr/def ::query-action.update
  "A QueryAction by the id of its Action with the columns to change, each optional."
  [:partial
   [:select-keys ::query-action.row
    [:action_id :dataset_query :database_id :legacy_query]]
   [:action_id]
   [:dataset_query]])

(mr/def ::query-action.create
  "What a caller gives to create a QueryAction: the columns of an update, and the query."
  [:partial
   [:select-keys ::query-action.row
    [:action_id :dataset_query :database_id :legacy_query]]
   [:action_id :dataset_query]])

(mr/def ::action.row
  "Every column of an Action, with its default if it has one. The schemas of an Action select theirs from it and say
  which they require, and add the columns of its QueryAction and ImplicitAction."
  [:map {:closed true}
   [:id                     ::id]
   [:name                   :string]
   [:type                   ::type]
   [:model_id               [:maybe ::lib.schema.id/card]]
   [:collection_id          [:maybe ::lib.schema.id/collection]]
   [:archived               [:boolean {:default false}]]
   [:archived_directly      [:boolean {:default false}]]
   [:description            [:maybe :string]]
   [:parameters             [:maybe ::action.parameters]]
   [:parameter_mappings     [:maybe ::parameters.schema/parameter-mappings]]
   [:visualization_settings [:maybe ::lib.schema.visualization/visualization-settings]]
   [:created_at             (ms/InstanceOfClass java.time.temporal.Temporal)]
   [:updated_at             (ms/InstanceOfClass java.time.temporal.Temporal)]
   [:public_uuid            [:maybe ms/UUIDString]]
   [:public_uuid_prefix     [:maybe :string]]
   [:made_public_by_id      [:maybe ::lib.schema.id/user]]
   [:creator_id             [:maybe ::lib.schema.id/user]]
   [:entity_id              ms/NanoIdString]])

(mr/def ::action
  "An Action as selected from the app DB: its columns, those of its QueryAction or ImplicitAction, by its `:type`, and
  the keys some callers hydrate onto it. An implicit one has the `:database_id` of its Table."
  [:merge
   [:require-only ::action.row [:id]]
   [:require-only [:select-keys ::query-action.row [:legacy_query]] []]
   [:map {:closed true}
    [:database_id {:optional true} [:maybe ::lib.schema.id/database]]
    [:creator     {:optional true} [:maybe ::users.schema/user]]
    [:collection  {:optional true} [:maybe :metabase.collections.schema/collection-or-root]]
    [:model       {:optional true} [:maybe :metabase.queries.schema/card]]
    [:can_write   {:optional true} :boolean]]
   [:multi {:decode/normalize lib.schema.common/normalize-map-no-kebab-case
            :dispatch         (comp #{:implicit :query} keyword :type)}
    [:implicit [:require-only [:select-keys ::implicit-action.row [:kind :table_id]] []]]
    [:query    [:require-only [:select-keys ::query-action.row [:dataset_query]] []]]
    [nil       [:merge
                [:require-only [:select-keys ::implicit-action.row [:kind :table_id]] []]
                [:require-only [:select-keys ::query-action.row [:dataset_query]] []]]]]])

(mr/def ::action.details-by-type
  "The columns of the ImplicitAction or QueryAction of an Action that a write gives with it, by the `:type` of the
  Action; an update need not repeat the type, and then takes the columns of either."
  [:multi {:decode/normalize lib.schema.common/normalize-map-no-kebab-case
           :dispatch         (comp #{:implicit :query} keyword :type)}
   [:implicit [:partial [:select-keys ::implicit-action.row [:kind :table_id]] [] [:kind]]]
   [:query    [:partial [:select-keys ::query-action.row [:dataset_query]] [] [:dataset_query]]]
   [nil       [:merge
               [:partial [:select-keys ::implicit-action.row [:kind :table_id]] [] [:kind]]
               [:partial [:select-keys ::query-action.row [:dataset_query]] [] [:dataset_query]]]]])

(mr/def ::action.changes
  "The columns of an Action to change: those of the Action and those of its QueryAction or ImplicitAction, by its
  `:type`, each optional."
  [:merge
   [:partial
    [:select-keys ::action.row
     [:name :type :model_id :collection_id :archived :archived_directly :description :parameters :parameter_mappings
      :visualization_settings :created_at :updated_at :public_uuid :public_uuid_prefix :made_public_by_id :creator_id
      :entity_id]]
    []
    [:name :type :archived :archived_directly :created_at :updated_at]]
   [:partial [:select-keys ::query-action.row [:database_id :legacy_query]] []]
   ::action.details-by-type])

(mr/def ::action.update
  "An Action by its `id` with the columns to change."
  [:merge
   ::action.changes
   [:require-only [:select-keys ::action.row [:id]] [:id]]])

(mr/def ::action.create.columns
  "The columns of `:action` that a caller gives to create an Action, without those of its QueryAction or ImplicitAction."
  [:partial
   [:select-keys ::action.row
    [:name :type :model_id :collection_id :archived :archived_directly :description :parameters :parameter_mappings
     :visualization_settings :created_at :updated_at :public_uuid :public_uuid_prefix :made_public_by_id :creator_id
     :entity_id]]
   [:name :type]
   [:archived :archived_directly :created_at :updated_at]])

(mr/def ::action.create
  "What a caller gives to create an Action: the columns of an update without the `:id`, and the name and type."
  [:merge
   ::action.create.columns
   [:partial [:select-keys ::query-action.row [:database_id :legacy_query]] []]
   ::action.details-by-type])

(mr/def ::action.executable
  "An Action that can be executed: one selected from the app DB, or an ad-hoc one built without saving it."
  [:or ::action ::action.create])

(mr/def ::action.create-request
  "Schema for the REST API body that creates an Action, without the columns the server populates, whose required
  `:type` leaves nothing for a body without one."
  [:merge
   [:partial
    [:select-keys ::action.row
     [:name :type :model_id :collection_id :archived :archived_directly :description :parameters :parameter_mappings
      :visualization_settings]]
    [:name :type]
    [:archived :archived_directly]]
   [:multi {:decode/normalize lib.schema.common/normalize-map-no-kebab-case
            :dispatch         (comp #{:implicit :query} keyword :type)}
    [:implicit [:partial [:select-keys ::implicit-action.row [:kind :table_id]] [] [:kind]]]
    [:query    [:map {:closed true}
                [:dataset_query ::query-action.native-dataset-query]]]
    [nil       [:map {:closed true}]]]])

(mr/def ::action.adhoc
  "Schema for an ad-hoc Action, which runs without being saved, as its create request would describe it."
  ::action.create-request)

(mr/def ::action.update-request
  "Schema for the REST API body that updates an Action, without the columns the server populates; a body need not
  repeat the `:type`, and then takes the keys of either."
  [:merge
   [:partial
    [:select-keys ::action.row
     [:id :name :type :model_id :collection_id :archived :archived_directly :description :parameters
      :parameter_mappings :visualization_settings]]
    []
    [:id :name :type :archived :archived_directly]]
   [:multi {:decode/normalize lib.schema.common/normalize-map-no-kebab-case
            :dispatch         (comp #{:implicit :query} keyword :type)}
    [:implicit [:partial [:select-keys ::implicit-action.row [:kind :table_id]] [] [:kind]]]
    [:query    [:map {:closed true}
                [:dataset_query {:optional true} ::query-action.native-dataset-query]]]
    [nil       [:merge
                [:partial [:select-keys ::implicit-action.row [:kind :table_id]] [] [:kind]]
                [:map {:closed true}
                 [:dataset_query {:optional true} ::query-action.native-dataset-query]]]]]])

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
    [:require-only
     [:select-keys ::action.row [:archived :archived_directly :description :entity_id :name :public_uuid :type
                                 :creator_id :made_public_by_id :collection_id :model_id :parameters
                                 :parameter_mappings :visualization_settings]]
     [:entity_id :name :type :archived :archived_directly]]
    [:map {:closed true}
     [:serdes/meta {:optional true} ::models.schema/external-meta]
     [:query       {:optional true} [:maybe [:sequential [:ref ::external-query-action]]]]
     [:implicit    {:optional true} [:maybe [:sequential [:ref ::external-implicit-action]]]]]]])

(mr/def ::external-query-action
  "A QueryAction as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib-be.schema/external-registry}
   [:merge
    [:select-keys ::query-action.row [:database_id :dataset_query]]
    [:map {:closed true}
     [:serdes/meta {:optional true} ::models.schema/external-meta]]]])

(mr/def ::external-implicit-action
  "An ImplicitAction as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib-be.schema/external-registry}
   [:merge
    [:require-only [:select-keys ::implicit-action.row [:kind :table_id]] [:kind]]
    [:map {:closed true}
     [:serdes/meta {:optional true} ::models.schema/external-meta]]]])

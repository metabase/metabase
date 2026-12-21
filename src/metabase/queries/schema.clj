(ns metabase.queries.schema
  (:require
   [malli.core :as mc]
   [malli.util :as mut]
   [metabase.content-verification.schema]
   [metabase.documents.schema :as documents.schema]
   [metabase.lib-be.schema :as lib-be.schema]
   [metabase.lib-metric.schema :as lib-metric.schema]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.lib.schema.visualization :as lib.schema.visualization]
   [metabase.lib.util :as lib.util]
   [metabase.models.schema :as models.schema]
   [metabase.parameters.schema :as parameters.schema]
   [metabase.permissions.schema :as permissions.schema]
   [metabase.query-permissions.schema :as query-permissions.schema]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [metabase.warehouse-schema.schema]
   [potemkin :as p]))

(p/import-vars
 [lib.schema.metadata
  card-types])

(mr/def ::card.type
  ::lib.schema.metadata/card.type)

(mr/def ::card.result-metadata
  [:and
   [:sequential ::lib.schema.metadata/lib-or-legacy-column]
   ;; if the metadata could not be normalized into something valid, then just set it to `nil`. Ideally we shouldn't
   ;; have to do this -- we should try to fix flaws in metadata thru normalization if at all possible.
   [:schema
    {:decode/normalize (fn [xs]
                         (if (or
                              (nil? xs)
                              (mr/validate [:sequential ::lib.schema.metadata/lib-or-legacy-column] xs))
                           xs
                           (do
                             (log/warn "Ignoring invalid Card result_metadata")
                             nil)))}
    :any]])

(defn- normalize-snake-case-map [m]
  (cond-> m
    (map? m) (update-keys (comp keyword u/->snake_case_en name))))

(mr/def ::card.column-overrides
  "The snake_case copy of the overrides of one column that Lib takes, as a Card stores them and the API sends them."
  (-> (mut/transform-entries ::lib.schema.metadata/column-overrides
                             (partial map (fn [[k props schema]]
                                            [(u/->snake_case_en k) props schema])))
      (mut/update-properties assoc :decode/normalize normalize-snake-case-map)
      mc/form))

(mr/def ::card.result-metadata-overrides
  "The snake_case copy of `:metabase.lib.schema.metadata/card.result-metadata-overrides`."
  [:map-of {:decode/normalize lib.schema.metadata/normalize-result-metadata-overrides}
   ::lib.schema.metadata/desired-column-alias [:ref ::card.column-overrides]])

(mu/defn result-metadata-overrides->lib :- [:maybe ::lib.schema.metadata/card.result-metadata-overrides]
  "The `overrides` of a Card with the kebab-case properties that Lib takes."
  [overrides :- [:maybe ::card.result-metadata-overrides]]
  (some-> overrides (update-vals #(update-keys % u/->kebab-case-en))))

(mr/def ::card.result-metadata.model-override
  "A model's result metadata column as serialization exports it: only the keys a user can override, which the Card's
  hooks merge onto the metadata computed from its query."
  [:map {:closed true}
   [:name                    :string]
   [:id                      {:optional true} [:maybe ::lib.schema.id/field]]
   [:description             {:optional true} [:maybe :string]]
   [:display_name            {:optional true} [:maybe :string]]
   [:semantic_type           {:optional true} [:maybe ::lib.schema.common/semantic-or-relation-type]]
   [:fk_target_field_id      {:optional true} [:maybe ::lib.schema.id/field]]
   [:settings                {:optional true} [:maybe ::lib.schema.visualization/visualization-settings]]
   [:visibility_type         {:optional true} [:maybe ::lib.schema.metadata/column.visibility-type]]])

(mr/def ::external-result-metadata
  "The columns a Card exports: those of a model with the keys a user can override, and those of a native query or an
  older export with all their keys. The latter import as nil when they are not valid."
  [:multi {:dispatch #(and (sequential? %) (boolean (some :base_type %)))}
   [false [:sequential ::card.result-metadata.model-override]]
   [true  [:or
           [:sequential ::lib.schema.metadata/lib-or-legacy-column]
           [:nil {:decode/normalize (constantly nil)}]]]])

(def ^:private properties
  "The schema of each property of a Card, with the keys that hydration and serialization add."
  {:id                                        ::lib.schema.id/card
   :created_at                                ms/TemporalInstant
   :updated_at                                [:or ms/TemporalInstant [:= :updated_at]]
   :name                                      ::card.name
   :description                               :string
   :display                                   [:schema {:default :table} ::lib.schema.common/keyword]
   :dataset_query                             ::card.dataset-query
   :visualization_settings                    [:schema {:default {}} ::card.visualization-settings]
   :creator_id                                ::models.schema/creator-id
   :database_id                               ::lib.schema.id/database
   :table_id                                  ::lib.schema.id/table
   :query_type                                [:or :keyword :string]
   :archived                                  [:boolean {:default false}]
   :collection_id                             ::lib.schema.id/collection
   :public_uuid                               :string
   :made_public_by_id                         ::lib.schema.id/user
   :enable_embedding                          [:boolean {:default false}]
   :embedding_params                          ms/EmbeddingParams
   :cache_ttl                                 :int
   :result_metadata                           ::card.result-metadata
   :result_metadata_overrides                 ::card.result-metadata-overrides
   :collection_position                       [:or :int [:tuple [:enum :+ :-] [:= :collection_position] [:= 1]]]
   :entity_id                                 ms/NanoIdString
   :parameters                                [:sequential {:default []} ::card.parameter]
   :parameter_mappings                        [:sequential {:default []} ::card.parameter-mapping]
   :metabase_version                          :string
   :type                                      [:schema {:default :question} ::lib.schema.metadata/card.type]
   :initially_published_at                    ms/TemporalInstant
   :cache_invalidated_at                      ms/TemporalInstant
   :last_used_at                              ms/TemporalInstant
   :view_count                                :int
   :archived_directly                         [:boolean {:default false}]
   :dataset_query_metrics_v2_migration_backup :string
   :source_card_id                            ::lib.schema.id/card
   :dashboard_id                              ::lib.schema.id/dashboard
   :document_id                               ::lib.schema.id/document
   :legacy_query                              :string
   :embedding_type                            [:string {:decode/normalize lib.schema.common/normalize-string-key}]
   :public_uuid_prefix                        :string
   :dimensions                                [:sequential ::card.dimension]
   :dimension_mappings                        [:sequential ::card.dimension-mapping]
   :curated_dimensions                        [:sequential ::card.curated-dimension]
   :metabot_conversation_id                   :string
   :metabot_chart_id                          :string
   :verified-result-metadata?                 :boolean
   :persisted/active                          :boolean
   :persisted/definition                      :string
   :persisted/query_hash                      :string
   :persisted/state                           :string
   :persisted/table_name                      :string
   :dashboardcard_id                          ::lib.schema.id/dashcard
   :collection                                :metabase.collections.schema/collection-or-root
   :creator                                   :metabase.users.schema/user
   :dashboard                                 [:ref :metabase.dashboards.schema/dashboard]
   :document                                  ::documents.schema/document
   :last-edit-info                            [:map {:closed true}
                                               [:timestamp  [:maybe ms/TemporalInstant]]
                                               [:id         [:maybe ms/PositiveInt]]
                                               [:first_name [:maybe :string]]
                                               [:last_name  [:maybe :string]]
                                               [:email      [:maybe :string]]]
   :moderation_reviews                        [:sequential :metabase.content-verification.schema/moderation-review]
   :can_delete                                :boolean
   :can_manage_db                             :boolean
   :can_restore                               :boolean
   :can_write                                 :boolean
   :dashboard_count                           :int
   :query_description                         :string
   :parameter_usage_count                     :int
   :average_query_time                        number?
   :last_query_start                          ms/TemporalInstant
   :based_on_upload                           ::lib.schema.id/table
   :param_fields                              [:map-of :string [:sequential ::param-field]]
   :is_remote_synced                          :boolean
   :authority_level                           [:or :keyword :string]
   :collection_name                           :string
   :curated                                   :boolean
   :collection_is_personal                    :boolean
   :collection_authority_level                [:or :keyword :string]
   :collection_is_remote_synced               :boolean
   :dashboard_name                            :string
   :entity-coll-id                            ::lib.schema.id/collection
   :moderated-status                          :string
   :moderated_status                          :string
   :location                                  :string
   :dashboard_tab_id                          ms/PositiveInt
   :in_library                                :boolean
   :persisted                                 :boolean
   :query_average_duration                    number?
   :download_perms                            [:enum :none :limited :full]
   :in_dashboards                             [:sequential
                                               [:map {:closed true}
                                                [:id                ::lib.schema.id/dashboard]
                                                [:name              :string]
                                                [:collection_id     [:maybe ::lib.schema.id/collection]]
                                                [:description       [:maybe :string]]
                                                [:archived          :boolean]
                                                [:enable_embedding  :boolean]]]
   :serdes/meta                               ::models.schema/external-meta})

(mr/def ::card
  "Schema for an instance of a `:model/Card`: every real column of `:report_card` (see `::card.update`) plus `:id`,
  the `:persisted/*` columns some queries join in from `persisted_info`, and the keys some callers hydrate onto a
  Card before passing it here."
  (mu/map-of
   properties
   {:optional         [:id :created_at :updated_at :name :description :display :dataset_query :visualization_settings
                       :creator_id :database_id :table_id :query_type :archived :collection_id :public_uuid
                       :made_public_by_id :enable_embedding :embedding_params :cache_ttl :result_metadata
                       :result_metadata_overrides
                       :collection_position :entity_id :parameters :parameter_mappings :metabase_version :type
                       :initially_published_at :cache_invalidated_at :last_used_at :view_count :archived_directly
                       :dataset_query_metrics_v2_migration_backup :source_card_id :dashboard_id :document_id
                       :legacy_query :embedding_type :public_uuid_prefix :dimensions :dimension_mappings
                       :curated_dimensions :metabot_conversation_id :metabot_chart_id :persisted/active
                       :persisted/definition :persisted/query_hash :persisted/state :persisted/table_name
                       :dashboardcard_id :collection :creator :dashboard :document :last-edit-info :query_description
                       :average_query_time :last_query_start :based_on_upload :param_fields :authority_level
                       :collection_name :collection_authority_level :collection_is_remote_synced :dashboard_name
                       :entity-coll-id :moderated-status :moderated_status :location :dashboard_tab_id
                       :query_average_duration :download_perms :in_dashboards]
    :optional-not-nil [:verified-result-metadata? :moderation_reviews :can_delete :can_manage_db :can_restore :can_write
                       :dashboard_count :parameter_usage_count :is_remote_synced :curated :collection_is_personal
                       :in_library :persisted]}))

(mr/def ::param-field.name-field
  "A Field trimmed to the columns a parameter widget needs, as the `:name_field` hydration attaches it."
  [:map {:closed true}
   [:id                 ::lib.schema.id/field]
   [:table_id           [:maybe ::lib.schema.id/table]]
   [:display_name       [:maybe :string]]
   [:base_type          [:maybe [:or :keyword :string]]]
   [:effective_type     [:maybe [:or :keyword :string]]]
   [:name               :string]
   [:semantic_type      [:maybe [:or :keyword :string]]]
   [:has_field_values   [:maybe [:or :keyword :string]]]
   [:fk_target_field_id [:maybe ::lib.schema.id/field]]
   [:settings           [:maybe :metabase.warehouse-schema.schema/field.settings]]])

(mr/def ::param-field.target
  "A `::param-field.name-field` further hydrated with its own `:name_field`, as the `:target` hydration attaches it."
  [:merge
   ::param-field.name-field
   [:map {:closed true}
    [:name_field {:optional true} [:maybe ::param-field.name-field]]]])

(mr/def ::param-field
  "A Field trimmed down to the columns a parameter widget needs, as `:param_fields` hydrates it onto a Card or
  Dashboard."
  [:merge
   ::param-field.target
   [:map {:closed true}
    [:target     {:optional true} [:maybe ::param-field.target]]
    [:dimensions {:optional true} [:sequential [:merge
                                                :metabase.warehouse-schema.schema/dimension
                                                [:map {:closed true}
                                                 [:human_readable_field {:optional true} [:maybe ::param-field.name-field]]]]]]]])

(mr/def ::card.dataset-query
  "The `:dataset_query` column of a Card as stored, decoded, which may be the empty query of an old row."
  ::lib-be.schema/maybe-legacy-or-empty-query)

(mr/def ::card.visualization-settings
  "The `:visualization_settings` column of a Card, decoded."
  ::lib.schema.visualization/visualization-settings)

(mr/def ::card.parameter
  "One entry of the `:parameters` column of a Card, decoded."
  ::parameters.schema/parameter)

(mr/def ::card.parameter-mapping
  "One entry of the `:parameter_mappings` column of a Card, decoded."
  ::parameters.schema/parameter-mapping)

(mr/def ::card.dimension
  "One entry of the `:dimensions` of a metric Card. That key holds the dimension list computed for a reader of the
  metric, or the list in an export made before `:curated_dimensions` existed."
  ::lib-metric.schema/dimension)

(mr/def ::card.dimension-mapping
  "One entry of the `:dimension_mappings` of a metric Card, the other half of its `:dimensions`."
  ::lib-metric.schema/dimension-mapping)

(mr/def ::card.curated-dimension
  "One entry of the `:curated_dimensions` column of a Card, decoded."
  ::lib-metric.schema/curated-dimension)

(mr/def ::card.name
  ms/NonBlankString)

(mr/def ::card.update
  "What an update of a Card takes: its `:id` and the columns to change, each optional, plus `:verified-result-metadata?`
  consumed by the model's hooks."
  (mu/map-of
   properties
   {:required         [:id]
    :optional         [:created_at :updated_at :name :description :display :dataset_query :visualization_settings
                       :creator_id :database_id :table_id :query_type :archived :collection_id :public_uuid
                       :made_public_by_id :enable_embedding :embedding_params :cache_ttl :result_metadata
                       :result_metadata_overrides
                       :collection_position :entity_id :parameters :parameter_mappings :metabase_version :type
                       :initially_published_at :cache_invalidated_at :last_used_at :view_count :archived_directly
                       :dataset_query_metrics_v2_migration_backup :source_card_id :dashboard_id :document_id
                       :legacy_query :embedding_type :public_uuid_prefix :curated_dimensions
                       :metabot_conversation_id :metabot_chart_id]
    :optional-not-nil [:verified-result-metadata?]}))

(mr/def ::card.create
  "What a caller gives to create Cards: the columns of `::card.update`, and the `:id` of a Card a caller assigns."
  (mu/map-of
   properties
   {:optional         [:created_at :updated_at :name :description :display :dataset_query :visualization_settings
                       :creator_id :database_id :table_id :query_type :archived :collection_id :public_uuid
                       :made_public_by_id :enable_embedding :embedding_params :cache_ttl :result_metadata
                       :result_metadata_overrides
                       :collection_position :entity_id :parameters :parameter_mappings :metabase_version :type
                       :initially_published_at :cache_invalidated_at :last_used_at :view_count :archived_directly
                       :dataset_query_metrics_v2_migration_backup :source_card_id :dashboard_id :document_id
                       :legacy_query :embedding_type :public_uuid_prefix :curated_dimensions
                       :metabot_conversation_id :metabot_chart_id]
    :optional-not-nil [:id :verified-result-metadata?]}))

(mr/def ::card.revision
  "A Card as a Revision stores it: its tracked columns. A snapshot recorded before Metabase 50 holds `:dataset` in place of
  the `:type`, and any Card may hold an empty or a legacy query."
  [:select-keys
   {:decode/normalize (fn [snapshot]
                        (cond-> snapshot
                          (and (map? snapshot) (contains? snapshot :dataset))
                          (-> (dissoc :dataset)
                              (assoc :type (if (:dataset snapshot) :model :question)))))}
   ::card.update
   [:name :description :display :type :dataset_query :visualization_settings :parameters :parameter_mappings :cache_ttl
    :result_metadata :result_metadata_overrides :collection_id :dashboard_id :database_id :table_id :query_type
    :source_card_id :archived :archived_directly :dataset_query_metrics_v2_migration_backup]])

(def ^:private parameter-card-properties
  "The schema of each property of a ParameterCard."
  {:id                        ms/PositiveInt
   :updated_at                ms/TemporalInstant
   :created_at                ms/TemporalInstant
   :card_id                   ::lib.schema.id/card
   :parameterized_object_type [:or :keyword :string]
   :parameterized_object_id   ms/PositiveInt
   :parameter_id              :string})

(mr/def ::parameter-card.update
  "A ParameterCard by its `id` with the columns to change, each optional."
  (mu/map-of
   parameter-card-properties
   {:required [:id]
    :optional [:updated_at :created_at :card_id :parameterized_object_type :parameterized_object_id :parameter_id]}))

(mr/def ::parameter-card.create
  "What a caller gives to create a ParameterCard: the columns of an update without the `:id`."
  (mu/map-of
   parameter-card-properties
   {:optional [:updated_at :created_at :card_id :parameterized_object_type :parameterized_object_id :parameter_id]}))

(mr/def ::parameter-card
  "A ParameterCard as selected from the app DB: every column of `:parameter_card`."
  ::parameter-card.update)

(mr/def ::query.query
  "The `:query` column of a Query, decoded."
  [:ref ::lib-be.schema/maybe-legacy-or-internal-query])

(def ^:private query-properties
  "The schema of each property of a Query."
  {:query_hash             [:or bytes? :string]
   :average_execution_time :int
   :query                  ::query.query})

(mr/def ::query
  "A Query as selected from the app DB: every column of `:query`."
  (mu/map-of
   query-properties
   {:optional [:query_hash :average_execution_time :query]}))

(mr/def ::query.update
  "What an update (or insert) of a Query accepts: every column of `:query` except `id`, all optional."
  ::query)

(mr/def ::query-execution.lens-params
  "The `:lens_params` column of a QueryExecution, decoded."
  [:map {:closed true}
   [:join_step {:optional true} [:maybe :int]]])

(mr/def ::query-execution.sandbox-details
  "The `:sandbox_details` column of a QueryExecution, decoded: one entry per sandbox (row-level restriction) applied
  to the execution. Built by the enterprise sandboxing middleware."
  [:sequential [:ref ::lib.schema/sandboxing.details.entry]])

(def ^:private query-execution-properties
  "The schema of each property of a QueryExecution."
  {:id                          ms/PositiveInt
   :hash                        [:or bytes? :string]
   :started_at                  ms/TemporalInstant
   :running_time                :int
   :result_rows                 :int
   :native                      :boolean
   :context                     [:or :keyword :string]
   :error                       :string
   :executor_id                 ::lib.schema.id/user
   :card_id                     ::lib.schema.id/card
   :dashboard_id                ::lib.schema.id/dashboard
   :pulse_id                    ::lib.schema.id/pulse
   :database_id                 ::lib.schema.id/database
   :cache_hit                   :boolean
   :action_id                   ::lib.schema.id/action
   :is_sandboxed                :boolean
   :cache_hash                  [:or bytes? :string]
   :embedding_client            :string
   :embedding_sdk_version       :string
   :parameterized               :boolean
   :transform_id                ::lib.schema.id/transform
   :lens_id                     :string
   :lens_params                 ::query-execution.lens-params
   :auth_method                 [:or :keyword :string]
   :tenant_id                   ms/PositiveInt
   :is_impersonated             :boolean
   :is_db_routed                :boolean
   :parameters                  :string
   :embedding_hostname          :string
   :embedding_path              :string
   :user_agent                  :string
   :ip_address                  :string
   :sanitized_user_agent        :string
   :embedding_route             :string
   :metabase_version            :string
   :embedding_client_identifier :string
   :sandbox_details             ::query-execution.sandbox-details
   :metabot_conversation_id     :string
   :metabot_message_id          ms/PositiveInt
   :metabot_tool_call_id        :string
   :metabot_rerun               :boolean
   :row_count                   :int})

(mr/def ::query-execution.update
  "A QueryExecution by its `id` with the columns to change, each optional."
  (mu/map-of
   query-execution-properties
   {:required [:id]
    :optional [:hash :started_at :running_time :result_rows :native :context :error :executor_id :card_id
               :dashboard_id :pulse_id :database_id :cache_hit :action_id :is_sandboxed :cache_hash
               :embedding_client :embedding_sdk_version :parameterized :transform_id :lens_id :lens_params
               :auth_method :tenant_id :is_impersonated :is_db_routed :parameters :embedding_hostname
               :embedding_path :user_agent :ip_address :sanitized_user_agent :embedding_route :metabase_version
               :embedding_client_identifier :sandbox_details :metabot_conversation_id :metabot_message_id
               :metabot_tool_call_id :metabot_rerun]}))

(mr/def ::query-execution.create
  "What a caller gives to create a QueryExecution: the columns of an update without the `:id`."
  (mu/map-of
   query-execution-properties
   {:optional [:hash :started_at :running_time :result_rows :native :context :error :executor_id :card_id
               :dashboard_id :pulse_id :database_id :cache_hit :action_id :is_sandboxed :cache_hash
               :embedding_client :embedding_sdk_version :parameterized :transform_id :lens_id :lens_params
               :auth_method :tenant_id :is_impersonated :is_db_routed :parameters :embedding_hostname
               :embedding_path :user_agent :ip_address :sanitized_user_agent :embedding_route :metabase_version
               :embedding_client_identifier :sandbox_details :metabot_conversation_id :metabot_message_id
               :metabot_tool_call_id :metabot_rerun]}))

(mr/def ::query-execution
  "A QueryExecution as selected from the app DB: every column of `:query_execution`, plus `:row_count` added by the model's after-select hook."
  (mu/map-of
   query-execution-properties
   {:required         [:id]
    :optional         [:hash :started_at :running_time :result_rows :native :context :error :executor_id :card_id
                       :dashboard_id :pulse_id :database_id :cache_hit :action_id :is_sandboxed :cache_hash
                       :embedding_client :embedding_sdk_version :parameterized :transform_id :lens_id :lens_params
                       :auth_method :tenant_id :is_impersonated :is_db_routed :parameters :embedding_hostname
                       :embedding_path :user_agent :ip_address :sanitized_user_agent :embedding_route :metabase_version
                       :embedding_client_identifier :sandbox_details :metabot_conversation_id :metabot_message_id
                       :metabot_tool_call_id :metabot_rerun]
    :optional-not-nil [:row_count]}))

(def ^:private query-table-properties
  "The schema of each property of a QueryTable."
  {:id       ms/PositiveInt
   :card_id  ::lib.schema.id/card
   :table_id ::lib.schema.id/table
   :schema   :string
   :table    :string})

(mr/def ::query-table.update
  "A QueryTable by its `id` with the columns to change, each optional."
  (mu/map-of
   query-table-properties
   {:required [:id]
    :optional [:card_id :table_id :schema :table]}))

(mr/def ::query-table
  "A QueryTable as selected from the app DB: every column of `:query_table`."
  ::query-table.update)

(mr/def ::stored-result.dataset-query
  "The `:dataset_query` column of a StoredResult, decoded."
  :metabase.lib.util/query-like)

(mr/def ::stored-result.data-access-token
  "The `:data_access_token` column of a StoredResult, decoded."
  ::permissions.schema/data-access-token)

(mr/def ::stored-result.resolved-source-ids
  ::query-permissions.schema/resolved-source-ids)

(def ^:private stored-result-properties
  "The schema of each property of a StoredResult."
  {:id                  ms/PositiveInt
   :result_data         [:or bytes? :string]
   :creator_id          ::models.schema/creator-id
   :database_id         ::lib.schema.id/database
   :dataset_query       ::stored-result.dataset-query
   :data_access_token   ::stored-result.data-access-token
   :resolved_source_ids ::stored-result.resolved-source-ids
   :row_count           :int
   :created_at          ms/TemporalInstant
   :updated_at          ms/TemporalInstant})

(mr/def ::stored-result.update
  "A StoredResult by its `id` with the columns to change, each optional."
  (mu/map-of
   stored-result-properties
   {:required [:id]
    :optional [:result_data :creator_id :database_id :dataset_query :data_access_token :resolved_source_ids
               :row_count :created_at :updated_at]}))

(mr/def ::stored-result.create
  "What a caller gives to create a StoredResult: the columns of an update without the `:id`."
  (mu/map-of
   stored-result-properties
   {:optional [:result_data :creator_id :database_id :dataset_query :data_access_token :resolved_source_ids
               :row_count :created_at :updated_at]}))

(mr/def ::stored-result
  "A StoredResult as selected from the app DB: every column of `:stored_result`."
  ::stored-result.update)

(def ^:private stored-result-use-properties
  "The schema of each property of a StoredResultUse."
  {:id               ms/PositiveInt
   :stored_result_id ms/PositiveInt
   :exploration_id   ms/PositiveInt
   :created_at       ms/TemporalInstant
   :updated_at       ms/TemporalInstant
   :card_id          ::lib.schema.id/card})

(mr/def ::stored-result-use.update
  "A StoredResultUse by its `id` with the columns to change, each optional."
  (mu/map-of
   stored-result-use-properties
   {:required [:id]
    :optional [:stored_result_id :exploration_id :created_at :updated_at :card_id]}))

(mr/def ::stored-result-use.create
  "What a caller gives to create a StoredResultUse: the columns of an update without the `:id`, exactly one of `card_id`
  and `exploration_id`."
  (mu/map-of
   stored-result-use-properties
   {:optional [:stored_result_id :exploration_id :created_at :updated_at :card_id]}))

(mr/def ::stored-result-use
  "A StoredResultUse as selected from the app DB: every column of `:stored_result_use`."
  ::stored-result-use.update)

(defn- fix-model-display
  "The serialized `card` with the table display that an import gives a model, unless it is a list."
  [{card-type :type, :keys [display], :as card}]
  (cond-> card
    (and (contains? #{:model "model"} card-type) (not (contains? #{:list "list"} display))) (assoc :display :table)))

(defn result-metadata-derived?
  "Whether the result metadata of `card`, serialized or not, follows from its query and its overrides, so that an export
  leaves it out and an import derives it: `card` is a model with known overrides and a query that is not native. The
  query can be of any MBQL version, normalized or not."
  [{query :dataset_query, card-type :type, :keys [result_metadata_overrides]}]
  (and (= (keyword card-type) :model)
       (some? result_metadata_overrides)
       (not= (lib.util/normalized-query-type query) :native)
       (not= (some-> query :stages first :lib/type keyword) :mbql.stage/native)))

(defn- remove-derived-result-metadata [card]
  (cond-> card
    (result-metadata-derived? card) (dissoc :result_metadata)))

(mr/def ::external-card
  "A Card as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib-be.schema/external-registry}
   [:merge
    [:map {:closed true, :decode/normalize {:leave (comp remove-derived-result-metadata fix-model-display)}}]
    (mu/map-of
     (assoc properties
            :dimensions      ::lib-metric.schema/persisted-dimensions
            :result_metadata ::external-result-metadata)
     {:required [:name :dataset_query :creator_id :archived :enable_embedding :entity_id :archived_directly :display
                 :type :visualization_settings :parameters :parameter_mappings]
      :optional [:description :database_id :collection_id :public_uuid :made_public_by_id :embedding_params
                 :result_metadata :result_metadata_overrides :collection_position :dashboard_id :document_id
                 :embedding_type
                 :dimensions :dimension_mappings :curated_dimensions :serdes/meta]})]])

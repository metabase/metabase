(ns metabase.queries.schema
  (:require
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
   [metabase.models.schema :as models.schema]
   [metabase.parameters.schema :as parameters.schema]
   [metabase.permissions.schema :as permissions.schema]
   [metabase.queries.card-schema :as card-schema]
   [metabase.query-permissions.schema :as query-permissions.schema]
   [metabase.util.log :as log]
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
   [:visibility_type         {:optional true} [:maybe ::lib.schema.common/keyword]]
   [:lib/source_display_name {:optional true} [:maybe :string]]])

(mr/def ::card.row
  "Every column of a Card, with its default if it has one. The schemas of a Card select theirs from it and say which
  they require."
  [:map {:closed true}
   [:id                                        ::lib.schema.id/card]
   [:created_at                                [:maybe ms/TemporalInstant]]
   [:updated_at                                [:maybe [:or ms/TemporalInstant [:= :updated_at]]]]
   [:name                                      ::card.name]
   [:description                               [:maybe :string]]
   [:display                                   [:and {:default "table"} ::lib.schema.common/keyword]]
   [:dataset_query                             ::card.dataset-query]
   [:visualization_settings                    [:and {:default {}} ::card.visualization-settings]]
   [:creator_id                                ::lib.schema.id/user]
   [:database_id                               [:maybe ::lib.schema.id/database]]
   [:table_id                                  [:maybe ::lib.schema.id/table]]
   [:query_type                                [:maybe [:or :keyword :string]]]
   [:archived                                  [:boolean {:default false}]]
   [:collection_id                             [:maybe ::lib.schema.id/collection]]
   [:public_uuid                               [:maybe :string]]
   [:made_public_by_id                         [:maybe ::lib.schema.id/user]]
   [:enable_embedding                          [:boolean {:default false}]]
   [:embedding_params                          [:maybe ms/EmbeddingParams]]
   [:cache_ttl                                 [:maybe :int]]
   [:result_metadata                           [:maybe [:or
                                                        ::card.result-metadata
                                                        [:sequential ::card.result-metadata.model-override]]]]
   [:collection_position                       [:maybe [:or :int [:tuple [:enum :+ :-] [:= :collection_position] [:= 1]]]]]
   [:entity_id                                 ms/NanoIdString]
   [:parameters                                [:maybe {:default []} [:sequential ::card.parameter]]]
   [:parameter_mappings                        [:maybe {:default []} [:sequential ::card.parameter-mapping]]]
   [:metabase_version                          [:maybe :string]]
   [:type                                      [:and {:default "question"} ::lib.schema.metadata/card.type]]
   [:initially_published_at                    [:maybe ms/TemporalInstant]]
   [:cache_invalidated_at                      [:maybe ms/TemporalInstant]]
   [:last_used_at                              [:maybe ms/TemporalInstant]]
   [:view_count                                [:maybe :int]]
   [:archived_directly                         [:boolean {:default false}]]
   [:dataset_query_metrics_v2_migration_backup [:maybe :string]]
   [:source_card_id                            [:maybe ::lib.schema.id/card]]
   [:dashboard_id                              [:maybe ::lib.schema.id/dashboard]]
   [:card_schema                               [:int {:default card-schema/current-card-schema-version}]]
   [:document_id                               [:maybe ::lib.schema.id/document]]
   [:legacy_query                              [:maybe :string]]
   [:embedding_type                            [:maybe [:string {:decode/normalize lib.schema.common/normalize-string-key}]]]
   [:public_uuid_prefix                        [:maybe :string]]
   [:dimensions                                [:maybe [:sequential ::card.dimension]]]
   [:dimension_mappings                        [:maybe [:sequential ::card.dimension-mapping]]]
   [:curated_dimensions                        [:maybe [:sequential ::card.curated-dimension]]]
   [:metabot_conversation_id                   [:maybe :string]]
   [:metabot_chart_id                          [:maybe :string]]
   [:verified-result-metadata?                 :boolean]])

(mr/def ::card
  "Schema for an instance of a `:model/Card`: every column of `:report_card`, the `:persisted/*` columns some queries join in from `persisted_info`, and the keys some callers hydrate onto a
  Card before passing it here."
  [:merge
   [:require-only ::card.row [:id :collection_id]]
   [:map {:closed true}
    [:persisted/active            {:optional true} [:maybe :boolean]]
    [:persisted/definition        {:optional true} [:maybe :string]]
    [:persisted/query_hash        {:optional true} [:maybe :string]]
    [:persisted/state             {:optional true} [:maybe :string]]
    [:persisted/table_name        {:optional true} [:maybe :string]]
    [:dashboardcard_id            {:optional true} [:maybe ::lib.schema.id/dashcard]]
    [:collection                  {:optional true} [:maybe :metabase.collections.schema/collection-or-root]]
    [:creator                     {:optional true} [:maybe :metabase.users.schema/user]]
    [:dashboard                   {:optional true} [:maybe [:require-only [:ref :metabase.dashboards.schema/dashboard] [:id]]]]
    [:document                    {:optional true} [:maybe ::documents.schema/document]]
    [:last-edit-info              {:optional true} [:maybe
                                                    [:map {:closed true}
                                                     [:timestamp  [:maybe ms/TemporalInstant]]
                                                     [:id         [:maybe ms/PositiveInt]]
                                                     [:first_name [:maybe :string]]
                                                     [:last_name  [:maybe :string]]
                                                     [:email      [:maybe :string]]]]]
    [:moderation_reviews          {:optional true} [:sequential :metabase.content-verification.schema/moderation-review]]
    [:can_delete                  {:optional true} :boolean]
    [:can_manage_db               {:optional true} :boolean]
    [:can_restore                 {:optional true} :boolean]
    [:can_write                   {:optional true} :boolean]
    [:dashboard_count             {:optional true} :int]
    [:query_description           {:optional true} [:maybe :string]]
    [:parameter_usage_count       {:optional true} :int]
    [:average_query_time          {:optional true} [:maybe number?]]
    [:last_query_start            {:optional true} [:maybe ms/TemporalInstant]]
    [:based_on_upload             {:optional true} [:maybe ::lib.schema.id/table]]
    [:param_fields                {:optional true} [:maybe [:map-of :string [:sequential ::param-field]]]]
    [:is_remote_synced            {:optional true} :boolean]
    [:authority_level             {:optional true} [:maybe [:or :keyword :string]]]
    [:collection_name             {:optional true} [:maybe :string]]
    [:curated                     {:optional true} :boolean]
    [:collection_is_personal      {:optional true} :boolean]
    [:collection_authority_level  {:optional true} [:maybe [:or :keyword :string]]]
    [:collection_is_remote_synced {:optional true} [:maybe :boolean]]
    [:dashboard_name              {:optional true} [:maybe :string]]
    [:entity-coll-id              {:optional true} [:maybe ::lib.schema.id/collection]]
    [:moderated-status            {:optional true} [:maybe :string]]
    [:moderated_status            {:optional true} [:maybe :string]]
    [:location                    {:optional true} [:maybe :string]]
    [:dashboard_tab_id            {:optional true} [:maybe ms/PositiveInt]]
    [:in_library                  {:optional true} :boolean]
    [:persisted                   {:optional true} :boolean]
    [:query_average_duration      {:optional true} [:maybe number?]]
    [:download_perms              {:optional true} [:maybe [:enum :none :limited :full]]]
    [:in_dashboards               {:optional true} [:maybe [:sequential
                                                            [:map {:closed true}
                                                             [:id                ::lib.schema.id/dashboard]
                                                             [:name              :string]
                                                             [:collection_id     [:maybe ::lib.schema.id/collection]]
                                                             [:description       [:maybe :string]]
                                                             [:archived          :boolean]
                                                             [:enable_embedding  :boolean]]]]]]])

(mr/def ::card.partial
  "Any of the keys of a Card: one that is not saved yet, its pending changes, or a narrow select of it. Its query can be nil,
  as a public Dashboard has it for a dashcard without a Card."
  [:merge
   [:require-only ::card []]
   [:map {:closed true}
    [:dataset_query {:optional true} [:maybe ::card.dataset-query]]]])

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
  "One entry of the `:dimensions` column of a Card, decoded."
  ::lib-metric.schema/dimension)

(mr/def ::card.dimension-mapping
  "One entry of the `:dimension_mappings` column of a Card, decoded."
  ::lib-metric.schema/dimension-mapping)

(mr/def ::card.curated-dimension
  "One entry of the `:curated_dimensions` column of a Card, decoded."
  ::lib-metric.schema/curated-dimension)

(mr/def ::card.name
  ms/NonBlankString)

(mr/def ::card.update
  "What an update of a Card takes: its `:id` and the columns to change, each optional, plus `:verified-result-metadata?`
  consumed by the model's hooks."
  [:partial
   [:select-keys ::card.row
    [:id :created_at :updated_at :name :description :display :dataset_query :visualization_settings :creator_id
     :database_id :table_id :query_type :archived :collection_id :public_uuid :made_public_by_id :enable_embedding
     :embedding_params :cache_ttl :result_metadata :collection_position :entity_id :parameters :parameter_mappings
     :metabase_version :type :initially_published_at :cache_invalidated_at :last_used_at :view_count
     :archived_directly :dataset_query_metrics_v2_migration_backup :source_card_id :dashboard_id :card_schema
     :document_id :legacy_query :embedding_type :public_uuid_prefix :dimensions :dimension_mappings
     :curated_dimensions :metabot_conversation_id :metabot_chart_id :verified-result-metadata?]]
   [:id]
   [:verified-result-metadata?]])

(mr/def ::card.create
  "What a caller gives to create Cards: the columns of `::card.update`, and the `:id` of a Card a caller assigns."
  [:partial
   [:select-keys ::card.row
    [:created_at :updated_at :name :description :display :dataset_query :visualization_settings :creator_id
     :database_id :table_id :query_type :archived :collection_id :public_uuid :made_public_by_id :enable_embedding
     :embedding_params :cache_ttl :result_metadata :collection_position :entity_id :parameters :parameter_mappings
     :metabase_version :type :initially_published_at :cache_invalidated_at :last_used_at :view_count
     :archived_directly :dataset_query_metrics_v2_migration_backup :source_card_id :dashboard_id :card_schema
     :document_id :legacy_query :embedding_type :public_uuid_prefix :dimensions :dimension_mappings
     :curated_dimensions :metabot_conversation_id :metabot_chart_id :verified-result-metadata? :id]]
   []
   [:verified-result-metadata? :id]])

(mr/def ::card.revision
  "A Card as a Revision stores it: its tracked columns. A snapshot recorded before Metabase 50 holds `:dataset` in place of
  the `:type`, and any Card may hold an empty or a legacy query."
  [:partial
   {:decode/normalize (fn [snapshot]
                        (cond-> snapshot
                          (and (map? snapshot) (contains? snapshot :dataset))
                          (-> (dissoc :dataset)
                              (assoc :type (if (:dataset snapshot) :model :question)))))}
   [:select-keys ::card.row
    [:name :description :display :type :dataset_query :visualization_settings :parameters :parameter_mappings
     :cache_ttl :result_metadata :card_schema :collection_id :dashboard_id :database_id :table_id :query_type
     :source_card_id :archived :archived_directly :dataset_query_metrics_v2_migration_backup]]
   []])

(mr/def ::parameter-card.update
  "A ParameterCard by its `id` with the columns to change, each optional."
  [:map {:closed true}
   [:id                        ms/PositiveInt]
   [:updated_at                {:optional true} [:maybe ms/TemporalInstant]]
   [:created_at                {:optional true} [:maybe ms/TemporalInstant]]
   [:card_id                   {:optional true} [:maybe ::lib.schema.id/card]]
   [:parameterized_object_type {:optional true} [:maybe [:or :keyword :string]]]
   [:parameterized_object_id   {:optional true} [:maybe ms/PositiveInt]]
   [:parameter_id              {:optional true} [:maybe :string]]])

(mr/def ::parameter-card.create
  "What a caller gives to create a ParameterCard: the columns of an update without the `:id`."
  (mut/dissoc ::parameter-card.update :id))

(mr/def ::parameter-card
  "A ParameterCard as selected from the app DB: every column of `:parameter_card`."
  ::parameter-card.update)

(mr/def ::query.query
  "The `:query` column of a Query, decoded."
  [:ref ::lib-be.schema/maybe-legacy-or-internal-query])

(mr/def ::query
  "A Query as selected from the app DB: every column of `:query`."
  [:merge
   ::query.update
   [:map {:closed true}]])

(mr/def ::query.update
  "What an update (or insert) of a Query accepts: every column of `:query` except `id`, all optional."
  [:map {:closed true}
   [:query_hash             {:optional true} [:maybe [:or bytes? :string]]]
   [:average_execution_time {:optional true} [:maybe :int]]
   [:query                  {:optional true} [:maybe ::query.query]]])

(mr/def ::query-execution.lens-params
  "The `:lens_params` column of a QueryExecution, decoded."
  [:map {:closed true}
   [:join_step {:optional true} [:maybe :int]]])

(mr/def ::query-execution.sandbox-details
  "The `:sandbox_details` column of a QueryExecution, decoded: one entry per sandbox (row-level restriction) applied
  to the execution. Built by the enterprise sandboxing middleware."
  [:sequential [:ref ::lib.schema/sandboxing.details.entry]])

(mr/def ::query-execution.update
  "A QueryExecution by its `id` with the columns to change, each optional."
  [:map {:closed true}
   [:id                          ms/PositiveInt]
   [:hash                        {:optional true} [:maybe [:or bytes? :string]]]
   [:started_at                  {:optional true} [:maybe ms/TemporalInstant]]
   [:running_time                {:optional true} [:maybe :int]]
   [:result_rows                 {:optional true} [:maybe :int]]
   [:native                      {:optional true} [:maybe :boolean]]
   [:context                     {:optional true} [:maybe [:or :keyword :string]]]
   [:error                       {:optional true} [:maybe :string]]
   [:executor_id                 {:optional true} [:maybe ::lib.schema.id/user]]
   [:card_id                     {:optional true} [:maybe ::lib.schema.id/card]]
   [:dashboard_id                {:optional true} [:maybe ::lib.schema.id/dashboard]]
   [:pulse_id                    {:optional true} [:maybe ::lib.schema.id/pulse]]
   [:database_id                 {:optional true} [:maybe ::lib.schema.id/database]]
   [:cache_hit                   {:optional true} [:maybe :boolean]]
   [:action_id                   {:optional true} [:maybe ::lib.schema.id/action]]
   [:is_sandboxed                {:optional true} [:maybe :boolean]]
   [:cache_hash                  {:optional true} [:maybe [:or bytes? :string]]]
   [:embedding_client            {:optional true} [:maybe :string]]
   [:embedding_sdk_version       {:optional true} [:maybe :string]]
   [:parameterized               {:optional true} [:maybe :boolean]]
   [:transform_id                {:optional true} [:maybe ::lib.schema.id/transform]]
   [:lens_id                     {:optional true} [:maybe :string]]
   [:lens_params                 {:optional true} [:maybe ::query-execution.lens-params]]
   [:auth_method                 {:optional true} [:maybe [:or :keyword :string]]]
   [:tenant_id                   {:optional true} [:maybe ms/PositiveInt]]
   [:is_impersonated             {:optional true} [:maybe :boolean]]
   [:is_db_routed                {:optional true} [:maybe :boolean]]
   [:parameters                  {:optional true} [:maybe :string]]
   [:embedding_hostname          {:optional true} [:maybe :string]]
   [:embedding_path              {:optional true} [:maybe :string]]
   [:user_agent                  {:optional true} [:maybe :string]]
   [:ip_address                  {:optional true} [:maybe :string]]
   [:sanitized_user_agent        {:optional true} [:maybe :string]]
   [:embedding_route             {:optional true} [:maybe :string]]
   [:metabase_version            {:optional true} [:maybe :string]]
   [:embedding_client_identifier {:optional true} [:maybe :string]]
   [:sandbox_details             {:optional true} [:maybe ::query-execution.sandbox-details]]
   [:metabot_conversation_id     {:optional true} [:maybe :string]]
   [:metabot_message_id          {:optional true} [:maybe ms/PositiveInt]]
   [:metabot_tool_call_id        {:optional true} [:maybe :string]]
   [:metabot_rerun               {:optional true} [:maybe :boolean]]])

(mr/def ::query-execution.create
  "What a caller gives to create a QueryExecution: the columns of an update without the `:id`."
  (mut/dissoc ::query-execution.update :id))

(mr/def ::query-execution
  "A QueryExecution as selected from the app DB: every column of `:query_execution`, plus `:row_count` added by the model's after-select hook."
  [:merge
   ::query-execution.update
   [:map {:closed true}
    [:row_count {:optional true} :int]]])

(mr/def ::query-table.update
  "A QueryTable by its `id` with the columns to change, each optional."
  [:map {:closed true}
   [:id       ms/PositiveInt]
   [:card_id  {:optional true} [:maybe ::lib.schema.id/card]]
   [:table_id {:optional true} [:maybe ::lib.schema.id/table]]
   [:schema   {:optional true} [:maybe :string]]
   [:table    {:optional true} [:maybe :string]]])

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

(mr/def ::stored-result.update
  "A StoredResult by its `id` with the columns to change, each optional."
  [:map {:closed true}
   [:id                  ms/PositiveInt]
   [:result_data         {:optional true} [:maybe [:or bytes? :string]]]
   [:creator_id          {:optional true} [:maybe ::lib.schema.id/user]]
   [:database_id         {:optional true} [:maybe ::lib.schema.id/database]]
   [:dataset_query       {:optional true} [:maybe ::stored-result.dataset-query]]
   [:data_access_token   {:optional true} [:maybe ::stored-result.data-access-token]]
   [:resolved_source_ids {:optional true} [:maybe ::stored-result.resolved-source-ids]]
   [:row_count           {:optional true} [:maybe :int]]
   [:created_at          {:optional true} [:maybe ms/TemporalInstant]]
   [:updated_at          {:optional true} [:maybe ms/TemporalInstant]]])

(mr/def ::stored-result.create
  "What a caller gives to create a StoredResult: the columns of an update without the `:id`."
  (mut/dissoc ::stored-result.update :id))

(mr/def ::stored-result
  "A StoredResult as selected from the app DB: every column of `:stored_result`."
  ::stored-result.update)

(mr/def ::stored-result-use.update
  "A StoredResultUse by its `id` with the columns to change, each optional."
  [:map {:closed true}
   [:id               ms/PositiveInt]
   [:stored_result_id {:optional true} [:maybe ms/PositiveInt]]
   [:exploration_id   {:optional true} [:maybe ms/PositiveInt]]
   [:created_at       {:optional true} [:maybe ms/TemporalInstant]]
   [:updated_at       {:optional true} [:maybe ms/TemporalInstant]]
   [:card_id          {:optional true} [:maybe ::lib.schema.id/card]]])

(mr/def ::stored-result-use.create
  "What a caller gives to create a StoredResultUse: the columns of an update without the `:id`, exactly one of `card_id`
  and `exploration_id`."
  (mut/dissoc ::stored-result-use.update :id))

(mr/def ::stored-result-use
  "A StoredResultUse as selected from the app DB: every column of `:stored_result_use`."
  ::stored-result-use.update)

(mr/def ::external-card
  "A Card as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib-be.schema/external-registry}
   [:merge
    [:require-only
     [:select-keys ::card.row [:archived :archived_directly :collection_position :description :display
                               :embedding_params :enable_embedding :embedding_type :entity_id :public_uuid :type :name
                               :card_schema :result_metadata :database_id :collection_id :dimensions :creator_id
                               :dataset_query :dimension_mappings :curated_dimensions :parameter_mappings
                               :visualization_settings :parameters :dashboard_id :made_public_by_id :document_id]]
     [:entity_id :name :type :display :dataset_query :visualization_settings :parameters
      :parameter_mappings :card_schema :creator_id :archived :archived_directly :enable_embedding]]
    [:map {:closed true}
     [:serdes/meta {:optional true} ::models.schema/external-meta]]]])

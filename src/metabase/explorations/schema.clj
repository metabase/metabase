(ns metabase.explorations.schema
  "Malli schemas for the explorations module."
  (:require
   [metabase.interestingness.chart.types :as chart.types]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.expression :as lib.schema.expression]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.visualization :as lib.schema.visualization]
   [metabase.metrics.core :as metrics]
   [metabase.query-permissions.core :as query-perms]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(def ^:private exploration-properties
  "The schema of each property of an Exploration."
  {:id                  ms/PositiveInt
   :name                :string
   :description         :string
   :creator_id          ::lib.schema.id/user
   :collection_id       ::lib.schema.id/collection
   :archived            :boolean
   :archived_directly   :boolean
   :collection_position :int
   :entity_id           ms/NanoIdString
   :created_at          ms/TemporalInstant
   :updated_at          ms/TemporalInstant})

(mr/def ::exploration.update
  "An Exploration by its `id` with the columns to change, each optional."
  (mu/map-of
   exploration-properties
   {:required [:id]
    :optional [:name :description :creator_id :collection_id :archived :archived_directly :collection_position
               :entity_id :created_at :updated_at]}))

(mr/def ::exploration.create
  "What a caller gives to create an Exploration: the columns of an update without the `:id`."
  (mu/map-of
   exploration-properties
   {:optional [:name :description :creator_id :collection_id :archived :archived_directly :collection_position
               :entity_id :created_at :updated_at]}))

(mr/def ::exploration
  "An Exploration as selected from the app DB: every column of `:exploration`."
  ::exploration.update)

(mr/def ::exploration.revision
  "An Exploration as a Revision stores it: its tracked columns."
  (mu/map-of
   exploration-properties
   {:optional [:name :description :collection_id :archived]}))

(mr/def ::exploration-block.metric.explore-filter
  "One entry of a block metric selection's `:explore_filters` vector, decoded."
  [:multi {:dispatch :operator}
   ["=" [:map {:closed true}
         [:operator       [:= "="]]
         [:field_ref      [:ref :metabase.lib.schema.parameter/dimension.target]]
         [:value          [:maybe [:or :string number? :boolean]]]
         [:display_value  ms/NonBlankString]
         [:dimension_name {:optional true} [:maybe :string]]]]
   ["between" [:map {:closed true}
               [:operator       [:= "between"]]
               [:field_ref      [:ref :metabase.lib.schema.parameter/dimension.target]]
               [:values         [:tuple [:maybe [:or :string number? :boolean]]
                                 [:maybe [:or :string number? :boolean]]]]
               [:display_value  ms/NonBlankString]
               [:dimension_name {:optional true} [:maybe :string]]]]])

(mr/def ::exploration-block.metric
  "One entry of the `:metrics` column of an ExplorationBlock, decoded."
  [:map {:closed true}
   [:card_id ms/PositiveInt]
   [:dimension_mappings {:optional true} [:maybe [:sequential ::metrics/dimension-mapping]]]
   [:explore_filters    {:optional true} [:maybe [:sequential ::exploration-block.metric.explore-filter]]]])

(mr/def ::exploration-block.dimension
  "One entry of the `:dimensions` column of an ExplorationBlock, decoded."
  [:map {:closed true}
   [:dimension-id   ms/UUIDString]
   [:display-name   {:optional true} [:maybe :string]]
   [:effective-type {:optional true} [:maybe :string]]
   [:semantic-type  {:optional true} [:maybe :string]]])

(def ^:private exploration-block-properties
  "The schema of each property of an ExplorationBlock."
  {:id                    ms/PositiveInt
   :exploration_thread_id ms/PositiveInt
   :metrics               [:sequential ::exploration-block.metric]
   :dimensions            [:sequential ::exploration-block.dimension]
   :position              :int
   :created_at            ms/TemporalInstant
   :updated_at            ms/TemporalInstant})

(mr/def ::exploration-block.update
  "An ExplorationBlock by its `id` with the columns to change, each optional."
  (mu/map-of
   exploration-block-properties
   {:required [:id]
    :optional [:exploration_thread_id :metrics :dimensions :position :created_at :updated_at]}))

(mr/def ::exploration-block.create
  "What a caller gives to create an ExplorationBlock: the columns of an update without the `:id`."
  (mu/map-of
   exploration-block-properties
   {:optional [:exploration_thread_id :metrics :dimensions :position :created_at :updated_at]}))

(mr/def ::exploration-block
  "An ExplorationBlock as selected from the app DB: every column of `:exploration_block`."
  ::exploration-block.update)

(def ^:private exploration-page-properties
  "The schema of each property of an ExplorationPage."
  {:id                   ms/PositiveInt
   :entity_id            ms/NanoIdString
   :exploration_block_id ms/PositiveInt
   :card_id              ::lib.schema.id/card
   :dimension_id         :string
   :query_type           [:or :keyword :string]
   :position             :int
   :starred              :boolean
   :hidden               :boolean
   :created_at           ms/TemporalInstant
   :updated_at           ms/TemporalInstant})

(mr/def ::exploration-page.update
  "An ExplorationPage by its `id` with the columns to change, each optional."
  (mu/map-of
   exploration-page-properties
   {:required [:id]
    :optional [:entity_id :exploration_block_id :card_id :dimension_id :query_type :position :starred :hidden
               :created_at :updated_at]}))

(mr/def ::exploration-page.create
  "What a caller gives to create an ExplorationPage: the columns of an update without the `:id`."
  (mu/map-of
   exploration-page-properties
   {:optional [:entity_id :exploration_block_id :card_id :dimension_id :query_type :position :starred :hidden
               :created_at :updated_at]}))

(mr/def ::exploration-page
  "An ExplorationPage as selected from the app DB: every column of `:exploration_page`."
  ::exploration-page.update)

(mr/def ::exploration-query.visualization-settings
  "The `:visualization_settings` column of an ExplorationQuery, decoded."
  ::lib.schema.visualization/visualization-settings)

(mr/def ::exploration-query.dataset-query
  "The `:dataset_query` column of an ExplorationQuery, decoded."
  ::lib.schema/query)

(mr/def ::exploration-query.params
  "The `:params` column of an ExplorationQuery, decoded. `:default_filter` is the default of the starting Table's
  required filter, when it was added to the `:dataset_query`."
  [:map {:closed true}
   [:segment_id     {:optional true} [:maybe ms/PositiveInt]]
   [:k              {:optional true} [:maybe :int]]
   [:value_index    {:optional true} [:maybe nat-int?]]
   [:default_filter {:optional true} ::lib.schema.expression/boolean]])

(mr/def ::exploration-query.data-access-token
  "The `:data_access_token` column of an ExplorationQuery, decoded."
  ::exploration-thread.data-access-token)

(mr/def ::exploration-query.resolved-source-ids
  "The `:resolved_source_ids` column of an ExplorationQuery, decoded."
  ::exploration-thread.resolved-source-ids)

(mr/def ::exploration-query.update.stamped-together
  "An ExplorationQuery update with its `dataset_query`, `data_access_token` and `resolved_source_ids` all or none."
  [:fn {:error/message "dataset_query, data_access_token and resolved_source_ids go together or not at all"}
   (fn [changes]
     (let [ks [:dataset_query :data_access_token :resolved_source_ids]]
       (or (not-any? #(contains? changes %) ks)
           (every? #(contains? changes %) ks))))])

(mr/def ::exploration-query-result.chart-stats
  "The `:chart_stats` column of an ExplorationQueryResult, decoded."
  ::chart.types/chart-stats)

(def ^:private exploration-query-result-properties
  "The schema of each property of an ExplorationQueryResult."
  {:id                               ms/PositiveInt
   :exploration_query_id             ms/PositiveInt
   :stored_result_id                 ms/PositiveInt
   :created_at                       ms/TemporalInstant
   :interestingness_score            number?
   :contextual_interestingness_score number?
   :chart_stats                      ::exploration-query-result.chart-stats
   :metric_description               :string
   :chart_description                :string})

(mr/def ::exploration-query-result.update
  "An ExplorationQueryResult by its `id` with the columns to change, each optional."
  (mu/map-of
   exploration-query-result-properties
   {:required [:id]
    :optional [:exploration_query_id :stored_result_id :created_at :interestingness_score
               :contextual_interestingness_score :chart_stats :metric_description :chart_description]}))

(mr/def ::exploration-query-result.create
  "What a caller gives to create an ExplorationQueryResult: the columns of an update without the `:id`."
  (mu/map-of
   exploration-query-result-properties
   {:optional [:exploration_query_id :stored_result_id :created_at :interestingness_score
               :contextual_interestingness_score :chart_stats :metric_description :chart_description]}))

(mr/def ::exploration-query-result
  "An ExplorationQueryResult as selected from the app DB: every column of `:exploration_query_result`."
  ::exploration-query-result.update)

(mr/def ::exploration-thread.query-plan-transcript.plan-item
  "One entry of the `:plan` a query planner emits."
  [:map {:closed true}
   [:block_id     ms/PositiveInt]
   [:metric_id    ms/PositiveInt]
   [:dimension_id ms/UUIDString]
   [:variant      :string]
   [:params       {:optional true} [:map {:closed true}
                                    [:segment_id {:optional true} ms/PositiveInt]
                                    [:k          {:optional true} :int]]]
   [:rationale    {:optional true} [:maybe :string]]])

(mr/def ::exploration-thread.query-plan-transcript.planner-notes
  "The planner-implementation-specific `:transcript` a query planner emits (see
  `metabase.explorations.query-plan.planner/plan!`); shape is per-implementation, only `:mechanical` exists today."
  [:or
   [:map {:closed true}
    [:reason   :string]
    [:n-blocks :int]]
   [:map {:closed true}
    [:strategy :string]
    [:n-items  :int]
    [:n-blocks :int]]])

(mr/def ::exploration-thread.query-plan-transcript.body
  "The `:transcript` entry of a query-plan transcript, decoded."
  [:map {:closed true}
   [:outcome      {:optional true} [:maybe [:enum :ok :failed :skip-not-applicable]]]
   [:rationale    {:optional true} [:maybe :string]]
   [:plan         {:optional true} [:maybe [:sequential ::exploration-thread.query-plan-transcript.plan-item]]]
   [:final-errors {:optional true} [:maybe [:sequential :string]]]
   [:planner-notes {:optional true} [:maybe ::exploration-thread.query-plan-transcript.planner-notes]]])

(mr/def ::exploration-thread.query-plan-transcript
  "The `:query_plan_transcript` column of an ExplorationThread, decoded."
  [:map {:closed true}
   [:generated-at {:optional true} [:maybe :string]]
   [:thread-id    {:optional true} [:maybe ms/PositiveInt]]
   [:planner      {:optional true} [:maybe :keyword]]
   [:outcome      {:optional true} [:maybe [:enum :ok :skip-empty :failed :error]]]
   [:rows-count   {:optional true} [:maybe :int]]
   [:note         {:optional true} [:maybe :keyword]]
   [:error        {:optional true} [:maybe :string]]
   [:transcript   {:optional true} [:maybe ::exploration-thread.query-plan-transcript.body]]])

(def ^:private DataAccessToken
  "A digested effective-data-access token: sandbox/impersonation/routing fingerprints, keyed by table or database
  id."
  [:map {:closed true}
   [:sandbox       {:optional true} [:map-of ::lib.schema.id/table :string]]
   [:impersonation {:optional true} [:map-of ::lib.schema.id/database :string]]
   [:routing       {:optional true} [:map-of ::lib.schema.id/database :string]]])

(mr/def ::exploration-thread.data-access-token
  "The `:data_access_token` column of an ExplorationThread, decoded."
  DataAccessToken)

(mr/def ::exploration-thread.resolved-source-ids
  "The `:resolved_source_ids` column of an ExplorationThread, decoded."
  query-perms/ResolvedSourceIds)

(def ^:private exploration-thread-properties
  "The schema of each property of an ExplorationThread."
  {:id                    ms/PositiveInt
   :exploration_id        ms/PositiveInt
   :name                  :string
   :prompt                :string
   :position              :int
   :source_page_id        ms/PositiveInt
   :started_at            ms/TemporalInstant
   :entity_id             ms/NanoIdString
   :created_at            ms/TemporalInstant
   :updated_at            ms/TemporalInstant
   :completed_at          ms/TemporalInstant
   :analysis_started_at   ms/TemporalInstant
   :query_plan_started_at ms/TemporalInstant
   :query_plan_transcript ::exploration-thread.query-plan-transcript
   :canceled_at           ms/TemporalInstant
   :data_access_token     ::exploration-thread.data-access-token
   :resolved_source_ids   ::exploration-thread.resolved-source-ids})

(mr/def ::exploration-thread.update
  "An ExplorationThread by its `id` with the columns to change, each optional."
  (mu/map-of
   exploration-thread-properties
   {:required [:id]
    :optional [:exploration_id :name :prompt :position :source_page_id :started_at :entity_id :created_at
               :updated_at :completed_at :analysis_started_at :query_plan_started_at :query_plan_transcript
               :canceled_at :data_access_token :resolved_source_ids]}))

(mr/def ::exploration-thread.create
  "What a caller gives to create an ExplorationThread: the columns of an update without the `:id`."
  (mu/map-of
   exploration-thread-properties
   {:optional [:exploration_id :name :prompt :position :source_page_id :started_at :entity_id :created_at
               :updated_at :completed_at :analysis_started_at :query_plan_started_at :query_plan_transcript
               :canceled_at :data_access_token :resolved_source_ids]}))

(mr/def ::exploration-thread
  "An ExplorationThread as selected from the app DB: every column of `:exploration_thread`."
  ::exploration-thread.update)

(def ^:private exploration-query-properties
  "The schema of each property of an ExplorationQuery."
  {:id                     ms/PositiveInt
   :exploration_thread_id  ms/PositiveInt
   :page_id                ms/PositiveInt
   :name                   :string
   :card_id                ::lib.schema.id/card
   :database_id            ::lib.schema.id/database
   :segment_id             ::lib.schema.id/segment
   :dimension_id           :string
   :query_type             [:or :keyword :string]
   :display                [:or :keyword :string]
   :visualization_settings ::exploration-query.visualization-settings
   :dataset_query          ::exploration-query.dataset-query
   :params                 ::exploration-query.params
   :position               :int
   :status                 [:or :keyword :string]
   :error_message          :string
   :started_at             ms/TemporalInstant
   :finished_at            ms/TemporalInstant
   :entity_id              ms/NanoIdString
   :created_at             ms/TemporalInstant
   :updated_at             ms/TemporalInstant
   :data_access_token      ::exploration-query.data-access-token
   :resolved_source_ids    ::exploration-query.resolved-source-ids})

(mr/def ::exploration-query.update
  "An ExplorationQuery by its `id` with the columns to change, each optional."
  (mu/map-of
   exploration-query-properties
   {:required [:id]
    :optional [:exploration_thread_id :page_id :name :card_id :database_id :segment_id :dimension_id :query_type
               :display :visualization_settings :dataset_query :params :position :status :error_message
               :started_at :finished_at :entity_id :created_at :updated_at :data_access_token :resolved_source_ids]}))

(mr/def ::exploration-query.create
  "What a caller gives to create an ExplorationQuery: the columns of an update without the `:id`."
  (mu/map-of
   exploration-query-properties
   {:optional [:exploration_thread_id :page_id :name :card_id :database_id :segment_id :dimension_id :query_type
               :display :visualization_settings :dataset_query :params :position :status :error_message
               :started_at :finished_at :entity_id :created_at :updated_at :data_access_token :resolved_source_ids]}))

(mr/def ::exploration-query
  "An ExplorationQuery as selected from the app DB: every column of `:exploration_query`."
  ::exploration-query.update)

(def ^:private exploration-thread-timeline-properties
  "The schema of each property of an ExplorationThreadTimeline."
  {:id                    ms/PositiveInt
   :exploration_thread_id ms/PositiveInt
   :timeline_id           ms/PositiveInt
   :position              :int
   :created_at            ms/TemporalInstant
   :updated_at            ms/TemporalInstant})

(mr/def ::exploration-thread-timeline.update
  "An ExplorationThreadTimeline by its `id` with the columns to change, each optional."
  (mu/map-of
   exploration-thread-timeline-properties
   {:required [:id]
    :optional [:exploration_thread_id :timeline_id :position :created_at :updated_at]}))

(mr/def ::exploration-thread-timeline.create
  "What a caller gives to create an ExplorationThreadTimeline: the columns of an update without the `:id`."
  (mu/map-of
   exploration-thread-timeline-properties
   {:optional [:exploration_thread_id :timeline_id :position :created_at :updated_at]}))

(mr/def ::exploration-thread-timeline
  "An ExplorationThreadTimeline as selected from the app DB: every column of `:exploration_thread_timeline`."
  ::exploration-thread-timeline.update)

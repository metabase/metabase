(ns metabase.dashboards.schema
  (:require
   [metabase.actions.schema]
   [metabase.collections.schema]
   [metabase.content-verification.schema]
   [metabase.lib-be.schema :as lib-be.schema]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.parameter :as lib.schema.parameter]
   [metabase.lib.schema.visualization :as lib.schema.visualization]
   [metabase.models.schema :as models.schema]
   [metabase.parameters.schema :as parameters.schema]
   [metabase.queries.schema :as queries.schema]
   [metabase.timeline.schema]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::parameters
  [:sequential
   ;; the same as the normal parameters schema, but type is optional here.
   [:merge
    ::parameters.schema/parameter
    [:map
     [:type {:optional true} [:ref ::lib.schema.parameter/type]]]]])

(mr/def ::dashboard.name
  ms/NonBlankString)

(mr/def ::dashboard.width
  [:enum "fixed" "full"])

(mr/def ::dashboard-card.size
  ms/PositiveInt)

(mr/def ::dashboard-card.position
  ms/IntGreaterThanOrEqualToZero)

(mr/def ::dashboard-card-series.position
  ms/IntGreaterThanOrEqualToZero)

(mr/def ::dashboard-tab.name
  ms/NonBlankString)

(mr/def ::dashboard-tab.position
  ms/IntGreaterThanOrEqualToZero)

(mr/def ::dashboard.parameter
  "One entry of the `:parameters` column of a Dashboard, decoded."
  ::parameters.schema/parameter)

(def ^:private dashboard-properties
  "The schema of each property of a Dashboard, with the keys that hydration and serialization add."
  {:id                         ::lib.schema.id/dashboard
   :created_at                 ms/TemporalInstant
   :updated_at                 ms/TemporalInstant
   :name                       ::dashboard.name
   :description                :string
   :creator_id                 ::models.schema/creator-id
   :parameters                 [:sequential {:default []} ::dashboard.parameter]
   :points_of_interest         :string
   :caveats                    :string
   :show_in_getting_started    [:boolean {:default false}]
   :public_uuid                :string
   :made_public_by_id          ::lib.schema.id/user
   :enable_embedding           [:boolean {:default false}]
   :embedding_params           ms/EmbeddingParams
   :archived                   [:boolean {:default false}]
   :position                   :int
   :collection_id              ::lib.schema.id/collection
   :collection_position        :int
   :cache_ttl                  :int
   :entity_id                  ms/NanoIdString
   :auto_apply_filters         [:boolean {:default true}]
   :width                      [:schema {:default "fixed"} ::dashboard.width]
   :initially_published_at     ms/TemporalInstant
   :view_count                 :int
   :archived_directly          [:boolean {:default false}]
   :last_viewed_at             ms/TemporalInstant
   :embedding_type             [:string {:decode/normalize lib.schema.common/normalize-string-key}]
   :public_uuid_prefix         :string
   :moderation_status          [:or :keyword :string]
   :resolved-params            [:map-of ms/NonBlankString ::parameters.schema/resolved-parameter]
   :dashcards                  [:sequential [:ref ::dashboard-card]]
   :tabs                       [:sequential ::dashboard-tab]
   :collection_authority_level [:or :keyword :string]
   :can_write                  :boolean
   :can_restore                :boolean
   :can_delete                 :boolean
   :can_set_cache_policy       :boolean
   :param_fields               [:map-of :string [:sequential ::queries.schema/param-field]]
   :is_remote_synced           :boolean
   :moderation_reviews         [:sequential :metabase.content-verification.schema/moderation-review]
   :collection                 :metabase.collections.schema/collection-or-root
   :last_used_param_values     [:map-of :string [:maybe :metabase.users.schema/user-parameter-value.value]]
   :creator                    :metabase.users.schema/user
   :last-edit-info             [:map {:closed true}
                                [:timestamp  [:maybe ms/TemporalInstant]]
                                [:id         [:maybe ms/PositiveInt]]
                                [:first_name [:maybe :string]]
                                [:last_name  [:maybe :string]]
                                [:email      [:maybe :string]]]
   :serdes/meta                ::models.schema/external-meta})

(mr/def ::dashboard
  "A Dashboard as selected from the app DB: every column of `:report_dashboard` (see `::dashboard.update`) plus
  `:id` and the keys some callers hydrate onto it."
  (mu/map-of
   dashboard-properties
   {:required         [:id]
    :optional         [:created_at :updated_at :description :creator_id :parameters :points_of_interest :caveats
                       :show_in_getting_started :public_uuid :made_public_by_id :enable_embedding :embedding_params
                       :archived :position :collection_id :collection_position :cache_ttl :entity_id
                       :initially_published_at :view_count :archived_directly :last_viewed_at :embedding_type
                       :public_uuid_prefix :moderation_status :resolved-params :dashcards :tabs
                       :collection_authority_level :param_fields :collection :last_used_param_values :creator
                       :last-edit-info]
    :optional-not-nil [:name :auto_apply_filters :width :can_write :can_restore :can_delete :can_set_cache_policy
                       :is_remote_synced :moderation_reviews]}))

(mr/def ::dashboard.update
  "What an update of a Dashboard takes: its `:id` and every other column of `:report_dashboard`, all optional."
  (mu/map-of
   dashboard-properties
   {:required         [:id]
    :optional         [:created_at :updated_at :description :creator_id :parameters :points_of_interest :caveats
                       :show_in_getting_started :public_uuid :made_public_by_id :enable_embedding :embedding_params
                       :archived :position :collection_id :collection_position :cache_ttl :entity_id
                       :initially_published_at :view_count :archived_directly :last_viewed_at :embedding_type
                       :public_uuid_prefix]
    :optional-not-nil [:name :auto_apply_filters :width]}))

(mr/def ::dashboard.create
  "What creating a Dashboard takes: the columns of an update without the `:id` and the columns that follow from the others,
  as the public uuid prefix, and the name."
  (mu/map-of
   dashboard-properties
   {:required         [:name]
    :optional         [:description :creator_id :parameters :points_of_interest :caveats :show_in_getting_started
                       :public_uuid :made_public_by_id :enable_embedding :embedding_params :archived :position
                       :collection_id :collection_position :cache_ttl :entity_id :archived_directly :embedding_type]
    :optional-not-nil [:auto_apply_filters :width]}))

(mr/def ::dashboard-card.parameter-mapping
  "One entry of the `:parameter_mappings` column of a DashboardCard, decoded."
  ::parameters.schema/parameter-mapping)

(mr/def ::dashboard-card.visualization-settings
  "The `:visualization_settings` column of a DashboardCard, decoded."
  ::lib.schema.visualization/visualization-settings)

(def ^:private dashboard-card-properties
  "The schema of each property of a DashboardCard, with the keys that hydration and serialization add."
  {:id                         ::lib.schema.id/dashcard
   :created_at                 ms/TemporalInstant
   :updated_at                 ms/TemporalInstant
   :size_x                     ::dashboard-card.size
   :size_y                     ::dashboard-card.size
   :row                        ::dashboard-card.position
   :col                        ::dashboard-card.position
   :card_id                    ::lib.schema.id/card
   :dashboard_id               ::lib.schema.id/dashboard
   :parameter_mappings         [:sequential {:default []} ::dashboard-card.parameter-mapping]
   :visualization_settings     [:schema {:default {}} ::dashboard-card.visualization-settings]
   :entity_id                  ms/NanoIdString
   :action_id                  ::lib.schema.id/action
   :dashboard_tab_id           ::lib.schema.id/dashboard-tab
   :inline_parameters          [:sequential {:default []} :string]
   :collection_authority_level [:or :keyword :string]
   :card                       [:ref ::queries.schema/card]
   :series                     [:sequential [:ref ::queries.schema/card]]
   ;; hydrated onto public and embedded dashcards only
   :timeline_events            [:sequential [:ref :metabase.timeline.schema/timeline-event]]
   :action                     [:merge
                                :metabase.actions.schema/action
                                [:map {:closed true}
                                 [:database_enabled_actions {:optional true} :boolean]]]
   :serdes/meta                ::models.schema/external-meta})

(mr/def ::dashboard-card
  "A DashboardCard as selected from the app DB: every column of `:report_dashboardcard`, plus the keys some callers
  hydrate onto it."
  (mu/map-of
   dashboard-card-properties
   {:required [:id]
    :optional [:created_at :updated_at :size_x :size_y :row :col :card_id :dashboard_id :parameter_mappings
               :visualization_settings :entity_id :action_id :dashboard_tab_id :inline_parameters
               :collection_authority_level :card :series :timeline_events :action]}))

(mr/def ::dashboard-card.update
  "What an update of a DashboardCard accepts: its `:id` and every other column of `:report_dashboardcard`, all optional."
  (mu/map-of
   dashboard-card-properties
   {:required [:id]
    :optional [:created_at :updated_at :size_x :size_y :row :col :card_id :dashboard_id :parameter_mappings
               :visualization_settings :entity_id :action_id :dashboard_tab_id :inline_parameters]}))

(mr/def ::dashboard-card-series
  "A DashboardCardSeries as selected from the app DB: every column of `:dashboardcard_series`."
  ::dashboard-card-series.update)

(def ^:private dashboard-card-series-properties
  "The schema of each property of a DashboardCardSeries, with the keys that hydration and serialization add."
  {:id               ms/PositiveInt
   :dashboardcard_id ::lib.schema.id/dashcard
   :card_id          ::lib.schema.id/card
   :position         ::dashboard-card-series.position
   :serdes/meta      ::models.schema/external-meta})

(mr/def ::dashboard-card-series.update
  "What an update of a DashboardCardSeries takes: its `:id` and every other column of `:dashboardcard_series`, all optional."
  (mu/map-of
   dashboard-card-series-properties
   {:required         [:id]
    :optional         [:dashboardcard_id :card_id]
    :optional-not-nil [:position]}))

(mr/def ::dashboard-card-series.create
  "What creating a DashboardCardSeries takes: the columns of an update without the `:id`, and the DashboardCard, Card and
  position."
  (mu/map-of
   dashboard-card-series-properties
   {:required [:dashboardcard_id :card_id :position]}))

(mr/def ::dashboard-tab
  "A DashboardTab as selected from the app DB: every column of `:dashboard_tab`."
  ::dashboard-tab.update)

(def ^:private dashboard-tab-properties
  "The schema of each property of a DashboardTab, with the keys that hydration and serialization add."
  {:id           ms/PositiveInt
   :dashboard_id ::lib.schema.id/dashboard
   :name         ::dashboard-tab.name
   :position     ::dashboard-tab.position
   :entity_id    ms/NanoIdString
   :created_at   ms/TemporalInstant
   :updated_at   ms/TemporalInstant
   :serdes/meta  ::models.schema/external-meta})

(mr/def ::dashboard-tab.update
  "What an update of a DashboardTab takes: its `:id` and every other column of `:dashboard_tab`, all optional."
  (mu/map-of
   dashboard-tab-properties
   {:required         [:id]
    :optional         [:dashboard_id :entity_id :created_at :updated_at]
    :optional-not-nil [:name :position]}))

(mr/def ::dashcard.revision
  "A DashboardCard as a Revision stores it among the cards of a Dashboard: its tracked columns, its `:id` and the ids of
  the Cards of its series, which an older snapshot may lack."
  [:schema
   {:decode/normalize (fn [dashcard]
                        (cond-> dashcard
                          (map? dashcard) (update :series #(or % []))))}
   [:merge
    [:select-keys ::dashboard-card.update
     [:card_id :action_id :dashboard_id :dashboard_tab_id :row :col :size_x :size_y :parameter_mappings
      :inline_parameters :visualization_settings]]
    [:map {:closed true}
     [:id     {:optional true} ::lib.schema.id/dashcard]
     [:series {:optional true} [:sequential ::lib.schema.id/card]]]]])

(mr/def ::dashboard-tab.revision
  "A DashboardTab as a Revision stores it among the tabs of a Dashboard: its tracked columns and its `:id`."
  (mu/map-of
   (assoc dashboard-tab-properties :id ::lib.schema.id/dashboard-tab)
   {:optional         [:dashboard_id]
    :optional-not-nil [:id :name :position]}))

(mr/def ::dashboard.revision
  "A Dashboard as a Revision stores it: its tracked columns, its cards and its tabs. A snapshot recorded before tabs
  existed holds none, and one without parameters holds none."
  [:schema
   {:decode/normalize (fn [snapshot]
                        (cond-> snapshot
                          (map? snapshot) (-> (update :cards #(or % []))
                                              (update :tabs #(or % []))
                                              (update :parameters #(or % [])))))}
   [:merge
    [:select-keys ::dashboard.update
     [:name :description :archived :archived_directly :auto_apply_filters :cache_ttl :collection_id :parameters :width]]
    [:map {:closed true}
     [:cards {:optional true} [:sequential [:ref ::dashcard.revision]]]
     [:tabs  {:optional true} [:sequential [:ref ::dashboard-tab.revision]]]]]])

(mr/def ::external-dashboard
  "A Dashboard as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib-be.schema/external-registry}
   (mu/map-of
    (assoc dashboard-properties
           :dashcards [:sequential {:default []} [:ref ::external-dashboard-card]]
           :tabs      [:sequential {:default []} [:ref ::external-dashboard-tab]])
    {:required [:name :creator_id :show_in_getting_started :enable_embedding :archived :entity_id
                :auto_apply_filters :archived_directly :parameters :width :dashcards :tabs]
     :optional [:description :points_of_interest :caveats :public_uuid :made_public_by_id :embedding_params :position
                :collection_id :collection_position :embedding_type :serdes/meta]})])

(mr/def ::dashboard-tab.create
  "What creating a DashboardTab takes: the columns of an update without the `:id`, and the Dashboard, name and position."
  (mu/map-of
   dashboard-tab-properties
   {:required [:dashboard_id :name :position]
    :optional [:entity_id]}))

(mr/def ::external-dashboard-tab
  "A DashboardTab as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib-be.schema/external-registry}
   (mu/map-of
    dashboard-tab-properties
    {:required [:name :position :entity_id]
     :optional [:serdes/meta]})])

(mr/def ::external-dashboard-card
  "A DashboardCard as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib-be.schema/external-registry}
   (mu/map-of
    (assoc dashboard-card-properties
           :entity_id ::models.schema/external-child-entity-id
           :series    [:sequential {:default []} [:ref ::external-dashboard-card-series]])
    {:required [:size_x :size_y :row :col :parameter_mappings :visualization_settings :inline_parameters :entity_id
                :series]
     :optional [:card_id :action_id :dashboard_tab_id :serdes/meta]})])

(mr/def ::external-dashboard-card-series
  "A DashboardCardSeries as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib-be.schema/external-registry}
   (mu/map-of
    dashboard-card-series-properties
    {:required [:card_id :position]
     :optional [:serdes/meta]})])

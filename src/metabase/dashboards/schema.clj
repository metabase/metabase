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

(mr/def ::dashboard.row
  "Every column of a Dashboard, with its default if it has one. The schemas of a Dashboard select theirs from it and
  say which they require."
  [:map {:closed true}
   [:id                      ::lib.schema.id/dashboard]
   [:created_at              [:maybe ms/TemporalInstant]]
   [:updated_at              [:maybe ms/TemporalInstant]]
   [:name                    ::dashboard.name]
   [:description             [:maybe :string]]
   [:creator_id              ::lib.schema.id/user]
   [:parameters              [:and {:default []} [:sequential ::dashboard.parameter]]]
   [:points_of_interest      [:maybe :string]]
   [:caveats                 [:maybe :string]]
   [:show_in_getting_started [:boolean {:default false}]]
   [:public_uuid             [:maybe :string]]
   [:made_public_by_id       [:maybe ::lib.schema.id/user]]
   [:enable_embedding        [:boolean {:default false}]]
   [:embedding_params        [:maybe ms/EmbeddingParams]]
   [:archived                [:boolean {:default false}]]
   [:position                [:maybe :int]]
   [:collection_id           [:maybe ::lib.schema.id/collection]]
   [:collection_position     [:maybe :int]]
   [:cache_ttl               [:maybe :int]]
   [:entity_id               ms/NanoIdString]
   [:auto_apply_filters      [:boolean {:default true}]]
   [:width                   [:and {:default "fixed"} ::dashboard.width]]
   [:initially_published_at  [:maybe ms/TemporalInstant]]
   [:view_count              [:maybe :int]]
   [:archived_directly       [:boolean {:default false}]]
   [:last_viewed_at          [:maybe ms/TemporalInstant]]
   [:embedding_type          [:maybe [:string {:decode/normalize lib.schema.common/normalize-string-key}]]]
   [:public_uuid_prefix      [:maybe :string]]])

(mr/def ::dashboard
  "A Dashboard as selected from the app DB: every column of `:report_dashboard`, plus the keys
  some callers hydrate onto it."
  [:merge
   [:require-only ::dashboard.row [:id :collection_id]]
   [:map {:closed true}
    [:moderation_status          {:optional true} [:maybe [:or :keyword :string]]]
    [:resolved-params            {:optional true} [:maybe [:map-of ms/NonBlankString ::parameters.schema/resolved-parameter]]]
    [:dashcards                  {:optional true} [:maybe [:sequential [:ref ::dashboard-card]]]]
    [:tabs                       {:optional true} [:maybe [:sequential ::dashboard-tab]]]
    [:collection_authority_level {:optional true} [:maybe [:or :keyword :string]]]
    [:can_write                  {:optional true} :boolean]
    [:can_restore                {:optional true} :boolean]
    [:can_delete                 {:optional true} :boolean]
    [:can_set_cache_policy       {:optional true} :boolean]
    [:param_fields               {:optional true} [:maybe [:map-of :string [:sequential ::queries.schema/param-field]]]]
    [:is_remote_synced           {:optional true} :boolean]
    [:moderation_reviews         {:optional true} [:sequential :metabase.content-verification.schema/moderation-review]]
    [:collection                 {:optional true} [:maybe :metabase.collections.schema/collection-or-root]]
    [:last_used_param_values     {:optional true} [:maybe [:map-of :string [:maybe :metabase.users.schema/user-parameter-value.value]]]]
    [:creator                    {:optional true} [:maybe :metabase.users.schema/user]]
    [:last-edit-info             {:optional true} [:maybe
                                                   [:map {:closed true}
                                                    [:timestamp  [:maybe ms/TemporalInstant]]
                                                    [:id         [:maybe ms/PositiveInt]]
                                                    [:first_name [:maybe :string]]
                                                    [:last_name  [:maybe :string]]
                                                    [:email      [:maybe :string]]]]]]])

(mr/def ::dashboard.update
  "What an update of a Dashboard takes: its `:id` and every other column of `:report_dashboard`, all optional."
  [:partial
   [:select-keys ::dashboard.row
    [:id :created_at :updated_at :name :description :creator_id :parameters :points_of_interest :caveats
     :show_in_getting_started :public_uuid :made_public_by_id :enable_embedding :embedding_params :archived
     :position :collection_id :collection_position :cache_ttl :entity_id :auto_apply_filters :width
     :initially_published_at :view_count :archived_directly :last_viewed_at :embedding_type :public_uuid_prefix]]
   [:id]
   [:name :width :auto_apply_filters]])

(mr/def ::dashboard.create
  "What creating a Dashboard takes: the columns of an update without the `:id` and the columns that follow from the others,
  as the public uuid prefix, and the name."
  [:partial
   [:select-keys ::dashboard.row
    [:name :description :creator_id :parameters :points_of_interest :caveats :show_in_getting_started :public_uuid
     :made_public_by_id :enable_embedding :embedding_params :archived :position :collection_id
     :collection_position :cache_ttl :entity_id :auto_apply_filters :width :archived_directly :embedding_type]]
   [:name]
   [:width :auto_apply_filters]])

(mr/def ::dashboard-card.parameter-mapping
  "One entry of the `:parameter_mappings` column of a DashboardCard, decoded."
  ::parameters.schema/parameter-mapping)

(mr/def ::dashboard-card.visualization-settings
  "The `:visualization_settings` column of a DashboardCard, decoded."
  ::lib.schema.visualization/visualization-settings)

(mr/def ::dashboard-card.row
  "Every column of a DashboardCard, with its default if it has one. The schemas of a DashboardCard select theirs
  from it and say which they require."
  [:map {:closed true}
   [:id                     ::lib.schema.id/dashcard]
   [:created_at             [:maybe ms/TemporalInstant]]
   [:updated_at             [:maybe ms/TemporalInstant]]
   [:size_x                 ::dashboard-card.size]
   [:size_y                 ::dashboard-card.size]
   [:row                    ::dashboard-card.position]
   [:col                    ::dashboard-card.position]
   [:card_id                [:maybe ::lib.schema.id/card]]
   [:dashboard_id           [:maybe ::lib.schema.id/dashboard]]
   [:parameter_mappings     [:and {:default []} [:sequential ::dashboard-card.parameter-mapping]]]
   [:visualization_settings [:and {:default {}} ::dashboard-card.visualization-settings]]
   [:entity_id              [:maybe ms/NanoIdString]]
   [:action_id              [:maybe ::lib.schema.id/action]]
   [:dashboard_tab_id       [:maybe ::lib.schema.id/dashboard-tab]]
   [:inline_parameters      [:maybe {:default []} [:sequential :string]]]])

(mr/def ::dashboard-card
  "A DashboardCard as selected from the app DB: every column of `:report_dashboardcard`, plus the keys some callers
  hydrate onto it. Endpoints trim the Cards they hydrate, e.g. to the `:id` of one the user can't read."
  [:merge
   [:require-only ::dashboard-card.row [:id :card_id]]
   [:map {:closed true}
    [:collection_authority_level {:optional true} [:maybe [:or :keyword :string]]]
    [:card                       {:optional true} [:maybe [:ref ::queries.schema/card.partial]]]
    [:series                     {:optional true} [:maybe [:sequential [:ref ::queries.schema/card.partial]]]]
    ;; hydrated onto public and embedded dashcards only
    [:timeline_events            {:optional true} [:maybe [:sequential [:ref :metabase.timeline.schema/timeline-event]]]]
    [:action                     {:optional true} [:maybe [:merge
                                                           [:require-only :metabase.actions.schema/action [:id]]
                                                           [:map {:closed true}
                                                            [:database_enabled_actions {:optional true} :boolean]]]]]]])

(mr/def ::dashboard-card.update
  "What an update of a DashboardCard accepts: its `:id` and every other column of `:report_dashboardcard`, all optional."
  [:partial
   [:select-keys ::dashboard-card.row
    [:id :created_at :updated_at :size_x :size_y :row :col :card_id :dashboard_id :parameter_mappings
     :visualization_settings :entity_id :action_id :dashboard_tab_id :inline_parameters]]
   [:id]])

(mr/def ::dashboard-card-series.row
  "Every column of a DashboardCardSeries, with its default if it has one. The schemas of a DashboardCardSeries
  select theirs from it and say which they require."
  [:map {:closed true}
   [:id               ms/PositiveInt]
   [:dashboardcard_id [:maybe ::lib.schema.id/dashcard]]
   [:card_id          ::lib.schema.id/card]
   [:position         ::dashboard-card-series.position]])

(mr/def ::dashboard-card-series
  "A DashboardCardSeries as selected from the app DB: every column of `:dashboardcard_series`."
  [:require-only ::dashboard-card-series.row [:id]])

(mr/def ::dashboard-card-series.update
  "What an update of a DashboardCardSeries takes: its `:id` and every other column of `:dashboardcard_series`, all optional."
  [:partial
   [:select-keys ::dashboard-card-series.row
    [:id :dashboardcard_id :card_id :position]]
   [:id]
   [:position]])

(mr/def ::dashboard-card-series.create
  "What creating a DashboardCardSeries takes: the columns of an update without the `:id`, and the DashboardCard, Card and
  position."
  [:partial
   [:select-keys ::dashboard-card-series.row
    [:dashboardcard_id :card_id :position]]
   [:dashboardcard_id :card_id :position]])

(mr/def ::dashboard-tab.row
  "Every column of a DashboardTab, with its default if it has one. The schemas of a DashboardTab select theirs from
  it and say which they require."
  [:map {:closed true}
   [:id           ms/PositiveInt]
   [:dashboard_id [:maybe ::lib.schema.id/dashboard]]
   [:name         ::dashboard-tab.name]
   [:position     ::dashboard-tab.position]
   [:entity_id    ms/NanoIdString]
   [:created_at   [:maybe ms/TemporalInstant]]
   [:updated_at   [:maybe ms/TemporalInstant]]])

(mr/def ::dashboard-tab
  "A DashboardTab as selected from the app DB: every column of `:dashboard_tab`."
  [:require-only ::dashboard-tab.row [:id :dashboard_id]])

(mr/def ::dashboard-tab.update
  "What an update of a DashboardTab takes: its `:id` and every other column of `:dashboard_tab`, all optional."
  [:partial
   [:select-keys ::dashboard-tab.row
    [:id :dashboard_id :name :position :entity_id :created_at :updated_at]]
   [:id]
   [:name :position]])

(mr/def ::dashcard.revision
  "A DashboardCard as a Revision stores it among the cards of a Dashboard: its tracked columns, its `:id` and the ids of
  the Cards of its series, which an older snapshot may lack."
  [:schema
   {:decode/normalize (fn [dashcard]
                        (cond-> dashcard
                          (map? dashcard) (update :series #(or % []))))}
   [:merge
    [:partial
     [:select-keys ::dashboard-card.row
      [:card_id :action_id :dashboard_id :dashboard_tab_id :row :col :size_x :size_y :parameter_mappings
       :inline_parameters :visualization_settings]]
     []]
    [:map {:closed true}
     [:id     {:optional true} ::lib.schema.id/dashcard]
     [:series {:optional true} [:sequential ::lib.schema.id/card]]]]])

(mr/def ::dashboard-tab.revision
  "A DashboardTab as a Revision stores it among the tabs of a Dashboard: its tracked columns and its `:id`."
  [:merge
   [:partial
    [:select-keys ::dashboard-tab.row
     [:name :position :dashboard_id]]
    []
    [:name :position]]
   [:map {:closed true}
    [:id {:optional true} ::lib.schema.id/dashboard-tab]]])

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
    [:partial
     [:select-keys ::dashboard.row
      [:name :description :archived :archived_directly :auto_apply_filters :cache_ttl :collection_id :parameters
       :width]]
     []
     [:name :width :auto_apply_filters]]
    [:map {:closed true}
     [:cards {:optional true} [:sequential [:ref ::dashcard.revision]]]
     [:tabs  {:optional true} [:sequential [:ref ::dashboard-tab.revision]]]]]])

(mr/def ::external-dashboard
  "A Dashboard as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib-be.schema/external-registry}
   [:merge
    [:require-only
     [:select-keys ::dashboard.row
      [:archived :archived_directly :auto_apply_filters :caveats :collection_position :description
       :embedding_params :enable_embedding :embedding_type :entity_id :name :points_of_interest :position
       :public_uuid :show_in_getting_started :width :collection_id :creator_id :made_public_by_id :parameters]]
     [:entity_id :name :creator_id :parameters :width :auto_apply_filters :archived :archived_directly
      :enable_embedding :show_in_getting_started]]
    [:map {:closed true}
     [:serdes/meta {:optional true} ::models.schema/external-meta]
     [:tabs {:optional true} [:maybe [:sequential [:ref ::external-dashboard-tab]]]]
     [:dashcards {:optional true} [:maybe [:sequential [:ref ::external-dashboard-card]]]]]]])

(mr/def ::dashboard-tab.create
  "What creating a DashboardTab takes: the columns of an update without the `:id`, and the Dashboard, name and position."
  [:partial
   [:select-keys ::dashboard-tab.row
    [:dashboard_id :name :position :entity_id]]
   [:dashboard_id :name :position]])

(mr/def ::external-dashboard-tab
  "A DashboardTab as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib-be.schema/external-registry}
   [:merge
    [:require-only
     [:select-keys ::dashboard-tab.row [:entity_id :name :position]]
     [:entity_id :name :position]]
    [:map {:closed true}
     [:serdes/meta {:optional true} ::models.schema/external-meta]]]])

(mr/def ::external-dashboard-card
  "A DashboardCard as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib-be.schema/external-registry}
   [:merge
    [:require-only
     [:select-keys ::dashboard-card.row
      [:col :entity_id :inline_parameters :row :size_x :size_y :card_id :action_id :dashboard_tab_id
       :parameter_mappings :visualization_settings]]
     [:row :col :size_x :size_y :parameter_mappings :visualization_settings :inline_parameters]]
    [:map {:closed true}
     [:serdes/meta {:optional true} ::models.schema/external-meta]
     [:series {:optional true} [:maybe [:sequential [:ref ::external-dashboard-card-series]]]]]]])

(mr/def ::external-dashboard-card-series
  "A DashboardCardSeries as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib-be.schema/external-registry}
   [:merge
    [:require-only
     [:select-keys ::dashboard-card-series.row [:position :card_id]]
     [:card_id :position]]
    [:map {:closed true}
     [:serdes/meta {:optional true} ::models.schema/external-meta]]]])

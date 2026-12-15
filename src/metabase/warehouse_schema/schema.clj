(ns metabase.warehouse-schema.schema
  (:require
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.metadata.fingerprint :as lib.schema.metadata.fingerprint]
   [metabase.lib.schema.visualization :as lib.schema.visualization]
   [metabase.models.schema :as models.schema]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [metabase.warehouses.schema]))

(mr/def ::dimension.type
  [:enum {:decode/normalize lib.schema.common/normalize-keyword} :internal :external])

(defn- check-external-dimension-field
  "Returns `dimension`, or throws a 400 when it holds a `:type` that is external and a nil `:human_readable_field_id`,
  the Field its human-readable values come from."
  [{dimension-type :type, :keys [human_readable_field_id], :as dimension}]
  (when (and (map? dimension)
             (contains? dimension :type)
             (contains? dimension :human_readable_field_id)
             (= "external" (some-> dimension-type name))
             (nil? human_readable_field_id))
    (throw (ex-info (tru "Foreign key based remappings require a human readable field id") {:status-code 400})))
  dimension)

(mr/def ::dimension.row
  "Every column of a Dimension, with its default if it has one. The schemas of a Dimension select theirs from it and
  say which they require."
  [:map {:closed           true
         :decode/normalize {:leave check-external-dimension-field}}
   [:id                      ::lib.schema.id/dimension]
   [:field_id                [:maybe ::lib.schema.id/field]]
   [:name                    :string]
   [:type                    ::dimension.type]
   [:human_readable_field_id [:maybe ::lib.schema.id/field]]
   [:created_at              [:maybe ms/TemporalInstant]]
   [:updated_at              [:maybe ms/TemporalInstant]]
   [:entity_id               ms/NanoIdString]])

(mr/def ::dimension
  "A Dimension as selected from the app DB: every column of `:dimension`."
  [:merge
   [:require-only ::dimension.row [:id]]
   [:map {:closed true}
    [:field                {:optional true} [:maybe [:ref ::field]]]
    [:human_readable_field {:optional true} [:maybe [:ref ::field]]]]])

(mr/def ::dimension.update
  "What an update of a Dimension takes: its `:id` and the columns of `:dimension` to change, each optional; an
  external Dimension names the Field its human-readable values come from."
  [:partial
   [:select-keys ::dimension.row
    [:id :field_id :name :type :human_readable_field_id :created_at :updated_at :entity_id]]
   [:id]
   [:type]])

(mr/def ::dimension.create
  "What a caller gives to create a Dimension: the columns of an update without the `:id`, and its Field and type."
  [:partial
   [:select-keys ::dimension.row
    [:field_id :name :type :human_readable_field_id :created_at :updated_at :entity_id]]
   [:field_id :type]])

(mr/def ::field.settings
  "The `:settings` column of a Field, decoded."
  ::lib.schema.visualization/visualization-settings)

(mr/def ::field.row
  "Every column of a Field, with its default if it has one. The schemas of a Field select theirs from it and say
  which they require."
  [:map {:closed true}
   [:id                         ::lib.schema.id/field]
   [:created_at                 [:maybe ms/TemporalInstant]]
   [:updated_at                 [:maybe ms/TemporalInstant]]
   [:name                       :string]
   [:base_type                  ::lib.schema.common/keyword]
   [:semantic_type              [:maybe ::lib.schema.common/keyword]]
   [:active                     [:boolean {:default true}]]
   [:description                [:maybe :string]]
   [:preview_display            [:boolean {:default true}]]
   [:position                   [:int {:default 0}]]
   [:table_id                   ::lib.schema.id/table]
   [:parent_id                  [:maybe ::lib.schema.id/field]]
   [:display_name               [:maybe :string]]
   [:visibility_type            [:and {:default "normal"} ::lib.schema.common/keyword]]
   [:fk_target_field_id         [:maybe ::lib.schema.id/field]]
   [:last_analyzed              [:maybe ms/TemporalInstant]]
   [:points_of_interest         [:maybe :string]]
   [:caveats                    [:maybe :string]]
   [:fingerprint                [:maybe ::lib.schema.metadata.fingerprint/fingerprint]]
   [:fingerprint_version        [:maybe :int]]
   [:database_type              [:string {:decode/normalize lib.schema.common/normalize-string-key}]]
   [:has_field_values           [:maybe ::lib.schema.common/keyword]]
   [:settings                   [:maybe ::field.settings]]
   [:database_position          [:int {:default 0}]]
   [:custom_position            [:maybe :int]]
   [:effective_type             [:maybe ::lib.schema.common/keyword]]
   [:coercion_strategy          [:maybe ::lib.schema.common/keyword]]
   [:nfc_path                   [:maybe [:sequential [:or :string :keyword]]]]
   [:database_required          [:boolean {:default false}]]
   [:json_unfolding             [:boolean {:default false}]]
   [:database_is_auto_increment [:boolean {:default false}]]
   [:database_indexed           [:maybe :boolean]]
   [:database_partitioned       [:maybe :boolean]]
   [:is_defective_duplicate     [:maybe :boolean]]
   [:database_is_pk             [:maybe :boolean]]
   [:database_is_nullable       [:maybe :boolean]]
   [:database_is_generated      [:maybe :boolean]]
   [:database_default           [:maybe :string]]
   [:dimension_interestingness  [:maybe number?]]
   [:data_sensitivity           [:maybe ::lib.schema.common/keyword]]])

(mr/def ::field
  "A Field as selected from the app DB: every column of `:metabase_field`."
  [:merge
   [:require-only ::field.row [:id :table_id]]
   [:map {:closed true}
    [:unique_field_helper {:optional true} [:maybe :int]]
    [:dimensions          {:optional true} [:maybe [:sequential [:ref ::dimension]]]]
    [:name_field          {:optional true} [:maybe :metabase.queries.schema/param-field.name-field]]
    [:target              {:optional true} [:maybe [:ref ::field]]]
    [:table               {:optional true} [:maybe [:ref ::table]]]]])

(mr/def ::field.update
  "What an update of a Field takes: its `:id` and the columns of `:metabase_field` to change, each optional."
  [:partial
   [:select-keys ::field.row
    [:id :created_at :updated_at :name :base_type :semantic_type :active :description :preview_display :position
     :table_id :parent_id :display_name :visibility_type :fk_target_field_id :last_analyzed :points_of_interest
     :caveats :fingerprint :fingerprint_version :database_type :has_field_values :settings :database_position
     :custom_position :effective_type :coercion_strategy :nfc_path :database_required :json_unfolding
     :database_is_auto_increment :database_indexed :database_partitioned :is_defective_duplicate :database_is_pk
     :database_is_nullable :database_is_generated :database_default :dimension_interestingness :data_sensitivity]]
   [:id]])

(mr/def ::field.create
  "What a caller gives to create a Field: the columns of an update without the `:id`, and its Table and name."
  [:partial
   [:select-keys ::field.row
    [:created_at :updated_at :name :base_type :semantic_type :active :description :preview_display :position
     :table_id :parent_id :display_name :visibility_type :fk_target_field_id :last_analyzed :points_of_interest
     :caveats :fingerprint :fingerprint_version :database_type :has_field_values :settings :database_position
     :custom_position :effective_type :coercion_strategy :nfc_path :database_required :json_unfolding
     :database_is_auto_increment :database_indexed :database_partitioned :is_defective_duplicate :database_is_pk
     :database_is_nullable :database_is_generated :database_default :dimension_interestingness :data_sensitivity]]
   [:name :table_id]])

(mr/def ::field-user-settings.settings
  "The `:settings` column of a FieldUserSettings, decoded."
  ::lib.schema.visualization/visualization-settings)

(mr/def ::field-user-settings.row
  "Every column of a FieldUserSettings, with its default if it has one. The schemas of a FieldUserSettings select
  theirs from it and say which they require."
  [:map {:closed true}
   [:id                     pos-int?]
   [:field_id               ::lib.schema.id/field]
   [:created_at             [:maybe ms/TemporalInstant]]
   [:updated_at             [:maybe ms/TemporalInstant]]
   [:semantic_type          [:maybe ::lib.schema.common/keyword]]
   [:description            [:maybe :string]]
   [:display_name           [:maybe :string]]
   [:visibility_type        [:maybe ::lib.schema.common/keyword]]
   [:fk_target_field_id     [:maybe ::lib.schema.id/field]]
   [:has_field_values       [:maybe ::lib.schema.common/keyword]]
   [:effective_type         [:maybe ::lib.schema.common/keyword]]
   [:coercion_strategy      [:maybe ::lib.schema.common/keyword]]
   [:caveats                [:maybe :string]]
   [:points_of_interest     [:maybe :string]]
   [:json_unfolding         [:maybe :boolean]]
   [:settings               [:maybe ::field-user-settings.settings]]
   [:data_sensitivity       [:maybe ::lib.schema.common/keyword]]
   [:custom_position        [:maybe :int]]
   [:nfc_path               [:maybe :string]]
   [:description_set        [:boolean {:default false}]]
   [:semantic_type_set      [:boolean {:default false}]]
   [:fk_target_field_id_set [:boolean {:default false}]]])

(mr/def ::field-user-settings
  "A FieldUserSettings as selected from the app DB: every column of `:metabase_field_user_settings`."
  [:merge
   [:require-only ::field-user-settings.row [:id]]
   [:map {:closed true}
    [:field {:optional true} [:maybe [:ref ::field]]]]])

(mr/def ::field-user-settings.update
  "What an update of a FieldUserSettings takes: its `:id` and the columns of `:metabase_field_user_settings` to
  change, each optional."
  [:partial
   [:select-keys ::field-user-settings.row
    [:id :field_id :created_at :updated_at :semantic_type :description :display_name :visibility_type
     :fk_target_field_id :has_field_values :effective_type :coercion_strategy :caveats :points_of_interest
     :json_unfolding :settings :data_sensitivity :custom_position :nfc_path :description_set :semantic_type_set
     :fk_target_field_id_set]]
   [:id]
   [:description_set :fk_target_field_id_set :semantic_type_set]])

(mr/def ::field-user-settings.create
  "What a caller gives to create a FieldUserSettings: the columns of an update without the `:id`, and its Field."
  [:partial
   [:select-keys ::field-user-settings.row
    [:field_id :created_at :updated_at :semantic_type :description :display_name :visibility_type
     :fk_target_field_id :has_field_values :effective_type :coercion_strategy :caveats :points_of_interest
     :json_unfolding :settings :data_sensitivity :custom_position :nfc_path :description_set :semantic_type_set
     :fk_target_field_id_set]]
   [:field_id]
   [:description_set :fk_target_field_id_set :semantic_type_set]])

(mr/def ::field-values.human-readable-values
  [:sequential [:maybe ms/NonBlankString]])

(defn- check-human-readable-values-cover-values
  "Returns `field-values`, or throws a 400 when it has both `:values` and `:human_readable_values` and the latter are
  neither empty nor one for each value."
  [{values :values, human-readable-values :human_readable_values, :as field-values}]
  (when (and (map? field-values)
             (contains? field-values :values)
             (contains? field-values :human_readable_values)
             (seq human-readable-values)
             (not= (count human-readable-values) (count values)))
    (throw (ex-info (tru "If remapped values are specified, they must be specified for all field values")
                    {:status-code 400})))
  field-values)

(mr/def ::field-values.row
  "Every column of a FieldValues, with its default if it has one. The schemas of a FieldValues select theirs from it
  and say which they require."
  [:map {:closed           true
         :decode/normalize {:leave check-human-readable-values-cover-values}}
   [:id                    ms/PositiveInt]
   [:created_at            [:maybe ms/TemporalInstant]]
   [:updated_at            [:maybe ms/TemporalInstant]]
   [:values                [:maybe ms/FieldValues]]
   [:human_readable_values [:maybe ::field-values.human-readable-values]]
   [:field_id              ::lib.schema.id/field]
   [:has_more_values       [:maybe {:default false} :boolean]]
   [:type                  [:and {:default "full"} ::lib.schema.common/keyword]]
   [:hash_key              [:maybe :string]]
   [:last_used_at          [:maybe ms/TemporalInstant]]])

(mr/def ::field-values
  "A FieldValues as selected from the app DB: every column of `:metabase_fieldvalues`."
  [:require-only ::field-values.row [:id :field_id]])

(defn- value-pairs-agree?
  "Whether either every pair of `value-pairs` has a human-readable value or none does."
  [value-pairs]
  (<= (count (into #{} (map count) value-pairs)) 1))

(mr/def ::field-values.value-pairs
  [:and
   [:sequential [:or [:tuple ms/FieldValue ms/NonBlankString] [:tuple ms/FieldValue]]]
   [:fn {:error/fn (fn [_ _] (tru "If remapped values are specified, they must be specified for all field values"))}
    value-pairs-agree?]])

(mr/def ::field-values.update
  "What an update of a FieldValues takes: its `:id` and the columns of `:metabase_fieldvalues` to change, each
  optional; human-readable values, when given with the values, cover each of them."
  [:partial
   [:select-keys ::field-values.row
    [:id :created_at :updated_at :values :human_readable_values :field_id :has_more_values :type :hash_key
     :last_used_at]]
   [:id]])

(mr/def ::field-values.create
  "What a caller gives to create a FieldValues: the columns of an update without the `:id`, and its Field."
  [:partial
   [:select-keys ::field-values.row
    [:created_at :updated_at :values :human_readable_values :field_id :has_more_values :type :hash_key
     :last_used_at]]
   [:field_id]])

(mr/def ::table-user-settings.row
  "Every column of a TableUserSettings, with its default if it has one. The schemas of a TableUserSettings select
  theirs from it and say which they require."
  [:map {:closed true}
   [:id                      pos-int?]
   [:table_id                ::lib.schema.id/table]
   [:created_at              [:maybe ms/TemporalInstant]]
   [:updated_at              [:maybe ms/TemporalInstant]]
   [:display_name            [:maybe :string]]
   [:description             [:maybe :string]]
   [:entity_type             [:maybe ::lib.schema.common/keyword]]
   [:caveats                 [:maybe :string]]
   [:points_of_interest      [:maybe :string]]
   [:data_layer              [:maybe ::lib.schema.common/keyword]]
   [:data_source             [:maybe ::lib.schema.common/keyword]]
   [:owner_email             [:maybe :string]]
   [:owner_user_id           [:maybe ::lib.schema.id/user]]
   [:field_order             [:maybe ::lib.schema.common/keyword]]
   [:show_in_getting_started [:maybe :boolean]]
   [:data_authority          [:maybe ::lib.schema.common/keyword]]
   [:is_published            [:maybe :boolean]]
   [:collection_id           [:maybe ::lib.schema.id/collection]]
   [:description_set         [:boolean {:default false}]]
   [:caveats_set             :boolean]
   [:points_of_interest_set  :boolean]
   [:data_layer_set          [:boolean {:default false}]]
   [:data_source_set         [:boolean {:default false}]]])

(mr/def ::table-user-settings
  "A TableUserSettings as selected from the app DB: every column of `:metabase_table_user_settings`."
  [:merge
   [:require-only ::table-user-settings.row [:id]]
   [:map {:closed true}
    [:table      {:optional true} [:maybe [:ref ::table]]]
    [:collection {:optional true} [:maybe :metabase.collections.schema/collection-or-root]]]])

(mr/def ::table-user-settings.update
  "What an update of a TableUserSettings takes: its `:id` and the columns of `:metabase_table_user_settings` to
  change, each optional."
  [:partial
   [:select-keys ::table-user-settings.row
    [:id :table_id :created_at :updated_at :display_name :description :entity_type :caveats :points_of_interest
     :data_layer :data_source :owner_email :owner_user_id :field_order :show_in_getting_started :data_authority
     :is_published :collection_id :description_set :caveats_set :points_of_interest_set :data_layer_set
     :data_source_set]]
   [:id]
   [:points_of_interest_set :caveats_set :data_layer_set :data_source_set :description_set]])

(mr/def ::table-user-settings.create
  "What a caller gives to create a TableUserSettings: the columns of an update without the `:id`, and its Table."
  [:partial
   [:select-keys ::table-user-settings.row
    [:table_id :created_at :updated_at :display_name :description :entity_type :caveats :points_of_interest
     :data_layer :data_source :owner_email :owner_user_id :field_order :show_in_getting_started :data_authority
     :is_published :collection_id :description_set :caveats_set :points_of_interest_set :data_layer_set
     :data_source_set]]
   [:table_id]
   [:points_of_interest_set :caveats_set :data_layer_set :data_source_set :description_set]])

(mr/def ::table.row
  "Every column of a Table, with its default if it has one. The schemas of a Table select theirs from it and say
  which they require."
  [:map {:closed true}
   [:id                      ::lib.schema.id/table]
   [:created_at              [:maybe ms/TemporalInstant]]
   [:updated_at              [:maybe ms/TemporalInstant]]
   [:name                    :string]
   [:description             [:maybe :string]]
   [:entity_type             [:maybe ::lib.schema.common/keyword]]
   [:active                  :boolean]
   [:db_id                   ::lib.schema.id/database]
   [:display_name            [:maybe :string]]
   [:schema                  [:maybe :string]]
   [:points_of_interest      [:maybe :string]]
   [:caveats                 [:maybe :string]]
   [:show_in_getting_started [:boolean {:default false}]]
   [:field_order             [:and {:default "database"} ::lib.schema.common/keyword]]
   [:initial_sync_status     [:maybe [:or :keyword :string]]]
   [:is_upload               [:boolean {:default false}]]
   [:database_require_filter [:maybe :boolean]]
   [:estimated_row_count     [:maybe :int]]
   [:view_count              [:maybe :int]]
   [:is_defective_duplicate  [:maybe :boolean]]
   [:deactivated_at          [:maybe ms/TemporalInstant]]
   [:archived_at             [:maybe ms/TemporalInstant]]
   [:is_writable             [:maybe :boolean]]
   [:data_authority          [:and {:default "unconfigured"} ::lib.schema.common/keyword]]
   [:data_source             [:maybe ::lib.schema.common/keyword]]
   [:data_layer              [:and {:default "internal"} ::lib.schema.common/keyword]]
   [:owner_email             [:maybe :string]]
   [:owner_user_id           [:maybe ::lib.schema.id/user-or-older-export-id]]
   [:transform_target        [:maybe :boolean]]])

(mr/def ::table
  "A Table as selected from the app DB: every column of `:metabase_table`."
  [:merge
   [:require-only ::table.row [:id :db_id]]
   [:map {:closed true}
    [:unique_table_helper {:optional true} [:maybe :string]]
    [:db                  {:optional true} [:maybe [:ref :metabase.warehouses.schema/database]]]
    [:fields              {:optional true} [:maybe [:sequential ::field]]]
    [:transform           {:optional true} [:maybe [:ref :metabase.transforms.schema/transform]]]
    [:collection          {:optional true} [:maybe :metabase.collections.schema/collection-or-root]]
    [:can_query           {:optional true} [:maybe :boolean]]
    [:can_write           {:optional true} [:maybe :boolean]]
    [:owner               {:optional true} [:maybe [:map {:closed true}
                                                    [:id          {:optional true} ::lib.schema.id/user]
                                                    [:email       {:optional true} :string]
                                                    [:first_name  {:optional true} [:maybe :string]]
                                                    [:last_name   {:optional true} [:maybe :string]]
                                                    [:common_name {:optional true} [:maybe :string]]]]]]])

(mr/def ::table.update
  "What an update of a Table takes: its `:id` and the columns of `:metabase_table` to change, each optional."
  [:partial
   [:select-keys ::table.row
    [:id :created_at :updated_at :name :description :entity_type :active :db_id :display_name :schema
     :points_of_interest :caveats :show_in_getting_started :field_order :initial_sync_status :is_upload
     :database_require_filter :estimated_row_count :view_count :is_defective_duplicate :deactivated_at
     :archived_at :is_writable :data_authority :data_source :data_layer :owner_email :owner_user_id
     :transform_target]]
   [:id]])

(mr/def ::table.create
  "What a caller gives to create a Table: the columns of an update without the `:id`, and its Database and name."
  [:partial
   [:select-keys ::table.row
    [:created_at :updated_at :name :description :entity_type :active :db_id :display_name :schema
     :points_of_interest :caveats :show_in_getting_started :field_order :initial_sync_status :is_upload
     :database_require_filter :estimated_row_count :view_count :is_defective_duplicate :deactivated_at
     :archived_at :is_writable :data_authority :data_source :data_layer :owner_email :owner_user_id
     :transform_target]]
   [:name :db_id]])

(mr/def ::external-dimension
  "A Dimension as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib.schema.id/external-registry}
   [:merge
    [:require-only
     [:select-keys ::dimension.row [:name :type :entity_id :human_readable_field_id :field_id]]
     [:entity_id :name :type]]
    [:map {:closed true}
     [:serdes/meta {:optional true} ::models.schema/external-meta]]]])

(mr/def ::external-field
  "A Field as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib.schema.id/external-registry}
   [:merge
    [:require-only
     [:select-keys ::field.row
      [:active :base_type :caveats :coercion_strategy :data_sensitivity :database_default :database_indexed
       :database_is_auto_increment :database_is_generated :database_is_nullable :database_is_pk
       :database_partitioned :database_position :database_required :database_type :description :display_name
       :effective_type :has_field_values :json_unfolding :name :nfc_path :points_of_interest :position
       :preview_display :semantic_type :settings :visibility_type :table_id :fk_target_field_id :parent_id]]
     [:name :table_id :base_type :database_type :visibility_type :position :database_position :active
      :preview_display :database_is_auto_increment :database_required :json_unfolding]]
    [:map {:closed true}
     [:dimensions {:optional true} [:maybe [:sequential [:ref ::external-dimension]]]]
     [:serdes/meta {:optional true} ::models.schema/external-meta]]]])

(mr/def ::external-field-user-settings
  "A FieldUserSettings as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib.schema.id/external-registry}
   [:merge
    [:require-only
     [:select-keys ::field-user-settings.row [:semantic_type :description :display_name :visibility_type
                                              :has_field_values :effective_type :coercion_strategy :caveats
                                              :points_of_interest :json_unfolding :settings :data_sensitivity
                                              :custom_position :description_set :semantic_type_set
                                              :fk_target_field_id_set :fk_target_field_id :field_id]]
     [:field_id :description_set :semantic_type_set :fk_target_field_id_set]]
    [:map {:closed true}
     [:serdes/meta {:optional true} ::models.schema/external-meta]]]])

(mr/def ::external-field-values
  "A FieldValues as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib.schema.id/external-registry}
   [:merge
    [:require-only
     [:select-keys ::field-values.row
      [:values :human_readable_values :has_more_values :hash_key :type :field_id]]
     [:field_id :type :has_more_values]]
    [:map {:closed true}
     [:serdes/meta {:optional true} ::models.schema/external-meta]]]])

(mr/def ::external-table-user-settings
  "A TableUserSettings as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib.schema.id/external-registry}
   [:merge
    [:require-only
     [:select-keys ::table-user-settings.row [:display_name :description :entity_type :field_order
                                              :caveats :points_of_interest :show_in_getting_started :data_authority
                                              :data_source :owner_email :is_published :description_set
                                              :data_layer_set :data_source_set :collection_id
                                              :owner_user_id :data_layer :table_id]]
     [:table_id :description_set :data_layer_set :data_source_set]]
    [:map {:closed true}
     [:serdes/meta {:optional true} ::models.schema/external-meta]]]])

(mr/def ::external-table
  "A Table as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib.schema.id/external-registry}
   [:merge
    [:require-only
     [:select-keys ::table.row [:name :description :entity_type :active :display_name :schema
                                :points_of_interest :caveats :show_in_getting_started :field_order :is_upload
                                :database_require_filter :is_writable
                                :data_authority :data_source :owner_email :data_layer :db_id
                                :owner_user_id]]
     [:name :db_id :active :field_order :data_layer :data_authority :is_upload :show_in_getting_started]]
    [:map {:closed true}
     [:serdes/meta    {:optional true} ::models.schema/external-meta]
     [:archived_at    {:optional true} [:maybe ::models.schema/external-date]]
     [:deactivated_at {:optional true} [:maybe ::models.schema/external-date]]]]])

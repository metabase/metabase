(ns metabase.warehouse-schema.schema
  (:require
   [medley.core :as m]
   [metabase.driver :as driver]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.lib.schema.metadata.fingerprint :as lib.schema.metadata.fingerprint]
   [metabase.lib.schema.visualization :as lib.schema.visualization]
   [metabase.models.schema :as models.schema]
   [metabase.settings.core :as setting]
   [metabase.types.core :as types]
   [metabase.util.humanization :as u.humanization]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [metabase.warehouses.schema]))

(set! *warn-on-reflection* true)

(set! *warn-on-reflection* true)

(mr/def ::dimension.type
  [:enum {:decode/normalize lib.schema.common/normalize-keyword} :internal :external])

(defn- check-external-dimension-field
  "Returns `dimension`, or throws a 400 when it holds a `:type` that is external and a nil `:human_readable_field_id`,
  the Field its human-readable values come from."
  [{dimension-type :type, :keys [human_readable_field_id], :as dimension}]
  (when (and (map? dimension)
             (contains? dimension :type)
             (contains? dimension :human_readable_field_id)
             (contains? #{:external "external"} dimension-type)
             (nil? human_readable_field_id))
    (throw (ex-info (tru "Foreign key based remappings require a human readable field id") {:status-code 400})))
  dimension)

(def ^:private dimension-properties
  "The schema of each property of a Dimension, with the keys that hydration and serialization add."
  {:id                      ::lib.schema.id/dimension
   :field_id                ::lib.schema.id/field
   :name                    :string
   :type                    ::dimension.type
   :human_readable_field_id ::lib.schema.id/field
   :created_at              ms/TemporalInstant
   :updated_at              ms/TemporalInstant
   :entity_id               ms/NanoIdString
   :field                   [:ref ::field]
   :human_readable_field    [:ref ::field]
   :serdes/meta             ::models.schema/external-meta})

(mr/def ::dimension
  "A Dimension as selected from the app DB: every column of `:dimension`."
  [:merge
   [:map {:closed true :decode/normalize {:leave check-external-dimension-field}}]
   (mu/map-of
    dimension-properties
    {:required         [:id]
     :optional         [:field_id :name :human_readable_field_id :created_at :updated_at :entity_id :field
                        :human_readable_field]
     :optional-not-nil [:type]})])

(mr/def ::dimension.update
  "What an update of a Dimension takes: its `:id` and the columns of `:dimension` to change, each optional; an
  external Dimension names the Field its human-readable values come from."
  [:merge
   [:map {:closed true :decode/normalize {:leave check-external-dimension-field}}]
   (mu/map-of
    dimension-properties
    {:required         [:id]
     :optional         [:field_id :name :human_readable_field_id :created_at :updated_at :entity_id]
     :optional-not-nil [:type]})])

(mr/def ::dimension.create
  "What a caller gives to create a Dimension: the columns of an update without the `:id`, and its Field and type."
  [:merge
   [:map {:closed true :decode/normalize {:leave check-external-dimension-field}}]
   (mu/map-of
    dimension-properties
    {:required [:field_id :type]
     :optional [:name :human_readable_field_id :created_at :updated_at :entity_id]})])

(mr/def ::field.settings
  "The `:settings` column of a Field, decoded."
  ::lib.schema.visualization/visualization-settings)

(mr/def ::field.fingerprint-origin.collected-at
  "An ISO-8601 instant in UTC, as the `:collected-at` of a fingerprint origin and of its `:parts`."
  [:ref ::driver/table-statistics.collected-at])

(mr/def ::field.fingerprint-origin
  "Where the fingerprint of a Field came from, for the whole fingerprint. `:source` is `:sample` for a fingerprint
  from a sample of rows. `:method` is how the sample was read: `:unspecified` when [[metabase.driver/table-rows-sample]]
  read it. `:fraction` is the part of the Table's rows that the sample read, and `:runs` the number of separate runs of
  rows that it read; a method that has neither leaves them out. `:row-count` is the row count estimate of the Table
  when the fingerprint was taken (nil when the Table has none). `:collected-at` is the time the fingerprint was taken,
  as an ISO-8601 instant in UTC.

  When statistics from the database's catalog fill some parts of a fingerprint, `:parts` holds the origin of each of
  them, as entries with the `:part`, such as `global.distinct-count`, and its `:source`, `:kind` and `:collected-at`.

  The map is closed: a write with a key that this schema does not name is refused. A read drops such a key, so an
  origin that a newer version wrote reads as the part this version knows. A nil origin means that the origin is
  unknown, as for a fingerprint taken before origins were recorded. A Metabase version that does not record origins
  leaves the stored origin in place when it saves a fingerprint, so an origin can describe an older fingerprint."
  [:map {:closed true}
   [:source       :keyword]
   [:method       {:optional true} [:maybe :keyword]]
   [:fraction     {:optional true} [:maybe number?]]
   [:runs         {:optional true} [:maybe :int]]
   [:row-count    {:optional true} [:maybe :int]]
   [:collected-at {:optional true} [:maybe [:ref ::field.fingerprint-origin.collected-at]]]
   [:parts        {:optional true} [:maybe [:sequential [:map {:closed true}
                                                         [:part :string]
                                                         [:source :keyword]
                                                         [:kind {:optional true} [:maybe :keyword]]
                                                         [:collected-at {:optional true}
                                                          [:maybe [:ref ::field.fingerprint-origin.collected-at]]]]]]]])

(def ^:private field-properties
  "The schema of each property of a Field, with the keys that hydration and serialization add."
  {:id                         ::lib.schema.id/field
   :created_at                 ms/TemporalInstant
   :updated_at                 ms/TemporalInstant
   :name                       :string
   :base_type                  ::lib.schema.common/keyword
   :semantic_type              ::lib.schema.common/keyword
   :active                     [:boolean {:default true}]
   :description                :string
   :preview_display            [:boolean {:default true}]
   :position                   [:int {:default 0}]
   :table_id                   ::lib.schema.id/table
   :parent_id                  ::lib.schema.id/field
   :display_name               :string
   :visibility_type            [:schema {:default :normal} ::lib.schema.common/keyword]
   :fk_target_field_id         ::lib.schema.id/field
   :last_analyzed              ms/TemporalInstant
   :points_of_interest         :string
   :caveats                    :string
   :fingerprint                ::lib.schema.metadata.fingerprint/fingerprint
   :fingerprint_version        :int
   :fingerprint_origin         [:ref ::field.fingerprint-origin]
   :database_type              [:string {:decode/normalize lib.schema.common/normalize-string-key}]
   :has_field_values           ::lib.schema.common/keyword
   :settings                   ::field.settings
   :database_position          [:int {:default 0}]
   :custom_position            :int
   :effective_type             ::lib.schema.common/keyword
   :coercion_strategy          ::lib.schema.common/keyword
   :nfc_path                   [:sequential [:or :string :keyword]]
   :database_required          [:boolean {:default false}]
   :json_unfolding             [:boolean {:default false}]
   :database_is_auto_increment [:boolean {:default false}]
   :database_indexed           :boolean
   :database_partitioned       :boolean
   :is_defective_duplicate     :boolean
   :database_is_pk             :boolean
   :database_is_nullable       :boolean
   :database_is_generated      :boolean
   :database_default           :string
   :dimension_interestingness  number?
   :data_sensitivity           ::lib.schema.common/keyword
   :unique_field_helper        :int
   :dimensions                 [:sequential [:ref ::dimension]]
   :name_field                 :metabase.queries.schema/param-field.name-field
   :target                     [:ref ::field]
   :table                      [:ref ::table]
   :serdes/meta                ::models.schema/external-meta})

(mr/def ::field
  "A Field as selected from the app DB: every column of `:metabase_field`."
  (mu/map-of
   field-properties
   {:required [:id]
    :optional [:created_at :updated_at :name :base_type :semantic_type :active :description :preview_display
               :position :table_id :parent_id :display_name :visibility_type :fk_target_field_id :last_analyzed
               :points_of_interest :caveats :fingerprint :fingerprint_version :database_type :has_field_values
               :settings :database_position :custom_position :effective_type :coercion_strategy :nfc_path
               :database_required :json_unfolding :database_is_auto_increment :database_indexed
               :database_partitioned :is_defective_duplicate :database_is_pk :database_is_nullable
               :database_is_generated :database_default :dimension_interestingness :data_sensitivity
               :unique_field_helper :dimensions :name_field :target :table
               ;; the model does not return it; `fingerprint-origins` in the Field model reads it
               :fingerprint_origin]}))

(mr/def ::field.update
  "What an update of a Field takes: its `:id` and the columns of `:metabase_field` to change, each optional."
  (mu/map-of
   field-properties
   {:required [:id]
    :optional [:created_at :updated_at :name :base_type :semantic_type :active :description :preview_display
               :position :table_id :parent_id :display_name :visibility_type :fk_target_field_id :last_analyzed
               :points_of_interest :caveats :fingerprint :fingerprint_version :database_type :has_field_values
               :settings :database_position :custom_position :effective_type :coercion_strategy :nfc_path
               :database_required :json_unfolding :database_is_auto_increment :database_indexed
               :database_partitioned :is_defective_duplicate :database_is_pk :database_is_nullable
               :database_is_generated :database_default :dimension_interestingness :data_sensitivity
               :fingerprint_origin]}))

(mr/def ::field.create
  "What a caller gives to create a Field: the columns of an update without the `:id`, and its Table and name."
  (mu/map-of
   field-properties
   {:required [:name :table_id]
    :optional [:created_at :updated_at :base_type :semantic_type :active :description :preview_display :position
               :parent_id :display_name :visibility_type :fk_target_field_id :last_analyzed :points_of_interest
               :caveats :fingerprint :fingerprint_version :database_type :has_field_values :settings
               :database_position :custom_position :effective_type :coercion_strategy :nfc_path :database_required
               :json_unfolding :database_is_auto_increment :database_indexed :database_partitioned
               :is_defective_duplicate :database_is_pk :database_is_nullable :database_is_generated
               :database_default :dimension_interestingness :data_sensitivity :fingerprint_origin]}))

(mr/def ::field-user-settings.settings
  "The `:settings` column of a FieldUserSettings, decoded."
  ::lib.schema.visualization/visualization-settings)

(def ^:private field-user-settings-properties
  "The schema of each property of a FieldUserSettings, with the keys that hydration and serialization add."
  {:id                     pos-int?
   :field_id               ::lib.schema.id/field
   :created_at             ms/TemporalInstant
   :updated_at             ms/TemporalInstant
   :semantic_type          ::lib.schema.common/keyword
   :description            :string
   :display_name           :string
   :visibility_type        ::lib.schema.common/keyword
   :fk_target_field_id     ::lib.schema.id/field
   :has_field_values       ::lib.schema.common/keyword
   :effective_type         ::lib.schema.common/keyword
   :coercion_strategy      ::lib.schema.common/keyword
   :caveats                :string
   :points_of_interest     :string
   :json_unfolding         :boolean
   :settings               ::field-user-settings.settings
   :data_sensitivity       ::lib.schema.common/keyword
   :custom_position        :int
   :nfc_path               :string
   :description_set        [:boolean {:default false}]
   :semantic_type_set      [:boolean {:default false}]
   :fk_target_field_id_set [:boolean {:default false}]
   :field                  [:ref ::field]
   :serdes/meta            ::models.schema/external-meta})

(mr/def ::field-user-settings
  "A FieldUserSettings as selected from the app DB: every column of `:metabase_field_user_settings`."
  (mu/map-of
   field-user-settings-properties
   {:optional         [:field_id :created_at :updated_at :semantic_type :description :display_name :visibility_type
                       :fk_target_field_id :has_field_values :effective_type :coercion_strategy :caveats
                       :points_of_interest :json_unfolding :settings :data_sensitivity :custom_position :nfc_path
                       :field]
    :optional-not-nil [:id :description_set :semantic_type_set :fk_target_field_id_set]}))

(mr/def ::field-user-settings.update
  "What an update of a FieldUserSettings takes: its `:id` and the columns of `:metabase_field_user_settings` to
  change, each optional."
  (mu/map-of
   field-user-settings-properties
   {:required         [:id]
    :optional         [:field_id :created_at :updated_at :semantic_type :description :display_name :visibility_type
                       :fk_target_field_id :has_field_values :effective_type :coercion_strategy :caveats
                       :points_of_interest :json_unfolding :settings :data_sensitivity :custom_position :nfc_path]
    :optional-not-nil [:description_set :semantic_type_set :fk_target_field_id_set]}))

(mr/def ::field-user-settings.create
  "What a caller gives to create a FieldUserSettings: the columns of an update without the `:id`, and its Field."
  (mu/map-of
   field-user-settings-properties
   {:required         [:field_id]
    :optional         [:created_at :updated_at :semantic_type :description :display_name :visibility_type
                       :fk_target_field_id :has_field_values :effective_type :coercion_strategy :caveats
                       :points_of_interest :json_unfolding :settings :data_sensitivity :custom_position :nfc_path]
    :optional-not-nil [:description_set :semantic_type_set :fk_target_field_id_set]}))

(mr/def ::field-values.human-readable-values
  [:sequential [:maybe ms/NonBlankString]])

(defn- check-human-readable-values-cover-values
  "Returns `field-values`, or throws a 400 when it has both `:values` and `:human_readable_values` and the latter are
  neither empty nor one for each value."
  [{values :values, human-readable-values :human_readable_values, :as field-values}]
  (when (and (map? field-values)
             (sequential? values)
             (sequential? human-readable-values)
             (seq human-readable-values)
             (not= (count human-readable-values) (count values)))
    (throw (ex-info (tru "If remapped values are specified, they must be specified for all field values")
                    {:status-code 400})))
  field-values)

(def ^:private field-values-properties
  "The schema of each property of a FieldValues, with the keys that hydration and serialization add."
  {:id                    ms/PositiveInt
   :created_at            ms/TemporalInstant
   :updated_at            ms/TemporalInstant
   :values                ms/FieldValues
   :human_readable_values [:schema {:default []} ::field-values.human-readable-values]
   :field_id              ::lib.schema.id/field
   :has_more_values       [:boolean {:default false}]
   :type                  [:schema {:default :full} ::lib.schema.common/keyword]
   :hash_key              :string
   :last_used_at          ms/TemporalInstant
   :last_scanned_at       ms/TemporalInstant
   :serdes/meta           ::models.schema/external-meta})

(mr/def ::field-values
  "A FieldValues as selected from the app DB: every column of `:metabase_fieldvalues`."
  [:merge
   [:map {:closed true :decode/normalize {:leave check-human-readable-values-cover-values}}]
   (mu/map-of
    field-values-properties
    {:required [:id]
     :optional [:created_at :updated_at :values :human_readable_values :field_id :has_more_values :type :hash_key
                :last_used_at :last_scanned_at]})])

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
  [:merge
   [:map {:closed true :decode/normalize {:leave check-human-readable-values-cover-values}}]
   ::field-values])

(mr/def ::field-values.create
  "What a caller gives to create a FieldValues: the columns of an update without the `:id`, and its Field."
  [:merge
   [:map {:closed true :decode/normalize {:leave check-human-readable-values-cover-values}}]
   (mu/map-of
    field-values-properties
    {:required [:field_id]
     :optional [:created_at :updated_at :values :human_readable_values :has_more_values :type :hash_key
                :last_used_at :last_scanned_at]})])

(def ^:private table-user-settings-properties
  "The schema of each property of a TableUserSettings, with the keys that hydration and serialization add."
  {:id                      pos-int?
   :table_id                ::lib.schema.id/table
   :created_at              ms/TemporalInstant
   :updated_at              ms/TemporalInstant
   :display_name            :string
   :description             :string
   :entity_type             ::lib.schema.common/keyword
   :caveats                 :string
   :points_of_interest      :string
   :data_layer              ::lib.schema.common/keyword
   :data_source             ::lib.schema.common/keyword
   :owner_email             :string
   :owner_user_id           ::lib.schema.id/user
   :field_order             ::lib.schema.common/keyword
   :show_in_getting_started :boolean
   :data_authority          ::lib.schema.common/keyword
   :is_published            :boolean
   :collection_id           ::lib.schema.id/collection
   :description_set         [:boolean {:default false}]
   :caveats_set             :boolean
   :points_of_interest_set  :boolean
   :data_layer_set          [:boolean {:default false}]
   :data_source_set         [:boolean {:default false}]
   :required_filter_field_id ::lib.schema.id/field
   :required_filter_default :map
   :required_filter_set_at  ms/TemporalInstant
   :required_filter_set     [:boolean {:default false}]
   :default_segment_id      ::lib.schema.id/segment
   :table                   [:ref ::table]
   :collection              :metabase.collections.schema/collection-or-root
   :serdes/meta             ::models.schema/external-meta})

(mr/def ::table-user-settings
  "A TableUserSettings as selected from the app DB: every column of `:metabase_table_user_settings`."
  (mu/map-of
   table-user-settings-properties
   {:optional         [:table_id :created_at :updated_at :display_name :description :entity_type :caveats
                       :points_of_interest :data_layer :data_source :owner_email :owner_user_id :field_order
                       :show_in_getting_started :data_authority :is_published :collection_id :table :collection
                       :required_filter_field_id :required_filter_default :required_filter_set_at
                       :default_segment_id]
    :optional-not-nil [:id :description_set :caveats_set :points_of_interest_set :data_layer_set :data_source_set
                       :required_filter_set]}))

(mr/def ::table-user-settings.update
  "What an update of a TableUserSettings takes: its `:id` and the columns of `:metabase_table_user_settings` to
  change, each optional."
  (mu/map-of
   table-user-settings-properties
   {:required         [:id]
    :optional         [:table_id :created_at :updated_at :display_name :description :entity_type :caveats
                       :points_of_interest :data_layer :data_source :owner_email :owner_user_id :field_order
                       :show_in_getting_started :data_authority :is_published :collection_id
                       :required_filter_field_id :required_filter_default :required_filter_set_at
                       :default_segment_id]
    :optional-not-nil [:description_set :caveats_set :points_of_interest_set :data_layer_set :data_source_set
                       :required_filter_set]}))

(mr/def ::table-user-settings.create
  "What a caller gives to create a TableUserSettings: the columns of an update without the `:id`, and its Table."
  (mu/map-of
   table-user-settings-properties
   {:required         [:table_id]
    :optional         [:created_at :updated_at :display_name :description :entity_type :caveats :points_of_interest
                       :data_layer :data_source :owner_email :owner_user_id :field_order :show_in_getting_started
                       :data_authority :is_published :collection_id
                       :required_filter_field_id :required_filter_default :required_filter_set_at
                       :default_segment_id]
    :optional-not-nil [:description_set :caveats_set :points_of_interest_set :data_layer_set :data_source_set
                       :required_filter_set]}))

(def ^:private table-properties
  "The schema of each property of a Table, with the keys that hydration and serialization add."
  {:id                      ::lib.schema.id/table
   :created_at              ms/TemporalInstant
   :updated_at              ms/TemporalInstant
   :name                    :string
   :description             :string
   :entity_type             ::lib.schema.common/keyword
   :active                  :boolean
   :db_id                   ::lib.schema.id/database
   :display_name            :string
   :schema                  :string
   :points_of_interest      :string
   :caveats                 :string
   :show_in_getting_started [:boolean {:default false}]
   :field_order             [:schema {:default :database} ::lib.schema.common/keyword]
   :initial_sync_status     [:or :keyword :string]
   :is_upload               [:boolean {:default false}]
   :database_require_filter :boolean
   :estimated_row_count     :int
   :view_count              :int
   :is_defective_duplicate  :boolean
   :deactivated_at          ms/TemporalInstant
   :archived_at             ms/TemporalInstant
   :is_writable             :boolean
   :data_authority          [:schema {:default :unconfigured} ::lib.schema.common/keyword]
   :data_source             ::lib.schema.common/keyword
   :data_layer              [:schema {:default :internal} ::lib.schema.common/keyword]
   :owner_email             :string
   :owner_user_id           ::lib.schema.id/user-or-older-export-id
   :transform_target        :boolean
   :required_filter_field_id ::lib.schema.id/field
   :required_filter_default :map
   :required_filter_set_at  ms/TemporalInstant
   :default_segment_id      ::lib.schema.id/segment
   :unique_table_helper     :string
   :db                      [:ref :metabase.warehouses.schema/database]
   :fields                  [:sequential ::field]
   :transform               [:ref :metabase.transforms.schema/transform]
   :collection              :metabase.collections.schema/collection-or-root
   :can_query               :boolean
   :can_write               :boolean
   :owner                   [:map {:closed true}
                             [:id          {:optional true} ::lib.schema.id/user]
                             [:email       {:optional true} :string]
                             [:first_name  {:optional true} [:maybe :string]]
                             [:last_name   {:optional true} [:maybe :string]]
                             [:common_name {:optional true} [:maybe :string]]]
   :serdes/meta             ::models.schema/external-meta})

(mr/def ::table
  "A Table as selected from the app DB: every column of `:metabase_table`."
  (mu/map-of
   table-properties
   {:required [:id]
    :optional [:created_at :updated_at :name :description :entity_type :active :db_id :display_name :schema
               :points_of_interest :caveats :show_in_getting_started :field_order :initial_sync_status :is_upload
               :database_require_filter :estimated_row_count :view_count :is_defective_duplicate :deactivated_at
               :archived_at :is_writable :data_authority :data_source :data_layer :owner_email :owner_user_id
               :transform_target :unique_table_helper :db :fields :transform :collection :can_query :can_write
               :owner :required_filter_field_id :required_filter_default :required_filter_set_at
               :default_segment_id]}))

(mr/def ::table.update
  "What an update of a Table takes: its `:id` and the columns of `:metabase_table` to change, each optional."
  (mu/map-of
   table-properties
   {:required [:id]
    :optional [:created_at :updated_at :name :description :entity_type :active :db_id :display_name :schema
               :points_of_interest :caveats :show_in_getting_started :field_order :initial_sync_status :is_upload
               :database_require_filter :estimated_row_count :view_count :is_defective_duplicate :deactivated_at
               :archived_at :is_writable :data_authority :data_source :data_layer :owner_email :owner_user_id
               :transform_target :required_filter_field_id :required_filter_default
               :required_filter_set_at]}))

(mr/def ::table.create
  "What a caller gives to create a Table: the columns of an update without the `:id`, and its Database and name."
  (mu/map-of
   table-properties
   {:required [:name :db_id]
    :optional [:created_at :updated_at :description :entity_type :active :display_name :schema :points_of_interest
               :caveats :show_in_getting_started :field_order :initial_sync_status :is_upload
               :database_require_filter :estimated_row_count :view_count :is_defective_duplicate :deactivated_at
               :archived_at :is_writable :data_authority :data_source :data_layer :owner_email :owner_user_id
               :transform_target :required_filter_field_id :required_filter_default
               :required_filter_set_at]}))

(mr/def ::external-dimension
  "A Dimension as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib.schema.id/external-registry}
   [:merge
    [:map {:closed true :decode/normalize {:leave check-external-dimension-field}}]
    (mu/map-of
     dimension-properties
     {:required [:name :type :entity_id :field_id]
      :optional [:human_readable_field_id :serdes/meta]})]])

(mr/def ::external-nested-dimension
  "A Dimension as older exports write it, nested in its Field."
  [:schema {:registry lib.schema.id/external-registry}
   [:merge
    [:map {:closed true :decode/normalize {:leave check-external-dimension-field}}]
    (mu/map-of
     dimension-properties
     {:required [:name :type :entity_id]
      :optional [:field_id :human_readable_field_id :serdes/meta]})]])

(defn- display-name
  "The display name a Table or Field named `entity-name` gets when it has none."
  [entity-name]
  (u.humanization/name->human-readable-name (setting/get :humanization-strategy) entity-name))

(defn- add-display-name
  "The serialized Table or Field `entity` with the display name of its name when it has none, as an import gives it."
  [{entity-name :name, :as entity}]
  (cond-> entity
    (and (map? entity) (nil? (:display_name entity)) (string? entity-name))
    (assoc :display_name (display-name entity-name))))

(defn- add-effective-type
  "The serialized `field` with the effective type an import gives it: that of its coercion strategy when it has none,
  and its base type when it has no coercion strategy."
  [{:keys [base_type effective_type coercion_strategy] :as field}]
  (let [type-of #(when ((some-fn string? keyword?) %) (keyword %))]
    (cond
      (and coercion_strategy (nil? effective_type))
      (m/assoc-some field :effective_type (some-> (type-of coercion_strategy) types/effective-type-for-coercion))

      (and (nil? coercion_strategy) effective_type base_type
           (isa? (type-of effective_type) :type/*) (isa? (type-of base_type) :type/*))
      (assoc field :effective_type base_type)

      :else
      field)))

(mr/def ::external-field
  "A Field as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib.schema.id/external-registry}
   [:merge
    [:map {:closed true, :decode/normalize {:leave (comp add-effective-type add-display-name)}}]
    (mu/map-of
     (assoc field-properties :dimensions [:sequential [:ref ::external-nested-dimension]])
     {:required [:name :base_type :active :preview_display :table_id :database_type :database_required
                 :json_unfolding :database_is_auto_increment :position :database_position :visibility_type]
      :optional [:semantic_type :description :parent_id :display_name :fk_target_field_id :points_of_interest :caveats
                 :has_field_values :settings :effective_type :coercion_strategy :nfc_path :database_indexed
                 :database_partitioned :database_is_pk :database_is_nullable :database_is_generated :database_default
                 :data_sensitivity :dimensions :serdes/meta]})]])

(mr/def ::external-field-user-settings
  "A FieldUserSettings as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib.schema.id/external-registry}
   (mu/map-of
    field-user-settings-properties
    {:required [:field_id :description_set :semantic_type_set :fk_target_field_id_set]
     :optional [:semantic_type :description :display_name :visibility_type :fk_target_field_id :has_field_values
                :effective_type :coercion_strategy :caveats :points_of_interest :json_unfolding :settings
                :data_sensitivity :custom_position :serdes/meta]})])

(mr/def ::external-field-values
  "A FieldValues as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib.schema.id/external-registry}
   [:merge
    [:map {:closed true :decode/normalize {:leave check-human-readable-values-cover-values}}]
    (mu/map-of
     field-values-properties
     {:required [:field_id :has_more_values :human_readable_values :type]
      :optional [:values :hash_key :serdes/meta]})]])

(mr/def ::external-table-user-settings
  "A TableUserSettings as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib.schema.id/external-registry}
   (mu/map-of
    (assoc table-user-settings-properties :required_filter_default ::lib.schema.metadata/table.required-filter-default)
    {:required [:table_id :description_set :data_layer_set :data_source_set :required_filter_set]
     :optional [:display_name :description :entity_type :caveats :points_of_interest :data_layer :data_source
                :owner_email :owner_user_id :field_order :show_in_getting_started :data_authority :is_published
                :collection_id :serdes/meta :required_filter_field_id :required_filter_default
                :default_segment_id]})])

(mr/def ::external-table
  "A Table as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib.schema.id/external-registry}
   [:merge
    [:map {:closed true, :decode/normalize {:leave add-display-name}}]
    (mu/map-of
     (assoc table-properties
            :deactivated_at ::models.schema/external-date
            :archived_at    ::models.schema/external-date
            :required_filter_default ::lib.schema.metadata/table.required-filter-default)
     {:required [:name :active :db_id :show_in_getting_started :is_upload :field_order :data_authority :data_layer]
      :optional [:description :entity_type :display_name :schema :points_of_interest :caveats :database_require_filter
                 :deactivated_at :archived_at :is_writable :data_source :owner_email :owner_user_id :serdes/meta
                 :required_filter_field_id :required_filter_default]})]])

(ns metabase.warehouses.schema
  "Malli schemas for the warehouses module."
  (:require
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.schema :as models.schema]
   [metabase.util.cron]
   [metabase.util.i18n :refer [deferred-tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::database.undecryptable-column
  "An encrypted JSON column of a Database read without the key that encrypted it, which the model's transform logs and
  returns as the raw ciphertext string."
  :string)

(mr/def ::database.connection-details
  (mu/with-api-error-message
   [:map {:closed false, :description "database connection details, keyed by the driver's connection properties"}]
   (deferred-tru "Value must be a map.")))

(mr/def ::database.local-settings
  (mu/with-api-error-message
   [:map {:closed false, :description "database-local settings, keyed by the settings registry"}]
   (deferred-tru "Value must be a map.")))

(mr/def ::database.details
  "The `:details` column of a Database, decoded."
  [:or ::database.connection-details ::database.undecryptable-column])

(mr/def ::database.settings
  "The `:settings` column of a Database, decoded."
  [:or ::database.local-settings ::database.undecryptable-column])

(mr/def ::database.dbms-version
  "The `:dbms_version` column of a Database, decoded."
  [:map {:closed true}
   [:flavor           {:optional true} :string]
   [:version          {:optional true} :string]
   [:semantic-version {:optional true} [:or
                                        [:sequential :int]
                                        [:map {:closed true} [:major :int] [:minor :int]]]]
   [:cloud            {:optional true} :boolean]
   [:single-node      {:optional true} :boolean]
   [:chained-ctes     {:optional true} :boolean]])

(mr/def ::database.write-data-details
  "The `:write_data_details` column of a Database, decoded."
  [:or ::database.connection-details ::database.undecryptable-column])

(mr/def ::database.admin-details
  "The `:admin_details` column of a Database, decoded."
  [:or ::database.connection-details ::database.undecryptable-column])

(mr/def ::database.row
  "Every column of a Database, with its default if it has one. The schemas of a Database select theirs from it and
  say which they require."
  [:map {:closed true}
   [:id                          ::lib.schema.id/database]
   [:created_at                  [:maybe ms/TemporalInstant]]
   [:updated_at                  [:maybe ms/TemporalInstant]]
   [:name                        :string]
   [:description                 [:maybe :string]]
   [:details                     [:maybe ::database.details]]
   [:engine                      [:maybe ::lib.schema.common/keyword]]
   [:is_sample                   [:maybe :boolean]]
   [:is_full_sync                [:boolean {:default true}]]
   [:points_of_interest          [:maybe :string]]
   [:caveats                     [:maybe :string]]
   [:metadata_sync_schedule      [:maybe :string]]
   [:cache_field_values_schedule [:maybe :string]]
   [:timezone                    [:maybe :string]]
   [:default_schema              [:maybe :string]]
   [:is_on_demand                [:boolean {:default false}]]
   [:auto_run_queries            [:boolean {:default true}]]
   [:refingerprint               [:maybe :boolean]]
   [:cache_ttl                   [:maybe :int]]
   [:initial_sync_status         [:maybe [:string {:decode/normalize lib.schema.common/normalize-string-key}]]]
   [:initial_sync_error          [:maybe :string]]
   [:creator_id                  [:maybe ::lib.schema.id/user]]
   [:settings                    [:maybe ::database.settings]]
   [:dbms_version                [:maybe ::database.dbms-version]]
   [:is_audit                    [:boolean {:default false}]]
   [:uploads_enabled             [:boolean {:default false}]]
   [:uploads_schema_name         [:maybe :string]]
   [:uploads_table_prefix        [:maybe :string]]
   [:is_attached_dwh             [:boolean {:default false}]]
   [:router_database_id          [:maybe ::lib.schema.id/database]]
   [:provider_name               [:maybe :string]]
   [:write_data_details          [:maybe ::database.write-data-details]]
   [:admin_details               [:maybe ::database.admin-details]]
   [:is_stub                     [:maybe :boolean]]])

(mr/def ::database
  "A Database as selected from the app DB: every column of `:metabase_database`, plus `:features` added by the model's after-select hook."
  [:merge
   [:require-only ::database.row [:id]]
   [:map {:closed true}
    [:features                        {:optional true} [:maybe [:set :keyword]]]
    [:can-manage                      {:optional true} [:maybe :boolean]]
    [:can_upload                      {:optional true} [:maybe :boolean]]
    [:can_write                       {:optional true} [:maybe :boolean]]
    [:can_query                       {:optional true} [:maybe :boolean]]
    [:tables                          {:optional true} [:maybe [:sequential [:ref :metabase.warehouse-schema.schema/table]]]]
    [:native_permissions              {:optional true} [:maybe [:enum :write :none]]]
    [:router_user_attribute           {:optional true} [:maybe :string]]
    [:router_anonymous_access_granted {:optional true} [:maybe :boolean]]
    [:schedules                       {:optional true} [:maybe [:map {:closed true}
                                                                [:metadata_sync      :metabase.util.cron/ScheduleMap]
                                                                [:cache_field_values [:maybe :metabase.util.cron/ScheduleMap]]]]]
    [:transforms_permissions          {:optional true} [:maybe [:enum :write :none]]]]])

(mr/def ::database.update
  "What an update of a Database takes: its `:id` and the columns of `:metabase_database` to change, each optional."
  [:partial
   [:select-keys ::database.row
    [:id :created_at :updated_at :name :description :details :engine :is_sample :is_full_sync :points_of_interest
     :caveats :metadata_sync_schedule :cache_field_values_schedule :timezone :default_schema :is_on_demand
     :auto_run_queries :refingerprint :cache_ttl :initial_sync_status :initial_sync_error :creator_id :settings
     :dbms_version :is_audit :uploads_enabled :uploads_schema_name :uploads_table_prefix :is_attached_dwh
     :router_database_id :provider_name :write_data_details :admin_details :is_stub]]
   [:id]])

(mr/def ::database.create
  "What a caller gives to create a Database: the columns of an update, with an `:id` only for a Database whose id is
  fixed, and its name and engine."
  [:partial
   [:select-keys ::database.row
    [:created_at :updated_at :name :description :details :engine :is_sample :is_full_sync :points_of_interest
     :caveats :metadata_sync_schedule :cache_field_values_schedule :timezone :default_schema :is_on_demand
     :auto_run_queries :refingerprint :cache_ttl :initial_sync_status :initial_sync_error :creator_id :settings
     :dbms_version :is_audit :uploads_enabled :uploads_schema_name :uploads_table_prefix :is_attached_dwh
     :router_database_id :provider_name :write_data_details :admin_details :is_stub :id]]
   [:name :engine]
   [:id]])

(mr/def ::database-or-metadata
  "A Database as an app DB row or as Lib metadata."
  [:multi {:dispatch (fn [x] (if (:lib/type x) :lib-metadata :row))}
   [:lib-metadata :metabase.lib.schema.metadata/database]
   [:row          ::database]])

(mr/def ::external-database
  "A Database as serialization writes it, with portable references in place of ids. Connection details and sync
  schedules are never exported, but older files may carry them."
  [:schema {:registry lib.schema.id/external-registry}
   [:merge
    [:require-only
     [:select-keys ::database.row [:auto_run_queries :caveats :description :engine :is_audit :is_attached_dwh
                                   :is_full_sync :is_on_demand :default_schema :name :points_of_interest
                                   :refingerprint :settings :timezone :uploads_enabled :uploads_schema_name
                                   :uploads_table_prefix :cache_field_values_schedule :metadata_sync_schedule :details
                                   :write_data_details :admin_details :creator_id :router_database_id :initial_sync_status
                                   :is_sample :is_stub]]
     [:name :auto_run_queries :is_full_sync :is_on_demand :is_attached_dwh :is_audit :uploads_enabled]]
    [:map {:closed true}
     [:serdes/meta {:optional true} ::models.schema/external-meta]]]])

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

(def ^:private properties
  "The schema of each property of a Database, with the keys that hydration and serialization add."
  {:id                              ::lib.schema.id/database
   :created_at                      ms/TemporalInstant
   :updated_at                      ms/TemporalInstant
   :name                            :string
   :description                     :string
   :details                         ::database.details
   :engine                          ::lib.schema.common/keyword
   :is_sample                       :boolean
   :is_full_sync                    [:boolean {:default true}]
   :points_of_interest              :string
   :caveats                         :string
   :metadata_sync_schedule          :string
   :cache_field_values_schedule     :string
   :timezone                        :string
   :default_schema                  :string
   :is_on_demand                    [:boolean {:default false}]
   :auto_run_queries                [:boolean {:default true}]
   :refingerprint                   :boolean
   :cache_ttl                       :int
   :initial_sync_status             [:string {:decode/normalize lib.schema.common/normalize-string-key}]
   :initial_sync_error              :string
   :field_values_scan_due_at        ms/TemporalInstant
   :creator_id                      ::models.schema/creator-id
   :settings                        ::database.settings
   :dbms_version                    ::database.dbms-version
   :is_audit                        [:boolean {:default false}]
   :uploads_enabled                 [:boolean {:default false}]
   :uploads_schema_name             :string
   :uploads_table_prefix            :string
   :is_attached_dwh                 [:boolean {:default false}]
   :router_database_id              ::lib.schema.id/database
   :provider_name                   :string
   :write_data_details              ::database.write-data-details
   :admin_details                   ::database.admin-details
   :is_stub                         :boolean
   :features                        [:set :keyword]
   :can-manage                      :boolean
   :can_upload                      :boolean
   :can_write                       :boolean
   :can_query                       :boolean
   :tables                          [:sequential [:ref :metabase.warehouse-schema.schema/table]]
   :native_permissions              [:enum :write :none]
   :router_user_attribute           :string
   :router_anonymous_access_granted :boolean
   :schedules                       [:map {:closed true}
                                     [:metadata_sync      :metabase.util.cron/ScheduleMap]
                                     [:cache_field_values [:maybe :metabase.util.cron/ScheduleMap]]]
   :transforms_permissions          [:enum :write :none]
   :serdes/meta                     ::models.schema/external-meta})

(mr/def ::database
  "A Database as selected from the app DB: every column of `:metabase_database`, plus `:features` added by the model's after-select hook."
  (mu/map-of
   properties
   {:required [:id]
    :optional [:created_at :updated_at :name :description :details :engine :is_sample :is_full_sync
               :points_of_interest :caveats :metadata_sync_schedule :cache_field_values_schedule :timezone
               :default_schema :is_on_demand :auto_run_queries :refingerprint :cache_ttl :initial_sync_status
               :initial_sync_error :field_values_scan_due_at :creator_id :settings :dbms_version :is_audit :uploads_enabled
               :uploads_schema_name :uploads_table_prefix :is_attached_dwh :router_database_id :provider_name
               :write_data_details :admin_details :is_stub :features :can-manage :can_upload :can_write :can_query
               :tables :native_permissions :router_user_attribute :router_anonymous_access_granted :schedules
               :transforms_permissions]}))

(mr/def ::database.update
  "What an update of a Database takes: its `:id` and the columns of `:metabase_database` to change, each optional."
  (mu/map-of
   properties
   {:required [:id]
    :optional [:created_at :updated_at :name :description :details :engine :is_sample :is_full_sync
               :points_of_interest :caveats :metadata_sync_schedule :cache_field_values_schedule :timezone
               :default_schema :is_on_demand :auto_run_queries :refingerprint :cache_ttl :initial_sync_status
               :initial_sync_error :field_values_scan_due_at :creator_id :settings :dbms_version :is_audit :uploads_enabled
               :uploads_schema_name :uploads_table_prefix :is_attached_dwh :router_database_id :provider_name
               :write_data_details :admin_details :is_stub]}))

(mr/def ::database.create
  "What a caller gives to create a Database: the columns of an update, with an `:id` only for a Database whose id is
  fixed, and its name and engine."
  (mu/map-of
   properties
   {:required         [:name :engine]
    :optional         [:created_at :updated_at :description :details :is_sample :is_full_sync :points_of_interest
                       :caveats :metadata_sync_schedule :cache_field_values_schedule :timezone :default_schema
                       :is_on_demand :auto_run_queries :refingerprint :cache_ttl :initial_sync_status
                       :initial_sync_error :creator_id :settings :dbms_version :is_audit :uploads_enabled
                       :uploads_schema_name :uploads_table_prefix :is_attached_dwh :router_database_id :provider_name
                       :write_data_details :admin_details :is_stub]
    :optional-not-nil [:id]}))

(mr/def ::database-or-metadata
  "A Database as an app DB row or as Lib metadata."
  [:multi {:dispatch (fn [x] (if (:lib/type x) :lib-metadata :row))}
   [:lib-metadata :metabase.lib.schema.metadata/database]
   [:row          ::database]])

(mr/def ::external-database
  "A Database as serialization writes it, with portable references in place of ids. Connection details and sync
  schedules are never exported, but older files may carry them."
  [:schema {:registry lib.schema.id/external-registry}
   (mu/map-of
    (assoc properties :settings [:schema {:decode/normalize not-empty} ::database.settings])
    {:required [:name :is_full_sync :is_on_demand :auto_run_queries :is_audit :uploads_enabled :is_attached_dwh]
     :optional [:description :details :engine :is_sample :points_of_interest :caveats :metadata_sync_schedule
                :cache_field_values_schedule :timezone :default_schema :refingerprint :initial_sync_status
                :creator_id :settings :uploads_schema_name :uploads_table_prefix :router_database_id
                :write_data_details :admin_details :is_stub :serdes/meta]})])

(ns metabase.cloud-migration.schema
  "Malli schemas for the cloud-migration module."
  (:require
   [metabase.models.schema :as models.schema]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(def ^:private properties
  "The schema of each property of a CloudMigration."
  {:external_id :string
   :upload_url  :string
   :state       [:or :keyword :string]
   :progress    :int
   :created_at  ms/TemporalInstant
   :updated_at  ms/TemporalInstant
   :id          ms/PositiveInt})

(mr/def ::cloud-migration
  "A CloudMigration as selected from the app DB: every column of `:cloud_migration`."
  (models.schema/map-of
   properties
   {:required [:id]
    :optional [:external_id :upload_url :state :progress :created_at :updated_at]}))

(mr/def ::cloud-migration.update
  "What an update (or insert) of a CloudMigration accepts: every column of `:cloud_migration` except `id`, all optional."
  (models.schema/map-of
   properties
   {:optional [:external_id :upload_url :state :progress :created_at :updated_at]}))

(mr/def ::cloud-migration.create
  "What starting a CloudMigration takes: the id and upload URL the Store gave it."
  (models.schema/map-of
   (assoc properties :external_id [:or :string :int])
   {:optional [:external_id :upload_url]}))

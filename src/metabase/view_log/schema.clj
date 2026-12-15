(ns metabase.view-log.schema
  "Malli schemas for the view-log module."
  (:require
   [malli.util :as mut]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.schema :as models.schema]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::view-log.metadata
  "The `:metadata` column of a ViewLog, decoded."
  [:map {:closed true}])

(def ^:private properties
  "The schema of each property of a ViewLog."
  {:id                          ms/PositiveInt
   :user_id                     ::lib.schema.id/user
   :model                       [:or :keyword :string]
   :model_id                    :int
   :timestamp                   ms/TemporalInstant
   :metadata                    ::view-log.metadata
   :has_access                  :boolean
   :context                     [:or :keyword :string]
   :embedding_client            :string
   :embedding_sdk_version       :string
   :auth_method                 [:or :keyword :string]
   :tenant_id                   ms/PositiveInt
   :embedding_hostname          :string
   :embedding_path              :string
   :user_agent                  :string
   :ip_address                  :string
   :sanitized_user_agent        :string
   :embedding_route             :string
   :metabase_version            :string
   :embedding_client_identifier :string})

(mr/def ::view-log.update
  "A ViewLog by its `id` with the columns to change, each optional."
  (models.schema/map-of
   properties
   {:required [:id]
    :optional [:user_id :model :model_id :timestamp :metadata :has_access :context :embedding_client
               :embedding_sdk_version :auth_method :tenant_id :embedding_hostname :embedding_path :user_agent
               :ip_address :sanitized_user_agent :embedding_route :metabase_version :embedding_client_identifier]}))

(mr/def ::view-log.create
  "What a caller gives to create a ViewLog: the columns of an update without the `:id`."
  (models.schema/map-of
   properties
   {:optional [:user_id :model :model_id :timestamp :metadata :has_access :context :embedding_client
               :embedding_sdk_version :auth_method :tenant_id :embedding_hostname :embedding_path :user_agent
               :ip_address :sanitized_user_agent :embedding_route :metabase_version :embedding_client_identifier]}))

(mr/def ::view-log
  "A ViewLog as selected from the app DB: every column of `:view_log`."
  ::view-log.update)

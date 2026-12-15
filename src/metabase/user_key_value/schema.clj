(ns metabase.user-key-value.schema
  "Malli schemas for the user-key-value module."
  (:require
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.schema :as models.schema]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(def ^:private properties
  "The schema of each property of an UserKeyValue."
  {:user_id    ::lib.schema.id/user
   :namespace  :string
   :key        :string
   :value      :string
   :created_at ms/TemporalInstant
   :updated_at ms/TemporalInstant
   :expires_at ms/TemporalInstant
   :id         ms/PositiveInt})

(mr/def ::user-key-value
  "A UserKeyValue as selected from the app DB: every column of `:user_key_value`."
  (models.schema/map-of
   properties
   {:required [:id]
    :optional [:user_id :namespace :key :value :created_at :updated_at :expires_at]}))

(mr/def ::user-key-value.update
  "What an update (or insert) of a UserKeyValue accepts: every column of `:user_key_value` except `id`, all optional."
  (models.schema/map-of
   properties
   {:optional [:user_id :namespace :key :value :created_at :updated_at :expires_at]}))

(mr/def ::value.object
  "A JSON object a client stores under a user key, kept as it arrived."
  [:map {:closed false, :description "a JSON object user key value"}])

(ns metabase.secrets.schema
  "Malli schemas for the secrets module."
  (:require
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.schema :as models.schema]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::secret
  "A Secret as selected from the app DB: every column of `:secret`."
  ::secret.update)

(def ^:private properties
  "The schema of each property of a Secret."
  {:id         ms/PositiveInt
   :version    :int
   :creator_id ::lib.schema.id/user
   :created_at ms/TemporalInstant
   :updated_at ms/TemporalInstant
   :name       :string
   :kind       [:or :keyword :string]
   :source     [:or :keyword :string]
   :value      [:or bytes? :string]})

(mr/def ::secret.update
  "What an update of a Secret takes: its `:id` and the columns of `:secret` to change, each optional."
  (models.schema/map-of
   properties
   {:required [:id]
    :optional [:version :creator_id :created_at :updated_at :name :kind :source :value]}))

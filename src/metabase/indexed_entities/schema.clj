(ns metabase.indexed-entities.schema
  "Malli schemas for the indexed-entities module."
  (:require
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.schema :as models.schema]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::model-index.pk-ref
  "The `:pk_ref` column of a ModelIndex, decoded."
  [:vector [:maybe ::lib.schema.common/open-json]])

(mr/def ::model-index.value-ref
  "The `:value_ref` column of a ModelIndex, decoded."
  [:vector [:maybe ::lib.schema.common/open-json]])

(def ^:private model-index-properties
  "The schema of each property of a ModelIndex."
  {:id         ms/PositiveInt
   :model_id   :int
   :pk_ref     ::model-index.pk-ref
   :value_ref  ::model-index.value-ref
   :schedule   :string
   :state      :string
   :indexed_at ms/TemporalInstant
   :error      :string
   :created_at ms/TemporalInstant
   :creator_id ::lib.schema.id/user
   :model-id   ms/PositiveInt
   :pk-ref     ::model-index.pk-ref
   :value-ref  ::model-index.value-ref
   :creator-id ::lib.schema.id/user})

(mr/def ::model-index.update
  "A ModelIndex by its `id` with the columns to change, each optional."
  (models.schema/map-of
   model-index-properties
   {:required [:id]
    :optional [:model_id :pk_ref :value_ref :schedule :state :indexed_at :error :created_at :creator_id]}))

(mr/def ::model-index
  "A ModelIndex as selected from the app DB: every column of `:model_index`."
  ::model-index.update)

(mr/def ::model-index.create
  "What a caller gives to create a ModelIndex: its model, the refs of its primary key and value, and its creator."
  (models.schema/map-of
   model-index-properties
   {:required [:model-id :pk-ref :value-ref :creator-id]}))

(def ^:private model-index-value-properties
  "The schema of each property of a ModelIndexValue."
  {:model_index_id ms/PositiveInt
   :model_pk       :int
   :name           :string})

(mr/def ::model-index-value
  "A ModelIndexValue as selected from the app DB: every column of `:model_index_value`."
  (models.schema/map-of
   model-index-value-properties
   {:optional [:model_index_id :model_pk :name]}))

(mr/def ::model-index-value.update
  "What an update (or insert) of a ModelIndexValue accepts: every column of `:model_index_value` except `id`, all optional."
  (models.schema/map-of
   model-index-value-properties
   {:optional [:model_index_id :model_pk :name]}))

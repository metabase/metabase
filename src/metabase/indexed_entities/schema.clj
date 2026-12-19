(ns metabase.indexed-entities.schema
  "Malli schemas for the indexed-entities module."
  (:require
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::model-index.pk-ref
  "The `:pk_ref` column of a RecordIndex, decoded."
  [:vector [:maybe ::lib.schema.common/open-json]])

(mr/def ::model-index.value-ref
  "The `:value_ref` column of a RecordIndex, decoded."
  [:vector [:maybe ::lib.schema.common/open-json]])

(def ^:private model-index-properties
  "The schema of each property of a RecordIndex."
  {:id         ms/PositiveInt
   :model_id   :int
   :field_id   ::lib.schema.id/field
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
  "A RecordIndex by its `id` with the columns to change, each optional."
  (mu/map-of
   model-index-properties
   {:required [:id]
    :optional [:model_id :field_id :pk_ref :value_ref :schedule :state :indexed_at :error :created_at :creator_id]}))

(mr/def ::model-index
  "A RecordIndex as selected from the app DB: every column of `:record_index`."
  ::model-index.update)

(mr/def ::model-index.create
  "What a caller gives to create a RecordIndex: its model, the refs of its primary key and value, and its creator."
  (mu/map-of
   model-index-properties
   {:required [:model-id :pk-ref :value-ref :creator-id]}))

(mr/def ::field-index.create
  "What a caller gives to create the RecordIndex of a Field: the Field, and its creator when a user turned it on."
  (mu/map-of
   model-index-properties
   {:required [:field_id]
    :optional [:creator_id]}))

(def ^:private model-index-value-properties
  "The schema of each property of a RecordIndexValue."
  {:model_index_id ms/PositiveInt
   :model_pk       :int
   :name           :string})

(mr/def ::model-index-value
  "A RecordIndexValue as selected from the app DB: every column of `:record_index_value`."
  (mu/map-of
   model-index-value-properties
   {:optional [:model_index_id :model_pk :name]}))

(mr/def ::model-index-value.update
  "What an update (or insert) of a RecordIndexValue accepts: every column of `:record_index_value` except `id`, all optional."
  ::model-index-value)

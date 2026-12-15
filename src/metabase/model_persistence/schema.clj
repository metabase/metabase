(ns metabase.model-persistence.schema
  "Malli schemas for the model-persistence module."
  (:require
   [malli.util :as mut]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.models.schema :as models.schema]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::persisted-info.definition
  "The `:definition` column of a PersistedInfo, decoded."
  ::lib.schema.metadata/persisted-info.definition)

(mr/def ::persisted-info
  "A PersistedInfo as selected from the app DB: every column of `:persisted_info`."
  ::persisted-info.update)

(def ^:private properties
  "The schema of each property of a PersistedInfo."
  {:id              ms/PositiveInt
   :database_id     ::lib.schema.id/database
   :card_id         ::lib.schema.id/card
   :question_slug   :string
   :table_name      :string
   :definition      ::persisted-info.definition
   :query_hash      :string
   :active          :boolean
   :state           :string
   :refresh_begin   ms/TemporalInstant
   :refresh_end     ms/TemporalInstant
   :state_change_at ms/TemporalInstant
   :error           :string
   :created_at      ms/TemporalInstant
   :creator_id      ::lib.schema.id/user})

(mr/def ::persisted-info.update
  "What an update of a PersistedInfo takes: its `:id` and the columns of `:persisted_info` to change, each optional."
  (models.schema/map-of
   properties
   {:required [:id]
    :optional [:database_id :card_id :question_slug :table_name :definition :query_hash :active :state
               :refresh_begin :refresh_end :state_change_at :error :created_at :creator_id]}))

(mr/def ::persisted-info.create
  "What a caller gives to create a PersistedInfo: the columns of an update without the `:id`, and its Database and
  Card."
  (models.schema/map-of
   properties
   {:required [:database_id :card_id]
    :optional [:question_slug :table_name :definition :query_hash :active :state :refresh_begin :refresh_end
               :state_change_at :error :created_at :creator_id]}))

(ns metabase-enterprise.table-remapping.schema
  (:require
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.schema :as models.schema]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::id
  "The ID of a TableRemapping."
  ms/PositiveInt)

(mr/def ::schema-name
  "The schema of a table, nil when its database has no schemas."
  [:maybe [:and ms/NonBlankString [:string {:max 254}]]])

(mr/def ::table-name
  "The name of a table."
  [:and ms/NonBlankString [:string {:max 254}]])

(def ^:private properties
  "The schema of each property of a TableRemapping."
  {:id              ::id
   :database_id     ::lib.schema.id/database
   :from_schema     ::schema-name
   :from_table_name ::table-name
   :to_schema       ::schema-name
   :to_table_name   ::table-name
   :creator_id      ::models.schema/creator-id
   :created_at      ms/TemporalInstant
   :updated_at      ms/TemporalInstant})

(mr/def ::table-remapping.create
  "What a caller gives to create a TableRemapping."
  (mu/map-of
   properties
   {:required [:database_id :from_schema :from_table_name :to_schema :to_table_name]
    :optional [:creator_id]}))

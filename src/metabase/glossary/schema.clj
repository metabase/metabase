(ns metabase.glossary.schema
  "Malli schemas for the glossary module."
  (:require
   [metabase.config.core :as config]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.schema :as models.schema]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::glossary.term
  ms/NonBlankString)

(mr/def ::glossary.definition
  ms/NonBlankString)

(def ^:private properties
  "The schema of each property of a Glossary, with the keys that hydration and serialization add."
  {:id          ms/PositiveInt
   :term        ::glossary.term
   :definition  ::glossary.definition
   :creator_id  ::models.schema/creator-id
   :entity_id   ms/NanoIdString
   :created_at  ms/TemporalInstant
   :updated_at  ms/TemporalInstant
   :serdes/meta ::models.schema/external-meta})

(mr/def ::glossary.update
  "A Glossary entry by its `id` with the columns to change, each optional."
  (mu/map-of
   properties
   {:required         [:id]
    :optional         [:creator_id :entity_id :created_at :updated_at]
    :optional-not-nil [:term :definition]}))

(mr/def ::glossary.create
  "What creating a Glossary takes: the columns of an update without the `:id` and the columns the product sets, and its
  term, definition and creator, and for an import its entity id."
  (mu/map-of
   properties
   {:required [:term :definition :creator_id]
    :optional [:entity_id]}))

(mr/def ::glossary
  "A Glossary as selected from the app DB: every column of `:glossary`."
  ::glossary.update)

(mr/def ::external-glossary
  "A Glossary as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib.schema.id/external-registry}
   (mu/map-of
    (assoc properties :creator_id [:schema {:default config/internal-mb-user-email} ::lib.schema.id/user])
    {:required [:term :definition :entity_id :creator_id]
     :optional [:serdes/meta]})])

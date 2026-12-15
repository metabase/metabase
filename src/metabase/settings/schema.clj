(ns metabase.settings.schema
  "Malli schemas for the settings module."
  (:require
   [metabase.models.schema :as models.schema]
   [metabase.util.malli.registry :as mr]))

(def ^:private properties
  "The schema of each property of a Setting, with the keys that hydration and serialization add."
  {:key            :string
   :value          :string
   :value_with_aad :string
   :serdes/meta    ::models.schema/external-meta})

(mr/def ::setting
  "A Setting as selected from the app DB: every column of `:setting`."
  (models.schema/map-of
   properties
   {:optional [:key :value :value_with_aad]}))

(mr/def ::setting.update
  "What an update (or insert) of a Setting accepts: every column of `:setting` except `id`, all optional."
  (models.schema/map-of
   properties
   {:optional [:key :value :value_with_aad]}))

(mr/def ::external-setting
  "A Setting as serialization writes it: its key, and its value as a string."
  (models.schema/map-of
   properties
   {:required [:key]
    :optional [:value :serdes/meta]}))

(mr/def ::setting-value.object
  "A JSON object a client sets a Setting to, whose keys the Setting owns."
  [:map {:closed false, :description "a JSON object setting value"}])

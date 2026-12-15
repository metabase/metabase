(ns metabase.content-translation.schema
  "Malli schemas for the content-translation module."
  (:require
   [metabase.models.schema :as models.schema]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(def ^:private properties
  "The schema of each property of a ContentTranslation."
  {:locale :string
   :msgid  :string
   :msgstr :string
   :id     ms/PositiveInt})

(mr/def ::content-translation
  "A ContentTranslation as selected from the app DB: every column of `:content_translation`."
  (models.schema/map-of
   properties
   {:required [:id]
    :optional [:locale :msgid :msgstr]}))

(mr/def ::content-translation.update
  "What an update (or insert) of a ContentTranslation accepts: every column of `:content_translation` except `id`, all optional."
  (models.schema/map-of
   properties
   {:optional [:locale :msgid :msgstr]}))

(mr/def ::content-translation.create
  "What a caller gives to create a ContentTranslation."
  (models.schema/map-of
   properties
   {:required [:locale :msgid :msgstr]}))

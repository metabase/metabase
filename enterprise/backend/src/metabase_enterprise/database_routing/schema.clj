(ns metabase-enterprise.database-routing.schema
  "Malli schemas for the database-routing module."
  (:require
   [malli.util :as mut]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.schema :as models.schema]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::database-router.user-attribute
  "The `:user_attribute` of a DatabaseRouter: the non-blank name of the user attribute it routes on."
  ms/NonBlankString)

(def ^:private properties
  "The schema of each property of a DatabaseRouter."
  {:id                       ms/PositiveInt
   :database_id              ::lib.schema.id/database
   :user_attribute           ::database-router.user-attribute
   :anonymous_access_granted :boolean})

(mr/def ::database-router
  "A DatabaseRouter as selected from the app DB: every column of `:db_router`."
  (models.schema/map-of
   properties
   {:required [:id]
    :non-nil  [:database_id :user_attribute :anonymous_access_granted]}))

(mr/def ::database-router.update
  "What an update of a DatabaseRouter takes: its `:id` and the columns to change, each optional."
  (models.schema/map-of
   properties
   {:required [:id]
    :non-nil  [:database_id :user_attribute :anonymous_access_granted]}))

(mr/def ::database-router.create
  "What creating a DatabaseRouter takes: the columns of an update without the `:id`, and the Database it routes and
  the user attribute it routes on."
  (models.schema/map-of
   properties
   {:required [:database_id :user_attribute]
    :non-nil  [:anonymous_access_granted]}))

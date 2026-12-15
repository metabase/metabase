(ns metabase.activity-feed.schema
  "Malli schemas for the activity-feed module."
  (:require
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.schema :as models.schema]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(def ^:private properties
  "The schema of each property of a RecentViews."
  {:user_id   ::lib.schema.id/user
   :model     [:or :keyword :string]
   :model_id  :int
   :timestamp ms/TemporalInstant
   :context   [:or :keyword :string]
   :id        ms/PositiveInt})

(mr/def ::recent-views
  "A RecentViews as selected from the app DB: every column of `:recent_views`."
  (models.schema/map-of
   properties
   {:required [:id]
    :optional [:user_id :model :model_id :timestamp :context]}))

(mr/def ::recent-views.update
  "What an update (or insert) of a RecentViews accepts: every column of `:recent_views` except `id`, all optional."
  (models.schema/map-of
   properties
   {:optional [:user_id :model :model_id :timestamp :context]}))

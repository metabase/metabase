(ns metabase.timeline.schema
  "Malli schemas for the timeline module."
  (:require
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.schema :as models.schema]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::name
  ms/NonBlankString)

(mr/def ::icon
  [:enum "star" "cake" "mail" "mail_at" "warning" "bell" "cloud" "info" "note" "event"])

(mr/def ::time-matters
  :boolean)

(def ^:private timeline-properties
  "The schema of each property of a Timeline, with the keys that hydration and serialization add."
  {:id                ms/PositiveInt
   :name              ::name
   :description       :string
   :icon              [:schema {:default "star"} ::icon]
   :collection_id     ::lib.schema.id/collection
   :archived          [:boolean {:default false}]
   :archived_directly [:boolean {:default false}]
   :creator_id        ::models.schema/creator-id
   :default           [:boolean {:default false}]
   :entity_id         ms/NanoIdString
   :created_at        ms/TemporalInstant
   :updated_at        ms/TemporalInstant
   :collection        :metabase.collections.schema/collection-or-root
   :serdes/meta       ::models.schema/external-meta
   :events            [:sequential {:default []} [:ref ::external-timeline-event]]})

(mr/def ::timeline
  "A Timeline as selected from the app DB: every column of `:timeline`."
  (mu/map-of
   timeline-properties
   {:required         [:id]
    :optional         [:description :collection_id :archived :archived_directly :creator_id :default :entity_id
                       :created_at :updated_at :collection]
    :optional-not-nil [:name :icon]}))

(mr/def ::timeline.update
  "A Timeline by its `id` with the columns to change, each optional."
  (mu/map-of
   timeline-properties
   {:required         [:id]
    :optional         [:description :collection_id :archived :archived_directly :creator_id :default :entity_id
                       :created_at :updated_at]
    :optional-not-nil [:name :icon]}))

(mr/def ::timeline.create
  "What a caller gives to create a Timeline: the columns of an update without the `:id`, and the name."
  (mu/map-of
   timeline-properties
   {:required         [:name]
    :optional         [:description :collection_id :archived :archived_directly :creator_id :default :entity_id]
    :optional-not-nil [:icon]}))

(def ^:private timeline-event-properties
  "The schema of each property of a TimelineEvent, with the keys that hydration and serialization add."
  {:id           ms/PositiveInt
   :timeline_id  ms/PositiveInt
   :name         ::name
   :description  :string
   :timestamp    ms/TemporalInstant
   :time_matters ::time-matters
   :timezone     :string
   :icon         ::icon
   :archived     [:boolean {:default false}]
   :creator_id   ::models.schema/creator-id
   :entity_id    ms/NanoIdString
   :created_at   ms/TemporalInstant
   :updated_at   ms/TemporalInstant
   :serdes/meta  ::models.schema/external-meta})

(mr/def ::timeline-event
  "A TimelineEvent as selected from the app DB: every column of `:timeline_event`."
  (mu/map-of
   timeline-event-properties
   {:required         [:id]
    :optional         [:description :timezone :archived :creator_id :entity_id :created_at :updated_at]
    :optional-not-nil [:timeline_id :name :timestamp :time_matters :icon]}))

(mr/def ::timeline-event.update
  "A TimelineEvent by its `id` with the columns to change, each optional."
  ::timeline-event)

(mr/def ::timeline-event.create
  "What a caller gives to create a TimelineEvent: the columns of an update without the `:id`, and the timeline, name and
  timestamp."
  (mu/map-of
   timeline-event-properties
   {:required         [:timeline_id :name :timestamp]
    :optional         [:description :timezone :archived :creator_id :entity_id]
    :optional-not-nil [:time_matters :icon]}))

(defn- add-event-icons
  "The serialized `timeline` with its icon on each of its events that has none, as an import gives it."
  [{:keys [icon events] :as timeline}]
  (cond-> timeline
    (and icon (sequential? events))
    (assoc :events (mapv #(cond-> % (and (map? %) (nil? (:icon %))) (assoc :icon icon)) events))))

(mr/def ::external-timeline
  "A Timeline as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib.schema.id/external-registry}
   [:merge
    [:map {:closed true, :decode/normalize {:leave add-event-icons}}]
    (mu/map-of
     timeline-properties
     {:required [:name :archived :archived_directly :creator_id :default :entity_id :icon :events]
      :optional [:description :collection_id :serdes/meta]})]])

(mr/def ::external-timeline-event
  "A TimelineEvent as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib.schema.id/external-registry}
   (mu/map-of
    (assoc timeline-event-properties
           :timestamp ::models.schema/external-date
           :entity_id ::models.schema/external-child-entity-id)
    {:required         [:name :timestamp :time_matters :timezone :archived :creator_id :entity_id]
     :optional         [:description :serdes/meta]
     :optional-not-nil [:icon]})])

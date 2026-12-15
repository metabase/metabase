(ns metabase.timeline.schema
  "Malli schemas for the timeline module."
  (:require
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.schema :as models.schema]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::name
  ms/NonBlankString)

(mr/def ::icon
  [:enum "star" "cake" "mail" "mail_at" "warning" "bell" "cloud" "info" "note" "event"])

(def default-icon
  "The default icon for Timeline and TimelineEvents."
  "star")

(mr/def ::time-matters
  :boolean)

(mr/def ::timeline.row
  "Every column of a Timeline, with its default if it has one. The schemas of a Timeline select theirs from it and
  say which they require."
  [:map {:closed true}
   [:id                ms/PositiveInt]
   [:name              ::name]
   [:description       [:maybe :string]]
   [:icon              [:and {:default default-icon} ::icon]]
   [:collection_id     [:maybe ::lib.schema.id/collection]]
   [:archived          [:boolean {:default false}]]
   [:archived_directly [:boolean {:default false}]]
   [:creator_id        ::lib.schema.id/user]
   [:default           [:boolean {:default false}]]
   [:entity_id         ms/NanoIdString]
   [:created_at        [:maybe ms/TemporalInstant]]
   [:updated_at        [:maybe ms/TemporalInstant]]])

(mr/def ::timeline
  "A Timeline as selected from the app DB: every column of `:timeline`."
  [:merge
   [:require-only ::timeline.row [:id :collection_id]]
   [:map {:closed true}
    [:collection {:optional true} [:maybe :metabase.collections.schema/collection-or-root]]]])

(mr/def ::timeline.update
  "A Timeline by its `id` with the columns to change, each optional."
  [:partial
   [:select-keys ::timeline.row
    [:id :name :description :icon :collection_id :archived :archived_directly :creator_id :default :entity_id
     :created_at :updated_at]]
   [:id]
   [:name :icon]])

(mr/def ::timeline.create
  "What a caller gives to create a Timeline: the columns of an update without the `:id`, and the name."
  [:partial
   [:select-keys ::timeline.row
    [:name :description :icon :collection_id :archived :archived_directly :creator_id :default :entity_id]]
   [:name]
   [:icon]])

(mr/def ::timeline-event.row
  "Every column of a TimelineEvent, with its default if it has one. The schemas of a TimelineEvent select theirs
  from it and say which they require."
  [:map {:closed true}
   [:id           ms/PositiveInt]
   [:timeline_id  ms/PositiveInt]
   [:name         ::name]
   [:description  [:maybe :string]]
   [:timestamp    ms/TemporalInstant]
   [:time_matters ::time-matters]
   [:timezone     :string]
   [:icon         ::icon]
   [:archived     [:boolean {:default false}]]
   [:creator_id   ::lib.schema.id/user]
   [:entity_id    [:maybe ms/NanoIdString]]
   [:created_at   [:maybe ms/TemporalInstant]]
   [:updated_at   [:maybe ms/TemporalInstant]]])

(mr/def ::timeline-event
  "A TimelineEvent as selected from the app DB: every column of `:timeline_event`."
  [:require-only ::timeline-event.row [:id :timeline_id]])

(mr/def ::timeline-event.update
  "A TimelineEvent by its `id` with the columns to change, each optional."
  [:partial
   [:select-keys ::timeline-event.row
    [:id :timeline_id :name :description :timestamp :time_matters :timezone :icon :archived :creator_id :entity_id
     :created_at :updated_at]]
   [:id]
   [:name :timeline_id :icon :timestamp :time_matters]])

(mr/def ::timeline-event.create
  "What a caller gives to create a TimelineEvent: the columns of an update without the `:id`, and the timeline, name and
  timestamp."
  [:partial
   [:select-keys ::timeline-event.row
    [:timeline_id :name :description :timestamp :time_matters :timezone :icon :archived :creator_id :entity_id]]
   [:timeline_id :name :timestamp]
   [:time_matters :icon]])

(mr/def ::external-timeline
  "A Timeline as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib.schema.id/external-registry}
   [:merge
    [:require-only
     [:select-keys ::timeline.row
      [:archived :archived_directly :default :description :entity_id :icon :name :collection_id :creator_id]]
     [:entity_id :name :icon :creator_id :archived :archived_directly :default]]
    [:map {:closed true}
     [:serdes/meta {:optional true} ::models.schema/external-meta]
     [:events {:optional true} [:maybe [:sequential [:ref ::external-timeline-event]]]]]]])

(mr/def ::external-timeline-event
  "A TimelineEvent as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib.schema.id/external-registry}
   [:merge
    [:require-only
     [:select-keys ::timeline-event.row
      [:archived :description :entity_id :icon :name :time_matters :timezone :creator_id]]
     [:name :time_matters :timezone :creator_id :archived]]
    [:map {:closed true}
     [:serdes/meta {:optional true} ::models.schema/external-meta]
     [:timestamp ::models.schema/external-date]]]])

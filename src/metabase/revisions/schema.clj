(ns metabase.revisions.schema
  "Malli schemas for the revisions module."
  (:require
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::revision.object
  "The `:object` column of a Revision, decoded."
  :map)

(def ^:private properties
  "The schema of each property of a Revision."
  {:id               ms/PositiveInt
   :model            [:or :keyword :string]
   :model_id         :int
   :user_id          ::lib.schema.id/user
   :timestamp        ms/TemporalInstant
   :object           ::revision.object
   :is_reversion     :boolean
   :is_creation      :boolean
   :message          :string
   :most_recent      :boolean
   :metabase_version :string})

(mr/def ::revision.update
  "A Revision by its `id` with the columns to change, each optional."
  (mu/map-of
   properties
   {:required [:id]
    :optional [:model :model_id :user_id :timestamp :object :is_reversion :is_creation :message :most_recent
               :metabase_version]}))

(mr/def ::revision.create
  "What a caller gives to create a Revision: the columns of an update without the `:id` and the columns set when a
  Revision is stored, the entity it records, its editor, and the stored state of the entity."
  (mu/map-of
   (assoc properties
          :model    :string
          :model_id ms/PositiveInt)
   {:required [:model :model_id :user_id :object :is_reversion :is_creation]
    :optional [:message]}))

(mr/def ::revision
  "A Revision as selected from the app DB: every column of `:revision`."
  ::revision.update)

;; these are all maybes as sometimes revisions don't exist, or users might be missing the names, etc
(mr/def ::last-edit-info
  "Schema of the `:last-edit-info` map. A subset of a user with a timestamp indicating when the last edit was."
  [:map
   [:timestamp  [:maybe :any]]
   [:id         [:maybe ms/PositiveInt]]
   [:first_name [:maybe :string]]
   [:last_name  [:maybe :string]]
   [:email      [:maybe :string]]])

(mr/def ::maybe-annotated
  "Spec for an item annotated with last-edit-info. Items are cards or dashboards. Optional because we may not always
  have revision history for all cards/dashboards."
  [:map
   [:last-edit-info {:optional true} ::last-edit-info]])

(mr/def ::revision-vs-current
  "A Revision of an object, with the snapshot it recorded; the snapshot of the object now; and the diff between them."
  [:map {:closed true}
   [:revision [:map {:closed true}
               [:id        ms/PositiveInt]
               [:timestamp ms/TemporalInstant]
               [:user      [:map {:closed true}
                            [:id          ::lib.schema.id/user]
                            [:first_name  [:maybe :string]]
                            [:last_name   [:maybe :string]]
                            [:common_name [:maybe :string]]]]
               [:object    :map]]]
   [:current  :map]
   [:diff     [:maybe :map]]])

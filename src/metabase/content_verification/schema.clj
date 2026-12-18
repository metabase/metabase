(ns metabase.content-verification.schema
  "Malli schemas for the content-verification module."
  (:require
   [metabase.users.schema]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::moderation-review.status
  [:maybe [:enum "verified"]])

(mr/def ::moderation-review.item-type
  [:enum "card" :card "dashboard" :dashboard])

(def ^:private properties
  "The schema of each property of a ModerationReview."
  {:id                  ms/PositiveInt
   :updated_at          ms/TemporalInstant
   :created_at          ms/TemporalInstant
   :status              ::moderation-review.status
   :text                :string
   :moderated_item_id   ms/PositiveInt
   :moderated_item_type ::moderation-review.item-type
   :moderator_id        ms/PositiveInt
   :most_recent         :boolean
   :user                :metabase.users.schema/user})

(mr/def ::moderation-review.update
  "A ModerationReview by its `id` with the columns to change, each optional."
  (mu/map-of
   properties
   {:required         [:id]
    :optional         [:updated_at :created_at :text :moderated_item_id :moderator_id :most_recent]
    :optional-not-nil [:status :moderated_item_type]}))

(mr/def ::moderation-review.create
  "What creating a ModerationReview takes: the columns of an update without the `:id` and the columns the product sets,
  and the item it moderates and its moderator."
  (mu/map-of
   properties
   {:required         [:moderated_item_id :moderated_item_type :moderator_id]
    :optional         [:text]
    :optional-not-nil [:status]}))

(mr/def ::moderation-review
  "A ModerationReview as selected from the app DB: every column of `:moderation_review`."
  (mu/map-of
   properties
   {:required         [:id]
    :optional         [:updated_at :created_at :text :moderated_item_id :moderator_id :most_recent :user]
    :optional-not-nil [:status :moderated_item_type]}))

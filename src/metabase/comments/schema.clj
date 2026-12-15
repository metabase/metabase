(ns metabase.comments.schema
  "Malli schemas for the comments module."
  (:require
   [malli.util :as mut]
   [metabase.lib.core :as lib]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.literal :as lib.schema.literal]
   [metabase.models.schema :as models.schema]
   [metabase.util.i18n :refer [deferred-tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(set! *warn-on-reflection* true)

(mr/def ::prose-mirror-node.attrs
  "The `attrs` of a ProseMirror node in a comment: the ones this code reads by name, and whatever else the editor put there."
  [:map {:closed false, :description "ProseMirror node attrs"}
   [:model    {:optional true} [:maybe :string]]
   [:entityId {:optional true} [:maybe [:or :int :string]]]
   [:label    {:optional true} [:maybe :string]]
   [:level    {:optional true} [:maybe :int]]])

(mr/def ::prose-mirror-node
  "One node of the ProseMirror/TipTap document a comment is written in, in the shape ProseMirror's `Node.toJSON`
  emits: a `:type`, the children it contains, the marks applied to it, and `:text` on text nodes. Those five keys are
  the whole of the ProseMirror JSON node format; `:attrs` varies by node type. Marks are nodes too as far as this
  schema is concerned -- a mark carries only `:type` and `:attrs`, which is a subset of a node."
  [:map {:closed true}
   [:type                     :string]
   [:attrs   {:optional true} [:maybe [:ref ::prose-mirror-node.attrs]]]
   [:content {:optional true} [:sequential [:ref ::prose-mirror-node]]]
   [:marks   {:optional true} [:sequential [:ref ::prose-mirror-node]]]
   [:text    {:optional true} :string]])

(mr/def ::comment.content
  "The `:content` column of a Comment, decoded: the ProseMirror document the comment was written in."
  ::prose-mirror-node)

(mu/defn normalize-content :- [:maybe ::comment.content]
  "Normalize a comment's content on its way in from the API or out of the application database."
  [content :- [:maybe ::comment.content]]
  (some->> content (lib/normalize ::comment.content)))

(mr/def ::comment.highlight
  "The chart point a comment is anchored to. Identity only — which column, and which dimension values
  pick out the point — so the client can re-find it in a result set it is separately authorized to
  read."
  [:map {:closed true}
   [:columnName {:optional true} [:maybe :string]]
   [:dimensions {:optional true}
    [:maybe [:sequential [:map {:closed true}
                          [:columnName {:optional true} [:maybe :string]]
                          [:value      {:optional true} [:ref ::lib.schema.literal/literal]]]]]]])

(mr/def ::comment.context
  "The `:context` column of a Comment, decoded."
  [:map {:closed true}
   [:timeline_id           {:optional true} [:maybe ms/PositiveInt]]
   [:exploration_query_ids {:optional true} [:maybe [:sequential ms/PositiveInt]]]
   [:highlighted           {:optional true} [:maybe ::comment.highlight]]
   [:highlight_label       {:optional true} [:maybe [:string {:max 1000}]]]])

(def ^:private comment-properties
  "The schema of each property of a Comment."
  {:id                ms/PositiveInt
   :target_type       [:or :keyword :string]
   :target_id         ms/PositiveInt
   :creator_id        ::lib.schema.id/user
   :content           ::comment.content
   :child_target_id   :string
   :parent_comment_id ms/PositiveInt
   :context           ::comment.context
   :is_resolved       :boolean
   :created_at        ms/TemporalInstant
   :updated_at        ms/TemporalInstant
   :deleted_at        ms/TemporalInstant
   :content_html      :string})

(mr/def ::comment
  "A Comment as selected from the app DB: every column of `:comment`."
  (models.schema/map-of
   comment-properties
   {:required [:id]
    :optional [:target_type :target_id :creator_id :content :child_target_id :parent_comment_id :context
               :is_resolved :created_at :updated_at :deleted_at :content_html]}))

(mr/def ::comment.update
  "A Comment by its `id` with the columns to change, each optional."
  (models.schema/map-of
   comment-properties
   {:required [:id]
    :optional [:target_type :target_id :creator_id :content :child_target_id :parent_comment_id :context
               :is_resolved :created_at :updated_at :deleted_at :content_html]}))

(mr/def ::comment.create
  "What a caller gives to create a Comment: the columns of an update without the `:id`, and the target, creator and
  content."
  (models.schema/map-of
   comment-properties
   {:required [:target_type :target_id :creator_id :content]
    :optional [:child_target_id :parent_comment_id :context]}))

(def ^:private comment-reaction-properties
  "The schema of each property of a CommentReaction."
  {:id         ms/PositiveInt
   :comment_id ms/PositiveInt
   :user_id    ::lib.schema.id/user
   :emoji      :string
   :created_at ms/TemporalInstant})

(mr/def ::comment-reaction
  "A CommentReaction as selected from the app DB: every column of `:comment_reaction`."
  (models.schema/map-of
   comment-reaction-properties
   {:required [:id]
    :optional [:comment_id :user_id :emoji :created_at]}))

;; The `emoji` of a reaction: a string of 1 to 10 Unicode code points.
;;
;; The limit counts code points, not UTF-16 units, because `comment_reaction.emoji` is `varchar(10)` on Postgres and
;; MySQL, and those count code points.
;;
;; No docstring on purpose: `mr/def` would store it as the `:description`, which is the text a 400 response shows
;; under `:errors`. `with-api-error-message` sets that text instead, localized.
(mr/def ::reaction-emoji
  (mu/with-api-error-message
   [:and
    ;; Documentation only: Malli ignores these when validating. JSON Schema counts maxLength in code points, the same
    ;; unit the :fn below enforces.
    {:json-schema/minLength 1
     :json-schema/maxLength 10}
    :string
    [:fn {:error/message "must be 1 to 10 Unicode code points"}
     (fn [^String s] (<= 1 (.codePointCount s 0 (.length s)) 10))]]
   (deferred-tru "Emoji must be 1 to 10 Unicode code points.")))

(mr/def ::comment-reaction.update
  "A CommentReaction by its `id` with the columns to change, each optional."
  (models.schema/map-of
   comment-reaction-properties
   {:required [:id]
    :optional [:comment_id :user_id :emoji :created_at]}))

(mr/def ::comment-reaction.create
  "What a caller gives to create a CommentReaction: the columns of an update without the `:id`, and the comment, user and
  emoji."
  (models.schema/map-of
   comment-reaction-properties
   {:required [:comment_id :user_id :emoji]}))

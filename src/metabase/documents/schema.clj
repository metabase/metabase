(ns metabase.documents.schema
  (:require
   [clojure.string :as str]
   [metabase.collections.schema]
   [metabase.documents.prose-mirror :as prose-mirror]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.schema :as models.schema]
   [metabase.util.i18n :refer [deferred-tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::document.id
  "Valid Document ID"
  pos-int?)

(def DocumentName
  "The name of a Document: a non-blank string of at most 254 characters."
  (mu/with-api-error-message
   [:and
    {:error/message "invalid document name"
     :json-schema   {:type "string" :minLength 1 :maxLength 254}}
    [:string {:min 1 :max 254}]
    [:fn
     {:error/message "invalid document name"}
     (complement str/blank?)]]
   (deferred-tru "value must be a non-blank string between 1 and 254 characters.")))

(mr/def ::document.name
  DocumentName)

(mr/def ::document.document
  "The `:document` column of a Document, decoded."
  ::prose-mirror/ast)

(def ^:private properties
  "The schema of each property of a Document, with the keys that hydration and serialization add."
  {:id                  ms/PositiveInt
   :name                ::document.name
   :document            ::document.document
   :content_type        [:string {:decode/normalize lib.schema.common/normalize-string-key}]
   :creator_id          ::models.schema/creator-id
   :collection_id       ::lib.schema.id/collection
   :archived            [:boolean {:default false}]
   :archived_directly   [:boolean {:default false}]
   :entity_id           ms/NanoIdString
   :collection_position :int
   :public_uuid         :string
   :made_public_by_id   ms/PositiveInt
   :exploration_id      ms/PositiveInt
   :is_placeholder      :boolean
   :created_at          ms/TemporalInstant
   :updated_at          ms/TemporalInstant
   :last_viewed_at      ms/TemporalInstant
   :view_count          :int
   :public_uuid_prefix  :string
   :creator             :metabase.users.schema/user
   :collection          :metabase.collections.schema/collection-or-root
   :can_write           :boolean
   :can_delete          :boolean
   :can_restore         :boolean
   :is_remote_synced    :boolean
   :serdes/meta         ::models.schema/external-meta})

(mr/def ::document
  "A Document as selected from the app DB: every column of `:document`, plus `:creator` and `:collection` some
  callers hydrate onto it."
  (mu/map-of
   properties
   {:optional         [:document :content_type :creator_id :collection_id :archived :archived_directly :entity_id
                       :collection_position :public_uuid :made_public_by_id :exploration_id :is_placeholder :created_at
                       :updated_at :last_viewed_at :view_count :public_uuid_prefix :creator :collection]
    :optional-not-nil [:id :name :can_write :can_delete :can_restore :is_remote_synced]}))

(mr/def ::document.revision
  "A Document as a Revision stores it: its tracked columns."
  (mu/map-of
   properties
   {:optional         [:document :content_type :archived :archived_directly :exploration_id :is_placeholder]
    :optional-not-nil [:name]}))

(mr/def ::document.update
  "A Document by its `id` with the columns to change, each optional."
  (mu/map-of
   properties
   {:required         [:id]
    :optional         [:document :content_type :creator_id :collection_id :archived :archived_directly :entity_id
                       :collection_position :public_uuid :made_public_by_id :exploration_id :is_placeholder :created_at
                       :updated_at :last_viewed_at :view_count :public_uuid_prefix]
    :optional-not-nil [:name]}))

(mr/def ::document.create
  "What creating a Document takes: the columns of an update without the `:id` and the columns the product sets, as the
  public uuid prefix, which follows from the public uuid, and the name."
  (mu/map-of
   properties
   {:required [:name]
    :optional [:document :content_type :creator_id :collection_id :archived :archived_directly :entity_id
               :collection_position :public_uuid :made_public_by_id :exploration_id :is_placeholder]}))

(mr/def ::external-path
  "An entity as a serialized document names it: its containers, outermost first, then the entity itself."
  [:sequential [:map {:closed true}
                [:model :string]
                [:id    {:optional true} [:maybe :string]]
                [:label {:optional true} [:maybe :string]]]])

(def ^:private external-registry
  "[[lib.schema.id/external-registry]], plus the serdes paths serialization writes in place of the ids a document's
  nodes refer to, or the id it keeps when the entity is gone, and any host data, which only older exports hold and an
  import drops."
  (assoc lib.schema.id/external-registry
         ::prose-mirror/card-embed.host-data :any
         ::prose-mirror/node.entity-id       [:maybe [:or :int :string ::external-path]]))

(mr/def ::external-document
  "A Document as serialization writes it, with portable references in place of ids."
  [:schema {:registry external-registry}
   (mu/map-of
    properties
    {:required [:name :creator_id :archived :archived_directly :entity_id :content_type]
     :optional [:document :collection_id :collection_position :serdes/meta]})])

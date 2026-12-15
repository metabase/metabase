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

(mr/def ::document.row
  "Every column of a Document, with its default if it has one. The schemas of a Document select theirs from it and
  say which they require."
  [:map {:closed true}
   [:id                  ms/PositiveInt]
   [:name                ::document.name]
   [:document            [:maybe ::document.document]]
   [:content_type        [:string {:default          prose-mirror/prose-mirror-content-type
                                   :decode/normalize lib.schema.common/normalize-string-key}]]
   [:creator_id          ::lib.schema.id/user]
   [:collection_id       [:maybe ::lib.schema.id/collection]]
   [:archived            [:boolean {:default false}]]
   [:archived_directly   [:maybe {:default false} :boolean]]
   [:entity_id           ms/NanoIdString]
   [:collection_position [:maybe :int]]
   [:public_uuid         [:maybe :string]]
   [:made_public_by_id   [:maybe ms/PositiveInt]]
   [:exploration_id      [:maybe ms/PositiveInt]]
   [:is_placeholder      [:maybe :boolean]]
   [:created_at          [:maybe ms/TemporalInstant]]
   [:updated_at          [:maybe ms/TemporalInstant]]
   [:last_viewed_at      [:maybe ms/TemporalInstant]]
   [:view_count          [:maybe :int]]
   [:public_uuid_prefix  [:maybe :string]]])

(mr/def ::document
  "A Document as selected from the app DB: every column of `:document`, plus `:creator` and `:collection` some
  callers hydrate onto it."
  [:merge
   [:require-only ::document.row [:id :collection_id]]
   [:map {:closed true}
    [:creator          {:optional true} [:maybe :metabase.users.schema/user]]
    [:collection       {:optional true} [:maybe :metabase.collections.schema/collection-or-root]]
    [:can_write        {:optional true} :boolean]
    [:can_delete       {:optional true} :boolean]
    [:can_restore      {:optional true} :boolean]
    [:is_remote_synced {:optional true} :boolean]]])

(mr/def ::document.revision
  "A Document as a Revision stores it: its tracked columns."
  [:partial
   [:select-keys ::document.row
    [:name :document :content_type :exploration_id :is_placeholder :archived :archived_directly]]
   []
   [:name]])

(mr/def ::document.update
  "A Document by its `id` with the columns to change, each optional."
  [:partial
   [:select-keys ::document.row
    [:id :name :document :content_type :creator_id :collection_id :archived :archived_directly :entity_id
     :collection_position :public_uuid :made_public_by_id :exploration_id :is_placeholder :created_at :updated_at
     :last_viewed_at :view_count :public_uuid_prefix]]
   [:id]
   [:name]])

(mr/def ::document.create
  "What creating a Document takes: the columns of an update without the `:id` and the columns the product sets, as the
  public uuid prefix, which follows from the public uuid, and the name."
  [:partial
   [:select-keys ::document.row
    [:name :document :content_type :creator_id :collection_id :archived :archived_directly :entity_id
     :collection_position :public_uuid :made_public_by_id :exploration_id :is_placeholder]]
   [:name]])

(mr/def ::external-path
  "An entity as a serialized document names it: its containers, outermost first, then the entity itself."
  [:sequential [:map {:closed true}
                [:model :string]
                [:id    {:optional true} [:maybe :string]]
                [:label {:optional true} [:maybe :string]]]])

(def ^:private external-registry
  "[[lib.schema.id/external-registry]], plus the serdes paths serialization writes in place of the ids a document's
  nodes refer to, or the id it keeps when the entity is gone."
  (assoc lib.schema.id/external-registry
         ::prose-mirror/node.entity-id [:maybe [:or :int :string ::external-path]]))

(mr/def ::external-document
  "A Document as serialization writes it, with portable references in place of ids."
  [:schema {:registry external-registry}
   [:merge
    [:require-only
     [:select-keys ::document.row
      [:archived :archived_directly :content_type :entity_id :name :collection_position :document :collection_id
       :creator_id]]
     [:entity_id :name :content_type :creator_id :archived :archived_directly]]
    [:map {:closed true}
     [:serdes/meta {:optional true} ::models.schema/external-meta]]]])

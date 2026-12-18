(ns metabase.native-query-snippets.schema
  (:require
   [metabase.collections.schema]
   [metabase.lib-be.schema :as lib-be.schema]
   [metabase.lib.core :as lib]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.template-tag :as lib.schema.template-tag]
   [metabase.models.schema :as models.schema]
   [metabase.users.schema]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(def ^:private properties
  "The schema of each property of a NativeQuerySnippet, with the keys that hydration and serialization add."
  {:id                ::lib.schema.id/native-query-snippet
   :name              :string
   :content           :string
   :description       :string
   :creator_id        ::models.schema/creator-id
   :archived          [:boolean {:default false}]
   :archived_directly [:boolean {:default false}]
   :collection_id     ::lib.schema.id/collection
   :entity_id         ms/NanoIdString
   :template_tags     ::template-tags.given
   :created_at        ms/TemporalInstant
   :updated_at        ms/TemporalInstant
   :creator           :metabase.users.schema/user
   :can_write         :boolean
   :collection        :metabase.collections.schema/collection-or-root
   :serdes/meta       ::models.schema/external-meta})

(mr/def ::native-query-snippet
  "A NativeQuerySnippet as selected from the app DB: every column of `:native_query_snippet`, plus `:creator` and
  `:collection` some callers hydrate onto it."
  (mu/map-of
   (assoc properties :template_tags ::lib.schema.template-tag/template-tag-map)
   {:required         [:id]
    :optional         [:content :description :creator_id :archived :archived_directly :collection_id :entity_id
                       :template_tags :created_at :updated_at :creator :can_write :collection]
    :optional-not-nil [:name]}))

(mr/def ::template-tags.given
  "The `:template_tags` a caller gives with a snippet, which its write completes with those of its content: those of a
  snippet it refers to by name keep the ids given here when no stored snippet has the name."
  [:maybe [:map-of :string :map]])

(mr/def ::native-query-snippet.update
  "A NativeQuerySnippet by its `id` with the columns to change, each optional, its template tags as given."
  (mu/map-of
   properties
   {:required         [:id]
    :optional         [:content :description :creator_id :archived :archived_directly :collection_id :entity_id
                       :created_at :updated_at]
    :optional-not-nil [:name :template_tags]}))

(mr/def ::native-query-snippet.create
  "What a caller gives to create a NativeQuerySnippet: the columns of an update without the `:id` and the columns the
  product sets, and its name and content."
  (mu/map-of
   properties
   {:required         [:name :content]
    :optional         [:description :creator_id :archived :archived_directly :collection_id :entity_id]
    :optional-not-nil [:template_tags]}))

(defn- content-template-tags
  "The template tags that the string `content` of a snippet holds, by name, none when it cannot be parsed, without those
  of cards, whose ids of another instance have no portable reference."
  [content]
  (into {}
        (comp (remove :card-id) (map (juxt :name identity)))
        (u/ignore-exceptions (lib/recognize-template-tags content))))

(defn- add-template-tags
  "The serialized `snippet` with the template tags of its content that it lacks, as an import gives them."
  [{:keys [content template_tags] :as snippet}]
  (cond-> snippet
    (and (string? content) (map? template_tags))
    (update :template_tags #(merge (content-template-tags content) %))))

(mr/def ::external-native-query-snippet
  "A NativeQuerySnippet as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib-be.schema/external-registry}
   [:merge
    [:map {:closed true, :decode/normalize {:leave add-template-tags}}]
    (mu/map-of
     (assoc properties :template_tags [:schema {:default {}} ::lib.schema.template-tag/template-tag-map])
     {:required [:name :content :creator_id :archived :archived_directly :entity_id :template_tags]
      :optional [:description :collection_id :serdes/meta]})]])

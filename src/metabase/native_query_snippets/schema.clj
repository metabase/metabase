(ns metabase.native-query-snippets.schema
  (:require
   [metabase.collections.schema]
   [metabase.lib-be.schema :as lib-be.schema]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.template-tag :as lib.schema.template-tag]
   [metabase.models.schema :as models.schema]
   [metabase.users.schema]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::native-query-snippet.row
  "Every column of a NativeQuerySnippet, with its default if it has one. The schemas of a NativeQuerySnippet select
  theirs from it and say which they require."
  [:map {:closed true}
   [:id                ::lib.schema.id/native-query-snippet]
   [:name              :string]
   [:content           :string]
   [:description       [:maybe :string]]
   [:creator_id        ::lib.schema.id/user]
   [:archived          [:boolean {:default false}]]
   [:archived_directly [:boolean {:default false}]]
   [:collection_id     [:maybe ::lib.schema.id/collection]]
   [:entity_id         ms/NanoIdString]
   [:template_tags     [:maybe ::lib.schema.template-tag/template-tag-map]]
   [:created_at        [:maybe ms/TemporalInstant]]
   [:updated_at        [:maybe ms/TemporalInstant]]])

(mr/def ::native-query-snippet
  "A NativeQuerySnippet as selected from the app DB: every column of `:native_query_snippet`, plus `:creator` and
  `:collection` some callers hydrate onto it."
  [:merge
   [:require-only ::native-query-snippet.row [:id :collection_id]]
   [:map {:closed true}
    [:creator    {:optional true} [:maybe :metabase.users.schema/user]]
    [:can_write  {:optional true} [:maybe :boolean]]
    [:collection {:optional true} [:maybe :metabase.collections.schema/collection-or-root]]]])

(mr/def ::template-tags.given
  "The `:template_tags` a caller gives with a snippet, which its write completes with those of its content: those of a
  snippet it refers to by name keep the ids given here when no stored snippet has the name."
  [:maybe [:map-of :string :map]])

(mr/def ::native-query-snippet.update
  "A NativeQuerySnippet by its `id` with the columns to change, each optional, its template tags as given."
  [:merge
   [:partial
    [:select-keys ::native-query-snippet.row
     [:id :name :content :description :creator_id :archived :archived_directly :collection_id :entity_id
      :template_tags :created_at :updated_at]]
    [:id]
    [:name]]
   [:map {:closed true}
    [:template_tags {:optional true} ::template-tags.given]]])

(mr/def ::native-query-snippet.create
  "What a caller gives to create a NativeQuerySnippet: the columns of an update without the `:id` and the columns the
  product sets, and its name and content."
  [:merge
   [:partial
    [:select-keys ::native-query-snippet.row
     [:name :content :description :creator_id :archived :archived_directly :collection_id :entity_id
      :template_tags]]
    [:name :content]]
   [:map {:closed true}
    [:template_tags {:optional true} ::template-tags.given]]])

(mr/def ::external-native-query-snippet
  "A NativeQuerySnippet as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib-be.schema/external-registry}
   [:merge
    [:require-only
     [:select-keys ::native-query-snippet.row
      [:archived :archived_directly :description :entity_id :name :collection_id :creator_id :content
       :template_tags]]
     [:entity_id :name :content :creator_id :archived :archived_directly]]
    [:map {:closed true}
     [:serdes/meta {:optional true} ::models.schema/external-meta]]]])

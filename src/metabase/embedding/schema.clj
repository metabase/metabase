(ns metabase.embedding.schema
  "Malli schemas for the embedding module."
  (:require
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.schema :as models.schema]
   [metabase.util :as u]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::embedding-theme.settings
  "The `:settings` column of a EmbeddingTheme, decoded."
  [:map {:closed false, :description "embedding theme settings"}])

(mr/def ::embedding-theme.row
  "Every column of an EmbeddingTheme, with its default if it has one. The schemas of an EmbeddingTheme select theirs
  from it and say which they require."
  [:map {:closed true}
   [:id         ms/PositiveInt]
   [:entity_id  ms/NanoIdString]
   [:name       :string]
   [:settings   ::embedding-theme.settings]
   [:is_default [:maybe :boolean]]
   [:created_at [:maybe ms/TemporalInstant]]
   [:updated_at [:maybe ms/TemporalInstant]]])

(mr/def ::embedding-theme
  "An EmbeddingTheme as selected from the app DB: every column of `:embedding_theme`."
  [:require-only ::embedding-theme.row [:id]])

(mr/def ::embedding-theme.update
  "What an update of an embedding theme takes: its `:id` and the columns to change, each optional."
  [:partial
   [:select-keys ::embedding-theme.row
    [:id :entity_id :name :settings :is_default :created_at :updated_at]]
   [:id]])

(mr/def ::embedding-theme.create
  "What a caller gives to create an EmbeddingTheme: the columns of an update without the `:id` and the columns the product
  sets, and its name and settings, and for an import its entity id."
  [:partial
   [:select-keys ::embedding-theme.row
    [:entity_id :name :settings :is_default]]
   [:name :settings]
   [:is_default]])

(mr/def ::sdk-react-18-host.host
  "The `host` of a EmbeddingSdkReact18Host: a lowercase hostname, or an empty string when the host app page URL has no
  hostname."
  [:and :string [:fn {:error/message "must be lowercase"} #(= % (u/lower-case-en %))]])

(mr/def ::sdk-react-18-host
  "A EmbeddingSdkReact18Host as selected from the app DB: every column of `:embedding_sdk_react_18_host`. `host` is an
  empty string when the host app page URL has no hostname."
  [:map {:closed true}
   [:id           ms/PositiveInt]
   [:host         ::sdk-react-18-host.host]
   [:created_at   ms/TemporalInstant]
   [:last_seen_at ms/TemporalInstant]])

(mr/def ::sdk-react-18-host.response
  "A EmbeddingSdkReact18Host as the API returns it: `host` is nil when the host app page URL has no hostname."
  [:merge
   ::sdk-react-18-host
   [:map {:closed true}
    [:host [:maybe :string]]]])

(mr/def ::external-embedding-theme
  "An EmbeddingTheme as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib.schema.id/external-registry}
   [:merge
    [:require-only
     [:select-keys ::embedding-theme.row [:entity_id :name :settings]]
     [:entity_id :name :settings]]
    [:map {:closed true}
     [:serdes/meta {:optional true} ::models.schema/external-meta]]]])

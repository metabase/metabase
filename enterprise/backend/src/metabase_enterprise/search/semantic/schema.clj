(ns metabase-enterprise.search.semantic.schema
  "Malli schemas for the semantic-search module."
  (:require
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(def ^:private properties
  "The schema of each property of a SemanticSearchTokenTracking."
  {:model_name   :string
   :request_type [:or :keyword :string]
   :created_at   ms/TemporalInstant
   :total_tokens :int
   :id           ms/PositiveInt})

(mr/def ::semantic-search-token-tracking
  "A SemanticSearchTokenTracking as selected from the app DB: every column of `:semantic_search_token_tracking`."
  (mu/map-of
   properties
   {:required [:id]
    :optional [:model_name :request_type :created_at :total_tokens]}))

(mr/def ::semantic-search-token-tracking.update
  "What an update (or insert) of a SemanticSearchTokenTracking accepts: every column of `:semantic_search_token_tracking` except `id`, all optional."
  (mu/map-of
   properties
   {:optional [:model_name :request_type :created_at :total_tokens]}))

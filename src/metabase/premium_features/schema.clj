(ns metabase.premium-features.schema
  "Malli schemas for the premium-features module."
  (:require
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(def ^:private properties
  "The schema of each property of a PremiumFeaturesCache."
  {:token_hash        :string
   :token_status_hash :string
   :updated_at        ms/TemporalInstant})

(mr/def ::premium-features-cache
  "A PremiumFeaturesCache as selected from the app DB: every column of `:premium_features_token_cache`."
  (mu/map-of
   properties
   {:optional [:token_hash :token_status_hash :updated_at]}))

(mr/def ::premium-features-cache.update
  "What an update (or insert) of a PremiumFeaturesCache accepts: every column of `:premium_features_token_cache` except `id`, all optional."
  (mu/map-of
   properties
   {:optional [:token_hash :token_status_hash :updated_at]}))

(ns metabase.remote-sync.schema
  (:require
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::pk
  [:or :int :string])

(mr/def ::synced-filter-opts
  "The options of a synced filter clause: `:library-synced?` and `:transforms-synced?`, whether the content that syncs
  with the Library, and transforms, sync; with `:include-archived?`, it selects the archived rows too that it would
  select if they weren't archived."
  [:map {:closed true}
   [:library-synced?    :boolean]
   [:transforms-synced? :boolean]
   [:include-archived?  {:optional true} :boolean]])

(mr/def ::worktree
  "A remote sync worktree, a checkout of a branch whose content lives in the same tables as the main app."
  [:map {:closed true}
   [:id                   ms/PositiveInt]
   [:branch               :string]
   [:is_default           :boolean]
   [:use_isolation_schema :boolean]
   [:isolation_schema     [:maybe :string]]
   [:creator_id           [:maybe ms/PositiveInt]]
   [:created_at           ms/TemporalInstant]
   [:updated_at           ms/TemporalInstant]])

(ns metabase.remote-sync.schema
  (:require
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::pk
  [:or :int :string])

(mr/def ::synced-filter-opts
  "The options of a synced filter clause: `:library-synced?`, whether the content that syncs with the Library syncs;
  `:transforms-synced?`, whether transforms sync; `:custom-viz-synced?`, whether custom visualizations sync; and
  `:include-archived?`, whether the clause also selects the archived rows it would select if they weren't archived."
  [:map {:closed true}
   [:library-synced?    :boolean]
   [:transforms-synced? :boolean]
   [:custom-viz-synced? :boolean]
   [:include-archived?  {:optional true} :boolean]])

(mr/def ::worktree
  "A remote sync worktree, a checkout of a branch whose content lives in the same tables as the main app."
  [:map {:closed true}
   [:id         ms/PositiveInt]
   [:branch     :string]
   [:is_default :boolean]
   [:creator_id [:maybe ms/PositiveInt]]
   [:created_at ms/TemporalInstant]
   [:updated_at ms/TemporalInstant]])

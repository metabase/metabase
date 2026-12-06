(ns metabase.remote-sync.schema
  (:require
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::pk
  [:or :int :string])

(mr/def ::synced-filter-opts
  "The options of a synced filter clause: with `:built-in?`, it selects instead the rows every instance has with the
  same entity id, which synced content can depend on without syncing them; with `:namespaces`, where nil stands for
  the main namespace, the clause of Collection keeps to the collections of those namespaces."
  [:maybe [:map {:closed true}
           [:built-in?  {:optional true} :boolean]
           [:namespaces {:optional true} [:sequential {:min 1} [:maybe :keyword]]]]])

(mr/def ::worktree
  "A remote sync worktree, a checkout of a branch whose content lives in the same tables as the main app."
  [:map {:closed true}
   [:id         ms/PositiveInt]
   [:branch     :string]
   [:is_default :boolean]
   [:creator_id [:maybe ms/PositiveInt]]
   [:created_at ms/TemporalInstant]
   [:updated_at ms/TemporalInstant]])

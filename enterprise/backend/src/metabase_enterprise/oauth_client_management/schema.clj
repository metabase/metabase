(ns metabase-enterprise.oauth-client-management.schema
  (:require
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::client-status
  [:enum :active :revoked :all])

(mr/def ::client-filters
  [:map {:closed true}
   [:status            {:optional true} [:maybe ::client-status]]
   [:ids               {:optional true} [:maybe [:sequential :string]]]
   [:user-id           {:optional true} [:maybe ::lib.schema.id/user]]
   [:query             {:optional true} [:maybe :string]]
   [:registered-before {:optional true} [:maybe ms/TemporalInstant]]
   [:registered-after  {:optional true} [:maybe ms/TemporalInstant]]
   [:revoked-before    {:optional true} [:maybe ms/TemporalInstant]]
   [:revoked-after     {:optional true} [:maybe ms/TemporalInstant]]
   [:last-used-before  {:optional true} [:maybe ms/TemporalInstant]]
   [:last-used-after   {:optional true} [:maybe ms/TemporalInstant]]])

(mr/def ::client-sort-column
  [:enum :created_at :client_name :live_access_tokens :user_count :revoked_at :last_used_at])

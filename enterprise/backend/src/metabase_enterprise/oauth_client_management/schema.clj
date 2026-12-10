(ns metabase-enterprise.oauth-client-management.schema
  (:require
   [metabase.util.malli.registry :as mr]))

(mr/def ::client-status
  [:enum :active :revoked :all])

(mr/def ::client-filters
  [:map {:closed true}
   [:status            {:optional true} [:maybe ::client-status]]
   [:query             {:optional true} [:maybe :string]]])

(mr/def ::client-sort-column
  [:enum :created_at :client_name :live_access_tokens :user_count :revoked_at :last_used_at])

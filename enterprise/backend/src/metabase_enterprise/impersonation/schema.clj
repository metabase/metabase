(ns metabase-enterprise.impersonation.schema
  "Malli schemas for the impersonation module."
  (:require
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::connection-impersonation.attribute
  "The `:attribute` of a ConnectionImpersonation: the non-blank name of the user attribute that holds the role."
  ms/NonBlankString)

(mr/def ::connection-impersonation
  "A ConnectionImpersonation as selected from the app DB: every column of `:connection_impersonations`."
  ::connection-impersonation.update)

(def ^:private connection-impersonation-properties
  "The schema of each property of a ConnectionImpersonation."
  {:id        ms/PositiveInt
   :db_id     ::lib.schema.id/database
   :group_id  ms/PositiveInt
   :attribute ::connection-impersonation.attribute})

(mr/def ::connection-impersonation.update
  "What an update of a ConnectionImpersonation takes: its `:id` and every other column of `:connection_impersonations`,
  all optional."
  (mu/map-of
   connection-impersonation-properties
   {:required         [:id]
    :optional         [:db_id :group_id]
    :optional-not-nil [:attribute]}))

(mr/def ::impersonation-query-cache.result
  "The outcome of validating an impersonated native query, as an ImpersonationQueryCache records it."
  [:enum :valid :unparseable :unvalidatable :invalid])

(def ^:private impersonation-query-cache-properties
  "The schema of each property of an ImpersonationQueryCache."
  {:id                ms/PositiveInt
   :input_version     :string
   :input_engine      :keyword
   :input_allow_write :boolean
   :input_admin       :boolean
   :input_query       :string
   :result            ::impersonation-query-cache.result
   :result_query      :string
   :result_reason     :string
   :created_at        (ms/InstanceOfClass java.time.temporal.Temporal)
   :input_query_hash  :string})

(mr/def ::impersonation-query-cache
  "An ImpersonationQueryCache as selected from the app DB: every column of `:impersonation_query_cache`."
  (mu/map-of
   impersonation-query-cache-properties
   {:required         [:id :input_query_hash]
    :optional         [:result_query :result_reason]
    :optional-not-nil [:input_version :input_engine :input_allow_write :input_admin :input_query :result :created_at]}))

(mr/def ::impersonation-query-cache.update
  "What an update of an ImpersonationQueryCache takes: its `:id` and every other column of `:impersonation_query_cache`
  but the hash of its query, all optional."
  (mu/map-of
   impersonation-query-cache-properties
   {:required         [:id]
    :optional         [:result_query :result_reason]
    :optional-not-nil [:input_version :input_engine :input_allow_write :input_admin :input_query :result :created_at]}))

(mr/def ::impersonation-query-cache.create
  "What storing an ImpersonationQueryCache takes: the columns of an update without the `:id`."
  (mu/map-of
   impersonation-query-cache-properties
   {:optional         [:result_query :result_reason]
    :optional-not-nil [:input_version :input_engine :input_allow_write :input_admin :input_query :result :created_at]}))

(mr/def ::impersonation-query-cache.lookup
  "The columns that look an ImpersonationQueryCache up: the hash of its native query and the inputs it was validated
  with."
  [:map {:closed true}
   [:input_query_hash  :string]
   [:input_engine      :keyword]
   [:input_allow_write :boolean]
   [:input_admin       :boolean]
   [:input_version     :string]])

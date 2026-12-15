(ns metabase-enterprise.sso.schema
  "Malli schemas for the sso module."
  (:require
   [metabase.models.schema :as models.schema]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::sso-relay-state
  "A SsoRelayState as selected from the app DB: every column of `:sso_relay_state`."
  ::sso-relay-state.update)

(def ^:private properties
  "The schema of each property of a SsoRelayState."
  {:id           :string
   :continue_url :string
   :origin       :string
   :embedding    :boolean
   :expires_at   ms/TemporalInstant
   :created_at   ms/TemporalInstant
   :continue-url :string
   :embedding?   :boolean})

(mr/def ::sso-relay-state.update
  "What an update of a SsoRelayState takes: its `:id` and every other column of `:sso_relay_state`, all optional."
  (models.schema/map-of
   properties
   {:required [:id]
    :optional [:continue_url :origin :embedding :expires_at :created_at]}))

(mr/def ::sso-relay-state.create
  "What persisting a SAML RelayState takes: its plaintext key and the context of the login it belongs to."
  (models.schema/map-of
   properties
   {:required [:id]
    :optional [:origin :continue-url :embedding?]}))

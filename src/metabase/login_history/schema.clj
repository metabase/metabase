(ns metabase.login-history.schema
  "Malli schemas for the login-history module."
  (:require
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(def ^:private properties
  "The schema of each property of a LoginHistory."
  {:id                 ms/PositiveInt
   :timestamp          ms/TemporalInstant
   :user_id            ::lib.schema.id/user
   :session_id         :string
   :device_id          :string
   :device_description :string
   :ip_address         :string
   :active             :boolean})

(mr/def ::login-history
  "A LoginHistory as selected from the app DB: every column of `:login_history`, plus `:active` when selected by
  [[metabase.login-history.db/login-history-for-user]]: whether the login's session is still live."
  (mu/map-of
   properties
   {:required         [:id]
    :optional         [:timestamp :user_id :session_id :device_id :device_description :ip_address]
    :optional-not-nil [:active]}))

(mr/def ::login-history.update
  "What an update of a LoginHistory takes: its `:id` and every other column of `:login_history`, all optional."
  (mu/map-of
   properties
   {:required [:id]
    :optional [:timestamp :user_id :session_id :device_id :device_description :ip_address]}))

(mr/def ::login-history.create
  "What recording a LoginHistory takes: the User who logged in, the Session the login created, and the device."
  (mu/map-of
   (assoc properties
          :session_id         ms/NonBlankString
          :device_id          ms/NonBlankString
          :device_description ms/NonBlankString
          :ip_address         ms/NonBlankString)
   {:required [:user_id :session_id :device_id :device_description :ip_address]}))

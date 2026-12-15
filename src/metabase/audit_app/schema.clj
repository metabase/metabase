(ns metabase.audit-app.schema
  "Malli schemas for the audit-app module."
  (:require
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.schema :as models.schema]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::audit-log.details
  "The `:details` column of a AuditLog, decoded."
  :map)

(def ^:private properties
  "The schema of each property of an AuditLog."
  {:topic         [:or :keyword :string]
   :timestamp     ms/TemporalInstant
   :end_timestamp ms/TemporalInstant
   :user_id       ::lib.schema.id/user
   :model         [:or :keyword :string]
   :model_id      :int
   :details       ::audit-log.details
   :id            ms/PositiveInt})

(mr/def ::audit-log
  "A AuditLog as selected from the app DB: every column of `:audit_log`."
  (models.schema/map-of
   properties
   {:required [:id]
    :optional [:topic :timestamp :end_timestamp :user_id :model :model_id :details]}))

(mr/def ::audit-log.update
  "What an update (or insert) of a AuditLog accepts: every column of `:audit_log` except `id`, all optional."
  (models.schema/map-of
   properties
   {:optional [:topic :timestamp :end_timestamp :user_id :model :model_id :details]}))

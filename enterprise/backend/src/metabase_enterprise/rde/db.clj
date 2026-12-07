(ns metabase-enterprise.rde.db
  "Application database queries for the Metabase Code onboarding handoff."
  (:require
   [toucan2.core :as t2]))

(defn databases
  "Return databases available for handoff in ID order."
  []
  (t2/select :model/Database :is_sample false :is_audit false {:order-by [[:id :asc]]}))

(defn active-admin-email
  "Return the user's email if they are an active superuser."
  [user-id]
  (t2/select-one-fn :email :model/User :id user-id :is_active true :is_superuser true))

(defn handoff-api-keys
  "Return masked API key metadata for keys named with the handoff prefix."
  [name-prefix]
  (mapv #(select-keys % [:id :name :masked_key :created_at])
        (t2/select [:model/ApiKey :id :name :key_prefix :created_at]
                   :name [:like (str name-prefix "%")]
                   {:order-by [[:created_at :desc] [:id :desc]]})))

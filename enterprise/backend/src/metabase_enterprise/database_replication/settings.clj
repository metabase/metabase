(ns metabase-enterprise.database-replication.settings
  (:require
   [metabase.premium-features.core :as premium-features :refer [defenterprise]]
   [metabase.settings.core :as setting :refer [defsetting]]
   [metabase.util.i18n :refer [deferred-tru]]))

(defsetting database-replication-enabled
  (deferred-tru "When enabled, we show users a button to replicate their database to a data warehouse.")
  :visibility :admin
  :type :boolean
  :doc false
  :export? false
  :setter :none
  :getter (fn []
            (and
             (premium-features/is-hosted?)
             (premium-features/has-feature? :attached-dwh)
             (premium-features/has-feature? :etl-connections)
             (premium-features/has-feature? :etl-connections-pg)
             ;; Need to know the store-api-url to make requests to HM
             (some? (setting/get :store-api-url))
             ;; Need [[api-key]] to make requests to HM
             (some? (setting/get :api-key)))))

(defsetting database-replication-connections
  (deferred-tru "Mapping from database-id to replication connection information.")
  :visibility :admin
  :doc false
  :export? false
  :type :json
  :default {}
  :cache? false
  :encryption :when-encryption-key-set)

(defn database-connection-key
  "The key of the Database with `database-id` in [[database-replication-connections]]."
  [database-id]
  (keyword (str database-id)))

(defn database-connection-id
  "The replication connection id of the Database with `database-id` in `conns`, a value of
  [[database-replication-connections]], or nil when it has none."
  [conns database-id]
  (:connection-id (get conns (database-connection-key database-id))))

(defenterprise replicated-database-ids
  "The ids among `database-ids` of the Databases with a replication connection. Checked whatever the token says: a
  connection made while the features were on can still be running."
  :feature :none
  [database-ids]
  (let [conns (database-replication-connections)]
    (into #{} (filter #(database-connection-id conns %)) database-ids)))

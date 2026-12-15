(ns metabase.sync.sync-metadata.default-schema
  (:require
   [metabase.driver.sql :as driver.sql]
   [metabase.driver.util :as driver.u]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.util.malli :as mu]
   [metabase.warehouses.models.database :as database]))

(mu/defn sync-default-schema! :- [:map [:default-schema [:maybe :string]]]
  "Ask the driver which schema unqualified table references use and persist it on `database`."
  [database :- ::lib.schema.metadata/database]
  (let [driver         (driver.u/database->driver database)
        default-schema (driver.sql/default-schema driver database)]
    (when-not (= default-schema (:default-schema database))
      (database/update-databases! [{:id (:id database) :default_schema default-schema}]))
    {:default-schema default-schema}))

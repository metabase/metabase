(ns metabase.warehouses.core
  (:require
   [metabase.warehouses.app-db-copy]
   [metabase.warehouses.db]
   [metabase.warehouses.provider-detection]
   [metabase.warehouses.settings]
   [metabase.warehouses.util]
   [potemkin :as p]))

(comment metabase.warehouses.app-db-copy/keep-me
         metabase.warehouses.db/keep-me
         metabase.warehouses.provider-detection/keep-me
         metabase.warehouses.settings/keep-me
         metabase.warehouses.util/keep-me)

(p/import-vars
 [metabase.warehouses.app-db-copy
  transform-database]
 [metabase.warehouses.db
  non-audit-non-destination-databases]
 [metabase.warehouses.provider-detection
  detect-provider-from-database]
 [metabase.warehouses.settings
  cloud-gateway-ips
  disable-auto-sync]
 [metabase.warehouses.util
  get-database
  test-connection-details
  test-database-connection])

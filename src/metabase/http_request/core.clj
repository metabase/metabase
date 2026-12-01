(ns metabase.http-request.core
  (:require
   [metabase.http-request.settings]
   [potemkin :as p]))

(p/import-vars
 [metabase.http-request.settings
  http-request-allowed-networks
  http-request-identity-allowed-origins])

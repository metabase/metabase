(ns metabase-enterprise.http-request.core
  (:require
   [metabase-enterprise.http-request.settings]
   [potemkin :as p]))

(p/import-vars
 [metabase-enterprise.http-request.settings
  http-request-allowed-networks
  http-request-identity-allowed-origins])

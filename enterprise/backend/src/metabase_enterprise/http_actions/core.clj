(ns metabase-enterprise.http-actions.core
  "What other modules read about HTTP actions."
  (:require
   [metabase-enterprise.http-actions.execute :as execute]
   [metabase-enterprise.http-actions.resolve :as resolve]
   [potemkin :as p]))

(p/import-vars
 [execute
  request-id]
 [resolve
  resolve-definition])

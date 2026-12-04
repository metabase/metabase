(ns metabase-enterprise.http-actions.core
  "The data apps feature's side of the hooks that [[metabase.actions.http-action]] declares."
  (:require
   [metabase-enterprise.http-actions.impl :as impl]
   [metabase.premium-features.core :refer [defenterprise]]
   [potemkin :as p]))

(p/import-vars
 [impl
  cache-ttl-seconds
  request-id
  resolve-definition])

(defenterprise validate!
  "Throws what [[metabase-enterprise.http-actions.impl/validate!]] throws for `action`, an HTTP action about to be
  written, an import's too."
  :feature :data-apps
  [action import?]
  (impl/validate! action import?))

(defenterprise action-parameters
  "The parameters [[metabase-enterprise.http-actions.impl/action-parameters]] computes for the HTTP `action`."
  :feature :data-apps
  [action]
  (impl/action-parameters action))

(defenterprise with-statuses
  "`actions` with the status of each HTTP action among them, as [[metabase-enterprise.http-actions.impl/with-statuses]]
  reads them."
  :feature :data-apps
  [actions]
  (impl/with-statuses actions))

(defenterprise execute!
  "Run the HTTP `action` as [[metabase-enterprise.http-actions.impl/execute!]] does."
  :feature :data-apps
  [action request-parameters opts]
  (impl/execute! action request-parameters opts))

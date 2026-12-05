(ns metabase-enterprise.http-actions.core
  "The data apps feature's side of the hooks that [[metabase.actions.http-action]] declares."
  (:require
   [metabase-enterprise.http-actions.execute :as execute]
   [metabase-enterprise.http-actions.resolve :as resolve]
   [metabase.premium-features.core :refer [defenterprise]]
   [potemkin :as p]))

(p/import-vars
 [execute
  request-id]
 [resolve
  cache-ttl-seconds
  resolve-definition])

(defenterprise validate!
  "Throws what [[metabase-enterprise.http-actions.resolve/validate!]] throws for `action`, an HTTP action about to be
  written, an import's too."
  :feature :data-apps
  [action import?]
  (resolve/validate! action import?))

(defenterprise action-parameters
  "The parameters [[metabase-enterprise.http-actions.resolve/action-parameters]] computes for the HTTP `action`."
  :feature :data-apps
  [action]
  (resolve/action-parameters action))

(defenterprise with-statuses
  "`actions` with the status of each HTTP action among them, as [[metabase-enterprise.http-actions.resolve/with-statuses]]
  reads them."
  :feature :data-apps
  [actions]
  (resolve/with-statuses actions))

(defenterprise execute!
  "Run the HTTP `action` as [[metabase-enterprise.http-actions.execute/execute!]] does."
  :feature :data-apps
  [action request-parameters opts]
  (execute/execute! action request-parameters opts))

(ns metabase-enterprise.http-actions.core
  "The data apps feature's side of the hooks that [[metabase.actions.http-action]] declares."
  (:require
   [metabase-enterprise.http-actions.impl :as impl]
   [metabase.premium-features.core :refer [defenterprise]]
   [potemkin :as p]))

(p/import-vars
 [impl
  request-id
  resolve-definition])

(defenterprise validate!
  "Throws what [[metabase-enterprise.http-actions.impl/validate!]] throws for `action`, an HTTP action about to be
  written, an import's too."
  :feature :data-apps
  [action _import?]
  (impl/validate! action))

(defenterprise computed-parameters
  "The parameters [[metabase-enterprise.http-actions.impl/computed-parameters]] computes from `http-action-map`."
  :feature :data-apps
  [http-action-map]
  (impl/computed-parameters http-action-map))

(defenterprise execute!
  "Run the HTTP `action` as [[metabase-enterprise.http-actions.impl/execute!]] does."
  :feature :data-apps
  [action request-parameters opts]
  (impl/execute! action request-parameters opts))

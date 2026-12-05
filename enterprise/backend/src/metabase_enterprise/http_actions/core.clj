(ns metabase-enterprise.http-actions.core
  "The data apps feature's side of the hooks that [[metabase.actions.http-action]] declares."
  (:require
   [metabase-enterprise.http-actions.execute :as execute]
   [metabase-enterprise.http-actions.parameter :as parameter]
   [metabase-enterprise.http-actions.resolve :as resolve]
   [metabase.premium-features.core :refer [defenterprise]]
   [potemkin :as p]))

(p/import-vars
 [execute
  request-id]
 [resolve
  resolve-definition])

(defenterprise validate!
  "Throws what [[metabase-enterprise.http-actions.resolve/validate!]] throws for `action`, an HTTP action about to be
  written, an import's too."
  :feature :data-apps
  [action _import?]
  (resolve/validate! action))

(defenterprise computed-parameters
  "The parameters [[metabase-enterprise.http-actions.parameter/computed-parameters]] computes from `http-action-map`."
  :feature :data-apps
  [http-action-map]
  (parameter/computed-parameters http-action-map))

(defenterprise execute!
  "Run the HTTP `action` as [[metabase-enterprise.http-actions.execute/execute!]] does."
  :feature :data-apps
  [action request-parameters opts]
  (execute/execute! action request-parameters opts))

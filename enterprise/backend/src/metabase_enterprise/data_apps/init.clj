(ns metabase-enterprise.data-apps.init
  (:require
   [metabase-enterprise.data-apps.apps]
   [metabase-enterprise.data-apps.checks]
   [metabase-enterprise.data-apps.config]
   [metabase-enterprise.data-apps.csp]
   [metabase-enterprise.data-apps.models.data-app]
   [metabase.config.core :as config]))

(when (and (not *compile-files*)
           (not (config/sidecar-boot-profile?)))
  (require 'metabase-enterprise.data-apps.api))

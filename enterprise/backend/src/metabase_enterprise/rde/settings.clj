(ns metabase-enterprise.rde.settings
  "Settings for the Metabase Code onboarding handoff."
  (:require
   [metabase.settings.core :refer [defsetting]]
   [metabase.util.i18n :refer [deferred-tru]]))

(defsetting metabase-code-handoff-enabled
  (deferred-tru "Whether administrators can connect this instance to Metabase Code.")
  :type :boolean
  :visibility :admin
  :default true
  :export? false)

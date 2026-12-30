(ns metabase.metrics.settings
  (:require
   [metabase.settings.core :refer [defsetting]]))

(defsetting metric-dimension-list-cleanup-finished
  "Whether the one-time cleanup of the metric dimension lists that nobody edited has finished on this instance."
  :type       :boolean
  :default    false
  :encryption :no
  :visibility :internal
  :export?    false
  :audit      :never
  :doc        false)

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

(defsetting metric-dimension-list-cleanup-report
  "The report of the last run that the one-time cleanup of the metric dimension lists finished on this instance, with
  the time it finished at."
  :type       :json
  :encryption :no
  :visibility :internal
  :export?    false
  :audit      :never
  :doc        false)

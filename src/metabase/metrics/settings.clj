(ns metabase.metrics.settings
  (:require
   [metabase.settings.core :as setting :refer [defsetting]]))

(defsetting metric-dimension-list-cleanup-mode
  "What the one-time cleanup of the metric dimension lists that nobody edited does on this instance: `dry-run`, the
  default, examines the stored lists, reports what a real run would do with them, and changes no list; `clear` is the
  real run. Any other text, such as `:clear` or `CLEAR`, counts as `dry-run`."
  :type       :keyword
  :default    :dry-run
  :encryption :no
  :visibility :internal
  :export?    false
  :audit      :never
  :doc        false
  :getter     (fn []
                (if (= :clear (setting/get-value-of-type :keyword :metric-dimension-list-cleanup-mode))
                  :clear
                  :dry-run)))

(defsetting metric-dimension-list-cleanup-finished
  "The mode of the last run that the one-time cleanup of the metric dimension lists finished on this instance:
  `dry-run` or `clear`, and not set before a run has finished."
  :type       :keyword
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

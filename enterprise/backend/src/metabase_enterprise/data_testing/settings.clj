(ns metabase-enterprise.data-testing.settings
  (:require
   [metabase.settings.core :refer [defsetting]]))

(defsetting data-test-run-result-retention-days
  "How many days a test run keeps its stored result. Older results are cleared daily; the runs stay in the history
  until `data-test-run-retention-days` removes them. Set to 0 to keep every result."
  :encryption :no
  :type       :integer
  :default    30
  :visibility :internal
  :export?    false
  :audit      :never)

(defsetting data-test-run-retention-days
  "How many days finished test runs and suite runs stay in the history. Older ones are deleted daily, except the
  newest run of each test that still exists. Set to 0 to keep every run."
  :encryption :no
  :type       :integer
  :default    180
  :visibility :internal
  :export?    false
  :audit      :never)

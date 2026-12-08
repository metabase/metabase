(ns metabase-enterprise.data-testing.stats
  "Data test counts for the anonymous stats ping."
  (:require
   [metabase-enterprise.data-testing.db :as data-testing.db]
   [metabase.premium-features.core :refer [defenterprise]]))

(defenterprise data-test-counts
  "The number of saved data tests of every type, and of data test runs started at or after `since`, whatever the token
  says, since the rows outlive the feature."
  :feature :none
  [since]
  {:tests (data-testing.db/saved-test-count)
   :runs  (data-testing.db/test-run-count-since since)})

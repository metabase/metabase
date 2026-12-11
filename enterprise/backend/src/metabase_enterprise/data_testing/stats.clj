(ns metabase-enterprise.data-testing.stats
  "Data test counts for the anonymous stats ping."
  (:require
   [malli.core :as mc]
   [metabase-enterprise.data-testing.db :as data-testing.db]
   [metabase-enterprise.data-testing.schema :as data-testing.schema]
   [metabase-enterprise.data-testing.test-type :as data-testing.test-type]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.util.malli.registry :as mr]))

(defenterprise data-test-counts
  "Returns `{:tests n :runs m}`: `n` saved data tests of every type, and `m` data test runs started at or after
  `since`, with or without the `:transforms-testing` feature."
  ;; Tests and runs saved while the feature was on remain after it is off.
  :feature :none
  [since]
  {:tests (transduce (map #(data-testing.db/saved-test-count (:model (data-testing.test-type/spec %))))
                     + 0 (mc/children (mr/resolve-schema ::data-testing.schema/test-type)))
   :runs  (data-testing.db/test-run-count-since since)})

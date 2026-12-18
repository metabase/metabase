(ns metabase.driver.built-in-features-test
  (:require
   [clojure.test :refer :all]
   [metabase.driver.built-in-features :as built-in-features]
   [metabase.driver.postgres]
   [metabase.driver.util :as driver.u]
   [metabase.test.fixtures :as fixtures]))

(comment metabase.driver.postgres/keep-me)

;;; a driver can read a setting to say whether it supports a feature
(use-fixtures :once (fixtures/initialize :db))

(deftest ^:parallel features-test
  (testing "the features that are built in for a driver are the ones that the driver says it supports"
    (is (= #{:postgres :sql}
           (set (keys built-in-features/features))))
    (doseq [[driver features] built-in-features/features]
      (testing driver
        (is (= (into #{}
                     (remove #(= (namespace %) "test"))
                     (driver.u/features driver {:lib/type :metadata/database, :id 2147483647, :engine driver}))
               features))))))

(ns ^:mb/driver-tests metabase.query-processor.product-analysis-cohorts-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [medley.core :as m]
   [metabase.lib.analysis :as lib.analysis]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.metadata.column :as lib.metadata.column]
   [metabase.lib.test-util :as lib.tu]
   [metabase.query-processor :as qp]
   [metabase.test :as mt]))

(defn- or-later-cohorts-query
  "A Cohorts query of the orders table by month with the \"or later\" rule, planned for the database of `mp`."
  [mp]
  (let [base-query (lib/query mp (lib.metadata/table mp (mt/id :orders)))
        ;; By id, since the drivers don't agree on the case of a column's name.
        column-key (fn [field-name]
                     (lib.metadata.column/column-unique-key
                      (m/find-first (comp #{(mt/id :orders field-name)} :id) (lib/returned-columns base-query))))]
    (lib.analysis/->mbql {:kind                :cohorts
                          :base-query          base-query
                          :columns.person      (column-key :user_id)
                          :columns.timestamp   (column-key :created_at)
                          :granularity         :month
                          :cohorts.return-rule :or-later})))

(deftest ^:parallel cohorts-returns-cte-test
  (mt/test-drivers (mt/normal-driver-select {:+features [:stage-ctes :datetime-diff], :+parent :sql})
    (let [mp           (mt/metadata-provider)
          features     (:features (lib.metadata/database mp))
          without-ctes (lib.tu/merged-mock-metadata-provider
                        mp {:database {:features (disj features :stage-ctes)}})
          with-cte     (or-later-cohorts-query mp)
          without-cte  (or-later-cohorts-query without-ctes)
          cells        (fn [query]
                         (mt/formatted-rows [str int int int 4.0] (qp/process-query query)))]
      (testing "the planner reads the last returns from a CTE only where the database has CTEs"
        (is (= ["returns"] (map :cte-name (:ctes with-cte))))
        (is (nil? (:ctes without-cte))))
      (testing "both ways of planning give the same cells"
        (is (seq (cells with-cte)))
        (is (= (cells without-cte) (cells with-cte)))))))

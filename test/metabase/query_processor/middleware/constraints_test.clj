(ns metabase.query-processor.middleware.constraints-test
  (:require
   [clojure.test :refer :all]
   [metabase.lib.core :as lib]
   [metabase.lib.test-metadata :as meta]
   [metabase.lib.test-util :as lib.tu]
   [metabase.query-processor.middleware.constraints :as qp.constraints]
   [metabase.query-processor.settings :as qp.settings]
   [metabase.test.fixtures :as fixtures]))

(use-fixtures :once (fixtures/initialize :db))

(deftest ^:parallel no-op-without-middleware-options-test
  (testing "don't do anything to queries without [:middleware :add-default-userland-constraints?] and :userland-query? set"
    (is (= {}
           (qp.constraints/maybe-add-default-userland-constraints {})))))

(deftest ^:parallel add-constraints-test
  (testing "if it is *truthy* add the constraints"
    (is (=? {:middleware  {:add-default-userland-constraints? true
                           :userland-query?                   true}
             :constraints {:max-results           @#'qp.constraints/default-aggregated-query-row-limit
                           :max-results-bare-rows @#'qp.constraints/default-unaggregated-query-row-limit}}
            (qp.constraints/maybe-add-default-userland-constraints
             {:middleware {:add-default-userland-constraints? true
                           :userland-query?                   true}})))))

(deftest ^:parallel no-op-if-option-is-false-test
  (testing "don't do anything if it's not truthy"
    (is (= {:middleware {:add-default-userland-constraints? false}}
           (qp.constraints/maybe-add-default-userland-constraints
            {:middleware {:add-default-userland-constraints? false}})))))

(deftest ^:parallel dont-overwrite-existing-constraints-test
  (testing "if it already has constraints, don't overwrite those!"
    (is (= {:middleware  {:add-default-userland-constraints? true
                          :userland-query?                   true}
            :constraints {:max-results           @#'qp.constraints/default-aggregated-query-row-limit
                          :max-results-bare-rows 1}}
           (qp.constraints/maybe-add-default-userland-constraints
            {:constraints {:max-results-bare-rows 1}
             :middleware  {:add-default-userland-constraints? true
                           :userland-query?                   true}})))))

(deftest ^:parallel max-results-bare-rows-should-be-less-than-max-results-test
  (testing "if you specify just `:max-results` it should make sure `:max-results-bare-rows` is <= `:max-results`"
    (is (= {:middleware  {:add-default-userland-constraints? true
                          :userland-query?                   true}
            :constraints {:max-results           5
                          :max-results-bare-rows 5}}
           (qp.constraints/maybe-add-default-userland-constraints
            {:constraints {:max-results 5}
             :middleware  {:add-default-userland-constraints? true
                           :userland-query?                   true}})))))

(deftest ^:parallel max-results-bare-rows-should-be-less-than-max-results-test-2
  (testing "if you specify both it should still make sure `:max-results-bare-rows` is <= `:max-results`"
    (is (= {:middleware  {:add-default-userland-constraints? true
                          :userland-query?                   true}
            :constraints {:max-results           5
                          :max-results-bare-rows 5}}
           (qp.constraints/maybe-add-default-userland-constraints
            {:constraints {:max-results 5, :max-results-bare-rows 10}
             :middleware  {:add-default-userland-constraints? true
                           :userland-query?                   true}})))))

(defn- product-analysis-query []
  (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
      (lib/aggregate (lib/count))
      (lib/breakout (meta/field-metadata :orders :created-at))
      (assoc :product-analysis :cohorts)))

(defn- userland-constraints
  "The constraints of the userland `query` with `constraints`, after the default ones are added."
  [query constraints]
  (:constraints (qp.constraints/maybe-add-default-userland-constraints
                 (cond-> (assoc query :middleware {:add-default-userland-constraints? true
                                                   :userland-query?                   true})
                   constraints (assoc :constraints constraints)))))

(deftest ^:parallel product-analysis-constraints-test
  (let [analysis-limit (qp.settings/product-analysis-max-result-rows)
        bare-rows      (min analysis-limit @#'qp.constraints/default-unaggregated-query-row-limit)]
    (testing "the default constraints of a product analysis have its own row limit"
      (is (= {:max-results analysis-limit, :max-results-bare-rows bare-rows}
             (qp.constraints/default-query-constraints (product-analysis-query))
             (userland-constraints (product-analysis-query) nil))))
    (testing "constraints that a caller chose stay"
      (is (= {:max-results 7, :max-results-bare-rows 7}
             (userland-constraints (product-analysis-query) {:max-results 7, :max-results-bare-rows 7}))))
    (testing "a constraint that a caller left out has the product analysis's default"
      (is (= {:max-results analysis-limit, :max-results-bare-rows 7}
             (userland-constraints (product-analysis-query) {:max-results-bare-rows 7}))))
    (testing "other queries have the usual default constraints"
      (doseq [query [nil (dissoc (product-analysis-query) :product-analysis)]]
        (is (= {:max-results           @#'qp.constraints/default-aggregated-query-row-limit
                :max-results-bare-rows @#'qp.constraints/default-unaggregated-query-row-limit}
               (qp.constraints/default-query-constraints query)))))))

(deftest ^:parallel database-local-constraints-test
  (let [mp    (lib.tu/merged-mock-metadata-provider
               meta/metadata-provider
               {:database {:settings {:aggregated-query-row-limit       200
                                      :unaggregated-query-row-limit     100
                                      :product-analysis-max-result-rows 300}}})
        query (lib/query mp (meta/table-metadata :orders))]
    (testing "the default constraints of a query are those of its database"
      (is (= {:max-results 200, :max-results-bare-rows 100}
             (qp.constraints/default-query-constraints query)))
      (is (= {:max-results 300, :max-results-bare-rows 100}
             (qp.constraints/default-query-constraints (assoc query :product-analysis :cohorts)))))))

(deftest ^:parallel missing-database-constraints-test
  (testing "a query on a database that doesn't exist has the usual default constraints"
    (is (= {:max-results           @#'qp.constraints/default-aggregated-query-row-limit
            :max-results-bare-rows @#'qp.constraints/default-unaggregated-query-row-limit}
           (qp.constraints/default-query-constraints {:database Integer/MAX_VALUE})))))

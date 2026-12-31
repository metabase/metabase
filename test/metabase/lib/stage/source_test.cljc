(ns metabase.lib.stage.source-test
  (:require
   #?@(:cljs ([metabase.test-runner.assert-exprs.approximately-equal]))
   [clojure.test :refer [deftest is testing]]
   [medley.core :as m]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.stage.source :as lib.stage.source]
   [metabase.lib.test-metadata :as meta]
   [metabase.lib.test-util :as lib.tu]))

#?(:cljs (comment metabase.test-runner.assert-exprs.approximately-equal/keep-me))

(deftest ^:parallel source-columns-options-test
  (testing "the options decide the columns, also when the columns with other options are cached"
    (let [mp      (lib.tu/remap-metadata-provider meta/metadata-provider
                                                  (meta/id :orders :product-id)
                                                  (meta/id :products :title))
          columns (fn [query remaps?]
                    (some #(= (:id %) (meta/id :products :title))
                          (lib.stage.source/source-columns query -1 {:include-remaps? remaps?})))]
      (doseq [order [[true false] [false true]]
              :let  [query (lib/append-stage (lib/query mp (meta/table-metadata :orders)))]
              remaps? order]
        (is (= remaps? (boolean (columns query remaps?))))))))

(deftest ^:parallel model-metadata-in-later-stage-test
  (testing "the stage after the query of a model gets what a run of the model measured, and the values that its edits have"
    (let [orders (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                     (lib/expression "Double" (lib/* (meta/field-metadata :orders :total) 2)))
          cols   (mapv #(case (:name %)
                          "Double" (assoc % :fingerprint {:global {:distinct-count 7}})
                          "TOTAL"  (assoc % :description nil, :display-name "Amount")
                          %)
                       (lib/returned-columns orders))
          mp     (-> (lib.tu/merged-mock-metadata-provider
                      meta/metadata-provider
                      {:fields [{:id (meta/id :orders :total), :description "The total"}]})
                     (lib.tu/mock-metadata-provider
                      {:cards [{:id              1
                                :name            "Orders model"
                                :type            :model
                                :database-id     (meta/id)
                                :dataset-query   orders
                                :result-metadata cols}]}))
          query  (-> (lib/query mp (:dataset-query (lib.metadata/card mp 1)))
                     lib/append-stage
                     (assoc-in [:stages 1 :qp/stage-had-source-card] 1))
          column (fn [column-name]
                   (m/find-first #(= (:name %) column-name) (lib.stage.source/source-columns query 1)))]
      (is (=? {:fingerprint {:global {:distinct-count 7}}}
              (column "Double")))
      (is (=? {:display-name "Amount", :description "The total"}
              (column "TOTAL"))))))

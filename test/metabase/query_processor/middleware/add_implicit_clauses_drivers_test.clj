(ns ^:mb/driver-tests metabase.query-processor.middleware.add-implicit-clauses-drivers-test
  "The tests from [[metabase.query-processor.middleware.add-implicit-clauses-test]] that exercise database drivers."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.query-processor.middleware.add-implicit-clauses-drivers-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [metabase.driver :as driver]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.test-util :as lib.tu]
   [metabase.lib.test-util.notebook-helpers :as lib.tu.notebook]
   [metabase.query-processor.preprocess :as qp.preprocess]
   [metabase.query-processor.test :as qp]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]))

(use-fixtures :once (fixtures/initialize :db))

;;; These are Libor's original notes about the code in the middleware that was needed to make this test pass. With
;;; various Lib and QP improvements this just works automatically, so I moved the notes here next to the test. -- Cam
;;;
;;; > In current situation, ie. model as a source, then aggregation and breakout, and finally order by a breakout field,
;;; > [[metabase.lib.order-by/orderable-columns]] returns field ref with integer id, while reference to same field, but
;;; > with string id is present in breakout. Then, [[add-implicit-breakout-order-by]] adds the string ref to order by.
;;; >
;;; > Resulting query would contain both references, while integral is transformed differently -- it contains no
;;; > casting. As that is not part of group by, the query would fail.
;;; >
;;; > Reference: https://github.com/metabase/metabase/issues/44653.
(deftest ^:parallel model-breakout-sort-querying-test
  (mt/test-drivers (mt/normal-drivers)
    (testing "Query with sort, breakout and _model as a source_ works correctly (#44653)."
      (let [mp (lib.tu/mock-metadata-provider
                (mt/metadata-provider)
                {:cards [{:id            1
                          :type          :model
                          :dataset_query (mt/mbql-query orders)}]})]
        (doseq [[message query] {"with a hand-rolled query that doesn't match what the FE/Lib does anymore"
                                 (let [field-id                 (mt/id :products :created_at)
                                       {:keys [base-type name]} (lib.metadata/field mp field-id)]
                                   (lib/query
                                    mp
                                    (mt/mbql-query nil
                                      {:source-table "card__1"
                                       :aggregation  [[:count]]
                                       :breakout     [[:field name {:base-type base-type :temporal-unit :month}]]
                                       ;; using ID here is wrong! This is what Lib did a while back. It no longer does
                                       ;; this (see query below), and at any rate the `fix-bad-field-id-refs`
                                       ;; middleware fixes the query anyway
                                       :order-by     [[:asc [:field field-id {:base-type base-type :temporal-unit :month}]]]
                                       :limit        5})))

                                 "with a query created using Lib to mimic what we create IRL"
                                 (-> (lib/query mp (lib.metadata/card mp 1))
                                     (lib/aggregate (lib/count))
                                     (as-> $query (lib/breakout $query (-> (lib.tu.notebook/find-col-with-spec
                                                                            $query
                                                                            (lib/breakoutable-columns $query)
                                                                            {:display-name "Card 1"}
                                                                            {:display-name "Created At"})
                                                                           (lib/with-temporal-bucket :month))))
                                     (as-> $query (lib/order-by $query (lib.tu.notebook/find-col-with-spec
                                                                        $query
                                                                        (lib/orderable-columns $query)
                                                                        {:display-name "Card 1"}
                                                                        {:display-name "Created At: Month"})))
                                     (lib/limit 5))}]
          (testing message
            (when (= driver/*driver* :h2)
              (testing (str "After preprocessing: should not have added any new order bys. For the hand-rolled"
                            " query, breakout order by should get fixed (converted to a name ref)")
                ;; this actually gets fixed by [[metabase.query-processor.middleware.fix-bad-field-id-refs]]
                (is (=? [[:asc {} [:field {:temporal-unit :month} "CREATED_AT"]]]
                        (-> query qp.preprocess/preprocess :stages second :order-by)))))
            (is (= [1 19 37 64 79]
                   (->> query
                        qp/process-query
                        mt/rows
                        (mapv (comp int second)))))))))))

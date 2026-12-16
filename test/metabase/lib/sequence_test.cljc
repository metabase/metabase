(ns metabase.lib.sequence-test
  (:require
   #?@(:clj  ([metabase.util.json :as json])
       :cljs ([metabase.test-runner.assert-exprs.approximately-equal]))
   [clojure.test :refer [deftest is testing]]
   [medley.core :as m]
   [metabase.lib.core :as lib]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.test-metadata :as meta]
   [metabase.util.malli.registry :as mr]))

#?(:cljs (comment metabase.test-runner.assert-exprs.approximately-equal/keep-me))

(deftest ^:parallel sequence-query-test
  (testing "a sequence query has one integer column, named `n` unless it says otherwise"
    (let [query (lib/sequence-query meta/metadata-provider 10)]
      (is (=? {:database (meta/id)
               :stages   [{:lib/type :mbql.stage/mbql, :source-sequence {:count 10}}]}
              query))
      (is (=? [{:name "n", :base-type :type/Integer, :lib/source :source/sequence}]
              (lib/returned-columns query)))
      (is (= "Sequence of 10" (lib/display-name query))))
    (is (=? [{:name "offset"}]
            (lib/returned-columns (lib/sequence-query meta/metadata-provider 10 {:column-name "offset"}))))))

(deftest ^:parallel sequence-query-composes-test
  (testing "the column of a sequence works like any other column"
    (let [query  (lib/sequence-query meta/metadata-provider 10)
          [n]    (lib/visible-columns query)
          query  (-> query
                     (lib/expression "doubled" (lib/* n 2))
                     (lib/filter (lib/> n 3)))]
      (is (mr/validate ::lib.schema/query query))
      (is (=? {:expressions [[:* {:lib/expression-name "doubled"} [:field {:base-type :type/Integer} "n"] 2]]
               :filters     [[:> {} [:field {:base-type :type/Integer} "n"] 3]]}
              (first (:stages query))))
      (is (= ["n" "doubled"] (map :name (lib/returned-columns query))))))
  (testing "a sequence can be joined"
    (let [seq-query (lib/sequence-query meta/metadata-provider 10)
          query    (lib/join (lib/query meta/metadata-provider (meta/table-metadata :venues))
                             (lib/join-clause seq-query
                                              [(lib/= (meta/field-metadata :venues :price)
                                                      (lib/with-join-alias (first (lib/returned-columns seq-query))
                                                                           "s"))]))]
      (is (mr/validate ::lib.schema/query query))
      (is (=? {:name "n", :lib/source :source/joins}
              (last (lib/returned-columns query)))))))

(deftest ^:parallel sequence-fields-test
  (testing "the column of a sequence can be removed from and added back to :fields"
    (let [query (lib/sequence-query meta/metadata-provider 10)
          [n]   (lib/visible-columns query)
          query (lib/expression query "doubled" (lib/* n 2))
          query (lib/remove-field query -1 n)]
      (is (= ["doubled"] (map :name (lib/returned-columns query))))
      (is (= ["n" "doubled"]
             (map :name (lib/returned-columns
                         (lib/add-field query -1 (m/find-first #(= (:name %) "n") (lib/fieldable-columns query))))))))))

(deftest ^:parallel source-sequence-schema-test
  (testing "a stage has exactly one source"
    (is (not (mr/validate ::lib.schema/query
                          (assoc-in (lib/sequence-query meta/metadata-provider 10)
                                    [:stages 0 :source-table] (meta/id :venues))))))
  (testing "only the first stage can have a sequence for its source"
    (is (not (mr/validate ::lib.schema/query
                          (update (lib/query meta/metadata-provider (meta/table-metadata :venues))
                                  :stages conj {:lib/type :mbql.stage/mbql, :source-sequence {:count 10}})))))
  (testing "the count is positive"
    (is (not (mr/validate ::lib.schema/source-sequence {:count 0})))
    (is (not (mr/validate ::lib.schema/source-sequence {:count 10, :column-name ""})))))

(deftest ^:parallel source-sequence-normalize-test
  (testing "a sequence query survives a JSON round trip, and a stage with a sequence is an MBQL stage"
    (let [query (-> (lib/sequence-query meta/metadata-provider 10 {:column-name "offset"})
                    (dissoc :lib/metadata))]
      #?(:clj (is (= query
                     (lib/normalize ::lib.schema/query (json/decode (json/encode query))))))
      (is (= query
             (lib/normalize ::lib.schema/query
                            (update-in query [:stages 0] dissoc :lib/type))))))
  (testing "a legacy query can have a sequence for its source"
    (is (=? {:stages [{:lib/type        :mbql.stage/mbql
                       :source-sequence {:count 3}
                       :expressions     [[:+ {:lib/expression-name "x"} [:field {} "n"] 1]]}]}
            (lib/query meta/metadata-provider
                       {:database (meta/id)
                        :type     :query
                        :query    {:source-sequence {:count 3}
                                   :expressions     {"x" [:+ [:field "n" {:base-type :type/Integer}] 1]}}})))))

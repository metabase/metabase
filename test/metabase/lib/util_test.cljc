(ns metabase.lib.util-test
  (:require
   #?@(:cljs ([metabase.test-runner.assert-exprs.approximately-equal]))
   [clojure.set :as set]
   [clojure.test :refer [are deftest is testing]]
   [metabase.lib.core :as lib]
   [metabase.lib.test-metadata :as meta]
   [metabase.lib.test-util :as lib.tu]
   [metabase.lib.util :as lib.util]))

#?(:cljs
   (comment metabase.test-runner.assert-exprs.approximately-equal/keep-me))

(deftest ^:parallel pipeline-test
  (are [query expected] (=? expected
                            (lib.util/pipeline query))
    ;; MBQL query
    {:database 1
     :type     :query
     :query    {:source-query {:source-query {:source-table 2}}
                :filter       [:=
                               {:lib/uuid "a1898aa6-4928-4e97-837d-e440ce21085e"}
                               [:field 3 {:lib/uuid "1cb2a996-6ba1-45fb-8101-63dc3105c311"}]
                               "wow"]}}
    {:database 1
     :stages   [{:lib/type     :mbql.stage/mbql
                 :source-table 2}
                {:lib/type :mbql.stage/mbql}
                {:lib/type :mbql.stage/mbql
                 :filters  [[:=
                             {:lib/uuid "a1898aa6-4928-4e97-837d-e440ce21085e"}
                             [:field 3 {:lib/uuid "1cb2a996-6ba1-45fb-8101-63dc3105c311"}]
                             "wow"]]}]}

    ;; native query
    {:database 1
     :type     :native
     :native   {:query "SELECT * FROM VENUES;"}}
    {:database 1
     :stages   [{:lib/type :mbql.stage/native
                 :native   "SELECT * FROM VENUES;"}]}

    ;; already a pipeline: nothing to do
    {:database 1
     :lib/type :mbql/query
     :stages   [{:lib/type :mbql.stage/native
                 :native   "SELECT * FROM VENUES;"}]}
    {:database 1
     :lib/type :mbql/query
     :stages   [{:lib/type :mbql.stage/native
                 :native   "SELECT * FROM VENUES;"}]}))

(deftest ^:parallel pipeline-joins-test
  ;; this isn't meant to be 100% correct MBQL 5 -- `->pipeline` is just supposed to put stuff in the generally correct
  ;; shape, just to make sure we have `:stages` and stuff looking the way they should. [[metabase.lib.convert]] uses
  ;; this as part of what it does
  (is (=? {:lib/type :mbql/query
           :stages   [{:lib/type    :mbql.stage/mbql
                       :fields      [[:field (meta/id :categories :name) {:join-alias "CATEGORIES__via__CATEGORY_ID"}]]
                       :joins       [{:lib/type    :mbql/join
                                      :alias       "CATEGORIES__via__CATEGORY_ID"
                                      :conditions  [[:=
                                                     [:field (meta/id :venues :category-id)]
                                                     [:field (meta/id :categories :id) {:join-alias "CATEGORIES__via__CATEGORY_ID"}]]]
                                      :strategy    :left-join
                                      :fk-field-id (meta/id :venues :category-id)
                                      :stages      [{:lib/type     :mbql.stage/mbql
                                                     :source-table (meta/id :venues)}]}]}]
           :database (meta/id)}
          (lib.util/pipeline
           {:database (meta/id)
            :type     :query
            :query    {:fields [[:field (meta/id :categories :name) {:join-alias "CATEGORIES__via__CATEGORY_ID"}]]
                       :joins  [{:alias        "CATEGORIES__via__CATEGORY_ID"
                                 :source-table (meta/id :venues)
                                 :condition    [:=
                                                [:field (meta/id :venues :category-id)]
                                                [:field (meta/id :categories :id) {:join-alias "CATEGORIES__via__CATEGORY_ID"}]]
                                 :strategy     :left-join
                                 :fk-field-id  (meta/id :venues :category-id)}]}}))))

(deftest ^:parallel pipeline-joins-test-2
  (testing "Make sure we don't add unnecessary stages to joins when pipelining"
    (let [query {:database 33001
                 :type     :query
                 :query    {:aggregation  [[:count]]
                            :joins        [{:source-query {:source-table 33010
                                                           :parameters   [{:name "id", :type :category, :target [:field 33100 nil], :value 5}]}
                                            :alias        "c"
                                            :condition    [:= [:field 33402 nil] [:field 33100 {:join-alias "c"}]]
                                            :parameters   [{:type "category", :target [:field 33101 nil], :value "BBQ"}]}]
                            :source-table 33040}}]
      (is (=? {:stages [{:joins [{:stages [{}]}]}]}
              (lib.util/pipeline query))))))

(deftest ^:parallel pipeline-source-metadata-test
  (testing "`:source-metadata` should get moved to the previous stage as `:lib/stage-metadata`"
    (is (=? {:lib/type :mbql/query
             :stages   [{:lib/type           :mbql.stage/mbql
                         :source-table       (meta/id :venues)
                         :lib/stage-metadata {:lib/type :metadata/results
                                              :columns  [(meta/field-metadata :venues :id)]}}
                        {:lib/type :mbql.stage/mbql}]}
            (lib.util/pipeline
             {:database (meta/id)
              :type     :query
              :query    {:source-query    {:source-table (meta/id :venues)}
                         :source-metadata [(meta/field-metadata :venues :id)]}})))))

(deftest ^:parallel query-stage-test
  (is (=? {:lib/type     :mbql.stage/mbql
           :source-table 1}
          (lib.util/query-stage {:database 1
                                 :lib/type :mbql/query
                                 :stages   [{:lib/type     :mbql.stage/mbql
                                             :source-table 1}]}
                                0))))

(deftest ^:parallel query-stage-test-2
  (are [index expected] (=? expected
                            (lib.util/query-stage {:database 1
                                                   :lib/type :mbql/query
                                                   :stages   [{:lib/type     :mbql.stage/mbql
                                                               :source-table 1}
                                                              {:lib/type     :mbql.stage/mbql}]}
                                                  index))
    0 {:lib/type     :mbql.stage/mbql
       :source-table 1}
    1 {:lib/type :mbql.stage/mbql}))

(deftest ^:parallel query-stage-test-3
  (testing "negative index"
    (are [index expected] (=? expected
                              (lib.util/query-stage {:database 1
                                                     :lib/type :mbql/query
                                                     :stages   [{:lib/type     :mbql.stage/mbql
                                                                 :source-table 1}
                                                                {:lib/type     :mbql.stage/mbql}]}
                                                    index))
      -1 {:lib/type :mbql.stage/mbql}
      -2 {:lib/type     :mbql.stage/mbql
          :source-table 1})))

(deftest ^:parallel query-stage-test-4
  (testing "Out of bounds"
    (let [query {:database 1
                 :lib/type :mbql/query
                 :stages   [{:lib/type     :mbql.stage/mbql
                             :source-table 1}
                            {:lib/type     :mbql.stage/mbql}]}]
      (is (thrown-with-msg?
           #?(:clj Throwable :cljs js/Error)
           #"Stage 2 does not exist"
           (lib.util/query-stage query 2)))
      (is (thrown-with-msg?
           #?(:clj Throwable :cljs js/Error)
           #"Stage -3 does not exist"
           (lib.util/query-stage query -3))))))

(deftest ^:parallel update-query-stage-test
  (is (=? {:database 1
           :stages   [{:lib/type     :mbql.stage/mbql
                       :source-table 1
                       :aggregation  [[:count {:lib/uuid "00000000-0000-0000-0000-000000000000"}]]}]}
          (lib.util/update-query-stage {:database 1
                                        :type     :query
                                        :query    {:source-table 1}}
                                       0
                                       update
                                       :aggregation
                                       conj
                                       [:count {:lib/uuid "00000000-0000-0000-0000-000000000000"}])))
  (are [stage expected] (=? expected
                            (lib.util/update-query-stage {:database 1
                                                          :type     :query
                                                          :query    {:source-query {:source-table 1}}}
                                                         stage
                                                         update
                                                         :aggregation
                                                         conj
                                                         [:count {:lib/uuid "00000000-0000-0000-0000-000000000000"}]))
    0 {:database 1
       :stages   [{:lib/type     :mbql.stage/mbql
                   :source-table 1
                   :aggregation  [[:count {:lib/uuid "00000000-0000-0000-0000-000000000000"}]]}
                  {:lib/type :mbql.stage/mbql}]}
    1 {:database 1
       :stages   [{:lib/type     :mbql.stage/mbql
                   :source-table 1}
                  {:lib/type    :mbql.stage/mbql
                   :aggregation [[:count {:lib/uuid "00000000-0000-0000-0000-000000000000"}]]}]}
    -1 {:database 1
        :stages   [{:lib/type     :mbql.stage/mbql
                    :source-table 1}
                   {:lib/type    :mbql.stage/mbql
                    :aggregation [[:count {:lib/uuid "00000000-0000-0000-0000-000000000000"}]]}]})
  (testing "out of bounds"
    (is (thrown-with-msg?
         #?(:clj Throwable :cljs js/Error)
         #"Stage 2 does not exist"
         (lib.util/update-query-stage {:database 1
                                       :type     :query
                                       :query    {:source-query {:source-table 1}}}
                                      2
                                      update
                                      :aggregation
                                      conj
                                      [:count {:lib/uuid "00000000-0000-0000-0000-000000000000"}])))))

(deftest ^:parallel ensure-mbql-final-stage-test
  (is (=? {:database 1
           :stages   [{:lib/type     :mbql.stage/mbql
                       :source-table 2}]}
          (lib.util/ensure-mbql-final-stage {:database 1
                                             :type     :query
                                             :query    {:source-table 2}})))
  (is (=? {:database 1
           :stages   [{:lib/type :mbql.stage/native
                       :native   "SELECT * FROM venues;"}
                      {:lib/type :mbql.stage/mbql}]}
          (lib.util/ensure-mbql-final-stage {:database 1
                                             :type     :native
                                             :native   {:query "SELECT * FROM venues;"}}))))

(deftest ^:parallel strip-id-test
  (are [exp in] (= exp (lib.util/strip-id in))
    "foo"            "foo"
    "Fancy Name"     "Fancy Name"
    "Customer"       "Customer ID"
    "Customer"       "Customer id"
    "some id number" "some id number"))

(deftest ^:parallel original-isa?
  (are [exp typ] (lib.util/original-isa? exp typ)
    (lib/ref (meta/field-metadata :products :id))
    :type/Number

    (lib/ref (meta/field-metadata :products :created-at))
    :type/Temporal

    (-> (meta/field-metadata :products :created-at)
        (lib/with-temporal-bucket :day-of-week)
        lib/ref)
    :type/Temporal

    (-> (meta/field-metadata :products :created-at)
        lib/ref
        (lib/with-temporal-bucket :day-of-week))
    :type/Temporal))

(deftest ^:parallel top-level-expression-clause-do-not-wrap-values-test
  (testing "named-expression-clause should not wrap a :value clause in another :value clause"
    (is (=? [:value {:semantic-type :type/Country, :base-type :type/Text, :lib/expression-name "Country"}
             "United States"]
            (lib.util/top-level-expression-clause
             [:value {:semantic-type :type/Country, :base-type :type/Text, :lib/uuid (str (random-uuid))}
              "United States"]
             "Country")))))

(deftest ^:parallel fresh-uuids-keeps-order-test
  (testing "fresh-uuids keeps the order of a list or a lazy sequence"
    (is (= [1 2 3]
           (lib.util/fresh-uuids '(1 2 3))
           (lib.util/fresh-uuids (map inc [0 1 2]))))))

(deftest ^:parallel fresh-uuids-test
  (is (=? [:=
           {:lib/uuid (partial not= "8044c5a1-10ab-4122-8663-aa544074c082")}
           [:field {:lib/uuid (partial not= "36a2abff-e4ae-4752-b232-4885e08f52ea")} 5]
           "abc"]
          (lib.util/fresh-uuids
           [:=
            {:lib/uuid "8044c5a1-10ab-4122-8663-aa544074c082"}
            [:field {:lib/uuid "36a2abff-e4ae-4752-b232-4885e08f52ea"} 5]
            "abc"]))))

(deftest ^:parallel fresh-uuids-preserving-refs-ctes-test
  (let [query     (reduce lib/wrap-as-cte (lib.tu/venues-query) ["a" "b"])
        refreshed (lib.util/fresh-uuids-preserving-refs query)
        [a b]     (lib/ctes refreshed)]
    (testing "a reference to a CTE declared in the query changes to the new uuid of that CTE"
      (is (empty? (set/intersection (set (map :lib/uuid (lib/ctes query)))
                                    (set (map :lib/uuid (lib/ctes refreshed))))))
      (is (= (:lib/uuid b) (-> refreshed :stages first :source-cte)))
      (is (= (:lib/uuid a) (-> b :query :stages first :source-cte))))
    (testing "a reference to a CTE declared outside of the refreshed stages does not change"
      (let [stages (:stages query)]
        (is (= (map :source-cte stages)
               (map :source-cte (lib.util/fresh-uuids-preserving-refs stages))))))
    (testing "an aggregation ref in a stage that reads a CTE changes to the new uuid of the aggregation"
      (let [query                          (lib/aggregate query (lib/count))
            query                          (lib/order-by query (lib/aggregation-ref query 0))
            {:keys [aggregation order-by]} (first (:stages (lib.util/fresh-uuids-preserving-refs query)))
            [[_count {ag-uuid :lib/uuid}]] aggregation
            [[_asc _opts [_ag _ag-opts ref-uuid]]] order-by]
        (is (= ag-uuid ref-uuid))))))

(def ^:private single-stage-query
  (lib.tu/venues-query))

(def ^:private two-stage-query
  (-> (lib/append-stage single-stage-query)
      (lib/filter (lib/= 1 (meta/field-metadata :venues :id)))))

(deftest ^:parallel first-stage?-test
  (testing "should return true for the first stage"
    (is (true? (lib.util/first-stage? single-stage-query 0)))
    (is (true? (lib.util/first-stage? two-stage-query 0))))
  (testing "should return false for the second stage"
    (is (false? (lib.util/first-stage? two-stage-query 1))))
  (testing "should throw for invalid index"
    (are [form] (thrown-with-msg?
                 #?(:clj Throwable :cljs js/Error)
                 #"Stage .* does not exist"
                 form)
      (lib.util/first-stage? single-stage-query 1)
      (lib.util/first-stage? single-stage-query -2)
      (lib.util/first-stage? two-stage-query 2)
      (lib.util/first-stage? two-stage-query -3))))

(deftest ^:parallel last-stage?-test
  (testing "should return true for the last stage"
    (is (true? (lib.util/last-stage? single-stage-query 0)))
    (is (true? (lib.util/last-stage? two-stage-query 1))))
  (testing "should return false for a non-last stage"
    (is (false? (lib.util/last-stage? two-stage-query 0))))
  (testing "should throw for invalid index"
    (are [form] (thrown-with-msg?
                 #?(:clj Throwable :cljs js/Error)
                 #"Stage .* does not exist"
                 form)
      (lib.util/last-stage? single-stage-query 1)
      (lib.util/last-stage? single-stage-query -2)
      (lib.util/last-stage? two-stage-query 2)
      (lib.util/last-stage? two-stage-query -3))))

(deftest ^:parallel drop-later-stages-test
  (is (= 1 (lib/stage-count (lib.util/drop-later-stages single-stage-query 0))))
  (is (= 1 (lib/stage-count (lib.util/drop-later-stages single-stage-query -1))))
  (is (= single-stage-query (lib.util/drop-later-stages single-stage-query 0)))
  (is (= 1 (lib/stage-count (lib.util/drop-later-stages two-stage-query 0))))
  (is (= 1 (lib/stage-count (lib.util/drop-later-stages two-stage-query -2))))
  (is (= 2 (lib/stage-count (lib.util/drop-later-stages two-stage-query 1))))
  (is (= 2 (lib/stage-count (lib.util/drop-later-stages two-stage-query -1))))
  (is (= two-stage-query (lib.util/drop-later-stages two-stage-query -1))))

(deftest ^:parallel do-not-add-extra-stages-to-join-test
  (is (=? {:stages [{:source-table 45060
                     :joins        [{:alias  "PRODUCTS__via__PRODUCT_ID"
                                     :stages [{:source-table 45050
                                               :fields       [[:field 45500 {:base-type :type/BigInteger}]
                                                              [:field 45507 {:base-type :type/Text}]]}]}]}]}
          (lib.util/pipeline '{:database 45001
                               :type     :query
                               :query    {:source-table 45060
                                          :joins        [{:strategy     :left-join
                                                          :alias        "PRODUCTS__via__PRODUCT_ID"
                                                          :fk-field-id  45607
                                                          :condition    [:=
                                                                         [:field 45607 nil]
                                                                         [:field 45500 {:join-alias "PRODUCTS__via__PRODUCT_ID"}]]
                                                          :source-query {:source-table 45050
                                                                         :fields       [[:field 45500 {:base-type :type/BigInteger}]
                                                                                        [:field 45507 {:base-type :type/Text}]]}}]}}))))

(deftest ^:parallel pipeline-puts-join-metadata-in-the-correct-place-test
  (testing "Should be able to convert a query with metadata to MBQL 5 correctly (without normalization errors)"
    (let [query {:database 83001
                 :type     :query
                 :query    {:joins        [{:alias           "Q1"
                                            :fields          :all
                                            :condition       [:=
                                                              [:field "CC" {:base-type :type/Integer}]
                                                              [:field "CC" {:base-type :type/Integer, :join-alias "Q1"}]]
                                            :source-query    {:expressions     {"CC" [:+ 1 1]}
                                                              :source-query    {:source-table 83050
                                                                                :aggregation  [[:count]]
                                                                                :breakout     [[:field 83502 nil]]}
                                                              :source-metadata [{:name "CATEGORY"}
                                                                                {:name "count"}]}
                                            :source-metadata [{:name "CATEGORY"}
                                                              {:name "count"}
                                                              {:name "CC", :lib/expression-name "CC"}]}]
                            :source-query {:expressions  {"CC" [:+ 1 1]}
                                           :source-query {:source-table 83050
                                                          :aggregation  [[:count]]
                                                          :breakout     [[:field 83502 nil]]}}}}]
      (is (=? {:stages [{:source-table 83050
                         :aggregation  [[:count]]
                         :breakout     [[:field 83502 nil]]}
                        {:expressions {"CC" [:+ 1 1]}}
                        {:joins [{:alias           "Q1"
                                  :fields          :all
                                  :source-metadata (symbol "nil #_\"key is not present.\"")
                                  :conditions      [[:=
                                                     [:field "CC" {:base-type :type/Integer}]
                                                     [:field "CC" {:base-type :type/Integer, :join-alias "Q1"}]]]
                                  :stages          [{:source-table       83050
                                                     :aggregation        [[:count]]
                                                     :breakout           [[:field 83502 nil]]
                                                     :lib/stage-metadata {:columns [{:name "CATEGORY"}
                                                                                    {:name "count"}]}}
                                                    {:expressions        {"CC" [:+ 1 1]}
                                                     :lib/stage-metadata {:columns [{:name "CATEGORY"}
                                                                                    {:name "count"}
                                                                                    {:name "CC", :lib/expression-name "CC"}]}}]}]}]}
              (lib.util/pipeline query))))))

#?(:clj
   (deftest ^:parallel recover-test
     (testing "returns the thunk's value when nothing is thrown"
       (is (= 42 (lib.util/recover (fn [] 42) (fn [_] :unreached)))))
     (testing "recoverable throwables reach the handler unchanged -- any Exception, plus AssertionError"
       (are [make] (let [e (make)]
                     (identical? e (lib.util/recover (fn [] (throw e)) (fn [caught] caught))))
         #(AssertionError. "bad data")
         #(RuntimeException.)
         #(ex-info "boom" {})
         #(InterruptedException.)
         #(java.util.concurrent.TimeoutException.)))
     (testing "fatal Errors propagate uncaught, unchanged"
       (are [make] (let [e (make)]
                     (identical? e (try
                                     (lib.util/recover (fn [] (throw e)) (fn [_] :unreached))
                                     (catch Error caught caught))))
         #(StackOverflowError.)
         #(OutOfMemoryError.)
         #(LinkageError.)
         #(ThreadDeath.)
         #(Error. "generic")))))

(deftest ^:parallel primary-source-stage-test
  (let [venues (lib/query meta/metadata-provider (meta/table-metadata :venues))
        orders (lib/query meta/metadata-provider (meta/table-metadata :orders))
        model  (lib.tu/query-with-source-card)
        union  (lib/union-all [(lib/with-fields orders [(meta/field-metadata :orders :id)])
                               (lib/with-fields venues [(meta/field-metadata :venues :id)])])]
    (testing "a query that starts at a table or a card is its own primary source"
      (is (=? {:source-table (meta/id :venues)} (lib.util/primary-source-stage venues)))
      (is (=? {:source-card 1} (lib.util/primary-source-stage model))))
    (testing "a query that reads a CTE comes from the CTE's primary source"
      (is (=? {:source-table (meta/id :venues)} (lib.util/primary-source-stage (lib/wrap-as-cte venues "v"))))
      (is (=? {:source-card 1} (lib.util/primary-source-stage (lib/wrap-as-cte model "m"))))
      (is (=? {:source-table (meta/id :venues)}
              (lib.util/primary-source-stage (-> venues (lib/wrap-as-cte "inner") (lib/wrap-as-cte "outer"))))))
    (testing "a set operation comes from its first branch"
      (is (=? {:source-table (meta/id :orders)}
              (lib.util/primary-source-stage union)))
      (is (=? {:source-table (meta/id :orders)}
              (lib.util/primary-source-stage (lib/wrap-as-cte union "u")))))
    (testing "a query that starts elsewhere has none"
      (is (nil? (lib.util/primary-source-stage (lib/sequence-query meta/metadata-provider 3))))
      (is (nil? (lib.util/primary-source-stage (lib/native-query meta/metadata-provider "SELECT 1")))))))

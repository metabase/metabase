(ns ^:mb/driver-tests metabase.query-processor.middleware.metrics-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.query-processor.middleware.metrics-test]}}}}}}
  (:require
   [clojure.set :as set]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [mb.hawk.assert-exprs.approximately-equal :as =?]
   [medley.core :as m]
   [metabase.driver :as driver]
   [metabase.lib.convert :as lib.convert]
   [metabase.lib.core :as lib]
   [metabase.lib.hierarchy :as lib.hierarchy]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.metadata.protocols :as lib.metadata.protocols]
   [metabase.lib.options :as lib.options]
   [metabase.lib.test-metadata :as meta]
   [metabase.lib.test-util :as lib.tu]
   [metabase.lib.test-util.macros :as lib.tu.macros]
   [metabase.lib.util :as lib.util]
   [metabase.query-processor.middleware.fetch-source-query :as fetch-source-query]
   [metabase.query-processor.middleware.metrics :as metrics]
   ;; binds mock metadata providers via the ambient store, which the code under test reads
   ^{:clj-kondo/ignore [:deprecated-namespace]} [metabase.query-processor.store :as qp.store]
   [metabase.query-processor.test :as qp]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.util.date-2 :as u.date]))

(set! *warn-on-reflection* true)

;;; TODO (Cam 7/18/25) -- update the tests in this namespace to use mock metadata providers instead of with-temp

(use-fixtures :once (fixtures/initialize :db))

(def ^:private counter (atom 2000))

(defn- add-aggregation-options
  [query options]
  (update-in query [:stages 0 :aggregation 0 1] merge options))

(defn- basic-metric-query []
  (-> (lib/query meta/metadata-provider (meta/table-metadata :products))
      (lib/aggregate (lib/avg (meta/field-metadata :products :rating)))))

(defn- fresh-card-id
  [metadata-provider]
  (loop []
    (let [id (swap! counter inc)]
      (if (seq (lib.metadata.protocols/metadatas metadata-provider {:lib/type :metadata/card, :id #{id}}))
        (recur)
        id))))

(defn- mock-metric
  ([]
   (mock-metric (basic-metric-query)))
  ([query]
   (mock-metric meta/metadata-provider query))
  ([metadata-provider query]
   (mock-metric metadata-provider query nil))
  ([metadata-provider query card-details]
   (let [metric (merge {:lib/type      :metadata/card
                        :id            (fresh-card-id metadata-provider)
                        :entity-id     (u/generate-nano-id)
                        :database-id   (meta/id)
                        :name          "Mock Metric"
                        :type          :metric
                        :dataset-query query}
                       card-details)]
     [metric (lib/composed-metadata-provider
              metadata-provider
              (lib.tu/mock-metadata-provider
               {:cards [metric]}))])))

(defn- adjust
  [query]
  (-> query
      (assoc-in [:info :pivot/original-query] query)
      (#'fetch-source-query/resolve-source-cards)
      (#'metrics/adjust)
      (dissoc :info)))

(defn- check-prometheus-metrics!
  [& {expected-metrics-count  :metabase-query-processor/metrics-adjust
      expected-metrics-errors :metabase-query-processor/metrics-adjust-errors
      metric-and-mp           :metric-and-mp
      query-fn                :query-fn
      check-fn                :check-fn}]
  (let [[source-metric mp] (or metric-and-mp (mock-metric))
        query              (if query-fn
                             (query-fn mp source-metric)
                             (lib/query mp source-metric))]
    (mt/with-prometheus-system! [_ system]
      (check-fn query)
      (is (== expected-metrics-count (mt/metric-value system :metabase-query-processor/metrics-adjust)))
      (is (== expected-metrics-errors (mt/metric-value system :metabase-query-processor/metrics-adjust-errors))))))

(deftest adjust-prometheus-metrics-test
  (testing "adjustment of query with no metrics does not increment either counter"
    (check-prometheus-metrics!
     :metabase-query-processor/metrics-adjust 0
     :metabase-query-processor/metrics-adjust-errors 0
     :query-fn (fn [_mp _metric]
                 (-> (lib/query meta/metadata-provider (meta/table-metadata :products))
                     (lib/aggregate (lib/avg (meta/field-metadata :products :rating)))))
     :check-fn #(is (=? {:stages [{:source-table (meta/id :products)
                                   :aggregation  [[:avg {} [:field {} (meta/id :products :rating)]]]}]}
                        (adjust %)))))
  (testing "successful adjustment does not increment error counter"
    (check-prometheus-metrics!
     :metabase-query-processor/metrics-adjust 1
     :metabase-query-processor/metrics-adjust-errors 0
     :check-fn #(is (=? {:stages [{:source-table (meta/id :products)
                                   :aggregation  [[:avg {} [:field {} (meta/id :products :rating)]]]}]}
                        (adjust %)))))
  (testing "failure to adjust :metric clauses increments error counter"
    (check-prometheus-metrics!
     :metabase-query-processor/metrics-adjust 1
     :metabase-query-processor/metrics-adjust-errors 1
     :check-fn (fn [query]
                 (mt/with-dynamic-fn-redefs [metrics/adjust-metric-stages (fn [_ _ stages] stages)]
                   (try
                     (adjust query)
                     (is false "Failed to throw expected Exception")
                     (catch clojure.lang.ExceptionInfo e
                       (is (= "Failed to replace metric" (ex-message e)))
                       (is (=? {:metric-id   pos-int?
                                :metric-data {:name "Mock Metric"
                                              :aggregation vector?
                                              :query map?}}
                               (ex-data e)))))))))
  (testing "exceptions from other libs also increment error counter"
    (check-prometheus-metrics!
     :metabase-query-processor/metrics-adjust 1
     :metabase-query-processor/metrics-adjust-errors 1
     :check-fn (fn [query]
                 (mt/with-dynamic-fn-redefs [lib.metadata/bulk-metadata-or-throw (fn [& _] (throw (Exception. "Test exception")))]
                   (is (thrown-with-msg?
                        java.lang.Exception
                        #"Test exception"
                        (adjust query)))))))
  (testing "metric missing aggregation increments counter and throws exception"
    (check-prometheus-metrics!
     :metabase-query-processor/metrics-adjust 1
     :metabase-query-processor/metrics-adjust-errors 1
     :metric-and-mp (mock-metric (lib/query meta/metadata-provider (meta/table-metadata :products)))
     :query-fn (fn [mp metric]
                 (-> (lib/query mp (meta/table-metadata :products))
                     (lib/aggregate (lib/+ (lib.options/ensure-uuid
                                            [:metric {} (:id metric)]) 1))))
     :check-fn (fn [query]
                 (is (thrown-with-msg?
                      clojure.lang.ExceptionInfo
                      #"Source metric missing aggregation"
                      (adjust query)))))))

(deftest ^:parallel no-metric-should-result-in-exact-same-query
  (let [query (lib/query meta/metadata-provider (meta/table-metadata :products))]
    (is (= query
           (adjust query)))))

(deftest ^:parallel adjust-basic-source-table-test
  (let [[source-metric mp] (mock-metric)
        query (-> (lib/query mp (meta/table-metadata :products))
                  (lib/aggregate (lib.metadata/metric mp (:id source-metric))))]
    (is (=? {:stages [{:source-table (meta/id :products)
                       :aggregation [[:avg {} [:field {} (meta/id :products :rating)]]]}]}
            (adjust query)))))

(deftest ^:parallel adjust-basic-source-metric-test
  (let [[source-metric mp] (mock-metric)
        query (lib/query mp source-metric)]
    (is (=? {:stages [{:source-table (meta/id :products)
                       :aggregation [[:avg {} [:field {} (meta/id :products :rating)]]]}]}
            (adjust query)))))

(deftest ^:parallel metric-with-name-override-test
  (testing "name from the metric clause options is preserved (GHY-4517) so later stages can reference the column"
    (let [[source-metric mp] (mock-metric)
          query (-> (lib/query mp (meta/table-metadata :products))
                    (lib/aggregate (lib.options/update-options (lib/ref (lib.metadata/metric mp (:id source-metric)))
                                                               assoc :name "avg_rating")))]
      (is (=? {:stages [{:aggregation [[:avg {:name "avg_rating"} some?]]}]}
              (adjust query)))
      (is (= ["avg_rating"]
             (map :name (lib/returned-columns (adjust query))))))))

(deftest ^:parallel adjust-aggregation-metric-ref-test
  (let [[source-metric mp] (mock-metric)
        query (-> (lib/query mp (meta/table-metadata :products))
                  (lib/aggregate (lib/+ (lib.options/ensure-uuid [:metric {} (:id source-metric)]) 1)))]
    (is (=?
         {:stages [{:source-table (meta/id :products)
                    :aggregation [[:+ {} [:avg {} [:field {} (meta/id :products :rating)]] 1]]}]}
         (adjust query)))))

(deftest ^:parallel metric-with-implicit-join-test
  (testing "Metrics with filters on implicitly joined columns should work #43943"
    (let [[source-metric mp] (mock-metric (as-> (lib/query meta/metadata-provider (meta/table-metadata :orders)) $q
                                            (lib/filter $q (lib/= (m/find-first (comp #{(meta/id :products :category)} :id) (lib/filterable-columns $q)) "Gadget"))
                                            (lib/aggregate $q (lib/count))))
          query (-> (lib/query mp (meta/table-metadata :orders))
                    (lib/aggregate (lib.options/ensure-uuid [:metric {} (:id source-metric)])))]
      (is (=?
           {:stages [{:source-table (meta/id :orders)
                      :joins [{:stages [{:source-table (meta/id :products)}]}]
                      :aggregation [[:count {} [:case {}
                                                [[[:= {}
                                                   [:field {} (meta/id :products :category)]
                                                   [:value {} "Gadget"]]
                                                  1]]]]]}]}
           (adjust query)))
      (testing "With an explicit product join in consumer query"
        (is (=?
             {:stages [{:source-table (meta/id :orders)
                        :joins [{:stages [{:source-table (meta/id :products)}]}
                                {:stages [{:source-table (meta/id :products)}]}]
                        :filters [[:= {} [:field {} (meta/id :products :title)] "foobar"]]
                        :aggregation [[:count {} [:case {}
                                                  [[[:= {}
                                                     [:field {} (meta/id :products :category)]
                                                     [:value {} "Gadget"]]
                                                    1]]]]]}]}
             (adjust (as-> (lib/query mp (meta/table-metadata :orders)) $q
                       (lib/join $q (meta/table-metadata :products))
                       (lib/filter $q (lib/= (m/find-first (comp #{(meta/id :products :title)} :id) (lib/filterable-columns $q))
                                             "foobar"))
                       (lib/aggregate $q (lib.options/ensure-uuid [:metric {} (:id source-metric)])))))))
      (testing "With an implicit product join in consumer query"
        (is (=?
             {:stages [{:source-table (meta/id :orders)
                        :joins [{:stages [{:source-table (meta/id :products)}]}]
                        :filters [[:= {} [:field {} (meta/id :products :title)] "foobar"]]
                        :aggregation [[:count {} [:case {}
                                                  [[[:= {}
                                                     [:field {} (meta/id :products :category)]
                                                     [:value {} "Gadget"]]
                                                    1]]]]]}]}
             (adjust (as-> (lib/query mp (meta/table-metadata :orders)) $q
                       (lib/filter $q (lib/= (m/find-first (comp #{(meta/id :products :title)} :id) (lib/filterable-columns $q))
                                             "foobar"))
                       (lib/aggregate $q (lib.options/ensure-uuid [:metric {} (:id source-metric)]))))))))))

(deftest ^:parallel multiple-source-metrics-with-implicit-join-test
  (let [[first-metric mp] (mock-metric (as-> (lib/query meta/metadata-provider (meta/table-metadata :orders)) $q
                                         (lib/filter $q (lib/= (m/find-first (comp #{(meta/id :products :category)} :id)
                                                                             (lib/filterable-columns $q))
                                                               "Gadget"))
                                         (lib/aggregate $q (lib/count))))
        [second-metric mp] (mock-metric mp (as-> (lib/query mp (meta/table-metadata :orders)) $q
                                             (lib/filter $q (lib/= (m/find-first (comp #{(meta/id :products :title)} :id)
                                                                                 (lib/filterable-columns $q))
                                                                   "Title"))
                                             (lib/aggregate $q (lib/count))))
        query (-> (lib/query mp (meta/table-metadata :orders))
                  (lib/aggregate (lib.options/ensure-uuid [:metric {} (:id first-metric)]))
                  (lib/aggregate (lib.options/ensure-uuid [:metric {} (:id second-metric)])))]
    (is (=? {:stages [{:source-table (meta/id :orders)
                       :joins [{:stages [{:source-table (meta/id :products)}]}]
                       :aggregation [[:count {} [:case {}
                                                 [[[:= {}
                                                    [:field {} (meta/id :products :category)]
                                                    [:value {} "Gadget"]]
                                                   1]]]]
                                     [:count {} [:case {}
                                                 [[[:= {}
                                                    [:field {} (meta/id :products :title)]
                                                    [:value {} "Title"]]
                                                   1]]]]]}]}
            (adjust query)))))

(deftest ^:parallel adjust-aggregation-metric-ordering-test
  (let [[source-metric mp] (mock-metric)
        query (-> (lib/query mp (meta/table-metadata :products))
                  (lib/aggregate (lib/+ (lib.options/ensure-uuid [:metric {} (:id source-metric)]) 1)))]
    (doseq [agg-ref (map lib.options/uuid (lib/aggregations query))
            :let [ordered (lib/order-by query (lib.options/ensure-uuid [:aggregation {} agg-ref]))
                  adjusted (adjust ordered)]]
      (is (=? {:stages
               [{:source-table (meta/id :products)
                 :aggregation
                 [[:+ {} [:avg {} [:field {} (meta/id :products :rating)]] 1]]
                 :order-by
                 [[:asc {} [:aggregation {} agg-ref]]]}]}
              adjusted)))))

(deftest ^:parallel adjust-join-test
  (let [[source-metric mp] (mock-metric)
        query (-> (lib/query mp source-metric)
                  (lib/join (-> (lib/join-clause (meta/table-metadata :orders)
                                                 [(lib/=
                                                   (meta/field-metadata :products :id)
                                                   (meta/field-metadata :orders :product-id))])
                                (lib/with-join-fields :all))))]
    (is (=? {:stages [{:source-table (meta/id :products)
                       :aggregation [[:avg {} [:field {} (meta/id :products :rating)]]]
                       :joins [{:stages
                                [{:source-table (meta/id :orders)}],
                                :conditions
                                [[:= {}
                                  [:field {} (meta/id :products :id)]
                                  [:field {:join-alias "Orders"} (meta/id :orders :product-id)]]],
                                :alias "Orders"}]}]}
            (adjust query)))))

(deftest ^:parallel adjust-expression-test
  (let [[source-metric mp] (mock-metric (lib/expression (basic-metric-query) "source" (lib/+ 1 1)))
        query (-> (lib/query mp source-metric)
                  (lib/expression "target" (lib/- 2 2)))]
    (is (=?
         {:stages [{:expressions [[:- {:lib/expression-name "target"} 2 2]
                                  [:+ {:lib/expression-name "source"} 1 1]]
                    :aggregation [[:avg {} [:field {} (meta/id :products :rating)]]]}]}
         (adjust query)))))

(deftest ^:parallel adjust-expression-name-collision-test
  (let [[source-metric mp] (mock-metric (-> (basic-metric-query)
                                            (lib/expression "foobar" (lib/+ 1 1))
                                            (as-> $q
                                                  (lib/expression $q "qux" (lib/+ (lib/expression-ref $q "foobar") 1))
                                              (lib/filter $q (lib/= (lib/expression-ref $q "qux") (lib/expression-ref $q "foobar"))))))
        query (-> (lib/query mp (meta/table-metadata :products))
                  (lib/expression "foobar" (lib/- 2 2))
                  (as-> $q
                        (lib/expression $q "qux" (lib/- (lib/expression-ref $q "foobar") 2))
                    (lib/filter $q (lib/= (lib/expression-ref $q "foobar") (lib/expression-ref $q "qux"))))
                  (lib/aggregate (lib.metadata/metric mp (:id source-metric))))]
    (is (=?
         {:stages [{:expressions [[:- {:lib/expression-name "foobar"} 2 2]
                                  [:- {:lib/expression-name "qux"} [:expression {} "foobar"] 2]
                                  [:+ {:lib/expression-name "foobar_2"} 1 1]
                                  [:+ {:lib/expression-name "qux_2"} [:expression {} "foobar_2"] 1]]
                    :filters [[:= {} [:expression {} "foobar"] [:expression {} "qux"]]]
                    :aggregation [[:avg {}
                                   [:case {}
                                    [[#_some? [:= {} [:expression {} "qux_2"] [:expression {} "foobar_2"]]
                                      [:field {} (meta/id :products :rating)]]]]]]}]}
         (adjust query)))))

(deftest ^:parallel metric-defined-as-ratio-of-metrics-test
  (testing "a metric defined as a custom-named ratio of two different metric refs expands both nested :metric clauses and executes (#30574)"
    (let [base-mp      (mt/metadata-provider)
          ;; Two DIFFERENT metrics so the ratio is discriminating: if both refs collapsed to the same
          ;; underlying aggregation the result would be 1.0 and tell us nothing about what was expanded.
          count-q      (-> (lib/query base-mp (lib.metadata/table base-mp (mt/id :products)))
                           (lib/aggregate (lib/count)))
          [m-count mp] (mock-metric base-mp count-q {:name "Count metric", :database-id (mt/id)})
          sum-q        (-> (lib/query mp (lib.metadata/table mp (mt/id :products)))
                           (lib/aggregate (lib/sum (lib.metadata/field mp (mt/id :products :rating)))))
          [m-sum mp]   (mock-metric mp sum-q {:name "Sum metric", :database-id (mt/id)})
          m2-query     (-> (lib/query mp (lib.metadata/table mp (mt/id :products)))
                           (lib/aggregate (-> (lib// (lib.metadata/metric mp (:id m-count)) (lib.metadata/metric mp (:id m-sum)))
                                              (lib/with-expression-name "X"))))
          [m2 mp]      (mock-metric mp m2-query {:name "M2", :database-id (mt/id)})
          query        (lib/query mp (lib.metadata/card mp (:id m2)))]
      ;; count(products)=200 / sum(rating)=694.3 = 0.2881 (rounded), i.e. clearly not 1.0.
      (is (= [[0.2881]] (mt/formatted-rows [4.0] (qp/process-query query)))))))

(deftest ^:parallel adjust-filter-test
  (let [[source-metric mp] (mock-metric (lib/filter (basic-metric-query) (lib/> (meta/field-metadata :products :price) 1)))
        query (-> (lib/query mp source-metric)
                  (lib/filter (lib/= (meta/field-metadata :products :category) "Widget")))]
    (is (=?
         {:stages [{:source-table (meta/id :products)
                    :aggregation [[:avg {} [:case {} [[[:> {}
                                                        [:field {} (meta/id :products :price)]
                                                        [:value {} 1]]
                                                       [:field {} (meta/id :products :rating)]]]]]]
                    :filters [[:= {} [:field {} (meta/id :products :category)] "Widget"]]}]}
         (adjust query)))))

(deftest ^:parallel adjust-mixed-multi-source-test
  (let [mp                (lib.tu/metadata-provider-with-mock-cards)
        [first-metric mp] (mock-metric mp
                                       (-> (lib/query mp (:products (lib.tu/mock-cards)))
                                           (lib/aggregate (update (lib/avg (meta/field-metadata :products :rating)) 1 assoc :name (u/slugify "Mock metric")))
                                           (lib/filter (lib/> (meta/field-metadata :products :price) 1))))
        [second-metric mp] (mock-metric mp (-> (lib/query mp first-metric)
                                               (lib/filter (lib/< (meta/field-metadata :products :price) 100))))
        query (-> (lib/query mp second-metric)
                  (lib/filter (lib/= (meta/field-metadata :products :category) "Widget")))]
    (is (=? {:stages [{:source-table (meta/id :products)}
                      {:filters [[:= {} [:field {} (meta/id :products :category)] "Widget"]]
                       :aggregation [[:avg {}
                                      [:case {}
                                       [[[:< {} [:field {} "PRICE"] [:value {} 100]]
                                         [:case {}
                                          [[[:> {} [:field {} "PRICE"] [:value {} 1]]
                                            [:field {} "RATING"]]]]]]]]]}]}
            (adjust query)))))

(deftest ^:parallel question-based-on-metric-based-on-metric-based-on-metric-test
  (let [[first-metric mp] (mock-metric)
        [second-metric mp] (mock-metric mp (lib/query mp first-metric))
        [third-metric mp] (mock-metric mp (lib/query mp second-metric))
        query (lib/query mp third-metric)]
    (is (=? {:stages [{:aggregation [[:avg {} [:field {} (meta/id :products :rating)]]]}]}
            (adjust query)))))

(deftest ^:parallel joined-question-based-on-metric-based-on-metric-based-on-metric-test
  (let [[first-metric mp] (mock-metric)
        [second-metric mp] (mock-metric mp (lib/query mp first-metric))
        [question mp] (mock-metric mp (lib/query mp second-metric) {:type :question})
        query (-> (lib/query mp (meta/table-metadata :products))
                  (lib/join (lib/join-clause question [(lib/= 1 1)])))]
    (is (=? {:stages [{:joins [{:stages [{:aggregation [[:avg {} [:field {} (meta/id :products :rating)]]]}
                                         ;; Empty stage added by resolved-source-cards to nest join
                                         (=?/exactly {:lib/type                 :mbql.stage/mbql
                                                      :qp/stage-had-source-card (:id question)
                                                      :source-query/model?      false})]}]}]}
            (adjust query)))))

(defn- model-based-metric-question
  [mp model-query agg-col-fn]
  (let [model {:lib/type      :metadata/card
               :id            (fresh-card-id mp)
               :entity-id     (u/generate-nano-id)
               :database-id   (meta/id)
               :name          "Mock Model"
               :type          :model
               :dataset-query model-query}
        model-mp (lib/composed-metadata-provider
                  mp
                  (lib.tu/mock-metadata-provider
                   {:cards [model]}))
        metric-query (as-> (lib/query model-mp model) $q
                       (lib/aggregate $q (lib/avg (m/find-first agg-col-fn (lib/visible-columns $q)))))
        metric {:lib/type :metadata/card
                :id (fresh-card-id model-mp)
                :database-id (meta/id)
                :name "Mock Metric"
                :type :metric
                :dataset-query metric-query}
        metric-mp (lib/composed-metadata-provider
                   model-mp
                   (lib.tu/mock-metadata-provider
                    {:cards [metric]}))]
    (-> (lib/query metric-mp model)
        (lib/aggregate (lib.metadata/metric metric-mp (:id metric))))))

(deftest ^:parallel metric-question-on-custom-column-model-test
  (let [mp meta/metadata-provider
        query (as-> (lib/query mp (meta/table-metadata :orders)) $q
                (lib/expression $q "foobar" (lib/+ (meta/field-metadata :orders :discount) 1))
                (lib/with-fields $q (filter (comp #{"foobar"} :name) (lib/returned-columns $q))))
        question (model-based-metric-question mp query (comp #{"foobar"} :name))]
    (is (=? {:stages
             [{:source-table (meta/id :orders)
               :expressions [[:+ {:lib/expression-name "foobar"} [:field {} (meta/id :orders :discount)] 1]]
               :fields [[:expression {} "foobar"]]}
              {:lib/type :mbql.stage/mbql,
               :aggregation [[:avg {:name "avg"} [:field {} "foobar"]]]}]}
            (adjust question)))))

(deftest ^:parallel metric-question-on-aggregate-column-model-test
  (let [mp meta/metadata-provider
        query (as-> (lib/query mp (meta/table-metadata :orders)) $q
                (lib/aggregate $q (lib/sum (meta/field-metadata :orders :discount))))
        question (model-based-metric-question mp query (comp #{"sum"} :name))]
    (is (=? {:stages
             [{:source-table (meta/id :orders)
               :aggregation [[:sum {} [:field {} (meta/id :orders :discount)]]]}
              {:lib/type :mbql.stage/mbql,
               :aggregation [[:avg {:name "avg"} [:field {} "sum"]]]}]}
            (adjust question)))))

(deftest ^:parallel metric-question-on-model-based-on-model-test
  (let [mp meta/metadata-provider
        model-query (-> (lib/query mp (meta/table-metadata :orders))
                        (lib/filter (lib/> (meta/field-metadata :orders :discount) 3)))
        model {:lib/type      :metadata/card
               :id            (fresh-card-id mp)
               :entity-id     (u/generate-nano-id)
               :database-id   (meta/id)
               :name          "Base Mock Model"
               :type          :model
               :dataset-query model-query}
        model-mp (lib/composed-metadata-provider
                  mp
                  (lib.tu/mock-metadata-provider
                   {:cards [model]}))
        question (model-based-metric-question model-mp
                                              (lib/query model-mp (lib.metadata/card model-mp (:id model)))
                                              (comp #{"QUANTITY"} :name))]
    (testing (str (dissoc question :lib/metadata))
      (is (=? {:stages
               [{:source-table (meta/id :orders)
                 :filters [[:> {} [:field {} (meta/id :orders :discount)] 3]]}
                {}
                {:aggregation [[:avg {:name "avg"} [:field {} "QUANTITY"]]]}]}
              (adjust question))))))

(deftest ^:parallel metric-question-on-multi-stage-model-test
  (let [mp meta/metadata-provider
        sum-pred (comp #{"sum"} :name)
        query (as-> (lib/query mp (meta/table-metadata :orders)) $q
                (lib/aggregate $q (lib/sum (meta/field-metadata :orders :discount)))
                (lib/append-stage $q)
                (lib/filter $q (lib/> (m/find-first sum-pred (lib/visible-columns $q)) 2)))
        question (model-based-metric-question mp query sum-pred)]
    (is (=? {:stages
             [{:source-table (meta/id :orders)
               :aggregation [[:sum {} [:field {} (meta/id :orders :discount)]]]}
              {:filters [[:> {} [:field {} "sum"] 2]]}
              {:aggregation [[:avg {:name "avg"} [:field {} "sum"]]]}]}
            (adjust question)))))

(deftest ^:parallel metric-question-on-native-model-test
  (let [mp meta/metadata-provider
        sum-pred (comp #{"sum"} :name)
        query (lib.tu/native-query)
        question (model-based-metric-question mp query sum-pred)]
    (is (=? {:stages
             [{:lib/type :mbql.stage/native,
               :native "SELECT whatever"}
              {:aggregation [[:avg {:name "avg"} [:field {} "sum"]]]}]}
            (adjust question)))))

(deftest ^:parallel maintain-aggregation-refs-test
  (testing "the aggregation that replaces a :metric ref should keep the :metric's :lib/uuid, so :aggregation refs pointing to it are still valid"
    (let [[source-metric mp] (mock-metric)
          query (-> (lib/query mp (meta/table-metadata :products))
                    (lib/aggregate (lib.metadata/metric mp (:id source-metric)))
                    (as-> $q (lib/order-by $q (lib/aggregation-ref $q 0))))]
      (is (=? {:stages [{:aggregation [[:avg {:lib/uuid (=?/same :uuid)} some?]]
                         :order-by [[:asc {} [:aggregation {} (=?/same :uuid)]]]}]}
              (adjust query))))
    (let [[source-metric mp] (mock-metric)
          query (-> (lib/query mp source-metric)
                    (as-> $q (lib/order-by $q (lib/aggregation-ref $q 0))))]
      (is (=? {:stages [{:aggregation [[:avg {:lib/uuid (=?/same :uuid)} some?]]
                         :order-by [[:asc {} [:aggregation {} (=?/same :uuid)]]]}]}
              (adjust query))))))

(deftest ^:parallel e2e-source-metric-results-test
  (let [mp           (mt/metadata-provider)
        source-query (-> (lib/query mp (lib.metadata/table mp (mt/id :products)))
                         (lib/filter (lib/< (lib.metadata/field mp (mt/id :products :price)) 3))
                         (lib/aggregate (lib/avg (lib.metadata/field mp (mt/id :products :rating)))))
        mp           (lib.tu/mock-metadata-provider
                      mp
                      {:cards [{:id            1
                                :dataset-query source-query
                                :database-id   (mt/id)
                                :name          "new_metric"
                                :type          :metric}]})
        query        (lib/query mp (lib.metadata/card mp 1))]
    (is (= (mt/rows (qp/process-query source-query))
           (mt/rows (qp/process-query query))))))

(deftest ^:parallel e2e-source-table-results-test
  (let [mp           (mt/metadata-provider)
        source-query (-> (lib/query mp (lib.metadata/table mp (mt/id :products)))
                         (lib/filter (lib/< (lib.metadata/field mp (mt/id :products :price)) 30))
                         (lib/aggregate (lib/avg (lib.metadata/field mp (mt/id :products :rating)))))
        mp           (lib.tu/mock-metadata-provider
                      mp
                      {:cards [{:id            1
                                :dataset-query source-query
                                :database-id   (mt/id)
                                :name          "new_metric"
                                :type          :metric}]})
        query        (-> (lib/query mp (lib.metadata/table mp (mt/id :products)))
                         (lib/filter (lib/< (lib.metadata/field mp (mt/id :products :rating)) 3))
                         (lib/aggregate (lib.metadata/metric mp 1)))]
    (is (= (mt/rows (qp/process-query (-> source-query
                                          (lib/filter (lib/< (lib.metadata/field mp (mt/id :products :rating)) 3)))))
           (mt/rows (qp/process-query query))))))

(deftest ^:parallel e2e-source-card-test
  (let [mp           (mt/metadata-provider)
        source-query (-> (lib/query mp (lib.metadata/table mp (mt/id :products)))
                         (lib/aggregate (lib/count)))
        mp           (lib.tu/mock-metadata-provider
                      mp
                      {:cards [{:id            1
                                :dataset-query source-query
                                :database-id   (mt/id)
                                :name          "new_metric"
                                :type          :metric}]})
        query        (as-> (lib/query mp (lib.metadata/card mp 1)) $q
                       (lib/remove-clause $q (first (lib/aggregations $q)))
                       (lib/limit $q 1))]
    (is (=? (mt/rows
             (qp/process-query (-> (lib/query mp (lib.metadata/table mp (mt/id :products)))
                                   (lib/limit 1))))
            (mt/rows
             (qp/process-query query))))))

(deftest ^:parallel execute-single-stage-metric
  (let [mp           (mt/metadata-provider)
        source-query (-> (lib/query mp (lib.metadata/table mp (mt/id :products)))
                         (lib/aggregate (lib/count)))
        mp           (as-> mp $mp
                       (lib.tu/mock-metadata-provider
                        $mp
                        {:cards [{:id            1
                                  :dataset-query source-query
                                  :database-id   (mt/id)
                                  :name          "new_metric"
                                  :type          :metric}]})
                       (lib.tu/mock-metadata-provider
                        $mp
                        {:cards [{:id            2
                                  :dataset-query (-> (lib/query mp (lib.metadata/card $mp 1))
                                                     (lib/filter (lib/= (lib.metadata/field $mp (mt/id :products :category)) "Gadget")))
                                  :database-id   (mt/id)
                                  :name          "new_metric"
                                  :type          :metric}]}))
        query        (lib/query mp (lib.metadata/card mp 2))]
    (is (=? (mt/rows (qp/process-query (-> (lib/query mp (lib.metadata/table mp (mt/id :products)))
                                           (lib/filter (lib/= (lib.metadata/field mp (mt/id :products :category)) "Gadget"))
                                           (lib/aggregate (lib/count)))))
            (mt/rows (qp/process-query query))))))

(deftest ^:parallel available-metrics-test
  (let [mp           (mt/metadata-provider)
        source-query (-> (lib/query mp (lib.metadata/table mp (mt/id :products)))
                         (lib/aggregate (lib/count)))
        mp           (lib.tu/mock-metadata-provider
                      mp
                      {:cards [{:id            1
                                :dataset-query source-query
                                :database-id   (mt/id)
                                :table-id      (mt/id :products)
                                :name          "new_metric"
                                :type          :metric}
                               ;; Two stage queries should not be available
                               {:id            2
                                :dataset-query (-> source-query
                                                   lib/append-stage
                                                   (lib/aggregate (lib/count)))
                                :database-id   (mt/id)
                                :table-id      (mt/id :products)
                                :name          "new_metric"
                                :type          :metric}]})
        query        (lib/query mp (lib.metadata/table mp (mt/id :products)))]
    (is (=? [(lib.metadata/metric mp 1)]
            (lib/available-metrics query)))))

(deftest ^:parallel custom-aggregation-test
  (let [mp           (mt/metadata-provider)
        source-query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                         (lib/expression "total2" (lib// (lib.metadata/field mp (mt/id :orders :total)) 2))
                         (as-> $q (lib/aggregate $q (lib/sum (m/find-first (comp #{"total2"} :name) (lib/visible-columns $q))))))
        mp           (lib.tu/mock-metadata-provider
                      mp
                      {:cards [{:id            1
                                :dataset-query source-query
                                :database-id   (mt/id)
                                :name          "new_metric"
                                :type          :metric}]})
        query        (lib/query mp (lib.metadata/card mp 1))]
    (is (=? (mt/rows (qp/process-query source-query))
            (mt/rows (qp/process-query query))))))

(deftest ^:parallel default-metric-names-test
  (let [[source-metric mp] (mock-metric)]
    (is (=?
         {:stages [{:aggregation [[:avg {:display-name "Mock Metric", :name "avg"} some?]]}]}
         (adjust (-> (lib/query mp (meta/table-metadata :products))
                     (lib/aggregate (lib.metadata/metric mp (:id source-metric)))))))))

(deftest ^:parallel metric-name-overrides-inner-display-name-test
  (testing "Result column should use the metric card's name, not the inner aggregation's display-name (#58307)"
    (let [[source-metric mp] (mock-metric (-> (basic-metric-query)
                                              (add-aggregation-options {:display-name "My cool metric" :name "Named Metric"})))]
      (is (=?
           {:stages [{:aggregation [[:avg {:display-name "Mock Metric" :name "Named Metric"} some?]]}]}
           (adjust (-> (lib/query mp (meta/table-metadata :products))
                       (lib/aggregate (lib.metadata/metric mp (:id source-metric))))))))))

(deftest ^:parallel metric-name-in-returned-columns-test
  (testing "Returned column display-name should match the metric card name (#58307)"
    (let [[source-metric mp] (mock-metric meta/metadata-provider
                                          (-> (basic-metric-query)
                                              (add-aggregation-options {:display-name "total_price_no_tax_no_discount"}))
                                          {:name "total_price_no_tax_no_discount_metric"})
          query (-> (lib/query mp (meta/table-metadata :products))
                    (lib/aggregate (lib.metadata/metric mp (:id source-metric))))]
      (is (= "total_price_no_tax_no_discount_metric"
             (-> query adjust lib/returned-columns last :display-name))))))

(deftest ^:parallel override-source-names-test
  (let [[source-metric mp] (mock-metric (-> (basic-metric-query)
                                            (add-aggregation-options {:display-name "My cool metric" :name "Named Metric"})))]
    (is (=?
         {:stages [{:aggregation [[:avg {:display-name "My cooler metric" :name "Better Named Metric"} some?]]}]}
         (adjust (-> (lib/query mp (meta/table-metadata :products))
                     (lib/aggregate (lib.metadata/metric mp (:id source-metric)))
                     (add-aggregation-options {:display-name "My cooler metric" :name "Better Named Metric"})))))))

(deftest ^:parallel metric-with-nested-segments-test
  (let [mp (lib.tu/mock-metadata-provider
            meta/metadata-provider
            {:segments [{:id         1
                         :name       "Segment 1"
                         :table-id   (meta/id :venues)
                         :definition (-> (lib/query meta/metadata-provider (meta/table-metadata :venues))
                                         (lib/filter (lib/= (meta/field-metadata :venues :name) "abc")))}]})
        [source-metric mp] (mock-metric mp (-> (basic-metric-query)
                                               (lib/filter (lib.metadata/segment mp 1))))]
    ;; Segments are handled further in the pipeline when the source is a metric
    (is (=?
         {:stages
          [{:source-table (meta/id :products)
            :aggregation [[:avg {:name "avg"}
                           [:case {}
                            [[[:= {} [:field {} (meta/id :venues :name)] some?]
                              [:field {} (meta/id :products :rating)]]]]]]}]}
         (adjust (lib/query mp source-metric))))
    ;; Segments will be expanded in this case as the metric query that is spliced in needs to be processed
    (is (=?
         {:stages [{:aggregation [[:avg {}
                                   [:case {}
                                    [[[:= {} [:field {} (meta/id :venues :name)] [:value {} "abc"]]
                                      [:field {} (meta/id :products :rating)]]]]]]}]}
         (adjust
          (-> (lib/query mp (meta/table-metadata :products))
              (lib/aggregate (lib.metadata/metric mp (:id source-metric)))))))))

(deftest ^:parallel expand-macros-in-nested-queries-test
  (testing "expand-macros should expand things in the correct nested level (#12507)"
    (let [[source-metric mp] (mock-metric (-> (lib/query meta/metadata-provider (meta/table-metadata :venues))
                                              (lib/filter (lib/= (meta/field-metadata :venues :name) "abc"))
                                              (lib/aggregate (lib/sum (meta/field-metadata :venues :price)))
                                              (add-aggregation-options {:display-name "My Cool Aggregation"})))
          before {:source-table (meta/id :venues)
                  :aggregation  [[:metric (:id source-metric)]]}
          ;; the stage that `before` becomes once the metric is expanded
          after {:source-table (meta/id :venues)
                 :aggregation  [[:sum
                                 {:display-name "Mock Metric"}
                                 [:case
                                  {}
                                  [[[:= {} [:field {} (meta/id :venues :name)] [:value {} "abc"]]
                                    [:field {} (meta/id :venues :price)]]]]]]}
          expand-macros (fn [mbql-query]
                          (adjust (lib/query mp (lib.convert/->mbql5 mbql-query))))]
      (testing "nested 1 level"
        (is (=? {:stages [after {}]}
                (expand-macros (lib.tu.macros/mbql-query nil
                                 {:source-query before})))))
      (testing "nested 2 levels"
        (is (=? {:stages [after {} {}]}
                (expand-macros
                 (lib.tu.macros/mbql-query nil
                   {:source-query {:source-query before}})))))
      (testing "nested 3 levels"
        (is (=? {:stages [after {} {} {}]}
                (expand-macros
                 (lib.tu.macros/mbql-query nil
                   {:source-query {:source-query {:source-query before}}})))))
      (testing "inside a stage inside :joins"
        (is (=? {:stages [{:source-table (meta/id :checkins)
                           :joins        [{:conditions [[:= {} [:field {} (meta/id :checkins :id)] 2]]
                                           :stages     [after]}]}]}
                (expand-macros
                 (lib.tu.macros/mbql-query checkins
                   {:joins [{:condition    [:= [:field (meta/id :checkins :id) nil] 2]
                             :source-query before}]})))))
      (testing "inside :joins inside an earlier stage"
        (is (=? {:stages [{:source-table (meta/id :checkins)
                           :joins        [{:conditions [[:= {} [:field {} (meta/id :checkins :venue-id)] 2]]
                                           :stages     [after]}]}
                          {}]}
                (expand-macros (lib.tu.macros/mbql-query nil
                                 {:source-query {:source-table (meta/id :checkins)
                                                 :joins
                                                 [{:condition    [:= [:field (meta/id :checkins :venue-id) nil] 2]
                                                   :source-query before}]}}))))))))

(deftest ^:parallel model-based-metric-use-test
  (let [model {:lib/type :metadata/card
               :id (fresh-card-id meta/metadata-provider)
               :entity-id (u/generate-nano-id)
               :database-id (meta/id)
               :name "Mock Model"
               :type :model
               :dataset-query (-> meta/metadata-provider
                                  (lib/query (meta/table-metadata :products))
                                  (lib/filter (lib/> (meta/field-metadata :products :rating) 2)))}
        model-mp (lib/composed-metadata-provider
                  meta/metadata-provider
                  (lib.tu/mock-metadata-provider
                   {:cards [model]}))
        rating-col (m/find-first (comp #{"RATING"} :name) (lib/returned-columns (lib/query model-mp model)))
        metric1 {:lib/type :metadata/card
                 :id (fresh-card-id model-mp)
                 :database-id (meta/id)
                 :name "Mock Metric 1"
                 :type :metric
                 :dataset-query (-> model-mp
                                    (lib/query model)
                                    (lib/filter (lib/< rating-col 5))
                                    (lib/aggregate (lib/avg rating-col)))}
        metric2 {:lib/type :metadata/card
                 :id (fresh-card-id model-mp)
                 :database-id (meta/id)
                 :name "Mock Metric 2"
                 :type :metric
                 :dataset-query (-> model-mp
                                    (lib/query model)
                                    (lib/filter (lib/> rating-col 3))
                                    (lib/aggregate (lib/count)))}
        mp (lib/composed-metadata-provider
            model-mp
            (lib.tu/mock-metadata-provider
             {:cards [metric1 metric2]}))
        query (-> (lib/query mp model)
                  (lib/aggregate (lib.metadata/metric mp (:id metric1)))
                  (lib/aggregate (lib.metadata/metric mp (:id metric2))))]
    (testing "model based metrics can be used in question based on that model"
      (is (=? {:stages [{:source-table (meta/id :products)
                         :filters [[:> {} [:field {} (meta/id :products :rating)] 2]]}
                        {:aggregation [[:avg {:name "avg"}
                                        [:case {}
                                         [[[:< {} [:field {} "RATING"] [:value {} 5]]
                                           [:field {} "RATING"]]]]]
                                       [:count {:name "count"}
                                        [:case {}
                                         [[[:> {} [:field {} "RATING"] [:value {} 3]]
                                           1]]]]]}]}
              (adjust query))))))

(deftest ^:parallel model-based-metric-with-implicit-join-test
  (let [mp           (mt/metadata-provider)
        model-query  (lib/query mp (lib.metadata/table mp (mt/id :orders)))
        mp           (as-> mp $mp
                       (lib.tu/mock-metadata-provider
                        $mp
                        {:cards [{:id            1
                                  :dataset-query model-query
                                  :database-id   (mt/id)
                                  :name          "Orders model"
                                  :type          :model}]})
                       (lib.tu/mock-metadata-provider
                        $mp
                        {:cards [{:id          2
                                  :dataset-query
                                  (as-> (lib/query $mp (lib.metadata/card $mp 1)) $q
                                    (lib/breakout $q (m/find-first (comp #{"Category"} :display-name)
                                                                   (lib/breakoutable-columns $q)))
                                    (lib/aggregate $q (lib/count)))
                                  :database-id (mt/id)
                                  :name        "Orders model metric"
                                  :type        :metric}]}))
        metric-query (lib/query mp (lib.metadata/card mp 2))
        etalon-query (as-> (lib/query mp (lib.metadata/card mp 1)) $q
                       (lib/breakout $q (m/find-first (comp #{"Category"} :display-name)
                                                      (lib/breakoutable-columns $q)))
                       (lib/aggregate $q (lib/count)))]
    (is (=? (mt/rows (qp/process-query etalon-query))
            (mt/rows (qp/process-query metric-query))))))

(deftest ^:parallel model-metrics-in-stage-after-model-stage-test
  (testing "Metrics on a model expand in a stage that follows the stage reading the model (#85659)"
    (let [mp        (mt/metadata-provider)
          mp        (lib.tu/mock-metadata-provider
                     mp
                     {:cards [{:id            1
                               :type          :model
                               :name          "Orders model"
                               :database-id   (mt/id)
                               :dataset-query (lib/query mp (lib.metadata/table mp (mt/id :orders)))}]})
          column    (fn [query field-key]
                      (m/find-first (comp #{(mt/id :orders field-key)} :id) (lib/visible-columns query)))
          sum-of    (fn [field-key]
                      (let [query (lib/query mp (lib.metadata/card mp 1))]
                        (lib/aggregate query (lib/sum (column query field-key)))))
          mp        (lib.tu/mock-metadata-provider
                     mp
                     {:cards [{:id 2, :type :metric, :name "Total", :database-id (mt/id), :dataset-query (sum-of :total)}
                              {:id 3, :type :metric, :name "Tax", :database-id (mt/id), :dataset-query (sum-of :tax)}]})
          on-model  (lib/query mp (lib.metadata/card mp 1))
          by-month  (fn [query]
                      (lib/breakout query (lib/with-temporal-bucket (column query :created_at) :month)))
          total+tax (lib/+ (lib.metadata/metric mp 2) (lib.metadata/metric mp 3))]
      (testing "when the stages between pass the model's rows on"
        (is (= (mt/rows (qp/process-query (-> on-model
                                              (lib/aggregate (lib/+ (lib/sum (column on-model :total))
                                                                    (lib/sum (column on-model :tax))))
                                              by-month)))
               (mt/rows (qp/process-query (-> on-model
                                              lib/append-stage
                                              (lib/aggregate total+tax)
                                              by-month))))))
      (testing "but not when a stage between aggregates them"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Incompatible metric"
                              (qp/process-query (as-> on-model $q
                                                  (lib/aggregate $q (lib/count))
                                                  (lib/breakout $q (column $q :product_id))
                                                  (lib/append-stage $q)
                                                  (lib/aggregate $q total+tax)))))))))

(deftest ^:parallel metric-with-explicit-join-test
  (let [mp           (mt/metadata-provider)
        metric-query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                         (lib/join (lib/join-clause (lib.metadata/table mp (mt/id :people))
                                                    [(lib/=
                                                      (lib.metadata/field mp (mt/id :orders :user_id))
                                                      (lib.metadata/field mp (mt/id :people :id)))]))
                         (lib/aggregate (lib/sum (lib.metadata/field mp (mt/id :orders :total))))
                         (lib/breakout (lib.metadata/field mp (mt/id :orders :created_at))))
        mp           (lib.tu/mock-metadata-provider
                      mp
                      {:cards [{:id            1
                                :dataset-query metric-query
                                :database-id   (mt/id)
                                :name          "Orders Total Sum metric"
                                :type          :metric}]})
        query        (lib/query mp (lib.metadata/card mp 1))]
    (is (=? (mt/rows (qp/process-query metric-query))
            (mt/rows (qp/process-query query))))))

(deftest ^:parallel filtered-metric-test
  (let [mp            (mt/metadata-provider)
        metric-query  (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                          (lib/aggregate (lib/sum (lib.metadata/field mp (mt/id :orders :total)))))
        mp            (lib.tu/mock-metadata-provider
                       mp
                       {:cards [{:id            1
                                 :dataset-query metric-query
                                 :database-id   (mt/id)
                                 :name          "Orders Total Sum metric"
                                 :type          :metric}]})
        query         (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                          (lib/aggregate (lib.metadata/metric mp 1))
                          (lib/breakout (lib/with-temporal-bucket (lib.metadata/field mp (mt/id :orders :created_at)) :month))
                          (lib/append-stage)
                          (lib/limit 3))
        metric-column (second (lib/returned-columns query))
        query         (lib/filter query (lib/> metric-column 53))]
    (is (=? [["2016-05-01T00:00:00Z" 1265]
             ["2016-06-01T00:00:00Z" 2072]
             ["2016-07-01T00:00:00Z" 3734]]
            (mt/format-rows-by
             [u.date/temporal-str->iso8601-str int]
             (mt/rows (qp/process-query query)))))))

(deftest ^:parallel metric-card-with-field-filter-parameter-test
  (testing "a mapped field-filter parameter narrows a metric card's result via an implicit join, matching an explicit filter"
    (let [mp0         (mt/metadata-provider)
          [metric mp] (mock-metric mp0
                                   (-> (lib/query mp0 (lib.metadata/table mp0 (mt/id :orders)))
                                       (lib/aggregate (lib/count)))
                                   {:name "Orders, Count", :database-id (mt/id)})
          metric-id   (:id metric)]
      (qp.store/with-metadata-provider mp
        (let [orders-query (lib/query mp (lib.metadata/table mp (mt/id :orders)))
              ;; products.category reached from orders via the product_id FK (an implicit join)
              category-col (m/find-first #(and (= (mt/id :products :category) (:id %))
                                               (= (mt/id :orders :product_id) (:fk-field-id %)))
                                         (lib/visible-columns orders-query))
              metric-agg   (lib.metadata/metric mp metric-id)
              param-query  (-> orders-query
                               (lib/aggregate metric-agg)
                               (assoc :parameters
                                      [{:type   :string/=
                                        :target [:dimension (lib.convert/->legacy-MBQL-ref (lib/ref category-col))]
                                        :value  ["Gadget"]}]))
              filter-query (-> orders-query
                               (lib/aggregate metric-agg)
                               (lib/filter (lib/= category-col "Gadget")))
              param-rows   (mt/rows (qp/process-query param-query))]
          (is (seq param-rows))
          (is (= (mt/rows (qp/process-query filter-query))
                 param-rows)))))))

(deftest ^:parallel metric-in-offset-test
  (let [mp            (mt/metadata-provider)
        metric-query  (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                          (lib/aggregate (lib/count)))
        mp            (lib.tu/mock-metadata-provider
                       mp
                       {:cards [{:id            1
                                 :dataset-query metric-query
                                 :database-id   (mt/id)
                                 :name          "Orders, Count"
                                 :type          :metric}]})
        metric-meta   (lib.metadata/metric mp 1)
        metric-offset #(lib/offset metric-meta -1)
        query         (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                          (lib/aggregate metric-meta)
                          (lib/aggregate (metric-offset))
                          (lib/aggregate (lib/- (lib// metric-meta (metric-offset)) 1))
                          (lib/breakout (lib/with-temporal-bucket (lib.metadata/field mp (mt/id :orders :created_at)) :month))
                          (lib/limit 5))]
    (is (=? [["2016-04-01T00:00:00Z" 1 nil nil]
             ["2016-05-01T00:00:00Z" 19 1 18.0]
             ["2016-06-01T00:00:00Z" 37 19 0.947]
             ["2016-07-01T00:00:00Z" 64 37 0.73]
             ["2016-08-01T00:00:00Z" 79 64 0.234]]
            (mt/format-rows-by
             [u.date/temporal-str->iso8601-str int int 3.0]
             (mt/rows (qp/process-query query)))))))

(deftest ^:parallel expressions-from-metrics-are-spliced-to-correct-stage-test
  (testing "Integration test: Expression is spliced into correct stage during metric expansion (#48722)"
    (let [mp    (as-> (mt/metadata-provider) $mp
                  (lib.tu/mock-metadata-provider
                   $mp
                   {:cards [{:id            1
                             :dataset-query (mt/mbql-query orders {})
                             :database-id   (mt/id)
                             :name          "source model"
                             :type          :model}]})
                  (lib.tu/mock-metadata-provider
                   $mp
                   {:cards [{:id            2
                             :dataset-query (mt/mbql-query
                                              orders
                                              {:source-table "card__1"
                                               :expressions  {"somedays" [:datetime-diff
                                                                          [:field "CREATED_AT" {:base-type :type/DateTime}]
                                                                          (t/offset-date-time 2024 10 16 0 0 0)
                                                                          :day]}
                                               :aggregation  [[:median [:expression "somedays" {:base-type :type/Integer}]]]})
                             :database-id   (mt/id)
                             :name          "somedays median"
                             :type          :metric}]}))
          query (-> (lib/query mp (lib.metadata/card mp 1))
                    (lib/aggregate (lib.metadata/metric mp 2)))]
      (is (= 2162
             (ffirst (mt/rows (qp/process-query query))))))))

(deftest ^:parallel fetch-referenced-metrics-test
  (testing "Metric's Card `:name` is NOT set in aggregation options (#48625)"
    (let [mp           (mt/metadata-provider)
          metric-query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                           (lib/aggregate (lib/sum (lib.metadata/field mp (mt/id :orders :total)))))
          mp           (lib.tu/mock-metadata-provider
                        mp
                        {:cards [{:id            1
                                  :dataset-query metric-query
                                  :database-id   (mt/id)
                                  :name          "Orders, Count"
                                  :type          :metric}]})
          query        (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                           (lib/aggregate (lib.metadata/metric mp 1)))
          stage        (get-in query [:stages 0])]
      (is (=? [:sum {:name (symbol "nil #_\"key is not present.\"")} [:field {} pos-int?]]
              (get-in (#'metrics/fetch-referenced-metrics query stage)
                      [1 :aggregation]))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;;                                                                            ;;
;; Tests for transformation of metric filter into case expression             ;;
;;                                                                            ;;
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- aggregate-col-1st-arg-fn
  [f]
  (fn [query]
    (lib/aggregate query (f (m/find-first (comp #{"Total"} :display-name)
                                          (lib/visible-columns query))))))

(def ^:private tested-aggregations
  "Sequence of maps containing :mbql-fn keyword :feature-flag (optional) and :aggregate for testing."
  [;; NO FEATURE FLAG
   ;; nullary
   {:operator :count
    :aggregate (fn [query] (lib/aggregate query (lib/count)))}
   ;; standard 1st arg col
   {:operator :avg
    :aggregate (aggregate-col-1st-arg-fn lib/avg)}
   {:operator :distinct
    :aggregate (aggregate-col-1st-arg-fn lib/distinct)}
   {:operator :max
    :aggregate (aggregate-col-1st-arg-fn lib/max)}
   {:operator :min
    :aggregate (aggregate-col-1st-arg-fn lib/min)}
   {:operator :sum
    :aggregate (aggregate-col-1st-arg-fn lib/sum)}
   ;; special
   {:operator :count-where
    :aggregate (fn [query]
                 (lib/aggregate query (lib/count-where (lib/< (lib/ref (m/find-first (comp #{"Product ID"} :display-name)
                                                                                     (lib/filterable-columns query)))
                                                              30))))}
   {:operator :sum-where
    :aggregate (fn [query]
                 (lib/aggregate query (lib/sum-where (m/find-first (comp #{"Total"} :display-name)
                                                                   (lib/visible-columns query))
                                                     (lib/< (m/find-first (comp #{"Product ID"} :display-name)
                                                                          (lib/filterable-columns query))
                                                            30))))}
   {:operator :distinct-where
    :feature  :distinct-where
    :aggregate (fn [query]
                 (lib/aggregate query (lib/distinct-where (m/find-first (comp #{"Total"} :display-name)
                                                                        (lib/visible-columns query))
                                                          (lib/< (m/find-first (comp #{"Product ID"} :display-name)
                                                                               (lib/filterable-columns query))
                                                                 30))))}
   {:operator :share
    :aggregate (fn [query]
                 (lib/aggregate query (lib/share (lib/< (m/find-first (comp #{"Product ID"} :display-name)
                                                                      (lib/filterable-columns query))
                                                        30))))}
   ;; WITH FEATURE FLAG
   ;; Computing cumulative aggregations with use of post processing middlewareware is not compatible with metrics.
   ;; For details see the https://github.com/metabase/metabase/issues/56390
   {:operator :cum-count
    :feature :window-functions/cumulative
    :aggregate (fn [query] (lib/aggregate query (lib/cum-count)))}
   {:operator :cum-sum
    :feature :window-functions/cumulative
    :aggregate (aggregate-col-1st-arg-fn lib/cum-sum)}
   {:operator :percentile
    :feature :percentile-aggregations
    :aggregate (fn [query]
                 (lib/aggregate query (lib/percentile (m/find-first (comp #{"Total"} :display-name)
                                                                    (lib/visible-columns query))
                                                      0.7)))}
   {:operator :median
    :feature :percentile-aggregations
    :aggregate (fn [query]
                 (lib/aggregate query (lib/median (m/find-first (comp #{"Total"} :display-name)
                                                                (lib/visible-columns query)))))}
   {:operator :stddev
    :feature :standard-deviation-aggregations
    :aggregate (aggregate-col-1st-arg-fn lib/stddev)}
   {:operator :var
    :feature :standard-deviation-aggregations
    :aggregate (aggregate-col-1st-arg-fn lib/var)}])

(defmethod driver/database-supports? [:starburst :test/inaccurate-approx-percentile] [_ _ _] true)

(deftest ^:parallel metric-comparison-test
  (doseq [{:keys [feature operator aggregate]} tested-aggregations]
    (mt/test-drivers (if (some? feature)
                       (mt/normal-drivers-with-feature feature)
                       (mt/normal-drivers))
      (testing (format "Result of aggregation with filter is same as of metric with filter for %s" operator)
        (let [mp                   (mt/metadata-provider)
              base-query           (as-> (lib/query mp (lib.metadata/table mp (mt/id :orders))) $
                                     (lib/filter $ (lib/between (m/find-first (comp #{"Created At"} :display-name)
                                                                              (lib/filterable-columns $))
                                                                "2017-04-01"
                                                                "2018-03-31"))
                                     (lib/breakout $ (lib/with-temporal-bucket
                                                       (m/find-first (comp #{"Created At"} :display-name)
                                                                     (lib/breakoutable-columns $))
                                                       :month)))
              metric-query         (-> base-query
                                       aggregate
                                       (lib.util/update-query-stage -1 update-in [:aggregation 0] lib.options/update-options
                                                                    merge {:name         "metric_aggregation"
                                                                           :display-name "Metric Aggregation"}))
              mp                   (lib.tu/mock-metadata-provider
                                    mp
                                    {:cards [{:id            1
                                              :type          :metric
                                              :dataset-query metric-query}]})
              query                (-> base-query
                                       aggregate)
              result               (qp/process-query query)
              metric-query         (-> (lib/query mp base-query)
                                       (lib/aggregate (lib.metadata/metric mp 1)))
              metric-result        (qp/process-query metric-query)
              breakout-val->ag-val (into {} (mt/rows metric-result))
              results-combined     (mapv (fn [[breakout-val _ag-val :as row]]
                                           (conj row (get breakout-val->ag-val breakout-val)))
                                         (mt/rows result))]
          (is (every? (fn [[_ aggregation-value metric-value]]
                        (< (abs (- aggregation-value metric-value))
                           (if (and (#{:percentile :median} operator)
                                    (driver/database-supports? driver/*driver* :test/inaccurate-approx-percentile nil))
                             3
                             0.01)))
                      results-combined)))))))

(deftest ^:parallel next-stage-reference-test
  (doseq [{:keys [feature operator aggregate]} tested-aggregations]
    (mt/test-drivers (if (some? feature)
                       (mt/normal-drivers-with-feature feature)
                       (mt/normal-drivers))
      (testing (format "Next stage reference works for %s" operator)
        (let [mp    (mt/metadata-provider)
              mp    (lib.tu/mock-metadata-provider
                     mp
                     {:cards [{:id            1
                               :type          :metric
                               :dataset-query (as-> (lib/query mp (lib.metadata/table mp (mt/id :orders))) $
                                                (lib/filter $ (lib/between (m/find-first (comp #{"Created At"} :display-name)
                                                                                         (lib/filterable-columns $))
                                                                           "2017-04-01"
                                                                           "2018-03-31"))
                                                (aggregate $))}]})
              query (as-> (lib/query mp (lib.metadata/table mp (mt/id :orders))) $
                      (lib/aggregate $ (lib.metadata/metric mp 1))
                      (lib/breakout $ (lib/with-temporal-bucket
                                        (m/find-first (comp #{"Created At"} :display-name)
                                                      (lib/breakoutable-columns $))
                                        :month))
                      (lib/append-stage $)
                      (lib/filter $ (lib/> (let [aggregation-uuids (set (map (comp :lib/uuid lib.options/options)
                                                                             (lib/aggregations $ 0)))]
                                             (m/find-first (comp aggregation-uuids :lib/source-uuid)
                                                           (lib/filterable-columns $)))
                                           0)))]
          (is (=? {:status :completed}
                  (qp/process-query query))))))))

(deftest ^:parallel metrics-with-conflicting-filters-produce-meaningful-result-test
  (let [mp       (mt/metadata-provider)
        filter   #(lib/filter %1 (%2 (m/find-first (comp #{"Created At"} :display-name)
                                                   (lib/filterable-columns %1))
                                     "2018-04-01"))
        breakout #(lib/breakout % (lib/with-temporal-bucket
                                    (m/find-first (comp #{"Created At"} :display-name)
                                                  (lib/breakoutable-columns %))
                                    :month))]
    (doseq [{:keys [_ operator aggregate]} tested-aggregations]
      (testing operator
        (let [mp           (lib.tu/mock-metadata-provider
                            mp
                            {:cards [{:id            1
                                      :type          :metric
                                      :dataset-query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                                                         (filter lib/<)
                                                         aggregate)}
                                     {:id            2
                                      :type          :metric
                                      :dataset-query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                                                         (filter lib/>=)
                                                         aggregate)}]})
              metric-query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                               breakout
                               (lib/aggregate (lib.metadata/metric mp 1))
                               (lib/aggregate (lib.metadata/metric mp 2)))
              plain-query  (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                               breakout
                               aggregate)
              metric-rows  (mt/formatted-rows [str 3.0 3.0] (qp/process-query metric-query))
              plain-rows   (mt/formatted-rows [str 3.0] (qp/process-query plain-query))]
          (is (every? (fn [[[_ metric-col-1 metric-col-2] [_ plain-ag-col]]]
                        (let [d (- plain-ag-col (or metric-col-1 0) (or metric-col-2 0))]
                          (< d 0.01)))
                      (map vector metric-rows plain-rows))))))))

(deftest ^:parallel all-available-aggregations-covered-test
  (testing "All available aggregations are tested for filter expansion in metric"
    (is (empty? (set/difference
                 (disj (descendants @lib.hierarchy/hierarchy :metabase.lib.schema.aggregation/aggregation-clause-tag)
                       :aggregation :metric :measure :offset)
                 (set (map :operator tested-aggregations)))))))

(def ^:private count-aggregations
  "The aggregations that count, each with the driver feature it needs, if any."
  [{:operator :count, :count-fn lib/count}
   {:operator :cum-count, :count-fn lib/cum-count, :feature :window-functions/cumulative}])

(defn- metric-rows-by-year
  "The values of `metric-ids`, one row per year of the test data's orders (2016 to 2020), for a query on orders that
  references them."
  [mp metric-ids]
  (let [created-at (lib.metadata/field mp (mt/id :orders :created_at))
        query      (reduce (fn [query metric-id]
                             (lib/aggregate query (lib.metadata/metric mp metric-id)))
                           (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                               (lib/breakout (lib/with-temporal-bucket created-at :year)))
                           metric-ids)]
    (map rest (mt/formatted-rows (into [identity] (map (constantly int)) metric-ids)
                                 (qp/process-query query)))))

(deftest ^:parallel filtered-metric-count-of-column-test
  (testing "A referenced metric with a filter counts the non-NULL values of the column it counts, not the rows (#88988)"
    (doseq [{:keys [operator count-fn feature]} count-aggregations]
      (mt/test-drivers (if feature
                         (mt/normal-drivers-with-feature feature)
                         (mt/normal-drivers))
        (let [mp     (mt/metadata-provider)
              ;; most orders have no discount
              metric (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                         (lib/filter (lib/> (lib.metadata/field mp (mt/id :orders :total)) 100))
                         (lib/aggregate (count-fn (lib.metadata/field mp (mt/id :orders :discount)))))
              mp     (lib.tu/mock-metadata-provider
                      mp
                      {:cards [{:id 1, :type :metric, :dataset-query metric}]})]
          (testing operator
            (is (= (case operator
                     :count     [[0] [2] [226] [241] [78]]
                     :cum-count [[0] [2] [228] [469] [547]])
                   (metric-rows-by-year mp [1])))))))))

(deftest ^:parallel count-metric-filtered-twice-test
  (testing "A count metric is 0, not NULL, where no row passes, also when another metric adds a filter to it (#88989)"
    (doseq [{:keys [operator count-fn feature]} count-aggregations]
      (mt/test-drivers (if feature
                         (mt/normal-drivers-with-feature feature)
                         (mt/normal-drivers))
        (let [mp           (mt/metadata-provider)
              orders       (lib.metadata/table mp (mt/id :orders))
              has-quantity #(lib/> (lib.metadata/field mp (mt/id :orders :quantity)) 0)
              recent       #(lib/>= (lib.metadata/field mp (mt/id :orders :created_at)) "2019-01-01")
              mp           (lib.tu/mock-metadata-provider
                            mp
                            {:cards [{:id            1
                                      :type          :metric
                                      :dataset-query (-> (lib/query mp orders)
                                                         (lib/filter (has-quantity))
                                                         (lib/aggregate (count-fn)))}]})
              mp           (lib.tu/mock-metadata-provider
                            mp
                            {:cards [;; metric 1 with a second filter
                                     {:id            2
                                      :type          :metric
                                      :dataset-query (-> (lib/query mp orders)
                                                         (lib/filter (recent))
                                                         (lib/aggregate (lib.metadata/metric mp 1)))}
                                     ;; the same two filters on one metric
                                     {:id            3
                                      :type          :metric
                                      :dataset-query (-> (lib/query mp orders)
                                                         (lib/filter (has-quantity))
                                                         (lib/filter (recent))
                                                         (lib/aggregate (count-fn)))}]})]
          (testing operator
            (is (= (case operator
                     :count     [[0 0] [0 0] [0 0] [6551 6551] [1980 1980]]
                     :cum-count [[0 0] [0 0] [0 0] [6551 6551] [8531 8531]])
                   (metric-rows-by-year mp [2 3])))))))))

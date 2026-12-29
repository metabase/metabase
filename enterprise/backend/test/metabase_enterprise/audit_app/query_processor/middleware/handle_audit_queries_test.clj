(ns metabase-enterprise.audit-app.query-processor.middleware.handle-audit-queries-test
  "Additional tests for this namespace can be found in `metabase-enterprise.audit-app.pages-test`."
  (:require
   [clojure.data.csv :as csv]
   [clojure.test :refer :all]
   [metabase-enterprise.audit-app.interface :as audit.i]
   [metabase.query-processor.test :as qp]
   [metabase.test :as mt]
   [metabase.util :as u]))

(defn- run-query
  [query-type & {:as additional-query-params}]
  (mt/with-test-user :crowberto
    (mt/with-premium-features #{:audit-app}
      (qp/process-query (merge {:type :internal
                                :fn   (u/qualified-name query-type)}
                               additional-query-params)))))

(defmethod audit.i/internal-query ::legacy-format-query-fn
  [_ a1]
  {:metadata [[:a {:display_name "A", :base_type :type/DateTime}]
              [:b {:display_name "B", :base_type :type/Integer}]]
   :results  [{:a a1, :b 2}
              {:a 3, :b 5}]})

(defmethod audit.i/internal-query ::reducible-format-query-fn
  [_ a1]
  {:metadata [[:a {:display_name "A", :base_type :type/DateTime}]
              [:b {:display_name "B", :base_type :type/Integer}]]
   :results  (constantly [[a1 2]
                          [3 5]])
   :xform    (map #(update (vec %) 0 inc))})

(deftest ^:parallel transform-results-test
  (testing "Make sure query function result are transformed to QP results correctly"
    (doseq [[format-name {:keys [query-type expected-rows]}] {"legacy"    {:query-type    ::legacy-format-query-fn
                                                                           :expected-rows [[100 2] [3 5]]}
                                                              "reducible" {:query-type    ::reducible-format-query-fn
                                                                           :expected-rows [[101 2] [4 5]]}}]
      (testing (format "format = %s" format-name)
        (let [results (delay (run-query query-type :args [100]))]
          (testing "cols"
            (is (= [{:display_name "A", :base_type :type/DateTime, :name "a"}
                    {:display_name "B", :base_type :type/Integer, :name "b"}]
                   (mt/cols @results))))
          (testing "rows"
            (is (= expected-rows
                   (mt/rows @results)))))))))

(defmethod audit.i/internal-query ::export-query-fn
  [_]
  {:metadata [[:title {:display_name "Title", :base_type :type/Text}]
              [:count {:display_name "Count", :base_type :type/Integer}]]
   :results  [{:title "Birds", :count 2}
              {:title "Cans", :count 3}]})

(deftest export-internal-query-test
  (testing "POST /api/dataset/:export-format downloads the results of an internal query"
    (mt/with-premium-features #{:audit-app}
      (is (= [["Birds" "2"] ["Cans" "3"]]
             (rest (csv/read-csv (mt/user-http-request :crowberto :post 200 "dataset/csv"
                                                       {:query {:type "internal"
                                                                :fn   (u/qualified-name ::export-query-fn)}}))))))))

(deftest stats-internal-query-prometheus-test
  (testing "an internal query sent to POST /api/dataset/stats is counted as a stats query"
    (mt/with-premium-features #{:audit-app}
      (mt/with-prometheus-system! [_ system]
        (let [query-count (fn [is-stats]
                            (mt/metric-value system :metabase-query-processor/query
                                             {:driver nil, :status "success", :is-stats is-stats}))]
          (mt/user-http-request :crowberto :post 202 "dataset/stats"
                                {:type "internal"
                                 :fn   (u/qualified-name ::export-query-fn)})
          (is (= 1.0 (query-count true)))
          (is (= 0.0 (query-count false))))))))

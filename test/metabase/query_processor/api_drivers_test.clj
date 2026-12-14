(ns ^:mb/driver-tests metabase.query-processor.api-drivers-test
  "The tests from [[metabase.query-processor.api-test]] that exercise database drivers."
  {:clj-kondo/config '{:linters
                       ;; allowing `with-temp` here for now since this tests the REST API which doesn't fully use
                       ;; metadata providers.
                       {:discouraged-var {metabase.test/with-temp           {:level :off}
                                          toucan2.tools.with-temp/with-temp {:level :off}}
                        :deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.query-processor.api-drivers-test]}}}}}}
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.util.unique-name-generator]
   [metabase.query-processor.api-test]
   [metabase.query-processor.pivot.test-util :as qp.pivot.test-util]
   [metabase.query-processor.test :as qp]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.json :as json]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

;; historical test: don't do this going forward
(deftest ^:parallel compile-test-6
  (testing "POST /api/dataset/native"
    (testing "\nCan we fetch a native version of an MBQL query?"
      (testing "`:now` is usable inside `:case` with mongo (#32216)"
        ;; [kondo-keep] suppresses a warning :redundant-ignore can't see; --audit rechecks
        #_{:clj-kondo/ignore [:metabase/disallow-hardcoded-driver-names-in-tests]}
        (mt/test-driver :mongo
          (is (= {"$switch"
                  {"branches"
                   [{"case" {"$eq" [{"$dayOfMonth" {"date" "$$NOW", "timezone" "UTC"}}
                                    {"$dayOfMonth" {"date" "$$NOW", "timezone" "UTC"}}]},
                     "then" "a"}]
                   "default" "b"}}
                 (-> (mt/user-http-request
                      :crowberto :post 200 "dataset/native"
                      (mt/mbql-query venues
                        {:expressions
                         {:E [:case [[[:= [:get-day [:now]] [:get-day [:now]]] "a"]]
                              {:default "b"}]}}))
                     :query json/decode first (get-in ["$project" "E"])))))))))

;; historical test: don't do this going forward
(deftest report-timezone-test
  ;; [kondo-keep] suppresses a warning :redundant-ignore can't see; --audit rechecks
  #_{:clj-kondo/ignore [:metabase/disallow-hardcoded-driver-names-in-tests]}
  (mt/test-drivers (mt/normal-driver-select {:+parent :postgres})
    (testing "expected (desired) and actual timezone should be returned as part of query results"
      (mt/with-temporary-setting-values [report-timezone "US/Pacific"]
        (let [results (mt/user-http-request :rasta :post 202 "dataset" (mt/mbql-query checkins
                                                                         {:aggregation [[:count]]}))]
          (is (= {:requested_timezone "US/Pacific"
                  :results_timezone   "US/Pacific"}
                 (-> results
                     :data
                     (select-keys [:requested_timezone :results_timezone])))))))))

;; historical test: don't do this going forward
(deftest ^:parallel databricks-stack-trace-test
  (testing "exceptions with stacktraces should have the stacktrace removed"
    ;; [kondo-keep] suppresses a warning :redundant-ignore can't see; --audit rechecks
    #_{:clj-kondo/ignore [:metabase/disallow-hardcoded-driver-names-in-tests]}
    (mt/test-driver :databricks
      (let [res (mt/user-http-request :rasta :post 400 "dataset"
                                      (lib/native-query (mt/metadata-provider)
                                                        "asdf;"))]
        (is (= {:error_type "invalid-query"
                :status "failed"
                :class "class com.databricks.jdbc.exception.DatabricksSQLException"}
               (select-keys res [:error_type :status :class])))
        (is (not (str/includes? (:error res) "\n\tat ")))))))

(deftest ^:parallel pivot-dataset-test
  (mt/test-drivers (qp.pivot.test-util/applicable-drivers)
    (mt/dataset test-data
      (testing "POST /api/dataset/pivot"
        (testing "Run a pivot table"
          (let [result (mt/user-http-request :crowberto :post 202 "dataset/pivot" (qp.pivot.test-util/pivot-query))
                rows   (mt/rows result)]
            (is (= 1144 (:row_count result)))
            (is (= "completed" (:status result)))
            (is (= 6 (count (get-in result [:data :cols]))))
            (is (= 1144 (count rows)))
            (is (= ["AK" "Affiliate" "Doohickey" 0 18 81] (first rows)))
            (is (= ["MD" "Twitter" nil 4 16 62] (nth rows 1000)))
            (is (= [nil nil nil 7 18760 69540] (last rows)))))))))

(deftest ^:parallel pivot-dataset-row-totals-disabled-test
  (mt/test-drivers (qp.pivot.test-util/applicable-drivers)
    (mt/dataset test-data
      (testing "POST /api/dataset/pivot with row totals disabled"
        (let [query (merge (qp.pivot.test-util/pivot-query true)
                           {:show_row_totals false
                            :show_column_totals true})
              result (mt/user-http-request :crowberto :post 202 "dataset/pivot" query)
              rows   (mt/rows result)]
          (is (= 912 (:row_count result)))
          (is (= "completed" (:status result)))
          ;; Only pivot groupings necessary for data and col totals
          (is (= [0 1 3]
                 (->> rows
                      (map #(nth % 3))
                      distinct
                      vec))))))))

(deftest ^:parallel pivot-dataset-column-totals-disabled-test
  (mt/test-drivers (qp.pivot.test-util/applicable-drivers)
    (mt/dataset test-data
      (testing "POST /api/dataset/pivot with column totals disabled"
        (let [query (merge (qp.pivot.test-util/pivot-query true)
                           {:show_row_totals true
                            :show_column_totals false})
              result (mt/user-http-request :crowberto :post 202 "dataset/pivot" query)
              rows   (mt/rows result)]
          (is (= 1114 (:row_count result)))
          (is (= "completed" (:status result)))
          ;; Only pivot groupings necessary for data and row totals
          (is (= [0 4]
                 (->> rows
                      (map #(nth % 3))
                      distinct
                      vec))))))))

(deftest ^:parallel pivot-dataset-both-totals-disabled-test
  (mt/test-drivers (qp.pivot.test-util/applicable-drivers)
    (mt/dataset test-data
      (testing "POST /api/dataset/pivot with row and column totals disabled"
        (let [query (merge (qp.pivot.test-util/pivot-query true)
                           {:show_row_totals false
                            :show_column_totals false})
              result (mt/user-http-request :crowberto :post 202 "dataset/pivot" query)
              rows   (mt/rows result)]
          (is (= 888 (:row_count result)))
          (is (= "completed" (:status result)))
          ;; Only pivot groupings necessary for data
          (is (= [0]
                 (->> rows
                      (map #(nth % 3))
                      distinct
                      vec))))))))

(deftest ^:parallel pivot-filter-dataset-test
  (mt/test-drivers (qp.pivot.test-util/applicable-drivers)
    (mt/dataset test-data
      (testing "POST /api/dataset/pivot"
        (testing "Run a pivot table"
          (let [result (mt/user-http-request :crowberto :post 202 "dataset/pivot" (qp.pivot.test-util/filters-query))
                rows   (mt/rows result)]
            (is (= 140 (:row_count result)))
            (is (= "completed" (:status result)))
            (is (= 4 (count (get-in result [:data :cols]))))
            (is (= 140 (count rows)))
            (is (= ["AK" "Google" 0 119] (first rows)))
            (is (= ["AK" "Organic" 0 89] (second rows)))
            (is (= ["WA" nil 2 148] (nth rows 135)))
            (is (= [nil nil 3 7562] (last rows)))))))))

(deftest ^:parallel pivot-parameter-dataset-test
  (mt/test-drivers (qp.pivot.test-util/applicable-drivers)
    (mt/dataset test-data
      (testing "POST /api/dataset/pivot"
        (testing "Run a pivot table"
          (let [result (mt/user-http-request :crowberto :post 202 "dataset/pivot" (qp.pivot.test-util/parameters-query))
                rows   (mt/rows result)]
            (is (= 137 (:row_count result)))
            (is (= "completed" (:status result)))
            (is (= 4 (count (get-in result [:data :cols]))))
            (is (= 137 (count rows)))
            (is (= ["AK" "Google" 0 27] (first rows)))
            (is (= ["AK" "Organic" 0 25] (second rows)))
            (is (= ["VA" nil 2 29] (nth rows 130)))
            (is (= [nil nil 3 2009] (last rows)))))))))

(deftest ^:parallel legacy-absolute-datetime-filter-applied-test
  (testing "POST /api/dataset applies legacy between filter with absolute-datetime bounds (#85072)"
    (mt/test-drivers (mt/normal-drivers)
      (let [mp       (mt/metadata-provider)
            date     (lib.metadata/field mp (mt/id :checkins :date))
            query    (-> (lib/query mp (lib.metadata/table mp (mt/id :checkins)))
                         (lib/aggregate (lib/count)))
            expected (->> (lib/filter query (lib/between date "2014-03-01" "2014-03-31"))
                          qp/process-query
                          (mt/formatted-rows [int]))
            legacy   {:database (mt/id)
                      :type     :query
                      :query    {:source-table (mt/id :checkins)
                                 :aggregation  [[:count]]
                                 :filter       [:between [:field (mt/id :checkins :date) nil]
                                                [:absolute-datetime "2014-03-01" :day]
                                                [:absolute-datetime "2014-03-31" :day]]}}]
        (is (= expected
               (mt/formatted-rows [int] (mt/user-http-request :crowberto :post 202 "dataset" legacy))))))))

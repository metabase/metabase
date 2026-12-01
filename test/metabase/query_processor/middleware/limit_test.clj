(ns metabase.query-processor.middleware.limit-test
  "Tests for the `:limit` clause and `:max-results` constraints."
  (:require
   [clojure.test :refer :all]
   [metabase.lib.core :as lib]
   [metabase.lib.test-metadata :as meta]
   [metabase.query-processor.middleware.limit :as limit]
   [metabase.query-processor.reducible :as qp.reducible]
   [metabase.query-processor.settings :as qp.settings]
   [metabase.test :as mt]))

(def ^:private test-max-results 10000)

(defn- limit! [query]
  (if (:lib/type query)
    (with-redefs [qp.settings/absolute-max-results test-max-results]
      (let [rff (limit/limit-result-rows query qp.reducible/default-rff)
            rf  (rff {})]
        (transduce identity rf (repeat (inc test-max-results) [:ok]))))
    (recur (lib/query meta/metadata-provider query))))

(defn- add-default-limit [query]
  (limit/add-default-limit (lib/query meta/metadata-provider query)))

(deftest limit-results-rows-test
  (testing "Apply to an infinite sequence and make sure it gets capped at `qp.settings/absolute-max-results`"
    (is (= test-max-results
           (-> (limit! {:type :native, :native {:query "SELECT 1;"}}) mt/rows count)))))

(deftest ^:parallel disable-max-results-test
  (testing "Apply `absolute-max-results` limit in the default case"
    (let [query (lib/query meta/metadata-provider (meta/table-metadata :venues))]
      (is (= (lib/limit query qp.settings/absolute-max-results)
             (add-default-limit query))))))

(deftest ^:parallel aggregation-then-empty-stage-test
  (testing "do not add a :limit to the appended (filter-only) stage when an earlier stage aggregates (#48439)"
    (let [query (-> (lib/query meta/metadata-provider (meta/table-metadata :venues))
                    (lib/aggregate (lib/count))
                    lib/append-stage)]
      (is (nil? (lib/current-limit (limit/add-default-limit query) -1))
          "no :limit should be added to the last stage since the query is aggregated"))))

(deftest ^:parallel disable-max-results-test-2
  (testing "Don't apply the `absolute-max-results` limit when `disable-max-results` is used."
    (let [query (limit/disable-max-results (lib/query meta/metadata-provider (meta/table-metadata :venues)))]
      (is (= query
             (add-default-limit query))))))

(deftest disable-max-results-post-processing-test
  (testing "limit-result-rows passes through all rows when `disable-max-results` is used"
    (with-redefs [qp.settings/absolute-max-results test-max-results]
      (let [query    (-> (lib/query meta/metadata-provider {:type :native, :native {:query "SELECT 1;"}})
                         limit/disable-max-results)
            num-rows (inc test-max-results)
            rff      (limit/limit-result-rows query qp.reducible/default-rff)
            rf       (rff {})
            result   (transduce identity rf (repeat num-rows [:ok]))]
        (is (= num-rows
               (-> result mt/rows count)))))))

(deftest max-results-constraint-test
  (testing "Apply an arbitrary max-results on the query and ensure our results size is appropriately constrained"
    (is (= 1234
           (-> (limit! {:constraints {:max-results 1234}
                        :type        :query
                        :query       {:source-table 1234
                                      :aggregation  [[:count]]}})
               mt/rows count)))))

(deftest no-aggregation-test
  (testing "Apply a max-results-bare-rows limit specifically on no-aggregation query"
    (let [query  {:constraints {:max-results 46}
                  :type        :query
                  :query       {:source-table 1}}
          result (limit! query)]
      (is (= 46
             (-> result mt/rows count))
          "number of rows in results should match limit added by middleware")
      (is (= 46
             (:row_count result))
          ":row_count should match the limit added by middleware")
      (is (=? {:constraints {:max-results 46}
               :stages      [{:limit 46}]}
              (add-default-limit query))
          "Preprocessed query should have :limit added to it"))))

(deftest ^:parallel determine-query-max-rows-compiled-from-mbql-test
  (testing "A query compiled from MBQL reaches the driver as a native query; its limit still comes from the MBQL"
    (let [original-stages (:stages (-> (lib/query meta/metadata-provider (meta/table-metadata :venues))
                                       (lib/limit 7)))]
      (testing "in the MBQL 5 shape"
        (is (= 7
               (limit/determine-query-max-rows
                (-> (lib/native-query meta/metadata-provider "SELECT * FROM VENUES LIMIT 7")
                    (assoc :qp/original-stages original-stages))))))
      (testing "in the legacy shape, for a driver that does not support :mbql-5-native-query-execution"
        (mt/with-metadata-provider meta/metadata-provider
          (is (= 7
                 (limit/determine-query-max-rows
                  {:database           (meta/id)
                   :type               :native
                   :native             {:query "SELECT * FROM VENUES LIMIT 7"}
                   :qp/original-stages original-stages}))))))))

(deftest ^:parallel download-row-max-results-test
  (testing "Apply `absolute-max-results` when `download-row-limit` is not set."
    (let [query {:type  :query
                 :query {:source-table (meta/id :venues)}
                 :info  {:context :csv-download}}]
      (is (=? {:stages [{:limit qp.settings/absolute-max-results}]
               :info   {:context :csv-download}}
              (add-default-limit query))))))

(deftest download-row-limit-test
  (testing "Apply custom download row limits when"
    (doseq [[limit expected context] [[1100000 1100000 :csv-download]
                                      [1100000 1100000 :json-download]
                                      [1100000 qp.settings/absolute-max-results :xlsx-download]
                                      [nil qp.settings/absolute-max-results :csv-download]
                                      [nil qp.settings/absolute-max-results :json-download]
                                      [nil qp.settings/absolute-max-results :xlsx-download]]]
      (testing (format "%s the absolute limit for %s"
                       (if (< expected qp.settings/absolute-max-results)
                         "below"
                         "above")
                       context)
        (mt/with-temp-env-var-value! [mb-download-row-limit limit]
          (is (= expected
                 (lib/current-limit
                  (add-default-limit
                   {:type  :query
                    :query {:source-table (meta/id :venues)}
                    :info  {:context context}})))))))))

(deftest ^:parallel download-row-limit-test-2
  (testing "Apply appropriate maximum when download-row-limit is unset, but `(mbql.u/query->max-rows-limit query)` returns a value above absolute-max-results"
    (doseq [[limit expected context] [[1000 1000 :csv-download]
                                      [1000 1000 :json-download]
                                      [1000 1000 :xlsx-download]
                                      [1100000 1100000 :csv-download]
                                      [1100000 1100000 :json-download]
                                      [1100000 qp.settings/absolute-max-results :xlsx-download]]]
      (testing (format "%s the absolute limit for %s"
                       (if (< expected qp.settings/absolute-max-results)
                         "below"
                         "above")
                       context)
        (is (= expected
               (lib/current-limit
                (add-default-limit
                 {:type        :query
                  :query       {:source-table (meta/id :venues)}
                  ;; setting a constraint here will result in `(mbql.u/query->max-rows-limit query)` returning that limit
                  ;; so we can use this to check the behaviour of `add-default-limit` when download-row-limit is unset
                  :constraints (when limit {:max-results-bare-rows limit})
                  :info        {:context context}}))))))))

(deftest embedded-download-row-limit-test
  (testing "Apply custom download row limits for embedded contexts"
    (doseq [[limit expected context] [[1100000 1100000 :embedded-csv-download]
                                      [1100000 1100000 :embedded-json-download]
                                      [1100000 qp.settings/absolute-max-results :embedded-xlsx-download]
                                      [nil qp.settings/absolute-max-results :embedded-csv-download]
                                      [nil qp.settings/absolute-max-results :embedded-json-download]
                                      [nil qp.settings/absolute-max-results :embedded-xlsx-download]]]
      (testing (format "%s the absolute limit for %s"
                       (if (< expected qp.settings/absolute-max-results)
                         "below"
                         "above")
                       context)
        (mt/with-temp-env-var-value! [mb-download-row-limit limit]
          (is (= expected
                 (lib/current-limit
                  (add-default-limit
                   {:type  :query
                    :query {:source-table (meta/id :venues)}
                    :info  {:context context}})))))))))

(deftest public-download-row-limit-test
  (testing "Apply custom download row limits for public contexts"
    (doseq [[limit expected context] [[1100000 1100000 :public-csv-download]
                                      [1100000 1100000 :public-json-download]
                                      [1100000 qp.settings/absolute-max-results :public-xlsx-download]
                                      [nil qp.settings/absolute-max-results :public-csv-download]
                                      [nil qp.settings/absolute-max-results :public-json-download]
                                      [nil qp.settings/absolute-max-results :public-xlsx-download]]]
      (testing (format "%s the absolute limit for %s"
                       (if (< expected qp.settings/absolute-max-results)
                         "below"
                         "above")
                       context)
        (mt/with-temp-env-var-value! [mb-download-row-limit limit]
          (is (= expected
                 (lib/current-limit
                  (add-default-limit
                   {:type  :query
                    :query {:source-table (meta/id :venues)}
                    :info  {:context context}})))))))))

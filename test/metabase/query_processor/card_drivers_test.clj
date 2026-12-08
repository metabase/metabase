(ns ^:mb/driver-tests metabase.query-processor.card-drivers-test
  "The tests from [[metabase.query-processor.card-test]] that exercise database drivers."
  {:clj-kondo/config '{:linters
                       ;; allowing `with-temp` here for now since this tests the REST API which doesn't fully use
                       ;; metadata providers.
                       {:discouraged-var {metabase.test/with-temp           {:level :off}
                                          toucan2.tools.with-temp/with-temp {:level :off}}
                        :deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.query-processor.card-drivers-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [metabase.queries.core :as queries]
   [metabase.query-processor.card :as qp.card]
   [metabase.query-processor.card-test :as card-test]
   [metabase.query-processor.middleware.constraints :as qp.constraints]
   [metabase.query-processor.pivot :as qp.pivot]
   [metabase.query-processor.util :as qp.util]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(deftest ^:parallel empty-query-card-is-handed-to-the-runner-test
  (testing "a Card without a query is handed to the `:make-run` runner instead of being rejected as not found"
    (mt/test-driver :h2
      (mt/with-temp [:model/Card card {}]
        (is (=? {:viz-settings {}
                 :middleware   {:js-int-to-string? true}}
                (mt/as-admin
                  (qp.card/process-query-for-card card :api :make-run (constantly (fn [query _info] query))))))))))

(deftest ^:parallel pivot-tables-should-not-override-the-run-function
  (testing "Pivot tables should not override the run function (#44160)"
    (mt/test-drivers (conj (mt/normal-drivers-with-feature :native-pivot-tables) :h2)
      (mt/with-temp [:model/Card card {:dataset_query
                                       (mt/mbql-query venues
                                         {:aggregation [[:count]]})
                                       :display :pivot}]
        (let [result (card-test/run-query-for-card card)]
          (is (=? {:status :completed}
                  result))
          (is (= [[100]] (mt/formatted-rows [int] result))))))))

(deftest pivot-card-records-average-execution-time-under-card-query-hash-test
  (testing "Running a pivot Card records its execution time under the hash the cache strategy looks up, so a TTL
           strategy gets a real `:avg-execution-ms` instead of 0"
    (mt/test-driver :h2
      (mt/with-temp [:model/Card card {:dataset_query (mt/mbql-query venues
                                                        {:aggregation [[:count]]
                                                         :breakout    [$category_id $price]})
                                       :display       :pivot}]
        (doseq [native? [false true]]
          (testing (str "use-native-pivot-tables = " native?)
            (mt/with-temporary-setting-values [use-native-pivot-tables native?]
              (mt/with-dynamic-fn-redefs [qp.card/cache-strategy (constantly {:type            :ttl
                                                                              :multiplier      10
                                                                              :min_duration_ms 0})]
                (let [card-query-hash (qp.util/query-hash
                                       (qp.card/query-for-card card nil (qp.constraints/default-query-constraints) nil))]
                  (t2/delete! :model/Query :query_hash card-query-hash)
                  (binding [qp.util/*execute-async?*     false
                            qp.pivot/*check-pivot-parity?* false]
                    (is (=? {:status :completed}
                            (mt/as-admin
                              (qp.card/process-query-for-card
                               card :api
                               :make-run (fn [qp _export-format]
                                           (fn [query info]
                                             (qp (update query :info merge info) nil))))))))
                  (is (some? (queries/average-execution-time-ms card-query-hash)))
                  (is (=? {:type :ttl, :avg-execution-ms (queries/average-execution-time-ms card-query-hash)}
                          (:cache-strategy
                           (qp.card/query-for-card card nil (qp.constraints/default-query-constraints) nil)))))))))))))

(ns ^:mb/driver-tests metabase.query-processor.middleware.results-metadata-drivers-test
  "The tests from [[metabase.query-processor.middleware.results-metadata-test]] that exercise database drivers."
  {:clj-kondo/config '{:linters
                       ;; allowing with-temp in this namespace since it's checking whether we actually save stuff to the
                       ;; app DB
                       {:discouraged-var {metabase.test/with-temp {:level :off}}
                        :deprecated-var  {:exclude {metabase.test.data/mbql-query     {:namespaces [metabase.query-processor.middleware.results-metadata-drivers-test]}
                                                    metabase.test.data/query          {:namespaces [metabase.query-processor.middleware.results-metadata-drivers-test]}
                                                    metabase.test.data/run-mbql-query {:namespaces [metabase.query-processor.middleware.results-metadata-drivers-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [malli.error :as me]
   [metabase.analyze.query-results :as qr]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.query-processor.middleware.results-metadata-test :as results-metadata-test]
   [metabase.test :as mt]
   [metabase.util.malli.registry :as mr]))

(deftest ^:parallel valid-results-metadata-test
  (mt/test-drivers (mt/normal-drivers)
    (testing "MBQL queries should come back with valid results metadata"
      (let [metadata (results-metadata-test/results-metadata (mt/query venues))]
        (is (seq metadata))
        (is (not (me/humanize (mr/explain qr/ResultsMetadata metadata))))))))

(deftest ^:parallel valid-results-metadata-test-2
  (mt/test-drivers (mt/normal-drivers)
    (testing "Native queries should come back with valid results metadata (#12265)"
      (let [metadata (-> (mt/mbql-query venues) qp.compile/compile mt/native-query
                         results-metadata-test/results-metadata)]
        (is (seq metadata))
        (is (not (me/humanize (mr/explain qr/ResultsMetadata metadata))))))))

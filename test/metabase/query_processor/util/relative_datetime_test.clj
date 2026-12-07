(ns metabase.query-processor.util.relative-datetime-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.query-processor.util.relative-datetime-test]}
                                                            metabase.test.data/run-mbql-query {:namespaces [metabase.query-processor.util.relative-datetime-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [honey.sql :as sql]
   [java-time.api :as t]
   [metabase.query-processor.timezone :as qp.timezone]
   [metabase.query-processor.util.relative-datetime :as qp.relative-datetime]
   [metabase.test :as mt]))

(deftest server-side-relative-datetime-reads-the-pinned-clock-test
  (testing "a relative date computed in the JVM starts from the moment `with-pinned-now` fixed"
    (mt/with-driver :h2
      (mt/with-results-timezone-id "UTC"
        (let [thirty-days-ago #(-> (qp.relative-datetime/maybe-cacheable-relative-datetime-honeysql
                                    :h2 :day -30 :base-type :type/DateTime)
                                   sql/format-expr)]
          (is (= ["CAST(? AS timestamp)" "2020-05-18 00:00:00"]
                 (qp.timezone/with-pinned-now (t/instant "2020-06-17T12:00:00Z")
                   (thirty-days-ago))))
          (testing "control: unpinned, the real clock"
            (is (not= ["CAST(? AS timestamp)" "2020-05-18 00:00:00"] (thirty-days-ago)))))))))

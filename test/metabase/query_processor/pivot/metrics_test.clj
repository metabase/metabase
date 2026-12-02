(ns metabase.query-processor.pivot.metrics-test
  (:require
   [clojure.core.async :as a]
   [clojure.test :refer :all]
   [metabase.analytics.core :as analytics.core]
   [metabase.analytics.prometheus-test :as prometheus-test]
   [metabase.query-processor.pipeline :as qp.pipeline]
   [metabase.query-processor.pivot :as qp.pivot]
   [metabase.query-processor.pivot.metrics :as pivot.metrics]
   [metabase.query-processor.pivot.test-util :as qp.pivot.test-util]
   [metabase.test :as mt]))

(set! *warn-on-reflection* true)

;; These tests rely on the real Prometheus reporter being installed (writes via `analytics/inc!` go
;; through the reporter atom; the no-op reporter drops them). The hawk runner installs it once at startup
;; via `metabase.test-runner/initialize-all-fixtures`, so `./bin/test-agent` works out of the box. If you
;; run these in a bare REPL instead, call (analytics.core/setup!) once to install the reporter.

(comment
  (analytics.core/setup!)
  -)

(defn- finished-count [system path engine outcome]
  (mt/metric-value system :metabase-query-processor-pivot/queries-finished
                   {:path path, :engine engine, :outcome outcome}))

(defn- duration-sum [system path engine outcome]
  (:sum (mt/metric-value system :metabase-query-processor-pivot/query-duration-ms
                         {:path path, :engine engine, :outcome outcome})))

(deftest with-pivot-timing-success-test
  (testing "success records :outcome \"success\" with the labels set inside the body"
    (mt/with-prometheus-system! [_ system]
      (is (= :ok
             (pivot.metrics/with-pivot-timing
               (pivot.metrics/set-pivot-labels! "native-pivot-query" "postgres")
               (Thread/sleep 5)
               :ok)))
      (is (prometheus-test/approx= 1 (finished-count system "native-pivot-query" "postgres" :success)))
      (is (pos? (duration-sum system "native-pivot-query" "postgres" "success"))))))

(deftest with-pivot-timing-error-test
  (testing "exception rethrown and recorded as :outcome \"error\""
    (mt/with-prometheus-system! [_ system]
      (is (thrown-with-msg? Exception #"boom"
                            (pivot.metrics/with-pivot-timing
                              (pivot.metrics/set-pivot-labels! "native-pivot-query" "postgres")
                              (throw (ex-info "boom" {})))))
      (is (prometheus-test/approx= 1 (finished-count system "native-pivot-query" "postgres" "error")))
      (is (prometheus-test/approx= 0 (finished-count system "native-pivot-query" "postgres" "success"))))))

(deftest with-pivot-timing-pre-dispatch-failure-test
  (testing "exception before set-pivot-labels! records under path = engine = \"unknown\""
    (mt/with-prometheus-system! [_ system]
      (is (thrown? Exception
                   (pivot.metrics/with-pivot-timing
                     (throw (ex-info "early boom" {})))))
      (is (prometheus-test/approx= 1 (finished-count system "unknown" "unknown" "error"))))))

(deftest with-pivot-timing-timeout-test
  (testing "known timeout sentinels on the canceled chan record :outcome \"timeout\""
    (doseq [sentinel [:metabase.query-processor.setup/timeout
                      :metabase.metabot.query-execution/timed-out]]
      (testing (str "sentinel " sentinel)
        (mt/with-prometheus-system! [_ system]
          (pivot.metrics/with-pivot-timing
            (pivot.metrics/set-pivot-labels! "multi-query" "h2")
            (a/>!! qp.pipeline/*canceled-chan* sentinel)
            nil)
          (is (prometheus-test/approx= 1 (finished-count system "multi-query" "h2" "timeout")))
          (is (prometheus-test/approx= 0 (finished-count system "multi-query" "h2" "success"))))))))

(deftest with-pivot-timing-canceled-test
  (testing "a value on the canceled chan not known to be timeout records :outcome \"canceled\""
    (mt/with-prometheus-system! [_ system]
      (pivot.metrics/with-pivot-timing
        (pivot.metrics/set-pivot-labels! "multi-query" "h2")
        (a/>!! qp.pipeline/*canceled-chan* :metabase.query-processor.pipeline/cancel)
        nil)
      (is (prometheus-test/approx= 1 (finished-count system "multi-query" "h2" "canceled")))
      (is (prometheus-test/approx= 0 (finished-count system "multi-query" "h2" "success"))))))

(deftest setting-enabled-gauge-initial-value-test
  (testing "`initial-value` reads the current setting (seeds the gauge at system startup)"
    (mt/with-temporary-setting-values [use-native-pivot-tables true]
      (is (= 1 (analytics.core/initial-value :metabase-query-processor-pivot/setting-enabled nil))))
    (mt/with-temporary-setting-values [use-native-pivot-tables false]
      (is (= 0 (analytics.core/initial-value :metabase-query-processor-pivot/setting-enabled nil))))))

(deftest setting-enabled-gauge-on-change-test
  (testing "flipping use-native-pivot-tables at runtime updates the gauge via :on-change"
    (mt/with-prometheus-system! [_ system]
      (mt/with-temporary-setting-values [use-native-pivot-tables true]
        (is (prometheus-test/approx= 1 (mt/metric-value system :metabase-query-processor-pivot/setting-enabled))))
      (mt/with-temporary-setting-values [use-native-pivot-tables false]
        (is (prometheus-test/approx= 0 (mt/metric-value system :metabase-query-processor-pivot/setting-enabled)))))))

(deftest userland-pivot-query-failure-recorded-as-error-test
  (testing "errors in userland queries are classified as errors"
    (qp.pivot.test-util/without-pivot-parity-check
     (mt/with-prometheus-system! [_ system]
       (mt/with-temporary-setting-values [use-native-pivot-tables false]
         (binding [qp.pipeline/*execute* (fn [& _] (throw (ex-info "simulated driver failure" {})))]
           ;; flag the query as userland
           (let [query  (assoc (qp.pivot.test-util/pivot-query) :info {:context :dashboard})
                 result (qp.pivot/run-pivot-query query)]
             (is (=? {:status :failed, :error #"simulated driver failure"} result)
                 "catch-exceptions should turn the exception into an error response")
             (is (prometheus-test/approx= 1 (finished-count system "multi-query" "h2" "error"))
                 "timing wrap should record :outcome \"error\" before catch-exceptions swallows the throw")
             (is (prometheus-test/approx= 0 (finished-count system "multi-query" "h2" "success"))
                 "the failure should not be misreported as success"))))))))

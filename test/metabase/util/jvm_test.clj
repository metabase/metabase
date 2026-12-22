(ns metabase.util.jvm-test
  (:require
   [clojure.test :refer :all]
   [clojure.test.check.clojure-test :refer [defspec]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]
   [metabase.util :as u]))

(set! *warn-on-reflection* true)

(deftest ^:parallel host-up?-test
  (testing "host-up?"
    (are [s expected] (= expected
                         (u/host-up? s))
      "localhost"  true
      "nosuchhost" false))
  (testing "host-port-up?"
    (is (= false
           (u/host-port-up? "nosuchhost" 8005)))))

(defn- exception-with-frames [& class-names]
  (doto (Exception. "boom")
    (.setStackTrace (into-array StackTraceElement
                                (for [class-name class-names]
                                  (StackTraceElement. class-name "invoke" "File.java" 1))))))

(deftest ^:parallel filtered-stacktrace-test
  (testing "a trace with a Metabase frame keeps the frames before it, marks it, and drops non-Metabase frames after it"
    (is (= ["org.h2.Driver.invoke(File.java:1)"
            "--> sync.fields.invoke(File.java:1)"]
           (u/filtered-stacktrace (exception-with-frames "org.h2.Driver" "metabase.sync.fields" "clojure.core")))))
  (testing "a trace with no Metabase frame has no nil entry, so it satisfies [:sequential :string] (GHY-3856)"
    (is (= [] (u/filtered-stacktrace (exception-with-frames))))
    (is (= ["org.h2.Driver.invoke(File.java:1)"]
           (u/filtered-stacktrace (exception-with-frames "org.h2.Driver"))))))

(deftest ^:parallel ip-address?-test
  (are [x expected] (= expected
                       (u/ip-address? x))
    "8.8.8.8"              true
    "185.233.100.23"       true
    "500.1.1.1"            false
    "192.168.1.a"          false
    "0:0:0:0:0:0:0:1"      true
    "52.206.149.9"         true
    "2001:4860:4860::8844" true
    "wow"                  false
    "   "                  false
    ""                     false
    nil                    false
    100                    false))

;; this would be such a good spot for test.check
(deftest ^:parallel sorted-take-test
  (testing "It ensures there are never more than `size` items in the priority queue"
    (let [limit 5
          rf    (u/sorted-take limit compare)]
      (reduce (fn [q x]
                (let [_q' (rf q x)]
                  ;; a bit internal but this is really what we're after: bounded size while we look for the biggest
                  ;; elements
                  (is (<= (count q) limit))
                  q))
              (rf)
              (shuffle (range 30))))))

(defspec sorted-take-test-size
  (prop/for-all [coll (gen/list (gen/tuple gen/small-integer gen/string))
                 size (gen/fmap inc gen/nat)]
    (= (vec (take-last size (sort coll)))
       (transduce (map identity)
                  (u/sorted-take size compare)
                  coll))))

(defspec sorted-take-test-comparator
  (prop/for-all [coll (gen/list (gen/fmap (fn [x] {:score x}) gen/small-integer))
                 size (gen/fmap inc gen/nat)]
    (let [coll    (shuffle coll)
          kompare (fn [{score-1 :score} {score-2 :score}]
                    (compare score-1 score-2))]
      (= (vec (take-last size (sort-by identity kompare coll)))
         (transduce (map identity)
                    (u/sorted-take size kompare)
                    coll)))))

(deftest ^:parallel full-exception-chain-test
  (testing "Not an Exception"
    (is (= nil
           (u/full-exception-chain nil)))
    (is (= nil
           (u/full-exception-chain 100))))
  (testing "No causes"
    (let [e (ex-info "A" {:a 1})]
      (is (= ["A"]
             (map ex-message (u/full-exception-chain e))))
      (is (= [{:a 1}]
             (map ex-data (u/full-exception-chain e))))))
  (testing "w/ causes"
    (let [e (ex-info "A" {:a 1} (ex-info "B" {:b 2} (ex-info "C" {:c 3})))]
      (is (= ["A" "B" "C"]
             (map ex-message (u/full-exception-chain e))))
      (is (= [{:a 1} {:b 2} {:c 3}]
             (map ex-data (u/full-exception-chain e)))))))

(deftest ^:parallel parse-currency-test
  (are [s expected] (= expected
                       (u/parse-currency s))
    nil             nil
    ""              nil
    "   "           nil
    "$1,000"        1000.0M
    "$1,000,000"    1000000.0M
    "$1,000.00"     1000.0M
    "€1.000"        1000.0M
    "€1.000,00"     1000.0M
    "€1.000.000,00" 1000000.0M
    "-£127.54"      -127.54M
    "-127,54 €"     -127.54M
    "kr-127,54"     -127.54M
    "€ 127,54-"     -127.54M
    "¥200"                200.0M
    "¥200."               200.0M
    "$.05"                0.05M
    "0.05"                0.05M
    ;; currency symbols containing dots (#90836)
    "29,46 kr."           29.46M
    "-29,46 kr."          -29.46M
    "29,46 kr.-"          -29.46M
    "1.234,56 kr."        1234.56M
    "-1.234,56 kr."       -1234.56M
    "kr. 29,46"           29.46M
    "kr.-29,46"           -29.46M
    "1.235 kr."           1235M
    "29,46 лв."           29.46M
    "-1\u00a0234,56 лв."  -1234.56M
    "29.46 د.إ.\u200f"    29.46M
    "\u200e-1,234.56 د.إ.\u200f" -1234.56M
    "29٫46 ج.م.\u200f"    29.46M
    "\u061c-1٬234٫560 د.أ.\u200f" -1234.560M
    "\u200e-1.234,56 د.م.\u200f"  -1234.56M
    "29٫46 ر.س.\u200f"    29.46M
    "B/. 29.46"           29.46M
    "$. 29.46"            29.46M
    ;; Unicode minus sign U+2212 (#90836)
    "−1 234,50 kr"        -1234.50M
    "−1\u00a0234,56 €"    -1234.56M
    "−1.234,56 €"         -1234.56M
    "kr 1\u00a0234,56−"   -1234.56M))

(deftest ^:parallel all-ex-messages-test
  (testing "nil exception"
    (is (nil? (u/all-ex-messages nil))))
  (testing "one level exception"
    (is (= ["test string"] (u/all-ex-messages (RuntimeException. "test string"))))
    (is (nil? (u/all-ex-messages (Exception. nil nil)))))
  (testing "chained exceptions"
    (is (= ["test string 1" "test string 2"]
           (u/all-ex-messages (RuntimeException. "test string 1" (RuntimeException. "test string 2")))))
    (is (= ["test string 1" "test string 2"]
           (u/all-ex-messages (RuntimeException. "test string 1" (RuntimeException. nil (RuntimeException. "test string 2"))))))
    (is (= ["test string 2"]
           (u/all-ex-messages (RuntimeException. nil (RuntimeException. "test string 2")))))
    (is (nil?
         (u/all-ex-messages (RuntimeException. nil (RuntimeException. nil nil)))))))

(deftest ^:parallel thread-factory-test
  (let [new-thread (fn [factory] (.newThread ^java.util.concurrent.ThreadFactory factory (fn [])))]
    (testing "a fixed name, daemon by default"
      (let [factory (u/thread-factory "fixed-name")]
        (is (= [["fixed-name" true] ["fixed-name" true]]
               (mapv (juxt #(.getName ^Thread %) #(.isDaemon ^Thread %))
                     [(new-thread factory) (new-thread factory)])))))
    (testing "%d numbers threads from 1"
      (let [factory (u/thread-factory "pool-%d" :daemon? false)]
        (is (= [["pool-1" false] ["pool-2" false]]
               (mapv (juxt #(.getName ^Thread %) #(.isDaemon ^Thread %))
                     [(new-thread factory) (new-thread factory)])))))
    (testing "threads get normal priority, not the caller's"
      (let [factory (u/thread-factory "pool-%d")
            t       @(future
                       (let [current (Thread/currentThread)
                             before  (.getPriority current)]
                         (try
                           (.setPriority current Thread/MIN_PRIORITY)
                           (new-thread factory)
                           (finally
                             (.setPriority current before)))))]
        (is (= Thread/NORM_PRIORITY (.getPriority ^Thread t)))))))

(deftest thread-factory-locale-test
  (let [locale (java.util.Locale/getDefault java.util.Locale$Category/FORMAT)]
    (try
      (java.util.Locale/setDefault java.util.Locale$Category/FORMAT (java.util.Locale/forLanguageTag "ar-EG"))
      (is (= "pool-1" (.getName (.newThread (u/thread-factory "pool-%d") (fn [])))))
      (finally
        (java.util.Locale/setDefault java.util.Locale$Category/FORMAT locale)))))

(deftest ^:parallel poll-test
  (testing "returns the first result that is done"
    (let [calls (atom 0)]
      (is (= 3
             (u/poll {:thunk       #(swap! calls inc)
                      :done?       #(= 3 %)
                      :timeout-ms  10000
                      :interval-ms 1})))))
  (testing "returns nil once the timeout has passed"
    (let [timer (u/start-timer)]
      (is (= {:result nil, :waited? true}
             {:result  (u/poll {:thunk       (constantly :not-yet)
                                :done?       #{:done}
                                :timeout-ms  50
                                :interval-ms 5})
              :waited? (>= (u/since-ms timer) 50)})))))

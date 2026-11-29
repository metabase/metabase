(ns ^:mb/driver-tests metabase.driver.snowflake.spillover-test
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.test :refer :all]
   [metabase.driver.snowflake.spillover :as spillover]
   [metabase.test :as mt]))

(set! *warn-on-reflection* true)

(deftest ^:parallel warehouses-test
  (testing "nil when spillover is not configured"
    (is (nil? (spillover/warehouses {:warehouse "main"})))
    (is (nil? (spillover/warehouses {:warehouse "main", :spillover-warehouses " "}))))
  (testing "primary first, then the spillover ones in order, upcased and without duplicates"
    (is (= ["MAIN" "SPILL_1" "SPILL_2"]
           (spillover/warehouses {:warehouse "main", :spillover-warehouses " spill_1, SPILL_2 ,main,"}))))
  (testing "names that are not plain identifiers are rejected"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid spillover warehouse name"
                          (spillover/warehouses {:warehouse "main", :spillover-warehouses "a; drop"}))))
  (testing "a primary warehouse is required"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"need a primary warehouse"
                          (spillover/warehouses {:spillover-warehouses "spill_1"})))))

(deftest ^:parallel threshold-test
  (is (= 8 (spillover/threshold {})))
  (is (= 3 (spillover/threshold {:spillover-threshold 3})))
  (is (= 3 (spillover/threshold {:spillover-threshold "3"})))
  (doseq [bad [0 -1 "x" 1.5]]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"positive integer"
                          (spillover/threshold {:spillover-threshold bad})))))

(deftest ^:parallel pick-warehouse-test
  (let [whs ["A" "B" "C"]]
    (testing "the first warehouse takes the queries while it has capacity"
      (is (= "A" (spillover/pick-warehouse whs 2 {} {})))
      (is (= "A" (spillover/pick-warehouse whs 2 {"A" {:running 1, :queued 0}} {"A" 1}))))
    (testing "spill on load from this instance"
      (is (= "B" (spillover/pick-warehouse whs 2 {} {"A" 2}))))
    (testing "spill on load from other tools"
      (is (= "B" (spillover/pick-warehouse whs 2 {"A" {:running 2, :queued 0}} {}))))
    (testing "spill when the warehouse has a queue, even under the threshold"
      (is (= "B" (spillover/pick-warehouse whs 2 {"A" {:running 1, :queued 1}} {}))))
    (testing "skip every busy warehouse"
      (is (= "C" (spillover/pick-warehouse whs 2 {"A" {:running 2, :queued 0}} {"B" 2}))))
    (testing "when all are busy, pick the least loaded, and the first one on a tie"
      (is (= "B" (spillover/pick-warehouse whs 2
                                           {"A" {:running 5, :queued 3}
                                            "B" {:running 2, :queued 0}
                                            "C" {:running 2, :queued 1}}
                                           {})))
      (is (= "A" (spillover/pick-warehouse whs 2 {} {"A" 2, "B" 2, "C" 2}))))))

(deftest fetch-loads-test
  (with-redefs [jdbc/query (fn [_spec _sql]
                             [{:name "A", :running 3, :queued 1}
                              {:name "B", :running 0, :queued 0}])]
    (is (= {"A" {:running 3, :queued 1}, "B" {:running 0, :queued 0}}
           (spillover/fetch-loads ::spec ["A" "B"])))
    (testing "a warehouse the role cannot see is an error"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"cannot see these warehouses: C"
                            (spillover/fetch-loads ::spec ["A" "C"]))))))

(deftest do-with-warehouse-test
  (let [used    (atom [])
        fetches (atom 0)
        details {:warehouse "a", :spillover-warehouses "b", :spillover-threshold 1}
        db-id   (rand-int Integer/MAX_VALUE)]
    (mt/with-dynamic-fn-redefs [spillover/fetch-loads    (fn [_spec _whs] (swap! fetches inc) {})
                                spillover/use-warehouse! (fn [_conn wh] (swap! used conj wh))]
      (testing "no spillover warehouses: the connection is not touched"
        (is (= ::result (spillover/do-with-warehouse db-id {:warehouse "a"} nil (constantly ::result))))
        (is (= [] @used)))
      (testing "a query that runs while the first warehouse is full goes to the next one"
        (is (= ::result
               (spillover/do-with-warehouse
                db-id details nil
                (fn [_conn]
                  (spillover/do-with-warehouse db-id details nil (constantly ::result))))))
        (is (= ["A" "B"] @used)))
      (testing "finished queries free the warehouse, also when the query throws"
        (is (thrown? Exception
                     (spillover/do-with-warehouse db-id details nil (fn [_] (throw (Exception. "boom"))))))
        (spillover/do-with-warehouse db-id details nil (constantly nil))
        (is (= ["A" "B" "A" "A"] @used)))
      (testing "loads are read from Snowflake once within the cache window"
        (is (= 1 @fetches))))))

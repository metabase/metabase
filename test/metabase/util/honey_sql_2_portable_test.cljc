(ns metabase.util.honey-sql-2-portable-test
  "Tests of [[metabase.util.honey-sql-2]] that run on the JVM and in ClojureScript, with the same expectations."
  (:require
   [clojure.test :refer [deftest is testing]]
   [honey.sql :as sql]
   [metabase.util.honey-sql-2 :as h2x]))

(deftest ^:parallel inline-float-test
  (testing "a float that is inlined into SQL is written as the JVM writes a double"
    (doseq [[n expected]
            [;; with a decimal point, from a thousandth up to ten million
             [2.0 "2.0"]
             [0.5 "0.5"]
             [123456.789 "123456.789"]
             [0.001 "0.001"]
             [9999999.0 "9999999.0"]
             [-1000.0 "-1000.0"]
             ;; with an exponent, below and above
             [1.0E7 "1.0E7"]
             [1.0E9 "1.0E9"]
             [-2.5E10 "-2.5E10"]
             [1.5E300 "1.5E300"]
             [0.0001 "1.0E-4"]
             [1.25E-5 "1.25E-5"]
             ;; at least two digits, and for the smallest doubles the two that are closest to the number
             [1.0E23 "1.0E23"]
             [4.9E-324 "4.9E-324"]
             [1.0E-323 "9.9E-324"]
             [1.0E-322 "9.9E-323"]
             [1.04E-322 "1.04E-322"]
             ;; zero has no exponent
             [0.0 "0.0"]
             [-0.0 "-0.0"]]]
      (testing expected
        (is (= [expected]
               (sql/format-expr [:inline (h2x/inline-float n)])))))))

(deftest ^:parallel postgres-interval-test
  (let [formatted (fn [amount unit]
                    (sql/format-expr (h2x/add-interval-honeysql-form :postgres :%now amount unit)))]
    (testing "an interval is written with its amount and its unit"
      (is (= ["(CAST(NOW() AS timestamp) + INTERVAL '-30 day')"]
             (formatted -30 :day)))
      (is (= ["(CAST(NOW() AS timestamp) + INTERVAL '1.5 second')"]
             (formatted 1.5 :second))))
    (testing "an amount that is not a number is an error, and is not written into the SQL"
      (doseq [amount ["1 day'; DROP TABLE t; --"
                      [:length {} "x'; DROP TABLE t; --"]
                      :day
                      nil]]
        (testing (pr-str amount)
          (is (thrown-with-msg? #?(:clj clojure.lang.ExceptionInfo :cljs ExceptionInfo)
                                #"Invalid interval amount"
                                (formatted amount :day))))))
    (testing "a unit that is not one of an interval is an error, and is not written into the SQL"
      (doseq [unit [(keyword "day'; DROP TABLE t; --")
                    "day"
                    :fortnight]]
        (testing (pr-str unit)
          (is (thrown-with-msg? #?(:clj clojure.lang.ExceptionInfo :cljs ExceptionInfo)
                                #"Invalid temporal unit"
                                (formatted 1 unit))))))))

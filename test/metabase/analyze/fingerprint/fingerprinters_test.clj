(ns metabase.analyze.fingerprint.fingerprinters-test
  (:require
   [clojure.test :refer :all]
   [metabase.analyze.fingerprint.fingerprinters :as fingerprinters]
   [metabase.models.interface :as mi]
   [metabase.types.core-test :as mty]
   [metabase.util.json :as json]))

(set! *warn-on-reflection* true)

(defn temporal-core-fields
  "Return the subset of a temporal fingerprint result containing the historically-asserted fields.
   We compare only :earliest / :latest (plus :global) to keep tests stable against new distribution
   stats (skewness, mode-fraction)."
  [result]
  {:global (:global result)
   :type   {:type/DateTime (select-keys (get-in result [:type :type/DateTime])
                                        [:earliest :latest])}})

(deftest ^:parallel disambiguate-test
  (testing "We should correctly disambiguate multiple competing multimethods (DateTime and FK in this case)"
    (let [field {:base_type     :type/DateTime
                 :semantic_type :type/FK}]
      (is (= [:type/DateTime :Semantic/* :type/FK]
             ((.dispatchFn ^clojure.lang.MultiFn fingerprinters/fingerprinter) field)))
      (is (= {:global {:distinct-count 3
                       :nil%           0.0}
              :type   {:type/DateTime {:earliest "2013-01-01"
                                       :latest   "2018-01-01"}}}
             (temporal-core-fields
              (transduce identity
                         (fingerprinters/fingerprinter field)
                         [#t "2013" #t "2018" #t "2015"])))))))

(deftest ^:parallel temporal-fingerprint-omits-skewness-test
  (testing "temporal fingerprints do not compute skewness (it required a costly per-value epoch-millis
            conversion for a weak, redundant interestingness signal); the other distribution stats remain"
    (let [result (transduce identity
                            (fingerprinters/fingerprinter (mi/instance :model/Field {:base_type :type/DateTime}))
                            [(java.time.LocalDateTime/of 2013 1 1 20 4 0 0)
                             (java.time.LocalDateTime/of 2014 3 2 4 14 0 0)
                             (java.time.LocalDateTime/of 2015 6 5 9 24 0 0)
                             (java.time.LocalDateTime/of 2016 9 8 14 34 0 0)
                             (java.time.LocalDateTime/of 2017 12 11 22 44 0 0)])
          dt     (get-in result [:type :type/DateTime])]
      (is (nil? (:skewness dt))
          "skewness must not be present in temporal fingerprints")
      (is (some? (:earliest dt)))
      (is (some? (:latest dt)))
      ;; 5 distinct timestamps, each once: mode-stats counts the raw Temporal values (no epoch-millis
      ;; conversion) and must still produce the right fractions.
      (is (= 0.2 (:mode-fraction dt)) "1/5")
      (is (= 0.6 (:top-3-fraction dt)) "3/5"))))

(deftest ^:parallel mode-stats-large-values-test
  (testing "mode-fraction / top-3-fraction count frequencies correctly for large text values
            (the tracker keys on a hash, so it must not retain the values yet must still count them)"
    (let [big1   (apply str (repeat 2000 \a))
          big2   (apply str (repeat 2000 \b))
          big3   (apply str (repeat 2000 \c))
          ;; big1 x6, big2 x3, big3 x1  -> mode 0.6, top-3 covers all 10
          result (transduce identity
                            (fingerprinters/fingerprinter (mi/instance :model/Field {:base_type :type/Text}))
                            (concat (repeat 6 big1) (repeat 3 big2) [big3]))
          txt    (get-in result [:type :type/Text])]
      (is (= 0.6 (:mode-fraction txt)))
      (is (= 1.0 (:top-3-fraction txt))))))

(deftest ^:parallel fingerprint-numeric-values-test
  (is (= {:global {:distinct-count 99
                   :nil%           0.0}
          :type   {:type/Number {:avg 49.0
                                 :min 0.0
                                 :max 98.0
                                 :q1  24.0
                                 :q3  74.0
                                 :sd  28.722813232690143
                                 :skewness        0.0
                                 :excess-kurtosis -1.2000000000000002
                                 :mode-fraction   0.010101010101010102
                                 :top-3-fraction  0.030303030303030304
                                 :zero-fraction   0.0101010101010101}}}
         (transduce identity
                    (fingerprinters/fingerprinter (mi/instance :model/Field {:base_type :type/Number}))
                    (map double (range 99)))))
  (testing "we respect effective_type"
    (let [result (transduce identity
                            (fingerprinters/fingerprinter (mi/instance :model/Field {:base_type :type/Text :effective_type :type/Number}))
                            ["1" "2" "1.3" "2.3"])]
      (is (= {:distinct-count 4, :nil% 0.0} (:global result)))
      (is (= {:min 1.0 :q1 1.0 :q3 2.0 :max 2.3 :avg 1.65}
             (select-keys (get-in result [:type :type/Number])
                          [:min :q1 :q3 :max :avg])))
      (is (some? (get-in result [:type :type/Number :skewness])))
      (is (some? (get-in result [:type :type/Number :mode-fraction])))))
  (testing "We should robustly survive weird values such as NaN, Infinity, and nil"
    (let [result (transduce identity
                            (fingerprinters/fingerprinter (mi/instance :model/Field {:base_type :type/Number}))
                            [1.0 2.0 3.0 Double/NaN Double/POSITIVE_INFINITY Double/NEGATIVE_INFINITY nil nil])]
      (is (= {:distinct-count 7, :nil% 0.25} (:global result)))
      (is (= {:avg 2.0, :min 1.0, :max 3.0, :q1 1.0, :q3 3.0, :sd 1.0}
             (select-keys (get-in result [:type :type/Number])
                          [:avg :min :max :q1 :q3 :sd])))
      (is (=? {:global {:distinct-count 4, :nil% 0.0},
               :type   {:type/Number {:min 1.0, :q1 1.0, :q3 2.0, :max 2.3, :sd 0.6027713773341707, :avg 1.65}}}
              (transduce identity
                         (fingerprinters/fingerprinter (mi/instance :model/Field {:base_type :type/Text :effective_type :type/Number}))
                         ["1" "2" "1.3" "2.3"])))))
  (testing "We should robustly survive weird values such as NaN, Infinity, and nil"
    (is (=? {:global {:distinct-count 7
                      :nil%           0.25}
             :type   {:type/Number {:avg 2.0
                                    :min 1.0
                                    :max 3.0
                                    :q1  1.0
                                    :q3  3.0
                                    :sd  1.0}}}
            (transduce identity
                       (fingerprinters/fingerprinter (mi/instance :model/Field {:base_type :type/Number}))
                       [1.0 2.0 3.0 Double/NaN Double/POSITIVE_INFINITY Double/NEGATIVE_INFINITY nil nil])))))

(deftest ^:parallel fingerprint-string-values-test
  (is (= {:global {:distinct-count 5
                   :nil%           0.0}
          :type   {:type/Text {:percent-json   0.2
                               :percent-url    0.0
                               :percent-email  0.0
                               :percent-state  0.0
                               :average-length 6.4
                               :mode-fraction  0.2
                               :top-3-fraction 0.6
                               :percent-blank  0.0}}}
         (transduce identity
                    (fingerprinters/fingerprinter (mi/instance :model/Field {:base_type :type/Text}))
                    ["metabase" "more" "like" "metabae" "[1, 2, 3]"])))
  (let [truncated-json (subs (json/encode (vec (range 50))) 0 30)]
    (is (= {:global {:distinct-count 5
                     :nil%           0.0}
            :type   {:type/Text {:percent-json   0.2
                                 :percent-url    0.0
                                 :percent-email  0.0
                                 :percent-state  0.0
                                 :average-length 10.6
                                 :mode-fraction  0.2
                                 :top-3-fraction 0.6
                                 :percent-blank  0.0}}}
           (transduce identity
                      (fingerprinters/fingerprinter (mi/instance :model/Field {:base_type :type/Text}))
                      ["metabase" "more" "like" "metabae" truncated-json])))))

(deftest ^:parallel valid-serialized-json?-test
  (testing "recognizes substrings of json"
    (letfn [(partial-json [x]
              (let [json (json/encode x)]
                (subs json 0 (/ (count json) 2))))]
      (are [x] (#'fingerprinters/valid-serialized-json? (partial-json x))
        [1 2 3]
        {:a 1 :b 2}
        [{:a 2}]
        [true true])
      (are [x] (not (#'fingerprinters/valid-serialized-json? x))
        "bob"
        "[bob]"))))

(deftest ^:parallel fingerprinters-support-all-coercions-test
  (testing "fingerprinters support all defined coercions"
    (is
     (every? (fn [c] (some #(isa? c %) @#'fingerprinters/supported-coercions))
             (disj (descendants :Coercion/*)
                   ::mty/Coerce-BigInteger-To-Instant ::mty/Coerce-Int-To-Str)))))

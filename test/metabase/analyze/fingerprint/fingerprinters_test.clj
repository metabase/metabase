(ns metabase.analyze.fingerprint.fingerprinters-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.analyze.fingerprint.fingerprinters :as fingerprinters]
   [metabase.driver :as driver]
   [metabase.models.interface :as mi]
   [metabase.test :as mt]
   [metabase.types.core-test :as mty]
   [metabase.util.json :as json]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- temporal-core-fields
  "Return the subset of a temporal fingerprint result containing the historically-asserted fields.
   We compare only :earliest / :latest (plus :global) to keep tests stable against new distribution
   stats (skewness, mode-fraction)."
  [result]
  {:global (:global result)
   :type   {:type/DateTime (select-keys (get-in result [:type :type/DateTime])
                                        [:earliest :latest])}})

(deftest ^:mb/driver-tests fingerprint-temporal-values-test
  ;; we want to test h2 and postgres, because h2 doesn't
  ;; support overriding the timezone for a session / report
  (mt/test-drivers #{:h2 :postgres}
    (doseq [tz ["UTC" nil]]
      (mt/with-temporary-setting-values [report-timezone tz]
        (mt/with-database-timezone-id "UTC"
          (mt/with-metadata-provider (mt/id)
            (is (= {:global {:distinct-count 4
                             :nil%           0.5}
                    :type   {:type/DateTime {:earliest "2013-01-01"
                                             :latest   "2018-01-01"}}}
                   (temporal-core-fields
                    (transduce identity
                               (fingerprinters/fingerprinter (mi/instance :model/Field {:base_type :type/DateTime}))
                               [#t "2013" nil #t "2018" nil nil #t "2015"]))))
            (testing "handle ChronoLocalDateTime"
              (is (= {:global {:distinct-count 2
                               :nil%           0.0}
                      :type   {:type/DateTime {:earliest "2013-01-01T20:04:00Z"
                                               :latest   "2018-01-01T04:04:00Z"}}}
                     (temporal-core-fields
                      (transduce identity
                                 (fingerprinters/fingerprinter (mi/instance :model/Field {:base_type :type/Temporal}))
                                 [(java.time.LocalDateTime/of 2013 01 01 20 04 0 0)
                                  (java.time.LocalDateTime/of 2018 01 01 04 04 0 0)])))))
            (testing "handle comparing explicit Instant with ChronoLocalDateTime"
              (is (= {:global {:distinct-count 2
                               :nil%           0.0}
                      :type   {:type/DateTime {:earliest "2007-12-03T10:15:30Z"
                                               :latest   "2018-01-01T04:04:00Z"}}}
                     (temporal-core-fields
                      (transduce identity
                                 (fingerprinters/fingerprinter (mi/instance :model/Field {:base_type :type/Temporal}))
                                 [(java.time.Instant/parse "2007-12-03T10:15:30.00Z")
                                  (java.time.LocalDateTime/of 2018 01 01 04 04 0 0)])))))
            (testing "mixing numbers and strings"
              (is (= {:global {:distinct-count 2
                               :nil%           0.0}
                      :type   {:type/DateTime {:earliest "1970-01-01T00:00:01.234Z"
                                               :latest   "2007-12-03T10:15:30Z"}}}
                     (temporal-core-fields
                      (transduce identity
                                 (fingerprinters/fingerprinter (mi/instance :model/Field {:base_type :type/Temporal}))
                                 ["2007-12-03T10:15:30.00Z" 1234])))))
            (testing "nil temporal values"
              (is (= {:global {:distinct-count 1
                               :nil%           1.0}
                      :type   {:type/DateTime {:earliest nil
                                               :latest   nil}}}
                     (temporal-core-fields
                      (transduce identity
                                 (fingerprinters/fingerprinter (mi/instance :model/Field {:base_type :type/DateTime}))
                                 (repeat 10 nil))))))
            (testing "handle all supported types"
              (is (= {:global {:distinct-count 5
                               :nil%           0.0}
                      :type   {:type/DateTime {:earliest "1970-01-01T00:00:01.234Z"
                                               :latest   "2020-07-06T20:25:33.36Z"}}}
                     (temporal-core-fields
                      (transduce identity
                                 (fingerprinters/fingerprinter (mi/instance :model/Field {:base_type :type/Temporal}))
                                 [(java.time.LocalDateTime/of 2013 01 01 20 04 0 0) ; LocalDateTime
                                  1234                                              ; int
                                  1594067133360                                     ; long
                                  "2007-12-03T10:15:30.00Z"                         ; string
                                  (java.time.ZonedDateTime/of 2016 01 01 20 04 0 0 java.time.ZoneOffset/UTC)])))))
            (testing "we respect effective_type"
              (is (= {:global {:distinct-count 2
                               :nil%           0.0}
                      :type   {:type/DateTime {:earliest "1970-01-01T00:00:01.234Z"
                                               :latest   "2007-12-03T10:15:30Z"}}}
                     (temporal-core-fields
                      (transduce identity
                                 (fingerprinters/fingerprinter (mi/instance :model/Field {:base_type :type/Text :effective_type :type/Temporal}))
                                 ["2007-12-03T10:15:30.00Z" "1970-01-01T00:00:01.234Z"])))))))))))

(deftest ^:parallel ^:mb/driver-tests fingerprint-temporal-ignores-non-temporal-values-test
  (mt/test-driver :h2
    (testing "booleans and other objects in a temporal field are skipped instead of throwing"
      (is (= {:global {:distinct-count 3
                       :nil%           0.0}
              :type   {:type/DateTime {:earliest "2007-12-03T10:15:30Z"
                                       :latest   "2007-12-03T10:15:30Z"}}}
             (temporal-core-fields
              (transduce identity
                         (fingerprinters/fingerprinter (mi/instance :model/Field {:base_type :type/Temporal}))
                         [true false "2007-12-03T10:15:30.00Z"])))))))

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

(deftest ^:parallel distinct-count-counts-nil-apart-from-zero-test
  (testing "NULL counts as one more distinct value, also next to a zero"
    (doseq [[label values] {"long"       [0 1 2 nil nil]
                            "double"     [0.0 1.0 2.0 nil nil]
                            "BigDecimal" [0M 1M 2M nil nil]
                            "no zero"    [1 2 3 nil nil]}]
      (testing label
        (is (= 4
               (-> (transduce identity
                              (fingerprinters/fingerprinter (mi/instance :model/Field {:base_type :type/Number}))
                              values)
                   :global
                   :distinct-count)))))))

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

(deftest ^:parallel ^:mb/driver-tests fingerprints-in-db-test
  (mt/test-drivers (mt/normal-drivers)
    (testing "Fingerprints should actually get saved with the correct values"
      (testing "Text fingerprints"
        (is (=? {:global {:distinct-count 100
                          :nil%           0.0}
                 :type   {:type/Text {:percent-json   0.0
                                      :percent-url    0.0
                                      :percent-email  0.0
                                      :percent-state  0.0
                                      :average-length #(< 15 % 16)}}}
                (t2/select-one-fn :fingerprint :model/Field :id (mt/id :venues :name))))))))

(deftest ^:parallel ^:mb/driver-tests fingerprints-in-db-test-2
  (mt/test-drivers (mt/normal-drivers)
    (testing "Fingerprints should actually get saved with the correct values"
      (testing "date fingerprints"
        (is (=? {:global {:distinct-count (if (= driver/*driver* :mongo)
                                            383 ; mongo samples the last 500 rows only
                                            618)
                          :nil%           0.0}
                 :type   {:type/DateTime {:earliest #(str/starts-with? % "2013-01-03")
                                          :latest   #(str/starts-with? % "2015-12-29")}}}
                (t2/select-one-fn :fingerprint :model/Field :id (mt/id :checkins :date))))))))

(deftest ^:parallel ^:mb/driver-tests fingerprints-in-db-test-3
  (mt/test-drivers (mt/normal-drivers)
    (testing "Fingerprints should actually get saved with the correct values"
      (testing "number fingerprints"
        (is (=? {:global {:distinct-count 4
                          :nil%           0.0}
                 :type   {:type/Number {:min 1.0
                                        :q1  2.0
                                        :q3  2.0
                                        :max 4.0
                                        :sd  #(< 0.76 % 0.78)
                                        :avg #(< 2.02 % 2.04)}}}
                (t2/select-one-fn :fingerprint :model/Field :id (mt/id :venues :price))))))))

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

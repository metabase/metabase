(ns metabase.lib.temporal-bucket-test
  (:require
   #?@(:clj  ([metabase.test.util.i18n :as i18n.tu])
       :cljs ([metabase.test-runner.assert-exprs.approximately-equal]))
   [clojure.test :refer [are deftest is testing]]
   [medley.core :as m]
   [metabase.lib.core :as lib]
   [metabase.lib.temporal-bucket :as lib.temporal-bucket]
   [metabase.lib.test-metadata :as meta]
   [metabase.lib.test-util :as lib.tu]))

#?(:cljs (comment metabase.test-runner.assert-exprs.approximately-equal/keep-me))

(deftest ^:parallel describe-temporal-interval-test
  (doseq [unit [:day nil]]
    (testing unit
      (are [n expected] (= expected
                           (lib.temporal-bucket/describe-temporal-interval n unit))
        -2 "Previous 2 days"
        -1 "Yesterday"
        0  "Today"
        1  "Tomorrow"
        2  "Next 2 days")))
  (doseq [unit [:day nil]]
    (testing (str (pr-str unit) " including current")
      (are [n expected] (= expected
                           (lib.temporal-bucket/describe-temporal-interval n unit {:include-current true}))
        -2 "Previous 2 days or today"
        -1 "Today or yesterday"
        0  "Today"
        1  "Today or tomorrow"
        2  "Next 2 days or today")))
  (doseq [unit [:millisecond :second :minute :hour :week :month :quarter :year]
          :let [ustr (name unit)]]
    (testing unit
      (are [n expected] (= expected
                           (lib.temporal-bucket/describe-temporal-interval n unit {:include-current false}))
        -2 (str "Previous 2 " ustr "s")
        -1 (str "Previous " ustr)
        0  (str "This " ustr)
        1  (str "Next " ustr)
        2  (str "Next 2 " ustr "s"))))
  (doseq [unit [:millisecond :second :minute :hour :week :month :quarter :year]
          :let [ustr (name unit)]]
    (testing (str unit " including current")
      (are [n expected] (= expected
                           (lib.temporal-bucket/describe-temporal-interval n unit {:include-current true}))
        -2 (str "Previous 2 " ustr "s or this " ustr)
        -1 (str "Previous " ustr " or this " ustr)
        0  (str "This " ustr)
        1  (str "Next " ustr " or this " ustr)
        2  (str "Next 2 " ustr "s or this " ustr))))
  (testing "unknown unit"
    (are [n] (= "Unknown unit"
                (lib.temporal-bucket/describe-temporal-interval n :century))
      -2 -1 0 1 2)))

#?(:clj
   (deftest ^:synchronized describe-temporal-interval-plural-forms-test
     (i18n.tu/with-mock-i18n-bundles! {"cs" {:headers  {"Plural-Forms" "nplurals=3; plural=(n==1) ? 0 : (n>=2 && n<=4) ? 1 : 2;"}
                                             :messages {"Previous {0} month or this month"
                                                        ["Předchozí {0} měsíc nebo tento měsíc"
                                                         "Předchozí {0} měsíce nebo tento měsíc"
                                                         "Předchozích {0} měsíců nebo tento měsíc"]
                                                        "Next {0} day"
                                                        ["Následující {0} den"
                                                         "Následující {0} dny"
                                                         "Následujících {0} dní"]}}}
       (i18n.tu/with-user-locale "cs"
         (are [n unit opts expected] (= expected
                                        (lib.temporal-bucket/describe-temporal-interval n unit opts))
           -3  :month {:include-current true} "Předchozí 3 měsíce nebo tento měsíc"
           -12 :month {:include-current true} "Předchozích 12 měsíců nebo tento měsíc"
           2   :day   nil                     "Následující 2 dny"
           5   :day   nil                     "Následujících 5 dní")))))

(deftest ^:parallel describe-relative-datetime-test
  (doseq [unit [:day nil]]
    (testing unit
      (are [n expected] (= expected
                           (lib.temporal-bucket/describe-relative-datetime n unit))
        -2 "starting 2 days ago"
        -1 "starting 1 day ago"
        0  "starting now"
        1  "starting 1 day from now"
        2  "starting 2 days from now")))
  (testing "unknown unit"
    (are [n] (= "Unknown unit"
                (lib.temporal-bucket/describe-relative-datetime n :century))
      -2 -1 0 1 2)))

(deftest ^:parallel describe-temporal-unit-test
  (is (= ""
         (lib.temporal-bucket/describe-temporal-unit nil)))
  (is (= "Day of month"
         (lib.temporal-bucket/describe-temporal-unit :day-of-month)))
  (is (= "Day"
         (lib.temporal-bucket/describe-temporal-unit :day)
         (lib.temporal-bucket/describe-temporal-unit 1 :day)
         (lib.temporal-bucket/describe-temporal-unit -1 :day)))
  (is (= "Days"
         (lib.temporal-bucket/describe-temporal-unit 2 :day)))
  (is (= "Unknown unit"
         (lib.temporal-bucket/describe-temporal-unit :unknown-unit)
         (lib.temporal-bucket/describe-temporal-unit 2 :unknown-unit))))

(deftest ^:parallel available-temporal-buckets-test
  (let [column            {:description                nil
                           :lib/type                   :metadata/column
                           :database-is-auto-increment false
                           :fingerprint-version        5
                           :base-type                  :type/DateTimeWithLocalTZ
                           :semantic-type              :type/CreationTimestamp
                           :database-required          false
                           :table-id                   806
                           :name                       "CREATED_AT"
                           :coercion-strategy          nil
                           :lib/source                 :source/table-defaults
                           :lib/source-column-alias    "CREATED_AT"
                           :settings                   nil
                           :caveats                    nil
                           :nfc-path                   nil
                           :database-type              "TIMESTAMP WITH TIME ZONE"
                           :effective-type             :type/DateTimeWithLocalTZ
                           :fk-target-field-id         nil
                           :custom-position            0
                           :active                     true
                           :id                         3068
                           :parent-id                  nil
                           :points-of-interest         nil
                           :visibility-type            :normal
                           :lib/desired-column-alias   "CREATED_AT"
                           :display-name               "Created At"
                           :position                   7
                           :has-field-values           nil
                           :json-unfolding             false
                           :preview-display            true
                           :database-position          7
                           :fingerprint
                           {:global {:distinct-count 200, :nil% 0.0}}}
        expected-units    #{:minute :hour
                            :day :week :month :quarter :year
                            :minute-of-hour :hour-of-day
                            :day-of-week :day-of-month :day-of-year
                            :week-of-year :month-of-year :quarter-of-year}
        expected-defaults [{:lib/type :option/temporal-bucketing, :unit :month, :default true}]]
    (testing "missing fingerprint"
      (let [column  (dissoc column :fingerprint)
            options (lib.temporal-bucket/available-temporal-buckets-method nil -1 column)]
        (is (= expected-units
               (into #{} (map :unit) options)))
        (is (= expected-defaults
               (filter :default options)))))
    (testing "existing fingerprint"
      (doseq [[latest unit] {"2019-04-15T13:34:19.931Z" :month
                             "2017-04-15T13:34:19.931Z" :week
                             "2016-05-15T13:34:19.931Z" :day
                             "2016-04-27T13:34:19.931Z" :minute
                             nil                        :month
                             "garbage"                  :month}]
        (testing latest
          (let [bounds  {:earliest "2016-04-26T19:29:55.147Z"
                         :latest   latest}
                column  (assoc-in column [:fingerprint :type :type/DateTime] bounds)
                options (lib.temporal-bucket/available-temporal-buckets-method nil -1 column)]
            (is (= expected-units
                   (into #{} (map :unit) options)))
            (is (= (assoc-in expected-defaults [0 :unit] unit)
                   (filter :default options)))))))
    (testing "inherited-temporal-unit other than default disables a default bucket"
      (is (not-any? :default (lib.temporal-bucket/available-temporal-buckets-method
                              nil -1 (assoc column :inherited-temporal-unit :day)))))
    (testing "default inherited-temporal-unit does not disable a default bucket"
      (is (some :default (lib.temporal-bucket/available-temporal-buckets-method
                          nil -1 (assoc column :inherited-temporal-unit :default)))))))

(deftest ^:parallel temporal-bucketing-options-test
  (let [query (-> (lib/query meta/metadata-provider (meta/table-metadata :products))
                  (lib/with-fields [(meta/field-metadata :products :created-at)]))]
    (is (= [{:unit :minute}
            {:unit :hour}
            {:unit :day}
            {:unit :week}
            {:unit :month, :default true}
            {:unit :quarter}
            {:unit :year}
            {:unit :minute-of-hour}
            {:unit :hour-of-day}
            {:unit :day-of-week}
            {:unit :day-of-month}
            {:unit :day-of-year}
            {:unit :week-of-year}
            {:unit :month-of-year}
            {:unit :quarter-of-year}]
           (->> (lib/returned-columns query)
                first
                (lib/available-temporal-buckets query)
                (mapv #(select-keys % [:unit :default])))))))

(def ^:private query-with-temporal-expression
  (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
      (lib/expression "NY created at"
                      (lib/convert-timezone (meta/field-metadata :orders :created-at)
                                            "America/New_York" "UTC"))))

(deftest ^:parallel temporal-bucketing-options-expressions-test
  (testing "Temporal bucketing should be available for Date and DateTime-valued expressions"
    (is (=? [{:unit :minute}
             {:unit :hour}
             {:unit :day}
             {:unit :week}
             {:unit :month, :default true}
             {:unit :quarter}
             {:unit :year}
             {:unit :minute-of-hour}
             {:unit :hour-of-day}
             {:unit :day-of-week}
             {:unit :day-of-month}
             {:unit :day-of-year}
             {:unit :week-of-year}
             {:unit :month-of-year}
             {:unit :quarter-of-year}]
            (->> (lib/returned-columns query-with-temporal-expression)
                 (m/find-first (comp #{"NY created at"} :name))
                 (lib/available-temporal-buckets query-with-temporal-expression))))))

(deftest ^:parallel temporal-bucketing-get-and-set-expressions-test
  (let [expr           (m/find-first (comp #{"NY created at"} :name)
                                     (lib/returned-columns query-with-temporal-expression))
        query          (-> query-with-temporal-expression
                           (lib/aggregate (lib/count))
                           (lib/breakout (lib/with-temporal-bucket expr :week)))
        [breakout-ref] (lib/breakouts query)
        [breakout-col] (lib/returned-columns query)]
    (testing `lib/temporal-bucket
      (testing "on `:expression` refs"
        (is (=? {:lib/type :option/temporal-bucketing
                 :unit     :week}
                (lib/temporal-bucket breakout-ref))))
      (testing "on columns"
        (is (=? {:lib/type :option/temporal-bucketing
                 :unit     :week}
                (lib/temporal-bucket breakout-col)))))))

(deftest ^:parallel option-raw-temporal-bucket-test
  (let [option (m/find-first #(= (:unit %) :month)
                             (lib.temporal-bucket/available-temporal-buckets (lib.tu/venues-query) (meta/field-metadata :checkins :date)))]
    (is (=? {:lib/type :option/temporal-bucketing}
            option))
    (is (= :month
           (lib.temporal-bucket/raw-temporal-bucket option)))))

(deftest ^:parallel short-name-display-info-test
  (let [query (lib.tu/venues-query)]
    (is (= {"minute"          false
            "hour"            false
            "day"             false
            "week"            false
            "month"           false
            "quarter"         false
            "year"            false
            "minute-of-hour"  true
            "hour-of-day"     true
            "day-of-week"     true
            "day-of-month"    true
            "day-of-year"     true
            "week-of-year"    true
            "month-of-year"   true
            "quarter-of-year" true}
           (into {}
                 (comp (map #(lib/display-info query -1 %))
                       (map (juxt :short-name :is-temporal-extraction)))
                 (lib.temporal-bucket/available-temporal-buckets query (meta/field-metadata :products :created-at)))))))

(deftest ^:parallel source-card-temporal-extraction-test
  (let [query (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                  (lib/breakout (lib/with-temporal-bucket (meta/field-metadata :orders :created-at) :year)))]
    (is (=? {:display-name "Created At: Year"
             :is-temporal-extraction false}
            (->> (lib/breakouts query)
                 first
                 (lib/display-info query -1))))))

(deftest ^:parallel extraction-unit-strips-temporal-effective-type-in-next-stage-test
  (testing "after a stage breaks out by an extraction unit (e.g. :day-of-week), the column in the next stage
            must not advertise a temporal effective-type, so the FE doesn't propose nonsensical buckets/binning
            like \"Month\" on top of an integer (#48932)"
    (let [query (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                    (lib/breakout (lib/with-temporal-bucket (meta/field-metadata :orders :created-at) :day-of-week))
                    lib/append-stage)
          [created-at] (lib/visible-columns query 1)]
      (is (=? {:name           "CREATED_AT"
               :display-name   "Created At: Day of week"
               :effective-type :type/Integer}
              created-at)))))

(deftest ^:parallel with-temporal-bucket-on-untyped-ref-test
  (doseq [a-ref [[:field {:lib/uuid (str (random-uuid))} (meta/id :checkins :date)]
                 [:expression {:lib/uuid (str (random-uuid))} "expr"]]]
    (testing (pr-str (first a-ref))
      (testing "bucketing a ref with no type info should not add a nil :effective-type"
        (is (=? [(first a-ref)
                 {:temporal-unit               :day
                  :effective-type              (symbol "nil #_\"key is not present.\"")
                  :lib/original-effective-type (symbol "nil #_\"key is not present.\"")}
                 (last a-ref)]
                (lib/with-temporal-bucket a-ref :day))))
      (testing "an extraction unit still makes the ref an integer"
        (is (=? [(first a-ref)
                 {:temporal-unit               :month-of-year
                  :effective-type              :type/Integer
                  :lib/original-effective-type (symbol "nil #_\"key is not present.\"")}
                 (last a-ref)]
                (lib/with-temporal-bucket a-ref :month-of-year)))))))

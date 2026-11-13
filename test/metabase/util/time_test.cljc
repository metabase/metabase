(ns metabase.util.time-test
  (:require
   #?@(:cljs [["dayjs" :as dayjs]
              ["dayjs/plugin/customParseFormat" :as dayjs-customParseFormat]
              ["dayjs/plugin/timezone" :as dayjs-timezone]
              ["dayjs/plugin/utc" :as dayjs-utc]
              ;; Locale imports for locale-specific formatting/parsing tests
              ["dayjs/locale/fr"]
              ["dayjs/locale/de"]
              ["dayjs/locale/es"]]
       :clj  [[java-time.api :as t]])
   [clojure.test :refer [are deftest is testing]]
   [metabase.util.time :as shared.ut]
   [metabase.util.time.impl :as internal])
  #?(:clj (:import (java.util Locale))))

#?(:cljs
   ;; Initialize dayjs plugins for tests
   (do
     (dayjs/extend dayjs-utc)
     (dayjs/extend dayjs-customParseFormat)
     (dayjs/extend dayjs-timezone)))

(defn- from [time-str]
  #?(:cljs (dayjs time-str)
     :clj  (t/offset-date-time (t/local-date-time time-str) (t/zone-offset))))
(defn- from-zulu [time-str]
  #?(:cljs (.utc dayjs time-str)
     :clj  (t/offset-date-time time-str)))

(defn- from-local [time-str]
  #?(:cljs (dayjs time-str)
     :clj  (t/local-date-time time-str)))

(defn- from-local-date [time-str]
  #?(:cljs (dayjs time-str)
     :clj  (t/local-date time-str)))

(defn- from-local-time [time-str]
  #?(:cljs (dayjs time-str
                  #js ["HH:mm:ss.SSS"
                       "HH:mm:ss"
                       "HH:mm"])
     :clj  (t/local-time time-str)))

(defn- same?
  "True if these two datetimes are equivalent.
  JVM objects are [[=]] but Day.js values are not, so use the Day.js isSame method in CLJS."
  [t1 t2]
  #?(:cljs (.isSame ^dayjs t1 t2)
     :clj  (= t1 t2)))

(defn- same-instant?
  "The same point on the timeline of the universe, adjusting to the same time zone (UTC)."
  [t1 t2]
  #?(:cljs (.isSame ^dayjs t1 t2)
     :clj  (= (t/instant t1) (t/instant t2))))

(def test-epoch
  "For consistency of testing we use an arbitrary time as \"now\"."
  "2022-12-14T13:18:43")

(def ^:private time-config {:start-of-week :sunday})

(defn- format-unit
  ([value unit]
   (shared.ut/format-unit time-config value unit))
  ([value unit locale]
   (shared.ut/format-unit time-config value unit {:locale locale})))

(deftest string->timestamp-test
  (testing "numbers are parsed into datetimes based on the unit"
    (with-redefs [internal/now (fn [] (from test-epoch))]
      (are [exp-str input unit] (same? (from exp-str)
                                       (shared.ut/coerce-to-timestamp input (assoc time-config :unit unit)))
        "2022-12-14T13:00:00"  0 "minute-of-hour"
        "2022-12-14T13:12:00" 12 "minute-of-hour"
        "2022-12-14T13:59:00" 59 "minute-of-hour"

        "2022-12-14T00:00:00"  0 "hour-of-day"
        "2022-12-14T06:00:00"  6 "hour-of-day"
        "2022-12-14T12:00:00" 12 "hour-of-day"
        "2022-12-14T23:00:00" 23 "hour-of-day"

        ;; 2022-12-14 is a Wednesday (day 4, with a Sunday start)
        "2022-12-11T00:00:00" 1 "day-of-week"
        "2022-12-12T00:00:00" 2 "day-of-week"
        "2022-12-13T00:00:00" 3 "day-of-week"
        "2022-12-14T00:00:00" 4 "day-of-week"
        "2022-12-15T00:00:00" 5 "day-of-week"
        "2022-12-16T00:00:00" 6 "day-of-week"
        "2022-12-17T00:00:00" 7 "day-of-week"

        ;; day-of-year uses a specific (leap) year, 2016-01-01, for its reference.
        "2016-01-01T00:00:00"   1 "day-of-year"
        "2016-01-02T00:00:00"   2 "day-of-year"
        "2016-02-01T00:00:00"  32 "day-of-year"
        "2016-02-29T00:00:00"  60 "day-of-year"
        "2016-03-01T00:00:00"  61 "day-of-year"
        "2016-12-31T00:00:00" 366 "day-of-year"

        ;; day-of-month uses a specific 31-day month (2016-01), as its reference.
        "2016-01-01T00:00:00"   1 "day-of-month"
        "2016-01-02T00:00:00"   2 "day-of-month"
        "2016-01-31T00:00:00"  31 "day-of-month"

        ;; Week 1 is the first week that starts on or after Jan 1.
        ;; Weeks start on Sunday here, so 2022's week 1 starts on Sunday, Jan. 2.
        "2022-01-02T00:00:00"  1 "week-of-year"
        "2022-01-09T00:00:00"  2 "week-of-year"
        "2022-12-25T00:00:00" 52 "week-of-year"

        "2022-01-01T00:00:00"  1 "month-of-year"
        "2022-02-01T00:00:00"  2 "month-of-year"
        "2022-06-01T00:00:00"  6 "month-of-year"
        "2022-12-01T00:00:00" 12 "month-of-year"

        "2022-01-01T00:00:00" 1 "quarter-of-year"
        "2022-04-01T00:00:00" 2 "quarter-of-year"
        "2022-07-01T00:00:00" 3 "quarter-of-year"
        "2022-10-01T00:00:00" 4 "quarter-of-year"

        "2022-01-01T00:00:00" 2022 "year"
        "1954-01-01T00:00:00" 1954 "year"
        "2044-01-01T00:00:00" 2044 "year"))))

(deftest ^:parallel string->timestamp-test-2
  (testing "numbers with no unit are parsed as year numbers"
    (are [exp-str input] (same? (from-zulu exp-str) (shared.ut/coerce-to-timestamp input {}))
      "1950-01-01T00:00:00Z" 1950
      "2015-01-01T00:00:00Z" 2015)))

(deftest string->timestamp-test-3
  (testing "strings"
    (testing "with unit=day-of-week get parsed as eg. Mon"
      (with-redefs [internal/now (fn [] (from test-epoch))]
        (are [exp-str input] (same? (from exp-str)
                                    (shared.ut/coerce-to-timestamp input
                                                                   (assoc time-config :unit "day-of-week")))
          ;; 2022-12-14 (the test epoch) is a Wednesday.
          "2022-12-12T00:00:00" "Mon"
          "2022-12-13T00:00:00" "Tue"
          "2022-12-14T00:00:00" "Wed"
          "2022-12-15T00:00:00" "Thu"
          "2022-12-16T00:00:00" "Fri"
          "2022-12-17T00:00:00" "Sat"
          "2022-12-18T00:00:00" "Sun")))
    (testing "with unit != day-of-week"
      (testing "and a time offset are parsed in that offset"
        (are [exp-str input] (same-instant? (from-zulu exp-str) (shared.ut/coerce-to-timestamp input {}))
          "2022-12-14T13:37:00Z" "2022-12-14T13:37:00Z"
          "2022-12-14T09:37:00Z" "2022-12-14T13:37:00+04:00"
          "2022-12-14T17:07:00Z" "2022-12-14T13:37:00-03:30"))
      (testing "and no time offset are assumed to be UTC"
        (is (same? (from-zulu "2022-12-14T13:37:45Z")
                   (shared.ut/coerce-to-timestamp "2022-12-14T13:37:45" {})))))))

(deftest ^:parallel string->timestamp-test-4
  (testing "existing date-time values are simply returned"
    (are [value] (let [t (shared.ut/coerce-to-timestamp value)] (same? t (shared.ut/coerce-to-timestamp t)))
      "2022-12-12T00:00:00"
      "2022-12-12T00:00:00Z"
      1000)))

(deftest same-day-month-year-test
  (let [ref-date      (from "2022-12-19T08:12:45")  ; Base
        same-day      (from "2022-12-19T14:06:00")  ; Later that day
        same-month    (from "2022-12-02T06:44:18")  ; Earlier the same month
        same-year     (from "2022-06-14T06:44:18")  ; Earlier the same year
        previous-year (from "2021-12-19T08:12:45")] ; Exactly the same date/time - the year before!
    (testing "same-day?"
      (is (shared.ut/same-day? ref-date ref-date))
      (is (shared.ut/same-day? ref-date same-day))
      (is (shared.ut/same-day? same-day ref-date))
      (is (not (shared.ut/same-day? ref-date same-month)))
      (is (not (shared.ut/same-day? ref-date same-year)))
      (is (not (shared.ut/same-day? ref-date previous-year))))
    (testing "same-month?"
      (is (shared.ut/same-month? ref-date ref-date))
      (is (shared.ut/same-month? ref-date same-day))
      (is (shared.ut/same-month? same-day ref-date))
      (is (shared.ut/same-month? same-day same-month))
      (is (not (shared.ut/same-month? same-day same-year)))
      (is (not (shared.ut/same-month? same-day previous-year))))
    (testing "same-year?"
      (is (shared.ut/same-year? ref-date ref-date))
      (is (shared.ut/same-year? ref-date same-day))
      (is (shared.ut/same-year? same-day ref-date))
      (is (shared.ut/same-year? same-day same-month))
      (is (shared.ut/same-year? same-day same-year))
      (is (not (shared.ut/same-year? same-day previous-year))))))

(deftest to-range-test
  (doseq [[exp-from exp-to date unit]
          [["2022-01-01T00:00:00Z" "2022-12-31T23:59:59.999Z" "2022-08-19T00:00:00" "year"]
           ["2022-08-01T00:00:00Z" "2022-08-31T23:59:59.999Z" "2022-08-19T00:00:00" "month"] ; 31 days in August
           ["2022-02-01T00:00:00Z" "2022-02-28T23:59:59.999Z" "2022-02-19T00:00:00" "month"] ; 28 days in regular February
           ["2020-02-01T00:00:00Z" "2020-02-29T23:59:59.999Z" "2020-02-19T00:00:00" "month"] ; 29 days in leap-year February

           ;; Weeks are Sunday-Saturday
           ["2022-08-21T00:00:00Z" "2022-08-27T23:59:59.999Z" "2022-08-21T00:00:00" "week"]  ; Input is Sunday
           ["2022-08-21T00:00:00Z" "2022-08-27T23:59:59.999Z" "2022-08-24T00:00:00" "week"]  ; Input is Wednesday
           ["2022-08-21T00:00:00Z" "2022-08-27T23:59:59.999Z" "2022-08-27T00:00:00" "week"]  ; Input is Saturday
           ;; Week that crosses a month boundary.
           ["2022-08-28T00:00:00Z" "2022-09-03T23:59:59.999Z" "2022-08-29T00:00:00" "week"]
           ["2022-08-28T00:00:00Z" "2022-09-03T23:59:59.999Z" "2022-09-01T00:00:00" "week"]
           ;; Week that crosses a year boundary.
           ["2019-12-29T00:00:00Z" "2020-01-04T23:59:59.999Z" "2019-12-30T00:00:00" "week"]
           ["2019-12-29T00:00:00Z" "2020-01-04T23:59:59.999Z" "2020-01-02T00:00:00" "week"]]
          :let [[from to] (shared.ut/to-range (shared.ut/coerce-to-timestamp date nil)
                                              (assoc time-config
                                                     :unit unit
                                                     :locale #?(:cljs nil :clj (Locale/getDefault))))]]
    (is (same? (from-zulu exp-from) from) "start dates should be the same")
    (is (same? (from-zulu exp-to)   to)   "end dates should be the same")))

(deftest to-range-string-week-unit-respects-week-config-test
  (let [[from to] (shared.ut/to-range (shared.ut/coerce-to-timestamp "2022-08-24T00:00:00" nil)
                                      {:start-of-week :monday, :unit "week"})]
    (is (same? (from-zulu "2022-08-22T00:00:00Z") from))
    (is (same? (from-zulu "2022-08-28T23:59:59.999Z") to))))

(deftest quarter-to-range-does-not-require-week-config-test
  (let [[from to] (shared.ut/to-range (shared.ut/coerce-to-timestamp "2022-08-19T00:00:00" nil)
                                      {:unit :quarter})]
    (is (same? (from-zulu "2022-07-01T00:00:00Z") from))
    (is (same? (from-zulu "2022-09-30T23:59:59.999Z") to))))

(defn- time-from [s]
  #?(:cljs (dayjs s #js ["HH:mm:ss.SSS" "HH:mm:ss" "HH:mm"])
     :clj  (t/local-time s)))

(deftest coerce-to-time-test
  (testing "parsing time strings"
    (are [exp input] (same? (time-from exp) (shared.ut/coerce-to-time input))
      "09:26:45.123" "09:26:45.123"
      "09:26:45.000" "09:26:45"
      "09:26:00.000" "09:26"
      "19:26:00.000" "19:26"

      "09:26:45.123" "09:26:45.123+08:00"
      "09:26:45.000" "09:26:45+08:00"
      "09:26:00.000" "09:26+08:00"
      "19:26:00.000" "19:26+08:00"

      "09:26:45.123" "09:26:45.123-08:00"
      "09:26:45.000" "09:26:45-08:00"
      "09:26:00.000" "09:26-08:00"
      "19:26:00.000" "19:26-08:00"))
  (testing "Day.js and LocalTime values are simply returned"
    (let [t (time-from "09:29")]
      (is (= t (shared.ut/coerce-to-time t)))))
  (testing "numbers are treated as Unix timestamps"
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error)
                          #"Unknown input to coerce-to-time; expecting a string"
                          (shared.ut/coerce-to-time 12)))))

(deftest format-string-test
  (are [exp u] (= exp (format-unit "2023-02-08" u))
    "Wednesday" :day-of-week
    "Feb" :month-of-year
    "8" :day-of-month
    "39" :day-of-year
    "6" :week-of-year
    "Q1" :quarter-of-year
    "Feb 8, 2023" nil)
  (are [exp u] (= exp (format-unit "2023-02-08" u "fr"))
    "mercredi" :day-of-week
    "févr." :month-of-year
    "8" :day-of-month
    "39" :day-of-year
    "6" :week-of-year
    "Q1" :quarter-of-year
    "Feb 8, 2023" nil) ;; no locale for default formats

  (are [exp u] (= exp (format-unit (from-local-date "2023-02-08") u))
    "Wednesday" :day-of-week
    "Feb" :month-of-year
    "8" :day-of-month
    "39" :day-of-year
    "6" :week-of-year
    "Q1" :quarter-of-year
    "Feb 8, 2023" nil)
  (are [exp u] (= exp (format-unit (from-local-date "2023-02-08") u "fr"))
    "mercredi" :day-of-week
    "févr." :month-of-year
    "8" :day-of-month
    "39" :day-of-year
    "6" :week-of-year
    "Q1" :quarter-of-year
    "Feb 8, 2023" nil)
  (is (= "12:00 PM" (format-unit "12:00:00.000" nil)))
  (is (= "12:00 PM" (format-unit (from-local-time "12:00:00.000") nil)))
  (is (= "Oct 3, 2023, 1:30 PM" (format-unit "2023-10-03T13:30:00" nil)))
  (is (= "Oct 3, 2023, 1:30 PM" (format-unit (from-local "2023-10-03T13:30:00") nil)))
  (is (= "30" (format-unit "2023-10-03T13:30:00" :minute-of-hour)))
  (is (= "1 PM" (format-unit "2023-10-03T13:30:00" :hour-of-day)))
  (is (= "30" (format-unit 30 :minute-of-hour)))
  (is (= "1 PM" (format-unit 13 :hour-of-day)))
  (is (= "12 AM" (format-unit 0 :hour-of-day)))
  (is (= "1" (format-unit 1 :week-of-year)))
  (is (= "53" (format-unit 53 :week-of-year))))

(deftest ^:parallel week-of-year-numbering-test
  (testing "the locale does not change the number"
    (is (= "52" (shared.ut/format-unit {:start-of-week :monday} "2021-01-01" :week-of-year {:locale "de"}))))
  ;; Weeks are numbered by the day of year they start on, as the query processor buckets `:week-of-year`.
  ;; Early January dates in a week that started in December get the previous year's last week.
  (testing "weeks around the year boundary"
    (are [start-of-week date week]
         (= (str week) (shared.ut/format-unit {:start-of-week start-of-week} date :week-of-year))
      ;; Sunday starts, the default
      :sunday    "2018-12-30" 52
      :sunday    "2019-01-01" 52
      :sunday    "2019-12-28" 51
      :sunday    "2019-12-29" 52
      :sunday    "2020-01-04" 52
      :sunday    "2020-01-05" 1
      :sunday    "2020-12-31" 52
      :sunday    "2021-01-03" 1
      :sunday    "2023-01-01" 1
      ;; Monday starts
      :monday    "2018-12-31" 53
      :monday    "2019-01-01" 53
      :monday    "2019-12-29" 51
      :monday    "2019-12-30" 52
      :monday    "2020-01-05" 52
      :monday    "2020-01-06" 1
      :monday    "2021-01-03" 52
      :monday    "2021-01-04" 1
      :monday    "2023-01-01" 52
      ;; Mid-week starts
      :wednesday "2018-12-26" 52
      :wednesday "2019-01-01" 52
      :wednesday "2019-01-02" 1
      :thursday  "2020-01-01" 52
      :thursday  "2020-01-02" 1
      :friday    "2016-12-30" 53
      :friday    "2017-01-06" 1
      ;; Saturday starts
      :saturday  "2016-12-31" 53
      :saturday  "2019-12-28" 52
      :saturday  "2020-01-01" 52
      :saturday  "2020-01-04" 1
      :saturday  "2021-01-01" 52
      :saturday  "2021-01-02" 1)))

(defn- consecutive-dates
  "Each date from `start` until the day before `end`, as `[yyyy-MM-dd day-of-week]`, where Sunday is day 0."
  [start end]
  #?(:clj  (for [date (iterate #(.plusDays ^java.time.LocalDate % 1) (t/local-date start))
                 :while (.isBefore ^java.time.LocalDate date (t/local-date end))]
             [(str date) (mod (.getValue (.getDayOfWeek ^java.time.LocalDate date)) 7)])
     :cljs (for [date (iterate #(.add ^js % 1 "day") (dayjs start))
                 :while (.isBefore date (dayjs end))]
             [(.format date "YYYY-MM-DD") (.day date)])))

(def ^:private days-of-week [:sunday :monday :tuesday :wednesday :thursday :friday :saturday])

(deftest ^:parallel week-of-year-rules-test
  ;; States the numbering rules day by day instead of restating the formula, for every first day of the week.
  ;; 2015 through 2030 starts a year on every day of the week and includes leap years. The other ranges cross century
  ;; years: 1900 and 2100 are not leap years, while 2000 is.
  (doseq [[start end]                 [["2015-01-01" "2031-01-01"]
                                       ["1899-12-01" "1901-02-01"]
                                       ["1999-12-01" "2001-02-01"]
                                       ["2099-12-01" "2101-02-01"]]
          [start-index start-of-week] (map-indexed vector days-of-week)]
    (testing (str start " to " end ", " start-of-week)
      (let [week-of (fn [date] (parse-long (shared.ut/format-unit {:start-of-week start-of-week} date :week-of-year)))
            days    (for [[date day-of-week] (consecutive-dates start end)]
                      {:date        date
                       :day-of-week day-of-week
                       :week        (week-of date)})]
        (is (= []
               (for [[previous {:keys [date day-of-week week]}] (partition 2 1 days)
                     :let  [first-seven-days? (<= (compare date (str (subs date 0 4) "-01-07")) 0)
                            expected          (cond
                                                ;; A week keeps its number until the next one starts.
                                                (not= start-index day-of-week) (:week previous)
                                                ;; Week 1 is the first week that starts in the new year.
                                                first-seven-days?              1
                                                :else                          (inc (:week previous)))]
                     :when (not= expected week)]
                 [date week expected])))))))

(deftest week-of-year-number->timestamp-test
  (testing "every week round-trips, for every first day of the week"
    (is (= []
           (for [year          (range 2015 2031)
                 start-of-week days-of-week
                 :let          [config    {:start-of-week start-of-week}
                                ;; The week holding Dec 31 is the year's last.
                                last-week (parse-long (shared.ut/format-unit config (str year "-12-31") :week-of-year))]
                 week          (range 1 (inc last-week))
                 :let          [round-trip (with-redefs [internal/now (fn [] (from (str year "-06-15T12:00:00")))]
                                             (shared.ut/extract config
                                                                (shared.ut/coerce-to-timestamp
                                                                 week (assoc config :unit :week-of-year))
                                                                :week-of-year))]
                 :when         (not= week round-trip)]
             [year start-of-week week round-trip])))))

(deftest parse-unit-test
  (are [exp input unit-in unit-out locale-in locale-out]
       (= exp (-> (shared.ut/parse-unit input unit-in  locale-in)
                  (format-unit      unit-out locale-out)))
    "Wednesday" "Wed" :day-of-week-abbrev :day-of-week   "en" "en"
    "lundi"     "Mon" :day-of-week-abbrev :day-of-week   "en" "fr"
    "53"        "53"  :week-of-year       :week-of-year  "en" "en"
    "6"         "6"   :week-of-year       :week-of-year  "de" "de"

    "January"   "Jan" :month-of-year :month-of-year-full "en" "en"
    "janvier"   "Jan" :month-of-year :month-of-year-full "en" "fr"

    "1 PM"      "13"  :hour-of-day-24 :hour-of-day       "en" "en"
    "12 AM"     "0"   :hour-of-day-24 :hour-of-day       "en" "en"))

(deftest format-diff-test
  (are [exp a b] (= exp (shared.ut/format-diff a b))
    "Oct 3–5, 2023" "2023-10-03" "2023-10-05"
    "Sep 3 – Oct 5, 2023" "2023-09-03" "2023-10-05"
    "Oct 3, 2023, 10:20 AM – 4:30 PM" "2023-10-03T10:20" "2023-10-03T16:30"
    "Oct 3, 2023, 10:20 AM – 10:30 AM" "2023-10-03T10:20" "2023-10-03T10:30"
    "Oct 3, 2022, 10:20 AM – Oct 3, 2023, 10:30 AM" "2022-10-03T10:20" "2023-10-03T10:30"
    "Oct 3, 2022, 10:20 AM – Oct 3, 2023, 10:30 AM" "2022-10-03T10:20Z" "2023-10-03T10:30Z"
    "Oct 3, 2022, 10:20 AM – Oct 3, 2023, 10:30 AM" "2022-10-03T10:20-07:00" "2023-10-03T10:30-07:00"
    "Jan 1, 2022 – Dec 31, 2023" "2022-01-01" "2023-12-31"
    "Aug 1 – Dec 31, 2022" "2022-08-01" "2022-12-31"
    ;; I guess?
    "Oct 5, 2023" "2023-10-05" "2023-10-05"))

(deftest format-relative-date-range
  (with-redefs [internal/now (fn [] (from test-epoch))]
    (are [exp n unit include-current] (= exp (shared.ut/format-relative-date-range
                                              {:start-of-week :sunday}
                                              n unit nil nil
                                              {:include-current include-current}))
      "Jan 1 – Dec 31, 2022" 0 :year true
      "Jan 1 – Dec 31, 2022" 0 :year false

      "Jan 1, 2022 – Dec 31, 2023" 1 :year true
      "Jan 1 – Dec 31, 2023" 1 :year false
      "Jan 1, 2022 – Dec 31, 2026" 4 :year true
      "Jan 1, 2023 – Dec 31, 2026" 4 :year false

      "Jan 1, 2021 – Dec 31, 2022" -1 :year true
      "Jan 1 – Dec 31, 2021" -1 :year false
      "Jan 1, 2018 – Dec 31, 2022" -4 :year true
      "Jan 1, 2018 – Dec 31, 2021" -4 :year false

      "Dec 18–24, 2022" 1 :week false
      "Dec 11–24, 2022" 1 :week true
      "Dec 18, 2022 – Jan 14, 2023" 4 :week false
      "Dec 11, 2022 – Jan 14, 2023" 4 :week true

      "Dec 4–10, 2022" -1 :week false
      "Dec 4–17, 2022" -1 :week true
      "Nov 13 – Dec 10, 2022" -4 :week false
      "Nov 13 – Dec 17, 2022" -4 :week true

      "Jan 1–31, 2023" 1 :month false
      "Dec 1, 2022 – Jan 31, 2023" 1 :month true
      "Jan 1 – Apr 30, 2023" 4 :month false
      "Dec 1, 2022 – Apr 30, 2023" 4 :month true

      "Nov 1–30, 2022" -1 :month false
      "Nov 1 – Dec 31, 2022" -1 :month true
      "Aug 1 – Nov 30, 2022" -4 :month false
      "Aug 1 – Dec 31, 2022" -4 :month true

      "Dec 15, 2022" 1 :day false
      "Dec 14–15, 2022" 1 :day true
      "Dec 15–18, 2022" 4 :day false
      "Dec 14–18, 2022" 4 :day true

      "Dec 13, 2022" -1 :day false
      "Dec 13–14, 2022" -1 :day true
      "Dec 10–13, 2022" -4 :day false
      "Dec 10–14, 2022" -4 :day true

      "Dec 14, 2022, 2:00 PM – 2:59 PM" 1 :hour false
      "Dec 14, 2022, 1:00 PM – 2:59 PM" 1 :hour true
      "Dec 14, 2022, 2:00 PM – 5:59 PM" 4 :hour false
      "Dec 14, 2022, 1:00 PM – 5:59 PM" 4 :hour true

      "Dec 14, 2022, 12:00 PM – 12:59 PM" -1 :hour false
      "Dec 14, 2022, 12:00 PM – 1:59 PM" -1 :hour true
      "Dec 14, 2022, 9:00 AM – 12:59 PM" -4 :hour false
      "Dec 14, 2022, 9:00 AM – 1:59 PM" -4 :hour true

      "Dec 14, 2022, 1:19 PM" 1 :minute false
      "Dec 14, 2022, 1:18 PM – 1:19 PM" 1 :minute true
      "Dec 14, 2022, 1:19 PM – 1:22 PM" 4 :minute false
      "Dec 14, 2022, 1:18 PM – 1:22 PM" 4 :minute true

      "Dec 14, 2022, 1:17 PM" -1 :minute false
      "Dec 14, 2022, 1:17 PM – 1:18 PM" -1 :minute true
      "Dec 14, 2022, 1:14 PM – 1:17 PM" -4 :minute false
      "Dec 14, 2022, 1:14 PM – 1:18 PM" -4 :minute true)))

(deftest ^:parallel truncate-datetime-test
  (are [unit expected] (= expected
                          (shared.ut/truncate time-config "2024-02-02T12:02:12.345" unit))
    :millisecond "2024-02-02T12:02:12.345"
    :second      "2024-02-02T12:02:12"
    :minute      "2024-02-02T12:02"
    :hour        "2024-02-02T12:00"
    :day         "2024-02-02T00:00"
    :week        "2024-01-28T00:00"
    :month       "2024-02-01T00:00"
    :quarter     "2024-01-01T00:00"
    :year        "2024-01-01T00:00"))

(deftest ^:parallel truncate-string-week-unit-respects-week-config-test
  (is (= "2024-01-29T00:00"
         (shared.ut/truncate {:start-of-week :monday} "2024-02-02T12:02:12.345" "week"))))

(deftest ^:parallel truncate-date-test
  (are [unit expected] (= expected
                          (shared.ut/truncate time-config "2024-02-02" unit))
    :day         "2024-02-02"
    :week        "2024-01-28"
    :month       "2024-02-01"
    :quarter     "2024-01-01"
    :year        "2024-01-01"))

(deftest ^:parallel truncate-time-test
  (are [unit expected] (= expected
                          (shared.ut/truncate time-config "12:02:12.345" unit))
    :millisecond "12:02:12.345"
    :second      "12:02:12"
    :minute      "12:02"
    :hour        "12:00"))

(deftest ^:parallel unit-diff-datetime-test
  (are [unit expected] (= expected
                          (shared.ut/unit-diff unit "2024-01-01T00:00:00.000" "2024-02-02T12:02:12.345"))
    :millisecond 2808132345
    :second      2808132
    :minute      46802
    :hour        780
    :day         32
    :week        4
    :month       1
    :quarter     0
    :year        0))

(deftest ^:parallel unit-diff-date-test
  (are [unit expected] (= expected
                          (shared.ut/unit-diff unit "2024-01-01" "2024-02-02"))
    :day         32
    :week        4
    :month       1
    :quarter     0
    :year        0))

(deftest ^:parallel unit-diff-time-test
  (are [unit expected] (= expected
                          (shared.ut/unit-diff unit "00:00:00.000" "12:02:12.345"))
    :millisecond 43332345
    :second      43332
    :minute      722
    :hour        12))

(deftest ^:parallel add-datetime-test
  (are [unit expected] (= expected
                          (shared.ut/add "2024-01-01T00:00:00.000" unit 2))
    :millisecond "2024-01-01T00:00:00.002"
    :second      "2024-01-01T00:00:02"
    :minute      "2024-01-01T00:02"
    :hour        "2024-01-01T02:00"
    :day         "2024-01-03T00:00"
    :week        "2024-01-15T00:00"
    :month       "2024-03-01T00:00"
    :quarter     "2024-07-01T00:00"
    :year        "2026-01-01T00:00"))

(deftest ^:parallel add-date-test
  (are [unit expected] (= expected
                          (shared.ut/add "2024-01-01" unit 2))
    :day         "2024-01-03"
    :week        "2024-01-15"
    :month       "2024-03-01"
    :quarter     "2024-07-01"
    :year        "2026-01-01"))

(deftest ^:parallel add-time-test
  (are [unit expected] (= expected
                          (shared.ut/add "00:00:00.000" unit 2))
    :millisecond "00:00:00.002"
    :second      "00:00:02"
    :minute      "00:02"
    :hour        "02:00"))

(deftest ^:parallel zulu-add-datetime-test
  #?(:cljs (.tz.setDefault dayjs "Europe/Helsinki"))
  (testing "Datetime addition in string format works (#53724)"
    (try
      (doseq [datetime-fmt ["2024-01-01T00:00:00.000Z" "2024-01-01T00:00:00Z" "2024-01-01T00:00Z"]]
        (are [unit expected] (= (str expected #?(:clj "[UTC]"))
                                (shared.ut/add datetime-fmt unit 2))
          :millisecond "2024-01-01T00:00:00.002Z"
          :second      "2024-01-01T00:00:02Z"
          :minute      "2024-01-01T00:02Z"
          :hour        "2024-01-01T02:00Z"
          :day         "2024-01-03T00:00Z"
          :week        "2024-01-15T00:00Z"
          :month       "2024-03-01T00:00Z"
          :quarter     "2024-07-01T00:00Z"
          :year        "2026-01-01T00:00Z"))
      (finally
        #?(:cljs (.tz.setDefault dayjs))))))

(deftest ^:parallel zulu-add-time-test
  (testing "Time addition in string format works (#53724)"
    #?(:cljs (.tz.setDefault dayjs "Europe/Helsinki"))
    (try
      (doseq [time-fmt ["00:00:00.000Z" "00:00:00Z" "00:00Z"]]
        (are [unit expected] (= expected
                                (shared.ut/add time-fmt unit 2))
          :millisecond "00:00:00.002Z"
          :second      "00:00:02Z"
          :minute      "00:02Z"
          :hour        "02:00Z"))
      (finally
        #?(:cljs (.tz.setDefault dayjs))))))

(deftest ^:parallel extract-test
  (let [t (shared.ut/local-date-time 2024 12 06 10 20 30 500)]
    (are [unit expected] (= expected (shared.ut/extract time-config t unit))
      :second-of-minute 30
      :minute-of-hour   20
      :day-of-week      6
      :day-of-week-iso  5
      :day-of-month     6
      :day-of-year      341
      :week-of-year     48
      :month-of-year    12
      :quarter-of-year  4
      :year             2024)))

(deftest ^:parallel local-date-test
  (are [exp-str act] (same? (from-local-date exp-str) act)
    "2024-11-01" (shared.ut/local-date 2024 11 1)
    "2000-02-29" (shared.ut/local-date 2000 2 29)
    "2037-12-31" (shared.ut/local-date 2037 12 31)))

(deftest ^:parallel local-time-test
  (are [exp-str act] (same? (from-local-time exp-str) act)
    "12:34:00"     (shared.ut/local-time 12 34)
    "12:34:56"     (shared.ut/local-time 12 34 56)
    "12:34:56.789" (shared.ut/local-time 12 34 56 789)))

(deftest ^:parallel local-date-time-test
  (let [nov4 (shared.ut/local-date 2024 11 4)]
    (are [exp-str act] (same? (from-local exp-str) act)
      ;; Local date + local time
      "2024-11-04T12:34:00"     (shared.ut/local-date-time nov4 (shared.ut/local-time 12 34))
      "2024-11-04T12:34:56"     (shared.ut/local-date-time nov4 (shared.ut/local-time 12 34 56))
      "2024-11-04T12:34:56.789" (shared.ut/local-date-time nov4 (shared.ut/local-time 12 34 56 789))
      ;; Literal values
      "2024-11-04T12:34:00"     (shared.ut/local-date-time 2024 11 4 12 34)
      "2024-11-04T12:34:56"     (shared.ut/local-date-time 2024 11 4 12 34 56)
      "2024-11-04T12:34:56.789" (shared.ut/local-date-time 2024 11 4 12 34 56 789))))

(deftest ^:parallel format-for-base-type-test
  (are [exp-str t base-type] (= exp-str (shared.ut/format-for-base-type t base-type))
    "10:20:30.500"            (shared.ut/local-time 10 20 30 500)                :type/Time
    "2020-04-18"              (shared.ut/local-date 2020 4 18)                   :type/Date
    "2020-04-18"              (shared.ut/local-date-time 2020 4 18 0 0 0)        :type/Date
    "2020-04-18T15:25:18.500" (shared.ut/local-date-time 2020 4 18 15 25 18 500) :type/DateTime))

#?(:cljs
   (deftest ^:parallel dayjs-utc->local-date-test
     (testing "converts a dayjs UTC value to a JS Date preserving time values"
       (let [utc-dayjs (.utc dayjs "2024-11-28T10:20:30.123")
             result    (shared.ut/dayjs-utc->local-date utc-dayjs)]
         (is (instance? js/Date result))
         ;; The JS Date should have the same year/month/day/hour/minute/second/millisecond
         ;; as the original UTC dayjs, but interpreted in local time
         (is (= 2024 (.getFullYear result)))
         (is (= 10 (.getMonth result)))  ;; JS months are 0-indexed, so November = 10
         (is (= 28 (.getDate result)))
         (is (= 10 (.getHours result)))
         (is (= 20 (.getMinutes result)))
         (is (= 30 (.getSeconds result)))
         (is (= 123 (.getMilliseconds result)))))
     (testing "returns nil for invalid dayjs values"
       (is (nil? (shared.ut/dayjs-utc->local-date (dayjs "invalid-date"))))
       (is (nil? (shared.ut/dayjs-utc->local-date nil))))))

(ns metabase.util.js-joda-test
  "Tests of what ClojureScript uses in place of `java.time`: the constructor functions of [[java-time.api]], which is
  a shim on js-joda there, and the time zone rules, the equality and the printing that
  [[metabase.util.js-joda]] gives js-joda. The JVM run shows what `java.time` does, and the ClojureScript run shows
  that js-joda, set up this way, does the same."
  (:require
   [clojure.test :refer [deftest is testing]]
   [java-time.api :as t]
   ;; on the JVM, this namespace also has the printing of a temporal value
   [metabase.util.date-2 :as u.date]))

(deftest ^:parallel constructors-test
  (testing "a value of another class is converted, and a value of the class is returned as it is"
    (let [zoned  (u.date/parse "2024-07-10T14:30:15.5-04:00[America/New_York]")
          offset (t/offset-date-time "2024-07-10T14:30:15.5-04:00")
          local  (t/local-date-time "2024-07-10T14:30:15.5")]
      (doseq [[description expected actual]
              [["the date of a date and time" "2024-07-10" (t/local-date local)]
               ["the date of a date and time with an offset" "2024-07-10" (t/local-date offset)]
               ["the date of a date and time in a zone" "2024-07-10" (t/local-date zoned)]
               ["a date" "2024-07-10" (t/local-date (t/local-date "2024-07-10"))]
               ["the time of a date and time" "14:30:15.500" (t/local-time local)]
               ["the time of a date and time with an offset" "14:30:15.500" (t/local-time offset)]
               ["the time of a date and time in a zone" "14:30:15.500" (t/local-time zoned)]
               ["the time of a time with an offset" "14:30" (t/local-time (t/offset-time "14:30+02:00"))]
               ["an hour of the day" "00:00" (t/local-time 0)]
               ["an hour of the day" "14:00" (t/local-time 14)]
               ["the date and time of a date and time with an offset" "2024-07-10T14:30:15.500" (t/local-date-time offset)]
               ["the date and time of a date and time in a zone" "2024-07-10T14:30:15.500" (t/local-date-time zoned)]
               ["a date at a time" "2024-07-10T00:00" (t/local-date-time (t/local-date "2024-07-10") (t/local-time 0))]
               ["the time and the offset of a date and time with an offset" "14:30:15.500-04:00" (t/offset-time offset)]
               ["the time and the offset of a date and time in a zone" "14:30:15.500-04:00" (t/offset-time zoned)]
               ["a time at an offset" "14:30Z" (t/offset-time (t/local-time "14:30") (t/zone-offset 0))]
               ["the offset of a date and time in a zone" "2024-07-10T14:30:15.500-04:00" (t/offset-date-time zoned)]
               ["a date and time with an offset" "2024-07-10T14:30:15.500-04:00" (t/offset-date-time offset)]
               ["a date and time in the zone with an ID" "2024-07-10T14:30:15.500-04:00" (t/offset-date-time local "America/New_York")]
               ["a date and time in UTC" "2024-07-10T14:30:15.500Z" (t/offset-date-time local "UTC")]
               ["a date and time in a zone" "2024-07-10T14:30:15.500+05:30[Asia/Kolkata]" (t/zoned-date-time local (t/zone-id "Asia/Kolkata"))]
               ["a date at a time in a zone" "2024-01-10T00:00-05:00[America/New_York]" (t/zoned-date-time (t/local-date "2024-01-10") (t/local-time 0) (t/zone-id "America/New_York"))]
               ["a moment in a zone" "2020-06-17T08:00-04:00[America/New_York]" (t/zoned-date-time (t/instant "2020-06-17T12:00:00Z") (t/zone-id "America/New_York"))]
               ["a moment in UTC" "2020-06-17T12:00Z[UTC]" (t/zoned-date-time (t/instant "2020-06-17T12:00:00Z") (t/zone-id "UTC"))]
               ["an offset of no hours" "Z" (t/zone-offset 0)]
               ["an offset of hours" "-08:00" (t/zone-offset -8)]
               ["a zone" "America/New_York" (t/zone-id "America/New_York")]
               ["the zone of an offset" "+05:30" (t/zone-id "+05:30")]]]
        (testing description
          (is (= expected
                 (str actual)))))))
  (testing "there is no zone with an ID that is not one"
    (is (thrown? #?(:clj Exception :cljs :default) (t/zone-id "Nope/Zone")))
    (is (thrown? #?(:clj Exception :cljs :default) (t/zone-id ""))))
  (testing "SYSTEM is not the ID of a zone: the zone of the machine has no ID of its own"
    (is (thrown? #?(:clj Exception :cljs :default) (t/zone-id "SYSTEM")))))

(deftest ^:parallel values-test
  (let [values (fn []
                 [(t/local-date "2024-07-10")
                  (t/local-time "14:30")
                  (t/local-date-time "2024-07-10T14:30")
                  (t/offset-time "14:30+02:00")
                  (t/offset-date-time "2024-07-10T14:30-04:00")
                  (u.date/parse "2024-07-10T14:30-04:00[America/New_York]")
                  (t/instant "2024-07-10T18:30:00Z")])]
    (testing "two values made from the same text are equal, and have the same hash"
      (is (= (values) (values)))
      (is (= (mapv hash (values)) (mapv hash (values))))
      (is (= 1 (count (into #{} [(t/local-date "2024-07-10") (t/local-date "2024-07-10")])))))
    (testing "values of different classes, or with other fields, are not equal"
      (is (= (count (values)) (count (set (values)))))
      (is (not= (t/local-date "2024-07-10") (t/local-date "2024-07-11")))
      (is (not= (t/local-date "2024-07-10") "2024-07-10"))
      (is (not= (t/local-date "2024-07-10") nil))
      (testing "the same moment with another offset"
        (is (not= (t/offset-date-time "2024-07-10T14:30-04:00") (t/offset-date-time "2024-07-10T18:30Z")))))
    (testing "a value prints as a `#t` literal"
      (is (= ["#t \"2024-07-10\""
              "#t \"14:30\""
              "#t \"2024-07-10T14:30\""
              "#t \"14:30+02:00\""
              "#t \"2024-07-10T14:30-04:00\""
              "#t \"2024-07-10T14:30-04:00[America/New_York]\""
              "#t \"2024-07-10T18:30:00Z\""]
             (mapv pr-str (values))))
      (is (= "[:= #t \"2024-07-10\"]"
             (pr-str [:= (t/local-date "2024-07-10")]))))))

(deftest ^:parallel zone-rules-test
  (testing "the offset of a zone at a local date and time"
    (doseq [[[zone local] expected]
            {;; winter and summer
             ["America/New_York" "2024-01-15T12:00"]       "2024-01-15T12:00-05:00"
             ["America/New_York" "2024-07-15T12:00"]       "2024-07-15T12:00-04:00"
             ;; the southern hemisphere has its summer in January
             ["Australia/Sydney" "2024-01-15T12:00"]       "2024-01-15T12:00+11:00"
             ["Australia/Sydney" "2024-07-15T12:00"]       "2024-07-15T12:00+10:00"
             ;; an offset that is not a whole hour, and a change of half an hour
             ["Asia/Kolkata" "2024-07-15T12:00"]           "2024-07-15T12:00+05:30"
             ["Asia/Kathmandu" "1985-12-31T23:59:59"]      "1985-12-31T23:59:59+05:30"
             ["Australia/Lord_Howe" "2024-07-15T12:00"]    "2024-07-15T12:00+10:30"
             ;; a zone that is a fixed offset, and a zone that is another name for a zone
             ["Etc/GMT+5" "2024-07-15T12:00"]              "2024-07-15T12:00-05:00"
             ["US/Pacific" "2024-07-15T12:00"]             "2024-07-15T12:00-07:00"
             ["UTC" "2024-07-15T12:00"]                    "2024-07-15T12:00Z"
             ;; local mean time, before the zone had a standard time, has seconds in its offset
             ["America/New_York" "1800-01-01T00:00"]       "1800-01-01T00:00-04:56:02"
             ["Africa/Monrovia" "1972-01-06T23:59:59"]     "1972-01-06T23:59:59-00:44:30"
             ;; war time
             ["America/New_York" "1942-06-01T00:00"]       "1942-06-01T00:00-04:00"}]
      (testing (pr-str [zone local])
        (is (= expected
               (str (t/offset-date-time (t/local-date-time local) zone)))))))
  (testing "a local date and time in the hour that the clocks skip moves forward by that hour"
    (doseq [[[zone local] expected]
            {["America/New_York" "2024-03-10T01:59:59"]    "2024-03-10T01:59:59-05:00"
             ["America/New_York" "2024-03-10T02:00"]       "2024-03-10T03:00-04:00"
             ["America/New_York" "2024-03-10T02:30"]       "2024-03-10T03:30-04:00"
             ["America/New_York" "2024-03-10T03:00"]       "2024-03-10T03:00-04:00"
             ["Europe/Berlin" "2024-03-31T02:30"]          "2024-03-31T03:30+02:00"
             ;; the gap is half an hour
             ["Australia/Lord_Howe" "2024-10-06T02:15"]    "2024-10-06T02:45+11:00"
             ;; the day that Samoa skipped to move across the date line
             ["Pacific/Apia" "2011-12-30T12:00"]           "2011-12-31T12:00+14:00"}]
      (testing (pr-str [zone local])
        (is (= expected
               (str (t/offset-date-time (t/local-date-time local) zone)))))))
  (testing "a local date and time in the hour that the clocks repeat gets the earlier offset"
    (doseq [[[zone local] expected]
            {["America/New_York" "2024-11-03T00:59:59"]    "2024-11-03T00:59:59-04:00"
             ["America/New_York" "2024-11-03T01:00"]       "2024-11-03T01:00-04:00"
             ["America/New_York" "2024-11-03T01:30"]       "2024-11-03T01:30-04:00"
             ["America/New_York" "2024-11-03T02:00"]       "2024-11-03T02:00-05:00"
             ["Europe/Berlin" "2024-10-27T02:30"]          "2024-10-27T02:30+02:00"
             ["Australia/Sydney" "2024-04-07T02:30"]       "2024-04-07T02:30+11:00"}]
      (testing (pr-str [zone local])
        (is (= expected
               (str (t/offset-date-time (t/local-date-time local) zone)))))))
  (testing "the local date and time of a moment in a zone"
    (doseq [[[zone instant] expected]
            {["America/New_York" "2024-03-10T06:59:59Z"]   "2024-03-10T01:59:59-05:00[America/New_York]"
             ["America/New_York" "2024-03-10T07:00:00Z"]   "2024-03-10T03:00-04:00[America/New_York]"
             ["America/New_York" "2024-11-03T05:30:00Z"]   "2024-11-03T01:30-04:00[America/New_York]"
             ["America/New_York" "2024-11-03T06:30:00Z"]   "2024-11-03T01:30-05:00[America/New_York]"
             ["Asia/Kolkata" "2024-12-31T23:59:59Z"]       "2025-01-01T05:29:59+05:30[Asia/Kolkata]"
             ["Pacific/Apia" "2011-12-30T09:59:59Z"]       "2011-12-29T23:59:59-10:00[Pacific/Apia]"
             ["Pacific/Apia" "2011-12-30T10:00:00Z"]       "2011-12-31T00:00+14:00[Pacific/Apia]"}]
      (testing (pr-str [zone instant])
        (is (= expected
               (str (t/zoned-date-time (t/instant instant) (t/zone-id zone)))))))))

(deftest ^:parallel zone-rules-known-differences-test
  (testing "a time with a zone and no date gets the standard offset of the zone"
    (testing "control: both platforms give New York and Dublin the same one"
      (is (= "14:30-05:00"
             (str (u.date/parse "14:30[America/New_York]"))))
      (is (= "14:30Z"
             (str (u.date/parse "14:30[Europe/Dublin]")))))
    (testing (str "the JDK's rules give Namibia a standard offset of +01:00, though it has kept +02:00 all year since"
                  " 2017. ClojureScript takes the least offset of the year, which is +02:00")
      (is (= #?(:clj "14:30+01:00" :cljs "14:30+02:00")
             (str (u.date/parse "14:30[Africa/Windhoek]"))))))
  (testing "the SystemV zones with daylight saving time have it by a rule with no first year"
    (let [offset-date-time (fn [local]
                             (str (t/offset-date-time (t/local-date-time local) "SystemV/CST6CDT")))]
      (testing "control: both platforms apply the rule in 1902"
        (is (= "1902-01-15T12:00-06:00"
               (offset-date-time "1902-01-15T12:00")))
        (is (= "1902-07-01T12:00-05:00"
               (offset-date-time "1902-07-01T12:00"))))
      (testing "the JDK applies the rule from 1900, and `Intl` from 1902"
        (is (= #?(:clj "1900-07-01T12:00-05:00" :cljs "1900-07-01T12:00-06:00")
               (offset-date-time "1900-07-01T12:00")))))))

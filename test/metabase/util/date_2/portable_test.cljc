(ns metabase.util.date-2.portable-test
  "Tests of the functions of [[metabase.util.date-2]] that both platforms have: the JVM, on `java.time`, and
  ClojureScript, on js-joda. The JVM run shows what the JVM does, and the ClojureScript run shows that its shim does
  the same."
  (:require
   #?(:cljs ["@js-joda/core" :refer [LocalDate LocalDateTime LocalTime OffsetDateTime OffsetTime ZonedDateTime]])
   [clojure.test :refer [deftest is testing]]
   [java-time.api :as t]
   [metabase.util.date-2 :as u.date])
  #?(:clj
     (:import
      (java.time LocalDate LocalDateTime LocalTime OffsetDateTime OffsetTime ZonedDateTime))))

(defn- described
  "The class of the temporal value `temporal`, as a symbol, and its text."
  [temporal]
  (when temporal
    [(condp instance? temporal
       LocalDate      'LocalDate
       LocalTime      'LocalTime
       LocalDateTime  'LocalDateTime
       OffsetTime     'OffsetTime
       OffsetDateTime 'OffsetDateTime
       ZonedDateTime  'ZonedDateTime)
     (str temporal)]))

(defn- parsed
  "What [[u.date/parse]] gives for `args`, [[described]], or `:error` when it throws."
  [& args]
  (try
    (described (apply u.date/parse args))
    (catch #?(:clj Throwable :cljs :default) _
      :error)))

(deftest ^:parallel parse-test
  (testing "the class of the result is the one that the text has the parts for"
    (doseq [[s expected]
            {"2024-03-10"                                 '[LocalDate "2024-03-10"]
             "14:30"                                      '[LocalTime "14:30"]
             "14:30:15"                                   '[LocalTime "14:30:15"]
             "14:30:15.5"                                 '[LocalTime "14:30:15.500"]
             "14:30:15.123456"                            '[LocalTime "14:30:15.123456"]
             "2024-03-10T14:30"                           '[LocalDateTime "2024-03-10T14:30"]
             "2024-03-10T14:30:15"                        '[LocalDateTime "2024-03-10T14:30:15"]
             "2024-03-10T14:30:15.123"                    '[LocalDateTime "2024-03-10T14:30:15.123"]
             "2024-03-10T14:30:15.123456789"              '[LocalDateTime "2024-03-10T14:30:15.123456789"]
             "2024-03-10T00:00:00.000"                    '[LocalDateTime "2024-03-10T00:00"]
             "14:30+05:00"                                '[OffsetTime "14:30+05:00"]
             "14:30:15-0800"                              '[OffsetTime "14:30:15-08:00"]
             "14:30Z"                                     '[OffsetTime "14:30Z"]
             "14:30:15+00:00"                             '[OffsetTime "14:30:15Z"]
             "2024-03-10T14:30:15-05:00"                  '[OffsetDateTime "2024-03-10T14:30:15-05:00"]
             "2024-03-10T14:30:15.123+05:30"              '[OffsetDateTime "2024-03-10T14:30:15.123+05:30"]
             "2024-03-10T14:30:15+18:00"                  '[OffsetDateTime "2024-03-10T14:30:15+18:00"]
             "2024-03-10T14:30:15+05:00:30"               '[OffsetDateTime "2024-03-10T14:30:15+05:00:30"]
             "2024-03-10+02:00"                           '[OffsetDateTime "2024-03-10T00:00+02:00"]
             "2024-03-10T14:30:15[America/New_York]"      '[ZonedDateTime "2024-03-10T14:30:15-04:00[America/New_York]"]
             "2024-01-10T14:30:15-05:00[America/New_York]" '[ZonedDateTime "2024-01-10T14:30:15-05:00[America/New_York]"]
             "2024-01-10[America/New_York]"               '[ZonedDateTime "2024-01-10T00:00-05:00[America/New_York]"]}]
      (testing (pr-str s)
        (is (= expected
               (parsed s))))))
  (testing "a time with the offset of UTC, however it is written, is a time in the zone UTC"
    (doseq [[s expected]
            {"2024-03-10T14:30:15Z"         '[ZonedDateTime "2024-03-10T14:30:15Z[UTC]"]
             "2024-03-10T14:30:15.000Z"     '[ZonedDateTime "2024-03-10T14:30:15Z[UTC]"]
             "2024-03-10T14:30:15.12Z"      '[ZonedDateTime "2024-03-10T14:30:15.120Z[UTC]"]
             ;; too long for the fast path for ISO-8601 instants
             "2024-03-10T14:30:15.00000Z"   '[ZonedDateTime "2024-03-10T14:30:15Z[UTC]"]
             "2024-03-10T14:30Z"            '[ZonedDateTime "2024-03-10T14:30Z[UTC]"]
             "2024-03-10T14:30:15+00:00"    '[ZonedDateTime "2024-03-10T14:30:15Z[UTC]"]
             "2024-03-10T14:30:15-00:00"    '[ZonedDateTime "2024-03-10T14:30:15Z[UTC]"]
             "2024-03-10T14:30:15+0000"     '[ZonedDateTime "2024-03-10T14:30:15Z[UTC]"]
             "2024-03-10T14:30:15+00"       '[ZonedDateTime "2024-03-10T14:30:15Z[UTC]"]
             "2024-03-10Z"                  '[ZonedDateTime "2024-03-10T00:00Z[UTC]"]}]
      (testing (pr-str s)
        (is (= expected
               (parsed s))))))
  (testing "parts can be left out, a space can stand for the T, and the letters can be in lower case"
    (doseq [[s expected]
            {"2024"                    '[LocalDate "2024-01-01"]
             "2024-03"                 '[LocalDate "2024-03-01"]
             "14"                      '[LocalTime "14:00"]
             "T14:30"                  '[LocalTime "14:30"]
             " 14:30"                  '[LocalTime "14:30"]
             "2024-03-10T"             '[LocalDate "2024-03-10"]
             "2024-03-10 "             '[LocalDate "2024-03-10"]
             "2024-03-10T14"           '[LocalDateTime "2024-03-10T14:00"]
             "2024-03-10 14:30:15"     '[LocalDateTime "2024-03-10T14:30:15"]
             "2024-03-10t14:30:15"     '[LocalDateTime "2024-03-10T14:30:15"]
             "2024-03-10T14:30:15."    '[LocalDateTime "2024-03-10T14:30:15"]
             "2024-03-10t14:30:15z"    '[ZonedDateTime "2024-03-10T14:30:15Z[UTC]"]
             "2024-03-10 14:30:15 +05:00" '[OffsetDateTime "2024-03-10T14:30:15+05:00"]
             "2024+05:00"              '[OffsetDateTime "2024-01-01T00:00+05:00"]}]
      (testing (pr-str s)
        (is (= expected
               (parsed s))))))
  (testing "an offset can be hours and minutes with no colon, or hours alone"
    (doseq [[s expected]
            {"2024-03-10T14:30:15+0530" '[OffsetDateTime "2024-03-10T14:30:15+05:30"]
             "2024-03-10T14:30+0530"    '[OffsetDateTime "2024-03-10T14:30+05:30"]
             "2024-03-10T14:30:15+05"   '[OffsetDateTime "2024-03-10T14:30:15+05:00"]
             "2024-03-10T14+05"         '[OffsetDateTime "2024-03-10T14:00+05:00"]
             "2024-03-10T14-05"         '[OffsetDateTime "2024-03-10T14:00-05:00"]
             "2024-03-10-05"            '[OffsetDateTime "2024-03-10T00:00-05:00"]
             "14+05"                    '[OffsetTime "14:00+05:00"]
             "14+05[America/New_York]"  '[OffsetTime "14:00+05:00"]}]
      (testing (pr-str s)
        (is (= expected
               (parsed s))))))
  (testing "a field that is out of range by a little is brought into range, as the JVM does"
    (doseq [[s expected]
            {"2023-02-29"          '[LocalDate "2023-02-28"]
             "2024-02-30"          '[LocalDate "2024-02-29"]
             "24:00"               '[LocalTime "00:00"]
             "2024-03-10T24:00:00" '[LocalDateTime "2024-03-11T00:00"]}]
      (testing (pr-str s)
        (is (= expected
               (parsed s))))))
  (testing "a year can have a sign: a minus always, and a plus only with more than four digits"
    (doseq [[s expected]
            {"-2024-03-10"  '[LocalDate "-2024-03-10"]
             "+12024-03-10" '[LocalDate "+12024-03-10"]
             "0000-01-01"   '[LocalDate "0000-01-01"]
             "+2024-03-10"  :error
             "12024-03-10"  :error}]
      (testing (pr-str s)
        (is (= expected
               (parsed s))))))
  (testing "a blank string is nil"
    (is (nil? (parsed "")))
    (is (nil? (parsed " "))))
  (testing "text that is not a date or a time is an error"
    (doseq [s ["abc" "now" "20240310" "2024-3-10" "2024-03-1" "2024/03/10" "03/10/2024" "2024-W10" "2024-070"
               "2024-13-01" "99999-01-01" "23:59:60" "2024-03-10T1:30" "2024-03-10T14:3" "2024-03-10T14:30:1"
               "2024-03-10T14:30:15,5" "2024-03-10T14:30:15.1234567891" "2024-03-10T14:30:15 PM"
               "2024-03-10T14:30:15+5" "2024-03-10T14:30:15+05:0" "2024-03-10T14:30:15+19:00"
               "2024-03-10T14:30:15+053015" "2024-03-10T14:30:15[Nope/Zone]" "[America/New_York]"]]
      (testing (pr-str s)
        (is (= :error
               (parsed s)))))))

(deftest ^:parallel parse-zone-test
  (testing "a zone ID can follow the date and the time, with or without square brackets"
    (doseq [[s expected]
            {"2024-01-10T14:30:15[America/New_York"      '[ZonedDateTime "2024-01-10T14:30:15-05:00[America/New_York]"]
             "2024-01-10T14:30:15America/New_York]"      '[ZonedDateTime "2024-01-10T14:30:15-05:00[America/New_York]"]
             "2024-01-10T14:30:15America/New_York"       '[ZonedDateTime "2024-01-10T14:30:15-05:00[America/New_York]"]
             "2024-01-10T14:30:15 America/New_York"      '[ZonedDateTime "2024-01-10T14:30:15-05:00[America/New_York]"]
             "2024-01-10T14:30:15 [America/New_York]"    '[ZonedDateTime "2024-01-10T14:30:15-05:00[America/New_York]"]
             "2024-01-10T14:30:15+01:00[Europe/Paris]"   '[ZonedDateTime "2024-01-10T14:30:15+01:00[Europe/Paris]"]
             "2024-06-10T14:30:15[Europe/London]"        '[ZonedDateTime "2024-06-10T14:30:15+01:00[Europe/London]"]
             "2024-01-10T14:30:15[Asia/Kolkata]"         '[ZonedDateTime "2024-01-10T14:30:15+05:30[Asia/Kolkata]"]
             "2024-07-10[Australia/Sydney]"              '[ZonedDateTime "2024-07-10T00:00+10:00[Australia/Sydney]"]}]
      (testing (pr-str s)
        (is (= expected
               (parsed s))))))
  (testing "the zone ID can be one that is another name for a zone, or one with a sign in it"
    (doseq [[s expected]
            {"2024-01-10T14:30:15[US/Pacific]"   '[ZonedDateTime "2024-01-10T14:30:15-08:00[US/Pacific]"]
             "2024-01-10T14:30:15[Europe/Kyiv]"  '[ZonedDateTime "2024-01-10T14:30:15+02:00[Europe/Kyiv]"]
             "2024-01-10T14:30:15[Europe/Kiev]"  '[ZonedDateTime "2024-01-10T14:30:15+02:00[Europe/Kiev]"]
             "2024-01-10T14:30:15[Etc/GMT+5]"    '[ZonedDateTime "2024-01-10T14:30:15-05:00[Etc/GMT+5]"]
             "2024-06-10T14:30:15[EST5EDT]"      '[ZonedDateTime "2024-06-10T14:30:15-04:00[EST5EDT]"]
             "2024-06-10T14:30:15[CET]"          '[ZonedDateTime "2024-06-10T14:30:15+02:00[CET]"]}]
      (testing (pr-str s)
        (is (= expected
               (parsed s))))))
  (testing "the zone ID can be UTC, GMT or UT, with or without an offset, or an offset alone"
    (doseq [[s expected]
            {"2024-01-10T14:30:15[UTC]"            '[ZonedDateTime "2024-01-10T14:30:15Z[UTC]"]
             "2024-01-10T14:30:15Z[UTC]"           '[ZonedDateTime "2024-01-10T14:30:15Z[UTC]"]
             "2024-01-10t14:30:15.000z[utc]"       '[ZonedDateTime "2024-01-10T14:30:15Z[UTC]"]
             "2024-01-10T14:30:15 UTC"             '[ZonedDateTime "2024-01-10T14:30:15Z[UTC]"]
             "2024-01-10T14:30:15GMT"              '[ZonedDateTime "2024-01-10T14:30:15Z[GMT]"]
             "2024-01-10T14:30:15[UT]"             '[ZonedDateTime "2024-01-10T14:30:15Z[UT]"]
             "2024-01-10T14:30:15[UTC+05:00]"      '[ZonedDateTime "2024-01-10T14:30:15+05:00[UTC+05:00]"]
             "2024-01-10T14:30:15[GMT+01:00]"      '[ZonedDateTime "2024-01-10T14:30:15+01:00[GMT+01:00]"]
             "2024-01-10T14:30:15UTC+01:00"        '[ZonedDateTime "2024-01-10T14:30:15+01:00[UTC+01:00]"]
             "2024-01-10T14:30:15[+05:00]"         '[ZonedDateTime "2024-01-10T14:30:15+05:00"]
             "2024-01-10T14:30:15[Z]"              '[ZonedDateTime "2024-01-10T14:30:15Z"]
             "2024-01-10T14:30:15 UTC+5"           :error}]
      (testing (pr-str s)
        (is (= expected
               (parsed s))))))
  (testing "a local time that the zone skips moves forward by the length of the gap"
    (is (= '[ZonedDateTime "2024-03-10T03:30-04:00[America/New_York]"]
           (parsed "2024-03-10T02:30[America/New_York]"))))
  (testing "a local time that the zone has twice gets the earlier offset, whatever offset the text has"
    (is (= '[ZonedDateTime "2024-11-03T01:30-04:00[America/New_York]"]
           (parsed "2024-11-03T01:30-05:00[America/New_York]")))
    (is (= '[ZonedDateTime "2024-11-03T01:30-04:00[America/New_York]"]
           (parsed "2024-11-03T01:30[America/New_York]"))))
  (testing "a time with a zone and no date gets the offset of the zone without daylight saving time"
    (doseq [[s expected]
            {"14:30[America/New_York]"       '[OffsetTime "14:30-05:00"]
             "14:30[Australia/Sydney]"       '[OffsetTime "14:30+10:00"]
             "14:30[Pacific/Auckland]"       '[OffsetTime "14:30+12:00"]
             "14:30[Asia/Tehran]"            '[OffsetTime "14:30+03:30"]
             "14:30[Europe/Dublin]"          '[OffsetTime "14:30Z"]
             "14:30[Africa/Casablanca]"      '[OffsetTime "14:30Z"]
             ;; the offset of the text wins over that of the zone
             "14:30:15+02:00[Europe/Paris]"  '[OffsetTime "14:30:15+02:00"]}]
      (testing (pr-str s)
        (is (= expected
               (parsed s)))))))

(deftest ^:parallel parse-known-differences-test
  (testing (str "the JVM matches a zone ID in any case and gives the zone its own case. ClojureScript matches it in"
                " any case too, and keeps the case of the text")
    (is (= #?(:clj  '[ZonedDateTime "2024-01-10T14:30:15-05:00[America/New_York]"]
              :cljs '[ZonedDateTime "2024-01-10T14:30:15-05:00[america/new_york]"])
           (parsed "2024-01-10T14:30:15[america/new_york]"))))
  (testing "ClojureScript knows zone IDs that the JVM does not: those that `Intl` knows and `java.time` does not"
    (doseq [s ["2024-01-10T14:30:15[EST]" "2024-01-10T14:30:15[PST]"]]
      (testing (pr-str s)
        (is (= #?(:clj :error :cljs 'ZonedDateTime)
               #?(:clj (parsed s) :cljs (first (parsed s)))))))))

(deftest ^:parallel parse-date-with-no-day-and-trailing-digits-test
  (testing "a year and month followed by four digits or by HH:MM is an error, not a date at some offset"
    (is (= '[LocalDate "2024-03-08"]
           (parsed "2024-03-08")))
    (doseq [s ["2024-03-0800" "2024-03-1014" "2024-03-18:00"]]
      (testing (pr-str s)
        (is (= :error
               (parsed s)))))))

(deftest ^:parallel parse-hour-followed-by-zone-id-test
  (testing "an hour alone can be followed directly by a zone ID"
    (is (= '[ZonedDateTime "2024-03-10T14:30-04:00[America/New_York]"]
           (parsed "2024-03-10T14:30America/New_York")))
    (doseq [[s expected]
            {"2024-03-10T14UTC"              '[ZonedDateTime "2024-03-10T14:00Z[UTC]"]
             "2024-03-10T14America/New_York" '[ZonedDateTime "2024-03-10T14:00-04:00[America/New_York]"]
             "T14UTC"                        '[OffsetTime "14:00Z"]}]
      (testing (pr-str s)
        (is (= expected
               (parsed s)))))))

(deftest ^:parallel parse-zone-id-with-two-digit-hour-offset-test
  (testing "a zone ID with an offset of hours alone is read as an offset of hours and minutes"
    (is (= '[ZonedDateTime "2024-03-10T14:30+05:00[GMT+05:00]"]
           (parsed "2024-03-10T14:30[GMT+05:00]")))
    (doseq [[s expected]
            {"2024-03-10T14:30[GMT+05]" '[ZonedDateTime "2024-03-10T14:30+05:00[GMT+05:00]"]
             "2024-03-10T14:30[GMT-14]" '[ZonedDateTime "2024-03-10T14:30-14:00[GMT-14:00]"]
             "2024-03-10T14:30[-08]"    '[ZonedDateTime "2024-03-10T14:30-08:00"]
             "2024-03-10[GMT+05]"       '[ZonedDateTime "2024-03-10T00:00+05:00[GMT+05:00]"]}]
      (testing (pr-str s)
        (is (= expected
               (parsed s))))))
  (testing "an offset of one digit, an offset with no colon, and an offset of more than 18 hours are not zone IDs"
    (doseq [s ["2024-03-10T14:30[GMT+5]" "2024-03-10T14:30[-0800]" "2024-03-10T14:30[GMT+0530]" "2024-03-10T14:30[+19]"]]
      (testing (pr-str s)
        (is (= :error
               (parsed s)))))))

(deftest ^:parallel parse-zone-id-start-test
  (testing "a zone ID starts where the date, the time and the offset end"
    (doseq [[s expected]
            {"2024-01-10 Turkey"            '[ZonedDateTime "2024-01-10T00:00+03:00[Turkey]"]
             "2024-03-10T14:30-08:00-08:00" '[ZonedDateTime "2024-03-10T14:30-08:00"]
             "2024-03-10T14:30[+05"         '[ZonedDateTime "2024-03-10T14:30+05:00"]
             "2024-03-10T14:30+05[UTC]"     '[ZonedDateTime "2024-03-10T14:30Z[UTC]"]
             "10:00+05[America/New_York]"   '[OffsetTime "10:00+05:00"]
             "2024-03-10T14:30+05]"         :error
             "2024-03-10T14:30+05:00 [UTC]" :error}]
      (testing (pr-str s)
        (is (= expected
               (parsed s))))))
  (testing "a T that follows a date is the T before a time, and not the start of a zone ID"
    (is (= '[ZonedDateTime "2024-01-10T00:00Z[UTC]"]
           (parsed "2024-01-10TUTC")))
    (is (= :error
           (parsed "2024-01-10Turkey"))))
  (testing "SYSTEM is not a zone ID"
    (is (= :error
           (parsed "2024-03-10T14:30[SYSTEM]")))))

(deftest ^:parallel parse-with-default-timezone-test
  (testing "a date, or a date and time, that names no zone is in the default one"
    (doseq [[[s timezone-id] expected]
            {["2024-01-10" "America/New_York"]          '[ZonedDateTime "2024-01-10T00:00-05:00[America/New_York]"]
             ["2024-07-10T14:30" "America/New_York"]    '[ZonedDateTime "2024-07-10T14:30-04:00[America/New_York]"]
             ["2024-01-10" "UTC"]                       '[ZonedDateTime "2024-01-10T00:00Z[UTC]"]
             ["2024-01-10" "+05:30"]                    '[ZonedDateTime "2024-01-10T00:00+05:30"]
             ;; in the gap, and in the overlap
             ["2024-03-10T02:30:00" "America/New_York"] '[ZonedDateTime "2024-03-10T03:30-04:00[America/New_York]"]
             ["2024-11-03T01:30:00" "America/New_York"] '[ZonedDateTime "2024-11-03T01:30-04:00[America/New_York]"]}]
      (testing (pr-str [s timezone-id])
        (is (= expected
               (parsed s timezone-id))))))
  (testing "a time alone, and a text that names its zone or its offset, stay as they are"
    (doseq [[[s timezone-id] expected]
            {["14:30" "America/New_York"]                     '[LocalTime "14:30"]
             ["2024-03-10T02:30:00Z" "America/New_York"]      '[ZonedDateTime "2024-03-10T02:30Z[UTC]"]
             ["2024-03-10T02:30:00-08:00" "America/New_York"] '[OffsetDateTime "2024-03-10T02:30-08:00"]}]
      (testing (pr-str [s timezone-id])
        (is (= expected
               (parsed s timezone-id))))))
  (testing "with no default zone, the result is that of the one-argument arity"
    (is (= '[LocalDate "2024-01-10"]
           (parsed "2024-01-10" nil)))))

(deftest ^:parallel format-test
  (testing "with no pattern, the format is the ISO-8601 one of the class"
    (doseq [[s expected]
            {"2024-03-10"                             "2024-03-10"
             ;; the seconds are always there, and the fraction only when it is not zero
             "14:30"                                  "14:30:00"
             "14:30:15.5"                             "14:30:15.5"
             "14:30:15.123456789"                     "14:30:15.123456789"
             "2024-03-10T14:30"                       "2024-03-10T14:30:00"
             "2024-03-10T14:30:15.120"                "2024-03-10T14:30:15.12"
             "14:30-05:00"                            "14:30:00-05:00"
             "2024-03-10T14:30:15-05:00"              "2024-03-10T14:30:15-05:00"
             "2024-03-10T14:30:15+05:30"              "2024-03-10T14:30:15+05:30"
             "2024-03-10T14:30:15Z"                   "2024-03-10T14:30:15Z"
             ;; a zone is written as its offset
             "2024-03-10T14:30:15[America/New_York]"  "2024-03-10T14:30:15-04:00"}]
      (testing (pr-str s)
        (is (= expected
               (u.date/format (u.date/parse s)))))))
  (testing "nil is nil"
    (is (nil? (u.date/format nil))))
  (testing "an instant is formatted as its date and time in UTC"
    (is (= "2024-03-10T14:30:15Z"
           (u.date/format (t/instant "2024-03-10T14:30:15Z"))))
    (is (= "2024-03-10 14:30:15.000 +00:00"
           (u.date/format "yyyy-MM-dd HH:mm:ss.SSS xxx" (t/instant "2024-03-10T14:30:15Z")))))
  (testing "with a pattern: the patterns that the SQL of a literal is written with"
    (doseq [[pattern s expected]
            [["HH:mm:ss.SSS" "14:30" "14:30:00.000"]
             ["HH:mm:ss.SSS" "04:05:06.789123" "04:05:06.789"]
             ["HH:mm:ss.SSS xxx" "14:30:15+05:30" "14:30:15.000 +05:30"]
             ;; the offset of UTC is written as an offset, and not as Z
             ["HH:mm:ss.SSS xxx" "14:30:15Z" "14:30:15.000 +00:00"]
             ["yyyy-MM-dd HH:mm:ss.SSS" "2024-03-10T14:30:15.5" "2024-03-10 14:30:15.500"]
             ["yyyy-MM-dd HH:mm:ss.SSS" "0987-01-02T03:04" "0987-01-02 03:04:00.000"]
             ["yyyy-MM-dd HH:mm:ss.SSS xxx" "2024-03-10T14:30:15-05:00" "2024-03-10 14:30:15.000 -05:00"]
             ["yyyy-MM-dd HH:mm:ss.SSS xxx" "2024-03-10T14:30:15Z" "2024-03-10 14:30:15.000 +00:00"]
             ["yyyy-MM-dd HH:mm:ss.SSS xxx" "2024-07-10T14:30:15[America/New_York]" "2024-07-10 14:30:15.000 -04:00"]]]
      (testing (pr-str [pattern s])
        (is (= expected
               (u.date/format pattern (u.date/parse s))))))))

(deftest ^:parallel format-sql-test
  (testing "the ISO-8601 format, with a space in place of the T"
    (doseq [[s expected]
            {"2024-03-10"                "2024-03-10"
             "14:30"                     "14:30:00"
             "2024-03-10T14:30"          "2024-03-10 14:30:00"
             "2024-03-10T14:30:15.5"     "2024-03-10 14:30:15.5"
             "2024-03-10T14:30:15-05:00" "2024-03-10 14:30:15-05:00"
             "2024-03-10T14:30:15Z"      "2024-03-10 14:30:15Z"}]
      (testing (pr-str s)
        (is (= expected
               (u.date/format-sql (u.date/parse s))))))))

(defn- added
  "The text of `s`, parsed, with `amount` of `unit` added, or `:error` when that throws."
  [s unit amount]
  (try
    (str (u.date/add (u.date/parse s) unit amount))
    (catch #?(:clj Throwable :cljs :default) _
      :error)))

(deftest ^:parallel add-test
  (testing "each unit, forwards and backwards"
    (doseq [[unit amount expected]
            [[:millisecond 1500 "2024-01-31T14:30:16.500"]
             [:second 90 "2024-01-31T14:31:45"]
             [:minute -31 "2024-01-31T13:59:15"]
             [:hour 10 "2024-02-01T00:30:15"]
             [:day -31 "2023-12-31T14:30:15"]
             [:week 2 "2024-02-14T14:30:15"]
             ;; the last day of January, and the last day of February in a leap year
             [:month 1 "2024-02-29T14:30:15"]
             [:quarter -1 "2023-10-31T14:30:15"]
             [:year 1 "2025-01-31T14:30:15"]
             [:year 0 "2024-01-31T14:30:15"]]]
      (testing (pr-str [unit amount])
        (is (= expected
               (added "2024-01-31T14:30:15" unit amount))))))
  (testing "the result has the class of the value"
    (is (= "2024-03-01" (added "2024-02-29" :day 1)))
    (is (= "2025-02-28" (added "2024-02-29" :year 1)))
    (is (= "00:30" (added "23:30" :hour 1)))
    (is (= "2024-03-11T00:00-05:00" (added "2024-03-10T00:00-05:00" :day 1))))
  (testing "in a zone, a day is a day on the calendar, and an hour is an hour on the clock"
    ;; the day that New York goes to daylight saving time has 23 hours
    (is (= "2024-03-11T00:00-04:00[America/New_York]"
           (added "2024-03-10T00:00[America/New_York]" :day 1)))
    (is (= "2024-03-11T01:00-04:00[America/New_York]"
           (added "2024-03-10T00:00[America/New_York]" :hour 24)))
    (is (= "2024-03-10T03:00-04:00[America/New_York]"
           (added "2024-03-10T01:00[America/New_York]" :hour 1))))
  (testing "a unit that the class does not have is an error"
    (is (= :error (added "2024-02-29" :hour 1)))
    (is (= :error (added "23:30" :day 1)))))

(defn- truncated
  "The text of `s`, parsed, and truncated to `unit` in a week that starts on `start-of-week`, or `:error` when that
  throws."
  [s unit start-of-week]
  (try
    (str (u.date/truncate {:start-of-week start-of-week} (u.date/parse s) unit))
    (catch #?(:clj Throwable :cljs :default) _
      :error)))

(deftest ^:parallel truncate-test
  (testing "each unit, on a date and time"
    ;; 2024-05-15 is a Wednesday
    (doseq [[unit expected]
            {:millisecond "2024-05-15T14:35:45.678"
             :second      "2024-05-15T14:35:45"
             :minute      "2024-05-15T14:35"
             :hour        "2024-05-15T14:00"
             :day         "2024-05-15T00:00"
             :week        "2024-05-12T00:00"
             :month       "2024-05-01T00:00"
             :quarter     "2024-04-01T00:00"
             :year        "2024-01-01T00:00"}]
      (testing unit
        (is (= expected
               (truncated "2024-05-15T14:35:45.678901" unit :sunday))))))
  (testing "a week starts on the day that the config names, and a day that starts the week is its own week"
    (doseq [[start-of-week expected]
            {:sunday    "2024-05-12"
             :monday    "2024-05-13"
             :tuesday   "2024-05-14"
             :wednesday "2024-05-15"
             :thursday  "2024-05-09"
             :friday    "2024-05-10"
             :saturday  "2024-05-11"}]
      (testing start-of-week
        (is (= expected
               (truncated "2024-05-15" :week start-of-week))))))
  (testing "the first month of each quarter"
    (doseq [[s expected] {"2024-01-01" "2024-01-01"
                          "2024-03-31" "2024-01-01"
                          "2024-06-30" "2024-04-01"
                          "2024-09-01" "2024-07-01"
                          "2024-12-31" "2024-10-01"}]
      (testing s
        (is (= expected
               (truncated s :quarter :sunday))))))
  (testing "a date has nothing smaller than a day to truncate"
    (doseq [unit [:millisecond :second :minute :hour :day]]
      (is (= "2024-05-15"
             (truncated "2024-05-15" unit :sunday)))))
  (testing "the result has the class of the value, and keeps its offset or its zone"
    (is (= "2024-05-01T00:00+05:30" (truncated "2024-05-15T14:35:45+05:30" :month :sunday)))
    (is (= "14:00-08:00" (truncated "14:35:45-08:00" :hour :sunday)))
    (is (= "14:35" (truncated "14:35:45" :minute :sunday)))
    (is (= "2024-01-01T00:00-05:00[America/New_York]"
           (truncated "2024-05-15T14:35:45[America/New_York]" :year :sunday)))
    ;; the week of the change to daylight saving time starts with the other offset
    (is (= "2024-03-10T00:00-05:00[America/New_York]"
           (truncated "2024-03-13T14:35:45[America/New_York]" :week :sunday))))
  (testing "a time has no month"
    (is (= :error (truncated "14:35:45" :month :sunday)))
    (is (= :error (truncated "14:35:45" :quarter :sunday)))))

(defn- start-and-end
  "The start and the end that [[u.date/range]] gives for `s`, parsed, as text."
  [s unit start-of-week & [options]]
  (let [{:keys [start end]} (if options
                              (u.date/range {:start-of-week start-of-week} (u.date/parse s) unit options)
                              (u.date/range {:start-of-week start-of-week} (u.date/parse s) unit))]
    [(str start) (str end)]))

(deftest ^:parallel range-test
  (testing "the span of the unit that the value is in: its start, and the start of the next one"
    (doseq [[[s unit] expected]
            {["2024-05-15" :day]                  ["2024-05-15" "2024-05-16"]
             ["2024-05-15" :week]                 ["2024-05-12" "2024-05-19"]
             ["2024-05-15" :month]                ["2024-05-01" "2024-06-01"]
             ["2024-05-15" :quarter]              ["2024-04-01" "2024-07-01"]
             ["2024-05-15" :year]                 ["2024-01-01" "2025-01-01"]
             ["2024-05-15T14:35:45" :minute]      ["2024-05-15T14:35" "2024-05-15T14:36"]
             ["2024-05-15T14:35:45" :hour]        ["2024-05-15T14:00" "2024-05-15T15:00"]
             ["2024-05-15T14:35:45" :day]         ["2024-05-15T00:00" "2024-05-16T00:00"]
             ["2024-12-15T14:35:45Z" :month]      ["2024-12-01T00:00Z[UTC]" "2025-01-01T00:00Z[UTC]"]
             ;; an offset stays the same over the span, also over a change to daylight saving time
             ["2024-03-10T00:00-05:00" :day]      ["2024-03-10T00:00-05:00" "2024-03-11T00:00-05:00"]
             ["2024-03-10T00:00[America/New_York]" :day]
             ["2024-03-10T00:00-05:00[America/New_York]" "2024-03-11T00:00-04:00[America/New_York]"]}]
      (testing (pr-str [s unit])
        (is (= expected
               (start-and-end s unit :sunday))))))
  (testing "a week starts on the day that the config names"
    (is (= ["2024-05-13" "2024-05-20"]
           (start-and-end "2024-05-15" :week :monday))))
  (testing "the start can be exclusive, and the end inclusive, by the resolution"
    (is (= ["2024-04-30" "2024-05-31"]
           (start-and-end "2024-05-15" :month :sunday {:start :exclusive, :end :inclusive, :resolution :day})))
    (is (= ["2024-05-14T23:59:59.999" "2024-05-15T23:59:59.999"]
           (start-and-end "2024-05-15T14:35:45" :day :sunday {:start :exclusive, :end :inclusive})))))

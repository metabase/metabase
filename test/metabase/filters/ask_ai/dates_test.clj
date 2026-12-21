(ns metabase.filters.ask-ai.dates-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.filters.ask-ai.dates :as ask-ai.dates]
   [metabase.lib.core :as lib]
   [metabase.lib.test-metadata :as meta]))

(def ^:private now
  (t/zoned-date-time 2026 12 21 15 30 0 0 "UTC"))

(defn- column [table field]
  (let [query (lib/query meta/metadata-provider (meta/table-metadata table))]
    [query (lib/find-matching-column query 0 (lib/ref (meta/field-metadata table field))
                                     (lib/filterable-columns query 0))]))

(defn- read-back
  "How the filter bar reads `clause` back: the Lib reader that recognizes it, and the filter's name."
  [query clause]
  (let [query (lib/filter query clause)
        f     (first (lib/filters query 0))]
    [(cond
       (lib/relative-date-filter-parts query 0 f) :relative
       (lib/specific-date-filter-parts query 0 f) :specific
       (lib/exclude-date-filter-parts query 0 f)  :exclude)
     (lib/display-name query 0 f)]))

(defn- date-filter [kind [query col] operator values]
  (some->> (ask-ai.dates/clause col kind operator values now)
           (read-back query)))

(deftest ^:parallel every-operator-gives-a-date-pill-test
  (testing "every date operator builds a clause that the filter bar reads back as a date pill"
    (let [created-at (column :orders :created-at)]
      (are [operator values expected] (= expected (date-filter :datetime created-at operator values))
        "previous"      ["45" "day"]            [:relative "Created At is in the previous 45 days"]
        "next"          ["1" "week"]            [:relative "Created At is in the next week"]
        "current"       ["month"]               [:relative "Created At is this month"]
        "more-than-ago" ["3" "year"]            [:specific "Created At is before Dec 21, 2023"]
        "less-than-ago" ["2" "hour"]            [:specific "Created At: Minute is after Dec 21, 2026, 1:30 PM"]
        "on"            ["2026-01-15"]          [:specific "Created At is on Jan 15, 2026"]
        "before"        ["2026-01-15T10:00:00"] [:specific "Created At: Minute is before Jan 15, 2026, 10:00 AM"]
        "after"         ["2026-01-15"]          [:specific "Created At is after Jan 15, 2026"]
        "on-or-before"  ["2026-03-31"]          [:specific "Created At is before Apr 1, 2026"]
        "on-or-after"   ["2026-01-15"]          [:specific "Created At is after Jan 14, 2026"]
        "on-or-after"   ["2026-03-05T09:00:00"] [:specific "Created At: Minute is after Mar 5, 2026, 8:59 AM"]
        "between"       ["2025-01-01" "2025-12-31"] [:specific "Created At is Jan 1 – Dec 31, 2025"]
        "is-null"       []                      [:exclude "Created At is empty"]
        "not-null"      []                      [:exclude "Created At is not empty"]))))

(deftest ^:parallel between-a-date-and-a-date-time-test
  (testing "a date in a range with a date-time covers its whole day"
    (let [created-at (column :orders :created-at)]
      (are [values expected] (= [:specific expected] (date-filter :datetime created-at "between" values))
        ["2026-01-01" "2026-01-05T15:00:00"] "Created At is Jan 1, 12:00 AM – Jan 5, 2026, 3:00 PM"
        ["2026-03-05T09:00:00" "2026-03-07"] "Created At is Mar 5, 9:00 AM – Mar 7, 2026, 11:59 PM"
        ["2025-12-30" "2026-01-05T15:00:00"] "Created At is Dec 30, 2025, 12:00 AM – Jan 5, 2026, 3:00 PM"))))

(deftest ^:parallel out-of-range-values-test
  (testing "no clause for an amount or a year that is out of range for a date"
    (let [created-at (column :orders :created-at)]
      (are [operator values] (nil? (date-filter :datetime created-at operator values))
        "more-than-ago" ["9999999999" "year"]
        "less-than-ago" ["4000000000000000000" "quarter"]
        "less-than-ago" ["9223372036854775807" "minute"]
        "on-or-before"  ["+999999999-12-31"]))))

(deftest ^:parallel more-than-ago-counts-back-from-now-test
  (testing "older than 40 is before the day 40 years ago, exact to the day"
    (is (= [:specific "Date is before Dec 21, 1986"]
           (date-filter :date (column :checkins :date) "more-than-ago" ["40" "year"])))))

(deftest ^:parallel values-that-do-not-fit-test
  (let [created-at (column :orders :created-at)
        date       (column :checkins :date)]
    (testing "no clause for a number that isn't positive and whole, an unknown unit, or a date that doesn't parse"
      (are [operator values] (nil? (date-filter :datetime created-at operator values))
        "previous"      ["-3" "day"]
        "previous"      ["0" "day"]
        "previous"      ["1.5" "day"]
        "previous"      ["3" "fortnight"]
        "current"       ["days"]
        "on"            ["15 Jan"]
        "on-or-before"  ["2026-03-32"]
        "between"       ["2025-01-01" "soon"]))
    (testing "a date column takes no minutes, hours or times"
      (are [operator values] (nil? (date-filter :date date operator values))
        "previous"      ["2" "hour"]
        "less-than-ago" ["30" "minute"]
        "on"            ["2026-01-15T10:00:00"]
        "on-or-after"   ["2026-01-15T10:00:00"]))))

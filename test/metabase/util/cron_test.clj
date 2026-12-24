(ns metabase.util.cron-test
  "Tests for the util fns that convert things to and from frontend-friendly schedule map and cron strings.
   These don't test every possible combination but hopefully cover enough that we can be reasonably sure the
   logic is right."
  (:require
   [clojure.test :refer :all]
   [metabase.util.cron :as u.cron]
   [recognitum.core :as rek]))

(deftest ^:parallel schedule-map->cron-string-test
  (testing "basic schedule"
    (is (= "0 0 * * * ? *"
           (u.cron/schedule-map->cron-string
            {:schedule_type  "hourly"})))
    (is (= "0 0 0 * * ? *"
           (u.cron/schedule-map->cron-string
            {:schedule_type  "daily"})))
    (is (= "0 0 0 * * ? *"
           (u.cron/schedule-map->cron-string
            {:schedule_hour  0
             :schedule_type  "daily"})))
    (is (= "0 0 3 * * ? *"
           (u.cron/schedule-map->cron-string
            {:schedule_hour  3
             :schedule_type  "daily"})))
    (is (= "0 0 * * * ? *"
           (u.cron/schedule-map->cron-string
            {:schedule_type  "hourly"}))))
  (testing "more settings at once"
    (is (= "0 0 17 ? * 2#1 *"
           (u.cron/schedule-map->cron-string
            {:schedule_day   "mon"
             :schedule_frame "first"
             :schedule_hour  17
             :schedule_type  "monthly"})))
    (is (= "0 0 23 ? * 6L *"
           (u.cron/schedule-map->cron-string
            {:schedule_day   "fri"
             :schedule_frame "last"
             :schedule_hour  23
             :schedule_type  "monthly"})))
    (is (= "0 0 17 15 * ? *"
           (u.cron/schedule-map->cron-string
            {:schedule_frame "mid"
             :schedule_hour  17
             :schedule_type  "monthly"})))
    (is (= "0 0 0 1 * ? *"
           (u.cron/schedule-map->cron-string
            {:schedule_frame "first"
             :schedule_hour  0
             :schedule_type  "monthly"})))
    (is (= "0 0 0 L * ? *"
           (u.cron/schedule-map->cron-string
            {:schedule_frame "last"
             :schedule_hour  0
             :schedule_type  "monthly"})))
    (is (= "0 0 16 ? * 3 *"
           (u.cron/schedule-map->cron-string
            {:schedule_day   "tue"
             :schedule_hour  16
             :schedule_type  "weekly"})))))

(deftest cron-string->schedule-map-test
  (is (= {:schedule_day    nil
          :schedule_frame  nil
          :schedule_hour   nil
          :schedule_minute 0
          :schedule_type   "hourly"}
         (u.cron/cron-string->schedule-map "0 0 * * * ? *")))
  (is (= {:schedule_day    nil
          :schedule_frame  nil
          :schedule_minute 0
          :schedule_hour   0
          :schedule_type   "daily"}
         (u.cron/cron-string->schedule-map "0 0 0 * * ? *")))
  (is (= {:schedule_day    nil
          :schedule_frame  nil
          :schedule_minute 0
          :schedule_hour   3
          :schedule_type   "daily"}
         (u.cron/cron-string->schedule-map "0 0 3 * * ? *")))
  (is (= {:schedule_day    nil
          :schedule_frame  nil
          :schedule_hour   nil
          :schedule_minute 0
          :schedule_type   "hourly"}
         (u.cron/cron-string->schedule-map "0 0 * * * ? *")))
  (is (= {:schedule_day    "mon"
          :schedule_frame  "first"
          :schedule_hour   17
          :schedule_minute 0
          :schedule_type   "monthly"}
         (u.cron/cron-string->schedule-map "0 0 17 ? * 2#1 *")))
  (is (= {:schedule_day    "fri"
          :schedule_frame  "last"
          :schedule_hour   23
          :schedule_minute 0
          :schedule_type   "monthly"}
         (u.cron/cron-string->schedule-map "0 0 23 ? * 6L *")))
  (is (= {:schedule_day    "fri"
          :schedule_frame  "last"
          :schedule_hour   23
          :schedule_minute 0
          :schedule_type   "monthly"}
         (u.cron/cron-string->schedule-map "0 0 23 ? * 6L *")))
  (is (= {:schedule_day    nil
          :schedule_frame  "mid"
          :schedule_hour   17
          :schedule_minute 0
          :schedule_type   "monthly"}
         (u.cron/cron-string->schedule-map "0 0 17 15 * ? *")))
  (is (= {:schedule_day    nil
          :schedule_frame  nil
          :schedule_hour   nil
          :schedule_minute nil
          :schedule_type   "hourly"}
         (u.cron/cron-string->schedule-map "0 * * * * ? *")))
  (is (= {:schedule_day    nil
          :schedule_frame  "first"
          :schedule_hour   0
          :schedule_minute 0
          :schedule_type   "monthly"}
         (u.cron/cron-string->schedule-map "0 0 0 1 * ? *")))
  (is (= {:schedule_day    nil
          :schedule_frame  "last"
          :schedule_hour   0
          :schedule_minute 0
          :schedule_type   "monthly"}
         (u.cron/cron-string->schedule-map "0 0 0 L * ? *")))
  (is (= {:schedule_day    "tue"
          :schedule_frame  nil
          :schedule_hour   16
          :schedule_minute 0
          :schedule_type   "weekly"}
         (u.cron/cron-string->schedule-map "0 0 16 ? * 3 *"))))

(deftest ^:parallel representable-schedule?-test
  (testing "hourly, daily, weekly and monthly schedules at second 0 and minute 0"
    (doseq [s ["0 0 * * * ?" "0 0 * * * ? *" "0 0 8 * * ?" "0 0 8 ? * 2" "0 0 8 1 * ?" "0 0 8 15 * ?" "0 0 8 L * ?"
               "0 0 8 ? * 2#1" "0 0 8 ? * 2L"]]
      (testing s
        (is (true? (u.cron/representable-schedule? s))))))
  (testing "anything else"
    (doseq [s ["0 0 8,9 * * ?" "0 */5 * * * ?" "0 0 8 ? * 2-6" "5 0 8 * * ?" "0 15 * * * ?" "not a cron" "" nil]]
      (testing (pr-str s)
        (is (false? (u.cron/representable-schedule? s)))))))

(rek/defproven Scheduled [crons]
  u.cron/schedule
  (crons [] crons))

(defn- failed-checks
  [& crons]
  (let [result (rek/check (assoc (rek/draft Scheduled) ::crons (vec crons)) rek/every)]
    (if (true? result) #{} (set (keys (:failed result))))))

(deftest schedule-checks-test
  (testing "control: crons that fire once a day, once an hour and once a minute pass"
    (is (= #{} (failed-checks "0 0 9 * * ? *")))
    (is (= #{} (failed-checks "0 0 * * * ? *")))
    (is (= #{} (failed-checks "30 * * * * ?"))))
  (testing "a string that is not a cron fails to parse, and blocks the other checks"
    (is (= #{::u.cron/cron-parses} (failed-checks "not a cron")))
    (is (= #{::u.cron/cron-parses} (failed-checks nil))))
  (testing "a cron whose only fire time is in the past never fires"
    (is (= #{::u.cron/cron-fires} (failed-checks "0 0 0 1 1 ? 2001"))))
  (testing "a cron that fires on more than one second of a minute fires more than once a minute"
    (is (= #{::u.cron/cron-at-most-once-a-minute} (failed-checks "* * * * * ? *")))
    (is (= #{::u.cron/cron-at-most-once-a-minute} (failed-checks "0,30 * * * * ?")))
    (is (= #{::u.cron/cron-at-most-once-a-minute} (failed-checks "0/10 0 9 * * ?"))))
  (testing "a list of schedules fails when any one of them fails, and an empty list passes"
    (is (= #{} (failed-checks)))
    (is (= #{} (failed-checks "0 0 9 * * ? *" "0 0 * * * ? *")))
    (is (= #{::u.cron/cron-at-most-once-a-minute} (failed-checks "0 0 9 * * ? *" "* * * * * ? *")))))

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

(defn- refusal
  "The status code and message with which [[u.cron/check-schedule]] refuses `cron`, or nil when it accepts it."
  [& args]
  (try
    (apply u.cron/check-schedule args)
    nil
    (catch clojure.lang.ExceptionInfo e
      [(:status-code (ex-data e)) (ex-message e)])))

(deftest check-schedule-test
  (testing "control: a daily cron is accepted, with or without a year field"
    (is (nil? (refusal "0 0 9 * * ? *")))
    (is (nil? (refusal "0 0 9 * * ?" {:year-allowed? false})))
    (is (nil? (refusal "0 0 9 * * ? *" {:year-allowed? false}))))
  (testing "a cron that names a year is accepted by default, and refused where no year is allowed"
    (is (nil? (refusal "0 0 9 * * ? 2099")))
    (is (= [400 "The schedule can't name a year."] (refusal "0 0 9 * * ? 2099" {:year-allowed? false}))))
  (testing "the three shared checks refuse with a 400"
    (is (= [400 "The schedule is not a valid cron expression."] (refusal "not a cron")))
    (is (= [400 "The schedule never fires."] (refusal "0 0 0 30 2 ? *")))
    (is (= [400 "The schedule fires more than once a minute."] (refusal "* * * * * ? *" {:year-allowed? false})))))

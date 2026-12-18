(ns metabase.notification.events.report-timezone-updated-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.driver :as driver]
   [metabase.notification.task.send :as task.notification]
   [metabase.notification.task.send-trigger :as notification.task.send-trigger]
   [metabase.notification.test-util :as notification.tu]
   [metabase.task.core :as task]
   [metabase.test :as mt]))

(set! *warn-on-reflection* true)

(defn- trigger
  "The `:timezone` and `:next-fire-time` of the SendNotification trigger of `subscription-id`."
  [subscription-id]
  ;; realized here: the triggers are read lazily, and fail once the temp scheduler is gone
  (first (mapv #(select-keys % [:timezone :next-fire-time])
               (task/existing-triggers notification.task.send-trigger/send-notification-job-key
                                       (#'notification.task.send-trigger/send-notification-trigger-key subscription-id)))))

(defn- local-fire-time
  "The local time of the next fire time of `trigger`, in `timezone`."
  [{:keys [next-fire-time]} timezone]
  (t/local-time (t/zoned-date-time (t/instant next-fire-time) timezone)))

(deftest report-timezone-change-reschedules-dashboard-notification-test
  (testing "changing the report timezone setting moves a dashboard notification's schedule into the new timezone"
    (notification.tu/with-notification-cleanup!
      (mt/with-temporary-setting-values [driver/report-timezone "UTC"]
        (mt/with-temp-scheduler!
          (task/init! ::task.notification/SendNotifications)
          (notification.tu/with-dashboard-notification
            [notification {:subscriptions [{:type          :notification-subscription/cron
                                            :cron_schedule "0 0 8 * * ? *"}]}]
            (let [subscription-id (-> notification :subscriptions first :id)
                  before          (trigger subscription-id)]
              (testing "premise: the trigger fires at 08:00 UTC"
                (is (= "UTC" (:timezone before)))
                (is (= (t/local-time 8 0) (local-fire-time before "UTC"))))
              (driver/report-timezone! "America/Los_Angeles")
              (let [after (trigger subscription-id)]
                (is (= "America/Los_Angeles" (:timezone after)))
                (testing "the next fire time is 08:00 in the new timezone"
                  (is (= (t/local-time 8 0) (local-fire-time after "America/Los_Angeles")))
                  (is (not= (:next-fire-time before) (:next-fire-time after))))))))))))

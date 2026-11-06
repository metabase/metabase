(ns metabase.notification.api.added-values-test
  "A write is judged on what it adds, not on what the alert already holds."
  (:require
   [clojure.test :refer :all]
   [metabase.notification.test-util :as notification.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]))

(use-fixtures :once (fixtures/initialize :test-users :notifications))

(def ^:private every-second "* * * * * ? *")

(deftest stored-schedule-is-not-judged-again-test
  (testing "An alert stored with a schedule that fires every second can still be paused, because the edit adds no schedule"
    (notification.tu/with-card-notification [notification {:subscriptions [{:type          :notification-subscription/cron
                                                                            :cron_schedule every-second}]}]
      (let [url (format "notification/%d" (:id notification))]
        (is (false? (:active (mt/user-http-request :crowberto :put 200 url (assoc notification :active false)))))
        (testing "an edit that adds another such schedule is refused"
          (is (= "The schedule fires more than once a minute."
                 (mt/user-http-request :crowberto :put 400 url
                                       (update notification :subscriptions conj
                                               {:type :notification-subscription/cron :cron_schedule "0/30 * * * * ? *"})))))))))

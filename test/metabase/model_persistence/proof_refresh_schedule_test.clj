(ns ^:mb/driver-tests metabase.model-persistence.proof-refresh-schedule-test
  "POST /api/persist/set-refresh-schedule refuses a schedule that fires more than once a minute, and one that never
  fires."
  (:require
   [clojure.test :refer :all]
   [metabase.model-persistence.settings :as model-persistence.settings]
   [metabase.model-persistence.task.persist-refresh :as task.persist-refresh]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :test-users))

(deftest refresh-schedule-must-fire-at-most-once-a-minute-test
  (testing "POST /api/persist/set-refresh-schedule"
    (mt/with-temp-scheduler!
      (#'task.persist-refresh/job-init!)
      (mt/with-temporary-setting-values [:persisted-model-refresh-cron-schedule "0 0 0/6 * * ? *"]
        (let [post! (fn [status cron]
                      (mt/user-http-request :crowberto :post status "persist/set-refresh-schedule" {:cron cron}))]
          (testing "control: a schedule every twelve hours is stored"
            (post! 204 "0 0 0/12 * * ? *")
            (is (= "0 0 0/12 * * ? *" (model-persistence.settings/persisted-model-refresh-cron-schedule))))
          (testing "a cron that fires every second is refused, and the stored schedule stays"
            (post! 400 "* * * * * ? *")
            (is (= "0 0 0/12 * * ? *" (model-persistence.settings/persisted-model-refresh-cron-schedule))))
          (testing "a cron that names no year and never fires (the 30th of February) is refused, and the stored
                    schedule stays"
            (post! 400 "0 0 0 30 2 ? *")
            (is (= "0 0 0/12 * * ? *" (model-persistence.settings/persisted-model-refresh-cron-schedule)))))))))

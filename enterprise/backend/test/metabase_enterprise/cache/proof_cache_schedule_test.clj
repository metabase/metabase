(ns metabase-enterprise.cache.proof-cache-schedule-test
  "PUT /api/cache refuses a schedule strategy whose cron never fires, and one whose cron fires more than once a
  minute."
  (:require
   [clojure.test :refer :all]
   [metabase.test :as mt]))

(defn- root-schedule
  []
  (-> (mt/user-http-request :crowberto :get 200 "cache/" :model "root")
      :data first :strategy :schedule))

(deftest schedule-strategy-needs-a-schedule-that-fires-test
  (testing "PUT /api/cache"
    (mt/with-model-cleanup [:model/CacheConfig]
      (mt/with-premium-features #{:cache-granular-controls}
        (let [put! (fn [status cron]
                     (mt/user-http-request :crowberto :put status "cache/"
                                           {:model "root" :model_id 0 :strategy {:type "schedule" :schedule cron}}))]
          (testing "control: a daily schedule is stored"
            (put! 200 "0 0 3 * * ? *")
            (is (= "0 0 3 * * ? *" (root-schedule))))
          (testing "a cron whose only date is in the past is refused, and the stored schedule stays"
            (put! 400 "0 0 0 1 1 ? 2020")
            (is (= "0 0 3 * * ? *" (root-schedule))))
          (testing "a cron that fires every second is refused, and the stored schedule stays"
            (put! 400 "* * * * * ? *")
            (is (= "0 0 3 * * ? *" (root-schedule)))))))))

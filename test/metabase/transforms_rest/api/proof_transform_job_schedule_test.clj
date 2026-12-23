(ns metabase.transforms-rest.api.proof-transform-job-schedule-test
  "POST and PUT /api/transform-job refuse a schedule that fires more than once a minute, and one that never fires."
  (:require
   [clojure.test :refer :all]
   [metabase.test :as mt]
   [metabase.transforms.models.transform-job]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(deftest transform-job-schedule-must-fire-at-most-once-a-minute-test
  (testing "POST and PUT /api/transform-job"
    (mt/with-model-cleanup [:model/TransformJob]
      (mt/with-premium-features #{:transforms-basic}
        (let [stored-schedule #(t2/select-one-fn :schedule :model/TransformJob :id %)
              {job-id :id}    (mt/user-http-request :crowberto :post 200 "transform-job"
                                                    {:name "Daily" :schedule "0 0 3 * * ?"})]
          (testing "control: a daily schedule is stored"
            (is (= "0 0 3 * * ?" (stored-schedule job-id))))
          (testing "POST refuses a cron that fires every second"
            (mt/user-http-request :crowberto :post 400 "transform-job"
                                  {:name "Every second" :schedule "* * * * * ?"}))
          (testing "POST refuses a cron whose only date is in the past"
            (mt/user-http-request :crowberto :post 400 "transform-job"
                                  {:name "Never" :schedule "0 0 0 1 1 ? 2020"}))
          (testing "PUT refuses a cron that fires every second, and the stored schedule stays"
            (mt/user-http-request :crowberto :put 400 (str "transform-job/" job-id) {:schedule "* * * * * ?"})
            (is (= "0 0 3 * * ?" (stored-schedule job-id)))))))))

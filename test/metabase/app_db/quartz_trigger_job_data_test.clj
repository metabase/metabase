(ns metabase.app-db.quartz-trigger-job-data-test
  (:require
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

;; This test reads and writes the QRTZ_* tables directly, so the app DB must be migrated.
(use-fixtures :once (fixtures/initialize :db))

(defn- insert-trigger!
  "Insert a job and a trigger on it, holding `job-data`, under the scheduler `sched`."
  [sched group trigger-name state ^bytes job-data]
  (let [job-name (str "job-" group "-" trigger-name)]
    (t2/query {:insert-into (mdb/quartz-table :QRTZ_JOB_DETAILS)
               :values      [{:sched_name        sched
                              :job_name          job-name
                              :job_group         group
                              :job_class_name    "x.Job"
                              :is_durable        true
                              :is_nonconcurrent  false
                              :is_update_data    false
                              :requests_recovery false}]})
    (t2/query {:insert-into (mdb/quartz-table :QRTZ_TRIGGERS)
               :values      [{:sched_name     sched
                              :trigger_name   trigger-name
                              :trigger_group  group
                              :job_name       job-name
                              :job_group      group
                              :job_data       job-data
                              :next_fire_time 0
                              :priority       5
                              :trigger_state  state
                              :trigger_type   "SIMPLE"
                              :start_time     0
                              :misfire_instr  -1}]})))

(deftest reducible-quartz-trigger-job-data-reads-every-page-test
  (testing "triggers in ERROR, WAITING and BLOCKED are each read once, with their job data, across pages and groups"
    (let [sched (str "TRIGGER_SCAN_TEST_" (random-uuid))]
      (try
        (doseq [[group trigger-name state] [["a" "t0" "WAITING"]
                                            ["a" "t1" "WAITING"]
                                            ["a" "t2" "ERROR"]
                                            ["a" "t3" "PAUSED"]
                                            ["a" "t4" "BLOCKED"]
                                            ["b" "t1" "WAITING"]
                                            ["b" "t2" "ACQUIRED"]
                                            ["b" "t3" "WAITING"]]]
          (insert-trigger! sched group trigger-name state (.getBytes (str group "/" trigger-name) "UTF-8")))
        ;; in key order, by name and then group, so the first page ends between the two triggers named t1
        (is (= [["a" "t0" "a/t0"]
                ["a" "t1" "a/t1"]
                ["b" "t1" "b/t1"]
                ["a" "t2" "a/t2"]
                ["b" "t3" "b/t3"]
                ["a" "t4" "a/t4"]]
               (into []
                     (map (fn [{:keys [trigger_group trigger_name job_data]}]
                            [trigger_group trigger_name (String. ^bytes job_data "UTF-8")]))
                     (mdb/reducible-quartz-trigger-job-data sched 2))))
        (finally
          (t2/query {:delete-from (mdb/quartz-table :QRTZ_TRIGGERS) :where [:= :sched_name sched]})
          (t2/query {:delete-from (mdb/quartz-table :QRTZ_JOB_DETAILS) :where [:= :sched_name sched]}))))))

(ns metabase.transforms-rest.api.transform-job-test
  (:require
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.config.core :as config]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.test :as mt]
   [metabase.transforms.jobs :as jobs]
   [metabase.transforms.models.transform-job]
   [metabase.transforms.models.transform-run]
   [metabase.transforms.models.transform-tag]
   [metabase.transforms.schedule :as transforms.schedule]
   [metabase.transforms.test-util :as transforms.tu :refer [parse-instant
                                                            utc-timestamp
                                                            with-transforms-api-users!]]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(deftest create-job-test
  (testing "POST /api/transform-job"
    (mt/with-model-cleanup [:model/TransformJob]
      (mt/with-premium-features #{:advanced-permissions :transforms-basic}
        (with-transforms-api-users! [user]
          (mt/with-temp [:model/TransformTag tag1 {:name "test-tag-1"}
                         :model/TransformTag tag2 {:name "test-tag-2"}]
            (testing "Creates job with valid data"
              (let [response (mt/user-http-request user :post 200 "transform-job"
                                                   {:name            "Test Job"
                                                    :description     "Test Description"
                                                    :schedule        "0 0 0 * * ?"
                                                    :ui_display_type "cron/builder"
                                                    :tag_ids         [(:id tag1) (:id tag2)]})]
                (is (some? (:id response)))
                (is (= "Test Job" (:name response)))
                (is (= "Test Description" (:description response)))
                (is (= "0 0 0 * * ?" (:schedule response)))
                (is (= "cron/builder" (:ui_display_type response)))
                (is (= (set [(:id tag1) (:id tag2)]) (set (:tag_ids response))))
                (is (true? (:can_run response)))
                (is (not (contains? response :can_execute)))))
            (testing "Validates cron expression"
              (let [response (mt/user-http-request user :post 400 "transform-job"
                                                   {:name     "Bad Cron Job"
                                                    :schedule "invalid cron"})]
                (is (=? {:errors {:schedule some?}} response))))
            (testing "Validates tag IDs exist"
              (let [response (mt/user-http-request user :post 400 "transform-job"
                                                   {:name     "Job with bad tags"
                                                    :schedule "0 0 0 * * ?"
                                                    :tag_ids  [999999]})]
                (is (string? response))
                (is (re-find #"tag IDs do not exist" response))))))))))

(deftest get-job-test
  (testing "GET /api/transform-job/:id"
    (mt/with-premium-features #{:advanced-permissions :transforms-basic}
      (with-transforms-api-users! [user]
        (mt/with-temp [:model/TransformTag tag {:name "test-tag"}
                       :model/TransformJob job {:name     "Test Job"
                                                :schedule "0 0 0 * * ?"}
                       :model/TransformJobTransformTag _ {:job_id (:id job) :tag_id (:id tag) :position 0}]
          (testing "Returns job with hydrated fields"
            (let [response (mt/user-http-request user :get 200 (str "transform-job/" (:id job)))]
              (is (= (:id job) (:id response)))
              (is (= "Test Job" (:name response)))
              (is (= [(:id tag)] (:tag_ids response)))
              (is (true? (:active response)))
              (is (nil? (:last_run response)))))
          (testing "Returns 404 for non-existent job"
            (mt/user-http-request user :get 404 "transform-job/999999")))))))

(deftest get-job-transforms-test
  (testing "GET /api/transform-job/:id/transforms"
    (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
      (with-transforms-api-users! [user]
        (let [user-id (mt/user->id user)]
          (mt/with-temp [:model/Transform {transform1-id :id} {:name "tr1" :creator_id user-id}
                         :model/Transform {transform2-id :id} {:name "tr2" :creator_id user-id}
                         :model/Transform _transform3 {}
                         :model/TransformTag {tag-id :id} {}
                         :model/TransformTransformTag _ {:transform_id transform1-id :tag_id tag-id :position 0}
                         :model/TransformTransformTag _ {:transform_id transform2-id :tag_id tag-id :position 0}
                         :model/TransformJob {job-id :id} {}
                         :model/TransformJobTransformTag _ {:job_id job-id :tag_id tag-id :position 0}]
            (testing "Returns the transforms of the job"
              (let [response (mt/user-http-request user :get 200 (str "transform-job/" job-id "/transforms"))]
                (is (=? [{:id transform1-id, :name "tr1"} {:id transform2-id, :name "tr2"}]
                        (sort-by :id response)))
                (testing "Response hydrates creator"
                  (is (every? #(map? (:creator %)) response))
                  (is (every? #(= user-id (get-in % [:creator :id])) response)))))
            (testing "Returns 404 for non-existent job"
              (mt/user-http-request user :get 404 "transform-job/999999/transforms"))))))))

(deftest list-jobs-test
  (testing "GET /api/transform-job"
    (mt/with-premium-features #{:advanced-permissions :transforms-basic}
      (with-transforms-api-users! [user]
        (let [at-5-second-schedule "5 * * * * ?"]
          (mt/with-temp [:model/TransformTag {t1-id :id} {:name "test-tag"}
                         :model/TransformTag {t2-id :id} {:name "second test-tag"}
                         :model/TransformJob {j1-id :id} {:name "Job 1" :schedule at-5-second-schedule}
                         :model/TransformJob {j2-id :id} {:name "Job 2" :schedule "0 0 0 * * ?"}
                         :model/TransformJob {j3-id :id} {:name "Job 3" :schedule "0 0 0 * * ?"}
                         :model/TransformJobTransformTag _ {:job_id j1-id :tag_id t1-id :position 0}
                         :model/TransformJobTransformTag _ {:job_id j2-id :tag_id t1-id :position 1}
                         :model/TransformJobTransformTag _ {:job_id j3-id :tag_id t2-id :position 0}
                         :model/TransformJobRun _ {:job_id j1-id :status "timeout" :run_method "cron"
                                                   :start_time (parse-instant "2025-08-25T10:12:11")
                                                   :end_time (parse-instant "2025-08-26T10:52:17")}
                         :model/TransformJobRun _ {:job_id j2-id :status "started" :run_method "manual"
                                                   :start_time (parse-instant "2025-08-26T10:12:11")
                                                   :end_time nil
                                                   :is_active true}]
            (let [our-job-ids #{j1-id j2-id j3-id}
                  returned-jobs (fn [response] (into [] (filter (comp our-job-ids :id)) response))
                  returned-job-ids (fn [response] (into #{} (keep (comp our-job-ids :id)) response))]
              (testing "listing without filtering"
                (let [response (mt/user-http-request user :get 200 "transform-job")]
                  (is (= our-job-ids (returned-job-ids response)))))
              (testing "filtering by tag_ids"
                (let [response (mt/user-http-request user :get 200 "transform-job" :tag-ids [t2-id])]
                  (is (=? [{:schedule "0 0 0 * * ?"
                            :tag_ids [t2-id]
                            :name "Job 3"
                            :id j3-id}]
                          (returned-jobs response)))))
              (testing "filtering by last_run_start_time"
                (let [response (mt/user-http-request user :get 200 "transform-job" :last-run-start-time "2025-08-26~")]
                  (is (= #{j2-id} (returned-job-ids response)))))
              (testing "filtering by last_run_statuses"
                (let [response (mt/user-http-request user :get 200 "transform-job" :last-run-statuses ["started" "succeeded"])]
                  (is (= #{j2-id} (returned-job-ids response)))))
              (testing "filtering by last_run_end_time without scheduled job"
                (let [response (mt/user-http-request user :get 200 "transform-job" :next-run-start-time "2025-08-26~")]
                  (is (= #{} (returned-job-ids response)))))
              (testing "filtering by last_run_end_time with scheduled job"
                (mt/with-temp-scheduler!
                  (transforms.schedule/initialize-job! {:id j1-id, :schedule at-5-second-schedule})
                  (try
                    (let [response (mt/user-http-request user :get 200 "transform-job" :next-run-start-time "2025-08-27~")]
                      (is (=? [{:id j1-id
                                :last_run {:job_id j1-id
                                           :run_method "cron"
                                           :start_time (utc-timestamp "2025-08-25T10:12:11")
                                           :end_time (utc-timestamp "2025-08-26T10:52:17")}
                                :name "Job 1"
                                :next_run {:start_time #"\d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ"}
                                :schedule at-5-second-schedule
                                :tag_ids [t1-id]}]
                              (returned-jobs response))))
                    (finally
                      (transforms.schedule/delete-job! j1-id))))))))))))

(deftest update-job-test
  (testing "PUT /api/transform-job/:id"
    (mt/with-model-cleanup [:model/TransformJob]
      (mt/with-premium-features #{:advanced-permissions :transforms-basic}
        (with-transforms-api-users! [user]
          (mt/with-temp [:model/TransformTag tag1 {:name "tag-1"}
                         :model/TransformTag tag2 {:name "tag-2"}]
            (let [job (mt/user-http-request user :post 200 "transform-job"
                                            {:name "Original" :schedule "0 0 0 * * ?"})]
              (testing "Updates job fields"
                (let [response (mt/user-http-request user :put 200 (str "transform-job/" (:id job))
                                                     {:name        "Updated"
                                                      :description "New Description"
                                                      :schedule    "0 0 */2 * * ?"
                                                      :tag_ids     [(:id tag1) (:id tag2)]})]
                  (is (= "Updated" (:name response)))
                  (is (= "New Description" (:description response)))
                  (is (= "0 0 */2 * * ?" (:schedule response)))
                  (is (= (set [(:id tag1) (:id tag2)]) (set (:tag_ids response))))
                  (is (true? (:can_run response)))
                  (is (not (contains? response :can_execute)))))
              (testing "Validates cron expression"
                (let [response (mt/user-http-request user :put 400 (str "transform-job/" (:id job))
                                                     {:schedule "invalid"})]
                  (is (=? {:errors {:schedule some?}} response)))))))))))

(deftest schedule-must-fire-at-most-once-a-minute-test
  (testing "POST and PUT /api/transform-job refuse a cron that fires more than once a minute or never fires: the
            first runs the job every second, the second never runs it"
    (mt/with-model-cleanup [:model/TransformJob]
      (mt/with-premium-features #{:transforms-basic}
        (let [stored-schedule #(t2/select-one-fn :schedule :model/TransformJob :id %)
              job-count       #(t2/count :model/TransformJob :name [:in ["Every second" "Never"]])
              {job-id :id}    (mt/user-http-request :crowberto :post 200 "transform-job"
                                                    {:name "Daily" :schedule "0 0 3 * * ?"})]
          (testing "premise: a daily schedule is stored"
            (is (= "0 0 3 * * ?" (stored-schedule job-id))))
          (testing "control: a schedule once a minute is accepted"
            (mt/user-http-request :crowberto :put 200 (str "transform-job/" job-id) {:schedule "0 * * * * ?"})
            (is (= "0 * * * * ?" (stored-schedule job-id))))
          (testing "POST refuses a cron that fires every second, and stores no job"
            (is (= "The schedule fires more than once a minute."
                   (mt/user-http-request :crowberto :post 400 "transform-job"
                                         {:name "Every second" :schedule "* * * * * ?"}))))
          (testing "POST refuses a cron whose only date is in the past, and stores no job"
            (is (= "The schedule never fires."
                   (mt/user-http-request :crowberto :post 400 "transform-job"
                                         {:name "Never" :schedule "0 0 0 1 1 ? 2020"}))))
          (is (zero? (job-count)))
          (testing "PUT refuses a cron that fires every second, and the stored schedule stays"
            (is (= "The schedule fires more than once a minute."
                   (mt/user-http-request :crowberto :put 400 (str "transform-job/" job-id) {:schedule "* * * * * ?"})))
            (is (= "0 * * * * ?" (stored-schedule job-id)))))))))

(deftest update-with-the-stored-schedule-test
  (testing "PUT /api/transform-job/:id accepts the stored schedule sent back, whatever it is, and checks any other"
    (mt/with-premium-features #{:transforms-basic}
      (mt/with-temp [:model/TransformJob {job-id :id} {:schedule "* * * * * ?" :active false}]
        (let [put! (fn [status body] (mt/user-http-request :crowberto :put status (str "transform-job/" job-id) body))]
          (is (=? {:name "Renamed"} (put! 200 {:name "Renamed" :schedule "* * * * * ?"})))
          (is (= "The schedule fires more than once a minute." (put! 400 {:schedule "*/2 * * * * ?"}))))))))

(deftest update-job-active-test
  (testing "PUT /api/transform-job/:id can toggle the active flag"
    (mt/with-premium-features #{:advanced-permissions :transforms-basic}
      (with-transforms-api-users! [user]
        (mt/with-temp [:model/TransformJob job {:name "Toggle Me" :schedule "0 0 0 * * ?"}]
          (testing "Defaults to true"
            (is (true? (:active (mt/user-http-request user :get 200 (str "transform-job/" (:id job)))))))
          (testing "Can be set to false"
            (let [response (mt/user-http-request user :put 200 (str "transform-job/" (:id job))
                                                 {:active false})]
              (is (false? (:active response))))
            (is (false? (:active (mt/user-http-request user :get 200 (str "transform-job/" (:id job))))))
            (is (false? (t2/select-one-fn :active :model/TransformJob :id (:id job)))))
          (testing "Can be set back to true"
            (let [response (mt/user-http-request user :put 200 (str "transform-job/" (:id job))
                                                 {:active true})]
              (is (true? (:active response))))
            (is (true? (:active (mt/user-http-request user :get 200 (str "transform-job/" (:id job))))))
            (is (true? (t2/select-one-fn :active :model/TransformJob :id (:id job))))))))))

(deftest update-all-jobs-active-test
  (testing "PUT /api/transform-job/active flips every job's active flag"
    (mt/with-premium-features #{:transforms-basic}
      (mt/with-temp [:model/TransformJob job-1 {:name "Job 1" :schedule "0 0 0 * * ?"}
                     :model/TransformJob job-2 {:name "Job 2" :schedule "0 0 0 * * ?" :active false}
                     :model/TransformJob job-3 {:name "Job 3" :schedule "0 0 0 * * ?"}]
        (let [job-ids       [(:id job-1) (:id job-2) (:id job-3)]
              active-by-id  (fn [] (t2/select-fn->fn :id :active :model/TransformJob :id [:in job-ids]))]
          (testing "Deactivates all jobs"
            (let [pending (t2/count :model/TransformJob :active true)]
              (is (=? {:updated pending :failed zero?}
                      (mt/user-http-request :crowberto :put 200 "transform-job/active" {:active false}))))
            (is (every? false? (vals (active-by-id)))))
          (testing "Reactivates all jobs"
            (let [pending (t2/count :model/TransformJob :active false)]
              (is (=? {:updated pending :failed zero?}
                      (mt/user-http-request :crowberto :put 200 "transform-job/active" {:active true}))))
            (is (every? true? (vals (active-by-id))))))))))

(deftest update-all-jobs-active-counts-test
  (testing "PUT /api/transform-job/active reports :failed for jobs whose flip raises"
    (mt/with-premium-features #{:transforms-basic}
      (mt/with-temp [:model/TransformJob _       {:name "OK" :schedule "0 0 0 * * ?"}
                     :model/TransformJob job-bad {:name "Boom" :schedule "0 0 0 * * ?"}]
        (let [orig (mt/original-fn #'transforms.schedule/delete-trigger!)]
          (mt/with-dynamic-fn-redefs [transforms.schedule/delete-trigger!
                                      (fn [job-id]
                                        (if (= job-id (:id job-bad))
                                          (throw (ex-info "boom" {}))
                                          (orig job-id)))]
            (is (=? {:updated #(<= 1 %)
                     :failed  #(<= 1 %)}
                    (mt/user-http-request :crowberto :put 200 "transform-job/active" {:active false})))))))))

(deftest update-all-jobs-active-permissions-test
  (testing "PUT /api/transform-job/active requires superuser"
    (mt/with-premium-features #{:transforms-basic}
      (mt/user-http-request :rasta :put 403 "transform-job/active" {:active false}))
    (testing "data analysts are also rejected"
      (mt/with-data-analyst-role! (mt/user->id :lucky)
        (mt/with-premium-features #{:advanced-permissions :transforms-basic}
          (mt/user-http-request :lucky :put 403 "transform-job/active" {:active false}))))))

(deftest active-trigger-lifecycle-test
  (testing "PUT /api/transform-job/:id syncs the Quartz trigger with :active"
    (mt/with-premium-features #{:advanced-permissions :transforms-basic}
      (with-transforms-api-users! [user]
        (mt/with-temp-scheduler!
          (mt/with-temp [:model/TransformJob job {:name "Triggered" :schedule "0 0 0 * * ?"}]
            ;; with-temp doesn't run the API's create handler, so seed the trigger ourselves to
            ;; mirror the post-create state.
            (transforms.schedule/initialize-job! job)
            (try
              (testing "Deactivating removes the trigger"
                (mt/user-http-request user :put 200 (str "transform-job/" (:id job))
                                      {:active false})
                (is (nil? (transforms.schedule/existing-trigger (:id job)))))
              (testing "Reactivating recreates the trigger from the stored schedule"
                (mt/user-http-request user :put 200 (str "transform-job/" (:id job))
                                      {:active true})
                (is (some? (transforms.schedule/existing-trigger (:id job)))))
              (testing "Schedule edits on an inactive job do not resurrect the trigger"
                (mt/user-http-request user :put 200 (str "transform-job/" (:id job))
                                      {:active false})
                (mt/user-http-request user :put 200 (str "transform-job/" (:id job))
                                      {:schedule "0 0 1 * * ?"})
                (is (nil? (transforms.schedule/existing-trigger (:id job))))
                (testing "but the new schedule is persisted in the DB"
                  (is (= "0 0 1 * * ?" (t2/select-one-fn :schedule :model/TransformJob :id (:id job)))))
                (testing "and reactivating builds a trigger using the updated schedule"
                  (mt/user-http-request user :put 200 (str "transform-job/" (:id job))
                                        {:active true})
                  (is (= "0 0 1 * * ?" (:schedule (transforms.schedule/existing-trigger (:id job)))))))
              (finally
                (transforms.schedule/delete-job! (:id job))))))))))

(deftest active-bulk-trigger-lifecycle-test
  (testing "PUT /api/transform-job/active syncs every job's Quartz trigger"
    (mt/with-premium-features #{:transforms-basic}
      (mt/with-temp-scheduler!
        (mt/with-temp [:model/TransformJob job-1 {:name "Bulk 1" :schedule "0 0 0 * * ?"}
                       :model/TransformJob job-2 {:name "Bulk 2" :schedule "0 0 0 * * ?"}]
          (let [job-ids [(:id job-1) (:id job-2)]]
            (run! transforms.schedule/initialize-job! [job-1 job-2])
            (try
              (testing "Bulk deactivate clears triggers for all flipped jobs"
                (mt/user-http-request :crowberto :put 200 "transform-job/active" {:active false})
                (is (every? nil? (map transforms.schedule/existing-trigger job-ids))))
              (testing "Bulk activate rebuilds triggers"
                (mt/user-http-request :crowberto :put 200 "transform-job/active" {:active true})
                (is (every? some? (map transforms.schedule/existing-trigger job-ids))))
              (finally
                (run! transforms.schedule/delete-job! job-ids)))))))))

(deftest update-job-remove-tags-test
  (testing "PUT /api/transform-job/:id"
    (mt/with-premium-features #{:advanced-permissions :transforms-basic}
      (with-transforms-api-users! [user]
        (testing "should be able to remove all tags from a job"
          (mt/with-temp [:model/TransformTag tag {}
                         :model/TransformJob job {}
                         :model/TransformJobTransformTag _ {:job_id (:id job) :tag_id (:id tag) :position 0}]
            (let [response (mt/user-http-request user :put 200 (str "transform-job/" (:id job))
                                                 {:tag_ids []})]
              (is (= [] (:tag_ids response))))))))))

(deftest delete-job-test
  (testing "DELETE /api/transform-job/:id"
    (mt/with-premium-features #{:advanced-permissions :transforms-basic}
      (with-transforms-api-users! [user]
        (mt/with-temp [:model/TransformJob job {:name "To Delete" :schedule "0 0 0 * * ?"}]
          (testing "Deletes job"
            (mt/user-http-request user :delete 204 (str "transform-job/" (:id job)))
            (is (nil? (t2/select-one :model/TransformJob :id (:id job)))))
          (testing "Returns 404 for non-existent job"
            (mt/user-http-request user :delete 404 "transform-job/999999")))))))

(deftest execute-job-test
  (testing "POST /api/transform-job/:id/run"
    (mt/with-premium-features #{:advanced-permissions :transforms-basic}
      (with-transforms-api-users! [user]
        (testing "returns the created run id"
          (mt/with-model-cleanup [:model/TransformJobRun]
            (mt/with-temp [:model/TransformTag tag {:name "execute-test-tag"}
                           :model/TransformJob job {:name "To Execute" :schedule "0 0 0 * * ?"}
                           :model/TransformJobTransformTag _ {:job_id (:id job) :tag_id (:id tag) :position 0}
                           :model/Transform transform {:name "To Run"}
                           :model/TransformTransformTag _ {:transform_id (:id transform) :tag_id (:id tag) :position 0}]
              (let [called (promise)]
                (mt/with-dynamic-fn-redefs [jobs/run-transforms! (fn [run-id & _]
                                                                   (deliver called run-id)
                                                                   {::jobs/status :succeeded})]
                  (let [response (mt/user-http-request user :post 202 (str "transform-job/" (:id job) "/run"))]
                    (is (= "Job run started" (:message response)))
                    (is (pos-int? (:job_run_id response)))
                    (is (= (:job_run_id response) (deref called 5000 ::timed-out)))
                    (let [run (t2/select-one :model/TransformJobRun :id (:job_run_id response))]
                      (is (= (:id job) (:job_id run)))
                      (testing "the job's name and entity_id are snapshotted on the run"
                        (is (= "To Execute" (:job_name run)))
                        (is (= (:entity_id job) (:job_entity_id run)))))))))))
        (testing "returns a nil run id when the job has no transforms"
          (mt/with-temp [:model/TransformTag tag {:name "empty-job-tag"}
                         :model/TransformJob job {:name "Empty Job" :schedule "0 0 0 * * ?"}
                         :model/TransformJobTransformTag _ {:job_id (:id job) :tag_id (:id tag) :position 0}]
            (let [response (mt/user-http-request user :post 202 (str "transform-job/" (:id job) "/run"))]
              (is (nil? (:job_run_id response))))))
        (testing "refuses job without tags and starts nothing"
          (mt/with-temp [:model/TransformJob job {:name "Untagged Job" :schedule "0 0 0 * * ?"}]
            (is (false? (:can_run (mt/user-http-request user :get 200 (str "transform-job/" (:id job))))))
            (mt/user-http-request user :post 403 (str "transform-job/" (:id job) "/run"))
            (is (not (t2/exists? :model/TransformJobRun :job_id (:id job))))))
        (testing "returns a nil run id when the job is already running"
          (mt/with-temp [:model/TransformTag tag {:name "busy-job-tag"}
                         :model/TransformJob job {:name "Busy Job" :schedule "0 0 0 * * ?"}
                         :model/TransformJobTransformTag _ {:job_id (:id job) :tag_id (:id tag) :position 0}
                         :model/TransformJobRun _ {:job_id     (:id job)
                                                   :status     "started"
                                                   :is_active  true
                                                   :run_method "manual"
                                                   :start_time (parse-instant "2025-09-01T10:00:00")}]
            (let [response (mt/user-http-request user :post 202 (str "transform-job/" (:id job) "/run"))]
              (is (nil? (:job_run_id response))))))))))

(deftest permissions-test
  (testing "All endpoints require transform permissions"
    (mt/with-premium-features #{:transforms-basic}
      (mt/with-temp [:model/TransformJob job {:name "Test" :schedule "0 0 0 * * ?"}]
        (mt/user-http-request :rasta :post 403 "transform-job"
                              {:name "New" :schedule "0 0 0 * * ?"})
        (mt/user-http-request :rasta :get 403 "transform-job")
        (mt/user-http-request :rasta :get 403 (str "transform-job/" (:id job)))
        (mt/user-http-request :rasta :put 403 (str "transform-job/" (:id job))
                              {:name "Updated"})
        (mt/user-http-request :rasta :delete 403 (str "transform-job/" (:id job)))
        (mt/user-http-request :rasta :post 403 (str "transform-job/" (:id job) "/run"))))))

(deftest run-job-in-worktree-test
  (when config/ee-available?
    (worktree.tu/with-worktree [worktree-id]
      (mt/with-additional-premium-features #{:transforms-basic}
        (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
          (testing "job in default worktree has can_run true"
            (mt/with-temp [:model/TransformTag             {main-tag-id :id} {}
                           :model/TransformJob             {main-job-id :id} {}
                           :model/TransformJobTransformTag _                 {:job_id   main-job-id
                                                                              :tag_id   main-tag-id
                                                                              :position 0}]
              (is (=? {:id main-job-id :can_run true}
                      (mt/user-http-request :crowberto :get 200 (str "transform-job/" main-job-id))))))
          (mdb/with-worktree-scope worktree-id
            (mt/with-temp [:model/TransformTag             {tag-id :id} {}
                           :model/TransformJob             {job-id :id} {}
                           :model/TransformJobTransformTag _            {:job_id job-id :tag_id tag-id :position 0}]
              (let [opts (worktree.tu/worktree-request-options worktree-id)]
                (testing "worktree job can be read but not run"
                  (is (=? {:id job-id :can_run false}
                          (mt/user-http-request :crowberto :get 200 (str "transform-job/" job-id) opts)))
                  (is (=? [{:id job-id :can_run false}]
                          (filter #(= job-id (:id %))
                                  (mt/user-http-request :crowberto :get 200 "transform-job" opts)))))
                (testing "run in worktree is refused and starts nothing"
                  (mt/user-http-request :crowberto :post 403 (str "transform-job/" job-id "/run") opts)
                  (is (not (t2/exists? :model/TransformJobRun :job_id job-id)))))))
          (testing "cancel in worktree is refused and leaves run going"
            (mt/with-temp [:model/TransformJob    {job-id :id} {}
                           :model/TransformJobRun {run-id :id} {:job_id     job-id
                                                                :status     "started"
                                                                :is_active  true
                                                                :run_method "manual"
                                                                :start_time (parse-instant "2025-09-01T10:00:00")}]
              (mt/user-http-request :crowberto :post 403 (str "transform-job/" job-id "/runs/" run-id "/cancel")
                                    (worktree.tu/worktree-request-options worktree-id))
              (is (= :started (t2/select-one-fn :status :model/TransformJobRun :id run-id))))))))))

;;; +------------------------------------------------------------------------------------------------------------------+
;;; |                                       GET /api/transform-job/:job-id/runs                                        |
;;; +------------------------------------------------------------------------------------------------------------------+

(deftest get-job-runs-test
  (testing "GET /api/transform-job/:job-id/runs"
    (mt/with-premium-features #{:advanced-permissions :transforms-basic}
      (with-transforms-api-users! [user]
        (mt/with-temp [:model/TransformJob {job-id :id} {:name "Run History Job" :schedule "0 0 0 * * ?"}
                       :model/TransformJobRun {r1-id :id} {:job_id     job-id
                                                           :status     "succeeded"
                                                           :run_method "cron"
                                                           :start_time (parse-instant "2025-09-01T10:00:00")
                                                           :end_time   (parse-instant "2025-09-01T10:05:00")}
                       :model/TransformJobRun {r2-id :id} {:job_id     job-id
                                                           :status     "failed"
                                                           :run_method "manual"
                                                           :start_time (parse-instant "2025-09-02T10:00:00")
                                                           :end_time   (parse-instant "2025-09-02T10:01:00")
                                                           :message    "Something broke"}
                       :model/TransformJobRun _           {:job_id     job-id
                                                           :status     "started"
                                                           :run_method "cron"
                                                           :start_time (parse-instant "2025-09-03T10:00:00")
                                                           :is_active  true}]
          (testing "returns paginated runs for a job"
            (let [response (mt/user-http-request user :get 200 (str "transform-job/" job-id "/runs"))
                  ids      (into #{} (map :id) (:data response))]
              (is (contains? ids r1-id))
              (is (contains? ids r2-id))
              (is (= 3 (:total response)))
              (is (= 3 (count (:data response))))
              (is (pos? (:limit response)))
              (is (integer? (:offset response)))))
          (testing "filters by status"
            (let [response (mt/user-http-request user :get 200
                                                 (str "transform-job/" job-id "/runs")
                                                 :status "failed")]
              (is (= [r2-id] (map :id (:data response))))
              (is (= 1 (:total response)))))
          (testing "filters by run-method"
            (let [response (mt/user-http-request user :get 200
                                                 (str "transform-job/" job-id "/runs")
                                                 :run-method "manual")]
              (is (= [r2-id] (map :id (:data response))))
              (is (= 1 (:total response)))))
          (testing "filters by start-time"
            (let [response (mt/user-http-request user :get 200
                                                 (str "transform-job/" job-id "/runs")
                                                 :start-time "2025-09-01")]
              (is (= [r1-id] (map :id (:data response))))
              (is (= 1 (:total response)))))
          (testing "sorts by start_time asc"
            (let [response (mt/user-http-request user :get 200
                                                 (str "transform-job/" job-id "/runs")
                                                 :sort-column "start_time"
                                                 :sort-direction "asc")]
              (is (= r1-id (-> response :data first :id)))))
          (testing "response shape"
            (let [run (first (filter #(= r1-id (:id %))
                                     (:data (mt/user-http-request user :get 200
                                                                  (str "transform-job/" job-id "/runs")))))]
              (is (= job-id (:job_id run)))
              (is (= "cron" (:run_method run)))
              (is (= "succeeded" (:status run)))
              (is (= (utc-timestamp "2025-09-01T10:00:00") (:start_time run)))
              (is (= (utc-timestamp "2025-09-01T10:05:00") (:end_time run)))))
          (testing "returns 404 for non-existent job"
            (mt/user-http-request user :get 404 "transform-job/999999/runs"))
          (testing "does not return runs from other jobs"
            (mt/with-temp [:model/TransformJob {other-job-id :id} {:name "Other Job" :schedule "0 0 0 * * ?"}
                           :model/TransformJobRun _ {:job_id     other-job-id
                                                     :status     "succeeded"
                                                     :run_method "cron"
                                                     :start_time (parse-instant "2025-09-04T10:00:00")}]
              (let [response (mt/user-http-request user :get 200
                                                   (str "transform-job/" job-id "/runs"))]
                (is (every? #(= job-id (:job_id %)) (:data response)))))))))))

(deftest get-job-runs-requires-auth-test
  (testing "GET /api/transform-job/:job-id/runs requires data-analyst role"
    (mt/with-premium-features #{:transforms-basic}
      (mt/with-temp [:model/TransformJob {job-id :id} {:name "Auth Test" :schedule "0 0 0 * * ?"}]
        (mt/user-http-request :rasta :get 403 (str "transform-job/" job-id "/runs"))))))

;;; +------------------------------------------------------------------------------------------------------------------+
;;; |                               GET /api/transform-job/:job-id/runs/:run-id/transform-runs                         |
;;; +------------------------------------------------------------------------------------------------------------------+

(deftest get-job-run-transform-runs-test
  (testing "GET /api/transform-job/:job-id/runs/:run-id/transform-runs"
    (mt/with-premium-features #{:advanced-permissions :transforms-basic}
      (with-transforms-api-users! [user]
        (let [user-id (mt/user->id user)]
          (mt/with-temp [:model/TransformJob {job-id :id} {:name "Drill-down Job" :schedule "0 0 0 * * ?"}
                         :model/TransformJobRun {run-id :id} {:job_id     job-id
                                                              :status     "failed"
                                                              :run_method "cron"
                                                              :start_time (parse-instant "2025-09-01T10:00:00")}
                         :model/Transform {t1-id :id} {:name "TR1" :creator_id user-id}
                         :model/Transform {t2-id :id} {:name "TR2" :creator_id user-id}
                         :model/TransformRun {tr1-id :id} {:transform_id   t1-id
                                                           :job_run_id     run-id
                                                           :status         "succeeded"
                                                           :run_method     "cron"
                                                           :transform_name "TR1"
                                                           :start_time     (parse-instant "2025-09-01T10:00:00")
                                                           :end_time       (parse-instant "2025-09-01T10:02:00")}
                         :model/TransformRun {tr2-id :id} {:transform_id   t2-id
                                                           :job_run_id     run-id
                                                           :status         "failed"
                                                           :run_method     "cron"
                                                           :transform_name "TR2"
                                                           :start_time     (parse-instant "2025-09-01T10:02:00")
                                                           :end_time       (parse-instant "2025-09-01T10:03:00")
                                                           :message        "Query failed"}
                         :model/TransformRun _ {:transform_id   t1-id
                                                :job_run_id     nil
                                                :status         "succeeded"
                                                :run_method     "manual"
                                                :transform_name "TR1"
                                                :start_time     (parse-instant "2025-08-01T10:00:00")}]
            (testing "returns transform runs for the job run"
              (let [response (mt/user-http-request user :get 200
                                                   (str "transform-job/" job-id "/runs/" run-id "/transform-runs"))]
                (is (= #{tr1-id tr2-id} (into #{} (map :id) response)))
                (is (= 2 (count response)))))
            (testing "response shape"
              (let [response (mt/user-http-request user :get 200
                                                   (str "transform-job/" job-id "/runs/" run-id "/transform-runs"))
                    tr1      (first (filter #(= tr1-id (:id %)) response))]
                (is (= t1-id (:transform_id tr1)))
                (is (= run-id (:job_run_id tr1)))
                (is (= "cron" (:run_method tr1)))
                (is (= "succeeded" (:status tr1)))
                (is (= "TR1" (:transform_name tr1)))))
            (testing "orders by start_time ascending"
              (let [response (mt/user-http-request user :get 200
                                                   (str "transform-job/" job-id "/runs/" run-id "/transform-runs"))]
                (is (= [tr1-id tr2-id] (map :id response)))))
            (testing "does not include transform runs from other job runs"
              (mt/with-temp [:model/TransformJobRun {other-run-id :id} {:job_id     job-id
                                                                        :status     "succeeded"
                                                                        :run_method "cron"
                                                                        :start_time (parse-instant "2025-09-02T10:00:00")}
                             :model/TransformRun _ {:transform_id   t1-id
                                                    :job_run_id     other-run-id
                                                    :status         "succeeded"
                                                    :run_method     "cron"
                                                    :transform_name "TR1"
                                                    :start_time     (parse-instant "2025-09-02T10:00:00")}]
                (let [response (mt/user-http-request user :get 200
                                                     (str "transform-job/" job-id "/runs/" run-id "/transform-runs"))]
                  (is (every? #(= run-id (:job_run_id %)) response)))))
            (testing "returns 404 for non-existent job"
              (mt/user-http-request user :get 404
                                    (str "transform-job/999999/runs/" run-id "/transform-runs")))
            (testing "returns 404 for non-existent run"
              (mt/user-http-request user :get 404
                                    (str "transform-job/" job-id "/runs/999999/transform-runs")))
            (testing "returns 404 when run does not belong to job"
              (mt/with-temp [:model/TransformJob {other-job-id :id} {:name "Other" :schedule "0 0 0 * * ?"}]
                (mt/user-http-request user :get 404
                                      (str "transform-job/" other-job-id "/runs/" run-id "/transform-runs"))))))))))

(deftest get-job-run-transform-runs-requires-auth-test
  (testing "GET /api/transform-job/:job-id/runs/:run-id/transform-runs requires data-analyst role"
    (mt/with-premium-features #{:transforms-basic}
      (mt/with-temp [:model/TransformJob {job-id :id} {:name "Auth Test" :schedule "0 0 0 * * ?"}
                     :model/TransformJobRun {run-id :id} {:job_id     job-id
                                                          :status     "succeeded"
                                                          :run_method "cron"
                                                          :start_time (parse-instant "2025-09-01T10:00:00")}]
        (mt/user-http-request :rasta :get 403
                              (str "transform-job/" job-id "/runs/" run-id "/transform-runs"))))))

;;; +------------------------------------------------------------------------------------------------------------------+
;;; |                                 POST /api/transform-job/:job-id/runs/:run-id/cancel                               |
;;; +------------------------------------------------------------------------------------------------------------------+

(deftest cancel-job-run-test
  (testing "POST /api/transform-job/:job-id/runs/:run-id/cancel"
    (mt/with-premium-features #{:advanced-permissions :transforms-basic}
      (with-transforms-api-users! [user]
        (testing "cancels an active job run and requests cancellation of its active members"
          (mt/with-temp [:model/TransformJob {job-id :id} {:name "Cancel Job" :schedule "0 0 0 * * ?"}
                         :model/TransformJobRun {run-id :id} {:job_id     job-id
                                                              :status     "started"
                                                              :is_active  true
                                                              :run_method "manual"
                                                              :start_time (parse-instant "2025-09-01T10:00:00")}
                         :model/Transform {t1-id :id} {:name "TR1"}
                         :model/TransformRun {member-id :id} {:transform_id t1-id
                                                              :job_run_id   run-id
                                                              :status       "started"
                                                              :is_active    true
                                                              :run_method   "cron"
                                                              :start_time   (parse-instant "2025-09-01T10:00:00")
                                                              :end_time     nil}]
            (mt/user-http-request user :post 204 (str "transform-job/" job-id "/runs/" run-id "/cancel"))
            (let [run (t2/select-one :model/TransformJobRun :id run-id)]
              (is (= :canceled (:status run)))
              (is (nil? (:is_active run)))
              (is (some? (:end_time run))))
            (testing "a cancelation row is recorded for the still-running member"
              (is (t2/exists? :model/TransformRunCancelation :run_id member-id)))))
        (testing "returns 400 when the run has already finished"
          (mt/with-temp [:model/TransformJob {job-id :id} {:name "Cancel Job" :schedule "0 0 0 * * ?"}
                         :model/TransformJobRun {run-id :id} {:job_id     job-id
                                                              :status     "succeeded"
                                                              :run_method "cron"
                                                              :start_time (parse-instant "2025-09-01T10:00:00")
                                                              :end_time   (parse-instant "2025-09-01T10:05:00")}]
            (mt/user-http-request user :post 400 (str "transform-job/" job-id "/runs/" run-id "/cancel"))
            (is (= :succeeded (:status (t2/select-one :model/TransformJobRun :id run-id)))
                "a finished run is never resurrected into a canceled state")))
        (testing "returns 404 for a non-existent job or run, or a run of another job"
          (mt/with-temp [:model/TransformJob {job-id :id} {:name "Cancel Job" :schedule "0 0 0 * * ?"}
                         :model/TransformJob {other-job-id :id} {:name "Other Job" :schedule "0 0 0 * * ?"}
                         :model/TransformJobRun {run-id :id} {:job_id     job-id
                                                              :status     "started"
                                                              :is_active  true
                                                              :run_method "manual"
                                                              :start_time (parse-instant "2025-09-01T10:00:00")}]
            (mt/user-http-request user :post 404 (str "transform-job/999999/runs/" run-id "/cancel"))
            (mt/user-http-request user :post 404 (str "transform-job/" job-id "/runs/999999/cancel"))
            (mt/user-http-request user :post 404 (str "transform-job/" other-job-id "/runs/" run-id "/cancel"))))))))

(deftest cancel-job-run-requires-read-permission-test
  (testing "POST /api/transform-job/:job-id/runs/:run-id/cancel requires read permission on the job"
    (mt/with-premium-features #{:transforms-basic}
      (mt/with-temp [:model/TransformJob {job-id :id} {:name "Auth Test" :schedule "0 0 0 * * ?"}
                     :model/TransformJobRun {run-id :id} {:job_id     job-id
                                                          :status     "started"
                                                          :is_active  true
                                                          :run_method "manual"
                                                          :start_time (parse-instant "2025-09-01T10:00:00")}]
        (mt/user-http-request :rasta :post 403
                              (str "transform-job/" job-id "/runs/" run-id "/cancel"))))))

(deftest job-run-endpoints-need-read-access-to-job-test
  (testing "running a job and canceling its run need read access to the job, not write access"
    (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
      (mt/with-premium-features #{:advanced-permissions :transforms-basic}
        (mt/with-temp [:model/Transform                {transform-id :id} {:name "Tagged"}
                       :model/TransformTag             {tag-id :id}       {:name "job run check tag"}
                       :model/TransformTransformTag    _                  {:transform_id transform-id :tag_id tag-id :position 0}
                       :model/TransformJob             {job-id :id}       {:name "Run Check" :schedule "0 0 0 * * ?"}
                       :model/TransformJobTransformTag _                  {:job_id job-id :tag_id tag-id :position 0}
                       :model/TransformJobRun          {run-id :id}       {:job_id     job-id
                                                                           :status     "started"
                                                                           :is_active  true
                                                                           :run_method "manual"
                                                                           :start_time (parse-instant "2025-09-01T10:00:00")}]
          (testing "a user who cannot read the job"
            (mt/user-http-request :rasta :post 403 (str "transform-job/" job-id "/run"))
            (mt/user-http-request :rasta :post 403 (str "transform-job/" job-id "/runs/" run-id "/cancel")))
          (testing "a missing job"
            (mt/user-http-request :crowberto :post 404 (str "transform-job/" Integer/MAX_VALUE "/run")))
          (mt/when-ee-evailable
           (mt/with-data-analyst-role! (mt/user->id :lucky)
             (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/transforms :no}
               (testing "premise: the analyst cannot write the job"
                 (mt/user-http-request :lucky :put 403 (str "transform-job/" job-id) {:name "Renamed"}))
               (testing "responses say the analyst may run the job"
                 (is (true? (:can_run (mt/user-http-request :lucky :get 200 (str "transform-job/" job-id)))))
                 (is (true? (:can_run (some #(when (= job-id (:id %)) %)
                                            (mt/user-http-request :lucky :get 200 "transform-job"))))))
               (testing "an analyst who reads the job, on an instance where remote sync keeps synced content read-only"
                 (mt/with-dynamic-fn-redefs [remote-sync/current-worktree-read-only? (constantly true)]
                   (mt/user-http-request :lucky :post 204 (str "transform-job/" job-id "/runs/" run-id "/cancel"))
                   (is (= :canceled (t2/select-one-fn :status :model/TransformJobRun :id run-id)))
                   (mt/with-model-cleanup [:model/TransformJobRun]
                     (mt/with-dynamic-fn-redefs [jobs/run-transforms! (fn [& _] {::jobs/status :succeeded})]
                       (is (pos-int? (:job_run_id (mt/user-http-request :lucky :post 202
                                                                        (str "transform-job/" job-id "/run")))))))))))))))))

(deftest job-can-write-agrees-with-job-update-test
  (testing "GET /api/transform-job/:id and GET /api/transform-job say whether PUT /api/transform-job/:id accepts the user"
    (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
      (mt/with-premium-features #{:advanced-permissions :transforms-basic}
        (mt/with-temp [:model/Transform                {transform-id :id} {:name "Tagged"}
                       :model/TransformTag             {tag-id :id}       {:name "job write check tag"}
                       :model/TransformTransformTag    _                  {:transform_id transform-id :tag_id tag-id :position 0}
                       :model/TransformJob             {tagged-id :id}    {:name "Tagged Job" :schedule "0 0 0 * * ?"}
                       :model/TransformJobTransformTag _                  {:job_id tagged-id :tag_id tag-id :position 0}
                       :model/TransformJob             {untagged-id :id}  {:name "Untagged Job" :schedule "0 0 0 * * ?"}]
          (let [can-write (fn [user job-id]
                            [(:can_write (mt/user-http-request user :get 200 (str "transform-job/" job-id)))
                             (:can_write (some #(when (= job-id (:id %)) %)
                                               (mt/user-http-request user :get 200 "transform-job")))])
                update!   (fn [user status job-id]
                            (mt/user-http-request user :put status (str "transform-job/" job-id) {:description "Write check"}))]
            (testing "a superuser"
              (is (= [true true] (can-write :crowberto tagged-id)))
              (update! :crowberto 200 tagged-id))
            (mt/when-ee-evailable
             (mt/with-data-analyst-role! (mt/user->id :lucky)
               (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/transforms :no}
                 (testing "an analyst who cannot write a transform the job runs"
                   (is (= [false false] (can-write :lucky tagged-id)))
                   (update! :lucky 403 tagged-id))
                 (testing "an analyst, for a job with no tags"
                   (is (= [true true] (can-write :lucky untagged-id)))
                   (update! :lucky 200 untagged-id)))))))))))

(deftest list-jobs-statement-count-test
  (testing "GET /api/transform-job hydrates its permission keys with no statement per job"
    (mt/with-premium-features #{:advanced-permissions :transforms-basic}
      (mt/with-temp [:model/TransformJob _ {:name "Count 1" :schedule "0 0 0 * * ?"}
                     :model/TransformJob _ {:name "Count 2" :schedule "0 0 0 * * ?"}
                     :model/TransformJob _ {:name "Count 3" :schedule "0 0 0 * * ?"}]
        (mt/with-test-user :crowberto
          (let [count-list (fn []
                             (t2/with-call-count [call-count]
                               (doall (t2/hydrate (vec (t2/select :model/TransformJob)) :tag_ids :last_run :can_run :can_write))
                               (call-count)))
                few        (count-list)]
            (mt/with-temp [:model/TransformJob _ {:name "Count 4" :schedule "0 0 0 * * ?"}
                           :model/TransformJob _ {:name "Count 5" :schedule "0 0 0 * * ?"}
                           :model/TransformJob _ {:name "Count 6" :schedule "0 0 0 * * ?"}]
              (is (= few (count-list))))))))))

(deftest built-in-jobs-and-tags-seeded-test
  (testing "the built-in Hourly/Daily/Weekly/Monthly jobs and tags are pre-seeded (migration data)"
    ;; Looked up by :name (stable) rather than :entity_id/:built_in_type: editing a built-in job in
    ;; any way (even flipping :active, see update-all-jobs-active-test) permanently clears
    ;; :built_in_type per metabase.transforms.models.transform-job's before-update hook ("never
    ;; translate again"), so :built_in_type is not a stable signal once other tests in this
    ;; JVM/app-db have exercised the update path on these rows. Names, seeded once in
    ;; 057_update_migrations.yaml, remain stable.
    (doseq [[job-name tag-name] [["Hourly job"  "hourly"]
                                 ["Daily job"   "daily"]
                                 ["Weekly job"  "weekly"]
                                 ["Monthly job" "monthly"]]]
      (let [job (t2/select-one :model/TransformJob :name job-name)
            tag (t2/select-one :model/TransformTag :name tag-name)]
        (is (some? job) (str "missing built-in job " job-name))
        (is (some? tag) (str "missing built-in tag " tag-name))
        (is (seq (:schedule job)) (str job-name " should carry a schedule"))
        (is (t2/exists? :model/TransformJobTransformTag :job_id (:id job) :tag_id (:id tag))
            (str job-name " should be linked to the " tag-name " tag"))))))

(mt/when-ee-evailable
 (deftest job-transforms-statement-count-test
   (mt/with-premium-features #{:advanced-permissions :transforms-basic :transforms-python :hosting}
     (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
       (mt/with-model-cleanup [:model/Transform :model/TransformJob]
         (with-transforms-api-users! [user]
           (mt/with-temp [:model/TransformTag {tag-id :id} {:name "job transforms count tag"}
                          :model/TransformJob {job-id :id} {:name "job transforms count job" :schedule "0 0 0 * * ?"}
                          :model/TransformJobTransformTag _ {:job_id job-id :tag_id tag-id :position 1}]
             (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/transforms     :yes
                                                                           :perms/create-queries :query-builder-and-native}
               (let [[few many] (transforms.tu/statements-at-two-sizes
                                 (fn [n]
                                   (transforms.tu/create-count-test-transforms! n {:tag_ids [tag-id] :source {:type :python :source-tables [] :body "pass"}})
                                   #(mt/user-http-request user :get 200 (format "transform-job/%d/transforms" job-id)))
                                 #(t2/update! (t2/table-name :model/Transform) {:table_dependencies nil}))]
                 (is (= few many)))))))))))

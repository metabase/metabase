(ns ^:mb/driver-tests metabase.transforms.jobs-drivers-test
  "The tests from [[metabase.transforms.jobs-test]] that exercise database drivers."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.driver :as driver]
   [metabase.driver.sql.util :as sql.u]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.notification.seed :as notification.seed]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.test :as mt]
   [metabase.test.util.thread-local :as tu.thread-local]
   [metabase.transforms.jobs :as jobs]
   [metabase.transforms.models.job-run :as transforms.job-run]
   [metabase.transforms.test-dataset :as transforms-dataset]
   [metabase.transforms.test-util :refer [transform-run-timeout-seconds with-transform-cleanup!]]
   [metabase.transforms.util :as transforms.u]
   [toucan2.core :as t2])
  (:import
   (java.util.concurrent CyclicBarrier TimeUnit)))

(set! *warn-on-reflection* true)

(deftest job-run-boom-test
  (mt/with-premium-features #{:transforms-basic}
    (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
      (mt/dataset transforms-dataset/transforms-test
        (mt/with-model-cleanup [:model/Notification
                                :model/TransformJobRun]
          (mt/with-fake-inbox
            (notification.seed/seed-notification!)
            (let [mp (mt/metadata-provider)
                  table (t2/select-one :model/Table :id (mt/id :transforms_products))
                  ;; generate sql for different dbs
                  sql (-> (lib/query mp (lib.metadata/table mp (mt/id :transforms_products)))
                          (lib/with-fields [(lib.metadata/field mp (mt/id :transforms_products :name))])
                          (lib/limit 10)
                          qp.compile/compile
                          :query)]
              (with-transform-cleanup! [target0 {:type "table"
                                                 :schema (:schema table)
                                                 :name "t0"}]
                (mt/with-temp [:model/TransformTag tag {:name "test-tag"}
                               :model/TransformJob job {:name "test-job"
                                                        :schedule "0 0 * * * ? *"}
                               :model/TransformJobTransformTag _ {:job_id (:id job)
                                                                  :tag_id (:id tag)
                                                                  :position 0}
                               ;; independent transform
                               :model/Transform t0 {:name "transform0"
                                                    :source {:type :query
                                                             :query (lib/native-query mp sql)}
                                                    :creator_id (mt/user->id :crowberto)
                                                    :target target0}
                               :model/TransformTransformTag _tag0 {:transform_id (:id t0)
                                                                   :tag_id (:id tag)
                                                                   :position 0}]
                  (let [run-id-atom (atom nil)]
                    (mt/with-dynamic-fn-redefs [jobs/run-transforms! (fn [run-id & _]
                                                                       (reset! run-id-atom run-id)
                                                                       (throw (ex-info "Uncaught error" {})))]
                      (try
                        (jobs/run-job! (:id job) {:run-method :cron})
                        (catch clojure.lang.ExceptionInfo _))
                      (is (some? @run-id-atom))
                      (is (=? {:status :failed
                               :message string?}
                              (t2/select-one :model/TransformJobRun :id @run-id-atom))))))))))))))

(deftest job-run-with-tranform-run-failure-test
  (mt/with-premium-features #{:transforms-basic :hosting}
    (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
      (mt/dataset transforms-dataset/transforms-test
        (mt/with-model-cleanup [:model/Notification]
          (mt/with-fake-inbox
            (mt/with-model-cleanup [:model/Notification
                                    :model/TransformJobRun]
              (notification.seed/seed-notification!)
              (let [mp (mt/metadata-provider)
                    table (t2/select-one :model/Table :id (mt/id :transforms_products))
                    ;; generate sql for different dbs
                    sql (-> (lib/query mp (lib.metadata/table mp (mt/id :transforms_products)))
                            (lib/with-fields [(lib.metadata/field mp (mt/id :transforms_products :name))])
                            (lib/limit 10)
                            qp.compile/compile
                            :query)]
                (with-transform-cleanup! [target0 {:type "table"
                                                   :schema (:schema table)
                                                   :name "t0"}
                                          target1 {:type "table"
                                                   :schema (:schema table)
                                                   :name "t1"}
                                          target2 {:type "table"
                                                   :schema (:schema table)
                                                   :name "t2"}
                                          target3 {:type "table"
                                                   :schema (:schema table)
                                                   :name "t3"}]
                  (mt/with-temp [:model/TransformTag tag {:name "test-tag"}
                                 :model/TransformJob job {:name "test-job"
                                                          :schedule "0 0 * * * ? *"}
                                 :model/TransformJobTransformTag _ {:job_id (:id job)
                                                                    :tag_id (:id tag)
                                                                    :position 0}
                                 ;; independent transform
                                 :model/Transform t0 {:name "transform0"
                                                      :source {:type :query
                                                               :query (lib/native-query mp sql)}
                                                      :creator_id (mt/user->id :crowberto)
                                                      :target target0}
                                 :model/TransformTransformTag _tag0 {:transform_id (:id t0)
                                                                     :tag_id (:id tag)
                                                                     :position 0}
                                 ;; faulty transform
                                 :model/Transform t1 {:name "transform1"
                                                      :source {:type :query
                                                               :query (lib/native-query mp (str/replace sql "name" "bame"))}
                                                      :creator_id (mt/user->id :crowberto)
                                                      :target target1}
                                 :model/TransformTransformTag _tag1 {:transform_id (:id t1)
                                                                     :tag_id (:id tag)
                                                                     :position 0}
                                 ;; depends on faulty transform
                                 :model/Transform t2 {:name "transform2"
                                                      :source {:type :query
                                                               :query (lib/native-query mp (format "SELECT * FROM %s"
                                                                                                   (sql.u/quote-name driver/*driver* :table (:schema target1) (:name target1))))}
                                                      :creator_id (mt/user->id :crowberto)
                                                      :target target2}
                                 :model/TransformTransformTag _tag2 {:transform_id (:id t2)
                                                                     :tag_id (:id tag)
                                                                     :position 0}
                                 ;; independent transform
                                 :model/Transform t3 {:name "transform3"
                                                      :source {:type :query
                                                               :query (lib/native-query mp sql)}
                                                      :creator_id (mt/user->id :crowberto)
                                                      :target target3}
                                 :model/TransformTransformTag _tag3 {:transform_id (:id t3)
                                                                     :tag_id (:id tag)
                                                                     :position 0}]
                    (let [run-id (jobs/run-job! (:id job) {:run-method :cron})]
                      (is (=? [{:status :succeeded}]
                              (t2/select :model/TransformRun :transform_id (:id t0))))
                      (is (=? {:status :failed
                               :message string?}
                              (t2/select-one :model/TransformJobRun :id run-id)))
                      ;; will fail because wrong column name
                      (is (=? [{:status :failed
                                :message string?}]
                              (t2/select :model/TransformRun :transform_id (:id t1))))
                      ;; will not run
                      (is (= []
                             (t2/select :model/TransformRun :transform_id (:id t2))))
                      ;; should still succeed
                      (is (=? [{:status :succeeded}]
                              (t2/select :model/TransformRun :transform_id (:id t3))))
                      (is (= 1 ;; we want to make sure 2 failures send 1 email
                             (count @mt/inbox)))
                      (is (mt/received-email-subject? :crowberto #"The job .* had failures"))
                      (is (mt/received-email-body? :crowberto #"transform1"))
                      ;; transform2 is a dependent that never ran; those are summarized as a count,
                      ;; so the email carries the tally rather than the name
                      (is (mt/received-email-body? :crowberto #"1 downstream transform\(s\)")))))))))))))

(deftest run-mbql-transform-anonymous-user-routing-error-test
  (mt/when-ee-evailable
   (mt/with-premium-features #{:database-routing :transforms-basic :hosting}
     (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
       (mt/dataset transforms-dataset/transforms-test
         (mt/with-model-cleanup [:model/Notification]
           (mt/with-fake-inbox
             (mt/with-model-cleanup [:model/Notification
                                     :model/TransformJobRun]
               (notification.seed/seed-notification!)
               (let [mp (mt/metadata-provider)
                     table (t2/select-one :model/Table :id (mt/id :transforms_products))
                     ;; generate sql for different dbs
                     sql (-> (lib/query mp (lib.metadata/table mp (mt/id :transforms_products)))
                             (lib/with-fields [(lib.metadata/field mp (mt/id :transforms_products :name))])
                             (lib/limit 10)
                             qp.compile/compile
                             :query)]
                 (with-transform-cleanup! [target0 {:type "table"
                                                    :schema (:schema table)
                                                    :name "t0"}]
                   (mt/with-temp [:model/Database _destination {:engine driver/*driver*
                                                                :router_database_id (mt/id)
                                                                :details {:destination_database true}}
                                  :model/DatabaseRouter _ {:database_id (mt/id)
                                                           :user_attribute "db_name"}
                                  :model/TransformTag tag {:name "test-tag"}
                                  :model/TransformJob job {:name "test-job"
                                                           :schedule "0 0 * * * ? *"}
                                  :model/TransformJobTransformTag _ {:job_id (:id job)
                                                                     :tag_id (:id tag)
                                                                     :position 0}
                                  ;; independent transform
                                  :model/Transform t0 {:name "transform0"
                                                       :source {:type :query
                                                                :query (lib/native-query mp sql)}
                                                       :creator_id (mt/user->id :crowberto)
                                                       :target target0}
                                  :model/TransformTransformTag _tag0 {:transform_id (:id t0)
                                                                      :tag_id (:id tag)
                                                                      :position 0}]
                     ;; NOTE: No `with-current-user` wrapper - this simulates running the transform
                     ;; without a user context (e.g., from a cron job or background task).
                     ;; previously this could produce the wrong error message from the QP routing middleware.
                     (try
                       (jobs/run-job! (:id job) {:run-method :cron})
                       (catch Exception _))
                     (is (mt/received-email-subject? :crowberto #"The job .* had failures"))
                     (is (mt/received-email-body? :crowberto #"transform0")))))))))))))

(deftest run-transforms!-race-condition-test
  ;; Previously a race would ensure one transform run got the duplicate key error and aborted.
  ;; Because it is possible to set up transforms to run on overlapping schedules, such races are inevitable.
  ;; On duplicate key error we should go back to the waiting loop until the is_active slot is available.
  (testing "Two concurrent run-transforms! that race on is_active state will both eventually run"
    (mt/with-premium-features #{:transforms-basic}
      (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
        (mt/dataset transforms-dataset/transforms-test
          (let [mp (mt/metadata-provider)
                table (t2/select-one :model/Table :id (mt/id :transforms_products))
                sql (-> (lib/query mp (lib.metadata/table mp (mt/id :transforms_products)))
                        (lib/with-fields [(lib.metadata/field mp (mt/id :transforms_products :name))])
                        (lib/limit 10)
                        qp.compile/compile
                        :query)]
            (with-transform-cleanup! [target {:type   :table
                                              :schema (:schema table)
                                              :name   "race_test"}]
              (binding [tu.thread-local/*thread-local* false]
                (mt/with-temp [:model/TransformTag tag {:name "race-tag"}
                               :model/TransformJob job {:name "race-job" :schedule "0 0 * * * ? *"}
                               :model/TransformJobTransformTag _ {:job_id (:id job) :tag_id (:id tag) :position 0}
                               :model/Transform transform {:name       "race-transform"
                                                           :source     {:type  :query
                                                                        :query (lib/native-query mp sql)}
                                                           :creator_id (mt/user->id :crowberto)
                                                           :target     target}
                               :model/TransformTransformTag _ {:transform_id (:id transform)
                                                               :tag_id       (:id tag)
                                                               :position     0}]
                  (mt/with-model-cleanup [:model/TransformJobRun :model/TransformRun]
                    (let [barrier-enter   (CyclicBarrier. 2)
                          barrier-exit    (CyclicBarrier. 2)
                          tl-tripped      (ThreadLocal.)
                          await-barrier   (fn [^CyclicBarrier barrier]
                                            (when-not (.get tl-tripped)
                                              (.await barrier 5 TimeUnit/SECONDS)))
                          on-enter        (fn [] (await-barrier barrier-enter))
                          on-exit         (fn [] (await-barrier barrier-exit) (.set tl-tripped true))
                          original-insert transforms.u/try-start-unless-already-running]
                      ;; with-redefs, not with-dynamic-fn-redefs: run-transforms! dispatches each transform on an
                      ;; ExecutorService worker (transforms-sql-worker), which doesn't convey dynamic bindings, so a
                      ;; proxy-based redef is invisible there and the barrier choreography silently no-ops. A global
                      ;; root swap is seen by every thread.
                      ;; [kondo-keep] suppresses a warning :redundant-ignore can't see; --audit rechecks
                      #_{:clj-kondo/ignore [:metabase/prefer-with-dynamic-fn-redefs]}
                      (with-redefs [transforms.u/try-start-unless-already-running
                                    (fn [transform-id run-method user-id & kwargs]
                                      (on-enter)
                                      (let [[ret ex] (try
                                                       [(apply original-insert transform-id run-method user-id kwargs)]
                                                       (catch Throwable t [nil t]))]
                                        (on-exit)
                                        (if ex (throw ex) ret)))]
                        (let [plan (#'jobs/get-plan #{(:id transform)})
                              run1 (transforms.job-run/start-run! (:id job) :manual)
                              run2 (transforms.job-run/start-run! (:id job) :manual)
                              fut1 (future
                                     (try
                                       {:result (jobs/run-transforms! (:id run1) #{(:id transform)} plan
                                                                      {:run-method :manual})}
                                       (catch Exception e
                                         {:error e})))
                              fut2 (future
                                     (try
                                       {:result (jobs/run-transforms! (:id run2) #{(:id transform)} plan
                                                                      {:run-method :manual})}
                                       (catch Exception e
                                         {:error e})))
                              ;; each run-transforms! does a real transform execution, so give it the full run timeout
                              timeout-ms (* 1000 transform-run-timeout-seconds)
                              results [(deref fut1 timeout-ms {:error :timeout})
                                       (deref fut2 timeout-ms {:error :timeout})]]
                          (is (every? #(= :succeeded (-> % :result ::jobs/status)) results)
                              "Both threads should succeed"))))))))))))))

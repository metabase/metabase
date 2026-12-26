(ns metabase.audit-app.task.truncate-audit-tables-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.app-db.core :as mdb]
   [metabase.audit-app.task.truncate-audit-tables :as task.truncate-audit-tables]
   [metabase.config.core :as config]
   [metabase.premium-features.core :as premium-features]
   [metabase.query-processor.util :as qp.util]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.task.test-util :as task.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2])
  (:import
   (metabase.audit_app.task.truncate_audit_tables TruncateAuditTables)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(defn- query-execution-defaults
  []
  {:hash         (qp.util/query-hash {})
   :running_time 1
   :result_rows  1
   :native       false
   :executor_id  nil
   :card_id      nil
   :context      :ad-hoc})

(deftest truncate-table-test
  (testing "truncate-table accurately truncates a table according to the value of the audit-max-retention-days env var"
    (mt/with-premium-features #{}
      (mt/with-temp
        [:model/QueryExecution {qe1-id :id} (merge (query-execution-defaults)
                                                   {:started_at (t/offset-date-time)})
         ;; 31 days ago
         :model/QueryExecution {qe2-id :id} (merge (query-execution-defaults)
                                                   {:started_at (t/minus (t/offset-date-time) (t/days 31))})
         ;; 1 year ago
         :model/QueryExecution {qe3-id :id} (merge (query-execution-defaults)
                                                   {:started_at (t/minus (t/offset-date-time) (t/years 1))})]
        (if (= :postgres (mdb/db-type))
          (testing "When on postgres, nothing is truncated."
            (#'task.truncate-audit-tables/truncate-audit-tables!)
            (is (= #{qe1-id qe2-id qe3-id}
                   (t2/select-fn-set :id :model/QueryExecution {:where [:in :id [qe1-id qe2-id qe3-id]]}))))
          ;; Mock a cloud environment so that we can change the setting value via env var
          (mt/with-dynamic-fn-redefs [premium-features/is-hosted? (constantly true)]
            (testing "When the threshold is 0 (representing infinity), no rows are deleted"
              (mt/with-temp-env-var-value! [mb-audit-max-retention-days 0]
                (#'task.truncate-audit-tables/truncate-audit-tables!)
                (is (= #{qe1-id qe2-id qe3-id}
                       (t2/select-fn-set :id :model/QueryExecution {:where [:in :id [qe1-id qe2-id qe3-id]]}))))
              (testing "When the threshold is 100 days, one row is deleted"
                (mt/with-temp-env-var-value! [mb-audit-max-retention-days 100]
                  (#'task.truncate-audit-tables/truncate-audit-tables!)
                  (is (= #{qe1-id qe2-id}
                         (t2/select-fn-set :id :model/QueryExecution {:where [:in :id [qe1-id qe2-id qe3-id]]})))))
              (testing "When the threshold is 30 days, two rows are deleted"
                (mt/with-temp-env-var-value! [mb-audit-max-retention-days 30]
                  (#'task.truncate-audit-tables/truncate-audit-tables!)
                  (is (= #{qe1-id}
                         (t2/select-fn-set :id :model/QueryExecution {:where [:in :id [qe1-id qe2-id qe3-id]]})))))
              (testing "When the threshold set to 1 day, the remaining row is not deleted because the minimum threshold is 30"
                (mt/with-temp-env-var-value! [mb-audit-max-retention-days 1]
                  (#'task.truncate-audit-tables/truncate-audit-tables!)
                  (is (= #{qe1-id}
                         (t2/select-fn-set :id :model/QueryExecution {:where [:in :id [qe1-id qe2-id qe3-id]]}))))))))))))

(deftest batched-deletion-test
  (testing "Deletion is batched into multiple queries"
    (when (not= :postgres (mdb/db-type))
      (let [counted (fn [batch-size]
                      (mt/with-temporary-setting-values [audit-table-truncation-batch-size batch-size]
                        (mt/with-temp
                          [:model/QueryExecution {qe1-id :id} (merge (query-execution-defaults)
                                                                     {:started_at (t/minus (t/offset-date-time) (t/years 4))})
                           :model/QueryExecution {qe2-id :id} (merge (query-execution-defaults)
                                                                     {:started_at (t/minus (t/offset-date-time) (t/years 4))})
                           :model/QueryExecution {qe3-id :id} (merge (query-execution-defaults)
                                                                     {:started_at (t/minus (t/offset-date-time) (t/years 4))})]
                          (t2/with-call-count [call-count]
                            (#'task.truncate-audit-tables/truncate-table! :model/QueryExecution :started_at)
                            (is (nil? (t2/select-fn-set :id :model/QueryExecution {:where [:in :id [qe1-id qe2-id qe3-id]]})))
                            (call-count)))))]
        (counted 2)
        (testing "three rows take more statements in batches of two than in one batch of ten"
          (is (< (counted 10) (counted 2))))))))

(deftest truncate-job-sweeps-every-worktree-test
  (when config/ee-available?
    (when-not (= :postgres (mdb/db-type))
      (worktree.tu/with-worktree [worktree-id]
        (mt/with-dynamic-fn-redefs [premium-features/is-hosted? (constantly true)]
          (mt/with-temp-env-var-value! [mb-audit-max-retention-days 30]
            (let [old-execution (merge (query-execution-defaults) {:started_at (t/minus (t/offset-date-time) (t/years 1))})]
              (mt/with-temp [:model/QueryExecution {main-id :id} old-execution]
                (mdb/with-worktree-scope worktree-id
                  (mt/with-temp [:model/QueryExecution {worktree-execution-id :id} old-execution]
                    (mdb/with-default-worktree-scope
                      (task.tu/execute-job! (TruncateAuditTables.))
                      (testing "old row of main app is deleted"
                        (is (not (t2/exists? :model/QueryExecution :id main-id)))))
                    (testing "old row of worktree is deleted"
                      (is (not (t2/exists? :model/QueryExecution :id worktree-execution-id))))))))))))))

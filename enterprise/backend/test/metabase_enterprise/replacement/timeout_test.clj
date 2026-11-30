(ns metabase-enterprise.replacement.timeout-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.replacement.timeout]
   [metabase.app-db.core :as mdb]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.task.test-util :as task.tu]
   [metabase.test :as mt]
   [toucan2.core :as t2])
  (:import
   (metabase_enterprise.replacement.timeout TimeoutReplacementRuns)))

(set! *warn-on-reflection* true)

(def ^:private stale-run
  "A ReplacementRun active for longer than the timeout."
  {:source_entity_type :card
   :source_entity_id   1
   :target_entity_type :card
   :target_entity_id   2
   :status             :started
   :is_active          true
   :progress           0.0
   :start_time         (t/minus (t/offset-date-time) (t/hours 2))})

(deftest timeout-job-sweeps-every-worktree-test
  (worktree.tu/with-worktree [worktree-id]
    (mt/with-temp [:model/ReplacementRun {main-run-id :id} stale-run]
      (mdb/with-worktree-scope (mdb/worktree-id->scope worktree-id)
        (mt/with-temp [:model/ReplacementRun {worktree-run-id :id} stale-run]
          (mdb/with-worktree-scope mdb/default-worktree-scope
            (task.tu/execute-job! (TimeoutReplacementRuns.))
            (testing "stale run of main app times out"
              (is (= :timeout (t2/select-one-fn :status :model/ReplacementRun :id main-run-id)))))
          (testing "stale run of worktree times out"
            (is (= :timeout (t2/select-one-fn :status :model/ReplacementRun :id worktree-run-id)))))))))

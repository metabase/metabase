(ns metabase.indexed-entities.task.index-values-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.indexed-entities.task.index-values-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.indexed-entities.models.model-index :as model-index]
   [metabase.indexed-entities.models.model-index-test :refer [with-scheduler-setup!]]
   [metabase.indexed-entities.task.index-values :as task.index-values]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.task.impl :as task]
   [metabase.task.test-util :as task.tu]
   [metabase.test :as mt]
   [metabase.util :as u])
  (:import
   (metabase.indexed_entities.task.index_values ModelIndexRefresh)))

(set! *warn-on-reflection* true)

(deftest recreate-missing-triggers-test
  (with-scheduler-setup!
    (mt/dataset test-data
      (testing "Missing triggers are recreated on job-init"
        (let [query     (mt/mbql-query products)
              pk-ref    (mt/$ids $products.id)
              value-ref (mt/$ids $products.title)
              by-key    (fn [k xs]
                          (some (fn [x] (when (= (:key x) k) x)) xs))]
          (mt/with-temp [:model/Card model (assoc (mt/card-with-source-metadata-for-query query)
                                                  :type :model
                                                  :name "model index recreate trigger test")
                         :model/ModelIndex model-index {:model_id   (u/the-id model)
                                                        :pk_ref     pk-ref
                                                        :value_ref  value-ref
                                                        :creator_id (mt/user->id :rasta)
                                                        :schedule   "0 0 23 * * ? *"
                                                        :state      "initial"}]
            (let [trigger-key (format "metabase.task.IndexValues.trigger.%d" (:id model-index))
                  get-trigger #(->> (task/scheduler-info)
                                    :jobs
                                    (by-key "metabase.task.IndexValues.job")
                                    :triggers
                                    (by-key trigger-key))]
              ;; create trigger by calling add-indexing-job
              (task.index-values/add-indexing-job model-index)
              (is (some? (get-trigger)) "Trigger should exist after creating model index")
              ;; delete the trigger from Quartz
              (model-index/remove-indexing-job model-index)
              (is (nil? (get-trigger)) "Trigger should be deleted")
              ;; call job-init! to recreate missing triggers
              (#'task.index-values/job-init!)
              (let [recreated-trigger (get-trigger)]
                (is (some? recreated-trigger) "Trigger should be recreated by job-init!")
                (is (= (:schedule model-index) (:schedule recreated-trigger))
                    "Recreated trigger should have correct schedule")
                (is (= {"model-index-id" (:id model-index)} (:data recreated-trigger))
                    "Recreated trigger should have correct data")))))))))

(deftest recreate-missing-triggers-of-worktree-test
  (with-scheduler-setup!
    (worktree.tu/with-worktree [worktree-id]
      (mdb/with-worktree-scope (mdb/worktree-id->scope worktree-id)
        (mt/with-temp [:model/Card       model       (assoc (mt/card-with-source-metadata-for-query (mt/mbql-query products))
                                                            :type :model
                                                            :name "model index worktree trigger test")
                       :model/ModelIndex model-index {:model_id   (u/the-id model)
                                                      :pk_ref     (mt/$ids $products.id)
                                                      :value_ref  (mt/$ids $products.title)
                                                      :creator_id (mt/user->id :rasta)
                                                      :schedule   "0 0 23 * * ? *"
                                                      :state      "initial"}]
          (mdb/with-worktree-scope mdb/default-worktree-scope
            (#'task.index-values/job-init!))
          (let [trigger-key (format "metabase.task.IndexValues.trigger.%d" (:id model-index))
                trigger     (->> (task/scheduler-info)
                                 :jobs
                                 (some #(when (= "metabase.task.IndexValues.job" (:key %)) %))
                                 :triggers
                                 (some #(when (= trigger-key (:key %)) %)))]
            (is (= {"model-index-id" (:id model-index) "worktree-id" worktree-id} (:data trigger)))))))))

(deftest refresh-job-refreshes-index-of-its-worktree-test
  (worktree.tu/with-worktree [worktree-id]
    (mdb/with-worktree-scope (mdb/worktree-id->scope worktree-id)
      (mt/with-temp [:model/Card       model       (assoc (mt/card-with-source-metadata-for-query (mt/mbql-query products))
                                                          :type :model)
                     :model/ModelIndex model-index {:model_id   (u/the-id model)
                                                    :pk_ref     (mt/$ids $products.id)
                                                    :value_ref  (mt/$ids $products.title)
                                                    :creator_id (mt/user->id :rasta)
                                                    :schedule   "0 0 23 * * ? *"
                                                    :state      "initial"}]
        (mdb/with-worktree-scope mdb/default-worktree-scope
          (let [refreshed (atom [])]
            (mt/with-dynamic-fn-redefs [model-index/add-values! (fn [index] (swap! refreshed conj (:id index)))]
              (task.tu/execute-job! (ModelIndexRefresh.) (merge {"model-index-id" (:id model-index)}
                                                                (task.tu/worktree-job-data worktree-id))))
            (is (= [(:id model-index)] @refreshed))))))))

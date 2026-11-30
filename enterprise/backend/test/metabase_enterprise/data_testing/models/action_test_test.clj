(ns metabase-enterprise.data-testing.models.action-test-test
  "ActionTest model behavior: JSON columns, what deleting an action or its model does to the runs of its tests, and
  the remote sync worktree each test belongs to."
  (:require
   [clojure.test :refer [deftest is testing]]
   [metabase-enterprise.data-testing.models.action-test :as data-testing.models.action-test]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase.actions.models :as actions.models]
   [metabase.app-db.core :as mdb]
   [metabase.collections.models.collection :as collection]
   [metabase.models.interface :as mi]
   [metabase.queries.models.card :as queries.card]
   [metabase.test :as mt]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(deftest json-columns-round-trip-test
  (mt/with-actions [_                   {:type :model :dataset_query (data-testing.test-util/table-query :categories)}
                    {:keys [action-id]} {}]
    (mt/with-temp [:model/ActionTest {test-id :id}  {:action_id  action-id
                                                     :parameters {"id" 1 "name" "Wood"}
                                                     :expectations [{:type "empty" :name "e" :sql "SELECT 1 WHERE 1 = 0"}]}
                   :model/ActionTest {other-id :id} {:action_id action-id}]
      (testing "the parameter values read back with their string keys"
        (is (= {"id" 1 "name" "Wood"} (t2/select-one-fn :parameters :model/ActionTest :id test-id))))
      (testing "the expectations read back normalized"
        (is (= [{:type :empty :name "e" :sql "SELECT 1 WHERE 1 = 0"}]
               (t2/select-one-fn :expectations :model/ActionTest :id test-id))))
      (testing "a test without parameter values has none"
        (is (nil? (t2/select-one-fn :parameters :model/ActionTest :id other-id))))
      (testing "a parameter value that is not a scalar is refused"
        (is (thrown? Exception (t2/update! :model/ActionTest :id other-id {:parameters {"id" [1 2]}})))
        (is (nil? (t2/select-one-fn :parameters :model/ActionTest :id other-id)))))))

(deftest deleting-an-action-or-its-model-clears-the-test-id-of-its-action-tests-runs-test
  (doseq [[description delete!] [["deleting the action"
                                  (fn [_coll-id _model-id action-id] (actions.models/delete-actions! [action-id]))]
                                 ["deleting the model, not archived"
                                  (fn [_coll-id model-id _action-id] (queries.card/delete-cards! [model-id]))]
                                 ["deleting the model's collection"
                                  (fn [coll-id _model-id _action-id] (collection/delete-collections! [coll-id]))]]]
    (testing description
      (mt/with-temp [:model/Collection {coll-id :id} {}]
        (mt/with-actions [{model-id :id}      {:type :model :dataset_query (data-testing.test-util/table-query :categories)
                                               :collection_id coll-id}
                          {:keys [action-id]} {}]
          (mt/with-temp [:model/ActionTest  {test-id :id} {:action_id action-id}
                         :model/DataTestRun {run-id :id}  {:test_type :action, :test_id test-id}]
            (delete! coll-id model-id action-id)
            (testing "premise: the action and its test are gone"
              (is (not (t2/exists? :model/Action :id action-id)))
              (is (not (t2/exists? :model/ActionTest :id test-id))))
            (testing "no run names the deleted test"
              (is (nil? (t2/select-one-fn :test_id :model/DataTestRun :id run-id))))))))))

(deftest deleting-a-model-clears-the-test-id-of-runs-of-tests-of-each-of-its-actions-test
  (doseq [[description delete!] [["deleting the model, not archived"
                                  (fn [_coll-id model-id] (queries.card/delete-cards! [model-id]))]
                                 ["deleting the model's collection"
                                  (fn [coll-id _model-id] (collection/delete-collections! [coll-id]))]]]
    (testing description
      (mt/with-temp [:model/Collection {coll-id :id} {}]
        (mt/with-actions [{model-id :id}         {:type :model :dataset_query (data-testing.test-util/table-query :categories)
                                                  :collection_id coll-id}
                          {first-action :action-id}  {}
                          {second-action :action-id} {}]
          (mt/with-temp [:model/ActionTest  {first-test :id}  {:action_id first-action}
                         :model/ActionTest  {second-test :id} {:action_id second-action}
                         :model/DataTestRun {first-run :id}   {:test_type :action, :test_id first-test}
                         :model/DataTestRun {second-run :id}  {:test_type :action, :test_id second-test}]
            (delete! coll-id model-id)
            (testing "premise: both actions and their tests are gone"
              (is (not (t2/exists? :model/Action :id [:in [first-action second-action]])))
              (is (not (t2/exists? :model/ActionTest :id [:in [first-test second-test]]))))
            (testing "no run names a deleted test"
              (is (= [nil nil] (mapv #(t2/select-one-fn :test_id :model/DataTestRun :id %) [first-run second-run]))))))))))

(deftest action-tests-belong-to-the-worktree-they-are-created-in-test
  (mt/with-premium-features #{:transforms-testing :remote-sync}
    (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id} {:branch "action-test-branch"}]
      (mt/with-actions [_                     {:type :model :dataset_query (data-testing.test-util/table-query :categories)}
                        {main-action :action-id} {}]
        (let [entity-id (u/generate-nano-id)]
          (mt/with-temp [:model/ActionTest {main-test :id} {:action_id main-action :entity_id entity-id}]
            (mdb/with-worktree-scope (mdb/worktree-id->scope worktree-id)
              (mt/with-actions [_                        {:type :model :dataset_query (data-testing.test-util/table-query :categories)}
                                {worktree-action :action-id} {}]
                (mt/with-current-user (mt/user->id :crowberto)
                  (let [[{worktree-test :id}] (data-testing.models.action-test/create-action-tests!
                                               [{:action_id    worktree-action
                                                 :entity_id    entity-id
                                                 :creator_id   (mt/user->id :crowberto)
                                                 :name         "Refunds one order"
                                                 :inputs       []
                                                 :expectations []}])]
                    (try
                      (testing "a test created in a worktree is stored in it, beside the main app's test with the same entity id"
                        (is (= #{[main-test mdb/default-worktree-id] [worktree-test worktree-id]}
                               (mdb/with-worktree-scope {:type :all}
                                 (t2/select-fn-set (juxt :id :worktree_id) :action_test :entity_id entity-id)))))
                      (testing "the worktree reads its own test and not the main app's"
                        (is (= #{worktree-test} (t2/select-pks-set :model/ActionTest :entity_id entity-id))))
                      (testing "the main app reads its own test and not the worktree's"
                        (is (= #{main-test} (mdb/with-worktree-scope mdb/default-worktree-scope
                                              (t2/select-pks-set :model/ActionTest :entity_id entity-id)))))
                      (testing "a test may be created in the worktree of its action only"
                        (is (true? (mi/can-create? :model/ActionTest {:action_id worktree-action})))
                        (is (false? (mi/can-create? :model/ActionTest {:action_id main-action}))))
                      (finally
                        (t2/delete! :model/ActionTest :id worktree-test)))))))))))))

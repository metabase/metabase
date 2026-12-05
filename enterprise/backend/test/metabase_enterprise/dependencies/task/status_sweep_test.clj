(ns metabase-enterprise.dependencies.task.status-sweep-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.dependencies.db :as dependencies.db]
   [metabase-enterprise.dependencies.models.remote-sync-object :as models.remote-sync-object]
   [metabase-enterprise.dependencies.task.status-sweep :as task.status-sweep]
   [metabase-enterprise.dependencies.test-util :as deps.test]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(def ^:private status-models
  [:model/DependencyStatus :model/ResultMetadataStatus :model/AnalysisFindingStatus])

(deftest insert-missing-statuses-test
  (testing "the hourly task inserts the statuses of a card inserted without an event"
    (mt/with-premium-features #{:dependencies}
      (mt/with-temp [:model/Card {card-id :id} {:dataset_query (deps.test/table-query :products)}]
        (task.status-sweep/insert-missing-statuses!)
        (doseq [model status-models]
          (testing model
            (is (=? {:stale 1 :analysis_version 0}
                    (t2/select-one model :entity_type "card" :entity_id card-id)))))))))

(deftest delete-orphaned-statuses-test
  (testing "the daily task deletes the dependencies and statuses of a card deleted without an event"
    (mt/with-premium-features #{:dependencies}
      (mt/with-temp [:model/Card {card-id :id} {:dataset_query (deps.test/table-query :products)}]
        (t2/insert! :model/Dependency {:from_entity_type "card" :from_entity_id card-id
                                       :to_entity_type "table" :to_entity_id (mt/id :products)})
        (dependencies.db/insert-stale-statuses! :model/DependencyStatus {:card #{card-id}})
        (dependencies.db/insert-stale-statuses! :model/ResultMetadataStatus {:card #{card-id}})
        (dependencies.db/insert-stale-statuses! :model/AnalysisFindingStatus {:card #{card-id}})
        (t2/delete! :model/Card :id card-id)
        (task.status-sweep/delete-orphaned-statuses!)
        (is (not (t2/exists? :model/Dependency :from_entity_type "card" :from_entity_id card-id)))
        (doseq [model status-models]
          (testing model
            (is (not (t2/exists? model :entity_type "card" :entity_id card-id)))))))))

(deftest insert-missing-remote-sync-objects-test
  (testing "the hourly task inserts the remote sync object of a synced card inserted without an event, and no other"
    (mt/with-premium-features #{:remote-sync}
      (mt/with-model-cleanup [:model/RemoteSyncObject]
        (mt/with-temp [:model/Collection synced   {:name "Synced" :is_remote_synced true :location "/"}
                       :model/Card       question {:name "Question" :collection_id (:id synced)}
                       :model/Card       unsynced {:name "Unsynced"}]
          (task.status-sweep/insert-missing-statuses!)
          (is (=? {:stale 1}
                  (t2/select-one :model/RemoteSyncObject :entity_type :model/Card :entity_id (:id question))))
          (is (not (t2/exists? :model/RemoteSyncObject :entity_type :model/Card :entity_id (:id unsynced)))))))))

(deftest delete-orphaned-remote-sync-objects-test
  (testing "the daily task deletes the remote sync objects of unsynced and deleted rows and unexported models"
    (mt/with-premium-features #{:remote-sync}
      (mt/with-model-cleanup [:model/RemoteSyncObject]
        (mt/with-temp [:model/Collection synced   {:name "Synced" :is_remote_synced true :location "/"}
                       :model/Card       question {:name "Question" :collection_id (:id synced)}
                       :model/Card       unsynced {:name "Unsynced"}]
          (let [ids [(:id question) (:id unsynced) 999999]]
            (models.remote-sync-object/insert-remote-sync-objects! :model/Card (set ids))
            (models.remote-sync-object/insert-remote-sync-objects! :model/NotExported #{1})
            (task.status-sweep/delete-orphaned-statuses!)
            (is (= #{(:id question)}
                   (t2/select-fn-set :entity_id :model/RemoteSyncObject :entity_type :model/Card :entity_id [:in ids])))
            (is (not (t2/exists? :model/RemoteSyncObject :entity_type :model/NotExported)))))))))

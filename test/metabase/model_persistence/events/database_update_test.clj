(ns metabase.model-persistence.events.database-update-test
  (:require
   [clojure.test :refer :all]
   [metabase.model-persistence.task.persist-refresh :as task.persist-refresh]
   [metabase.test :as mt]
   [metabase.warehouses.models.database :as database]))

(deftest unschedule-refresh-when-persistence-is-turned-off-test
  (testing "an update that turns the model persistence of a Database off unschedules its refresh once it commits"
    ;; created outside `mt/with-temp`, whose transaction never commits
    (mt/with-model-cleanup [:model/Database]
      (let [{db-id :id} (first (database/create-databases! [{:name     (mt/random-name)
                                                             :engine   :postgres
                                                             :details  {}
                                                             :settings {:persist-models-enabled true}}]))
            unscheduled (atom [])]
        (mt/with-dynamic-fn-redefs [task.persist-refresh/unschedule-persistence-for-database! #(swap! unscheduled conj (:id %))]
          (testing "not for an update that leaves it on"
            (database/update-databases! [{:id db-id :description "Where the finches are"}])
            (is (= [] @unscheduled)))
          (database/update-databases! [{:id db-id :settings nil}])
          (is (= [db-id] @unscheduled)))))))

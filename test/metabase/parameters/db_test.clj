(ns metabase.parameters.db-test
  (:require
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.config.core :as config]
   [metabase.parameters.db :as parameters.db]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(deftest fk-relationships-in-worktree-test
  (when config/ee-available?
    (worktree.tu/with-worktree [worktree-id]
      (mt/with-temp [:model/Database {db-id :id}    {}
                     :model/Table    {table-id :id} {:db_id db-id}
                     :model/Field    {target :id}   {:table_id table-id}
                     :model/Field    {other :id}    {:table_id table-id}
                     :model/Field    {stored :id}   {:table_id table-id :fk_target_field_id target}
                     :model/Field    {moved :id}    {:table_id table-id :fk_target_field_id target}
                     :model/Field    {unset :id}    {:table_id table-id :fk_target_field_id target}
                     :model/Field    {added :id}    {:table_id table-id}
                     :model/Field    {reset :id}    {:table_id table-id :fk_target_field_id target}]
        (let [relationships #(sort (map (juxt :f1 :f2) (parameters.db/fk-relationships-for-database db-id)))]
          (mdb/with-worktree-scope worktree-id
            (t2/insert! :model/FieldUserSettings
                        (for [[field-id target-id] [[moved other] [unset nil] [added target] [reset target]]]
                          {:field_id field-id :fk_target_field_id target-id :fk_target_field_id_set true}))
            (testing "a worktree lists each Field with an FK target once, with the target it reads"
              (is (= (sort [[stored target] [moved other] [added target] [reset target]])
                     (relationships)))))
          (testing "the main app lists the stored FK targets"
            (is (= (sort [[stored target] [moved target] [unset target] [reset target]])
                   (relationships)))))))))

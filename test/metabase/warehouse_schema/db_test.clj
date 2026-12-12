(ns metabase.warehouse-schema.db-test
  (:require
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.config.core :as config]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.test :as mt]
   [metabase.warehouse-schema.db :as warehouse-schema.db]
   [metabase.warehouse-schema.workspace-copy-test-util :refer [with-copy-worktrees]]
   [toucan2.core :as t2]))

(deftest ^:synchronized reads-over-partitions-test
  (let [table-ids (into #{} (take 5) (t2/select-pks-vec :model/Table :db_id (mt/id) {:order-by [[:id :asc]]}))
        field-ids (into [] (take 5) (t2/select-pks-vec :model/Field :table_id [:in table-ids] {:order-by [[:id :asc]]}))]
    (testing "rows ordered by Table first keep their order"
      (let [f #(warehouse-schema.db/field-ids-for-tables-ordered table-ids :alphabetical)]
        (is (= (f) (mt/with-partition-size 2 (f))))))
    (testing "rows ordered within each Table keep their order there"
      (let [f #(update-vals (group-by :table_id (warehouse-schema.db/active-fields-for-tables table-ids))
                            (partial map :id))]
        (is (= (f) (mt/with-partition-size 2 (f))))))
    (testing "maps and sets hold every row"
      (doseq [f [#(warehouse-schema.db/fields-by-ids field-ids)
                 #(warehouse-schema.db/pk-field-ids-by-table (vec table-ids))
                 #(warehouse-schema.db/field-ids-for-tables (vec table-ids))]]
        (is (= (f) (mt/with-partition-size 2 (f))))))
    (testing "updates add up the rows of every partition"
      (mt/with-temp [:model/Table {table-id :id} {}
                     :model/Field {id-1 :id} {:table_id table-id}
                     :model/Field {id-2 :id} {:table_id table-id}
                     :model/Field {id-3 :id} {:table_id table-id}
                     :model/Field {id-4 :id} {:table_id table-id}
                     :model/Field {id-5 :id} {:table_id table-id}]
        (let [ids [id-1 id-2 id-3 id-4 id-5]]
          (is (= 5 (warehouse-schema.db/set-fields-active! ids false)))
          (is (= 5 (mt/with-partition-size 2 (warehouse-schema.db/set-fields-active! ids true))))
          (is (= #{true} (t2/select-fn-set :active :model/Field :id [:in ids]))))))))

(deftest ^:synchronized workspace-copies-over-partitions-test
  (let [new-database! (fn []
                        (let [db-id    (t2/insert-returning-pk! :model/Database (mt/with-temp-defaults :model/Database))
                              table-id (t2/insert-returning-pk! :model/Table {:db_id db-id :name "T" :active true})]
                          {:db-id    db-id
                           :table-id table-id
                           :field-id (t2/insert-returning-pk! :model/Field {:table_id      table-id
                                                                            :name          "F"
                                                                            :base_type     :type/Integer
                                                                            :database_type "INT"})}))]
    (mt/with-model-cleanup [:model/Database]
      (with-copy-worktrees []
        (let [made      (vec (repeatedly 5 new-database!))
              db-ids    (mapv :db-id made)
              table-ids (mapv :table-id made)
              field-ids (mapv :field-id made)
              insert!   (fn []
                          (warehouse-schema.db/insert-field-workspace-copies!
                           (mapv #(hash-map :field_id % :name "F" :base_type :type/Integer) field-ids))
                          (warehouse-schema.db/insert-table-workspace-copies!
                           (mapv #(hash-map :table_id (:table-id %) :database_id (:db-id %)) made)))
              records   #(hash-map :tables (t2/select-fn-set :table_id :model/TableWorkspaceCopy)
                                   :fields (t2/select-fn-set :field_id :model/FieldWorkspaceCopy))
              all       {:tables (set table-ids), :fields (set field-ids)}]
          (testing "inserts insert every record, and return the id of each Table record"
            (let [table-id->copy-id (mt/with-partition-size 2 (insert!))]
              (is (= (set table-ids) (set (keys table-id->copy-id))))
              (is (= all (records)))))
          (testing "reads return every record"
            (doseq [f [#(set (map :field_id (warehouse-schema.db/field-workspace-copies field-ids)))
                       #(warehouse-schema.db/table-workspace-copy-ids table-ids)
                       #(warehouse-schema.db/table-ids-of-fields field-ids)
                       #(warehouse-schema.db/top-level-field-ids-by-table table-ids)
                       #(set (map :table_id (warehouse-schema.db/table-workspace-copies-of-databases db-ids)))
                       #(warehouse-schema.db/field-workspace-copy-ids-of-databases db-ids)
                       ;; returns the records it locked
                       #(set (warehouse-schema.db/lock-table-workspace-copies! (set table-ids)))]]
              (testing "premise: the read finds all five"
                (is (= 5 (count (f)))))
              (is (= (f) (mt/with-partition-size 2 (f))))))
          (testing "deletes delete every record"
            (mt/with-partition-size 2
              (is (= 5 (warehouse-schema.db/delete-table-workspace-copies!
                        (vec (vals (warehouse-schema.db/table-workspace-copy-ids table-ids))))))
              (is (= 5 (warehouse-schema.db/delete-field-workspace-copies!
                        (vec (warehouse-schema.db/field-workspace-copy-ids-of-databases db-ids))))))
            (is (= {:tables nil, :fields nil} (records)))
            (insert!)
            (mt/with-partition-size 2
              (is (= 5 (warehouse-schema.db/delete-table-workspace-copies-of-tables! table-ids)))
              (is (= 5 (warehouse-schema.db/delete-field-workspace-copies-of-fields! field-ids))))
            (is (= {:tables nil, :fields nil} (records)))
            (insert!)
            (is (= 5 (mt/with-partition-size 2
                       (warehouse-schema.db/delete-table-workspace-copies-of-databases! db-ids))))
            (is (= {:tables nil, :fields (set field-ids)} (records)))))))))

(deftest fk-target-lookups-in-worktree-test
  (when config/ee-available?
    (worktree.tu/with-worktree [worktree-id]
      (mt/with-temp [:model/Database {db-id :id}     {}
                     :model/Table    {table-id :id}  {:db_id db-id}
                     :model/Field    {target :id}    {:table_id table-id :name "TARGET"}
                     :model/Field    {other :id}     {:table_id table-id :name "OTHER"}
                     :model/Field    {stored :id}    {:table_id table-id :name "STORED" :fk_target_field_id target}
                     :model/Field    {moved-in :id}  {:table_id table-id :name "MOVED_IN" :fk_target_field_id other}
                     :model/Field    {moved-out :id} {:table_id table-id :name "MOVED_OUT" :fk_target_field_id target}
                     :model/Field    {unset :id}     {:table_id table-id :name "UNSET" :fk_target_field_id target}
                     :model/Field    {added :id}     {:table_id table-id :name "ADDED"}
                     :model/Field    {reset :id}     {:table_id table-id :name "RESET" :fk_target_field_id target}]
        (mdb/with-worktree-scope worktree-id
          (t2/insert! :model/FieldUserSettings
                      (for [[field-id target-id] [[moved-in target] [moved-out other] [unset nil] [added target]
                                                  [reset target]]]
                        {:field_id field-id :fk_target_field_id target-id :fk_target_field_id_set true}))
          (testing "a worktree finds each Field by the FK target it reads, stored or user-set, once"
            (is (= (sort [stored moved-in added reset])
                   (sort (map :id (warehouse-schema.db/fields-targeting [target]))))))
          (testing "a worktree's Fields keep fk_target_field_id and drop the view's stored and user-set FK targets"
            (is (= #{:fk_target_field_id}
                   (into #{}
                         (filter #(re-find #"fk_target_field_id" (name %)))
                         (keys (t2/select-one :model/Field :id stored)))))))
        (testing "the main app finds the Fields by their stored FK target"
          (is (= #{stored moved-out unset reset}
                 (into #{} (map :id) (warehouse-schema.db/fields-targeting [target])))))))))

(deftest clear-user-settings-fk-targets-in-worktree-test
  (when config/ee-available?
    (worktree.tu/with-worktree [worktree-id]
      (mt/with-temp [:model/Database {db-id :id}    {}
                     :model/Table    {table-id :id} {:db_id db-id}
                     :model/Field    {target :id}   {:table_id table-id}
                     :model/Field    {stored :id}   {:table_id table-id :fk_target_field_id target}
                     :model/Field    {added :id}    {:table_id table-id}]
        (mdb/with-worktree-scope worktree-id
          (t2/insert! :model/FieldUserSettings {:field_id stored :semantic_type :type/FK :semantic_type_set true})
          (t2/insert! :model/FieldUserSettings
                      {:field_id added :fk_target_field_id target :fk_target_field_id_set true})
          (testing "a worktree clears the user-set FK targets and FK semantic types of the Fields targeting the Fields"
            (is (= 2 (warehouse-schema.db/clear-user-settings-fk-targets-to-fields! [target])))
            (is (= {stored [nil nil] added [nil nil]}
                   (t2/select-fn->fn :field_id (juxt :semantic_type :fk_target_field_id)
                                     :model/FieldUserSettings :field_id [:in [stored added]])))))))))

(ns metabase.warehouse-schema.db-test
  (:require
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.config.core :as config]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.test :as mt]
   [metabase.warehouse-schema.db :as warehouse-schema.db]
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

(defn- union-ids
  "The sorted ids, duplicates kept, that a UNION ALL returns with one branch per clause of `clauses`, each over the
  Fields of the Table with `table-id`."
  [table-id clauses]
  (sort (map :id (mdb/query {:union-all (mapv (fn [clause]
                                                ^:allow-subquery
                                                {:select [:f.id]
                                                 :from   [[(t2/table-name :model/Field) :f]]
                                                 :where  [:and [:= :f.table_id table-id] clause]})
                                              clauses)}))))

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
          (t2/insert! :model/FieldUserSettings [{:field_id moved-in :fk_target_field_id target :fk_target_field_id_set true}
                                                {:field_id moved-out :fk_target_field_id other :fk_target_field_id_set true}
                                                {:field_id unset :fk_target_field_id nil :fk_target_field_id_set true}
                                                {:field_id added :fk_target_field_id target :fk_target_field_id_set true}
                                                {:field_id reset :fk_target_field_id target :fk_target_field_id_set true}])
          (testing "a worktree finds the Fields by the FK target it reads, stored or user-set"
            (is (= #{stored moved-in added reset}
                   (into #{} (map :id) (warehouse-schema.db/fields-targeting [target])))))
          (testing "a worktree's Fields keep fk_target_field_id and drop the view's stored and user-set FK targets"
            (is (= #{:fk_target_field_id}
                   (into #{} (filter #(re-find #"fk_target_field_id" (name %))) (keys (t2/select-one :model/Field :id stored))))))
          (testing "the clauses of a worktree select each Field whose FK target meets the condition once"
            (is (= (sort [stored moved-in added reset])
                   (union-ids table-id (warehouse-schema.db/fk-target-clauses :f [:in [target]]))))
            (is (= (sort [stored moved-in moved-out added reset])
                   (union-ids table-id (warehouse-schema.db/fk-target-clauses :f [:not= nil]))))))
        (testing "the main app finds the Fields by their stored FK target"
          (is (= #{stored moved-out unset reset}
                 (into #{} (map :id) (warehouse-schema.db/fields-targeting [target])))))))))

(ns metabase.warehouse-schema.db-test
  (:require
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.config.core :as config]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.test :as mt]
   [metabase.warehouse-schema.db :as warehouse-schema.db]
   [metabase.warehouse-schema.models.field :as field]
   [metabase.warehouse-schema.models.table :as table]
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
          (testing "the ids of the targeting Fields are one SELECT: MySQL runs an IN over a UNION once for each row read"
            (is (nil? (:union-all (warehouse-schema.db/targeting-field-ids-query [target])))))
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

(deftest ^:synchronized copy-links-over-partitions-test
  (mt/with-temp [:model/Database {db :id} {}
                 :model/Table    {t1 :id} {:db_id db, :name "T1"}
                 :model/Table    {t2 :id} {:db_id db, :name "T2"}
                 :model/Table    {t3 :id} {:db_id db, :name "T3"}
                 :model/Field    {f1 :id} {:table_id t1, :name "F"}
                 :model/Field    {f2 :id} {:table_id t2, :name "F"}
                 :model/Field    {f3 :id} {:table_id t3, :name "F"}
                 :model/Field    {x1 :id} {:table_id t1, :name "X"}
                 :model/Field    {x2 :id} {:table_id t2, :name "X"}
                 :model/Field    {x3 :id} {:table_id t3, :name "X"}]
    (let [;; the rows of targets and of copies
          stored      (fn [table target-column where]
                        (mdb/with-all-worktrees-scope
                          (apply t2/select-fn->fn :id (juxt :remapping_worktree_id target-column) table where)))
          table-links #(stored :metabase_table :remapping_target_table_id [:id [:in [t1 t2 t3]]])
          field-links #(stored :metabase_field :remapping_target_field_id [:table_id [:in [t1 t2 t3]]])
          ;; in the scope of every worktree, as the links make `t2` and `t3` rows of copies
          updated-at  #(mdb/with-all-worktrees-scope
                         (t2/select-fn->fn :id :updated_at :model/Table :id [:in [t1 t2 t3]]))
          before      (updated-at)
          ;; the copies of two worktrees; `remapping_worktree_id` has no foreign key
          other       99]
      (testing "a write of Table links over partitions writes every row, and no other"
        (mt/with-partition-size 2
          (table/set-copy-links! [{:id t2, :remapping_worktree_id 1, :remapping_target_table_id t1}
                                  {:id t3, :remapping_worktree_id other, :remapping_target_table_id t1}]))
        (is (= {t1 [nil nil], t2 [1 t1], t3 [other t1]} (table-links))))
      (testing "a write of Field links over partitions writes every row, and no other"
        (mt/with-partition-size 2
          (field/set-copy-links! [{:id x2, :remapping_worktree_id 1, :remapping_target_field_id f1}
                                  {:id f2, :remapping_worktree_id 1, :remapping_target_field_id nil}
                                  {:id x3, :remapping_worktree_id other, :remapping_target_field_id f1}
                                  {:id f3, :remapping_worktree_id other, :remapping_target_field_id nil}]))
        (is (= {f1 [nil nil], x1 [nil nil]
                x2 [1 f1], f2 [1 nil], x3 [other f1], f3 [other nil]}
               (field-links))))
      (testing "a clear over partitions clears the target on every row of the Tables, which stay rows of a copy"
        (mt/with-partition-size 2
          (table/clear-copy-links! [t1 t2 t3])
          (field/clear-copy-links-of-tables! [t1 t2 t3]))
        (is (= {t1 [nil nil], t2 [1 nil], t3 [other nil]} (table-links)))
        (is (= {f1 [nil nil], x1 [nil nil]
                x2 [1 nil], f2 [1 nil], x3 [other nil], f3 [other nil]}
               (field-links))))
      (testing "a link changes no column that a reader of a stored row gets"
        (is (= before (updated-at)))))))

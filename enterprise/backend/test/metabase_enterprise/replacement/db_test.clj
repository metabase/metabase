(ns metabase-enterprise.replacement.db-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.replacement.db :as replacement.db]
   [metabase.app-db.core :as mdb]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(deftest ^:synchronized reads-over-partitions-test
  (mt/with-temp [:model/Card {card1 :id} {}
                 :model/Card {card2 :id} {}
                 :model/Card {card3 :id} {:table_id (mt/id :venues)}]
    (testing "whether any partition has a row"
      (is (true? (mt/with-partition-size 2 (replacement.db/card-with-table-exists? #{card1 card2 card3} (mt/id :venues)))))
      (is (false? (mt/with-partition-size 2 (replacement.db/card-with-table-exists? #{card1 card2} (mt/id :venues)))))
      (is (= (replacement.db/active-fk-to-fields-exists? #{(mt/id :users :id) (mt/id :categories :id) (mt/id :venues :id)})
             (mt/with-partition-size 2 (replacement.db/active-fk-to-fields-exists? #{(mt/id :users :id)
                                                                                     (mt/id :categories :id)
                                                                                     (mt/id :venues :id)})))))
    (testing "rows from partitions"
      (is (= #{card1 card2 card3}
             (set (map :id (mt/with-partition-size 2 (replacement.db/rows :model/Card [card1 card2 card3])))))))))

(deftest active-fk-to-fields-exists-in-worktree-test
  (worktree.tu/with-worktree [worktree-id]
    (mt/with-temp [:model/Database {db-id :id}    {}
                   :model/Table    {table-id :id} {:db_id db-id}
                   :model/Field    {target :id}   {:table_id table-id}
                   :model/Field    {other :id}    {:table_id table-id}
                   :model/Field    {kept :id}     {:table_id table-id}
                   :model/Field    {_ :id}        {:table_id table-id :fk_target_field_id kept}
                   :model/Field    {moved :id}    {:table_id table-id :fk_target_field_id target}
                   :model/Field    {added :id}    {:table_id table-id}]
      (mdb/with-worktree-scope worktree-id
        (t2/insert! :model/FieldUserSettings
                    (for [field-id [moved added]]
                      {:field_id field-id :fk_target_field_id other :fk_target_field_id_set true}))
        (testing "a worktree finds a Field by its stored FK target"
          (is (true? (replacement.db/active-fk-to-fields-exists? #{kept}))))
        (testing "a worktree finds a Field by the FK target its user set"
          (is (true? (replacement.db/active-fk-to-fields-exists? #{other}))))
        (testing "a worktree leaves out a Field whose user moved its FK target away"
          (is (false? (replacement.db/active-fk-to-fields-exists? #{target})))))
      (testing "the main app reads the stored FK targets"
        (is (true? (replacement.db/active-fk-to-fields-exists? #{target})))
        (is (false? (replacement.db/active-fk-to-fields-exists? #{other})))))))

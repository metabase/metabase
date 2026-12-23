(ns metabase-enterprise.table-remapping.main-app-test
  "What a remote sync worktree with copies of tables leaves as it is in the main app."
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.app-db.core :as mdb]
   [metabase.parameters.field-values :as params.field-values]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [metabase.warehouse-schema.models.field-values :as field-values]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(deftest sync-of-table-with-copy-test
  (mt/test-driver :h2
    (mt/with-temp-copy-of-db
      (mt/with-temp [:model/Table {table-id :id} {:db_id (mt/id) :schema "PUBLIC" :name "WORKTREE_ONLY" :active true}
                     :model/Field {field-id :id} {:table_id table-id :name "ID" :base_type :type/Integer}]
        (let [table #(t2/select-one [:model/Table :name :active] :id table-id)
              sync! #(sync/sync-database! (mt/id) {:scan :schema})]
          (worktree.tu/with-worktree [worktree-id]
            (mdb/with-worktree-scope worktree-id
              (mt/with-temp [:model/TableRemapping _ {:table_id  table-id
                                                      :to_schema "PUBLIC"
                                                      :to_table  "CATEGORIES"}]
                (testing "a Table that only a worktree has a copy of is active only there"
                  (sync!)
                  (is (=? {:active true} (table)))
                  (mdb/with-default-worktree-scope
                    (is (=? {:active false} (table)))))
                (mdb/with-default-worktree-scope
                  (testing "syncing the Table alone keeps its Fields"
                    (sync/sync-fields-for-table! (t2/select-one :model/Table :id table-id))
                    (is (true? (t2/select-one-fn :active :model/Field :id field-id))))
                  (testing "the Table is not archived, which would rename it"
                    (t2/update! :model/Table :id table-id {:deactivated_at (t/minus (t/offset-date-time) (t/days 30))})
                    (sync!)
                    (is (=? {:name "WORKTREE_ONLY"} (table))))))))
          (testing "without a copy the Table is archived"
            (sync!)
            (is (=? {:name #"WORKTREE_ONLY__mbarchiv__\d+"} (table)))))))))

(deftest worktree-stores-field-values-of-main-app-test
  (mt/test-driver :h2
    (mt/with-temp-copy-of-db
      (let [field          (t2/select-one :model/Field :id (mt/id :venues :name))
            forget-values! #(field-values/delete-field-values! (field-values/ids-of-fields [(:id field)]))
            main-values    (do (forget-values!)
                               (:values (params.field-values/get-or-create-field-values! field)))]
        (is (= 100 (count main-values)))
        (worktree.tu/with-worktree [worktree-id]
          (mdb/with-worktree-scope worktree-id
            (mt/with-temp [:model/TableRemapping _ {:table_id  (mt/id :venues)
                                                    :to_schema "PUBLIC"
                                                    :to_table  "CATEGORIES"}]
              (testing "full values"
                (forget-values!)
                (is (= main-values (:values (params.field-values/get-or-create-field-values! field)))))
              (testing "values under a constraint"
                (is (= 20 (count (:values (params.field-values/get-or-create-field-values!
                                           field [{:field-id (mt/id :venues :id) :op := :value (vec (range 1 21))}])))))))))))))

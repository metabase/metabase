(ns metabase.sync.models.metadata-sync-hashes-test
  (:require
   [clojure.test :refer :all]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db))

(def ^:private hash-a (apply str (repeat 64 "a")))
(def ^:private hash-b (apply str (repeat 64 "b")))

(deftest hash-cache-row-goes-with-its-table-test
  (mt/with-temp [:model/Database {db-id :id}    {}
                 :model/Table    {table-id :id} {:db_id db-id :name "orders"}]
    (t2/insert! :model/MetadataSyncHashCache {:table_id     table-id
                                              :tables_hash  hash-a
                                              :field_count  3
                                              :tables_token "token"
                                              :computed_at  #t "2026-01-01T00:00:00Z"})
    (testing "a row reads back with its time as a time, and with no stats"
      (is (=? {:table_id     table-id
               :tables_hash  hash-a
               :field_count  3
               :tables_token "token"
               :computed_at  #(instance? java.time.temporal.Temporal %)
               :stats_hash   nil
               :stats_token  nil
               :stats_size   nil}
              (t2/select-one :model/MetadataSyncHashCache :table_id table-id))))
    (testing "deleting the Table deletes its row"
      (t2/delete! :model/Table :id table-id)
      (is (not (t2/exists? :model/MetadataSyncHashCache :table_id table-id))))))

(deftest merged-hash-row-goes-with-its-table-test
  (mt/with-temp [:model/Database {db-id :id}    {}
                 :model/Table    {table-id :id} {:db_id db-id :name "orders"}]
    (t2/insert! :model/MetadataSyncMergedHash {:table_id table-id :tables_hash hash-a :links_hash hash-b})
    (testing "a hash of each kind can be missing"
      (is (= {:table_id table-id :tables_hash hash-a :links_hash hash-b :stats_hash nil :field_count nil
              :tables_token nil :stats_token nil}
             (into {} (t2/select-one :model/MetadataSyncMergedHash :table_id table-id)))))
    (testing "deleting the Table deletes its row"
      (t2/delete! :model/Table :id table-id)
      (is (not (t2/exists? :model/MetadataSyncMergedHash :table_id table-id))))))

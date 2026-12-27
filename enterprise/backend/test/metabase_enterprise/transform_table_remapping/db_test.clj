(ns metabase-enterprise.transform-table-remapping.db-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.transform-table-remapping.db :as transform-table-remapping.db]
   [metabase.test :as mt]))

(deftest partitioned-reads-test
  (mt/with-temp [:model/Database {db-1 :id} {}
                 :model/Database {db-2 :id} {}
                 :model/Database {db-3 :id} {}
                 :model/Table    _ {:db_id db-1 :schema "nest" :name "wren" :active true}
                 :model/Table    _ {:db_id db-1 :schema "nest" :name "finch" :active true}
                 :model/Table    _ {:db_id db-1 :schema "nest" :name "heron" :active true}
                 :model/Table    _ {:db_id db-1 :schema "nest" :name "dodo" :active false}
                 :model/Table    _ {:db_id db-1 :schema "marsh" :name "stork" :active true}
                 :model/TransformTableRemapping {remapping-1 :id} {:database_id     db-1
                                                                   :from_schema     "nest"
                                                                   :from_table_name "wren"
                                                                   :to_schema       "dev"
                                                                   :to_table_name   "wren"}
                 :model/TransformTableRemapping {remapping-3 :id} {:database_id     db-3
                                                                   :from_schema     "nest"
                                                                   :from_table_name "wren"
                                                                   :to_schema       "dev"
                                                                   :to_table_name   "wren"}]
    (mt/with-partition-size 2
      (is (= #{db-1 db-2 db-3}
             (set (keys (transform-table-remapping.db/databases [db-1 db-2 db-3])))))
      (is (= #{remapping-1 remapping-3}
             (into #{}
                   (map :id)
                   (transform-table-remapping.db/transform-table-remappings-of-databases [db-1 db-2 db-3]))))
      (is (= #{"wren" "finch" "heron"}
             (transform-table-remapping.db/active-table-names-in-schema
              db-1 "nest" ["wren" "finch" "heron" "dodo" "stork"]))))))

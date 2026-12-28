(ns metabase-enterprise.table-remapping.db-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.table-remapping.db :as table-remapping.db]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(deftest ^:synchronized reads-over-partitions-test
  (mt/with-temp [:model/Database {db-id :id} {}
                 :model/Table    _           {:db_id db-id :schema "public" :name "orders" :active true}
                 :model/Table    _           {:db_id db-id :schema "public" :name "people" :active true}
                 :model/Table    _           {:db_id db-id :schema "public" :name "tickets" :active true}]
    (let [known #(table-remapping.db/active-table-names-in-schema db-id "public" ["orders" "people" "tickets" "tasks"])]
      (is (= #{"orders" "people" "tickets"}
             (known)
             (mt/with-partition-size 2 (known))))
      (testing "four names in partitions of two take two statements"
        (is (= 1 (t2/with-call-count [calls] (known) (calls))))
        (is (= 2 (t2/with-call-count [calls] (mt/with-partition-size 2 (known)) (calls))))))))

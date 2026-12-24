(ns metabase-enterprise.workspaces.models.table-remapping-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.workspaces.models.table-remapping :as table-remapping]
   [metabase.events.test-util :as events.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db))

(deftest write-function-statement-counts-do-not-grow-with-databases-test
  (mt/with-temp [:model/Database {d1 :id} {}
                 :model/Database {d2 :id} {}
                 :model/Database {d3 :id} {}
                 :model/Database {d4 :id} {}
                 :model/Database {d5 :id} {}
                 :model/Database {d6 :id} {}]
    (let [database-ids [d1 d2 d3 d4 d5 d6]
          delete!      (fn [ids]
                         (doseq [id ids]
                           (table-remapping/upsert-table-remapping! id {:schema "s" :table "from"} {:schema "t" :table "to"}))
                         (events.tu/statement-count! #(table-remapping/delete-table-remappings-of-databases! ids)))]
      (delete! (take 1 database-ids))
      (is (= (delete! (take 2 database-ids)) (delete! (take 6 database-ids)))))))

(deftest delete-table-remappings-into!-test
  (mt/with-temp [:model/Database {db-id :id} {}
                 :model/Database {other-db-id :id} {}]
    (let [remap!  (fn [database-id from-table to-schema]
                    (table-remapping/upsert-table-remapping! database-id
                                                             {:schema "public" :table from-table}
                                                             {:schema to-schema :table from-table}))
          remains #(t2/select-fn-set (juxt :database_id :to_schema :from_table_name) :model/TableRemapping
                                     :database_id [:in [db-id other-db-id]])]
      (remap! db-id "orders" "ws_a")
      (remap! db-id "products" "ws_a")
      (remap! db-id "customers" "ws_b")
      (remap! other-db-id "orders" "ws_a")
      (testing "a schema that no remapping points into deletes nothing"
        (is (= 0 (table-remapping/delete-table-remappings-into! db-id "never_provisioned")))
        (is (= 0 (table-remapping/delete-table-remappings-into! db-id ""))))
      (testing "only the remappings of this Database into this schema are deleted"
        (is (= 2 (table-remapping/delete-table-remappings-into! db-id "ws_a")))
        (is (= #{[db-id "ws_b" "customers"] [other-db-id "ws_a" "orders"]} (remains)))))))

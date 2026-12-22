(ns metabase-enterprise.permission-debug.db-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.permission-debug.db :as permission-debug.db]
   [metabase.permissions.core :as perms]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(deftest ^:synchronized reads-over-partitions-test
  (mt/with-temp [:model/PermissionsGroup {group-1 :id} {:name "One"}
                 :model/PermissionsGroup {group-2 :id} {:name "Two"}
                 :model/PermissionsGroup {group-3 :id} {:name "Three"}
                 :model/Database {db-2 :id} {:engine :h2}
                 :model/Database {db-3 :id} {:engine :h2}
                 :model/ConnectionImpersonation _ {:group_id group-1 :db_id (mt/id) :attribute "a"}
                 :model/ConnectionImpersonation _ {:group_id group-2 :db_id (mt/id) :attribute "b"}
                 :model/ConnectionImpersonation _ {:group_id group-3 :db_id db-2 :attribute "c"}
                 :model/Sandbox _ {:group_id group-1 :table_id (mt/id :venues)}
                 :model/Sandbox _ {:group_id group-2 :table_id (mt/id :venues)}
                 :model/Sandbox _ {:group_id group-3 :table_id (mt/id :checkins)}
                 :model/DatabaseRouter _ {:database_id (mt/id) :user_attribute "x"}
                 :model/DatabaseRouter _ {:database_id db-2 :user_attribute "y"}
                 :model/DatabaseRouter _ {:database_id db-3 :user_attribute "z"}]
    (doseq [group-id [group-1 group-2 group-3]]
      (perms/set-database-permission! group-id (mt/id) :perms/view-data :unrestricted))
    (let [table-ids (set (t2/select-pks-vec :model/Table :db_id (mt/id)))
          field-ids (set (take 5 (t2/select-pks-vec :model/Field :table_id [:in table-ids])))
          db-ids    #{(mt/id) db-2 db-3}]
      (testing "a read of ids in partitions of 2 gives the rows of one read, in the same order"
        (doseq [[label f] {"tables"         #(permission-debug.db/tables-with-database table-ids)
                           "field labels"   #(permission-debug.db/field-labels field-ids)
                           "impersonations" #(permission-debug.db/impersonations #{group-1 group-2 group-3} db-ids)
                           "sandboxes"      #(permission-debug.db/sandboxes #{group-1 group-2 group-3} db-ids)
                           "routers"        #(permission-debug.db/routers db-ids)
                           "unrestricted"   #(permission-debug.db/unrestricted-view-data-groups
                                              [group-1 group-2 group-3] #{(mt/id)})}]
          (testing label
            (is (< 2 (count (f))))
            (is (= (f) (mt/with-partition-size 2 (f))))
            (testing "with one statement for each partition"
              (t2/with-call-count [call-count]
                (mt/with-partition-size 2 (f))
                (is (< 1 (call-count)))))))))))

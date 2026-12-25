(ns ^:mb/app-db-migrations-test ^:mb/mysql8-migration-group metabase.permissions.data-permissions-test
  (:require
   [clojure.set :as set]
   [clojure.test :refer :all]
   [metabase.api.common :as api]
   [metabase.app-db.core :as mdb]
   [metabase.app-db.schema-migrations-test.impl :as impl]
   [metabase.config.core :as config]
   [metabase.events.test-util :as events.tu]
   [metabase.permissions-rest.data-permissions.graph :as data-perms.graph]
   [metabase.permissions.data-permissions :as data-perms]
   [metabase.permissions.models.data-permissions :as data-permissions]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.test :as mt]
   [metabase.warehouse-schema.models.table :as table]
   [metabase.warehouses.models.database :as database]
   [toucan2.core :as t2])
  (:import
   (clojure.lang ExceptionInfo)))

(set! *warn-on-reflection* true)

(deftest ^:parallel coalesce-test
  (testing "`coalesce` correctly returns the most permissive value by default"
    (are [expected args] (= expected (apply data-perms/coalesce args))
      :unrestricted    [:perms/view-data #{:unrestricted :legacy-no-self-service :blocked}]
      :unrestricted    [:perms/view-data #{:unrestricted :legacy-no-self-service}]
      :blocked         [:perms/view-data #{:legacy-no-self-service :blocked}]
      :blocked         [:perms/view-data #{:blocked}]
      nil              [:perms/view-data #{}])))

(deftest ^:parallel coalesce-ranks-test
  (testing "coalesces the values ranked mn and mx"
    (are [expected mn mx] (= expected (#'data-perms/coalesce-ranks :perms/create-queries mn mx))
      :query-builder-and-native 0   2
      :query-builder            1   1
      :no                       2   2
      nil                       nil nil))
  (testing ":blocked overrides :legacy-no-self-service but not :unrestricted"
    (are [expected mn mx] (= expected (#'data-perms/coalesce-ranks :perms/view-data mn mx))
      :unrestricted           0 2
      :blocked                1 2
      :legacy-no-self-service 1 1
      :blocked                2 2)))

(deftest ^:parallel at-least-as-permissive?-test
  (testing "at-least-as-permissive? correctly compares permission values"
    (is (data-perms/at-least-as-permissive? :perms/view-data :unrestricted :unrestricted))
    (is (data-perms/at-least-as-permissive? :perms/view-data :unrestricted :legacy-no-self-service))
    (is (data-perms/at-least-as-permissive? :perms/view-data :unrestricted :blocked))
    (is (not (data-perms/at-least-as-permissive? :perms/view-data :legacy-no-self-service :unrestricted)))
    (is (data-perms/at-least-as-permissive? :perms/view-data :legacy-no-self-service :legacy-no-self-service))
    (is (data-perms/at-least-as-permissive? :perms/view-data :legacy-no-self-service :blocked))
    (is (not (data-perms/at-least-as-permissive? :perms/view-data :blocked :unrestricted)))
    (is (not (data-perms/at-least-as-permissive? :perms/view-data :blocked :legacy-no-self-service)))
    (is (data-perms/at-least-as-permissive? :perms/view-data :blocked :blocked))))

(deftest destination-db-permissions-batch-insert-throws-test
  (testing "create-data-permissions! throws for a destination database row"
    (mt/with-temp [:model/PermissionsGroup {group-id :id}      {}
                   :model/Database         {router-db-id :id}  {}
                   :model/Database         {destination-db-id :id} {:router_database_id router-db-id}]
      (is (thrown-with-msg?
           ExceptionInfo
           #"destination database"
           (data-permissions/create-data-permissions!
            [{:db_id      destination-db-id
              :group_id   group-id
              :perm_type  :perms/view-data
              :perm_value :unrestricted}]))))))

(deftest assert-no-destination-db-permissions!-test
  (mt/with-temp [:model/PermissionsGroup {group-id :id}          {}
                 :model/Database         {normal-db-id :id}      {}
                 :model/Database         {router-db-id :id}      {}
                 :model/Database         {destination-db-id :id} {:router_database_id router-db-id}]
    (let [dest-row   {:db_id destination-db-id :group_id group-id
                      :perm_type :perms/view-data :perm_value :unrestricted}
          normal-row {:db_id normal-db-id :group_id group-id
                      :perm_type :perms/view-data :perm_value :unrestricted}]
      (testing "a single destination-db row throws"
        (is (thrown-with-msg?
             ExceptionInfo
             #"destination database"
             (data-permissions/assert-no-destination-db-permissions! [dest-row]))))
      (testing "a batch mixing a destination-db row with normal-db rows throws"
        (is (thrown-with-msg?
             ExceptionInfo
             #"destination database"
             (data-permissions/assert-no-destination-db-permissions! [normal-row dest-row]))))
      (testing "rows on several Databases, the destination one after the others, throw and write nothing"
        (mt/with-temp [:model/PermissionsGroup {other-group-id :id} {}]
          (is (=? {:status-code 400 :destination-db-ids [destination-db-id]}
                  (try
                    (data-permissions/create-data-permissions!
                     [(assoc normal-row :group_id other-group-id)
                      (assoc normal-row :group_id other-group-id :db_id router-db-id)
                      (assoc dest-row :group_id other-group-id)])
                    nil
                    (catch ExceptionInfo e
                      (is (re-find #"Cannot grant permissions on a destination database" (ex-message e)))
                      (ex-data e)))))
          (is (not (t2/exists? :model/DataPermissions :group_id other-group-id :db_id [:in [normal-db-id router-db-id]]
                               :perm_type :perms/view-data)))))
      (testing "an all-normal-db batch does not throw"
        (is (nil? (data-permissions/assert-no-destination-db-permissions! [normal-row normal-row]))))
      (testing "an empty seq does not throw"
        (is (nil? (data-permissions/assert-no-destination-db-permissions! [])))))))

(deftest destination-check-follows-database-created-after-earlier-check-test
  (testing "a Database id checked before it exists is refused once a destination Database takes it"
    (mt/with-temp [:model/PermissionsGroup {group-id :id}     {}
                   :model/Database         {router-db-id :id} {}]
      (let [db-id (+ 1000000 (t2/select-one-fn :max-id [:model/Database [[:max :id] :max-id]]))
            row   {:db_id db-id :group_id group-id :perm_type :perms/view-data :perm_value :unrestricted}]
        (is (nil? (data-permissions/assert-no-destination-db-permissions! [row])))
        (mt/with-temp [:model/Database _ {:id db-id :router_database_id router-db-id}]
          (is (thrown-with-msg? ExceptionInfo #"destination database"
                                (data-permissions/assert-no-destination-db-permissions! [row]))))))))

(deftest create-data-permissions-statement-count-test
  (testing "rows on fresh Databases are checked for routing destinations in as many statements for 2 Databases as for 6"
    (mt/with-temp [:model/PermissionsGroup {group-id :id} {}]
      (mt/with-model-cleanup [:model/Database :model/DataPermissions]
        (let [counted (fn [n]
                        (let [db-ids (vec (t2/insert-returning-pks! :model/Database
                                                                    (repeatedly n #(mt/with-temp-defaults :model/Database))))]
                          (t2/delete! :model/DataPermissions :group_id group-id)
                          (t2/with-call-count [call-count]
                            (data-permissions/create-data-permissions!
                             (for [db-id db-ids]
                               {:db_id db-id :group_id group-id :perm_type :perms/view-data :perm_value :unrestricted}))
                            (call-count))))]
          (counted 1)
          (is (= (counted 2) (counted 6))))))))

(deftest admin-permission-graph-excludes-destination-dbs-test
  (testing "the admin permission graph covers routers but not their destinations"
    (mt/with-temp [:model/Database {router-db-id :id}      {}
                   :model/Database {destination-db-id :id} {:router_database_id router-db-id}]
      (let [graph (data-perms/permissions-for-user (mt/user->id :crowberto))]
        (is (contains? graph router-db-id))
        (is (not (contains? graph destination-db-id)))))))

(deftest destination-db-permissions-positive-control-test
  (testing "inserting a perm row for a normal (non-destination) db still succeeds"
    (mt/with-temp [:model/PermissionsGroup {group-id :id}     {}
                   :model/Database         {normal-db-id :id} {}]
      (mt/with-restored-data-perms-for-group! group-id
        (testing "via raw t2/insert!"
          ;; clear the default rows first — data_permissions has a unique constraint per scope
          (t2/delete! :model/DataPermissions :db_id normal-db-id :group_id group-id)
          (is (t2/insert! :model/DataPermissions {:db_id      normal-db-id
                                                  :group_id   group-id
                                                  :perm_type  :perms/view-data
                                                  :perm_value :unrestricted})))
        (testing "via create-data-permissions!"
          (t2/delete! :model/DataPermissions :db_id normal-db-id :group_id group-id)
          (is (nil? (data-permissions/create-data-permissions!
                     [{:db_id      normal-db-id
                       :group_id   group-id
                       :perm_type  :perms/view-data
                       :perm_value :unrestricted}])))
          (is (t2/exists? :model/DataPermissions
                          :db_id normal-db-id :group_id group-id
                          :perm_type :perms/view-data)))))))

(deftest set-database-permission!-test
  (mt/with-temp [:model/PermissionsGroup {group-id :id}    {}
                 :model/Database         {database-id :id} {}]
    (let [perm-value (fn [perm-type] (t2/select-one-fn :perm_value
                                                       :model/DataPermissions
                                                       :db_id     database-id
                                                       :group_id  group-id
                                                       :perm_type perm-type))]
      (mt/with-restored-data-perms-for-group! group-id
        (testing "`set-database-permission!` correctly updates an individual database's permissions"
          (data-perms/set-database-permission! group-id database-id :perms/create-queries :no)
          (is (= :no (perm-value :perms/create-queries)))
          (data-perms/set-database-permission! group-id database-id :perms/create-queries :query-builder)
          (is (= :query-builder (perm-value :perms/create-queries))))
        (testing "`set-database-permission!` sets native query permissions to :no if data access is set to :blocked"
          (data-perms/set-database-permission! group-id database-id :perms/view-data :blocked)
          (is (= :blocked (perm-value :perms/view-data)))
          (is (= :no (perm-value :perms/create-queries))))
        (testing "A database-level permission cannot be set to an invalid value"
          (is (thrown-with-msg?
               ExceptionInfo
               #"Invalid permission value :invalid-value for permission type :perms/create-queries"
               (data-perms/set-database-permission! group-id database-id :perms/create-queries :invalid-value))))))))

(deftest set-database-permission!-implied-rows-are-not-duplicated-test
  (testing "Blocking view-data implies `:perms/transforms :no` both directly and via the implied
            `create-queries :no`; the implied row must only be written once (UXW-4927)"
    (mt/with-temp [:model/PermissionsGroup {group-id :id}    {}
                   :model/Database         {database-id :id} {}]
      (mt/with-restored-data-perms-for-group! group-id
        (data-perms/set-database-permission! group-id database-id :perms/view-data :blocked)
        (is (= 1 (t2/count :model/DataPermissions
                           :db_id     database-id
                           :group_id  group-id
                           :perm_type :perms/transforms)))))))

(deftest set-table-permission!-implied-rows-are-not-duplicated-test
  (testing "Coalescing table perms to a DB-level row must not duplicate the implied view-data row:
            the coalesced `create-queries` row implies DB-level `view-data :unrestricted`, and the
            recursive table-level view-data call coalesces to that same row (UXW-4927)"
    (mt/with-temp [:model/PermissionsGroup {group-id :id}    {}
                   :model/Database         {database-id :id} {}
                   :model/Table            {table-id-1 :id}  {:db_id database-id}
                   :model/Table            {table-id-2 :id}  {:db_id database-id}]
      (mt/with-restored-data-perms-for-group! group-id
        ;; Start from a clean slate so we exercise the no-existing-db-permission path
        (t2/delete! :model/DataPermissions :group_id group-id)
        (data-perms/set-table-permission! group-id table-id-1 :perms/create-queries :query-builder)
        ;; This call makes all tables agree on :query-builder, so both the create-queries rows and the
        ;; implied view-data rows coalesce to DB-level rows
        (data-perms/set-table-permission! group-id table-id-2 :perms/create-queries :query-builder)
        (is (= 1 (t2/count :model/DataPermissions
                           :db_id     database-id
                           :group_id  group-id
                           :perm_type :perms/view-data)))))))

(deftest set-table-permissions!-test
  (mt/with-temp [:model/PermissionsGroup {group-id :id}      {}
                 :model/Database         {database-id :id}   {}
                 :model/Database         {database-id-2 :id} {}
                 :model/Table            {table-id-1 :id
                                          :as table-1}       {:db_id database-id}
                 :model/Table            {table-id-2 :id}    {:db_id database-id}
                 :model/Table            {table-id-3 :id}    {:db_id database-id}
                 :model/Table            {table-id-4 :id}    {:db_id database-id-2}]
    (let [create-queries-perm-value (fn [table-id] (t2/select-one-fn :perm_value :model/DataPermissions
                                                                     :db_id     database-id
                                                                     :group_id  group-id
                                                                     :table_id  table-id
                                                                     :perm_type :perms/create-queries))]
      (mt/with-restored-data-perms-for-group! group-id
        (testing "`set-table-permissions!` can set individual table permissions to different values"
          (data-perms/set-table-permissions! group-id :perms/create-queries {table-id-1 :no
                                                                             table-id-2 :query-builder
                                                                             table-id-3 :no})
          (is (= :no            (create-queries-perm-value table-id-1)))
          (is (= :query-builder (create-queries-perm-value table-id-2)))
          (is (= :no            (create-queries-perm-value table-id-3))))
        (testing "`set-table-permissions!` can set individual table permissions passed in as the full tables"
          (data-perms/set-table-permissions! group-id :perms/create-queries {table-1 :query-builder})
          (is (= :query-builder (create-queries-perm-value table-id-1))))
        (testing "`set-table-permission!` coalesces table perms to a DB-level value if they're all the same"
          (data-perms/set-table-permissions! group-id :perms/create-queries {table-id-1 :no
                                                                             table-id-2 :no})
          (is (= :no (create-queries-perm-value nil)))
          (is (nil?  (create-queries-perm-value table-id-1)))
          (is (nil?  (create-queries-perm-value table-id-2)))
          (is (nil?  (create-queries-perm-value table-id-3))))
        (testing "`set-table-permission!` breaks table perms out again if any are modified"
          (data-perms/set-table-permissions! group-id :perms/create-queries {table-id-2 :query-builder
                                                                             table-id-3 :no})
          (is (nil?             (create-queries-perm-value nil)))
          (is (= :no            (create-queries-perm-value table-id-1)))
          (is (= :query-builder (create-queries-perm-value table-id-2)))
          (is (= :no            (create-queries-perm-value table-id-3))))
        (testing "A non table-level permission cannot be set"
          (is (thrown-with-msg?
               ExceptionInfo
               #"Permission type :perms/manage-database cannot be set on tables."
               (data-perms/set-table-permissions! group-id :perms/manage-database {table-id-1 :yes}))))
        (testing "A table-level permission cannot be set to an invalid value"
          (is (thrown-with-msg?
               ExceptionInfo
               #"Invalid permission value :invalid for permission type :perms/create-queries"
               (data-perms/set-table-permissions! group-id :perms/create-queries {table-id-1 :invalid}))))
        (testing "A table-level permission can be set to :block"
          (is (= nil (data-perms/set-table-permissions! group-id :perms/view-data {table-id-1 :blocked}))))
        (testing "Table-level permissions can only be set in bulk for tables in the same database"
          (is (thrown-with-msg?
               ExceptionInfo
               #"All tables must belong to the same database."
               (data-perms/set-table-permissions! group-id :perms/create-queries {table-id-3 :query-builder
                                                                                  table-id-4 :query-builder}))))
        (testing "Setting block permissions at the database level clears table-level query query perms"
          (data-perms/set-database-permission! group-id database-id :perms/view-data :blocked)
          (is (= :no (create-queries-perm-value nil)))
          (is (nil?  (create-queries-perm-value table-id-1)))
          (is (nil?  (create-queries-perm-value table-id-2)))
          (is (nil?  (create-queries-perm-value table-id-3))))
        (testing "Setting view-data to :blocked for tables also sets create-queries and download-results to :no"
          (let [download-results-perm-value (fn [table-id] (t2/select-one-fn :perm_value :model/DataPermissions
                                                                             :db_id     database-id
                                                                             :group_id  group-id
                                                                             :table_id  table-id
                                                                             :perm_type :perms/download-results))]
            ;; First set up some initial permissions
            (data-perms/set-table-permissions! group-id :perms/view-data {table-id-1 :unrestricted
                                                                          table-id-2 :unrestricted})
            (data-perms/set-table-permissions! group-id :perms/create-queries {table-id-1 :query-builder
                                                                               table-id-2 :query-builder})
            (data-perms/set-table-permissions! group-id :perms/download-results {table-id-1 :one-million-rows
                                                                                 table-id-2 :one-million-rows})
            ;; Now set view-data to :blocked for table-id-1 only
            (data-perms/set-table-permissions! group-id :perms/view-data {table-id-1 :blocked})
            ;; Verify that create-queries and download-results are set to :no for table-id-1
            (is (= :no (create-queries-perm-value table-id-1)))
            (is (= :no (download-results-perm-value table-id-1)))
            ;; Verify that table-id-2 permissions are unchanged
            (is (= :query-builder (create-queries-perm-value table-id-2)))
            (is (= :one-million-rows (download-results-perm-value table-id-2)))))))))

(deftest database-permission-for-user-test
  (mt/with-temp [:model/PermissionsGroup           {group-id-1 :id}    {}
                 :model/PermissionsGroup           {group-id-2 :id}    {}
                 :model/User                       {user-id :id}       {}
                 :model/PermissionsGroupMembership {}                  {:user_id  user-id
                                                                        :group_id group-id-1}
                 :model/PermissionsGroupMembership {}                  {:user_id  user-id
                                                                        :group_id group-id-2}
                 :model/Database                   {database-id-1 :id} {}
                 :model/Database                   {database-id-2 :id} {}]
    (mt/with-restored-data-perms-for-groups! [group-id-1 group-id-2]
      (testing "`database-permission-for-user` coalesces permissions from all groups a user is in"
        (data-perms/set-database-permission! group-id-1 database-id-1 :perms/manage-database :yes)
        (data-perms/set-database-permission! group-id-2 database-id-1 :perms/manage-database :no)
        (is (= :yes (get (data-perms/database-permissions-for-user (data-perms/user-info user-id) :perms/manage-database [database-id-1]) database-id-1))))
      (testing "`database-permission-for-user` falls back to the least permissive value if no value exists for the user"
        (t2/delete! :model/DataPermissions :db_id database-id-2)
        (is (= :no (get (data-perms/database-permissions-for-user (data-perms/user-info user-id) :perms/manage-database [database-id-2]) database-id-2))))
      (testing "Admins always have the most permissive value, regardless of group membership"
        (is (= :yes (get (data-perms/database-permissions-for-user (data-perms/user-info (mt/user->id :crowberto)) :perms/manage-database [database-id-2]) database-id-2)))))))

(deftest table-permission-for-user-absent-table-still-sees-database-grant-test
  (testing "a check against a table that doesn't exist still sees the database-level grant"
    ;; `query-permissions.impl` denies a query whose permissions it can't compute by asking about table 0, and that
    ;; question has to be answerable — scoping the database-level rows to the tables named would find nothing.
    (mt/with-temp [:model/PermissionsGroup           {group-id :id} {}
                   :model/User                       {user-id :id}  {}
                   :model/PermissionsGroupMembership {}             {:user_id  user-id
                                                                     :group_id group-id}
                   :model/Database                   {db-id :id}    {}]
      (mt/with-no-data-perms-for-all-users!
        (mt/with-restored-data-perms-for-group! group-id
          (data-perms/set-database-permission! group-id db-id :perms/create-queries :query-builder)
          (is (= :query-builder
                 (get (data-perms/table-permissions-for-user (data-perms/user-info user-id) :perms/create-queries {0 db-id}) 0))))))))

(deftest table-permission-for-user-uses-database-level-grant-test
  (testing "a permission stored as a single database-level row applies to every table in that database"
    (mt/with-temp [:model/PermissionsGroup           {group-id :id}  {}
                   :model/User                       {user-id :id}   {}
                   :model/PermissionsGroupMembership {}              {:user_id  user-id
                                                                      :group_id group-id}
                   :model/Database                   {db-id :id}     {}
                   :model/Table                      {table-id :id}  {:db_id db-id}]
      (mt/with-no-data-perms-for-all-users!
        (mt/with-restored-data-perms-for-group! group-id
          (data-perms/set-database-permission! group-id db-id :perms/create-queries :query-builder)
          (is (= :query-builder
                 (get (data-perms/table-permissions-for-user (data-perms/user-info user-id) :perms/create-queries {table-id db-id}) table-id))
              "the database-level row must be loaded alongside the table's own rows")
          (testing "and a table-level grant still overrides it"
            (data-perms/set-table-permission! group-id table-id :perms/create-queries :no)
            (is (= :no
                   (get (data-perms/table-permissions-for-user (data-perms/user-info user-id) :perms/create-queries {table-id db-id}) table-id)))))))))

(deftest table-permission-for-user-test
  (mt/with-temp [:model/PermissionsGroup           {group-id-1 :id}  {}
                 :model/PermissionsGroup           {group-id-2 :id}  {}
                 :model/User                       {user-id   :id}   {}
                 :model/PermissionsGroupMembership {}                {:user_id  user-id
                                                                      :group_id group-id-1}
                 :model/PermissionsGroupMembership {}                {:user_id  user-id
                                                                      :group_id group-id-2}
                 :model/Database                   {database-id :id} {}
                 :model/Table                      {table-id-1 :id}  {:db_id database-id}
                 :model/Table                      {table-id-2 :id}  {:db_id database-id}]
    ;; Revoke All Users perms so that it doesn't override perms in the new groups
    (mt/with-no-data-perms-for-all-users!
      (mt/with-restored-data-perms-for-groups! [group-id-1 group-id-2]
        (testing "`table-permission-for-user` coalesces permissions from all groups a user is in"
          (data-perms/set-table-permission! group-id-1 table-id-1 :perms/create-queries :query-builder)
          (data-perms/set-table-permission! group-id-2 table-id-1 :perms/create-queries :no)
          (data-perms/set-table-permission! (perms-group/all-users) table-id-1 :perms/create-queries :no)
          (is (= :query-builder (get (data-perms/table-permissions-for-user (data-perms/user-info user-id) :perms/create-queries {table-id-1 database-id}) table-id-1))))
        (testing "`table-permission-for-user` falls back to the least permissive value if no value exists for the user"
          (t2/delete! :model/DataPermissions :db_id database-id)
          (is (= :no (get (data-perms/table-permissions-for-user (data-perms/user-info user-id) :perms/create-queries {table-id-2 database-id}) table-id-2))))
        (testing "Admins always have the most permissive value, regardless of group membership"
          (is (= :query-builder-and-native (get (data-perms/table-permissions-for-user (data-perms/user-info (mt/user->id :crowberto)) :perms/create-queries {table-id-2 database-id}) table-id-2))))
        (mt/with-restored-data-perms-for-groups! [group-id-1 group-id-2])))))

(deftest inactive-table-permission-test
  (testing "An inactive table appears as if it has no permissions, and is not cached"
    (mt/with-temp [:model/PermissionsGroup           {group-id-1 :id}  {}
                   :model/User                       {user-id   :id}   {}
                   :model/PermissionsGroupMembership {}                {:user_id  user-id
                                                                        :group_id group-id-1}
                   :model/Database                   {database-id :id} {}
                   :model/Table                      {table-id-1 :id}  {:db_id database-id}]
      ;; Revoke All Users perms so that it doesn't override perms in the new groups
      (mt/with-no-data-perms-for-all-users!
        (data-perms/set-database-permission! group-id-1 database-id :perms/view-data :blocked)
        (data-perms/set-table-permission! group-id-1 table-id-1 :perms/view-data :unrestricted)
        (is (= :unrestricted
               (get (data-perms/table-permissions-for-user (data-perms/user-info user-id) :perms/view-data {table-id-1 database-id}) table-id-1)))
        (t2/update! :model/Table :id table-id-1 {:active false})
        (testing "Deactivated table has minimum permissions when reading straight from DB"
          (is (= :blocked (get (data-perms/table-permissions-for-user (data-perms/user-info user-id) :perms/view-data {table-id-1 database-id}) table-id-1))))
        (testing "Deactivated table has minimum permissions when reading from cache"
          (is (= :blocked (get (data-perms/table-permissions-for-user (data-perms/user-info user-id) :perms/view-data {table-id-1 database-id}) table-id-1))))
        (testing "Reactivating the table allows the perms to be read again"
          (t2/update! :model/Table :id table-id-1 {:active true})
          (is (= :unrestricted
                 (get (data-perms/table-permissions-for-user (data-perms/user-info user-id) :perms/view-data {table-id-1 database-id}) table-id-1))))))))

(deftest most-permissive-permission-across-databases-test
  (mt/with-temp [:model/PermissionsGroup           {group-id :id}      {}
                 :model/User                       {user-id :id}       {}
                 :model/PermissionsGroupMembership {}                  {:user_id  user-id
                                                                        :group_id group-id}
                 :model/Database                   {database-id :id}   {}
                 :model/Table                      {table-id-1 :id}    {:db_id database-id}
                 :model/Table                      {table-id-2 :id}    {:db_id database-id}
                 :model/Database                   {database-id-2 :id} {}]
    (mt/with-no-data-perms-for-all-users!
      (t2/delete! :model/DataPermissions :group_id group-id)
      (data-perms/set-table-permission! group-id table-id-1 :perms/create-queries :query-builder)
      (data-perms/set-table-permission! group-id table-id-2 :perms/create-queries :no)
      (data-perms/set-database-permission! group-id database-id-2 :perms/create-queries :no)
      (testing "per-table grant on one database wins over others"
        (is (= :query-builder
               (data-perms/some-table-permission-for-user (data-perms/user-info user-id) :perms/create-queries)))
        (is (false? (data-perms/user-has-highest-permission-anywhere? (data-perms/user-info user-id) :perms/create-queries))))
      (testing "database-level grant on another database wins over per-table grants"
        (data-perms/set-database-permission! group-id database-id-2 :perms/create-queries :query-builder-and-native)
        (is (= :query-builder-and-native
               (data-perms/some-table-permission-for-user (data-perms/user-info user-id) :perms/create-queries)))
        (is (true? (data-perms/user-has-highest-permission-anywhere? (data-perms/user-info user-id) :perms/create-queries)))
        (is (false? (data-perms/user-has-highest-permission-anywhere? (data-perms/user-info user-id) :perms/create-queries :exclude-db-ids [database-id-2]))))
      (testing "view-data needs database"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"needs a database"
                              (data-perms/some-table-permission-for-user (data-perms/user-info user-id) :perms/view-data)))))))

(deftest inactive-table-grants-ignored-test
  (testing "a grant that exists only on an inactive table does not count for value-aggregating checks"
    (mt/with-temp [:model/PermissionsGroup           {group-id :id}    {}
                   :model/User                       {user-id :id}     {}
                   :model/PermissionsGroupMembership {}                {:user_id  user-id
                                                                        :group_id group-id}
                   :model/Database                   {database-id :id} {}
                   :model/Table                      {table-id :id}    {:db_id database-id}]
      (mt/with-no-data-perms-for-all-users!
        (data-perms/set-table-permission! group-id table-id :perms/manage-table-metadata :yes)
        (letfn [(check! [has-any? most-permissive]
                  (testing "\nreading straight from the DB"
                    (is (= has-any?
                           (data-perms/user-has-highest-permission-anywhere? (data-perms/user-info user-id) :perms/manage-table-metadata)))
                    (is (= most-permissive
                           (get (data-perms/some-table-in-database-permissions-for-user (data-perms/user-info user-id) :perms/manage-table-metadata [database-id]) database-id))))
                  (testing "\nreading from the request cache"
                    (mt/with-current-user user-id
                      (is (= has-any?
                             (data-perms/user-has-highest-permission-anywhere? (data-perms/user-info user-id) :perms/manage-table-metadata)))
                      (is (= most-permissive
                             (get (data-perms/some-table-in-database-permissions-for-user (data-perms/user-info user-id) :perms/manage-table-metadata [database-id]) database-id))))))]
          (testing "\na grant on an active table counts"
            (check! true :yes))
          (testing "\nthe same grant does not count once the table is deactivated"
            (t2/update! :model/Table :id table-id {:active false})
            (check! false :no))
          (testing "\nreactivating the table restores it"
            (t2/update! :model/Table :id table-id {:active true})
            (check! true :yes)))))))

(deftest permissions-for-user-test
  (mt/with-temp [:model/PermissionsGroup           {group-id-1 :id}    {}
                 :model/PermissionsGroup           {group-id-2 :id}    {}
                 :model/User                       {user-id-1 :id}     {}
                 :model/User                       {user-id-2 :id}     {:is_superuser true}
                 :model/PermissionsGroupMembership {}                  {:user_id  user-id-1
                                                                        :group_id group-id-1}
                 :model/PermissionsGroupMembership {}                  {:user_id  user-id-1
                                                                        :group_id group-id-2}
                 :model/PermissionsGroupMembership {}                  {:user_id  user-id-2
                                                                        :group_id group-id-1}
                 :model/PermissionsGroupMembership {}                  {:user_id  user-id-2
                                                                        :group_id group-id-2}
                 :model/Database                   {database-id-1 :id} {}
                 :model/Database                   {database-id-2 :id} {}
                 :model/Table                      {table-id-1 :id}    {:db_id database-id-1}
                 :model/Table                      {table-id-2 :id}    {:db_id database-id-1}]
    (mt/with-no-data-perms-for-all-users!
      ;; Clear the default permissions for the groups
      (t2/delete! :model/DataPermissions :group_id group-id-1)
      (t2/delete! :model/DataPermissions :group_id group-id-2)
      (testing "A single user's data permissions can be fetched as a graph"
        (data-perms/set-database-permission! group-id-1 database-id-1 :perms/view-data :unrestricted)
        (data-perms/set-database-permission! group-id-1 database-id-1 :perms/create-queries :query-builder-and-native)
        (data-perms/set-database-permission! group-id-1 database-id-2 :perms/view-data :blocked)
        (data-perms/set-database-permission! group-id-1 database-id-2 :perms/create-queries :no)
        (is (partial=
             {database-id-1
              {:perms/view-data :unrestricted
               :perms/create-queries :query-builder-and-native}
              database-id-2
              {:perms/view-data :blocked
               :perms/create-queries :no}}
             (data-perms/permissions-for-user user-id-1))))
      (testing "Perms from multiple groups are coalesced"
        (data-perms/set-database-permission! group-id-2 database-id-1 :perms/view-data :unrestricted)
        (data-perms/set-database-permission! group-id-2 database-id-1 :perms/create-queries :no)
        (data-perms/set-database-permission! group-id-2 database-id-2 :perms/view-data :unrestricted)
        (data-perms/set-database-permission! group-id-2 database-id-2 :perms/create-queries :query-builder-and-native)
        (is (partial=
             {database-id-1
              {:perms/view-data :unrestricted
               :perms/create-queries :query-builder-and-native}
              database-id-2
              {:perms/view-data :unrestricted
               :perms/create-queries :query-builder-and-native}}
             (data-perms/permissions-for-user user-id-1))))
      (testing "Table-level perms are included if they're more permissive than any database-level perms"
        (data-perms/set-table-permission! group-id-1 table-id-1 :perms/create-queries :no)
        (data-perms/set-table-permission! group-id-1 table-id-2 :perms/create-queries :query-builder)
        (is (partial=
             {database-id-1
              {:perms/create-queries {table-id-1 :no
                                      table-id-2 :query-builder}}}
             (data-perms/permissions-for-user user-id-1))))
      (testing "Table-level perms are not included if a database-level perm is more permissive"
        (data-perms/set-database-permission! group-id-2 database-id-1 :perms/create-queries :query-builder-and-native)
        (is (partial=
             {database-id-1
              {:perms/create-queries :query-builder-and-native}}
             (data-perms/permissions-for-user user-id-1))))
      (testing "Admins always have full permissions"
        (data-perms/set-database-permission! group-id-1 database-id-1 :perms/view-data :blocked)
        (data-perms/set-database-permission! group-id-1 database-id-1 :perms/create-queries :no)
        (is (partial=
             {database-id-1
              {:perms/view-data :unrestricted
               :perms/create-queries :query-builder-and-native
               :perms/manage-database :yes
               :perms/manage-table-metadata :yes
               :perms/download-results :one-million-rows}}
             (data-perms/permissions-for-user user-id-2)))))))

(deftest data-permissions-graph-test
  (mt/with-temp [:model/PermissionsGroup {group-id-1 :id}      {}
                 :model/PermissionsGroup {group-id-2 :id}      {}
                 :model/Database         {database-id-1 :id}   {}
                 :model/Database         {database-id-2 :id}   {}
                 :model/Table            {table-id-1 :id}      {:db_id database-id-1
                                                                :schema "PUBLIC"}
                 :model/Table            {table-id-2 :id}      {:db_id database-id-1
                                                                :schema "PUBLIC"}
                 :model/Table            {table-id-3 :id}      {:db_id database-id-2
                                                                :schema nil}]
    (mt/with-restored-data-perms-for-groups! [group-id-1 group-id-2]
      ;; Clear the default permissions for the groups
      (t2/delete! :model/DataPermissions :group_id group-id-1)
      (t2/delete! :model/DataPermissions :group_id group-id-2)
      (testing "Data and query permissions can be fetched as a graph"
        (data-perms/set-database-permission! group-id-1 database-id-1 :perms/create-queries :query-builder-and-native)
        (data-perms/set-database-permission! group-id-1 database-id-2 :perms/create-queries :no)
        (data-perms/set-table-permission! group-id-1 table-id-1 :perms/view-data :unrestricted)
        (data-perms/set-table-permission! group-id-1 table-id-2 :perms/view-data :legacy-no-self-service)
        (data-perms/set-table-permission! group-id-1 table-id-3 :perms/view-data :unrestricted)
        (data-perms/set-table-permission! group-id-2 table-id-1 :perms/view-data :legacy-no-self-service)
        (is (partial=
             {group-id-1
              {database-id-1 {:perms/view-data
                              {"PUBLIC"
                               {table-id-1 :unrestricted
                                table-id-2 :legacy-no-self-service}}
                              :perms/create-queries :query-builder-and-native}
               database-id-2 {:perms/view-data :unrestricted
                              :perms/create-queries :no}}
              group-id-2
              {database-id-1 {:perms/view-data :legacy-no-self-service}}}
             (data-perms.graph/data-permissions-graph))))
      (testing "Additional data permissions are included when set"
        (data-perms/set-table-permission! group-id-1 table-id-3 :perms/download-results :one-million-rows)
        (data-perms/set-table-permission! group-id-1 table-id-1 :perms/manage-table-metadata :yes)
        (data-perms/set-database-permission! group-id-1 database-id-2 :perms/manage-database :yes)
        (is (partial=
             {group-id-1
              {database-id-1 {:perms/manage-table-metadata
                              {"PUBLIC"
                               {table-id-1 :yes}}}
               database-id-2 {:perms/download-results
                              {""
                               {table-id-3 :one-million-rows}}
                              :perms/manage-database :yes}}}
             (data-perms.graph/data-permissions-graph))))
      (testing "Data permissions graph can be filtered by group ID, database ID, and permission type"
        (is (= {group-id-1
                {database-id-1 {:perms/view-data
                                {"PUBLIC"
                                 {table-id-1 :unrestricted
                                  table-id-2 :legacy-no-self-service}}
                                :perms/create-queries :query-builder-and-native
                                :perms/manage-table-metadata
                                {"PUBLIC"
                                 {table-id-1 :yes}}}
                 database-id-2 {:perms/view-data :unrestricted
                                :perms/download-results
                                {""
                                 {table-id-3 :one-million-rows}}
                                :perms/manage-database :yes
                                :perms/transforms :no
                                :perms/create-queries :no}}}
               (data-perms.graph/data-permissions-graph :group-id group-id-1)))
        (is (= {group-id-1
                {database-id-1 {:perms/view-data
                                {"PUBLIC"
                                 {table-id-1 :unrestricted
                                  table-id-2 :legacy-no-self-service}}
                                :perms/create-queries :query-builder-and-native
                                :perms/manage-table-metadata
                                {"PUBLIC"
                                 {table-id-1 :yes}}}}}
               (data-perms.graph/data-permissions-graph :group-id group-id-1
                                                        :db-id database-id-1)))
        (is (= {group-id-1
                {database-id-1 {:perms/view-data
                                {"PUBLIC"
                                 {table-id-1 :unrestricted
                                  table-id-2 :legacy-no-self-service}}}}}
               (data-perms.graph/data-permissions-graph :group-id group-id-1
                                                        :db-id database-id-1
                                                        :perm-type :perms/view-data)))))))

(deftest every-table-in-schema-permission-for-user-test
  (mt/with-temp [:model/PermissionsGroup           {group-id-1 :id}    {}
                 :model/User                       {user-id-1 :id}     {}
                 :model/PermissionsGroupMembership {}                  {:user_id  user-id-1
                                                                        :group_id group-id-1}
                 :model/Database                   {database-id-1 :id} {}
                 :model/Table                      {table-id-1 :id}    {:db_id database-id-1
                                                                        :schema "schema_1"}
                 :model/Table                      {table-id-2 :id}    {:db_id database-id-1
                                                                        :schema "schema_1"}]
    (let [all-users-group-id (:id (perms-group/all-users))]
      (mt/with-no-data-perms-for-all-users!
        ;; Clear the default permissions for the groups
        (t2/delete! :model/DataPermissions :group_id group-id-1)
        (testing "'Full' schema-level permission for a group is the lowest permission available for a table in the schema"
          (data-perms/set-table-permission! all-users-group-id table-id-1 :perms/create-queries :no)
          (data-perms/set-table-permission! all-users-group-id table-id-2 :perms/create-queries :no)
          (data-perms/set-table-permission! group-id-1 table-id-1 :perms/create-queries :query-builder)
          (data-perms/set-table-permission! group-id-1 table-id-2 :perms/create-queries :query-builder)
          (is (= :query-builder (data-perms/every-table-in-schema-permission-for-user (data-perms/user-info user-id-1) :perms/create-queries database-id-1 "schema_1"))))
        (testing "Dropping permission for one table means we lose full schema permissions"
          (data-perms/set-table-permission! all-users-group-id table-id-1 :perms/create-queries :no)
          (data-perms/set-table-permission! all-users-group-id table-id-2 :perms/create-queries :no)
          (data-perms/set-table-permission! group-id-1 table-id-1 :perms/create-queries :query-builder)
          (data-perms/set-table-permission! group-id-1 table-id-2 :perms/create-queries :no)
          (is (= :no (data-perms/every-table-in-schema-permission-for-user (data-perms/user-info user-id-1) :perms/create-queries database-id-1 "schema_1"))))
        (testing "Permissions don't merge across groups"
          ;; even if a user has `unrestricted` access to all tables in a schema, that doesn't count as `unrestricted`
          ;; access to the schema unless it was granted to a *single group*.
          (data-perms/set-table-permission! all-users-group-id table-id-1 :perms/create-queries :query-builder)
          (data-perms/set-table-permission! all-users-group-id table-id-2 :perms/create-queries :no)
          (data-perms/set-table-permission! group-id-1 table-id-1 :perms/create-queries :no)
          (data-perms/set-table-permission! group-id-1 table-id-2 :perms/create-queries :query-builder)
          (is (= :no (data-perms/every-table-in-schema-permission-for-user (data-perms/user-info user-id-1) :perms/create-queries database-id-1 "schema_1"))))
        (testing "A schema with no table-level rows falls back to the database-level grant"
          (data-perms/set-database-permission! all-users-group-id database-id-1 :perms/create-queries :no)
          (data-perms/set-database-permission! group-id-1 database-id-1 :perms/create-queries :query-builder)
          (is (= :query-builder (data-perms/every-table-in-schema-permission-for-user (data-perms/user-info user-id-1) :perms/create-queries database-id-1 "schema_with_no_tables"))))
        (testing "A database-level grant is combined with the schema's own table rows, per group"
          ;; group-1 keeps the db-level :query-builder from above, but one table in schema_1 is restricted, so the
          ;; schema as a whole is not fully accessible for that group.
          (data-perms/set-table-permission! group-id-1 table-id-1 :perms/create-queries :query-builder)
          (data-perms/set-table-permission! group-id-1 table-id-2 :perms/create-queries :no)
          (is (= :no (data-perms/every-table-in-schema-permission-for-user (data-perms/user-info user-id-1) :perms/create-queries database-id-1 "schema_1"))))))))

(deftest some-table-in-schema-permission-for-user-test
  (testing "some-table-in-schema-permission-for-user returns the most permissive table-level value within the schema"
    (mt/with-temp [:model/PermissionsGroup           {group-id :id}     {}
                   :model/User                       {user-id :id}      {}
                   :model/PermissionsGroupMembership {}                  {:user_id  user-id
                                                                          :group_id group-id}
                   :model/Database                   {database-id :id}  {}
                   :model/Table                      {table-id-1 :id}   {:db_id database-id :schema "schema_1"}
                   :model/Table                      {table-id-2 :id}   {:db_id database-id :schema "schema_1"}]
      (mt/with-no-data-perms-for-all-users!
        (t2/delete! :model/DataPermissions :group_id group-id)
        (testing "one table at :query-builder + one at :no => :query-builder (least restrictive wins)"
          (data-perms/set-table-permission! group-id table-id-1 :perms/create-queries :query-builder)
          (data-perms/set-table-permission! group-id table-id-2 :perms/create-queries :no)
          (is (= :query-builder
                 (data-perms/some-table-in-schema-permission-for-user (data-perms/user-info user-id) :perms/create-queries database-id "schema_1")))))))
  (testing "databases whose tables have Table.schema = NULL (regression for #46542)"
    (mt/with-temp [:model/PermissionsGroup           {group-id :id}     {}
                   :model/User                       {user-id :id}      {}
                   :model/PermissionsGroupMembership {}                  {:user_id  user-id
                                                                          :group_id group-id}
                   :model/Database                   {database-id :id}  {}
                   :model/Table                      {table-id-1 :id}   {:db_id database-id :schema nil}
                   :model/Table                      {table-id-2 :id}   {:db_id database-id :schema nil}]
      (mt/with-no-data-perms-for-all-users!
        (t2/delete! :model/DataPermissions :group_id group-id)
        (data-perms/set-table-permission! group-id table-id-1 :perms/create-queries :query-builder)
        (data-perms/set-table-permission! group-id table-id-2 :perms/create-queries :no)
        (testing "called with nil schema-name"
          (is (= :query-builder
                 (data-perms/some-table-in-schema-permission-for-user (data-perms/user-info user-id) :perms/create-queries database-id nil))))
        (testing "called with empty-string schema-name (nil and \"\" are equivalent)"
          (is (= :query-builder
                 (data-perms/some-table-in-schema-permission-for-user (data-perms/user-info user-id) :perms/create-queries database-id ""))))))))

(deftest some-table-in-database-permission-for-user-test
  (mt/with-temp [:model/PermissionsGroup           {group-id-1 :id}    {}
                 :model/User                       {user-id-1 :id}     {}
                 :model/PermissionsGroupMembership {}                  {:user_id  user-id-1
                                                                        :group_id group-id-1}
                 :model/Database                   {database-id-1 :id} {}
                 :model/Table                      {table-id-1 :id}    {:db_id database-id-1}
                 :model/Table                      {table-id-2 :id}    {:db_id database-id-1}]
    (let [all-users-group-id (:id (perms-group/all-users))]
      (mt/with-no-data-perms-for-all-users!
        ;; Clear the default permissions for the groups
        (t2/delete! :model/DataPermissions :group_id group-id-1)
        (testing "We get back the highest permission available for a table in the database"
          (data-perms/set-table-permission! all-users-group-id table-id-1 :perms/create-queries :no)
          (data-perms/set-table-permission! all-users-group-id table-id-2 :perms/create-queries :no)
          (data-perms/set-table-permission! group-id-1 table-id-1 :perms/create-queries :query-builder)
          (data-perms/set-table-permission! group-id-1 table-id-2 :perms/create-queries :query-builder)
          (is (= :query-builder (get (data-perms/some-table-in-database-permissions-for-user (data-perms/user-info user-id-1) :perms/create-queries [database-id-1]) database-id-1))))
        (testing "Dropping permission for one table has no effect"
          (data-perms/set-table-permission! all-users-group-id table-id-1 :perms/create-queries :no)
          (data-perms/set-table-permission! all-users-group-id table-id-2 :perms/create-queries :no)
          (data-perms/set-table-permission! group-id-1 table-id-1 :perms/create-queries :query-builder)
          (data-perms/set-table-permission! group-id-1 table-id-2 :perms/create-queries :no)
          (is (= :query-builder (get (data-perms/some-table-in-database-permissions-for-user (data-perms/user-info user-id-1) :perms/create-queries [database-id-1]) database-id-1))))))))

(deftest some-table-in-database-permission-for-user-multiple-groups-test
  (testing "some-table-in-database-permission-for-user with multiple groups"
    (mt/with-temp [:model/PermissionsGroup {group-id-1 :id} {}
                   :model/PermissionsGroup {group-id-2 :id} {}
                   :model/PermissionsGroup {group-id-3 :id} {}
                   :model/User {user-id :id} {}
                   :model/PermissionsGroupMembership {} {:user_id user-id
                                                         :group_id group-id-1}
                   :model/PermissionsGroupMembership {} {:user_id user-id
                                                         :group_id group-id-2}
                   :model/PermissionsGroupMembership {} {:user_id user-id
                                                         :group_id group-id-3}
                   :model/Database {database-id :id} {}
                   :model/Table {table-id-1 :id} {:db_id database-id}
                   :model/Table {table-id-2 :id} {:db_id database-id}
                   :model/Table {table-id-3 :id} {:db_id database-id}]
      (mt/with-no-data-perms-for-all-users!
        ;; Clear the default permissions for all groups
        (doseq [group-id [group-id-1 group-id-2 group-id-3]]
          (t2/delete! :model/DataPermissions :group_id group-id))
        (testing "Returns most permissive permission when user has different levels across groups"
          ;; Group 1: no permissions (least permissive)
          (data-perms/set-table-permission! group-id-1 table-id-1 :perms/create-queries :no)
          (data-perms/set-table-permission! group-id-1 table-id-2 :perms/create-queries :no)
          (data-perms/set-table-permission! group-id-1 table-id-3 :perms/create-queries :no)
          ;; Group 2: query-builder permissions (medium permissive)
          (data-perms/set-table-permission! group-id-2 table-id-1 :perms/create-queries :query-builder)
          (data-perms/set-table-permission! group-id-2 table-id-2 :perms/create-queries :query-builder)
          (data-perms/set-table-permission! group-id-2 table-id-3 :perms/create-queries :no)
          ;; Group 3: native permissions (most permissive)
          (data-perms/set-table-permission! group-id-3 table-id-1 :perms/create-queries :query-builder-and-native)
          (data-perms/set-table-permission! group-id-3 table-id-2 :perms/create-queries :no)
          (data-perms/set-table-permission! group-id-3 table-id-3 :perms/create-queries :no)
          ;; Should return the most permissive permission found across all tables and groups
          (is (= :query-builder-and-native
                 (get (data-perms/some-table-in-database-permissions-for-user (data-perms/user-info user-id) :perms/create-queries [database-id]) database-id))))
        (testing "Coalesces permissions correctly for :perms/view-data"
          ;; Group 1: blocked for all tables
          (data-perms/set-table-permission! group-id-1 table-id-1 :perms/view-data :blocked)
          (data-perms/set-table-permission! group-id-1 table-id-2 :perms/view-data :blocked)
          (data-perms/set-table-permission! group-id-1 table-id-3 :perms/view-data :blocked)
          ;; Group 2: unrestricted for one table
          (data-perms/set-table-permission! group-id-2 table-id-1 :perms/view-data :unrestricted)
          (data-perms/set-table-permission! group-id-2 table-id-2 :perms/view-data :blocked)
          (data-perms/set-table-permission! group-id-2 table-id-3 :perms/view-data :blocked)
          ;; Group 3: legacy-no-self-service for remaining tables
          (data-perms/set-table-permission! group-id-3 table-id-1 :perms/view-data :blocked)
          (data-perms/set-table-permission! group-id-3 table-id-2 :perms/view-data :legacy-no-self-service)
          (data-perms/set-table-permission! group-id-3 table-id-3 :perms/view-data :legacy-no-self-service)
          ;; Should return :unrestricted (most permissive) as per coalesce logic
          (is (= :unrestricted
                 (get (data-perms/some-table-in-database-permissions-for-user (data-perms/user-info user-id) :perms/view-data [database-id]) database-id))))
        (testing "Returns correct permission when all groups have same level"
          ;; All groups have query-builder permission
          (data-perms/set-table-permission! group-id-1 table-id-1 :perms/create-queries :query-builder)
          (data-perms/set-table-permission! group-id-2 table-id-1 :perms/create-queries :query-builder)
          (data-perms/set-table-permission! group-id-3 table-id-1 :perms/create-queries :query-builder)
          (is (= :query-builder
                 (get (data-perms/some-table-in-database-permissions-for-user (data-perms/user-info user-id) :perms/create-queries [database-id]) database-id))))
        (testing "Returns least permissive value when no permissions are granted"
          ;; Remove all permissions
          (doseq [group-id [group-id-1 group-id-2 group-id-3]]
            (t2/delete! :model/DataPermissions :group_id group-id))
          (is (= :no
                 (get (data-perms/some-table-in-database-permissions-for-user (data-perms/user-info user-id) :perms/create-queries [database-id]) database-id))))))))

(deftest set-new-database-permissions!-test
  (mt/with-temp [:model/PermissionsGroup {group-id :id} {}
                 :model/Database         {db-id-1 :id}  {}
                 :model/Database         {db-id-2 :id}  {}]
    (mt/with-model-cleanup [:model/Database]
      ;; First delete the default permissions for the group so we start with a clean slate
      (t2/delete! :model/DataPermissions :group_id group-id)
      (testing "Data permissions... "
        (testing "A new database always gets `unrestricted` perms on OSS"
          ;; EE behavior is tested in `metabase-enterprise.advanced-permissions.common-test`
          (data-perms/set-database-permission! group-id db-id-1 :perms/view-data :unrestricted)
          ;; We don't use `with-temp` to create the new Database because it always grants permissions automatically
          (let [new-db-id (:id (first (database/create-databases! [{:name "Test" :engine :h2 :details {}}])))]
            (is (= :unrestricted (t2/select-one-fn :perm_value
                                                   :model/DataPermissions
                                                   :db_id     new-db-id
                                                   :group_id  group-id
                                                   :perm_type :perms/view-data)))
            (database/delete-databases! [new-db-id]))
          (data-perms/set-database-permission! group-id db-id-1 :perms/view-data :legacy-no-self-service)
          (let [new-db-id (:id (first (database/create-databases! [{:name "Test" :engine :h2 :details {}}])))]
            (is (= :unrestricted (t2/select-one-fn :perm_value
                                                   :model/DataPermissions
                                                   :db_id     new-db-id
                                                   :group_id  group-id
                                                   :perm_type :perms/view-data)))
            (database/delete-databases! [new-db-id]))
          (testing "A new database gets `unrestricted` data perms on OSS even if a group has `blocked` perms for a DB"
            (mt/with-premium-features #{}
              (data-perms/set-database-permission! group-id db-id-2 :perms/view-data :blocked)
              (let [new-db-id (:id (first (database/create-databases! [{:name "Test" :engine :h2 :details {}}])))]
                ;; When EE code is on the classpath the new database fails CLOSED to :blocked for the
                ;; blocked group regardless of token features (UXW-4927); only a true OSS jar (no EE
                ;; code at all) falls back to :unrestricted.
                (is (= (if config/ee-available? :blocked :unrestricted)
                       (t2/select-one-fn :perm_value
                                         :model/DataPermissions
                                         :db_id     new-db-id
                                         :group_id  group-id
                                         :perm_type :perms/view-data))))))))
      (t2/delete! :model/DataPermissions :group_id group-id)
      (testing "Query permissions... "
        (testing "A new database gets `query-builder-and-native` query permissions if a group only has `query-builder-and-native` for other databases"
          (data-perms/set-database-permission! group-id db-id-1 :perms/create-queries :query-builder-and-native)
          (let [new-db-id (:id (first (database/create-databases! [{:name "Test" :engine :h2 :details {}}])))]
            (is (= :query-builder-and-native (t2/select-one-fn :perm_value
                                                               :model/DataPermissions
                                                               :db_id     new-db-id
                                                               :group_id  group-id
                                                               :perm_type :perms/create-queries)))
            (database/delete-databases! [new-db-id])))
        (testing "A new database gets `query-builder` query permissions if a group has `query-builder` for any database"
          (data-perms/set-database-permission! group-id db-id-2 :perms/create-queries :query-builder)
          (let [new-db-id (:id (first (database/create-databases! [{:name "Test" :engine :h2 :details {}}])))]
            (is (= :query-builder (t2/select-one-fn :perm_value
                                                    :model/DataPermissions
                                                    :db_id     new-db-id
                                                    :group_id  group-id
                                                    :perm_type :perms/create-queries)))
            (database/delete-databases! [new-db-id])))
        (testing "A new database gets `no` query permissions if a group has `no` for any database"
          (data-perms/set-database-permission! group-id db-id-2 :perms/create-queries :no)
          (let [new-db-id (:id (first (database/create-databases! [{:name "Test" :engine :h2 :details {}}])))]
            (is (= :no (t2/select-one-fn :perm_value
                                         :model/DataPermissions
                                         :db_id     new-db-id
                                         :group_id  group-id
                                         :perm_type :perms/create-queries)))
            (database/delete-databases! [new-db-id]))))
      (t2/delete! :model/DataPermissions :group_id group-id)
      (testing "Download permissions... "
        (testing "A new database gets `one-million-rows` download permissions if a group only has `one-million-rows` for other databases"
          (data-perms/set-database-permission! group-id db-id-1 :perms/download-results :one-million-rows)
          (let [new-db-id (:id (first (database/create-databases! [{:name "Test" :engine :h2 :details {}}])))]
            (is (= :one-million-rows (t2/select-one-fn :perm_value
                                                       :model/DataPermissions
                                                       :db_id     new-db-id
                                                       :group_id  group-id
                                                       :perm_type :perms/download-results)))
            (database/delete-databases! [new-db-id])))
        (testing "A new database gets `no` download permissions if a group has `no` for any database"
          (data-perms/set-database-permission! group-id db-id-2 :perms/download-results :no)
          (let [new-db-id (:id (first (database/create-databases! [{:name "Test" :engine :h2 :details {}}])))]
            (is (= :no (t2/select-one-fn :perm_value
                                         :model/DataPermissions
                                         :db_id     new-db-id
                                         :group_id  group-id
                                         :perm_type :perms/download-results)))
            (database/delete-databases! [new-db-id])))))))

(deftest set-new-table-permissions!-test
  (mt/with-temp [:model/PermissionsGroup {group-id :id}   {}
                 :model/Database         {db-id :id}      {}
                 :model/Table            {table-id-1 :id} {:db_id db-id :schema "PUBLIC"}
                 :model/Table            {table-id-2 :id} {:db_id db-id :schema "PUBLIC"}
                 :model/Table            {table-id-3 :id} {:db_id db-id :schema "other-schema"}]
    (let [perm-value (fn [table-id] (t2/select-one-fn :perm_value
                                                      :model/DataPermissions
                                                      :db_id     db-id
                                                      :group_id  group-id
                                                      :table_id  table-id
                                                      :perm_type :perms/create-queries))]
      (testing "New table inherits DB-level permission if set"
        (data-perms/set-table-permission! group-id table-id-1 :perms/create-queries :query-builder)
        (data-perms/set-table-permission! group-id table-id-2 :perms/create-queries :query-builder)
        (data-perms/set-table-permission! group-id table-id-3 :perms/create-queries :query-builder)
        (mt/with-model-cleanup [:model/Table]
          (let [[{table-id-4 :id}] (table/create-tables! [{:db_id db-id :schema "PUBLIC" :name "new_table" :active true}])]
            ;; nil table ID is passed to check DB-level value
            (is (= :query-builder (perm-value nil)))
            (is (nil? (perm-value table-id-4))))))
      (testing "New table inherits uniform permission value from schema"
        (data-perms/set-table-permission! group-id table-id-1 :perms/create-queries :query-builder)
        (data-perms/set-table-permission! group-id table-id-2 :perms/create-queries :query-builder)
        (data-perms/set-table-permission! group-id table-id-3 :perms/create-queries :no)
        (mt/with-model-cleanup [:model/Table]
          (let [[{table-id-4 :id}] (table/create-tables! [{:db_id db-id :schema "PUBLIC" :name "new_table" :active true}])]
            (is (= :query-builder (perm-value table-id-4)))))
        (data-perms/set-table-permission! group-id table-id-1 :perms/create-queries :no)
        (data-perms/set-table-permission! group-id table-id-2 :perms/create-queries :no)
        (data-perms/set-table-permission! group-id table-id-3 :perms/create-queries :query-builder)
        (mt/with-model-cleanup [:model/Table]
          (let [[{table-id-4 :id}] (table/create-tables! [{:db_id db-id :schema "PUBLIC" :name "new_table" :active true}])]
            (is (= :no (perm-value table-id-4))))))
      (testing "New table uses default value when schema permissions are not uniform"
        (data-perms/set-table-permission! group-id table-id-1 :perms/create-queries :query-builder)
        (data-perms/set-table-permission! group-id table-id-2 :perms/create-queries :no)
        (data-perms/set-table-permission! group-id table-id-3 :perms/create-queries :no)
        (mt/with-model-cleanup [:model/Table]
          (let [[{table-id-4 :id}] (table/create-tables! [{:db_id db-id :schema "PUBLIC" :name "new_table" :active true}])]
            (is (= :no (perm-value table-id-4)))))))))

;;; ---------------------------------------- Batch permission function tests ----------------------------------------

(deftest set-default-groups-permissions!-tenant-test
  (testing "Tenant groups get least-permissive defaults for all databases"
    (mt/with-temp [:model/Database         {db-id-1 :id} {}
                   :model/Database         {db-id-2 :id} {}
                   :model/PermissionsGroup {group-id :id} {:is_tenant_group true}]
      ;; Delete the auto-created permissions so we can test the function directly
      (t2/delete! :model/DataPermissions :group_id group-id)
      (data-perms/set-default-groups-permissions! [{:id group-id :is_tenant_group true}] [db-id-1 db-id-2])
      (let [perms (t2/select :model/DataPermissions :group_id group-id)
            by-db (group-by :db_id perms)
            perm-map (fn [db-id]
                       (into {} (map (fn [{:keys [perm_type perm_value]}] [perm_type perm_value])
                                     (get by-db db-id))))]
        (doseq [db-id [db-id-1 db-id-2]]
          (let [pm (perm-map db-id)]
            (is (= :blocked (get pm :perms/view-data))
                "view-data must be :blocked for tenant groups")
            (is (= :no (get pm :perms/create-queries))
                "create-queries must be :no for tenant groups")
            (is (= :no (get pm :perms/download-results))
                "download-results must be :no for tenant groups")
            (is (= :no (get pm :perms/manage-table-metadata))
                "manage-table-metadata must be :no for tenant groups")
            (is (= :no (get pm :perms/manage-database))
                "manage-database must be :no for tenant groups")))))))

(deftest set-default-groups-permissions!-regular-test
  (testing "Regular groups mirror All Users permissions, coalescing to most-restrictive per DB"
    (mt/with-temp [:model/Database         {db-id-1 :id} {}
                   :model/Database         {db-id-2 :id} {}
                   :model/PermissionsGroup {group-id :id} {}]
      (let [au-id (:id (perms-group/all-users))]
        ;; Set up All Users with different levels on each DB
        (data-perms/set-database-permission! au-id db-id-1 :perms/create-queries :query-builder-and-native)
        (data-perms/set-database-permission! au-id db-id-2 :perms/create-queries :no)
        (data-perms/set-database-permission! au-id db-id-1 :perms/download-results :one-million-rows)
        (data-perms/set-database-permission! au-id db-id-2 :perms/download-results :no)
        ;; Delete auto-created permissions for the new group
        (t2/delete! :model/DataPermissions :group_id group-id)
        (data-perms/set-default-groups-permissions! [{:id group-id :is_tenant_group false}] [db-id-1 db-id-2])
        (let [perm-val (fn [db-id perm-type]
                         (t2/select-one-fn :perm_value :model/DataPermissions
                                           :group_id group-id :db_id db-id :perm_type perm-type))]
          (testing "view-data defaults to :unrestricted on OSS"
            (is (= :unrestricted (perm-val db-id-1 :perms/view-data)))
            (is (= :unrestricted (perm-val db-id-2 :perms/view-data))))
          (testing "create-queries mirrors All Users per-DB"
            (is (= :query-builder-and-native (perm-val db-id-1 :perms/create-queries)))
            (is (= :no (perm-val db-id-2 :perms/create-queries))))
          (testing "download-results mirrors All Users per-DB"
            (is (= :one-million-rows (perm-val db-id-1 :perms/download-results)))
            (is (= :no (perm-val db-id-2 :perms/download-results)))))))))

(deftest set-default-database-permissions!-tenant-group-test
  (testing "Tenant groups get least-permissive defaults for any new database"
    (mt/with-temp [:model/PermissionsGroup {group-id :id} {:is_tenant_group true}
                   :model/Database         {db-id :id}    {}]
      ;; Delete auto-created permissions
      (t2/delete! :model/DataPermissions :group_id group-id :db_id db-id)
      (let [group (t2/select-one :model/PermissionsGroup :id group-id)]
        (data-perms/set-default-database-permissions! {:id db-id} [group])
        (let [perm-val (fn [perm-type]
                         (t2/select-one-fn :perm_value :model/DataPermissions
                                           :group_id group-id :db_id db-id :perm_type perm-type))]
          (is (= :blocked (perm-val :perms/view-data)))
          (is (= :no (perm-val :perms/create-queries)))
          (is (= :no (perm-val :perms/download-results)))
          (is (= :no (perm-val :perms/manage-table-metadata)))
          (is (= :no (perm-val :perms/manage-database))))))))

(deftest set-default-database-permissions!-audit-db-test
  (testing "Audit DBs get hardcoded restrictive permission values"
    (mt/with-temp [:model/PermissionsGroup {group-id :id} {}
                   :model/Database         {db-id :id}    {}]
      ;; Delete auto-created permissions
      (t2/delete! :model/DataPermissions :group_id group-id :db_id db-id)
      (let [group (t2/select-one :model/PermissionsGroup :id group-id)]
        (data-perms/set-default-database-permissions! {:id db-id :is_audit true} [group])
        (let [perm-val (fn [perm-type]
                         (t2/select-one-fn :perm_value :model/DataPermissions
                                           :group_id group-id :db_id db-id :perm_type perm-type))]
          (is (= :unrestricted (perm-val :perms/view-data)))
          (is (= :no (perm-val :perms/create-queries)))
          (is (= :one-million-rows (perm-val :perms/download-results)))
          (is (= :no (perm-val :perms/manage-table-metadata)))
          (is (= :no (perm-val :perms/manage-database))))))))

(deftest set-default-database-permissions!-blocked-downloads-test
  (testing "When view-data is :blocked, download-results must be :no"
    (mt/with-temp [:model/PermissionsGroup {group-id :id} {}
                   :model/Database         {db-id :id}    {}]
      ;; Delete auto-created permissions
      (t2/delete! :model/DataPermissions :group_id group-id :db_id db-id)
      (let [group (t2/select-one :model/PermissionsGroup :id group-id)]
        ;; Simulate EE returning :blocked for this group's view-data
        (mt/with-dynamic-fn-redefs [data-perms/new-database-view-data-permission-levels
                                    (fn [group-ids] (zipmap group-ids (repeat :blocked)))]
          (data-perms/set-default-database-permissions! {:id db-id} [group])
          (is (= :no (t2/select-one-fn :perm_value :model/DataPermissions
                                       :group_id group-id :db_id db-id
                                       :perm_type :perms/download-results))
              "blocked view-data must force :no downloads"))))))

(deftest set-default-database-permissions!-ignores-audit-db-test
  (testing "A database added after the audit DB does not inherit the audit DB's restrictive create-queries level.
            The audit DB always has create-queries :no; coalescing it as the group's lowest existing level would
            wrongly drag every later database down to :no, leaving All Users unable to query newly added DBs."
    (mt/with-temp [:model/PermissionsGroup {group-id :id}   {}
                   :model/Database         {audit-db-id :id} {:is_audit true}
                   :model/Database         {new-db-id :id}   {}]
      ;; Leave the group with only the audit DB's perms, so the audit DB is its sole source of an existing level.
      (t2/delete! :model/DataPermissions :group_id group-id)
      (let [group (t2/select-one :model/PermissionsGroup :id group-id)]
        (data-perms/set-default-database-permissions! {:id audit-db-id :is_audit true} [group])
        (is (= :no (t2/select-one-fn :perm_value :model/DataPermissions
                                     :group_id group-id :db_id audit-db-id :perm_type :perms/create-queries))
            "sanity: the audit DB grants :no create-queries")
        (data-perms/set-default-database-permissions! {:id new-db-id} [group])
        (is (= :query-builder-and-native
               (t2/select-one-fn :perm_value :model/DataPermissions
                                 :group_id group-id :db_id new-db-id :perm_type :perms/create-queries))
            "the new DB gets the default create-queries level, unpolluted by the audit DB's :no")))))

(deftest set-default-database-permissions!-coalesces-customer-db-but-not-audit-db-test
  (testing "A new database coalesces the group's lowest level across real customer databases while still ignoring
            the audit DB. A customer DB set to :query-builder must lower the new DB to :query-builder; the audit
            DB's :no must not lower it further."
    (mt/with-temp [:model/PermissionsGroup {group-id :id}    {}
                   :model/Database         {audit-db-id :id} {:is_audit true}
                   :model/Database         {cust-db-id :id}  {}
                   :model/Database         {new-db-id :id}   {}]
      (t2/delete! :model/DataPermissions :group_id group-id)
      (let [group (t2/select-one :model/PermissionsGroup :id group-id)]
        (data-perms/set-default-database-permissions! {:id audit-db-id :is_audit true} [group])
        (data-perms/set-database-permission! group-id cust-db-id :perms/create-queries :query-builder)
        (data-perms/set-default-database-permissions! {:id new-db-id} [group])
        (is (= :query-builder
               (t2/select-one-fn :perm_value :model/DataPermissions
                                 :group_id group-id :db_id new-db-id :perm_type :perms/create-queries))
            "new DB coalesces the customer DB's :query-builder, not the audit DB's :no")))))

(deftest set-default-table-permissions!-going-granular-test
  (testing "When a group has DB-level perms but new table needs :blocked, it expands to per-table rows"
    (mt/with-temp [:model/Database         {db-id :id}      {}
                   :model/PermissionsGroup {group-id :id}   {}
                   :model/Table            {table-id-1 :id} {:db_id db-id :schema "PUBLIC" :active true}
                   :model/Table            {table-id-2 :id} {:db_id db-id :schema "PUBLIC" :active true}]
      ;; Ensure group has DB-level view-data permission (not table-level)
      (data-perms/set-database-permission! group-id db-id :perms/view-data :unrestricted)
      (is (some? (t2/select-one :model/DataPermissions
                                :group_id group-id :db_id db-id :table_id nil
                                :perm_type :perms/view-data))
          "precondition: DB-level row exists")
      ;; Now add a new table, with the enterprise hook returning :blocked
      (mt/with-temp [:model/Table {table-id-3 :id} {:db_id db-id :schema "PUBLIC" :active true}]
        ;; Delete auto-created view-data permission for table-id-3 so we can test set-default-table-permissions! directly
        (t2/delete! :model/DataPermissions :group_id group-id :table_id table-id-3 :perm_type :perms/view-data)
        (mt/with-dynamic-fn-redefs [data-perms/new-table-view-data-permission-levels
                                    (fn [_db-id group-ids] (zipmap group-ids (repeat :blocked)))]
          (data-perms/set-default-table-permissions!
           {:id table-id-3 :db_id db-id :schema "PUBLIC"}
           [{:group-id group-id :perm-type :perms/view-data :default-value :unrestricted}]))
        (testing "DB-level row should be deleted"
          (is (nil? (t2/select-one :model/DataPermissions
                                   :group_id group-id :db_id db-id :table_id nil
                                   :perm_type :perms/view-data))))
        (testing "existing tables get per-table :unrestricted rows"
          (is (= :unrestricted (t2/select-one-fn :perm_value :model/DataPermissions
                                                 :group_id group-id :db_id db-id
                                                 :table_id table-id-1 :perm_type :perms/view-data)))
          (is (= :unrestricted (t2/select-one-fn :perm_value :model/DataPermissions
                                                 :group_id group-id :db_id db-id
                                                 :table_id table-id-2 :perm_type :perms/view-data))))
        (testing "new table gets :blocked"
          (is (= :blocked (t2/select-one-fn :perm_value :model/DataPermissions
                                            :group_id group-id :db_id db-id
                                            :table_id table-id-3 :perm_type :perms/view-data))))))))

(deftest set-default-table-permissions!-blocked-db-stays-collapsed-test
  (testing "A :blocked DB-level row already covers a new :blocked table, so we don't go granular (#76077)"
    (mt/with-temp [:model/Database         {db-id :id}      {}
                   :model/PermissionsGroup {group-id :id}   {}
                   :model/Table            {table-id-1 :id} {:db_id db-id :schema "PUBLIC" :active true}]
      (data-perms/set-database-permission! group-id db-id :perms/view-data :blocked)
      (mt/with-temp [:model/Table {table-id-2 :id} {:db_id db-id :schema "PUBLIC" :active true}]
        (t2/delete! :model/DataPermissions :group_id group-id :table_id table-id-2 :perm_type :perms/view-data)
        (mt/with-dynamic-fn-redefs [data-perms/new-table-view-data-permission-levels
                                    (fn [_db-id group-ids] (zipmap group-ids (repeat :blocked)))]
          (data-perms/set-default-table-permissions!
           {:id table-id-2 :db_id db-id :schema "PUBLIC"}
           [{:group-id group-id :perm-type :perms/view-data :default-value :unrestricted}]))
        (testing "the DB-level :blocked row remains and no per-table rows were written"
          (is (= :blocked (t2/select-one-fn :perm_value :model/DataPermissions
                                            :group_id group-id :db_id db-id :table_id nil
                                            :perm_type :perms/view-data)))
          (is (zero? (t2/count :model/DataPermissions
                               :group_id group-id :db_id db-id :perm_type :perms/view-data
                               :table_id [:not= nil]))))
        (testing "effective permission for the new table is still :blocked"
          (is (= :blocked (get (data-perms/table-permissions-for-groups #{group-id} :perms/view-data {table-id-2 db-id}) table-id-2)))
          (is (= :blocked (get (data-perms/table-permissions-for-groups #{group-id} :perms/view-data {table-id-1 db-id}) table-id-1))))))))

(deftest set-default-table-permissions!-simple-insert-test
  (testing "When group is already table-granular, new table gets a simple insert"
    (mt/with-temp [:model/Database         {db-id :id}      {}
                   :model/PermissionsGroup {group-id :id}   {}
                   :model/Table            {table-id-1 :id} {:db_id db-id :schema "PUBLIC"}
                   :model/Table            {table-id-2 :id} {:db_id db-id :schema "PUBLIC"}]
      ;; Set table-level permissions (this removes DB-level row)
      (data-perms/set-table-permission! group-id table-id-1 :perms/create-queries :query-builder)
      (data-perms/set-table-permission! group-id table-id-2 :perms/create-queries :no)
      (is (nil? (t2/select-one :model/DataPermissions
                               :group_id group-id :db_id db-id :table_id nil
                               :perm_type :perms/create-queries))
          "precondition: no DB-level row")
      (mt/with-temp [:model/Table {table-id-3 :id} {:db_id db-id :schema "PUBLIC"}]
        ;; Delete the auto-created permissions for table-id-3 so we can test set-default-table-permissions! directly
        (t2/delete! :model/DataPermissions :group_id group-id :table_id table-id-3 :perm_type :perms/create-queries)
        (data-perms/set-default-table-permissions!
         {:id table-id-3 :db_id db-id :schema "PUBLIC"}
         [{:group-id group-id :perm-type :perms/create-queries :default-value :no}])
        ;; Schema has mixed values (:query-builder and :no), so default :no should be used
        (is (= :no (t2/select-one-fn :perm_value :model/DataPermissions
                                     :group_id group-id :db_id db-id
                                     :table_id table-id-3 :perm_type :perms/create-queries)))))))

(deftest set-default-table-permissions!-schema-consistency-test
  (testing "New table inherits uniform permission value from schema"
    (mt/with-temp [:model/Database         {db-id :id}      {}
                   :model/PermissionsGroup {group-id :id}   {}
                   :model/Table            {table-id-1 :id} {:db_id db-id :schema "PUBLIC"}
                   :model/Table            {table-id-2 :id} {:db_id db-id :schema "PUBLIC"}
                   :model/Table            {table-id-3 :id} {:db_id db-id :schema "other-schema"}]
      ;; Set tables so PUBLIC is uniform at :query-builder, but other-schema differs (prevents consolidation to DB-level)
      (data-perms/set-table-permission! group-id table-id-1 :perms/create-queries :query-builder)
      (data-perms/set-table-permission! group-id table-id-2 :perms/create-queries :query-builder)
      (data-perms/set-table-permission! group-id table-id-3 :perms/create-queries :no)
      (mt/with-temp [:model/Table {table-id-4 :id} {:db_id db-id :schema "PUBLIC"}]
        ;; Delete all auto-created perms for table-id-4 and re-test
        (t2/delete! :model/DataPermissions :group_id group-id :table_id table-id-4 :perm_type :perms/create-queries)
        (data-perms/set-default-table-permissions!
         {:id table-id-4 :db_id db-id :schema "PUBLIC"}
         [{:group-id group-id :perm-type :perms/create-queries :default-value :no}])
        (is (= :query-builder (t2/select-one-fn :perm_value :model/DataPermissions
                                                :group_id group-id :db_id db-id
                                                :table_id table-id-4 :perm_type :perms/create-queries))
            "should inherit :query-builder from PUBLIC schema, not the :no default")))))

(defn- new-table-view-data-perm!
  "Setup helper that mirrors the UXW-3217 repro: schema `\"public\"` is fully granted to the group, schema
  `\"blocked-schema\"` is blocked. Because the group has a `:blocked` table in the DB, the usual EE rules will make
  a new table also `:blocked`. Uploads have a special case that this is intended to test.

  Parameterized by the `:upload?` and `:sandboxed?` options.

  Returns the new table's `view-data` permission."
  [{:keys [upload? sandboxed?]}]
  (mt/with-temp [:model/Database         {db-id :id}      {}
                 :model/PermissionsGroup {group-id :id}   {}
                 :model/Table            {table-id-1 :id} {:db_id db-id :schema "public"}
                 :model/Table            {table-id-2 :id} {:db_id db-id :schema "public"}
                 :model/Table            {table-id-3 :id} {:db_id db-id :schema "blocked-schema"}]
    (data-perms/set-table-permission! group-id table-id-1 :perms/view-data :unrestricted)
    (data-perms/set-table-permission! group-id table-id-2 :perms/view-data :unrestricted)
    (data-perms/set-table-permission! group-id table-id-3 :perms/view-data :blocked)
    (mt/with-temp [:model/Table {table-id-4 :id} {:db_id db-id :schema "public"}]
      (t2/delete! :model/DataPermissions :group_id group-id :table_id table-id-4 :perm_type :perms/view-data)
      (mt/with-dynamic-fn-redefs [data-perms/new-table-view-data-permission-levels
                                  (fn [_db-id group-ids] (zipmap group-ids (repeat :blocked)))
                                  data-perms/new-table-sandboxed-groups
                                  (fn [_db-id group-ids] (if sandboxed? (set group-ids) #{}))]
        (data-perms/set-default-table-permissions!
         {:id          table-id-4
          :db_id       db-id
          :schema      "public"
          :data_source (if upload? :upload :ingested)}
         [{:group-id      group-id
           :perm-type     :perms/view-data
           :default-value :unrestricted}]))
      (t2/select-one-fn :perm_value :model/DataPermissions
                        :group_id group-id :db_id db-id
                        :table_id table-id-4 :perm_type :perms/view-data))))

(deftest set-default-table-permissions!-view-data-granted-schema-test
  (testing "Sync (default): a new table fails safe to :blocked because the group has only partial DB access"
    (is (= :blocked      (new-table-view-data-perm! {:upload? false :sandboxed? false}))))
  (testing "Upload (`:data_source :upload`): a new table inherits the granted schema's :unrestricted (UXW-3217)"
    (is (= :unrestricted (new-table-view-data-perm! {:upload? true  :sandboxed? false}))))
  (testing "Upload + sandbox: a sandbox still forces :blocked, schema be damned"
    (is (= :blocked      (new-table-view-data-perm! {:upload? true  :sandboxed? true})))))

(defn- distinct-schema-vals-count
  "Count the *distinct* (group, perm-type, schema, value) tuples for `db-id` —
  the bounded result set the fixed [[load-perm-context]] loads."
  [db-id group-ids]
  (count (t2/select :model/DataPermissions
                    {:select-distinct [:group_id :perm_type :schema_name :perm_value]
                     :where [:and [:= :db_id db-id] [:not= :table_id nil]
                             [:in :group_id group-ids]]})))

(defn- make-granular-perms-scenario!
  "Create `db-id` with `n-groups` groups and `n-tables` tables in a single
  schema, all granted granular table-level view-data perms (kept granular by
  giving one table a differing value so they don't consolidate to a DB-level
  row). Returns `[db-id group-ids]`."
  [n-groups n-tables]
  (let [db-id     (t2/insert-returning-pk! :model/Database (mt/with-temp-defaults :model/Database))
        group-ids (vec (for [_ (range n-groups)]
                         (:id (first (perms-group/create-permissions-groups! [{:name (mt/random-name)}])))))
        table-ids (vec (for [_ (range n-tables)]
                         (t2/insert-returning-pk! :model/Table
                                                  (merge (mt/with-temp-defaults :model/Table)
                                                         {:db_id db-id :schema "s1" :active true}))))]
    (doseq [g group-ids]
      (doseq [tid (butlast table-ids)]
        (data-perms/set-table-permission! g tid :perms/view-data :unrestricted))
      ;; one differing table keeps the schema granular (prevents DB-level consolidation)
      (data-perms/set-table-permission! g (last table-ids) :perms/view-data :blocked))
    [db-id group-ids]))

(deftest load-perm-context-scales-with-groups-not-tables-test
  ;; Regression for #76077: syncing new tables loaded *every* table-level
  ;; data_permissions row for the database, so the introspection result grew
  ;; with table count and OOM'd on databases with millions of tables. The fix
  ;; selects DISTINCT (group, perm-type, schema, value), so the loaded set grows
  ;; linearly with the number of groups and is flat across table count.
  (mt/with-model-cleanup [:model/PermissionsGroup :model/Database :model/Table]
    (testing "DISTINCT result is FLAT across table count (the fix)"
      (let [[db2x5 g2x5]   (make-granular-perms-scenario! 2 5)
            [db2x10 g2x10] (make-granular-perms-scenario! 2 10)
            [db2x20 g2x20] (make-granular-perms-scenario! 2 20)
            d5  (distinct-schema-vals-count db2x5 g2x5)
            d10 (distinct-schema-vals-count db2x10 g2x10)
            d20 (distinct-schema-vals-count db2x20 g2x20)]
        (is (= d5 d10 d20)
            "distinct-tuple count does not change as table count grows")))
    (testing "DISTINCT result grows LINEARLY with group count"
      (let [[db2 g2] (make-granular-perms-scenario! 2 8)
            [db4 g4] (make-granular-perms-scenario! 4 8)
            [db8 g8] (make-granular-perms-scenario! 8 8)
            d2 (distinct-schema-vals-count db2 g2)
            d4 (distinct-schema-vals-count db4 g4)
            d8 (distinct-schema-vals-count db8 g8)]
        ;; per-group contribution is constant, so the count is proportional to groups
        (is (= (/ d2 2) (/ d4 4) (/ d8 8))
            "distinct-tuple count per group is constant ⇒ linear in groups")))))

(deftest load-perm-context-distinct-preserves-schema-vals-idx-test
  (testing "DISTINCT collapse yields the same schema-vals-idx as loading every row (#76077)"
    (mt/with-model-cleanup [:model/PermissionsGroup :model/Database :model/Table]
      (let [[db-id group-ids] (make-granular-perms-scenario! 3 12)
            idx-from (fn [rows]
                       (reduce (fn [acc {:keys [group_id perm_type schema_name perm_value]}]
                                 (update-in acc [group_id perm_type schema_name] (fnil conj #{}) perm_value))
                               {} rows))
            all      (t2/select :model/DataPermissions
                                {:where [:and [:= :db_id db-id] [:not= :table_id nil]
                                         [:in :group_id group-ids]]})
            distinct (t2/select :model/DataPermissions
                                {:select-distinct [:group_id :perm_type :schema_name :perm_value]
                                 :where [:and [:= :db_id db-id] [:not= :table_id nil]
                                         [:in :group_id group-ids]]})]
        (is (< (count distinct) (count all))
            "DISTINCT actually collapses duplicate rows")
        (is (= (idx-from all) (idx-from distinct))
            "the resulting schema-vals-idx is byte-identical")))))

(deftest batch-permissions-lock-skips-fine-grained-locks-test
  (testing "Fine-grained cluster locks are skipped inside with-global-permissions-lock"
    (mt/with-temp [:model/Database {db-id :id} {}]
      (data-perms/with-global-permissions-lock
        (testing "skip-cluster-locks dynamic var is bound to true"
          (is (true? (deref #'data-perms/*skip-cluster-locks*))))
        (testing "set-database-permission! succeeds without deadlock"
          ;; This would deadlock if with-cluster-lock tried to acquire a per-(db, perm-type) lock
          ;; while the coarse batch lock is already held
          (let [au-id (:id (perms-group/all-users))]
            (data-perms/set-database-permission! au-id db-id :perms/view-data :unrestricted)
            (is (= :unrestricted
                   (t2/select-one-fn :perm_value :model/DataPermissions
                                     :group_id au-id :db_id db-id
                                     :perm_type :perms/view-data))))))))
  (testing "Fine-grained cluster locks are skipped inside with-db-scoped-permissions-lock"
    (mt/with-temp [:model/Database {db-id :id} {}]
      (data-perms/with-db-scoped-permissions-lock db-id
        (is (true? (deref #'data-perms/*skip-cluster-locks*)))
        (let [au-id (:id (perms-group/all-users))]
          (data-perms/set-database-permission! au-id db-id :perms/view-data :unrestricted)
          (is (= :unrestricted
                 (t2/select-one-fn :perm_value :model/DataPermissions
                                   :group_id au-id :db_id db-id
                                   :perm_type :perms/view-data))))))))

(deftest additional-table-permissions-works
  (mt/with-temp [:model/PermissionsGroup           {group-id :id} {}
                 :model/Database                   {db-id :id}    {}
                 :model/User                       {user-id :id}  {}
                 :model/PermissionsGroupMembership {}             {:user_id  user-id
                                                                   :group_id group-id}
                 :model/Table                      {table-id :id} {:db_id db-id
                                                                   :schema "PUBLIC"}]
    (mt/with-no-data-perms-for-all-users!
      (testing "we can override the existing permission, using normal coalesce logic"
        (mt/with-restored-data-perms-for-group! group-id
          (data-perms/set-database-permission! group-id db-id :perms/view-data :legacy-no-self-service)
          (data-perms/with-additional-table-permission :perms/view-data db-id table-id :unrestricted
            (is (= :unrestricted (get (data-perms/table-permissions-for-user (data-perms/user-info user-id) :perms/view-data {table-id db-id}) table-id))))))
      ;; `legacy-no-self-service` is deprecated and is only different from `unrestricted` in its coalescing behavior
      (testing "normal coalesce logic applies, so e.g. `:blocked` will override `:legacy-no-self-service`"
        (mt/with-restored-data-perms-for-group! group-id
          (data-perms/set-database-permission! group-id db-id :perms/view-data :blocked)
          (is (= :blocked (get (data-perms/table-permissions-for-user (data-perms/user-info user-id) :perms/view-data {table-id db-id}) table-id)))
          (data-perms/with-additional-table-permission :perms/view-data db-id table-id :legacy-no-self-service
            (is (= :blocked (get (data-perms/table-permissions-for-user (data-perms/user-info user-id) :perms/view-data {table-id db-id}) table-id))))))
      (testing "... but WILL NOT override `:unrestricted`"
        (mt/with-restored-data-perms-for-group! group-id
          (data-perms/set-database-permission! group-id db-id :perms/view-data :blocked)
          (is (= :blocked (get (data-perms/table-permissions-for-user (data-perms/user-info user-id) :perms/view-data {table-id db-id}) table-id)))
          (data-perms/with-additional-table-permission :perms/view-data db-id table-id :unrestricted
            (is (= :unrestricted (get (data-perms/table-permissions-for-user (data-perms/user-info user-id) :perms/view-data {table-id db-id}) table-id)))))))))

(deftest blocked-tables-downgrade-to-blocked-dbs
  (impl/test-migrations ["v51.2024-08-07T11:00:00"] [migrate!]
    (let [user-id  (t2/insert-returning-pk! (t2/table-name :model/User) {:first_name  "Howard"
                                                                         :last_name   "Hughes"
                                                                         :email       "howard@aircraft.com"
                                                                         :password    "superstrong"
                                                                         :date_joined [:now]})
          db-id    (t2/insert-returning-pk! (t2/table-name :model/Database) {:name       "DB"
                                                                             :engine     "h2"
                                                                             :created_at [:now]
                                                                             :updated_at [:now]
                                                                             :details    "{}"})
          table-id (t2/insert-returning-pk! (t2/table-name :model/Table) {:name       "orders"
                                                                          :active     true
                                                                          :db_id      db-id
                                                                          :created_at #t "2020"
                                                                          :updated_at #t "2020"})
          group-id (t2/insert-returning-pk! (t2/table-name :model/PermissionsGroup) {:name "Test Group"})]
      (t2/insert! (t2/table-name :model/PermissionsGroupMembership) {:user_id user-id :group_id group-id})
      (migrate!)
      (data-perms/set-table-permission! group-id table-id :perms/view-data :blocked)
      (is (= :blocked (get (data-perms/table-permissions-for-user (data-perms/user-info user-id) :perms/view-data {table-id db-id}) table-id)))
      (migrate! :down 49)
      (is (contains?
           (t2/select-fn-set :object :model/Permissions :group_id group-id)
           (str "/block/db/" db-id "/"))))))

(deftest dbs-with-a-single-blocked-table-downgrade-to-blocked-dbs
  (impl/test-migrations ["v51.2024-08-07T11:00:00"] [migrate!]
    (let [user-id      (t2/insert-returning-pk! (t2/table-name :model/User) {:first_name  "Howard"
                                                                             :last_name   "Hughes"
                                                                             :email       "howard@aircraft.com"
                                                                             :password    "superstrong"
                                                                             :date_joined [:now]})
          db-id        (t2/insert-returning-pk! (t2/table-name :model/Database) {:name       "DB"
                                                                                 :engine     "h2"
                                                                                 :created_at [:now]
                                                                                 :updated_at [:now]
                                                                                 :details    "{}"})
          table-id     (t2/insert-returning-pk! (t2/table-name :model/Table) {:name       "orders"
                                                                              :active     true
                                                                              :db_id      db-id
                                                                              :schema     "test-schema"
                                                                              :created_at #t "2020"
                                                                              :updated_at #t "2020"})
          _other-table (t2/insert-returning-pk! (t2/table-name :model/Table) {:name       "other"
                                                                              :active     true
                                                                              :db_id      db-id
                                                                              :schema     "test-schema"
                                                                              :created_at #t "2020"
                                                                              :updated_at #t "2020"})
          group-id     (t2/insert-returning-pk! (t2/table-name :model/PermissionsGroup) {:name "Test Group"})]
      (t2/insert! (t2/table-name :model/PermissionsGroupMembership) {:user_id user-id :group_id group-id})
      (migrate!)
      (data-perms/set-database-permission! group-id db-id :perms/view-data :unrestricted)
      (data-perms/set-table-permission! group-id table-id :perms/view-data :blocked)
      (is (= :blocked (get (data-perms/table-permissions-for-user (data-perms/user-info user-id) :perms/view-data {table-id db-id}) table-id)))
      (migrate! :down 49)
      (is (contains?
           (t2/select-fn-set :object :model/Permissions :group_id group-id)
           (str "/block/db/" db-id "/"))))))

(def ^:private table-level-values
  "The values of each Table-level permission type, most permissive first, at Database and at Table level."
  {:perms/view-data             [[:unrestricted :legacy-no-self-service :blocked] [:unrestricted :blocked]]
   :perms/create-queries        [[:query-builder-and-native :query-builder :no] [:query-builder-and-native :query-builder :no]]
   :perms/download-results      [[:one-million-rows :ten-thousand-rows :no] [:one-million-rows :ten-thousand-rows :no]]
   :perms/manage-table-metadata [[:yes :no] [:yes :no]]})

(def ^:private permission-setups
  "Permission setups of two groups, each `[db-rank table-rank]`, a rank indexing the values of [[table-level-values]]
  from the most permissive and capped at the least, and a nil `table-rank` keeping the Database's value."
  [[[0 nil] [0 nil]]
   [[2 nil] [2 nil]]
   [[2 0]   [2 nil]]
   [[0 2]   [2 nil]]
   [[1 nil] [2 0]]
   [[2 1]   [2 0]]
   [[1 0]   [1 2]]
   [[2 nil] [0 2]]])

(defn- set-permissions!
  "Give `group-id` the value of `db-rank` for each Table-level permission type on the Database with `db-id`, and the
  value of `table-rank`, when there is one, on the Table with `table-id`."
  [group-id db-id table-id [db-rank table-rank]]
  (doseq [[perm-type [db-values table-values]] table-level-values
          :let [value (fn [values rank] (nth values (min rank (dec (count values)))))]]
    (data-perms/set-database-permission! group-id db-id perm-type (value db-values db-rank))
    (when table-rank
      (data-perms/set-table-permission! group-id table-id perm-type (value table-values table-rank)))))

(deftest table-permissions-together-match-one-by-one-test
  (testing "permissions answered for several Tables together equal the ones answered for each alone"
    (mt/with-temp [:model/PermissionsGroup           {group-1 :id}  {}
                   :model/PermissionsGroup           {group-2 :id}  {}
                   :model/User                       {user-id :id}  {}
                   :model/PermissionsGroupMembership {}             {:user_id user-id :group_id group-1}
                   :model/PermissionsGroupMembership {}             {:user_id user-id :group_id group-2}
                   :model/Database                   {db-id :id}    {}
                   :model/Table                      {table-1 :id}  {:db_id db-id}
                   :model/Table                      {table-2 :id}  {:db_id db-id}
                   :model/Table                      {inactive :id} {:db_id db-id :active false}]
      (let [table-ids  [table-1 table-2 inactive]
            user-info  {:user-id user-id :is-superuser? false :is-data-analyst? false}
            answers    (fn [perm-type table-ids]
                         (let [table-id->db-id (zipmap table-ids (repeat db-id))]
                           [(data-perms/table-permissions-for-user user-info perm-type table-id->db-id)
                            (data-perms/table-permissions-for-groups #{group-1 group-2} perm-type table-id->db-id)]))
            one-by-one (fn [perm-type]
                         (apply mapv merge (map #(answers perm-type [%]) table-ids)))]
        (doseq [[g1 g2]  permission-setups
                table-id [table-1 inactive]]
          (testing (str "groups " [g1 g2] " overriding table " table-id)
            (mt/with-no-data-perms-for-all-users!
              (mt/with-restored-data-perms-for-group! group-1
                (mt/with-restored-data-perms-for-group! group-2
                  (set-permissions! group-1 db-id table-id g1)
                  (set-permissions! group-2 db-id table-id g2)
                  (doseq [perm-type (keys table-level-values)]
                    (testing perm-type
                      (is (= (one-by-one perm-type)
                             (answers perm-type table-ids)))
                      (is (= (t2/with-call-count [call-count] (answers perm-type [table-1]) (call-count))
                             (t2/with-call-count [call-count] (answers perm-type table-ids) (call-count)))
                          "more Tables cost no more queries"))))))))))))

(deftest database-permissions-together-match-one-by-one-test
  (testing "permissions answered for several Databases together equal the ones answered for each alone"
    (mt/with-temp [:model/PermissionsGroup           {group-1 :id} {}
                   :model/PermissionsGroup           {group-2 :id} {}
                   :model/User                       {user-id :id} {}
                   :model/PermissionsGroupMembership {}            {:user_id user-id :group_id group-1}
                   :model/PermissionsGroupMembership {}            {:user_id user-id :group_id group-2}
                   :model/Database                   {db-1 :id}    {}
                   :model/Database                   {db-2 :id}    {}
                   :model/Table                      {table-1 :id} {:db_id db-1}
                   :model/Table                      {table-2 :id} {:db_id db-2}]
      (let [db-ids     [db-1 db-2]
            user-info  {:user-id user-id :is-superuser? false :is-data-analyst? false}
            answers    (fn [db-ids]
                         {:database (mapv #(data-perms/database-permissions-for-user user-info % db-ids)
                                          [:perms/manage-database :perms/transforms])
                          :every    (mapv #(data-perms/every-table-in-database-permissions-for-user user-info % db-ids)
                                          (keys table-level-values))
                          :some     (mapv #(data-perms/some-table-in-database-permissions-for-user user-info % db-ids)
                                          (keys table-level-values))})
            one-by-one (fn []
                         (apply merge-with #(mapv merge %1 %2) (map #(answers [%]) db-ids)))]
        (doseq [[[g1 g2] [g1' g2']] (map vector permission-setups (rest (cycle permission-setups)))]
          (testing (str "groups " [g1 g2] " on one Database and " [g1' g2'] " on the other")
            (mt/with-no-data-perms-for-all-users!
              (mt/with-restored-data-perms-for-group! group-1
                (mt/with-restored-data-perms-for-group! group-2
                  (set-permissions! group-1 db-1 table-1 g1)
                  (set-permissions! group-2 db-1 table-1 g2)
                  (set-permissions! group-1 db-2 table-2 g1')
                  (set-permissions! group-2 db-2 table-2 g2')
                  (data-perms/set-database-permission! group-1 db-1 :perms/manage-database :yes)
                  (data-perms/set-database-permission! group-2 db-2 :perms/create-queries :query-builder-and-native)
                  (data-perms/set-database-permission! group-2 db-2 :perms/transforms :yes)
                  (is (= (one-by-one)
                         (answers db-ids)))
                  (is (= (t2/with-call-count [call-count] (answers [db-1]) (call-count))
                         (t2/with-call-count [call-count] (answers db-ids) (call-count)))
                      "more Databases cost no more queries"))))))))))

(deftest sql-filters-match-getters-test
  (testing "the SQL filters select exactly the Tables and Databases the getters grant"
    (mt/with-temp [:model/PermissionsGroup           {group-1 :id}  {}
                   :model/PermissionsGroup           {group-2 :id}  {}
                   :model/User                       {user-id :id}  {}
                   :model/PermissionsGroupMembership {}             {:user_id user-id :group_id group-1}
                   :model/PermissionsGroupMembership {}             {:user_id user-id :group_id group-2}
                   :model/Database                   {db-1 :id}     {}
                   :model/Database                   {db-2 :id}     {}
                   :model/Table                      {table-1 :id}  {:db_id db-1}
                   :model/Table                      {table-2 :id}  {:db_id db-1}
                   :model/Table                      {inactive :id} {:db_id db-1 :active false}
                   :model/Table                      {table-3 :id}  {:db_id db-2}]
      (let [db-ids    [db-1 db-2]
            table-ids {table-1 db-1, table-2 db-1, inactive db-1, table-3 db-2}
            user-info {:user-id user-id :is-superuser? false :is-data-analyst? false}
            ;; every value but the least permissive, which a user without rows also has
            check     (fn [inactive-override?]
                        (doseq [[perm-type db-values] table-level-values
                                level                 (butlast (first db-values))]
                          (testing (str perm-type " " level)
                            (is (= (into #{}
                                         (keep (fn [[table-id value]]
                                                 (when (data-perms/at-least-as-permissive? perm-type value level)
                                                   table-id)))
                                         (data-perms/table-permissions-for-user user-info perm-type
                                                                                (dissoc table-ids inactive)))
                                   (set (t2/select-pks-set :model/Table
                                                           {:where [:and [:in :id (keys table-ids)]
                                                                    (data-perms/visible-tables-filter-clause
                                                                     :id user-info {perm-type level}
                                                                     {:active-only?                      true
                                                                      :include-published-via-collection? false})]})))
                                "Tables")
                            (let [by-getter (into #{}
                                                  (keep (fn [[db-id value]]
                                                          (when (data-perms/at-least-as-permissive? perm-type value level)
                                                            db-id)))
                                                  (data-perms/some-table-in-database-permissions-for-user
                                                   user-info perm-type db-ids))
                                  by-filter (set (t2/select-pks-set :model/Database
                                                                    {:where [:and [:in :id db-ids]
                                                                             (data-perms/visible-databases-filter-clause
                                                                              :id user-info {perm-type level})]}))]
                              (if inactive-override?
                                (is (set/subset? by-getter by-filter)
                                    "Databases: the filter also counts rows of inactive Tables")
                                (is (= by-getter by-filter)
                                    "Databases")))))
                        (doseq [perm-type [:perms/manage-database :perms/transforms]]
                          (is (= (into #{}
                                       (keep (fn [[db-id value]] (when (= :yes value) db-id)))
                                       (data-perms/database-permissions-for-user user-info perm-type db-ids))
                                 (set (t2/select-pks-set :model/Database
                                                         {:where [:and [:in :id db-ids]
                                                                  (data-perms/visible-databases-filter-clause
                                                                   :id user-info {perm-type :yes})]})))
                              (str perm-type))))]
        (doseq [[[g1 g2] [g1' g2']] (map vector permission-setups (rest (cycle permission-setups)))
                table-id            [table-1 inactive]]
          (testing (str "groups " [g1 g2] " overriding table " table-id ", and " [g1' g2'] " on the other Database")
            (mt/with-no-data-perms-for-all-users!
              (mt/with-restored-data-perms-for-group! group-1
                (mt/with-restored-data-perms-for-group! group-2
                  (set-permissions! group-1 db-1 table-id g1)
                  (set-permissions! group-2 db-1 table-id g2)
                  (set-permissions! group-1 db-2 table-3 g1')
                  (set-permissions! group-2 db-2 table-3 g2')
                  (data-perms/set-database-permission! group-1 db-1 :perms/manage-database :yes)
                  (data-perms/set-database-permission! group-2 db-2 :perms/create-queries :query-builder-and-native)
                  (data-perms/set-database-permission! group-2 db-2 :perms/transforms :yes)
                  (binding [api/*current-user-id* user-id
                            api/*is-superuser?*   false]
                    (check (= table-id inactive))))))))))))

(deftest table-permission-with-other-database-test
  (testing "a table checked with a Database that isn't its own counts only that Database's rows, before or after its own"
    (mt/with-temp [:model/PermissionsGroup           {group-id :id} {}
                   :model/User                       {user-id :id}  {}
                   :model/PermissionsGroupMembership {}             {:user_id user-id :group_id group-id}
                   :model/Database                   {db-a :id}     {}
                   :model/Database                   {db-b :id}     {}
                   :model/Table                      {table-b :id}  {:db_id db-b}]
      (mt/with-no-data-perms-for-all-users!
        (mt/with-restored-data-perms-for-group! group-id
          (doseq [db-id [db-a db-b]]
            (data-perms/set-database-permission! group-id db-id :perms/view-data :blocked)
            (data-perms/set-database-permission! group-id db-id :perms/create-queries :no))
          (data-perms/set-table-permission! group-id table-b :perms/view-data :unrestricted)
          (data-perms/set-table-permission! group-id table-b :perms/create-queries :query-builder)
          (binding [api/*current-user-id* user-id
                    api/*is-superuser?*   false]
            (doseq [order [[db-a db-b] [db-b db-a]]]
              (testing (str "checking databases " order)
                (is (= {db-a [:blocked :no]
                        db-b [:unrestricted :query-builder]}
                       (into {} (for [db-id order]
                                  [db-id [(get (data-perms/table-permissions-for-user (data-perms/user-info user-id) :perms/view-data {table-b db-id}) table-b)
                                          (get (data-perms/table-permissions-for-user (data-perms/user-info user-id) :perms/create-queries {table-b db-id}) table-b)]]))))))))))))

(deftest race-conditions-test
  ;; This test is probabilistic: success doesn't *necessarily* prove we're doing things correctly, but
  ;; a failure *definitely* indicates that we're not.
  (when-not (= (mdb/db-type) :h2)
    ;; using `with-temp` causes the connection to be shared, and the lock mechanism to fail (because both threads are
    ;; able to obtain the lock simultaneously).
    (mt/with-model-cleanup [:model/PermissionsGroup :model/Database :model/Table]
      (let [db-id (t2/insert-returning-pk! :model/Database (mt/with-temp-defaults :model/Database))
            group-id (:id (first (perms-group/create-permissions-groups! [{:name (mt/random-name)}])))
            table-id (t2/insert-returning-pk! :model/Table (merge (mt/with-temp-defaults :model/Table)
                                                                  {:db_id db-id}))]
        ;; when testing locally, without a cluster lock this failed 9/10 times. Run it a few times to make sure a lock
        ;; failure is very likely to result in test failure
        (dotimes [_ 5]
          ;; fire off two threads for setting perms
          (let [f1 (future (data-perms/set-database-permission! group-id db-id :perms/view-data :blocked))
                f2 (future (data-perms/set-table-permission! group-id table-id :perms/view-data :unrestricted))
                perm-exists? (fn [& args]
                               (apply t2/exists? :model/DataPermissions
                                      :db_id db-id
                                      :group_id group-id
                                      :perm_type :perms/view-data
                                      args))]
            ;; let both threads finish
            @f1 @f2
            (is (not (and (perm-exists? :table_id nil)
                          (perm-exists? :table_id [:not= nil]))))))))))

(defn- insert-error!
  "The ex-data of the error inserting the DataPermissions `rows`, or nil when the insert succeeds."
  [rows]
  (try
    (data-permissions/create-data-permissions! rows)
    nil
    (catch ExceptionInfo e
      (ex-data e))))

(deftest transforms-row-needs-native-test
  (mt/with-temp [:model/PermissionsGroup {group-id :id} {}
                 :model/Database         {db-id :id}    {}]
    (t2/delete! :model/DataPermissions :group_id group-id :db_id db-id)
    (let [row (fn [perm-type value]
                {:group_id group-id :db_id db-id :perm_type perm-type :perm_value value})]
      (testing "transforms without native create-queries is refused"
        (is (=? {:status-code 400} (insert-error! [(row :perms/transforms :yes)])))
        (data-perms/set-database-permission! group-id db-id :perms/create-queries :query-builder)
        (is (=? {:status-code 400} (insert-error! [(row :perms/transforms :yes)]))))
      (testing "transforms after native create-queries is accepted"
        (t2/delete! :model/DataPermissions :group_id group-id :db_id db-id)
        (is (nil? (insert-error! [(row :perms/create-queries :query-builder-and-native)])))
        (is (nil? (insert-error! [(row :perms/transforms :yes)]))))
      (testing "database-level create-queries without native next to stored transforms is refused"
        (t2/delete! :model/DataPermissions :group_id group-id :db_id db-id :perm_type :perms/create-queries)
        (is (=? {:status-code 400}
                (insert-error! [(row :perms/create-queries :query-builder)])))))))

(deftest table-level-create-queries-revokes-transforms-test
  (mt/with-temp [:model/PermissionsGroup {group-id :id} {}
                 :model/Database         {db-id :id}    {}
                 :model/Table            {table-id :id} {:db_id db-id :schema "PUBLIC"}]
    (data-perms/set-database-permission! group-id db-id :perms/create-queries :query-builder-and-native)
    (data-perms/set-database-permission! group-id db-id :perms/transforms :yes)
    (data-perms/set-table-permission! group-id table-id :perms/create-queries :query-builder)
    (is (= #{:no}
           (t2/select-fn-set :perm_value :model/DataPermissions
                             :group_id group-id :db_id db-id :perm_type :perms/transforms)))))

(deftest create-data-permissions-statement-count-does-not-grow-with-rows-test
  (mt/with-model-cleanup [:model/PermissionsGroup]
    (let [counted (fn [n]
                    (let [group-ids (mapv :id (perms-group/create-permissions-groups!
                                               (vec (repeatedly n #(hash-map :name (mt/random-name))))))]
                      (mt/with-temp [:model/Database {native-db-id :id} {}
                                     :model/Database {other-db-id :id} {}]
                        (data-permissions/delete-data-permissions!
                         (t2/select-pks-vec :model/DataPermissions :group_id [:in group-ids] :db_id [:in [native-db-id other-db-id]]))
                        (data-permissions/create-data-permissions!
                         (vec (for [group-id (take-nth 2 group-ids)]
                                {:group_id group-id :db_id native-db-id
                                 :perm_type :perms/create-queries :perm_value :query-builder-and-native})))
                        (events.tu/statement-count!
                         #(data-permissions/create-data-permissions!
                           (vec (concat (for [group-id (take-nth 2 group-ids)]
                                          {:group_id group-id :db_id native-db-id
                                           :perm_type :perms/transforms :perm_value :yes})
                                        (for [group-id (take-nth 2 (rest group-ids))]
                                          {:group_id group-id :db_id native-db-id
                                           :perm_type :perms/create-queries :perm_value :query-builder})
                                        (for [group-id group-ids]
                                          {:group_id group-id :db_id other-db-id
                                           :perm_type :perms/create-queries :perm_value :no}))))))))]
      (counted 2)
      (is (= (counted 2) (counted 6))))))

(deftest delete-data-permissions-statement-count-does-not-grow-with-rows-test
  (mt/with-model-cleanup [:model/PermissionsGroup]
    (let [counted (fn [n]
                    (let [group-ids (mapv :id (perms-group/create-permissions-groups!
                                               (vec (repeatedly n #(hash-map :name (mt/random-name))))))
                          ids       (t2/select-pks-vec :model/DataPermissions :group_id [:in group-ids] :db_id (mt/id)
                                                       :perm_type :perms/view-data)]
                      (events.tu/statement-count! #(data-permissions/delete-data-permissions! ids))))]
      (counted 1)
      (is (= (counted 2) (counted 6))))))

(deftest create-data-permissions-refuses-transforms-without-native-test
  (mt/with-temp [:model/PermissionsGroup {group-id :id} {}
                 :model/PermissionsGroup {other-id :id} {}
                 :model/Database         {db-id :id}    {}]
    (data-permissions/delete-data-permissions!
     (t2/select-pks-vec :model/DataPermissions :group_id [:in [group-id other-id]] :db_id db-id))
    (data-permissions/create-data-permissions!
     [{:group_id group-id :db_id db-id :perm_type :perms/create-queries :perm_value :query-builder-and-native}
      {:group_id other-id :db_id db-id :perm_type :perms/create-queries :perm_value :query-builder}])
    (testing "transforms where the group has native access is granted"
      (data-permissions/create-data-permissions!
       [{:group_id group-id :db_id db-id :perm_type :perms/transforms :perm_value :yes}])
      (is (t2/exists? :model/DataPermissions :group_id group-id :db_id db-id :perm_type :perms/transforms)))
    (testing "transforms where one of the groups lacks native access is refused and writes nothing"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Transforms permission requires"
                            (data-permissions/create-data-permissions!
                             [{:group_id other-id :db_id db-id :perm_type :perms/download-results :perm_value :no}
                              {:group_id other-id :db_id db-id :perm_type :perms/transforms :perm_value :yes}])))
      (is (not (t2/exists? :model/DataPermissions :group_id other-id :db_id db-id :perm_type :perms/download-results))))
    (testing "a database-level create-queries row without native access next to stored transforms is refused"
      (data-permissions/delete-data-permissions!
       (t2/select-pks-vec :model/DataPermissions :group_id group-id :db_id db-id :perm_type :perms/create-queries))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Transforms permission requires"
                            (data-permissions/create-data-permissions!
                             [{:group_id group-id :db_id db-id :perm_type :perms/create-queries :perm_value :query-builder}]))))))

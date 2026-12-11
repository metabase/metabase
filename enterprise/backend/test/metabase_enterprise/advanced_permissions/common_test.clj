(ns metabase-enterprise.advanced-permissions.common-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.advanced-permissions.common :as advanced-permissions.common]
   [metabase-enterprise.impersonation.util-test :as advanced-perms.api.tu]
   [metabase.driver :as driver]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.permissions-rest.data-permissions.graph :as data-perms.graph]
   [metabase.permissions.data-permissions :as data-perms]
   [metabase.permissions.models.permissions :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.permissions.test-util :as perms.test-util]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [metabase.test.data.sql :as sql.tx]
   [metabase.test.fixtures :as fixtures]
   [metabase.upload.impl-test :as upload-test]
   [metabase.users.models.user :as user]
   [metabase.util :as u]
   [metabase.util.quick-task :as quick-task]
   [metabase.warehouse-schema.models.field-values :as field-values]
   [metabase.warehouse-schema.models.table :as table]
   [metabase.warehouses-rest.api :as api.database]
   [metabase.warehouses.models.database :as database]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db :test-users :row-lock))

(deftest current-user-test
  (testing "GET /api/user/current returns additional fields if advanced-permissions is enabled"
    (mt/with-premium-features #{:advanced-permissions}
      (letfn [(user-permissions [user]
                (-> (mt/user-http-request user :get 200 "user/current")
                    :permissions))]
        (testing "admins should have full advanced permissions"
          (is (=? {:can_access_setting        true
                   :can_access_subscription   true
                   :can_access_monitoring     true
                   :can_access_data_model     true
                   :is_group_manager          false
                   :can_access_db_details     true}
                  (user-permissions :crowberto))))
        (testing "non-admin users should only have subscriptions enabled by default"
          (is (=? {:can_access_setting        false
                   :can_access_subscription   true
                   :can_access_monitoring     false
                   :can_access_data_model     false
                   :is_group_manager          false
                   :can_access_db_details     false}
                  (user-permissions :rasta))))
        (testing "can_access_data_model is true if a user has any data model perms"
          (let [[id-1 id-2 id-3 id-4] (map u/the-id (database/tables (mt/db)))]
            (mt/with-all-users-data-perms-graph! {(mt/id) {:view-data      :unrestricted
                                                           :create-queries :query-builder-and-native
                                                           :data-model     {:schemas {"PUBLIC" {id-1 :all
                                                                                                id-2 :none
                                                                                                id-3 :none
                                                                                                id-4 :none}}}}}
              (is (partial= {:can_access_data_model true}
                            (user-permissions :rasta))))))
        (testing "can_access_db_details is true if a user has any details perms"
          (mt/with-all-users-data-perms-graph! {(mt/id) {:details :yes}}
            (is (partial= {:can_access_db_details true}
                          (user-permissions :rasta)))))
        (testing "can_access_transforms requires the transforms permission, not just view-data"
          (perms.test-util/with-data-analyst-role! (mt/user->id :rasta)
            (testing "false when the user has view-data but no transforms permission on any database"
              (mt/with-all-users-data-perms-graph! {(mt/id) {:view-data      :unrestricted
                                                             :create-queries :query-builder-and-native
                                                             :transforms     :no}}
                (is (partial= {:can_access_transforms false}
                              (user-permissions :rasta)))))
            (testing "true when the user has the transforms permission on a database"
              (mt/with-all-users-data-perms-graph! {(mt/id) {:view-data      :unrestricted
                                                             :create-queries :query-builder-and-native
                                                             :transforms     :yes}}
                (is (partial= {:can_access_transforms true}
                              (user-permissions :rasta)))))))
        (testing "can_access_transforms is true for superusers regardless of the transforms permission"
          (is (partial= {:can_access_transforms true}
                        (user-permissions :crowberto))))))))

(deftest can-access-transforms-follows-the-advanced-permissions-feature-test
  (testing "can_access_transforms pauses for a data analyst once advanced-permissions is gone"
    (perms.test-util/with-data-analyst-role! (mt/user->id :rasta)
      (mt/with-restored-data-perms!
        (data-perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :unrestricted)
        (data-perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/transforms :yes)
        (mt/with-current-user (mt/user->id :rasta)
          (mt/with-premium-features #{:advanced-permissions}
            (is (true? (get-in (advanced-permissions.common/with-advanced-permissions {})
                               [:permissions :can_access_transforms]))))
          (mt/with-premium-features #{}
            (is (false? (get-in (advanced-permissions.common/with-advanced-permissions {})
                                [:permissions :can_access_transforms])))))))
    (testing "a superuser is unaffected"
      (mt/with-current-user (mt/user->id :crowberto)
        (mt/with-premium-features #{}
          (is (true? (get-in (advanced-permissions.common/with-advanced-permissions {})
                             [:permissions :can_access_transforms]))))))))

(deftest current-user-query-permissions-published-table-test
  (testing "GET /api/user/current can_create_queries respects published tables"
    (mt/with-premium-features #{:library}
      (letfn [(user-permissions [user]
                (-> (mt/user-http-request user :get 200 "user/current")
                    :permissions))]
        (testing "user with collection permission on published table should have can_create_queries true"
          (mt/with-temp [:model/Collection collection {:type          "library-data"}
                         :model/Table      table      {:db_id         (mt/id)}
                         :model/TableUserSettings _ {:table_id (:id table) :is_published true :collection_id (:id collection)}]
            (perms/grant-collection-read-permissions! (perms-group/all-users) (:id collection))
            (mt/with-no-data-perms-for-all-users!
              (is (partial= {:can_create_queries        true
                             :can_create_native_queries false}
                            (user-permissions :rasta))))))))))

(deftest new-database-view-data-permission-levels-test
  (mt/with-additional-premium-features #{:sandboxes :advanced-permissions}
    (mt/with-temp [:model/Database         {db-id :id}      {}
                   :model/PermissionsGroup {group-id :id}   {}]
      (let [perm-value (fn [db-id] (t2/select-one-fn :perm_value
                                                     :model/DataPermissions
                                                     :db_id     db-id
                                                     :group_id  group-id
                                                     :table_id  nil
                                                     :perm_type :perms/view-data))]
        (testing "A new database defaults to `:unrestricted` if no other perms are set"
          (mt/with-temp [:model/Database {db-id-2 :id} {}]
            (is (= :unrestricted (perm-value db-id-2)))))
        (testing "A new database defaults to `:blocked` if the group has `:blocked` for any other database"
          (data-perms/set-database-permission! group-id db-id :perms/view-data :blocked)
          (mt/with-temp [:model/Database {db-id-2 :id} {}]
            (is (= :blocked (perm-value db-id-2)))))
        (testing "A new database defaults to `:blocked` if the group has any connection impersonation"
          (data-perms/set-database-permission! group-id db-id :perms/view-data :unrestricted)
          (mt/with-temp [:model/ConnectionImpersonation _ {:group_id group-id
                                                           :db_id    db-id}
                         :model/Database {db-id-2 :id} {}]
            (is (= :blocked (perm-value db-id-2)))))
        (testing "A new database defaults to `:blocked` if the group has a sandbox for any table"
          (mt/with-temp [:model/Table {table-id :id} {:db_id db-id}
                         :model/Sandbox _ {:group_id group-id
                                           :table_id table-id}
                         :model/Database {db-id-2 :id} {}]
            (is (= :blocked (perm-value db-id-2)))))))))

(deftest new-database-view-data-permission-levels-without-premium-features-test
  (testing "A new database fails CLOSED to :blocked for a sandboxed group even when premium features are unavailable (UXW-4927)"
    (mt/with-temp [:model/Database         {db-id :id}    {}
                   :model/PermissionsGroup {group-id :id} {}
                   :model/Table            {table-id :id} {:db_id db-id}
                   :model/Sandbox          _              {:group_id group-id :table_id table-id}]
      ;; New tables/databases must inherit an existing sandbox regardless of whether the sandboxes /
      ;; advanced-permissions token features are currently readable -- otherwise a transient feature-check
      ;; failure during sync leaks the new database to the sandboxed group.
      (doseq [features [#{} #{:advanced-permissions} #{:sandboxes}]]
        (testing (format "premium features = %s" (pr-str features))
          (mt/with-premium-features features
            (is (= {group-id :blocked}
                   (advanced-permissions.common/new-database-view-data-permission-levels [group-id])))))))))

(deftest new-table-view-data-permission-levels-test
  (mt/with-additional-premium-features #{:sandboxes :advanced-permissions}
    (mt/with-temp [:model/PermissionsGroup {group-id :id}   {}
                   :model/Database         {db-id :id}      {}
                   :model/Table            {table-id-1 :id} {:db_id db-id :schema "PUBLIC"}
                   :model/Table            {table-id-2 :id} {:db_id db-id :schema "PUBLIC"}]
      (let [perm-value (fn [table-id] (t2/select-one-fn :perm_value
                                                        :model/DataPermissions
                                                        :db_id     db-id
                                                        :group_id  group-id
                                                        :table_id  table-id
                                                        :perm_type :perms/view-data))]
        (testing "A new table gets `:blocked` view-data perms if any tables in the DB are `:blocked`"
          (data-perms/set-table-permission! group-id table-id-1 :perms/view-data :blocked)
          (data-perms/set-table-permission! group-id table-id-2 :perms/view-data :unrestricted)
          (mt/with-model-cleanup [:model/Table]
            (let [[{table-id-3 :id}] (table/create-tables! [{:db_id db-id :schema "PUBLIC" :name "new_table" :active true}])]
              ;; Check that no DB-level perm is set
              (is (nil? (perm-value nil)))
              (is (= :blocked (perm-value table-id-3))))))
        (testing "A new table defaults to `:blocked` if the group has a sandbox for any existing table"
          (data-perms/set-table-permission! group-id table-id-1 :perms/view-data :unrestricted)
          (mt/with-temp [:model/Sandbox _ {:group_id group-id
                                           :table_id table-id-1}]
            (mt/with-model-cleanup [:model/Table]
              (let [[{table-id-3 :id}] (table/create-tables! [{:db_id db-id :schema "PUBLIC" :name "new_table" :active true}])]
                (is (nil? (perm-value nil)))
                (is (= :unrestricted (perm-value table-id-1)))
                (is (= :blocked (perm-value table-id-3)))))))))))

(deftest new-table-view-data-permission-levels-without-premium-features-test
  (testing "A newly-synced table fails CLOSED to :blocked for a sandboxed group even when premium features are unavailable (UXW-4927)"
    ;; This is the incident path: a table is discovered during sync while the sandboxes /
    ;; advanced-permissions token features momentarily read as absent. The new-table default must still
    ;; block the sandboxed group instead of defaulting it to :unrestricted (a silent, permanent leak).
    (mt/with-temp [:model/PermissionsGroup {group-id :id}   {}
                   :model/Database         {db-id :id}      {}
                   :model/Table            {table-id-1 :id} {:db_id db-id :schema "PUBLIC"}
                   :model/Sandbox          _                {:group_id group-id :table_id table-id-1}]
      (let [perm-value (fn [table-id] (t2/select-one-fn :perm_value
                                                        :model/DataPermissions
                                                        :db_id     db-id
                                                        :group_id  group-id
                                                        :table_id  table-id
                                                        :perm_type :perms/view-data))]
        (doseq [features [#{} #{:advanced-permissions} #{:sandboxes}]]
          (testing (format "premium features = %s" (pr-str features))
            (mt/with-premium-features features
              (mt/with-model-cleanup [:model/Table]
                (let [[{new-table-id :id}] (table/create-tables! [{:db_id db-id :schema "PUBLIC" :name "new_table" :active true}])]
                  (is (nil? (perm-value nil))
                      "No DB-level perm is written")
                  (is (= :blocked (perm-value new-table-id))
                      "New table blocks the sandboxed group instead of leaking :unrestricted"))))))))))

(deftest uploaded-table-without-premium-features-test
  (testing "An *uploaded* table fails CLOSED to :blocked for a sandboxed group even without premium features"
    ;; The upload override (UXW-3217) prefers the schema's unanimous :unrestricted over the DB-wide
    ;; override, so the sandbox guard is the only thing standing between a sandboxed group and the
    ;; uploaded table. That guard must not consult the token: an EE instance whose token has lapsed
    ;; still has sandboxes configured, and silently ignoring them is the UXW-4927 leak by another path.
    (mt/with-temp [:model/PermissionsGroup {group-id :id}        {}
                   :model/Database         {db-id :id}           {}
                   :model/Table            {granted-table :id}   {:db_id db-id :schema "PUBLIC"}
                   :model/Table            {sandboxed-table :id} {:db_id db-id :schema "OTHER"}
                   :model/Sandbox          _                     {:group_id group-id :table_id sandboxed-table}]
      ;; Unanimous :unrestricted for every existing table in the upload target schema, so that the
      ;; schema-consistency rule *would* hand the new table over if the sandbox guard didn't fire.
      (data-perms/set-table-permission! group-id granted-table :perms/view-data :unrestricted)
      (doseq [features [#{} #{:advanced-permissions} #{:sandboxes} #{:advanced-permissions :sandboxes}]]
        (testing (format "premium features = %s" (pr-str features))
          (mt/with-premium-features features
            (is (= #{group-id}
                   (advanced-permissions.common/new-table-sandboxed-groups db-id [group-id]))
                "The sandbox guard does not consult the token")
            (mt/with-model-cleanup [:model/Table]
              (let [[{new-table-id :id}] (table/create-tables! [{:db_id db-id :schema "PUBLIC" :name "new_table" :active true :data_source :upload}])]
                (is (= :blocked
                       (t2/select-one-fn :perm_value :model/DataPermissions
                                         :db_id db-id :group_id group-id
                                         :table_id new-table-id :perm_type :perms/view-data))
                    "Uploaded table blocks the sandboxed group instead of inheriting the schema's :unrestricted")))))))))

(deftest new-table-in-granted-schema-test
  ;; Grant the "public" schema, block the "blocked" schema -- exactly the upload setup. The group
  ;; therefore has a :blocked table in the DB, so the EE DB-wide override returns :blocked for any
  ;; brand-new table (verified below). Uses the *real* enterprise functions, no redefs.
  (mt/with-additional-premium-features #{:advanced-permissions}
    (mt/with-temp [:model/PermissionsGroup {group-id :id}   {}
                   :model/Database         {db-id :id}      {}
                   :model/Table            {table-id-1 :id} {:db_id db-id :schema "public"}
                   :model/Table            {table-id-2 :id} {:db_id db-id :schema "blocked"}]
      (data-perms/set-table-permission! group-id table-id-1 :perms/view-data :unrestricted)
      (data-perms/set-table-permission! group-id table-id-2 :perms/view-data :blocked)
      (is (= {group-id :blocked}
             (advanced-permissions.common/new-table-view-data-permission-levels db-id [group-id]))
          "precondition: the DB-wide override would block a new table for this group")
      (testing "Sync (default): a synced table in the granted schema fails safe to :blocked"
        (mt/with-model-cleanup [:model/Table]
          (let [[{table-id-3 :id}] (table/create-tables! [{:db_id db-id :schema "public" :name "new_table" :active true}])]
            (is (= :blocked
                   (t2/select-one-fn :perm_value :model/DataPermissions
                                     :db_id db-id :group_id group-id
                                     :table_id table-id-3 :perm_type :perms/view-data))))))
      (testing "Upload (`:data_source :upload`): an uploaded table in the granted schema inherits :unrestricted (UXW-3217)"
        (mt/with-model-cleanup [:model/Table]
          (let [[{table-id-3 :id}] (table/create-tables! [{:db_id db-id :schema "public" :name "new_table" :active true :data_source :upload}])]
            (is (= :unrestricted
                   (t2/select-one-fn :perm_value :model/DataPermissions
                                     :db_id db-id :group_id group-id
                                     :table_id table-id-3 :perm_type :perms/view-data))
                "new table in the granted schema must inherit :unrestricted, not :blocked")))))))

(deftest new-group-view-data-permission-levels-test
  (mt/with-additional-premium-features #{:sandboxes :advanced-permissions}
    (mt/with-temp [:model/Database {db-id :id} {}]
      (let [all-users-group-id (u/the-id (perms-group/all-users))]
        (testing "A new group defaults to `:unrestricted` for a DB if All Users has `:unrestricted`"
          (data-perms/set-database-permission! all-users-group-id db-id :perms/view-data :unrestricted)
          (is (= {db-id :unrestricted} (advanced-permissions.common/new-group-view-data-permission-levels [db-id]))))
        (testing "A new group defaults to `:blocked` for a DB if All Users has `:blocked`"
          (data-perms/set-database-permission! all-users-group-id db-id :perms/view-data :blocked)
          (is (= {db-id :blocked} (advanced-permissions.common/new-group-view-data-permission-levels [db-id]))))
        (testing "A new group defaults to `:blocked` if All Users has any connection impersonation"
          (data-perms/set-database-permission! all-users-group-id db-id :perms/view-data :unrestricted)
          (advanced-perms.api.tu/with-impersonations! {:impersonations [{:db-id      db-id
                                                                         :attribute  "impersonation_attr"
                                                                         :attributes {"impersonation_attr" "impersonation_role"}}]}
            (is (= {db-id :blocked} (advanced-permissions.common/new-group-view-data-permission-levels [db-id])))))
        (testing "A new database defaults to `:blocked` if All Users group has any sandbox"
          (data-perms/set-database-permission! all-users-group-id db-id :perms/view-data :unrestricted)
          (mt/with-temp [:model/Card                   {card-id :id}  {}
                         :model/Table                  {table-id :id} {:db_id db-id}
                         :model/Sandbox _              {:table_id             table-id
                                                        :group_id             all-users-group-id
                                                        :card_id              card-id
                                                        :attribute_remappings {"foo" 1}}]
            (is (= {db-id :blocked} (advanced-permissions.common/new-group-view-data-permission-levels [db-id])))))))))

(deftest new-group-view-data-permission-levels-without-premium-features-test
  (testing "A new group fails CLOSED to :blocked when All Users has a sandbox even when premium features are unavailable (UXW-4927)"
    (mt/with-temp [:model/Database {db-id :id}    {}
                   :model/Table    {table-id :id} {:db_id db-id}
                   :model/Card     {card-id :id}  {}
                   :model/Sandbox  _              {:table_id             table-id
                                                   :group_id             (u/the-id (perms-group/all-users))
                                                   :card_id              card-id
                                                   :attribute_remappings {"foo" 1}}]
      (doseq [features [#{} #{:advanced-permissions} #{:sandboxes}]]
        (testing (format "premium features = %s" (pr-str features))
          (mt/with-premium-features features
            (is (= {db-id :blocked}
                   (advanced-permissions.common/new-group-view-data-permission-levels [db-id])))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                        Data model permission enforcement                                       |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest fetch-databases-test
  (testing "GET /api/database?include_editable_data_model=true"
    (letfn [(get-test-db
              ([] (get-test-db "database?include_editable_data_model=true"))
              ([url] (->> (mt/user-http-request :rasta :get 200 url)
                          :data
                          (filter (fn [db] (= (mt/id) (:id db))))
                          first)))]
      (testing "Sanity check: a non-admin can fetch a DB when they have full data access and data model perms"
        (mt/with-all-users-data-perms-graph! {(mt/id) {:view-data      :unrestricted
                                                       :create-queries :query-builder-and-native
                                                       :data-model     {:schemas :all}}}
          (is (partial= {:id (mt/id)} (get-test-db)))))
      (testing "A non-admin cannot fetch a DB for which they do not have data model perms if
               include_editable_data_model=true"
        (mt/with-all-users-data-perms-graph! {(mt/id) {:view-data      :unrestricted
                                                       :create-queries :query-builder-and-native
                                                       :data-model     {:schemas :none}}}
          (is (= nil (get-test-db)))))
      (let [[id-1 id-2 id-3 id-4] (map u/the-id (database/tables (mt/db)))]
        (mt/with-all-users-data-perms-graph! {(mt/id) {:view-data      :unrestricted
                                                       :create-queries :query-builder-and-native
                                                       :data-model     {:schemas {"PUBLIC" {id-1 :all
                                                                                            id-2 :none
                                                                                            id-3 :none
                                                                                            id-4 :none}}}}}
          (testing "If a non-admin has data model perms for a single table in a DB, the DB is returned when listing
                   all DBs"
            (is (partial= {:id (mt/id)} (get-test-db))))
          (testing "if include=tables, only tables with data model perms are included"
            (is (= [id-1] (->> (get-test-db "database?include_editable_data_model=true&include=tables")
                               :tables
                               (map :id)))))))))
  (doseq [query-param ["exclude_uneditable_details=true"
                       "include_only_uploadable=true"]]
    (testing (format "GET /api/database?%s" query-param)
      (letfn [(get-test-db
                ([] (get-test-db (str "database?" query-param)))
                ([url] (->> (mt/user-http-request :rasta :get 200 url)
                            :data
                            (filter (fn [db] (= (mt/id) (:id db))))
                            first)))]
        (testing "Sanity check: a non-admin can fetch a DB when they have 'manage' access"
          (mt/with-all-users-data-perms-graph! {(mt/id) {:details :yes}}
            (is (partial= {:id (mt/id)} (get-test-db)))))
        (testing "A non-admin cannot fetch a DB for which they do not not have 'manage' access"
          (mt/with-all-users-data-perms-graph! {(mt/id) {:details :no}}
            (is (= nil (get-test-db)))))))))

(defn- data-model-graph
  "A permissions graph giving all users data model access to the Tables of `db-id->table-id->access`, `{db-id {table-id
  :all or :none}}`."
  [db-id->table-id->access]
  (update-vals db-id->table-id->access
               (fn [table-id->access]
                 {:view-data      :unrestricted
                  :create-queries :query-builder-and-native
                  :data-model     {:schemas {"PUBLIC" table-id->access}}})))

(defn- temp-database-tables!
  "Creates a Database with `n` Tables in the `PUBLIC` schema and returns `[db-id table-ids]`."
  [n]
  (let [{db-id :id} (first (t2/insert-returning-instances! :model/Database {:name    (str "data model db " (random-uuid))
                                                                            :engine  :h2
                                                                            :details {:db "mem:data-model"}}))
        table-ids   (vec (t2/insert-returning-pks! :model/Table
                                                   (for [i (range n)]
                                                     {:db_id db-id :name (str "T" i) :schema "PUBLIC" :active true})))]
    [db-id table-ids]))

(deftest data-model-filters-show-editable-tables-and-databases-test
  (mt/with-premium-features #{:advanced-permissions}
    (mt/with-model-cleanup [:model/Table :model/Database]
      (let [[db-1 tables-1] (temp-database-tables! 5)
            [db-2 tables-2] (temp-database-tables! 3)
            editable        (set (take 2 tables-1))]
        (mt/with-all-users-data-perms-graph! (data-model-graph {db-1 (zipmap tables-1 (map #(if (editable %) :all :none) tables-1))
                                                                db-2 (zipmap tables-2 (repeat :none))})
          (mt/with-current-user (mt/user->id :rasta)
            (testing "tables"
              (is (= editable
                     (into #{} (map :id)
                           (advanced-permissions.common/filter-tables-by-data-model-perms
                            (t2/select :model/Table :id [:in (concat tables-1 tables-2)]))))))
            (testing "databases with their tables"
              (let [dbs (advanced-permissions.common/filter-databases-by-data-model-perms
                         (t2/hydrate (t2/select :model/Database :id [:in [db-1 db-2]]) :tables))]
                (is (= [db-1] (mapv :id dbs)))
                (is (= editable (into #{} (map :id) (:tables (first dbs)))))))))))))

(deftest data-model-endpoints-statements-do-not-grow-test
  (mt/with-premium-features #{:advanced-permissions}
    (mt/with-model-cleanup [:model/Table :model/Database]
      (let [statements (fn [thunk] (t2/with-call-count [call-count] (thunk) (call-count)))]
        (testing "schema endpoint"
          (let [[db-id tables] (temp-database-tables! 2)
                add-tables!    (fn [n]
                                 (let [new-ids (t2/insert-returning-pks! :model/Table
                                                                         (for [i (range n)]
                                                                           {:db_id db-id :name (str "A" (random-uuid) i) :schema "PUBLIC" :active true}))]
                                   (into tables new-ids)))
                url            (str "database/" db-id "/schema/PUBLIC?include_editable_data_model=true")
                request        #(mt/user-http-request :rasta :get 200 url)
                small-ids      (add-tables! 3)
                small          (mt/with-all-users-data-perms-graph! (data-model-graph {db-id (zipmap small-ids (repeat :all))})
                                 (request)
                                 (statements request))
                large-ids      (into small-ids (add-tables! 12))
                large          (mt/with-all-users-data-perms-graph! (data-model-graph {db-id (zipmap large-ids (repeat :all))})
                                 (statements request))]
            (is (= small large))))
        (testing "database list with tables"
          (let [make-dbs! (fn [n] (into {} (for [_ (range n)] (let [[db-id tables] (temp-database-tables! 3)] [db-id (zipmap tables (repeat :all))]))))
                request   #(mt/user-http-request :rasta :get 200 "database?include_editable_data_model=true&include=tables")
                small-dbs (make-dbs! 2)]
            (mt/with-all-users-data-perms-graph! (data-model-graph small-dbs)
              (request)
              (let [small (statements request)
                    large-dbs (make-dbs! 8)]
                (mt/with-all-users-data-perms-graph! (data-model-graph (merge small-dbs large-dbs))
                  (is (= small (statements request))))))))))))

(deftest fetch-database-test
  (testing "GET /api/database/:id?include_editable_data_model=true"
    (testing "A non-admin without data model perms for a DB cannot fetch the DB when include_editable_data_model=true"
      (mt/with-all-users-data-perms-graph! {(mt/id) {:view-data      :unrestricted
                                                     :create-queries :query-builder-and-native
                                                     :data-model     {:schemas :none}}}
        (mt/user-http-request :rasta :get 403 (format "database/%d?include_editable_data_model=true" (mt/id)))))
    (testing "A non-admin with only data model perms for a DB can fetch the DB when include_editable_data_model=true"
      (mt/with-all-users-data-perms-graph! {(mt/id) {:view-data      :unrestricted
                                                     :create-queries :no
                                                     :data-model     {:schemas :all}}}
        (mt/user-http-request :rasta :get 200 (format "database/%d?include_editable_data_model=true" (mt/id)))))))

(deftest fetch-database-metadata-test
  (testing "GET /api/database/:id/metadata?include_editable_data_model=true"
    (let [[id-1 id-2 id-3 id-4] (map u/the-id (database/tables (mt/db)))]
      (mt/with-all-users-data-perms-graph! {(mt/id) {:view-data      :unrestricted
                                                     :create-queries :query-builder-and-native
                                                     :data-model     {:schemas {"PUBLIC" {id-1 :all
                                                                                          id-2 :none
                                                                                          id-3 :none
                                                                                          id-4 :none}}}}}
        (let [tables (->> (mt/user-http-request :rasta
                                                :get
                                                200
                                                (format "database/%d/metadata?include_editable_data_model=true" (mt/id)))
                          :tables)]
          (is (= [id-1] (map :id tables))))))
    (testing "A user with data model perms can still fetch a DB name and tables if they have block perms for a DB"
      (let [[id-1 id-2 id-3 id-4] (map u/the-id (database/tables (mt/db)))]
        (mt/with-all-users-data-perms-graph! {(mt/id) {:view-data      :blocked
                                                       :create-queries :no
                                                       :data-model     {:schemas {"PUBLIC" {id-1 :all
                                                                                            id-2 :none
                                                                                            id-3 :none
                                                                                            id-4 :none}}}}}
          (let [result (mt/user-http-request :rasta
                                             :get
                                             200
                                             (format "database/%d/metadata?include_editable_data_model=true" (mt/id)))]
            (is (= (mt/id) (:id result)))
            (is (= (:name (mt/db)) (:name result)))
            (is (= [id-1] (map :id (:tables result))))))))))

(deftest fetch-id-fields-test
  (testing "GET /api/database/:id/idfields?include_editable_data_model=true"
    (testing "A non-admin without data model perms for a DB cannot fetch id fields when include_editable_data_model=true"
      (mt/with-all-users-data-perms-graph! {(mt/id) {:view-data      :unrestricted
                                                     :create-queries :query-builder-and-native
                                                     :data-model     {:schemas :none}}}
        (mt/user-http-request :rasta :get 403 (format "database/%d/idfields?include_editable_data_model=true" (mt/id)))))
    (testing "A non-admin with only data model perms for a DB can fetch id fields when include_editable_data_model=true"
      (mt/with-all-users-data-perms-graph! {(mt/id) {:view-data      :unrestricted
                                                     :create-queries :no
                                                     :data-model     {:schemas :all}}}
        (mt/user-http-request :rasta :get 200 (format "database/%d/idfields?include_editable_data_model=true" (mt/id)))))))

(deftest get-schema-with-advanced-perms-test
  (testing "Permissions: We can verify include_editable_data_model flag works for the `/:id/schema/:schema` endpoint"
    (mt/with-temp [:model/Database {db-id :id} {}
                   :model/Table    t1          {:db_id db-id :schema "schema1" :name "t1"}
                   :model/Table    _t2         {:db_id db-id :schema "schema2"}
                   :model/Table    t3          {:db_id db-id :schema "schema1" :name "t3"}]
      (testing "If a non-admin has data model perms, but no data perms"
        (mt/with-all-users-data-perms-graph! {db-id {:view-data      :blocked
                                                     :create-queries :no
                                                     :data-model     {:schemas :all}}}
          (testing "user can access schema due to data-model perms"
            (is (= ["t1" "t3"]
                   (map :name (mt/user-http-request :rasta :get 200 (format "database/%d/schema/%s" db-id "schema1"))))))
          (testing "include_editable_data_model=true also returns values"
            (is (= ["t1" "t3"]
                   (map :name (mt/user-http-request :rasta :get 200 (format "database/%d/schema/%s" db-id "schema1")
                                                    :include_editable_data_model true)))))))
      (testing "If include_editable_data_model=true and a non-admin does not have data model perms, it should respond
                with a 404"
        (mt/with-all-users-data-perms-graph! {db-id {:view-data      :blocked
                                                     :create-queries :no
                                                     :data-model     {:schemas :none}}}
          (is (= "Not found."
                 (mt/user-http-request :rasta :get 404 (format "database/%d/schema/%s" db-id "schema1")
                                       :include_editable_data_model true)))))
      (testing "If include_editable_data_model=true and a non-admin has data model perms for a single table in a schema,
                the table is returned"
        (mt/with-all-users-data-perms-graph! {db-id {:view-data      :blocked
                                                     :create-queries :no
                                                     :data-model     {:schemas {"schema1" {(u/the-id t1) :all
                                                                                           (u/the-id t3) :none}}}}}
          (is (= ["t1"]
                 (map :name (mt/user-http-request :rasta :get 200 (format "database/%d/schema/%s" db-id "schema1")
                                                  :include_editable_data_model true)))))))))

(deftest get-schema-with-empty-name-and-advanced-perms-test
  (testing "Permissions: We can verify include_editable_data_model flag works for the `/:id/schema/` endpoint"
    (mt/with-temp [:model/Database {db-id :id} {}
                   :model/Table    t1 {:db_id db-id :schema nil :name "t1"}
                   :model/Table    _t2 {:db_id db-id :schema "public"}
                   :model/Table    t3 {:db_id db-id :schema "" :name "t3"}]
      (mt/with-all-users-data-perms-graph! {db-id {:view-data      :blocked
                                                   :create-queries :no
                                                   :data-model     {:schemas :all}}}
        (testing "user can access schema due to data-model perms - returns tables with both nil and \"\" schema"
          (is (= ["t1" "t3"]
                 (map :name (mt/user-http-request :rasta :get 200 (format "database/%d/schema/" db-id))))))
        (testing "include_editable_data_model=true also returns tables with both `nil` and \"\" as schema"
          (is (= ["t1" "t3"]
                 (map :name (mt/user-http-request :rasta :get 200 (format "database/%d/schema/" db-id)
                                                  :include_editable_data_model true))))))
      (testing "If include_editable_data_model=true and a non-admin does not have data model perms, it should respond
                with a 404"
        (mt/with-all-users-data-perms-graph! {db-id {:view-data      :blocked
                                                     :create-queries :no
                                                     :data-model     {:schemas :none}}}
          (is (= "Not found."
                 (mt/user-http-request :rasta :get 404 (format "database/%d/schema/" db-id)
                                       :include_editable_data_model true)))))
      (testing "If include_editable_data_model=true and a non-admin has data model perms for a single table in an empty
                string schema, it should return the table"
        (mt/with-all-users-data-perms-graph! {db-id {:view-data      :blocked
                                                     :create-queries :no
                                                     :data-model     {:schemas {"" {(u/the-id t1) :all
                                                                                    (u/the-id t3) :none}}}}}
          (is (= ["t1"]
                 (map :name (mt/user-http-request :rasta :get 200 (format "database/%d/schema/" db-id)
                                                  :include_editable_data_model true)))))))))

(deftest get-schemas-with-advanced-perms-test
  (testing "Permissions: We can verify include_editable_data_model flag works for the `/:id/:schemas` endpoint"
    (mt/with-temp [:model/Database {db-id :id} {}
                   :model/Table    t1 {:db_id db-id, :schema "schema1", :name "t1"}
                   :model/Table    _t2 {:db_id db-id, :schema "schema2"}
                   :model/Table    _t3 {:db_id db-id, :schema "schema1", :name "t3"}]
      (testing "If a non-admin has data model perms, but no data perms"
        (mt/with-all-users-data-perms-graph! {db-id {:view-data      :blocked
                                                     :create-queries :no
                                                     :data-model     {:schemas :all}}}
          (testing "user can access schemas due to data-model perms"
            (is (= ["schema1" "schema2"]
                   (mt/user-http-request :rasta :get 200 (format "database/%d/schemas" db-id)))))
          (testing "include_editable_data_model=true also returns values"
            (is (= ["schema1" "schema2"]
                   (mt/user-http-request :rasta :get 200 (format "database/%d/schemas" db-id)
                                         :include_editable_data_model true))))
          (testing "and if the database doesn't exist, it should be a 404"
            (is (= "Not found."
                   (mt/user-http-request :rasta :get 404 (format "database/%d/schemas" Integer/MAX_VALUE)
                                         :include_editable_data_model true))))))
      (testing "If include_editable_data_model=true and a non-admin does not have data model perms, it should return []"
        (mt/with-all-users-data-perms-graph! {db-id {:view-data      :blocked
                                                     :create-queries :no
                                                     :data-model     {:schemas :none}}}
          (is (= []
                 (mt/user-http-request :rasta :get 200 (format "database/%d/schemas" db-id)
                                       :include_editable_data_model true)))))
      (testing "If include_editable_data_model=true and a non-admin has data model perms for a schema,
                  it should return the schema"
        (mt/with-all-users-data-perms-graph! {db-id {:view-data      :blocked
                                                     :create-queries :no
                                                     :data-model     {:schemas {"schema1" :all}}}}
          (is (= ["schema1"]
                 (mt/user-http-request :rasta :get 200 (format "database/%d/schemas" db-id)
                                       :include_editable_data_model true)))))
      (testing "If include_editable_data_model=true and a non-admin has data model perms for a single table in a schema,
                  it should return the schema"
        (mt/with-all-users-data-perms-graph! {db-id {:view-data      :blocked
                                                     :create-queries :no
                                                     :data-model     {:schemas {"schema1" {(u/the-id t1) :all}}}}}
          (is (= ["schema1"]
                 (mt/user-http-request :rasta :get 200 (format "database/%d/schemas" db-id)
                                       :include_editable_data_model true))))))))

(deftest get-field-hydrated-target-with-advanced-perms-test
  (testing "GET /api/field/:id"
    (mt/with-temp [:model/Database {db-id :id} {}
                   :model/Table    table1 {:db_id db-id, :schema "schema1"}
                   :model/Table    table2 {:db_id db-id, :schema "schema2"}
                   :model/Field    fk-field {:table_id (:id table1)}
                   :model/Field    field {:table_id           (:id table2)
                                          :semantic_type      :type/FK
                                          :fk_target_field_id (:id fk-field)}]
      (let [expected-target (-> fk-field
                                (update :base_type u/qualified-name)
                                (update :visibility_type u/qualified-name))
            get-field       (fn []
                              (mt/user-http-request :rasta :get 200 (format "field/%d?include_editable_data_model=true" (:id field))))]
        (testing "target should be hydrated if a non-admin has data model perms for the DB"
          (mt/with-all-users-data-perms-graph! {db-id {:data-model {:schemas :all}}}
            (is (= expected-target
                   (:target (get-field))))))
        (testing "target should not be hydrated if a non-admin does not have data model perms for the target's schema"
          (mt/with-all-users-data-perms-graph! {db-id {:data-model {:schemas {"schema1" :none
                                                                              "schema2" :all}}}}
            (is (nil? (:target (get-field))))))
        (testing "target should not be hydrated if a non-admin does not have data model perms for the target's table"
          (mt/with-all-users-data-perms-graph! {db-id {:data-model {:schemas {"schema1" {(:id table1) :none}
                                                                              "schema2" {(:id table2) :all}}}}}
            (is (nil? (:target (get-field))))))
        (testing "target should be hydrated if a non-admin does have data model perms for the target's table"
          (mt/with-all-users-data-perms-graph! {db-id {:data-model {:schemas {"schema1" {(:id table1) :all}
                                                                              "schema2" {(:id table2) :all}}}}}
            (is (= expected-target
                   (:target (get-field))))))))))

(deftest update-field-hydrated-target-with-advanced-perms-test
  (testing "PUT /api/field/:id"
    (mt/with-temp [:model/Database {db-id :id} {}
                   :model/Table    table1 {:db_id db-id, :schema "schema1"}
                   :model/Table    table2 {:db_id db-id, :schema "schema2"}
                   :model/Table    table3 {:db_id db-id, :schema "schema3"}
                   :model/Field    fk-field-1 {:table_id (:id table1)}
                   :model/Field    fk-field-2 {:table_id (:id table2)}
                   :model/Field    field {:table_id           (:id table3)
                                          :semantic_type      :type/FK
                                          :fk_target_field_id (:id fk-field-1)}]
      (let [expected-target (-> fk-field-2
                                (update :base_type u/qualified-name)
                                (update :visibility_type u/qualified-name))
            update-target   (fn []
                              (mt/user-http-request :rasta :put 200 (format "field/%d" (:id field)) {:fk_target_field_id (:id fk-field-2)}))]
        (testing "target should be hydrated if a non-admin has data model perms for the DB"
          (mt/with-all-users-data-perms-graph! {db-id {:data-model {:schemas :all}}}
            (is (= expected-target
                   (:target (update-target))))))
        (testing "target should not be hydrated if a non-admin does not have data model perms for the target's schema"
          (mt/with-all-users-data-perms-graph! {db-id {:data-model {:schemas {"schema1" :none
                                                                              "schema2" :none
                                                                              "schema3" :all}}}}
            (is (nil? (:target (update-target))))))
        (testing "target should not be hydrated if a non-admin does not have data model perms for the target's table"
          (mt/with-all-users-data-perms-graph! {db-id {:data-model {:schemas {"schema1" {(:id table1) :all}
                                                                              "schema2" {(:id table2) :none}
                                                                              "schema3" {(:id table3) :all}}}}}
            (is (nil? (:target (update-target))))))
        (testing "target should be hydrated if a non-admin does have data model perms for the target's table"
          (mt/with-all-users-data-perms-graph! {db-id {:data-model {:schemas {"schema1" {(:id table1) :none}
                                                                              "schema2" {(:id table2) :all}
                                                                              "schema3" {(:id table3) :all}}}}}
            (is (= expected-target
                   (:target (update-target))))))))))

(deftest update-field-test
  (mt/with-temp [:model/Table {table-id :id}                     {:db_id (mt/id) :schema "PUBLIC"}
                 :model/Table {table-id-2 :id}                   {:db_id (mt/id) :schema "PUBLIC"}
                 :model/Field {field-id :id, table-id :table_id} {:name "Field" :table_id table-id}]
    (let [{table-id :id, schema :schema, db-id :db_id} (t2/select-one :model/Table :id table-id)]
      (testing "PUT /api/field/:id"
        (let [endpoint (format "field/%d" field-id)]
          (testing "a non-admin cannot update field metadata if the advanced-permissions feature flag is not present"
            (mt/with-all-users-data-perms-graph! {db-id {:data-model {:schemas {schema {table-id :all}}}}}
              (mt/with-premium-features #{}
                (mt/user-http-request :rasta :put 403 endpoint {:name "Field Test 4"}))))
          (testing "a non-admin cannot update field metadata if they have no data model permissions for the DB"
            (mt/with-all-users-data-perms-graph! {db-id {:data-model {:schemas :none}}}
              (mt/user-http-request :rasta :put 403 endpoint {:name "Field Test 2"})))
          (testing "a non-admin cannot update field metadata if they only have data model permissions for other schemas"
            (mt/with-all-users-data-perms-graph! {db-id {:data-model {:schemas {schema             :none
                                                                                "different schema" :all}}}}
              (mt/user-http-request :rasta :put 403 endpoint {:name "Field Test 2"})))
          (testing "a non-admin cannot update field metadata if they only have data model permissions for other tables"
            (mt/with-all-users-data-perms-graph! {db-id {:data-model {:schemas {schema {table-id   :none
                                                                                        table-id-2 :all}}}}}
              (mt/user-http-request :rasta :put 403 endpoint {:name "Field Test 2"})))
          (testing "a non-admin can update field metadata if they have data model perms for the DB"
            (mt/with-all-users-data-perms-graph! {db-id {:data-model {:schemas :all}}}
              (mt/user-http-request :rasta :put 200 endpoint {:name "Field Test 2"})))
          (testing "a non-admin can update field metadata if they have data model perms for the schema"
            (mt/with-all-users-data-perms-graph! {db-id {:data-model {:schemas {schema :all}}}}
              (mt/user-http-request :rasta :put 200 endpoint {:name "Field Test 3"})))
          (testing "a non-admin can update field metadata if they have data model perms for the table"
            (mt/with-all-users-data-perms-graph! {db-id {:data-model {:schemas {schema {table-id :all}}}}}
              (mt/user-http-request :rasta :put 200 endpoint {:name "Field Test 3"})))))
      (testing "POST /api/field/:id/rescan_values"
        (testing "A non-admin can trigger a rescan of field values if they have data model perms for the table"
          (mt/with-all-users-data-perms-graph! {(mt/id) {:data-model {:schemas {schema {table-id :none}}}}}
            (mt/user-http-request :rasta :post 403 (format "field/%d/rescan_values" field-id)))
          (mt/with-all-users-data-perms-graph! {(mt/id) {:data-model {:schemas {schema {table-id :all}}}}}
            (mt/user-http-request :rasta :post 200 (format "field/%d/rescan_values" field-id))))
        (testing "A non-admin with no data access can trigger a re-scan of field values if they have data model perms"
          (t2/delete! :model/FieldValues :field_id (mt/id :venues :price))
          (is (= nil (t2/select-one-fn :values :model/FieldValues, :field_id (mt/id :venues :price))))
          (mt/with-all-users-data-perms-graph! {(mt/id) {:view-data      :blocked
                                                         :create-queries :no
                                                         :data-model     {:schemas {"PUBLIC" {(mt/id :venues) :all}}}}}
            (mt/user-http-request :rasta :post 200 (format "field/%d/rescan_values" (mt/id :venues :price))))
          (is (= [1 2 3 4] (t2/select-one-fn :values :model/FieldValues, :field_id (mt/id :venues :price))))))
      (testing "POST /api/field/:id/discard_values"
        (testing "A non-admin can discard field values if they have data model perms for the table"
          (mt/with-all-users-data-perms-graph! {(mt/id) {:data-model {:schemas {schema {table-id :none}}}}}
            (mt/user-http-request :rasta :post 403 (format "field/%d/discard_values" field-id)))
          (mt/with-all-users-data-perms-graph! {(mt/id) {:data-model {:schemas {schema {table-id :all}}}}}
            (mt/user-http-request :rasta :post 200 (format "field/%d/discard_values" field-id))))
        (testing "A non-admin with no data access can discard field values if they have data model perms"
          (is (= [1 2 3 4] (t2/select-one-fn :values :model/FieldValues, :field_id (mt/id :venues :price))))
          (mt/with-all-users-data-perms-graph! {(mt/id) {:view-data      :blocked
                                                         :create-queries :no
                                                         :data-model     {:schemas {"PUBLIC" {(mt/id :venues) :all}}}}}
            (mt/user-http-request :rasta :post 200 (format "field/%d/discard_values" (mt/id :venues :price))))
          (is (= nil (t2/select-one-fn :values :model/FieldValues, :field_id (mt/id :venues :price)))))))))

(deftest get-field-with-advanced-perms-test
  (testing "GET /api/field/:id?include_editable_data_model=true"
    (testing "A non-admin can fetch a field when they have data model perms if include_editable_data_model=true"
      (mt/with-all-users-data-perms-graph! {(mt/id) {:view-data      :blocked
                                                     :create-queries :no
                                                     :data-model     {:schemas :all}}}
        (is (partial= {:id (mt/id :users :name)}
                      (mt/user-http-request :rasta :get 200 (format "field/%d?include_editable_data_model=true" (mt/id :users :name)))))))
    (mt/with-all-users-data-perms-graph! {(mt/id) {:view-data      :unrestricted
                                                   :create-queries :query-builder-and-native
                                                   :data-model     {:schemas {"PUBLIC" {(mt/id :categories) :all
                                                                                        (mt/id :users)      :none}}}}}
      (testing "A non-admin can fetch a field for which they have data model perms if include_editable_data_model=true"
        (is (partial= {:id (mt/id :categories :name)}
                      (mt/user-http-request :rasta :get 200 (format "field/%d?include_editable_data_model=true" (mt/id :categories :name))))))
      (testing "A non-admin cannot fetch a field for which they do not have data model perms if include_editable_data_model=true"
        (is (= "You don't have permissions to do that."
               (mt/user-http-request :rasta :get 403 (format "field/%d?include_editable_data_model=true" (mt/id :users :name)))))))))

(deftest update-table-test
  (mt/with-temp [:model/Table {table-id :id}   {:db_id (mt/id) :schema "PUBLIC"}
                 :model/Table {table-id-2 :id} {:db_id (mt/id) :schema "PUBLIC"}]
    (testing "PUT /api/table/:id"
      (let [endpoint (format "table/%d" table-id)]
        (testing "a non-admin cannot update table metadata if the advanced-permissions feature flag is not present"
          (mt/with-all-users-data-perms-graph! {(mt/id) {:data-model {:schemas :all}}}
            (mt/with-premium-features #{}
              (mt/user-http-request :rasta :put 403 endpoint {:name "Table Test 2"}))))
        (testing "a non-admin cannot update table metadata if they have no data model permissions for the DB"
          (mt/with-all-users-data-perms-graph! {(mt/id) {:data-model {:schemas :none}}}
            (mt/user-http-request :rasta :put 403 endpoint {:name "Table Test 2"})))
        (testing "a non-admin cannot update table metadata if they only have data model permissions for other schemas"
          (mt/with-all-users-data-perms-graph! {(mt/id) {:data-model {:schemas {"PUBLIC"           :none
                                                                                "different schema" :all}}}}
            (mt/user-http-request :rasta :put 403 endpoint {:name "Table Test 2"})))
        (testing "a non-admin cannot update table metadata if they only have data model permissions for other tables"
          (mt/with-all-users-data-perms-graph! {(mt/id) {:data-model {:schemas {"PUBLIC" {table-id   :none
                                                                                          table-id-2 :all}}}}}
            (mt/user-http-request :rasta :put 403 endpoint {:name "Table Test 2"})))
        (testing "a non-admin can update table metadata if they have data model perms for the DB"
          (mt/with-all-users-data-perms-graph! {(mt/id) {:data-model {:schemas :all}}}
            (mt/user-http-request :rasta :put 200 endpoint {:name "Table Test 2"})))
        (testing "a non-admin can update table metadata if they have data model perms for the schema"
          (mt/with-all-users-data-perms-graph! {(mt/id) {:data-model {:schemas {"PUBLIC" :all}}}}
            (mt/user-http-request :rasta :put 200 endpoint {:name "Table Test 3"})))
        (testing "a non-admin can update table metadata if they have data model perms for the table"
          (mt/with-all-users-data-perms-graph! {(mt/id) {:data-model {:schemas {"PUBLIC" {table-id :all}}}}}
            (mt/user-http-request :rasta :put 200 endpoint {:name "Table Test 3"})))))))

(deftest table-rescan-values-test
  (mt/with-temp [:model/Table {table-id :id} {:db_id (mt/id) :schema "PUBLIC"}]
    (testing "POST /api/table/:id/rescan_values"
      ;; Manually activate Field values since they are not created during sync (#53387)
      (field-values/get-or-create-full-field-values! (t2/select-one :model/Field :id (mt/id :venues :price)))
      (testing "A non-admin can trigger a rescan of field values if they have data model perms for the table"
        (mt/with-all-users-data-perms-graph! {(mt/id) {:data-model {:schemas {"PUBLIC" {table-id :none}}}}}
          (mt/user-http-request :rasta :post 403 (format "table/%d/rescan_values" table-id)))
        (mt/with-all-users-data-perms-graph! {(mt/id) {:data-model {:schemas {"PUBLIC" {table-id :all}}}}}
          (mt/user-http-request :rasta :post 200 (format "table/%d/rescan_values" table-id))))
      (testing "A non-admin with no data access can trigger a re-scan of field values if they have data model perms"
        (t2/update! :model/FieldValues :field_id (mt/id :venues :price) {:values [10 20 30 40]})
        (is (= [10 20 30 40] (t2/select-one-fn :values :model/FieldValues, :field_id (mt/id :venues :price))))
        (mt/with-dynamic-fn-redefs [quick-task/submit-task! (fn [task] (task))]
          (mt/with-all-users-data-perms-graph! {(mt/id) {:view-data      :blocked
                                                         :create-queries :no
                                                         :data-model     {:schemas {"PUBLIC" {(mt/id :venues) :all}}}}}
            (mt/user-http-request :rasta :post 200 (format "table/%d/rescan_values" (mt/id :venues)))))
        (is (= [1 2 3 4] (t2/select-one-fn :values :model/FieldValues, :field_id (mt/id :venues :price))))))))

(deftest table-discard-values-test
  (mt/with-temp [:model/Table {table-id :id} {:db_id (mt/id) :schema "PUBLIC"}]
    (testing "POST /api/table/:id/discard_values"
      (testing "A non-admin can discard field values if they have data model perms for the table"
        (mt/with-all-users-data-perms-graph! {(mt/id) {:data-model {:schemas {"PUBLIC" {table-id :none}}}}}
          (mt/user-http-request :rasta :post 403 (format "table/%d/discard_values" table-id)))
        (mt/with-all-users-data-perms-graph! {(mt/id) {:data-model {:schemas {"PUBLIC" {table-id :all}}}}}
          (mt/user-http-request :rasta :post 200 (format "table/%d/discard_values" table-id)))))))

(deftest table-fields-ordering-test
  (mt/with-temp [:model/Table {table-id :id} {:db_id (mt/id) :schema "PUBLIC"}]
    (testing "POST /api/table/:id/fields/order"
      (testing "A non-admin can set a custom field ordering if they have data model perms for the table"
        (mt/with-temp [:model/Field {field-1-id :id} {:table_id table-id}
                       :model/Field {field-2-id :id} {:table_id table-id}]
          (mt/with-all-users-data-perms-graph! {(mt/id) {:data-model {:schemas {"PUBLIC" {table-id :none}}}}}
            (mt/user-http-request :rasta :put 403 (format "table/%d/fields/order" table-id)
                                  [field-2-id field-1-id]))
          (mt/with-all-users-data-perms-graph! {(mt/id) {:data-model {:schemas {"PUBLIC" {table-id :all}}}}}
            (is (= {:success true}
                   (mt/user-http-request :rasta :put 200 (format "table/%d/fields/order" table-id)
                                         [field-2-id field-1-id])))))))))

(deftest audit-log-generated-when-table-manual-scan
  (mt/with-temp [:model/Table {table-id :id} {:db_id (mt/id) :schema "PUBLIC"}]
    (testing "An audit log entry is generated when a manually triggered re-scan occurs"
      (mt/with-additional-premium-features #{:audit-app}
        (mt/with-all-users-data-perms-graph! {(mt/id) {:data-model {:schemas {"PUBLIC" {table-id :all}}}}}
          (mt/user-http-request :rasta :post 200 (format "table/%d/rescan_values" table-id))))
      (is (= table-id (:model_id (mt/latest-audit-log-entry :table-manual-scan))))
      (is (= table-id (-> (mt/latest-audit-log-entry :table-manual-scan) :details :id))))))

(deftest fetch-table-test
  (testing "GET /api/table/:id"
    (mt/with-temp [:model/Table {table-id :id} {:db_id (mt/id) :schema "PUBLIC"}]
      (testing "A non-admin without self-service perms for a table cannot fetch the table normally"
        (mt/with-all-users-data-perms-graph! {(mt/id) {:view-data      :blocked
                                                       :create-queries :no}}
          (mt/user-http-request :rasta :get 403 (format "table/%d?include_editable_data_model=true" table-id))))
      (testing "A non-admin without self-service perms for a table can fetch the table if they have data model perms for
               the DB"
        (mt/with-all-users-data-perms-graph! {(mt/id) {:view-data      :unrestricted
                                                       :create-queries :no
                                                       :data-model     {:schemas :all}}}
          (mt/user-http-request :rasta :get 200 (format "table/%d?include_editable_data_model=true" table-id))))
      (testing "A non-admin without self-service perms for a table can fetch the table if they have data model perms for
               the schema"
        (mt/with-all-users-data-perms-graph! {(mt/id) {:view-data      :unrestricted
                                                       :create-queries :no
                                                       :data-model     {:schemas {"PUBLIC" :all}}}}
          (mt/user-http-request :rasta :get 200 (format "table/%d?include_editable_data_model=true" table-id))))
      (testing "A non-admin without self-service perms for a table can fetch the table if they have data model perms for
               the table"
        (mt/with-all-users-data-perms-graph! {(mt/id) {:view-data      :unrestricted
                                                       :create-queries :no
                                                       :data-model     {:schemas {"PUBLIC" {table-id :all}}}}}
          (mt/user-http-request :rasta :get 200 (format "table/%d?include_editable_data_model=true" table-id)))))))

(deftest fetch-query-metadata-test
  (testing "GET /api/table/:id/query_metadata?include_editable_data_model=true"
    (mt/with-temp [:model/Table {table-id :id} {:db_id (mt/id) :schema "PUBLIC"}]
      (testing "A non-admin without data model perms for a table cannot fetch the query metadata when
               include_editable_data_model=true"
        (mt/with-all-users-data-perms-graph! {(mt/id) {:view-data      :unrestricted
                                                       :create-queries :query-builder-and-native
                                                       :data-model     {:schemas :none}}}
          (mt/user-http-request :rasta :get 403
                                (format "table/%d/query_metadata?include_editable_data_model=true" table-id))))
      (testing "A non-admin with only data model perms for a table can fetch the query metadata when
               include_editable_data_model=true"
        (mt/with-all-users-data-perms-graph! {(mt/id) {:view-data      :unrestricted
                                                       :create-queries :no
                                                       :data-model     {:schemas :all}}}
          (mt/user-http-request :rasta :get 200
                                (format "table/%d/query_metadata?include_editable_data_model=true" table-id)))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                  Database details permission enforcement                                       |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest non-admin-update-database-test
  (testing "PUT /api/database/:id"
    (mt/with-temp [:model/Database {db-id :id}]
      (testing "A non-admin cannot update database metadata if the advanced-permissions feature flag is not present"
        (mt/with-all-users-data-perms-graph! {db-id {:details :yes}}
          (mt/with-premium-features #{}
            (is (= "You don't have permissions to do that."
                   (mt/user-http-request :rasta :put 403 (format "database/%d" db-id) {:name "Database Test"}))))))
      (testing "A non-admin cannot update database metadata if they do not have DB details permissions"
        (mt/with-all-users-data-perms-graph! {db-id {:details :no}}
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :put 403 (format "database/%d" db-id) {:name "Database Test"})))))
      (testing "A non-admin can update database metadata if they have DB details permissions"
        (mt/with-all-users-data-perms-graph! {db-id {:details :yes}}
          (is (=? {:id db-id}
                  (mt/user-http-request :rasta :put 200 (format "database/%d" db-id) {:name "Database Test"}))))))))

(deftest non-admin-delete-database-test
  (mt/with-temp [:model/Database {db-id :id}]
    (testing "A non-admin cannot delete a database even if they have DB details permissions"
      (mt/with-all-users-data-perms-graph! {db-id {:details :yes}}
        (mt/user-http-request :rasta :delete 403 (format "database/%d" db-id))))))

(deftest non-admin-sync-schema-test
  (mt/test-helpers-set-global-values!
    (mt/with-temp [:model/Database {db-id :id} {:engine "h2", :details (:details (mt/db))}]
      ;; Don't actually run the sync task in this test — just test the API-level permission enforcement
      (mt/with-dynamic-fn-redefs [quick-task/submit-task! (constantly nil)]
        (testing "A non-admin cannot trigger a sync of the DB schema if they do not have DB details permissions"
          (mt/with-all-users-data-perms-graph! {db-id {:details :no}}
            (mt/user-http-request :rasta :post 403 (format "database/%d/sync_schema" db-id))))
        (testing "A non-admin can trigger a sync of the DB schema if they have DB details permissions"
          (mt/with-all-users-data-perms-graph! {db-id {:details :yes}}
            (mt/user-http-request :rasta :post 200 (format "database/%d/sync_schema" db-id))))))))

(deftest non-admin-discard-field-values-test
  (mt/with-temp [:model/Database    {db-id :id}    {:engine "h2", :details (:details (mt/db))}
                 :model/Table       {table-id :id} {:db_id db-id}
                 :model/Field       {field-id :id} {:table_id table-id}
                 :model/FieldValues _              {:field_id field-id, :values [1 2 3 4]}]
    (testing "A non-admin cannot discard field values if they do not have DB details permissions"
      (mt/with-all-users-data-perms-graph! {db-id {:details :no}}
        (mt/user-http-request :rasta :post 403 (format "database/%d/discard_values" db-id))))
    (testing "A non-admin can discard field values if they have DB details permissions"
      (mt/with-all-users-data-perms-graph! {db-id {:details :yes}}
        (mt/user-http-request :rasta :post 200 (format "database/%d/discard_values" db-id))))
    (testing "A non-admin with blocked data access can discard field values if they have DB details permissions"
      (t2/insert! :model/FieldValues {:field_id field-id, :values [1 2 3 4]})
      (mt/with-all-users-data-perms-graph! {db-id {:view-data      :blocked
                                                   :create-queries :no
                                                   :details        :yes}}
        (mt/user-http-request :rasta :post 200 (format "database/%d/discard_values" db-id)))
      (is (= nil (t2/select-one-fn :values :model/FieldValues, :field_id field-id))))))

(deftest non-admin-rescan-field-values-test
  ;; Use the shared test database so we can verify that the rescan actually succeeds (field values change)
  (mt/test-helpers-set-global-values!
    ;; Manually activate Field values since they are not created during sync (#53387)
    (field-values/get-or-create-full-field-values! (t2/select-one :model/Field :id (mt/id :venues :price)))
    (with-redefs [api.database/*rescan-values-async* false]
      (testing "A non-admin cannot rescan field values if they do not have DB details permissions"
        (mt/with-all-users-data-perms-graph! {(mt/id) {:details :no}}
          (mt/user-http-request :rasta :post 403 (format "database/%d/rescan_values" (mt/id)))))
      (testing "A non-admin can rescan field values if they have DB details permissions"
        (mt/with-all-users-data-perms-graph! {(mt/id) {:details :yes}}
          (mt/user-http-request :rasta :post 200 (format "database/%d/rescan_values" (mt/id)))))
      (testing "A non-admin with blocked data access can rescan field values if they have DB details permissions"
        (t2/update! :model/FieldValues :field_id (mt/id :venues :price) {:values [10 20 30 40]})
        (is (= [10 20 30 40] (t2/select-one-fn :values :model/FieldValues, :field_id (mt/id :venues :price))))
        (mt/with-all-users-data-perms-graph! {(mt/id) {:view-data      :blocked
                                                       :create-queries :no
                                                       :details        :yes}}
          (mt/user-http-request :rasta :post 200 (format "database/%d/rescan_values" (mt/id))))
        (is (= [1 2 3 4] (t2/select-one-fn :values :model/FieldValues, :field_id (mt/id :venues :price))))))))

(deftest non-admin-fetch-database-test
  (mt/with-temp [:model/Database {db-id :id}]
    (testing "A non-admin cannot fetch the DB if they do not have DB details permissions"
      (mt/with-all-users-data-perms-graph! {db-id {:view-data      :unrestricted
                                                   :create-queries :no
                                                   :details        :no}}
        (mt/user-http-request :rasta :get 403 (format "database/%d?exclude_uneditable_details=true" db-id))))
    (testing "A non-admin can fetch the DB if they have DB details permissions"
      (mt/with-all-users-data-perms-graph! {db-id {:view-data      :unrestricted
                                                   :create-queries :no
                                                   :details        :yes}}
        (mt/user-http-request :rasta :get 200 (format "database/%d?exclude_uneditable_details=true" db-id))))
    (testing "A non-admin with blocked data access can fetch the DB if they have DB details permissions"
      (mt/with-all-users-data-perms-graph! {db-id {:view-data      :blocked
                                                   :create-queries :no
                                                   :details        :yes}}
        (mt/user-http-request :rasta :get 200 (format "database/%d?exclude_uneditable_details=true" db-id))))
    (testing "The returned database contains a :details field for a user with DB details permissions"
      (mt/with-all-users-data-perms-graph! {db-id {:view-data      :blocked
                                                   :create-queries :no
                                                   :details        :yes}}
        (is (partial= {:details {}}
                      (mt/user-http-request :rasta :get 200 (format "database/%d?exclude_uneditable_details=true" db-id))))))))

(deftest actions-test
  (mt/with-temp-copy-of-db
    (mt/with-actions-test-data
      (mt/with-actions [{:keys [action-id model-id]} {}]
        (testing "Executing dashcard with action"
          (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                         :model/DashboardCard {dashcard-id :id} {:dashboard_id dashboard-id
                                                                 :action_id    action-id
                                                                 :card_id      model-id}]
            (mt/with-full-data-perms-for-all-users!
              (let [execute-path (format "dashboard/%s/dashcard/%s/execute"
                                         dashboard-id
                                         dashcard-id)]
                (testing "Works with access to the DB not blocked"
                  (mt/with-actions-enabled
                    (is (= {:rows-affected 1}
                           (mt/user-http-request :rasta :post 200 execute-path
                                                 {:parameters {"id" 1}})))))
                (testing "Fails with access to the DB blocked"
                  (mt/with-all-users-data-perms-graph! {(mt/id) {:view-data      :blocked
                                                                 :create-queries :no
                                                                 :details        :yes}}
                    (mt/with-actions-enabled
                      (is (partial= {:message "You don't have permissions to do that."}
                                    (mt/user-http-request :rasta :post 403 execute-path
                                                          {:parameters {"id" 1}}))))))))))))))

(defmacro with-all-users-as-settings-managers [& body]
  `(try
     (perms/grant-application-permissions! (perms-group/all-users) :setting)
     (do ~@body)
     (finally
       (perms/revoke-application-permissions! (perms-group/all-users) :setting))))

(deftest settings-managers-can-have-uploads-db-access-revoked
  (let [upload-columns #(t2/select-one-fn (juxt :uploads_enabled :uploads_schema_name :uploads_table_prefix)
                                          :model/Database :id (mt/id))
        before         (upload-columns)]
    (mt/with-premium-features #{:advanced-permissions}
      (with-all-users-as-settings-managers
        ;; The setting writes the upload columns of the test Database, which later tests share.
        (mt/with-temp-vals-in-db :model/Database (mt/id) {:uploads_enabled      false
                                                          :uploads_schema_name  nil
                                                          :uploads_table_prefix nil}
          (mt/user-http-request :crowberto :put 204 "setting/" {:uploads-settings {}})
          (testing "Upload DB can be set with the right permission"
            (mt/with-all-users-data-perms-graph! {(mt/id) {:details :yes}}
              (mt/user-http-request :rasta :put 204 "setting/" {:uploads-settings {:db_id (mt/id) :schema_name nil :table_prefix nil}})))
          (testing "Upload DB cannot be set without the right permission"
            (mt/with-all-users-data-perms-graph! {(mt/id) {:details :no}}
              (mt/user-http-request :rasta :put 403 "setting/" {:uploads-settings {:db_id (mt/id) :schema_name nil :table_prefix nil}}))))))
    (testing "The upload columns of the test Database are as they were"
      (is (= before (upload-columns))))))

(deftest settings-managers-can-enable-and-disable-uploads-on-dwh
  (mt/with-premium-features #{:advanced-permissions}
    (with-all-users-as-settings-managers
      (mt/with-model-cleanup [:model/User]
        (let [[{user-id :id}] (user/create-users! [{:email "dwh-uploads-manager@example.com"}])]
          (mt/with-temp [:model/Database {db-id :id} {:is_attached_dwh true}
                         :model/PermissionsGroup {group-id :id} {}
                         :model/PermissionsGroupMembership {} {:user_id user-id
                                                               :group_id group-id}]
            (mt/with-no-data-perms-for-all-users!
              (mt/with-restored-data-perms-for-groups! [group-id]
                (testing "Can enable uploads on DWH"
                  (mt/user-http-request user-id :put 204 "setting/" {:uploads-settings {:db_id db-id :schema_name nil :table_prefix nil}}))
                (testing "Can disable uploads on DWH"
                  (mt/user-http-request user-id :put 204 "setting/" {:uploads-settings {}}))
                (testing "Admins can do this too"
                  (mt/user-http-request :crowberto :put 204 "setting/" {:uploads-settings {:db_id db-id :schema_name nil :table_prefix nil}})
                  (mt/user-http-request :crowberto :put 204 "setting/" {:uploads-settings {}}))))))))))

(deftest ^:mb/driver-tests upload-csv-test
  (mt/test-drivers (mt/normal-drivers-with-feature :uploads :schemas)
    (mt/dataset (mt/dataset-definition "advanced_permissions" [])
      (testing "Uploads should be blocked without data access"
        (let [schema-name (sql.tx/session-schema driver/*driver*)]
          (upload-test/with-upload-table! [table (upload-test/create-upload-table!)]
            (let [db-id       (mt/id)
                  upload-csv! (fn []
                                (upload-test/do-with-uploaded-example-csv!
                                 {:grant-permission? false
                                  :schema-name       (:schema table)
                                  :table-prefix      "uploaded_magic_"}
                                 identity))]
              (mt/with-temp [:model/Table _ {:db_id db-id :schema schema-name}]
                (doseq [[schema-perms can-upload? description]
                        [[:query-builder               true  "Data permissions on schema should succeed"]
                         [:no                          false "No data permissions on schema should fail"]
                         [{(:id table) :query-builder} false "Data permissions on table should fail"]]]
                  (testing description
                    (mt/with-all-users-data-perms-graph! {db-id {:view-data      :unrestricted
                                                                 :create-queries {"some_schema" :query-builder
                                                                                  schema-name   schema-perms}}}
                      (if can-upload?
                        (is (some? (upload-csv!)))
                        (is (thrown-with-msg?
                             clojure.lang.ExceptionInfo
                             #"You don't have permissions to do that\."
                             (upload-csv!))))))))
              (mt/with-all-users-data-perms-graph! {db-id {:view-data      :unrestricted
                                                           :create-queries :query-builder-and-native}}
                (is (some? (upload-csv!)))))))))))

(deftest ^:mb/driver-tests upload-csv-keeps-permissions-on-granted-schema-test
  (testing "Upload to fully `:unrestricted` schema doesn't get `:blocked`, so uploads keep working (UXW-3217)"
    (mt/test-drivers (mt/normal-drivers-with-feature :uploads :schemas)
      (mt/with-additional-premium-features #{:advanced-permissions}
        ;; An empty, *dynamic* dataset: the upload physically creates a table, which drivers like Snowflake refuse
        ;; to do in a shared static dataset (see `metabase.test.data.snowflake/create-table!`).
        (mt/dataset (mt/dataset-definition "advanced_permissions" [])
          (let [db-id        (mt/id)
                schema-name  (sql.tx/session-schema driver/*driver*)
                all-users-id (u/the-id (perms-group/all-users))]
            (mt/with-restored-data-perms-for-group! all-users-id
              ;; Grant the whole DB, then carve out a :blocked table in a *different* schema. This is the corrupting
              ;; condition in UXW-3217: the group now has a blocked view-data row *anywhere* in the DB, so any new
              ;; table would be forced to `:blocked`, except for the special handling of uploads being tested here.
              (data-perms/set-database-permission! all-users-id db-id :perms/view-data :unrestricted)
              (data-perms/set-database-permission! all-users-id db-id :perms/create-queries :query-builder)
              (mt/with-temp [:model/Table {granted-table :id} {:db_id  db-id
                                                               :schema schema-name
                                                               :active true}
                             :model/Table {blocked-table :id} {:db_id  db-id
                                                               :schema "uxw3217_other_schema"
                                                               :active true}]
                ;; Set both rows explicitly rather than relying on the going-granular expansion to cover the upload
                ;; target schema: the dataset is empty, so there is no other table there to make it unanimous.
                (data-perms/set-table-permission! all-users-id granted-table :perms/view-data :unrestricted)
                (data-perms/set-table-permission! all-users-id blocked-table :perms/view-data :blocked)
                (is (= {all-users-id :blocked}
                       (advanced-permissions.common/new-table-view-data-permission-levels db-id [all-users-id]))
                    "precondition: the DB-wide override would block a new table for All Users")
                (upload-test/do-with-uploaded-example-csv!
                 {:grant-permission? false
                  :schema-name       schema-name
                  :table-prefix      "uxw3217_"}
                 (fn [model]
                   (let [uploaded-table  (t2/select-one [:model/Table :id :schema] :id (:table_id model))
                         uploaded-schema (:schema uploaded-table)]
                     (is (= :unrestricted
                            (get (data-perms/table-permissions-for-groups #{all-users-id} :perms/view-data {(:id uploaded-table) db-id}) (:id uploaded-table)))
                         "uploaded table in the granted schema must stay :unrestricted")
                     (testing "so the user's effective schema permission stays :unrestricted and they can upload again"
                       (is (= :unrestricted
                              (data-perms/every-table-in-schema-permission-for-user (data-perms/user-info (mt/user->id :rasta)) :perms/view-data db-id uploaded-schema)))))))))))))))

(deftest ^:mb/driver-tests update-csv-data-perms-test
  (mt/test-drivers (mt/normal-drivers-with-feature :uploads)
    (mt/dataset (mt/dataset-definition "advanced_permissions" [])
      (doseq [action [:metabase.upload/append :metabase.upload/replace]]
        (testing (format "CSV %s should be blocked without data access to the schema" action)
          (let [schema-name (sql.tx/session-schema driver/*driver*)]
            (upload-test/with-upload-table!
              [table-a (upload-test/create-upload-table! :schema-name schema-name)]
              (upload-test/with-upload-table!
                [table-b (upload-test/create-upload-table! :schema-name schema-name)]
                (let [db-id       (mt/id)
                      append-csv! #(upload-test/update-csv-with-defaults!
                                    action
                                    :table-id (:id table-a)
                                    :user-id (mt/user->id :rasta))]
                  (doseq [[schema-perms          can-append? test-string]
                          [[:query-builder                 true  "Data permissions on schema should succeed"]
                           [:no                            false "No permissions on schema should fail"]
                           [{(:id table-a) :query-builder} true  "Data permissions on table should succeed"]
                           [{(:id table-b) :query-builder} false "Data permissions only on another table in the same schema should fail"]]]
                    (testing test-string
                      (mt/with-all-users-data-perms-graph! {db-id {:view-data :unrestricted
                                                                   :create-queries {(or schema-name "") schema-perms}}}
                        (if can-append?
                          (is (some? (append-csv!)))
                          (is (thrown-with-msg?
                               clojure.lang.ExceptionInfo
                               #"You don't have permissions to do that\."
                               (append-csv!))))))))))))))))

(deftest ^:mb/driver-tests update-csv-block-perms-test
  (mt/test-drivers (mt/normal-drivers-with-feature :uploads)
    (mt/dataset (mt/dataset-definition "advanced_permissions" [])
      (doseq [action [:metabase.upload/append :metabase.upload/replace]]
        (testing (format "We will block %s if the user has blocked data access to the database, even if they have native query editing"
                         action)
          (upload-test/with-upload-table!
            [table-a (upload-test/create-upload-table!)]
            (let [db-id       (mt/id)
                  append-csv! #(upload-test/update-csv-with-defaults!
                                action
                                :table-id (:id table-a)
                                :user-id (mt/user->id :rasta))]
              (testing "With blocked perms it should fail"
                (mt/with-all-users-data-perms-graph! {db-id {:view-data :blocked
                                                             :create-queries :no}}
                  (is (thrown-with-msg?
                       clojure.lang.ExceptionInfo
                       #"You don't have permissions to do that\."
                       (append-csv!))))))))))))

(deftest ^:mb/driver-tests get-database-can-upload-test
  (mt/test-drivers (mt/normal-drivers-with-feature :uploads :schemas)
    (mt/dataset (mt/dataset-definition "advanced_permissions" [])
      (testing "GET /api/database and GET /api/database/:id responses should include can_upload depending on unrestricted data access to the upload schema"
        (mt/with-model-cleanup [:model/Table]
          (let [schema-name (sql.tx/session-schema driver/*driver*)
                db-id       (mt/id)]
            (upload-test/with-upload-table! [table (upload-test/create-upload-table! :schema-name schema-name)]
              (mt/with-temp [:model/Table _ {:db_id db-id :schema "some_schema"}
                             :model/Table _ {:db_id db-id :schema schema-name}]
                (doseq [[schema-perms can-upload?] {:query-builder               true
                                                    :no                          false
                                                    {(:id table) :query-builder} false}]
                  (testing (format "can_upload should be %s if the user has %s access to the upload schema"
                                   can-upload? schema-perms)
                    (mt/with-all-users-data-perms-graph! {db-id {:view-data :unrestricted
                                                                 :create-queries {"some_schema" :query-builder
                                                                                  schema-name schema-perms}}}
                      (testing "GET /api/database"
                        (let [result (->> (mt/user-http-request :rasta :get 200 "database")
                                          :data
                                          (filter #(= (:id %) db-id))
                                          first)]
                          (is (= can-upload? (:can_upload result)))))
                      (testing "GET /api/database/:id"
                        (let [result (mt/user-http-request :rasta :get 200 (format "database/%d" db-id))]
                          (is (= can-upload? (:can_upload result))))))))))))))))

(defn- effective-table-perms
  "The `perm-types` values that the groups with `group-ids` give on `table-id`, keyed by unqualified perm type."
  [group-ids db-id table-id perm-types]
  (into {}
        (for [pt perm-types]
          [(keyword (name pt)) (get (data-perms/table-permissions-for-groups group-ids pt {table-id db-id}) table-id)])))

(deftest new-table-blocked-view-data-gets-no-query-or-download-perms-test
  (testing "When a newly-synced table falls back to :blocked view-data for All Users, its create-queries and
            download-results must not grant access (they should be :no, consistent with :blocked)"
    (mt/with-additional-premium-features #{:advanced-permissions}
      (mt/with-temp [:model/Database {db-id :id}     {}
                     :model/Table    {table-1 :id}   {:db_id db-id :schema "PUBLIC"}
                     :model/Table    {table-2 :id}   {:db_id db-id :schema "PUBLIC"}]
        (let [all-users (u/the-id (perms-group/all-users))
              perm      (fn [table-id perm-type]
                          (t2/select-one-fn :perm_value :model/DataPermissions
                                            :db_id db-id :group_id all-users
                                            :table_id table-id :perm_type perm-type))]
          ;; One table granted, one table blocked, in the same schema
          (data-perms/set-table-permissions! all-users :perms/view-data        {table-1 :unrestricted     table-2 :blocked})
          (data-perms/set-table-permissions! all-users :perms/create-queries   {table-1 :query-builder    table-2 :no})
          (data-perms/set-table-permissions! all-users :perms/download-results {table-1 :one-million-rows table-2 :no})
          (doseq [[desc schema] [["new table in the same (mixed) schema" "PUBLIC"]
                                 ["new table in a brand-new schema" "OTHER"]]]
            (testing desc
              (mt/with-model-cleanup [:model/Table]
                (let [[{new-table :id}] (table/create-tables! [{:db_id db-id :schema schema :name "new_table" :active true}])]
                  (is (= {:view-data :blocked :create-queries :no :download-results :no}
                         {:view-data        (perm new-table :perms/view-data)
                          :create-queries   (perm new-table :perms/create-queries)
                          :download-results (perm new-table :perms/download-results)})))))))))))

(deftest new-table-blocked-for-sandboxed-group-with-db-level-create-queries-test
  (testing "A sandboxed group whose create-queries is stored at the DB level (a state the graph API produces) gets
            :blocked view-data on a new table; its create-queries and download-results must not still grant access"
    (mt/with-premium-features #{:advanced-permissions :sandboxes}
      (mt/with-model-cleanup [:model/Sandbox :model/Table]
        (mt/with-temp [:model/PermissionsGroup {gid :id} {}
                       :model/Card             {cid :id} {:dataset_query (let [mp (mt/metadata-provider)]
                                                                           (lib/filter (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                                                                                       (lib/= (lib.metadata/field mp (mt/id :venues :category_id)) 50)))}]
          (mt/user-http-request
           :crowberto :put 200 "permissions/graph"
           (-> (data-perms.graph/api-graph)
               (assoc-in [:groups gid (mt/id)]
                         {:view-data      {"PUBLIC" (into {}
                                                          (for [table-id (t2/select-pks-set :model/Table :db_id (mt/id) :schema "PUBLIC" :active true)]
                                                            [table-id (if (= table-id (mt/id :venues)) :sandboxed :unrestricted)]))}
                          :create-queries :query-builder
                          :download       {:schemas :full}})
               (assoc :sandboxes [{:table_id (mt/id :venues) :group_id gid :card_id cid}])))
          (testing "the graph API stored create-queries as a single DB-level row"
            (is (= [{:table_id nil :perm_value :query-builder}]
                   (t2/select [:model/DataPermissions :table_id :perm_value]
                              :group_id gid :db_id (mt/id) :perm_type :perms/create-queries))))
          (let [[{new-table :id}] (table/create-tables! [{:db_id (mt/id) :schema "PUBLIC" :name "new_table" :active true}])]
            (is (= {:view-data :blocked :create-queries :no :download-results :no}
                   (effective-table-perms #{gid} (mt/id) new-table
                                          [:perms/view-data :perms/create-queries :perms/download-results])))
            (testing "existing tables keep the group's previous DB-level values"
              (doseq [table-id [(mt/id :venues) (mt/id :orders)]]
                (is (= {:create-queries :query-builder :download-results :one-million-rows}
                       (effective-table-perms #{gid} (mt/id) table-id
                                              [:perms/create-queries :perms/download-results])))))))))))

(deftest new-table-blocked-view-data-end-to-end-test
  (testing "After sync adds a table that All Users gets :blocked view-data on, a user in a dashboard-only group
            (view-data only, no queries, no downloads) must not be able to query or download it"
    (mt/with-premium-features #{:advanced-permissions}
      (mt/with-temp-copy-of-db
        (let [db-id     (mt/id)
              all-users (u/the-id (perms-group/all-users))
              tables    (t2/select-pks-set :model/Table :db_id db-id :active true)
              granted   #{(mt/id :venues) (mt/id :categories)}
              by-table  (fn [granted-v blocked-v]
                          (into {} (for [t tables] [t (if (granted t) granted-v blocked-v)])))]
          ;; All Users: two tables Can view / Query builder / Full download, the rest Blocked / No / No.
          (data-perms/set-table-permissions! all-users :perms/view-data        (by-table :unrestricted :blocked))
          (data-perms/set-table-permissions! all-users :perms/create-queries   (by-table :query-builder :no))
          (data-perms/set-table-permissions! all-users :perms/download-results (by-table :one-million-rows :no))
          ;; Make sync rediscover USERS as a brand-new table.
          (table/delete-tables! [(mt/id :users)])
          (sync/sync-database! db-id {:scan :schema})
          (let [new-table (t2/select-one-pk :model/Table :db_id db-id :name "USERS" :active true)
                query     {:database db-id :type :query :query {:source-table new-table}}]
            (is (some? new-table))
            (testing "All Users perms on the newly-synced table"
              (is (= {:view-data :blocked :create-queries :no :download-results :no}
                     (effective-table-perms #{all-users} db-id new-table
                                            [:perms/view-data :perms/create-queries :perms/download-results]))))
            (mt/with-user-in-groups [viewers {:name "Viewers"}
                                     user    [viewers]]
              (data-perms/set-table-permissions! viewers :perms/view-data
                                                 (into {} (for [t (t2/select-pks-set :model/Table :db_id db-id :active true)]
                                                            [t (if (= t new-table) :unrestricted :blocked)])))
              (data-perms/set-database-permission! viewers db-id :perms/create-queries :no)
              (data-perms/set-database-permission! viewers db-id :perms/download-results :no)
              (testing "POST /api/dataset is refused"
                (is (=? {:error_type "missing-required-permissions"}
                        (mt/user-http-request user :post 403 "dataset" query))))
              (testing "POST /api/dataset/csv is refused"
                (is (= 403 (:status (mt/user-http-request-full-response user :post "dataset/csv" {:query query})))))
              (testing "control: a table All Users has always had Blocked / No / No is refused the same way"
                (let [control {:database db-id :type :query :query {:source-table (mt/id :checkins)}}]
                  (is (=? {:error_type "missing-required-permissions"}
                          (mt/user-http-request user :post 403 "dataset" control)))
                  (is (= 403 (:status (mt/user-http-request-full-response user :post "dataset/csv" {:query control})))))))))))))

(defn- insert-managed-databases!
  "Inserts a Database with a Table for each of `managed?`, with one readable and one internal setting, gives All Users
  nothing on them, and gives the group with `group-id` query access to all of them and management of those whose
  `managed?` is true, and returns their ids."
  [group-id managed?]
  (vec (for [manage? managed?]
         (let [db-id (first (t2/insert-returning-pks! :model/Database
                                                      [(merge (mt/with-temp-defaults :model/Database)
                                                              {:engine   :h2
                                                               :details  {:db "mem:statement-count-test"}
                                                               :settings {:unaggregated-query-row-limit 5
                                                                          :auto-cruft-tables            ["x"]}})]))]
           (t2/insert! :model/Table (merge (mt/with-temp-defaults :model/Table) {:db_id db-id :active true}))
           (data-perms/set-database-permission! (perms-group/all-users) db-id :perms/view-data :blocked)
           (data-perms/set-database-permission! (perms-group/all-users) db-id :perms/create-queries :no)
           (data-perms/set-database-permission! group-id db-id :perms/view-data :unrestricted)
           (data-perms/set-database-permission! group-id db-id :perms/create-queries :query-builder)
           (data-perms/set-database-permission! group-id db-id :perms/manage-database (if manage? :yes :no))
           db-id))))

(deftest database-list-encodes-each-database-as-alone-test
  (testing "GET /api/database shows details and settings of each Database as GET /api/database/:id does"
    (mt/with-premium-features #{:advanced-permissions}
      (mt/with-temp [:model/PermissionsGroup           {group-id :id} {}
                     :model/PermissionsGroupMembership _              {:group_id group-id :user_id (mt/user->id :rasta)}]
        (mt/with-model-cleanup [:model/Database]
          (let [db-ids (insert-managed-databases! group-id [true false false])
                listed (into {}
                             (keep (fn [db] (when (some #{(:id db)} db-ids) [(:id db) db])))
                             (:data (mt/user-http-request :rasta :get 200 "database")))
                shown  (fn [db] [(contains? db :details) (set (keys (:settings db)))])]
            (is (= [[true #{:unaggregated-query-row-limit}]
                    [false #{:unaggregated-query-row-limit}]
                    [false #{:unaggregated-query-row-limit}]]
                   (map (comp shown listed) db-ids)))
            (doseq [db-id db-ids]
              (is (= (shown (listed db-id))
                     (shown (mt/user-http-request :rasta :get 200 (format "database/%d" db-id))))))
            (testing "and GET /api/table shows each Table's Database the same way"
              (let [table-dbs (into {}
                                    (keep (fn [table] (when (some #{(:db_id table)} db-ids) [(:db_id table) (:db table)])))
                                    (mt/user-http-request :rasta :get 200 "table"))]
                (is (= (map (comp shown listed) db-ids)
                       (map (comp shown table-dbs) db-ids)))))))))))

(defn- request-statement-count
  "The number of statements the request `args` of rasta costs."
  [& args]
  (t2/with-call-count [call-count]
    (apply mt/user-http-request :rasta args)
    (call-count)))

(deftest ^:synchronized database-encoding-statement-count-test
  (testing "GET /api/database and GET /api/table cost as many statements for 6 Databases with settings as for 2"
    (mt/with-premium-features #{:advanced-permissions}
      (mt/with-temp [:model/PermissionsGroup           {group-id :id} {}
                     :model/PermissionsGroupMembership _              {:group_id group-id :user_id (mt/user->id :rasta)}]
        (mt/with-model-cleanup [:model/Database]
          (doseq [path ["database" "database?include=tables" "table"]]
            (testing path
              (insert-managed-databases! group-id [true false])
              (mt/user-http-request :rasta :get 200 path)
              (let [small (request-statement-count :get 200 path)]
                (insert-managed-databases! group-id [true false true false])
                (is (= small (request-statement-count :get 200 path)))))))))))

(deftest schemas-with-editable-data-model-test
  (testing "filter-schema-by-data-model-perms keeps the schemas whose Table metadata the user manages, in a fixed number of statements"
    (mt/with-premium-features #{:advanced-permissions}
      (mt/with-temp [:model/PermissionsGroup           {group-id :id} {}
                     :model/PermissionsGroupMembership _              {:group_id group-id :user_id (mt/user->id :rasta)}
                     :model/Database                   {db-id :id}    {}
                     :model/Table                      {t-a :id}      {:db_id db-id :schema "A"}
                     :model/Table                      {t-b :id}      {:db_id db-id :schema "B"}
                     :model/Table                      {t-c :id}      {:db_id db-id :schema nil}]
        (data-perms/set-database-permission! (perms-group/all-users) db-id :perms/manage-table-metadata :no)
        (data-perms/set-table-permissions! group-id :perms/manage-table-metadata {t-a :yes t-b :no t-c :yes})
        (mt/with-current-user (mt/user->id :rasta)
          (let [schemas  (for [schema ["A" "B" nil ""]] {:db_id db-id :schema schema})
                per-row  (filter #(advanced-permissions.common/current-user-can-manage-schema-metadata? db-id (:schema %))
                                 schemas)
                filtered (t2/with-call-count [call-count]
                           [(doall (advanced-permissions.common/filter-schema-by-data-model-perms schemas)) (call-count)])
                bigger   (t2/with-call-count [call-count]
                           (doall (advanced-permissions.common/filter-schema-by-data-model-perms
                                   (concat schemas (for [i (range 6)] {:db_id db-id :schema (str "X" i)}))))
                           (call-count))]
            (is (= ["A" nil ""] (map :schema per-row)))
            (is (= per-row (first filtered)))
            (is (= (second filtered) bigger))))))))

(ns metabase-enterprise.data-apps.group-access-warnings-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.data-apps.group-access :as group-access]
   [metabase-enterprise.data-apps.test-util :as data-apps.tu]
   [metabase-enterprise.dependencies.test-util :as deps.test]
   [metabase.collections.models.collection.root :as collection.root]
   [metabase.events.test-util :as events.tu]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.permissions-rest.data-permissions.graph :as data-perms.graph]
   [metabase.permissions.core :as perms]
   [metabase.permissions.models.permissions-group-membership :as perms-group-membership]
   [metabase.test :as mt]
   [metabase.warehouse-schema.models.table-user-settings :as table-user-settings]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- do-with-app-reading!
  "Call `f` with a data app whose resource collection holds a venues question that the dependency graph says reads
  `table-ids`."
  [table-ids f]
  (data-apps.tu/with-published-tables! [(mt/id :venues)]
    (mt/with-temp [:model/Collection {app-coll-id :id} {:namespace :data-apps}
                   :model/DataApp app {:resource_collection_id app-coll-id}
                   :model/Card card {:collection_id (:resource_collection_id app) :dataset_query (data-apps.tu/venues-query)}]
      (mt/with-model-cleanup [:model/Dependency]
        (when (seq table-ids)
          (t2/insert! :model/Dependency
                      (for [table-id table-ids]
                        {:from_entity_type :card :from_entity_id (:id card)
                         :to_entity_type :table :to_entity_id table-id})))
        (f app)))))

(defmacro ^{:private true :clj-kondo/lint-as 'clojure.core/let} with-app-reading!
  "Bind `app-sym` to a data app whose resource collection reads `table-ids`, and run `body`."
  [[app-sym table-ids] & body]
  `(do-with-app-reading! ~table-ids (fn [~app-sym] ~@body)))

(defn- do-with-implicit-action!
  "Call `f` with an implicit action of no model that deletes from the Table with `table-id`, in the collection with
  `collection-id`."
  [collection-id table-id f]
  (mt/with-temp [:model/Action         {action-id :id} {:type :implicit :name "Delete" :collection_id collection-id}
                 :model/ImplicitAction _               {:action_id action-id :kind "row/delete" :table_id table-id}]
    (f)))

(deftest group-permission-warnings-walk-the-dependency-graph-test
  (testing "the warnings list the tables a question reads, the tables only a Library metric it aggregates reads, and the
            table an implicit action writes"
    (mt/with-premium-features #{:data-apps :advanced-permissions :dependencies}
      (mt/with-no-data-perms-for-all-users!
        (mt/with-model-cleanup [:model/Dependency :model/DependencyStatus]
          (data-apps.tu/with-published-tables! [(mt/id :orders) (mt/id :venues) (mt/id :checkins)]
            (data-apps.tu/do-with-library!
             (fn [{:keys [metrics-id]}]
               (let [mp (mt/metadata-provider)]
                 (mt/with-temp [:model/Card {metric-id :id} {:name          "Venue categories"
                                                             :type          :metric
                                                             :collection_id metrics-id
                                                             :dataset_query (let [venues (lib/query mp (lib.metadata/table mp (mt/id :venues)))]
                                                                              ;; CATEGORIES is reached only through this metric
                                                                              (lib/aggregate venues (lib/distinct (some #(when (= (mt/id :categories :name) (:id %)) %)
                                                                                                                        (lib/visible-columns venues)))))}
                                :model/Collection {app-coll-id :id} {:namespace :data-apps}
                                :model/DataApp {collection-id :resource_collection_id :as app}
                                {:resource_collection_id app-coll-id}
                                :model/Card _ {:collection_id collection-id
                                               :dataset_query (lib/query mp (lib.metadata/table mp (mt/id :orders)))}
                                :model/PermissionsGroup group {}]
                   (let [mp (mt/metadata-provider)]
                     (mt/with-temp [:model/Card _ {:collection_id collection-id
                                                   :dataset_query (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                                                                      (lib/aggregate (lib.metadata/metric mp metric-id)))}]
                       (do-with-implicit-action!
                        collection-id (mt/id :checkins)
                        (fn []
                          (deps.test/synchronously-run-dependency-job!)
                          (perms/set-database-permission! (:id group) (mt/id) :perms/view-data :blocked)
                          (group-access/add-groups! app [(:id group)])
                          (is (=? [{:group_id       (:id group)
                                    :missing_tables [{:id (mt/id :categories)} {:id (mt/id :checkins)}
                                                     {:id (mt/id :orders)} {:id (mt/id :venues)}]}]
                                  (group-access/permission-warnings app)))))))))))))))))

(deftest group-permission-warnings-exclude-inactive-tables-test
  (mt/with-premium-features #{:data-apps :advanced-permissions}
    (mt/with-no-data-perms-for-all-users!
      (with-app-reading! [app [(mt/id :venues) (mt/id :orders) (mt/id :categories)]]
        (mt/with-temp [:model/PermissionsGroup group {}]
          (perms/set-database-permission! (:id group) (mt/id) :perms/view-data :blocked)
          (group-access/add-groups! app [(:id group)])
          (mt/with-temp-vals-in-db :model/Table (mt/id :venues) {:active false}
            (mt/with-temp-vals-in-db :model/Table (mt/id :orders) {:data_layer :hidden}
              ;; exclude inactive tables, but keep active visible and hidden tables.
              ;; permissions editor also follow this filtering.
              (is (=? [{:group_id (:id group)
                        :missing_tables [{:id (mt/id :categories)} {:id (mt/id :orders)}]}]
                      (group-access/permission-warnings app))))))))))

(deftest group-permission-warnings-ignore-apps-with-only-inactive-tables-test
  (mt/with-premium-features #{:data-apps :advanced-permissions}
    (mt/with-no-data-perms-for-all-users!
      (with-app-reading! [app [(mt/id :venues)]]
        (mt/with-temp [:model/PermissionsGroup group {}]
          (perms/set-database-permission! (:id group) (mt/id) :perms/view-data :blocked)
          (group-access/add-groups! app [(:id group)])
        ; if data apps only references inactive tables, there will be no access warnings
          (mt/with-temp-vals-in-db :model/Table (mt/id :venues) {:active false}
            (is (= [] (group-access/permission-warnings app)))))))))

(deftest group-permission-warnings-ignore-groups-without-access-test
  (mt/with-premium-features #{:data-apps :advanced-permissions :sandboxes}
    (mt/with-no-data-perms-for-all-users!
      (with-app-reading! [app [(mt/id :venues) (mt/id :orders)]]
        (mt/with-temp [:model/PermissionsGroup group {}]
          (perms/set-database-permission! (:id group) (mt/id) :perms/view-data :blocked)
          (is (= [] (mt/user-http-request :crowberto :get 200 (data-apps.tu/app-url app "group-permission-warnings")))))))))

(deftest group-permission-warnings-include-inherited-access-test
  (mt/with-premium-features #{:data-apps :advanced-permissions :sandboxes}
    (mt/with-no-data-perms-for-all-users!
      (with-app-reading! [app [(mt/id :venues) (mt/id :orders)]]
        (mt/with-temp [:model/PermissionsGroup group {}]
          (perms/set-database-permission! (:id group) (mt/id) :perms/view-data :blocked)
          (group-access/add-groups! app [(:id group)])
          (perms/set-table-permission! (perms/all-users-group) (mt/id :venues) :perms/view-data :unrestricted)
          (is (=? [{:group_id (:id group)
                    :missing_tables [{:id (mt/id :orders) :name "Orders" :database_id (mt/id)}]}]
                  (mt/user-http-request :crowberto :get 200 (data-apps.tu/app-url app "group-permission-warnings")))))))))

(deftest group-permission-warnings-preserve-permissions-test
  (mt/with-premium-features #{:data-apps :advanced-permissions :sandboxes}
    (mt/with-no-data-perms-for-all-users!
      (with-app-reading! [app [(mt/id :venues) (mt/id :orders)]]
        (mt/with-temp [:model/PermissionsGroup group {}]
          (perms/set-database-permission! (:id group) (mt/id) :perms/view-data :blocked)
          (group-access/add-groups! app [(:id group)])
          (let [before (t2/select :model/DataPermissions)]
            (mt/user-http-request :crowberto :get 200 (data-apps.tu/app-url app "group-permission-warnings"))
            (is (= before (t2/select :model/DataPermissions)))))))))

(deftest group-permission-warnings-include-direct-access-test
  (mt/with-premium-features #{:data-apps :advanced-permissions :sandboxes}
    (mt/with-no-data-perms-for-all-users!
      (with-app-reading! [app [(mt/id :venues) (mt/id :orders)]]
        (mt/with-temp [:model/PermissionsGroup group {}]
          (group-access/add-groups! app [(:id group)])
          (perms/set-database-permission! (:id group) (mt/id) :perms/view-data :blocked)
          (perms/set-table-permission! (:id group) (mt/id :venues) :perms/view-data :unrestricted)
          (perms/set-table-permission! (:id group) (mt/id :orders) :perms/view-data :unrestricted)
          (is (= [] (mt/user-http-request :crowberto :get 200 (data-apps.tu/app-url app "group-permission-warnings")))))))))

(deftest group-permission-warnings-include-sandbox-access-test
  (mt/with-premium-features #{:data-apps :advanced-permissions :sandboxes}
    (mt/with-no-data-perms-for-all-users!
      (with-app-reading! [app [(mt/id :venues) (mt/id :orders)]]
        (mt/with-temp [:model/PermissionsGroup group {}]
          (group-access/add-groups! app [(:id group)])
          (mt/user-http-request :crowberto :put 200 "permissions/graph"
                                (-> (data-perms.graph/api-graph)
                                    (assoc-in [:groups (:id group) (mt/id) :view-data]
                                              {"PUBLIC" {(mt/id :venues) :unrestricted
                                                         (mt/id :orders) :sandboxed}})
                                    (assoc :sandboxes [{:group_id (:id group) :table_id (mt/id :orders)}])))
          (is (= [] (mt/user-http-request :crowberto :get 200 (data-apps.tu/app-url app "group-permission-warnings"))))
          (mt/user-http-request :crowberto :put 200 "permissions/graph"
                                (assoc-in (data-perms.graph/api-graph)
                                          [:groups (:id group) (mt/id) :view-data "PUBLIC" (mt/id :orders)]
                                          :blocked))
          (is (=? [{:group_id (:id group) :missing_tables [{:id (mt/id :orders)}]}]
                  (mt/user-http-request :crowberto :get 200 (data-apps.tu/app-url app "group-permission-warnings")))))))))

(deftest group-permission-warnings-require-admin-test
  (mt/with-premium-features #{:data-apps :advanced-permissions :sandboxes}
    (mt/with-no-data-perms-for-all-users!
      (with-app-reading! [app [(mt/id :venues) (mt/id :orders)]]
        (mt/with-temp [:model/PermissionsGroup group {}]
          (group-access/add-groups! app [(:id group)])
          (mt/user-http-request :rasta :get 403 (data-apps.tu/app-url app "group-permission-warnings")))))))

(deftest group-permission-warnings-without-dependencies-test
  (mt/with-premium-features #{:data-apps :advanced-permissions :sandboxes}
    (mt/with-no-data-perms-for-all-users!
      (with-app-reading! [app []]
        (mt/with-temp [:model/PermissionsGroup group {}]
          (group-access/add-groups! app [(:id group)])
          (is (= [] (mt/user-http-request :crowberto :get 200 (data-apps.tu/app-url app "group-permission-warnings")))))))))

(deftest group-permission-warnings-missing-app-test
  (mt/with-premium-features #{:data-apps}
    (mt/user-http-request :crowberto :get 404 "ee/apps/missing/group-permission-warnings")))

(deftest group-permission-warnings-use-group-access-not-memberships-test
  (mt/with-premium-features #{:data-apps :advanced-permissions}
    (mt/with-no-data-perms-for-all-users!
      (with-app-reading! [app [(mt/id :venues)]]
        (mt/with-temp [:model/PermissionsGroup group {}
                       :model/PermissionsGroup other-group {}]
          (perms/set-database-permission! (:id group) (mt/id) :perms/view-data :blocked)
          (perms/set-database-permission! (:id other-group) (mt/id) :perms/view-data :unrestricted)
          (group-access/add-groups! app [(:id group)])
          (perms-group-membership/add-users-to-groups! [{:user (mt/user->id :rasta) :group (:id group)}])
          (perms-group-membership/add-users-to-groups! [{:user (mt/user->id :rasta) :group (:id other-group)}])
          (is (=? [{:group_id (:id group) :missing_tables [{:id (mt/id :venues)}]}]
                  (group-access/permission-warnings app))))))))

(deftest group-permission-warnings-include-impersonated-access-test
  (mt/with-premium-features #{:data-apps :advanced-permissions}
    (mt/with-no-data-perms-for-all-users!
      (with-app-reading! [app [(mt/id :venues)]]
        (mt/with-temp [:model/PermissionsGroup group {}]
          (group-access/add-groups! app [(:id group)])
          (mt/user-http-request :crowberto :put 200 "permissions/graph"
                                (-> (data-perms.graph/api-graph)
                                    (assoc-in [:groups (:id group) (mt/id) :view-data] :impersonated)
                                    (assoc :impersonations [{:group_id (:id group) :db_id (mt/id)
                                                             :attribute "role"}])))
          (is (= [] (mt/user-http-request :crowberto :get 200 (data-apps.tu/app-url app "group-permission-warnings"))))
          (mt/user-http-request :crowberto :put 200 "permissions/graph"
                                (assoc-in (data-perms.graph/api-graph)
                                          [:groups (:id group) (mt/id) :view-data]
                                          :blocked))
          (is (=? [{:group_id (:id group) :missing_tables [{:id (mt/id :venues)}]}]
                  (mt/user-http-request :crowberto :get 200 (data-apps.tu/app-url app "group-permission-warnings")))))))))

(deftest group-permission-warning-lookups-are-batched-test
  (mt/with-no-data-perms-for-all-users!
    (with-app-reading! [app [(mt/id :venues) (mt/id :orders)]]
      (mt/with-temp [:model/PermissionsGroup finches {}
                     :model/PermissionsGroup owls {}]
        (group-access/add-groups! app [(:id finches)])
        (group-access/permission-warnings app)
        (let [query-count #(t2/with-call-count [calls]
                             (group-access/permission-warnings app)
                             (calls))
              one-group-count (query-count)]
          (group-access/add-groups! app [(:id owls)])
          (is (= one-group-count (query-count))))))))

(deftest group-permission-warnings-require-feature-test
  (with-app-reading! [app [(mt/id :venues)]]
    (mt/with-temp [:model/PermissionsGroup group {}]
      (group-access/add-groups! app [(:id group)])
      (mt/with-premium-features #{}
        (mt/user-http-request :crowberto :get 402 (data-apps.tu/app-url app "group-permission-warnings"))
        (mt/user-http-request :rasta :get 402 (data-apps.tu/app-url app "group-permission-warnings"))))))

(deftest group-permission-warning-lookups-exclude-unrelated-permissions-test
  (mt/with-temp [:model/Database other-db {}
                 :model/PermissionsGroup finches {}
                 :model/PermissionsGroup owls {}
                 :model/PermissionsGroup sparrows {}]
    (t2/delete! :model/DataPermissions :group_id [:in [(:id finches) (:id owls) (:id sparrows)]])
    (let [table-permission {:group_id (:id finches) :db_id (mt/id) :table_id (mt/id :venues)
                            :perm_type :perms/view-data :perm_value :unrestricted}
          database-permission {:group_id (:id owls) :db_id (mt/id) :table_id nil
                               :perm_type :perms/view-data :perm_value :unrestricted}]
      (t2/insert! :model/DataPermissions
                  [table-permission
                   database-permission
                   (assoc table-permission :table_id (mt/id :orders))
                   (assoc table-permission :perm_type :perms/create-queries :perm_value :query-builder)
                   (assoc database-permission :group_id (:id sparrows))
                   (assoc database-permission :db_id (:id other-db))])
      (let [access (#'group-access/group-table-access
                    #{(:id finches) (:id owls)}
                    [{:id (mt/id :venues) :database_id (mt/id)}])
            permission-rows (mapcat val (:permissions access))]
        ;; exclude loading permission rows that the data access warning check does not need
        (is (= #{table-permission database-permission}
               (into #{} (map #(select-keys % (keys table-permission))) permission-rows)))))))

(deftest group-permission-warnings-preserve-table-details-test
  (mt/with-premium-features #{:data-apps :advanced-permissions}
    (mt/with-no-data-perms-for-all-users!
      (mt/with-temp [:model/Database aviary {:name "Aviary"}
                     :model/Database zoo {:name "Zoo"}
                     :model/Table finches {:db_id (:id aviary) :name "finches" :display_name "Zebra" :schema "PUBLIC"}
                     :model/Table owls {:db_id (:id aviary) :name "owls" :display_name "Owls" :schema "PUBLIC"}
                     :model/Table albatrosses {:db_id (:id zoo) :name "albatrosses"
                                               :display_name "Albatrosses" :schema nil}
                     :model/PermissionsGroup group {}]
        (table-user-settings/upsert-table-user-settings! finches {:display_name "Finches"})
        (with-app-reading! [app [(:id albatrosses) (:id owls) (:id finches)]]
          (doseq [group-id [(:id (perms/all-users-group)) (:id group)]
                  database-id [(:id aviary) (:id zoo)]]
            (perms/set-database-permission! group-id database-id :perms/view-data :blocked))
          (group-access/add-groups! app [(:id group)])
          (is (= [{:group_id (:id group)
                   :missing_tables [{:id (:id finches) :name "Finches" :schema "PUBLIC"
                                     :database_id (:id aviary) :database_name "Aviary"}
                                    {:id (:id owls) :name "Owls" :schema "PUBLIC"
                                     :database_id (:id aviary) :database_name "Aviary"}
                                    {:id (:id albatrosses) :name "Albatrosses" :schema nil
                                     :database_id (:id zoo) :database_name "Zoo"}]
                   :missing_actions []}]
                 (mt/user-http-request :crowberto :get 200 (data-apps.tu/app-url app "group-permission-warnings")))))))))

(deftest tenant-group-warnings-do-not-inherit-internal-access-test
  (mt/with-premium-features #{:data-apps :tenants :advanced-permissions}
    (mt/with-no-data-perms-for-all-users!
      (mt/with-perm-for-group-and-table! (perms/all-external-users-group) (mt/id :venues) :perms/view-data :blocked
        (with-app-reading! [app [(mt/id :venues)]]
          (mt/with-temp [:model/PermissionsGroup group {:is_tenant_group true}]
            (perms/set-database-permission! (:id group) (mt/id) :perms/view-data :blocked)
            (perms/set-table-permission! (perms/all-users-group) (mt/id :venues) :perms/view-data :unrestricted)
            (group-access/add-groups! app [(:id group)])
            (is (=? [{:group_id (:id group) :missing_tables [{:id (mt/id :venues)}]}]
                    (mt/user-http-request :crowberto :get 200 (data-apps.tu/app-url app "group-permission-warnings"))))
            (mt/with-perm-for-group-and-table! (perms/all-external-users-group) (mt/id :venues) :perms/view-data :unrestricted
              (is (= [] (group-access/permission-warnings app))))
            (perms/set-table-permission! group (mt/id :venues) :perms/view-data :unrestricted)
            (is (= [] (group-access/permission-warnings app)))))))))

(deftest group-permission-warnings-list-opted-in-actions-test
  (mt/with-premium-features #{:data-apps :advanced-permissions}
    (mt/with-no-data-perms-for-all-users!
      (with-app-reading! [app []]
        (mt/with-temp [:model/PermissionsGroup group {}
                       :model/Collection {collection-id :id} {:name "Shop actions" :namespace :data-actions}
                       :model/Action {action-id :id action-eid :entity_id} {:type :implicit :name "Refund" :collection_id collection-id}
                       :model/Action {archived-id :id} {:type :implicit :name "Old" :collection_id collection-id :archived true}
                       :model/DataAppAction _ {:data_app_id (:id app) :action_id action-id}
                       :model/DataAppAction _ {:data_app_id (:id app) :action_id archived-id}]
          (group-access/add-groups! app [(:id group)])
          (let [warnings #(mt/user-http-request :crowberto :get 200 (data-apps.tu/app-url app "group-permission-warnings"))]
            (testing "a group that can't read the collection of an unarchived action the app opts in to can't run it"
              (is (= [{:group_id        (:id group)
                       :missing_tables  []
                       :missing_actions [{:id              action-id
                                          :entity_id       action-eid
                                          :name            "Refund"
                                          :type            "implicit"
                                          :collection_id   collection-id
                                          :collection_name "Shop actions"}]}]
                     (warnings))))
            (testing "read access to the collection clears the warning, as the group's own or that of All Users"
              (doseq [reader [group (perms/all-users-group)]]
                (perms/grant-collection-read-permissions! reader collection-id)
                (is (= [] (warnings)))
                (perms/revoke-collection-permissions! reader collection-id)
                (is (= 1 (count (warnings))))))))))))

(deftest tenant-group-permission-warnings-list-opted-in-actions-test
  (mt/with-premium-features #{:data-apps :tenants :advanced-permissions}
    (mt/with-no-data-perms-for-all-users!
      (with-app-reading! [app []]
        (mt/with-temp [:model/PermissionsGroup group {:is_tenant_group true}
                       :model/Collection {collection-id :id} {:name "Shop actions" :namespace :data-actions}
                       :model/Action {action-id :id} {:type :implicit :name "Refund" :collection_id collection-id}
                       :model/DataAppAction _ {:data_app_id (:id app) :action_id action-id}]
          (group-access/add-groups! app [(:id group)])
          (testing "a tenant group that can't read the collection of an action the app opts in to can't run it"
            (is (=? [{:group_id (:id group) :missing_actions [{:id action-id}]}]
                    (group-access/permission-warnings app))))
          (testing "read access to the collection clears the warning, as the tenant group's own or that of All tenant users"
            (doseq [reader [group (perms/all-external-users-group)]]
              (perms/grant-collection-read-permissions! reader collection-id)
              (is (= [] (group-access/permission-warnings app)))
              (perms/revoke-collection-permissions! reader collection-id)
              (is (= 1 (count (group-access/permission-warnings app)))))))))))

(deftest group-permission-warnings-list-actions-in-root-test
  (mt/with-premium-features #{:data-apps :advanced-permissions}
    (mt/with-no-data-perms-for-all-users!
      (with-app-reading! [app []]
        (let [root (assoc collection.root/root-collection :namespace :data-actions)]
          (mt/with-temp [:model/PermissionsGroup group {}
                         :model/Action {action-id :id action-eid :entity_id} {:type :implicit :name "Refund"}
                         :model/DataAppAction _ {:data_app_id (:id app) :action_id action-id}]
            (mt/with-model-cleanup [:model/Permissions]
              (perms/revoke-collection-permissions! (perms/all-users-group) root)
              (group-access/add-groups! app [(:id group)])
              (is (= [{:id action-id :entity_id action-eid :name "Refund" :type :implicit
                       :collection_id nil :collection_name nil}]
                     (:missing_actions (first (group-access/permission-warnings app)))))
              (perms/grant-collection-read-permissions! group root)
              (is (= [] (group-access/permission-warnings app))))))))))

(deftest group-permission-warnings-include-tables-of-opted-in-actions-test
  (mt/with-premium-features #{:data-apps :advanced-permissions :dependencies}
    (mt/with-no-data-perms-for-all-users!
      (mt/with-model-cleanup [:model/Dependency :model/DependencyStatus]
        (with-app-reading! [app []]
          (mt/with-temp [:model/PermissionsGroup group {}
                         :model/Action {action-id :id} {:type :implicit :name "Delete"}
                         :model/ImplicitAction _ {:action_id action-id :kind "row/delete" :table_id (mt/id :checkins)}
                         :model/DataAppAction _ {:data_app_id (:id app) :action_id action-id}]
            (deps.test/synchronously-run-dependency-job!)
            (perms/set-database-permission! (:id group) (mt/id) :perms/view-data :blocked)
            (group-access/add-groups! app [(:id group)])
            (is (=? [{:group_id (:id group) :missing_tables [{:id (mt/id :checkins)} {:id (mt/id :venues)}]}]
                    (group-access/permission-warnings app)))))))))

(deftest opted-in-action-warning-lookups-are-batched-test
  (with-app-reading! [app []]
    (mt/with-temp [:model/PermissionsGroup group {}]
      (group-access/add-groups! app [(:id group)])
      (let [statements (fn [n]
                         (mt/with-temp [:model/Collection {a :id} {:namespace :data-actions}
                                        :model/Collection {b :id} {:namespace :data-actions}]
                           (let [action-ids (t2/insert-returning-pks! :model/Action
                                                                      (for [i (range n)]
                                                                        {:type :implicit :name (str "Action " i)
                                                                         :collection_id (if (even? i) a b)}))]
                             (try
                               (t2/insert! :model/DataAppAction
                                           (for [id action-ids] {:data_app_id (:id app) :action_id id}))
                               (is (= n (count (:missing_actions (first (group-access/permission-warnings app))))))
                               (events.tu/statement-count! #(group-access/permission-warnings app))
                               (finally
                                 (t2/delete! :model/Action :id [:in action-ids]))))))]
        (is (= (statements 2) (statements 6)))))))

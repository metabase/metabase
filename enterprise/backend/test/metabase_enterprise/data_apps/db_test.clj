(ns metabase-enterprise.data-apps.db-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.data-apps.db :as data-apps.db]
   [metabase-enterprise.data-apps.models.data-app-allowed-action :as allowed-action]
   [metabase.actions.core :as actions]
   [metabase.permissions.core :as perms]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(deftest warning-queries-with-empty-ids-test
  (mt/with-temp [:model/PermissionsGroup group {}]
    (doseq [[group-ids database-ids table-ids] [[[] [1] [1]] [[(:id group)] [] [1]] [[(:id group)] [1] []]]]
      (testing (str "empty warning IDs " [group-ids database-ids table-ids])
        (t2/with-call-count [calls]
          (is (= [] (data-apps.db/permissions-for-warnings group-ids database-ids table-ids)))
          (is (zero? (calls))))))))

(deftest ^:synchronized warning-permissions-over-partitions-test
  (let [group-ids [(:id (perms/all-users-group))]
        table-ids [(mt/id :venues) (mt/id :checkins) (mt/id :users) (mt/id :categories) (mt/id :orders)]
        rows      #(frequencies (map (juxt :group_id :db_id :perm_type :table_id :perm_value) %))]
    (testing "the database-wide rows once, from partitions of the tables"
      (is (= (rows (data-apps.db/permissions-for-warnings group-ids [(mt/id)] table-ids))
             (rows (mt/with-partition-size 2
                     (data-apps.db/permissions-for-warnings group-ids [(mt/id)] table-ids))))))))

(deftest allowed-action-reads-over-partitions-test
  (mt/with-temp [:model/DataApp {app-1 :id}           {}
                 :model/DataApp {app-2 :id}           {}
                 :model/DataApp {app-3 :id}           {}
                 :model/Action  {http :entity_id}     {:type :http_action :name "partitionedA"}
                 :model/Action  {provider :entity_id} {:type :http_action_provider :name "partitionedB"}
                 :model/Action  {implicit :entity_id} {:type :implicit}
                 :model/Action  {archived :entity_id} {:type :http_action :name "partitionedC" :archived true}]
    (allowed-action/create-data-app-allowed-actions! (for [app-id [app-1 app-2 app-3], id [http provider]]
                                                       {:data_app_id app-id :action_entity_id id}))
    (let [reads {:rows #(set (map (juxt :data_app_id :action_entity_id)
                                  (data-apps.db/allowed-actions-by-data-app-ids [app-1 app-2 app-3])))
                 :live #(into #{} (map :entity_id)
                              (actions/unarchived-http-actions [http implicit provider archived "unknownAction00000001"]))}]
      (is (= #{http provider} ((:live reads))))
      (doseq [[k read] reads]
        (testing k
          (is (= (read) (mt/with-partition-size 2 (read)))))))))

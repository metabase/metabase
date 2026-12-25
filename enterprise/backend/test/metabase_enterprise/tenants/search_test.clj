(ns metabase-enterprise.tenants.search-test
  (:require
   [clojure.test :refer :all]
   [metabase.collections.models.collection :as collection]
   [metabase.lib.core :as lib]
   [metabase.permissions.core :as perms]
   [metabase.queries.models.card :as card]
   [metabase.search.appdb.core :as search.engines.appdb]
   [metabase.search.engine :as search.engine]
   [metabase.search.ingestion :as search.ingestion]
   [metabase.search.test-util :as search.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.users.models.user :as user]
   [toucan2.core :as t2]))

(comment
  ;; We need this to ensure the engine hierarchy is registered
  search.engines.appdb/keep-me)

(use-fixtures :once (fixtures/initialize :db))
(use-fixtures :each (fn [thunk] (binding [search.ingestion/*force-sync* true]
                                  (search.tu/with-appdb-search-if-available-otherwise-legacy (thunk)))))

(deftest dedicated-tenant-collection-dataset-search-test
  (testing "Search returns datasets (models) from dedicated tenant collections"
    (mt/with-premium-features #{:tenants}
      (mt/with-temporary-setting-values [use-tenants true]
        (mt/with-temp [:model/Tenant {tenant-collection-id :tenant_collection_id} {:name "Test Tenant" :slug "test-tenant"}]
          (mt/with-model-cleanup [:model/Card]
            (let [[{model-name :name}] (card/create-cards! [{:name                   "Dedicated Tenant Model"
                                                             :type                   :model
                                                             :collection_id          tenant-collection-id
                                                             :creator_id             (mt/user->id :rasta)
                                                             :database_id            (mt/id)
                                                             :display                :table
                                                             :visualization_settings {}
                                                             :dataset_query          (lib/native-query (mt/metadata-provider) "SELECT 1")}])]
              (t2/select-one :model/Collection :id tenant-collection-id)
              (let [results (->> (mt/user-http-request :crowberto :get 200 "search" :q "Dedicated Tenant Model")
                                 :data
                                 (filter #(= (:model %) "dataset"))
                                 first)]
                (testing "datasets in dedicated tenant collections are returned"
                  (is (=? {:name model-name} results)))))))))))

(deftest archived-tenant-collection-search-test
  (mt/with-premium-features #{:tenants}
    (mt/with-temporary-setting-values [use-tenants true]
      (mt/with-temp [:model/Tenant {tenant-id :id, tenant-collection-id :tenant_collection_id} {}
                     :model/User {tenant-user-id :id} {:tenant_id tenant-id}
                     :model/Collection {shared-id :id} {:namespace collection/shared-tenant-ns}]
        (perms/revoke-collection-permissions! (perms/all-users-group) shared-id)
        (perms/grant-collection-readwrite-permissions! (perms/all-users-group) shared-id)
        (doseq [[location collection-id user] [[:tenant tenant-collection-id tenant-user-id]
                                               [:shared-tenant shared-id :rasta]]]
          (testing (name location)
            (let [search-term (mt/random-name)]
              (mt/with-temp [:model/Card {card-id :id} {:name search-term, :collection_id collection-id}]
                (mt/user-http-request :crowberto :put 200 (str "card/" card-id) {:archived true})
                (doseq [engine (filter search.engine/supported-engine?
                                       [:search.engine/in-place :search.engine/appdb])]
                  (testing (name engine)
                    (let [response (mt/user-http-request user :get 200 "search" :q search-term
                                                         :search_engine (name engine) :archived true
                                                         :calculate_available_models true)]
                      (is (= #{card-id} (set (map :id (:data response)))))
                      (is (= #{"card"} (set (:available_models response)))))))))))))))

(deftest archived-shared-tenant-collection-read-only-search-test
  (mt/with-premium-features #{:tenants}
    (mt/with-temporary-setting-values [use-tenants true]
      (let [search-term (mt/random-name)]
        (mt/with-temp [:model/Tenant {tenant-id :id} {}
                       :model/Collection {shared-id :id} {:namespace collection/shared-tenant-ns}
                       :model/Card {archived-id :id} {:name search-term, :collection_id shared-id}]
          (mt/with-model-cleanup [:model/User]
            (let [[{tenant-user-id :id}] (user/create-users! [{:email (mt/random-email) :tenant_id tenant-id}])]
              (perms/revoke-collection-permissions! (perms/all-external-users-group) shared-id)
              (perms/grant-collection-read-permissions! (perms/all-external-users-group) shared-id)
              (is (false? (:can_write (mt/user-http-request tenant-user-id :get 200
                                                            (str "collection/" shared-id)))))
              (mt/user-http-request :crowberto :put 200 (str "card/" archived-id) {:archived true})
              (doseq [engine (filter search.engine/supported-engine?
                                     [:search.engine/in-place :search.engine/appdb])]
                (testing (name engine)
                  (let [params [:q search-term :search_engine (name engine) :archived true
                                :calculate_available_models true]
                        admin-response (apply mt/user-http-request :crowberto :get 200 "search" params)
                        tenant-response (apply mt/user-http-request tenant-user-id :get 200 "search" params)]
                    (is (= #{archived-id} (set (map :id (:data admin-response)))))
                    (is (empty? (:data tenant-response)))
                    (is (empty? (:available_models tenant-response)))))))))))))

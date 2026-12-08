(ns metabase-enterprise.permission-debug.api-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase-enterprise.permission-debug.api-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [metabase.collections.models.collection :as collection]
   [metabase.permissions.core :as perms]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(defn with-advanced-permissions-fixture [f]
  (mt/with-premium-features #{:advanced-permissions}
    (f)))

(use-fixtures :once (fixtures/initialize :db))
(use-fixtures :each with-advanced-permissions-fixture)

(deftest permission-debug-test
  (testing "GET /api/ee/permission_debug"
    (testing "should require superuser permissions"
      (is (= "You don't have permissions to do that."
             (mt/user-http-request :rasta :get 403 "ee/permission_debug"))))))

(deftest permission-debug-card-read-scenarios-test
  (testing "GET /api/ee/permission_debug for card/read scenarios"
    (mt/with-model-cleanup [:model/Collection]
      (let [[collection] (collection/create-collections! [{:name "Test Collection"}])]
        (mt/with-temp [:model/Card card {:collection_id (:id collection)}]
          (testing "should return allow when user has read permission"
            (let [response (mt/user-http-request :crowberto :get 200 "ee/permission_debug"
                                                 :user_id (str (mt/user->id :rasta))
                                                 :model_id (str (:id card))
                                                 :action_type "card/read")]
              (is (= "allow" (:decision response)))
              (is (= "card" (:model-type response)))
              (is (= (str (:id card)) (:model-id response)))
              (is (= '() (:segment response)))
              (is (seq (:message response)))
              (is (= {} (:data response)))
              (is (= {} (:suggestions response)))))
          (testing "should return denied when user lacks read permission"
            (mt/with-model-cleanup [:model/Collection]
              (let [[private-collection] (collection/create-collections! [{:name "Test Collection"}])]
                (mt/with-temp [:model/Card private-card {:collection_id (:id private-collection)}]
                  (perms/revoke-collection-permissions! (perms/all-users-group) private-collection)
                  (let [response (mt/user-http-request :crowberto :get 200 "ee/permission_debug"
                                                       :user_id (str (mt/user->id :rasta))
                                                       :model_id (str (:id private-card))
                                                       :action_type "card/read")]
                    (is (= "denied" (:decision response)))
                    (is (= "card" (:model-type response)))
                    (is (seq (:message response))))
                  (perms/grant-collection-readwrite-permissions! (perms/all-users-group) private-collection))))))))))

(deftest permission-debug-root-collection-test
  (testing "GET /api/ee/permission_debug with model_id=root"
    (testing "explains the root collection for collection/read"
      (is (=? {:model-type "collection"
               :model-id   "root"
               :reasons    {:collection {:collection-id nil}}}
              (mt/user-http-request :crowberto :get 200 "ee/permission_debug"
                                    :user_id (str (mt/user->id :rasta))
                                    :model_id "root"
                                    :action_type "collection/read"))))
    (testing "is refused for every other action"
      (doseq [action ["card/read" "card/query" "card/download-data" "dashboard/read" "dashboard/query"]]
        (testing action
          (is (= "Invalid Request."
                 (mt/user-http-request :crowberto :get 400 "ee/permission_debug"
                                       :user_id (str (mt/user->id :rasta))
                                       :model_id "root"
                                       :action_type action))))))))

(deftest permission-debug-card-query-scenarios-test
  (testing "GET /api/ee/permission_debug for card/query scenarios"
    (mt/with-model-cleanup [:model/Collection]
      (let [[collection] (collection/create-collections! [{:name "Test Collection"}])]
        (mt/with-temp [:model/Card card {:collection_id (:id collection)
                                         :dataset_query (mt/mbql-query checkins {:filter [:> $date "2014-01-01"]})}]
          (testing "should return allow when user has query permission"
            (perms/set-table-permission! (perms/all-users-group) (mt/id :checkins) :perms/view-data :unrestricted)
            (let [response (mt/user-http-request :crowberto :get 200 "ee/permission_debug"
                                                 :user_id (str (mt/user->id :rasta))
                                                 :model_id (str (:id card))
                                                 :action_type "card/query")]
              (is (= "allow" (:decision response)))
              (is (= "card" (:model-type response)))
              (is (= '() (:segment response)))
              (is (= {} (:data response)))))
          (testing "should return denied when table access is blocked"
            (perms/set-table-permission! (perms/all-users-group) (mt/id :checkins) :perms/view-data :blocked)
            (let [response (mt/user-http-request :crowberto :get 200 "ee/permission_debug"
                                                 :user_id (str (mt/user->id :rasta))
                                                 :model_id (str (:id card))
                                                 :action_type "card/query")]
              (is (= "denied" (:decision response)))
              (is (seq (:data response))))))))))

(deftest permission-debug-card-download-scenarios-test
  (testing "GET /api/ee/permission_debug for card/download-data scenarios"
    (mt/with-temp [:model/Collection collection {}
                   :model/Card card {:collection_id (:id collection)
                                     :dataset_query (mt/mbql-query checkins {:filter [:> $date "2014-01-01"]})}]
      (testing "should return allow when user has download permission"
        (perms/set-table-permission! (perms/all-users-group) (mt/id :checkins) :perms/view-data :unrestricted)
        (perms/set-table-permission! (perms/all-users-group) (mt/id :checkins) :perms/download-results :one-million-rows)
        (let [response (mt/user-http-request :crowberto :get 200 "ee/permission_debug"
                                             :user_id (str (mt/user->id :crowberto))
                                             :model_id (str (:id card))
                                             :action_type "card/download-data")]
          (is (= "allow" (:decision response)))
          (is (= "card" (:model-type response)))
          (is (= '() (:segment response)))
          (is (seq (:message response)))))
      (testing "should return limited when user has limited download permission"
        (perms/set-table-permission! (perms/all-users-group) (mt/id :checkins) :perms/view-data :unrestricted)
        (perms/set-table-permission! (perms/all-users-group) (mt/id :checkins) :perms/download-results :ten-thousand-rows)
        (let [response (mt/user-http-request :crowberto :get 200 "ee/permission_debug"
                                             :user_id (str (mt/user->id :rasta))
                                             :model_id (str (:id card))
                                             :action_type "card/download-data")]
          (is (contains? #{"allow" "limited" "denied"} (:decision response)))
          (is (= "card" (:model-type response))))))))

(deftest permission-debug-invalid-scenarios-test
  (testing "GET /api/ee/permission_debug for invalid scenarios"
    (testing "should handle unknown permission types"
      (is (= {:specific-errors
              {:action_type [(str "should be either :card/read, :card/query, :card/download-data, :dashboard/read, "
                                  ":dashboard/query or :collection/read, received: :unknown/permission")]},
              :errors {:action_type (str "enum of :card/read, :card/query, :card/download-data, :dashboard/read, "
                                         ":dashboard/query, :collection/read")}}
             (mt/user-http-request :crowberto :get 400 "ee/permission_debug"
                                   :user_id "1"
                                   :model_id "999"
                                   :action_type "unknown/permission"))))
    (testing "should require valid parameters"
      (is (= {:errors {:user_id "integer greater than 0"},
              :specific-errors {:user_id ["should be a positive int, received: \"invalid\""]}}
             (mt/user-http-request :crowberto :get "ee/permission_debug"
                                   :user_id "invalid"
                                   :model_id "999"
                                   :action_type "card/read"))))
    (testing "should reject a non-numeric model_id"
      (is (=? {:errors {:model_id string?}}
              (mt/user-http-request :crowberto :get 400 "ee/permission_debug"
                                    :user_id "1"
                                    :model_id "abc"
                                    :action_type "card/read"))))
    (testing "should reject a model_id with a trailing newline"
      (is (=? {:errors {:model_id string?}}
              (mt/user-http-request :crowberto :get 400 "ee/permission_debug"
                                    :user_id "1"
                                    :model_id "123\n"
                                    :action_type "card/read"))))))

(deftest permission-debug-response-schema-test
  (testing "GET /api/ee/permission_debug response schema validation"
    (mt/with-temp [:model/Collection collection {}
                   :model/Card card {:collection_id (:id collection)}]
      (let [response (mt/user-http-request :crowberto :get 200 "ee/permission_debug"
                                           :user_id (str (mt/user->id :rasta))
                                           :model_id (str (:id card))
                                           :action_type "card/read")]
        (testing "response should have all required fields"
          (is (contains? response :decision))
          (is (contains? response :model-type))
          (is (contains? response :model-id))
          (is (contains? response :segment))
          (is (contains? response :message))
          (is (contains? response :data))
          (is (contains? response :suggestions)))
        (testing "decision should be valid enum value"
          (is (contains? #{"allow" "denied" "limited"} (:decision response))))
        (testing "segment should be a sequence"
          (is (sequential? (:segment response))))
        (testing "message should be a sequence"
          (is (sequential? (:message response))))
        (testing "data and suggestions should be maps"
          (is (map? (:data response)))
          (is (map? (:suggestions response))))))))

(defn- previewable-users
  "The `GET /api/ee/permission_debug/preview/users` response for `tenancy`, narrowed to the users named \"Paged …\"."
  [tenancy & paging]
  (-> (apply mt/user-http-request :crowberto :get 200 "ee/permission_debug/preview/users"
             :tenancy tenancy :query "paged" paging)
      (update :data #(map :common_name %))))

(deftest previewable-users-test
  (mt/with-premium-features #{:advanced-permissions :tenants}
    (mt/with-temporary-setting-values [use-tenants true]
      (mt/with-temp [:model/Tenant {open-tenant :id}   {:name "Open tenant" :slug "open-tenant"}
                     :model/Tenant {closed-tenant :id} {:name "Closed tenant" :slug "closed-tenant"}
                     :model/User   _                   {:first_name "Paged" :last_name "Internal 2"}
                     :model/User   _                   {:first_name "Paged" :last_name "Internal 1"}
                     :model/User   _                   {:first_name "Paged" :last_name "Internal 3"}
                     :model/User   _                   {:first_name "Paged" :last_name "Admin" :is_superuser true}
                     :model/User   _                   {:first_name "Paged" :last_name "Deactivated" :is_active false}
                     :model/User   _                   {:first_name "Paged" :last_name "Tenant 1" :tenant_id open-tenant}
                     :model/User   _                   {:first_name "Paged" :last_name "Tenant 2" :tenant_id open-tenant}
                     :model/User   {closed-user :id}   {:first_name "Paged" :last_name "Closed" :tenant_id closed-tenant}]
        (t2/update! :model/Tenant :id closed-tenant {:is_active false})
        (t2/update! :model/User :id closed-user {:is_active true})
        (testing "internal users, sorted by name, never admins or deactivated users"
          (is (= {:data ["Paged Internal 1" "Paged Internal 2" "Paged Internal 3"] :total 3 :limit nil :offset nil}
                 (previewable-users "internal"))))
        (testing "tenant users of active tenants only, even when the user is still active themself"
          (is (= {:data ["Paged Tenant 1" "Paged Tenant 2"] :total 2 :limit nil :offset nil}
                 (previewable-users "external"))))
        (testing "limit and offset page through, and the total counts every page"
          (is (= {:data ["Paged Internal 1" "Paged Internal 2"] :total 3 :limit 2 :offset 0}
                 (previewable-users "internal" :limit 2 :offset 0)))
          (is (= {:data ["Paged Internal 3"] :total 3 :limit 2 :offset 2}
                 (previewable-users "internal" :limit 2 :offset 2))))
        (testing "only admins can list them"
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :get 403 "ee/permission_debug/preview/users" :tenancy "internal"))))))))

(ns ^:mb/driver-tests metabase.actions-rest.api-drivers-test
  "The tests from [[metabase.actions-rest.api-test]] that exercise database drivers."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.actions-rest.api-drivers-test]}
                                                            metabase.test.data/run-mbql-query {:namespaces [metabase.actions-rest.api-drivers-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [metabase.actions-rest.api-test :as api-test]
   [metabase.collections.models.collection :as collection]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]))

(set! *warn-on-reflection* true)

(use-fixtures
  :once
  (fixtures/initialize :db :web-server))

(deftest execute-action-permission-test
  (mt/test-drivers (mt/normal-drivers-with-feature :actions)
    (mt/with-actions-test-data-and-actions-enabled
      (mt/with-actions [_ {:type :model :dataset_query (mt/mbql-query categories)
                           :collection_id (:id (collection/user->personal-collection (mt/user->id :crowberto)))}
                        {query-action-id :action-id}  (assoc api-test/unshared-action-opts :type :query)
                        {implicit-action-id :action-id} (assoc api-test/unshared-action-opts :type :implicit :kind "row/update")]
        (testing "User without read permissions cannot execute a query action"
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :post 403
                                       (format "action/%d/execute" query-action-id)
                                       {:parameters {:id 1 :name "European"}}))))
        (testing "User without read permissions cannot execute an implicit action"
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :post 403
                                       (format "action/%d/execute" implicit-action-id)
                                       {:parameters {:id 1 :name "European"}}))))
        (testing "Admin can still execute actions"
          (is (=? {:rows-affected 1}
                  (mt/user-http-request :crowberto :post 200
                                        (format "action/%d/execute" query-action-id)
                                        {:parameters {:id 1 :name "European"}}))))))))

(deftest implicit-update-timestamp-round-trip-test
  (mt/test-drivers (mt/normal-drivers-with-feature :actions)
    (mt/with-actions-test-data-tables #{"users"}
      (mt/with-actions-test-data-and-actions-enabled
        (mt/with-actions [_ {:type :model :dataset_query (mt/mbql-query users)}
                          {action-id :action-id} {:type :implicit :kind "row/update"}]
          (testing "a prefetched temporal value round-trips unchanged through an update execution (#32840)"
            (let [fetch!      #(mt/user-http-request :crowberto :post 200 (format "action/%d/execute/values" action-id)
                                                     {:parameters {"id" 1}})
                  {:keys [last_login] :as fetched} (fetch!)
                  local-value (.format ^java.time.OffsetDateTime last_login
                                       (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd'T'HH:mm:ss"))]
              (is (some? last_login))
              (mt/user-http-request :crowberto :post 200 (format "action/%d/execute" action-id)
                                    {:parameters (assoc fetched :last_login local-value)})
              (is (= last_login (:last_login (fetch!)))))))))))

(deftest fetch-implicit-action-default-values-test
  (mt/test-drivers (mt/normal-drivers-with-feature :actions)
    (mt/with-actions-enabled
      (mt/with-actions [_                             {:type :model :dataset_query (mt/mbql-query venues {:fields [$id $name]})
                                                       :collection_id (:id (collection/user->personal-collection (mt/user->id :crowberto)))}
                        {create-action-id :action-id} {:type :implicit :kind "row/create"}
                        {update-action-id :action-id} {:type :implicit :kind "row/update"}
                        {delete-action-id :action-id} {:type :implicit :kind "row/delete"}
                        {query-action-id :action-id}  {:type :query}]
        (testing "403 if user does not have permission to view the action"
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :post 403 (format "action/%d/execute/values" update-action-id) {:parameters {"id" 1}}))))
        (testing "404 if id does not exist"
          (is (= "Not found."
                 (mt/user-http-request :rasta :post 404 (format "action/%d/execute/values" Integer/MAX_VALUE) {:parameters {"id" 1}}))))
        (testing "returns empty map for query actions (not implicit)"
          (is (= {}
                 (mt/user-http-request :crowberto :post 200 (format "action/%d/execute/values" query-action-id) {:parameters {"id" 1}}))))
        (testing "Can't fetch for create action"
          (is (= "Values can only be fetched for actions that require a Primary Key."
                 (mt/user-http-request :crowberto :post 400 (format "action/%d/execute/values" create-action-id) {:parameters {"id" 1}}))))
        (testing "fetch for update action return name and id"
          (is (= {:id 1 :name "Red Medicine"}
                 (mt/user-http-request :crowberto :post 200 (format "action/%d/execute/values" update-action-id) {:parameters {"id" 1}}))))
        (testing "fetch for delete action returns the id only"
          (is (= {:id 1}
                 (mt/user-http-request :crowberto :post 200 (format "action/%d/execute/values" delete-action-id) {:parameters {"id" 1}}))))
        (mt/with-actions-disabled
          (testing "error if actions is disabled"
            (is (= "Actions are not enabled."
                   (mt/user-http-request :crowberto :post 400 (format "action/%d/execute/values" delete-action-id) {:parameters {"id" 1}})))))))))

;; This is just to test the flow, a comprehensive tests for error type ares in
;; [[metabase.driver.sql-jdbc.actions-test/action-error-handling-test]]
(deftest action-error-handling-test
  (mt/test-drivers (mt/normal-drivers-with-feature :actions)
    (mt/with-actions-enabled
      (mt/with-current-user (mt/user->id :crowberto)
        (mt/with-actions [{_card-id :id}           {:dataset_query (mt/mbql-query checkins) :type :model}
                          {update-action :action-id} {:type :implicit
                                                      :kind "row/update"}]
          (testing "an error in SQL will be caught and parsed to a readable erorr message"
            (is (= {:message "Unable to update the record."
                    :errors {:user_id "This value does not exist in table \"users\"."}}
                   (mt/user-http-request :rasta :post 400 (format "action/%d/execute" update-action)
                                         {:parameters {"id" 1 "user_id" 99999}})))))))))

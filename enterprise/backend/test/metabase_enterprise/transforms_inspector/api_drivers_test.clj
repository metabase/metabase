(ns ^:mb/driver-tests metabase-enterprise.transforms-inspector.api-drivers-test
  "The tests from [[metabase-enterprise.transforms-inspector.api-test]] that exercise database drivers."
  (:require
   [clojure.test :refer :all]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.test :as mt]))

(set! *warn-on-reflection* true)

;;; -------------------------------------------------- Inspector Query API --------------------------------------------------

(deftest inspect-query-execute-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :transforms-python :hosting}
    (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
      (testing "POST /api/ee/transforms/:id/inspect/:lens-id/query executes a query with inspector context"
        (mt/with-temp [:model/Transform {transform-id :id} {}]
          (mt/with-data-analyst-role! (mt/user->id :lucky)
            (mt/with-db-perm-for-group! (perms-group/all-users) (mt/id) :perms/transforms :yes
              (let [mp     (mt/metadata-provider)
                    query  (lib/aggregate (lib/query mp (lib.metadata/table mp (mt/id :orders))) (lib/count))
                    result (mt/user-http-request :lucky :post 202
                                                 (format "ee/transforms/%d/inspect/generic-summary/query" transform-id)
                                                 {:query query})]
                (testing "returns completed query results"
                  (is (= "completed" (:status result)))
                  (is (pos? (:row_count result)))
                  (is (seq (get-in result [:data :rows]))))
                (testing "context is set to transform-inspector"
                  (is (= "transform-inspector" (:context result))))))))))))

(deftest inspect-query-with-lens-params-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :transforms-python :hosting}
    (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
      (testing "POST /api/ee/transforms/:id/inspect/:lens-id/query passes lens_params through to query execution"
        (mt/with-temp [:model/Transform {transform-id :id} {}]
          (mt/with-data-analyst-role! (mt/user->id :lucky)
            (mt/with-db-perm-for-group! (perms-group/all-users) (mt/id) :perms/transforms :yes
              (let [mp     (mt/metadata-provider)
                    query  (lib/aggregate (lib/query mp (lib.metadata/table mp (mt/id :orders))) (lib/count))
                    result (mt/user-http-request :lucky :post 202
                                                 (format "ee/transforms/%d/inspect/unmatched-rows/query" transform-id)
                                                 {:query       query
                                                  :lens_params {:join-index 0 :filter-col "status"}})]
                (is (= "completed" (:status result)))
                (is (= "transform-inspector" (:context result)))))))))))

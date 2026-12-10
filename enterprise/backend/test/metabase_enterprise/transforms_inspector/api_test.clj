(ns metabase-enterprise.transforms-inspector.api-test
  "Tests for transform inspector endpoints at /api/ee/transforms/:id/inspect*."
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.transforms-inspector.api :as transforms-inspector.api]
   [metabase.analytics.prometheus-test :as prometheus-test]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(deftest inspect-lens-not-found-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :transforms-python :hosting}
    (testing "GET /api/ee/transforms/:id/inspect/:lens-id returns 404 for a nonexistent lens"
      (mt/with-temp [:model/Transform {transform-id :id} {}]
        (mt/with-data-analyst-role! (mt/user->id :lucky)
          (mt/with-db-perm-for-group! (perms-group/all-users) (mt/id) :perms/transforms :yes
            (is (= "Lens data not available"
                   (mt/user-http-request :lucky :get 404
                                         (format "ee/transforms/%d/inspect/no-such-lens" transform-id))))))))))

(defn- inspect-call-count!
  "The number of app DB statements of one inspect request of a Python transform reading `n` source tables, as a user
  who may inspect."
  [n]
  (let [table-ids (mapv (fn [i]
                          (let [table-id (t2/insert-returning-pk! :model/Table {:db_id (mt/id)
                                                                                :name  (str "inspector_count_source_" n "_" i)
                                                                                :active true})]
                            (t2/insert! :model/Field {:table_id      table-id
                                                      :name          "id"
                                                      :base_type     :type/Integer
                                                      :database_type "INTEGER"
                                                      :active        true})
                            table-id))
                        (range n))]
    (try
      (mt/with-temp [:model/Transform {transform-id :id}
                     {:source_type :python
                      :source      {:type            :python
                                    :source-database (mt/id)
                                    :source-tables   (mapv (fn [i table-id] {:alias (str "t" i) :table_id table-id})
                                                           (range) table-ids)
                                    :body            "pass"}
                      :target      {:type :table :database (mt/id) :schema nil :name (str "inspector_count_target_" n)}}]
        (mt/with-data-analyst-role! (mt/user->id :lucky)
          (mt/with-db-perm-for-group! (perms-group/all-users) (mt/id) :perms/transforms :yes
            (let [url (format "ee/transforms/%d/inspect" transform-id)]
              (mt/user-http-request :lucky :get 200 url)
              (t2/with-call-count [call-count]
                (mt/user-http-request :lucky :get 200 url)
                (call-count))))))
      (finally
        (t2/delete! :model/Table :id [:in table-ids])))))

(deftest inspect-statement-count-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :transforms-python :hosting}
    (testing "GET /api/ee/transforms/:id/inspect reads the fields of all source tables in one statement"
      (is (= (inspect-call-count! 2)
             (inspect-call-count! 6))))))

;;; -------------------------------------------------- Inspector Query API --------------------------------------------------

(deftest ^:mb/driver-tests inspect-query-execute-test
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

(deftest ^:mb/driver-tests inspect-query-with-lens-params-test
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

(deftest inspect-query-permissions-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :transforms-python :hosting}
    (testing "POST /api/ee/transforms/:id/inspect/:lens-id/query requires transforms permission"
      (mt/with-temp [:model/Transform {transform-id :id} {}]
        (let [mp (mt/metadata-provider)]
          (testing "user without transform permission gets 403"
            (mt/user-http-request :rasta :post 403
                                  (format "ee/transforms/%d/inspect/generic-summary/query" transform-id)
                                  {:query (lib/query mp (lib.metadata/table mp (mt/id :orders)))}))
          (testing "data analysts with transform permission can access"
            (mt/with-data-analyst-role! (mt/user->id :lucky)
              (mt/with-db-perm-for-group! (perms-group/all-users) (mt/id) :perms/transforms :yes
                (is (= "completed"
                       (:status (mt/user-http-request :lucky :post 202
                                                      (format "ee/transforms/%d/inspect/generic-summary/query" transform-id)
                                                      {:query (lib/aggregate (lib/query mp (lib.metadata/table mp (mt/id :orders))) (lib/count))}))))))))))))

(deftest inspect-query-not-found-test
  (mt/with-premium-features #{:transforms-basic :transforms-python}
    (testing "POST /api/ee/transforms/:id/inspect/:lens-id/query returns 404 for non-existent transform"
      (mt/with-data-analyst-role! (mt/user->id :lucky)
        (mt/user-http-request :lucky :post 404
                              "ee/transforms/999999/inspect/generic-summary/query"
                              {:query (lib/query (mt/metadata-provider) (lib.metadata/table (mt/metadata-provider) (mt/id :orders)))})))))

(deftest inspect-query-invalid-params-test
  (mt/with-premium-features #{:transforms-basic :transforms-python}
    (testing "POST /api/ee/transforms/:id/inspect/:lens-id/query validates parameters"
      (mt/with-temp [:model/Transform {transform-id :id} {}]
        (mt/with-data-analyst-role! (mt/user->id :lucky)
          (mt/with-db-perm-for-group! (perms-group/all-users) (mt/id) :perms/transforms :yes
            (testing "missing query body returns 400"
              (is (some? (:errors (mt/user-http-request :lucky :post 400
                                                        (format "ee/transforms/%d/inspect/generic-summary/query" transform-id)
                                                        {})))))))))))

;;; -------------------------------------------------- Metrics --------------------------------------------------

;; All metric assertions share one `with-prometheus-system!` (expensive to boot).
;; Each `testing` block uses a distinct (metric, labels) combo, so no `prometheus/clear!` is
;; needed to flush the metrics.
(deftest inspect-metrics-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :transforms-python :hosting}
    (mt/with-prometheus-system! [_ system]
      (mt/with-temp [:model/Transform {transform-id :id} {}]
        (testing "Permission-denied failures do NOT bump inspector counters"
          (mt/user-http-request :rasta :get 403
                                (format "ee/transforms/%d/inspect" transform-id))
          (mt/user-http-request :rasta :get 403
                                (format "ee/transforms/%d/inspect/generic-summary" transform-id))
          (is (== 0 (mt/metric-value system :metabase-transforms/inspector-discovery
                                     {:status "ok"})))
          (is (== 0 (mt/metric-value system :metabase-transforms/inspector-discovery
                                     {:status "error"})))
          (is (== 0 (mt/metric-value system :metabase-transforms/inspector-lens
                                     {:lens-type  "generic-summary"
                                      :complexity "fast"
                                      :status     "ok"}))))
        (mt/with-data-analyst-role! (mt/user->id :lucky)
          (mt/with-db-perm-for-group! (perms-group/all-users) (mt/id) :perms/transforms :yes
            (testing "GET /api/ee/transforms/:id/inspect bumps inspector-discovery{status=ok}"
              (mt/user-http-request :lucky :get 200
                                    (format "ee/transforms/%d/inspect" transform-id))
              (is (prometheus-test/approx= 1 (mt/metric-value system :metabase-transforms/inspector-discovery
                                                              {:status "ok"}))))
            (testing "GET /api/ee/transforms/:id/inspect/:lens-id bumps inspector-lens{status=ok} with complexity label"
              (mt/user-http-request :lucky :get 200
                                    (format "ee/transforms/%d/inspect/generic-summary" transform-id))
              (is (prometheus-test/approx= 1 (mt/metric-value system :metabase-transforms/inspector-lens
                                                              {:lens-type  "generic-summary"
                                                               :complexity "fast"
                                                               :status     "ok"}))))
            (testing "404 from non-applicable lens bumps inspector-lens{lens-type=unknown,complexity=unknown,status=error}"
              ;; Unknown lens-ids clamp both :lens-type and :complexity to \"unknown\" to prevent
              ;; Prometheus cardinality explosion from arbitrary path-param values.
              (mt/user-http-request :lucky :get 404
                                    (format "ee/transforms/%d/inspect/no-such-lens" transform-id))
              (is (prometheus-test/approx= 1 (mt/metric-value system :metabase-transforms/inspector-lens
                                                              {:lens-type  "unknown"
                                                               :complexity "unknown"
                                                               :status     "error"}))))
            ;; Run the failure case before the success case so we can assert that a QP {:status :failed}
            ;; bumps the error bucket but NOT the ok bucket — the specific regression covered by the
            ;; streaming-error-path fix in api.clj (detecting :failed status from qp/process-query).
            (testing "POST .../query bumps inspector-query-duration-ms{status=error} when the QP returns {:status :failed}"
              (mt/user-http-request :lucky :post
                                    (format "ee/transforms/%d/inspect/generic-summary/query" transform-id)
                                    {:query {:database (mt/id)
                                             :type     :query
                                             :query    {:source-table 99999999}}})
              (is (pos? (:count (mt/metric-value system :metabase-transforms/inspector-query-duration-ms
                                                 {:lens-type "generic-summary" :status "error"}))))
              (is (zero? (:count (mt/metric-value system :metabase-transforms/inspector-query-duration-ms
                                                  {:lens-type "generic-summary" :status "ok"})))))
            (testing "POST .../query bumps inspector-query-duration-ms{status=ok} on success"
              (let [mp    (mt/metadata-provider)
                    query (lib/aggregate (lib/query mp (lib.metadata/table mp (mt/id :orders))) (lib/count))]
                (mt/user-http-request :lucky :post 202
                                      (format "ee/transforms/%d/inspect/generic-summary/query" transform-id)
                                      {:query query})
                (is (pos? (:count (mt/metric-value system :metabase-transforms/inspector-query-duration-ms
                                                   {:lens-type "generic-summary" :status "ok"}))))))))))))

(deftest query-result->status-label-test
  (let [classify #'transforms-inspector.api/query-result->status-label]
    (testing "canceled-chan signal beats anything else, including a completed result"
      (is (= "canceled" (classify true {:status :completed})))
      (is (= "canceled" (classify true nil)))
      (is (= "canceled" (classify true {:status :failed}))))
    (testing "nil result inside the streaming body means QP short-circuited on cancel"
      (is (= "canceled" (classify false nil))))
    (testing "QP outcome keywords map to their labels"
      (is (= "ok"          (classify false {:status :completed})))
      (is (= "error"       (classify false {:status :failed})))
      (is (= "interrupted" (classify false {:status :interrupted}))))
    (testing "any unrecognised :status keyword falls through to the drift sentinel"
      (is (= "unknown" (classify false {:status :weird-new-value})))
      (is (= "unknown" (classify false {})))
      (is (= "unknown" (classify false {:status nil}))))))

(ns metabase.transforms-rest.api.transform-test
  "Tests for /api/transform endpoints."
  (:require
   [clojure.test :refer :all]
   [metabase.lib-be.metadata.jvm :as lib.metadata.jvm]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.permissions.core :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.test :as mt]
   [metabase.transforms-rest.api.transform]
   [metabase.transforms.core :as transforms.core]
   [metabase.transforms.models.transform :as transform.model]
   [metabase.transforms.test-util :as transforms.tu :refer [parse-instant
                                                            utc-timestamp
                                                            with-transforms-api-users!]]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

;;; ------------------------------------------------------------
;;; Assertion Helpers
;;; ------------------------------------------------------------

(defn assert-run-count
  "Assert that the response contains the expected number of runs."
  [response expected-count]
  (is (= expected-count (count (:data response)))
      (str "Expected " expected-count " runs, got " (count (:data response)))))

(defn assert-transform-ids
  "Assert that the response contains runs for exactly the expected transform IDs."
  [response expected-ids]
  (let [actual-ids (set (map :transform_id (:data response)))]
    (is (= expected-ids actual-ids)
        (str "Expected transform IDs " expected-ids ", got " actual-ids))))

(defmacro with-transform-db-perms!
  "Run `body` with the database permissions required by transform API tests.

  The All Users group receives transform access and database-wide native-query
  editing. Granting both explicitly prevents stale table-level `create-queries`
  rows from reducing the effective permission to `:query-builder`. The previous
  permissions are restored afterward."
  [& body]
  `(mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/transforms     :yes
                                                                 :perms/create-queries :query-builder-and-native}
     ~@body))

(deftest list-transforms-with-inactive-source-table-test
  (mt/with-premium-features #{:transforms-basic :hosting}
    (testing "a transform reading an inactive table does not break listing or fetching transforms"
      (mt/with-temp [:model/Transform {id :id} {:source {:type  :query
                                                         :query (lib/query (mt/metadata-provider)
                                                                           (lib.metadata/table (mt/metadata-provider)
                                                                                               (mt/id :venues)))}}]
        (mt/with-temp-vals-in-db :model/Table (mt/id :venues) {:active false}
          (is (some #(= id (:id %)) (mt/user-http-request :crowberto :get 200 "transform")))
          (is (= id (:id (mt/user-http-request :crowberto :get 200 (format "transform/%d" id))))))))))

(deftest get-runs-filter-by-single-transform-id-test
  (mt/with-premium-features #{:advanced-permissions}
    (testing "GET /api/transform/run - filter by single transform ID"
      (with-transforms-api-users! [user]
        (mt/with-temp [:model/Transform transform1 {}
                       :model/Transform transform2 {}
                       :model/TransformRun run1 {:transform_id (:id transform1)}
                       :model/TransformRun run2 {:transform_id (:id transform2)}]
          (testing "Filter by transform1 ID only returns transform1 runs"
            (let [response (mt/user-http-request user :get 200 "transform/run"
                                                 :transform-ids [(:id transform1)])]
              (assert-run-count response 1)
              (assert-transform-ids response #{(:id transform1)})
              (is (= (:id run1) (-> response :data first :id)))))
          (testing "Filter by transform2 ID only returns transform2 runs"
            (let [response (mt/user-http-request user :get 200 "transform/run"
                                                 :transform-ids [(:id transform2)])]
              (assert-run-count response 1)
              (assert-transform-ids response #{(:id transform2)})
              (is (= (:id run2) (-> response :data first :id))))))))))

(deftest get-runs-filter-by-multiple-transform-ids-test
  (mt/with-premium-features #{}
    (testing "GET /api/transform/run - filter by multiple transform IDs"
      (mt/with-temp [:model/Transform transform1 {}
                     :model/Transform transform2 {}
                     :model/Transform transform3 {}
                     :model/TransformRun _run1 {:transform_id (:id transform1)}
                     :model/TransformRun _run2 {:transform_id (:id transform2)}
                     :model/TransformRun _run3 {:transform_id (:id transform3)}]
        (testing "Filter by transform1 and transform2 IDs returns only those runs"
          (let [response (mt/user-http-request :crowberto :get 200 "transform/run"
                                               :transform-ids [(:id transform1) (:id transform2)])]
            (assert-run-count response 2)
            (assert-transform-ids response #{(:id transform1) (:id transform2)})))))))

(deftest get-runs-filter-by-single-status-test
  (mt/with-premium-features #{}
    (testing "GET /api/transform/run - filter by single status"
      (mt/with-temp [:model/Transform transform {}
                     :model/TransformRun _run1 {:transform_id (:id transform) :status "succeeded"}
                     :model/TransformRun _run2 {:transform_id (:id transform) :status "failed"}
                     :model/TransformRun _run3 {:transform_id (:id transform) :status "failed"}]
        (testing "Filter by 'failed' status returns only failed runs"
          (let [response (mt/user-http-request :crowberto :get 200 "transform/run"
                                               :statuses ["failed"])]
            (is (>= (count (:data response)) 2))
            (is (every? #(= "failed" (:status %))
                        (filter #(= (:id transform) (:transform_id %)) (:data response))))))
        (testing "Filter by 'succeeded' status returns only succeeded runs"
          (let [response (mt/user-http-request :crowberto :get 200 "transform/run"
                                               :statuses ["succeeded"])]
            (is (>= (count (:data response)) 1))
            (is (some #(and (= "succeeded" (:status %))
                            (= (:id transform) (:transform_id %)))
                      (:data response)))))))))

(defn- transform-runs
  [our-pred & filters]
  (let [response (apply mt/user-http-request :crowberto :get 200 "transform/run" filters)]
    (filter our-pred (:data response))))

(defn- with-clean-transform-runs-fn [f]
  (let [existing (t2/select :model/TransformRun)]
    (try
      (t2/delete! :model/TransformRun)
      (f)
      (finally
        (t2/delete! :model/TransformRun)
        (when (seq existing)
          (t2/insert! :model/TransformRun existing))))))

(defmacro with-clean-transform-runs [& body]
  `(with-clean-transform-runs-fn (fn [] ~@body)))

(deftest get-runs-filter-by-multiple-statuses-test
  (mt/with-premium-features #{}
    (testing "GET /api/transform/run - filter by multiple statuses"
      (with-clean-transform-runs
        (mt/with-temp [:model/Transform {t0-id :id} {}
                       :model/Transform {t1-id :id} {}
                       :model/TransformRun {r0-id  :id} {:transform_id t0-id :status "timeout" :run_method "cron"
                                                         :start_time (parse-instant "2025-08-25T10:12:11")
                                                         :end_time (parse-instant "2025-08-26T10:52:17")}
                       :model/TransformRun {r1-id  :id} {:transform_id t0-id :status "succeeded" :run_method "manual"
                                                         :start_time (parse-instant "2025-08-26T10:12:11")
                                                         :end_time (parse-instant "2025-08-27T10:52:17")}
                       :model/TransformRun {r2-id :id} {:transform_id t1-id :status "succeeded" :run_method "cron"
                                                        :start_time (parse-instant "2025-08-22T10:12:11")
                                                        :end_time (parse-instant "2025-08-22T10:12:17")}
                       :model/TransformRun {r3-id :id} {:transform_id t1-id :status "succeeded" :run_method "manual"
                                                        :start_time (parse-instant "2025-08-22T23:57:34")
                                                        :end_time (parse-instant "2025-08-23T00:17:41")}
                       :model/TransformRun {_r4-id :id} {:transform_id t1-id :status "failed" :run_method "cron"
                                                         :start_time (parse-instant "2025-08-25T15:22:18")
                                                         :end_time (parse-instant "2025-08-25T19:12:17")}
                       :model/TransformRun {_r5-id :id} {:transform_id t1-id :status "timeout" :run_method "manual"
                                                         :start_time (parse-instant "2025-08-25T20:29:58")
                                                         :end_time (parse-instant "2025-08-25T22:12:17")}
                       :model/TransformRun {_r6-id :id} {:transform_id t1-id :status "started" :run_method "cron"
                                                         :start_time (parse-instant "2025-08-25T23:56:04")
                                                         :end_time nil :is_active true}]
          (let [our-run-pred (comp #{t0-id t1-id} :transform_id)
                t0-runs [{:id r1-id
                          :start_time (utc-timestamp "2025-08-26T10:12:11")
                          :end_time (utc-timestamp "2025-08-27T10:52:17")
                          :run_method "manual"
                          :status "succeeded"
                          :transform {:id t0-id}
                          :transform_id t0-id}
                         {:id r0-id
                          :start_time (utc-timestamp "2025-08-25T10:12:11")
                          :end_time (utc-timestamp "2025-08-26T10:52:17")
                          :run_method "cron"
                          :status "timeout"
                          :transform {:id t0-id}
                          :transform_id t0-id}]]
            (testing "Filter by 'succeeded' and 'failed' returns both types"
              (let [statuses #{"succeeded" "failed" "started"}
                    our-runs (transform-runs our-run-pred :statuses (vec statuses))]
                (is (= 5 (count our-runs)))
                (is (every? #(contains? statuses (:status %)) our-runs))))
            (testing "Filter by 'start_time'"
              (is (=? [{:id r1-id
                        :start_time (utc-timestamp "2025-08-26T10:12:11")
                        :end_time (utc-timestamp "2025-08-27T10:52:17")
                        :run_method "manual"
                        :status "succeeded"
                        :transform {:id t0-id}
                        :transform_id t0-id}]
                      (transform-runs our-run-pred :start-time "2025-08-26~")))
              (let [our-runs (transform-runs our-run-pred :start-time "~2025-08-25")]
                (is (= 6 (count our-runs))))
              (let [our-runs (transform-runs our-run-pred :start-time "2025-08-22~2025-08-23")]
                (is (=? [{:transform {:id t1-id}
                          :run_method "manual"
                          :is_active nil
                          :start_time (utc-timestamp "2025-08-22T23:57:34")
                          :end_time (utc-timestamp "2025-08-23T00:17:41")
                          :transform_id t1-id
                          :status "succeeded"
                          :id r3-id}
                         {:transform {:id t1-id}
                          :run_method "cron"
                          :is_active nil
                          :start_time (utc-timestamp "2025-08-22T10:12:11")
                          :end_time (utc-timestamp "2025-08-22T10:12:17")
                          :transform_id t1-id
                          :status "succeeded"
                          :id r2-id}]
                        our-runs))))
            (testing "Filter by 'end_time'"
              (is (=? t0-runs
                      (transform-runs our-run-pred :end-time "2025-08-26~")))
              (is (empty? (transform-runs our-run-pred :end-time "~2025-08-21"))))
            (testing "Filter by 'run_methods'"
              (let [our-runs (transform-runs our-run-pred :run-methods ["manual"])]
                (is (= 3 (count our-runs)))
                (is (every? (comp #{"manual"} :run_method) our-runs)))
              (let [our-runs (transform-runs our-run-pred :run-methods ["cron"])]
                (is (= 4 (count our-runs)))
                (is (every? (comp #{"cron"} :run_method) our-runs)))
              (let [our-runs (transform-runs our-run-pred :run-methods ["cron" "manual"])]
                (is (= 7 (count our-runs)))))
            (testing "Filter by a combination"
              (is (=? [{:id r3-id
                        :status "succeeded"
                        :run_method "manual"
                        :start_time (utc-timestamp "2025-08-22T23:57:34")
                        :end_time (utc-timestamp "2025-08-23T00:17:41")
                        :transform {:id t1-id}
                        :transform_id t1-id}]
                      (transform-runs our-run-pred :run-methods ["manual"] :start-time "~2025-08-25" :end-time "~2025-08-23"))))))))))

(deftest get-runs-filter-by-single-tag-test
  (mt/with-premium-features #{}
    (testing "GET /api/transform/run - filter by single tag"
      (mt/with-temp [:model/Transform transform1 {}
                     :model/Transform transform2 {}
                     :model/Transform transform3 {}
                     :model/TransformTag tag1 {}
                     :model/TransformTag _tag2 {}
                     :model/TransformTag _tag3 {}
                     :model/TransformTransformTag _ {:transform_id (:id transform1) :tag_id (:id tag1) :position 0}
                     :model/TransformTransformTag _ {:transform_id (:id transform2) :tag_id (:id tag1) :position 0}
                     :model/TransformRun _run1 {:transform_id (:id transform1)}
                     :model/TransformRun _run2 {:transform_id (:id transform2)}
                     :model/TransformRun _run3 {:transform_id (:id transform3)}]
        (testing "Filter by tag1 returns only tagged transforms' runs"
          (let [response (mt/user-http-request :crowberto :get 200 "transform/run"
                                               :transform-tag-ids [(:id tag1)])]
            (assert-run-count response 2)
            (assert-transform-ids response #{(:id transform1) (:id transform2)})
            (is (not (contains? (set (map :transform_id (:data response)))
                                (:id transform3))))))))))

(deftest get-runs-filter-by-multiple-tags-test
  (mt/with-premium-features #{}
    (testing "GET /api/transform/run - filter by multiple tags (union)"
      (mt/with-temp [:model/Transform transform1 {:name   "Transform with tag1"
                                                  :source {:type  :query
                                                           :query (lib/native-query (mt/metadata-provider) "SELECT 1")}
                                                  :target {:type "table"
                                                           :name (str "test_table_1_" (u/generate-nano-id))}}
                     :model/Transform transform2 {:name   "Transform with both tags"
                                                  :source {:type  :query
                                                           :query (lib/native-query (mt/metadata-provider) "SELECT 2")}
                                                  :target {:type "table"
                                                           :name (str "test_table_2_" (u/generate-nano-id))}}
                     :model/Transform transform3 {:name   "Transform with tag2"
                                                  :source {:type  :query
                                                           :query (lib/native-query (mt/metadata-provider) "SELECT 3")}
                                                  :target {:type "table"
                                                           :name (str "test_table_3_" (u/generate-nano-id))}}
                     :model/Transform transform4 {:name   "Untagged Transform"
                                                  :source {:type  :query
                                                           :query (lib/native-query (mt/metadata-provider) "SELECT 4")}
                                                  :target {:type "table"
                                                           :name (str "test_table_4_" (u/generate-nano-id))}}
                     :model/TransformTag tag1 {}
                     :model/TransformTag tag2 {}
                     :model/TransformTransformTag _ {:transform_id (:id transform1) :tag_id (:id tag1) :position 0}
                     :model/TransformTransformTag _ {:transform_id (:id transform2) :tag_id (:id tag1) :position 0}
                     :model/TransformTransformTag _ {:transform_id (:id transform2) :tag_id (:id tag2) :position 1}
                     :model/TransformTransformTag _ {:transform_id (:id transform3) :tag_id (:id tag2) :position 0}
                     :model/TransformRun _run1 {:transform_id (:id transform1)}
                     :model/TransformRun _run2 {:transform_id (:id transform2)}
                     :model/TransformRun _run3 {:transform_id (:id transform3)}
                     :model/TransformRun _run4 {:transform_id (:id transform4)}]
        ;; Associate tags with transforms
        (testing "Filter by tag1 and tag2 returns union (transforms with either tag)"
          (let [response               (mt/user-http-request :crowberto :get 200 "transform/run"
                                                             :transform-tag-ids [(:id tag1) (:id tag2)])
                returned-transform-ids (set (map :transform_id (:data response)))]
            (assert-run-count response 3)
            (assert-transform-ids response #{(:id transform1) (:id transform2) (:id transform3)})
            (is (not (contains? returned-transform-ids (:id transform4))))))))))

(deftest get-runs-combine-transform-id-and-status-test
  (mt/with-premium-features #{}
    (testing "GET /api/transform/run - combine transform ID and status filters"
      (mt/with-temp [:model/Transform transform1 {:name   "Transform 1"
                                                  :source {:type  :query
                                                           :query (lib/native-query (mt/metadata-provider) "SELECT 1")}
                                                  :target {:type "table"
                                                           :name (str "test_table_1_" (u/generate-nano-id))}}
                     :model/Transform transform2 {:name   "Transform 2"
                                                  :source {:type  :query
                                                           :query (lib/native-query (mt/metadata-provider) "SELECT 2")}
                                                  :target {:type "table"
                                                           :name (str "test_table_2_" (u/generate-nano-id))}}
                     :model/TransformRun _run1 {:transform_id (:id transform1) :status "succeeded"}
                     :model/TransformRun _run1 {:transform_id (:id transform1) :status "failed"}
                     :model/TransformRun _run1 {:transform_id (:id transform1) :status "failed"}
                     :model/TransformRun _run1 {:transform_id (:id transform2) :status "failed"}]
        ;; Create multiple runs with different statuses for transform1
        (testing "Filter by transform1 ID and failed status"
          (let [response (mt/user-http-request :crowberto :get 200 "transform/run"
                                               :transform-ids [(:id transform1)]
                                               :statuses ["failed"])]
            (assert-run-count response 2)
            (is (every? #(and (= (:id transform1) (:transform_id %))
                              (= "failed" (:status %)))
                        (:data response)))))))))

(deftest get-runs-combine-tag-and-status-test
  (mt/with-premium-features #{}
    (testing "GET /api/transform/run - combine tag and status filters"
      (mt/with-temp [:model/Transform transform1 {}
                     :model/Transform transform2 {}
                     :model/Transform transform3 {}
                     :model/TransformTag tag1 {}
                     :model/TransformTransformTag _ {:transform_id (:id transform1) :tag_id (:id tag1) :position 0}
                     :model/TransformTransformTag _ {:transform_id (:id transform2) :tag_id (:id tag1) :position 0}
                     :model/TransformRun _run1 {:transform_id (:id transform1) :status "succeeded"}
                     :model/TransformRun _run1 {:transform_id (:id transform2) :status "failed"}
                     :model/TransformRun _run1 {:transform_id (:id transform3) :status "failed"}
                     :model/TransformRun _run1 {:transform_id (:id transform2) :status "succeeded"}]
        ;; Associate tag1 with transform1 and transform2
        (testing "Filter by tag1 and failed status returns only failed runs of tagged transforms"
          (let [response (mt/user-http-request :crowberto :get 200 "transform/run"
                                               :transform-tag-ids [(:id tag1)]
                                               :statuses ["failed"])]
            (assert-run-count response 1)
            (is (= (:id transform2) (-> response :data first :transform_id)))
            (is (= "failed" (-> response :data first :status)))))))))

(deftest get-runs-intersect-transform-id-and-tag-test
  (mt/with-premium-features #{}
    (testing "GET /api/transform/run - intersection of transform IDs and tags"
      (mt/with-temp [:model/Transform transform1 {}
                     :model/Transform transform2 {}
                     :model/TransformTag tag1 {}
                     :model/TransformTag tag2 {}
                     :model/TransformTransformTag _ {:transform_id (:id transform1) :tag_id (:id tag1) :position 0}
                     :model/TransformTransformTag _ {:transform_id (:id transform2) :tag_id (:id tag2) :position 0}
                     :model/TransformRun _run1 {:transform_id (:id transform1)}
                     :model/TransformRun _run1 {:transform_id (:id transform2)}]
        (testing "Filter by transform1 ID and tag1 returns transform1 (has both)"
          (let [response (mt/user-http-request :crowberto :get 200 "transform/run"
                                               :transform-ids [(:id transform1)]
                                               :transform-tag-ids [(:id tag1)])]
            (assert-run-count response 1)
            (assert-transform-ids response #{(:id transform1)})))
        (testing "Filter by transform1 ID and tag2 returns empty (transform1 doesn't have tag2)"
          (let [response (mt/user-http-request :crowberto :get 200 "transform/run"
                                               :transform-ids [(:id transform1)]
                                               :transform-tag-ids [(:id tag2)])]
            (assert-run-count response 0)))
        (testing "Filter by both transform IDs and tag1 returns only transform1"
          (let [response (mt/user-http-request :crowberto :get 200 "transform/run"
                                               :transform-ids [(:id transform1) (:id transform2)]
                                               :transform-tag-ids [(:id tag1)])]
            (assert-run-count response 1)
            (assert-transform-ids response #{(:id transform1)})))))))

(deftest permissions-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (testing "Transform endpoints require transforms permission"
      (mt/with-temp [:model/Transform transform {}]
        (testing "Regular users without transform permission get 403"
          (mt/user-http-request :rasta :get 403 "transform")
          (mt/user-http-request :rasta :get 403 (str "transform/" (:id transform)))
          (mt/user-http-request :rasta :post 403 "transform"
                                {:name   "Test"
                                 :source {:type  :query
                                          :query (lib/native-query (mt/metadata-provider) "SELECT 1")}
                                 :target {:type "table" :name (mt/random-name)}})
          (mt/user-http-request :rasta :put 403 (str "transform/" (:id transform))
                                {:name "Updated"})
          (mt/user-http-request :rasta :delete 403 (str "transform/" (:id transform)))
          (mt/user-http-request :rasta :post 403 (format "transform/%d/run" (:id transform))))
        (mt/when-ee-evailable
         (testing "Data analysts can read transforms"
           (mt/with-data-analyst-role! (mt/user->id :lucky)
             (mt/user-http-request :lucky :get 200 "transform")
             (mt/user-http-request :lucky :get 200 (str "transform/" (:id transform))))))))))

;;; ------------------------------------------------------------
;;; Collection Items Integration Tests
;;; ------------------------------------------------------------

(mt/when-ee-evailable
 (deftest collection-items-include-transforms-test
   (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
     (testing "GET /api/collection/:id/items"
       (testing "Includes transforms in collection items"
         (mt/with-data-analyst-role! (mt/user->id :lucky)
           (mt/with-temp [:model/Collection {collection-id :id} {:name "Transforms Collection"
                                                                 :namespace :transforms}
                          :model/Transform  {transform-id :id}
                          {:name "Test Transform"
                           :description "A test transform"
                           :collection_id collection-id}]
             ;; Test 1: Transform appears in unfiltered results
             (let [items (:data (mt/user-http-request :lucky :get 200
                                                      (format "collection/%d/items" collection-id)))]
               (is (= 1 (count items)))
               (is (= "transform" (:model (first items))))
               (is (= "Test Transform" (:name (first items)))))
             ;; Test 2: Transform appears when filtered by models=transform
             (let [items (:data (mt/user-http-request :lucky :get 200
                                                      (format "collection/%d/items" collection-id)
                                                      :models "transform"))]
               (is (= 1 (count items)))
               (is (= transform-id (:id (first items)))))
             ;; Test 3: Transform NOT returned when filtering for other models only
             (let [items (:data (mt/user-http-request :lucky :get 200
                                                      (format "collection/%d/items" collection-id)
                                                      :models "card"))]
               (is (empty? items)))
             ;; Test 4: Non-analysts users don't see transforms
             (perms/grant-collection-read-permissions! (perms/all-users-group) collection-id)
             (let [items (:data (mt/user-http-request :rasta :get 200
                                                      (format "collection/%d/items" collection-id)))]
               (is (empty? items)))
             ;; Test 5: Admins see transforms
             (let [items (:data (mt/user-http-request :crowberto :get 200
                                                      (format "collection/%d/items" collection-id)))]
               (is (= 1 (count items)))
               (is (= "transform" (:model (first items))))
               (is (= "Test Transform" (:name (first items))))))))))))

(deftest root-collection-items-include-transforms-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (testing "GET /api/collection/root/items"
      (testing "Includes transforms in root collection items"
        (mt/with-temp [:model/Transform {transform-id :id}
                       {:name "Root Transform"
                        :description "A transform at root"}]
          (testing "Transform appears in unfiltered results"
            (let [items (->> (:data (mt/user-http-request :crowberto :get 200
                                                          "collection/root/items"
                                                          :namespace "transforms"))
                             (filter #(= "transform" (:model %))))]
              (is (= 1 (count items)))
              (is (= "transform" (:model (first items))))
              (is (= "Root Transform" (:name (first items))))))
          (testing "Transform appears when filtered by models=trans form"
            (let [items (:data (mt/user-http-request :crowberto :get 200
                                                     "collection/root/items"
                                                     :namespace "transforms"
                                                     :models "transform"))]
              (is (= 1 (count items)))
              (is (= transform-id (:id (first items))))))
          (testing "Transform NOT returned when filtering for other models only"
            (let [items (:data (mt/user-http-request :crowberto :get 200
                                                     "collection/root/items"
                                                     :namespace "transforms"
                                                     :models "card"))]
              (is (empty? items))))
          (testing "Non-admin users don't see transforms"
            (let [items (->> (:data (mt/user-http-request :rasta :get 200
                                                          "collection/root/items"
                                                          :namespace "transforms"))
                             (filter #(= "transform" (:model %))))]
              (is (empty? items)))))))))

(deftest transforms-appear-in-here-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (testing "GET /api/collection/:id/items"
      (testing "Transforms in a collection appear in its :here field"
        (mt/with-temp [:model/Collection {parent-id :id} {:name "Parent"
                                                          :namespace :transforms}
                       :model/Collection {child-id :id} {:name "Child"
                                                         :location (format "/%d/" parent-id)
                                                         :namespace :transforms}
                       :model/Transform _ {:name "Test Transform"
                                           :collection_id child-id}]
          ;; Check child collection shows transform in :here
          (let [child-coll (first (:data (mt/user-http-request :crowberto :get 200
                                                               (format "collection/%d/items" parent-id))))]
            (is (= ["transform"] (:here child-coll)))))))))

(deftest transforms-appear-in-below-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (testing "GET /api/collection/:id/items"
      (testing "Transforms in descendant collections appear in :below field"
        (mt/with-temp [:model/Collection {parent-id :id} {:name "Parent"
                                                          :namespace :transforms}
                       :model/Collection {child-id :id} {:name "Child"
                                                         :location (format "/%d/" parent-id)
                                                         :namespace :transforms}
                       :model/Collection {grandchild-id :id} {:name "Grandchild"
                                                              :location (format "/%d/%d/" parent-id child-id)
                                                              :namespace :transforms}
                       :model/Transform _ {:name "Nested Transform"
                                           :collection_id grandchild-id}]
          ;; Check child collection shows transform in :below
          (let [child-coll (first (:data (mt/user-http-request :crowberto :get 200
                                                               (format "collection/%d/items" parent-id))))]
            (is (= ["collection"] (:here child-coll)))
            (is (= ["transform"] (:below child-coll)))))))))

(deftest get-runs-sort-by-duration-test
  (testing "GET /api/transform/run supports sort-column=duration"
    (mt/with-premium-features #{}
      (mt/with-temp [:model/Transform     {tid :id}        {}
                     ;; 1s short run
                     :model/TransformRun  {short-id :id}   {:transform_id tid
                                                            :status :succeeded
                                                            :start_time #t "2026-01-01T00:00:00Z"
                                                            :end_time   #t "2026-01-01T00:00:01Z"
                                                            :run_method "cron"}
                     ;; 10s longer run
                     :model/TransformRun  {long-id :id}    {:transform_id tid
                                                            :status :succeeded
                                                            :start_time #t "2026-01-01T00:00:00Z"
                                                            :end_time   #t "2026-01-01T00:00:10Z"
                                                            :run_method "cron"}
                     ;; in-progress run (no end_time, no measurable duration)
                     :model/TransformRun  {running-id :id} {:transform_id tid
                                                            :status :started
                                                            :start_time #t "2026-01-01T00:00:00Z"
                                                            :end_time   nil
                                                            :is_active true
                                                            :run_method "cron"}]
        (let [run-id?      #{short-id long-id running-id}
              seed-runs    (fn [data] (filter (comp run-id? :id) data))]
          (testing "desc — longest completed runs first; in-progress (null duration) sinks to the bottom"
            (let [resp (mt/user-http-request :crowberto :get 200 "transform/run"
                                             :transform-ids [tid]
                                             :sort-column "duration"
                                             :sort-direction "desc")
                  ids  (map :id (seed-runs (:data resp)))]
              (is (= [long-id short-id running-id] ids))))
          (testing "asc — shortest completed runs first; in-progress run still last"
            (let [resp (mt/user-http-request :crowberto :get 200 "transform/run"
                                             :transform-ids [tid]
                                             :sort-column "duration"
                                             :sort-direction "asc")
                  ids  (map :id (seed-runs (:data resp)))]
              (is (= [short-id long-id running-id] ids))))
          (testing "unknown sort-column is rejected with a 400"
            (mt/user-http-request :crowberto :get 400 "transform/run"
                                  :sort-column "bogus"
                                  :sort-direction "asc")))))))

(deftest force-cancel-transform-run-endpoint-test
  (testing "POST /api/transform/:id/cancel?force=true"
    (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
      ;; A run that is active and that no process executes: what a process killed while it ran a transform leaves.
      (mt/with-temp [:model/Transform    {id :id}     {:source {:type  :query
                                                                :query (lib/query (mt/metadata-provider)
                                                                                  (lib.metadata/table (mt/metadata-provider)
                                                                                                      (mt/id :venues)))}}
                     :model/TransformRun {run-id :id} {:transform_id id
                                                       :status       :started
                                                       :is_active    true
                                                       :run_method   :manual
                                                       :start_time   (parse-instant "2025-09-01T10:00:00")}]
        (let [run    #(t2/select-one [:model/TransformRun :status :is_active :message] :id run-id)
              cancel (fn [user status & params]
                       (apply mt/user-http-request user :post status (format "transform/%s/cancel" id) params))]
          (testing "a cancel is only a request, which no process acts on, so the run stays active"
            (cancel :crowberto 204)
            (is (true? (:is_active (run))))
            (is (some? (transforms.core/running-run-for-transform-id id))))
          ;; Only EE has a user who may cancel a run and is not a superuser: a data analyst reaches the transforms
          ;; API with `advanced-permissions`, which no OSS build can have.
          (mt/when-ee-evailable
           (with-transform-db-perms!
             (mt/with-data-analyst-role! (mt/user->id :lucky)
               (testing "a user who may cancel a run may not force it unless they are a superuser"
                 (cancel :lucky 204)
                 (cancel :lucky 403 :force true)
                 (is (true? (:is_active (run))))))))
          (testing "a forced cancel finishes the run, so the transform can run again"
            (cancel :crowberto 204 :force true)
            (is (= {:status :canceled, :is_active nil, :message "Canceled by force"}
                   (run)))
            (is (nil? (transforms.core/running-run-for-transform-id id)))
            (is (not (t2/exists? :model/TransformRunCancelation :run_id run-id))))
          (testing "with no active run it is a 404, forced or not"
            (cancel :crowberto 404 :force true)))))))

;;; ------------------------------------------------------------
;;; DELETE /api/transform/collection/:id
;;; ------------------------------------------------------------

(deftest delete-transforms-folder-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (mt/with-temp [:model/Collection {folder-id :id}    {:name "Folder" :namespace :transforms}
                   :model/Collection {subfolder-id :id} {:name      "Subfolder"
                                                         :namespace :transforms
                                                         :location  (format "/%d/" folder-id)}
                   :model/Transform  {transform-id :id} {:collection_id folder-id}
                   :model/Transform  {nested-id :id}    {:collection_id subfolder-id}]
      (mt/user-http-request :crowberto :delete 204 (format "transform/collection/%d" folder-id))
      (testing "the folder, its subfolder and the transforms in them are gone"
        (is (false? (t2/exists? :model/Collection :id [:in [folder-id subfolder-id]])))
        (is (false? (t2/exists? :model/Transform :id [:in [transform-id nested-id]])))))))

(deftest delete-empty-transforms-folder-test
  (mt/with-temp [:model/Collection {folder-id :id} {:name "Folder" :namespace :transforms}]
    (mt/user-http-request :crowberto :delete 204 (format "transform/collection/%d" folder-id))
    (is (false? (t2/exists? :model/Collection :id folder-id)))))

(deftest delete-transforms-folder-rejects-other-collections-test
  (mt/with-temp [:model/Collection {collection-id :id} {:name "Not a transforms folder"}]
    (is (= "Only a transforms folder can be deleted this way."
           (mt/user-http-request :crowberto :delete 400 (format "transform/collection/%d" collection-id))))
    (is (t2/exists? :model/Collection :id collection-id))))

(mt/when-ee-evailable
 (deftest delete-transforms-folder-needs-write-permission-on-its-transforms-test
   (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting :audit-app}
     (mt/with-temp [:model/Collection {folder-id :id}    {:name "Folder" :namespace :transforms}
                    :model/Collection {subfolder-id :id} {:name      "Subfolder"
                                                          :namespace :transforms
                                                          :location  (format "/%d/" folder-id)}
                    :model/Transform  {transform-id :id} {:collection_id subfolder-id
                                                          :source        {:type          :python
                                                                          :source-tables []
                                                                          :body          "print(1)"}}]
       (let [url (format "transform/collection/%d" folder-id)]
         (testing "a user who is not a data analyst cannot delete the folder"
           (mt/user-http-request :rasta :delete 403 url)
           (is (t2/exists? :model/Transform :id transform-id)))
         (mt/with-data-analyst-role! (mt/user->id :lucky)
           (testing "an analyst cannot delete the folder while Python transforms are unavailable"
             (mt/user-http-request :lucky :delete 403 url)
             (is (t2/exists? :model/Collection :id subfolder-id))
             (is (t2/exists? :model/Transform :id transform-id))
             (testing "the audit log records the refused transform, as for the single delete"
               (is (=? {:topic    :write-permission-failure
                        :user_id  (mt/user->id :lucky)
                        :model    "Transform"
                        :model_id transform-id}
                       (mt/latest-audit-log-entry :write-permission-failure transform-id)))))
           (mt/with-premium-features #{:advanced-permissions :transforms-basic :transforms-python :hosting :audit-app}
             (testing "once Python transforms are available the analyst can delete the folder"
               (mt/user-http-request :lucky :delete 204 url)
               (is (false? (t2/exists? :model/Collection :id [:in [folder-id subfolder-id]])))
               (is (false? (t2/exists? :model/Transform :id transform-id)))))))))))

(deftest delete-transforms-folder-needs-write-permission-on-its-subfolders-test
  ;; A data analyst can write every transforms folder, so the case is a user without that role whose group got write
  ;; on the folder and only view on a subfolder.
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting :audit-app}
    (mt/with-temp [:model/Collection {folder-id :id}    {:name "Folder" :namespace :transforms}
                   :model/Collection {subfolder-id :id} {:name      "View-only subfolder"
                                                         :namespace :transforms
                                                         :location  (format "/%d/" folder-id)}]
      (let [url       (format "transform/collection/%d" folder-id)
            group-ids (t2/select-fn-set :group_id :model/PermissionsGroupMembership :user_id (mt/user->id :rasta))]
        (doseq [group-id group-ids]
          (perms/grant-collection-readwrite-permissions! group-id folder-id)
          (perms/revoke-collection-permissions! group-id subfolder-id)
          (perms/grant-collection-read-permissions! group-id subfolder-id))
        (testing "a user who can only view a subfolder cannot delete its parent folder"
          (mt/user-http-request :rasta :delete 403 url)
          (is (= 2 (t2/count :model/Collection :id [:in [folder-id subfolder-id]]))))
        (testing "with write permission on the subfolder the user can delete the folder"
          (doseq [group-id group-ids]
            (perms/grant-collection-readwrite-permissions! group-id subfolder-id))
          (mt/user-http-request :rasta :delete 204 url)
          (is (false? (t2/exists? :model/Collection :id [:in [folder-id subfolder-id]]))))))))

(defn- transforms-folder!
  "Insert a transforms folder with `n` subfolders, give All Users write on each, and return the folder's id and the
  subfolders' ids."
  [n prefix]
  (let [folder-id     (t2/insert-returning-pk! :model/Collection {:name (str prefix " folder") :namespace :transforms})
        subfolder-ids (t2/insert-returning-pks! :model/Collection (for [i (range n)]
                                                                    {:name      (str prefix " subfolder " i)
                                                                     :namespace :transforms
                                                                     :location  (format "/%d/" folder-id)}))]
    (doseq [collection-id (cons folder-id subfolder-ids)]
      (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection-id))
    [folder-id subfolder-ids]))

(deftest delete-transforms-folder-statement-count-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (mt/with-model-cleanup [:model/Collection]
      (let [statements (fn [n]
                         (let [[folder-id subfolder-ids] (transforms-folder! n (str "Statements " n))]
                           (t2/with-call-count [call-count]
                             (mt/user-http-request :rasta :delete 204 (format "transform/collection/%d" folder-id))
                             (u/prog1 (call-count)
                               (is (false? (t2/exists? :model/Collection :id [:in (cons folder-id subfolder-ids)])))))))]
        (statements 2)
        (testing "DELETE /api/transform/collection/:id costs as many statements for 10 subfolders as for 40"
          (is (= (statements 10) (statements 40))))
        (testing "a folder with one subfolder user can only view is not deleted"
          (let [[folder-id subfolder-ids] (transforms-folder! 3 "Refused")]
            (perms/revoke-collection-permissions! (perms-group/all-users) (second subfolder-ids))
            (perms/grant-collection-read-permissions! (perms-group/all-users) (second subfolder-ids))
            (mt/user-http-request :rasta :delete 403 (format "transform/collection/%d" folder-id))
            (is (= 4 (t2/count :model/Collection :id [:in (cons folder-id subfolder-ids)])))))))))

(mt/when-ee-evailable
 (deftest delete-transforms-folder-with-transforms-statement-count-test
   (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
     (mt/with-model-cleanup [:model/Collection :model/Transform]
       (mt/with-data-analyst-role! (mt/user->id :lucky)
         (with-transform-db-perms!
           (let [statements (fn [n]
                              (let [[folder-id] (transforms-folder! 0 (str "Transforms " n))
                                    ids         (t2/insert-returning-pks! :model/Transform
                                                                          (for [i (range n)]
                                                                            (assoc (mt/with-temp-defaults :model/Transform)
                                                                                   :name          (str "Transform " n " " i)
                                                                                   :collection_id folder-id)))]
                                (t2/with-call-count [call-count]
                                  (mt/user-http-request :lucky :delete 204 (format "transform/collection/%d" folder-id))
                                  (u/prog1 (call-count)
                                    (is (false? (t2/exists? :model/Transform :id [:in ids])))))))]
             (statements 2)
             (testing "DELETE /api/transform/collection/:id costs as many statements for 10 transforms as for 40"
               (is (= (statements 10) (statements 40)))))))))))

(deftest delete-transforms-folder-blocked-by-transform-without-premium-feature-test
  (mt/with-temp [:model/Collection {folder-id :id}    {:name "Folder" :namespace :transforms}
                 :model/Transform  {transform-id :id} {:collection_id folder-id}]
    (mt/with-premium-features #{}
      (testing "a transform whose premium feature is off blocks the delete of its folder, also for a superuser"
        (mt/user-http-request :crowberto :delete 403 (format "transform/collection/%d" folder-id))
        (is (t2/exists? :model/Collection :id folder-id))
        (is (t2/exists? :model/Transform :id transform-id))))))

(deftest transform-run-bookkeeping-records-no-audit-row-or-revision-test
  (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
    (mt/with-premium-features #{:transforms-basic :audit-app}
      (mt/with-temp [:model/Table {table-id :id} {}
                     :model/Transform {id :id} {:name "Bookkept"}]
        (let [audit-rows (fn [] (t2/count :model/AuditLog :model "Transform" :model_id id))
              revisions  (fn [] (t2/count :model/Revision :model "Transform" :model_id id))
              before     [(audit-rows) (revisions)]]
          (mt/with-current-user (mt/user->id :crowberto)
            (testing "a run saving its checkpoint and its target table"
              (transform.model/update-transforms! [{:id id :last_checkpoint_value "5"}])
              (transform.model/update-transforms! [{:id id :target_table_id table-id}])
              (is (= before [(audit-rows) (revisions)]))))
          (testing "resetting the checkpoint"
            (mt/user-http-request :crowberto :post 204 (format "transform/%s/reset-checkpoint" id))
            (is (nil? (t2/select-one-fn :last_checkpoint_value :model/Transform :id id)))
            (is (= before [(audit-rows) (revisions)])))
          (testing "an edit by a user still records"
            (mt/with-current-user (mt/user->id :crowberto)
              (transform.model/update-transforms! [{:id id :name "Renamed"}]))
            (is (= [(inc (first before)) (inc (second before))] [(audit-rows) (revisions)]))))))))

(deftest reverting-transform-keeps-computed-columns-test
  (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
    (mt/with-premium-features #{:transforms-basic}
      (mt/with-temp [:model/Table {table-id :id} {}
                     :model/Transform {id :id} {:name "Original"}]
        (mt/with-current-user (mt/user->id :crowberto)
          (transform.model/update-transforms! [{:id id :name "Edited"}]))
        (let [revision (t2/select-one :model/Revision :model "Transform" :model_id id {:order-by [[:id :desc]]})]
          (testing "a revision holds no computed column"
            (is (not-any? #(contains? (:object revision) %) [:last_checkpoint_value :target_table_id :table_dependencies])))
          (transform.model/update-transforms! [{:id id :last_checkpoint_value "9" :target_table_id table-id}])
          (mt/with-current-user (mt/user->id :crowberto)
            (transform.model/update-transforms! [{:id id :name "Edited again"}]))
          (testing "reverting an old revision that holds computed columns does not write them back"
            (let [legacy-id (t2/insert-returning-pk! :model/Revision
                                                     {:model "Transform" :model_id id :user_id (mt/user->id :crowberto)
                                                      :object (assoc (:object revision) :last_checkpoint_value "old" :target_table_id nil)
                                                      :is_creation false :is_reversion false})]
              (mt/user-http-request :crowberto :post 200 "revision/revert"
                                    {:entity "transform" :id id :revision_id legacy-id})
              (is (=? {:name "Edited" :last_checkpoint_value "9" :target_table_id table-id}
                      (t2/select-one :model/Transform :id id))))))))))

(deftest list-transforms-statement-count-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
      (mt/with-model-cleanup [:model/Transform]
        (with-transforms-api-users! [user]
          (with-transform-db-perms!
            (let [[few many] (transforms.tu/statements-at-two-sizes
                              (fn [n]
                                (transforms.tu/create-count-test-transforms! n)
                                #(mt/user-http-request user :get 200 "transform")))]
              (is (= few many)))))))))

(deftest list-transforms-different-queries-statement-count-test
  (testing "GET /api/transform runs as many statements for 3 transforms of different SQL as for 9"
    (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
      (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
        (mt/with-model-cleanup [:model/Transform]
          (with-transforms-api-users! [user]
            (with-transform-db-perms!
              (let [[few many] (transforms.tu/statements-at-two-sizes
                                (fn [n]
                                  (mt/with-current-user (mt/user->id :crowberto)
                                    (transform.model/create-transforms!
                                     (vec (transforms.tu/count-test-transform-rows
                                           n (lib/native-query (mt/metadata-provider) "SELECT 1 AS num")
                                           (fn [i] {:source {:type  :query
                                                             :query (lib/native-query (mt/metadata-provider)
                                                                                      (str "SELECT " i " AS num"))}})))))
                                  #(mt/user-http-request user :get 200 "transform")))]
                (is (= few many))))))))))

(deftest list-transforms-source-readable-matches-single-answer-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
      (mt/with-model-cleanup [:model/Transform]
        (with-transforms-api-users! [user]
          (mt/with-temp [:model/Database {other-db-id :id} {:engine :h2}]
            (with-transform-db-perms!
              (mt/with-db-perms-for-group! (perms-group/all-users) other-db-id {:perms/view-data      :blocked
                                                                                :perms/create-queries :no}
                (let [readable-query  (lib/native-query (mt/metadata-provider) "SELECT 1 AS num")
                      forbidden-query (lib/native-query (lib.metadata.jvm/application-database-metadata-provider other-db-id)
                                                        "SELECT 1 AS num")
                      [readable-ids forbidden-ids]
                      (mt/with-current-user (mt/user->id :crowberto)
                        (let [created (transform.model/create-transforms!
                                       (vec (concat (transforms.tu/count-test-transform-rows 2 readable-query nil)
                                                    (map #(update-in % [:target :name] str "_other")
                                                         (transforms.tu/count-test-transform-rows 1 forbidden-query nil)))))]
                          [(into #{} (map :id) (take 2 created)) (into #{} (map :id) (drop 2 created))]))
                      listed          (into {} (map (juxt :id :source_readable))
                                            (mt/user-http-request user :get 200 "transform"))]
                  (is (every? #(true? (get listed %)) readable-ids))
                  (is (every? #(= (= user :crowberto) (get listed %)) forbidden-ids)
                      "a superuser reads every source and a data analyst without access to the database does not"))))))))))

(mt/when-ee-evailable
 (deftest dag-transforms-statement-count-test
   (mt/with-premium-features #{:advanced-permissions :transforms-basic :transforms-python :hosting}
     (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
       (mt/with-model-cleanup [:model/Transform]
         (with-transforms-api-users! [user]
           (with-transform-db-perms!
             (let [[few many] (transforms.tu/statements-at-two-sizes
                               (fn [n]
                                 (let [seed-id (first (transforms.tu/create-count-test-transforms!
                                                       n {:source {:type :python :source-tables [] :body "pass"}}))]
                                   #(mt/user-http-request user :get 200 (format "transform/%d/dag-transforms" seed-id)
                                                          :direction "downstream")))
                               #(t2/update! (t2/table-name :model/Transform) {:table_dependencies nil}))]
               (is (= few many))))))))))

(deftest get-transform-target-table-can-write-test
  (testing "GET /api/transform/:id says whether the current user can change the metadata of the target table"
    (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
      (mt/with-premium-features #{:advanced-permissions :transforms-basic}
        (mt/with-temp [:model/Collection        {coll-id :id}      {:type "library-data" :is_remote_synced true}
                       :model/Table             {table-id :id}     {:db_id (mt/id) :schema "PUBLIC" :name "metadata_target"}
                       :model/TableUserSettings _                  {:table_id table-id :is_published true :collection_id coll-id}
                       :model/Transform         {transform-id :id} {:target {:type     "table"
                                                                             :schema   "PUBLIC"
                                                                             :name     "metadata_target"
                                                                             :database (mt/id)}}]
          (let [target-table (fn [user]
                               (:table (mt/user-http-request user :get 200 (str "transform/" transform-id))))]
            (testing "a superuser"
              (is (=? {:id table-id :can_write true} (target-table :crowberto))))
            (testing "a superuser, for a table published into synced content where synced content is read-only"
              (mt/with-dynamic-fn-redefs [remote-sync/current-worktree-read-only? (constantly true)]
                (is (=? {:id table-id :can_write false} (target-table :crowberto)))))
            (mt/when-ee-evailable
             (testing "a data analyst, who manages the metadata of every table"
               (mt/with-data-analyst-role! (mt/user->id :lucky)
                 (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/transforms     :yes
                                                                               :perms/create-queries :query-builder-and-native}
                   (is (=? {:id table-id :can_write true} (target-table :lucky)))))))))))))

(ns metabase-enterprise.transforms.api-test
  "EE-only tests for /api/transform feature gating."
  (:require
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.test :as mt]
   [metabase.transforms.test-util :refer [parse-instant]]))

(set! *warn-on-reflection* true)

(deftest list-transforms-404-without-feature-test
  (mt/with-premium-features #{:hosting}
    (mt/user-http-request :crowberto :get 403 "transform")))

;;; ------------------------------------------------------------
;;; Run List Sorting - TODO [OSS] - move this to OSS
;;; ------------------------------------------------------------

(deftest get-runs-sort-by-transform-name-test
  (testing "GET /api/transform/run - sort by transform-name"
    (mt/with-premium-features #{:transforms-basic}
      (mt/with-temp [:model/Transform    {transform-b-id :id} {:name "Transform B"}
                     :model/Transform    {transform-a-id :id} {:name "Transform A"}
                     :model/TransformRun {run-b-id :id}       {:transform_id transform-b-id}
                     :model/TransformRun {run-a-id :id}       {:transform_id transform-a-id}]
        (doseq [sort-direction [:asc :desc]]
          (testing (str sort-direction)
            (let [response (mt/user-http-request :crowberto :get 200 "transform/run"
                                                 :sort-column "transform-name"
                                                 :sort-direction sort-direction
                                                 :transform-ids [transform-a-id transform-b-id])]
              (is (= (cond-> [run-a-id run-b-id]
                       (= sort-direction :desc) reverse)
                     (->> response :data (map :id)))))))))))

(deftest get-runs-sort-stable-test
  (testing "GET /api/transform/run - sorting is stable when values are equal (tiebreaker by :id)"
    (mt/with-premium-features #{:transforms-basic}
      (mt/with-temp [:model/Transform    {transform-1-id :id} {:name "Same Name"}
                     :model/Transform    {transform-2-id :id} {:name "Same Name"}
                     :model/TransformRun {run-1-id :id}       {:transform_id transform-1-id}
                     :model/TransformRun {run-2-id :id}       {:transform_id transform-2-id}]
        (doseq [sort-direction [:asc :desc]]
          (testing (str sort-direction)
            (let [response (mt/user-http-request :crowberto :get 200 "transform/run"
                                                 :sort-column "transform-name"
                                                 :sort-direction sort-direction
                                                 :transform-ids [transform-1-id transform-2-id])]
              (is (= (cond-> [run-1-id run-2-id]
                       (= sort-direction :desc) reverse)
                     (->> response :data (map :id)))))))))))

(deftest get-runs-sort-by-start-time-test
  (testing "GET /api/transform/run - sort by start-time"
    (mt/with-premium-features #{:transforms-basic}
      (mt/with-temp [:model/Transform    {transform-id :id} {}
                     :model/TransformRun {earlier-run-id :id} {:transform_id transform-id
                                                               :start_time   (parse-instant "2025-01-01T00:00:00")}
                     :model/TransformRun {later-run-id :id}   {:transform_id transform-id
                                                               :start_time   (parse-instant "2025-01-02T00:00:00")}]
        (doseq [sort-direction [:asc :desc]]
          (testing (str sort-direction)
            (let [response (mt/user-http-request :crowberto :get 200 "transform/run"
                                                 :sort-column "start-time"
                                                 :sort-direction sort-direction
                                                 :transform-ids [transform-id])]
              (is (= (cond-> [earlier-run-id later-run-id]
                       (= sort-direction :desc) reverse)
                     (->> response :data (map :id)))))))))))

(deftest get-runs-sort-by-end-time-test
  (testing "GET /api/transform/run - sort by end-time"
    (mt/with-premium-features #{:transforms-basic}
      (mt/with-temp [:model/Transform    {transform-id :id} {}
                     :model/TransformRun {earlier-run-id :id} {:transform_id transform-id
                                                               :end_time     (parse-instant "2025-01-01T00:00:00")}
                     :model/TransformRun {later-run-id :id}   {:transform_id transform-id
                                                               :end_time     (parse-instant "2025-01-02T00:00:00")}]
        (doseq [sort-direction [:asc :desc]]
          (testing (str sort-direction)
            (let [response (mt/user-http-request :crowberto :get 200 "transform/run"
                                                 :sort-column "end-time"
                                                 :sort-direction sort-direction
                                                 :transform-ids [transform-id])]
              (is (= (cond-> [earlier-run-id later-run-id]
                       (= sort-direction :desc) reverse)
                     (->> response :data (map :id)))))))))))

(deftest get-runs-sort-by-run-method-test
  (testing "GET /api/transform/run - sort by run-method (translated names)"
    (mt/with-premium-features #{:transforms-basic}
      (mt/with-temp [:model/Transform    {transform-id :id}   {}
                     ;; "Manual" < "Schedule"
                     :model/TransformRun {manual-run-id :id}   {:transform_id transform-id :run_method "manual"}
                     :model/TransformRun {schedule-run-id :id} {:transform_id transform-id :run_method "cron"}]
        (doseq [sort-direction [:asc :desc]]
          (testing (str sort-direction)
            (let [response (mt/user-http-request :crowberto :get 200 "transform/run"
                                                 :sort-column "run-method"
                                                 :sort-direction sort-direction
                                                 :transform-ids [transform-id])]
              (is (= (cond-> [manual-run-id schedule-run-id]
                       (= sort-direction :desc) reverse)
                     (->> response :data (map :id)))))))))))

(deftest get-runs-sort-by-status-test
  (testing "GET /api/transform/run - sort by status (translated names)"
    (mt/with-premium-features #{:transforms-basic}
      (mt/with-temp [:model/Transform    {transform-id :id}        {}
                     ;; Sorted by translated name: "Canceled" < "Canceling" < "Failed" < "In progress" < "Success" < "Timeout"
                     :model/TransformRun {canceled-run-id :id}     {:transform_id transform-id :status "canceled"}
                     :model/TransformRun {canceling-run-id :id}    {:transform_id transform-id :status "canceling"}
                     :model/TransformRun {failed-run-id :id}       {:transform_id transform-id :status "failed"}
                     :model/TransformRun {in-progress-run-id :id}  {:transform_id transform-id :status "started"
                                                                    :is_active    true}
                     :model/TransformRun {success-run-id :id}      {:transform_id transform-id :status "succeeded"}
                     :model/TransformRun {timeout-run-id :id}      {:transform_id transform-id :status "timeout"}]
        (doseq [sort-direction [:asc :desc]]
          (testing (str sort-direction)
            (let [response (mt/user-http-request :crowberto :get 200 "transform/run"
                                                 :sort-column "status"
                                                 :sort-direction sort-direction
                                                 :transform-ids [transform-id])]
              (is (= (cond-> [canceled-run-id canceling-run-id failed-run-id
                              in-progress-run-id success-run-id timeout-run-id]
                       (= sort-direction :desc) reverse)
                     (->> response :data (map :id)))))))))))

(deftest get-runs-sort-by-transform-tags-test
  (testing "GET /api/transform/run - sort by transform-tags (first tag name)"
    (mt/with-premium-features #{:transforms-basic}
      (mt/with-temp [:model/TransformTag          {tag-a-id :id}       {:name "Tag A"}
                     :model/TransformTag          {tag-b-id :id}       {:name "Tag B"}
                     :model/TransformTag          {tag-ignored-id :id} {:name "Tag Ignored"}
                     ;; Transform with tags "Tag A" (pos 0) and "Tag Ignored" (pos 1) — sorted by first tag "Tag A"
                     :model/Transform             {transform-a-id :id} {:name "Transform A"}
                     :model/TransformTransformTag _                    {:transform_id transform-a-id :tag_id tag-a-id       :position 0}
                     :model/TransformTransformTag _                    {:transform_id transform-a-id :tag_id tag-ignored-id :position 1}
                     ;; Transform with tag "Tag B" (pos 0) — sorted by first tag "Tag B"
                     :model/Transform             {transform-b-id :id} {:name "Transform B"}
                     :model/TransformTransformTag _                    {:transform_id transform-b-id :tag_id tag-b-id :position 0}
                     :model/TransformRun          {run-a-id :id}       {:transform_id transform-a-id}
                     :model/TransformRun          {run-b-id :id}       {:transform_id transform-b-id}]
        (doseq [sort-direction [:asc :desc]]
          (testing (str sort-direction)
            (let [response (mt/user-http-request :crowberto :get 200 "transform/run"
                                                 :sort-column "transform-tags"
                                                 :sort-direction sort-direction
                                                 :transform-ids [transform-a-id transform-b-id])]
              (is (= (cond-> [run-a-id run-b-id]
                       (= sort-direction :desc) reverse)
                     (->> response :data (map :id)))))))))))

(deftest get-runs-sort-by-built-in-transform-tags-test
  (testing "GET /api/transform/run - sort by built-in transform-tags (translated names)"
    (mt/with-premium-features #{:transforms-basic}
      ;; Translated names alphabetically: "daily" < "hourly" < "monthly" < "weekly"
      (mt/with-temp [:model/TransformTag {tag-daily-id :id}
                     {:name "built-in-daily-fixture" :built_in_type "daily"}
                     :model/TransformTag {tag-hourly-id :id}
                     {:name "built-in-hourly-fixture" :built_in_type "hourly"}
                     :model/TransformTag {tag-monthly-id :id}
                     {:name "built-in-monthly-fixture" :built_in_type "monthly"}
                     :model/TransformTag {tag-weekly-id :id}
                     {:name "built-in-weekly-fixture" :built_in_type "weekly"}
                     :model/Transform {transform-daily-id :id} {}
                     :model/TransformTransformTag _ {:transform_id transform-daily-id
                                                     :tag_id       tag-daily-id
                                                     :position     0}
                     :model/Transform {transform-hourly-id :id} {}
                     :model/TransformTransformTag _ {:transform_id transform-hourly-id
                                                     :tag_id       tag-hourly-id
                                                     :position     0}
                     :model/Transform {transform-monthly-id :id} {}
                     :model/TransformTransformTag _ {:transform_id transform-monthly-id
                                                     :tag_id       tag-monthly-id
                                                     :position     0}
                     :model/Transform {transform-weekly-id :id} {}
                     :model/TransformTransformTag _ {:transform_id transform-weekly-id
                                                     :tag_id       tag-weekly-id
                                                     :position     0}
                     :model/TransformRun {daily-run-id :id}
                     {:transform_id transform-daily-id}
                     :model/TransformRun {hourly-run-id :id}
                     {:transform_id transform-hourly-id}
                     :model/TransformRun {monthly-run-id :id}
                     {:transform_id transform-monthly-id}
                     :model/TransformRun {weekly-run-id :id}
                     {:transform_id transform-weekly-id}]
        (doseq [sort-direction [:asc :desc]]
          (testing (str sort-direction)
            (let [response (mt/user-http-request :crowberto :get 200 "transform/run"
                                                 :sort-column "transform-tags"
                                                 :sort-direction sort-direction
                                                 :transform-ids [transform-daily-id transform-hourly-id
                                                                 transform-monthly-id transform-weekly-id])]
              (is (= (cond-> [daily-run-id hourly-run-id monthly-run-id weekly-run-id]
                       (= sort-direction :desc) reverse)
                     (->> response :data (map :id)))))))))))

(deftest get-runs-hydrate-collection-test
  (testing "GET /api/transform/run - hydrates collection on transform"
    (mt/with-premium-features #{:transforms-basic}
      (mt/with-temp [:model/Collection {collection-id :id} {:name "Subfolder" :namespace :transforms}
                     :model/Transform {transform-in-collection-id :id} {:collection_id collection-id}
                     :model/Transform {transform-in-root-id :id} {:collection_id nil}
                     :model/TransformRun {run-in-collection-id :id} {:transform_id transform-in-collection-id}
                     :model/TransformRun {run-in-root-id :id} {:transform_id transform-in-root-id}]
        (let [response (mt/user-http-request :crowberto :get 200 "transform/run"
                                             :transform-ids [transform-in-collection-id
                                                             transform-in-root-id])
              runs-by-id (m/index-by :id (:data response))]
          (testing "transform in explicit collection has that collection hydrated"
            (is (= "Subfolder"
                   (get-in (runs-by-id run-in-collection-id) [:transform :collection :name]))))
          (testing "transform in root collection has root collection hydrated"
            (is (= "Transforms"
                   (get-in (runs-by-id run-in-root-id) [:transform :collection :name])))))))))

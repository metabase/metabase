(ns metabase.transforms-rest.api.transform-tag-test
  "Tests for transform tag CRUD API endpoints."
  (:require
   [clojure.test :refer :all]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.transforms.models.transform-tag]
   [metabase.transforms.test-util :as transforms.tu :refer [with-transforms-api-users!]]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db :test-users))

(deftest create-tag-test
  (testing "POST /api/transform-tag"
    (mt/with-premium-features #{:advanced-permissions :transforms-basic}
      (with-transforms-api-users! [user]
        (testing "Creates a new tag with valid name"
          (let [tag-name (str "test-tag-" (u/generate-nano-id))
                response (mt/user-http-request user :post 200 "transform-tag"
                                               {:name tag-name})]
            (try
              (is (some? (:id response)))
              (is (= tag-name (:name response)))
              (is (some? (:created_at response)))
              (is (some? (:updated_at response)))
              ;; Clean up
              (finally
                (t2/delete! :model/TransformTag :id (:id response))))))
        (testing "Returns 400 for duplicate tag name"
          (mt/with-temp [:model/TransformTag tag {}]
            (is (string? (mt/user-http-request user :post 400 "transform-tag"
                                               {:name (:name tag)}))
                "Should return 400 with error message for duplicate name")))
        (testing "Returns validation error for empty name"
          (let [response (mt/user-http-request user :post "transform-tag"
                                               {:name ""})]
            (is (:errors response) "Should return validation errors for empty name"))
          (let [response (mt/user-http-request user :post "transform-tag"
                                               {:name "   "})]
            (is (:errors response) "Should return validation errors for blank name")))))))

(deftest update-tag-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic}
    (testing "PUT /api/transform-tag/:tag-id"
      (with-transforms-api-users! [user]
        (testing "Updates tag name successfully"
          (mt/with-temp [:model/TransformTag tag {}]
            (let [updated-name (str "updated-" (u/generate-nano-id))
                  response     (mt/user-http-request user :put 200
                                                     (str "transform-tag/" (:id tag))
                                                     {:name updated-name})]
              (is (= (:id tag) (:id response)))
              (is (= updated-name (:name response))))))
        (testing "Returns 404 for non-existent tag"
          (is (= "Not found."
                 (mt/user-http-request user :put 404
                                       "transform-tag/999999"
                                       {:name "new-name"}))))
        (testing "Returns 400 when updating to duplicate name"
          (mt/with-temp [:model/TransformTag existing-tag {}
                         :model/TransformTag tag-to-update {}]
            (is (string? (mt/user-http-request user :put 400
                                               (str "transform-tag/" (:id tag-to-update))
                                               {:name (:name existing-tag)}))
                "Should return 400 with error message for duplicate name")))))))

(deftest delete-tag-test
  (testing "DELETE /api/transform-tag/:tag-id"
    (mt/with-premium-features #{:advanced-permissions :transforms-basic}
      (with-transforms-api-users! [user]
        (testing "Deletes tag successfully"
          (mt/with-temp [:model/TransformTag tag {}]
            (is (t2/exists? :model/TransformTag :id (:id tag)))
            (mt/user-http-request user :delete 204 (str "transform-tag/" (:id tag)))
            (is (not (t2/exists? :model/TransformTag :id (:id tag))))))
        (testing "Returns 404 for non-existent tag"
          (is (= "Not found."
                 (mt/user-http-request user :delete 404
                                       "transform-tag/999999"))))))))

(deftest list-tags-test
  (testing "GET /api/transform-tag"
    (mt/with-premium-features #{:advanced-permissions :transforms-basic}
      (with-transforms-api-users! [user]
        (testing "Returns all tags ordered by name"
          (mt/with-temp [:model/TransformTag tag1 {:name "tag 1"}
                         :model/TransformTag tag2 {:name "tag 3"}
                         :model/TransformTag tag3 {:name "tag 2"}]
            (let [response (mt/user-http-request user :get 200 "transform-tag")
                  tag-names (map :name response)]
              ;; Should include our test tags
              (is (some #(= (:name tag1) %) tag-names))
              (is (some #(= (:name tag2) %) tag-names))
              (is (some #(= (:name tag3) %) tag-names))
              ;; Should be ordered alphabetically
              (is (= (sort tag-names) tag-names)))))))))

(deftest list-tags-say-whether-user-can-write-tag-test
  (testing "GET /api/transform-tag says whether the current user can write each tag"
    (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
      (mt/with-premium-features #{:advanced-permissions :transforms-basic}
        (mt/with-temp [:model/Transform             {transform-id :id} {}
                       :model/TransformTag          {tag-id :id}       {:name "tag write check"}
                       :model/TransformTransformTag _                  {:transform_id transform-id :tag_id tag-id :position 0}]
          (let [can-write (fn [user]
                            (:can_write (some #(when (= tag-id (:id %)) %)
                                              (mt/user-http-request user :get 200 "transform-tag"))))]
            (testing "a superuser"
              (is (true? (can-write :crowberto))))
            (mt/when-ee-evailable
             (mt/with-data-analyst-role! (mt/user->id :lucky)
               (testing "an analyst who writes every transform the tag holds"
                 (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/transforms     :yes
                                                                               :perms/create-queries :query-builder-and-native}
                   (is (true? (can-write :lucky)))))
               (testing "an analyst who does not write a transform the tag holds"
                 (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/transforms :no}
                   (is (false? (can-write :lucky)))))))))))))

(deftest tag-can-run-agrees-with-job-update-for-superuser-test
  (testing "GET /api/transform-tag gives a superuser can_run true on every tag that PUT /api/transform-job/:id accepts from them"
    (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
      (mt/with-premium-features #{:advanced-permissions :transforms-basic :transforms-python}
        (mt/with-temp [:model/Transform             {query-id :id}   {}
                       :model/Transform             {python-id :id}  {:source {:type :python :source-tables [] :body "pass"}
                                                                      :target {:type "table" :name "tag_can_run_python_target"}}
                       :model/TransformTag          {query-tag :id}  {:name "tag can run query"}
                       :model/TransformTag          {python-tag :id} {:name "tag can run python"}
                       :model/TransformTransformTag _                {:transform_id query-id :tag_id query-tag :position 0}
                       :model/TransformTransformTag _                {:transform_id python-id :tag_id python-tag :position 0}
                       :model/TransformJob          {job-id :id}     {:name "tag can run job" :schedule "0 0 0 * * ?"}]
          (let [can-run    (fn [tag-id]
                             (:can_run (some #(when (= tag-id (:id %)) %)
                                             (mt/user-http-request :crowberto :get 200 "transform-tag"))))
                add-to-job (fn [tag-id]
                             (mt/user-http-request :crowberto :put 200 (str "transform-job/" job-id) {:tag_ids [tag-id]}))]
            (testing "where synced content is editable and every transform type is available"
              (is (true? (can-run query-tag)))
              (is (true? (can-run python-tag))))
            (testing "where synced content is read-only"
              (mt/with-dynamic-fn-redefs [remote-sync/current-worktree-read-only? (constantly true)]
                (is (=? {:tag_ids [query-tag]} (add-to-job query-tag)))
                (is (true? (can-run query-tag)))))
            (testing "on the tag of a Python transform while Python transforms are unavailable"
              (mt/with-premium-features #{:advanced-permissions :transforms-basic}
                (is (=? {:tag_ids [python-tag]} (add-to-job python-tag)))
                (is (true? (can-run python-tag)))))))))))

(deftest permissions-test
  (testing "Transform tag endpoints require data-analyst permissions"
    (mt/with-premium-features #{:advanced-permissions :transforms-basic}
      (testing "POST /api/transform-tag"
        (is (string? (mt/user-http-request :rasta :post 403 "transform-tag"
                                           {:name "test"}))))
      (testing "GET /api/transform-tag"
        (is (string? (mt/user-http-request :rasta :get 403 "transform-tag"))))
      (testing "PUT /api/transform-tag/:tag-id"
        (is (string? (mt/user-http-request :rasta :put 403 "transform-tag/1"
                                           {:name "test"}))))
      (testing "DELETE /api/transform-tag/:tag-id"
        (is (string? (mt/user-http-request :rasta :delete 403 "transform-tag/1")))))))

(deftest tag-entity-id-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic}
    (testing "PUT and DELETE /api/transform-tag/:tag-id accept an entity id"
      (with-transforms-api-users! [user]
        (mt/with-temp [:model/TransformTag {tag-id :id entity-id :entity_id} {}]
          (let [new-name (str "renamed-" (u/generate-nano-id))]
            (testing "PUT"
              (is (=? {:id tag-id :name new-name}
                      (mt/user-http-request user :put 200 (str "transform-tag/" entity-id) {:name new-name})))))
          (testing "an unknown entity id is a 404"
            (is (= "Not found."
                   (mt/user-http-request user :delete 404 "transform-tag/aaaaaaaaaaaaaaaaaaaaa"))))
          (testing "DELETE"
            (mt/user-http-request user :delete 204 (str "transform-tag/" entity-id))
            (is (not (t2/exists? :model/TransformTag :id tag-id)))))))))

(deftest list-tags-statement-count-test
  (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
    (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
      (mt/with-model-cleanup [:model/Transform :model/TransformTag]
        (with-transforms-api-users! [user]
          (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/transforms     :yes
                                                                        :perms/create-queries :query-builder-and-native}
            (let [[few many] (transforms.tu/statements-at-two-sizes
                              (fn [n]
                                (t2/delete! :model/TransformTag :name [:like "count test tag%"])
                                (let [tag-ids (vec (t2/insert-returning-pks! :model/TransformTag
                                                                             (for [i (range n)] {:name (str "count test tag " i)})))]
                                  (transforms.tu/create-count-test-transforms! n (fn [i] {:tag_ids [(nth tag-ids i)]})))
                                #(mt/user-http-request user :get 200 "transform-tag")))]
              (is (= few many)))))))))

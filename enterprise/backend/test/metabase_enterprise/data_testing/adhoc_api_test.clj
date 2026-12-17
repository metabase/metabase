(ns metabase-enterprise.data-testing.adhoc-api-test
  "Tests for `POST /api/ee/data-test-run/adhoc`: the transform tests of a serialization archive, run with nothing
  saved."
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase.lib.core :as lib]
   [metabase.test :as mt]
   [metabase.util.compress :as u.compress]
   [metabase.util.yaml :as yaml]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- post-archive
  "The response of `user` sending `entities`, a map from a path to an entity, to the ad hoc run endpoint, as an
  archive of YAML files."
  [user status entities]
  (mt/user-http-request user :post status "ee/data-test-run/adhoc"
                        {:request-options {:headers {"content-type" "multipart/form-data"}}}
                        {:file (u.compress/tgz-bytes
                                (update-vals (update-keys entities #(str "export/" %))
                                             #(.getBytes ^String (yaml/generate-string %) "UTF-8")))}))

(def ^:private transform-eid "adhocPeopleSummary001")

(defn- transform-entity
  "A Transform as an export writes it, selecting the people with a name into `people_summary`, its database named."
  []
  (let [{:keys [schema name]} (data-testing.test-util/table-ref :people)
        db-name               (:name (mt/db))]
    {:name        "People summary"
     :entity_id   transform-eid
     :creator_id  "someone@example.com"
     :source      {:type  "query"
                   :query {:lib/type "mbql/query"
                           :database db-name
                           :stages   [{:lib/type "mbql.stage/native"
                                       :native   (str "SELECT id, name FROM "
                                                      (data-testing.test-util/qualified schema name)
                                                      " WHERE name IS NOT NULL")}]}}
     :target      {:type "table" :database db-name :schema schema :name "people_summary"}
     :tags        []
     :indexes     []
     :serdes/meta [{:model "Transform"}]}))

(defn- people-input
  "An input standing in for the people table with `rows`, or with the rows of the fixture `fixture-id`."
  [rows-or-fixture-id]
  (let [table (data-testing.test-util/table-ref :people)]
    (if (string? rows-or-fixture-id)
      {:table table :format "fixture" :fixture_id rows-or-fixture-id}
      {:table   table
       :format  "rows"
       :columns (data-testing.test-util/id+name)
       :rows    rows-or-fixture-id})))

(defn- test-entity
  "A TransformTest as an export writes it, of the transform `subject-eid`."
  [eid subject-eid inputs expectations]
  {:name         eid
   :entity_id    eid
   :creator_id   "someone@example.com"
   :transform_id subject-eid
   :inputs       inputs
   :expectations expectations
   :serdes/meta  [{:model "TransformTest"}]})

(defn- no-null-names
  "An expectation that no row of the output has a null name."
  []
  {:type "empty"
   :name "no null names"
   :sql  (str "SELECT * FROM " (data-testing.test-util/qualified (:schema (data-testing.test-util/table-ref :people))
                                                                 "people_summary")
              " WHERE name IS NULL")})

(defn- only-ann
  "An expectation that the output is Ann's row alone."
  []
  {:type    "equals"
   :name    "only Ann"
   :format  "rows"
   :columns (data-testing.test-util/id+name)
   :rows    [{"id" 1 "name" "Ann"}]})

(defn- row-counts
  "The number of rows of each model an ad hoc run must not write."
  []
  (into {}
        (map (fn [model] [model (t2/count model)]))
        [:model/Transform :model/TransformTest :model/TestFixture :model/DataTestRun :model/Revision
         :model/AuditLog]))

(deftest adhoc-run-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
      (let [ann+nobody [{"id" 1 "name" "Ann"} {"id" 2 "name" nil}]
            ann+bob    [{"id" 1 "name" "Ann"} {"id" 2 "name" "Bob"}]
            fixture    {:name        "people"
                        :entity_id   "adhocFixturePeople001"
                        :creator_id  "someone@example.com"
                        :format      "rows"
                        :columns     (data-testing.test-util/id+name)
                        :rows        ann+bob
                        :serdes/meta [{:model "TestFixture"}]}
            dir        "collections/transforms/people_summary/"
            before     (row-counts)
            response   (post-archive
                        :crowberto 200
                        {"collections/transforms/people_summary.yaml"
                         (transform-entity)
                         (str dir "a_passes.yaml")
                         (test-entity "adhocTestPasses000001" transform-eid
                                      [(people-input ann+nobody)] [(no-null-names)])
                         (str dir "b_fails.yaml")
                         (test-entity "adhocTestFails0000001" transform-eid
                                      [(people-input "adhocFixturePeople001")] [(only-ann)])
                         (str dir "c_refused.yaml")
                         (test-entity "adhocTestRefused00001" transform-eid [] [(no-null-names)])
                         (str dir "d_missing.yaml")
                         (test-entity "adhocTestMissing00001" "adhocNoSuchTransform1" [] [(no-null-names)])
                         "data_test_fixtures/people.yaml"
                         fixture})]
        (testing "each test of the archive runs against the archive's transform, in file order"
          (is (=? {:status  "failed"
                   :results [{:test_type "transform"
                              :entity_id "adhocTestPasses000001"
                              :file      (str dir "a_passes.yaml")
                              :subject   {:entity_id transform-eid :from "archive"}
                              :status    "passed"
                              :result    {:status       "passed"
                                          :expectations [{:name "no null names" :status "passed"}]}}
                             {:entity_id "adhocTestFails0000001"
                              :status    "failed"
                              :result    {:status       "failed"
                                          :expectations [{:name       "only Ann"
                                                          :status     "failed"
                                                          :extra-rows [{:id 2 :name "Bob"}]}]}}
                             {:entity_id "adhocTestRefused00001"
                              :status    "refused"
                              :error     {:error_code "transform-test.missing-inputs"}}
                             {:entity_id "adhocTestMissing00001"
                              :subject   {:entity_id "adhocNoSuchTransform1" :from nil}
                              :status    "missing"}]}
                  response)))
        (testing "saves nothing"
          (is (= before (row-counts))))))))

(deftest adhoc-run-instance-subject-test
  (testing "a test whose transform is not in the archive runs against this instance's transform"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (let [{:keys [schema name]} (data-testing.test-util/table-ref :people)]
          (mt/with-temp [:model/Transform _ {:entity_id transform-eid
                                             :name      "People summary"
                                             :source    {:type  :query
                                                         :query (lib/native-query
                                                                 (mt/metadata-provider)
                                                                 (str "SELECT id, name FROM "
                                                                      (data-testing.test-util/qualified schema name)))}
                                             :target    {:type "table" :schema schema :name "people_summary"
                                                         :database (mt/id)}}]
            (is (=? {:status  "passed"
                     :results [{:subject {:entity_id transform-eid :from "instance"}
                                :status  "passed"}]}
                    (post-archive :crowberto 200
                                  {"collections/transforms/people_summary/passes.yaml"
                                   (test-entity "adhocTestPasses000001" transform-eid
                                                [(people-input [{"id" 1 "name" "Ann"}])]
                                                [(no-null-names)])})))))))))

(deftest adhoc-run-refusals-test
  (let [archive {"collections/transforms/people_summary/passes.yaml"
                 (test-entity "adhocTestPasses000001" transform-eid [] [(no-null-names)])}]
    (testing "needs the transforms-testing feature"
      (mt/with-premium-features #{}
        (mt/assert-has-premium-feature-error "Transforms Testing" (post-archive :crowberto 402 archive))))
    (mt/with-premium-features #{:transforms-testing}
      (testing "superusers only"
        (post-archive :rasta 403 archive))
      (testing "an entity that does not match its model's schema is a 422"
        (post-archive :crowberto 422 (update-vals archive #(dissoc % :expectations)))))))

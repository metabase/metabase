(ns metabase-enterprise.data-testing.adhoc-api-test
  "Tests for `POST /api/ee/data-test-run/adhoc`: the transform tests of a serialization archive, run with nothing
  saved."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase.analytics.snowplow-test :as snowplow-test]
   [metabase.lib.core :as lib]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.compress :as u.compress]
   [metabase.util.json :as json]
   [metabase.util.yaml :as yaml]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

;; The tests count app DB rows before their first request.
(use-fixtures :once (fixtures/initialize :db :test-users))

(defn- archive-bytes
  "`entities`, a map from a path to an entity, as an archive of YAML files."
  ^bytes [entities]
  (u.compress/tgz-bytes
   (update-vals (update-keys entities #(str "export/" %))
                #(.getBytes ^String (yaml/generate-string %) "UTF-8"))))

(defn- post-parts
  "The response of `user` sending `parts`, `[name value]` pairs, to the ad hoc run endpoint as a multipart request."
  [user status parts]
  (mt/user-http-request user :post status "ee/data-test-run/adhoc"
                        {:request-options {:headers {"content-type" "multipart/form-data"}}}
                        parts))

(defn- post-archive
  "The response of `user` sending `entities`, a map from a path to an entity, to the ad hoc run endpoint, as an
  archive of YAML files, with no `tests` field."
  [user status entities]
  (post-parts user status [[:file (archive-bytes entities)]]))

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

(def ^:private card-test-entity
  "A CardTest as an export writes it, of a card that no instance needs to have: ad hoc runs refuse card tests."
  {:name         "a card test"
   :entity_id    "adhocCardTest00000001"
   :creator_id   "someone@example.com"
   :card_id      "adhocSomeCard00000001"
   :inputs       []
   :expectations [{:type "empty" :name "nothing" :sql "SELECT 1 WHERE 1 = 0"}]
   :serdes/meta  [{:model "CardTest"}]})

(def ^:private card-test-result
  "The result of [[card-test-entity]] in an ad hoc run."
  {:test_type "card"
   :entity_id "adhocCardTest00000001"
   :subject   {:entity_id "adhocSomeCard00000001" :from nil}
   :status    "refused"
   :error     {:error_code "card-test.unsupported-test-type"}})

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
         :model/AuditLog :model/Database :model/Table :model/Field]))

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
            ;; Built before the counts, since building it can load the test data.
            archive    {"collections/transforms/people_summary.yaml"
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
                        (str dir "e_card.yaml")
                        card-test-entity
                        "data_test_fixtures/people.yaml"
                        fixture}
            selecting  (fn [eids]
                         (post-parts :crowberto 200 [[:file (archive-bytes archive)] [:tests (json/encode eids)]]))
            before     (row-counts)
            [response selected passing events]
            (snowplow-test/with-fake-snowplow-collector
              [(post-archive :crowberto 200 archive)
               (selecting ["adhocTestFails0000001" "adhocNoSuchTest000001"])
               (selecting ["adhocTestPasses000001"])
               (snowplow-test/pop-event-data-and-user-id!)])]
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
                              :status    "missing"}
                             card-test-result]}
                  response)))
        (testing "with `tests`, only those tests run, against the whole archive's transforms and fixtures"
          (is (=? {:status  "failed"
                   :results [{:entity_id "adhocTestFails0000001"
                              :subject   {:entity_id transform-eid :from "archive"}
                              :status    "failed"
                              :result    {:expectations [{:name "only Ann" :extra-rows [{:id 2 :name "Bob"}]}]}}
                             {:entity_id "adhocNoSuchTest000001"
                              :status    "missing"
                              :error     {:message "The archive has no test with entity id adhocNoSuchTest000001."}}]}
                  selected))
          (is (=? {:status  "passed"
                   :results [{:entity_id "adhocTestPasses000001" :status "passed"}]}
                  passing)))
        (testing "without `health`, no health"
          (is (not (contains? response :health))))
        (testing "saves nothing and sends no event"
          (is (= before (row-counts)))
          (is (empty? events)))))))

(defn- health-transform-entity
  "A Transform as an export writes it, keeping the people with an id over 1 and a name."
  []
  (let [{:keys [schema name]} (data-testing.test-util/table-ref :people)
        db-name               (:name (mt/db))]
    (assoc (transform-entity)
           :name      "Named people after the first"
           :entity_id "adhocHealthPeople0001"
           :source    {:type  "query"
                       :query {:lib/type "mbql/query"
                               :database db-name
                               :stages   [{:lib/type "mbql.stage/native"
                                           :native   (str "SELECT id, name FROM "
                                                          (data-testing.test-util/qualified schema name)
                                                          " WHERE id > 1 AND name IS NOT NULL")}]}}
           :target    {:type "table" :database db-name :schema schema :name "named_people"})))

(defn- mbql-transform-entity
  "A Transform as an export writes it, whose query is MBQL: every person."
  []
  (let [{:keys [schema name]} (data-testing.test-util/table-ref :people)
        db-name               (:name (mt/db))]
    (assoc (transform-entity)
           :name      "Everyone"
           :entity_id "adhocMbqlPeople000001"
           :source    {:type  "query"
                       :query {:lib/type "mbql/query"
                               :database db-name
                               :stages   [{:lib/type "mbql.stage/mbql" :source-table [db-name schema name]}]}}
           :target    {:type "table" :database db-name :schema schema :name "everyone"})))

(defn- only-bob
  "An expectation that the output is Bob's row alone."
  []
  {:type    "equals"
   :name    "only Bob"
   :format  "rows"
   :columns (data-testing.test-util/id+name)
   :rows    [{"id" 2 "name" "Bob"}]})

(defn- mutant-result
  "The mutant with `id` in the health entry `health`."
  [health id]
  (some #(when (= id (:id %)) %) (:results health)))

(deftest adhoc-run-health-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
      (let [dir     "collections/transforms/"
            ;; Built before the counts, since building it can load the test data.
            archive {(str dir "a_named_people.yaml")
                     (health-transform-entity)
                     (str dir "a_named_people/keeps_bob.yaml")
                     (test-entity "adhocHealthTest000001" "adhocHealthPeople0001"
                                  [(people-input [{"id" 2 "name" "Bob"} {"id" 3 "name" nil}])] [(only-bob)])
                     (str dir "b_people_summary.yaml")
                     (transform-entity)
                     (str dir "b_people_summary/fails.yaml")
                     (test-entity "adhocTestFails0000001" transform-eid
                                  [(people-input [{"id" 1 "name" "Ann"} {"id" 2 "name" "Bob"}])] [(only-ann)])
                     (str dir "c_everyone.yaml")
                     (mbql-transform-entity)
                     (str dir "c_everyone/anything.yaml")
                     (test-entity "adhocTestMbql00000001" "adhocMbqlPeople000001" [] [(no-null-names)])}
            before  (row-counts)
            [response events]
            (snowplow-test/with-fake-snowplow-collector
              [(post-parts :crowberto 200 [[:file (archive-bytes archive)] [:health "true"]])
               (snowplow-test/pop-event-data-and-user-id!)])
            [measured baseline mbql] (:health response)]
        (testing "a SQL transform whose tests pass gets each mutant's verdict and its catch rate"
          (is (=? {:subject    {:entity_id "adhocHealthPeople0001" :from "archive"}
                   :tests      ["adhocHealthTest000001"]
                   :status     "measured"
                   :enumerated 7
                   :mutants    7
                   :killed     5
                   :survived   2
                   :invalid    0
                   :catch_rate (/ 5.0 7)}
                  measured))
          (testing "no input row has id 1, so the edits at that boundary survive"
            (is (= {"drop-where@9"           "killed"
                    "and-to-or@10"           "killed"
                    "drop-conjunct@10.0"     "killed"
                    "comparison-boundary@11" "survived"
                    "shift-number@14"        "killed"
                    "is-null-flip@15"        "killed"
                    "drop-conjunct@10.1"     "survived"}
                   (into {} (map (juxt :id :verdict)) (:results measured)))))
          (testing "a killed mutant names the test and the expectation that caught it"
            (is (=? {:operator  "is-null-flip"
                     :caught_by [{:test_entity_id "adhocHealthTest000001" :expectations ["only Bob"]}]}
                    (mutant-result measured "is-null-flip@15"))))
          (testing "a survivor's diff shows the one edit"
            (is (str/includes? (:diff (mutant-result measured "comparison-boundary@11"))
                               "+  id >= 1 AND name IS NOT NULL"))))
        (testing "a transform whose tests do not all pass gets no catch rate"
          (is (=? {:subject {:entity_id transform-eid}
                   :status  "not_measured"
                   :reason  {:code "baseline-not-green"}}
                  baseline)))
        (testing "an MBQL transform gets no catch rate yet"
          (is (=? {:subject {:entity_id "adhocMbqlPeople000001"}
                   :status  "not_measured"
                   :reason  {:code "not-native-sql"}}
                  mbql)))
        (testing "saves nothing and sends no event"
          (is (= before (row-counts)))
          (is (empty? events)))))))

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
        (post-archive :crowberto 422 (update-vals archive #(dissoc % :expectations))))
      (testing "`tests` that is an empty array, or not a JSON array of entity ids, is a 400"
        (doseq [tests ["[]" "adhocTestPasses000001" "[\"\"]" "{\"a\": 1}"]]
          (testing tests
            (post-parts :crowberto 400 [[:file (archive-bytes archive)] [:tests tests]])))))))

(deftest adhoc-run-selection-test
  (testing "`tests` naming only an entity id the archive lacks runs none of its tests and reports that id missing"
    (mt/with-premium-features #{:transforms-testing}
      (is (=? {:status  "failed"
               :results [{:entity_id "adhocNoSuchTest000001"
                          :status    "missing"}]}
              (post-parts :crowberto 200
                          [[:file (archive-bytes {"collections/cards/a_card/a_card_test.yaml" card-test-entity})]
                           [:tests (json/encode ["adhocNoSuchTest000001"])]]))))))

(deftest adhoc-run-other-test-types-test
  (testing "an archive whose only tests are of a type ad hoc runs do not run yet fails, rather than passing empty"
    (mt/with-premium-features #{:transforms-testing}
      (is (=? {:status  "failed"
               :results [card-test-result]}
              (post-archive :crowberto 200 {"collections/cards/a_card/a_card_test.yaml" card-test-entity}))))))

(deftest adhoc-run-creates-no-metadata-test
  (testing "an archive transform naming a database, table and field this instance lacks creates none of them"
    (mt/with-premium-features #{:transforms-testing}
      (let [table   ["No such database" "PUBLIC" "NO_SUCH_TABLE"]
            ;; Built before the counts, since building it can load the test data.
            archive {"collections/transforms/people_summary.yaml"
                     (assoc (transform-entity)
                            :source {:type  "query"
                                     :query {:lib/type "mbql/query"
                                             :database (first table)
                                             :stages   [{:lib/type     "mbql.stage/mbql"
                                                         :source-table table
                                                         :fields       [["field" {} (conj table "NO_SUCH_FIELD")]]}]}}
                            :target {:type "table" :database (first table) :schema "PUBLIC" :name "out"})
                     "collections/transforms/people_summary/a_test.yaml"
                     (test-entity "adhocTestPasses000001" transform-eid [] [(no-null-names)])}
            before  (row-counts)]
        (is (=? {:status  "failed"
                 :results [{:subject {:entity_id transform-eid :from "archive"}
                            :status  "error"}]}
                (post-archive :crowberto 200 archive)))
        (is (= before (row-counts)))))))

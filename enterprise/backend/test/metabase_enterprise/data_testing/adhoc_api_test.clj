(ns metabase-enterprise.data-testing.adhoc-api-test
  "Tests for `POST /api/ee/data-test-run/adhoc`: the transform tests of a serialization archive, run with nothing
  saved."
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.data-testing.adhoc :as data-testing.adhoc]
   [metabase-enterprise.data-testing.fixture :as data-testing.fixture]
   [metabase-enterprise.data-testing.runner :as data-testing.runner]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase-enterprise.serialization.core :as ee.serialization]
   [metabase.analytics.snowplow-test :as snowplow-test]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.sql-tools.core :as sql-tools]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.util.dynamic-redefs :as dynamic-redefs]
   [metabase.util.compress :as u.compress]
   [metabase.util.json :as json]
   [metabase.util.yaml :as yaml]
   [toucan2.core :as t2]
   [toucan2.pipeline :as t2.pipeline])
  (:import
   (java.util.concurrent TimeoutException)))

(set! *warn-on-reflection* true)

;; Initialize the app DB here, so that the first request does not change the row counts the tests take before it.
(use-fixtures :once (fixtures/initialize :db :test-users))

(defn- tgz
  "A `.tgz` of `files`, a map from a path in the archive to an entity, written as YAML, or to a string, written as
  given."
  ^bytes [files]
  (u.compress/tgz-bytes
   (update-vals files (fn [content]
                        (.getBytes ^String (if (string? content) content (yaml/generate-string content)) "UTF-8")))))

(defn- archive-bytes
  "`entities`, a map from a path to an entity or to the text of its file, as an archive of the directory `export`."
  ^bytes [entities]
  (tgz (update-keys entities #(str "export/" %))))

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

(defn- run-below-endpoint!
  "What [[data-testing.adhoc/run-archive!]] returns for the archive of `entities`, with test health when `health?`, as
  the current user and without the endpoint's superuser check."
  [entities health?]
  (let [file (java.io.File/createTempFile "adhoc-api-test" ".tgz")]
    (io/copy (archive-bytes entities) file)
    (ee.serialization/do-with-unpacked {:tempfile file}
                                       #(data-testing.adhoc/run-archive! (ee.serialization/ingest-yaml %)
                                                                         {:selection :all :health? health?}))))

;; The archive files in these tests name their database and tables, as an export writes them, which lib does not build.
(defn- transform-entity
  "A Transform as an export writes it, selecting the people with a name into `people_summary`, its database given by
  name."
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
  "An input standing in for the people table: with `rows-or-fixture-id` as its rows, or, when it is a string, with the
  rows of the fixture of that entity id."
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
  "The number of rows of each model to which an ad hoc run must not add a row or from which it must not remove one."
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
               (selecting ["adhocTestFails0000001" "adhocNoSuchTest000001" "adhocTestFails0000001"])
               (selecting ["adhocTestPasses000001"])
               (snowplow-test/pop-event-data-and-user-id!)])]
        (testing "each test file of the archive has a result, in file order"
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
        (testing "with `tests`, only those tests run, each once, against the whole archive's transforms and fixtures"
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
        (testing "adds or removes no row of the models it must not write, and sends no event"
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
          (is (=? {:subject    {:entity_id "adhocHealthPeople0001"
                                :name      "Named people after the first"
                                :from      "archive"
                                :file      "collections/transforms/a_named_people.yaml"}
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
                    "drop-conjunct@10.0"     "survived"
                    "comparison-boundary@11" "survived"
                    "shift-number@14"        "killed"
                    "is-null-flip@15"        "killed"
                    "drop-conjunct@10.1"     "killed"}
                   (into {} (map (juxt :id :verdict)) (:results measured)))))
          (testing "a killed mutant names the test and the expectation that caught it"
            (is (=? {:operator  "is-null-flip"
                     :caught_by [{:test_entity_id "adhocHealthTest000001" :expectations ["only Bob"]}]}
                    (mutant-result measured "is-null-flip@15"))))
          (testing "a survivor's diff shows the one edit"
            (is (str/includes? (:diff (mutant-result measured "comparison-boundary@11"))
                               "+  id >= 1 AND name IS NOT NULL"))))
        (testing "a transform whose tests do not all pass gets no catch rate"
          (is (=? {:subject {:entity_id transform-eid
                             :name      "People summary"
                             :file      "collections/transforms/b_people_summary.yaml"}
                   :status  "not_measured"
                   :reason  {:code "baseline-not-green"}}
                  baseline)))
        (testing "an MBQL transform gets no catch rate yet"
          (is (=? {:subject {:entity_id "adhocMbqlPeople000001"}
                   :status  "not_measured"
                   :reason  {:code "not-native-sql"}}
                  mbql)))
        (testing "adds or removes no row of the models it must not write, and sends no event"
          (is (= before (row-counts)))
          (is (empty? events)))))))

(defn- health-archive
  "An archive of the SQL transform that keeps the named people after the first, with one test of it, which passes."
  []
  {"collections/transforms/a_named_people.yaml"
   (health-transform-entity)
   "collections/transforms/a_named_people/keeps_bob.yaml"
   (test-entity "adhocHealthTest000001" "adhocHealthPeople0001"
                [(people-input [{"id" 2 "name" "Bob"} {"id" 3 "name" nil}])] [(only-bob)])})

(deftest adhoc-run-health-not-measured-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
      (let [archive      (health-archive)
            mutants      (dynamic-redefs/original-fn #'sql-tools/mutants)
            post-health  #(post-parts :crowberto 200 [[:file (archive-bytes archive)] [:health "true"]])
            not-measured (fn [code message]
                           {:results [{:entity_id "adhocHealthTest000001" :status "passed"}]
                            :health  [{:subject {:entity_id "adhocHealthPeople0001"}
                                       :status  "not_measured"
                                       :reason  {:code code :message message}}]})]
        (testing "a failure making the mutants, such as a timeout, costs the subject its catch rate, not the request"
          (mt/with-dynamic-fn-redefs [sql-tools/mutants
                                      (fn [& _] (throw (TimeoutException. "SQL parsing timed out after 30000ms")))]
            (is (=? (not-measured "mutants-failed" #".*timed out after 30000ms")
                    (post-health)))))
        (testing "SQL the parser cannot read gets no catch rate"
          (mt/with-dynamic-fn-redefs [sql-tools/mutants (fn [driver _sql n] (mutants driver "SELECT FROM WHERE (" n))]
            (is (=? (not-measured "unparseable" #"(?s)The SQL of the transform could not be parsed: .*")
                    (post-health)))))
        (testing "a test that fails on the SQL as the mutants render it, before any edit, leaves the subject unmeasured"
          (mt/with-dynamic-fn-redefs [sql-tools/mutants (fn [driver sql n]
                                                          (update (mutants driver sql n) :original
                                                                  str/replace " AND name IS NOT NULL" ""))]
            (is (=? (not-measured "control-not-green" string?)
                    (post-health)))))))))

(deftest adhoc-run-health-stops-on-interrupt-test
  (testing "an interrupt during a health run stops the request, and is not read as an invalid run"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (let [run-adhoc-test! (dynamic-redefs/original-fn #'data-testing.runner/run-adhoc-test!)
              started         (atom 0)]
          (try
            (mt/with-dynamic-fn-redefs [data-testing.runner/run-adhoc-test!
                                        (fn [& args]
                                          ;; The first run is the test's own; the second is health's first.
                                          (when (= 2 (swap! started inc))
                                            (throw (InterruptedException. "interrupted")))
                                          (apply run-adhoc-test! args))]
              (is (thrown? InterruptedException
                           (mt/with-test-user :crowberto (run-below-endpoint! (health-archive) true))))
              (is (= 2 @started)))
            (finally
              (Thread/interrupted)))
          (testing "while the mutants are made"
            (try
              (mt/with-dynamic-fn-redefs [sql-tools/mutants (fn [& _] (throw (InterruptedException. "interrupted")))]
                (is (thrown? InterruptedException
                             (mt/with-test-user :crowberto (run-below-endpoint! (health-archive) true)))))
              (finally
                (Thread/interrupted)))))))))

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

(deftest adhoc-run-instance-subject-health-test
  (testing "the health entry of this instance's transform names it, and has no file"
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
            (let [[entry] (:health (post-parts :crowberto 200
                                               [[:file (archive-bytes
                                                        {"collections/transforms/people_summary/passes.yaml"
                                                         (test-entity "adhocTestPasses000001" transform-eid
                                                                      [(people-input [{"id" 1 "name" "Ann"}])]
                                                                      [(no-null-names)])})]
                                                [:health "true"]]))]
              (is (= {:entity_id transform-eid :name "People summary" :from "instance"}
                     (:subject entry))))))))))

(deftest adhoc-run-refusals-test
  (let [archive {"collections/transforms/people_summary/passes.yaml"
                 (test-entity "adhocTestPasses000001" transform-eid [] [(no-null-names)])}]
    ;; Pins the route's feature gate, which answers before the endpoint runs.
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
  (testing "an archive whose only tests are of a type ad hoc runs do not run gives the status `failed`, not `passed`"
    (mt/with-premium-features #{:transforms-testing}
      (is (=? {:status  "failed"
               :results [card-test-result]}
              (post-archive :crowberto 200 {"collections/cards/a_card/a_card_test.yaml" card-test-entity}))))))

;;; ------------------------------------------- How a run reads the archive -------------------------------------------

(def ^:private dir "collections/transforms/people_summary/")

(defn- passing-test
  "A TransformTest of [[transform-entity]] that passes."
  []
  (test-entity "adhocTestPasses000001" transform-eid [(people-input [{"id" 1 "name" "Ann"}])] [(no-null-names)]))

(defn- failing-test
  "A TransformTest of [[transform-entity]] that fails."
  []
  (test-entity "adhocTestFails0000001" transform-eid [(people-input [{"id" 2 "name" "Bob"}])] [(only-ann)]))

(defn- with-transform
  "The archive of [[transform-entity]], the passing test in `a_good.yaml`, and `extra`, a map from a file name in the
  transform's folder to its content."
  [extra]
  (into {"collections/transforms/people_summary.yaml" (transform-entity)
         (str dir "a_good.yaml")                      (passing-test)}
        (update-keys extra #(str dir %))))

(deftest adhoc-run-with-data-model-test
  (testing (str "an archive that holds Table, Field, FieldValues and OsiAiContext files, as an export with the data "
                "model does, runs its tests: their refs are paths, not entity ids")
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (let [{:keys [schema name]} (data-testing.test-util/table-ref :people)
              db-name               (:name (mt/db))
              table-dir             (str "databases/test_data/schemas/" schema "/tables/" name "/")
              archive               (merge (with-transform {})
                                           {(str table-dir name ".yaml")
                                            {:name        name
                                             :db_id       db-name
                                             :schema      schema
                                             :active      true
                                             :serdes/meta [{:model "Table"}]}
                                            (str table-dir "fields/name.yaml")
                                            {:name          "name"
                                             :table_id      [db-name schema name]
                                             :base_type     "type/Text"
                                             :database_type "text"
                                             :active        true
                                             :serdes/meta   [{:model "Field"}]}
                                            ;; Keyed `[[db schema table field] type]`.
                                            (str table-dir "fields/name___fieldvalues.yaml")
                                            {:field_id              [db-name schema name "name"]
                                             :type                  "full"
                                             :human_readable_values []
                                             :serdes/meta           [{:model "FieldValues"}]}
                                            ;; Keyed `["table" [db schema table]]`.
                                            "osi_ai_context/people.yaml"
                                            {:entity_type     "table"
                                             :entity_local_id [db-name schema name]
                                             :entity_id       "adhocOsiAiContext0001"
                                             :ai_context      {}
                                             :serdes/meta     [{:model "OsiAiContext"}]}})]
          (is (=? {:status  "passed"
                   :results [{:entity_id "adhocTestPasses000001" :status "passed"}]}
                  (post-archive :crowberto 200 archive))))))))

(deftest adhoc-run-unreadable-test-file-test
  (testing "a file that ingestion cannot read is a 422, so the run cannot report `passed` without it"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (let [failing (yaml/generate-string (failing-test))]
          (testing "control: readable, the failing test makes the run fail"
            (is (=? {:status  "failed"
                     :results [{:file (str dir "a_good.yaml") :status "passed"}
                               {:file (str dir "z_fails.yaml") :status "failed"}]}
                    (post-archive :crowberto 200 (with-transform {"z_fails.yaml" failing})))))
          (doseq [[description content] {"unclosed YAML"      (str failing "\n  bad: [unclosed\n")
                                         "no serdes/meta"     (dissoc (failing-test) :serdes/meta)
                                         "a misspelled model" (assoc (failing-test) :serdes/meta [{:model "TransfromTest"}])}]
            (testing description
              (is (re-find #"z_fails.yaml"
                           (str (post-archive :crowberto 422 (with-transform {"z_fails.yaml" content}))))))))))))

(deftest adhoc-run-duplicate-entity-id-test
  (testing "two test files with one entity id are a 422 that names both, so neither is left out of the results"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (testing "control: with its own entity id, the failing copy makes the run fail"
          (is (=? {:status "failed"}
                  (post-archive :crowberto 200 (with-transform {"z_copy.yaml" (failing-test)})))))
        (is (re-find #"a_good.yaml, .*z_copy.yaml"
                     (str (post-archive :crowberto 422
                                        (with-transform {"z_copy.yaml" (assoc (failing-test)
                                                                              :entity_id "adhocTestPasses000001")})))))))))

(deftest adhoc-run-two-export-directories-test
  (testing "an archive with two export directories is a 400 that names both, so neither's tests are left out"
    (mt/with-premium-features #{:transforms-testing}
      (let [archive (merge (update-keys (with-transform {}) #(str "one/" %))
                           (update-keys {(str dir "z_fails.yaml") (failing-test)} #(str "two/" %)))]
        (is (re-find #"one, two"
                     (str (mt/user-http-request :crowberto :post 400 "ee/data-test-run/adhoc"
                                                {:request-options {:headers {"content-type" "multipart/form-data"}}}
                                                [[:file (tgz archive)]]))))))))

(deftest adhoc-run-takes-lint-accepted-archive-test
  (testing "an archive that lint reports no errors for, with a key that no spec reads, runs"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (mt/with-additional-premium-features #{:serialization}
          (let [archive {"collections/transforms/people_summary.yaml" (transform-entity)
                         (str dir "a_good.yaml")                      (assoc (passing-test) :no_such_key 1)}]
            (testing "lint reports no errors"
              (is (=? {:status "passed" :summary {:errors 0}}
                      (mt/user-http-request :crowberto :post 200 "ee/serialization/lint"
                                            {:request-options {:headers {"content-type" "multipart/form-data"}}}
                                            {:file (archive-bytes archive)}))))
            (is (=? {:status  "passed"
                     :results [{:entity_id "adhocTestPasses000001" :status "passed"}]}
                    (post-archive :crowberto 200 archive)))))))))

(deftest adhoc-run-invalid-card-test-refused-test
  (testing "a card test that does not match its model's schema is refused, and the transform tests still run"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (is (=? {:status  "failed"
                 :results [{:entity_id "adhocTestPasses000001" :status "passed"}
                           {:entity_id "adhocCardTest00000001"
                            :status    "refused"
                            :error     {:error_code "card-test.unsupported-test-type"}}]}
                (post-archive :crowberto 200
                              (with-transform {"z_card.yaml" (dissoc card-test-entity :expectations)}))))))))

;;; ------------------------------------------- Which transform and fixtures -------------------------------------------

(defn- instance-transform
  "A Transform on this instance with `entity-id`, selecting every person, null names included, into `people_summary`."
  [entity-id]
  (let [{:keys [schema] table-name :name} (data-testing.test-util/table-ref :people)]
    {:entity_id entity-id
     :name      "People summary"
     :source    {:type  :query
                 :query (lib/native-query (mt/metadata-provider)
                                          (str "SELECT id, name FROM " (data-testing.test-util/qualified schema table-name)))}
     :target    {:type "table" :schema schema :name "people_summary" :database (mt/id)}}))

(deftest adhoc-run-archive-transform-wins-test
  (testing "a test runs against the archive's transform when the instance has one with the same entity id"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        ;; The instance's transform keeps null names, so `no-null-names` would fail against it.
        (mt/with-temp [:model/Transform _ (instance-transform transform-eid)]
          (is (=? {:status  "passed"
                   :results [{:subject {:entity_id transform-eid :from "archive"} :status "passed"}]}
                  (post-archive :crowberto 200
                                {"collections/transforms/people_summary.yaml" (transform-entity)
                                 (str dir "a_passes.yaml")
                                 (test-entity "adhocTestPasses000001" transform-eid
                                              [(people-input [{"id" 1 "name" "Ann"} {"id" 2 "name" nil}])]
                                              [(no-null-names)])}))))))))

(deftest adhoc-run-instance-fixture-test
  (testing "an input naming a fixture that the archive lacks gets the rows of this instance's fixture"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (mt/with-temp [:model/TestFixture {fixture-eid :entity_id} {:name         "people on the instance"
                                                                    :columns      (data-testing.test-util/id+name)
                                                                    :fixture_rows [{"id" 1 "name" "Ann"}
                                                                                   {"id" 2 "name" "Bob"}]}]
          (is (=? {:results [{:status "failed"
                              :result {:expectations [{:name "only Ann" :extra-rows [{:id 2 :name "Bob"}]}]}}]}
                  (post-archive :crowberto 200
                                {"collections/transforms/people_summary.yaml" (transform-entity)
                                 (str dir "b_fails.yaml")
                                 (test-entity "adhocTestFails0000001" transform-eid
                                              [(people-input fixture-eid)] [(only-ann)])}))))))))

(deftest adhoc-run-statements-do-not-grow-with-tests-test
  (testing "outside the runner, a run of three tests on instance transforms sends as many app-DB statements as one"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (let [eids    ["adhocInstanceXform001" "adhocInstanceXform002" "adhocInstanceXform003"]
              archive (fn [n]
                        (into {}
                              (map (fn [i]
                                     [(str "collections/transforms/t/test_" i ".yaml")
                                      (test-entity (str "adhocStatementTest00" i) (eids i)
                                                   [(people-input [{"id" 1 "name" "Ann"}])] [(no-null-names)])]))
                              (range n)))
              ;; Built before the counts, since building them reads metadata.
              one     (archive 1)
              three   (archive 3)]
          (mt/with-temp [:model/Transform _ (instance-transform (eids 0))
                         :model/Transform _ (instance-transform (eids 1))
                         :model/Transform _ (instance-transform (eids 2))]
            (let [run-adhoc-test! (dynamic-redefs/original-fn #'data-testing.runner/run-adhoc-test!)
                  run             (fn [archive]
                                    ;; The runner's own checks are per test, as in a suite run; count the rest.
                                    (mt/with-dynamic-fn-redefs [data-testing.runner/run-adhoc-test!
                                                                (fn [& args]
                                                                  (binding [t2.pipeline/*call-count-thunk* nil]
                                                                    (apply run-adhoc-test! args)))]
                                      (t2/with-call-count [call-count]
                                        (let [response (post-archive :crowberto 200 archive)]
                                          {:froms      (mapv (comp :from :subject) (:results response))
                                           :statements (call-count)}))))]
              (run one)
              (let [one   (run one)
                    three (run three)]
                (testing "premise: each test runs against its transform on this instance"
                  (is (= ["instance"] (:froms one)))
                  (is (= ["instance" "instance" "instance"] (:froms three))))
                (is (= (:statements one) (:statements three)))))))))))

;;; ------------------------------------------------ What a run changes ------------------------------------------------

(defn- metadata-rows
  "Every row of the Database, Table and Field tables, with every column, so that an update shows as well as an insert."
  []
  (into {}
        (map (fn [table] [table (set (map #(into {} %) (t2/query {:select [:*] :from [table]})))]))
        [:metabase_database :metabase_table :metabase_field]))

(deftest adhoc-run-updates-no-metadata-test
  (testing "an ad hoc run leaves every column of every Database, Table and Field row as it was"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (let [archive (with-transform {})
              before  (metadata-rows)]
          (is (=? {:status "passed"} (post-archive :crowberto 200 archive)))
          (is (= before (metadata-rows))))))))

(defn- unresolvable-archive
  "An archive whose transform reads the field `NO_SUCH_FIELD` of the table `table-name` of the database `db-name`."
  [db-name table-name]
  (let [table [db-name "PUBLIC" table-name]]
    {"collections/transforms/people_summary.yaml"
     (assoc (transform-entity)
            :source {:type  "query"
                     :query {:lib/type "mbql/query"
                             :database db-name
                             :stages   [{:lib/type     "mbql.stage/mbql"
                                         :source-table table
                                         :fields       [["field" {} (conj table "NO_SUCH_FIELD")]]}]}}
            :target {:type "table" :database db-name :schema "PUBLIC" :name "out"})
     (str dir "a_test.yaml")
     (test-entity "adhocTestPasses000001" transform-eid [] [(no-null-names)])}))

(deftest adhoc-run-creates-no-metadata-test
  (mt/with-premium-features #{:transforms-testing}
    ;; Built before the cleanup, since building them can load the test data, whose rows the cleanup would delete.
    (let [missing-table    (unresolvable-archive (:name (mt/db)) "NO_SUCH_TABLE")
          missing-database (unresolvable-archive "No such database" "NO_SUCH_TABLE")
          before           (row-counts)]
      ;; A regression that creates the rows must not leave them for later runs.
      (mt/with-model-cleanup [:model/Database :model/Table :model/Field]
        (testing "a transform naming a Table that an existing Database lacks fails on that Table, and creates nothing"
          (is (=? {:status  "failed"
                   :results [{:subject {:entity_id transform-eid :from "archive"}
                              :status  "error"
                              :error   {:message #"Table .*NO_SUCH_TABLE.* was not found"}}]}
                  (post-archive :crowberto 200 missing-table)))
          (is (= before (row-counts))))
        (testing "a transform naming a Database this instance lacks fails on that Database, and creates nothing"
          (is (=? {:results [{:status "error"
                              :error  {:message #"Database \"No such database\" was not found"}}]}
                  (post-archive :crowberto 200 missing-database)))
          (is (= before (row-counts))))))))

;;; ---------------------------------------------- How a test's run ends ----------------------------------------------

(defn- mbql-transform
  "A Transform on this instance selecting the id and name of the people with an MBQL query."
  []
  (let [mp (mt/metadata-provider)]
    (assoc (instance-transform transform-eid)
           :source {:type  :query
                    :query (-> (lib/query mp (lib.metadata/table mp (mt/id :people)))
                               (lib/with-fields [(lib.metadata/field mp (mt/id :people :id))
                                                 (lib.metadata/field mp (mt/id :people :name))]))})))

(deftest adhoc-run-with-now-test
  (testing "an archive test that sets `now` runs, as the same test without `now` does"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (mt/with-temp [:model/Transform _ (mbql-transform)]
          (let [entity (fn [eid] (test-entity eid transform-eid [(people-input [{"id" 1 "name" "Ann"}])]
                                              [(no-null-names)]))]
            (is (=? {:results [{:entity_id "adhocTestNoNow0000001" :status "passed"}
                               {:entity_id "adhocTestWithNow00001" :status "passed"}]}
                    (post-archive :crowberto 200
                                  {(str dir "a_no_now.yaml")   (entity "adhocTestNoNow0000001")
                                   (str dir "b_with_now.yaml") (assoc (entity "adhocTestWithNow00001")
                                                                      :now "2026-10-13T00:00:00Z")})))))))))

(deftest adhoc-run-forbidden-is-refused-test
  (testing "a test that the runner refuses with a 403 is refused"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (mt/with-dynamic-fn-redefs [data-testing.runner/runnable-database-ids (constantly #{})]
          (is (=? {:results [{:status :refused :error {:message "You don't have permissions to do that."}}]}
                  (mt/with-test-user :crowberto (run-below-endpoint! (with-transform {}) false)))))))))

(deftest adhoc-run-untyped-error-test
  (testing "a run that throws an exception that is not a refusal is `error`, with its message"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (mt/with-dynamic-fn-redefs [data-testing.runner/run-adhoc-test! (fn [& _] (throw (ex-info "boom" {})))]
          (is (=? {:results [{:status :error :error {:message "boom"}}]}
                  (mt/with-test-user :crowberto (run-below-endpoint! (with-transform {}) false)))))))))

(deftest adhoc-run-checks-fixture-readability-test
  (testing "a test naming a fixture is refused for a user who may not read fixtures, as a saved run refuses it"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
        (let [fixture-eid "adhocResultFixture001"
              archive     {(str dir "fixture.yaml")
                           (test-entity "adhocTestFixture00001" transform-eid
                                        [(people-input fixture-eid)] [(no-null-names)])}]
          (mt/with-temp [:model/TestFixture _ {:entity_id    fixture-eid
                                               :name         "people"
                                               :columns      (data-testing.test-util/id+name)
                                               :fixture_rows [{"id" 1 "name" "Ann"}]}
                         :model/Transform   _ (instance-transform transform-eid)]
            (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                          :perms/create-queries :query-builder-and-native}
              (testing "control: a user who may read fixtures runs it"
                (is (=? {:results [{:status :passed}]}
                        (mt/with-test-user :crowberto (run-below-endpoint! archive false)))))
              (is (=? {:results [{:status :refused :error {:error_code "transform-test.unreadable-fixture"}}]}
                      (mt/with-test-user :rasta (run-below-endpoint! archive false)))))))))))

(deftest adhoc-run-ambiguous-database-name-test
  (testing "an archive transform naming a Database by a name two Databases share is `error`, and runs on neither"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (let [archive (with-transform {})]
          (mt/with-temp [:model/Database _ {:name (:name (mt/db)) :engine :h2 :details {}}]
            (is (=? {:results [{:subject {:from "archive"}
                                :status  "error"
                                :error   {:message #"More than one database on this instance is named .*"}}]}
                    (post-archive :crowberto 200 archive)))))))))

(deftest adhoc-run-stops-on-interrupt-test
  (testing "an interrupt of the thread running the archive stops the run, and no later test starts"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (let [run-adhoc-test! (dynamic-redefs/original-fn #'data-testing.runner/run-adhoc-test!)
              started         (atom 0)
              archive         (into {"collections/transforms/people_summary.yaml" (transform-entity)}
                                    (for [i (range 3)]
                                      [(format "%st%d.yaml" dir i)
                                       (test-entity (format "adhocTestInterrupt%03d" i) transform-eid
                                                    [(people-input [{"id" 1 "name" "Ann"}])] [(no-null-names)])]))]
          (try
            (mt/with-dynamic-fn-redefs [data-testing.runner/run-adhoc-test!
                                        (fn [& args]
                                          (when (= 1 (swap! started inc))
                                            (throw (InterruptedException. "interrupted")))
                                          (apply run-adhoc-test! args))]
              (is (thrown? InterruptedException
                           (mt/with-test-user :crowberto (run-below-endpoint! archive false))))
              (is (= 1 @started)))
            (finally
              (Thread/interrupted))))))))

(deftest adhoc-run-stops-on-interrupt-during-import-test
  (testing "an interrupt while the archive's transform is imported stops the run, and is not read as an `error`"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (let [archive {"collections/transforms/people_summary.yaml" (transform-entity)
                       (str dir "t.yaml")                           (test-entity "adhocTestInterrupt100" transform-eid
                                                                                 [(people-input [{"id" 1 "name" "Ann"}])]
                                                                                 [(no-null-names)])}]
          (try
            (mt/with-dynamic-fn-redefs [data-testing.adhoc/import-column (fn [& _]
                                                                           (throw (InterruptedException. "interrupted")))]
              (is (thrown? InterruptedException
                           (mt/with-test-user :crowberto (run-below-endpoint! archive false)))))
            (finally
              (Thread/interrupted))))))))

(deftest adhoc-run-uses-current-check-readable-test
  (testing "a redefinition of the fixture readability check reaches an ad hoc run, as it reaches validation"
    (mt/test-driver :postgres
      (let [transform  {:name   "check readable"
                        :source {:type :query :query (lib/native-query (mt/metadata-provider) "SELECT 1 AS x")}
                        :target {:type "table" :schema "public" :name "check_readable_out"}}
            definition {:inputs [] :expectations []}]
        (mt/with-test-user :crowberto
          (mt/with-dynamic-fn-redefs [data-testing.fixture/check-readable
                                      (fn [_] (throw (ex-info "check-readable reached" {})))]
            (testing "by validation"
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"check-readable reached"
                                    (data-testing.runner/validate-test :transform transform definition))))
            (testing "by an ad hoc run"
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"check-readable reached"
                                    (data-testing.runner/run-adhoc-test! :transform transform definition
                                                                         (atom {})))))))))))

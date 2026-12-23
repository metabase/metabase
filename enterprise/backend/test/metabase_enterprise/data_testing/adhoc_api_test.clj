(ns metabase-enterprise.data-testing.adhoc-api-test
  "Tests for `POST /api/ee/data-test-run/adhoc`: the transform tests of a serialization archive, run with nothing
  saved."
  (:require
   [clojure.java.io :as io]
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.data-testing.adhoc :as data-testing.adhoc]
   [metabase-enterprise.data-testing.archive-content :as data-testing.archive-content]
   [metabase-enterprise.data-testing.fixture :as data-testing.fixture]
   [metabase-enterprise.data-testing.health :as data-testing.health]
   [metabase-enterprise.data-testing.runner :as data-testing.runner]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase-enterprise.serialization.core :as ee.serialization]
   [metabase.analytics.snowplow-test :as snowplow-test]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.serialization.core :as serialization]
   [metabase.serialization.protocol :as serialization.protocol]
   [metabase.sql-tools.core :as sql-tools]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.util.dynamic-redefs :as dynamic-redefs]
   [metabase.util :as u]
   [metabase.util.compress :as u.compress]
   [metabase.util.json :as json]
   [metabase.util.malli :as mu]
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

(defn- post-with-health
  "The response of an admin sending `entities` to the ad hoc run endpoint with `health`, with the feature it needs."
  [entities]
  (mt/with-additional-premium-features #{:data-test-quality}
    (post-parts :crowberto 200 [[:file (archive-bytes entities)] [:health "true"]])))

(def ^:private transform-eid "adhocPeopleSummary001")

(defn- run-below-endpoint!
  "What [[data-testing.adhoc/run-archive!]] returns for the archive of `entities`, as the current user and without the
  endpoint's superuser check: every test, with health when `options` has `:health?`, which plants no bug after its
  `:health-deadline`, by default an hour from now."
  [entities options]
  (let [file (java.io.File/createTempFile "adhoc-api-test" ".tgz")]
    (io/copy (archive-bytes entities) file)
    (ee.serialization/do-with-unpacked {:tempfile file}
                                       #(data-testing.adhoc/run-archive!
                                         (ee.serialization/ingest-yaml %)
                                         (merge {:selection       :all
                                                 :health?         false
                                                 :health-deadline (t/plus (t/instant) (t/hours 1))}
                                                options)))))

;; The archive files in these tests name their database and tables, as an export writes them, which lib does not build.
(defn- transform-entity
  "A Transform as an export writes it, selecting the people with a name into `people_summary`, its database given by
  name."
  []
  (let [{:keys [schema] table-name :name} (data-testing.test-util/table-ref :people)
        db-name                           (:name (mt/db))]
    {:name        "People summary"
     :entity_id   transform-eid
     :creator_id  "someone@example.com"
     :source      {:type  "query"
                   :query {:lib/type "mbql/query"
                           :database db-name
                           :stages   [{:lib/type "mbql.stage/native"
                                       :native   (str "SELECT id, name FROM "
                                                      (data-testing.test-util/qualified schema table-name)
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
  "A CardTest as an export writes it, of a card that neither the archive nor an instance has."
  {:name         "a card test"
   :entity_id    "adhocCardTest00000001"
   :creator_id   "someone@example.com"
   :card_id      "adhocSomeCard00000001"
   :inputs       []
   :expectations [{:type "empty" :name "nothing" :sql "SELECT 1 WHERE 1 = 0"}]
   :serdes/meta  [{:model "CardTest"}]})

(def ^:private card-test-result
  "The result of [[card-test-entity]] in an ad hoc run: its card is missing."
  {:test_type "card"
   :entity_id "adhocCardTest00000001"
   :subject   {:entity_id "adhocSomeCard00000001" :from nil}
   :status    "missing"
   :error     {:message #"Neither the archive nor this instance has a card with entity id adhocSomeCard00000001\."}})

(def ^:private action-test-entity
  "An ActionTest as an export writes it, of an action that no instance needs to have: ad hoc runs refuse action tests."
  {:name         "an action test"
   :entity_id    "adhocActionTest000001"
   :creator_id   "someone@example.com"
   :action_id    "adhocSomeAction000001"
   :inputs       []
   :expectations [{:type "empty" :name "nothing" :sql "SELECT 1 WHERE 1 = 0"}]
   :serdes/meta  [{:model "ActionTest"}]})

(def ^:private action-test-result
  "The result of [[action-test-entity]] in an ad hoc run."
  {:test_type "action"
   :entity_id "adhocActionTest000001"
   :subject   {:entity_id "adhocSomeAction000001" :from nil}
   :status    "refused"
   :error     {:error_code "action-test.unsupported-test-type"}})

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
        (testing "each test file of the archive has a result, in file order; without `health`, no health"
          (is (=? {:status  "failed"
                   :health  (symbol "nil #_\"key is not present.\"")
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
              [(post-with-health archive)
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

(deftest adhoc-run-health-feature-test
  ;; Its card is missing, so its run needs no warehouse.
  (let [archive     (archive-bytes {"collections/tests/card.yaml" card-test-entity})
        not-tgz     (.getBytes "not an archive" "UTF-8")
        post        (fn [status file & parts] (post-parts :crowberto status (into [[:file file]] parts)))
        runs        (atom 0)
        run-archive (dynamic-redefs/original-fn #'data-testing.adhoc/run-archive!)
        needs       (fn [feature-name]
                      {:status  "error-premium-feature-not-available"
                       :message (re-pattern (str feature-name " is a paid feature not currently available .*"))})]
    (mt/with-dynamic-fn-redefs [data-testing.adhoc/run-archive! (fn [& args]
                                                                  (swap! runs inc)
                                                                  (apply run-archive args))]
      (testing "with only the feature of data tests"
        (mt/with-premium-features #{:transforms-testing}
          (testing "`health` is a 402 that names its feature, and no test runs"
            (is (=? (needs "Data test quality") (post 402 archive [:health "true"])))
            (is (= 0 @runs)))
          (testing "the archive is not read"
            (is (=? (needs "Data test quality") (post 402 not-tgz [:health "true"])))
            (testing "control: without `health` it is, and is refused"
              (is (some? (post 422 not-tgz)))))
          (testing "a run without `health` answers as before"
            (doseq [parts [[] [[:health "false"]]]]
              (is (=? {:results [card-test-result] :health (symbol "nil #_\"key is not present.\"")}
                      (apply post 200 archive parts))))
            (is (= 2 @runs)))))
      (testing "with both features, `health` runs"
        (mt/with-premium-features #{:transforms-testing :data-test-quality}
          (is (=? {:results [card-test-result] :health []} (post 200 archive [:health "true"])))))
      (testing "the feature of health alone gives no run, with or without `health`"
        (mt/with-premium-features #{:data-test-quality}
          (is (=? (needs "Transforms Testing") (post 402 archive)))
          (is (=? (needs "Transforms Testing") (post 402 archive [:health "true"]))))))))

(deftest adhoc-run-health-not-measured-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
      (let [archive      (health-archive)
            mutants      (dynamic-redefs/original-fn #'sql-tools/mutants)
            post-health  #(post-with-health archive)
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
        (testing "a failure without a message gives the exception's class"
          (mt/with-dynamic-fn-redefs [sql-tools/mutants (fn [& _] (throw (NullPointerException.)))]
            (is (=? (not-measured "mutants-failed" #".*could not be made: java.lang.NullPointerException")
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
                    (post-health)))))
        (testing "a transform whose SQL changes the database: its test says why it is refused, and no bug is planted"
          (mt/with-dynamic-fn-redefs [sql-tools/mutants (fn [& _] (throw (ex-info "no mutants are made" {})))]
            (is (=? {:results [{:entity_id "adhocHealthTest000001"
                                :status    "refused"
                                :error     {:error_code "transform-test.modifying-statement"
                                            :message    #".*holds statement\(s\) that change the database: DROP\. .*"}}]
                     :health  [{:subject {:entity_id "adhocHealthPeople0001"}
                                :status  "not_measured"
                                :reason  {:code    "baseline-not-green"
                                          :message "Every test of the transform must pass before bugs are planted in it."}}]}
                    (post-with-health (update-in archive ["collections/transforms/a_named_people.yaml"
                                                          :source :query :stages 0 :native]
                                                 str "; DROP TABLE IF EXISTS adhoc_no_such_table"))))))))))

(deftest adhoc-run-health-rewritten-column-name-test
  (testing "health gives the error as its reason when the parser's rewrite of the SQL renames an unaliased column"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (let [{:keys [schema]} (data-testing.test-util/table-ref :people)
              ;; Postgres names the column `date_part`; the parser writes the call as `EXTRACT`, a column `extract`.
              sql     (str "SELECT date_part('month', DATE '2026-03-15') FROM "
                           (data-testing.test-util/qualified :people) " WHERE id > 1")
              archive (-> (health-archive)
                          (assoc-in ["collections/transforms/a_named_people.yaml" :source :query :stages 0 :native] sql)
                          (assoc-in ["collections/transforms/a_named_people/keeps_bob.yaml" :expectations]
                                    [{:type "empty"
                                      :name "the month is March"
                                      :sql  (str "SELECT * FROM "
                                                 (data-testing.test-util/qualified schema "named_people")
                                                 " WHERE date_part <> 3")}]))]
          (is (=? {:results [{:entity_id "adhocHealthTest000001" :status "passed"}]
                   :health  [{:status "not_measured"
                              :reason {:code    "control-not-green"
                                       :message (re-pattern
                                                 (str "(?s)No bugs were planted\\. The tests passed on the transform's "
                                                      "SQL\\. Metabase then ran them on the same SQL as its parser "
                                                      "rewrites it, and at least one test ended in an error: "
                                                      ".*column \"date_part\" does not exist.*"))}}]}
                  (post-with-health archive))))))))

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
                           (mt/with-test-user :crowberto (run-below-endpoint! (health-archive) {:health? true}))))
              (is (= 2 @started)))
            (finally
              (Thread/interrupted)))
          (testing "while the mutants are made"
            (try
              (mt/with-dynamic-fn-redefs [sql-tools/mutants (fn [& _] (throw (InterruptedException. "interrupted")))]
                (is (thrown? InterruptedException
                             (mt/with-test-user :crowberto (run-below-endpoint! (health-archive) {:health? true})))))
              (finally
                (Thread/interrupted)))))))))

(deftest adhoc-run-health-time-budget-test
  (testing "a transform that health reaches after its deadline gets no catch rate, and every test still has its result"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (is (=? {:results [{:entity_id "adhocHealthTest000001" :status :passed}]
                 :health  [{:subject {:entity_id "adhocHealthPeople0001"}
                            :status  :not_measured
                            :reason  {:code "time-budget" :message #"The request's time for health, 240 seconds, .*"}}]}
                (mt/with-test-user :crowberto
                  (run-below-endpoint! (health-archive) {:health?         true
                                                         :health-deadline (t/minus (t/instant) (t/seconds 1))}))))))))

(deftest adhoc-run-health-stops-on-interrupt-flag-test
  (testing "an interrupt that a run does not throw on stops health before the next run"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (let [run-adhoc-test! (dynamic-redefs/original-fn #'data-testing.runner/run-adhoc-test!)
              started         (atom 0)]
          (try
            (mt/with-dynamic-fn-redefs [data-testing.runner/run-adhoc-test!
                                        (fn [& args]
                                          ;; The test's own run, then health's control run, which sets the flag.
                                          (let [result (apply run-adhoc-test! args)]
                                            (when (= 2 (swap! started inc))
                                              (.interrupt (Thread/currentThread)))
                                            result))]
              (is (thrown? InterruptedException
                           (mt/with-test-user :crowberto (run-below-endpoint! (health-archive) {:health? true}))))
              (is (= 2 @started)))
            (finally
              (Thread/interrupted))))))))

(defn- two-test-health-archive
  "[[health-archive]] with a second passing test of its transform."
  []
  (assoc (health-archive)
         "collections/transforms/a_named_people/keeps_bob_too.yaml"
         (test-entity "adhocHealthTest000002" "adhocHealthPeople0001"
                      [(people-input [{"id" 2 "name" "Bob"} {"id" 3 "name" nil}])] [(only-bob)])))

(defn- health-runs!
  "The health entries of a run of `archive` with health, and how many test runs it made. Its deadline passes when the
  mutants are made, if `on-mutants`, or once the `on-run`th test run finishes."
  [archive on-mutants on-run]
  (let [expired         (atom false)
        runs            (atom 0)
        run-adhoc-test! (dynamic-redefs/original-fn #'data-testing.runner/run-adhoc-test!)
        mutants         (dynamic-redefs/original-fn #'sql-tools/mutants)]
    (mt/with-dynamic-fn-redefs [data-testing.health/out-of-time? (fn [_] @expired)
                                sql-tools/mutants                (fn [& args]
                                                                   (when on-mutants (reset! expired true))
                                                                   (apply mutants args))
                                data-testing.runner/run-adhoc-test! (fn [& args]
                                                                      (let [n      (swap! runs inc)
                                                                            result (apply run-adhoc-test! args)]
                                                                        (when (= on-run n) (reset! expired true))
                                                                        result))]
      [(:health (mt/with-test-user :crowberto (run-below-endpoint! archive {:health? true}))) @runs])))

(deftest adhoc-run-health-deadline-bounds-every-run-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
      (testing "when the deadline passes while the mutants are made, the control does not run"
        (let [[health runs] (health-runs! (two-test-health-archive) true nil)]
          (is (=? [{:status :not_measured :reason {:code "time-budget"}}] health))
          (is (= 2 runs))))
      (testing "when it passes during the control's first run, its second does not start"
        (let [[health runs] (health-runs! (two-test-health-archive) false 3)]
          (is (=? [{:status :not_measured :reason {:code "time-budget"}}] health))
          (is (= 3 runs))))
      (testing "when it passes during the first mutant's run, no other mutant runs"
        ;; The test's own run, the control's, then the first mutant's.
        (let [[health runs] (health-runs! (health-archive) false 3)]
          (is (=? [{:status :not_measured :reason {:code "time-budget"}}] health))
          (is (= 3 runs)))))))

(deftest adhoc-run-health-deadline-of-the-endpoint-test
  (testing "the endpoint gives health 240 seconds from the start of the request"
    (mt/with-premium-features #{:transforms-testing}
      (let [deadline (atom nil)
            before   (t/instant)]
        (mt/with-dynamic-fn-redefs [data-testing.adhoc/run-archive! (fn [_ingestion options]
                                                                      (reset! deadline (:health-deadline options))
                                                                      {:status :passed :results []})]
          (post-archive :crowberto 200 {"collections/tests/card.yaml" card-test-entity}))
        (is (<= 240000
                (t/time-between before @deadline :millis)
                (+ 240000 (t/time-between before (t/instant) :millis))))))))

(deftest adhoc-run-health-without-mutants-test
  (testing "a transform whose SQL has no mutant is measured without a control run"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (let [{:keys [schema name]} (data-testing.test-util/table-ref :people)
              archive (-> (health-archive)
                          (assoc-in ["collections/transforms/a_named_people.yaml" :source :query :stages 0 :native]
                                    (str "SELECT id, name FROM " (data-testing.test-util/qualified schema name)))
                          (assoc "collections/transforms/a_named_people/keeps_bob.yaml"
                                 (test-entity "adhocHealthTest000001" "adhocHealthPeople0001"
                                              [(people-input [{"id" 2 "name" "Bob"}])] [(only-bob)])))
              runs    (atom 0)
              run-adhoc-test! (dynamic-redefs/original-fn #'data-testing.runner/run-adhoc-test!)]
          (mt/with-dynamic-fn-redefs [data-testing.runner/run-adhoc-test! (fn [& args]
                                                                            (swap! runs inc)
                                                                            (apply run-adhoc-test! args))]
            (let [health (:health (mt/with-test-user :crowberto (run-below-endpoint! archive {:health? true})))]
              (is (=? [{:status :measured :mutants 0}] health))
              (is (= 1 @runs)))))))))

(deftest adhoc-run-health-errored-expectation-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
      (testing "a mutant whose run has an expectation that errors, as in a warehouse outage, is invalid, not killed"
        (let [runs            (atom 0)
              run-adhoc-test! (dynamic-redefs/original-fn #'data-testing.runner/run-adhoc-test!)]
          (mt/with-dynamic-fn-redefs [data-testing.runner/run-adhoc-test!
                                      (fn [& args]
                                        (let [result (apply run-adhoc-test! args)]
                                          ;; The test's own run and the control pass; every mutant's run errors.
                                          (if (<= (swap! runs inc) 2)
                                            result
                                            (assoc result
                                                   :status       :failed
                                                   :expectations (mapv #(assoc % :status :error
                                                                               :error {:message "canceling statement due to statement timeout"})
                                                                       (:expectations result))))))]
            (is (=? [{:status :measured :killed 0 :survived 0 :catch_rate nil}]
                    (:health (mt/with-test-user :crowberto (run-below-endpoint! (health-archive) {:health? true}))))))))
      (testing "a mutant that only renames an unaliased output column is invalid, since no expectation can read it"
        (let [{:keys [schema name]} (data-testing.test-util/table-ref :people)
              [int-type]            (data-testing.test-util/cast-types)
              archive               (-> (health-archive)
                                        (assoc-in ["collections/transforms/a_named_people.yaml" :source :query :stages 0 :native]
                                                  (str "SELECT MIN(id) FROM " (data-testing.test-util/qualified schema name)))
                                        (assoc "collections/transforms/a_named_people/keeps_bob.yaml"
                                               (test-entity "adhocHealthTest000001" "adhocHealthPeople0001"
                                                            [(people-input [{"id" 2 "name" "Bob"} {"id" 3 "name" "Cy"}])]
                                                            [{:type    "equals"
                                                              :name    "the least id"
                                                              :format  "rows"
                                                              :columns [{:name "min" :cast_type int-type}]
                                                              :rows    [{"min" 2}]}])))]
          (is (=? [{:status :measured :killed 0 :invalid 1 :results [{:operator "aggregate-swap" :verdict :invalid}]}]
                  (:health (mt/with-test-user :crowberto (run-below-endpoint! archive {:health? true}))))))))))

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
            (let [[entry] (:health (post-with-health
                                    {"collections/transforms/people_summary/passes.yaml"
                                     (test-entity "adhocTestPasses000001" transform-eid
                                                  [(people-input [{"id" 1 "name" "Ann"}])]
                                                  [(no-null-names)])}))]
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
               :results [action-test-result]}
              (post-archive :crowberto 200 {"collections/actions/an_action_test.yaml" action-test-entity}))))))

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
                                            ;; Another table than the one above: names are not trimmed.
                                            (str table-dir name "_.yaml")
                                            {:name        (str name " ")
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

(deftest adhoc-run-duplicate-entity-test
  (testing "two files of one entity are a 422 that names the entity and a file, and no test runs"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (let [run-adhoc-test! (dynamic-redefs/original-fn #'data-testing.runner/run-adhoc-test!)
              runs            (atom 0)
              collection      {:name        "People"
                               :entity_id   "adhocCollection000001"
                               :serdes/meta [{:model "Collection"}]}]
          (mt/with-dynamic-fn-redefs [data-testing.runner/run-adhoc-test! (fn [& args]
                                                                            (swap! runs inc)
                                                                            (apply run-adhoc-test! args))]
            (testing "control: with its own entity id, the failing copy makes the run fail"
              (is (=? {:status "failed"}
                      (post-archive :crowberto 200 (with-transform {"z_copy.yaml" (failing-test)}))))
              (is (= 2 @runs)))
            (doseq [[description [archive message]]
                    {"two test files"
                     [(with-transform {"z_copy.yaml" (assoc (failing-test) :entity_id "adhocTestPasses000001")})
                      #"More than one file holds TransformTest \"adhocTestPasses000001\": .*a_good\.yaml"]
                     "two files of an entity that no test uses"
                     [(assoc (with-transform {})
                             "collections/main/people.yaml" collection
                             "collections/main/z_copy.yaml" (assoc collection :name "Copy"))
                      #"More than one file holds Collection \"adhocCollection000001\": .*people\.yaml"]}]
              (testing description
                (reset! runs 0)
                (is (re-find message (str (post-archive :crowberto 422 archive))))
                (is (= 0 @runs))))))))))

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

(deftest adhoc-run-invalid-action-test-refused-test
  (testing "an action test that does not match its model's schema is refused, and the transform tests still run"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (is (=? {:status  "failed"
                 :results [{:entity_id "adhocTestPasses000001" :status "passed"}
                           {:entity_id "adhocActionTest000001"
                            :status    "refused"
                            :error     {:error_code "action-test.unsupported-test-type"}}]}
                (post-archive :crowberto 200
                              (with-transform {"z_action.yaml" (dissoc action-test-entity :expectations)}))))
        (testing ", and so is one without a name or entity id, which the result reads as empty"
          (is (=? {:results [{:entity_id "adhocTestPasses000001" :status "passed"}
                             {:entity_id "" :name "" :status "refused"}]}
                  (post-archive :crowberto 200
                                (with-transform {"z_action.yaml" (dissoc action-test-entity :name :entity_id)})))))))))

(deftest adhoc-run-fixture-rows-must-match-columns-test
  (testing (str "an archive fixture whose row does not carry exactly its declared columns is a 422 naming its file, "
                "as an import would refuse it, even where output schemas are not checked, as in production")
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (let [archive (with-transform {"b_uses_fixture.yaml"
                                       (test-entity "adhocTestFixtureRows1" transform-eid
                                                    [(people-input "adhocFixtureBadRows01")] [(no-null-names)])})
              archive (assoc archive "data_test_fixtures/bad_rows.yaml"
                             {:name        "bad rows"
                              :entity_id   "adhocFixtureBadRows01"
                              :creator_id  "someone@example.com"
                              :format      "rows"
                              :columns     (data-testing.test-util/id+name)
                              :rows        [{"id" 1 "nmae" "Bob"}]
                              :serdes/meta [{:model "TestFixture"}]})]
          (mu/disable-enforcement
            (is (re-find #"data_test_fixtures/bad_rows\.yaml"
                         (str (post-archive :crowberto 422 archive))))))))))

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

(deftest adhoc-run-archive-fixture-wins-test
  (testing "an input naming a fixture that the archive and this instance both have gets the archive's rows"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (mt/with-temp [:model/TestFixture _ {:entity_id    "adhocSharedFixture001"
                                             :name         "people on the instance"
                                             :columns      (data-testing.test-util/id+name)
                                             :fixture_rows [{"id" 1 "name" "Ann"} {"id" 2 "name" "Bob"}]}]
          (is (=? {:results [{:status "passed"}]}
                  (post-archive :crowberto 200
                                {"collections/transforms/people_summary.yaml" (transform-entity)
                                 (str dir "only_ann.yaml")
                                 (test-entity "adhocSharedFixTest001" transform-eid
                                              [(people-input "adhocSharedFixture001")] [(only-ann)])
                                 "data_test_fixtures/people.yaml"
                                 {:name        "people in the archive"
                                  :entity_id   "adhocSharedFixture001"
                                  :creator_id  "someone@example.com"
                                  :format      "rows"
                                  :columns     (data-testing.test-util/id+name)
                                  :rows        [{"id" 1 "name" "Ann"}]
                                  :serdes/meta [{:model "TestFixture"}]}}))))))))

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
                  (mt/with-test-user :crowberto (run-below-endpoint! (with-transform {}) {})))))))))

(deftest adhoc-run-untyped-error-test
  (testing "a run that throws an exception that is not a refusal is `error`, with its message"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (mt/with-dynamic-fn-redefs [data-testing.runner/run-adhoc-test! (fn [& _] (throw (ex-info "boom" {})))]
          (is (=? {:results [{:status :error :error {:message "boom"}}]}
                  (mt/with-test-user :crowberto (run-below-endpoint! (with-transform {}) {})))))))))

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
                        (mt/with-test-user :crowberto (run-below-endpoint! archive {})))))
              (is (=? {:results [{:status :refused :error {:error_code "transform-test.unreadable-fixture"}}]}
                      (mt/with-test-user :rasta (run-below-endpoint! archive {})))))))))))

(deftest adhoc-run-modifying-statement-test
  (testing "a test of an archive transform whose SQL holds a statement that changes the database is refused"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (let [people     (data-testing.test-util/qualified :people)
              select-sql (str "SELECT id, name FROM " people " WHERE name IS NOT NULL")]
          ;; Statements that would change nothing if they ran.
          (doseq [[sql word] {(str select-sql "; DROP TABLE IF EXISTS adhoc_no_such_table")  "DROP"
                              (str "DELETE FROM " people " WHERE 1 = 0; " select-sql)        "DELETE"}]
            (testing sql
              (is (=? {:results [{:status "refused"
                                  :error  {:error_code "transform-test.modifying-statement"
                                           :message    (re-pattern (str ".*change the database: " word "\\. .*"))}}]}
                      (post-archive :crowberto 200 (assoc (with-transform {})
                                                          "collections/transforms/people_summary.yaml"
                                                          (assoc-in (transform-entity)
                                                                    [:source :query :stages 0 :native] sql))))))))))))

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
                           (mt/with-test-user :crowberto (run-below-endpoint! archive {}))))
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
                           (mt/with-test-user :crowberto (run-below-endpoint! archive {})))))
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
                                                                         (atom {}) {}))))))))))

;;; ------------------------------- content that only the archive holds -------------------------------

(defn- people-ref
  "The portable ref of the test-data table `table-name`, the people table by default, or of its column `column`."
  ([] (people-ref (:name (data-testing.test-util/table-ref :people))))
  ([table-name]
   [(:name (mt/db)) (:schema (data-testing.test-util/table-ref :people)) table-name])
  ([table-name column]
   ["field" {} (conj (people-ref table-name) column)]))

(defn- mbql-stage
  "An exported MBQL query of the test database with the one stage `stage`."
  [stage]
  {:lib/type "mbql/query" :database (:name (mt/db)) :stages [(assoc stage :lib/type "mbql.stage/mbql")]})

(defn- named-people-stage
  "The stage that reads the id and name of the people of the table `table-name` with a name."
  [table-name]
  {:source-table (people-ref table-name)
   :fields       [(people-ref table-name "id") (people-ref table-name "name")]
   :filters      [["not-null" {} (people-ref table-name "name")]]})

(defn- card-entity
  "A Card of `card-type` with the exported `query`, as an export writes it."
  [eid card-type query]
  {:name                   eid
   :entity_id              eid
   :creator_id             "someone@example.com"
   :type                   card-type
   :display                "table"
   :dataset_query          query
   :visualization_settings {}
   :parameters             []
   :parameter_mappings     []
   :serdes/meta            [{:model "Card"}]})

(defn- definition-entity
  "A Measure or Segment, of `model`, with the exported `definition`, as an export writes it."
  [model eid definition]
  {:name eid :entity_id eid :creator_id "someone@example.com" :definition definition :serdes/meta [{:model model}]})

(defn- query-transform
  "A Transform with the exported `query`, writing the table `target-name`, as an export writes it."
  [eid target-name query]
  (assoc (transform-entity)
         :name      eid
         :entity_id eid
         :source    {:type "query" :query query}
         :target    {:type     "table"
                     :database (:name (mt/db))
                     :schema   (:schema (data-testing.test-util/table-ref :people))
                     :name     target-name}))

(defn- people-count-expectation
  "An expectation that the output is one row, `n` in the column `column`."
  [column n]
  {:type    "equals"
   :name    "count"
   :format  "rows"
   :columns [{:name column :cast_type (first (data-testing.test-util/cast-types))}]
   :rows    [{column n}]})

(defn- archive-content-cases
  "Each case of content that only the archive holds, by name: the archive files of its transform and the content it
  uses, and its test of that transform, with Ann and a person without a name as the people."
  []
  (let [people     (people-input [{"id" 1 "name" "Ann"} {"id" 2 "name" nil}])
        people-tbl (:name (data-testing.test-util/table-ref :people))
        snippet    "has a name"]
    {"question" {:files {"collections/c/question.yaml" (card-entity "adhocArchiveQuestion1" "question"
                                                                    (mbql-stage (named-people-stage people-tbl)))}
                 :query (mbql-stage {:source-card "adhocArchiveQuestion1"})
                 :test  [[people] [(only-ann)]]}
     "model"    {:files {"collections/c/model.yaml" (card-entity "adhocArchiveModel0001" "model"
                                                                 (mbql-stage (named-people-stage people-tbl)))}
                 :query (mbql-stage {:source-card "adhocArchiveModel0001"})
                 :test  [[people] [(only-ann)]]}
     "nested"   {:files {"collections/c/inner.yaml" (card-entity "adhocArchiveInner0001" "model"
                                                                 (mbql-stage (named-people-stage people-tbl)))
                         "collections/c/outer.yaml" (card-entity "adhocArchiveOuter0001" "question"
                                                                 (mbql-stage {:source-card "adhocArchiveInner0001"}))}
                 :query (mbql-stage {:source-card "adhocArchiveOuter0001"})
                 :test  [[people] [(only-ann)]]}
     "metric"   {:files {"collections/c/metric.yaml" (card-entity "adhocArchiveMetric001" "metric"
                                                                  (mbql-stage {:source-table (people-ref)
                                                                               :aggregation  [["count" {}]]}))}
                 :query (mbql-stage {:source-table (people-ref) :aggregation [["metric" {} "adhocArchiveMetric001"]]})
                 :test  [[people] [(people-count-expectation "count" 2)]]}
     "segment"  {:files {"databases/d/segment.yaml" (definition-entity "Segment" "adhocArchiveSegment01"
                                                      (mbql-stage {:source-table (people-ref)
                                                                   :filters [["not-null" {} (people-ref people-tbl "name")]]}))}
                 :query (mbql-stage {:source-table (people-ref)
                                     :fields       [(people-ref people-tbl "id") (people-ref people-tbl "name")]
                                     :filters      [["segment" {} "adhocArchiveSegment01"]]})
                 :test  [[people] [(only-ann)]]}
     "measure"  {:files {"databases/d/measure.yaml" (definition-entity "Measure" "adhocArchiveMeasure01"
                                                      (mbql-stage {:source-table (people-ref)
                                                                   :aggregation  [["count" {}]]}))}
                 :query (mbql-stage {:source-table (people-ref) :aggregation [["measure" {} "adhocArchiveMeasure01"]]})
                 :test  [[people] [(people-count-expectation "count" 2)]]}
     "snippet"  {:files {"collections/snippets/s.yaml" {:name          snippet
                                                        :entity_id     "adhocArchiveSnippet01"
                                                        :creator_id    "someone@example.com"
                                                        :content       "name IS NOT NULL"
                                                        :template_tags {}
                                                        :serdes/meta   [{:model "NativeQuerySnippet"}]}}
                 :query {:lib/type "mbql/query"
                         :database (:name (mt/db))
                         :stages   [{:lib/type      "mbql.stage/native"
                                     :native        (str "SELECT id, name FROM "
                                                         (data-testing.test-util/qualified :people)
                                                         " WHERE {{snippet: " snippet "}}")
                                     :template-tags {(str "snippet: " snippet)
                                                     {:type         "snippet"
                                                      :name         (str "snippet: " snippet)
                                                      :display-name "Snippet"
                                                      :snippet-name snippet
                                                      :snippet-id   "adhocArchiveSnippet01"}}}]}
                 :test  [[people] [(only-ann)]]}
     ;; MBQL over the table that another archive transform writes, which this instance does not have.
     "target"   {:files {"collections/transforms/writes_named.yaml" (query-transform "adhocArchiveWriter001" "adhoc_named"
                                                                                     (:query (:source (transform-entity))))}
                 :query (mbql-stage (named-people-stage "adhoc_named"))
                 :test  [[(assoc people :table {:schema (:schema (data-testing.test-util/table-ref :people))
                                                :name   "adhoc_named"})]
                         [(only-ann)]]}
     ;; Another table than the people table that this instance has: names are exact, as an import reads them.
     "spaced-target"  (let [spaced (str people-tbl " ")]
                        {:files {"collections/transforms/writes_spaced.yaml"
                                 (query-transform "adhocArchiveWriter003" spaced (:query (:source (transform-entity))))}
                         :query (mbql-stage (named-people-stage spaced))
                         :test  [[(assoc-in people [:table :name] spaced)] [(only-ann)]]})
     "card-on-target" {:files {"collections/transforms/writes_named.yaml"
                               (query-transform "adhocArchiveWriter001" "adhoc_named"
                                                (:query (:source (transform-entity))))
                               "collections/c/on_target.yaml"
                               (card-entity "adhocArchiveOnTarget1" "question"
                                            (mbql-stage (named-people-stage "adhoc_named")))}
                       :query (mbql-stage {:source-card "adhocArchiveOnTarget1"})
                       :test  [[(assoc people :table {:schema (:schema (data-testing.test-util/table-ref :people))
                                                      :name   "adhoc_named"})]
                               [(only-ann)]]}
     ;; A snippet that reads an archive card through a card tag, whose name embeds the card's entity id.
     "snippet-card"   (let [tag (str "#adhocSnipCard00000001-named")]
                        {:files {"collections/c/snip_card.yaml"
                                 (card-entity "adhocSnipCard00000001" "question"
                                              (mbql-stage (named-people-stage people-tbl)))
                                 "collections/snippets/named.yaml"
                                 {:name          "named people"
                                  :entity_id     "adhocSnippetCard00001"
                                  :creator_id    "someone@example.com"
                                  :content       (str "SELECT id, name FROM {{" tag "}} AS named")
                                  :template_tags {tag {:type         "card"
                                                       :name         tag
                                                       :display-name "Named"
                                                       :card-id      "adhocSnipCard00000001"}}
                                  :serdes/meta   [{:model "NativeQuerySnippet"}]}}
                         :query {:lib/type "mbql/query"
                                 :database (:name (mt/db))
                                 :stages   [{:lib/type      "mbql.stage/native"
                                             :native        "SELECT id, name FROM ({{snippet: named people}}) AS t"
                                             ;; As an export writes it: with the card tag of the snippet too.
                                             :template-tags {"snippet: named people"
                                                             {:type         "snippet"
                                                              :name         "snippet: named people"
                                                              :display-name "Named people"
                                                              :snippet-name "named people"
                                                              :snippet-id   "adhocSnippetCard00001"}
                                                             tag
                                                             {:type         "card"
                                                              :name         tag
                                                              :display-name "Named"
                                                              :card-id      "adhocSnipCard00000001"}}}]}
                         :test  [[people] [(only-ann)]]})
     ;; The target of the transform that writes the table leaves out its database, as the external schema allows.
     "target-no-db"   {:files {"collections/transforms/writes_named_2.yaml"
                               (update (query-transform "adhocArchiveWriter002" "adhoc_named_2"
                                                        (:query (:source (transform-entity))))
                                       :target dissoc :database)}
                       :query (mbql-stage (named-people-stage "adhoc_named_2"))
                       :test  [[(assoc people :table {:schema (:schema (data-testing.test-util/table-ref :people))
                                                      :name   "adhoc_named_2"})]
                               [(only-ann)]]}
     ;; The target of the transform that writes the table names another database than its query, whose database wins.
     "target-other-db" {:files {"collections/transforms/writes_named_3.yaml"
                                (assoc-in (query-transform "adhocArchiveWriter004" "adhoc_named_3"
                                                           (:query (:source (transform-entity))))
                                          [:target :database] "no such database")}
                        :query (mbql-stage (named-people-stage "adhoc_named_3"))
                        :test  [[(assoc people :table {:schema (:schema (data-testing.test-util/table-ref :people))
                                                       :name   "adhoc_named_3"})]
                                [(only-ann)]]}
     ;; A segment whose definition is the MBQL 4 query of an older export.
     "legacy-segment" {:files {"databases/d/legacy_segment.yaml"
                               (definition-entity "Segment" "adhocLegacySegment001"
                                 {:database (:name (mt/db))
                                  :type     "query"
                                  :query    {:source-table (people-ref)
                                             :filter       ["not-null"
                                                            ["field" (conj (people-ref) "name") nil]]}})}
                       :query (mbql-stage {:source-table (people-ref)
                                           :fields       [(people-ref people-tbl "id") (people-ref people-tbl "name")]
                                           :filters      [["segment" {} "adhocLegacySegment001"]]})
                       :test  [[people] [(only-ann)]]}}))

(defn- archive-content-archive
  "The archive of `cases`: each case's files, and a transform of its query with its test, both named by the case."
  [cases]
  (into {}
        (mapcat (fn [[case-name {:keys [files query] [inputs expectations] :test}]]
                  (let [eid (fn [prefix] (subs (str prefix (str/replace case-name "-" "") "000000000000000000000") 0 21))]
                    (concat files
                            {(str "collections/transforms/" case-name ".yaml")
                             (query-transform (eid "adhocUses") (str "adhoc_uses_" case-name) query)
                             (str "collections/transforms/" case-name "/test.yaml")
                             (test-entity (eid "adhocTest") (eid "adhocUses") inputs expectations)}))))
        cases))

(deftest adhoc-run-archive-content-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
      (let [cases   (archive-content-cases)
            broken  (mbql-stage (named-people-stage "no_such_table"))
            archive (merge (archive-content-archive cases)
                           ;; Two cards on a table nobody has: one a transform uses, and one nothing uses.
                           (archive-content-archive
                            {"broken" {:files {"collections/c/broken.yaml"
                                               (card-entity "adhocArchiveBroken001" "question" broken)
                                               "collections/c/unused.yaml"
                                               (card-entity "adhocArchiveUnused001" "question" broken)}
                                       :query (mbql-stage {:source-card "adhocArchiveBroken001"})
                                       :test  [[(people-input [{"id" 1 "name" "Ann"}])] [(only-ann)]]}}))
            counts  #(assoc (row-counts)
                            :cards    (t2/count :model/Card)
                            :segments (t2/count :model/Segment)
                            :measures (t2/count :model/Measure)
                            :snippets (t2/count :model/NativeQuerySnippet))
            before  (counts)
            meta    (metadata-rows)
            {:keys [results]} (post-archive :crowberto 200 archive)]
        (doseq [case-name (keys cases)]
          (testing (str "a transform that uses a " case-name " that only the archive holds runs, and its test passes, "
                        "though the archive holds a card that does not import and that nothing uses")
            (is (=? {:status "passed"}
                    (some #(when (= (str "collections/transforms/" case-name "/test.yaml") (:file %)) %) results)))))
        (testing "a transform that uses an archive card that does not import is refused, with the import's message"
          (is (=? {:status "refused"
                   :error  {:message #"(?s).*Table .*no_such_table.* was not found.*"}}
                  (some #(when (= "collections/transforms/broken/test.yaml" (:file %)) %) results))))
        (testing "saves nothing, and leaves the metadata as it was"
          (is (= before (counts)))
          (is (= meta (metadata-rows))))))))

(deftest adhoc-run-sensitive-column-without-archive-content-test
  (testing "a transform that uses no archive content resolves on this instance alone, so it can read a sensitive column"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (let [people-tbl (:name (data-testing.test-util/table-ref :people))
              archive    (archive-content-archive
                          {"sensitive" {:files {}
                                        :query (mbql-stage (named-people-stage people-tbl))
                                        :test  [[(people-input [{"id" 1 "name" "Ann"} {"id" 2 "name" nil}])]
                                                [(only-ann)]]}})]
          (mt/with-temp-vals-in-db :model/Field (mt/id :people :name) {:visibility_type "sensitive"}
            (is (=? {:status "passed" :results [{:status "passed"}]}
                    (post-archive :crowberto 200 archive)))))))))

(deftest adhoc-run-inactive-column-without-archive-content-test
  (testing (str "a transform that uses no archive content runs without a column that is inactive on this instance, so "
                "its output lacks the column (a limit)")
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (let [people-tbl (:name (data-testing.test-util/table-ref :people))
              archive    (archive-content-archive
                          {"inactive" {:files {}
                                       :query (mbql-stage (named-people-stage people-tbl))
                                       :test  [[(people-input [{"id" 1 "name" "Ann"} {"id" 2 "name" nil}])]
                                               [(only-ann)]]}})]
          (testing "control: the column is active"
            (is (=? {:results [{:status "passed"}]} (post-archive :crowberto 200 archive))))
          (mt/with-temp-vals-in-db :model/Field (mt/id :people :name) {:active false}
            (is (=? {:results [{:status "failed"
                                :result {:expectations [{:status "error"
                                                         :error  {:message #".*column \"name\", which .*"}}]}}]}
                    (post-archive :crowberto 200 archive)))))))))

(deftest adhoc-run-hidden-column-grouped-by-or-in-sql-test
  (testing (str "a transform that uses no archive content reads a sensitive, retired or inactive column that it groups "
                "by, and so does SQL that names one, also with archive content")
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (let [people-tbl (:name (data-testing.test-util/table-ref :people))
              only-ann   [[(people-input [{"id" 1 "name" "Ann"} {"id" 2 "name" nil}])] [(only-ann)]]
              archive    (archive-content-archive
                          {"grouped"     {:files {}
                                          :query (mbql-stage (set/rename-keys (named-people-stage people-tbl)
                                                                              {:fields :breakout}))
                                          :test  only-ann}
                           "sql"         {:files {} :query (:query (:source (transform-entity))) :test only-ann}
                           "sql-snippet" (get (archive-content-cases) "snippet")})]
          (doseq [column [{:visibility_type "sensitive"} {:visibility_type "retired"} {:active false}]]
            (testing column
              (mt/with-temp-vals-in-db :model/Field (mt/id :people :name) column
                (is (=? {:results [{:status "passed"} {:status "passed"} {:status "passed"}]}
                        (post-archive :crowberto 200 archive)))))))))))

(deftest adhoc-run-one-provider-and-store-per-database-test
  (testing "a transform of the archive and one of this instance share the provider and stores of their Database"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (mt/with-temp [:model/Transform _ (instance-transform "adhocOneProvider00001")]
          (let [provider-and-store (dynamic-redefs/original-fn #'data-testing.archive-content/provider-and-store)
                built              (atom [])
                response           (mt/with-dynamic-fn-redefs
                                     [data-testing.archive-content/provider-and-store
                                      (fn [content database]
                                        (swap! built conj (:id database))
                                        (provider-and-store content database))]
                                     (post-archive
                                      :crowberto 200
                                      {"collections/transforms/people_summary.yaml" (transform-entity)
                                       (str dir "archive.yaml") (passing-test)
                                       (str dir "instance.yaml")
                                       (test-entity "adhocOneProviderTest1" "adhocOneProvider00001"
                                                    [(people-input [{"id" 1 "name" "Ann"}])] [(no-null-names)])
                                       ;; Only an archive with content gives an instance's transform the provider.
                                       "collections/c/unused.yaml"
                                       (card-entity "adhocOneProviderCard1" "question"
                                                    (mbql-stage {:source-table (people-ref)}))}))]
            (is (=? {:results [{:status "passed"} {:status "passed"}]} response))
            (is (= [(mt/id)] @built))))))))

(deftest adhoc-run-archive-target-on-instance-test
  (testing (str "a table that an archive transform writes and this instance already has is the instance's, so a "
                "transform that reads a sensitive column of it imports against this instance alone, and passes")
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (let [people-tbl (:name (data-testing.test-util/table-ref :people))
              archive    (archive-content-archive
                          {"reads-people" {:files {"collections/transforms/writes_people.yaml"
                                                   (query-transform "adhocWritesPeople0001" people-tbl
                                                                    (:query (:source (transform-entity))))}
                                           :query (mbql-stage (named-people-stage people-tbl))
                                           :test  [[(people-input [{"id" 1 "name" "Ann"} {"id" 2 "name" nil}])]
                                                   [(only-ann)]]}})]
          (mt/with-temp-vals-in-db :model/Field (mt/id :people :name) {:visibility_type "sensitive"}
            (is (=? {:results [{:entity_id "adhocTestreadspeople0" :status "passed"}]}
                    (post-archive :crowberto 200 archive)))))))))

(deftest adhoc-run-archive-content-first-test
  (testing "an archive card is read before this instance's card with the same entity id"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (let [{:strs [question]} (archive-content-cases)
              archive            (archive-content-archive {"question" question})]
          (mt/with-temp [:model/Card _ {:entity_id     "adhocArchiveQuestion1"
                                        :database_id   (mt/id)
                                        :dataset_query (lib/query (mt/metadata-provider)
                                                                  (lib.metadata/table (mt/metadata-provider)
                                                                                      (mt/id :people)))}]
            (is (=? {:status "passed" :results [{:status "passed"}]}
                    (post-archive :crowberto 200 archive)))))))))

;;; ---------------------------------------- card, segment and measure tests ----------------------------------------

(defn- subject-test
  "A test of `model`, as an export writes it, naming its subject `subject-eid` under `subject-key`."
  [model subject-key eid subject-eid inputs expectations]
  {:name         eid
   :entity_id    eid
   :creator_id   "someone@example.com"
   subject-key   subject-eid
   :inputs       inputs
   :expectations expectations
   :serdes/meta  [{:model model}]})

(defn- result-for
  "The result of the test file `file` among `results`."
  [results file]
  (some #(when (= file (:file %)) %) results))

(defn- people-with-a-nameless
  "An input standing in for the table `table-name`, the people table by default: Ann, and a person without a name."
  ([] (people-with-a-nameless (:name (data-testing.test-util/table-ref :people))))
  ([table-name]
   (assoc (people-input [{"id" 1 "name" "Ann"} {"id" 2 "name" nil}])
          :table {:schema (:schema (data-testing.test-util/table-ref :people)) :name table-name})))

(defn- result-expectation
  "An expectation that a measure's output is one row, `n` in its `result` column."
  [n]
  (people-count-expectation "result" n))

(deftest adhoc-run-card-segment-measure-tests-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
      (let [people-tbl (:name (data-testing.test-util/table-ref :people))
            named      (mbql-stage (named-people-stage people-tbl))
            counted    (mbql-stage {:source-table (people-ref) :aggregation [["count" {}]]})
            has-name   (mbql-stage {:source-table (people-ref)
                                    :filters      [["not-null" {} (people-ref people-tbl "name")]]})
            nameless   [(people-with-a-nameless)]
            card-test  (fn [eid card-eid inputs expectations]
                         (subject-test "CardTest" :card_id eid card-eid inputs expectations))
            seg-test   (fn [eid segment-eid inputs expectations]
                         (subject-test "SegmentTest" :segment_id eid segment-eid inputs expectations))
            meas-test  (fn [eid measure-eid inputs expectations]
                         (subject-test "MeasureTest" :measure_id eid measure-eid inputs expectations))
            ;; subjects, all in the archive
            subjects   {"collections/c/question.yaml" (card-entity "adhocSubjQuestion0001" "question" named)
                        "collections/c/model.yaml"    (card-entity "adhocSubjModel0000001" "model" named)
                        "collections/c/metric.yaml"   (card-entity "adhocSubjMetric000001" "metric" counted)
                        "collections/c/on_model.yaml" (card-entity "adhocSubjOnModel00001" "question"
                                                                   (mbql-stage {:source-card "adhocSubjModel0000001"}))
                        "collections/c/archived.yaml" (assoc (card-entity "adhocSubjArchived0001" "question" named)
                                                             :archived true)
                        ;; SQL whose second statement would change nothing if it ran.
                        "collections/c/drops.yaml"    (card-entity
                                                       "adhocSubjDrops0000001" "question"
                                                       {:lib/type "mbql/query"
                                                        :database (:name (mt/db))
                                                        :stages   [{:lib/type "mbql.stage/native"
                                                                    :native   (str "SELECT id, name FROM "
                                                                                   (data-testing.test-util/qualified :people)
                                                                                   "; DROP TABLE IF EXISTS adhoc_no_such_table")}]})
                        "databases/d/segment.yaml"    (definition-entity "Segment" "adhocSubjSegment00001" has-name)
                        "databases/d/measure.yaml"    (definition-entity "Measure" "adhocSubjMeasure00001" counted)
                        "databases/d/two_aggs.yaml"   (definition-entity "Measure" "adhocSubjTwoAggs00001"
                                                        (mbql-stage {:source-table (people-ref)
                                                                     :aggregation  [["count" {}]
                                                                                    ["count" {}]]}))
                        ;; A segment on the table another archive transform writes, which this instance lacks.
                        "collections/transforms/writes_named.yaml"
                        (query-transform "adhocArchiveWriter001" "adhoc_named" (:query (:source (transform-entity))))
                        "databases/d/on_target.yaml"
                        (definition-entity "Segment" "adhocSubjOnTarget0001"
                          (mbql-stage {:source-table (people-ref "adhoc_named")
                                       :filters      [["not-null" {} (people-ref "adhoc_named" "name")]]}))}
            tests      {"collections/tests/question.yaml"
                        (card-test "adhocTestQuestion0001" "adhocSubjQuestion0001" nameless [(only-ann)])
                        "collections/tests/model.yaml"
                        (card-test "adhocTestModel0000001" "adhocSubjModel0000001" nameless [(only-ann)])
                        "collections/tests/metric.yaml"
                        (card-test "adhocTestMetric000001" "adhocSubjMetric000001" nameless
                                   [(people-count-expectation "count" 2)])
                        "collections/tests/on_model.yaml"
                        (card-test "adhocTestOnModel00001" "adhocSubjOnModel00001" nameless [(only-ann)])
                        "collections/tests/segment.yaml"
                        (seg-test "adhocTestSegment00001" "adhocSubjSegment00001" nameless [(only-ann)])
                        "collections/tests/measure.yaml"
                        (meas-test "adhocTestMeasure00001" "adhocSubjMeasure00001" nameless [(result-expectation 2)])
                        "collections/tests/on_target.yaml"
                        (seg-test "adhocTestOnTarget0001" "adhocSubjOnTarget0001"
                                  [(people-with-a-nameless "adhoc_named")] [(only-ann)])
                        "collections/tests/archived.yaml"
                        (card-test "adhocTestArchived0001" "adhocSubjArchived0001" nameless [(only-ann)])
                        "collections/tests/drops.yaml"
                        (card-test "adhocTestDrops0000001" "adhocSubjDrops0000001" nameless [(only-ann)])
                        "collections/tests/two_aggs.yaml"
                        (meas-test "adhocTestTwoAggs00001" "adhocSubjTwoAggs00001" nameless [(result-expectation 2)])
                        "collections/tests/action.yaml"
                        action-test-entity}
            counts     #(assoc (row-counts)
                               :cards    (t2/count :model/Card)
                               :segments (t2/count :model/Segment)
                               :measures (t2/count :model/Measure))
            before     (counts)
            meta       (metadata-rows)
            {:keys [results]} (post-archive :crowberto 200 (merge subjects tests))
            result     (partial result-for results)]
        (doseq [[file test-type] [["question" "card"] ["model" "card"] ["metric" "card"] ["on_model" "card"]
                                  ["segment" "segment"] ["measure" "measure"] ["on_target" "segment"]]]
          (testing (str "a " test-type " test whose subject only the archive holds runs, and passes: " file)
            (is (=? {:test_type test-type :subject {:from "archive"} :status "passed"}
                    (result (str "collections/tests/" file ".yaml"))))))
        (testing "a subject is refused as a saved test of it would be"
          (is (=? {:status "refused" :error {:error_code "card-test.archived-subject"}}
                  (result "collections/tests/archived.yaml")))
          (is (=? {:status "refused" :error {:error_code "card-test.modifying-statement"}}
                  (result "collections/tests/drops.yaml")))
          (is (=? {:status "refused" :error {:error_code "measure-test.uncompilable-subject"}}
                  (result "collections/tests/two_aggs.yaml"))))
        (testing "an action test is still refused"
          (is (=? action-test-result (result "collections/tests/action.yaml"))))
        (testing "saves nothing, and leaves the metadata as it was"
          (is (= before (counts)))
          (is (= meta (metadata-rows))))))))

(deftest adhoc-run-unimportable-definition-test
  (testing (str "a segment or measure of the archive whose definition an import refuses makes its own test refused, and "
                "that of a transform that reads it")
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (let [people-tbl  (:name (data-testing.test-util/table-ref :people))
              id          (people-ref people-tbl "id")
              named       ["not-null" {} (people-ref people-tbl "name")]
              on-people   (fn [stage] (mbql-stage (assoc stage :source-table (people-ref))))
              two-stages  (fn [stage] (update (on-people stage) :stages conj {:lib/type "mbql.stage/mbql"}))
              measure     #"The archive's measure \"adhocUnimportable0001\" cannot be imported\. .* exactly one aggregation, .*"
              segment     #"The archive's segment \"adhocUnimportable0001\" cannot be imported\. .* at least one filter, .*"
              eid         "adhocUnimportable0001"
              any-output  {:type "empty" :name "any output" :sql "SELECT 1 WHERE 1 = 0"}
              run         (fn [model definition]
                            (let [{:keys [results]}
                                  (post-archive
                                   :crowberto 200
                                   {"databases/d/content.yaml" (definition-entity model eid definition)
                                    "collections/transforms/reader.yaml"
                                    (query-transform "adhocUnimportReader01" "adhoc_unimportable"
                                                     (on-people (if (= "Measure" model)
                                                                  {:aggregation [["measure" {} eid]]}
                                                                  {:fields [id] :filters [["segment" {} eid]]})))
                                    "collections/tests/reader.yaml"
                                    (test-entity "adhocUnimportReadTst1" "adhocUnimportReader01"
                                                 [(people-with-a-nameless)] [any-output])
                                    "collections/tests/subject.yaml"
                                    (subject-test (str model "Test") (keyword (str (u/lower-case-en model) "_id"))
                                                  "adhocUnimportSubjTst1" eid [(people-with-a-nameless)] [any-output])})]
                              (mapv #(result-for results (str "collections/tests/" % ".yaml")) ["subject" "reader"])))]
          (testing "control: a definition that an import takes"
            (is (=? [{:status "passed"} {:status "passed"}]
                    (run "Measure" (on-people {:aggregation [["count" {}]]}))))
            (is (=? [{:status "passed"} {:status "passed"}]
                    (run "Segment" (on-people {:filters [named]})))))
          (doseq [[case-name model definition message]
                  [["a measure with a filter"            "Measure" (on-people {:aggregation [["count" {}]] :filters [named]}) measure]
                   ["a measure with two aggregations"    "Measure" (on-people {:aggregation [["count" {}] ["max" {} id]]}) measure]
                   ["a measure with a breakout"          "Measure" (on-people {:aggregation [["count" {}]] :breakout [id]}) measure]
                   ["a segment with an aggregation"      "Segment" (on-people {:filters [named] :aggregation [["count" {}]]}) segment]
                   ["a segment with two stages"          "Segment" (two-stages {:filters [named]}) segment]
                   ["a segment without a filter"         "Segment" (on-people {}) segment]]]
            (testing case-name
              (is (=? [{:status "refused"
                        :error  {:error_code (str (u/lower-case-en model) "-test.uncompilable-subject") :message message}}
                       {:status "refused"
                        :error  {:error_code "transform-test.uncompilable-subject" :message message}}]
                      (run model definition))))))))))

(deftest adhoc-run-unimportable-model-test
  (testing (str "a model of the archive written in SQL with a variable, which an import refuses, makes its own test "
                "refused, and that of a transform that reads it; the same SQL as a question does not")
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (let [eid     "adhocVariableModel001"
              query   {:lib/type "mbql/query"
                       :database (:name (mt/db))
                       :stages   [{:lib/type      "mbql.stage/native"
                                   :native        (str "SELECT id, name FROM "
                                                       (data-testing.test-util/qualified :people)
                                                       " WHERE name = {{n}}")
                                   :template-tags {"n" {:type         "text"
                                                        :id           "3c5b5a5e-0000-4000-8000-000000000001"
                                                        :name         "n"
                                                        :display-name "N"
                                                        :default      "Ann"}}}]}
              run     (fn [card-type]
                        (let [{:keys [results]}
                              (post-archive
                               :crowberto 200
                               {"collections/c/card.yaml" (card-entity eid card-type query)
                                "collections/transforms/reader.yaml"
                                (query-transform "adhocVariableReader01" "adhoc_variable" (mbql-stage {:source-card eid}))
                                "collections/tests/reader.yaml"
                                (test-entity "adhocVariableReadTst1" "adhocVariableReader01"
                                             [(people-with-a-nameless)] [(only-ann)])
                                "collections/tests/card.yaml"
                                (subject-test "CardTest" :card_id "adhocVariableCardTst1" eid
                                              [(people-with-a-nameless)] [(only-ann)])})]
                          (mapv #(result-for results (str "collections/tests/" % ".yaml")) ["card" "reader"])))
              refused {:status "refused"
                       :error  {:message #"The archive's model \"adhocVariableModel001\" cannot be imported\. .* variable .*"}}]
          (is (=? [{:status "passed"} {:status "passed"}] (run "question")))
          (is (=? [refused refused] (run "model"))))))))

(deftest adhoc-run-two-transforms-write-one-table-test
  (testing "a table that two archive transforms write, with targets that differ in more than its name, is served once"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (let [writer  (fn [eid] (query-transform eid "adhoc_named" (:query (:source (transform-entity)))))
              archive (assoc (archive-content-archive
                              {"reader" {:files {}
                                         :query (mbql-stage (named-people-stage "adhoc_named"))
                                         :test  [[(people-with-a-nameless "adhoc_named")] [(only-ann)]]}})
                             "collections/transforms/full.yaml"
                             (writer "adhocWritesFull000001")
                             "collections/transforms/incremental.yaml"
                             (-> (writer "adhocWritesIncrement1")
                                 (assoc-in [:source :source-incremental-strategy]
                                           {:type "checkpoint" :checkpoint-filter-field-id (conj (people-ref) "id")})
                                 (update :target assoc
                                         :type "table-incremental"
                                         :target-incremental-strategy {:type "append"})))]
          (is (=? {:results [{:status "passed"}]}
                  (post-archive :crowberto 200 archive))))))))

(deftest adhoc-run-now-is-the-current-time-test
  (testing "a transform's relative date filter is relative to the `now` of the archive test"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (let [people-tbl (:name (data-testing.test-util/table-ref :people))
              input      (assoc (people-input [{"id" 1 "name" "Ann" "created_at" "2020-06-15T12:00:00Z"}
                                               {"id" 2 "name" "Bob" "created_at" "2020-08-15T12:00:00Z"}])
                                :columns (conj (data-testing.test-util/id+name)
                                               {:name "created_at" :cast_type "TIMESTAMP WITH TIME ZONE"}))
              created-in-june (fn [eid] (test-entity eid "adhocNowTransform0001" [input] [(only-ann)]))
              archive    {"collections/transforms/this_month.yaml"
                          (query-transform "adhocNowTransform0001" "adhoc_this_month"
                                           (mbql-stage (assoc (named-people-stage people-tbl)
                                                              :filters [["time-interval" {}
                                                                         (people-ref people-tbl "created_at")
                                                                         "current" "month"]])))
                          "collections/transforms/this_month/in_june.yaml"
                          (assoc (created-in-june "adhocNowInJune0000001") :now "2020-06-20T12:00:00Z")
                          "collections/transforms/this_month/no_now.yaml"
                          (created-in-june "adhocNowUnset00000001")}
              {:keys [results]} (post-archive :crowberto 200 archive)]
          (is (=? {:status "passed"} (result-for results "collections/transforms/this_month/in_june.yaml")))
          (testing "control: without `now`, no row is of the current month"
            (is (=? {:status "failed"
                     :result {:expectations [{:name "only Ann" :missing-rows [{:id 1 :name "Ann"}]}]}}
                    (result-for results "collections/transforms/this_month/no_now.yaml")))))))))

(deftest adhoc-run-archive-without-tests-test
  (testing "an archive with no tests gives `passed`, with no results"
    (mt/with-premium-features #{:transforms-testing}
      (is (= {:status "passed" :results []}
             (post-archive :crowberto 200 {"collections/c/question.yaml"
                                           (card-entity "adhocNoTestsCard00001" "question"
                                                        {:lib/type "mbql/query"})}))))))

(deftest adhoc-run-missing-segment-and-measure-test
  (testing "a test whose segment or measure neither the archive nor this instance has is `missing`, naming its type"
    (mt/with-premium-features #{:transforms-testing}
      (let [{:keys [results]}
            (post-archive :crowberto 200
                          {"collections/tests/segment.yaml"
                           (subject-test "SegmentTest" :segment_id "adhocMissingSegTest01" "adhocMissingSegment01"
                                         [] [(no-null-names)])
                           "collections/tests/measure.yaml"
                           (subject-test "MeasureTest" :measure_id "adhocMissingMeasTest1" "adhocMissingMeasure01"
                                         [] [(no-null-names)])})]
        (is (=? {:subject {:from nil}
                 :status  "missing"
                 :error   {:message (str "Neither the archive nor this instance has a segment with entity id "
                                         "adhocMissingSegment01.")}}
                (result-for results "collections/tests/segment.yaml")))
        (is (=? {:subject {:from nil}
                 :status  "missing"
                 :error   {:message (str "Neither the archive nor this instance has a measure with entity id "
                                         "adhocMissingMeasure01.")}}
                (result-for results "collections/tests/measure.yaml")))))))

(deftest adhoc-run-imports-shared-content-once-test
  (testing "an archive card that a transform and a card under test both use is imported once per request"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (let [people-tbl    (:name (data-testing.test-util/table-ref :people))
              shared-eid    "adhocSharedModel00001"
              on-shared     (mbql-stage {:source-card shared-eid})
              archive       (merge (archive-content-archive
                                    {"on-shared" {:files {"collections/c/shared.yaml"
                                                          (card-entity shared-eid "model"
                                                                       (mbql-stage (named-people-stage people-tbl)))}
                                                  :query on-shared
                                                  :test  [[(people-with-a-nameless)] [(only-ann)]]}})
                                   {"collections/c/on_shared.yaml"
                                    (card-entity "adhocOnSharedCard0001" "question" on-shared)
                                    "collections/tests/on_shared.yaml"
                                    (subject-test "CardTest" :card_id "adhocOnSharedTest0001" "adhocOnSharedCard0001"
                                                  [(people-with-a-nameless)] [(only-ann)])})
              import-column (dynamic-redefs/original-fn #'data-testing.archive-content/import-column)
              imports       (atom 0)
              response      (mt/with-dynamic-fn-redefs [data-testing.archive-content/import-column
                                                        (fn [store model k entities]
                                                          (when (and (= :dataset_query k)
                                                                     (= [shared-eid] (map :entity_id entities)))
                                                            (swap! imports inc))
                                                          (import-column store model k entities))]
                              (post-archive :crowberto 200 archive))]
          (testing "premise: both tests ran, and passed"
            (is (=? {:results [{:test_type "card" :status "passed"} {:test_type "transform" :status "passed"}]}
                    response)))
          (is (= 1 @imports)))))))

(deftest adhoc-run-legacy-virtual-database-card-test
  (testing (str "a card whose query is the MBQL 4 of an older export over another card, with the database "
                "`database/__virtual`, does not import, as the endpoint's Limits say (a follow-up resolves it)")
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (let [people-tbl (:name (data-testing.test-util/table-ref :people))
              legacy-eid "adhocLegacyQuestion01"
              on-legacy  (mbql-stage {:source-card legacy-eid})
              test-of    (fn [test-eid subject-eid]
                           (test-entity test-eid subject-eid [(people-with-a-nameless)] [(no-null-names)]))
              archive    {"collections/c/model.yaml"
                          (card-entity "adhocLegacyModel00001" "model" (mbql-stage (named-people-stage people-tbl)))
                          "collections/c/legacy.yaml"
                          (card-entity legacy-eid "question"
                                       {:database "database/__virtual"
                                        :type     "query"
                                        :query    {:source-table "adhocLegacyModel00001"}})
                          "collections/c/on_legacy.yaml"
                          (card-entity "adhocOnLegacyCard0001" "question" on-legacy)
                          "collections/transforms/names_it.yaml"
                          (query-transform "adhocLegacyReader0001" "people_summary" on-legacy)
                          "collections/transforms/through_a_card.yaml"
                          (query-transform "adhocLegacyReader0002" "people_summary"
                                           (mbql-stage {:source-card "adhocOnLegacyCard0001"}))
                          "collections/tests/legacy.yaml"
                          (subject-test "CardTest" :card_id "adhocTestLegacyCard01" legacy-eid
                                        [(people-with-a-nameless)] [(only-ann)])
                          "collections/tests/names_it.yaml"
                          (test-of "adhocTestLegacyCard02" "adhocLegacyReader0001")
                          "collections/tests/through_a_card.yaml"
                          (test-of "adhocTestLegacyCard03" "adhocLegacyReader0002")
                          "collections/tests/instance.yaml"
                          (test-of "adhocTestLegacyCard04" "adhocLegacyReader0003")}]
          (mt/with-temp [:model/Card {card-id :id} {:entity_id     legacy-eid
                                                    :database_id   (mt/id)
                                                    :dataset_query (:query (:source (instance-transform legacy-eid)))}
                         :model/Transform _ (assoc (instance-transform "adhocLegacyReader0003")
                                                   :source {:type  :query
                                                            :query (let [mp (mt/metadata-provider)]
                                                                     (lib/query mp (lib.metadata/card mp card-id)))})]
            (is (= {"adhocTestLegacyCard01" ["archive" "error"]
                    "adhocTestLegacyCard02" ["archive" "error"]
                    "adhocTestLegacyCard03" ["archive" "refused"]
                    "adhocTestLegacyCard04" ["instance" "refused"]}
                   (into {}
                         (map (juxt :entity_id (juxt (comp :from :subject) :status)))
                         (:results (post-archive :crowberto 200 archive)))))))))))

(deftest adhoc-run-instance-card-segment-measure-tests-test
  (testing "a card, segment or measure test whose subject only this instance holds runs against it"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (let [mp       (mt/metadata-provider)
              people   (lib.metadata/table mp (mt/id :people))
              id-col   (lib.metadata/field mp (mt/id :people :id))
              name-col (lib.metadata/field mp (mt/id :people :name))
              base     (lib/query mp people)
              archive  {"collections/tests/card.yaml"    (subject-test "CardTest" :card_id "adhocTestInstCard0001"
                                                                       "adhocInstCard00000001"
                                                                       [(people-with-a-nameless)] [(only-ann)])
                        "collections/tests/segment.yaml" (subject-test "SegmentTest" :segment_id "adhocTestInstSeg00001"
                                                                       "adhocInstSegment00001"
                                                                       [(people-with-a-nameless)] [(only-ann)])
                        "collections/tests/measure.yaml" (subject-test "MeasureTest" :measure_id "adhocTestInstMeas0001"
                                                                       "adhocInstMeasure00001"
                                                                       [(people-with-a-nameless)]
                                                                       [(result-expectation 2)])}]
          (mt/with-temp [:model/Card    _ {:entity_id     "adhocInstCard00000001"
                                           :database_id   (mt/id)
                                           :dataset_query (-> base
                                                              (lib/filter (lib/not-null name-col))
                                                              (lib/with-fields [id-col name-col]))}
                         :model/Segment _ {:entity_id  "adhocInstSegment00001"
                                           :table_id   (mt/id :people)
                                           :definition (lib/filter base (lib/not-null name-col))}
                         :model/Measure _ {:entity_id  "adhocInstMeasure00001"
                                           :table_id   (mt/id :people)
                                           :definition (lib/aggregate base (lib/count))}]
            (let [{:keys [results]} (post-archive :crowberto 200 archive)]
              (doseq [file ["card" "segment" "measure"]]
                (testing file
                  (is (=? {:subject {:from "instance"} :status "passed"}
                          (result-for results (str "collections/tests/" file ".yaml")))))))))))))

(deftest adhoc-run-card-test-sensitive-column-test
  (testing "a card that uses no archive content resolves on this instance alone, so it can read a sensitive column"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (let [people-tbl (:name (data-testing.test-util/table-ref :people))
              archive    {"collections/c/question.yaml"
                          (card-entity "adhocSensQuestion0001" "question" (mbql-stage (named-people-stage people-tbl)))
                          "collections/tests/question.yaml"
                          (subject-test "CardTest" :card_id "adhocTestSensitive001" "adhocSensQuestion0001"
                                        [(people-with-a-nameless)] [(only-ann)])}]
          (mt/with-temp-vals-in-db :model/Field (mt/id :people :name) {:visibility_type "sensitive"}
            (is (=? {:status "passed" :results [{:status "passed"}]}
                    (post-archive :crowberto 200 archive)))))))))

(deftest adhoc-run-health-with-card-tests-test
  (testing "a health run of an archive that also holds card tests runs them, and measures only the transform"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (let [people-tbl (:name (data-testing.test-util/table-ref :people))
              archive    (merge (health-archive)
                                {"collections/c/question.yaml"
                                 (card-entity "adhocHealthQuestion01" "question"
                                              (mbql-stage (named-people-stage people-tbl)))
                                 "collections/tests/question.yaml"
                                 (subject-test "CardTest" :card_id "adhocHealthCardTest01" "adhocHealthQuestion01"
                                               [(people-with-a-nameless)] [(only-ann)])})
              {:keys [results health]}
              (post-with-health archive)]
          (is (=? [{:test_type "transform" :status "passed"}
                   {:test_type "card" :entity_id "adhocHealthCardTest01" :status "passed"}]
                  (sort-by :test_type #(compare %2 %1) results)))
          (is (=? [{:subject {:entity_id "adhocHealthPeople0001" :from "archive"} :status "measured"}]
                  health)))))))

(deftest adhoc-run-unimportable-segment-and-measure-test
  (testing (str "archive content on a table that nobody has: a card is imported when the subject compiles, so its test "
                "is refused; a segment's or measure's table is looked up when the transform imports, so its test is an "
                "error, as for a transform that names a missing table")
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (let [people-tbl (:name (data-testing.test-util/table-ref :people))
              no-table   {:source-table (people-ref "no_such_table")}
              people     [(people-input [{"id" 1 "name" "Ann"} {"id" 2 "name" nil}])]
              archive    (archive-content-archive
                          {"card"    {:files {"collections/c/broken.yaml"
                                              (card-entity "adhocNoTableCard00001" "question" (mbql-stage no-table))}
                                      :query (mbql-stage {:source-card "adhocNoTableCard00001"})
                                      :test  [people [(only-ann)]]}
                           "segment" {:files {"databases/d/segment.yaml"
                                              (definition-entity "Segment" "adhocNoTableSegment01"
                                                (mbql-stage (assoc no-table :filters
                                                                   [["not-null" {} (people-ref "no_such_table" "name")]])))}
                                      :query (mbql-stage (assoc (named-people-stage people-tbl)
                                                                :filters [["segment" {} "adhocNoTableSegment01"]]))
                                      :test  [people [(only-ann)]]}
                           "measure" {:files {"databases/d/measure.yaml"
                                              (definition-entity "Measure" "adhocNoTableMeasure01"
                                                (mbql-stage (assoc no-table :aggregation [["count" {}]])))}
                                      :query (mbql-stage {:source-table (people-ref)
                                                          :aggregation  [["measure" {} "adhocNoTableMeasure01"]]})
                                      :test  [people [(people-count-expectation "count" 2)]]}})
              {:keys [results]} (post-archive :crowberto 200 archive)
              result     #(result-for results (str "collections/transforms/" % "/test.yaml"))]
          (is (=? {:status "refused"
                   :error  {:error_code "transform-test.uncompilable-subject"
                            :message    #"(?s).*Table .*no_such_table.* was not found.*"}}
                  (result "card")))
          (doseq [content ["segment" "measure"]]
            (testing content
              (is (=? {:status "error"
                       :error  {:message #"(?s).*No table found matching portable FK.*no_such_table.*"}}
                      (result content))))))))))

(deftest adhoc-run-archive-table-has-new-column-test
  (testing (str "a table that an archive transform writes and this instance has is this instance's, with its columns: "
                "a transform whose MBQL reads a column that only the archive's version adds is an error (a limit)")
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (let [{:keys [schema]} (data-testing.test-util/table-ref :people)
              archive {"collections/transforms/writer.yaml"
                       (query-transform "adhocNewColumnWriter1" "adhoc_new_column"
                                        {:lib/type "mbql/query"
                                         :database (:name (mt/db))
                                         :stages   [{:lib/type "mbql.stage/native"
                                                     :native   (str "SELECT id, name FROM "
                                                                    (data-testing.test-util/qualified :people))}]})
                       "collections/transforms/reader.yaml"
                       (query-transform "adhocNewColumnReader1" "adhoc_new_column_reader"
                                        (mbql-stage (named-people-stage "adhoc_new_column")))
                       "collections/transforms/reader/test.yaml"
                       (test-entity "adhocNewColumnTest001" "adhocNewColumnReader1"
                                    [(assoc (people-input [{"id" 1 "name" "Ann"} {"id" 2 "name" nil}])
                                            :table {:schema schema :name "adhoc_new_column"})]
                                    [(only-ann)])}]
          (testing "control: this instance does not have the table, so the archive serves it with the declared columns"
            (is (=? {:status "passed" :results [{:entity_id "adhocNewColumnTest001" :status "passed"}]}
                    (post-archive :crowberto 200 archive))))
          (mt/with-temp [:model/Table {table-id :id} {:db_id (mt/id) :schema schema :name "adhoc_new_column" :active true}
                         :model/Field _ {:table_id      table-id
                                         :name          "id"
                                         :base_type     :type/Integer
                                         :database_type "int4"}]
            (is (=? {:results [{:entity_id "adhocNewColumnTest001"
                                :status    "error"
                                :error     {:message #"Field .*adhoc_new_column.*name.* was not found"}}]}
                    (post-archive :crowberto 200 archive)))))))))

(deftest ^:parallel archive-table-column-type-test
  (testing "the base type of a declared `cast_type` leaves out its length or precision, and keeps the text after it"
    (are [cast-type base-type] (= base-type (#'data-testing.archive-content/base-type :postgres cast-type))
      "TIMESTAMP(3) WITH TIME ZONE" :type/DateTimeWithLocalTZ
      "TIMESTAMP WITH TIME ZONE"    :type/DateTimeWithLocalTZ
      "timestamp (3) with time zone" :type/DateTimeWithLocalTZ
      "TIMESTAMPTZ(3)"              :type/DateTimeWithLocalTZ
      "TIMESTAMP(3)"                :type/DateTime
      ;; The Postgres driver maps this type to a time without a zone, with or without a precision.
      "TIME(3) WITH TIME ZONE"      :type/Time
      "TIME WITH TIME ZONE"         :type/Time
      "NUMERIC(10,2)"               :type/Decimal
      "VARCHAR(20)"                 :type/Text
      "INTEGER"                     :type/Integer
      "no_such_type(3)"             :type/*)))

(deftest adhoc-run-binned-archive-table-column-test
  (testing (str "a transform that bins a numeric column of a table that only the archive has is refused, as that "
                "table has no column statistics (a limit); the same query over a synced table passes")
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (let [{:keys [schema] people-tbl :name} (data-testing.test-util/table-ref :people)
              columns   [(first (data-testing.test-util/id+name)) {:name "latitude" :cast_type "DOUBLE PRECISION"}]
              rows      [{"id" 1 "latitude" 10.5} {"id" 2 "latitude" 40.25}]
              latitude  #(people-ref % "latitude")
              case-of   (fn [table-name out filters]
                          {:files {}
                           :query (mbql-stage (cond-> {:source-table (people-ref table-name)
                                                       :aggregation  [["count" {}]]
                                                       :breakout     [(assoc (latitude table-name)
                                                                             1 {:binning {:strategy "num-bins"
                                                                                          :num-bins 10}})]}
                                                filters (assoc :filters (filters (latitude table-name)))))
                           :test  [[{:table {:schema schema :name table-name} :format "rows" :columns columns
                                     :rows rows}]
                                   [{:type "empty"
                                     :name "each person is in one bin"
                                     :sql  (str "SELECT SUM(\"count\") FROM " (data-testing.test-util/qualified schema out)
                                                " HAVING SUM(\"count\") <> 2")}]]})
              archive   (merge {"collections/transforms/writer.yaml"
                                (query-transform "adhocBinWriter0000001" "adhoc_located"
                                                 {:lib/type "mbql/query"
                                                  :database (:name (mt/db))
                                                  :stages   [{:lib/type "mbql.stage/native"
                                                              :native   (str "SELECT id, latitude FROM "
                                                                             (data-testing.test-util/qualified :people))}]})}
                               (archive-content-archive
                                {"synced"   (case-of people-tbl "adhoc_uses_synced" nil)
                                 "target"   (case-of "adhoc_located" "adhoc_uses_target" nil)
                                 "bounded"  (case-of "adhoc_located" "adhoc_uses_bounded"
                                                     (fn [col] [[">=" {} col 0] ["<=" {} col 90]]))}))
              {:keys [results]} (post-archive :crowberto 200 archive)
              result-of #(some (fn [r] (when (= (str "collections/transforms/" % "/test.yaml") (:file r)) r)) results)]
          (testing "control: the same query over a synced table"
            (is (=? {:status "passed"} (result-of "synced"))))
          (is (=? {:status "refused"
                   :error  {:error_code "transform-test.uncompilable-subject"
                            :message    #"(?s).*Unable to bin Field without a min/max value.*"}}
                  (result-of "target")))
          (testing "filters that give the column a minimum and a maximum in the same stage let it bin"
            (is (=? {:status "passed"} (result-of "bounded")))))))))

(deftest adhoc-run-import-exception-without-message-test
  (testing "a test whose archive subject fails to import with an exception that has no message is `error`"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (let [people-tbl   (:name (data-testing.test-util/table-ref :people))
              archives     {"transform" (with-transform {})
                            "card"      {"collections/c/question.yaml"
                                         (card-entity "adhocNoMessageCard001" "question"
                                                      (mbql-stage (named-people-stage people-tbl)))
                                         "collections/tests/question.yaml"
                                         (subject-test "CardTest" :card_id
                                                       "adhocNoMessageTest001" "adhocNoMessageCard001"
                                                       [(people-with-a-nameless)] [(only-ann)])}}
              run-throwing (fn [archive ^Exception e]
                             (mt/with-dynamic-fn-redefs [data-testing.archive-content/import-column
                                                         (fn [& _] (throw e))]
                               (mt/with-test-user :crowberto (run-below-endpoint! archive {}))))
              error-of     (fn [message]
                             {:results [{:subject {:from :archive} :status :error :error {:message message}}]})]
          (doseq [[subject archive] archives]
            (testing subject
              (testing "control: an exception with a message"
                (is (=? (error-of "boom") (run-throwing archive (RuntimeException. "boom")))))
              (testing "with schemas enforced, as in development"
                (is (=? (error-of "java.lang.NullPointerException")
                        (run-throwing archive (NullPointerException.)))))
              (testing "with schemas not enforced, as in production"
                (is (=? (error-of "java.lang.NullPointerException")
                        (mu/disable-enforcement (run-throwing archive (NullPointerException.)))))))))))))

(deftest adhoc-run-exception-without-message-test
  (testing "a test whose run throws an exception that has no message is `error`, with the exception's class"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (mt/with-dynamic-fn-redefs [data-testing.runner/run-adhoc-test! (fn [& _] (throw (NullPointerException.)))]
          (is (=? {:results [{:status "error" :error {:message "java.lang.NullPointerException"}}]}
                  (post-archive :crowberto 200 (health-archive)))))))))

(defn- skipped-by-import
  "The Transform `entity` as an export from before 66 left it when its source database was deleted: an import skips it."
  [entity]
  (assoc entity :source {:type "query" :serdes/unresolved true}))

(deftest adhoc-run-skipped-transform-supplies-nothing-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
      (let [file       "collections/transforms/reader/test.yaml"
            named      (:query (:source (transform-entity)))
            writer     (query-transform "adhocSkipWriter000001" "adhoc_skip" named)
            rows-input (people-with-a-nameless "adhoc_skip")
            sql-input  {:table  (:table rows-input)
                        :format "sql"
                        :sql    "SELECT 1 AS id, 'Ann' AS name UNION ALL SELECT 2 AS id, NULL AS name"}
            reader     (fn [input]
                         {"collections/transforms/reader.yaml"
                          (query-transform "adhocSkipReader000001" "adhoc_skip_reader"
                                           (mbql-stage (named-people-stage "adhoc_skip")))
                          file (test-entity "adhocSkipReaderTest01" "adhocSkipReader000001" [input] [(only-ann)])})
            writer-in  (fn [entity] {"collections/transforms/writer.yaml" entity})
            run        (fn [& files] (result-for (:results (post-archive :crowberto 200 (apply merge files))) file))
            no-table   {:status "error" :error {:message #"(?s).*adhoc_skip.*"}}]
        (testing "a target table: a test that reads the table of a transform that an import skips is `error`"
          (testing "control: it passes when an import loads the transform that writes the table"
            (is (=? {:status "passed"} (run (reader rows-input) (writer-in writer)))))
          (testing "control: it is `error` when no transform writes the table"
            (is (=? no-table (run (reader rows-input)))))
          (is (=? no-table (run (reader rows-input) (writer-in (skipped-by-import writer))))))
        (testing "columns: those that the test of a skipped transform declares do not reach another test"
          (let [other (fn [entity]
                        {"collections/transforms/other.yaml"
                         entity
                         "collections/transforms/other/test.yaml"
                         (test-entity "adhocSkipOtherTest001" "adhocSkipOther0000001" [rows-input] [(only-ann)])})
                other-transform (query-transform "adhocSkipOther0000001" "adhoc_skip_other"
                                                 (mbql-stage (named-people-stage "adhoc_skip")))]
            (testing "control: an `sql` input declares no columns, so alone the test is `error`"
              (is (=? {:status "error"} (run (reader sql-input) (writer-in writer)))))
            (testing "control: it passes beside the test of a transform that an import loads"
              (is (=? {:status "passed"} (run (reader sql-input) (writer-in writer) (other other-transform)))))
            (is (=? {:status "error"}
                    (run (reader sql-input) (writer-in writer) (other (skipped-by-import other-transform)))))))))))

(deftest adhoc-run-unresolved-archive-transform-test
  (testing (str "a test of an archive transform that an import skips, since an older export left it without its source "
                "database, is `error`, and never runs against this instance's transform")
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (let [file          "collections/transforms/people_summary.yaml"
              test-file     {(str dir "a_passes.yaml")
                             (test-entity "adhocTestPasses000001" transform-eid
                                          [(people-input [{"id" 1 "name" "Ann"}])] [(no-null-names)])}
              archive       (assoc test-file file (assoc (transform-entity)
                                                         :source {:type "query" :serdes/unresolved true}))
              message       (str "The archive's transform has no source database, because that database was deleted "
                                 "before the transform was exported. An import skips such a transform, so its tests "
                                 "do not run.")
              skipped       {:status  "failed"
                             :results [{:subject {:entity_id transform-eid :from "archive"}
                                        :status  "error"
                                        :error   {:message message}}]}]
          (testing "when this instance has no such transform"
            (is (=? skipped (post-archive :crowberto 200 archive))))
          (mt/with-temp [:model/Transform _ (instance-transform transform-eid)]
            (testing "control: the test passes against this instance's transform when the archive has none"
              (is (=? {:results [{:subject {:from "instance"} :status "passed"}]}
                      (post-archive :crowberto 200 test-file))))
            (testing "when this instance has one that the test passes against"
              (is (=? skipped (post-archive :crowberto 200 archive))))
            (testing "health gives the same reason"
              (is (=? {:health [{:subject {:entity_id transform-eid :name "People summary" :from "archive" :file file}
                                 :tests   ["adhocTestPasses000001"]
                                 :status  "not_measured"
                                 :reason  {:code "baseline-not-green" :message message}}]}
                      (post-with-health archive))))))))))

;;; ------------------------------ content that both the archive and this instance hold ------------------------------

(def ^:private shared-eids
  "The entity ids of the content that the archive and this instance both hold, by the kind of content."
  {"card"    "adhocSharedCard000001"
   "metric"  "adhocSharedMetric0001"
   "segment" "adhocSharedSegment001"
   "measure" "adhocSharedMeasure001"
   "snippet" "adhocSharedSnippet001"})

(defn- shared-content-files
  "The archive's version of the content of [[shared-eids]], by kind: this instance's without its condition that a person
  has a name."
  []
  (let [people-tbl (:name (data-testing.test-util/table-ref :people))
        counted    (mbql-stage {:source-table (people-ref) :aggregation [["count" {}]]})]
    {"card"    {"collections/c/shared.yaml"
                (card-entity (shared-eids "card") "question"
                             (mbql-stage {:source-table (people-ref)
                                          :fields       [(people-ref people-tbl "id") (people-ref people-tbl "name")]}))}
     "metric"  {"collections/c/shared_metric.yaml" (card-entity (shared-eids "metric") "metric" counted)}
     "segment" {"databases/d/shared_segment.yaml"
                (definition-entity "Segment" (shared-eids "segment")
                  (mbql-stage {:source-table (people-ref) :filters [["not-null" {} (people-ref people-tbl "id")]]}))}
     "measure" {"databases/d/shared_measure.yaml" (definition-entity "Measure" (shared-eids "measure") counted)}
     "snippet" {"collections/snippets/shared.yaml" {:name          "shared"
                                                    :entity_id     (shared-eids "snippet")
                                                    :creator_id    "someone@example.com"
                                                    :content       "1 = 1"
                                                    :template_tags {}
                                                    :serdes/meta   [{:model "NativeQuerySnippet"}]}}}))

(defn- do-with-shared-content
  "Call `f` with this instance's version of the content of [[shared-eids]], and, by its kind, a query of the people that
  reads it."
  [f]
  (let [mp       (mt/metadata-provider)
        people   (lib/query mp (lib.metadata/table mp (mt/id :people)))
        column   (fn [column-name] (some #(when (= column-name (:name %)) %) (lib/visible-columns people)))
        id+name  (lib/with-fields people [(column "id") (column "name")])
        named    #(lib/filter % (lib/not-null (column "name")))
        counted  (named (lib/aggregate people (lib/count)))]
    (mt/with-temp [:model/Card {card-id :id} {:entity_id     (shared-eids "card")
                                              :database_id   (mt/id)
                                              :dataset_query (named id+name)}
                   :model/Card {metric-id :id} {:entity_id     (shared-eids "metric")
                                                :type          :metric
                                                :database_id   (mt/id)
                                                :dataset_query counted}
                   :model/Segment {segment-id :id} {:entity_id  (shared-eids "segment")
                                                    :table_id   (mt/id :people)
                                                    :definition (named people)}
                   :model/Measure {measure-id :id} {:entity_id  (shared-eids "measure")
                                                    :table_id   (mt/id :people)
                                                    :definition (lib/aggregate people (lib/count (column "name")))}
                   :model/NativeQuerySnippet {snippet-id :id} {:entity_id (shared-eids "snippet")
                                                               :name      "shared"
                                                               :content   "name IS NOT NULL"}]
      (let [mp     (mt/metadata-provider)
            people (lib/query mp people)]
        (f {"card"    (lib/query mp (lib.metadata/card mp card-id))
            "metric"  (lib/aggregate people (lib.metadata/metric mp metric-id))
            "segment" (lib/filter (lib/query mp id+name) (lib.metadata/segment mp segment-id))
            "measure" (lib/aggregate people (lib.metadata/measure mp measure-id))
            "snippet" (-> (lib/native-query mp (str "SELECT id, name FROM " (data-testing.test-util/qualified :people)
                                                    " WHERE {{snippet: shared}}"))
                          (lib/with-template-tags {"snippet: shared" {:type         :snippet
                                                                      :name         "snippet: shared"
                                                                      :display-name "Shared"
                                                                      :snippet-name "shared"
                                                                      :snippet-id   snippet-id}}))})))))

(defn- only-named-people
  "An expectation that holds of the output of the transform writing `target-name`, over a query of [[do-with-shared-content]]
  that reads the content of `kind`, only when that content leaves out the person without a name."
  [kind target-name]
  (let [output (data-testing.test-util/qualified (:schema (data-testing.test-util/table-ref :people)) target-name)]
    {:type "empty"
     :name "only named people"
     :sql  (if (#{"metric" "measure"} kind)
             (str "SELECT * FROM " output " AS o(n) WHERE n <> 1")
             (str "SELECT * FROM " output " WHERE name IS NULL"))}))

(defn- shared-content-statuses
  "The status by kind of a test of each of `subject-eids`, the entity id of a transform by kind of content, which writes
  `<prefix>_<kind>`, in an archive of `files`."
  [prefix subject-eids files]
  (let [tests   (into {}
                      (map (fn [[kind subject-eid]]
                             [(str "collections/tests/" kind ".yaml")
                              (test-entity (subs (str "adhocShared" kind "Test00000000000") 0 21) subject-eid
                                           [(people-with-a-nameless)]
                                           [(only-named-people kind (str prefix "_" kind))])]))
                      subject-eids)
        results (:results (post-archive :crowberto 200 (merge files tests)))]
    (into {}
          (map (fn [kind] [kind (:status (result-for results (str "collections/tests/" kind ".yaml")))]))
          (keys subject-eids))))

(defn- statuses
  "Each kind of [[shared-eids]] with `status`."
  [status]
  (update-vals shared-eids (constantly status)))

(deftest adhoc-run-instance-subject-reads-archive-content-test
  (testing "a transform that only this instance has reads the archive's version of content that both hold"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (do-with-shared-content
         (fn [kind->query]
           (let [eid        (fn [kind] (subs (str "adhocInst" kind "Subject000000000") 0 21))
                 transforms (for [[kind query] kind->query]
                              (assoc (instance-transform (eid kind))
                                     :source {:type :query :query query}
                                     :target {:type     "table"
                                              :schema   (:schema (data-testing.test-util/table-ref :people))
                                              :name     (str "adhoc_inst_" kind)
                                              :database (mt/id)}))
                 run        (fn [files]
                              (shared-content-statuses "adhoc_inst" (into {} (map (juxt identity eid)) (keys kind->query))
                                                       files))]
             ((reduce (fn [thunk transform] #(mt/with-temp [:model/Transform _ transform] (thunk)))
                      (fn []
                        (testing "control: the archive does not hold it"
                          (is (= (statuses "passed") (run {}))))
                        (let [files (apply merge (vals (shared-content-files)))]
                          (is (= (statuses "failed") (run files)))
                          (testing "also when it is archived, as a saved run reads archived content"
                            (is (= (statuses "failed") (run (update-vals files #(assoc % :archived true))))))))
                      transforms)))))))))

(deftest adhoc-run-archive-content-below-instance-card-test
  (testing (str "an archive transform that reads a card of this instance reads the archive's version of the content that "
                "both hold below it, at any depth")
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (do-with-shared-content
         (fn [kind->query]
           (doseq [depth [1 2]]
             (testing (str "under " depth " card(s) of this instance")
               (let [top-eid    (fn [kind] (subs (str "adhocTop" kind "Card0000000000000") 0 21))
                     reader-eid (fn [kind] (subs (str "adhocRead" kind "Card000000000000") 0 21))
                     readers    (into {}
                                      (map (fn [kind]
                                             [(str "collections/transforms/" kind ".yaml")
                                              (query-transform (reader-eid kind) (str "adhoc_read_" kind)
                                                               (mbql-stage {:source-card (top-eid kind)}))]))
                                      (keys kind->query))
                     run        (fn [files]
                                  (shared-content-statuses "adhoc_read"
                                                           (into {} (map (juxt identity reader-eid)) (keys kind->query))
                                                           (merge readers files)))
                     with-top   (fn with-top [kind query levels thunk]
                                  (mt/with-temp [:model/Card {card-id :id} (cond-> {:database_id   (mt/id)
                                                                                    :dataset_query query}
                                                                             (= 1 levels) (assoc :entity_id (top-eid kind)))]
                                    (if (= 1 levels)
                                      (thunk)
                                      (let [mp (mt/metadata-provider)]
                                        (with-top kind (lib/query mp (lib.metadata/card mp card-id)) (dec levels) thunk)))))]
                 ((reduce (fn [thunk [kind query]] #(with-top kind query depth thunk))
                          (fn []
                            (testing "control: the archive does not hold it"
                              (is (= (statuses "passed") (run {}))))
                            (is (= (statuses "failed") (run (apply merge (vals (shared-content-files)))))))
                          kind->query)))))))))))

(defn- sql-over-card
  "A SQL query that selects every column of the card `card-id` through a card tag."
  [card-id]
  (let [tag (str "#" card-id)]
    (-> (lib/native-query (mt/metadata-provider) (str "SELECT * FROM {{" tag "}} AS c" card-id))
        (lib/with-template-tags {tag {:type :card :name tag :display-name "card" :card-id card-id}}))))

(defn- mbql-over-card
  "An MBQL query of the card `card-id`."
  [card-id]
  (let [mp (mt/metadata-provider)]
    (lib/query mp (lib.metadata/card mp card-id))))

(defn- do-with-card-chain
  "Call `f` with the id of the last of a chain of cards of this instance: the first has `query`, and each other one is
  what a function of `overs` makes of the id of the one before it."
  [query overs f]
  (mt/with-temp [:model/Card {card-id :id} {:database_id (mt/id) :dataset_query query}]
    (if-let [[over & more] (seq overs)]
      (do-with-card-chain (over card-id) more f)
      (f card-id))))

(deftest adhoc-run-archive-content-below-sql-card-tag-test
  (testing (str "SQL that reads a card of this instance through a card tag reads the archive's version of the content that "
                "both hold below it, whatever the cards between them are")
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (do-with-shared-content
         (fn [kind->query]
           (let [shared    (apply merge (vals (shared-content-files)))
                 unrelated {"collections/c/unrelated.yaml" (assoc (first (vals ((shared-content-files) "card")))
                                                                  :entity_id "adhocUnrelatedCard001")}
                 card-id   (t2/select-one-pk :model/Card :entity_id (shared-eids "card"))
                 ;; As the editor saves it: with the card tag of the snippet's text too.
                 snippet   (fn [snippet-id snippet-name]
                             (let [tag      (str "snippet: " snippet-name)
                                   card-tag (str "#" card-id)]
                               (assoc-in (lib/native-query (mt/metadata-provider)
                                                           (str "SELECT * FROM ({{" tag "}}) AS s"))
                                         [:stages 0 :template-tags]
                                         {tag      {:type         :snippet
                                                    :name         tag
                                                    :display-name "Snippet"
                                                    :id           "adhoc-snippet-tag"
                                                    :snippet-name snippet-name
                                                    :snippet-id   snippet-id}
                                          card-tag {:type         :card
                                                    :name         card-tag
                                                    :display-name "Card"
                                                    :id           "adhoc-card-tag"
                                                    :card-id      card-id}})))
                 target    {:type     "table"
                            :schema   (:schema (data-testing.test-util/table-ref :people))
                            :name     "adhoc_tag_reader"
                            :database (mt/id)}
                 run       (fn [kind subject files]
                             (let [{:keys [status error]}
                                   (first (:results (post-archive
                                                     :crowberto 200
                                                     (merge files subject
                                                            {"collections/tests/tag.yaml"
                                                             (test-entity "adhocTagReaderTest001" "adhocTagReader0000001"
                                                                          [(people-with-a-nameless)]
                                                                          [(only-named-people kind "adhoc_tag_reader")])}))))]
                               ;; With the message, so that a refusal shows why.
                               (if error [status (:message error)] status)))
                 check     (fn [kind subject]
                             (is (= {:nothing "passed" :unrelated "passed" :shared "failed"}
                                    {:nothing   (run kind subject {})
                                     :unrelated (run kind subject unrelated)
                                     :shared    (run kind subject shared)})))]
             (mt/with-temp [:model/NativeQuerySnippet {snippet-id :id} {:name    "reads a card"
                                                                        :content (str "SELECT * FROM {{#" card-id "}} AS c")}]
               (doseq [[chain kind query overs]
                       (concat
                        (for [[kind query] kind->query]
                          [(str kind " < card") kind query []])
                        [["card < SQL card" "card" (sql-over-card card-id) []]
                         ["card < snippet with a card tag < SQL card" "card" (snippet snippet-id "reads a card") []]
                         ["card < SQL card < MBQL card" "card" (sql-over-card card-id) [mbql-over-card]]
                         ["card < MBQL card < SQL card" "card" (kind->query "card") [sql-over-card]]
                         ["card < SQL card < MBQL card < SQL card" "card" (sql-over-card card-id)
                          [mbql-over-card sql-over-card]]])]
                 (do-with-card-chain
                  query overs
                  (fn [top-id]
                    (testing (str chain " < SQL of a transform")
                      (testing "that only this instance has"
                        (mt/with-temp [:model/Transform _ (assoc (instance-transform "adhocTagReader0000001")
                                                                 :source {:type :query :query (sql-over-card top-id)}
                                                                 :target target)]
                          (check kind {})))
                      (testing "from the archive"
                        (let [top-eid (t2/select-one-fn :entity_id :model/Card :id top-id)
                              tag     (str "#" top-eid)
                              sql     {:lib/type "mbql/query"
                                       :database (:name (mt/db))
                                       :stages   [{:lib/type      "mbql.stage/native"
                                                   :native        (str "SELECT * FROM {{" tag "}} AS top")
                                                   :template-tags {tag {:type         "card"
                                                                        :name         tag
                                                                        :display-name "top"
                                                                        :card-id      top-eid}}}]}]
                          (check kind {"collections/transforms/tag.yaml"
                                       (query-transform "adhocTagReader0000001" "adhoc_tag_reader" sql)})
                          ;; The archive's card names no archive content, so it is imported against this instance alone.
                          (doseq [[query-type query] {"SQL" sql, "MBQL" (mbql-stage {:source-card top-eid})}]
                            (testing (str "through a card of the archive in " query-type)
                              (check kind {"collections/c/between.yaml"
                                           (card-entity "adhocBetweenCard00001" "question" query)
                                           "collections/transforms/tag.yaml"
                                           (query-transform "adhocTagReader0000001" "adhoc_tag_reader"
                                                            (mbql-stage {:source-card "adhocBetweenCard00001"}))})))))))))))))))))

(deftest adhoc-run-archive-content-reads-hidden-column-test
  (testing (str "a query reads archive content, unchanged from this instance's version, that reads a sensitive or retired "
                "column, as it does once the content is imported")
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (do-with-shared-content
         (fn [kind->query]
           (let [people-tbl (:name (data-testing.test-util/table-ref :people))
                 named      ["not-null" {} (people-ref people-tbl "name")]
                 by-id      {:source-table (people-ref) :fields [(people-ref people-tbl "id")]}
                 unchanged  {"collections/c/shared.yaml"
                             (card-entity (shared-eids "card") "question" (mbql-stage (named-people-stage people-tbl)))
                             "databases/d/shared_segment.yaml"
                             (definition-entity "Segment" (shared-eids "segment")
                               (mbql-stage {:source-table (people-ref) :filters [named]}))
                             "databases/d/shared_measure.yaml"
                             (definition-entity "Measure" (shared-eids "measure")
                               (mbql-stage {:source-table (people-ref)
                                            :aggregation  [["count" {} (people-ref people-tbl "name")]]}))
                             "collections/c/shared_metric.yaml"
                             (card-entity (shared-eids "metric") "metric"
                                          (mbql-stage {:source-table (people-ref)
                                                       :aggregation  [["count" {}]]
                                                       :filters      [named]}))}
                 ;; From the archive, each names the content, and no column but the id.
                 from-archive {"card"    {:source-card (shared-eids "card")}
                               "segment" (assoc by-id :filters [["segment" {} (shared-eids "segment")]])
                               "measure" {:source-table (people-ref)
                                          :aggregation  [["measure" {} (shared-eids "measure")]]}
                               "metric"  {:source-table (people-ref)
                                          :aggregation  [["metric" {} (shared-eids "metric")]]}}
                 one-row    (fn [target-name]
                              (let [output (data-testing.test-util/qualified
                                            (:schema (data-testing.test-util/table-ref :people)) target-name)]
                                [{:type "empty"
                                  :name "one row, or a count of one"
                                  :sql  (str "SELECT o.*, COUNT(*) OVER () AS n FROM " output " AS o(a) "
                                             "WHERE a <> 1 OR (SELECT COUNT(*) FROM " output ") <> 1")}]))
                 run        (fn [files]
                              (update-vals (group-by :entity_id (:results (post-archive :crowberto 200 files)))
                                           (fn [[{:keys [status error]}]] (if error [status (:message error)] status))))
                 id-first   (fn [query]
                              (let [columns (lib/returned-columns query)]
                                (if (some #(= "name" (:name %)) columns)
                                  (lib/with-fields query [(some #(when (= "id" (:name %)) %) (lib/fieldable-columns query))])
                                  query)))]
             (doseq [visibility ["sensitive" "retired"]
                     kind       (keys from-archive)]
               (testing (str visibility ", " kind)
                 (mt/with-temp [:model/Transform _ (assoc (instance-transform "adhocHiddenReader0001")
                                                          :source {:type :query :query (id-first (kind->query kind))}
                                                          :target {:type     "table"
                                                                   :schema   (:schema (data-testing.test-util/table-ref
                                                                                       :people))
                                                                   :name     "adhoc_hidden_here"
                                                                   :database (mt/id)})]
                   (mt/with-temp-vals-in-db :model/Field (mt/id :people :name) {:visibility_type visibility}
                     (is (= {"adhocHiddenTest000001" "passed" "adhocHiddenTest000002" "passed"}
                            (run (merge unchanged
                                        {"collections/transforms/reader.yaml"
                                         (query-transform "adhocHiddenReader0002" "adhoc_hidden_archive"
                                                          (mbql-stage (cond-> (from-archive kind)
                                                                        (= "card" kind)
                                                                        (assoc :fields [["field" {:base-type "type/Integer"}
                                                                                         "id"]]))))
                                         "collections/tests/here.yaml"
                                         (test-entity "adhocHiddenTest000001" "adhocHiddenReader0001"
                                                      [(people-with-a-nameless)] (one-row "adhoc_hidden_here"))
                                         "collections/tests/archive.yaml"
                                         (test-entity "adhocHiddenTest000002" "adhocHiddenReader0002"
                                                      [(people-with-a-nameless)]
                                                      (one-row "adhoc_hidden_archive"))})))))))))))))))

(deftest adhoc-run-archive-model-metadata-names-archive-table-test
  (testing (str "an archive model whose query names no archive content, and whose result metadata names a table that only "
                "an archive transform writes, is read")
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (let [schema    (:schema (data-testing.test-util/table-ref :people))
              target    [(:name (mt/db)) schema "adhoc_named"]
              model-eid "adhocMetadataModel001"
              people    (people-with-a-nameless)
              named     (people-with-a-nameless "adhoc_named")
              mapped    (fn [column-name base-type]
                          {:name         column-name
                           :display_name column-name
                           :base_type    base-type
                           :field_ref    ["field" column-name {:base-type base-type}]
                           :id           (conj target column-name)
                           :table_id     target})
              cases     {"SQL model with columns mapped to the table"
                         {:query    {:lib/type "mbql/query"
                                     :database (:name (mt/db))
                                     :stages   [{:lib/type "mbql.stage/native"
                                                 :native   (str "SELECT id, name FROM "
                                                                (data-testing.test-util/qualified schema "adhoc_named")
                                                                " WHERE name IS NOT NULL")}]}
                          :metadata [(mapped "id" "type/Integer") (mapped "name" "type/Text")]
                          :input    named}
                         "MBQL model with a foreign key to the table"
                         {:query    (mbql-stage (named-people-stage (:name (data-testing.test-util/table-ref :people))))
                          :metadata [{:name               "id"
                                      :display_name       "Id"
                                      :semantic_type      "type/FK"
                                      :fk_target_field_id (conj target "id")}
                                     {:name "name" :display_name "Name"}]
                          :input    people}
                         "SQL model with a field ref whose source field is a column of the table"
                         {:query    {:lib/type "mbql/query"
                                     :database (:name (mt/db))
                                     :stages   [{:lib/type "mbql.stage/native"
                                                 :native   (str "SELECT id, name FROM "
                                                                (data-testing.test-util/qualified :people)
                                                                " WHERE name IS NOT NULL")}]}
                          :metadata [{:name         "id"
                                      :display_name "Id"
                                      :base_type    "type/Integer"
                                      :field_ref    ["field" (conj (people-ref) "id")
                                                     {:source-field (conj target "id")}]}
                                     {:name "name" :display_name "Name" :base_type "type/Text"}]
                          :input    people}}]
          (doseq [[case-name {:keys [query metadata input]}] cases]
            (testing case-name
              (is (= {"adhocMetadataTest0001" "passed" "adhocMetadataTest0002" "passed"}
                     (update-vals
                      (group-by :entity_id
                                (:results
                                 (post-archive
                                  :crowberto 200
                                  {"collections/transforms/writer.yaml"
                                   (query-transform "adhocMetadataWriter01" "adhoc_named"
                                                    (:query (:source (transform-entity))))
                                   "collections/c/model.yaml"
                                   (assoc (card-entity model-eid "model" query) :result_metadata metadata)
                                   "collections/transforms/reader.yaml"
                                   (query-transform "adhocMetadataReader01" "adhoc_reads_model"
                                                    (mbql-stage {:source-card model-eid}))
                                   "collections/tests/reader.yaml"
                                   (test-entity "adhocMetadataTest0001" "adhocMetadataReader01" [input]
                                                [(only-named-people "card" "adhoc_reads_model")])
                                   ;; Declares the columns of the table, which gives the archive's table its columns.
                                   "collections/transforms/reads_table.yaml"
                                   (query-transform "adhocMetadataReader02" "adhoc_reads_table"
                                                    (mbql-stage (named-people-stage "adhoc_named")))
                                   "collections/tests/reads_table.yaml"
                                   (test-entity "adhocMetadataTest0002" "adhocMetadataReader02" [named]
                                                [(only-named-people "card" "adhoc_reads_table")])})))
                      (fn [[{:keys [status error]}]] (if error [status (:message error)] status))))))))))))

(deftest adhoc-run-archive-model-metadata-names-hidden-column-test
  (testing (str "a model over a card of the archive, with columns mapped to those of a table as an export writes them, "
                "is read when one of them is sensitive or retired, as it is once the archive is imported")
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (let [people-tbl (:name (data-testing.test-util/table-ref :people))
              card-eid   "adhocMappedCard000001"
              model-eid  "adhocMappedModel00001"
              tag        (str "#" card-eid)
              queries    {"SQL"  {:lib/type "mbql/query"
                                  :database (:name (mt/db))
                                  :stages   [{:lib/type      "mbql.stage/native"
                                              :native        (str "SELECT * FROM {{" tag "}} AS c")
                                              :template-tags [{:type         "card"
                                                               :name         tag
                                                               :display-name "card"
                                                               :card-id      card-eid}]}]}
                          "MBQL" (mbql-stage {:source-card card-eid})}
              mapped     (fn [column-name base-type]
                           {:name           column-name
                            :display_name   column-name
                            :base_type      base-type
                            :effective_type base-type
                            :field_ref      ["field" column-name {:base-type base-type}]
                            :id             (conj (people-ref) column-name)
                            :table_id       (people-ref)})
              run        (fn [query card-stage]
                           (let [{:keys [status error]}
                                 (first (:results
                                         (post-archive
                                          :crowberto 200
                                          {"collections/c/card.yaml"
                                           (card-entity card-eid "question" (mbql-stage card-stage))
                                           "collections/c/model.yaml"
                                           (assoc (card-entity model-eid "model" query)
                                                  :result_metadata [(mapped "id" "type/Integer")
                                                                    (mapped "name" "type/Text")])
                                           "collections/transforms/reader.yaml"
                                           (query-transform "adhocMappedReader0001" "adhoc_reads_mapped"
                                                            (mbql-stage {:source-card model-eid}))
                                           "collections/tests/reader.yaml"
                                           (test-entity "adhocMappedTest000001" "adhocMappedReader0001"
                                                        [(people-with-a-nameless)]
                                                        [(only-named-people "card" "adhoc_reads_mapped")])})))]
                             (if error [status (:message error)] status)))
              named      (named-people-stage people-tbl)]
          (doseq [visibility         ["normal" "sensitive" "retired"]
                  [query-type query] queries]
            (testing (str visibility ", " query-type " model")
              (mt/with-temp-vals-in-db :model/Field (mt/id :people :name) {:visibility_type visibility}
                (is (= "passed" (run query named)))
                (testing "control: it reads the archive's card"
                  (is (= "failed" (run query (dissoc named :filters)))))))))))))

(defn- mapped-column
  "The exported result metadata of a column of a SQL model that is mapped to the column `column-name` of the people."
  [column-name base-type]
  {:name         column-name
   :display_name column-name
   :base_type    base-type
   :field_ref    ["field" column-name {:base-type base-type}]
   :id           (conj (people-ref) column-name)
   :table_id     (people-ref)})

(defn- no-null-output-names
  "An expectation that no name in the output of a card test is null."
  []
  {:type "empty" :name "only named people" :sql "SELECT * FROM {{output}} WHERE name IS NULL"})

(deftest adhoc-run-card-metadata-names-hidden-column-and-target-test
  (testing (str "a card whose result metadata names a sensitive column and a table that an archive transform writes "
                "passes its own test, which imports its query alone, and makes the test of a transform that reads it "
                "refused")
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (let [eid     "adhocHiddenAndTarget1"
              target  "adhoc_hidden_and_target"
              archive {"collections/transforms/writer.yaml"
                       (query-transform "adhocHiddenWriter0001" target (:query (:source (transform-entity))))
                       "collections/c/model.yaml"
                       (assoc (card-entity eid "model"
                                           {:lib/type "mbql/query"
                                            :database (:name (mt/db))
                                            :stages   [{:lib/type "mbql.stage/native"
                                                        :native   (str "SELECT id, name FROM "
                                                                       (data-testing.test-util/qualified :people)
                                                                       " WHERE name IS NOT NULL")}]})
                              :result_metadata [(assoc (mapped-column "id" "type/Integer")
                                                       :fk_target_field_id (conj (people-ref target) "id"))
                                                (mapped-column "name" "type/Text")])
                       "collections/tests/card.yaml"
                       (subject-test "CardTest" :card_id "adhocHiddenCardTest01" eid
                                     [(people-with-a-nameless)] [(no-null-output-names)])
                       "collections/transforms/reader.yaml"
                       (query-transform "adhocHiddenReader0001" "adhoc_hidden_reader" (mbql-stage {:source-card eid}))
                       "collections/tests/reader.yaml"
                       (test-entity "adhocHiddenReaderTst1" "adhocHiddenReader0001"
                                    [(people-with-a-nameless)] [(only-named-people "card" "adhoc_hidden_reader")])
                       ;; Declares the columns of the table that the archive's transform writes.
                       "collections/transforms/reads_target.yaml"
                       (query-transform "adhocHiddenReader0002" "adhoc_hidden_reads"
                                        (mbql-stage (named-people-stage target)))
                       "collections/tests/reads_target.yaml"
                       (test-entity "adhocHiddenReaderTst2" "adhocHiddenReader0002"
                                    [(people-with-a-nameless target)]
                                    [(only-named-people "card" "adhoc_hidden_reads")])}
              run     (fn []
                        (let [{:keys [results]} (post-archive :crowberto 200 archive)]
                          (mapv #(:status (result-for results (str "collections/tests/" % ".yaml")))
                                ["card" "reader" "reads_target"])))]
          (testing "control: the column is not sensitive"
            (is (= ["passed" "passed" "passed"] (run))))
          (mt/with-temp-vals-in-db :model/Field (mt/id :people :name) {:visibility_type "sensitive"}
            (is (= ["passed" "refused" "passed"] (run)))))))))

(defn- cards-with-tests
  "The files of an archive of `n` cards on the people that name no archive content, MBQL questions and SQL models with
  mapped columns in turn, each reading another column besides the id and name, and a test of each: of the card, or with
  `:transform` as `subject` of a transform that reads it."
  [n subject]
  (let [people-tbl (:name (data-testing.test-util/table-ref :people))
        columns    ["address" "email" "password" "city" "state" "source" "zip"]
        people     [{:table  (data-testing.test-util/table-ref :people)
                     :format "sql"
                     :sql    (str "SELECT * FROM " (data-testing.test-util/qualified :people) " WHERE id = 1")}]]
    (into {}
          (mapcat (fn [i]
                    (let [column   (nth columns (mod i (count columns)))
                          eid      (fn [prefix] (format "%s%05d" prefix i))
                          card-eid (eid "adhocCountedCard")
                          card     (if (even? i)
                                     (card-entity card-eid "question"
                                                  (mbql-stage {:source-table (people-ref)
                                                               :fields       (for [column ["id" "name" column]]
                                                                               (people-ref people-tbl column))}))
                                     (assoc (card-entity card-eid "model"
                                                         {:lib/type "mbql/query"
                                                          :database (:name (mt/db))
                                                          :stages   [{:lib/type "mbql.stage/native"
                                                                      :native   (str "SELECT id, name, " column " FROM "
                                                                                     (data-testing.test-util/qualified
                                                                                      :people))}]})
                                            :result_metadata [(mapped-column "id" "type/Integer")
                                                              (mapped-column "name" "type/Text")
                                                              (mapped-column column "type/Text")]))]
                      (into {(str "collections/c/" i ".yaml") card}
                            (if (= :transform subject)
                              {(str "collections/transforms/" i ".yaml")
                               (query-transform (eid "adhocCountedXfrm") "adhoc_counted"
                                                (mbql-stage {:source-card card-eid}))
                               (str "collections/tests/" i ".yaml")
                               (test-entity (eid "adhocCountedTest") (eid "adhocCountedXfrm") people
                                            [(only-named-people "card" "adhoc_counted")])}
                              {(str "collections/tests/" i ".yaml")
                               (subject-test "CardTest" :card_id (eid "adhocCountedTest") card-eid people
                                             [(no-null-output-names)])})))))
          (range n))))

(deftest adhoc-run-statements-do-not-grow-with-archive-cards-test
  (testing (str "the imports of a run send as many app-DB statements for 60 tests over 60 archive cards as for 14 over "
                "14, which name the same columns")
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (let [import-column (dynamic-redefs/original-fn #'data-testing.archive-content/import-column)
              statements    (atom 0)
              ;; Also the imports that the runner starts, as a card is imported when a query first reads it.
              counted       (fn [& args]
                              (t2/with-call-count [call-count]
                                (let [imported (apply import-column args)]
                                  (swap! statements + (call-count))
                                  imported)))
              ;; The questions then name archive content themselves.
              with-segment  (fn [files]
                              (assoc (update-vals files #(cond-> %
                                                           (= "question" (:type %))
                                                           (assoc-in [:dataset_query :stages 0 :filters]
                                                                     [["segment" {} "adhocCountedSegment01"]])))
                                     "databases/d/segment.yaml"
                                     (definition-entity "Segment" "adhocCountedSegment01"
                                       (mbql-stage {:source-table (people-ref)
                                                    :filters      [["not-null" {} ["field" {} (conj (people-ref) "name")]]]}))))
              run           (fn [n subject edit-files]
                              (reset! statements 0)
                              (let [response (mt/with-dynamic-fn-redefs
                                               [data-testing.archive-content/import-column counted]
                                               (post-archive :crowberto 200 (edit-files (cards-with-tests n subject))))]
                                {:statuses   (frequencies (map :status (:results response)))
                                 :statements @statements}))]
          (doseq [[case-name subject edit-files] [["a card" :card identity]
                                                  ["a transform" :transform identity]
                                                  ["a card that uses an archive segment" :card with-segment]]]
            (testing (str "a test of " case-name)
              (run 1 subject edit-files)
              (let [few (run 14 subject edit-files)]
                (testing "premise: the tests ran, and the imports sent statements"
                  (is (=? {:statuses {"passed" 14} :statements pos?} few)))
                (is (= (assoc few :statuses {"passed" 60})
                       (run 60 subject edit-files)))))))))))

(deftest instance-store-answers-as-the-app-db-store-test
  (testing (str "the store that looks up at once what the archive names in a Database answers as the app DB store, also for "
                "a table of the same schema and name in another Database, and when a malformed card fails that lookup")
    (mt/with-temp [:model/Database {db-1 :id} {:name "batched one" :engine :h2 :details {}}
                   :model/Database {db-2 :id} {:name "batched two" :engine :h2 :details {}}
                   :model/Table {table-1 :id} {:db_id db-1 :schema "PUBLIC" :name "people"}
                   :model/Table {table-2 :id} {:db_id db-2 :schema "PUBLIC" :name "people"}
                   :model/Field {field-1 :id} {:table_id table-1 :name "id"}
                   :model/Field {field-2 :id} {:table_id table-2 :name "id"}]
      (let [db-ids    {"batched one" db-1 "batched two" db-2}
            table     (fn [db-name] [db-name "PUBLIC" "people"])
            card      (fn [eid db-name]
                        (card-entity eid "question"
                                     {:lib/type "mbql/query"
                                      :database db-name
                                      :stages   [{:lib/type     "mbql.stage/mbql"
                                                  :source-table (table db-name)
                                                  :fields       (vec (for [column ["id" "no such column"]]
                                                                       ["field" {} (conj (table db-name) column)]))}]}))
            cards     [(card "adhocBatchedCard00001" "batched one") (card "adhocBatchedCard00002" "batched two")]
            malformed (assoc (card "adhocBatchedCard00003" "batched one") :result_metadata 5)
            ids       (fn [store model refs]
                        (update-vals (serialization.protocol/select-by-refs store model (set refs) [:id]) :id))
            lookups   [[:model/Database (keys db-ids) {"batched one" db-1 "batched two" db-2}]
                       [:model/Table (map table (keys db-ids)) {(table "batched one") table-1 (table "batched two") table-2}]
                       [:model/Field
                        (for [db-name (keys db-ids), column ["id" "no such column"]] (conj (table db-name) column))
                        {(conj (table "batched one") "id") field-1 (conj (table "batched two") "id") field-2}]]]
        (doseq [[case-name cards] {"each card is well-formed" cards, "one card is malformed" (conj cards malformed)}
                [db-name db-id]   db-ids
                :let              [content (data-testing.archive-content/build
                                            (into {} (map (juxt #(vector :model/Card (:entity_id %)) identity)) cards)
                                            {} [] {} db-ids)
                                   store   (:on-instance (data-testing.archive-content/provider-and-store
                                                          content {:id db-id :name db-name :engine :h2}))]
                [model refs expected] lookups]
          (testing (str case-name ", " db-name ", " model)
            (is (= expected
                   (ids serialization/app-db-store model refs)
                   (ids store model refs)))
            (doseq [ref refs]
              (is (= (select-keys expected [ref])
                     (ids store model [ref]))))))))))

(deftest adhoc-run-malformed-unused-card-test
  (testing "a card of the archive that no test uses and whose references are malformed changes no result"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (let [db-name  (:name (mt/db))
              card     (fn [query] (card-entity "adhocMalformedCard001" "model" query))
              reads    (fn [field-ref]
                         (card (mbql-stage {:source-table (people-ref) :fields [["field" {} field-ref]]})))
              metadata (fn [result-metadata]
                         (assoc (card (mbql-stage {:source-table (people-ref)})) :result_metadata result-metadata))
              passed   (for [i (range 3)] [(str "adhocCountedTest0000" i) "passed"])]
          (doseq [subject          [:card :transform]
                  [case-name card] {"a field without a column"    (reads (people-ref))
                                    "a field of a database alone" (reads [db-name])
                                    "a column named by a number"  (reads (conj (people-ref) 5))
                                    "a column named by a map"     (reads (conj (people-ref) {:a 1}))
                                    "a name with a null byte"     (reads (conj (people-ref) "a\u0000b"))
                                    "a query that is no query"    (card {:database db-name :stages "none"})
                                    "metadata that is a string"   (metadata "none")
                                    "metadata that is a number"   (metadata 5)
                                    "metadata with a short field" (metadata [{:name "id" :id [db-name nil 5]}])}]
            (testing (str case-name ", with a test of a " (name subject))
              (is (= passed
                     (map (juxt :entity_id :status)
                          (:results (post-archive :crowberto 200
                                                  (assoc (cards-with-tests 3 subject)
                                                         "collections/c/unused.yaml" card)))))))))))))

(deftest adhoc-run-instance-query-subjects-read-archive-content-test
  (testing "a card, segment or measure that only this instance has reads the archive's version of content that both hold"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (do-with-shared-content
         (fn [kind->query]
           (let [mp      (mt/metadata-provider)
                 people  (lib/query mp (lib.metadata/table mp (mt/id :people)))
                 id-of   (fn [model kind] (t2/select-one-pk model :entity_id (shared-eids kind)))
                 output  (fn [condition] [{:type "empty" :name "named" :sql (str "SELECT * FROM {{output}} WHERE " condition)}])
                 tests   (into {}
                               (map (fn [[model subject-key subject-eid condition]]
                                      [(str "collections/tests/" model ".yaml")
                                       (subject-test model subject-key (subs (str "adhoc" model "000000000000000") 0 21)
                                                     subject-eid [(people-with-a-nameless)] (output condition))]))
                               [["CardTest" :card_id "adhocInstanceCard0001" "name IS NULL"]
                                ["SegmentTest" :segment_id "adhocInstanceSegment1" "name IS NULL"]
                                ["MeasureTest" :measure_id "adhocInstanceMeasure1" "result <> 1"]])
                 results (fn [files] (into #{} (map (juxt :test_type (comp :from :subject) :status))
                                           (:results (post-archive :crowberto 200 (merge files tests)))))]
             (mt/with-temp [:model/Card    _ {:entity_id     "adhocInstanceCard0001"
                                              :database_id   (mt/id)
                                              :dataset_query (kind->query "card")}
                            :model/Segment _ {:entity_id  "adhocInstanceSegment1"
                                              :table_id   (mt/id :people)
                                              :definition (lib/filter people (lib.metadata/segment
                                                                              mp (id-of :model/Segment "segment")))}
                            :model/Measure _ {:entity_id  "adhocInstanceMeasure1"
                                              :table_id   (mt/id :people)
                                              :definition (lib/aggregate people (lib.metadata/measure
                                                                                 mp (id-of :model/Measure "measure")))}]
               (testing "control: the archive does not hold it"
                 (is (= #{["card" "instance" "passed"] ["segment" "instance" "passed"] ["measure" "instance" "passed"]}
                        (results {}))))
               (is (= #{["card" "instance" "failed"] ["segment" "instance" "failed"] ["measure" "instance" "failed"]}
                      (results (apply merge (vals (shared-content-files))))))))))))))

(deftest adhoc-run-archive-content-never-falls-back-test
  (testing "a query of this instance that cannot read the archive's version of its content never reads this instance's"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (do-with-shared-content
         (fn [kind->query]
           (let [card     (first (vals ((shared-content-files) "card")))
                 file     (first (keys ((shared-content-files) "card")))
                 reader   (fn [kind eid]
                            (assoc (instance-transform eid)
                                   :source {:type :query :query (kind->query kind)}
                                   :target {:type     "table"
                                            :schema   (:schema (data-testing.test-util/table-ref :people))
                                            :name     (str "adhoc_never_" kind)
                                            :database (mt/id)}))
                 run      (fn [kind entity]
                            (first (:results (post-archive
                                              :crowberto 200
                                              {file entity
                                               "collections/tests/reader.yaml"
                                               (test-entity "adhocNeverFallsBack01"
                                                            ({"card"   "adhocNeverReader00001"
                                                              "metric" "adhocNeverReader00002"
                                                              "tag"    "adhocNeverReader00003"} kind)
                                                            [(people-with-a-nameless)]
                                                            [(only-named-people kind (str "adhoc_never_" kind))])}))))
                 refused  (fn [message] {:status "refused" :error {:message message}})]
             (mt/with-temp [:model/Transform _ (reader "card" "adhocNeverReader00001")
                            :model/Transform _ (reader "metric" "adhocNeverReader00002")
                            :model/Transform _ (assoc-in (reader "tag" "adhocNeverReader00003")
                                                         [:source :query]
                                                         (sql-over-card (t2/select-one-pk :model/Card
                                                                                          :entity_id (shared-eids "card"))))]
               (testing "control: the archive's card is another one"
                 (is (=? {:status "passed"} (run "card" (assoc card :entity_id "adhocUnrelatedCard001")))))
               (testing "the archive's card does not import"
                 (is (=? (refused #"(?s).*Table .*no_such_table.* was not found.*")
                         (run "card" (assoc card :dataset_query (mbql-stage (named-people-stage "no_such_table")))))))
               (testing "the archive makes the metric a question"
                 (is (=? (refused #"(?s).*metric.*") (run "metric" (assoc card :entity_id (shared-eids "metric"))))))
               (testing "the archive moves the card to another Database"
                 (mt/with-temp [:model/Database _ {:name "adhoc other database" :engine :postgres :details {}}]
                   (let [moved (assoc card :dataset_query {:lib/type "mbql/query"
                                                           :database "adhoc other database"
                                                           :stages   [{:lib/type "mbql.stage/native"
                                                                       :native   (str "SELECT id, name FROM "
                                                                                      (data-testing.test-util/qualified
                                                                                       :people))}]})]
                     (doseq [kind ["card" "tag"]]
                       (testing kind
                         (is (=? (refused #"(?s).*does not match metadata provider database.*") (run kind moved))))))))
               (testing "the archive's card is archived: it is read, as a saved run reads an archived card"
                 (is (=? {:status "failed"} (run "card" (assoc card :archived true)))))
               (testing "two Databases share the name that the archive's card gives"
                 (mt/with-temp [:model/Database _ {:name (:name (mt/db)) :engine :h2 :details {}}]
                   (testing "the message is that sentence alone, without the function that the query processor names"
                     (is (=? (refused (format (str "More than one database on this instance is named \"%s\", so the "
                                                   "archive could mean any of them.")
                                              (:name (mt/db))))
                             (run "card" card))))
                   (testing "control: a card that the query does not read"
                     (is (=? {:status "passed"} (run "card" (assoc card :entity_id "adhocUnrelatedCard001")))))))))))))))

(deftest archive-content-provider-does-not-share-a-cache-test
  (testing "the archive's version of a card is read although this instance's provider has cached this instance's version"
    (mt/test-driver :postgres
      (do-with-shared-content
       (fn [_kind->query]
         (let [card-id  (t2/select-one-pk :model/Card :entity_id (shared-eids "card"))
               database {:id (mt/id) :name (:name (mt/db)) :engine :postgres}
               card     (first (vals ((shared-content-files) "card")))
               content  (data-testing.archive-content/build {[:model/Card (shared-eids "card")] card}
                                                            {[:model/Card (shared-eids "card")] card-id}
                                                            [] {} {(:name database) (:id database)})
               filters  (fn [provider] (count (lib/filters (:dataset-query (lib.metadata/card provider card-id)))))]
           (lib-be/with-metadata-provider-cache
             ;; Both before either reads the card, as a run resolves the subjects of all its tests before it runs one.
             (let [instance (lib-be/application-database-metadata-provider (mt/id))
                   archive  (:provider (data-testing.archive-content/provider-and-store content database))]
               (testing "premise: this instance's version has a filter"
                 (is (= 1 (filters instance))))
               (is (= 0 (filters archive)))))))))))

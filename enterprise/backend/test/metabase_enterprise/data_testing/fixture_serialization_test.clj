(ns metabase-enterprise.data-testing.fixture-serialization-test
  "Serialization and remote sync of test fixtures: a fixture is a file of its own in `data_test_fixtures/`, and a pull
  loads and deletes fixtures whatever the tests that name them."
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [malli.core :as mc]
   [metabase-enterprise.data-testing.schema :as data-testing.schema]
   [metabase-enterprise.data-testing.test-type :as data-testing.test-type]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase-enterprise.remote-sync.test-util :as remote-sync.tu]
   [metabase-enterprise.serialization.test-util :as ts]
   [metabase-enterprise.serialization.v2.extract :as extract]
   [metabase-enterprise.serialization.v2.ingest :as ingest]
   [metabase-enterprise.serialization.v2.load :as serdes.load]
   [metabase-enterprise.serialization.v2.storage :as storage]
   [metabase-enterprise.serialization.v2.storage.files :as storage.files]
   [metabase.actions.models :as actions.models]
   [metabase.actions.schema :as actions.schema]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.yaml :as yaml]
   [metabase.warehouses.serialization :as warehouses.serialization]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

;; The H2 app DBs of [[ts/with-dbs]] are set up from the test app DB, which must be initialized first.
(use-fixtures :once (fixtures/initialize :db))

(def ^:private fixture-columns [{:name "ID" :cast_type "INTEGER"} {:name "TOTAL" :cast_type "DECIMAL(10,2)"}])

(def ^:private fixture-rows [{"ID" 1 "TOTAL" 9.99} {"ID" 2 "TOTAL" nil}])

(defn- fixture-inputs
  "Inputs of a test that read the fixture with `entity-id` for the table `ORDERS`."
  [entity-id]
  [{:table {:schema "PUBLIC" :name "ORDERS"} :format :fixture :fixture_id entity-id}])

(deftest export-import-round-trip-test
  (testing "a fixture is exported to a file of its own, and imported with the test that names it"
    (ts/with-random-dump-dir [dump-dir "serdesv2-"]
      (ts/with-dbs [source-db dest-db]
        (let [[fixture-eid test-eid]
              (ts/with-db source-db
                (let [db      (ts/create! :model/Database :name "my-db")
                      coll    (ts/create! :model/Collection :name "Finance")
                      creator (ts/create! :model/User :email "creator@example.com")
                      fixture (ts/create! :model/TestFixture
                                          :name         "orders two rows"
                                          :creator_id   (:id creator)
                                          :columns      fixture-columns
                                          :fixture_rows fixture-rows)
                      card    (ts/create! :model/Card
                                          :name          "Revenue"
                                          :collection_id (:id coll)
                                          :database_id   (:id db)
                                          :creator_id    (:id creator)
                                          :dataset_query (lib/native-query
                                                          (lib-be/application-database-metadata-provider (:id db))
                                                          "SELECT ID FROM PUBLIC.ORDERS"))
                      test    (ts/create! :model/CardTest
                                          :card_id      (:id card)
                                          :creator_id   (:id creator)
                                          :name         "Revenue from fixture"
                                          :inputs       (fixture-inputs (:entity_id fixture))
                                          :expectations [{:type :empty :name "n" :sql "SELECT * FROM {{output}} WHERE ID < 0"}])]
                  (storage/store! (seq (into [] (extract/extract {:include-h2? true}))) (storage.files/file-writer dump-dir))
                  [(:entity_id fixture) (:entity_id test)]))]
          (testing "the fixture's file is in data_test_fixtures, named after the fixture, with its columns and rows"
            (is (= {:name        "orders two rows"
                    :entity_id   fixture-eid
                    :format      "rows"
                    :columns     [{:name "ID" :cast_type "INTEGER"} {:name "TOTAL" :cast_type "DECIMAL(10,2)"}]
                    :rows        [{:ID 1 :TOTAL 9.99} {:ID 2 :TOTAL nil}]
                    :creator_id  "creator@example.com"
                    :serdes/meta [{:model "TestFixture"}]}
                   (yaml/parse-string (slurp (io/file dump-dir "data_test_fixtures" "orders_two_rows.yaml"))))))
          (testing "the test's file names the fixture by its entity id"
            (is (str/includes? (slurp (io/file dump-dir "collections" "main" "finance" "revenue" "revenue_from_fixture.yaml"))
                               (str "fixture_id: " fixture-eid))))
          (ts/with-db dest-db
            ;; The source's warehouse database is H2, which an import refuses outside tests.
            (mt/with-dynamic-fn-redefs [warehouses.serialization/assert-not-h2! (constantly nil)]
              (is (serdes.load/load-metabase! (ingest/ingest-yaml dump-dir))))
            (testing "the import has the fixture, with its columns and rows, and the test that names it"
              (is (=? {:name         "orders two rows"
                       :format       :rows
                       :columns      fixture-columns
                       :fixture_rows fixture-rows
                       :creator_id   (t2/select-one-pk :model/User :email "creator@example.com")}
                      (t2/select-one :model/TestFixture :entity_id fixture-eid)))
              (is (= (fixture-inputs fixture-eid)
                     (t2/select-one-fn :inputs :model/CardTest :entity_id test-eid))))))))))

(deftest import-refuses-a-fixture-whose-rows-lack-a-declared-column-test
  (ts/with-random-dump-dir [dump-dir "serdesv2-"]
    (ts/with-dbs [source-db dest-db control-db]
      (let [eid    (ts/with-db source-db
                     (let [creator (ts/create! :model/User :email "creator@example.com")
                           fixture (ts/create! :model/TestFixture :name "orders" :creator_id (:id creator)
                                               :columns fixture-columns :fixture_rows [{"ID" 1 "TOTAL" 9.99}])]
                       (storage/store! (seq (into [] (extract/extract {:include-h2? true})))
                                       (storage.files/file-writer dump-dir))
                       (:entity_id fixture)))
            file   (io/file dump-dir "data_test_fixtures" "orders.yaml")
            ;; Production does not check `mu/defn` schemas, so the imports run with the checks off, as production runs them.
            import! #(mu/disable-enforcement
                       (mt/with-dynamic-fn-redefs [warehouses.serialization/assert-not-h2! (constantly nil)]
                         (serdes.load/load-metabase! (ingest/ingest-yaml dump-dir))))]
        (testing "control: the exported file imports"
          (ts/with-db control-db
            (import!)
            (is (t2/exists? :model/TestFixture :entity_id eid))))
        (spit file (str/replace (slurp file) #"(?m)^\s*TOTAL: 9\.99\n" ""))
        (testing "premise: the edited file's row lacks the declared column TOTAL"
          (is (= [{:ID 1}] (:rows (yaml/parse-string (slurp file))))))
        (testing "an import of a fixture whose row lacks a declared column is refused"
          (ts/with-db dest-db
            (is (some #(str/includes? (str (ex-message %)) "do not carry exactly its columns")
                      (try (import!) nil (catch Exception e (take-while some? (iterate ex-cause e))))))
            (is (not (t2/exists? :model/TestFixture :entity_id eid)))))))))

(defn- create-query-action!
  "Create, in the current app DB, a model in `coll` on `db` and a query action of it by `creator`. Returns the action's
  id."
  [db coll creator]
  (let [model (ts/create! :model/Card
                          :name "Orders" :type :model :database_id (:id db) :collection_id (:id coll)
                          :creator_id (:id creator)
                          :dataset_query (lib/native-query (lib-be/application-database-metadata-provider (:id db))
                                                           "SELECT 1 AS ID"))]
    (:id (first (actions.models/create-actions!
                 [(lib/normalize ::actions.schema/action.for-insert
                                 {:type          :query
                                  :name          "Refund"
                                  :model_id      (:id model)
                                  :database_id   (:id db)
                                  :creator_id    (:id creator)
                                  :dataset_query {:database (:id db)
                                                  :type     :native
                                                  :native   {:query "UPDATE PUBLIC.ORDERS SET TOTAL = 0 WHERE ID = 1"}}})])))))

(deftest action-test-with-a-fixture-round-trip-test
  (testing "an export without transforms takes the fixture that an action test names, and an import loads both"
    (ts/with-random-dump-dir [dump-dir "serdesv2-"]
      (ts/with-dbs [source-db dest-db]
        (let [[fixture-eid test-eid]
              (ts/with-db source-db
                (let [db        (ts/create! :model/Database :name "my-db" :engine :postgres)
                      coll      (ts/create! :model/Collection :name "Finance")
                      creator   (ts/create! :model/User :email "creator@example.com")
                      fixture   (ts/create! :model/TestFixture
                                            :name         "orders two rows"
                                            :creator_id   (:id creator)
                                            :columns      fixture-columns
                                            :fixture_rows fixture-rows)
                      _unused   (ts/create! :model/TestFixture
                                            :name         "used by nothing"
                                            :creator_id   (:id creator)
                                            :columns      fixture-columns
                                            :fixture_rows fixture-rows)
                      action-id (create-query-action! db coll creator)
                      test      (ts/create! :model/ActionTest
                                            :action_id  action-id
                                            :creator_id (:id creator)
                                            :name       "Refund from fixture"
                                            :inputs     (fixture-inputs (:entity_id fixture)))]
                  (storage/store! (seq (into [] (extract/extract {:no-transforms true})))
                                  (storage.files/file-writer dump-dir))
                  [(:entity_id fixture) (:entity_id test)]))]
          (testing "the export holds the fixture the test names, and not the one no test names"
            (is (= ["orders_two_rows.yaml"]
                   (vec (.list (io/file dump-dir "data_test_fixtures"))))))
          (testing "premise: the test's file names the fixture by its entity id"
            (is (str/includes? (slurp (io/file dump-dir "collections" "main" "finance" "refund" "refund_from_fixture.yaml"))
                               (str "fixture_id: " fixture-eid))))
          (ts/with-db dest-db
            (is (serdes.load/load-metabase! (ingest/ingest-yaml dump-dir)))
            (testing "the import has the fixture, with its columns and rows, and the action test that names it"
              (is (=? {:name "orders two rows" :columns fixture-columns :fixture_rows fixture-rows}
                      (t2/select-one :model/TestFixture :entity_id fixture-eid)))
              (is (= (fixture-inputs fixture-eid)
                     (t2/select-one-fn :inputs :model/ActionTest :entity_id test-eid))))))))))

(deftest every-saved-test-model-names-its-fixtures-as-export-dependencies-test
  (mt/with-temp [:model/TestFixture {fixture-id :id fixture-eid :entity_id} {}]
    (doseq [test-type (mc/children (mr/resolve-schema ::data-testing.schema/test-type))
            :let      [model (:model (data-testing.test-type/spec test-type))]]
      (testing (str model " depends on the fixture that an input of it names")
        (is (= [#{[:model/TestFixture fixture-id]} #{}]
               (serialization/export-dependencies model [{:inputs (fixture-inputs fixture-eid)}
                                                         {:inputs []}])))))))

(defn- exported-fixture-names
  "The names of the TestFixtures that an export of `opts` from the current app DB takes."
  [opts]
  (into #{}
        (keep #(when (= "TestFixture" (-> % :serdes/meta last :model)) (:name %)))
        (extract/extract (assoc opts :include-h2? true))))

(deftest export-takes-the-fixtures-its-tests-use-test
  (ts/with-dbs [source-db]
    (ts/with-db source-db
      (let [db       (ts/create! :model/Database :name "my-db")
            table    (ts/create! :model/Table :name "ORDERS" :schema "PUBLIC" :db_id (:id db))
            field    (ts/create! :model/Field :name "ID" :table_id (:id table))
            mp       (lib-be/application-database-metadata-provider (:id db))
            creator  (ts/create! :model/User :email "creator@example.com")
            coll     (ts/create! :model/Collection :name "Finance")
            fixture! (fn [fixture-name]
                       (ts/create! :model/TestFixture :name fixture-name :creator_id (:id creator)
                                   :columns fixture-columns :fixture_rows fixture-rows))
            by-card    (fixture! "used by a card test")
            by-segment (fixture! "used by a segment test")
            by-action  (fixture! "used by an action test")
            by-measure (fixture! "used by a measure test")
            _unused    (fixture! "used by nothing")
            card     (ts/create! :model/Card :name "Revenue" :collection_id (:id coll) :database_id (:id db)
                                 :creator_id (:id creator)
                                 :dataset_query (lib/native-query mp "SELECT ID FROM PUBLIC.ORDERS"))
            segment  (ts/create! :model/Segment :name "Ones" :table_id (:id table) :creator_id (:id creator)
                                 :definition (-> (lib/query mp (lib.metadata/table mp (:id table)))
                                                 (lib/filter (lib/= (lib.metadata/field mp (:id field)) 1))))
            measure  (ts/create! :model/Measure :name "Order count" :table_id (:id table) :creator_id (:id creator)
                                 :definition (-> (lib/query mp (lib.metadata/table mp (:id table)))
                                                 (lib/aggregate (lib/count))))]
        (ts/create! :model/CardTest :card_id (:id card) :creator_id (:id creator) :name "Card check"
                    :inputs (fixture-inputs (:entity_id by-card)))
        (ts/create! :model/SegmentTest :segment_id (:id segment) :creator_id (:id creator) :name "Segment check"
                    :inputs (fixture-inputs (:entity_id by-segment)))
        (ts/create! :model/MeasureTest :measure_id (:id measure) :creator_id (:id creator) :name "Measure check"
                    :inputs (fixture-inputs (:entity_id by-measure)))
        (ts/create! :model/ActionTest :action_id (create-query-action! db coll creator) :creator_id (:id creator)
                    :name "Action check" :inputs (fixture-inputs (:entity_id by-action)))
        (testing "an export without transforms takes only the fixtures that its saved tests use"
          (is (= #{"used by a card test" "used by a segment test" "used by a measure test"
                   "used by an action test"}
                 (exported-fixture-names {:no-transforms true}))))
        (testing "an export without transforms or tests' subjects takes no fixture"
          (is (= #{} (exported-fixture-names {:no-transforms true :no-collections true :no-data-model true}))))
        (testing "control: an export with transforms takes every fixture"
          (is (= #{"used by a card test" "used by a segment test" "used by a measure test"
                   "used by an action test" "used by nothing"}
                 (exported-fixture-names {}))))))))

(deftest push-and-pull-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-model-cleanup [:model/TestFixture]
        (mt/with-temp [:model/TestFixture fixture {:name "orders two rows" :columns fixture-columns :fixture_rows fixture-rows}]
          (let [{v1 :version :as pushed} (remote-sync.tu/push! url nil)
                path                     (remote-sync.tu/entity-path! url "main" fixture)]
            (is (=? {:status :success} pushed))
            (testing "a push writes every fixture to data_test_fixtures, by its name"
              (is (= "data_test_fixtures/orders_two_rows.yaml" path))
              (is (=? {:name "orders two rows" :format "rows" :rows [{:ID 1} {:ID 2}]}
                      (yaml/parse-string (remote-sync.tu/read-file! url "main" path)))))
            (testing "a pull that changes a fixture's rows updates them"
              (remote-sync.tu/commit! url "main" {path (str/replace (remote-sync.tu/read-file! url "main" path)
                                                                    "9.99" "19.99")})
              (let [{v2 :version :as pulled} (remote-sync.tu/pull! url v1)]
                (is (=? {:status :success} pulled))
                (is (= 19.99 (-> (t2/select-one :model/TestFixture :id (:id fixture)) :fixture_rows first (get "TOTAL"))))
                (testing "a pull that removes a fixture's file deletes the fixture"
                  (remote-sync.tu/commit! url "main" {path nil})
                  (is (=? {:status :success} (remote-sync.tu/pull! url v2)))
                  (is (not (t2/exists? :model/TestFixture :id (:id fixture)))))))))))))

(defn- renamed!
  "The content of the fixture file at `path` in the repository at `url`, with the fixture's name `from` changed to `to`."
  [url path from to]
  (str/replace (remote-sync.tu/read-file! url "main" path) (str "name: " from "\n") (str "name: " to "\n")))

(deftest push-after-a-pull-that-removes-a-used-fixture-test
  (testing "after a pull deletes a fixture that a synced test names, the instance still pushes"
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (remote-sync.tu/with-repository [url]
        (remote-sync.tu/with-remote-sync [url :read-write]
          (mt/with-model-cleanup [:model/TestFixture :model/CardTest :model/Card]
            (mt/with-temp [:model/Collection  synced  {:name "Synced" :is_remote_synced true :location "/"}
                           :model/Card        card    {:name "Synced card" :collection_id (:id synced)}
                           :model/TestFixture fixture {:name "orders"}
                           :model/CardTest    saved   {:card_id (:id card) :name "Uses orders"
                                                       :inputs  (fixture-inputs (:entity_id fixture))}]
              (let [{v1 :version :as pushed} (remote-sync.tu/push! url nil)]
                (is (=? {:status :success} pushed) "control: the first push, with the fixture, succeeds")
                (remote-sync.tu/commit! url "main" {(remote-sync.tu/entity-path! url "main" fixture) nil})
                (let [{v2 :version :as pulled} (remote-sync.tu/pull! url v1)]
                  (testing "the pull deletes the fixture and keeps the test that names it"
                    (is (=? {:status :success} pulled))
                    (is (not (t2/exists? :model/TestFixture :id (:id fixture))))
                    (is (t2/exists? :model/CardTest :id (:id saved))))
                  (is (=? {:status :success} (remote-sync.tu/push! url v2))))))))))))

(deftest pull-that-swaps-two-fixture-names-test
  (testing "a pull that swaps the names of two fixtures loads"
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (remote-sync.tu/with-repository [url]
        (remote-sync.tu/with-remote-sync [url :read-write]
          (mt/with-model-cleanup [:model/TestFixture]
            (mt/with-temp [:model/TestFixture a {:name "alpha"}
                           :model/TestFixture b {:name "beta"}]
              (let [{v1 :version} (remote-sync.tu/push! url nil)
                    path-a        (remote-sync.tu/entity-path! url "main" a)
                    path-b        (remote-sync.tu/entity-path! url "main" b)]
                (remote-sync.tu/commit! url "main" {path-a (renamed! url path-a "alpha" "beta")
                                                    path-b (renamed! url path-b "beta" "alpha")})
                (is (=? {:status :success} (remote-sync.tu/pull! url v1)))
                (is (= {(:id a) "beta" (:id b) "alpha"}
                       (t2/select-fn->fn :id :name :model/TestFixture :id [:in [(:id a) (:id b)]])))))))))))

(deftest pull-that-deletes-a-fixture-and-gives-its-name-to-another-test
  (testing "a pull that deletes one fixture and gives its name to another loads"
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (remote-sync.tu/with-repository [url]
        (remote-sync.tu/with-remote-sync [url :read-write]
          (mt/with-model-cleanup [:model/TestFixture]
            (mt/with-temp [:model/TestFixture a {:name "alpha"}
                           :model/TestFixture b {:name "beta"}]
              (let [{v1 :version} (remote-sync.tu/push! url nil)
                    path-a        (remote-sync.tu/entity-path! url "main" a)
                    path-b        (remote-sync.tu/entity-path! url "main" b)]
                (remote-sync.tu/commit! url "main" {path-a nil
                                                    path-b (renamed! url path-b "beta" "alpha")})
                (is (=? {:status :success} (remote-sync.tu/pull! url v1)))
                (is (not (t2/exists? :model/TestFixture :id (:id a))))
                (is (= "alpha" (t2/select-one-fn :name :model/TestFixture :id (:id b))))))))))))

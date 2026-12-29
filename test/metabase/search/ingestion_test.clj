(ns metabase.search.ingestion-test
  (:require
   [clojure.core.cache :as cache]
   [clojure.test :refer :all]
   [metabase.lib-be.metadata.jvm :as metadata.jvm]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.metadata.protocols :as lib.metadata.protocols]
   [metabase.models.interface :as mi]
   [metabase.queries.models.card :as card]
   [metabase.queue-listener.core :as queue-listener]
   [metabase.search.appdb.index :as search.index]
   [metabase.search.appdb.specialization.api :as specialization]
   [metabase.search.core :as search]
   [metabase.search.engine :as search.engine]
   [metabase.search.ingestion :as search.ingestion]
   [metabase.search.ingestion.query :as search.ingestion.query]
   [metabase.search.spec :as search.spec]
   [metabase.search.test-util :as search.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.util.queue :as queue]
   [metabase.warehouse-schema.models.table :as table]
   [metabase.warehouse-schema.models.table-user-settings :as table-user-settings]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

;; `with-appdb-search-if-available-without-fallback` reads search tables before any `with-temp` has set up the app
;; database.
(use-fixtures :once (fixtures/initialize :db))

(deftest extract-model-and-id
  (is (= ["action" "1895"] (#'search.ingestion/extract-model-and-id ["action" [:= 1895 :this.id]])))
  (is (= ["action" "2000"] (#'search.ingestion/extract-model-and-id ["action" [:= :this.id 2000]])))
  (is (nil? (#'search.ingestion/extract-model-and-id ["action" [:= 1895 :this.model_id]])))
  (is (= ["dataset" "1901"] (#'search.ingestion/extract-model-and-id ["dataset" [:and [:= 1901 :this.id] [:= true true] [:= "Card" "Card"]]])))
  (is (= ["dataset" "1901"] (#'search.ingestion/extract-model-and-id ["dataset" [:and [:= true true] [:= :this.id 1901] [:= "Card" "Card"]]])))
  (is (= nil (#'search.ingestion/extract-model-and-id ["dataset" [:and [:= true true] [:= :this.model_id 1901] [:= "Card" "Card"]]])))
  (is (= nil (#'search.ingestion/extract-model-and-id ["indexed-entity" [:and [:= 26 :this.model_index_id] [:= 38004300 :this.model_pk]]]))))

(deftest searchable-text-test
  (testing "searchable-text with vector format (legacy)"
    (let [spec-fn (constantly {:search-terms [:name :description]})
          record  {:model       "test"
                   :name        "Test Name"
                   :description "Test Description"
                   :other-field "Other Value"}]
      (mt/with-dynamic-fn-redefs [search.spec/search-model-spec spec-fn]
        (is (= "Test Name Test Description"
               (#'search.ingestion/searchable-text record))))))
  (testing "searchable-text with map format and transforms"
    (let [spec-fn              (constantly {:search-terms {:name        search.spec/explode-camel-case
                                                           :description true}})
          record               {:model       "test"
                                :name        "CamelCaseTest"
                                :description "Simple description"}]
      (mt/with-dynamic-fn-redefs [search.spec/search-model-spec spec-fn]
        (is (= "CamelCaseTest Camel Case Test Simple description"
               (#'search.ingestion/searchable-text record))))))
  (testing "searchable-text filters out blank values"
    (let [spec-fn (constantly {:search-terms [:name :description :empty-field]})
          record  {:model       "test"
                   :name        "Test Name"
                   :description "  " ;; whitespace only
                   :empty-field nil}]
      (mt/with-dynamic-fn-redefs [search.spec/search-model-spec spec-fn]
        (is (= "Test Name"
               (#'search.ingestion/searchable-text record)))))))

(deftest embeddable-text-test
  (testing "embeddable-text with vector format"
    (let [spec-fn (constantly {:search-terms [:name :description]})
          record  {:model       "card"
                   :name        "Sales Dashboard"
                   :description "Shows quarterly sales data"
                   :other-field "Other Value"}]
      (mt/with-dynamic-fn-redefs [search.spec/search-model-spec spec-fn]
        (is (= "[card]\nname: Sales Dashboard\ndescription: Shows quarterly sales data"
               (#'search.ingestion/embeddable-text record))))))
  (testing "embeddable-text with map format"
    (let [spec-fn (constantly {:search-terms {:name        true
                                              :description true}})
          record  {:model       "dashboard"
                   :name        "Test Dashboard"
                   :description "A test dashboard"}]
      (mt/with-dynamic-fn-redefs [search.spec/search-model-spec spec-fn]
        (is (= "[dashboard]\nname: Test Dashboard\ndescription: A test dashboard"
               (#'search.ingestion/embeddable-text record))))))
  (testing "embeddable-text filters out blank values"
    (let [spec-fn (constantly {:search-terms [:name :description :empty-field]})
          record  {:model       "card"
                   :name        "Test Card"
                   :description "  "
                   :empty-field nil}]
      (mt/with-dynamic-fn-redefs [search.spec/search-model-spec spec-fn]
        (is (= "[card]\nname: Test Card"
               (#'search.ingestion/embeddable-text record))))))
  (testing "embeddable-text does not apply transform functions"
    (let [spec-fn (constantly {:search-terms {:name search.spec/explode-camel-case}})
          record  {:model "table"
                   :name  "CamelCaseTest"}]
      (mt/with-dynamic-fn-redefs [search.spec/search-model-spec spec-fn]
        (is (= "[table]\nname: CamelCaseTest"
               (#'search.ingestion/embeddable-text record))
            "Transformation functions should not be applied to embeddable text for semantic search"))))
  (testing "embeddable-text omits fields listed in :embedding-exclude"
    (let [spec-fn (constantly {:search-terms      {:name true :document str}
                               :embedding-exclude #{:document}})
          record  {:model    "document"
                   :name     "Q3 Planning"
                   :document "the full document body"}]
      (mt/with-dynamic-fn-redefs [search.spec/search-model-spec spec-fn]
        (is (= "[document]\nname: Q3 Planning"
               (#'search.ingestion/embeddable-text record))
            "Excluded fields must not appear in the semantic-search embedding text")
        (is (= "Q3 Planning the full document body"
               (#'search.ingestion/searchable-text record))
            "Excluded fields remain in full-text searchable-text")))))

(deftest execute-all-function-attrs-test
  (testing "function-attr result is written under the snake_case attr-key"
    (let [spec {:attrs {:native-query {:fn (constantly "SELECT 1")}}}]
      (is (= {:native_query "SELECT 1"}
             (#'search.ingestion/execute-all-function-attrs spec {})))))
  (testing "function-attr receives only the record keys declared in :fields"
    (let [spec {:attrs {:native-query {:fn     #(vec (sort (keys %)))
                                       :fields [:dataset_query :query_type]}}}]
      (is (= {:native_query [:dataset_query :query_type]}
             (#'search.ingestion/execute-all-function-attrs
              spec
              {:dataset_query "{}" :query_type "native" :name "ignored"})))))
  (testing "a throwing function-attr leaves its column nil"
    (let [spec {:attrs {:native-query {:fn (fn [_] (throw (ex-info "boom" {})))}}}]
      (is (= {:native_query nil}
             (#'search.ingestion/execute-all-function-attrs spec {}))))))

(deftest rebuild-function-attribute-failure-test
  (binding [search.ingestion/*fail-on-error* true]
    (testing "a required attribute failure aborts a rebuild"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"boom"
                            (#'search.ingestion/execute-all-function-attrs
                             {:attrs {:native-query {:fn (fn [_] (throw (ex-info "boom" {})))}}} {}))))
    (testing "an optional attribute still propagates interruption through a wrapper"
      (is (thrown-with-msg? InterruptedException #"cancelled"
                            (#'search.ingestion/execute-all-function-attrs
                             {:attrs {:native-query {:fn             (fn [_]
                                                                       (throw (ex-info "wrapper" {}
                                                                                       (InterruptedException. "cancelled"))))
                                                     :omit-on-error? true}}}
                             {}))))))

(deftest rebuild-skips-failed-documents-within-budget-test
  (let [records (fn [n] (for [id (range n)] {:id id, :model "card"}))]
    (mt/with-dynamic-fn-redefs [search.ingestion/->document (fn [m _]
                                                              (if (zero? (:id m))
                                                                (throw (ex-info "bad document" {}))
                                                                m))]
      (binding [search.ingestion/*fail-on-error* true]
        (testing "a rebuild skips a document that fails to build"
          (is (= (range 1 20)
                 (map :id (into [] (#'search.ingestion/query->documents (records 20)))))))))
    (mt/with-dynamic-fn-redefs [search.ingestion/->document (fn [_ _] (throw (ex-info "bad document" {})))]
      (binding [search.ingestion/*fail-on-error* true]
        (testing "a rebuild aborts once more documents fail than it allows"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"failed to build 11 of 11 documents"
                                (into [] (#'search.ingestion/query->documents (records 11))))))))))

(deftest rebuild-isolates-a-failed-batch-attribute-test
  (let [batch-attrs (fn [records]
                      (if (some (comp #{2} :id) records)
                        (throw (ex-info "bad record in batch" {}))
                        (repeat (count records) {:batch_value true})))]
    (mt/with-dynamic-fn-redefs [search.ingestion/execute-batch-function-attrs batch-attrs
                                search.ingestion/->document (fn
                                                              ([m] (assoc m :batch-results (first (batch-attrs [m]))))
                                                              ([m batch-results] (assoc m :batch-results batch-results)))]
      (binding [search.ingestion/*fail-on-error* true]
        (testing "a failed batch attribute fails only the documents whose own values fail"
          (is (= [{:id 1, :model "card", :batch-results {:batch_value true}}
                  {:id 3, :model "card", :batch-results {:batch_value true}}]
                 (into [] (#'search.ingestion/query->documents
                           (for [id [1 2 3]] {:id id, :model "card"}))))))))))

(deftest rebuild-budget-grows-with-the-document-count-test
  (mt/with-dynamic-fn-redefs [search.ingestion/->document (fn [m _]
                                                            (if (< (:id m) 15)
                                                              (throw (ex-info "bad document" {}))
                                                              m))]
    (binding [search.ingestion/*fail-on-error* true]
      (testing "up to 10 documents may fail, however small the rebuild"
        (is (= 5 (count (into [] (#'search.ingestion/query->documents
                                  (for [id (range 5 20)] {:id id, :model "card"})))))))
      (testing "1% of a large rebuild may fail, beyond the floor of 10"
        (is (= 1485 (count (into [] (#'search.ingestion/query->documents
                                     (for [id (range 1500)] {:id id, :model "card"})))))))
      (testing "one more failure than 1% aborts"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"failed to build 15 of 1400 documents"
                              (into [] (#'search.ingestion/query->documents
                                        (for [id (range 1400)] {:id id, :model "card"})))))))))

(deftest rebuild-survives-a-failed-attribute-query-test
  (testing "A failed attribute query does not abort the transaction that streams a rebuild's records"
    (binding [search.ingestion/*fail-on-error* true]
      (mt/with-dynamic-fn-redefs [search.ingestion/execute-batch-function-attrs
                                  (fn [records]
                                    (t2/query {:select [:*] :from [:no_such_table_for_search_attributes]})
                                    (repeat (count records) {}))
                                  search.ingestion/->document (fn
                                                                ([m] m)
                                                                ([m _] m))]
        (t2/with-transaction [_conn]
          (is (= [1 2 3]
                 (map :id (into [] (#'search.ingestion/query->documents
                                    (for [id [1 2 3]] {:id id, :model "card"}))))))
          (testing "and the transaction can still query"
            (is (= 1 (:one (t2/query-one {:select [[1 :one]]}))))))))))

(deftest rebuild-indexes-card-with-malformed-native-query-test
  (binding [search.ingestion/*disable-updates* true
            search.ingestion/*fail-on-error*   true]
    (mt/with-temp [:model/Card {card-id :id} {:name "Legacy SQL card"}]
      (t2/update! (t2/table-name :model/Card) :id card-id {:dataset_query "{}", :query_type "native"})
      (let [[document] (into [] (#'search.ingestion/query->documents
                                 (#'search.ingestion/spec-index-reducible "card" [:= :this.id card-id])))]
        (is (= "Legacy SQL card" (:name document)))
        (is (nil? (:native_query document)))))))

(deftest rebuild-propagates-interruption-from-native-query-decoding-test
  (binding [search.ingestion/*disable-updates* true
            search.ingestion/*fail-on-error*   true]
    (mt/with-temp [:model/Card {card-id :id} {:name "Legacy SQL card"}]
      (t2/update! (t2/table-name :model/Card) :id card-id {:dataset_query "{}", :query_type "native"})
      (mt/with-dynamic-fn-redefs [mi/json-out-without-keywordization
                                  (fn [_]
                                    (throw (ex-info "Read interrupted" {} (InterruptedException. "cancelled"))))]
        (try
          (is (thrown-with-msg? InterruptedException #"cancelled"
                                (into [] (#'search.ingestion/query->documents
                                          (#'search.ingestion/spec-index-reducible "card" [:= :this.id card-id])))))
          (finally
            ;; The document builder restores the interrupt; clear it so it does not reach the fixture cleanup.
            (Thread/interrupted)))))))

(deftest execute-all-function-attrs-metric-reference-cycle-test
  (testing "a card whose metric references form a cycle yields a document without temporal keys, instead of throwing (#74954)"
    (letfn [(metric-query [metric-id]
              {:database (mt/id)
               :type     :query
               :query    {:source-table (mt/id :orders)
                          :aggregation  [["metric" metric-id]]}})]
      ;; keep the cyclic cards out of the shared ingestion queue, where concurrently-running tests would index them
      (binding [search.ingestion/*disable-updates* true]
        (mt/with-temp
          [:model/Card
           {a-id :id}
           {:name "Metric A"
            :type :metric
            :dataset_query (let [mp (mt/metadata-provider)]
                             (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                                 (lib/aggregate (lib/count))))}
           :model/Card
           {b-id :id}
           {:name "Metric B"
            :type :metric
            :dataset_query (metric-query a-id)}
           :model/Card
           {c-id :id}
           {:name "Metric C"
            :type :metric
            :dataset_query (metric-query b-id)}]
          ;; close the cycle A -> B -> A with a raw update, which the Card hooks would refuse
          (t2/update! (t2/table-name :model/Card) :id a-id {:dataset_query (t2/select-one-fn :dataset_query (t2/table-name :model/Card) :id c-id)})
          (let [result (#'search.ingestion/execute-all-function-attrs
                        (search.spec/search-model-spec "card")
                        {:dataset_query (json/encode (metric-query a-id))
                         :query_type    "query"})]
            (is (map? result))
            (is (not (contains? result :has_temporal_dim)))
            (is (not (contains? result :non_temporal_dim_ids)))))))))

(deftest search-term-columns-test
  (testing "search-term-columns with vector format"
    (is (= #{:name :description}
           (set (#'search.ingestion.query/search-term-columns [:name :description])))))
  (testing "search-term-columns with map format"
    (is (= #{:name :description}
           (set (#'search.ingestion.query/search-term-columns {:name identity
                                                               :description nil}))))))

(deftest search-items-count-test
  (testing "search-items-count returns correct count with various searchable items"
    (mt/with-empty-h2-app-db!
      (with-redefs [search.spec/search-models #{"card" "dashboard"}]
        (mt/with-temp [:model/Collection coll {:name "Test Collection"}
                       :model/Card       _    {:name "Test Card 1"  :collection_id (:id coll)}
                       :model/Card       _    {:name "Test Card 2"  :collection_id (:id coll)}
                       :model/Dashboard  _    {:name "Test Dashboard 1" :collection_id (:id coll)}
                       :model/Dashboard  _    {:name "Test Dashboard 2" :collection_id (:id coll)}]
          (let [n (search.ingestion/search-items-count)]
            (is (= 4 n))))))))

(def ^:private fake-provider
  (reify lib.metadata.protocols/MetadataProvider
    (database [_this] nil)
    (metadatas [_this _metadata-spec] nil)
    (setting [_this _setting-name] nil)))

(defn- counting-factory
  "Returns a factory fn that counts calls in `counter-atom` and returns `fake-provider`."
  [counter-atom]
  (fn [_db-id]
    (swap! counter-atom inc)
    fake-provider))

(defn- simulate-metadata-lookups
  "Simulates what happens during indexing: the engine function calls
   `application-database-metadata-provider` several times for the same database-id,
   as it would when processing multiple cards from the same database."
  []
  ;; Three lookups for the same db — mimics processing multiple cards from one database.
  (metadata.jvm/application-database-metadata-provider 1)
  (metadata.jvm/application-database-metadata-provider 1)
  (metadata.jvm/application-database-metadata-provider 1)
  {"card" 3})

(deftest bulk-ingest!-caches-metadata-providers-test
  (testing "bulk-ingest! caches metadata providers so the factory is only called once per database-id"
    (let [factory-calls (atom 0)]
      (mt/with-dynamic-fn-redefs
        [search.engine/active-engines
         (fn []
           (simulate-metadata-lookups)
           nil)
         metadata.jvm/application-database-metadata-provider-factory (counting-factory factory-calls)]
        (search.ingestion/bulk-ingest! [])
        (is (= 1 @factory-calls)
            "Factory should be called once, not once per metadata-provider lookup")))))

(deftest bulk-ingest!-preserves-existing-cache-test
  (testing "bulk-ingest! reuses an outer cache and does not rebuild providers already in it"
    (let [factory-calls  (atom 0)
          existing-cache (atom (cache/basic-cache-factory {}))]
      (mt/with-dynamic-fn-redefs
        [search.engine/active-engines
         (fn []
           (simulate-metadata-lookups)
           nil)
         metadata.jvm/application-database-metadata-provider-factory (counting-factory factory-calls)]
        (binding [metadata.jvm/*metadata-provider-cache* existing-cache]
          (metadata.jvm/application-database-metadata-provider 1)
          (let [pre-calls @factory-calls]
            (search.ingestion/bulk-ingest! [])
            (is (= pre-calls @factory-calls)
                "Factory should not be called again — the provider was already cached")))))))

(deftest multiple-databases-cached-separately-test
  (testing "Within a single indexing operation, each database-id gets its own cached provider"
    (let [factory-calls (atom 0)]
      (with-redefs [search.engine/active-engines (constantly [:search.engine/appdb])
                    search.engine/init!          (fn [_engine _opts]
                                                   ;; Simulate cards from 3 different databases, 2 lookups each
                                                   (metadata.jvm/application-database-metadata-provider 1)
                                                   (metadata.jvm/application-database-metadata-provider 2)
                                                   (metadata.jvm/application-database-metadata-provider 3)
                                                   (metadata.jvm/application-database-metadata-provider 1)
                                                   (metadata.jvm/application-database-metadata-provider 2)
                                                   (metadata.jvm/application-database-metadata-provider 3)
                                                   {"card" 6})
                    metadata.jvm/application-database-metadata-provider-factory (counting-factory factory-calls)]
        (search/init-index!)
        (is (= 3 @factory-calls)
            "Factory should be called once per unique database-id, not once per lookup")))))

(deftest update!-reports-every-batch-test
  (testing "the update counts cover every batch of documents, not just the last one"
    (mt/with-prometheus-system! [_ system]
      ;; The stubs are global, so count only this test's documents in case a background ingestion runs meanwhile.
      (with-redefs [search.engine/active-engines (constantly [:search.engine/appdb])
                    search.engine/update!        (fn [_engine batch] {"ingestion-test" (count (filter ::doc batch))})]
        (search.ingestion/update! (repeat 400 {::doc true}) [])
        (is (== 400 (mt/metric-value system :metabase-search/index-updates {:model "ingestion-test"})))))))

(deftest ^:synchronized tombstone-ordering-within-a-batch-test
  (testing "a tombstone applies where it sits in the batch, not before or after every re-index in it"
    (search.tu/with-appdb-search-if-available-without-fallback
      (mt/with-temp [:model/Card {id :id} {:name "Tombstoneorderingprobe"}]
        (let [indexed?  #(pos? (t2/count (search.index/active-table) :model "card" :model_id (str id)))
              reindex   ["card" [:= id :this.id]]
              tombstone (search.ingestion/tombstone "card" [id])]
          (testing "a re-index queued before the tombstone does not resurrect the entry"
            (search.ingestion/bulk-ingest! [reindex tombstone])
            (is (false? (indexed?))))
          (testing "a re-index queued after it is authoritative"
            (search.ingestion/bulk-ingest! [tombstone reindex])
            (is (true? (indexed?)))))))))

(deftest ^:synchronized failing-run-keeps-later-tombstones-test
  (testing "a re-index run that throws does not cost the tombstone after it in the same batch"
    (search.tu/with-appdb-search-if-available-without-fallback
      (mt/with-model-cleanup [:model/Card]
        (let [[{id :id}] (card/create-cards! [{:creator_id (mt/user->id :rasta)
                                               :database_id (mt/id)
                                               :display :table
                                               :visualization_settings {}
                                               :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                               :name "Failingrunprobe"}])
              indexed? #(pos? (t2/count (search.index/active-table) :model "card" :model_id (str id)))]
          (is (true? (indexed?)))
          (is (thrown? Exception
                       (search.ingestion/bulk-ingest! [["card" [:= 1 :this.no_such_column]]
                                                       (search.ingestion/tombstone "card" [id])]))
              "the failure still reaches the caller")
          (is (false? (indexed?)))))))
  (testing "an AssertionError in a re-index run does not cost the tombstone after it either"
    (search.tu/with-appdb-search-if-available-without-fallback
      (mt/with-model-cleanup [:model/Card]
        (let [[{id :id}] (card/create-cards! [{:creator_id (mt/user->id :rasta)
                                               :database_id (mt/id)
                                               :display :table
                                               :visualization_settings {}
                                               :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                               :name "Failingassertprobe"}])
              indexed? #(pos? (t2/count (search.index/active-table) :model "card" :model_id (str id)))]
          (is (true? (indexed?)))
          (mt/with-dynamic-fn-redefs [search.ingestion/ingest-updates! (fn [_messages] (throw (AssertionError. "boom")))]
            (is (thrown? AssertionError
                         (search.ingestion/bulk-ingest! [["card" [:= id :this.id]]
                                                         (search.ingestion/tombstone "card" [id])]))
                "the error still reaches the caller"))
          (is (false? (indexed?)))))))
  (testing "any other Error is fatal, and stops the batch before the tombstone"
    (search.tu/with-appdb-search-if-available-without-fallback
      (mt/with-model-cleanup [:model/Card]
        (let [[{id :id}] (card/create-cards! [{:creator_id (mt/user->id :rasta)
                                               :database_id (mt/id)
                                               :display :table
                                               :visualization_settings {}
                                               :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                               :name "Fatalerrorprobe"}])
              indexed? #(pos? (t2/count (search.index/active-table) :model "card" :model_id (str id)))]
          (is (true? (indexed?)))
          (mt/with-dynamic-fn-redefs [search.ingestion/ingest-updates! (fn [_messages] (throw (LinkageError. "fatal")))]
            (is (thrown? LinkageError
                         (search.ingestion/bulk-ingest! [["card" [:= id :this.id]]
                                                         (search.ingestion/tombstone "card" [id])]))))
          (is (true? (indexed?))))))))

(deftest curation-signals-surfaced-in-results-test
  (testing "curated (all models) and table data_layer ride through legacy_input to appdb search results,
            so Metabot can render them (BOT-1570) — not just stored in the filtering column"
    (search.tu/with-appdb-search-if-available-without-fallback
      (mt/with-temp [:model/Database {db-id :id} {}]
        (mt/with-model-cleanup [:model/Table]
          (let [[{table-id :id}] (table/create-tables! [(assoc (dissoc (mt/with-temp-defaults :model/Table)
                                                                       :created_at :updated_at)
                                                               :db_id      db-id
                                                               :name       "Curatedgoldtbl"
                                                               :active     true
                                                               :data_layer :final)])]
            (table-user-settings/create-table-user-settings! [{:table_id table-id :is_published true}])
            (let [result (->> (search.tu/search-results "Curatedgoldtbl")
                              (filter (comp #{"table"} :model))
                              first)]
              (is (=? {:model "table", :curated true, :data_layer "final"}
                      result)))))))))

(defn- queued-updates!
  "Run `f` with a fresh ingestion queue swapped in, and return the updates that end up on it."
  [f]
  (let [test-queue (queue/delay-queue)]
    (with-redefs [search.ingestion/queue           test-queue
                  search.ingestion/pending-updates (atom 0)]
      (f test-queue))
    (mapv :value test-queue)))

(deftest await-pending-updates-waits-for-in-flight-batch-test
  (let [test-queue     (queue/delay-queue)
        listener-name (str (random-uuid))
        processing    (promise)
        release-batch (promise)
        indexed       (atom [])
        update        ["card" [:= :this.id 1]]
        later-update  ["card" [:= :this.id 2]]]
    (with-redefs [search.ingestion/queue           test-queue
                  search.ingestion/pending-updates (atom 0)
                  search.ingestion/listener-name   listener-name]
      (mt/with-dynamic-fn-redefs
        [search.engine/active-engines (constantly [:search.engine/appdb])
         search.ingestion/bulk-ingest! (fn [updates]
                                         (deliver processing true)
                                         (deref release-batch 5000 ::timeout)
                                         (swap! indexed into updates))]
        (search.ingestion/start-listener!)
        (try
          (search.ingestion/ingest-maybe-async! [update] false)
          (is (true? (deref processing 2000 ::timeout)))
          (is (empty? test-queue))
          (is (false? (search.ingestion/await-pending-updates! 10))
              "An empty queue does not mean the worker finished indexing")
          (mt/with-log-messages-for-level [messages [metabase.search.ingestion :warn]]
            (search.ingestion/wait-for-idle! :settle-ms 0 :timeout-ms 10 :poll-ms 1)
            (is (=? [{:message #"wait-for-idle! timed out.*"}] (messages))
                "The running batch prevents the queue from being idle"))
          (testing "Discarding queued work preserves the running batch"
            (search.ingestion/ingest-maybe-async! [later-update later-update] false)
            (search.ingestion/clear-queue!)
            (is (empty? test-queue))
            (is (false? (search.ingestion/await-pending-updates! 10))))
          (deliver release-batch true)
          (is (true? (search.ingestion/await-pending-updates! 2000)))
          (is (= [update] @indexed))
          (testing "New updates remain tracked after clearing the queue"
            (search.ingestion/ingest-maybe-async! [later-update] false)
            (is (true? (search.ingestion/await-pending-updates! 2000)))
            (is (= [update later-update] @indexed)))
          (finally
            (deliver release-batch true)
            (queue-listener/stop-listening! listener-name)))))))

(deftest await-pending-updates-after-ingestion-error-test
  (let [listener-name (str (random-uuid))
        attempted     (promise)]
    (with-redefs [search.ingestion/queue           (queue/delay-queue)
                  search.ingestion/pending-updates (atom 0)
                  search.ingestion/listener-name   listener-name]
      (mt/with-dynamic-fn-redefs
        [search.engine/active-engines (constantly [:search.engine/appdb])
         search.ingestion/bulk-ingest! (fn [_updates]
                                         (deliver attempted true)
                                         (throw (ex-info "Indexing failed" {})))]
        (search.ingestion/start-listener!)
        (try
          (search.ingestion/ingest-maybe-async! [["card" [:= :this.id 1]]] false)
          (is (true? (search.ingestion/await-pending-updates! 2000)))
          (is (true? (deref attempted 2000 ::timeout)))
          (finally
            (queue-listener/stop-listening! listener-name)))))))

(deftest after-commit-runs-steps-on-the-committing-thread-test
  (testing "after-commit! steps run on the thread that commits, before the transaction returns, and start no thread"
    (let [ran-on (atom nil)]
      (binding [search.ingestion/*force-sync* false]
        (t2/with-transaction [_conn]
          (search/after-commit! "probe" #(reset! ran-on (Thread/currentThread)))
          (is (nil? @ran-on) "nothing runs before the commit")))
      (is (identical? (Thread/currentThread) @ran-on)))))

(deftest after-commit-stops-on-interrupt-test
  (testing "an interrupted after-commit! step skips the steps after it and leaves the thread interrupted"
    (let [ran (atom [])]
      (t2/with-transaction [_conn]
        (search/after-commit! "probe"
                              #(throw (InterruptedException. "interrupted"))
                              #(swap! ran conj :later-step)))
      ;; Read, and clear, the status before asserting, since reporting an assertion clears it.
      (let [interrupted? (Thread/interrupted)]
        (is (= {:ran [], :interrupted? true}
               {:ran @ran, :interrupted? interrupted?}))))))

(def ^:private recorded-deletes (atom []))

(defn- record-delete [engine search-model ids]
  (swap! recorded-deletes conj [engine search-model (set ids)])
  {search-model (count ids)})

;; Engines that only record what they are asked to delete. A multimethod cannot be redefined in a test, so these are
;; real methods under test-only dispatch values.
(defmethod search.engine/delete! ::recording-engine-a [engine search-model ids]
  (record-delete engine search-model ids))

(defmethod search.engine/delete! ::recording-engine-b [engine search-model ids]
  (record-delete engine search-model ids))

(deftest ^:synchronized tombstones-reach-every-active-engine-test
  (testing "a tombstone removes its documents from every active engine"
    (reset! recorded-deletes [])
    (mt/with-dynamic-fn-redefs [search.engine/active-engines (constantly [::recording-engine-a ::recording-engine-b])]
      (search.ingestion/bulk-ingest! [(search.ingestion/tombstone "card" [1 2])]))
    (is (= #{[::recording-engine-a "card" #{"1" "2"}]
             [::recording-engine-b "card" #{"1" "2"}]}
           (set @recorded-deletes)))))

(deftest ^:parallel message-runs-test
  (testing "re-index messages and tombstones coalesce with their neighbors, while each reconcile runs alone"
    (let [reindex-1 ["card" [:= 1 :this.id]]
          reindex-2 ["card" [:= 2 :this.id]]
          tombstone (search.ingestion/tombstone "card" [3])
          action    (search.ingestion/reconcile "action" #{4})
          entity    (search.ingestion/reconcile "indexed-entity" #{"5:5"})]
      (is (= [[reindex-1 reindex-2] [tombstone] [action] [entity] [reindex-1]]
             (#'search.ingestion/message-runs [reindex-1 reindex-2 tombstone action entity reindex-1]))))))
(deftest ingest-maybe-async!-queues-after-commit-test
  ;; The worker reads each updated row back from the app DB. If an update reaches the queue before its transaction
  ;; commits, and the transaction takes longer than the queue delay, the worker finds no row and the entity is
  ;; silently left out of the index (GDGT-3326).
  (let [update ["collection" [:= 1 :this.id]]]
    (testing "async updates made inside a transaction are only queued once it commits"
      (let [queued (queued-updates!
                    (fn [test-queue]
                      (t2/with-transaction [_conn]
                        (search.ingestion/ingest-maybe-async! [update] false)
                        (testing "nothing is queued while the transaction is still open"
                          (is (empty? test-queue))
                          (is (true? (search.ingestion/await-pending-updates! 0)))))))]
        (is (= [update] queued))))
    (testing "nothing is queued when the transaction rolls back"
      (let [queued (queued-updates!
                    (fn [_test-queue]
                      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"rollback"
                                            (t2/with-transaction [_conn]
                                              (search.ingestion/ingest-maybe-async! [update] false)
                                              (throw (ex-info "rollback" {})))))
                      (is (true? (search.ingestion/await-pending-updates! 0)))))]
        (is (= [] queued))))
    (testing "outside a transaction the update is queued immediately"
      (is (= [update]
             (queued-updates!
              (fn [_test-queue]
                (search.ingestion/ingest-maybe-async! [update] false))))))))

(defn- dashboard-documents
  "The search documents of the Dashboards with `dashboard-ids`."
  [dashboard-ids]
  (into [] (#'search.ingestion/query->documents
            (#'search.ingestion/spec-index-reducible "dashboard" [:in :this.id dashboard-ids]))))

(defn- nested-dashboard-documents-call-count!
  "The number of statements building the search documents of `n` Dashboards issues, each in a fresh Collection under a
  fresh root Collection of its own."
  [n]
  (mt/with-model-cleanup [:model/Dashboard :model/Collection]
    (let [dashboard-ids (vec (for [i (range n)]
                               (let [root-id  (t2/insert-returning-pk! :model/Collection {:name     (str "Root " i)
                                                                                          :location "/"})
                                     child-id (t2/insert-returning-pk! :model/Collection {:name     (str "Child " i)
                                                                                          :location (format "/%d/" root-id)})]
                                 (t2/insert-returning-pk! :model/Dashboard {:name          (str "Dashboard " i)
                                                                            :collection_id child-id
                                                                            :creator_id    (mt/user->id :rasta)
                                                                            :parameters    []}))))]
      (t2/with-call-count [call-count]
        (is (= n (count (dashboard-documents dashboard-ids))))
        (call-count)))))

(deftest root-collection-type-call-count-test
  (testing "building the documents of more Dashboards nested under fresh root Collections issues no more statements"
    (nested-dashboard-documents-call-count! 1)
    (is (= (nested-dashboard-documents-call-count! 2)
           (nested-dashboard-documents-call-count! 6)))))

(deftest root-collection-type-follows-root-type-change-test
  (testing "a nested Dashboard's document reads the current type of its root Collection"
    (mt/with-temp [:model/Collection {root-id :id}      {:name "Root" :location "/"}
                   :model/Collection {child-id :id}     {:name "Child" :location (format "/%d/" root-id)}
                   :model/Dashboard  {dashboard-id :id} {:collection_id child-id}]
      (is (nil? (:root_collection_type (first (dashboard-documents [dashboard-id])))))
      (t2/update! :model/Collection :id root-id {:type "instance-analytics"})
      (is (= "instance-analytics" (:root_collection_type (first (dashboard-documents [dashboard-id]))))))))

(deftest execute-batch-function-attrs-test
  (testing "a batch function attribute is called once per model with its records, in order"
    (let [calls   (atom [])
          spec-fn (fn [model]
                    {:attrs {:size {:batch-fn (fn [records]
                                                (swap! calls conj [model (mapv :id records)])
                                                (mapv #(* 10 (:id %)) records))}}})]
      (mt/with-dynamic-fn-redefs [search.spec/search-model-spec spec-fn]
        (is (= [{:size 10} {:size 20} {:size 30}]
               (#'search.ingestion/execute-batch-function-attrs [{:model "a" :id 1}
                                                                 {:model "b" :id 2}
                                                                 {:model "a" :id 3}])))
        (is (= #{["a" [1 3]] ["b" [2]]} (set @calls))))))
  (testing "a throwing batch function attribute leaves its column nil"
    (mt/with-dynamic-fn-redefs [search.spec/search-model-spec
                                (constantly {:attrs {:size {:batch-fn (fn [_] (throw (ex-info "boom" {})))}}})]
      (is (= [{:size nil} {:size nil}]
             (#'search.ingestion/execute-batch-function-attrs [{:model "a" :id 1} {:model "a" :id 2}]))))))

(deftest existing-doc-ids-matches-compound-ids-on-their-columns-test
  (mt/with-temp [:model/Card {card-id :id} {:name "Indexed Model", :type :model}]
    (let [mi-id (t2/insert-returning-pk! :model/ModelIndex {:model_id   card-id
                                                            :pk_ref     (mt/$ids $venues.id)
                                                            :value_ref  (mt/$ids $venues.name)
                                                            :schedule   "0 0 0 * * ? *"
                                                            :state      "indexed"
                                                            :creator_id (mt/user->id :rasta)})]
      (try
        (t2/insert! :model/ModelIndexValue [{:model_index_id mi-id, :model_pk 1, :name "Red Medicine"}
                                            {:model_index_id mi-id, :model_pk 2, :name "Stout Burgers"}])
        (testing "the selector compares the columns, which the unique key covers"
          (is (= [:or [:and [:= :model_index_id mi-id] [:= :model_pk 1]]]
                 (search.ingestion/doc-id-selector "indexed-entity" [(str mi-id ":1")]))))
        (is (= #{(str mi-id ":1") (str mi-id ":2")}
               (search.ingestion/existing-doc-ids "indexed-entity" (map #(str mi-id ":" %) [1 2 3]))))
        (testing "an id the expression never produces falls back to comparing it whole"
          (doseq [suffix [":x" ":1:" ":01"]]
            (is (= #{} (search.ingestion/existing-doc-ids "indexed-entity" [(str mi-id suffix)])))))
        (finally
          (t2/delete! :model/ModelIndex :id mi-id))))))

(defn- do-with-competing-write!
  "Call `thunk`, running `competing!` on another thread, as another node would, between the first read and write of the
  `search-model` document with `id`. Return what `competing!` returned, once that first write has landed after it."
  [search-model id competing! thunk]
  (let [upsert! specialization/batch-upsert-unless-newer!
        ran?    (atom false)
        late?   (atom false)
        landed? (atom false)
        result  (promise)]
    (with-redefs [specialization/batch-upsert-unless-newer!
                  (fn [conn table entries since]
                    (if (and (some #(= [search-model (str id)] [(:model %) (str (:model_id %))]) entries)
                             (compare-and-set! ran? false true))
                      ;; A plain thread shares neither this one's connection nor its transaction. A failure is
                      ;; rethrown below, since the engine would catch it here and skip the batch.
                      (do (.start (Thread. ^Runnable (fn []
                                                       (deliver result (try (competing!) (catch Throwable e e))))))
                          (when (= ::timeout (deref result 20000 ::timeout))
                            (reset! late? true))
                          (u/prog1 (upsert! conn table entries since)
                            (reset! landed? true)))
                      (upsert! conn table entries since)))]
      (thunk))
    (let [value (deref result 0 (ex-info "The competing write did not finish" {}))]
      (when (instance? Throwable value)
        (throw value))
      (is (false? @late?) "the competing write finished before this one landed")
      (is (true? @landed?))
      value)))

(deftest ^:synchronized stale-write-is-repeated-test
  (search.index/ensure-ready!)
  (search.tu/with-sync-search-indexing
    (let [reindex!     (fn [id] (search.ingestion/bulk-ingest! [["collection" [:= :this.id id]]]))
          indexed-name (fn [id] (t2/select-one-fn :name (search.index/active-table) :model "collection" :model_id (str id)))]
      (doseq [[change write! expected] [["renames" #(t2/update! :model/Collection :id % {:name "Newer name"}) "Newer name"]
                                        ["deletes" #(t2/delete! :model/Collection :id %) nil]]]
        (testing (str "when another node " change " a collection and indexes that before this node's write lands")
          ;; Committed, unlike the rows of `mt/with-temp`, so that the other thread sees it.
          (let [id (t2/insert-returning-pk! :model/Collection (assoc (mt/with-temp-defaults :model/Collection)
                                                                     :name "Older name"))]
            (try
              (reindex! id)
              (is (= "Older name" (indexed-name id)))
              (is (= expected
                     (do-with-competing-write! "collection" id
                                               (fn []
                                                 (write! id)
                                                 (reindex! id)
                                                 (indexed-name id))
                                               #(reindex! id))))
              (is (= expected (indexed-name id)))
              (finally
                (t2/delete! :model/Collection :id id)))))))))

(deftest ^:synchronized stale-parent-collection-is-repeated-test
  (search.index/ensure-ready!)
  (search.tu/with-sync-search-indexing
    (testing "when another node changes the type of a dashboard's top-level collection, which is not in the dashboard's row"
      (let [insert!   (fn [model row] (t2/insert-returning-pk! model (merge (mt/with-temp-defaults model) row)))
            root      (insert! :model/Collection {:name "Root"})
            child     (insert! :model/Collection {:name "Child" :location (format "/%d/" root)})
            dashboard (insert! :model/Dashboard {:name "Nested" :collection_id child})
            reindex!  (fn [] (search.ingestion/bulk-ingest! [["dashboard" [:= :this.id dashboard]]]))
            root-type (fn [] (t2/select-one-fn :root_collection_type (search.index/active-table)
                                               :model "dashboard" :model_id (str dashboard)))]
        (try
          (reindex!)
          (is (nil? (root-type)))
          (is (= "library" (do-with-competing-write! "dashboard" dashboard
                                                     (fn []
                                                       (t2/query {:update (t2/table-name :model/Collection)
                                                                  :set    {:type "library"}
                                                                  :where  [:= :id root]})
                                                       (reindex!)
                                                       (root-type))
                                                     reindex!)))
          (is (= "library" (root-type)))
          (finally
            (t2/delete! :model/Dashboard :id dashboard)
            ;; a direct delete publishes no event, so remove the document too
            (reindex!)
            (t2/query {:delete-from (t2/table-name :model/Collection) :where [:in :id [child root]]})))))))

(ns metabase-enterprise.serialization.v2.metric-dimensions-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase-enterprise.serialization.test-util :as ts]
   [metabase-enterprise.serialization.v2.extract :as serdes.extract]
   [metabase-enterprise.serialization.v2.load :as serdes.load]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.metrics.core :as metrics]
   [metabase.metrics.test-util :as metrics.tu]
   [metabase.search.core :as search]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [metabase.warehouses.serialization :as warehouses.serialization]
   [toucan2.core :as t2]))

(use-fixtures :each (fn [thunk]
                      (mt/with-dynamic-fn-redefs [search/reindex! (constantly nil)
                                                  warehouses.serialization/assert-not-h2! (constantly nil)]
                        (thunk))))

(def ^:private dim-a-id "11111111-1111-4111-8111-111111111111")
(def ^:private dim-b-id "22222222-2222-4222-8222-222222222222")

(def ^:private ingestion-in-memory ts/ingestion-in-memory)

(defn- extract-all []
  (into [] (serdes.extract/extract {:include-h2? true})))

(defn- through-yaml
  "What a file-based import reads back: YAML carries no keywords, so keyword values come back as strings."
  [entity]
  (serialization/parse-entity-yaml (serialization/yaml-content entity)))

(defn- by-model [entities model-name]
  (filter #(-> % :serdes/meta last :model (= model-name)) entities))

(defn- metric-query [db-id table-id field-id]
  (let [metadata-provider (lib-be/application-database-metadata-provider db-id)
        table             (lib.metadata/table metadata-provider table-id)
        query             (lib/query metadata-provider table)
        field             (lib.metadata/field metadata-provider field-id)]
    (lib/aggregate query (lib/sum field))))

(defn- metric-dimensions [category-field-id title-field-id]
  [{:id             dim-a-id
    :name           "CATEGORY"
    :display-name   "Category"
    :effective-type :type/Text
    :status         :status/active
    :default        true
    :sources        [{:type :field, :field-id category-field-id}]}
   {:id             dim-b-id
    :name           "TITLE"
    :display-name   "Title"
    :effective-type :type/Text
    :status         :status/active
    :sources        [{:type :field, :field-id title-field-id}]}])

(defn- metric-dimension-mappings
  [sales-table-id products-table-id category-field-id title-field-id product-fk-id]
  [{:type         :table
    :table-id     sales-table-id
    :dimension-id dim-a-id
    :target       [:field {:lib/uuid "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"} category-field-id]}
   {:type         :table
    :table-id     products-table-id
    :dimension-id dim-b-id
    :target       [:field {:lib/uuid     "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
                           :source-field product-fk-id}
                   title-field-id]}])

(defn- create-source-metric! []
  (let [collection (ts/create! :model/Collection :name "Metrics")
        database   (ts/create! :model/Database :name "metric-db")
        sales      (ts/create! :model/Table :name "sales" :db_id (:id database))
        products   (ts/create! :model/Table :name "products" :db_id (:id database))
        amount     (ts/create! :model/Field :name "amount" :table_id (:id sales))
        category   (ts/create! :model/Field :name "category" :table_id (:id sales))
        product-fk (ts/create! :model/Field :name "product_id" :table_id (:id sales))
        title      (ts/create! :model/Field :name "title" :table_id (:id products))
        user       (ts/create! :model/User :first_name "Tom" :last_name "Scholz" :email "tom@bost.on")
        card       (ts/create! :model/Card
                               :name               "Total Amount"
                               :type               :metric
                               :database_id        (:id database)
                               :table_id           (:id sales)
                               :collection_id      (:id collection)
                               :creator_id         (:id user)
                               :dataset_query      (metric-query (:id database) (:id sales) (:id amount))
                               :dimensions         (metric-dimensions (:id category) (:id title))
                               :dimension_mappings (metric-dimension-mappings
                                                    (:id sales) (:id products)
                                                    (:id category) (:id title) (:id product-fk)))]
    {:sales sales, :category category, :title title, :card card}))

(defn- assert-portable-extraction! [serialized]
  (let [card (m/find-first #(= "Total Amount" (:name %)) (by-model serialized "Card"))]
    (is (=? [{:id dim-a-id :sources [{:field-id ["metric-db" nil "sales" "category"]}]}
             {:id dim-b-id :sources [{:field-id ["metric-db" nil "products" "title"]}]}]
            (:dimensions card)))
    (is (=? [{:dimension-id dim-a-id
              :table-id     ["metric-db" nil "sales"]
              :target       [:field {} ["metric-db" nil "sales" "category"]]}
             {:dimension-id dim-b-id
              :table-id     ["metric-db" nil "products"]
              :target       [:field {:source-field ["metric-db" nil "sales" "product_id"]}
                             ["metric-db" nil "products" "title"]]}]
            (:dimension_mappings card)))
    (is (not (contains? (first (serialization/import-dependencies :model/Card [card]))
                        [:model/Database "metric-db"])))))

(defn- prepare-destination! []
  (let [other-db    (ts/create! :model/Database :name "other-db")
        other-table (ts/create! :model/Table :name "junk" :db_id (:id other-db))]
    (doseq [i (range 6)]
      (ts/create! :model/Field :name (str "junk-field-" i) :table_id (:id other-table)))
    (ts/create! :model/User :first_name "Tom" :last_name "Scholz" :email "tom@bost.on")))

(defn- assert-remapped-import! [source]
  (let [sales     (t2/select-one :model/Table :name "sales")
        products  (t2/select-one :model/Table :name "products")
        category  (t2/select-one :model/Field :table_id (:id sales) :name "category")
        product-fk (t2/select-one :model/Field :table_id (:id sales) :name "product_id")
        title      (t2/select-one :model/Field :table_id (:id products) :name "title")
        card       (t2/select-one :model/Card :name "Total Amount")]
    (is (not= (-> source :sales :id) (:id sales)))
    (is (not= (-> source :category :id) (:id category)))
    (is (not= (-> source :title :id) (:id title)))
    (is (=? [{:id dim-a-id :sources [{:field-id (:id category)}]}
             {:id dim-b-id :sources [{:field-id (:id title)}]}]
            (:dimensions card)))
    (is (=? [{:dimension-id dim-a-id
              :table-id     (:id sales)
              :target       [:field {} (:id category)]}
             {:dimension-id dim-b-id
              :table-id     (:id products)
              :target       [:field {:source-field (:id product-fk)} (:id title)]}]
            (:dimension_mappings card)))
    (is (= [dim-a-id] (into [] (comp (filter :default) (map :id)) (:dimensions card))))))

(deftest metric-v2-dimensions-test
  (testing "curated metric dimensions and mappings are portable"
    (ts/with-dbs [source-db dest-db]
      (let [source     (ts/with-db source-db (create-source-metric!))
            serialized (ts/with-db source-db (extract-all))]
        (assert-portable-extraction! serialized)
        (ts/with-db dest-db
          (prepare-destination!)
          (serdes.load/load-metabase! (ingestion-in-memory serialized))
          (assert-remapped-import! source))))))

(deftest metric-v2-dimensions-yaml-round-trip-test
  (testing "curated metric dimensions and mappings import from YAML, where their types are strings"
    (ts/with-dbs [source-db dest-db]
      (let [source     (ts/with-db source-db (create-source-metric!))
            serialized (ts/with-db source-db (mapv through-yaml (extract-all)))]
        (ts/with-db dest-db
          (prepare-destination!)
          (serdes.load/load-metabase! (ingestion-in-memory serialized))
          (assert-remapped-import! source))))))

(deftest metric-v2-dimensions-deletion-propagates-test
  (testing "deleting a curated dimension on the source deletes it on the destination after import"
    (ts/with-dbs [source-db dest-db]
      (let [source (ts/with-db source-db (create-source-metric!))
            extract-source #(ts/with-db source-db (extract-all))]
        (ts/with-db dest-db
          (prepare-destination!)
          (serdes.load/load-metabase! (ingestion-in-memory (extract-source))))
        (ts/with-db source-db
          (t2/update! :model/Card :id (-> source :card :id)
                      {:dimensions         (filterv #(= dim-a-id (:id %))
                                                    (-> source :card :dimensions))
                       :dimension_mappings (filterv #(= dim-a-id (:dimension-id %))
                                                    (-> source :card :dimension_mappings))}))
        (ts/with-db dest-db
          (serdes.load/load-metabase! (ingestion-in-memory (extract-source)))
          (let [card (t2/select-one :model/Card :name "Total Amount")]
            (is (= [dim-a-id] (mapv :id (:dimensions card))))
            (is (= [dim-a-id] (mapv :dimension-id (:dimension_mappings card))))))))))

;;; A metric stores a dimension list only once a user edits it. One that stores none has a default list, computed
;;; when it is read, and exports no list.

(defn- create-source-metrics-without-dimensions!
  "Two metrics on `sales` that store no dimensions, \"Old Metric\", created before v64, and \"New Metric\", created
  since. `sales.product_id` is a foreign key to `products`, and the default list of neither reaches `products.title`."
  []
  (let [collection (ts/create! :model/Collection :name "Metrics")
        database   (ts/create! :model/Database :name "metric-db")
        sales      (ts/create! :model/Table :name "sales" :db_id (:id database))
        products   (ts/create! :model/Table :name "products" :db_id (:id database))
        amount     (ts/create! :model/Field :name "amount" :table_id (:id sales))
        product-pk (ts/create! :model/Field :name "id" :table_id (:id products)
                               :base_type :type/Integer :semantic_type :type/PK)
        user       (ts/create! :model/User :first_name "Tom" :last_name "Scholz" :email "tom@bost.on")
        metric!    (fn [metric-name]
                     (ts/create! :model/Card
                                 :name          metric-name
                                 :type          :metric
                                 :database_id   (:id database)
                                 :table_id      (:id sales)
                                 :collection_id (:id collection)
                                 :creator_id    (:id user)
                                 :dataset_query (metric-query (:id database) (:id sales) (:id amount))))
        old-metric (metric! "Old Metric")
        new-metric (metric! "New Metric")]
    (ts/create! :model/Field :name "category" :table_id (:id sales))
    (ts/create! :model/Field :name "product_id" :table_id (:id sales)
                :base_type :type/Integer :semantic_type :type/FK :fk_target_field_id (:id product-pk))
    (ts/create! :model/Field :name "title" :table_id (:id products))
    ;; A raw UPDATE, because before-insert stamps the current `card_schema`.
    (t2/query-one {:update (t2/table-name :model/Card)
                   :set    {:card_schema 23}
                   :where  [:= :id (:id old-metric)]})
    {:old-metric old-metric, :new-metric new-metric}))

(defn- dimension-names
  "The names of the dimensions a reader of the metric named `metric-name` sees."
  [metric-name]
  (into #{}
        (map :name)
        (:dimensions (first (metrics/with-dimensions [(t2/select-one :model/Card :name metric-name)])))))

(defn- stored-dimension-columns
  "The dimension columns of the Card named `metric-name` as the app DB holds them."
  [metric-name]
  (metrics.tu/stored-dimension-list (t2/select-one-pk :model/Card :name metric-name)))

(defn- assert-default-dimensions
  "Asserts that the two metrics of [[create-source-metrics-without-dimensions!]] store no dimensions in the current
  app DB and that both have the same default list: the columns of their own table."
  []
  (doseq [metric-name ["Old Metric" "New Metric"]]
    (testing metric-name
      (testing "stores no dimensions"
        (is (= {:dimensions nil, :dimension_mappings nil}
               (stored-dimension-columns metric-name))))
      (testing "has the columns of its own table, and none that a foreign key reaches"
        (is (= #{"amount" "category" "product_id"}
               (dimension-names metric-name)))))))

(deftest metric-default-dimensions-are-not-exported-test
  (testing "a metric that stores no dimensions exports none"
    (ts/with-dbs [source-db]
      (ts/with-db source-db
        (create-source-metrics-without-dimensions!)
        (assert-default-dimensions)
        (let [cards (by-model (extract-all) "Card")]
          (doseq [metric-name ["Old Metric" "New Metric"]]
            (testing metric-name
              (let [metric (m/find-first #(= metric-name (:name %)) cards)]
                (is (=? {:name               metric-name
                         :dimensions         (symbol "nil #_\"key is not present.\"")
                         :dimension_mappings (symbol "nil #_\"key is not present.\"")}
                        metric))
                (testing "the exported YAML names no dimensions"
                  (is (not (str/includes? (serialization/yaml-content metric) "dimension"))))))))))))

(deftest metric-default-dimensions-round-trip-test
  (testing "after an export and an import, a metric that stores no dimensions still stores none and has the same
            default ones"
    (doseq [[label through] {"in memory" identity, "through YAML" through-yaml}]
      (testing label
        (ts/with-dbs [source-db dest-db]
          (let [serialized (ts/with-db source-db
                             (create-source-metrics-without-dimensions!)
                             (mapv through (extract-all)))]
            (ts/with-db dest-db
              (prepare-destination!)
              (serdes.load/load-metabase! (ingestion-in-memory serialized))
              (assert-default-dimensions)
              (testing "a second import changes nothing"
                (serdes.load/load-metabase! (ingestion-in-memory serialized))
                (assert-default-dimensions)))))))))

(deftest metric-without-dimensions-import-clears-stored-dimensions-test
  (testing "importing a metric that stores no dimensions leaves none stored on a destination that stored some"
    (ts/with-dbs [source-db dest-db]
      (let [source         (ts/with-db source-db (create-source-metric!))
            extract-source #(ts/with-db source-db (extract-all))]
        (ts/with-db dest-db
          (prepare-destination!)
          (serdes.load/load-metabase! (ingestion-in-memory (extract-source)))
          (is (seq (:dimensions (stored-dimension-columns "Total Amount")))))
        (ts/with-db source-db
          (t2/query-one {:update (t2/table-name :model/Card)
                         :set    {:dimensions nil, :dimension_mappings nil}
                         :where  [:= :id (-> source :card :id)]}))
        (ts/with-db dest-db
          (serdes.load/load-metabase! (ingestion-in-memory (extract-source)))
          (is (= {:dimensions nil, :dimension_mappings nil}
                 (stored-dimension-columns "Total Amount"))))))))

(deftest metric-dimensions-of-older-export-are-stored-test
  (testing "an export made before a metric could store no dimensions, which names the dimensions of every metric,
            imports with its dimensions stored"
    (ts/with-dbs [source-db dest-db]
      (let [source     (ts/with-db source-db (create-source-metric!))
            serialized (ts/with-db source-db (extract-all))]
        (is (seq (:dimensions (m/find-first #(= "Total Amount" (:name %)) (by-model serialized "Card")))))
        (ts/with-db dest-db
          (prepare-destination!)
          (serdes.load/load-metabase! (ingestion-in-memory serialized))
          (assert-remapped-import! source)
          (is (seq (:dimensions (stored-dimension-columns "Total Amount")))))))))

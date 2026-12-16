(ns metabase-enterprise.serialization.v2.metric-dimensions-test
  (:require
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase-enterprise.serialization.test-util :as ts]
   [metabase-enterprise.serialization.v2.extract :as serdes.extract]
   [metabase-enterprise.serialization.v2.load :as serdes.load]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.queries.models.card :as queries.card]
   [metabase.search.core :as search]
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

(def ^:private local-columns
  [:card_schema :dimensions :dimension_mappings])

(defn- exported-metric [entities]
  (m/find-first #(= "Total Amount" (:name %)) (by-model entities "Card")))

(defn- stored-columns
  "The `local-columns` of the metric as the app DB stores them, with no upgrade on read."
  []
  (t2/query-one {:select local-columns
                 :from   [(t2/table-name :model/Card)]
                 :where  [:= :name "Total Amount"]}))

(defn- with-older-export-columns
  "`entities` with the metric holding the columns that an export made before 66.2 holds."
  [entities]
  (mapv #(cond-> %
           (= "Total Amount" (:name %))
           (assoc :card_schema        23
                  :dimensions         [{:id             dim-b-id
                                        :name           "TITLE"
                                        :display-name   "Title"
                                        :effective-type "type/Text"
                                        :status         "status/active"
                                        :sources        [{:type "field", :field-id ["metric-db" nil "gone" "title"]}]}]
                  :dimension_mappings [{:type         "table"
                                        :table-id     ["metric-db" nil "gone"]
                                        :dimension-id dim-b-id
                                        :target       ["field" {} ["metric-db" nil "gone" "title"]]}]))
        entities))

(deftest metric-dimensions-not-exported-test
  (testing "an export of a metric holds neither its dimension list nor the version of its stored format"
    (ts/with-dbs [source-db]
      (ts/with-db source-db
        (create-source-metric!)
        (let [metric (exported-metric (extract-all))]
          (is (some? metric))
          (is (= {} (select-keys metric local-columns))))))))

(deftest metric-dimensions-import-test
  (ts/with-dbs [source-db dest-db]
    (let [entities (ts/with-db source-db
                     (create-source-metric!)
                     (extract-all))]
      (doseq [[description entities] {"an export without the columns"                      entities
                                      "an older export, whose dimensions name a gone Table" (with-older-export-columns entities)}]
        (testing description
          (ts/with-db dest-db
            (t2/delete! :model/Card :name "Total Amount")
            (testing "creates a metric with no dimension list at the latest version of the stored format"
              (serdes.load/load-metabase! (ingestion-in-memory entities))
              (is (= {:card_schema        queries.card/current-card-schema-version
                      :dimensions         nil
                      :dimension_mappings nil}
                     (stored-columns))))
            (testing "keeps the dimension list of a metric that exists"
              (let [{:keys [id table_id]} (t2/select-one [:model/Card :id :table_id] :name "Total Amount")
                    category-id           (t2/select-one-pk :model/Field :table_id table_id :name "category")
                    title-id              (t2/select-one-pk :model/Field :name "title")
                    product-fk-id         (t2/select-one-pk :model/Field :table_id table_id :name "product_id")
                    products-id           (t2/select-one-pk :model/Table :name "products")]
                (t2/update! :model/Card :id id {:dimensions         (metric-dimensions category-id title-id)
                                                :dimension_mappings (metric-dimension-mappings
                                                                     table_id products-id
                                                                     category-id title-id product-fk-id)})
                (let [stored (stored-columns)]
                  (is (some? (:dimensions stored)))
                  (serdes.load/load-metabase! (ingestion-in-memory entities))
                  (is (= stored (stored-columns))))))))))))

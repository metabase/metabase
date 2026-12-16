(ns metabase-enterprise.serialization.v2.metric-dimensions-test
  (:require
   [clojure.java.io :as io]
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
(def ^:private dim-c-id "33333333-3333-4333-8333-333333333333")

(def ^:private ingestion-in-memory ts/ingestion-in-memory)

(defn- extract-all []
  (into [] (serdes.extract/extract {:include-h2? true})))

(defn- through-yaml
  "What a file-based import reads back: YAML carries no keywords, so keyword values come back as strings."
  [entity]
  (serialization/parse-entity-yaml (serialization/yaml-content entity)))

(defn- by-model [entities model-name]
  (filter #(-> % :serdes/meta last :model (= model-name)) entities))

(defn- metric-entity
  "The entity of the Card named \"Total Amount\" among `entities`."
  [entities]
  (m/find-first #(= "Total Amount" (:name %)) (by-model entities "Card")))

(def ^:private curated-dimensions
  "A curated dimension list for the metric of [[create-source-metric!]]: a column of its own table that is the default
  dimension, a column reached through a foreign key that a user renamed and described, and another column of its own
  table."
  [{:id dim-b-id, :name "created_at", :column "created_at", :default true, :default-temporal-unit :month}
   {:id           dim-c-id
    :name         "title"
    :column       "title"
    :fk           "product_id"
    :display-name "Product title"
    :description  "The title of the product sold"}
   {:id dim-a-id, :name "category", :column "category"}])

(defn- create-source-metric!
  "The metric \"Total Amount\" on `sales`, whose `product_id` is a foreign key to `products`, with no dimension list.
  The file `metric_exported_before_curated_dimensions.yaml` holds an export of this metric: keep the two in step."
  []
  (let [collection (ts/create! :model/Collection :name "Metrics" :entity_id "MetricsCollectionAAAA")
        database   (ts/create! :model/Database :name "metric-db")
        sales      (ts/create! :model/Table :name "sales" :db_id (:id database))
        products   (ts/create! :model/Table :name "products" :db_id (:id database))
        amount     (ts/create! :model/Field :name "amount" :table_id (:id sales) :base_type :type/Float)
        _category  (ts/create! :model/Field :name "category" :table_id (:id sales) :base_type :type/Text)
        _created   (ts/create! :model/Field :name "created_at" :table_id (:id sales) :base_type :type/DateTime)
        product-pk (ts/create! :model/Field :name "id" :table_id (:id products)
                               :base_type :type/Integer :semantic_type :type/PK)
        _fk        (ts/create! :model/Field :name "product_id" :table_id (:id sales)
                               :base_type :type/Integer :semantic_type :type/FK
                               :fk_target_field_id (:id product-pk))
        _title     (ts/create! :model/Field :name "title" :table_id (:id products) :base_type :type/Text)
        user       (ts/create! :model/User :first_name "Tom" :last_name "Scholz" :email "tom@bost.on")
        mp         (lib-be/application-database-metadata-provider (:id database))
        query      (-> (lib/query mp (lib.metadata/table mp (:id sales)))
                       (lib/aggregate (lib/sum (lib.metadata/field mp (:id amount)))))]
    (ts/create! :model/Card
                :name          "Total Amount"
                :entity_id     "TotalAmountMetricAAAA"
                :type          :metric
                :database_id   (:id database)
                :table_id      (:id sales)
                :collection_id (:id collection)
                :creator_id    (:id user)
                :dataset_query query)))

(defn- create-curated-source-metric!
  "[[create-source-metric!]] with [[curated-dimensions]] stored."
  []
  (let [card (create-source-metric!)]
    (metrics.tu/store-curated-dimensions! (:id card) curated-dimensions)
    card))

(defn- store-list-in-earlier-format!
  "Store a dimension list for the metric Card with `card-id` in the earlier format, in `dimensions` and
  `dimension_mappings`: the dimensions of [[curated-dimensions]], with the copies of column properties that format
  held. Returns the stored `{:dimensions … :dimension-mappings …}`."
  [card-id]
  (let [{entity-id :entity_id, query :dataset_query} (t2/select-one :model/Card :id card-id)
        {:keys [dimensions dimension-mappings]} (metrics.tu/every-reachable-dimension-list entity-id query)
        stored (mapv (fn [{:keys [column fk], :as curated-dimension}]
                       (let [dimension (m/find-first #(and (= column (:name %))
                                                           (= (if fk "connection" "main") (-> % :group :type)))
                                                     dimensions)
                             mapping   (m/find-first #(= (:id dimension) (:dimension-id %)) dimension-mappings)]
                         {:dimension (merge dimension (dissoc curated-dimension :column :fk))
                          :mapping   (assoc mapping :dimension-id (:id curated-dimension))}))
                     curated-dimensions)
        dimension-list {:dimensions         (mapv :dimension stored)
                        :dimension-mappings (mapv :mapping stored)}]
    (t2/update! :model/Card :id card-id {:dimensions         (:dimensions dimension-list)
                                         :dimension_mappings (:dimension-mappings dimension-list)})
    dimension-list))

(defn- prepare-destination! []
  (let [other-db    (ts/create! :model/Database :name "other-db")
        other-table (ts/create! :model/Table :name "junk" :db_id (:id other-db))]
    (doseq [i (range 6)]
      (ts/create! :model/Field :name (str "junk-field-" i) :table_id (:id other-table)))
    (ts/create! :model/User :first_name "Tom" :last_name "Scholz" :email "tom@bost.on")))

(defn- stored-dimension-columns
  "The dimension columns of the Card named `metric-name` as the app DB holds them."
  [metric-name]
  (metrics.tu/stored-dimension-list (t2/select-one-pk :model/Card :name metric-name)))

(defn- field-id [table-name field-name]
  (t2/select-one-pk :model/Field
                    :table_id (t2/select-one-pk :model/Table :name table-name)
                    :name     field-name))

(defn- check-curated-metric
  "Asserts that the metric \"Total Amount\" of the current app DB stores `expected` as its curated dimensions and
  nothing in the columns of the earlier format, and that a reader gets each dimension mapped to the Field of this
  app DB that its column key names."
  [expected]
  (let [card (t2/select-one :model/Card :name "Total Amount")]
    (is (= expected (:curated_dimensions card)))
    (is (=? {:dimensions nil, :dimension_mappings nil}
            (stored-dimension-columns "Total Amount")))
    (let [{:keys [dimensions], mappings :dimension_mappings} (first (metrics/with-dimensions [card]))]
      (is (= (mapv #(-> (select-keys % [:id :name :description :default :default-temporal-unit])
                        (assoc :status :status/active))
                   expected)
             (mapv #(select-keys % [:id :name :description :default :default-temporal-unit :status]) dimensions)))
      (is (= (select-keys {dim-a-id [(field-id "sales" "category") nil]
                           dim-b-id [(field-id "sales" "created_at") nil]
                           dim-c-id [(field-id "products" "title") (field-id "sales" "product_id")]}
                          (map :id expected))
             (into {}
                   (map (fn [{:keys [dimension-id], [_tag opts target-field-id] :target}]
                          [dimension-id [target-field-id (:source-field opts)]]))
                   mappings))))))

(deftest metric-curated-dimensions-test
  (testing "the curated dimensions of a metric are exported as they are stored, and hold no reference to resolve"
    (ts/with-dbs [source-db dest-db]
      (let [serialized (ts/with-db source-db
                         (create-curated-source-metric!)
                         (extract-all))
            metric     (metric-entity serialized)]
        (is (= curated-dimensions (:curated_dimensions metric)))
        (is (=? {:dimensions         (symbol "nil #_\"key is not present.\"")
                 :dimension_mappings (symbol "nil #_\"key is not present.\"")}
                metric))
        (testing "no dimension is exported with the path of a Field or of a Table"
          (is (every? #(every? (some-fn string? keyword? true?) (vals %)) (:curated_dimensions metric))))
        (ts/with-db dest-db
          (prepare-destination!)
          (serdes.load/load-metabase! (ingestion-in-memory serialized))
          (check-curated-metric curated-dimensions)
          (testing "a second import changes nothing"
            (let [updated-at #(t2/select-one-fn :updated_at :model/Card :name "Total Amount")
                  before     (updated-at)]
              (serdes.load/load-metabase! (ingestion-in-memory serialized))
              (check-curated-metric curated-dimensions)
              (is (= before (updated-at))))))))))

(deftest metric-curated-dimensions-yaml-round-trip-test
  (testing "curated dimensions import from YAML, where their keyword values are strings"
    (ts/with-dbs [source-db dest-db]
      (let [serialized (ts/with-db source-db
                         (create-curated-source-metric!)
                         (mapv through-yaml (extract-all)))]
        (is (= "month" (-> (metric-entity serialized) :curated_dimensions first :default-temporal-unit))
            "sanity check: the YAML holds the temporal unit as a string")
        (ts/with-db dest-db
          (prepare-destination!)
          (serdes.load/load-metabase! (ingestion-in-memory serialized))
          (check-curated-metric curated-dimensions))))))

(deftest metric-curated-dimensions-deletion-propagates-test
  (testing "removing a curated dimension on the source removes it on the destination after import"
    (ts/with-dbs [source-db dest-db]
      (let [source         (ts/with-db source-db (create-curated-source-metric!))
            extract-source #(ts/with-db source-db (extract-all))]
        (ts/with-db dest-db
          (prepare-destination!)
          (serdes.load/load-metabase! (ingestion-in-memory (extract-source))))
        (ts/with-db source-db
          (metrics.tu/store-curated-dimensions! (:id source) (filterv #(= dim-a-id (:id %)) curated-dimensions)))
        (ts/with-db dest-db
          (serdes.load/load-metabase! (ingestion-in-memory (extract-source)))
          (check-curated-metric (filterv #(= dim-a-id (:id %)) curated-dimensions)))))))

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
        mp         (lib-be/application-database-metadata-provider (:id database))
        query      (-> (lib/query mp (lib.metadata/table mp (:id sales)))
                       (lib/aggregate (lib/sum (lib.metadata/field mp (:id amount)))))
        metric!    (fn [metric-name]
                     (ts/create! :model/Card
                                 :name          metric-name
                                 :type          :metric
                                 :database_id   (:id database)
                                 :table_id      (:id sales)
                                 :collection_id (:id collection)
                                 :creator_id    (:id user)
                                 :dataset_query query))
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

(defn- assert-default-dimensions
  "Asserts that the two metrics of [[create-source-metrics-without-dimensions!]] store no dimensions in the current
  app DB and that both have the same default list: the columns of their own table."
  []
  (doseq [metric-name ["Old Metric" "New Metric"]]
    (testing metric-name
      (testing "stores no dimensions"
        (is (= {:curated_dimensions nil, :dimensions nil, :dimension_mappings nil}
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
                         :curated_dimensions (symbol "nil #_\"key is not present.\"")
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
  (testing "importing a metric with no curated dimensions leaves none stored on a destination that stored some"
    (doseq [[label store-on-destination!]
            {"as curated dimensions"  #(metrics.tu/store-curated-dimensions! % curated-dimensions)
             "in the earlier format" store-list-in-earlier-format!}]
      (testing label
        (ts/with-dbs [source-db dest-db]
          (let [extract-source #(ts/with-db source-db (extract-all))]
            (ts/with-db source-db (create-source-metric!))
            (ts/with-db dest-db
              (prepare-destination!)
              (serdes.load/load-metabase! (ingestion-in-memory (extract-source)))
              (store-on-destination! (t2/select-one-pk :model/Card :name "Total Amount"))
              (is (some some? (vals (stored-dimension-columns "Total Amount"))))
              (serdes.load/load-metabase! (ingestion-in-memory (extract-source)))
              (is (= {:curated_dimensions nil, :dimensions nil, :dimension_mappings nil}
                     (stored-dimension-columns "Total Amount"))))))))))

;;; A dimension list in the earlier format: `dimensions`, each with a copy of the properties of its column, and
;;; `dimension_mappings`, each with a field reference.

(def ^:private curated-dimensions-of-earlier-format
  "What [[curated-dimensions]] are after a round trip through the earlier format, which stored a display name for
  every dimension: that of its column, unless a user gave it another."
  (mapv (fn [curated-dimension display-name]
          (assoc curated-dimension :display-name display-name))
        curated-dimensions
        ["Created At" "Product title" "Category"]))

(deftest metric-list-in-earlier-format-exports-as-curated-dimensions-test
  (testing "a metric that still stores its dimension list in the earlier format exports it as curated dimensions"
    (ts/with-dbs [source-db dest-db]
      (let [serialized (ts/with-db source-db
                         (store-list-in-earlier-format! (:id (create-source-metric!)))
                         (is (=? {:curated_dimensions nil, :dimensions some?, :dimension_mappings some?}
                                 (stored-dimension-columns "Total Amount")))
                         (extract-all))
            metric     (metric-entity serialized)]
        (is (= curated-dimensions-of-earlier-format (:curated_dimensions metric)))
        (is (=? {:dimensions         (symbol "nil #_\"key is not present.\"")
                 :dimension_mappings (symbol "nil #_\"key is not present.\"")}
                metric))
        (testing "and imports as curated dimensions"
          (ts/with-db dest-db
            (prepare-destination!)
            (serdes.load/load-metabase! (ingestion-in-memory serialized))
            (check-curated-metric curated-dimensions-of-earlier-format)))))))

(defn- metric-exported-before-curated-dimensions
  "The entity of the metric of [[create-source-metric!]] as the release before `curated_dimensions` exported it, with
  a dimension list that a user edited: read from a file that the export of that release wrote."
  []
  (serialization/parse-entity-yaml
   (slurp (io/resource "serialization/metric_exported_before_curated_dimensions.yaml"))))

(deftest metric-dimensions-of-older-export-are-converted-test
  (testing "an export made before `curated_dimensions`, which holds the dimension list of a metric in `dimensions` and
            `dimension_mappings` with the paths of its Fields, imports with the list as curated dimensions"
    (let [older-entity (metric-exported-before-curated-dimensions)]
      (testing "sanity check: the file holds the list in the earlier format"
        (is (=? {:name               "Total Amount"
                 :curated_dimensions (symbol "nil #_\"key is not present.\"")
                 :dimensions         [{:id dim-b-id} {:id dim-c-id} {:id dim-a-id}]
                 :dimension_mappings [{:target ["field" {} ["metric-db" nil "sales" "created_at"]]}
                                      {:target ["field"
                                                {:source-field ["metric-db" nil "sales" "product_id"]}
                                                ["metric-db" nil "products" "title"]]}
                                      {:target ["field" {} ["metric-db" nil "sales" "category"]]}]}
                older-entity)))
      (doseq [[label prepare-metric!]
              {"onto a destination without the metric"
               (fn [])

               "onto a metric with no dimension list"
               (fn [] (t2/select-one-pk :model/Card :name "Total Amount"))

               "onto a metric with other curated dimensions"
               (fn []
                 (metrics.tu/store-curated-dimensions!
                  (t2/select-one-pk :model/Card :name "Total Amount")
                  [{:id (str (random-uuid)), :name "amount", :column "amount"}]))

               "onto a metric that stores the list in the earlier format"
               (fn []
                 (store-list-in-earlier-format! (t2/select-one-pk :model/Card :name "Total Amount")))}]
        (testing label
          (ts/with-dbs [source-db dest-db]
            (let [serialized     (ts/with-db source-db
                                   (create-source-metric!)
                                   (extract-all))
                  without-metric (into [] (remove #(= "Total Amount" (:name %))) serialized)]
              (ts/with-db dest-db
                (prepare-destination!)
                (if (= label "onto a destination without the metric")
                  (serdes.load/load-metabase! (ingestion-in-memory without-metric))
                  (do
                    (serdes.load/load-metabase! (ingestion-in-memory serialized))
                    (prepare-metric!)))
                (serdes.load/load-metabase! (ingestion-in-memory (conj without-metric older-entity)))
                (check-curated-metric curated-dimensions-of-earlier-format)))))))))

(deftest card-schema-is-exported-and-not-imported-test
  (ts/with-dbs [source-db dest-db]
    (let [serialized (ts/with-db source-db
                       (create-source-metrics-without-dimensions!)
                       (extract-all))
          names      ["Old Metric" "New Metric"]
          latest     (zipmap names (repeat 24))
          stored     #(t2/select-fn->fn :name :card_schema [:model/Card :name :card_schema] :name [:in names])
          card?      #(= "Card" (-> % :serdes/meta last :model))]
      (testing "an export holds the latest card_schema, also for a Card stored at an older one"
        (is (= latest (into {} (map (juxt :name :card_schema)) (by-model serialized "Card")))))
      (ts/with-db dest-db
        (doseq [[label edit] {"without a card_schema"     #(dissoc % :card_schema)
                              "with an older card_schema" #(assoc % :card_schema 23)
                              "with a newer card_schema"  #(assoc % :card_schema 25)}
                :let         [entities (mapv #(cond-> % (card? %) edit) serialized)]]
          (t2/delete! :model/Card :name [:in names])
          (testing (str "a file " label " creates Cards at the latest card_schema")
            (serdes.load/load-metabase! (ingestion-in-memory entities))
            (is (= latest (stored))))
          (testing (str "a file " label " updates Cards and keeps their card_schema")
            (serdes.load/load-metabase!
             (ingestion-in-memory (mapv #(cond-> % (card? %) (assoc :description label)) entities)))
            (is (= latest (stored)))
            (is (= #{label} (t2/select-fn-set :description :model/Card :name [:in names])))))))))

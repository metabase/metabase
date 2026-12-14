(ns metabase.app-db.custom-migrations.curated-dimensions-test
  "The conversion of the custom migration, compared with the conversion that Lib does
  ([[metabase.metrics.core/stored-lists->curated-dimensions]]) over the same stored lists."
  (:require
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.app-db.custom-migrations.curated-dimensions :as curated-dimensions]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib-metric.schema :as lib-metric.schema]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.metrics.core :as metrics]
   [metabase.metrics.test-util :as metrics.tu]
   [metabase.query-processor.test-util :as qp.test-util]
   [metabase.test :as mt]
   [metabase.util.json :as json]
   [metabase.util.malli.fn :as mu.fn]
   [metabase.util.malli.registry :as mr]
   [toucan2.core :as t2]))

(defn- metadata-provider []
  (lib-be/application-database-metadata-provider (mt/id)))

(defn- update-row!
  "Set `changes`, a map of column to value, on the `report_card` row with `card-id`, by table name."
  [card-id changes]
  (t2/query-one {:update (t2/table-name :model/Card)
                 :set    changes
                 :where  [:= :id card-id]}))

(defn- store-old-list!
  "Store `dimensions` and `mappings` in the old columns of the Card with `card-id`, at `card-schema`, the way the code
  before `curated_dimensions` wrote them."
  [card-id dimensions mappings card-schema]
  (metrics.tu/store-earlier-format-list! card-id dimensions mappings {:card_schema card-schema}))

(defn- store-query-json!
  "Store `query-json` as the `dataset_query` of the Card with `card-id`, as it is."
  [card-id query-json]
  (update-row! card-id {:dataset_query query-json}))

(defn- raw-row [card-id]
  (t2/query-one {:select [:id :type :card_schema :source_card_id :dataset_query
                          :dimensions :dimension_mappings :curated_dimensions]
                 :from   [(t2/table-name :model/Card)]
                 :where  [:= :id card-id]}))

(defn- stored-curated-dimensions [card-id]
  (some-> (:curated_dimensions (raw-row card-id)) json/decode+kw))

(defn- migration-conversion [card-id]
  (get (curated-dimensions/curated-lists [(raw-row card-id)]) card-id))

(defn- lib-conversion [card-id dimensions mappings]
  (let [{entity-id :entity_id, query :dataset_query} (t2/select-one [:model/Card :entity_id :dataset_query]
                                                                    :id card-id)]
    (first (metrics/stored-lists->curated-dimensions [{:entity_id          entity-id
                                                       :dataset_query      query
                                                       :dimensions         dimensions
                                                       :dimension_mappings mappings}]))))

(defn- keywordize-units
  "The migration writes JSON, so its default temporal units are strings; reading the column keywordizes them."
  [curated]
  (mapv #(m/update-existing % :default-temporal-unit keyword) curated))

(defn- orphaned? [{:keys [id column]}]
  (= id column))

(def ^:private reachable-list metrics.tu/every-reachable-dimension-list-of-card)

(defn- store-reachable-list!
  "Store the [[reachable-list]] of the metric Card with `card-id` in its old columns, at `card-schema` (24 unless
  given), and return it."
  ([card-id]
   (store-reachable-list! card-id 24))
  ([card-id card-schema]
   (let [{:keys [dimensions dimension-mappings], :as reachable} (reachable-list card-id)]
     (store-old-list! card-id dimensions dimension-mappings card-schema)
     reachable)))

(defn- check-stored-list-parity!
  "Check that both conversions give the same entries for `dimensions` and `mappings`, the list stored in the old
  columns of the metric Card with `card-id`. Returns the migration's entries."
  [card-id dimensions mappings]
  (let [expected (lib-conversion card-id dimensions mappings)
        actual   (keywordize-units (migration-conversion card-id))]
    (is (seq expected))
    (is (= (count expected) (count actual)))
    (doseq [[e a] (map vector expected actual)]
      (is (= e a)))
    actual))

(defn- check-parity!
  "Store every reachable dimension of the metric Card with `card-id` in the old columns, and check that both
  conversions give the same entries. Returns the migration's entries.

  Options: `extra-dimensions` and `extra-mappings` are stored after the reachable ones; `mapping-fn` is applied to
  each reachable mapping and its dimension; `query-json` replaces the Card's `dataset_query` once the list is stored."
  ([card-id]
   (check-parity! card-id {}))
  ([card-id {:keys [extra-dimensions extra-mappings mapping-fn query-json]
             :or   {mapping-fn (fn [mapping _dimension] mapping)}}]
   (let [{:keys [dimensions dimension-mappings]} (reachable-list card-id)
         id->dimension                           (m/index-by :id dimensions)
         dimensions                              (into (vec dimensions) extra-dimensions)
         mappings                                (into (mapv #(mapping-fn % (id->dimension (:dimension-id %)))
                                                             dimension-mappings)
                                                       extra-mappings)]
     (store-old-list! card-id dimensions mappings 24)
     (some->> query-json (store-query-json! card-id))
     (check-stored-list-parity! card-id dimensions mappings))))

(defn- count-query [mp source]
  (-> (lib/query mp source)
      (lib/aggregate (lib/count))))

(defn- table [mp table-kw]
  (lib.metadata/table mp (mt/id table-kw)))

(defn- metric-on
  "The attributes of a metric Card that counts the rows of `source`."
  [mp source]
  {:type :metric, :dataset_query (count-query mp source)})

(defn- do-with-metric-on-card
  "Call `f` with the ids of a metric Card on a Card with `card-attributes`, and of that Card, which gets the result
  metadata of its query."
  [card-attributes f]
  (mt/with-temp [:model/Card {source-id :id} (qp.test-util/card-with-metadata card-attributes)]
    (let [mp (metadata-provider)]
      (mt/with-temp [:model/Card {card-id :id} (metric-on mp (lib.metadata/card mp source-id))]
        (f card-id source-id)))))

(defn- gone-field-mapping
  "A mapping of the dimension with `dimension-id` to a Field that does not exist."
  [dimension-id]
  {:type         :table
   :dimension-id dimension-id
   :target       [:field {:lib/uuid (str (random-uuid))} Integer/MAX_VALUE]})

(defn- gone-dimension
  "A dimension, and its mapping to a Field that does not exist."
  []
  (let [id (str (random-uuid))]
    {:dimension {:id id, :name "GONE", :display-name "Gone", :status :status/orphaned}
     :mapping   (gone-field-mapping id)}))

(defn- column-key [entry]
  (select-keys entry [:column :fk :join-alias]))

(defn- target-dimension-ids
  "The ids of the dimensions whose mapping in `mappings` has a target with options `opts` and Field id `field-id` for
  which `(pred opts field-id)` is true, in the order of `mappings`."
  [mappings pred]
  (into []
        (keep (fn [{[_tag opts field-id] :target, :keys [dimension-id]}]
                (when (pred opts field-id)
                  dimension-id)))
        mappings))

(defn- column-keys
  "The column keys of the entries among `entries` with `ids`, in the order of `ids`; `{}` for an id with no entry."
  [entries ids]
  (let [id->entry (m/index-by :id entries)]
    (mapv (comp column-key id->entry) ids)))

(defn- orphan-keys
  "The orphan key of each of `ids`: the dimension's id as its `column`."
  [ids]
  (mapv (fn [id] {:column id}) ids))

(defn- field-names
  "The names of the active Fields of the table `table-kw`."
  [table-kw]
  (t2/select-fn-set :name :model/Field :table_id (mt/id table-kw) :active true))

(defn- result-metadata
  "The stored `result_metadata` of the Card with `card-id`."
  [card-id]
  (json/decode+kw (:result_metadata (t2/query-one {:select [:result_metadata]
                                                   :from   [(t2/table-name :model/Card)]
                                                   :where  [:= :id card-id]}))))

(defn- update-result-metadata!
  "Replace the stored `result_metadata` of the Card with `card-id` with `(f result-metadata)`, by table name."
  [card-id f]
  (update-row! card-id {:result_metadata (json/encode (f (result-metadata card-id)))}))

(defn- update-result-column!
  "Apply `f` to the column named `column-name` in the stored `result_metadata` of the Card with `card-id`."
  [card-id column-name f]
  (update-result-metadata! card-id (fn [columns]
                                     (mapv #(cond-> % (= column-name (:name %)) f) columns))))

(defn- join-on-product-id
  "A join of `joinable`, a table or a Card, with the alias `join-alias`, to `base`, a query of REVIEWS, on the
  PRODUCT_ID column of each."
  [mp base joinable join-alias]
  (let [rhs (m/find-first #(= "PRODUCT_ID" (:name %)) (lib/join-condition-rhs-columns base joinable nil nil))]
    (-> (lib/join-clause joinable)
        (lib/with-join-alias join-alias)
        (lib/with-join-conditions [(lib/= (lib.metadata/field mp (mt/id :reviews :product_id))
                                          (lib/with-join-alias rhs join-alias))]))))

(deftest metric-on-table-parity-test
  (let [mp     (metadata-provider)
        orders (table mp :orders)]
    (testing "a Metric on a table, with every foreign key"
      (mt/with-temp [:model/Card {card-id :id} (metric-on mp orders)]
        (let [actual (check-parity! card-id)]
          (is (some #(= {:column "EMAIL", :fk "USER_ID"} (column-key %)) actual)))))
    (testing "a Metric on a table with an explicit join"
      (mt/with-temp [:model/Card {card-id :id} {:type          :metric
                                                :dataset_query (-> (count-query mp orders)
                                                                   (lib/join (table mp :products)))}]
        (let [actual (check-parity! card-id)]
          (is (some :join-alias actual)))))
    (testing "a Metric with the foreign keys of a joined table"
      (let [base (count-query mp (table mp :reviews))]
        (mt/with-temp [:model/Card {card-id :id} {:type          :metric
                                                  :dataset_query (lib/join base (join-on-product-id mp base orders
                                                                                                    "Orders"))}]
          (let [actual (check-parity! card-id)]
            (is (some #(= {:column "EMAIL", :fk "USER_ID", :join-alias "Orders"} (column-key %)) actual))))))))

(deftest metric-on-model-parity-test
  (let [mp (metadata-provider)]
    (doseq [[description model-query]
            [["a model of a table"
              (lib/query mp (table mp :orders))]
             ["a model with a join"
              (-> (lib/query mp (table mp :orders))
                  (lib/join (table mp :products)))]
             ["a model that joins one table twice"
              (-> (lib/query mp (table mp :orders))
                  (lib/join (table mp :products))
                  (lib/join (table mp :products)))]
             ["a native model, whose columns are targeted by name"
              (lib/native-query mp "SELECT ID, TOTAL, PRODUCT_ID FROM ORDERS")]]]
      (testing description
        (do-with-metric-on-card
         {:type :model, :dataset_query model-query}
         (fn [card-id _model-id]
           (is (not-any? orphaned? (check-parity! card-id)))))))))

(deftest metric-joined-to-card-parity-test
  (let [mp (metadata-provider)]
    (mt/with-temp [:model/Card {products-id :id} (qp.test-util/card-with-metadata
                                                  {:type          :model
                                                   :dataset_query (lib/query mp (table mp :products))})
                   :model/Card {orders-id :id}   (qp.test-util/card-with-metadata
                                                  {:type          :model
                                                   :dataset_query (lib/query mp (table mp :orders))})]
      (let [mp (metadata-provider)]
        (testing "a Metric with a join to a model"
          (mt/with-temp [:model/Card {card-id :id} {:type          :metric
                                                    :dataset_query (-> (count-query mp (table mp :orders))
                                                                       (lib/join (lib.metadata/card mp products-id)))}]
            (let [actual (check-parity! card-id)]
              (is (some :join-alias actual))
              (is (not-any? orphaned? actual)))))
        (testing "a Metric with the foreign keys of a joined model"
          (let [base (count-query mp (table mp :reviews))
                join (join-on-product-id mp base (lib.metadata/card mp orders-id) "Orders Model")]
            (mt/with-temp [:model/Card {card-id :id} {:type :metric, :dataset_query (lib/join base join)}]
              (let [actual (check-parity! card-id)]
                (is (some #(= {:column "EMAIL", :fk "USER_ID", :join-alias "Orders Model"} (column-key %)) actual))
                (is (not-any? orphaned? actual))))))))))

(deftest foreign-key-of-joined-card-with-two-columns-for-it-parity-test
  (testing "a column reached through a foreign key of a joined model that has two columns for the foreign key's Field is
            keyed by the model's last column for it, as in the Lib conversion"
    (let [mp        (metadata-provider)
          orders    (table mp :orders)
          self-join (-> (lib/join-clause orders)
                        (lib/with-join-alias "Orders")
                        (lib/with-join-conditions
                         [(lib/= (lib.metadata/field mp (mt/id :orders :id))
                                 (lib/with-join-alias (lib.metadata/field mp (mt/id :orders :id)) "Orders"))]))]
      (mt/with-temp [:model/Card {model-id :id} (qp.test-util/card-with-metadata
                                                 {:type          :model
                                                  :dataset_query (lib/join (lib/query mp orders) self-join)})]
        (let [mp   (metadata-provider)
              base (count-query mp (table mp :reviews))
              join (join-on-product-id mp base (lib.metadata/card mp model-id) "Model")]
          (mt/with-temp [:model/Card {card-id :id} {:type :metric, :dataset_query (lib/join base join)}]
            (let [actual (check-parity! card-id)]
              (testing "control: the model's second column for the foreign key is keyed by its alias"
                (is (some #(= {:column "Orders__PRODUCT_ID", :join-alias "Model"} (column-key %)) actual)))
              (is (some #(= {:column "CATEGORY", :fk "Orders__PRODUCT_ID", :join-alias "Model"} (column-key %))
                        actual)))))))))

(deftest joined-card-without-stored-columns-parity-test
  (let [mp (metadata-provider)]
    (testing "on a Metric joined to a model whose `result_metadata` is the empty array, the model's columns are keyed as
              in the Lib conversion, not orphaned"
      (mt/with-temp [:model/Card {model-id :id} (qp.test-util/card-with-metadata
                                                 {:type :model, :dataset_query (lib/query mp (table mp :products))})]
        (let [mp (metadata-provider)]
          (mt/with-temp [:model/Card {card-id :id} {:type          :metric
                                                    :dataset_query (lib/join (count-query mp (table mp :orders))
                                                                             (lib.metadata/card mp model-id))}]
            (let [{:keys [dimensions dimension-mappings]} (store-reachable-list! card-id)]
              (testing "control: with `result_metadata` NULL"
                (update-row! model-id {:result_metadata nil})
                (is (not-any? orphaned? (check-stored-list-parity! card-id dimensions dimension-mappings))))
              (update-row! model-id {:result_metadata "[]"})
              (is (not-any? orphaned? (check-stored-list-parity! card-id dimensions dimension-mappings))))))))
    (testing "on a Metric joined to a model of ORDERS and PRODUCTS whose `result_metadata` is NULL, a column of ORDERS
              is keyed as in the Lib conversion, and a column of PRODUCTS is orphaned, where the Lib conversion keys it
              by its alias in the model: a difference that the namespace docstring of the migration records"
      (mt/with-temp [:model/Card {model-id :id} (qp.test-util/card-with-metadata
                                                 {:type          :model
                                                  :dataset_query (lib/join (lib/query mp (table mp :orders))
                                                                           (table mp :products))})]
        (let [mp   (metadata-provider)
              base (count-query mp (table mp :reviews))
              join (join-on-product-id mp base (lib.metadata/card mp model-id) "Model")]
          (mt/with-temp [:model/Card {card-id :id} {:type :metric, :dataset_query (lib/join base join)}]
            (let [{:keys [dimensions dimension-mappings]} (store-reachable-list! card-id)
                  products-field-id?                      (t2/select-pks-set :model/Field :table_id (mt/id :products))
                  products-ids                            (target-dimension-ids
                                                           dimension-mappings
                                                           (fn [opts field-id]
                                                             (and (= "Model" (:join-alias opts))
                                                                  (products-field-id? field-id))))
                  other-ids                               (remove (set products-ids) (map :id dimensions))]
              (testing "control: with the model's `result_metadata`"
                (check-stored-list-parity! card-id dimensions dimension-mappings))
              (update-row! model-id {:result_metadata nil})
              (let [expected (lib-conversion card-id dimensions dimension-mappings)
                    actual   (keywordize-units (migration-conversion card-id))]
                (is (= 8 (count products-ids)))
                (is (= (column-keys expected other-ids) (column-keys actual other-ids)))
                (is (= (into #{} (map (fn [column] {:column (str "Products__" column), :join-alias "Model"}))
                             (field-names :products))
                       (set (column-keys expected products-ids))))
                (is (= (orphan-keys products-ids) (column-keys actual products-ids)))))))))))

(defn- with-linked-category
  "`query`, of ORDERS, with the column `Product → Category`, which it takes through the foreign key PRODUCT_ID."
  [query]
  (lib/with-fields query (conj (vec (lib/returned-columns query))
                               (m/find-first #(and (= "CATEGORY" (:name %)) (:fk-field-id %))
                                             (lib/visible-columns query)))))

(deftest linked-column-of-card-parity-test
  (testing "a column that a Card takes through a foreign key of its own is keyed by its alias in the Card, as in the
            Lib conversion"
    (let [mp      (metadata-provider)
          orders  (lib/query mp (table mp :orders))
          counted (lib/aggregate orders (lib/count))]
      (doseq [[description source]
              [["a Metric on a model of ORDERS that adds Product → Category"
                {:type :model, :dataset_query (with-linked-category orders)}]
               ["a Metric on a saved question that counts ORDERS by Product → Category"
                {:type          :question
                 :dataset_query (lib/breakout counted (m/find-first #(and (= "CATEGORY" (:name %)) (:fk-field-id %))
                                                                    (lib/breakoutable-columns counted)))}]]]
        (testing description
          (do-with-metric-on-card
           source
           (fn [card-id _source-id]
             (is (= [{:column "PRODUCTS__via__PRODUCT_ID__CATEGORY"}]
                    (map column-key (filter #(= "Product → Category" (:display-name %)) (check-parity! card-id))))))))))
    (testing "a Metric joined to a model of ORDERS that adds Product → Category"
      (mt/with-temp [:model/Card {model-id :id} (qp.test-util/card-with-metadata
                                                 {:type          :model
                                                  :dataset_query (let [mp (metadata-provider)]
                                                                   (with-linked-category
                                                                     (lib/query mp (table mp :orders))))})]
        (let [mp   (metadata-provider)
              base (count-query mp (table mp :reviews))
              join (join-on-product-id mp base (lib.metadata/card mp model-id) "Model")]
          (mt/with-temp [:model/Card {card-id :id} {:type :metric, :dataset_query (lib/join base join)}]
            (is (= [{:column "PRODUCTS__via__PRODUCT_ID__CATEGORY", :join-alias "Model"}]
                   (map column-key (filter #(= "Product → Category" (:display-name %)) (check-parity! card-id)))))))))))

(deftest foreign-key-without-source-field-name-parity-test
  (testing "on a Metric on a model, a reference through a foreign key without `source-field-name` is orphaned, as in
            the Lib conversion, also when the model has two columns for the foreign key"
    (let [mp        (metadata-provider)
          orders    (table mp :orders)
          self-join (-> (lib/join-clause orders)
                        (lib/with-join-alias "Orders")
                        (lib/with-join-conditions
                         [(lib/= (lib.metadata/field mp (mt/id :orders :id))
                                 (lib/with-join-alias (lib.metadata/field mp (mt/id :orders :id)) "Orders"))]))
          strip     (fn [mapping _dimension]
                      (update mapping :target (fn [[tag opts id]] [tag (dissoc opts :source-field-name) id])))]
      (doseq [[description model-query] [["a model of a table" (lib/query mp orders)]
                                         ["a model that joins its table to itself" (lib/join (lib/query mp orders)
                                                                                             self-join)]]]
        (testing description
          (do-with-metric-on-card
           {:type :model, :dataset_query model-query}
           (fn [card-id _model-id]
             (let [actual (check-parity! card-id {:mapping-fn strip})]
               (is (seq (filter orphaned? actual)))
               (is (not-any? :fk actual))))))))))

(defn- entries-through
  "The entries among `entries` of the dimensions whose mapping among `mappings` is reached through the foreign key
  `fk-field-id`."
  [mappings fk-field-id entries]
  (let [ids (set (target-dimension-ids mappings (fn [opts _field-id] (= fk-field-id (:source-field opts)))))]
    (filter (comp ids :id) entries)))

(deftest foreign-key-without-implicit-join-parity-test
  (testing "a column reached through a foreign key through which Lib offers no implicit join is orphaned, as in the Lib
            conversion,"
    (let [mp                        (metadata-provider)
          orders                    (table mp :orders)
          check-through-product-id! (fn [card-id {:keys [dimensions dimension-mappings]}]
                                      (entries-through dimension-mappings
                                                       (mt/id :orders :product_id)
                                                       (check-stored-list-parity! card-id dimensions
                                                                                  dimension-mappings)))]
      (testing "when the source model's column for the foreign key is no longer a foreign key"
        (do-with-metric-on-card
         {:type :model, :dataset_query (lib/query mp orders)}
         (fn [card-id model-id]
           (let [stored (store-reachable-list! card-id)]
             (testing "control: while it is a foreign key"
               (let [entries (check-through-product-id! card-id stored)]
                 (is (seq entries))
                 (is (not-any? orphaned? entries))))
             (update-result-column! model-id "PRODUCT_ID" #(assoc % :semantic_type "type/Category"))
             (is (every? orphaned? (check-through-product-id! card-id stored)))))))
      (testing "when the Metric's query joins the foreign key's table"
        (mt/with-temp [:model/Card {card-id :id} (metric-on mp orders)]
          (let [stored (store-reachable-list! card-id)]
            (testing "control: before the join"
              (let [entries (check-through-product-id! card-id stored)]
                (is (seq entries))
                (is (not-any? orphaned? entries))))
            (t2/update! :model/Card :id card-id
                        {:dataset_query (lib/join (count-query mp orders) (table mp :products))})
            (is (every? orphaned? (check-through-product-id! card-id stored)))))))))

(deftest name-reference-target-on-model-parity-test
  (testing "a column of a model that has a Field id, targeted by its name, is orphaned, as in the Lib conversion"
    (let [by-name (fn [{[tag opts] :target, :as mapping} dimension]
                    (cond-> mapping
                      (not (:source-field opts))
                      (assoc :target [tag
                                      (assoc opts :base-type (or (:effective-type dimension) :type/*))
                                      (:name dimension)])))]
      (do-with-metric-on-card
       {:type :model, :dataset_query (let [mp (metadata-provider)]
                                       (lib/query mp (table mp :orders)))}
       (fn [card-id _model-id]
         (let [actual (check-parity! card-id {:mapping-fn by-name})]
           (is (= 9 (count (filter orphaned? actual))))))))))

(deftest source-card-column-that-no-longer-matches-target-parity-test
  (testing "on a Metric on a Card, a dimension whose stored target no longer matches the Card's column is orphaned, as
            in the Lib conversion"
    (let [mp         (metadata-provider)
          created-at (lib.metadata/field mp (mt/id :orders :created_at))
          count-by   (fn [unit]
                       (lib/breakout (count-query mp (table mp :orders)) (lib/with-temporal-bucket created-at unit)))]
      (testing "the question's breakout was changed from month to year after the list was stored"
        (do-with-metric-on-card
         {:type :question, :dataset_query (count-by :month)}
         (fn [card-id question-id]
           (let [{:keys [dimensions dimension-mappings]} (store-reachable-list! card-id)]
             (t2/update! :model/Card :id question-id
                         (select-keys (qp.test-util/card-with-metadata {:dataset_query (count-by :year)})
                                      [:dataset_query :result_metadata]))
             (let [actual (check-stored-list-parity! card-id dimensions dimension-mappings)]
               (is (orphaned? (m/find-first #(= "CREATED_AT" (:name %)) actual))))))))
      (testing "control: a column whose metadata records no `lib/temporal-unit` keeps its dimension"
        (do-with-metric-on-card
         {:type :question, :dataset_query (count-by :month)}
         (fn [card-id question-id]
           (update-result-metadata! question-id #(mapv (fn [column] (dissoc column :lib/temporal-unit)) %))
           (let [{:keys [dimensions dimension-mappings]} (store-reachable-list! card-id)
                 actual                                  (check-stored-list-parity! card-id dimensions
                                                                                    dimension-mappings)]
             (is (not (orphaned? (m/find-first #(= "CREATED_AT" (:name %)) actual))))))))
      (testing "the Field of the model's column is sensitive, retired or inactive at the upgrade"
        (do-with-metric-on-card
         {:type :model, :dataset_query (lib/query mp (table mp :orders))}
         (fn [card-id _model-id]
           (let [{:keys [dimensions dimension-mappings]} (store-reachable-list! card-id)]
             (doseq [[description hidden] [["sensitive" {:visibility_type :sensitive}]
                                           ["retired" {:visibility_type :retired}]
                                           ["inactive" {:active false}]]]
               (testing description
                 (mt/with-temp-vals-in-db :model/Field (mt/id :orders :tax) hidden
                   (let [actual (check-stored-list-parity! card-id dimensions dimension-mappings)]
                     (is (orphaned? (m/find-first #(= "TAX" (:name %)) actual))))))))))))))

(deftest source-card-id-other-than-query-source-parity-test
  (testing "a list is keyed against the source of the Metric's query, also when `source_card_id` names another Card, as
            in the Lib conversion,"
    (let [mp (metadata-provider)]
      (mt/with-temp [:model/Card {orders-id :id}   (qp.test-util/card-with-metadata
                                                    {:type :model, :dataset_query (lib/query mp (table mp :orders))})
                     :model/Card {products-id :id} (qp.test-util/card-with-metadata
                                                    {:type :model, :dataset_query (lib/query mp (table mp :products))})]
        (let [mp (metadata-provider)]
          (doseq [[description source stored-source-card-id other-card-id]
                  [["on a Metric on a model" (lib.metadata/card mp orders-id) orders-id products-id]
                   ["on a Metric on a table" (table mp :orders) nil orders-id]]]
            (testing description
              (mt/with-temp [:model/Card {card-id :id} (metric-on mp source)]
                (let [{:keys [dimensions dimension-mappings]} (store-reachable-list! card-id)]
                  (testing "control: with the `source_card_id` that the Card model wrote"
                    (is (= stored-source-card-id (:source_card_id (raw-row card-id))))
                    (is (not-any? orphaned? (check-stored-list-parity! card-id dimensions dimension-mappings))))
                  (update-row! card-id {:source_card_id other-card-id})
                  (is (not-any? orphaned? (check-stored-list-parity! card-id dimensions dimension-mappings))))))))))))

(deftest source-card-column-without-name-parity-test
  (testing "a column of a source Card whose metadata has no name and no alias is keyed by its Field's name, as in the
            Lib conversion"
    (do-with-metric-on-card
     {:type :model, :dataset_query (let [mp (metadata-provider)]
                                     (lib/query mp (table mp :venues)))}
     (fn [card-id model-id]
       (let [{:keys [dimensions dimension-mappings]} (store-reachable-list! card-id)
             name-entry                              #(m/find-first (comp #{"NAME"} :name) %)]
         (testing "control: while the column has its name"
           (is (= {:column "NAME"}
                  (column-key (name-entry (check-stored-list-parity! card-id dimensions dimension-mappings))))))
         (update-result-column! model-id "NAME" #(dissoc % :name :lib/desired-column-alias :lib/source-column-alias))
         ;; The dev-mode schema checks refuse a Card column with no `name`, which Lib reads; production runs without
         ;; them.
         (let [actual (binding [mu.fn/*enforce* false]
                        (check-stored-list-parity! card-id dimensions dimension-mappings))]
           (is (= {:column "NAME"} (column-key (name-entry actual))))
           (is (nil? (mr/explain ::lib-metric.schema/curated-dimensions (keywordize-units actual))))))))))

(deftest orphaned-dimension-parity-test
  (let [mp (metadata-provider)]
    (mt/with-temp [:model/Card {card-id :id} (metric-on mp (table mp :orders))]
      (testing "a dimension whose Field is gone stays orphaned"
        (let [{:keys [dimension mapping]} (gone-dimension)
              actual                      (check-parity! card-id {:extra-dimensions [dimension]
                                                                  :extra-mappings   [mapping]})]
          (is (= {:column (:id dimension), :id (:id dimension), :name "GONE", :display-name "Gone"} (peek actual)))))
      (testing "a dimension whose Field was deactivated after the list was stored is orphaned"
        (let [{:keys [dimensions dimension-mappings]} (store-reachable-list! card-id)]
          (mt/with-temp-vals-in-db :model/Field (mt/id :orders :tax) {:active false}
            (let [actual (check-stored-list-parity! card-id dimensions dimension-mappings)]
              (is (orphaned? (m/find-first #(= "TAX" (:name %)) actual)))))))
      (testing "a dimension with two mappings takes the first"
        (let [{:keys [dimensions dimension-mappings]} (reachable-list card-id)
              mappings                                (conj (vec dimension-mappings)
                                                            (gone-field-mapping (:id (first dimensions))))]
          (store-old-list! card-id dimensions mappings 24)
          (let [actual (check-stored-list-parity! card-id dimensions mappings)]
            (is (not (orphaned? (first actual))))))))))

(deftest stored-orphaned-status-parity-test
  (let [mp (metadata-provider)]
    (mt/with-temp [:model/Card {card-id :id} (metric-on mp (table mp :orders))]
      (let [{:keys [dimensions dimension-mappings]} (reachable-list card-id)
            dimensions                              (mapv #(cond-> %
                                                             (= "TAX" (:name %)) (assoc :status :status/orphaned))
                                                          dimensions)
            tax                                     #(m/find-first (comp #{"TAX"} :name) %)]
        (store-old-list! card-id dimensions dimension-mappings 24)
        (testing "a dimension stored as orphaned whose Field is active gets its column, as in the Lib conversion"
          (let [actual (check-stored-list-parity! card-id dimensions dimension-mappings)]
            (is (= {:column "TAX"} (column-key (tax actual))))))))))

(deftest multi-stage-metric-parity-test
  (testing "on a Metric of several stages, the migration finds the columns of the first stage: a dimension whose Field
            is gone is orphaned, and the others keep their keys"
    (let [mp        (metadata-provider)
          orders    (table mp :orders)
          two-stage (-> (lib/query mp orders)
                        lib/append-stage
                        (lib/aggregate (lib/count)))
          check!    (fn [card-id query-json]
                      (let [{:keys [dimension mapping]} (gone-dimension)
                            actual                      (check-parity! card-id {:extra-dimensions [dimension]
                                                                                :extra-mappings   [mapping]
                                                                                :query-json       query-json})]
                        (is (some :fk actual))
                        (is (= [(:id dimension)] (map :id (filter orphaned? actual))))))]
      (testing "a Metric of two stages"
        (mt/with-temp [:model/Card {card-id :id} {:type :metric, :dataset_query two-stage}]
          (check! card-id nil)))
      (testing "a Metric stored in legacy MBQL with a source query"
        (mt/with-temp [:model/Card {card-id :id} {:type :metric, :dataset_query two-stage}]
          ;; The stored JSON that the migration reads, written by hand as an earlier version stored it: Lib writes
          ;; MBQL 5. The list is computed for the same query in MBQL 5, as Lib stored it.
          (check! card-id (json/encode {:type     "query"
                                        :database (mt/id)
                                        :query    {:source-query {:source-table (mt/id :orders)}
                                                   :aggregation  [["count"]]}})))))))

(deftest metric-without-query-parity-test
  (testing "a Metric whose query is blank gets every key from names, and no named dimension gets its id as its column"
    (let [mp (metadata-provider)]
      (mt/with-temp [:model/Card {card-id :id} (metric-on mp (table mp :orders))]
        (let [gone-id     (str (random-uuid))
              unmapped-id (str (random-uuid))
              actual      (check-parity!
                           card-id
                           {:extra-dimensions [{:id gone-id, :name "GONE"} {:id unmapped-id, :name "UNMAPPED"}]
                            :extra-mappings   [(gone-field-mapping gone-id)]
                            :query-json       "{}"})]
          (is (some #(= {:column "EMAIL", :fk "USER_ID"} (column-key %)) actual))
          (is (= [{:column "GONE"} {:column "UNMAPPED"}] (map column-key (take-last 2 actual))))))
      (testing "the `source-field-name` of a reference names its foreign key"
        (mt/with-temp [:model/Card {card-id :id} (metric-on mp (table mp :orders))]
          (let [renamed (fn [{[tag opts id] :target, :as mapping} _dimension]
                          (cond-> mapping
                            (:source-field opts) (assoc :target [tag (assoc opts :source-field-name "FK") id])))
                actual  (check-parity! card-id {:mapping-fn renamed, :query-json "{}"})]
            (is (some #(= {:column "EMAIL", :fk "FK"} (column-key %)) actual))))))))

(deftest list-below-card-schema-24-test
  (let [mp       (metadata-provider)
        by-month (lib/with-temporal-bucket (lib.metadata/field mp (mt/id :orders :created_at)) :month)]
    (mt/with-temp [:model/Card {card-id :id} {:type          :metric
                                              :dataset_query (-> (count-query mp (table mp :orders))
                                                                 (lib/breakout by-month))}]
      (let [{:keys [dimensions]} (store-reachable-list! card-id 23)
            actual               (migration-conversion card-id)
            by-id                (m/index-by :id actual)
            created-at           (m/find-first #(and (= "CREATED_AT" (:column %)) (not (:fk %))) actual)
            joined               (filter #(= "connection" (-> % :group :type)) dimensions)]
        (testing "the dimension of the first breakout becomes the default, with the breakout's unit"
          (is (=? {:default true, :default-temporal-unit "month"} created-at))
          (is (= 1 (count (filter :default actual)))))
        (testing "a column of a joined table gets the display name of its group in front of its display name"
          (is (seq joined))
          (doseq [{:keys [id group display-name]} joined]
            (is (= (str (:display-name group) " - " display-name)
                   (:display-name (by-id id))))))
        (testing "the same list at card_schema 24 gets neither fix"
          (store-reachable-list! card-id 24)
          (let [actual (migration-conversion card-id)]
            (is (not-any? :default actual))
            (is (= (mapv :display-name dimensions) (mapv :display-name actual)))))))))

(deftest migrate-up!-test
  (let [mp (metadata-provider)]
    (mt/with-temp [:model/Card {old-id :id}     (metric-on mp (table mp :venues))
                   :model/Card {curated-id :id} (metric-on mp (table mp :venues))]
      (let [{:keys [dimensions dimension-mappings]} (store-reachable-list! old-id)
            curated                                 [{:id "kept", :name "NAME", :column "NAME"}]
            old-columns                             #(select-keys (raw-row old-id) [:dimensions :dimension_mappings])
            old-columns-before                      (old-columns)]
        (store-old-list! curated-id dimensions dimension-mappings 24)
        (update-row! curated-id {:curated_dimensions (json/encode curated)})
        ;; One row to a batch, so that each batch starts after the last row of the one before.
        (with-redefs-fn {#'curated-dimensions/batch-size 1} curated-dimensions/migrate-up!)
        (testing "a list in the old columns is converted, and the old columns keep what they hold"
          (is (= (mapv :id dimensions) (mapv :id (stored-curated-dimensions old-id))))
          (is (= old-columns-before (old-columns))))
        (testing "a row that already holds a curated list keeps it"
          (is (= curated (json/decode+kw (:curated_dimensions (raw-row curated-id)))))
          (is (some? (:dimensions (raw-row curated-id)))))
        (testing "running it again changes nothing"
          (let [before (mapv raw-row [old-id curated-id])]
            (curated-dimensions/migrate-up!)
            (is (= before (mapv raw-row [old-id curated-id])))))))))

(defn- logs-card-id?
  "Whether one of the log `messages` names the Card with `card-id`."
  [messages card-id]
  (boolean (some #(re-find (re-pattern (str "\\bCard " card-id "\\b")) (str (:message %))) messages)))

(defn- convert-logged
  "The curated list that the migration gives `row`, a `report_card` row, and whether a WARN line of the migration names
  the row's Card id."
  [row]
  (mt/with-log-messages-for-level [messages [metabase.app-db.custom-migrations.curated-dimensions :warn]]
    {:curated       (get (curated-dimensions/curated-lists [row]) (:id row))
     :logs-card-id? (logs-card-id? (messages) (:id row))}))

(defn- do-with-stored-venues-list!
  "Call `f` with the `report_card` row of a Metric on VENUES that stores its reachable list in the old columns, and
  that list."
  [f]
  (let [mp (metadata-provider)]
    (mt/with-temp [:model/Card {card-id :id} (metric-on mp (table mp :venues))]
      (let [reachable (store-reachable-list! card-id)]
        (f (raw-row card-id) reachable)))))

(def ^:private not-converted {:curated nil, :logs-card-id? true})

(deftest dimensions-that-cannot-be-read-are-logged-test
  (testing "a row whose `dimensions` cannot be read gets no curated list, and a log line names its Card id"
    (do-with-stored-venues-list!
     (fn [row {:keys [dimensions]}]
       (testing "control: a well-formed list converts to a valid curated list"
         (let [{:keys [curated], logged? :logs-card-id?} (convert-logged row)]
           (is (seq curated))
           (is (not logged?))
           (is (nil? (mr/explain ::lib-metric.schema/curated-dimensions (keywordize-units curated))))))
       (doseq [[description dimensions-json] [["not JSON" "[{not json"]
                                              ["a JSON object" "{\"a\": 1}"]
                                              ["a JSON string" "\"default\""]
                                              ["an array of entries that are not objects"
                                               "[5, \"default\", null, true]"]
                                              ["a list with a dimension with no id"
                                               (json/encode (update (vec dimensions) 0 dissoc :id))]]]
         (testing description
           (is (= not-converted (convert-logged (assoc row :dimensions dimensions-json))))))))))

(deftest dimension-mappings-that-cannot-be-read-are-logged-test
  (testing "a row whose `dimension_mappings` cannot be read gets no curated list, and a log line names its Card id"
    (do-with-stored-venues-list!
     (fn [row _reachable]
       (doseq [[description mappings-json] [["not JSON" "{oops"]
                                            ["a JSON number" "5"]]]
         (testing description
           (is (= not-converted (convert-logged (assoc row :dimension_mappings mappings-json))))))))))

(deftest query-that-cannot-be-read-is-logged-test
  (testing "a row whose `dataset_query` cannot be read gets no curated list, and a log line names its Card id"
    (do-with-stored-venues-list!
     (fn [row _reachable]
       (doseq [[description query-json] [["not JSON" "{oops"]
                                         ;; The stored JSON that the migration reads, written by hand: no release
                                         ;; writes stages that are not a list.
                                         ["stages that are not a list"
                                          (json/encode {:lib/type "mbql/query", :database (mt/id), :stages 5})]]]
         (testing description
           (is (= not-converted (convert-logged (assoc row :dataset_query query-json))))))))))

(deftest values-the-conversion-takes-or-cannot-take-test
  (do-with-stored-venues-list!
   (fn [row {:keys [dimensions dimension-mappings]}]
     (let [ids (mapv :id dimensions)]
       (testing "a row whose conversion throws gets no curated list, and a log line names its Card id"
         (is (= not-converted (convert-logged (assoc row :dimensions (json/encode (assoc-in (vec dimensions)
                                                                                            [0 :default-temporal-unit]
                                                                                            5)))))))
       (testing "a value that the conversion does not read does not stop it"
         (let [unread-status                             (json/encode (assoc-in (vec dimensions) [0 :status] 5))
               {:keys [curated], logged? :logs-card-id?} (convert-logged (assoc row :dimensions unread-status))]
           (is (= ids (mapv :id curated)))
           (is (not logged?))))
       (let [first-entry #(m/find-first (comp #{(:dimension-id (first dimension-mappings))} :id) %)
             with-tag    (fn [tag]
                           (:curated (convert-logged (assoc row :dimension_mappings
                                                            (json/encode (assoc-in (vec dimension-mappings)
                                                                                   [0 :target 0]
                                                                                   tag))))))]
         (testing "control: a mapping target that is a field reference gets its column"
           (is (not (orphaned? (first-entry (with-tag "field"))))))
         (doseq [[description tag] [["a mapping target with no tag" nil]
                                    ["a mapping target that is not a field reference" "expression"]]]
           (testing (str description " orphans its dimension")
             (let [curated (with-tag tag)]
               (is (= ids (mapv :id curated)))
               (is (orphaned? (first-entry curated)))))))))))

(deftest values-a-curated-entry-cannot-hold-are-left-out-test
  (testing "a stored name, display name or description that a curated entry cannot hold is left out, so the list is
            valid; a name falls back to the column"
    (do-with-stored-venues-list!
     (fn [row {:keys [dimensions]}]
       (let [convert (fn [changes]
                       (let [stored (update (vec dimensions) 0 #(merge (dissoc % :display-name :description) changes))]
                         (:curated (convert-logged (assoc row :dimensions (json/encode stored))))))
             valid?  #(nil? (mr/explain ::lib-metric.schema/curated-dimensions (keywordize-units %)))]
         (testing "control: values of the right types are kept"
           (is (=? [{:name (:name (first dimensions)), :display-name "Shown", :description "Said"}]
                   (take 1 (convert {:display-name "Shown", :description "Said"})))))
         (doseq [[description changes] [["a number as display name" {:display-name 5}]
                                        ["a blank display name" {:display-name "  "}]
                                        ["an object as description" {:description {:a 1}}]]]
           (testing description
             (let [curated (convert changes)]
               (is (valid? curated))
               (is (not-any? #(contains? (first curated) %) [:display-name :description])))))
         (testing "a number as name"
           (let [[entry :as curated] (convert {:name 5})]
             (is (valid? curated))
             (is (= (:column entry) (:name entry))))))))))

(deftest source-card-with-result-metadata-that-cannot-be-read-test
  (testing "a Metric on a Card whose `result_metadata` is not an array of columns is keyed by names, and a log line
            names the Card when the value is not JSON"
    (do-with-metric-on-card
     {:type :model, :dataset_query (let [mp (metadata-provider)]
                                     (lib/query mp (table mp :venues)))}
     (fn [card-id model-id]
       (let [{:keys [dimensions]} (store-reachable-list! card-id)]
         (doseq [[description metadata-json logged?] [["not JSON" "[{oops" true]
                                                      ["a JSON number" "5" false]]]
           (testing description
             (update-row! model-id {:result_metadata metadata-json})
             (mt/with-log-messages-for-level [messages [metabase.app-db.custom-migrations.curated-dimensions :warn]]
               (let [curated (migration-conversion card-id)]
                 (is (= (mapv :id dimensions) (mapv :id curated)))
                 (is (not-any? orphaned? curated))
                 (is (= logged? (logs-card-id? (messages) model-id))))))))))))

(deftest migrate-up!-rows-it-cannot-convert-test
  (testing "a row that the migration cannot convert keeps SQL NULL, not the JSON `null`, and the other rows of its batch
            are converted"
    (let [mp     (metadata-provider)
          metric (metric-on mp (table mp :venues))]
      (mt/with-temp [:model/Card {good-id :id} metric
                     :model/Card {bad-id :id}  metric]
        (let [{:keys [dimensions]} (store-reachable-list! good-id)]
          (store-reachable-list! bad-id)
          (update-row! bad-id {:dimensions "not JSON"})
          (mt/with-log-messages-for-level [messages [metabase.app-db.custom-migrations.curated-dimensions :warn]]
            (curated-dimensions/migrate-up!)
            (is (logs-card-id? (messages) bad-id)))
          (is (nil? (:curated_dimensions (raw-row bad-id))))
          (is (= (mapv :id dimensions) (mapv :id (stored-curated-dimensions good-id)))))))))

(deftest migrate-up!-field-id-above-integer-range-test
  (testing "a mapping target whose Field id is above the INTEGER range does not stop the upgrade, and the other row of
            its batch is converted"
    (let [mp     (metadata-provider)
          metric (metric-on mp (table mp :venues))]
      (mt/with-temp [:model/Card {good-id :id} metric
                     :model/Card {bad-id :id}  metric]
        (let [{:keys [dimensions dimension-mappings]} (reachable-list good-id)
              migrate-with-field-id! (fn [field-id]
                                       (store-old-list! good-id dimensions dimension-mappings 24)
                                       (store-old-list! bad-id
                                                        dimensions
                                                        (assoc-in (vec dimension-mappings) [0 :target 2] field-id)
                                                        24)
                                       (try
                                         (curated-dimensions/migrate-up!)
                                         :returned
                                         (catch Exception e
                                           (ex-message e))))]
          (testing "control: the largest INTEGER"
            (is (= :returned (migrate-with-field-id! Integer/MAX_VALUE)))
            (is (= (mapv :id dimensions) (mapv :id (stored-curated-dimensions good-id)))))
          (testing "one above the largest INTEGER"
            (is (= :returned (migrate-with-field-id! (inc (long Integer/MAX_VALUE)))))
            (is (= (mapv :id dimensions) (mapv :id (stored-curated-dimensions good-id))))))))))

(deftest column-of-another-table-is-orphaned-test
  (testing "a dimension with no mapping, or whose target is not a column of the metric's query, is orphaned, also when
            a column of the query has its name; the Lib conversion orphans it too"
    (let [mp (metadata-provider)]
      (mt/with-temp [:model/Card {card-id :id} (metric-on mp (table mp :orders))]
        (let [dimension (fn [dimension-name]
                          {:id (str (random-uuid)), :name dimension-name, :display-name dimension-name
                           :status :status/active})
              mapping   (fn [{:keys [id]} table-kw field-id opts]
                          {:type         :table
                           :table-id     (mt/id table-kw)
                           :dimension-id id
                           :target       [:field (assoc opts :lib/uuid (str (random-uuid))) field-id]})
              gone      (dimension "TOTAL")
              unmapped  (dimension "SUBTOTAL")
              people    (dimension "NAME")
              products  (dimension "ID")
              other-fk  (dimension "CATEGORY")
              actual    (check-parity! card-id
                                       {:extra-dimensions [gone unmapped people products other-fk]
                                        :extra-mappings   [(mapping gone :orders Integer/MAX_VALUE {})
                                                           (mapping people :people (mt/id :people :name) {})
                                                           (mapping products :products (mt/id :products :id) {})
                                                           (mapping other-fk :products (mt/id :products :category)
                                                                    {:source-field (mt/id :reviews :product_id)})]})]
          (is (= (mapv :id [gone unmapped people products other-fk])
                 (mapv :column (take-last 5 actual)))))))))

(deftest target-field-of-another-table-parity-test
  (testing "a dimension whose target Field is not in the table that its foreign key or join reaches is orphaned, also
            when that table has a column of the same name, as in the Lib conversion"
    (let [mp     (metadata-provider)
          orders (table mp :orders)]
      (testing "the foreign key points at another table since the list was stored"
        (mt/with-temp [:model/Card {card-id :id} (metric-on mp orders)]
          (let [{:keys [dimensions dimension-mappings]} (store-reachable-list! card-id)
                people-field? (t2/select-pks-set :model/Field :table_id (mt/id :people))
                people-ids    (into #{}
                                    (keep (fn [{[_tag _opts field-id] :target, :keys [dimension-id]}]
                                            (when (people-field? field-id) dimension-id)))
                                    dimension-mappings)]
            (is (seq people-ids))
            (mt/with-temp-vals-in-db :model/Field (mt/id :orders :user_id) {:fk_target_field_id (mt/id :products :id)}
              (let [actual (check-stored-list-parity! card-id dimensions dimension-mappings)]
                (is (every? orphaned? (filter (comp people-ids :id) actual))))))))
      (testing "a join to a table, with a Field of another table"
        (mt/with-temp [:model/Card {card-id :id} {:type          :metric
                                                  :dataset_query (lib/join (count-query mp orders)
                                                                           (table mp :products))}]
          (let [created-at {:id (str (random-uuid)), :name "CREATED_AT", :display-name "Created At"
                            :status :status/active}
                actual     (check-parity!
                            card-id
                            {:extra-dimensions [created-at]
                             :extra-mappings   [{:type         :table
                                                 :table-id     (mt/id :people)
                                                 :dimension-id (:id created-at)
                                                 :target       [:field
                                                                {:lib/uuid (str (random-uuid)), :join-alias "Products"}
                                                                (mt/id :people :created_at)]}]})]
            (is (orphaned? (peek actual)))))))))

(defn- dimension-with-target
  "A dimension named `dimension-name`, and its mapping to the field reference `target`."
  [dimension-name target]
  (let [id (str (random-uuid))]
    {:dimension {:id id, :name dimension-name, :display-name dimension-name, :status :status/active}
     :mapping   {:type :table, :dimension-id id, :target target}}))

(deftest target-field-outside-nested-or-card-join-parity-test
  (testing "a dimension whose target Field is not in the table of its join is orphaned, as in the Lib conversion, also
            when the join does not name its table itself,"
    (let [mp     (metadata-provider)
          check! (fn [card-id join-alias]
                   (let [created-at                    #(dimension-with-target
                                                         "CREATED_AT"
                                                         [:field {:lib/uuid (str (random-uuid)), :join-alias join-alias}
                                                          (mt/id % :created_at)])
                         people                        (created-at :people)
                         products                      (created-at :products)
                         dimensions                    (mapv :dimension [people products])
                         mappings                      (mapv :mapping [people products])
                         _                             (store-old-list! card-id dimensions mappings 24)
                         [people-entry products-entry] (check-stored-list-parity! card-id dimensions mappings)]
                     (testing "control: a Field of the joined table"
                       (is (= {:column "CREATED_AT", :join-alias join-alias} (column-key people-entry))))
                     (is (orphaned? products-entry))))]
      (testing "for a legacy join on a nested query of PEOPLE"
        (mt/with-temp [:model/Card {card-id :id} (metric-on mp (table mp :orders))]
          ;; The stored JSON that the migration reads, written by hand as an earlier version stored it: Lib writes
          ;; MBQL 5.
          (store-query-json! card-id (json/encode
                                      {:type     "query"
                                       :database (mt/id)
                                       :query    {:source-table (mt/id :orders)
                                                  :aggregation  [["count"]]
                                                  :joins        [{:alias        "People"
                                                                  :fields       "all"
                                                                  :source-query {:source-table (mt/id :people)}
                                                                  :condition    ["="
                                                                                 ["field" (mt/id :orders :user_id) nil]
                                                                                 ["field" (mt/id :people :id)
                                                                                  {:join-alias "People"}]]}]}}))
          (check! card-id "People")))
      (testing "for a join to a question of PEOPLE whose `result_metadata` is NULL"
        (mt/with-temp [:model/Card {question-id :id} {:type          :question
                                                      :dataset_query (lib/query mp (table mp :people))}]
          (let [mp   (metadata-provider)
                join (-> (lib/join-clause (lib.metadata/card mp question-id))
                         (lib/with-join-alias "People")
                         (lib/with-join-conditions
                          [(lib/= (lib.metadata/field mp (mt/id :orders :user_id))
                                  (lib/with-join-alias (lib.metadata/field mp (mt/id :people :id)) "People"))]))]
            (mt/with-temp [:model/Card {card-id :id} {:type          :metric
                                                      :dataset_query (lib/join (count-query mp (table mp :orders))
                                                                               join)}]
              (update-row! question-id {:result_metadata nil})
              (check! card-id "People"))))))))

(deftest unmatched-table-join-reference-parity-test
  (testing "a reference with the alias of a join to a table, which no column of the join matches, is orphaned, as in the
            Lib conversion,"
    (let [mp     (metadata-provider)
          check! (fn [card-id & targets]
                   (let [extra (mapv #(dimension-with-target "CATEGORY" %) targets)]
                     (take-last (count extra) (check-parity! card-id {:extra-dimensions (mapv :dimension extra)
                                                                      :extra-mappings   (mapv :mapping extra)}))))]
      (testing "when it reaches its column through a foreign key of another table"
        (let [base    (count-query mp (table mp :reviews))
              join    (join-on-product-id mp base (table mp :orders) "Orders")
              through (fn [fk-field-id]
                        [:field {:lib/uuid                (str (random-uuid))
                                 :source-field            fk-field-id
                                 :source-field-join-alias "Orders"}
                         (mt/id :products :category)])]
          (mt/with-temp [:model/Card {card-id :id} {:type :metric, :dataset_query (lib/join base join)}]
            (let [[control-entry unmatched-entry] (check! card-id
                                                          (through (mt/id :orders :product_id))
                                                          (through (mt/id :reviews :product_id)))]
              (testing "control: through the joined table's own foreign key"
                (is (= {:column "CATEGORY", :fk "PRODUCT_ID", :join-alias "Orders"} (column-key control-entry))))
              (is (orphaned? unmatched-entry))))))
      (testing "when it names its column by name"
        (mt/with-temp [:model/Card {card-id :id} {:type          :metric
                                                  :dataset_query (lib/join (count-query mp (table mp :orders))
                                                                           (table mp :products))}]
          (let [[control-entry unmatched-entry] (check! card-id
                                                        [:field {:lib/uuid (str (random-uuid)), :join-alias "Products"}
                                                         (mt/id :products :category)]
                                                        [:field {:lib/uuid   (str (random-uuid))
                                                                 :join-alias "Products"
                                                                 :base-type  :type/Text}
                                                         "CATEGORY"])]
            (testing "control: the same column by its Field id"
              (is (= {:column "CATEGORY", :join-alias "Products"} (column-key control-entry))))
            (is (orphaned? unmatched-entry))))))))

(deftest foreign-key-reference-is-not-keyed-by-linked-column-of-source-card-test
  (testing "on a Metric on a saved question, a dimension reached through a foreign key of the question is orphaned once
            the question no longer has the foreign key, also when the question has the linked column of the same Field,
            as in the Lib conversion"
    (let [mp       (metadata-provider)
          orders   (lib/query mp (table mp :orders))
          counted  (lib/aggregate orders (lib/count))
          category (m/find-first #(and (= "CATEGORY" (:name %)) (:fk-field-id %)) (lib/breakoutable-columns counted))]
      (do-with-metric-on-card
       {:type :question, :dataset_query orders}
       (fn [card-id question-id]
         (let [{:keys [dimensions dimension-mappings]} (store-reachable-list! card-id)
               parity! #(check-stored-list-parity! card-id dimensions dimension-mappings)
               ids     (target-dimension-ids dimension-mappings
                                             (fn [opts field-id]
                                               (and (= (mt/id :orders :product_id) (:source-field opts))
                                                    (= (mt/id :products :category) field-id))))]
           (testing "control: while the question has the foreign key, the dimension is keyed through it"
             (is (= [{:column "CATEGORY", :fk "PRODUCT_ID"}] (column-keys (parity!) ids))))
           (t2/update! :model/Card :id question-id
                       (select-keys (qp.test-util/card-with-metadata {:dataset_query (lib/breakout counted category)})
                                    [:dataset_query :result_metadata]))
           (testing "premise: the question has the linked column Product → Category"
             (is (some #(= "PRODUCTS__via__PRODUCT_ID__CATEGORY" (:lib/desired-column-alias %))
                       (result-metadata question-id))))
           (is (= (orphan-keys ids) (column-keys (parity!) ids)))))))))

(deftest inactive-field-reached-through-foreign-key-is-orphaned-test
  (testing "on a Metric on a table, a dimension reached through a foreign key whose target Field is inactive is
            orphaned, as in the Lib conversion"
    (let [mp (metadata-provider)]
      (mt/with-temp [:model/Card {card-id :id} (metric-on mp (table mp :orders))]
        (let [{:keys [dimensions dimension-mappings]} (store-reachable-list! card-id)
              parity! #(check-stored-list-parity! card-id dimensions dimension-mappings)
              ids     (target-dimension-ids dimension-mappings
                                            (fn [opts field-id]
                                              (and (= (mt/id :orders :product_id) (:source-field opts))
                                                   (= (mt/id :products :category) field-id))))]
          (testing "control: while the Field is active, the dimension is keyed through the foreign key"
            (is (= [{:column "CATEGORY", :fk "PRODUCT_ID"}] (column-keys (parity!) ids))))
          (mt/with-temp-vals-in-db :model/Field (mt/id :products :category) {:active false}
            (is (= (orphan-keys ids) (column-keys (parity!) ids)))))))))

(deftest foreign-key-renamed-in-source-card-orphans-its-columns-test
  (testing "on a Metric on a model, the dimensions reached through a foreign key of the model are orphaned once the
            model's column for the foreign key has another name than the stored references give, as in the Lib
            conversion"
    (do-with-metric-on-card
     {:type :model, :dataset_query (let [mp (metadata-provider)]
                                     (lib/query mp (table mp :orders)))}
     (fn [card-id model-id]
       (let [{:keys [dimensions dimension-mappings]} (store-reachable-list! card-id)
             parity! #(check-stored-list-parity! card-id dimensions dimension-mappings)
             ids     (target-dimension-ids dimension-mappings
                                           (fn [opts _field-id]
                                             (= (mt/id :orders :product_id) (:source-field opts))))]
         (testing "control: before the rename, each is keyed through the foreign key"
           (is (= (into #{} (map (fn [column] {:column column, :fk "PRODUCT_ID"})) (field-names :products))
                  (set (column-keys (parity!) ids)))))
         (update-result-metadata! model-id (fn [columns]
                                             (mapv #(cond-> %
                                                      (= "PRODUCT_ID" (:name %))
                                                      (assoc :name                     "PRODUCT_ID_RENAMED"
                                                             :lib/desired-column-alias "PRODUCT_ID_RENAMED"
                                                             :lib/source-column-alias  "PRODUCT_ID_RENAMED"))
                                                   columns)))
         (is (= (orphan-keys ids) (column-keys (parity!) ids))))))))

(deftest columns-through-sensitive-foreign-key-are-orphaned-test
  (testing "on a Metric on a table, the dimensions reached through a foreign key whose Field is sensitive are orphaned,
            as in the Lib conversion"
    (let [mp (metadata-provider)]
      (mt/with-temp [:model/Card {card-id :id} (metric-on mp (table mp :orders))]
        (let [{:keys [dimensions dimension-mappings]} (store-reachable-list! card-id)
              parity! #(check-stored-list-parity! card-id dimensions dimension-mappings)
              ids     (target-dimension-ids dimension-mappings
                                            (fn [opts _field-id]
                                              (= (mt/id :orders :user_id) (:source-field opts))))]
          (testing "control: while the foreign key is visible, each is keyed through it"
            (is (= (into #{} (map (fn [column] {:column column, :fk "USER_ID"})) (field-names :people))
                   (set (column-keys (parity!) ids)))))
          (mt/with-temp-vals-in-db :model/Field (mt/id :orders :user_id) {:visibility_type :sensitive}
            (is (= (orphan-keys ids) (column-keys (parity!) ids)))))))))

(deftest foreign-key-target-from-card-metadata-test
  (testing "on a Metric on a model whose metadata points a foreign key at another table than the foreign key's Field
            does, the columns of the table that the model's metadata gives are keyed through the foreign key, as in the
            Lib conversion"
    (let [mp (metadata-provider)]
      (mt/with-temp [:model/Card {model-id :id} (qp.test-util/card-with-metadata
                                                 {:type          :model
                                                  :dataset_query (lib/native-query
                                                                  mp "SELECT ID, PRODUCT_ID, TOTAL FROM ORDERS")})]
        (let [field-ids {"ID"         (mt/id :orders :id)
                         "PRODUCT_ID" (mt/id :orders :product_id)
                         "TOTAL"      (mt/id :orders :total)}]
          (update-result-metadata! model-id (fn [columns]
                                              (mapv (fn [{column-name :name, :as column}]
                                                      (cond-> (assoc column :id (field-ids column-name))
                                                        (= "PRODUCT_ID" column-name)
                                                        (assoc :semantic_type      "type/FK"
                                                               :fk_target_field_id (mt/id :people :id))))
                                                    columns))))
        (testing "premise: the foreign key's Field points at PRODUCTS"
          (is (= (mt/id :products :id)
                 (t2/select-one-fn :fk_target_field_id :model/Field :id (mt/id :orders :product_id)))))
        (let [mp (metadata-provider)]
          (mt/with-temp [:model/Card {card-id :id} (metric-on mp (lib.metadata/card mp model-id))]
            (let [actual (check-parity! card-id)]
              (is (= (into #{} (map (fn [column] {:column column, :fk "PRODUCT_ID"})) (field-names :people))
                     (set (map column-key (filter :fk actual))))))))))))

(deftest columns-of-joined-model-are-keyed-by-their-aliases-test
  (testing "on a Metric joined to a model that has a join of its own, a column of the model's join is keyed by its alias
            in the model, as in the Lib conversion"
    (let [mp (metadata-provider)]
      (mt/with-temp [:model/Card {model-id :id} (qp.test-util/card-with-metadata
                                                 {:type          :model
                                                  :dataset_query (lib/join (lib/query mp (table mp :orders))
                                                                           (table mp :products))})]
        (let [mp   (metadata-provider)
              base (count-query mp (table mp :reviews))
              join (join-on-product-id mp base (lib.metadata/card mp model-id) "Model")]
          (mt/with-temp [:model/Card {card-id :id} {:type :metric, :dataset_query (lib/join base join)}]
            (let [{:keys [dimensions dimension-mappings]} (store-reachable-list! card-id)
                  products-field-ids (t2/select-pks-set :model/Field :table_id (mt/id :products))
                  ids                (target-dimension-ids dimension-mappings
                                                           (fn [opts field-id]
                                                             (and (= "Model" (:join-alias opts))
                                                                  (products-field-ids field-id))))]
              (is (= (into #{} (map (fn [column] {:column (str "Products__" column), :join-alias "Model"}))
                           (field-names :products))
                     (set (column-keys (check-stored-list-parity! card-id dimensions dimension-mappings) ids)))))))))))

(deftest inactive-field-of-joined-table-is-orphaned-test
  (testing "on a Metric with a join to a table, a dimension on a column of the join whose Field is inactive is orphaned,
            as in the Lib conversion"
    (let [mp (metadata-provider)]
      (mt/with-temp [:model/Card {card-id :id} {:type          :metric
                                                :dataset_query (lib/join (count-query mp (table mp :orders))
                                                                         (table mp :products))}]
        (let [{:keys [dimensions dimension-mappings]} (store-reachable-list! card-id)
              parity! #(check-stored-list-parity! card-id dimensions dimension-mappings)
              ids     (target-dimension-ids dimension-mappings
                                            (fn [opts field-id]
                                              (and (= "Products" (:join-alias opts))
                                                   (= (mt/id :products :category) field-id))))]
          (testing "control: while the Field is active, the dimension is keyed by the join"
            (is (= [{:column "CATEGORY", :join-alias "Products"}] (column-keys (parity!) ids))))
          (mt/with-temp-vals-in-db :model/Field (mt/id :products :category) {:active false}
            (is (= (orphan-keys ids) (column-keys (parity!) ids)))))))))

(defn- count-by-total-in-bins
  "A query that counts the rows of ORDERS by TOTAL in `num-bins` bins."
  [num-bins]
  (let [mp      (metadata-provider)
        counted (count-query mp (table mp :orders))
        total   (m/find-first #(= "TOTAL" (:name %)) (lib/breakoutable-columns counted))]
    (lib/breakout counted (lib/with-binning total {:strategy :num-bins, :num-bins num-bins}))))

(defn- total-dimension-ids
  "The ids of the dimensions whose mapping in `mappings` targets ORDERS.TOTAL directly."
  [mappings]
  (target-dimension-ids mappings (fn [opts field-id]
                                   (and (= (mt/id :orders :total) field-id)
                                        (not (:source-field opts))))))

(deftest binning-changed-in-source-card-orphans-dimension-test
  (testing "on a Metric on a saved question, a dimension on a binned column of the question is orphaned once the
            question bins the column differently, as in the Lib conversion"
    (do-with-metric-on-card
     {:type :question, :dataset_query (count-by-total-in-bins 10)}
     (fn [card-id question-id]
       (let [{:keys [dimensions dimension-mappings]} (store-reachable-list! card-id)
             parity! #(check-stored-list-parity! card-id dimensions dimension-mappings)
             ids     (total-dimension-ids dimension-mappings)]
         (testing "control: while the question bins it the same way, the dimension is keyed by the column"
           (is (= [{:column "TOTAL"}] (column-keys (parity!) ids))))
         (t2/update! :model/Card :id question-id
                     (select-keys (qp.test-util/card-with-metadata {:dataset_query (count-by-total-in-bins 50)})
                                  [:dataset_query :result_metadata]))
         (is (= (orphan-keys ids) (column-keys (parity!) ids))))))))

(deftest column-without-recorded-binning-keeps-dimension-test
  (testing "on a Metric on a saved question that bins a column, the column keeps its dimension when the question's
            metadata records no `lib/binning`, as in the Lib conversion"
    (do-with-metric-on-card
     {:type :question, :dataset_query (count-by-total-in-bins 10)}
     (fn [card-id question-id]
       (let [{:keys [dimensions dimension-mappings]} (store-reachable-list! card-id)
             ids                                     (total-dimension-ids dimension-mappings)]
         (update-result-metadata! question-id #(mapv (fn [column] (dissoc column :lib/binning)) %))
         (testing "premise: no column of the question records `lib/binning`"
           (is (not-any? #(contains? % :lib/binning) (result-metadata question-id))))
         (is (= [{:column "TOTAL"}]
                (column-keys (check-stored-list-parity! card-id dimensions dimension-mappings) ids))))))))

(deftest blank-query-keeps-join-alias-of-foreign-key-in-join-test
  (testing "on a Metric whose query is blank, a dimension reached through a foreign key of a joined table keeps the
            join's alias, as in the Lib conversion"
    (let [mp   (metadata-provider)
          base (count-query mp (table mp :reviews))]
      (mt/with-temp [:model/Card {card-id :id} {:type          :metric
                                                :dataset_query (lib/join base (join-on-product-id
                                                                               mp base (table mp :orders) "Orders"))}]
        (let [{:keys [dimension-mappings]} (reachable-list card-id)
              ids    (target-dimension-ids dimension-mappings
                                           (fn [opts _field-id]
                                             (= "Orders" (:source-field-join-alias opts))))
              actual (check-parity! card-id {:query-json "{}"})]
          (testing "premise: the columns of PRODUCTS and of PEOPLE are reached through the join's foreign keys"
            (is (= (+ (count (field-names :products)) (count (field-names :people)))
                   (count ids))))
          (is (= #{"Orders"} (set (map :join-alias (column-keys actual ids))))))))))

(deftest blank-query-names-gone-foreign-key-by-its-id-test
  (testing "on a Metric whose query is blank, a dimension reached through a foreign key whose Field is gone names the
            foreign key by its Field id, as in the Lib conversion"
    (let [mp (metadata-provider)]
      (mt/with-temp [:model/Card {card-id :id} (metric-on mp (table mp :orders))]
        (let [gone-fk-id Integer/MAX_VALUE
              dimension  {:id (str (random-uuid)), :name "GONE_FK", :display-name "Gone FK"}
              mapping    {:type         :table
                          :dimension-id (:id dimension)
                          :target       [:field {:lib/uuid (str (random-uuid)), :source-field gone-fk-id}
                                         (mt/id :people :name)]}
              actual     (check-parity! card-id {:extra-dimensions [dimension]
                                                 :extra-mappings   [mapping]
                                                 :query-json       "{}"})]
          (is (= {:column "NAME", :fk (str "field-" gone-fk-id)} (column-key (peek actual)))))))))

(def ^:private with-breakout-default #'curated-dimensions/with-breakout-default)

(def ^:private dimension-1 "550e8400-e29b-41d4-a716-446655440001")
(def ^:private dimension-2 "550e8400-e29b-41d4-a716-446655440002")

(defn- stages-with-breakouts [& breakouts]
  [{:source-table 1, :joins [], :breakout (vec breakouts)}])

(deftest ^:parallel breakout-default-test
  (let [mappings   [{:dimension-id dimension-1, :target ["field" {:lib/uuid "a", :base-type "type/Text"} 10]}
                    {:dimension-id dimension-2, :target ["field" {:lib/uuid "b"} 11]}]
        dimensions [{:id dimension-1, :name "col1"}
                    {:id dimension-2, :name "col2"}]
        category   ["field" {:lib/uuid "c"} 10]
        created-at ["field" {:lib/uuid "d", :temporal-unit "day"} 11]]
    (testing "marks the dimension of an unbucketed breakout as the only default"
      (is (= [{:id dimension-1, :name "col1", :default true} {:id dimension-2, :name "col2"}]
             (with-breakout-default dimensions mappings (stages-with-breakouts category)))))
    (testing "marks the dimension of a bucketed breakout"
      (is (= [{:id dimension-1, :name "col1"} {:id dimension-2, :name "col2", :default true}]
             (with-breakout-default dimensions mappings (stages-with-breakouts created-at)))))
    (testing "marks the dimension of a binned breakout"
      (is (= [{:id dimension-1, :name "col1", :default true} {:id dimension-2, :name "col2"}]
             (with-breakout-default dimensions mappings
               (stages-with-breakouts ["field" {:binning {:strategy "num-bins", :num-bins 10}} 10])))))
    (testing "the first breakout with a dimension wins"
      (is (= [{:id dimension-1, :name "col1"} {:id dimension-2, :name "col2", :default true}]
             (with-breakout-default dimensions mappings (stages-with-breakouts ["field" {} 99] created-at category)))))
    (testing "the breakouts of the last stage count"
      (is (= [{:id dimension-1, :name "col1"} {:id dimension-2, :name "col2", :default true}]
             (with-breakout-default dimensions mappings [{:source-table 1, :joins [], :breakout [category]}
                                                         {:joins [], :breakout [created-at]}]))))
    (testing "no change"
      (testing "with no breakout"
        (is (= dimensions (with-breakout-default dimensions mappings (stages-with-breakouts)))))
      (testing "when no breakout has a dimension"
        (is (= dimensions (with-breakout-default dimensions mappings (stages-with-breakouts ["field" {} 99])))))
      (testing "with no mappings"
        (is (= dimensions (with-breakout-default dimensions [] (stages-with-breakouts category)))))
      (testing "when a dimension is already the default"
        (let [marked (assoc-in dimensions [1 :default] true)]
          (is (= marked (with-breakout-default marked mappings (stages-with-breakouts category)))))))
    (testing "a breakout in the legacy order with the `lib/transformation-added-base-type` flag"
      (is (= [{:id dimension-1, :name "col1"} {:id dimension-2, :name "col2", :default true}]
             (with-breakout-default dimensions mappings
               (stages-with-breakouts ["field" 11 {:temporal-unit "month"
                                                   :lib/transformation-added-base-type true}])))))
    (testing "a breakout through a foreign key"
      (let [mappings [{:dimension-id dimension-1, :target ["field" {:lib/uuid "a", :source-field 5} 10]}]]
        (is (= [{:id dimension-1, :name "col1", :default true} {:id dimension-2, :name "col2"}]
               (with-breakout-default dimensions mappings (stages-with-breakouts ["field" 10 {:source-field 5}]))))))))

(deftest ^:parallel breakout-default-temporal-unit-test
  (let [mappings  [{:dimension-id dimension-1, :target ["field" {:lib/uuid "a"} 11]}]
        bucket-by (fn [dimension unit]
                    (first (with-breakout-default [dimension] mappings
                             (stages-with-breakouts ["field" (cond-> {} unit (assoc :temporal-unit (name unit))) 11]))))
        datetime  {:id dimension-1, :name "col1", :effective-type "type/DateTime"}
        date      {:id dimension-1, :name "col1", :effective-type "type/Date"}]
    (testing "the breakout's unit becomes the default temporal unit"
      (doseq [unit [:year :quarter :month :week :day :hour :minute :day-of-week]]
        (is (= (assoc datetime :default true, :default-temporal-unit (name unit)) (bucket-by datetime unit))))
      (doseq [unit [:year :quarter :month :week :day]]
        (is (= (assoc date :default true, :default-temporal-unit (name unit)) (bucket-by date unit)))))
    (testing "an unbucketed breakout sets no unit"
      (is (= (assoc datetime :default true) (bucket-by datetime nil))))
    (testing "a unit that the dimension's picker would not offer is dropped"
      (testing "hidden from the picker"
        (is (= (assoc datetime :default true) (bucket-by datetime :millisecond))))
      (testing "of another temporal type"
        (is (= (assoc date :default true) (bucket-by date :hour))))
      (testing "for a column that is not temporal"
        (let [text {:id dimension-1, :name "col1", :effective-type "type/Text"}]
          (is (= (assoc text :default true) (bucket-by text :year))))))))

(deftest ^:parallel table-prefixed-display-name-test
  (is (= [{:id "1", :display-name "Total", :group {:id "a", :type "main", :display-name "Orders"}}
          {:id "2", :display-name "Product - Category", :group {:id "b", :type "connection", :display-name "Product"}}
          {:id "3", :name "TITLE", :display-name "Product - TITLE"
           :group {:id "b", :type "connection", :display-name "Product"}}]
         (#'curated-dimensions/upgraded-24-dimensions
          [{:id "1", :display-name "Total", :group {:id "a", :type "main", :display-name "Orders"}}
           {:id "2", :display-name "Category", :group {:id "b", :type "connection", :display-name "Product"}}
           {:id "3", :name "TITLE", :group {:id "b", :type "connection", :display-name "Product"}}]
          []
          (stages-with-breakouts)))))

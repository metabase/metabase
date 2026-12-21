(ns metabase.lib-metric.dimension.jvm-test
  (:require
   [clojure.set :as set]
   [clojure.test :refer :all]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib-metric.core :as lib-metric]
   [metabase.lib-metric.dimension.jvm :as dimension.jvm]
   [metabase.lib-metric.metadata.jvm :as lib-metric.metadata.jvm]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.metadata.protocols :as lib.metadata.protocols]
   [metabase.metrics.test-util :as metrics.tu]
   [metabase.test :as mt]
   [metabase.test.util.dynamic-redefs :as dynamic-redefs]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

;;; ---------------------------------------- enrich-columns-with-has-field-values ----------------------------------------

(deftest enrich-columns-with-has-field-values-test
  (testing "enriches columns that have field IDs with :has-field-values"
    (let [mp       (mt/metadata-provider)
          table    (lib.metadata/table mp (mt/id :venues))
          query    (lib/query mp table)
          columns  (lib/visible-columns query)
          enriched (dimension.jvm/enrich-columns-with-has-field-values columns)]
      (is (= (count columns) (count enriched))
          "should return same number of columns")
      (testing "columns with field IDs should have :has-field-values"
        (doseq [col enriched
                :when (pos-int? (:id col))]
          (is (contains? col :has-field-values)
              (str "column " (:name col) " should have :has-field-values"))
          (is (#{:list :search :none} (:has-field-values col))
              (str "column " (:name col) " should have a valid :has-field-values value"))))))
  (testing "returns empty collection unchanged"
    (is (= [] (dimension.jvm/enrich-columns-with-has-field-values [])))))

;;; ---------------------------------------- compute-dimension-pairs ----------------------------------------

(deftest compute-dimension-pairs-test
  (testing "computes dimension pairs from a metric query"
    (let [mp     (lib-metric.metadata.jvm/metadata-provider)
          table  (lib.metadata/table (mt/metadata-provider) (mt/id :venues))
          query  (-> (lib/query (mt/metadata-provider) table)
                     (lib/aggregate (lib/count)))
          pairs  (dimension.jvm/compute-dimension-pairs mp "owner" query)]
      (is (seq pairs) "should produce at least one dimension pair")
      (testing "each pair has :dimension and :mapping"
        (doseq [pair pairs]
          (is (contains? pair :dimension))
          (is (contains? pair :mapping))))
      (testing "dimensions have :has-field-values populated"
        (let [dims-with-hfv (filter #(get-in % [:dimension :has-field-values]) pairs)]
          (is (seq dims-with-hfv)
              "at least some dimensions should have :has-field-values")
          (doseq [pair dims-with-hfv]
            (is (#{:list :search :none} (get-in pair [:dimension :has-field-values]))
                (str "dimension " (get-in pair [:dimension :name])
                     " should have a valid :has-field-values value"))))))))

(deftest compute-dimension-pairs-native-sql-source-card-test
  (testing "source-card metrics built on native-SQL models resolve dimensions (UXW-3491)"
    ;; Native-SQL model cards have `:table_id nil` (there's no underlying table), so the
    ;; dimension-sync path must fall back to the card's `:database_id` to find a usable
    ;; db-specific MetadataProvider. Prior to the fix, compute-dimension-pairs returned
    ;; zero pairs for this shape because the metric-context provider can't resolve
    ;; `:metadata/card` requests.
    (mt/with-temp [:model/Card model {:type            :model
                                      :dataset_query   (mt/native-query
                                                        {:query "SELECT ID, NAME, CATEGORY_ID FROM VENUES"})
                                      :database_id     (mt/id)
                                      :result_metadata [{:name         "ID"
                                                         :display_name "ID"
                                                         :base_type    :type/BigInteger}
                                                        {:name         "NAME"
                                                         :display_name "Name"
                                                         :base_type    :type/Text}
                                                        {:name         "CATEGORY_ID"
                                                         :display_name "Category ID"
                                                         :base_type    :type/Integer}]}]
      (is (nil? (:table_id model))
          "sanity check: native-SQL model should have no :table_id")
      (let [mp        (lib-metric.metadata.jvm/metadata-provider)
            db-mp     (mt/metadata-provider)
            card-meta (lib.metadata/card db-mp (:id model))
            query     (-> (lib/query db-mp card-meta)
                          (lib/aggregate (lib/count)))
            pairs     (dimension.jvm/compute-dimension-pairs mp "owner" query)]
        (is (seq pairs)
            "should resolve dimensions from the card's result_metadata")
        (is (= #{"ID" "NAME" "CATEGORY_ID"}
               (into #{} (map #(get-in % [:dimension :name])) pairs))
            "dimension names should match the card's result_metadata columns")))))

(deftest compute-dimension-pairs-has-field-values-for-category-columns-test
  (testing "CATEGORY_ID dimension has :has-field-values populated"
    (let [mp     (lib-metric.metadata.jvm/metadata-provider)
          table  (lib.metadata/table (mt/metadata-provider) (mt/id :venues))
          query  (-> (lib/query (mt/metadata-provider) table)
                     (lib/aggregate (lib/count)))
          pairs  (dimension.jvm/compute-dimension-pairs mp "owner" query)
          cat-dim (first (filter #(= "CATEGORY_ID" (get-in % [:dimension :name])) pairs))]
      (is (some? cat-dim) "CATEGORY_ID dimension should exist")
      (is (some? (get-in cat-dim [:dimension :has-field-values]))
          "CATEGORY_ID should have :has-field-values"))))

(defn- self-joined-venues-query
  "An MBQL 5 query joining Venues to itself, so every Venues field is visible twice."
  []
  (let [mp        (mt/metadata-provider)
        venues    (lib.metadata/table mp (mt/id :venues))
        venues-id (lib.metadata/field mp (mt/id :venues :id))]
    (-> (lib/query mp venues)
        (lib/join (lib/join-clause venues
                                   [(lib/= venues-id
                                           (lib/with-join-alias venues-id "V2"))])))))

(deftest compute-dimension-pairs-self-joined-source-card-distinct-ids-test
  (testing "a model that joins the same table twice gets a distinct dimension id per column"
    ;; `dimension-id` derives the id from `[owner-key (field-ref->key target)]`, and `field-id-ref`
    ;; rewrites a source-card column's name-based ref to use the column's integer field id. A model
    ;; that self-joins a table surfaces each underlying field twice, and both copies carry the *same*
    ;; field id — the join alias that told them apart lives inside the model, not in the outer query's
    ;; refs. So both targets reduce to the same key and both dimensions get the same id.
    ;;
    ;; The visible symptom is that editing one dimension edits its twin: resolution is by id
    ;; (`dimensions-for-table`, `lib-metric.dimension/dimension`), so renaming PRICE also rewrites the
    ;; other columns to their second-copy values.
    (mt/with-temp [:model/Card model {:type          :model
                                      :dataset_query (self-joined-venues-query)}]
      (let [mp        (lib-metric.metadata.jvm/metadata-provider)
            db-mp     (mt/metadata-provider)
            card-meta (lib.metadata/card db-mp (:id model))
            query     (-> (lib/query db-mp card-meta)
                          (lib/aggregate (lib/count)))
            pairs     (dimension.jvm/compute-dimension-pairs mp "owner" query)
            field-ids (keep #(get-in % [:dimension :sources 0 :field-id]) pairs)]
        (testing "precondition: the self-join surfaces at least one field id twice"
          (is (seq (for [[field-id n] (frequencies field-ids)
                         :when       (> n 1)]
                     field-id))
              "the model's self-join should put two columns with the same field id in the dimension set"))
        (is (= (count pairs)
               (count (into #{} (map #(get-in % [:dimension :id])) pairs)))
            "every dimension should have its own id")))))

(deftest compute-dimension-pairs-without-implicitly-joinable-columns-test
  (testing "with :include-implicitly-joinable? false, only the columns reachable through a foreign key are left out"
    (let [mp        (lib-metric.metadata.jvm/metadata-provider)
          db-mp     (mt/metadata-provider)
          orders    (lib.metadata/table db-mp (mt/id :orders))
          products  (lib.metadata/table db-mp (mt/id :products))
          query     (-> (lib/query db-mp orders)
                        (lib/join (lib/join-clause products
                                                   [(lib/= (lib.metadata/field db-mp (mt/id :orders :product_id))
                                                           (lib.metadata/field db-mp (mt/id :products :id)))]))
                        (lib/aggregate (lib/count)))
          all-pairs (dimension.jvm/compute-dimension-pairs mp "owner" query)
          pairs     (dimension.jvm/compute-dimension-pairs mp "owner" query {:include-implicitly-joinable? false})
          implicit? #(= :source/implicitly-joinable (get-in % [:dimension :lib/source]))
          ;; A mapping target is a field ref with a random `:lib/uuid`, so compare the dimensions, whose ids are
          ;; derived from the targets.
          dimensions #(mapv :dimension %)]
      (testing "precondition: the query reaches columns through a foreign key"
        (is (some implicit? all-pairs)))
      (is (= (dimensions (remove implicit? all-pairs))
             (dimensions pairs)))
      (testing "the columns of the join in the query are kept"
        (is (some #(= :source/joins (get-in % [:dimension :lib/source])) pairs))))))

(deftest has-field-values-by-field-id-test
  (testing "each Field gets the value that Lib infers from the whole Field"
    ;; A text column read as a date: its effective type decides that its values cannot be searched.
    (mt/with-temp [:model/Field {coerced-id :id} {:table_id          (mt/id :orders)
                                                  :name              "COERCED"
                                                  :base_type         :type/Text
                                                  :effective_type    :type/DateTime
                                                  :coercion_strategy :Coercion/ISO8601->DateTime}]
      (let [fields (t2/select :model/Field :table_id [:in [(mt/id :orders) (mt/id :products) (mt/id :people)]])
            found  (#'dimension.jvm/has-field-values-by-field-id (into #{} (map :id) fields))]
        (testing "premise: some of the Fields store a `has_field_values`, and some store none"
          (is (some (comp some? :has_field_values) fields))
          (is (some (comp nil? :has_field_values) fields)))
        (testing "premise: the coerced Field stores no `has_field_values`, and its two types differ"
          (is (=? [{:has_field_values nil, :base_type :type/Text, :effective_type :type/DateTime}]
                  (filter #(= coerced-id (:id %)) fields))))
        (is (= (into {}
                     (map (juxt :id #(lib/infer-has-field-values (lib-be/instance->metadata % :metadata/column))))
                     fields)
               found))
        (is (= :none (get found coerced-id)))))))

(deftest ^:parallel dimension-id-test
  (testing "the id of a dimension is the UUID of the text of `[owner-key column-name key]`, where the key is the
            target without the options that say nothing about the column"
    (let [seeded-id (fn [owner-key column-name column-key]
                      (str (java.util.UUID/nameUUIDFromBytes
                            (.getBytes (pr-str [owner-key column-name column-key]) "UTF-8"))))]
      (doseq [owner-key           ["Hn6RGeBaZ9ZPIDKK7ZWAy" nil "an \"owner\" key"]
              column-name         ["CREATED_AT" "a \"quoted\" name" "ÅÄÖ"]
              [target column-key] [[[:field {:lib/uuid "00000000-0000-4000-8000-000000000000"} 12]
                                    [:field {} 12]]
                                   [[:field {:lib/uuid       "00000000-0000-4000-8000-000000000000"
                                             :base-type      :type/Text
                                             :effective-type :type/Text
                                             :source-field   7
                                             :join-alias     "P"}
                                     12]
                                    [:field {:source-field 7, :join-alias "P"} 12]]]]
        (is (= (seeded-id owner-key column-name column-key)
               (#'dimension.jvm/dimension-id owner-key column-name target)))))))

(defn- without-reference-ids
  "`pairs` without the random `:lib/uuid` of each mapping target."
  [pairs]
  (mapv #(update-in % [:mapping :target 1] dissoc :lib/uuid) pairs))

(defn- reference-ids
  "The `:lib/uuid` of the mapping target of each of `pairs`."
  [pairs]
  (into #{} (map #(get-in % [:mapping :target 1 :lib/uuid])) pairs))

(deftest compute-dimension-pairs-shares-the-columns-of-a-table-test
  (let [db-mp        (mt/metadata-provider)
        orders       (lib.metadata/table db-mp (mt/id :orders))
        field        #(lib.metadata/field db-mp (mt/id :orders %))
        count-query  (-> (lib/query db-mp orders) (lib/aggregate (lib/count)))
        other-query  (-> (lib/query db-mp orders)
                         (lib/aggregate (lib/sum (field :total)))
                         (lib/filter (lib/> (field :quantity) 2))
                         (lib/breakout (field :created_at)))
        joined-query (lib/join count-query
                               (lib/join-clause (lib.metadata/table db-mp (mt/id :products))
                                                [(lib/= (field :product_id)
                                                        (lib.metadata/field db-mp (mt/id :products :id)))]))
        with-expression (lib/expression count-query "double total" (lib/* (field :total) 2))
        own-columns  {:include-implicitly-joinable? false}
        column-pairs (dynamic-redefs/original-fn #'dimension.jvm/column-pairs)
        direct       (fn [owner-key query]
                       (column-pairs (lib-metric.metadata.jvm/metadata-provider) owner-key query own-columns))
        expected     {:first  (direct "first" count-query)
                      :second (direct "second" other-query)
                      :joined (direct "first" joined-query)}
        calls        (atom 0)]
    (mt/with-dynamic-fn-redefs [dimension.jvm/column-pairs (fn [& args]
                                                             (swap! calls inc)
                                                             (apply column-pairs args))]
      (let [mp           (lib-metric.metadata.jvm/metadata-provider)
            pairs        (fn [owner-key query]
                           (dimension.jvm/compute-dimension-pairs mp owner-key query own-columns))
            first-pairs  (pairs "first" count-query)
            second-pairs (pairs "second" other-query)]
        (testing "the columns of a table are computed once for a provider, whatever the queries on it aggregate, filter
                  and break out by"
          (is (= 1 @calls)))
        (testing "each entity gets the pairs that computing them for it alone gives, with its own dimension ids"
          (is (seq first-pairs))
          (is (= (without-reference-ids (:first expected)) (without-reference-ids first-pairs)))
          (is (= (without-reference-ids (:second expected)) (without-reference-ids second-pairs)))
          (is (empty? (set/intersection (into #{} (map (comp :id :dimension)) first-pairs)
                                        (into #{} (map (comp :id :dimension)) second-pairs)))))
        (testing "each mapping target has a reference id of its own"
          (is (= (* 2 (count first-pairs))
                 (count (set/union (reference-ids first-pairs) (reference-ids second-pairs))))))
        (testing "a query with a join or an expression has columns of its own, which are computed for it"
          (reset! calls 0)
          (is (= (without-reference-ids (:joined expected))
                 (without-reference-ids (pairs "first" joined-query))))
          (pairs "second" joined-query)
          (pairs "first" with-expression)
          (is (= 3 @calls)))
        (testing "so are the columns reachable through a foreign key"
          (reset! calls 0)
          (dimension.jvm/compute-dimension-pairs mp "first" count-query)
          (dimension.jvm/compute-dimension-pairs mp "first" count-query {:column-keys #{{:column "TOTAL"}}})
          (is (= 2 @calls)))))))

(defn- orders-metric-query
  "A metric-style query on ORDERS, a table with foreign keys to PRODUCTS and PEOPLE, broken out by month."
  []
  (let [mp (mt/metadata-provider)]
    (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
        (lib/aggregate (lib/count))
        (lib/breakout (lib/with-temporal-bucket (lib.metadata/field mp (mt/id :orders :created_at)) :month)))))

(defn- mapped-field-ids
  [dimension-list]
  (into #{} (map #(nth (:target %) 2)) (:dimension-mappings dimension-list)))

(deftest default-dimensions-test
  (mt/with-temp [:model/Card {new-metric :id} {:type          :metric
                                               :database_id   (mt/id)
                                               :table_id      (mt/id :orders)
                                               :dataset_query (orders-metric-query)}
                 :model/Card {old-metric :id} {:type          :metric
                                               :database_id   (mt/id)
                                               :table_id      (mt/id :orders)
                                               :dataset_query (orders-metric-query)}]
    ;; A metric created before v64 that never stored a dimension list.
    (metrics.tu/make-old-metric! old-metric)
    (let [mp             (lib-metric.metadata.jvm/metadata-provider)
          dimension-list (fn [card-id]
                           (dimension.jvm/default-dimensions mp (metrics.tu/metric-metadata mp card-id)))]
      (doseq [[description card-id] {"a metric created in v64 or later" new-metric
                                     "a metric created before v64"      old-metric}]
        (testing description
          (let [{:keys [dimensions dimension-mappings] :as default-list} (dimension-list card-id)]
            (testing "has the columns of its own table, and none that a foreign key reaches"
              (is (= #{"main"} (into #{} (map (comp :type :group)) dimensions)))
              (is (contains? (mapped-field-ids default-list) (mt/id :orders :total)))
              (is (not (contains? (mapped-field-ids default-list) (mt/id :products :category))))
              (is (not (contains? (mapped-field-ids default-list) (mt/id :people :state)))))
            (testing "with a mapping for each dimension, all active"
              (is (= (into #{} (map :id) dimensions)
                     (into #{} (map :dimension-id) dimension-mappings)))
              (is (every? #(= :status/active (:status %)) dimensions)))
            (testing "and no default dimension, even though its query has a breakout"
              (is (not-any? :default dimensions))))))
      (testing "the ids of the dimensions are the same each time they are computed"
        (is (= (mapv :id (:dimensions (dimension-list new-metric)))
               (mapv :id (:dimensions (dimension-list new-metric)))))
        (testing "and differ between two metrics on the same columns"
          (is (empty? (filter (into #{} (map :id) (:dimensions (dimension-list new-metric)))
                              (map :id (:dimensions (dimension-list old-metric)))))))))))

(deftest default-dimensions-include-joined-columns-test
  (testing "the default dimensions of a metric include the columns of the joins in its query"
    (let [db-mp (mt/metadata-provider)
          query (-> (lib/query db-mp (lib.metadata/table db-mp (mt/id :orders)))
                    (lib/join (lib/join-clause (lib.metadata/table db-mp (mt/id :products))
                                               [(lib/= (lib.metadata/field db-mp (mt/id :orders :product_id))
                                                       (lib.metadata/field db-mp (mt/id :products :id)))]))
                    (lib/aggregate (lib/count)))]
      (mt/with-temp [:model/Card {metric-id :id} {:type          :metric
                                                  :database_id   (mt/id)
                                                  :table_id      (mt/id :orders)
                                                  :dataset_query query}]
        (let [mp           (lib-metric.metadata.jvm/metadata-provider)
              default-list (dimension.jvm/default-dimensions mp (metrics.tu/metric-metadata mp metric-id))]
          (is (contains? (mapped-field-ids default-list) (mt/id :orders :total)))
          (is (contains? (mapped-field-ids default-list) (mt/id :products :category)))
          (is (not (contains? (mapped-field-ids default-list) (mt/id :people :state)))))))))

(deftest default-dimensions-without-query-test
  (testing "a metric with no query has no default dimensions"
    (mt/with-temp [:model/Card {metric-id :id} {:type          :metric
                                                :database_id   (mt/id)
                                                :table_id      (mt/id :orders)
                                                :dataset_query (orders-metric-query)}]
      (t2/update! :model/Card :id metric-id {:dataset_query {}})
      (let [mp (lib-metric.metadata.jvm/metadata-provider)]
        (is (nil? (dimension.jvm/default-dimensions mp (metrics.tu/metric-metadata mp metric-id))))
        (is (nil? (:dimensions (metrics.tu/metric-metadata mp metric-id))))))))

;;; Column keys and curated dimensions.

(defn- join-on
  "A join of `table-kw` under `join-alias`, on the foreign key `fk-field` of `source-kw` and the primary key of the
  joined table."
  [source-kw fk-field table-kw join-alias]
  (let [mp (mt/metadata-provider)]
    (-> (lib/join-clause (lib.metadata/table mp (mt/id table-kw))
                         [(lib/= (lib.metadata/field mp (mt/id source-kw fk-field))
                                 (lib.metadata/field mp (mt/id table-kw :id)))])
        (lib/with-join-alias join-alias))))

(defn- orders-joined-to-products-query
  "A metric-style query on ORDERS with PRODUCTS joined as `P`. PEOPLE is reachable through `ORDERS.USER_ID`."
  []
  (let [mp (mt/metadata-provider)]
    (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
        (lib/join (join-on :orders :product_id :products "P"))
        (lib/aggregate (lib/count)))))

(defn- reviews-joined-to-orders-query
  "A metric-style query on REVIEWS with ORDERS joined as `O`, so that the foreign keys of ORDERS sit in a join."
  []
  (let [mp (mt/metadata-provider)]
    (-> (lib/query mp (lib.metadata/table mp (mt/id :reviews)))
        (lib/join (-> (lib/join-clause (lib.metadata/table mp (mt/id :orders))
                                       [(lib/= (lib.metadata/field mp (mt/id :reviews :product_id))
                                               (lib.metadata/field mp (mt/id :orders :product_id)))])
                      (lib/with-join-alias "O")))
        (lib/aggregate (lib/count)))))

(defn- self-joined-orders-model-query
  "The query of a model that joins ORDERS to itself as `O2` and returns the columns of both, so that the model has two
  columns for each Field of ORDERS, its foreign keys among them."
  []
  (let [mp (mt/metadata-provider)]
    (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
        (lib/join (-> (join-on :orders :id :orders "O2")
                      (lib/with-join-fields :all))))))

(deftest compute-dimension-pairs-column-keys-test
  (let [mp      (lib-metric.metadata.jvm/metadata-provider)
        key-set (fn [query]
                  (let [pairs (dimension.jvm/compute-dimension-pairs mp "owner" query)]
                    (testing "no two columns have the same column key"
                      (is (= (count pairs) (count (into #{} (map :column-key) pairs)))))
                    (into #{} (map :column-key) pairs)))]
    (testing "a query with a join, and a table reachable through a foreign key"
      (let [column-keys (key-set (orders-joined-to-products-query))]
        (testing "a column of the query's own table is named by its name"
          (is (contains? column-keys {:column "TOTAL"})))
        (testing "a column of a join by its name and the alias of the join"
          (is (contains? column-keys {:column "EAN", :join-alias "P"})))
        (testing "a column reached through a foreign key by its name and the name of the foreign key"
          (is (contains? column-keys {:column "EMAIL", :fk "USER_ID"})))
        (testing "columns that share a name are told apart"
          (is (= #{{:column "CREATED_AT"}
                   {:column "CREATED_AT", :join-alias "P"}
                   {:column "CREATED_AT", :fk "USER_ID"}}
                 (into #{} (filter #(= "CREATED_AT" (:column %))) column-keys))))))
    (testing "a foreign key that sits in a join is named with the alias of that join"
      (let [column-keys (key-set (reviews-joined-to-orders-query))]
        (is (contains? column-keys {:column "EMAIL", :fk "USER_ID", :join-alias "O"}))
        (testing "which tells its columns from those reached through the same foreign key of the query's own table"
          (is (= #{{:column "TITLE", :fk "PRODUCT_ID"}
                   {:column "TITLE", :fk "PRODUCT_ID", :join-alias "O"}}
                 (into #{} (filter #(= "TITLE" (:column %))) column-keys))))))
    (testing "a metric on a model that has two columns for one Field"
      (mt/with-temp [:model/Card model {:type          :model
                                        :dataset_query (self-joined-orders-model-query)}]
        (let [db-mp       (mt/metadata-provider)
              column-keys (key-set (-> (lib/query db-mp (lib.metadata/card db-mp (:id model)))
                                       (lib/aggregate (lib/count))))]
          (testing "names each by the alias of the column in the model"
            (is (= #{{:column "TOTAL"} {:column "O2__TOTAL"}}
                   (into #{} (filter #(#{"TOTAL" "O2__TOTAL"} (:column %))) column-keys))))
          (testing "and a column reached through one of two such foreign keys by the alias of that foreign key"
            (is (= #{{:column "EMAIL", :fk "USER_ID"} {:column "EMAIL", :fk "O2__USER_ID"}}
                   (into #{} (filter #(= "EMAIL" (:column %))) column-keys)))))))))

(deftest compute-dimension-pairs-for-chosen-column-keys-test
  (testing "with :column-keys, the pairs are those of the columns with one of these keys"
    (let [mp         (lib-metric.metadata.jvm/metadata-provider)
          query      (reviews-joined-to-orders-query)
          all-pairs  (dimension.jvm/compute-dimension-pairs mp "owner" query)
          fk-of      (fn [pair] (some-> pair :column-key :fk (vector (-> pair :column-key :join-alias))))
          comparable (fn [pairs] (mapv #(update-in % [:mapping :target] lib-metric/field-ref->key) pairs))
          keys-of    (fn [pred] (into #{} (comp (filter pred) (map :column-key)) all-pairs))]
      (testing "precondition: the query reaches columns through three foreign keys"
        (is (= #{["PRODUCT_ID" nil] ["PRODUCT_ID" "O"] ["USER_ID" "O"]}
               (into #{} (keep fk-of) all-pairs))))
      (doseq [[label column-keys] {"every own column"                      (keys-of (comp nil? fk-of))
                                   "the columns of one foreign key"        (keys-of #(= ["USER_ID" "O"] (fk-of %)))
                                   "one own column and one of two others"  (conj
                                                                            (keys-of #(= ["PRODUCT_ID" nil] (fk-of %)))
                                                                            {:column "RATING"}
                                                                            {:column "EMAIL", :fk "USER_ID", :join-alias "O"})
                                   "a key that names no column"            #{{:column "NO_SUCH_COLUMN", :fk "NO_SUCH_FK"}}
                                   "no key"                                #{}}]
        (testing label
          (testing "the pairs are those of the whole computation, without the columns of the other keys"
            (is (= (comparable (filter #(contains? column-keys (:column-key %)) all-pairs))
                   (comparable (dimension.jvm/compute-dimension-pairs mp "owner" query
                                                                      {:column-keys column-keys})))))))
      (testing "the Tables behind the other foreign keys are not read"
        (let [fields-of-tables (atom #{})
              db-mp            (mt/metadata-provider)
              query            (lib/query db-mp (-> (lib/query db-mp (lib.metadata/table db-mp (mt/id :orders)))
                                                    (lib/aggregate (lib/count))))
              original         (mt/original-fn #'lib/implicitly-joinable-columns)]
          (mt/with-dynamic-fn-redefs [lib/implicitly-joinable-columns
                                      (fn [& args]
                                        (let [columns (apply original args)]
                                          (swap! fields-of-tables into (map :table-id) columns)
                                          columns))]
            (dimension.jvm/compute-dimension-pairs mp "owner" query
                                                   {:column-keys #{{:column "EMAIL", :fk "USER_ID"}}})
            (is (= #{(mt/id :people)} @fields-of-tables))))))))

(defn- recording-metadata-provider
  "`metadata-provider`, which also adds each metadata spec that it is asked for to the atom `specs`."
  [specs metadata-provider]
  (reify
    lib.metadata.protocols/MetadataProvider
    (database [_this]
      (lib.metadata.protocols/database metadata-provider))
    (metadatas [_this metadata-spec]
      (swap! specs conj metadata-spec)
      (lib.metadata.protocols/metadatas metadata-provider metadata-spec))
    (setting [_this setting-key]
      (lib.metadata.protocols/setting metadata-provider setting-key))))

(defn- tables-read
  "The tables among `table-kws` whose table or column metadata `thunk` requests from the database metadata provider
  that dimensions are computed with. `thunk` takes a fresh lib-metric metadata provider."
  [table-kws thunk]
  (let [specs     (atom [])
        original  (mt/original-fn #'dimension.jvm/db-provider-for-query)
        field-ids (fn [table-kw] (t2/select-pks-set :model/Field :table_id (mt/id table-kw)))]
    (mt/with-dynamic-fn-redefs [dimension.jvm/db-provider-for-query
                                (fn [& args]
                                  (some->> (apply original args) (recording-metadata-provider specs)))]
      (thunk (lib-metric.metadata.jvm/metadata-provider)))
    (into #{}
          (filter (fn [table-kw]
                    (some (fn [{metadata-type :lib/type, ids :id, :keys [table-ids]}]
                            (or (contains? (set table-ids) (mt/id table-kw))
                                (and (= :metadata/table metadata-type) (contains? (set ids) (mt/id table-kw)))
                                (and (= :metadata/column metadata-type) (some (field-ids table-kw) ids))))
                          @specs)))
          table-kws)))

(deftest curated-dimension-list-reads-only-the-tables-behind-its-foreign-keys-test
  (testing "resolving a curated list reads the tables behind the foreign keys its entries name, and no other"
    (let [query        (orders-metric-query)
          metric       {:lib/type :metadata/metric, :entity-id "metricmetricmetricmet", :dataset-query query}
          tables-read' #(tables-read [:products :people] %)]
      (testing "control: with every column reachable through a foreign key, both tables are read"
        (is (= #{:products :people}
               (tables-read' #(dimension.jvm/compute-dimension-pairs % "metricmetricmetricmet" query)))))
      (testing "control: with no column reachable through a foreign key, neither is read"
        (is (= #{}
               (tables-read' #(dimension.jvm/compute-dimension-pairs % "metricmetricmetricmet" query
                                                                     {:include-implicitly-joinable? false})))))
      (testing "compute-dimension-pairs with :column-keys reads only the table behind the foreign key they name"
        (let [pairs (atom nil)]
          (is (= #{:products}
                 (tables-read' #(reset! pairs (dimension.jvm/compute-dimension-pairs
                                               % "metricmetricmetricmet" query
                                               {:column-keys #{{:column "CATEGORY", :fk "PRODUCT_ID"}
                                                               {:column "TOTAL"}}})))))
          (testing "and gives a pair to the named columns only"
            (is (= #{{:column "CATEGORY", :fk "PRODUCT_ID"} {:column "TOTAL"}}
                   (into #{} (map :column-key) @pairs))))))
      (testing "curated-dimension-list of a list that names one foreign key reads only the table behind it"
        (let [result  (atom nil)
              curated [{:id (str (random-uuid)), :name "CATEGORY", :column "CATEGORY", :fk "PRODUCT_ID"}]]
          (is (= #{:products}
                 (tables-read' #(reset! result (dimension.jvm/curated-dimension-list % metric curated)))))
          (testing "and resolves the entry"
            (is (=? {:dimensions [{:name "CATEGORY", :status :status/active}]}
                    @result))))))))

(deftest curated-dimension-list-resolves-to-the-computed-pairs-test
  (testing "the curated dimension of a column resolves to the dimension and the field reference computed for it"
    (doseq [[label query-thunk] {"a join and a foreign key"  orders-joined-to-products-query
                                 "a foreign key in a join" reviews-joined-to-orders-query}]
      (testing label
        (let [mp      (lib-metric.metadata.jvm/metadata-provider)
              query   (query-thunk)
              pairs   (dimension.jvm/compute-dimension-pairs mp "metricmetricmetricmet" query)
              curated (mapv lib-metric/pair->curated-dimension pairs)
              metric  {:lib/type :metadata/metric, :entity-id "metricmetricmetricmet", :dataset-query query}
              {:keys [dimensions dimension-mappings]} (dimension.jvm/curated-dimension-list mp metric curated)]
          (is (seq (filter :fk curated)))
          (is (= (mapv #(assoc (:dimension %) :status :status/active) pairs)
                 dimensions))
          (is (= (mapv #(-> (:mapping %)
                            (assoc :dimension-id (-> % :dimension :id))
                            (update :target lib-metric/field-ref->key))
                       pairs)
                 (mapv #(update % :target lib-metric/field-ref->key) dimension-mappings))))))))

(deftest metric-dimensions-test
  (let [mp     (lib-metric.metadata.jvm/metadata-provider)
        query  (orders-joined-to-products-query)
        metric {:lib/type :metadata/metric, :entity-id "metricmetricmetricmet", :dataset-query query}
        names  (fn [dimension-list] (mapv :name (:dimensions dimension-list)))]
    (testing "a metric with no curated dimensions has its default list, and no curated list"
      (let [dimension-list (dimension.jvm/metric-dimensions mp metric)
            ;; A mapping target is computed with a random `:lib/uuid` each time.
            comparable     (fn [a-list]
                             (update a-list :dimension-mappings
                                     (fn [mappings] (mapv #(update % :target lib-metric/field-ref->key) mappings))))]
        (is (= (comparable (dimension.jvm/default-dimensions mp metric))
               (comparable (dissoc dimension-list :curated-dimensions))))
        (is (nil? (:curated-dimensions dimension-list)))
        (is (contains? dimension-list :curated-dimensions))))
    (testing "a metric with curated dimensions has those, whatever it stores in the earlier format"
      (let [curated [{:id (str (random-uuid)), :name "EMAIL", :column "EMAIL", :fk "USER_ID"}
                     {:id (str (random-uuid)), :name "TOTAL", :column "TOTAL"}]]
        (doseq [metric [(assoc metric :curated-dimensions curated)
                        (merge metric
                               {:curated-dimensions curated}
                               (dimension.jvm/default-dimensions mp metric))]]
          (let [dimension-list (dimension.jvm/metric-dimensions mp metric)]
            (is (= ["EMAIL" "TOTAL"] (names dimension-list)))
            (is (= curated (:curated-dimensions dimension-list)))))))
    (testing "a list in the earlier format, as an export made before curated dimensions holds it, converts to the
              curated list with the same dimensions, which resolves to them"
      (let [{:keys [dimensions dimension-mappings], :as stored} (metrics.tu/every-reachable-dimension-list (:entity-id metric)
                                                                                                           query)
            curated (dimension.jvm/earlier-format-curated-dimensions mp metric dimensions dimension-mappings)]
        (is (= (mapv :id (:dimensions stored)) (mapv :id curated)))
        (is (= (names stored)
               (names (dimension.jvm/metric-dimensions mp (assoc metric :curated-dimensions curated)))))))
    (testing "a metric with no query has no default list"
      (is (nil? (dimension.jvm/metric-dimensions mp (dissoc metric :dataset-query))))
      (testing "and its curated dimensions are all orphaned"
        (is (=? {:dimensions         [{:name "TOTAL", :status :status/orphaned}]
                 :dimension-mappings []}
                (dimension.jvm/metric-dimensions
                 mp
                 (-> (dissoc metric :dataset-query)
                     (assoc :curated-dimensions [{:id (str (random-uuid)), :name "TOTAL", :column "TOTAL"}])))))))))

(deftest default-dimension-test
  (mt/with-temp [:model/Card {metric-id :id} {:type          :metric
                                              :database_id   (mt/id)
                                              :table_id      (mt/id :orders)
                                              :dataset_query (metrics.tu/count-metric-query :orders)}]
    (let [mp         (lib-metric.metadata.jvm/metadata-provider)
          calls      (atom 0)
          original   (mt/original-fn #'dimension.jvm/compute-dimension-pairs)
          default-of (fn []
                       (reset! calls 0)
                       (mt/with-dynamic-fn-redefs [dimension.jvm/compute-dimension-pairs
                                                   (fn [& args]
                                                     (swap! calls inc)
                                                     (apply original args))]
                         (dimension.jvm/default-dimension mp metric-id)))
          email-id   (str (random-uuid))
          curated    [{:id (str (random-uuid)), :name "TOTAL", :column "TOTAL"}
                      {:id email-id, :name "EMAIL", :column "EMAIL", :fk "USER_ID", :default true}]]
      (testing "a metric with no curated dimensions has no default dimension, and nothing is computed to find that"
        (is (nil? (default-of)))
        (is (zero? @calls)))
      (testing "neither has one whose curated dimensions mark none"
        (metrics.tu/store-curated-dimensions! metric-id (mapv #(dissoc % :default) curated))
        (is (nil? (default-of)))
        (is (zero? @calls)))
      (testing "the default dimension comes with its mapping"
        (metrics.tu/store-curated-dimensions! metric-id curated)
        (is (=? {:lib/type          :metadata/dimension
                 :id                email-id
                 :default           true
                 :source-type       :metric
                 :source-id         metric-id
                 :dimension-mapping {:dimension-id email-id
                                     :table-id     (mt/id :people)
                                     :target       [:field {:source-field (mt/id :orders :user_id)}
                                                    (mt/id :people :email)]}}
                (default-of))))
      (testing "a default dimension whose column is gone is none"
        (metrics.tu/store-curated-dimensions! metric-id (assoc-in curated [1 :column] "NO_SUCH_COLUMN"))
        (is (nil? (default-of)))))))

(deftest table-pairs-are-computed-for-each-provider-test
  (let [query        (metrics.tu/count-metric-query :orders)
        own-columns  {:include-implicitly-joinable? false}
        column-pairs (dynamic-redefs/original-fn #'dimension.jvm/column-pairs)
        calls        (atom 0)
        total-name   (fn [pairs]
                       (some #(when (= "TOTAL" (get-in % [:dimension :name])) (get-in % [:dimension :display-name]))
                             pairs))
        pairs        (fn [owner-key]
                       (lib-be/with-metadata-provider-cache
                         (dimension.jvm/compute-dimension-pairs (lib-metric.metadata.jvm/metadata-provider)
                                                                owner-key query own-columns)))]
    (mt/with-dynamic-fn-redefs [dimension.jvm/column-pairs (fn [& args]
                                                             (swap! calls inc)
                                                             (apply column-pairs args))]
      (testing "premise: the first provider sees the Field's display name"
        (is (= "Total" (total-name (pairs "first")))))
      (mt/with-temp-vals-in-db :model/Field (mt/id :orders :total) {:display_name "Renamed total"}
        (let [second-pairs (pairs "second")]
          (testing "a second provider computes the pairs of the table again"
            (is (= 2 @calls)))
          (testing "and sees the Field as it is when it reads it"
            (is (= "Renamed total" (total-name second-pairs)))))))))

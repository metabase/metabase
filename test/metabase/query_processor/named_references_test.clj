(ns metabase.query-processor.named-references-test
  "MBQL with named references in, Postgres SQL out. The query is the only input: these tests need no test data, no
  synced metadata and no Postgres."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.driver :as driver]
   [metabase.query-processor.named-references :as qp.named-references]
   [metabase.test.fixtures :as fixtures]))

;;; the enterprise preprocessing middleware reads the application database, for example for workspace table remappings
(use-fixtures :once (fixtures/initialize :db))

(def ^:private orders ["public" "orders"])

(def ^:private products ["public" "products"])

(defn- field
  ([base-type column-name]
   (field base-type column-name nil))
  ([base-type column-name opts]
   [:field (assoc opts :base-type base-type) column-name]))

(def ^:private products-join
  {:alias      "p"
   :stages     [{:source-table products}]
   :conditions [[:= {}
                 (field :type/Integer "product_id")
                 (field :type/Integer "id" {:join-alias "p"})]]})

(defn- compile-to-postgres
  "Compile `named-query` for Postgres, the one driver that the format targets so far."
  ([named-query]
   (compile-to-postgres named-query nil))
  ([named-query metadata]
   (qp.named-references/compile :postgres named-query metadata)))

(defn- sql
  "Compile `named-query` to Postgres SQL, as a vector of lines. `metadata` is optional barebones metadata."
  [named-query & [metadata]]
  (let [{native-query :query} (compile-to-postgres named-query metadata)]
    (testing "the placeholder column of a shim table never reaches the SQL"
      (is (not (str/includes? native-query "__columns_not_known__"))))
    (str/split-lines (driver/prettify-native-form :postgres native-query))))

(defn- error
  "The `ex-data` of the exception that compiling `named-query` throws, or nil when it compiles."
  [named-query & [metadata]]
  (try
    (compile-to-postgres named-query metadata)
    nil
    (catch Throwable e
      (ex-data e))))

(deftest ^:parallel json-test
  (testing "the example in QRES-43: a query as the CLI reads it from JSON, with a join, a sum, two breakouts and a filter"
    (is (= ["SELECT"
            "  \"p\".\"category\" AS \"p__category\","
            "  DATE_TRUNC('month', \"public\".\"orders\".\"created_at\") AS \"created_at\","
            "  SUM(\"public\".\"orders\".\"total\") AS \"sum\""
            "FROM"
            "  \"public\".\"orders\""
            "  LEFT JOIN ("
            "    SELECT"
            "      *"
            "    FROM"
            "      \"public\".\"products\""
            "  ) AS \"p\" ON \"public\".\"orders\".\"product_id\" = \"p\".\"id\""
            "WHERE"
            "  \"public\".\"orders\".\"total\" > 100"
            "GROUP BY"
            "  \"p\".\"category\","
            "  DATE_TRUNC('month', \"public\".\"orders\".\"created_at\")"
            "ORDER BY"
            "  \"p\".\"category\" ASC,"
            "  DATE_TRUNC('month', \"public\".\"orders\".\"created_at\") ASC"]
           (sql {"stages" [{"source-table" ["public" "orders"]
                            "joins"        [{"alias"      "p"
                                             "strategy"   "left-join"
                                             "stages"     [{"source-table" ["public" "products"]}]
                                             "conditions" [["=" {}
                                                            ["field" {"base-type" "type/Integer"} "product_id"]
                                                            ["field" {"base-type" "type/Integer", "join-alias" "p"} "id"]]]}]
                            "aggregation"  [["sum" {} ["field" {"base-type" "type/Float"} "total"]]]
                            "breakout"     [["field" {"base-type" "type/Text", "join-alias" "p"} "category"]
                                            ["field" {"base-type" "type/DateTime", "temporal-unit" "month"} "created_at"]]
                            "filters"      [[">" {} ["field" {"base-type" "type/Float"} "total"] 100]]}]})))))

(deftest ^:parallel select-all-test
  (testing "a stage that would need the list of columns of its table selects *"
    (is (= ["SELECT"
            "  *"
            "FROM"
            "  \"public\".\"orders\""
            "LIMIT"
            "  1048575"]
           (sql {:stages [{:source-table orders}]})))))

(deftest ^:parallel select-all-keeps-other-clauses-test
  (testing "a stage that selects * keeps its other clauses, and does not select only the columns that they name"
    (is (= ["SELECT"
            "  *"
            "FROM"
            "  \"public\".\"orders\""
            "WHERE"
            "  \"public\".\"orders\".\"total\" > 100"
            "ORDER BY"
            "  \"public\".\"orders\".\"created_at\" DESC"
            "LIMIT"
            "  10"]
           (sql {:stages [{:source-table orders
                           :filters      [[:> {} (field :type/Float "total") 100]]
                           :order-by     [[:desc {} (field :type/DateTime "created_at")]]
                           :limit        10}]})))))

(deftest ^:parallel select-all-later-stage-test
  (testing "a later stage can use the columns of a stage that selects * by name"
    (is (= ["WITH \"__mb_stage_0\" AS ("
            "  SELECT"
            "    *"
            "  FROM"
            "    \"public\".\"orders\""
            ")"
            "SELECT"
            "  \"__mb_source\".\"user_id\" AS \"user_id\","
            "  COUNT(*) AS \"count\""
            "FROM"
            "  \"__mb_stage_0\" AS \"__mb_source\""
            "GROUP BY"
            "  \"__mb_source\".\"user_id\""
            "ORDER BY"
            "  \"__mb_source\".\"user_id\" ASC"]
           (sql {:stages [{:source-table orders}
                          {:aggregation [[:count {}]]
                           :breakout    [(field :type/Integer "user_id")]}]}))))
  (testing "a later stage with no :fields selects every column of such a stage"
    (is (= ["WITH \"__mb_stage_0\" AS ("
            "  SELECT"
            "    *"
            "  FROM"
            "    \"public\".\"orders\""
            ")"
            "SELECT"
            "  \"__mb_source\".*"
            "FROM"
            "  \"__mb_stage_0\" AS \"__mb_source\""
            "WHERE"
            "  \"__mb_source\".\"status\" = ?"
            "LIMIT"
            "  1048575"]
           (sql {:stages [{:source-table orders}
                          {:filters [[:= {} (field :type/Text "status") "paid"]]}]})))))

(deftest ^:parallel select-all-join-test
  (testing "a join with :fields :all in a stage that selects *: the * covers the joined table too"
    (is (= ["SELECT"
            "  *"
            "FROM"
            "  \"public\".\"orders\""
            "  LEFT JOIN ("
            "    SELECT"
            "      *"
            "    FROM"
            "      \"public\".\"products\""
            "  ) AS \"p\" ON \"public\".\"orders\".\"product_id\" = \"p\".\"id\""
            "LIMIT"
            "  1048575"]
           (sql {:stages [{:source-table orders
                           :joins        [(assoc products-join :fields :all)]}]})))))

(deftest ^:parallel select-all-drops-expressions-test
  (testing "QRES-44: a stage that selects * does not return its custom expressions yet"
    (is (= ["SELECT"
            "  *"
            "FROM"
            "  \"public\".\"orders\""
            "LIMIT"
            "  1048575"]
           (sql {:stages [{:source-table orders
                           :expressions  [[:+ {:lib/expression-name "gross"}
                                           (field :type/Float "total")
                                           (field :type/Float "tax")]]}]})))))

(deftest ^:parallel fields-test
  (testing "a stage that lists its :fields selects them, from its table and from a join"
    (is (= ["SELECT"
            "  \"public\".\"orders\".\"id\" AS \"id\","
            "  \"p\".\"title\" AS \"p__title\""
            "FROM"
            "  \"public\".\"orders\""
            "  LEFT JOIN ("
            "    SELECT"
            "      *"
            "    FROM"
            "      \"public\".\"products\""
            "  ) AS \"p\" ON \"public\".\"orders\".\"product_id\" = \"p\".\"id\""
            "LIMIT"
            "  1048575"]
           (sql {:stages [{:source-table orders
                           :joins        [products-join]
                           :fields       [(field :type/Integer "id")
                                          (field :type/Text "title" {:join-alias "p"})]}]}))))
  (testing "a custom expression"
    (is (= ["SELECT"
            "  \"public\".\"orders\".\"id\" AS \"id\","
            "  \"public\".\"orders\".\"total\" + \"public\".\"orders\".\"tax\" AS \"gross\""
            "FROM"
            "  \"public\".\"orders\""
            "LIMIT"
            "  1048575"]
           (sql {:stages [{:source-table orders
                           :expressions  [[:+ {:lib/expression-name "gross"}
                                           (field :type/Float "total")
                                           (field :type/Float "tax")]]
                           :fields       [(field :type/Integer "id")
                                          [:expression {} "gross"]]}]})))))

(deftest ^:parallel aggregation-test
  (testing "a cumulative sum by month"
    (is (= ["WITH \"__mb_stage_0\" AS ("
            "  SELECT"
            "    DATE_TRUNC('month', \"public\".\"orders\".\"created_at\") AS \"created_at\","
            "    \"public\".\"orders\".\"total\" AS \"total\""
            "  FROM"
            "    \"public\".\"orders\""
            ")"
            "SELECT"
            "  \"__mb_source\".\"created_at\" AS \"created_at\","
            "  SUM(SUM(\"__mb_source\".\"total\")) OVER ("
            "    ORDER BY"
            "      \"__mb_source\".\"created_at\" ASC ROWS UNBOUNDED PRECEDING"
            "  ) AS \"sum\""
            "FROM"
            "  \"__mb_stage_0\" AS \"__mb_source\""
            "GROUP BY"
            "  \"__mb_source\".\"created_at\""
            "ORDER BY"
            "  \"__mb_source\".\"created_at\" ASC"]
           (sql {:stages [{:source-table orders
                           :aggregation  [[:cum-sum {} (field :type/Float "total")]]
                           :breakout     [(field :type/DateTime "created_at" {:temporal-unit :month})]}]}))))
  (testing "a second stage that filters on an aggregation of the first"
    (is (= ["WITH \"__mb_stage_0\" AS ("
            "  SELECT"
            "    \"public\".\"orders\".\"status\" AS \"status\","
            "    SUM(\"public\".\"orders\".\"total\") AS \"revenue\""
            "  FROM"
            "    \"public\".\"orders\""
            "  GROUP BY"
            "    \"public\".\"orders\".\"status\""
            "  ORDER BY"
            "    \"public\".\"orders\".\"status\" ASC"
            ")"
            "SELECT"
            "  \"__mb_source\".\"status\" AS \"status\","
            "  \"__mb_source\".\"revenue\" AS \"revenue\""
            "FROM"
            "  \"__mb_stage_0\" AS \"__mb_source\""
            "WHERE"
            "  \"__mb_source\".\"revenue\" > 1000"]
           (sql {:stages [{:source-table orders
                           :aggregation  [[:sum {:name "revenue"} (field :type/Float "total")]]
                           :breakout     [(field :type/Text "status")]}
                          {:filters [[:> {} (field :type/Float "revenue") 1000]]}]})))))

(deftest ^:parallel temporal-filter-test
  (testing "a relative date filter"
    (is (= ["SELECT"
            "  COUNT(*) AS \"count\""
            "FROM"
            "  \"public\".\"orders\""
            "WHERE"
            "  ("
            "    \"public\".\"orders\".\"created_at\" >= CAST("
            "      CAST((NOW() + INTERVAL '-30 day') AS date) AS timestamptz"
            "    )"
            "  )"
            "  AND ("
            "    \"public\".\"orders\".\"created_at\" < CAST(CAST(NOW() AS date) AS timestamptz)"
            "  )"]
           (sql {:stages [{:source-table orders
                           :aggregation  [[:count {}]]
                           :filters      [[:time-interval {} (field :type/DateTime "created_at") -30 :day]]}]}))))
  (testing "the :base-type of a ref decides the SQL: a date literal is a range on a DateTime column"
    (let [query (fn [base-type]
                  {:stages [{:source-table orders
                             :aggregation  [[:count {}]]
                             :filters      [[:= {} (field base-type "created_at") "2024-01-01"]]}]})]
      (is (= ["SELECT"
              "  COUNT(*) AS \"count\""
              "FROM"
              "  \"public\".\"orders\""
              "WHERE"
              "  (\"public\".\"orders\".\"created_at\" >= ?)"
              "  AND (\"public\".\"orders\".\"created_at\" < ?)"]
             (sql (query :type/DateTime))))
      (is (= [#t "2024-01-01T00:00" #t "2024-01-02T00:00"]
             (:params (compile-to-postgres (query :type/DateTime)))))
      (testing "and an equality on a Date column"
        (is (= ["SELECT"
                "  COUNT(*) AS \"count\""
                "FROM"
                "  \"public\".\"orders\""
                "WHERE"
                "  \"public\".\"orders\".\"created_at\" = ?"]
               (sql (query :type/Date))))
        (is (= [#t "2024-01-01"]
               (:params (compile-to-postgres (query :type/Date)))))))))

(deftest ^:parallel names-are-not-checked-test
  (testing "nothing checks a name against a database, so a misspelled column compiles"
    (is (= ["SELECT"
            "  SUM(\"public\".\"orders\".\"totl\") AS \"sum\""
            "FROM"
            "  \"public\".\"orders\""]
           (sql {:stages [{:source-table orders
                           :aggregation  [[:sum {} (field :type/Float "totl")]]}]})))))

(deftest ^:parallel needs-column-list-test
  (testing "a query that needs a list of columns, where selecting * would not give what it asks for, is rejected"
    (testing "a join with :fields :all in a stage that lists its own :fields"
      (is (=? {:type       :metabase.lib.named-references/missing-metadata
               :needs      :column-list
               :table      ["public" "products"]
               :join-alias "p"}
              (error {:stages [{:source-table orders
                                :fields       [(field :type/Integer "id")]
                                :joins        [(assoc products-join :fields :all)]}]}))))
    (testing "a join that adds columns to a later stage with no :fields: that stage selects only the previous stage"
      (let [first-stage {:source-table orders
                         :aggregation  [[:count {}]]
                         :breakout     [(field :type/Integer "product_id")]}]
        (doseq [join-fields [:all [(field :type/Text "title" {:join-alias "p"})]]]
          (is (=? {:type       :metabase.lib.named-references/missing-metadata
                   :needs      :column-list
                   :join-alias "p"}
                  (error {:stages [{:source-table orders}
                                   {:joins [(assoc products-join :fields join-fields)]}]}))))
        (testing "unless the columns of the previous stage are known and the join lists its :fields"
          (is (= ["WITH \"__mb_stage_0\" AS ("
                  "  SELECT"
                  "    \"public\".\"orders\".\"product_id\" AS \"product_id\","
                  "    COUNT(*) AS \"count\""
                  "  FROM"
                  "    \"public\".\"orders\""
                  "  GROUP BY"
                  "    \"public\".\"orders\".\"product_id\""
                  "  ORDER BY"
                  "    \"public\".\"orders\".\"product_id\" ASC"
                  ")"
                  "SELECT"
                  "  \"__mb_source\".\"product_id\" AS \"product_id\","
                  "  \"__mb_source\".\"count\" AS \"count\","
                  "  \"p\".\"title\" AS \"p__title\""
                  "FROM"
                  "  \"__mb_stage_0\" AS \"__mb_source\""
                  "  LEFT JOIN ("
                  "    SELECT"
                  "      *"
                  "    FROM"
                  "      \"public\".\"products\""
                  "  ) AS \"p\" ON \"__mb_source\".\"product_id\" = \"p\".\"id\""
                  "LIMIT"
                  "  1048575"]
                 (sql {:stages [first-stage
                                {:joins [(assoc products-join :fields [(field :type/Text "title" {:join-alias "p"})])]}]}))))
        (testing "a join with :fields :all needs the columns of the joined table even then"
          (is (=? {:type       :metabase.lib.named-references/missing-metadata
                   :needs      :column-list
                   :join-alias "p"}
                  (error {:stages [first-stage
                                   {:joins [(assoc products-join :fields :all)]}]}))))))))

(deftest ^:parallel missing-metadata-test
  (testing "what needs other metadata fails before the query processor runs, with an error that says what is missing"
    (is (=? {:type :metabase.lib.named-references/missing-metadata, :needs :column-min-max}
            (error {:stages [{:source-table orders
                              :aggregation  [[:count {}]]
                              :breakout     [(field :type/Float "total" {:binning {:strategy :num-bins, :num-bins 10}})]}]})))
    (is (=? {:type :metabase.lib.named-references/missing-metadata, :needs :foreign-key-target}
            (error {:stages [{:source-table orders
                              :fields       [(field :type/Text "category" {:source-field 5})]}]})))
    (is (=? {:type :metabase.lib.named-references/missing-metadata, :needs :card}
            (error {:stages [{:source-card 3}]})))))

(def ^:private metadata
  "Barebones metadata that lists the columns of both tables."
  {:tables [{:name "orders", :schema "public"}
            {:name "products", :schema "public"}]
   :fields [{:table "orders", :name "id", :base-type :type/Integer}
            {:table "orders", :name "product_id", :base-type :type/Integer}
            {:table       "orders"
             :name        "total"
             :base-type   :type/Float
             :fingerprint {:type {:type/Number {:min 0, :max 200}}}}
            {:table "products", :name "id", :base-type :type/Integer}
            {:table "products", :name "category", :base-type :type/Text}]})

(deftest ^:parallel metadata-columns-test
  (testing "a stage on a table whose columns the metadata lists selects them by name, and not *"
    (is (= ["SELECT"
            "  \"public\".\"orders\".\"id\" AS \"id\","
            "  \"public\".\"orders\".\"product_id\" AS \"product_id\","
            "  \"public\".\"orders\".\"total\" AS \"total\""
            "FROM"
            "  \"public\".\"orders\""
            "LIMIT"
            "  1048575"]
           (sql {:stages [{:source-table orders}]} metadata)))))

(deftest ^:parallel metadata-join-fields-all-test
  (testing "with the columns of the joined table, a join with :fields :all works next to the :fields of the stage"
    (is (= ["SELECT"
            "  \"public\".\"orders\".\"id\" AS \"id\","
            "  \"p\".\"id\" AS \"p__id\","
            "  \"p\".\"category\" AS \"p__category\""
            "FROM"
            "  \"public\".\"orders\""
            "  LEFT JOIN ("
            "    SELECT"
            "      \"public\".\"products\".\"id\" AS \"id\","
            "      \"public\".\"products\".\"category\" AS \"category\""
            "    FROM"
            "      \"public\".\"products\""
            "  ) AS \"p\" ON \"public\".\"orders\".\"product_id\" = \"p\".\"id\""
            "LIMIT"
            "  1048575"]
           (sql {:stages [{:source-table orders
                           :fields       [(field :type/Integer "id")]
                           :joins        [(assoc products-join :fields :all)]}]}
                metadata)))))

(deftest ^:parallel metadata-join-fields-all-later-stage-test
  (testing "with the columns of the joined table, a join with :fields :all works in a later stage with no :fields"
    (is (= ["WITH \"__mb_stage_0\" AS ("
            "  SELECT"
            "    \"public\".\"orders\".\"product_id\" AS \"product_id\","
            "    COUNT(*) AS \"count\""
            "  FROM"
            "    \"public\".\"orders\""
            "  GROUP BY"
            "    \"public\".\"orders\".\"product_id\""
            "  ORDER BY"
            "    \"public\".\"orders\".\"product_id\" ASC"
            ")"
            "SELECT"
            "  \"__mb_source\".\"product_id\" AS \"product_id\","
            "  \"__mb_source\".\"count\" AS \"count\","
            "  \"p\".\"id\" AS \"p__id\","
            "  \"p\".\"category\" AS \"p__category\""
            "FROM"
            "  \"__mb_stage_0\" AS \"__mb_source\""
            "  LEFT JOIN ("
            "    SELECT"
            "      \"public\".\"products\".\"id\" AS \"id\","
            "      \"public\".\"products\".\"category\" AS \"category\""
            "    FROM"
            "      \"public\".\"products\""
            "  ) AS \"p\" ON \"__mb_source\".\"product_id\" = \"p\".\"id\""
            "LIMIT"
            "  1048575"]
           (sql {:stages [{:source-table orders
                           :aggregation  [[:count {}]]
                           :breakout     [(field :type/Integer "product_id")]}
                          {:joins [(assoc products-join :fields :all)]}]}
                metadata)))))

(deftest ^:parallel metadata-partial-test
  (testing "a table that the metadata does not list still falls back to *, and takes the listed table with it"
    (is (= ["SELECT"
            "  *"
            "FROM"
            "  \"public\".\"orders\""
            "  LEFT JOIN ("
            "    SELECT"
            "      *"
            "    FROM"
            "      \"public\".\"reviews\""
            "  ) AS \"r\" ON \"public\".\"orders\".\"id\" = \"r\".\"order_id\""
            "LIMIT"
            "  1048575"]
           (sql {:stages [{:source-table orders
                           :joins        [{:alias      "r"
                                           :fields     :all
                                           :stages     [{:source-table ["public" "reviews"]}]
                                           :conditions [[:= {}
                                                         (field :type/Integer "id")
                                                         (field :type/Integer "order_id" {:join-alias "r"})]]}]}]}
                metadata)))))

(deftest ^:parallel metadata-binning-test
  (testing "binning compiles when the metadata has the minimum and the maximum of the column"
    (is (= ["SELECT"
            "  FLOOR(\"public\".\"orders\".\"total\" / 20.0) * 20.0 AS \"total\","
            "  COUNT(*) AS \"count\""
            "FROM"
            "  \"public\".\"orders\""
            "GROUP BY"
            "  FLOOR(\"public\".\"orders\".\"total\" / 20.0) * 20.0"
            "ORDER BY"
            "  FLOOR(\"public\".\"orders\".\"total\" / 20.0) * 20.0 ASC"]
           (sql {:stages [{:source-table orders
                           :aggregation  [[:count {}]]
                           :breakout     [(field :type/Float "total" {:binning {:strategy :num-bins, :num-bins 10}})]}]}
                metadata)))))

(deftest ^:parallel metadata-database-type-test
  (testing "the other keys of a field are Lib column metadata: Postgres casts a money column that the stage selects"
    (is (= ["SELECT"
            "  \"public\".\"orders\".\"id\" AS \"id\","
            "  \"public\".\"orders\".\"price\" :: numeric AS \"price\""
            "FROM"
            "  \"public\".\"orders\""
            "LIMIT"
            "  1048575"]
           (sql {:stages [{:source-table orders}]}
                {:fields [{:table "orders", :name "id", :base-type :type/Integer}
                          {:table "orders", :name "price", :base-type :type/Decimal, :database-type "money"}]})))))

(deftest ^:parallel metadata-checks-names-test
  (testing "for a table whose columns the metadata lists, a misspelled column is an error again"
    (is (=? {:type    :metabase.lib.named-references/invalid-query
             :table   ["public" "orders"]
             :column  "totl"
             :columns ["id" "product_id" "total"]}
            (error {:stages [{:source-table orders
                              :aggregation  [[:sum {} (field :type/Float "totl")]]}]}
                   metadata)))))

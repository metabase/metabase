(ns metabase.query-processor.named-references-test
  "MBQL with named references in, Postgres SQL out. The query is the only input: these tests need no test data, no
  synced metadata and no Postgres."
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.driver :as driver]
   [metabase.query-processor.named-references :as qp.named-references]
   [metabase.query-processor.timezone :as qp.timezone]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.json :as json])
  (:import
   (java.io File)
   (java.time.temporal Temporal)))

(set! *warn-on-reflection* true)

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

(defn- sql-lines
  "`native-query`, which is Postgres SQL, as a vector of lines."
  [native-query]
  (str/split-lines (driver/prettify-native-form :postgres native-query)))

(defn- sql
  "Compile `named-query` to Postgres SQL, as a vector of lines. `metadata` is optional barebones metadata."
  [named-query & [metadata]]
  (let [{native-query :query} (compile-to-postgres named-query metadata)]
    (testing "the placeholder column of a shim table never reaches the SQL"
      (is (not (str/includes? native-query "__columns_not_known__"))))
    (sql-lines native-query)))

(defn- error
  "The `ex-data` of the exception that compiling `named-query` throws, with its message, or nil when it compiles."
  [named-query & [metadata]]
  (try
    (compile-to-postgres named-query metadata)
    nil
    (catch Throwable e
      (assoc (ex-data e) :message (ex-message e)))))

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
    (testing "a join with :fields :all in a stage that lists its own :fields: the error asks for the :fields of the join"
      (is (=? {:type       :metabase.lib.named-references/missing-metadata
               :needs      :column-list
               :table      ["public" "products"]
               :join-alias "p"
               :message    #".* with :fields on the join in place of :fields :all, or list the columns of the table in the metadata\."}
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
          (testing "the error asks for the :fields of the join too: with those of the stage alone, the query needs the list again"
            (is (=? {:type       :metabase.lib.named-references/missing-metadata
                     :needs      :column-list
                     :join-alias "p"
                     :message    #".* with :fields on the stage and, in place of :fields :all, on join \"p\", or list .*"}
                    (error {:stages [first-stage
                                     {:joins [(assoc products-join :fields :all)]}]})))))))))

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

(def ^:private orders-metadata
  "Barebones metadata that lists the columns of `orders`, and not those of `products`."
  (update metadata :fields (partial filterv #(= (:table %) "orders"))))

(deftest ^:parallel select-all-with-joins-is-last-stage-test
  (testing "a stage that selects * and has joins has to be the last stage: * returns the columns of a join under their own names"
    (let [first-stage  {:source-table orders
                        :joins        [(assoc products-join :fields :all)]}
          column-list  {:type       :metabase.lib.named-references/missing-metadata
                        :needs      :column-list
                        :join-alias "p"
                        :message    #".*a stage with joins has no :fields, so it selects every column, and another stage reads from it.*"}
          long-alias   (apply str (repeat 45 "p"))]
      (doseq [[what later-stage] {"a later stage that reads a column of the join, by the name that Lib gives it"
                                  {:aggregation [[:count {}]]
                                   :breakout    [(field :type/Text "p__category")]}

                                  "a later stage that reads a name that the table and the join both have"
                                  {:fields [(field :type/Integer "id")]}

                                  "a later stage with no :fields"
                                  {:filters [[:> {} (field :type/Float "total") 100]]}}]
        (testing what
          (is (=? column-list
                  (error {:stages [first-stage later-stage]})))
          (testing "also when the metadata lists the columns of the table, and not those of the joined table"
            (is (=? column-list
                    (error {:stages [first-stage later-stage]} orders-metadata))))))
      (testing "a join alias so long that the names of its columns are shortened in the next stage"
        (is (=? (assoc column-list :join-alias long-alias)
                (error {:stages [{:source-table orders
                                  :joins        [(-> products-join
                                                     (assoc :alias long-alias, :fields :all)
                                                     (assoc-in [:conditions 0 3] (field :type/Integer "id" {:join-alias long-alias})))]}
                                 {:filters [[:> {} (field :type/Float "total") 100]]}]}
                       orders-metadata))))
      (let [reviews-join (fn [reviews-stage]
                           {:alias      "r"
                            :stages     [(merge {:source-table ["public" "reviews"]
                                                 :joins        [(assoc products-join
                                                                       :alias      "q"
                                                                       :fields     [(field :type/Text "title" {:join-alias "q"})]
                                                                       :conditions [[:= {}
                                                                                     (field :type/Integer "product_id")
                                                                                     (field :type/Integer "id" {:join-alias "q"})]])]}
                                                reviews-stage)]
                            :conditions [[:= {}
                                          (field :type/Integer "id")
                                          (field :type/Integer "order_id" {:join-alias "r"})]]})
            query        (fn [reviews-stage]
                           {:stages [{:source-table orders
                                      :aggregation  [[:count {}]]
                                      :breakout     [(field :type/Text "q__title" {:join-alias "r"})]
                                      :joins        [(reviews-join reviews-stage)]}]})]
        (testing "the stage of a join, which the stage that has the join reads"
          (is (=? (assoc column-list :join-alias "q")
                  (error (query nil)))))
        (testing "with :fields, the stage of the join returns the column under the name that the ref has"
          (is (= ["SELECT"
                  "  \"r\".\"q__title\" AS \"r__q__title\","
                  "  COUNT(*) AS \"count\""
                  "FROM"
                  "  \"public\".\"orders\""
                  "  LEFT JOIN ("
                  "    SELECT"
                  "      \"public\".\"reviews\".\"order_id\" AS \"order_id\","
                  "      \"q\".\"title\" AS \"q__title\""
                  "    FROM"
                  "      \"public\".\"reviews\""
                  "      LEFT JOIN ("
                  "        SELECT"
                  "          *"
                  "        FROM"
                  "          \"public\".\"products\""
                  "      ) AS \"q\" ON \"public\".\"reviews\".\"product_id\" = \"q\".\"id\""
                  "  ) AS \"r\" ON \"public\".\"orders\".\"id\" = \"r\".\"order_id\""
                  "GROUP BY"
                  "  \"r\".\"q__title\""
                  "ORDER BY"
                  "  \"r\".\"q__title\" ASC"]
                 (sql (query {:fields [(field :type/Integer "order_id")
                                       (field :type/Text "title" {:join-alias "q"})]})))))))))

(deftest ^:parallel select-all-later-stage-with-joins-test
  (testing "a later stage that selects every column of the previous stage, and has a join that adds none, can be read by name"
    (is (= ["WITH \"__mb_stage_0\" AS ("
            "  SELECT"
            "    *"
            "  FROM"
            "    \"public\".\"orders\""
            "),"
            "\"__mb_stage_1\" AS ("
            "  SELECT"
            "    \"__mb_source\".*"
            "  FROM"
            "    \"__mb_stage_0\" AS \"__mb_source\""
            "    LEFT JOIN ("
            "      SELECT"
            "        *"
            "      FROM"
            "        \"public\".\"products\""
            "    ) AS \"p\" ON \"__mb_source\".\"product_id\" = \"p\".\"id\""
            "  WHERE"
            "    \"p\".\"category\" = ?"
            ")"
            "SELECT"
            "  \"__mb_source\".\"status\" AS \"status\","
            "  COUNT(*) AS \"count\""
            "FROM"
            "  \"__mb_stage_1\" AS \"__mb_source\""
            "GROUP BY"
            "  \"__mb_source\".\"status\""
            "ORDER BY"
            "  \"__mb_source\".\"status\" ASC"]
           (sql {:stages [{:source-table orders}
                          {:joins   [products-join]
                           :filters [[:= {} (field :type/Text "category" {:join-alias "p"}) "Widget"]]}
                          {:aggregation [[:count {}]]
                           :breakout    [(field :type/Text "status")]}]})))))

(deftest ^:parallel later-stage-with-joins-test
  (testing "in a later stage, a ref with no :join-alias names a column of the previous stage"
    (let [query        (fn [first-stage column-name]
                         {:stages [(assoc first-stage :source-table orders)
                                   {:joins       [(assoc products-join :fields [(field :type/Text "category" {:join-alias "p"})])]
                                    :filters     [[:= {} (field :type/Integer column-name) 1]]
                                    :aggregation [[:count {}]]}]})
          later-stages (fn [column-name]
                         ["\"__mb_stage_1\" AS ("
                          "  SELECT"
                          "    COUNT(*) AS \"count\""
                          "  FROM"
                          "    \"__mb_stage_0\" AS \"__mb_source\""
                          "    LEFT JOIN ("
                          "      SELECT"
                          "        *"
                          "      FROM"
                          "        \"public\".\"products\""
                          "    ) AS \"p\" ON \"__mb_source\".\"product_id\" = \"p\".\"id\""
                          "  WHERE"
                          (str "    \"__mb_source\".\"" column-name "\" = 1")
                          ")"
                          "SELECT"
                          "  \"__mb_source\".\"count\" AS \"count\""
                          "FROM"
                          "  \"__mb_stage_1\" AS \"__mb_source\""])
          select-all   ["WITH \"__mb_stage_0\" AS ("
                        "  SELECT"
                        "    *"
                        "  FROM"
                        "    \"public\".\"orders\""
                        "),"]]
      (testing "the previous stage selects *: a name that no join of the stage has is read from the previous stage"
        (is (= (into select-all (later-stages "user_id"))
               (sql (query nil "user_id")))))
      (testing "a name that a join of the stage has too is an error: Lib would read the column of the join"
        (is (=? {:type       :metabase.lib.named-references/missing-metadata
                 :needs      :column-list
                 :column     "id"
                 :join-alias "p"
                 :message    #"Column \"id\" has no :join-alias, so it names a column of the previous stage\..*"}
                (error (query nil "id"))))
        (testing "also with a stage in between that selects everything"
          (is (=? {:type :metabase.lib.named-references/missing-metadata, :column "id", :join-alias "p"}
                  (error (update (query nil "id") :stages (fn [[first-stage later-stage]]
                                                            [first-stage {:limit 10} later-stage]))))))
        (testing "also in the condition of the join"
          (is (=? {:type :metabase.lib.named-references/missing-metadata, :column "id", :join-alias "r"}
                  (error {:stages [{:source-table orders}
                                   {:aggregation [[:count {}]]
                                    :joins       [{:alias      "r"
                                                   :stages     [{:source-table ["public" "reviews"]}]
                                                   :fields     [(field :type/Integer "id" {:join-alias "r"})]
                                                   :conditions [[:= {}
                                                                 (field :type/Integer "id")
                                                                 (field :type/Integer "order_id" {:join-alias "r"})]]}]}]})))))
      (testing "with the columns of the previous stage, from its :fields or from the metadata, the name is read from that stage"
        (is (= (into ["WITH \"__mb_stage_0\" AS ("
                      "  SELECT"
                      "    \"public\".\"orders\".\"id\" AS \"id\","
                      "    \"public\".\"orders\".\"product_id\" AS \"product_id\""
                      "  FROM"
                      "    \"public\".\"orders\""
                      "),"]
                     (later-stages "id"))
               (sql (query {:fields [(field :type/Integer "id") (field :type/Integer "product_id")]} "id"))))
        (is (= (into ["WITH \"__mb_stage_0\" AS ("
                      "  SELECT"
                      "    \"public\".\"orders\".\"id\" AS \"id\","
                      "    \"public\".\"orders\".\"product_id\" AS \"product_id\","
                      "    \"public\".\"orders\".\"total\" AS \"total\""
                      "  FROM"
                      "    \"public\".\"orders\""
                      "),"]
                     (later-stages "id"))
               (sql (query nil "id") orders-metadata)))))))

(deftest ^:parallel column-name-with-placeholder-name-test
  (testing "a column whose name has the name of the placeholder column in it is a column like any other"
    (is (= ["SELECT"
            "  \"public\".\"orders\".\"a__columns_not_known__b\" AS \"a__columns_not_known__b\""
            "FROM"
            "  \"public\".\"orders\""
            "LIMIT"
            "  1048575"]
           (sql-lines (:query (compile-to-postgres {:stages [{:source-table orders
                                                              :fields       [(field :type/Text "a__columns_not_known__b")]}]})))))))

(deftest ^:parallel metadata-binning-later-stage-test
  (testing "binning in a later stage compiles when the metadata has the minimum and the maximum of the column"
    (let [query {:stages [{:source-table orders
                           :fields       [(field :type/Float "total")]}
                          {:aggregation [[:count {}]]
                           :breakout    [(field :type/Float "total" {:binning {:strategy :num-bins, :num-bins 10}})]}]}]
      (is (= ["WITH \"__mb_stage_0\" AS ("
              "  SELECT"
              "    \"public\".\"orders\".\"total\" AS \"total\""
              "  FROM"
              "    \"public\".\"orders\""
              ")"
              "SELECT"
              "  FLOOR(\"__mb_source\".\"total\" / 20.0) * 20.0 AS \"total\","
              "  COUNT(*) AS \"count\""
              "FROM"
              "  \"__mb_stage_0\" AS \"__mb_source\""
              "GROUP BY"
              "  FLOOR(\"__mb_source\".\"total\" / 20.0) * 20.0"
              "ORDER BY"
              "  FLOOR(\"__mb_source\".\"total\" / 20.0) * 20.0 ASC"]
             (sql query metadata)))
      (testing "and without them it is the same error as in a first stage"
        (is (=? {:type :metabase.lib.named-references/missing-metadata, :needs :column-min-max}
                (error query)))))))

(deftest ^:parallel metadata-join-stage-aggregation-test
  (testing "a ref to an aggregation of the stage of a join is not checked against the columns of the join's table"
    (is (= ["SELECT"
            "  \"public\".\"products\".\"id\" AS \"id\","
            "  \"o\".\"count\" AS \"o__count\""
            "FROM"
            "  \"public\".\"products\""
            "  LEFT JOIN ("
            "    SELECT"
            "      \"public\".\"orders\".\"product_id\" AS \"product_id\","
            "      COUNT(*) AS \"count\""
            "    FROM"
            "      \"public\".\"orders\""
            "    GROUP BY"
            "      \"public\".\"orders\".\"product_id\""
            "    ORDER BY"
            "      \"public\".\"orders\".\"product_id\" ASC"
            "  ) AS \"o\" ON \"public\".\"products\".\"id\" = \"o\".\"product_id\""
            "LIMIT"
            "  1048575"]
           (sql {:stages [{:source-table products
                           :fields       [(field :type/Integer "id")]
                           :joins        [{:alias      "o"
                                           :stages     [{:source-table orders
                                                         :aggregation  [[:count {}]]
                                                         :breakout     [(field :type/Integer "product_id")]}]
                                           :fields     [(field :type/Integer "count" {:join-alias "o"})]
                                           :conditions [[:= {}
                                                         (field :type/Integer "id")
                                                         (field :type/Integer "product_id" {:join-alias "o"})]]}]}]}
                metadata)))))

(deftest ^:parallel join-alias-test
  (testing "a join condition that names a join that does not exist does not compile to a condition on the source table"
    (is (=? {:type       :metabase.lib.named-references/invalid-query
             :join-alias "pp"}
            (error {:stages [{:source-table orders
                              :fields       [(field :type/Integer "id")]
                              :joins        [(assoc-in products-join [:conditions 0 3]
                                                       (field :type/Integer "id" {:join-alias "pp"}))]}]})))))

;;; not parallel: it changes settings of the instance
(deftest instance-settings-test
  (testing "the start of the week and the report timezone are those of the instance, for the query processor and for Lib"
    (let [query (fn [base-type filter-clause]
                  {:stages [{:source-table orders
                             :aggregation  [[:count {}]]
                             :filters      [(assoc filter-clause 2 (field base-type "created_at"))]}]})
          ;; Lib rewrites `:during`, the query processor rewrites the comparison with a week, and both need the day
          ;; that starts the week. 2024-03-13 is a Wednesday
          during (query :type/DateTime [:during {} nil "2024-03-13" :week])
          week   (query :type/DateTime [:= {} nil "2024-03-13"])
          week   (assoc-in week [:stages 0 :filters 0 2 1 :temporal-unit] :week)
          day    (query :type/DateTimeWithLocalTZ [:= {} nil "2024-07-04"])
          params (fn [named-query]
                   (mapv str (:params (compile-to-postgres named-query))))]
      (doseq [[start-of-week expected] {:sunday ["2024-03-10T00:00" "2024-03-17T00:00"]
                                        :monday ["2024-03-11T00:00" "2024-03-18T00:00"]
                                        :friday ["2024-03-08T00:00" "2024-03-15T00:00"]}]
        (testing start-of-week
          (mt/with-temporary-setting-values [start-of-week start-of-week]
            (is (= expected
                   (params during)))
            (is (= expected
                   (params week))))))
      (doseq [[report-timezone expected] {nil                ["2024-07-04T00:00Z" "2024-07-05T00:00Z"]
                                          "America/New_York" ["2024-07-04T00:00-04:00" "2024-07-05T00:00-04:00"]}]
        (testing (pr-str report-timezone)
          (mt/with-temporary-setting-values [report-timezone report-timezone]
            (is (= expected
                   (params day)))))))))

(defn- example-arguments
  "What the file of example `file-name` in `arguments` says: the report timezone, the start of the week and the
  pinned clock that the example is compiled with, under the names of the command-line arguments of the tool. An
  example with no such file is compiled with the default settings."
  [file-name]
  (let [arguments-file (io/file "test_resources/mbql_compile/arguments" file-name)]
    (when (.exists arguments-file)
      (json/decode (slurp arguments-file)))))

(defn- printed-example
  "What the `mbql-compile` tool prints for example `file-name`, as the regular query processor compiles it: the SQL,
  and the parameters, a date or a time as its text."
  [file-name]
  (let [directory              (io/file "test_resources/mbql_compile")
        metadata-file          (io/file directory "metadata" file-name)
        now                    (get (example-arguments file-name) "now")
        compile-example        (fn []
                                 (compile-to-postgres
                                  (json/decode (slurp (io/file directory "examples" file-name)))
                                  (when (.exists metadata-file)
                                    (json/decode (slurp metadata-file)))))
        {:keys [query params]} (if now
                                 (qp.timezone/do-with-pinned-now (t/instant now) compile-example)
                                 (compile-example))]
    {"sql"    query
     "params" (mapv (fn [param]
                      (cond-> param
                        (instance? Temporal param) str))
                    params)}))

(defn- expected-example
  "What the file of example `file-name` in `expected/postgres` has."
  [file-name]
  (json/decode (slurp (io/file "test_resources/mbql_compile/expected/postgres" file-name))))

(defn- file-names
  "The names of the files in `subdirectory` of the directory of examples."
  [subdirectory]
  (into (sorted-set)
        (map #(.getName ^File %))
        (.listFiles (io/file "test_resources/mbql_compile" subdirectory))))

(defn- well-formed-example-names []
  (into (sorted-set)
        (remove #(str/starts-with? % "invalid-"))
        (file-names "examples")))

(deftest ^:parallel examples-test
  (testing (str "the example queries of the `mbql-compile` tool compile to the SQL in `expected/postgres`. The tool is"
                " tested against the same files, in [[metabase.query-processor.mbql-compile-test]], so it prints what"
                " the regular query processor gives. An example can have barebones metadata, in a file of its name in"
                " `metadata`.")
    (testing "every example that is well formed has its expected SQL"
      (is (seq (well-formed-example-names)))
      (is (= (well-formed-example-names)
             (file-names "expected/postgres"))))
    (testing "every file of arguments is for an example"
      (is (seq (file-names "arguments")))
      (is (every? (well-formed-example-names) (file-names "arguments"))))
    (doseq [file-name (well-formed-example-names)
            ;; [[examples-with-settings-test]] has the others
            :when     (empty? (dissoc (example-arguments file-name) "now"))]
      (testing file-name
        (is (= (expected-example file-name)
               (printed-example file-name)))))))

;;; not parallel: it changes settings of the instance
(deftest examples-with-settings-test
  (testing (str "an example with a report timezone or a start of the week in its file in `arguments` compiles to its"
                " expected SQL with those as the settings of the instance")
    (doseq [file-name (well-formed-example-names)
            :let      [{:strs [timezone start-of-week], :as arguments} (example-arguments file-name)]
            :when     (seq (dissoc arguments "now"))]
      (testing file-name
        (mt/with-temporary-setting-values [report-timezone timezone
                                           start-of-week   (keyword (or start-of-week "sunday"))]
          (is (= (expected-example file-name)
                 (printed-example file-name))))))))

(ns metabase.query-processor.lite-test
  "Tests for the lite query processor. They run on the JVM and in ClojureScript, against the same expected SQL: MBQL
  with named references in, SQL for the generic `:sql` driver out."
  (:require
   #?@(:clj
       ([metabase.query-processor.named-references :as qp.named-references]
        [metabase.test.fixtures :as fixtures]))
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing #?(:clj use-fixtures)]]
   [metabase.driver.sql]
   [metabase.driver.util :as driver.u]
   [metabase.lib.core :as lib]
   [metabase.query-processor.lite :as qp.lite]))

(comment metabase.driver.sql/keep-me)

;;; only the comparison with the regular query processor needs the application database: its enterprise middleware
;;; reads it
#?(:clj (use-fixtures :once (fixtures/initialize :db)))

(def ^:private orders ["public" "orders"])

(def ^:private products ["public" "products"])

(defn- field
  ([base-type column-name]
   (field base-type column-name nil))
  ([base-type column-name opts]
   [:field (assoc opts :base-type base-type) column-name]))

(def ^:private products-join
  {:alias      "p"
   :strategy   :left-join
   :stages     [{:source-table products}]
   :conditions [[:= {}
                 (field :type/Integer "product_id")
                 (field :type/Integer "id" {:join-alias "p"})]]})

(defn- database
  "A database of the `:sql` driver that no application database has, with the features of the driver."
  []
  (let [database {:lib/type :metadata/database, :id 2147483647, :engine :sql}]
    (assoc database :features (driver.u/features :sql database))))

(defn- compile-lite
  "Compile `named-query` in the steps of the `mbql-compile` tool: the pre-pass, the lite preprocessing, the fallback for
  a table whose columns are not known, and compilation. `metadata` is optional barebones metadata."
  [named-query & [metadata]]
  (let [query (lib/named-references->query named-query (database) metadata)]
    (qp.lite/do-with-setup
     query
     (fn []
       (-> (qp.lite/preprocess query)
           lib/select-all-when-columns-unknown
           qp.lite/compile-preprocessed)))))

(defn- error
  "The `:type` and the message of the exception that compiling `named-query` throws, or nil when it compiles."
  [named-query & [metadata]]
  (try
    (compile-lite named-query metadata)
    nil
    (catch #?(:clj Throwable :cljs :default) e
      {:type (:type (ex-data e)), :message (ex-message e)})))

(defn- sql
  "`parts` as one line of SQL."
  [& parts]
  (str/join " " parts))

(def ^:private queries
  "Queries that the lite query processor compiles, each with the SQL and the parameters that it compiles to."
  {"a stage that would need the columns of its table selects *, with the default limit"
   {:query {:stages [{:source-table orders}]}
    :sql   "SELECT * FROM \"public\".\"orders\" LIMIT 1048575"}

   "a filter, an order by and a limit"
   {:query {:stages [{:source-table orders
                      :filters      [[:> {} (field :type/Float "total") 100]]
                      :order-by     [[:desc {} (field :type/DateTime "created_at")]]
                      :limit        10}]}
    :sql   (sql "SELECT * FROM \"public\".\"orders\""
                "WHERE \"public\".\"orders\".\"total\" > 100"
                "ORDER BY \"public\".\"orders\".\"created_at\" DESC"
                "LIMIT 10")}

   "an aggregation with a breakout gets an order by on the breakout, and no limit"
   {:query {:stages [{:source-table orders
                      :aggregation  [[:count {}]]
                      :breakout     [(field :type/Text "status")]}]}
    :sql   (sql "SELECT \"public\".\"orders\".\"status\" AS \"status\", COUNT(*) AS \"count\""
                "FROM \"public\".\"orders\""
                "GROUP BY \"public\".\"orders\".\"status\""
                "ORDER BY \"public\".\"orders\".\"status\" ASC")}

   "an explicit join, with a breakout on a column of the joined table"
   {:query {:stages [{:source-table orders
                      :joins        [products-join]
                      :aggregation  [[:count {}]
                                     [:sum {} (field :type/Float "total")]]
                      :breakout     [(field :type/Text "category" {:join-alias "p"})]
                      :filters      [[:> {} (field :type/Float "total") 100]]}]}
    :sql   (sql "SELECT \"p\".\"category\" AS \"p__category\", COUNT(*) AS \"count\","
                "SUM(\"public\".\"orders\".\"total\") AS \"sum\""
                "FROM \"public\".\"orders\""
                "LEFT JOIN (SELECT * FROM \"public\".\"products\") AS \"p\""
                "ON \"public\".\"orders\".\"product_id\" = \"p\".\"id\""
                "WHERE \"public\".\"orders\".\"total\" > 100"
                "GROUP BY \"p\".\"category\""
                "ORDER BY \"p\".\"category\" ASC")}

   "a custom expression that is selected"
   {:query {:stages [{:source-table orders
                      :expressions  [[:* {:lib/expression-name "double_total"} (field :type/Float "total") 2]]
                      :fields       [(field :type/Integer "id")
                                     [:expression {:base-type :type/Float} "double_total"]]}]}
    :sql   (sql "SELECT \"public\".\"orders\".\"id\" AS \"id\", \"public\".\"orders\".\"total\" * 2 AS \"double_total\""
                "FROM \"public\".\"orders\""
                "LIMIT 1048575")}

   "a second stage that filters on an aggregation of the first: the generic driver nests the first stage, and a stage
   on an aggregated stage gets no default limit"
   {:query {:stages [{:source-table orders
                      :aggregation  [[:sum {:name "revenue"} (field :type/Float "total")]]
                      :breakout     [(field :type/Integer "product_id")]}
                     {:filters [[:> {} (field :type/Float "revenue") 1000]]}]}
    :sql   (sql "SELECT \"__mb_source\".\"product_id\" AS \"product_id\", \"__mb_source\".\"revenue\" AS \"revenue\""
                "FROM (SELECT \"public\".\"orders\".\"product_id\" AS \"product_id\","
                "SUM(\"public\".\"orders\".\"total\") AS \"revenue\""
                "FROM \"public\".\"orders\""
                "GROUP BY \"public\".\"orders\".\"product_id\""
                "ORDER BY \"public\".\"orders\".\"product_id\" ASC) AS \"__mb_source\""
                "WHERE \"__mb_source\".\"revenue\" > 1000")}

   "a string is a parameter, and a filter with several values is desugared"
   {:query  {:stages [{:source-table products
                       :fields       [(field :type/Integer "id")]
                       :filters      [[:contains {:case-sensitive false} (field :type/Text "title") "widget"]
                                      [:= {} (field :type/Text "category") "Gadget" "Gizmo"]
                                      [:not-null {} (field :type/Float "rating")]]}]}
    :sql    (sql "SELECT \"public\".\"products\".\"id\" AS \"id\""
                 "FROM \"public\".\"products\""
                 "WHERE (LOWER(\"public\".\"products\".\"title\") LIKE ? ESCAPE '\\')"
                 "AND ((\"public\".\"products\".\"category\" = ?) OR (\"public\".\"products\".\"category\" = ?))"
                 "AND (\"public\".\"products\".\"rating\" IS NOT NULL)"
                 "LIMIT 1048575")
    :params ["%widget%" "Gadget" "Gizmo"]}

   "division is floating-point division: a literal is written as a float, and a zero in a column is a null"
   {:query {:stages [{:source-table orders
                      :expressions  [[:/ {:lib/expression-name "half"} 1 2]
                                     [:/ {:lib/expression-name "unit_price"}
                                      (field :type/Float "total")
                                      (field :type/Integer "quantity")]]
                      :fields       [[:expression {:base-type :type/Float} "half"]
                                     [:expression {:base-type :type/Float} "unit_price"]]}]}
    :sql   (sql "SELECT 1.0 / 2.0 AS \"half\","
                "CAST(\"public\".\"orders\".\"total\" AS double)"
                "/ NULLIF(CAST(\"public\".\"orders\".\"quantity\" AS double), 0.0) AS \"unit_price\""
                "FROM \"public\".\"orders\""
                "LIMIT 1048575")}

   "a stage with :fields and an aggregation drops the :fields"
   {:query {:stages [{:source-table orders
                      :fields       [(field :type/Integer "user_id")]
                      :aggregation  [[:count {}]]}]}
    :sql   "SELECT COUNT(*) AS \"count\" FROM \"public\".\"orders\""}

   "a string that is compared to a number column is read as a number"
   {:query {:stages [{:source-table orders
                      :aggregation  [[:count {}]]
                      :filters      [[:= {} (field :type/Integer "user_id") "5"]]}]}
    :sql   "SELECT COUNT(*) AS \"count\" FROM \"public\".\"orders\" WHERE \"public\".\"orders\".\"user_id\" = 5"}

   "a temporal column that is only ordered by, or grouped by as it is, needs no temporal support"
   {:query {:stages [{:source-table orders
                      :aggregation  [[:max {} (field :type/DateTime "created_at")]]
                      :breakout     [(field :type/Date "day" {:temporal-unit :default})]}]}
    :sql   (sql "SELECT \"public\".\"orders\".\"day\" AS \"day\", MAX(\"public\".\"orders\".\"created_at\") AS \"max\""
                "FROM \"public\".\"orders\""
                "GROUP BY \"public\".\"orders\".\"day\""
                "ORDER BY \"public\".\"orders\".\"day\" ASC")}

   "a string that is compared to a decimal column keeps every digit, and is written as the JVM writes a BigDecimal"
   {:query {:stages [{:source-table orders
                      :aggregation  [[:count {}]]
                      :filters      [[:= {} (field :type/Decimal "price") "12345678901234567.89"]
                                     [:< {} (field :type/Decimal "price") "1.50"]
                                     [:> {} (field :type/Decimal "price") "-.5e3"]]}]}
    :sql   (sql "SELECT COUNT(*) AS \"count\" FROM \"public\".\"orders\""
                "WHERE (\"public\".\"orders\".\"price\" = 12345678901234567.89)"
                "AND (\"public\".\"orders\".\"price\" < 1.50)"
                "AND (\"public\".\"orders\".\"price\" > -5E+2)")}

   "a string that is compared to a float column is written as a float"
   {:query {:stages [{:source-table orders
                      :aggregation  [[:count {}]]
                      :filters      [[:= {} (field :type/Float "total") "5"]]}]}
    :sql   "SELECT COUNT(*) AS \"count\" FROM \"public\".\"orders\" WHERE \"public\".\"orders\".\"total\" = 5.0"}

   "a string that is compared to a boolean column is true whatever its case"
   {:query {:stages [{:source-table orders
                      :aggregation  [[:count {}]]
                      :filters      [[:= {} (field :type/Boolean "paid") "TRUE"]]}]}
    :sql   "SELECT COUNT(*) AS \"count\" FROM \"public\".\"orders\" WHERE \"public\".\"orders\".\"paid\" = TRUE"}

   "a string filter on a number column matches the text of the number"
   {:query  {:stages [{:source-table orders
                       :aggregation  [[:count {}]]
                       :filters      [[:starts-with {} (field :type/Integer "user_id") "1"]
                                      [:contains {} (field :type/Decimal "price") "1.50"]
                                      [:ends-with {} (field :type/Float "total") "5"]]}]}
    :sql    (sql "SELECT COUNT(*) AS \"count\" FROM \"public\".\"orders\""
                 "WHERE (\"public\".\"orders\".\"user_id\" LIKE ? ESCAPE '\\')"
                 "AND (\"public\".\"orders\".\"price\" LIKE ? ESCAPE '\\')"
                 "AND (\"public\".\"orders\".\"total\" LIKE ? ESCAPE '\\')")
    :params ["1%" "%1.50%" "%5.0"]}

   "the integer of a string of digits is that integer, also past the integers that a double holds exactly"
   {:query {:stages [{:source-table orders
                      :expressions  [[:integer {:lib/expression-name "big"} "9007199254740993"]]
                      :fields       [[:expression {:base-type :type/Integer} "big"]]}]}
    :sql   "SELECT 9007199254740993 AS \"big\" FROM \"public\".\"orders\" LIMIT 1048575"}

   "a breakout that the regular query processor does not bucket by day needs no temporal support: a column that is
   not a date, and a column that an earlier stage bucketed"
   {:query {:stages [{:source-table orders
                      :aggregation  [[:count {}]]
                      :breakout     [(field :type/Temporal "created_at")
                                     (field :type/DateTime "updated_at" {:inherited-temporal-unit :month})
                                     (field :type/Time "opens_at")]}]}
    :sql   (sql "SELECT \"public\".\"orders\".\"created_at\" AS \"created_at\","
                "\"public\".\"orders\".\"updated_at\" AS \"updated_at\","
                "\"public\".\"orders\".\"opens_at\" AS \"opens_at\", COUNT(*) AS \"count\""
                "FROM \"public\".\"orders\""
                "GROUP BY \"public\".\"orders\".\"created_at\", \"public\".\"orders\".\"updated_at\","
                "\"public\".\"orders\".\"opens_at\""
                "ORDER BY \"public\".\"orders\".\"created_at\" ASC, \"public\".\"orders\".\"updated_at\" ASC,"
                "\"public\".\"orders\".\"opens_at\" ASC")}

   "a date column whose effective type is text is compared as text, unless every value is a date"
   {:query  {:stages [{:source-table orders
                       :fields       [(field :type/Integer "id")]
                       :filters      [[:> {}
                                       (field :type/DateTime "created_at" {:effective-type :type/Text})
                                       "2024-01-01T10:00:00"]]}]}
    :sql    (sql "SELECT \"public\".\"orders\".\"id\" AS \"id\" FROM \"public\".\"orders\""
                 "WHERE \"public\".\"orders\".\"created_at\" > ? LIMIT 1048575")
    :params ["2024-01-01T10:00:00"]}

   "an alias longer than 60 bytes is truncated, with a hash of the whole alias at its end: the name of an aggregation,
   and the alias of a column, which the driver truncates"
   {:query {:stages [{:source-table orders
                      :aggregation  [[:count {:name (apply str (repeat 70 "a"))}]]
                      :breakout     [(field :type/Text (apply str (repeat 70 "c")))]}]}
    :sql   (let [column (str "\"public\".\"orders\".\"" (apply str (repeat 70 "c")) "\"")]
             (sql "SELECT" column "AS \"ccccccccccccccccccccccccccccccccccccccccccccccccccc_56491b18\","
                  "COUNT(*) AS \"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa_2b818143\""
                  "FROM \"public\".\"orders\""
                  "GROUP BY" column
                  "ORDER BY" column "ASC"))}

   "the alias of a join that is longer than 60 bytes is truncated too, and so is the alias of a column of the join"
   {:query (let [join-alias (apply str (repeat 70 "j"))]
             {:stages [{:source-table orders
                        :joins        [{:alias      join-alias
                                        :strategy   :left-join
                                        :stages     [{:source-table products}]
                                        :conditions [[:= {}
                                                      (field :type/Integer "product_id")
                                                      (field :type/Integer "id" {:join-alias join-alias})]]}]
                        :aggregation  [[:count {}]]
                        :breakout     [(field :type/Text "category" {:join-alias join-alias})]}]})
    :sql   (let [join-alias "\"jjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjj_a946ba38\""]
             (sql (str "SELECT " join-alias ".\"category\"")
                  "AS \"jjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjj_febf28a4\", COUNT(*) AS \"count\""
                  "FROM \"public\".\"orders\""
                  "LEFT JOIN (SELECT * FROM \"public\".\"products\") AS" join-alias
                  (str "ON \"public\".\"orders\".\"product_id\" = " join-alias ".\"id\"")
                  (str "GROUP BY " join-alias ".\"category\"")
                  (str "ORDER BY " join-alias ".\"category\" ASC")))}

   "an integer that a double does not hold exactly keeps every digit: the greatest Long in an integer column, and a
   greater integer in a BigInteger column"
   {:query {:stages [{:source-table orders
                      :aggregation  [[:count {}]]
                      :filters      [[:= {} (field :type/Integer "user_id") "9223372036854775807"]
                                     [:= {} (field :type/BigInteger "big_id") "9223372036854775808"]]}]}
    :sql   (sql "SELECT COUNT(*) AS \"count\" FROM \"public\".\"orders\""
                "WHERE (\"public\".\"orders\".\"user_id\" = 9223372036854775807)"
                "AND (\"public\".\"orders\".\"big_id\" = 9223372036854775808)")}

   "aggregations that the driver supports pass the check of the features of the driver"
   {:query {:stages [{:source-table orders
                      :aggregation  [[:stddev {} (field :type/Float "total")]
                                     [:median {} (field :type/Float "total")]]}]}
    :sql   (sql "SELECT STDDEV_POP(\"public\".\"orders\".\"total\") AS \"stddev\","
                "MEDIAN(\"public\".\"orders\".\"total\") AS \"median\""
                "FROM \"public\".\"orders\"")}})

(deftest ^:parallel compile-test
  (doseq [[description {:keys [query params], expected-sql :sql}] queries]
    (testing description
      (is (= {:query expected-sql, :params (seq params)}
             (compile-lite query))))))

(deftest ^:parallel compile-is-preprocess-then-compile-test
  (testing "compile does the two steps, without the fallback for a table whose columns are not known"
    (let [query (lib/named-references->query
                 {:stages [{:source-table orders
                            :aggregation  [[:count {}]]}]}
                 (database))]
      (is (= {:query "SELECT COUNT(*) AS \"count\" FROM \"public\".\"orders\"", :params nil}
             (qp.lite/compile query))))))

#?(:clj
   (deftest ^:parallel same-sql-as-the-regular-query-processor-test
     (testing "the lite list of middleware gives the SQL that the regular query processor gives"
       (doseq [[description {:keys [query]}] queries]
         (testing description
           (is (= (qp.named-references/compile :sql query)
                  (compile-lite query))))))))

(deftest ^:parallel string-that-is-not-a-number-test
  (testing "a string that the JVM does not read as a number of the type of the column is an error, and not SQL"
    (doseq [[base-type value] [[:type/Decimal "NaN"]
                               [:type/Decimal "Infinity"]
                               [:type/Decimal "1.5d"]
                               [:type/Decimal " 2.5 "]
                               [:type/Float "1,5"]
                               [:type/Integer "1.5"]
                               ;; one more than the greatest Long
                               [:type/Integer "9223372036854775808"]]]
      (testing (pr-str [base-type value])
        (is (= :invalid-query
               (:type (error {:stages [{:source-table orders
                                        :aggregation  [[:count {}]]
                                        :filters      [[:= {} (field base-type "n") value]]}]}))))))))

(deftest ^:parallel temporal-test
  (testing "a query that needs temporal support is an error, and does not compile to other SQL"
    (doseq [[description stage expected-message]
            [["temporal bucketing"
              {:aggregation [[:count {}]]
               :breakout    [(field :type/DateTime "created_at" {:temporal-unit :month})]}
              "Column \"created_at\" has the temporal unit :month."]
             ["a breakout on a date with no temporal unit, which the regular query processor buckets by day"
              {:aggregation [[:count {}]]
               :breakout    [(field :type/DateTime "created_at")]}
              "The breakout on column \"created_at\" has no temporal unit, and Metabase then groups a date by day."]
             ["a breakout on a column whose base type is a date and whose effective type is not, which the regular query
              processor also buckets by day"
              {:aggregation [[:count {}]]
               :breakout    [(field :type/DateTime "created_at" {:effective-type :type/Text})]}
              "The breakout on column \"created_at\" has no temporal unit, and Metabase then groups a date by day."]
             ["a filter that compares a date with dates only, which the regular query processor compares by day"
              {:fields  [(field :type/Integer "id")]
               :filters [[:or {}
                          [:> {} (field :type/Float "total") 100]
                          [:between {}
                           (field :type/DateTime "created_at" {:effective-type :type/Text})
                           "2024-01-01"
                           "2024-02-01"]]]}
              "A filter compares column \"created_at\" with \"2024-01-01\", and Metabase then compares a date by day."]
             ["a temporal clause"
              {:filters [[:time-interval {} (field :type/DateTime "created_at") -30 :day]]}
              "The clause :time-interval works on dates and times."]
             ["a temporal clause in a join condition"
              {:joins [(update products-join :conditions conj
                               [:< {} (field :type/DateTime "created_at" {:join-alias "p"}) [:now {}]])]}
              "The clause :now works on dates and times."]]]
      (testing description
        (let [{error-type :type, :keys [message], :as e} (error {:stages [(assoc stage :source-table orders)]})]
          (is (= :unsupported-feature error-type))
          (is (str/starts-with? (str message) expected-message)
              (pr-str e))
          (is (str/ends-with? (str message) "The lite query processor does not compile dates and times yet.")))))))

#?(:cljs
   (deftest ^:parallel temporal-literal-test
     (testing "ClojureScript does not parse temporal literals yet: a string that is compared to a date is an error"
       (is (= {:type    :unsupported-feature
               :message (str "Temporal literals do not compile yet: \"2024-01-01T00:00:00\" would have to be parsed"
                             " as a date or a time.")}
              (error {:stages [{:source-table orders
                                :fields       [(field :type/Integer "id")]
                                :filters      [[:> {} (field :type/DateTime "created_at") "2024-01-01T00:00:00"]]}]}))))
     (testing "a string that is compared to a text column is not a temporal literal"
       (is (nil? (error {:stages [{:source-table orders
                                   :fields       [(field :type/Integer "id")]
                                   :filters      [[:> {} (field :type/Text "created_at") "2024-01-01T00:00:00"]]}]}))))))

(deftest ^:parallel unsupported-test
  (testing "parameters are not substituted, so a query that has some is an error"
    (is (= {:type    :unsupported-feature
            :message "The query has :parameters. The lite query processor does not substitute parameters."}
           (error {:stages     [{:source-table orders, :aggregation [[:count {}]]}]
                   :parameters [{:type   :number/=
                                 :target [:dimension [:field "user_id" {:base-type :type/Integer}]]
                                 :value  [5]}]}))))
  (testing "a native query with template tags is an error, and its SQL is not printed with the tags in it"
    (is (= {:type    :unsupported-feature
            :message (str "A native query has :template-tags. The lite query processor does not substitute"
                          " parameters, so it cannot fill them in.")}
           (error {:stages [{:native        "select * from orders where status = {{s}}"
                             :template-tags {"s" {:type         :text
                                                  :name         "s"
                                                  :display-name "S"
                                                  :id           "00000000-0000-0000-0000-000000000001"}}}]}))))
  (testing "a pivot is not compiled yet, so a stage that has one is an error, and not the SQL of the stage without it"
    (is (= {:type    :unsupported-feature
            :message "A stage has :pivot. The lite query processor does not compile pivots yet."}
           (error {:stages [{:source-table orders
                             :aggregation  [[:count {}]]
                             :breakout     [(field :type/Text "status"
                                                   {:lib/uuid "00000000-0000-4000-8000-000000000001"})]
                             :pivot        {:rows    ["00000000-0000-4000-8000-000000000001"]
                                            :columns []}}]}))))
  (testing "parameters on a stage are an error too"
    (is (= {:type    :unsupported-feature
            :message "The query has :parameters. The lite query processor does not substitute parameters."}
           (error {:stages [{:source-table orders
                             :aggregation  [[:count {}]]
                             :parameters   [{:type   :number/=
                                             :target [:dimension [:field "user_id" {:base-type :type/Integer}]]
                                             :value  [5]}]}]}))))
  (testing "so are template tags in the native stage of a join"
    (is (= {:type    :unsupported-feature
            :message (str "A native query has :template-tags. The lite query processor does not substitute"
                          " parameters, so it cannot fill them in.")}
           (error {:stages [{:source-table orders
                             :fields       [(field :type/Integer "id")]
                             :joins        [{:alias      "n"
                                             :strategy   :left-join
                                             :fields     :none
                                             :stages     [{:native        "select id from t where x = {{s}}"
                                                           :template-tags {"s" {:type         :text
                                                                                :name         "s"
                                                                                :display-name "S"
                                                                                :id           "00000000-0000-0000-0000-000000000001"}}}]
                                             :conditions [[:= {}
                                                           (field :type/Integer "id")
                                                           (field :type/Integer "id" {:join-alias "n"})]]}]}]}))))
  (testing "and a pivot in a later stage"
    (is (= {:type    :unsupported-feature
            :message "A stage has :pivot. The lite query processor does not compile pivots yet."}
           (error {:stages [{:source-table orders
                             :fields       [(field :type/Text "status")]}
                            {:aggregation [[:count {}]]
                             :breakout    [(field :type/Text "status"
                                                  {:lib/uuid "00000000-0000-4000-8000-000000000001"})]
                             :pivot       {:rows    ["00000000-0000-4000-8000-000000000001"]
                                           :columns []}}]}))))
  (testing "a clause that the driver does not support is an error, as in the regular query processor"
    (doseq [aggregation [[:median {:percentile-type :discrete} (field :type/Float "total")]
                         [:percentile {:percentile-type :discrete} (field :type/Float "total") 0.9]]]
      (testing (first aggregation)
        (is (= {:type    :unsupported-feature
                :message "percentile-aggregations/discrete is not supported by sql driver."}
               (error {:stages [{:source-table orders
                                 :aggregation  [aggregation]}]}))))))
  (testing "binning is not in the lite list yet, also when the metadata has what it needs"
    (is (= {:type    :unsupported-feature
            :message "Column \"total\" is binned. The lite query processor does not compile binning yet."}
           (error {:stages [{:source-table orders
                             :aggregation  [[:count {}]]
                             :breakout     [(field :type/Float "total" {:binning {:strategy :num-bins, :num-bins 10}})]}]}
                  {:fields [{:table       "orders"
                             :name        "total"
                             :base-type   :type/Float
                             :fingerprint {:type {:type/Number {:min 0, :max 100}}}}]})))))

(deftest ^:parallel error-test
  (testing "an error of the compiler says so, and keeps its type"
    (is (= {:type    :driver
            :message (str "Error compiling query: metabase.driver.sql.query-processor/->honeysql called on something"
                          " already compiled to Honey SQL, or something unknown. See"
                          " metabase.driver.sql.query-processor/throw-double-compilation-error for more info.")}
           (error {:stages [{:source-table products
                             :expressions  [[:regex-match-first {:lib/expression-name "r"}
                                             (field :type/Text "title")
                                             "^a"]]
                             :fields       [[:expression {:base-type :type/Text} "r"]]}]}))))
  (testing "the fallback for a table whose columns are not known still reports what it cannot do"
    (is (= :metabase.lib.named-references/missing-metadata
           (:type (error {:stages [{:source-table orders, :joins [products-join]}
                                   {:aggregation [[:count {}]]}]}))))))

(deftest ^:parallel native-test
  (testing "a native query compiles to itself"
    (is (= {:query "select 1", :lib/type :mbql.stage/native}
           (compile-lite {:stages [{:native "select 1"}]}))))
  (testing "a stage on a native stage selects from it"
    (is (= {:query  (sql "SELECT COUNT(*) AS \"count\""
                         "FROM (select * from orders where total > 5) AS \"__mb_source\""
                         "WHERE \"__mb_source\".\"total\" > 10")
            :params nil}
           (compile-lite {:stages [{:native "select * from orders where total > 5;"}
                                   {:aggregation [[:count {}]]
                                    :filters     [[:> {} (field :type/Float "total") 10]]}]})))))

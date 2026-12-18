(ns metabase.query-processor.lite-test
  "Tests for the lite query processor. They run on the JVM and in ClojureScript, against the same expected SQL: MBQL
  with named references in, SQL for the generic `:sql` driver or for PostgreSQL out."
  (:require
   #?@(:clj
       ([metabase.query-processor.compile :as qp.compile]
        [metabase.query-processor.named-references :as qp.named-references]
        [metabase.test :as mt]
        [metabase.test.fixtures :as fixtures]))
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing #?(:clj use-fixtures)]]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase.driver :as driver]
   [metabase.driver.postgres]
   [metabase.driver.sql]
   [metabase.driver.util :as driver.u]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.test-metadata :as meta]
   [metabase.lib.test-util :as lib.tu]
   [metabase.query-processor.lite :as qp.lite]
   [metabase.query-processor.timezone :as qp.timezone]))

(comment metabase.driver.postgres/keep-me
         metabase.driver.sql/keep-me)

;;; only the comparison with the regular query processor needs the application database: its enterprise middleware
;;; reads it
#?(:clj (use-fixtures :once (fixtures/initialize :db)))

(def ^:private orders ["public" "orders"])

(def ^:private products ["public" "products"])

(def ^:private people ["public" "people"])

(def ^:private events
  "A table with temporal columns: a date `d`, a date and time `ts`, a date and time with a timezone `tstz`, and others
  that the queries name."
  ["public" "events"])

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
  "A database of `driver` that no application database has, with the features of the driver."
  [driver]
  (let [database {:lib/type :metadata/database, :id 2147483647, :engine driver}]
    (assoc database :features (driver.u/features driver database))))

(defn- printable-params
  "`compiled`, a compiled query, with each parameter that is not a string, a number or a boolean as its text. A date
  or a time is a parameter of a class of the platform, and its text is the same on both."
  [compiled]
  (m/update-existing compiled :params (fn [params]
                                        (some->> params
                                                 (map #(cond-> %
                                                         (not ((some-fn nil? string? number? boolean?) %)) str))))))

(defn- compile-for
  "Compile `named-query` for `driver` in the steps of the `mbql-compile` tool: the pre-pass, the lite preprocessing, the
  fallback for a table whose columns are not known, and compilation. `metadata` is optional barebones metadata, and
  `settings` are optional settings of the instance for the pre-pass. The parameters are [[printable-params]]."
  [driver named-query & [metadata settings]]
  (let [query (lib/named-references->query named-query (database driver) metadata settings)]
    (qp.lite/do-with-setup
     query
     (fn []
       (-> (qp.lite/preprocess query)
           lib/select-all-when-columns-unknown
           qp.lite/compile-preprocessed
           printable-params)))))

(defn- compile-lite
  "[[compile-for]] the generic `:sql` driver."
  [named-query & [metadata]]
  (compile-for :sql named-query metadata))

(defn- error-data
  "The `:type` and the message of the exception that `thunk` throws, or nil when it throws none."
  [thunk]
  (try
    (thunk)
    nil
    (catch #?(:clj Throwable :cljs :default) e
      {:type (:type (ex-data e)), :message (ex-message e)})))

(defn- error
  "The `:type` and the message of the exception that compiling `named-query` for the generic `:sql` driver throws, or
  nil when it compiles."
  [named-query & [metadata]]
  (error-data #(compile-lite named-query metadata)))

(defn- postgres-error
  "The `:type` and the message of the exception that compiling `named-query` for PostgreSQL throws, or nil when it
  compiles."
  [named-query & [metadata]]
  (error-data #(compile-for :postgres named-query metadata)))

#?(:clj
   (defn- regular-postgres-error
     "Like [[postgres-error]], with the regular query processor in place of the lite one."
     [named-query & [metadata]]
     (error-data #(qp.named-references/compile :postgres named-query metadata))))

(defn- sql
  "`parts` as one line of SQL."
  [& parts]
  (str/join " " parts))

(def ^:private orders-metadata
  "Barebones metadata for the table of orders, with the fingerprints that binning needs."
  {:fields [{:table "orders", :name "id", :base-type :type/Integer}
            {:table       "orders"
             :name        "total"
             :base-type   :type/Float
             :fingerprint {:type {:type/Number {:min 12.5, :max 187.25}}}}
            {:table       "orders"
             :name        "quantity"
             :base-type   :type/Integer
             :fingerprint {:type {:type/Number {:min 1, :max 97}}}}
            {:table       "orders"
             :name        "discount"
             :base-type   :type/Float
             :fingerprint {:type {:type/Number {:min 0.17, :max 61.7}}}}]})

(def ^:private pivot-stage
  "A stage that counts the orders by status and by channel, as a pivot with the statuses as rows and the channels as
  columns."
  {:source-table orders
   :aggregation  [[:count {}]]
   :breakout     [(field :type/Text "status" {:lib/uuid "00000000-0000-4000-8000-000000000001"})
                  (field :type/Text "channel" {:lib/uuid "00000000-0000-4000-8000-000000000002"})]
   :pivot        {:rows    ["00000000-0000-4000-8000-000000000001"]
                  :columns ["00000000-0000-4000-8000-000000000002"]}})

(def ^:private queries
  "Queries that the lite query processor compiles for the generic `:sql` driver, each with the SQL and the parameters
  that it compiles to. `:metadata` is barebones metadata for a query that needs some."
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
                "FROM \"public\".\"orders\"")}

   "a cumulative sum and a cumulative count are window functions over the rows of an inner query: the total runs
   along the last breakout, and starts again for each value of the breakouts before it"
   {:query {:stages [{:source-table orders
                      :aggregation  [[:cum-sum {:name "running_total"} (field :type/Float "total")]
                                     [:cum-count {:name "running_count"}]]
                      :breakout     [(field :type/Text "status")
                                     (field :type/Integer "quantity")]}]}
    :sql   (let [window (sql "OVER (PARTITION BY \"__mb_source\".\"status\""
                             "ORDER BY \"__mb_source\".\"status\" ASC, \"__mb_source\".\"quantity\" ASC"
                             "ROWS UNBOUNDED PRECEDING)")]
             (sql "SELECT \"__mb_source\".\"status\" AS \"status\", \"__mb_source\".\"quantity\" AS \"quantity\","
                  "SUM(SUM(\"__mb_source\".\"total\"))" window "AS \"running_total\","
                  "SUM(COUNT(*))" window "AS \"running_count\""
                  "FROM (SELECT \"public\".\"orders\".\"status\" AS \"status\","
                  "\"public\".\"orders\".\"quantity\" AS \"quantity\", \"public\".\"orders\".\"total\" AS \"total\""
                  "FROM \"public\".\"orders\") AS \"__mb_source\""
                  "GROUP BY \"__mb_source\".\"status\", \"__mb_source\".\"quantity\""
                  "ORDER BY \"__mb_source\".\"status\" ASC, \"__mb_source\".\"quantity\" ASC"))}

   "binning, with the minimum and the maximum of each column from the fingerprint in the metadata: 10 bins from 12.5
   to 187.25 are 20 wide and start at 0, a width that the query gives is kept as it is written, and the default
   strategy makes 8 bins"
   {:query    {:stages [{:source-table orders
                         :aggregation  [[:count {}]]
                         :breakout     [(field :type/Float "total" {:binning {:strategy :num-bins, :num-bins 10}})
                                        (field :type/Integer "quantity" {:binning {:strategy :bin-width, :bin-width 5}})
                                        (field :type/Float "discount" {:binning {:strategy :default}})]}]}
    :metadata orders-metadata
    :sql      (let [total    "FLOOR(\"public\".\"orders\".\"total\" / 20.0) * 20.0"
                    quantity "FLOOR(\"public\".\"orders\".\"quantity\" / 5) * 5"
                    discount "FLOOR(\"public\".\"orders\".\"discount\" / 10.0) * 10.0"]
                (sql "SELECT" total "AS \"total\"," quantity "AS \"quantity\"," discount "AS \"discount\","
                     "COUNT(*) AS \"count\""
                     "FROM \"public\".\"orders\""
                     (str "GROUP BY " total ", " quantity ", " discount)
                     (str "ORDER BY " total " ASC, " quantity " ASC, " discount " ASC")))}

   "a filter on a binned column narrows its bins: 10 bins from 50 to 150 are 10 wide and start at 50. An order by on
   the column is an order by on its bins"
   {:query    {:stages [{:source-table orders
                         :aggregation  [[:count {}]]
                         :breakout     [(field :type/Float "total" {:binning {:strategy :num-bins, :num-bins 10}})]
                         :filters      [[:between {} (field :type/Float "total") 50 150]]
                         :order-by     [[:desc {} (field :type/Float "total")]]}]}
    :metadata orders-metadata
    :sql      (let [total "(FLOOR((\"public\".\"orders\".\"total\" - 50.0) / 10.0) * 10.0) + 50.0"]
                (sql "SELECT" total "AS \"total\", COUNT(*) AS \"count\""
                     "FROM \"public\".\"orders\""
                     "WHERE \"public\".\"orders\".\"total\" BETWEEN 50 AND 150"
                     "GROUP BY" total
                     "ORDER BY" total "DESC"))}

   "a pivot is one query for each group of breakouts that it totals, in a UNION ALL: the generic driver has no
   GROUPING SETS"
   {:query {:stages [pivot-stage]}
    :sql   (let [select (fn [status channel grouping]
                          (sql "SELECT" status "AS \"status\"," channel "AS \"channel\","
                               grouping "AS \"pivot-grouping\", COUNT(*) AS \"count\""
                               "FROM \"public\".\"orders\""))
                 status  "\"public\".\"orders\".\"status\""
                 channel "\"public\".\"orders\".\"channel\""]
             (sql "SELECT * FROM"
                  (str "(" (select status channel 0)) "GROUP BY" (str status ",") channel
                  "UNION ALL" (select "NULL" channel 1) "GROUP BY" channel
                  "UNION ALL" (select status "NULL" 2) "GROUP BY" status
                  "UNION ALL" (str (select "NULL" "NULL" 3) ")") "AS \"__mb_pivot_result\""
                  "ORDER BY \"pivot-grouping\" DESC, \"status\" ASC, \"channel\" ASC"))}})

(def ^:private postgres-queries
  "Queries that the lite query processor compiles for PostgreSQL, each with the SQL and the parameters that it
  compiles to. `:metadata` is barebones metadata for a query that needs some."
  {"expressions that PostgreSQL has its own SQL for: a regular expression, a part of a string, a cast to text, and a
   cast to a float, which is DOUBLE PRECISION"
   {:query  {:stages [{:source-table people
                       :expressions  [[:regex-match-first {:lib/expression-name "zip5"} (field :type/Text "zip") "^[0-9]{5}"]
                                      [:split-part {:lib/expression-name "email_user"} (field :type/Text "email") "@" 1]
                                      [:text {:lib/expression-name "id_text"} (field :type/Integer "id")]
                                      [:float {:lib/expression-name "zip_float"} (field :type/Text "zip")]]
                       :fields       [[:expression {:base-type :type/Text} "zip5"]
                                      [:expression {:base-type :type/Text} "email_user"]
                                      [:expression {:base-type :type/Text} "id_text"]
                                      [:expression {:base-type :type/Float} "zip_float"]]}]}
    :sql    (sql "SELECT substring(\"public\".\"people\".\"zip\" FROM ?) AS \"zip5\","
                 "CASE WHEN 1 < ? THEN ? ELSE SPLIT_PART(\"public\".\"people\".\"email\", ?, 1) END AS \"email_user\","
                 "CAST(\"public\".\"people\".\"id\" AS TEXT) AS \"id_text\","
                 "CAST(\"public\".\"people\".\"zip\" AS DOUBLE PRECISION) AS \"zip_float\""
                 "FROM \"public\".\"people\""
                 "LIMIT 1048575")
    :params ["^[0-9]{5}" 1 "" "@"]}

   "division casts to DOUBLE PRECISION"
   {:query {:stages [{:source-table orders
                      :expressions  [[:/ {:lib/expression-name "unit_price"}
                                      (field :type/Float "total")
                                      (field :type/Integer "quantity")]]
                      :fields       [[:expression {:base-type :type/Float} "unit_price"]]}]}
    :sql   (sql "SELECT CAST(\"public\".\"orders\".\"total\" AS DOUBLE PRECISION)"
                "/ NULLIF(CAST(\"public\".\"orders\".\"quantity\" AS DOUBLE PRECISION), 0.0) AS \"unit_price\""
                "FROM \"public\".\"orders\""
                "LIMIT 1048575")}

   "the host, the domain, the subdomain and the path of a URL are regular expressions"
   {:query  {:stages [{:source-table people
                       :expressions  [[:host {:lib/expression-name "site_host"} (field :type/Text "website")]]
                       :fields       [[:expression {:base-type :type/Text} "site_host"]]
                       :filters      [[:= {} [:domain {} (field :type/Text "email")] "metabase"]
                                      [:not-null {} [:subdomain {} (field :type/Text "website")]]
                                      [:starts-with {} [:path {} (field :type/Text "website")] "/docs"]]}]}
    :sql    (sql "SELECT substring(\"public\".\"people\".\"website\" FROM ?) AS \"site_host\""
                 "FROM \"public\".\"people\""
                 "WHERE (substring(\"public\".\"people\".\"email\" FROM ?) = ?)"
                 "AND (substring(\"public\".\"people\".\"website\" FROM ?) IS NOT NULL)"
                 "AND (substring(\"public\".\"people\".\"website\" FROM ?) LIKE ?)"
                 "LIMIT 1048575")
    :params ["(?<=@|//|\\.|^)(?!www\\.)[^@\\.:/?#]+\\.(?:[^@\\.:/?#]{1,3}\\.)?[^@\\.:/?#]+(?=[:/?#].*$|$)"
             (str "(?<=@|//|\\.|^)(?!www\\.)[^@\\.:/?#]+"
                  "(?=\\.[^@\\.:/?#]{1,3}\\.[^@\\.:/?#]+(?:[:/?#].*)?$|\\.[^@\\.:/?#]+(?:[:/?#].*)?$)")
             "metabase"
             (str "(?<=@|//|\\.|^)(?!www\\.)(?![^\\.:/?#]+\\.(?:[^\\.:/?#]{1,3}\\.)?[^\\.:/?#]+(?:[:/?#].*)?$)"
                  "[^\\.:/?#]+(?=\\.)")
             "(?<=\\.[^/]{1,10})/[^#?]*"
             "/docs%"]}

   "a median is a continuous percentile, and PostgreSQL also has the discrete percentiles that the generic driver
   rejects"
   {:query {:stages [{:source-table orders
                      :aggregation  [[:median {} (field :type/Float "total")]
                                     [:median {:percentile-type :discrete} (field :type/Float "total")]
                                     [:percentile {:percentile-type :discrete} (field :type/Float "total") 0.9]]}]}
    :sql   (sql "SELECT PERCENTILE_CONT(0.5) within group (order by \"public\".\"orders\".\"total\") AS \"median\","
                "PERCENTILE_DISC(0.5) within group (order by \"public\".\"orders\".\"total\") AS \"median_2\","
                "PERCENTILE_DISC(0.9) within group (order by \"public\".\"orders\".\"total\") AS \"percentile\""
                "FROM \"public\".\"orders\"")}

   "LIKE has no ESCAPE clause, because the backslash is the escape character of PostgreSQL already, and an IP address
   is cast to inet"
   {:query  {:stages [{:source-table ["public" "events"]
                       :aggregation  [[:count {}]]
                       :filters      [[:contains {:case-sensitive false} (field :type/Text "agent") "bot"]
                                      [:= {} (field :type/IPAddress "ip") "192.168.1.1"]]}]}
    :sql    (sql "SELECT COUNT(*) AS \"count\" FROM \"public\".\"events\""
                 "WHERE (LOWER(\"public\".\"events\".\"agent\") LIKE ?)"
                 "AND (\"public\".\"events\".\"ip\" = CAST(? AS inet))")
    :params ["%bot%" "192.168.1.1"]}

   "a stage that another stage reads from is a common table expression"
   {:query {:stages [{:source-table orders
                      :aggregation  [[:sum {:name "revenue"} (field :type/Float "total")]]
                      :breakout     [(field :type/Integer "product_id")]}
                     {:filters [[:> {} (field :type/Float "revenue") 1000]]}]}
    :sql   (sql "WITH \"__mb_stage_0\" AS"
                "(SELECT \"public\".\"orders\".\"product_id\" AS \"product_id\","
                "SUM(\"public\".\"orders\".\"total\") AS \"revenue\""
                "FROM \"public\".\"orders\""
                "GROUP BY \"public\".\"orders\".\"product_id\""
                "ORDER BY \"public\".\"orders\".\"product_id\" ASC)"
                "SELECT \"__mb_source\".\"product_id\" AS \"product_id\", \"__mb_source\".\"revenue\" AS \"revenue\""
                "FROM \"__mb_stage_0\" AS \"__mb_source\""
                "WHERE \"__mb_source\".\"revenue\" > 1000")}

   "a cumulative sum is a window function over the rows of a common table expression, along its one breakout"
   {:query {:stages [{:source-table orders
                      :aggregation  [[:cum-sum {} (field :type/Float "total")]]
                      :breakout     [(field :type/Integer "quantity")]}]}
    :sql   (sql "WITH \"__mb_stage_0\" AS"
                "(SELECT \"public\".\"orders\".\"quantity\" AS \"quantity\", \"public\".\"orders\".\"total\" AS \"total\""
                "FROM \"public\".\"orders\")"
                "SELECT \"__mb_source\".\"quantity\" AS \"quantity\","
                "SUM(SUM(\"__mb_source\".\"total\"))"
                "OVER (ORDER BY \"__mb_source\".\"quantity\" ASC ROWS UNBOUNDED PRECEDING) AS \"sum\""
                "FROM \"__mb_stage_0\" AS \"__mb_source\""
                "GROUP BY \"__mb_source\".\"quantity\""
                "ORDER BY \"__mb_source\".\"quantity\" ASC")}

   "binning with a fingerprint from the metadata, as for the generic driver"
   {:query    {:stages [{:source-table orders
                         :aggregation  [[:count {}]]
                         :breakout     [(field :type/Float "total" {:binning {:strategy :num-bins, :num-bins 10}})]
                         :filters      [[:between {} (field :type/Float "total") 50 150]]}]}
    :metadata orders-metadata
    :sql      (let [total "(FLOOR((\"public\".\"orders\".\"total\" - 50.0) / 10.0) * 10.0) + 50.0"]
                (sql "SELECT" total "AS \"total\", COUNT(*) AS \"count\""
                     "FROM \"public\".\"orders\""
                     "WHERE \"public\".\"orders\".\"total\" BETWEEN 50 AND 150"
                     "GROUP BY" total
                     "ORDER BY" total "ASC"))}

   "a pivot is one query with GROUPING SETS: one set for each group of breakouts that it totals"
   {:query {:stages [pivot-stage]}
    :sql   (let [status   "\"public\".\"orders\".\"status\""
                 channel  "\"public\".\"orders\".\"channel\""
                 grouping (str "GROUPING(" channel ", " status ")")]
             (sql "SELECT" status "AS \"status\"," channel "AS \"channel\","
                  grouping "AS \"pivot-grouping\", COUNT(*) AS \"count\""
                  "FROM \"public\".\"orders\""
                  (str "GROUP BY GROUPING SETS ((" status ", " channel "), (" channel "), (" status "), ())")
                  "ORDER BY" grouping "DESC," status "ASC," channel "ASC"))}})

(defn- event-count
  "A query that counts the events that pass `filters`."
  [& filters]
  {:stages [{:source-table events
             :aggregation  [[:count {}]]
             :filters      (vec filters)}]})

(defn- event-column
  "The SQL of column `column-name` of the table of events."
  [column-name]
  (str "\"public\".\"events\".\"" column-name "\""))

(defn- counted-by
  "The SQL of a query that counts the events by breakouts. `expressions-and-aliases` are the SQL of each breakout and
  the alias that it is selected under."
  [& expressions-and-aliases]
  (let [breakouts   (partition 2 expressions-and-aliases)
        expressions (map first breakouts)
        selected    (concat (map (fn [[expression column-alias]]
                                   (str expression " AS \"" column-alias "\""))
                                 breakouts)
                            ["COUNT(*) AS \"count\""])]
    (sql "SELECT" (str/join ", " selected)
         "FROM \"public\".\"events\""
         "GROUP BY" (str/join ", " expressions)
         "ORDER BY" (str/join ", " (map #(str % " ASC") expressions)))))

(def ^:private count-of-events
  "The SQL of a query that counts the events, up to its WHERE clause."
  "SELECT COUNT(*) AS \"count\" FROM \"public\".\"events\" WHERE")

(def ^:private postgres-temporal-queries
  "Queries on dates and times that the lite query processor compiles for PostgreSQL with the default settings: the
  report timezone is UTC, and a week starts on Sunday. A date or a time is a parameter, written here as its text."
  {"a breakout by month truncates a date and time, and truncates a date and casts it back to a date. A date and time
   with no temporal unit is grouped by day"
   {:query {:stages [{:source-table events
                      :aggregation  [[:count {}]]
                      :breakout     [(field :type/DateTime "ts" {:temporal-unit :month})
                                     (field :type/Date "d" {:temporal-unit :month})
                                     (field :type/DateTime "at")]}]}
    :sql   (counted-by (str "DATE_TRUNC('month', " (event-column "ts") ")") "ts"
                       (str "CAST(DATE_TRUNC('month', " (event-column "d") ") AS date)") "d"
                       (str "CAST(" (event-column "at") " AS date)") "at")}

   "a part of a date is extracted as an integer. PostgreSQL counts the days of the week from Sunday as 0, and
   Metabase from the day that starts the week as 1. PostgreSQL starts a week on Monday, so a week that starts on
   Sunday is the week of the next day, less a day"
   {:query {:stages [{:source-table events
                      :aggregation  [[:count {}]]
                      :breakout     [(field :type/Date "d" {:temporal-unit :day-of-week})
                                     (field :type/DateTime "ts" {:temporal-unit :week})
                                     (field :type/DateTimeWithLocalTZ "tstz" {:temporal-unit :hour-of-day})]}]}
    :sql   (counted-by (str "(CAST(extract(dow from " (event-column "d") ") AS integer) + 1)") "d"
                       (str "(DATE_TRUNC('week', (" (event-column "ts") " + INTERVAL '1 day')) + INTERVAL '-1 day')") "ts"
                       (str "CAST(extract(hour from " (event-column "tstz") ") AS integer)") "tstz")}

   "a date is compared with a date column as it is. Compared with a date and time column, it is the day: from its
   midnight up to the next one, in the report timezone when the column has a timezone"
   {:query  (event-count [:= {} (field :type/Date "d") "2024-03-10"]
                         [:= {} (field :type/DateTime "ts") "2024-03-10"]
                         [:= {} (field :type/DateTimeWithLocalTZ "tstz") "2024-03-10"])
    :sql    (sql count-of-events
                 (str "(" (event-column "d") " = ?)")
                 (str "AND (" (event-column "ts") " >= ?) AND (" (event-column "ts") " < ?)")
                 (str "AND (" (event-column "tstz") " >= ?) AND (" (event-column "tstz") " < ?)"))
    :params ["2024-03-10" "2024-03-10T00:00" "2024-03-11T00:00" "2024-03-10T00:00Z" "2024-03-11T00:00Z"]}

   "a date and time is compared as a value of the class of the column: local, with the offset of the report
   timezone, or a time"
   {:query  (event-count [:> {} (field :type/DateTime "ts") "2024-03-10T14:30:00"]
                         [:< {} (field :type/DateTimeWithLocalTZ "tstz") "2024-03-10T14:30:00"]
                         [:between {} (field :type/Date "d") "2024-03-10" "2024-03-20"]
                         [:> {} (field :type/Time "t") "14:30"]
                         [:< {} (field :type/TimeWithLocalTZ "ttz") "14:30"])
    :sql    (sql count-of-events
                 (str "(" (event-column "ts") " > ?)")
                 (str "AND (" (event-column "tstz") " < ?)")
                 (str "AND " (event-column "d") " BETWEEN ? AND ?")
                 (str "AND (" (event-column "t") " > ?)")
                 (str "AND (" (event-column "ttz") " < ?)"))
    :params ["2024-03-10T14:30" "2024-03-10T14:30Z" "2024-03-10" "2024-03-20" "14:30" "14:30Z"]}

   "a filter on a bucketed column is a filter on the column itself: equal to a month is from the first day of the
   month up to the first day of the next, and before a week is before the Sunday that starts it"
   {:query  (event-count [:= {} (field :type/DateTime "ts" {:temporal-unit :month}) "2024-03-10"]
                         [:< {} (field :type/Date "d" {:temporal-unit :week}) "2024-03-13"])
    :sql    (sql count-of-events
                 (str "(" (event-column "ts") " >= ?) AND (" (event-column "ts") " < ?)")
                 (str "AND (" (event-column "d") " < ?)"))
    :params ["2024-03-01T00:00" "2024-04-01T00:00" "2024-03-10"]}

   "a relative date is worked out by the database, from its clock: the last 30 days are from the day 30 days ago
   up to today, and this month is from its first day up to the first day of the next"
   {:query (event-count [:time-interval {} (field :type/DateTime "ts") -30 :day]
                        [:time-interval {} (field :type/Date "d") :current :month]
                        [:> {} (field :type/DateTimeWithLocalTZ "tstz") [:now {}]])
    :sql   (sql count-of-events
                (str "(" (event-column "ts") " >= CAST(CAST((NOW() + INTERVAL '-30 day') AS date) AS timestamptz))")
                (str "AND (" (event-column "ts") " < CAST(CAST(NOW() AS date) AS timestamptz))")
                (str "AND (" (event-column "d") " >= DATE_TRUNC('month', NOW()))")
                (str "AND (" (event-column "d") " < DATE_TRUNC('month', (NOW() + INTERVAL '1 month')))")
                (str "AND (" (event-column "tstz") " > NOW())"))}

   "expressions on dates and times: a difference in days, an interval, a timezone, a week of the year that starts
   with January 1 and a Unix timestamp. The divisors are floats, so that the division is not an integer one"
   {:query  {:stages [{:source-table events
                       :expressions  [[:datetime-diff {:lib/expression-name "days"}
                                       (field :type/DateTime "ts")
                                       (field :type/Date "d")
                                       :day]
                                      [:datetime-add {:lib/expression-name "later"} (field :type/DateTime "ts") 2 :hour]
                                      [:convert-timezone {:lib/expression-name "seoul"}
                                       (field :type/DateTimeWithLocalTZ "tstz")
                                       "Asia/Seoul"]
                                      [:convert-timezone {:lib/expression-name "from_date"} "2024-03-10" "Asia/Seoul" "UTC"]
                                      [:get-week {:lib/expression-name "week"} (field :type/DateTime "ts") :us]
                                      [:datetime {:lib/expression-name "at", :mode :unix-milliseconds}
                                       (field :type/Integer "n")]]
                       :fields       [[:expression {:base-type :type/Integer} "days"]
                                      [:expression {:base-type :type/DateTime} "later"]
                                      [:expression {:base-type :type/DateTime} "seoul"]
                                      [:expression {:base-type :type/DateTime} "from_date"]
                                      [:expression {:base-type :type/Integer} "week"]
                                      [:expression {:base-type :type/DateTime} "at"]]}]}
    :sql    (sql (str "SELECT (CAST(" (event-column "d") " AS DATE) - CAST(" (event-column "ts") " AS DATE)) AS \"days\",")
                 (str "(" (event-column "ts") " + INTERVAL '2 hour') AS \"later\",")
                 (str "TIMEZONE(?, " (event-column "tstz") ") AS \"seoul\",")
                 "TIMEZONE(?, TIMEZONE(?, CAST(? AS timestamp))) AS \"from_date\","
                 (str "CAST(1 + CEIL(((CAST(extract(doy from " (event-column "ts") ") AS integer)")
                 (str "- (8 - (CAST(extract(dow from DATE_TRUNC('year', " (event-column "ts") ")) AS integer) + 1)))")
                 "/ 7.0)) AS BIGINT) AS \"week\","
                 (str "TO_TIMESTAMP(" (event-column "n") " / 1000.0) AS \"at\"")
                 "FROM \"public\".\"events\""
                 "LIMIT 1048575")
    :params ["Asia/Seoul" "Asia/Seoul" "UTC" "2024-03-10"]}

   "a date and time inside an expression is parsed too, and Lib knows the type of the parsed value: it works out the
   type of an aggregation that another stage reads"
   {:query  {:stages [{:source-table events
                       :aggregation  [[:max {} [:datetime-add {} "2024-03-10T14:30:00" 2 :hour]]]
                       :breakout     [(field :type/Text "cat")]}
                      {:filters [[:not-null {} (field :type/DateTime "max")]]}]}
    :sql    (sql "WITH \"__mb_stage_0\" AS"
                 (str "(SELECT " (event-column "cat") " AS \"cat\",")
                 "MAX((CAST(? AS timestamp) + INTERVAL '2 hour')) AS \"max\""
                 "FROM \"public\".\"events\""
                 "GROUP BY" (event-column "cat")
                 "ORDER BY" (str (event-column "cat") " ASC)")
                 "SELECT \"__mb_source\".\"cat\" AS \"cat\", \"__mb_source\".\"max\" AS \"max\""
                 "FROM \"__mb_stage_0\" AS \"__mb_source\""
                 "WHERE \"__mb_source\".\"max\" IS NOT NULL")
    :params ["2024-03-10T14:30"]}

   "a Unix timestamp in nanoseconds is divided by a float that the JVM writes with an exponent"
   {:query {:stages [{:source-table events
                      :expressions  [[:datetime {:lib/expression-name "at", :mode :unix-nanoseconds}
                                      (field :type/Integer "n")]]
                      :fields       [[:expression {:base-type :type/DateTime} "at"]]}]}
    :sql   (sql (str "SELECT TO_TIMESTAMP(" (event-column "n") " / 1.0E9) AS \"at\"")
                "FROM \"public\".\"events\""
                "LIMIT 1048575")}})

(def ^:private driver->queries
  {:sql      queries
   :postgres (merge postgres-queries postgres-temporal-queries)})

(deftest ^:parallel compile-test
  (doseq [[driver driver-queries]                                          driver->queries
          [description {:keys [query metadata params], expected-sql :sql}] driver-queries]
    (testing (str driver ": " description)
      (is (= {:query expected-sql, :params (seq params)}
             (compile-for driver query metadata))))))

(deftest ^:parallel compile-is-preprocess-then-compile-test
  (testing "compile does the two steps, without the fallback for a table whose columns are not known"
    (let [query (lib/named-references->query
                 {:stages [{:source-table orders
                            :aggregation  [[:count {}]]}]}
                 (database :sql))]
      (is (= {:query "SELECT COUNT(*) AS \"count\" FROM \"public\".\"orders\"", :params nil}
             (qp.lite/compile query))))))

#?(:clj
   (deftest ^:parallel same-sql-as-the-regular-query-processor-test
     (testing "the lite list of middleware gives the SQL that the regular query processor gives"
       (doseq [[driver driver-queries]                driver->queries
               [description {:keys [query metadata]}] driver-queries]
         (testing (str driver ": " description)
           (is (= (printable-params (qp.named-references/compile driver query metadata))
                  (compile-for driver query metadata))))))))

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

(defn- do-with-settings
  "Call `thunk` with `settings`, the `:report-timezone` and the `:start-of-week` of a query with named references, as
  the settings of the instance too. On the JVM the query processor reads them from there, so the test that calls this
  cannot run in parallel with others. In ClojureScript they only come with the query, and this just calls `thunk`."
  [settings thunk]
  #?(:clj  (mt/with-temporary-setting-values [report-timezone (:report-timezone settings)
                                              start-of-week   (:start-of-week settings :sunday)]
             (thunk))
     :cljs (do
             settings
             (thunk))))

(def ^:private queries-with-settings
  "Queries whose SQL depends on the report timezone or on the day that starts the week, each with its `:settings`,
  its `:driver`, and the SQL and the parameters that it compiles to."
  {"a date or a time that names no zone is in the report timezone: a day has the offset of its first midnight there,
   also on the day that the offset changes, and a time of day has the offset of its date. A time with no date stays a
   local time, because the offset depends on the date"
   {:settings {:report-timezone "America/New_York"}
    :query    (event-count [:= {} (field :type/DateTimeWithLocalTZ "tstz") "2024-03-10"]
                           [:> {} (field :type/DateTimeWithLocalTZ "tstz") "2024-07-10T14:30:00"]
                           [:< {} (field :type/TimeWithLocalTZ "ttz") "14:30"])
    :sql      (sql count-of-events
                   (str "(" (event-column "tstz") " >= ?) AND (" (event-column "tstz") " < ?)")
                   (str "AND (" (event-column "tstz") " > ?)")
                   (str "AND (" (event-column "ttz") " < ?)"))
    :params   ["2024-03-10T00:00-05:00" "2024-03-11T00:00-05:00" "2024-07-10T14:30-04:00" "14:30"]}

   "a report timezone with an offset that is not a whole hour, and no daylight saving time"
   {:settings {:report-timezone "Asia/Kolkata"}
    :query    (event-count [:between {} (field :type/DateTimeWithLocalTZ "tstz") "2024-03-10" "2024-03-12"])
    :sql      (sql count-of-events (str "(" (event-column "tstz") " >= ?) AND (" (event-column "tstz") " < ?)"))
    :params   ["2024-03-10T00:00+05:30" "2024-03-13T00:00+05:30"]}

   "a local time that the report timezone skips moves forward by the hour that it skips"
   {:settings {:report-timezone "America/New_York"}
    :query    (event-count [:> {} (field :type/DateTimeWithLocalTZ "tstz") "2024-03-10T02:30:00"])
    :sql      (sql count-of-events (str (event-column "tstz") " > ?"))
    :params   ["2024-03-10T03:30-04:00"]}

   "a column with no timezone is compared with a local date and time, whatever the report timezone is"
   {:settings {:report-timezone "America/New_York"}
    :query    (event-count [:> {} (field :type/DateTime "ts") "2024-07-10T14:30:00"])
    :sql      (sql count-of-events (str (event-column "ts") " > ?"))
    :params   ["2024-07-10T14:30"]}

   "the generic driver cannot set the timezone of a session, so it has no report timezone, and takes UTC"
   {:settings {:report-timezone "America/New_York"}
    :driver   :sql
    :query    (event-count [:= {} (field :type/DateTimeWithLocalTZ "tstz") "2024-03-10"])
    :sql      (sql count-of-events (str "(" (event-column "tstz") " >= ?) AND (" (event-column "tstz") " < ?)"))
    :params   ["2024-03-10T00:00Z" "2024-03-11T00:00Z"]}

   "a week that starts on Monday is the week of PostgreSQL. Monday is then day 1 of the week, so the day that
   PostgreSQL counts from Sunday as 0 moves by 5 more, around 7. Before a week is before its Monday"
   {:settings {:start-of-week :monday}
    :query    {:stages [{:source-table events
                         :aggregation  [[:count {}]]
                         :breakout     [(field :type/DateTime "ts" {:temporal-unit :week})
                                        (field :type/Date "d" {:temporal-unit :day-of-week})]
                         :filters      [[:< {} (field :type/Date "at" {:temporal-unit :week}) "2024-03-13"]]}]}
    :sql      (let [week        (str "DATE_TRUNC('week', " (event-column "ts") ")")
                    day-of-week (str "((((CAST(extract(dow from " (event-column "d") ") AS integer) + 1) + 5) % 7) + 1)")]
                (sql "SELECT" week "AS \"ts\"," day-of-week "AS \"d\", COUNT(*) AS \"count\""
                     "FROM \"public\".\"events\""
                     "WHERE" (event-column "at") "< ?"
                     "GROUP BY" (str week ", " day-of-week)
                     "ORDER BY" week "ASC," day-of-week "ASC"))
    :params   ["2024-03-11"]}

   "a week that starts on Wednesday is the week of the day 5 days later, less 5 days, and the day of the week moves
   by 3 more"
   {:settings {:start-of-week :wednesday}
    :query    {:stages [{:source-table events
                         :aggregation  [[:count {}]]
                         :breakout     [(field :type/DateTime "ts" {:temporal-unit :week})
                                        (field :type/Date "d" {:temporal-unit :day-of-week})]
                         :filters      [[:< {} (field :type/Date "at" {:temporal-unit :week}) "2024-03-13"]]}]}
    :sql      (let [week        (str "(DATE_TRUNC('week', (" (event-column "ts") " + INTERVAL '5 day')) + INTERVAL '-5 day')")
                    day-of-week (str "((((CAST(extract(dow from " (event-column "d") ") AS integer) + 1) + 3) % 7) + 1)")]
                (sql "SELECT" week "AS \"ts\"," day-of-week "AS \"d\", COUNT(*) AS \"count\""
                     "FROM \"public\".\"events\""
                     "WHERE" (event-column "at") "< ?"
                     "GROUP BY" (str week ", " day-of-week)
                     "ORDER BY" week "ASC," day-of-week "ASC"))
    ;; 2024-03-13 is a Wednesday
    :params   ["2024-03-13"]}

   "the name of a day of the week depends on the day that starts the week: with Monday, day 1 is Monday"
   {:settings {:start-of-week :monday}
    :query    {:stages [{:source-table events
                         :expressions  [[:day-name {:lib/expression-name "day"}
                                         [:get-day-of-week {} (field :type/Date "d")]]]
                         :fields       [[:expression {:base-type :type/Text} "day"]]}]}
    :sql      (let [day-of-week (str "((((CAST(extract(dow from " (event-column "d") ") AS integer) + 1) + 5) % 7) + 1)")]
                (sql "SELECT CASE"
                     (str/join " " (map (fn [n]
                                          (str "WHEN " day-of-week " = " n " THEN ?"))
                                        (range 1 8)))
                     "END AS \"day\""
                     "FROM \"public\".\"events\""
                     "LIMIT 1048575"))
    :params   ["Monday" "Tuesday" "Wednesday" "Thursday" "Friday" "Saturday" "Sunday"]}})

;;; not parallel: see [[do-with-settings]]
(deftest settings-test
  (doseq [[description {:keys [settings driver query params], expected-sql :sql}] queries-with-settings
          :let [driver (or driver :postgres)]]
    (testing description
      (do-with-settings
       settings
       (fn []
         (is (= {:query expected-sql, :params (seq params)}
                (compile-for driver query nil settings)))
         #?(:clj
            (testing "the regular query processor gives the same"
              (is (= {:query expected-sql, :params (seq params)}
                     (printable-params (qp.named-references/compile driver query)))))))))))

(defn- compile-at
  "[[compile-for]] with the clock pinned to `instant`, an ISO-8601 instant."
  [instant driver named-query & [settings]]
  (qp.timezone/do-with-pinned-now (t/instant instant) #(compile-for driver named-query nil settings)))

(deftest ^:parallel pinned-now-test
  (let [query (event-count [:> {} (field :type/DateTimeWithLocalTZ "tstz") [:now {}]]
                           [:time-interval {} (field :type/DateTime "ts") -30 :day])]
    (testing "with the clock pinned, the SQL has the pinned moment where it would call the clock of the database"
      (let [now "timestamp with time zone '2024-06-17 12:00:00.000 +00:00'"]
        (is (= {:query  (sql count-of-events
                             (str "(" (event-column "tstz") " > " now ")")
                             (str "AND (" (event-column "ts") " >= CAST(CAST((" now " + INTERVAL '-30 day') AS date)"
                                  " AS timestamptz))")
                             (str "AND (" (event-column "ts") " < CAST(CAST(" now " AS date) AS timestamptz))"))
                :params nil}
               (compile-at "2024-06-17T12:00:00Z" :postgres query)))
        #?(:clj
           (testing "the regular query processor gives the same"
             (is (= (compile-at "2024-06-17T12:00:00Z" :postgres query)
                    (printable-params
                     (qp.timezone/do-with-pinned-now (t/instant "2024-06-17T12:00:00Z")
                                                     #(qp.named-references/compile :postgres query)))))))))
    (testing "the clock of the generic driver has no timezone, so the pinned moment is a local date and time"
      (is (= {:query  (sql count-of-events (str (event-column "tstz") " > timestamp '2024-06-17 12:00:00.000'"))
              :params nil}
             (compile-at "2024-06-17T12:00:00Z" :sql (event-count [:> {}
                                                                   (field :type/DateTimeWithLocalTZ "tstz")
                                                                   [:now {}]])))))
    (testing "a moment with a fraction of a second keeps its milliseconds"
      (is (= {:query  (sql count-of-events
                           (str (event-column "tstz") " > timestamp with time zone '2024-12-31 23:59:59.987 +00:00'"))
              :params nil}
             (compile-at "2024-12-31T23:59:59.987654Z" :postgres (event-count [:> {}
                                                                               (field :type/DateTimeWithLocalTZ "tstz")
                                                                               [:now {}]])))))))

;;; not parallel: see [[do-with-settings]]
(deftest pinned-now-in-the-report-timezone-test
  (testing "the pinned moment is written in the report timezone, with its offset at that moment"
    (doseq [[instant expected] {"2024-06-17T12:00:00Z" "timestamp with time zone '2024-06-17 08:00:00.000 -04:00'"
                                ;; the last second before the offset changes, and the first one after
                                "2024-03-10T06:59:59Z" "timestamp with time zone '2024-03-10 01:59:59.000 -05:00'"
                                "2024-03-10T07:00:00Z" "timestamp with time zone '2024-03-10 03:00:00.000 -04:00'"}]
      (testing instant
        (let [settings {:report-timezone "America/New_York"}
              query    (event-count [:> {} (field :type/DateTimeWithLocalTZ "tstz") [:now {}]])]
          (do-with-settings
           settings
           (fn []
             (is (= {:query (sql count-of-events (str (event-column "tstz") " > " expected)), :params nil}
                    (compile-at instant :postgres query settings))))))))))

(deftest ^:parallel inline-parameters-test
  (testing "with the parameters inline, a date or a time is a literal of the SQL type of its class"
    (let [query    (event-count [:= {} (field :type/Date "d") "2024-03-10"]
                                [:> {} (field :type/DateTime "ts") "2024-03-10T14:30:15.5"]
                                [:> {} (field :type/DateTimeWithLocalTZ "tstz") "2024-03-10T14:30:00-05:00"]
                                [:> {} (field :type/DateTimeWithZoneID "tzid") "2024-03-10T14:30:00"]
                                [:> {} (field :type/Time "t") "14:30"]
                                [:> {} (field :type/TimeWithLocalTZ "ttz") "14:30:15+02:00"])
          expected {:query  (sql count-of-events
                                 (str "(" (event-column "d") " = date '2024-03-10')")
                                 (str "AND (" (event-column "ts") " > timestamp '2024-03-10 14:30:15.500')")
                                 (str "AND (" (event-column "tstz")
                                      " > timestamp with time zone '2024-03-10 14:30:00.000 -05:00')")
                                 ;; a date and time in a zone is written with the offset of the zone
                                 (str "AND (" (event-column "tzid")
                                      " > timestamp with time zone '2024-03-10 14:30:00.000 +00:00')")
                                 (str "AND (" (event-column "t") " > time '14:30:00.000')")
                                 (str "AND (" (event-column "ttz") " > time with time zone '14:30:15.000 +02:00')"))
                    :params nil}]
      (is (= expected
             (binding [driver/*compile-with-inline-parameters* true]
               (compile-for :postgres query))))
      #?(:clj
         (testing "the regular query processor gives the same"
           (is (= expected
                  (binding [driver/*compile-with-inline-parameters* true]
                    (select-keys (qp.named-references/compile :postgres query) [:query :params])))))))))

(deftest ^:parallel generic-driver-temporal-test
  (testing "the generic driver has SQL for a part of a time, and for the current moment"
    (is (= {:query  (sql (str "SELECT HOUR(" (event-column "ts") ") AS \"ts\", COUNT(*) AS \"count\"")
                         "FROM \"public\".\"events\""
                         "WHERE" (event-column "ts") "> NOW()"
                         (str "GROUP BY HOUR(" (event-column "ts") ")")
                         (str "ORDER BY HOUR(" (event-column "ts") ") ASC"))
            :params nil}
           (compile-lite {:stages [{:source-table events
                                    :aggregation  [[:count {}]]
                                    :breakout     [(field :type/DateTime "ts" {:temporal-unit :hour-of-day})]
                                    :filters      [[:> {} (field :type/DateTime "ts") [:now {}]]]}]}))))
  (testing "it has none for a truncation, a week or an interval: such a query is an error of the compiler"
    (doseq [[stage dispatch-value]
            {{:aggregation [[:count {}]], :breakout [(field :type/DateTime "ts" {:temporal-unit :month})]}
             "[:sql :month]"

             {:aggregation [[:count {}]], :breakout [(field :type/DateTime "ts")]}
             "[:sql :day]"

             {:aggregation [[:count {}]], :breakout [(field :type/DateTime "ts" {:temporal-unit :day-of-week})]}
             "[:sql :day-of-week]"

             {:aggregation [[:count {}]], :filters [[:time-interval {} (field :type/DateTime "ts") -30 :day]]}
             ":sql"}]
      (testing (pr-str stage)
        (let [{error-type :type, :keys [message]} (error {:stages [(assoc stage :source-table events)]})]
          (is (= :driver error-type))
          (is (str/starts-with? (str message) "Error compiling query: "))
          (is (str/ends-with? (str message) (str "for dispatch value: " dispatch-value))))))))

(deftest ^:parallel temporal-literal-error-test
  (testing "a literal that is not a date or a time of the kind that the column takes is an error, and not SQL"
    (doseq [[description filter-clause expected-message]
            [["text that is not a date"
              [:= {} (field :type/Date "d") "soon"]
              nil]
             ["a month that no year has"
              [:= {} (field :type/DateTime "ts") "2024-13-01"]
              nil]
             ["a time, for a date column"
              [:= {} (field :type/Date "d") "14:30"]
              "Invalid date literal: expected a date, got a time"]
             ["a time, for a date and time column"
              [:> {} (field :type/DateTimeWithLocalTZ "tstz") "14:30"]
              "Invalid datetime literal: expected a date or datetime, got a time"]
             ["a date, for a time column"
              [:> {} (field :type/Time "t") "2024-03-10"]
              "Invalid time literal: expected a time, got a date"]]]
      (testing description
        (let [{error-type :type, :keys [message]} (postgres-error (event-count filter-clause))]
          (is (some? message))
          (when expected-message
            (is (= :invalid-query error-type))
            (is (str/ends-with? (str message) expected-message)))
          #?(:clj
             (testing "the regular query processor has an error too"
               (is (some? (:message (regular-postgres-error (event-count filter-clause))))))))))))

(deftest ^:parallel time-interval-amount-test
  (let [text      "x'; DROP TABLE t; SELECT '"
        query-for (fn [amount]
                    (event-count [:time-interval {} (field :type/DateTime "ts") amount :day]))]
    (testing "control: a string is a bound parameter, and not text of the SQL"
      (let [{:keys [query params]} (compile-for :postgres (event-count [:= {} (field :type/Text "s") text]))]
        (is (= [text] params))
        (is (not (str/includes? query "DROP TABLE")))))
    (testing "control: an integer, :current, :last and :next are amounts"
      (doseq [amount [-30 0 1 :current :last :next]]
        (testing amount
          (is (nil? (postgres-error (query-for amount)))))))
    (testing "any other amount is an error, and not SQL"
      (doseq [[description amount] {"a clause with a string"         [:length {} text]
                                    "a column"                       (field :type/Integer text)
                                    "a number that is not a whole"   1.5
                                    "a number too large for a whole" 1e21
                                    "true"                           true
                                    "false"                          false
                                    "nil"                            nil}]
        (testing description
          (let [query                               (query-for amount)
                {error-type :type, :keys [message]} (postgres-error query)]
            (is (= :invalid-query error-type))
            (is (str/includes? (str message)
                               "The amount of a :time-interval has to be an integer, or :current, :last or :next."))
            (testing "the text of the amount is not in the SQL, whatever stops it"
              (is (not (str/includes? (str (:query (try
                                                     (compile-for :postgres query)
                                                     (catch #?(:clj Throwable :cljs :default) _
                                                       nil))))
                                      "DROP TABLE"))))
            #?(:clj
               (testing "the regular query processor has an error too"
                 (is (some? (:message (regular-postgres-error query))))))))))))

;;; not parallel: see [[do-with-settings]]
(deftest system-zone-is-not-the-host-zone-test
  (let [query (event-count [:> {} (field :type/DateTimeWithLocalTZ "tstz") "2024-07-04T10:00:00"])
        with-host-zone (fn [thunk]
                         ;; a host zone other than UTC, so that a read of the host zone shows
                         #?(:clj  (thunk)
                            :cljs (let [env      (.-env js/process)
                                        original (.-TZ env)]
                                    (set! (.-TZ env) "America/New_York")
                                    (try
                                      (thunk)
                                      (finally
                                        (if (some? original)
                                          (set! (.-TZ env) original)
                                          (js-delete env "TZ")))))))]
    (testing "the report timezone SYSTEM is not a zone, so a date and time takes UTC, as with no report timezone"
      (let [expected {:query  (sql count-of-events (str (event-column "tstz") " > ?"))
                      :params ["2024-07-04T10:00Z"]}]
        (is (= expected (with-host-zone #(compile-for :postgres query))))
        (do-with-settings
         {:report-timezone "SYSTEM"}
         (fn []
           (is (= expected (with-host-zone #(compile-for :postgres query nil {:report-timezone "SYSTEM"}))))
           #?(:clj
              (testing "the regular query processor gives the same"
                (is (= expected (printable-params (qp.named-references/compile :postgres query))))))))))
    (testing "a literal with the zone SYSTEM is an error"
      (let [query (event-count [:> {} (field :type/DateTimeWithLocalTZ "tstz") "2024-07-04T10:00:00[SYSTEM]"])]
        (is (some? (:message (with-host-zone #(postgres-error query)))))
        #?(:clj
           (testing "the regular query processor has an error too"
             (is (some? (:message (regular-postgres-error query))))))))))

(deftest ^:parallel during-with-offset-test
  (testing ":during a date and time with an offset is the unit that contains it, at that offset"
    (doseq [[[value unit] params] {["2024-03-10T23:30:00Z" :day]         ["2024-03-10T00:00Z" "2024-03-11T00:00Z"]
                                   ["2024-03-10T23:30:00+00:00" :day]    ["2024-03-10T00:00Z" "2024-03-11T00:00Z"]
                                   ["2024-03-10T23:30:00-05:00" :day]    ["2024-03-10T00:00-05:00" "2024-03-11T00:00-05:00"]
                                   ["2024-03-10T23:30:00-05:00" :hour]   ["2024-03-10T23:00-05:00" "2024-03-11T00:00-05:00"]
                                   ;; 2024-03-13 is a Wednesday, and the week starts on Sunday
                                   ["2024-03-13T23:30:00+05:30" :week]   ["2024-03-10T00:00+05:30" "2024-03-17T00:00+05:30"]
                                   ["2024-03-10T23:30:15.5+05:30" :year] ["2024-01-01T00:00+05:30" "2025-01-01T00:00+05:30"]}]
      (testing (pr-str [value unit])
        (let [query    (event-count [:during {} (field :type/DateTimeWithLocalTZ "tstz") value unit])
              expected {:query  (sql count-of-events
                                     (str "(" (event-column "tstz") " >= ?) AND (" (event-column "tstz") " < ?)"))
                        :params params}]
          (is (= expected (compile-for :postgres query)))
          #?(:clj
             (testing "the regular query processor gives the same"
               (is (= expected (printable-params (qp.named-references/compile :postgres query)))))))))))

(deftest ^:parallel during-date-with-unit-shorter-than-a-day-test
  (testing ":during a date and a unit shorter than a day is an error, and not an empty range"
    (testing "control: a date with the unit day, and a date and time with the unit hour, compile"
      (is (nil? (postgres-error (event-count [:during {} (field :type/DateTime "ts") "2024-02-29" :day]))))
      (is (nil? (postgres-error (event-count [:during {} (field :type/DateTime "ts") "2024-02-29T10:15:00" :hour])))))
    (doseq [unit [:millisecond :second :minute :hour]]
      (testing unit
        (let [query                               (event-count [:during {} (field :type/DateTime "ts") "2024-02-29" unit])
              {error-type :type, :keys [message]} (postgres-error query)]
          (is (= :invalid-query error-type))
          (is (str/ends-with? (str message)
                              (str "A :during of the date \"2024-02-29\" cannot have the unit " unit
                                   ", which is shorter than a day.")))
          #?(:clj
             (testing "the regular query processor has an error too"
               (is (some? (:message (regular-postgres-error query)))))))))))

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
  (testing "a clause that the driver does not support is an error, as in the regular query processor"
    (doseq [aggregation [[:median {:percentile-type :discrete} (field :type/Float "total")]
                         [:percentile {:percentile-type :discrete} (field :type/Float "total") 0.9]]]
      (testing (first aggregation)
        (is (= {:type    :unsupported-feature
                :message "percentile-aggregations/discrete is not supported by sql driver."}
               (error {:stages [{:source-table orders
                                 :aggregation  [aggregation]}]})))))))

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

(deftest ^:parallel binned-column-in-join-test
  (let [binning             {:strategy :num-bins, :num-bins 4}
        binned-total        (field :type/Float "total" {:binning binning})
        binned-joined-total (field :type/Float "total" {:binning binning, :join-alias "o"})
        orders-join         {:alias      "o"
                             :strategy   :left-join
                             :stages     [{:source-table orders}]
                             :conditions [[:= {}
                                           (field :type/Integer "id")
                                           (field :type/Integer "id" {:join-alias "o"})]]}]
    (testing "a binned column in a stage compiles, also in the stage of a join"
      (doseq [stage [{:aggregation [[:count {}]]
                      :breakout    [binned-total]}
                     {:fields [(field :type/Integer "id")]
                      :joins  [(assoc orders-join :stages [{:source-table orders
                                                            :aggregation  [[:count {}]]
                                                            :breakout     [(field :type/Integer "id")
                                                                           binned-total]}])]}]
              :let  [query {:stages [(assoc stage :source-table orders)]}]]
        (is (nil? (postgres-error query orders-metadata)))))
    (testing "a binned column in a join itself is an error, and not SQL: the query processor works out no bins for it"
      (doseq [[description stage]
              {"the :conditions of a join, on the column of the source table"
               {:aggregation [[:count {}]]
                :joins       [(assoc orders-join :conditions [[:= {}
                                                               binned-total
                                                               (field :type/Float "total" {:join-alias "o"})]])]}

               "the :conditions of a join, on the column of the join"
               {:aggregation [[:count {}]]
                :joins       [(assoc orders-join :conditions [[:= {}
                                                               (field :type/Float "total")
                                                               binned-joined-total]])]}

               "the :fields of a join"
               {:fields [(field :type/Integer "id")]
                :joins  [(assoc orders-join :fields [binned-joined-total])]}}
              :let [query {:stages [(assoc stage :source-table orders)]}]]
        (testing description
          (is (= {:type    :driver
                  :message (str "Error compiling query: Error compiling :field clause: Cannot bin a column without"
                                " the :min-value and the :bin-width of its bins. The query processor works them out"
                                " for a binned column in a stage, and not for one in the :conditions or the :fields"
                                " of a join.")}
                 (postgres-error query orders-metadata)))
          #?(:clj
             (testing "the regular query processor gives the same error"
               (is (= (postgres-error query orders-metadata)
                      (regular-postgres-error query orders-metadata))))))))))

(deftest ^:parallel native-test
  (testing "a native query compiles to itself"
    (is (= {:query "select 1", :params nil}
           (compile-lite {:stages [{:native "select 1"}]}))))
  (testing "a stage on a native stage selects from it"
    (is (= {:query  (sql "SELECT COUNT(*) AS \"count\""
                         "FROM (select * from orders where total > 5) AS \"__mb_source\""
                         "WHERE \"__mb_source\".\"total\" > 10")
            :params nil}
           (compile-lite {:stages [{:native "select * from orders where total > 5;"}
                                   {:aggregation [[:count {}]]
                                    :filters     [[:> {} (field :type/Float "total") 10]]}]})))))

(defn- saved-entities-metadata-provider
  "The test metadata with a PostgreSQL database, and with a card, a metric, a segment and a measure on its table of
  venues. A query with named references cannot refer to any of these, so the queries of these tests refer to tables
  and columns by ID, as a regular MBQL 5 query does."
  []
  (let [venues (lib/query meta/metadata-provider (meta/table-metadata :venues))
        price  (meta/field-metadata :venues :price)]
    (lib.tu/mock-metadata-provider
     meta/metadata-provider
     {:database (assoc meta/database :engine :postgres)
      :cards    [{:id            1
                  :name          "Cheap venues"
                  :database-id   (meta/id)
                  :dataset-query (-> venues
                                     (lib/with-fields [(meta/field-metadata :venues :id) price])
                                     (lib/filter (lib/< price 3)))}
                 {:id            2
                  :name          "Venue count"
                  :type          :metric
                  :database-id   (meta/id)
                  :dataset-query (lib/aggregate venues (lib/count))}]
      :segments [{:id         1
                  :name       "Pricey"
                  :table-id   (meta/id :venues)
                  :definition (lib/filter venues (lib/> price 2))}]
      :measures [{:id         1
                  :name       "Total price"
                  :table-id   (meta/id :venues)
                  :definition (lib/aggregate venues (lib/sum price))}]})))

(defn- saved-entity-queries
  "Queries on `metadata-provider`, which is a [[saved-entities-metadata-provider]], that use its card, its segment and
  its measure, each with the SQL that it compiles to."
  [metadata-provider]
  (let [venues     (lib/query metadata-provider (meta/table-metadata :venues))
        card-query (lib/query metadata-provider (lib.metadata/card metadata-provider 1))]
    {"a source card is replaced by its stages"
     {:query (lib/filter card-query (lib/> (m/find-first #(= (:name %) "ID") (lib/filterable-columns card-query)) 10))
      :sql   (sql "WITH \"__mb_stage_0\" AS"
                  "(SELECT \"PUBLIC\".\"VENUES\".\"ID\" AS \"ID\", \"PUBLIC\".\"VENUES\".\"PRICE\" AS \"PRICE\""
                  "FROM \"PUBLIC\".\"VENUES\" WHERE \"PUBLIC\".\"VENUES\".\"PRICE\" < 3)"
                  "SELECT \"__mb_source\".\"ID\" AS \"ID\", \"__mb_source\".\"PRICE\" AS \"PRICE\""
                  "FROM \"__mb_stage_0\" AS \"__mb_source\""
                  "WHERE \"__mb_source\".\"ID\" > 10"
                  "LIMIT 1048575")}

     "a segment is replaced by its filter"
     {:query (-> venues
                 (lib/filter (lib.metadata/segment metadata-provider 1))
                 (lib/aggregate (lib/count)))
      :sql   "SELECT COUNT(*) AS \"count\" FROM \"PUBLIC\".\"VENUES\" WHERE \"PUBLIC\".\"VENUES\".\"PRICE\" > 2"}

     "a measure is replaced by its aggregation"
     {:query (lib/aggregate venues (lib.metadata/measure metadata-provider 1))
      :sql   "SELECT SUM(\"PUBLIC\".\"VENUES\".\"PRICE\") AS \"sum\" FROM \"PUBLIC\".\"VENUES\""}}))

(deftest ^:parallel saved-entities-test
  (testing "the lite list has the middleware for source cards, segments and measures, on both platforms"
    (doseq [[description {:keys [query], expected-sql :sql}] (saved-entity-queries (saved-entities-metadata-provider))]
      (testing description
        (is (= {:query expected-sql, :params nil}
               (qp.lite/compile query)))
        #?(:clj
           (testing "that is the SQL of the regular query processor"
             (is (= {:query expected-sql, :params nil}
                    (select-keys (qp.compile/compile query) [:query :params])))))))))

(deftest ^:parallel saved-entities-with-temporal-clauses-test
  (testing "what a source card and a segment bring into the query is compiled like the rest of it"
    (let [orders-query (lib/query meta/metadata-provider (meta/table-metadata :orders))
          created-at   (meta/field-metadata :orders :created-at)
          mp           (lib.tu/mock-metadata-provider
                        (saved-entities-metadata-provider)
                        {:cards    [{:id            3
                                     :name          "Orders by month"
                                     :database-id   (meta/id)
                                     :dataset-query (-> orders-query
                                                        (lib/aggregate (lib/count))
                                                        (lib/breakout (lib/with-temporal-bucket created-at :month)))}]
                         :segments [{:id         2
                                     :name       "Last 30 days"
                                     :table-id   (meta/id :orders)
                                     :definition (lib/filter orders-query (lib/time-interval created-at -30 :day))}]})
          created-at   "\"PUBLIC\".\"ORDERS\".\"CREATED_AT\""]
      (doseq [[description query expected-sql]
              [["a source card that groups by month: its stage is a common table expression"
                (lib/query mp (lib.metadata/card mp 3))
                (sql "WITH \"__mb_stage_0\" AS"
                     "(SELECT" (str "DATE_TRUNC('month', " created-at ")") "AS \"CREATED_AT\", COUNT(*) AS \"count\""
                     "FROM \"PUBLIC\".\"ORDERS\""
                     "GROUP BY" (str "DATE_TRUNC('month', " created-at ")")
                     "ORDER BY" (str "DATE_TRUNC('month', " created-at ") ASC)")
                     "SELECT \"__mb_source\".\"CREATED_AT\" AS \"CREATED_AT\", \"__mb_source\".\"count\" AS \"count\""
                     "FROM \"__mb_stage_0\" AS \"__mb_source\"")]
               ["a segment with a relative date, on a column with a timezone: the day that the range starts and ends
                on is a date, cast to the type of the column"
                (-> (lib/query mp (meta/table-metadata :orders))
                    (lib/filter (lib.metadata/segment mp 2))
                    (lib/aggregate (lib/count)))
                (sql "SELECT COUNT(*) AS \"count\" FROM \"PUBLIC\".\"ORDERS\""
                     "WHERE" (str "(" created-at " >= CAST(CAST((NOW() + INTERVAL '-30 day') AS date) AS timestamptz))")
                     "AND" (str "(" created-at " < CAST(CAST(NOW() AS date) AS timestamptz))"))]]]
        (testing description
          (is (= {:query expected-sql, :params nil}
                 (qp.lite/compile query)))
          #?(:clj
             (testing "that is the SQL of the regular query processor"
               (is (= {:query expected-sql, :params nil}
                      (select-keys (qp.compile/compile query) [:query :params]))))))))))

(deftest ^:parallel source-card-with-template-tags-test
  (testing "the check for parameters sees the stages that a source card brings into the query"
    (let [mp (lib.tu/mock-metadata-provider
              (saved-entities-metadata-provider)
              {:cards [{:id            5
                        :name          "Venues by name"
                        :database-id   (meta/id)
                        :dataset-query (lib/native-query meta/metadata-provider
                                                         "select * from venues where name = {{name}}")}]})]
      (testing "sanity check: the query of the card has a template tag, and the query on the card has none"
        (is (seq (lib/template-tags (:dataset-query (lib.metadata/card mp 5)))))
        (is (not-any? :template-tags (:stages (lib/query mp (lib.metadata/card mp 5))))))
      (is (= {:type    :unsupported-feature
              :message (str "A native query has :template-tags. The lite query processor does not substitute"
                            " parameters, so it cannot fill them in.")}
             (error-data #(qp.lite/compile (lib/query mp (lib.metadata/card mp 5)))))))))

(deftest ^:parallel metric-test
  (let [metadata-provider (saved-entities-metadata-provider)
        query             (-> (lib/query metadata-provider (meta/table-metadata :venues))
                              (lib/aggregate (lib.metadata/metric metadata-provider 2)))]
    #?(:clj
       (testing "on the JVM a query with a metric compiles, to the SQL of the regular query processor"
         (let [expected {:query "SELECT COUNT(*) AS \"count\" FROM \"PUBLIC\".\"VENUES\"", :params nil}]
           (is (= expected
                  (qp.lite/compile query)))
           (is (= expected
                  (select-keys (qp.compile/compile query) [:query :params])))))
       :cljs
       (testing "ClojureScript cannot preprocess the query of a metric: a query that uses one is an error"
         (is (= {:type    :unsupported-feature
                 :message (str "Metrics are not supported in ClojureScript: the query of a metric cannot be"
                               " preprocessed here. The query uses metric 2.")}
                (error-data #(qp.lite/compile query))))))))

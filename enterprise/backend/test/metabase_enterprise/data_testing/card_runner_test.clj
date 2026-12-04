(ns ^:mb/driver-tests metabase-enterprise.data-testing.card-runner-test
  "Runs of saved card tests."
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.data-testing.errors :as data-testing.errors]
   [metabase-enterprise.data-testing.executor :as data-testing.executor]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util :refer [run-card-test!]]
   [metabase.driver :as driver]
   [metabase.driver.mysql :as mysql]
   [metabase.driver.sql.query-processor :as sql.qp]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.test :as mt]
   [metabase.util :as u]
   [toucan2.core :as t2])
  (:import
   (clojure.lang ExceptionInfo)
   (java.util.regex Pattern)))

(set! *warn-on-reflection* true)

(defn- native-card
  "Card columns for a native card running `sql`."
  [sql]
  {:dataset_query (lib/native-query (mt/metadata-provider) sql)})

(defn- people-card
  "A native card selecting `id` and `name` from the people table."
  []
  (native-card (str "SELECT id, name FROM " (data-testing.test-util/qualified :people))))

(def ^:private one-person
  "SELECT 1 AS id, 'abc' AS name")

(defn- people-input
  "An input standing in for the people table with the rows of `sql`."
  [sql]
  {:table (data-testing.test-util/table-ref :people) :format :sql :sql sql})

(defn- orders-rows
  "An input standing in for the orders table with `rows` over its fields `field-keys`, all integers. The columns are
  named as the warehouse names the fields, since the card's SQL quotes those names."
  [field-keys rows]
  (let [[int-type] (data-testing.test-util/cast-types)
        mp         (mt/metadata-provider)
        names      (mapv #(:name (lib.metadata/field mp (mt/id :orders %))) field-keys)]
    {:table   (data-testing.test-util/table-ref :orders)
     :format  :rows
     :columns (mapv (fn [column-name] {:name column-name :cast_type int-type}) names)
     :rows    (mapv #(zipmap names %) rows)}))

(defn- outcomes
  "Each expectation of the run `result` by name: `:passed`, or the whole result of one that did not pass, so a failure
  shows what the expectation found."
  [result]
  (into {}
        (map (fn [{:keys [name status] :as expectation}]
               [name (if (= :passed status) status (dissoc expectation :name))]))
        (:expectations result)))

(defn- count-type
  "The `cast_type` of an expected `COUNT(*)` value: ClickHouse counts as `UInt64`, which shares no type with a signed
  integer, so comparing it to one fails."
  []
  (if (= :clickhouse driver/*driver*)
    "UInt64"
    (first (data-testing.test-util/cast-types))))

(defn- outcome!
  "The `:status` of the run of `card`'s test, or the `:error-type` of its refusal."
  [card inputs expectations]
  (try
    (:status (run-card-test! card inputs expectations))
    (catch ExceptionInfo e
      (:error-type (ex-data e)))))

(defn- card-run-ids
  "The ids of every persisted run of a card test."
  []
  (t2/select-pks-set :model/DataTestRun :test_type "card"))

(deftest native-card-expectations-test
  (mt/test-drivers (data-testing.test-util/data-test-drivers)
    (testing "expectations of a native card read its result set as `{{output}}`"
      (let [result (run-card-test! (people-card)
                                   [(people-input one-person)]
                                   [{:type :equals :name "equals passes" :format :rows
                                     :columns (data-testing.test-util/id+name) :rows [{"id" 1 "name" "abc"}]}
                                    {:type :equals :name "equals fails" :format :rows
                                     :columns (data-testing.test-util/id+name) :rows [{"id" 1 "name" "xyz"}]}
                                    {:type :empty :name "empty passes" :sql "SELECT * FROM {{output}} WHERE id <> 1"}
                                    {:type :empty :name "empty fails" :sql "SELECT * FROM {{ output }} WHERE id = 1"}])]
        (is (= :failed (:status result)))
        (is (= {"equals passes" :passed "equals fails" :failed "empty passes" :passed "empty fails" :failed}
               (into {} (map (juxt :name :status)) (:expectations result))))))
    (testing "a run passes when every expectation passes"
      (is (= :passed
             (:status (run-card-test! (people-card)
                                      [(people-input one-person)]
                                      [{:type :empty :name "only the input row" :sql "SELECT * FROM {{output}} WHERE id <> 1"}])))))))

(deftest equals-sql-expectations-test
  (mt/test-drivers (data-testing.test-util/data-test-drivers)
    (let [run! (fn [& expectations]
                 (outcomes (run-card-test! (people-card) [(people-input one-person)] expectations)))
          sql  (fn [expectation-name sql] {:type :equals :name expectation-name :format :sql :sql sql})]
      (testing "literal expected rows"
        (let [results (run! (sql "same row" one-person)
                            (sql "other name" "SELECT 1 AS id, 'xyz' AS name"))]
          (is (= :passed (results "same row")))
          (is (= {:status          :failed
                  :row-counts      {:actual 1 :expected 1}
                  :cell-mismatches [{:column "name" :expected "xyz" :actual "abc"}]}
                 (-> (results "other name")
                     (select-keys [:status :row-counts :cell-mismatches])
                     ;; Each warehouse spells the column as it folds `name`.
                     (update :cell-mismatches (partial mapv #(update % :column u/lower-case-en)))))
              (pr-str (results "other name")))))
      (testing "only the columns the expected query returns are compared"
        (is (= {"name only" :passed}
               (run! (sql "name only" "SELECT 'abc' AS name")))))
      (testing "the expected query reads the input and the output through the run's temp tables"
        (is (= {"from the input" :passed "from the output" :passed}
               (run! (sql "from the input" (str "SELECT id, name FROM " (data-testing.test-util/qualified :people)))
                     (sql "from the output" "SELECT id, name FROM {{output}}")))))
      (testing "a column the output lacks makes that expectation an error"
        (is (= ::data-testing.errors/unknown-column
               (get-in (run! (sql "no such column" "SELECT 1 AS nope")) ["no such column" :error :type]))))
      (testing "an expected query that reads a table the test does not stand in for is refused before it runs"
        (is (= ::data-testing.errors/unremapped-reference
               (:error-type (data-testing.test-util/refusal #(run! (sql "real table" (str "SELECT id FROM " (data-testing.test-util/qualified :orders))))))))))))

(deftest equals-sql-matches-columns-across-case-and-reports-the-expected-spelling-test
  (mt/test-drivers #{:postgres}
    (let [run! (fn [& expectations]
                 (outcomes (run-card-test! (people-card) [(people-input one-person)] expectations)))
          sql  (fn [expectation-name sql] {:type :equals :name expectation-name :format :sql :sql sql})]
      (testing "an expected column matches the output column that differs from it only in case"
        (is (= {"mixed case" :passed}
               (run! (sql "mixed case" "SELECT 1 AS \"Id\", 'abc' AS \"Name\"")))))
      (testing "a differing cell is found, and the report names each column as the expected query spells it"
        (is (= {:status          :failed
                :columns         ["Id" "Name"]
                :cell-mismatches [{:column "Name" :expected "xyz" :actual "abc"}]}
               (-> (run! (sql "differs" "SELECT 1 AS \"Id\", 'xyz' AS \"Name\""))
                   (get "differs")
                   (select-keys [:status :columns :cell-mismatches])
                   (update :columns (partial mapv :name)))))))))

(deftest equals-sql-column-errors-test
  (mt/test-drivers #{:postgres}
    (let [error-of (fn [card sql]
                     (-> (run-card-test! card [(people-input one-person)]
                                         [{:type :equals :name "e" :format :sql :sql sql}])
                         outcomes
                         (get-in ["e" :error])))]
      (testing "control: one expected column on the output's id passes"
        (is (= {"e" :passed}
               (outcomes (run-card-test! (people-card) [(people-input one-person)]
                                         [{:type :equals :name "e" :format :sql :sql "SELECT 1 AS \"id\""}])))))
      (testing "two expected columns that match one output column are refused, naming the output column"
        (let [{:keys [type message]} (error-of (people-card) "SELECT 1 AS \"id\", 1 AS \"ID\"")]
          (is (= ::data-testing.errors/colliding-columns type))
          (is (re-find #"(?i)\bid\b" message) message)))
      (testing "a compared column that takes the name of the comparison's own column is refused"
        (let [{:keys [type message]} (error-of (native-card (str "SELECT id AS __mb_src FROM " (data-testing.test-util/qualified :people)))
                                               "SELECT 1 AS __mb_src")]
          (is (= ::data-testing.errors/colliding-columns type))
          (is (re-find #"(?i)__mb_src" message) message)))
      (testing "a column the expected query computes without a name is reported as the query's, with the fix"
        (let [{:keys [type message]} (error-of (people-card) "SELECT 1")]
          (is (= ::data-testing.errors/unknown-column type))
          (is (re-find #"\bAS\b" message) message))))))

(deftest card-with-a-repeated-column-name-is-refused-test
  (mt/test-drivers (data-testing.test-util/data-test-drivers)
    (let [run!   (fn [sql]
                   (data-testing.test-util/refusal #(run-card-test! (native-card (str sql " FROM " (data-testing.test-util/qualified :people)))
                                                                    [(people-input one-person)]
                                                                    [{:type :empty :name "none" :sql "SELECT * FROM {{output}} WHERE 1 = 0"}])))
          names? (fn [message] (boolean (re-find #"(?i)named: id\." message)))]
      (testing "a result with two columns of one name is refused, and the message names the column"
        (let [{:keys [error-type message]} (run! "SELECT id, id")]
          (is (= ::data-testing.errors/duplicate-output-columns error-type))
          (is (names? message) message)))
      (testing "control: distinct names run"
        (is (nil? (run! "SELECT id, name")))))))

(deftest card-with-column-names-that-differ-only-in-case-runs-test
  (mt/test-drivers #{:postgres}
    (testing "a database that keeps the case of quoted names stores both columns, so the test runs"
      (is (= :passed
             (:status (run-card-test! (native-card (str "SELECT id AS \"id\", name AS \"ID\" FROM "
                                                        (data-testing.test-util/qualified :people)))
                                      [(people-input one-person)]
                                      [{:type :empty :name "none" :sql "SELECT * FROM {{output}} WHERE 1 = 0"}])))))))

(deftest model-and-metric-cards-test
  (mt/test-drivers (data-testing.test-util/data-test-drivers)
    (let [[int-type]  (data-testing.test-util/cast-types)
          orders      (data-testing.test-util/table-query :orders)
          two-orders  (orders-rows [:id :user_id] [[1 7] [2 8]])
          model       {:type          :model
                       :dataset_query (lib/with-fields orders [(data-testing.test-util/column orders :orders :id)
                                                               (data-testing.test-util/column orders :orders :user_id)])}
          metric      {:type          :metric
                       :dataset_query (lib/aggregate orders (lib/count))}]
      (testing "a model is the subject: its result set is the rows of its query"
        (is (= {"the input rows" :passed}
               (outcomes (run-card-test! model
                                         [two-orders]
                                         [{:type :equals :name "the input rows" :format :rows
                                           :columns [{:name "id" :cast_type int-type} {:name "user_id" :cast_type int-type}]
                                           :rows    [{"id" 1 "user_id" 7} {"id" 2 "user_id" 8}]}])))))
      (testing "a metric is the subject: its result set is its aggregation"
        (is (= {"two orders" :passed}
               (outcomes (run-card-test! metric
                                         [two-orders]
                                         [{:type :equals :name "two orders" :format :rows
                                           :columns [{:name "count" :cast_type (count-type)}]
                                           :rows    [{"count" 2}]}]))))))))

(deftest card-on-a-persisted-model-test
  (mt/test-drivers (mt/normal-drivers-with-feature :persist-models :transforms/testing)
    (mt/with-persistence-enabled! [persist-models!]
      (let [orders     (data-testing.test-util/table-query :orders)
            two-orders (orders-rows [:id :user_id] [[1 7] [2 8]])
            no-other   [{:type :empty :name "only the input rows" :sql "SELECT * FROM {{output}} WHERE id NOT IN (1, 2)"}]]
        (mt/with-temp [:model/Card {model-id :id} {:type          :model
                                                   :database_id   (mt/id)
                                                   :dataset_query (lib/with-fields orders [(data-testing.test-util/column orders :orders :id)
                                                                                           (data-testing.test-util/column orders :orders :user_id)])}]
          (let [card-on-model {:dataset_query (let [mp (mt/metadata-provider)]
                                                (lib/query mp (lib.metadata/card mp model-id)))}]
            (testing "control: a card on a model that is not persisted runs the model's query on the inputs"
              (is (= :passed (outcome! card-on-model [two-orders] no-other))))
            (persist-models!)
            (is (= "persisted" (t2/select-one-fn :state :model/PersistedInfo :card_id model-id)))
            (testing "a card on a persisted model runs the model's query on the inputs, not the model's cache table"
              (is (= :passed (outcome! card-on-model [two-orders] no-other))))))))))

(defn- category-count-card
  "An MBQL card counting orders by the category of their product, through an implicit join to products."
  []
  (let [orders (data-testing.test-util/table-query :orders)]
    {:dataset_query (-> orders
                        (lib/aggregate (lib/count))
                        (lib/breakout (data-testing.test-util/column orders :products :category)))}))

(defn- two-orders-of-product-1
  "An input standing in for the orders table with two orders of product 1."
  []
  (orders-rows [:id :product_id] [[1 1] [2 1]]))

(def ^:private every-product-column
  ;; An implicit join selects every column of the joined table.
  (str "SELECT 1 AS id, 'e' AS ean, 't' AS title, 'Widget' AS category, 'v' AS vendor, 1.5 AS price,"
       " 4.5 AS rating, '2024-01-02' AS created_at"))

(deftest implicit-join-card-test
  (mt/test-drivers (data-testing.test-util/data-test-drivers)
    (let [[_ text-type] (data-testing.test-util/cast-types)
          orders-input  (two-orders-of-product-1)
          ;; The alias of the joined column comes from the joined table's name, which some test datasets prefix
          ;; (Redshift's is `test_data_products`).
          category      (:lib/desired-column-alias
                         (first (lib/returned-columns (:dataset_query (category-count-card)))))
          by-category   {:type :equals :name "two widgets" :format :rows
                         :columns [{:name category :cast_type text-type}
                                   {:name "count" :cast_type (count-type)}]
                         :rows    [{category "Widget" "count" 2}]}]
      (testing "premise: the first column of the card's result is the joined category"
        (is (re-find #"(?i)__via__.*category$" category) category))
      (testing "passes with every column of the joined table in its input"
        (is (= {"two widgets" :passed}
               (outcomes (run-card-test! (category-count-card)
                                         [orders-input {:table (data-testing.test-util/table-ref :products) :format :sql :sql every-product-column}]
                                         [by-category])))))
      (testing "an input with only the columns the card names cannot stand in for the joined table"
        (let [{:keys [error-type message]}
              (data-testing.test-util/refusal #(run-card-test! (category-count-card)
                                                               [orders-input {:table  (data-testing.test-util/table-ref :products) :format :sql
                                                                              :sql    "SELECT 1 AS id, 'Widget' AS category"}]
                                                               [by-category]))]
          (is (= ::data-testing.errors/query-failed error-type))
          (testing "and the message names a column the input lacks"
            (is (re-find #"(?i)ean|title|vendor|price|rating|created_at" message)))))
      (testing "an expectation naming a column the output lacks lists the compiled column names"
        (let [[expectation] (:expectations
                             (run-card-test! (category-count-card)
                                             [orders-input {:table (data-testing.test-util/table-ref :products) :format :sql :sql every-product-column}]
                                             [{:type :equals :name "by display name" :format :rows
                                               :columns [{:name "Category" :cast_type text-type}
                                                         {:name "count" :cast_type (count-type)}]
                                               :rows    [{"Category" "Widget" "count" 2}]}]))]
          (is (= :error (:status expectation)))
          (is (= ::data-testing.errors/unknown-column (get-in expectation [:error :type])))
          (is (re-find (re-pattern (str "(?i)" (Pattern/quote category)))
                       (get-in expectation [:error :message])))
          (is (re-find #"(?i)\bcount\b" (get-in expectation [:error :message]))))))))

(deftest card-guards-test
  (mt/test-drivers (data-testing.test-util/data-test-drivers)
    (testing "Guard A: a card reading a table with no input is refused, naming that table, and no run is recorded"
      (let [runs-before                  (card-run-ids)
            {:keys [error-type message]} (data-testing.test-util/refusal #(run-card-test! (category-count-card)
                                                                                          [(two-orders-of-product-1)]
                                                                                          [{:type :empty :name "e" :sql "SELECT * FROM {{output}}"}]))]
        (is (= ::data-testing.errors/missing-inputs error-type))
        (is (re-find (re-pattern (str "(?i)" (:name (data-testing.test-util/table-ref :products)))) message))
        (is (= runs-before (card-run-ids)))))
    (testing "Guard B: an expectation reading a real table is refused"
      (is (= ::data-testing.errors/unremapped-reference
             (:error-type (data-testing.test-util/refusal #(run-card-test! (people-card)
                                                                           [(people-input one-person)]
                                                                           [{:type :empty :name "reads orders"
                                                                             :sql  (str "SELECT * FROM {{output}} o JOIN " (data-testing.test-util/qualified :orders)
                                                                                        " r ON o.id = r.id")}]))))))))

(deftest data-modifying-cte-writing-a-table-named-like-a-cte-is-refused-test
  (mt/test-driver :postgres
    (let [orders  (:name (data-testing.test-util/table-ref :orders))
          deletes (fn [ctes]
                    (native-card (str "WITH " ctes "d AS (DELETE FROM " orders " WHERE id = -1 RETURNING id) "
                                      "SELECT id FROM d")))
          expects [{:type :empty :name "no output" :sql "SELECT * FROM {{output}}"}]]
      (testing "control: a card whose data-modifying CTE deletes from a table with no input is refused"
        (is (= ::data-testing.errors/missing-inputs
               (:error-type (data-testing.test-util/refusal #(run-card-test! (deletes "") [] expects))))))
      (testing "the table the CTE deletes from is the table, not a sibling CTE of its name, so it is refused alike"
        (is (= ::data-testing.errors/missing-inputs
               (:error-type (data-testing.test-util/refusal #(run-card-test! (deletes (str orders " AS (SELECT 1 AS id), ")) [] expects)))))))))

(deftest date-column-under-a-report-timezone-test
  (mt/test-drivers (data-testing.test-util/data-test-drivers)
    (mt/with-report-timezone-id! "Asia/Tokyo"
      (let [orders    (data-testing.test-util/table-query :orders)
            card      {:dataset_query (lib/with-fields orders [(data-testing.test-util/column orders :orders :id)
                                                               (data-testing.test-util/column orders :orders :created_at)])}
            timestamp (sql.qp/inline-value driver/*driver* (t/local-date-time 2024 1 2 23 30))
            result    (run-card-test! card
                                      [{:table  (data-testing.test-util/table-ref :orders) :format :sql
                                        :sql    (str "SELECT 1 AS id, " timestamp " AS created_at")}]
                                      [{:type :empty :name "the input timestamp is unchanged"
                                        :sql  (str "SELECT * FROM {{output}} WHERE created_at <> " timestamp)}
                                       {:type :empty :name "control, fails when the row is there"
                                        :sql  "SELECT * FROM {{output}} WHERE id = 1"}])]
        (testing "a timestamp in a card's output is the one in its input, whatever the report timezone"
          (is (= {"the input timestamp is unchanged" :passed "control, fails when the row is there" :failed}
                 (into {} (map (juxt :name :status)) (:expectations result)))))))))

(defn- new-card-run
  "The one card-test run recorded since `runs-before`."
  [runs-before]
  (let [[run-id & more] (seq (set/difference (card-run-ids) runs-before))]
    (is (nil? more))
    (t2/select-one :model/DataTestRun :id run-id)))

(deftest card-run-is-persisted-test
  (mt/test-drivers (data-testing.test-util/data-test-drivers)
    (mt/with-temp [:model/Card {card-id :id} (people-card)]
      (let [card (t2/select-one :model/Card :id card-id)
            run-saved (fn [inputs expectations]
                        (mt/with-temp [:model/CardTest {test-id :id} {:card_id      card-id
                                                                      :inputs       inputs
                                                                      :expectations expectations}]
                          (let [runs-before (card-run-ids)
                                result      (try
                                              (data-testing.test-util/run-as-admin! :card card (t2/select-one :model/CardTest :id test-id))
                                              (catch ExceptionInfo e
                                                (:error-type (ex-data e))))]
                            [test-id result (new-card-run runs-before)])))]
        (doseq [[outcome where expected] [["a pass" "id <> 1" :passed]
                                          ["a failure" "id = 1" :failed]]]
          (testing (str "the run of " outcome " is recorded under its test")
            (let [[test-id result run] (run-saved [(people-input one-person)]
                                                  [{:type :empty :name "check" :sql (str "SELECT * FROM {{output}} WHERE " where)}])]
              (is (= expected (:status result)))
              (is (=? {:test_type    :card
                       :test_id      test-id
                       :status       expected
                       :initiated_by (mt/user->id :crowberto)
                       :start_time   some?
                       :end_time     some?}
                      run)))))
        (testing "a refusal after the checks is recorded as an error"
          (let [[test-id error-type run] (run-saved [(people-input "SELECT * FROM card_test_input_that_does_not_exist")]
                                                    [{:type :empty :name "never reached" :sql "SELECT * FROM {{output}}"}])]
            (is (= ::data-testing.errors/setup-failed error-type))
            (is (=? {:test_type :card :test_id test-id :status :error :end_time some?}
                    run))))))))

(deftest temp-tables-are-dropped-after-the-card-fails-test
  (mt/test-drivers (data-testing.test-util/data-test-drivers)
    (let [created (atom #{})
          dropped (atom #{})
          create! (mt/original-fn #'data-testing.executor/create-temp-table!)
          drop!   (mt/original-fn #'data-testing.executor/drop-temp-table!)]
      (mt/with-dynamic-fn-redefs [data-testing.executor/create-temp-table! (fn [driver conn table query]
                                                                             (swap! created conj table)
                                                                             (create! driver conn table query))
                                  data-testing.executor/drop-temp-table!   (fn [driver conn table]
                                                                             (swap! dropped conj table)
                                                                             (drop! driver conn table))]
        (testing "a card whose SQL fails on the warehouse is refused as `query-failed`"
          (is (= ::data-testing.errors/query-failed
                 (:error-type (data-testing.test-util/refusal #(run-card-test! (native-card (str "SELECT id, name, no_such_column FROM "
                                                                                                 (data-testing.test-util/qualified :people)))
                                                                               [(people-input one-person)]
                                                                               [{:type :empty :name "never reached" :sql "SELECT * FROM {{output}}"}]))))))
        (testing "every temp table the run created is dropped"
          (is (seq @created))
          (is (set/subset? @created @dropped)))))))

;;; ------------------------------- Comments that the database reads another way -------------------------------

(defn- venues-input
  "An input standing in for the venues table with one row, whose id no venue and no category has."
  []
  {:table (data-testing.test-util/table-ref :venues) :format :sql :sql "SELECT -1 AS id"})

(defn- refusal-or-outcomes!
  "The `:error-type`, `:form` and `:expectation` of the refusal of the run of `card`'s test, or the [[outcomes]] of
  the run when it is not refused."
  [card expectations]
  (data-testing.test-util/refusal-or #(run-card-test! card [(venues-input)] expectations) outcomes
                                     :form :expectation))

(defn- refused-for
  "The refusal of SQL that holds the comment form `form`, in the SQL of the expectation named `expectation-name` when
  given, else in the query under test."
  ([form]
   {:error-type ::data-testing.errors/ambiguous-comment :form form})
  ([form expectation-name]
   (assoc (refused-for form) :expectation expectation-name)))

(deftest mysql-comment-forms-that-the-parser-reads-another-way-are-refused-test
  (mt/test-driver :mysql
    ;; The input stands in for venues with the one id -1. A run that reads the categories table reads the real one:
    ;; no input stands in for it, and the SQL that names it is a comment to the parser.
    (let [only-the-input [{:type :empty :name "only the input's row" :sql "SELECT * FROM {{output}} WHERE id <> -1"}]
          venues-card    (native-card "SELECT id FROM venues")
          refused        (fn [card expectations]
                           (dissoc (refusal-or-outcomes! card expectations) :message))]
      (testing "control: a comment that MySQL reads as a comment too is not refused, and the run reads the input only"
        (doseq [sql ["SELECT id FROM venues -- UNION ALL SELECT id FROM categories\n"
                     "SELECT id FROM venues # UNION ALL SELECT id FROM categories\n"
                     "SELECT id FROM venues /* UNION ALL SELECT id FROM categories */"]]
          (testing (pr-str sql)
            (is (= {"only the input's row" :passed}
                   (refusal-or-outcomes! (native-card sql) only-the-input)))
            (is (= {"reads the output" :passed}
                   (refusal-or-outcomes! venues-card [{:type :empty
                                                       :name "reads the output"
                                                       :sql  (str/replace sql "venues" "{{output}} WHERE id <> -1")}]))))))
      (testing "the body of a `/*! ... */` comment, which MySQL runs"
        (is (= (refused-for "executable-comment")
               (refused (native-card "SELECT id FROM venues /*! UNION ALL SELECT id FROM categories */")
                        only-the-input)))
        (is (= (refused-for "executable-comment" "reads the output")
               (refused venues-card
                        [{:type :empty
                          :name "reads the output"
                          :sql  "SELECT id FROM {{output}} WHERE id <> -1 /*! UNION ALL SELECT id FROM categories */"}]))))
      (testing "text after `--` with no space, which MySQL runs"
        (is (= (refused-for "bare-dash-comment")
               (refused (native-card "SELECT id --1 + (SELECT max(id) FROM categories)\n AS id FROM venues")
                        only-the-input)))
        (is (= (refused-for "bare-dash-comment" "reads the output")
               (refused venues-card
                        [{:type :empty
                          :name "reads the output"
                          :sql  "SELECT id FROM {{output}} WHERE id <> -1 --1 + (SELECT max(id) FROM categories)\n"}]))))
      (testing "text after a carriage return in a `--` or `#` comment, which MySQL does not run"
        (doseq [mark ["--" "#"]]
          (is (= (refused-for "lone-carriage-return")
                 (refused (native-card (str "SELECT id FROM venues " mark " x\r'\nUNION ALL SELECT id FROM categories " mark " '\n"))
                          only-the-input)))
          (is (= (refused-for "lone-carriage-return" "reads the output")
                 (refused venues-card
                          [{:type :empty
                            :name "reads the output"
                            :sql  (str "SELECT id FROM {{output}} " mark " x\r'\nWHERE id <> -1 UNION ALL SELECT id FROM categories " mark " '\n")}]))))))))

(deftest postgres-nested-comments-are-refused-test
  (mt/test-driver :postgres
    ;; The input stands in for venues with the one id -1. A run that reads the categories table reads the real one:
    ;; no input stands in for it.
    (let [only-the-input [{:type :empty :name "only the input's row" :sql "SELECT * FROM {{output}} WHERE id <> -1"}]
          venues-card    (native-card "SELECT id FROM venues")
          refused        (fn [card expectations]
                           (dissoc (refusal-or-outcomes! card expectations) :message))]
      (testing "control: a comment that holds no comment is not refused, and the run reads the input only"
        (is (= {"only the input's row" :passed}
               (refusal-or-outcomes! (native-card "SELECT id FROM venues /* UNION ALL SELECT id FROM categories */")
                                     only-the-input))))
      (testing "a comment inside a comment, after which Postgres reads categories and the parser reads venues"
        (doseq [sql ["SELECT id /*/*/ , ' */ */ FROM categories -- ' FROM venues"
                     "SELECT id /* x /**/*/ FROM categories -- */ */ FROM venues"]]
          (testing (pr-str sql)
            (is (= (refused-for "nested-comment")
                   (refused (native-card sql) only-the-input))))))
      (testing "a comment inside a comment in an expectation's SQL"
        (is (= (refused-for "nested-comment" "reads the output")
               (refused venues-card
                        [{:type :empty
                          :name "reads the output"
                          :sql  "SELECT id FROM {{output}} WHERE id <> -1 /* a /* b */ c */"}])))))))

(deftest a-carriage-return-with-no-line-feed-is-refused-test
  (mt/test-drivers (data-testing.test-util/data-test-drivers)
    (let [venues (data-testing.test-util/qualified :venues)]
      (testing "control: a carriage return before a line feed is not refused"
        (is (= {"only the input's row" :passed}
               (refusal-or-outcomes! (native-card (str "SELECT id\r\nFROM " venues))
                                     [{:type :empty
                                       :name "only the input's row"
                                       :sql  "SELECT *\r\nFROM {{output}} WHERE id <> -1"}]))))
      (testing "a carriage return with no line feed after it is refused in the query under test"
        (is (=? {:error-type ::data-testing.errors/ambiguous-comment
                 :form       "lone-carriage-return"
                 :message    #"The SQL of the query under test holds a carriage return .*"}
                (refusal-or-outcomes! (native-card (str "SELECT id\rFROM " venues))
                                      [{:type :empty :name "never reached" :sql "SELECT * FROM {{output}}"}]))))
      (testing "and in the SQL of an expectation, which the refusal names"
        (is (=? {:error-type  ::data-testing.errors/ambiguous-comment
                 :form        "lone-carriage-return"
                 :expectation "reads the output"
                 :message     #"The SQL of expectation \"reads the output\" holds a carriage return .*"}
                (refusal-or-outcomes! (native-card (str "SELECT id FROM " venues))
                                      [{:type :empty :name "reads the output" :sql "SELECT *\rFROM {{output}}"}])))))))

;;; ------------------------------------- One table named under two catalogs -------------------------------------

(deftest sql-that-names-one-table-under-two-catalogs-is-refused-test
  ;; The driver this test has run on.
  (mt/test-drivers (set/intersection (data-testing.test-util/data-test-drivers) #{:postgres})
    (let [venues         (data-testing.test-util/qualified :venues)
          ;; Postgres reads a three-part name only when its catalog is the connection's database.
          own-catalog    (str \" (get-in (mt/db) [:details :db]) \")
          only-the-input [{:type :empty :name "only the input's row" :sql "SELECT * FROM {{output}} WHERE id <> -1"}]
          run!           (fn [sql expectations]
                           (data-testing.test-util/refusal-or #(run-card-test! (native-card sql) [(venues-input)] expectations)
                                                              outcomes
                                                              :tables :catalogs :expectation))]
      (testing "control: a query that names the table once, under the connection's catalog, runs on the input"
        (is (= {"only the input's row" :passed}
               (run! (str "SELECT id FROM " own-catalog "." venues) only-the-input))))
      (testing "a query under test that joins the table under two catalogs is refused"
        (is (=? {:error-type ::data-testing.errors/ambiguous-catalog
                 :tables     [venues]
                 :catalogs   {venues ["archive" "erp"]}
                 :message    #"The SQL of the query under test reads one table from more than one catalog.*"}
                (run! (str "SELECT a.id FROM erp." venues " a JOIN archive." venues " b ON a.id = b.id") only-the-input))))
      (testing "and so is an expectation that compares the table under two catalogs, which the refusal names"
        (is (=? {:error-type  ::data-testing.errors/ambiguous-catalog
                 :tables      [venues]
                 :catalogs    {venues ["archive" "erp"]}
                 :expectation "the same rows"
                 :message     #"The SQL of expectation \"the same rows\" reads one table from more than one catalog.*"}
                (run! (str "SELECT id FROM " venues)
                      [{:type :empty
                        :name "the same rows"
                        :sql  (str "SELECT id FROM erp." venues " EXCEPT SELECT id FROM archive." venues)}])))))))

(defn- text-type
  "The `cast_type` of a text column on the current driver."
  []
  (second (data-testing.test-util/cast-types)))

(deftest a-comment-form-inside-a-string-literal-or-quoted-name-runs-test
  ;; The drivers this test has run on.
  (mt/test-drivers (set/intersection (data-testing.test-util/data-test-drivers) #{:postgres :mysql})
    (let [[int-type] (data-testing.test-util/cast-types)
          venues     (data-testing.test-util/qualified :venues)
          quoted     (fn [column-name]
                       (if (= :mysql driver/*driver*)
                         (str "`" column-name "`")
                         (str "\"" column-name "\"")))
          run!       (fn [sql columns row]
                       (refusal-or-outcomes!
                        (native-card sql)
                        [{:type :equals :name "the input's row" :format :rows :columns columns :rows [row]}
                         {:type    :equals :name "another row" :format :rows :columns columns
                          :rows    [(assoc row "id" -2)]}]))
          passes     {"the input's row" :passed}]
      (testing "a carriage return with no line feed after it, in a string literal and in a quoted name"
        (is (=? passes
                (run! (str "SELECT id, 'a\rb' AS s, id AS " (quoted "c\rd") " FROM " venues)
                      [{:name "id" :cast_type int-type} {:name "s" :cast_type (text-type)}
                       {:name "c\rd" :cast_type int-type}]
                      {"id" -1 "s" "a\rb" "c\rd" -1}))))
      (testing "the row comparison can fail: the second expectation, with another id, fails in the same run"
        (is (=? {"another row" {:status :failed}}
                (run! (str "SELECT id, 'a\rb' AS s FROM " venues)
                      [{:name "id" :cast_type int-type} {:name "s" :cast_type (text-type)}]
                      {"id" -1 "s" "a\rb"}))))
      (testing "an expectation's SQL with the carriage return in a string literal runs too"
        (is (= {"reads the output" :passed}
               (refusal-or-outcomes! (native-card (str "SELECT id, 'a\rb' AS s FROM " venues))
                                     [{:type :empty
                                       :name "reads the output"
                                       :sql  "SELECT * FROM {{output}} WHERE s <> 'a\rb' OR id <> -1"}]))))
      (testing "control: after the string literal ends, the carriage return is refused"
        (is (=? (refused-for "lone-carriage-return")
                (refusal-or-outcomes! (native-card (str "SELECT id, 'a\rb' AS s\rFROM " venues))
                                      [{:type :empty :name "never reached" :sql "SELECT * FROM {{output}}"}]))))
      (when (= :mysql driver/*driver*)
        (testing "on MySQL, `--` with no space after it and `/*!`, in string literals and in quoted names"
          (is (=? passes
                  (run! (str "SELECT id, COALESCE(NULL, '--') AS a, 'x--y' AS b, \"--z\" AS c, 'it\\'s --1' AS d,"
                             " '/*! UNION ALL SELECT id FROM categories */' AS e, id AS `f--g`, id AS `/*!h*/`"
                             " FROM venues")
                        (into [{:name "id" :cast_type int-type}]
                              cat
                              [(for [column-name ["a" "b" "c" "d" "e"]]
                                 {:name column-name :cast_type (text-type)})
                               (for [column-name ["f--g" "/*!h*/"]]
                                 {:name column-name :cast_type int-type})])
                        {"id" -1 "a" "--" "b" "x--y" "c" "--z" "d" "it's --1"
                         "e" "/*! UNION ALL SELECT id FROM categories */" "f--g" -1 "/*!h*/" -1}))))
        (testing "on MySQL, an expectation's SQL with the forms in string literals runs too"
          (is (= {"reads the output" :passed}
                 (refusal-or-outcomes! (native-card "SELECT id, '--x' AS a FROM venues")
                                       [{:type :empty
                                         :name "reads the output"
                                         :sql  "SELECT * FROM {{output}} WHERE a <> '--x' OR a = '/*! y */' OR id <> -1"}]))))
        (testing "control: on MySQL, the forms after a string literal that holds an escaped quote are refused"
          (is (=? (refused-for "bare-dash-comment")
                  (refusal-or-outcomes!
                   (native-card "SELECT id, 'it\\'s' --1 + (SELECT max(id) FROM categories)\n AS a, 'x' AS b FROM venues")
                   [{:type :empty :name "never reached" :sql "SELECT * FROM {{output}}"}])))
          (is (=? (refused-for "executable-comment")
                  (refusal-or-outcomes!
                   (native-card "SELECT id, 'it''s' AS a FROM venues /*! UNION ALL SELECT id, 'x' FROM categories */")
                   [{:type :empty :name "never reached" :sql "SELECT * FROM {{output}}"}])))
          (is (=? (refused-for "executable-comment" "reads the output")
                  (refusal-or-outcomes!
                   (native-card "SELECT id FROM venues")
                   [{:type :empty
                     :name "reads the output"
                     :sql  "SELECT id FROM {{output}} WHERE id <> -1 -- it's\n/*! UNION ALL SELECT id FROM categories */ -- '\n"}]))))))))

;;; --------------------------------------------- Parenthesized joins ---------------------------------------------

(deftest tables-in-a-parenthesized-join-are-read-from-their-inputs-test
  ;; The drivers this test has run on. The join is standard SQL.
  (mt/test-drivers (set/intersection (data-testing.test-util/data-test-drivers) #{:postgres :mysql})
    (let [people (data-testing.test-util/qualified :people)
          orders (data-testing.test-util/qualified :orders)
          inputs [(people-input "SELECT 1 AS id, 'abc' AS name UNION ALL SELECT 2 AS id, 'def' AS name")
                  (orders-rows [:id :user_id] [[10 1]])]
          run    (fn [sql rows]
                   (outcomes (run-card-test! (native-card sql) inputs
                                             [{:type :equals :name "the person with an order" :format :rows
                                               :columns (data-testing.test-util/id+name) :rows rows}])))]
      (doseq [[form sql] {"each table under an alias"
                          (str "SELECT p.id, p.name FROM (" people " p JOIN " orders " o ON o.user_id = p.id)")

                          "each table under its own name"
                          (str "SELECT people.id, people.name FROM (" people " JOIN " orders
                               " ON orders.user_id = people.id) WHERE orders.id > 0")}]
        (testing form
          (testing "the query runs on the inputs"
            (is (= {"the person with an order" :passed}
                   (run sql [{"id" 1 "name" "abc"}]))))
          (testing "control: an expectation of another row fails"
            (is (=? {"the person with an order" {:status :failed}}
                    (run sql [{"id" 2 "name" "def"}])))))))))

;;; ------------------------------------ Statements the parser keeps as text ------------------------------------

(deftest a-statement-the-parser-keeps-as-text-is-refused-test
  ;; The drivers this test has run on.
  (mt/test-drivers (set/intersection (data-testing.test-util/data-test-drivers) #{:postgres :mysql})
    (let [venues      (data-testing.test-util/qualified :venues)
          call        "CALL data_test_no_such_procedure()"
          sent        (atom [])
          run-query   (mt/original-fn #'data-testing.executor/run-query)
          create!     (mt/original-fn #'data-testing.executor/create-temp-table!)
          ;; The refusal of the run of a test of a card whose SQL is `sql`, or the outcome of each expectation.
          run         (fn [sql inputs expectations]
                        (mt/with-dynamic-fn-redefs [data-testing.executor/run-query
                                                    (fn [driver conn [query :as sql-args] max-rows]
                                                      (swap! sent conj query)
                                                      (run-query driver conn sql-args max-rows))
                                                    data-testing.executor/create-temp-table!
                                                    (fn [driver conn table query]
                                                      (swap! sent conj (:query query))
                                                      (create! driver conn table query))]
                          (data-testing.test-util/refusal-or #(run-card-test! (native-card sql) inputs expectations)
                                                             outcomes
                                                             :statements :expectation)))
          venues-card (str "SELECT id FROM " venues)
          only-input  {:type :empty :name "only the input's row" :sql "SELECT * FROM {{output}} WHERE id <> -1"}
          refused     (fn
                        ([word]
                         {:error-type ::data-testing.errors/unreadable-statement
                          :statements [word]
                          :message    (data-testing.test-util/unreadable-statement-message "the query under test" word)})
                        ([word expectation-name]
                         {:error-type  ::data-testing.errors/unreadable-statement
                          :statements  [word]
                          :expectation expectation-name
                          :message     (data-testing.test-util/unreadable-statement-message
                                        (str "expectation " (pr-str expectation-name)) word)}))]
      (testing "control: a SELECT with an expectation that is a SELECT runs"
        (is (= {"only the input's row" :passed}
               (run venues-card [(venues-input)] [only-input])))
        (is (seq @sent)))
      (reset! sent [])
      (testing "a card whose SQL is a statement the parser keeps as text is refused"
        (is (= (refused "CALL")
               (run call [] [only-input]))))
      (testing "a card whose SQL holds one after a SELECT is refused"
        (is (= (refused "CALL")
               (run (str venues-card "; " call) [(venues-input)] [only-input])))
        (testing "for the statement, before its tables are compared with the inputs"
          (is (= (refused "CALL")
                 (run (str venues-card "; " call) [] [only-input])))))
      (testing "an expectation whose SQL is such a statement is refused, and the refusal names the expectation"
        (is (= (refused "CALL" "calls")
               (run venues-card [(venues-input)] [{:type :empty :name "calls" :sql call}])))
        (is (= (refused "CALL" "calls")
               (run venues-card [(venues-input)] [{:type :equals :name "calls" :format :sql :sql call}]))))
      (testing "an expectation whose SQL holds one after a SELECT is refused"
        (is (= (refused "CALL" "calls")
               (run venues-card [(venues-input)]
                    [only-input {:type :empty :name "calls" :sql (str (:sql only-input) "; " call)}]))))
      (when (= :postgres driver/*driver*)
        (testing "Postgres's SHOW and EXPLAIN are such statements"
          (is (= (refused "SHOW" "shows")
                 (run venues-card [(venues-input)] [{:type :empty :name "shows" :sql "SHOW search_path"}])))
          (is (= (refused "SHOW")
                 (run "SHOW search_path" [] [only-input])))
          (is (= (refused "EXPLAIN")
                 (run (str "EXPLAIN " venues-card) [(venues-input)] [only-input])))))
      (when (= :mysql driver/*driver*)
        (testing "an expectation that calls a procedure that exists and returns no rows is refused"
          (try
            (data-testing.test-util/execute-on-test-data! "DROP PROCEDURE IF EXISTS data_test_empty_procedure")
            (data-testing.test-util/execute-on-test-data! "CREATE PROCEDURE data_test_empty_procedure() BEGIN END")
            (is (= (refused "CALL" "calls")
                   (run venues-card [(venues-input)]
                        [{:type :empty :name "calls" :sql "CALL data_test_empty_procedure()"}])))
            (finally
              (data-testing.test-util/execute-on-test-data! "DROP PROCEDURE IF EXISTS data_test_empty_procedure")))))
      (testing "no statement of a refused test reached the database"
        (is (= [] @sent))))))

(deftest input-sql-with-a-statement-the-parser-keeps-as-text-is-refused-test
  ;; The drivers this test has run on.
  (mt/test-drivers (set/intersection (data-testing.test-util/data-test-drivers) #{:postgres :mysql})
    (let [venues       (data-testing.test-util/qualified :venues)
          call         "CALL data_test_no_such_procedure()"
          sent         (atom [])
          create!      (mt/original-fn #'data-testing.executor/create-temp-table!)
          ;; The refusal of the run of a test of `card-sql` whose venues input is `input-sql`, or the outcome of each
          ;; expectation.
          run          (fn [card-sql input-sql expectation-sql]
                         (mt/with-dynamic-fn-redefs [data-testing.executor/create-temp-table!
                                                     (fn [driver conn table query]
                                                       (swap! sent conj (:query query))
                                                       (create! driver conn table query))]
                           (data-testing.test-util/refusal-or
                            #(run-card-test! (native-card card-sql)
                                             [{:table  (data-testing.test-util/table-ref :venues)
                                               :format :sql
                                               :sql    input-sql}]
                                             [{:type :empty :name "only the input's row" :sql expectation-sql}])
                            outcomes
                            :statements :input)))
          ids          (str "SELECT id FROM " venues)
          only-input   "SELECT * FROM {{output}} WHERE id <> -1"
          refused      (fn [word]
                         {:error-type ::data-testing.errors/unreadable-statement
                          :statements [word]
                          :input      venues
                          :message    (data-testing.test-util/unreadable-input-statement-message venues word)})]
      (testing "control: an input whose SQL is a SELECT runs"
        (is (= {"only the input's row" :passed}
               (run ids "SELECT -1 AS id" only-input)))
        (is (some #{"SELECT -1 AS id"} @sent)))
      ;; Not on MariaDB: it has no `VALUES ROW`, and the parser does not read its `VALUES (-1)` as MySQL.
      (when-not (and (= :mysql driver/*driver*) (mysql/mariadb? (mt/db)))
        (testing "control: an input whose SQL is a VALUES list runs"
          (let [[values column] (case driver/*driver*
                                  :postgres ["VALUES (-1)" "column1"]
                                  :mysql    ["VALUES ROW(-1)" "column_0"])]
            (is (= {"only the input's row" :passed}
                   (run (str "SELECT * FROM " venues) values (str "SELECT * FROM {{output}} WHERE " column " <> -1")))))))
      (testing "an input whose SQL is two SELECT statements is not refused by the test: the database refuses it"
        (is (=? {:error-type ::data-testing.errors/setup-failed}
                (run ids "SELECT -1 AS id; SELECT -2 AS id" only-input))))
      (reset! sent [])
      (testing "an input whose SQL is a statement the parser keeps as text is refused, and the refusal names the input"
        (is (= (refused "CALL")
               (run ids call only-input))))
      (testing "an input whose SQL holds one after a SELECT is refused"
        (is (= (refused "CALL")
               (run ids (str "SELECT -1 AS id; " call) only-input))))
      (when (= :postgres driver/*driver*)
        (testing "a procedure that exists is not called"
          (data-testing.test-util/do-with-counted-procedure!
           (fn [called?]
             (is (= (refused "CALL")
                    (run ids "SELECT -1 AS id; CALL data_test_counted_procedure()" only-input)))
             (is (false? (called?)))
             (testing "control: called outside a test, the procedure counts its call"
               (data-testing.test-util/execute-on-test-data! "CALL data_test_counted_procedure()")
               (is (true? (called?))))))))
      (testing "no statement of a refused test reached the database"
        (is (= [] @sent))))))

;;; ------------------------------------------------- Lock targets -------------------------------------------------

(deftest a-lock-target-names-the-input-as-the-query-reads-it-test
  ;; The driver this test has run on. `FOR UPDATE OF` differs between the databases that have it.
  (mt/test-drivers (set/intersection (data-testing.test-util/data-test-drivers) #{:postgres})
    (let [[int-type] (data-testing.test-util/cast-types)
          run        (fn [sql rows]
                       (outcomes (run-card-test! (native-card sql)
                                                 [(orders-rows [:id :user_id] [[1 7] [2 8]])]
                                                 [{:type :equals :name "the input's ids" :format :rows
                                                   :columns [{:name "id" :cast_type int-type}] :rows rows}])))
          sql        (str "SELECT id FROM " (data-testing.test-util/qualified :orders)
                          " FOR UPDATE OF " (:name (data-testing.test-util/table-ref :orders)))]
      (testing "the query runs on the input"
        (is (= {"the input's ids" :passed}
               (run sql [{"id" 1} {"id" 2}]))))
      (testing "control: an expectation of another row fails"
        (is (=? {"the input's ids" {:status :failed}}
                (run sql [{"id" 1} {"id" 3}])))))))

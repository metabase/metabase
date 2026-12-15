(ns metabase-enterprise.data-testing.expectations.equals-test
  "The `equals` expectation's two pure halves: `interpret`, over synthetic probe results, and
  `resolve-columns`, over a synthetic list of output-table column names. No warehouse."
  (:require
   [clojure.test :refer [deftest is testing]]
   [metabase-enterprise.data-testing.errors :as data-testing.errors]
   [metabase-enterprise.data-testing.expectations.equals :as expectations.equals]
   [metabase-enterprise.data-testing.expectations.protocol :as expectations.protocol]
   [metabase-enterprise.data-testing.expectations.report :as expectations.report]
   [metabase-enterprise.data-testing.schema :as data-testing.schema]
   [metabase.lib.core :as lib])
  (:import
   (clojure.lang ExceptionInfo)))

;;; -------------------------------------------- Harness --------------------------------------------

(def ^:private id+name
  ;; `cast_type` is raw SQL text — a cast target, not a Metabase base type.
  [{:name "id" :cast_type "INTEGER"}
   {:name "name" :cast_type "VARCHAR"}])

(defn- build
  "The record for `m`, normalized and validated the way the model's `:in` transform does it. The
  generated constructors are forbidden: a record built around the schema is a value nothing checked."
  [m]
  (expectations.protocol/build (lib/normalize ::data-testing.schema/expectation m)))

(defn- equals-rows
  "An `:equals`/`:rows` record."
  ([columns rows] (equals-rows "output" columns rows))
  ([expectation-name columns rows]
   (build {:type    :equals
           :name    expectation-name
           :format  :rows
           :columns columns
           :rows    rows})))

(def ^:private comparison-columns
  "The comparison probe's own column metadata: the resolved output columns, then the delta. The
  spellings are the warehouse's, which is the point — a report names columns as the author did."
  [{:name "ID" :database_type "INTEGER"}
   {:name "NAME" :database_type "CHARACTER VARYING"}
   {:name "__mb_delta" :database_type "BIGINT"}])

(def ^:private output-columns
  "The output table's own columns, as `table-columns` reports them: no delta, warehouse spellings."
  [{:name "ID" :database_type "INTEGER"}
   {:name "NAME" :database_type "CHARACTER VARYING"}])

(def ^:private reported-columns
  "What `interpret` should report for [[id+name]]: the author's names, the warehouse's types."
  [{:name "id" :database_type "INTEGER"}
   {:name "name" :database_type "CHARACTER VARYING"}])

(defn- probe-results
  "Probe results as the runner delivers them: each probe's rows alongside its own column metadata."
  ([comparison] (probe-results comparison [[1]]))
  ([comparison actual-count] (probe-results comparison actual-count comparison-columns))
  ([comparison actual-count columns]
   (cond-> {:comparison {:rows comparison :columns columns}}
     actual-count (assoc :actual-count {:rows    actual-count
                                        :columns [{:name "__mb_count" :database_type "BIGINT"}]}))))

(defn- interpret-comparison
  "`interpret` over a synthetic comparison probe: each row is the declared columns followed by the
  signed multiplicity."
  [comparison]
  (expectations.protocol/interpret (equals-rows id+name [{"id" 1 "name" "abc"}])
                                   {:output-columns output-columns}
                                   (probe-results comparison)))

(defn- resolve-cols
  "`resolve-columns` over `output-columns`, written as bare names."
  [columns output-columns]
  (expectations.equals/resolve-columns (equals-rows "cols" columns [])
                                       (mapv #(array-map :name % :database_type "INTEGER") output-columns)))

(defn- caught
  "The `ExceptionInfo` thrown by `f`."
  [f]
  (let [e (try (f) nil (catch ExceptionInfo e e))]
    (is (some? e) "expected a throw")
    e))

;;; ------------------------------------------- interpret -------------------------------------------

(deftest interpret-no-differences-passes-test
  (testing "an empty comparison is a pass, with every key still present"
    ;; Full-map equality, so this also pins that the shape does not change between pass and fail:
    ;; a consumer never has to tell an absent key from an empty one.
    (is (= {:name            "output"
            :type            :equals
            :status          :passed
            :columns         reported-columns
            :row-counts      {:actual 1 :expected 1}
            :extra-rows      []
            :missing-rows    []
            :truncated       0
            :cell-mismatches []}
           (interpret-comparison [])))))

(deftest interpret-row-counts-test
  (let [two-rows [{"id" 1 "name" "abc"} {"id" 2 "name" "def"}]
        counts   #(:row-counts (expectations.protocol/interpret (equals-rows id+name two-rows)
                                                                {:output-columns output-columns} %))]
    (testing ":expected counts the declared rows; :actual comes from the row-count probe"
      (is (= {:actual 7 :expected 2} (counts (probe-results [] [[7]])))))
    (testing "a probe count is coerced to a long — JDBC may hand back a BigDecimal"
      (is (= {:actual 7 :expected 2} (counts (probe-results [] [[7M]])))))
    (testing "a missing or empty probe falls back to 0 rather than throwing"
      (is (= {:actual 0 :expected 2} (counts (probe-results [] nil))))
      (is (= {:actual 0 :expected 2} (counts (probe-results [] []))))
      (is (= {:actual 0 :expected 2} (counts (probe-results [] [[]])))))))

(deftest interpret-multiset-expansion-test
  ;; Why the comparison is a multiset difference rather than EXCEPT: EXCEPT deduplicates, so an
  ;; output holding a row three times passes against an expectation holding it once. The delta
  ;; carries the multiplicity, and interpret expands it back to one reported row per occurrence.
  (testing "a positive delta is that many rows the output has too many"
    (let [result (interpret-comparison [[1 "abc" 3]])]
      (is (= :failed (:status result)))
      (is (= (repeat 3 {"id" 1 "name" "abc"}) (:extra-rows result)))
      (is (= [] (:missing-rows result)))
      (is (= 0 (:truncated result)))))
  (testing "a negative delta is that many rows the output has too few"
    (let [result (interpret-comparison [[2 "def" -2]])]
      (is (= :failed (:status result)))
      (is (= [] (:extra-rows result)))
      (is (= (repeat 2 {"id" 2 "name" "def"}) (:missing-rows result))))))

(deftest interpret-mixed-deltas-test
  (testing "positive and negative deltas split between the two lists, in comparison order"
    (let [result (interpret-comparison [[1 "abc" 2] [2 "def" -1] [3 "ghi" 1]])]
      (is (= [{"id" 1 "name" "abc"} {"id" 1 "name" "abc"} {"id" 3 "name" "ghi"}]
             (:extra-rows result)))
      (is (= [{"id" 2 "name" "def"}] (:missing-rows result)))
      (is (= 0 (:truncated result))))))

(deftest interpret-cell-mismatches-test
  ;; Pairing a missing row with an extra one is guesswork except when there is exactly one of each.
  ;; Sorting both sides and pairing positionally for a larger diff reads as authoritative and is
  ;; arbitrary, so nothing is reported instead.
  (testing "one against one names only the columns whose values differ"
    (let [result (interpret-comparison [[1 "abc" 1] [1 "xyz" -1]])]
      (is (= [{:column "name" :expected "xyz" :actual "abc"}] (:cell-mismatches result)))))
  ;; The key is always present; "not paired" means it is empty, never missing.
  (testing "two against two is not paired"
    (is (= [] (:cell-mismatches (interpret-comparison [[1 "abc" 2] [1 "xyz" -2]])))))
  (testing "one missing and nothing extra is not paired"
    (is (= [] (:cell-mismatches (interpret-comparison [[1 "xyz" -1]])))))
  (testing "one extra and nothing missing is not paired"
    (is (= [] (:cell-mismatches (interpret-comparison [[1 "abc" 1]])))))
  (testing "one against one differing in no column reports nothing"
    (let [result (interpret-comparison [[1 "abc" 1] [1 "abc" -1]])]
      (is (= [] (:cell-mismatches result)))
      (is (= :failed (:status result))))))

(deftest interpret-truncation-test
  (testing "each list is capped at row-cap; :truncated counts what both lists dropped"
    (let [result (interpret-comparison [[1 "abc" (+ expectations.report/row-cap 3)]
                                        [2 "def" (- (+ expectations.report/row-cap 2))]])]
      (is (= expectations.report/row-cap (count (:extra-rows result))))
      (is (= expectations.report/row-cap (count (:missing-rows result))))
      (is (= 5 (:truncated result)))
      (is (= #{{"id" 1 "name" "abc"}} (set (:extra-rows result))))
      (is (= #{{"id" 2 "name" "def"}} (set (:missing-rows result)))))))

(deftest interpret-reports-declared-column-names-test
  ;; Resolution to the warehouse's spelling builds the SQL and nothing else: a failure names the
  ;; column the way the author wrote it, which is the way they can find it in their own test.
  (let [expectation (equals-rows id+name [{"id" 1 "name" "abc"}])]
    (is (= ["ID" "NAME"] (resolve-cols id+name ["ID" "NAME"])))
    (is (= [{"id" 1 "name" "abc"}]
           (:extra-rows (expectations.protocol/interpret expectation {:output-columns output-columns}
                                                         (probe-results [[1 "abc" 1]])))))))

(deftest interpret-cell-rendering-test
  (testing "a BigDecimal keeps its scale"
    (let [expectation (equals-rows [{:name "amount" :cast_type "DECIMAL(10,2)"}] [{"amount" 1.5}])
          result      (expectations.protocol/interpret
                       expectation
                       {:output-columns [{:name "AMOUNT" :database_type "NUMERIC"}]}
                       (probe-results [[1.50M 1] [1.5M -1]] [[1]]
                                      [{:name "AMOUNT" :database_type "NUMERIC"}
                                       {:name "__mb_delta" :database_type "BIGINT"}]))]
      (is (= [{"amount" "1.50"}] (:extra-rows result)))
      (is (= [{"amount" "1.5"}] (:missing-rows result)))
      (is (= [{:column "amount" :expected "1.5" :actual "1.50"}] (:cell-mismatches result)))))
  (testing "nil stays nil"
    (is (= [{"id" 1 "name" nil}] (:extra-rows (interpret-comparison [[1 nil 1]]))))))

;;; ---------------------------------------- resolve-columns ----------------------------------------

(deftest resolve-columns-exact-match-test
  (testing "an exact match wins over a case-insensitive one, whatever the order"
    (is (= ["id"] (resolve-cols [{:name "id" :cast_type "INTEGER"}] ["ID" "id"])))
    (is (= ["ID"] (resolve-cols [{:name "ID" :cast_type "INTEGER"}] ["ID" "id"])))))

(deftest resolve-columns-case-insensitive-test
  (testing "H2 and Snowflake fold an unquoted identifier up"
    (is (= ["ID" "NAME"] (resolve-cols id+name ["ID" "NAME"]))))
  (testing "Postgres folds it down"
    (is (= ["id" "name"] (resolve-cols [{:name "ID" :cast_type "INTEGER"}
                                        {:name "NAME" :cast_type "VARCHAR"}]
                                       ["id" "name"])))))

(deftest resolve-columns-preserves-declared-order-test
  (testing "resolved names come back in the order the author declared, not the table's"
    (is (= ["NAME" "ID"] (resolve-cols [{:name "name" :cast_type "VARCHAR"}
                                        {:name "id" :cast_type "INTEGER"}]
                                       ["ID" "NAME"])))))

(deftest resolve-columns-unknown-column-test
  (testing "a column the output does not have is refused, listing what it does have"
    (let [e (caught #(resolve-cols [{:name "nope" :cast_type "INTEGER"}] ["id" "name"]))]
      (is (= ::data-testing.errors/unknown-column (:error-type (ex-data e))))
      (is (= {:expectation "cols" :column "nope" :available ["id" "name"]}
             (dissoc (ex-data e) :error-type)))
      (is (re-find #"compares column \"nope\"" (ex-message e)))
      (is (re-find #"It has: id, name" (ex-message e))))))

(deftest resolve-columns-ambiguous-case-test
  ;; The output has both `id` and `ID`; `Id` matches neither exactly and both case-insensitively.
  ;; Ambiguity is its own refusal: reporting it as unknown-column would tell the author the output
  ;; "does not have" a column it arguably has twice over, and send them hunting for a typo.
  (testing "two case-insensitive matches refuse rather than pick one"
    (let [e (caught #(resolve-cols [{:name "Id" :cast_type "INTEGER"}] ["id" "ID"]))]
      (is (= ::data-testing.errors/ambiguous-column (:error-type (ex-data e))))
      (is (= {:expectation "cols" :column "Id" :candidates ["id" "ID"]}
             (dissoc (ex-data e) :error-type)))
      (is (re-find #"matches more than one output column: id, ID" (ex-message e))))))

;;; ------------------------------------------- EqualsSql -------------------------------------------

(defn- equals-sql
  "An `:equals`/`:sql` record."
  [sql]
  (build {:type :equals :name "sql form" :format :sql :sql sql}))

(def ^:private sql-context
  "A run's context for the SQL form, once its temp table `expected` exists: the plan's checked SQL for the expectation,
  the output `tmp_output`, and the expected table spelling its columns as H2 folds them."
  {:driver             :h2
   :output-table       "tmp_output"
   :expectation-query  "SELECT o.id, o.name FROM tmp_orders AS o JOIN __mb_output AS x ON o.id = x.id"
   :output-columns     output-columns
   :temp-tables        {"expected" "tmp_expected"}
   :temp-table-columns {"expected" [{:name "NAME" :database_type "CHARACTER VARYING"}
                                    {:name "ID" :database_type "INTEGER"}]}})

(deftest equals-sql-temp-table-test
  (testing "the expected rows are the SQL the run's context carries for the expectation, not the author's SQL"
    (is (= {"expected" {:query  (:expectation-query sql-context)
                        :params []}}
           (expectations.protocol/temp-tables (equals-sql "SELECT id, name FROM orders") sql-context)))))

(deftest equals-sql-probes-test
  (let [probes (expectations.protocol/probes (equals-sql "SELECT name, id FROM orders") sql-context)]
    (testing "both sides of the comparison list the columns in the expected table's order"
      (let [query (get-in probes [:comparison :query])]
        (is (re-find #"SELECT \"NAME\", \"ID\", 1 AS \"__mb_src\" FROM \"tmp_output\"" query) query)
        (is (re-find #"SELECT \"NAME\", \"ID\", -1 AS \"__mb_src\" FROM \"tmp_expected\"" query) query)))
    (testing "the expected rows are counted from the expected table"
      (is (re-find #"FROM \"tmp_expected\"" (get-in probes [:expected-count :query]))))))

(deftest ^:parallel comparison-probe-reads-past-the-rows-a-result-reports-test
  (let [limit (get-in (expectations.protocol/probes (equals-sql "SELECT name, id FROM orders") sql-context)
                      [:comparison :max-rows])]
    (testing "the comparison probe reads one more row than the most that a result reports"
      (is (= (inc (* 2 expectations.report/row-cap)) limit)))
    (testing "a comparison that fills the probe leaves rows out of the result, whichever side they are on"
      (doseq [[side delta-of] {"mostly extra"   (fn [i] (if (< i 3) -1 1))
                               "mostly missing" (fn [i] (if (< i 3) 1 -1))
                               "evenly"         (fn [i] (if (even? i) 1 -1))}]
        (let [result (interpret-comparison (mapv (fn [i] [i (str "n" i) (delta-of i)]) (range limit)))]
          (testing side
            (is (= :failed (:status result)))
            (is (pos? (:truncated result)))))))))

(deftest equals-sql-probes-resolve-against-the-output-test
  (testing "an expected column matches the output column that differs from it only in case"
    (let [context (assoc sql-context
                         :output-columns     [{:name "sum" :database_type "DECIMAL"}]
                         :temp-table-columns {"expected" [{:name "SUM" :database_type "INTEGER"}]})
          query   (get-in (expectations.protocol/probes (equals-sql "SELECT 10 AS sum") context)
                          [:comparison :query])]
      (is (re-find #"SELECT \"sum\", 1 AS \"__mb_src\" FROM \"tmp_output\"" query) query)
      (is (re-find #"SELECT \"SUM\", -1 AS \"__mb_src\" FROM \"tmp_expected\"" query) query)))
  (testing "an expected column the output lacks is refused, listing what the output has"
    (let [context (assoc sql-context :temp-table-columns {"expected" [{:name "NOPE" :database_type "INTEGER"}]})
          e       (caught #(expectations.protocol/probes (equals-sql "SELECT 1 AS nope") context))]
      (is (= ::data-testing.errors/unknown-column (:error-type (ex-data e))))
      (is (= {:expectation "sql form" :column "NOPE" :available ["ID" "NAME"]}
             (dissoc (ex-data e) :error-type))))))

(deftest equals-sql-interpret-test
  (let [interpret (fn [comparison expected-count]
                    (expectations.protocol/interpret
                     (equals-sql "SELECT name, id FROM orders")
                     sql-context
                     (assoc (probe-results comparison [[2]])
                            :expected-count {:rows    [[expected-count]]
                                             :columns [{:name "__mb_count" :database_type "BIGINT"}]})))]
    (testing "a pass reports the expected table's columns, typed as the output types them, and both row counts"
      (is (= {:name            "sql form"
              :type            :equals
              :status          :passed
              :columns         [{:name "NAME" :database_type "CHARACTER VARYING"}
                                {:name "ID" :database_type "INTEGER"}]
              :row-counts      {:actual 2 :expected 2}
              :extra-rows      []
              :missing-rows    []
              :truncated       0
              :cell-mismatches []}
             (interpret [] 2))))
    (testing "a one-for-one difference names the differing cell"
      (let [result (interpret [["abc" 1 1] ["xyz" 1 -1]] 3)]
        (is (= :failed (:status result)))
        (is (= {:actual 2 :expected 3} (:row-counts result)))
        (is (= [{"NAME" "abc" "ID" 1}] (:extra-rows result)))
        (is (= [{"NAME" "xyz" "ID" 1}] (:missing-rows result)))
        (is (= [{:column "NAME" :expected "xyz" :actual "abc"}] (:cell-mismatches result)))))))

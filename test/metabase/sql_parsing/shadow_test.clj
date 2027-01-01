(ns metabase.sql-parsing.shadow-test
  (:require
   [clojure.test :refer [deftest is testing use-fixtures]]
   [metabase.analytics-interface.core :as analytics]
   [metabase.sql-parsing.protocol :as protocol]
   [metabase.sql-parsing.shadow :as shadow]
   [metabase.test :as mt]
   [metabase.util :as u])
  (:import
   (java.util.concurrent ThreadPoolExecutor TimeUnit)))

(set! *warn-on-reflection* true)

(def ^:private ^:dynamic ^ThreadPoolExecutor *executor*
  "The thread pool the current test's shadow parsers compare on."
  nil)

(defn- drain-comparisons
  "Wait for every comparison of the current test to finish, its metric and gauge writes included.
  The parsers drop any comparison after this."
  []
  (.shutdown *executor*)
  ;; throw rather than assert: the fixture has no test var to report under
  (when-not (.awaitTermination *executor* 10 TimeUnit/SECONDS)
    (throw (ex-info "Shadow comparisons still running after ten seconds" {}))))

(use-fixtures :each (fn [thunk]
                      (binding [*executor* (#'shadow/executor)]
                        (try
                          (thunk)
                          (finally
                            ;; so no comparison writes to the next test's registry
                            (drain-comparisons))))))

(defn- stub-parser
  "A SqlParser whose every method calls `(f method-keyword args)`."
  [f]
  (reify protocol/SqlParser
    (referenced-tables [_ dialect sql] (f :referenced-tables [dialect sql]))
    (referenced-fields [_ dialect sql] (f :referenced-fields [dialect sql]))
    (simple-query [_ dialect sql] (f :simple-query [dialect sql]))
    (add-into-clause [_ dialect sql table-name] (f :add-into-clause [dialect sql table-name]))
    (add-insert-clause [_ dialect sql table-name] (f :add-insert-clause [dialect sql table-name]))
    (field-references [_ dialect sql] (f :field-references [dialect sql]))
    (replace-names [_ dialect sql replacements] (f :replace-names [dialect sql replacements]))
    (swap-tables [_ dialect sql replacements] (f :swap-tables [dialect sql replacements]))
    (ambiguous-comment [_ dialect sql] (f :ambiguous-comment [dialect sql]))
    (unparsed-commands [_ dialect sql] (f :unparsed-commands [dialect sql]))
    (statement-types [_ dialect sql] (f :statement-types [dialect sql]))
    (single-stmt-of-type [_ dialect sql stmt-type check-rebuild?] (f :single-stmt-of-type [dialect sql stmt-type check-rebuild?]))
    (transpile-sql [_ sql from-dialect to-dialect] (f :transpile-sql [sql from-dialect to-dialect]))
    (join-steps [_ dialect sql] (f :join-steps [dialect sql]))))

(defn- shadow-parser
  [primary shadow & {:keys [sample? log-difference! record-difference!]
                     :or   {sample? (constantly true), log-difference! (fn [_]), record-difference! (fn [_])}}]
  (shadow/parser {:primary-backend :sqlglot, :primary primary
                  :shadow-backend :sqlglot-java, :shadow shadow
                  :sample? sample?, :log-difference! log-difference!, :record-difference! record-difference!
                  :executor *executor*}))

(defn- comparisons
  [system method outcome]
  (or (mt/metric-value system :metabase-sql-parsing/shadow-comparisons
                       {:method method, :dialect "postgres", :outcome outcome})
      0))

(defn- wait-until
  "Wait until `(done?)` is true, for at most ten seconds."
  [done?]
  (let [deadline (u/deadline-in 10000)]
    (while (and (not (done?)) (not (u/deadline-passed? deadline)))
      (Thread/sleep 10))))

(defn- wait-for-comparisons
  "Wait until `n` comparisons of `method` have finished, whatever their outcome."
  [system method n]
  (wait-until #(<= n (reduce + (map (fn [outcome] (comparisons system method outcome))
                                    ["match" "mismatch" "error-type-mismatch" "primary-only-error"
                                     "shadow-only-error"])))))

(defn- call-every-method
  [parser]
  {:referenced-tables        (protocol/referenced-tables parser "postgres" "sql")
   :referenced-fields        (protocol/referenced-fields parser "postgres" "sql")
   :simple-query             (protocol/simple-query parser "postgres" "sql")
   :add-into-clause          (protocol/add-into-clause parser "postgres" "sql" "t")
   :add-insert-clause        (protocol/add-insert-clause parser "postgres" "sql" "t")
   :field-references         (protocol/field-references parser "postgres" "sql")
   :replace-names            (protocol/replace-names parser "postgres" "sql" {})
   :swap-tables              (protocol/swap-tables parser "postgres" "sql" {})
   :ambiguous-comment        (protocol/ambiguous-comment parser "postgres" "sql")
   :unparsed-commands        (protocol/unparsed-commands parser "postgres" "sql")
   :statement-types          (protocol/statement-types parser "postgres" "sql")
   :single-stmt-of-type      (protocol/single-stmt-of-type parser "postgres" "sql" "read" false)
   :transpile-sql            (protocol/transpile-sql parser "sql" "postgres" "mysql")
   :join-steps               (protocol/join-steps parser "postgres" "sql")})

(deftest every-method-answers-with-the-primary-test
  (mt/with-prometheus-system! [_ system]
    (let [calls  (atom [])
          ;; the methods that rewrite SQL answer with SQL, the others with a map
          answer (fn [method args]
                   (if (#{:add-into-clause :add-insert-clause :replace-names} method)
                     (pr-str {:method method, :args args})
                     {:method method, :args args}))
          parser (shadow-parser (stub-parser answer)
                                (stub-parser (fn [method args] (swap! calls conj [method args]) (answer method args))))
          result (call-every-method parser)]
      (testing "the caller gets the primary's value for every protocol method"
        (is (= (set (map (comp keyword name) (keys (:sigs protocol/SqlParser))))
               (set (keys result))))
        (doseq [[method value] result]
          (is (= method (:method (cond-> value (string? value) read-string))))))
      (testing "and every method runs on the shadow parser with the same arguments"
        (doseq [method (keys result)]
          (wait-for-comparisons system (name method) 1)
          (is (== 1 (comparisons system (name method) "match")) (name method)))
        (is (= (set (map (fn [[method value]] [method (:args (cond-> value (string? value) read-string))]) result))
               (set @calls)))))))

(deftest primary-exception-is-rethrown-unchanged-test
  (mt/with-prometheus-system! [_ system]
    (let [error  (protocol/call-failed-ex "ParseError: Invalid expression")
          parser (shadow-parser (stub-parser (fn [_ _] (throw error)))
                                (stub-parser (fn [_ _] [])))]
      (is (identical? error (try (protocol/referenced-tables parser "postgres" "sql")
                                 (catch Exception e e))))
      (wait-for-comparisons system "referenced-tables" 1)
      (is (== 1 (comparisons system "referenced-tables" "primary-only-error"))))))

(deftest no-comparison-unless-sampled-test
  (mt/with-prometheus-system! [_ system]
    (let [shadow-calls (atom 0)
          parser       (shadow-parser (stub-parser (fn [_ _] []))
                                      (stub-parser (fn [_ _] (swap! shadow-calls inc) []))
                                      :sample? (constantly false))]
      (protocol/referenced-tables parser "postgres" "sql")
      (drain-comparisons)
      (is (zero? @shadow-calls))
      (is (zero? (comparisons system "referenced-tables" "match"))))))

(deftest slow-shadow-drops-comparisons-test
  (testing "a shadow parser that does not return never delays the caller; comparisons past the queue are dropped"
    (mt/with-prometheus-system! [_ system]
      (let [release (promise)
            parser  (shadow-parser (stub-parser (fn [_ _] []))
                                   (stub-parser (fn [_ _] @release [])))]
        (try
          (dotimes [_ 100]
            (is (= [] (protocol/referenced-tables parser "postgres" "sql"))))
          ;; two running, 64 waiting
          (is (== 34 (comparisons system "referenced-tables" "dropped")))
          (finally
            (deliver release true)))
        (testing "the 66 that found room run on the parser's pool"
          (drain-comparisons)
          (is (== 66 (.getCompletedTaskCount *executor*))))))))

(deftest comparison-that-throws-is-counted-test
  (mt/with-prometheus-system! [_ system]
    ;; single-stmt-of-type normalization updates the :sql key of a map; a vector has no such key
    (let [parser (shadow-parser (stub-parser (fn [_ _] [1])) (stub-parser (fn [_ _] [1])))]
      (is (= [1] (protocol/single-stmt-of-type parser "postgres" "sql" "read" false)))
      (wait-until #(pos? (comparisons system "single-stmt-of-type" "comparison-failed")))
      (is (== 1 (comparisons system "single-stmt-of-type" "comparison-failed"))))))

(deftest difference-logs-method-dialect-and-caller-thread-test
  (testing "a difference logs the method, dialect and caller's thread, never the SQL, at most once a minute per method"
    (mt/with-prometheus-system! [_ system]
      (let [messages (atom [])
            parser   (shadow-parser (stub-parser (fn [_ _] [[nil nil "a"]]))
                                    (stub-parser (fn [_ _] [[nil nil "b"]]))
                                    :log-difference! #(swap! messages conj %))
            sql      "SELECT secret_column FROM secret_table"]
        (dotimes [_ 3]
          (protocol/referenced-tables parser "postgres" sql))
        (protocol/referenced-fields parser "postgres" sql)
        (wait-for-comparisons system "referenced-tables" 3)
        (wait-for-comparisons system "referenced-fields" 1)
        ;; two background threads write the messages, so either can come first
        (is (= [(str "SQL parsing shadow: mismatch on referenced-fields (postgres) between sqlglot and sqlglot-java, "
                     "caller thread " (.getName (Thread/currentThread)))
                (str "SQL parsing shadow: mismatch on referenced-tables (postgres) between sqlglot and sqlglot-java, "
                     "caller thread " (.getName (Thread/currentThread)))]
               (sort @messages)))
        (is (not-any? #(re-find #"secret" %) @messages))))))

(deftest difference-is-recorded-with-its-input-test
  (testing "each difference, and no match, goes to record-difference! with the SQL, the arguments and both results"
    (mt/with-prometheus-system! [_ system]
      (let [records (atom [])
            error   (protocol/call-failed-ex "ParseError: Invalid expression")
            parser  (shadow-parser (stub-parser (fn [method _]
                                                  (case method
                                                    :referenced-tables [[nil nil "a"]]
                                                    :add-into-clause   "SELECT 1"
                                                    :simple-query      {:is_simple true})))
                                   (stub-parser (fn [method _]
                                                  (case method
                                                    :referenced-tables [[nil nil "b"]]
                                                    :add-into-clause   (throw error)
                                                    :simple-query      {:is_simple true})))
                                   :record-difference! #(swap! records conj %))]
        (dotimes [_ 2]
          (protocol/referenced-tables parser "postgres" "SELECT * FROM a"))
        (protocol/add-into-clause parser "postgres" "SELECT 1" "t")
        (protocol/simple-query parser "postgres" "SELECT 1")
        (wait-for-comparisons system "referenced-tables" 2)
        (wait-for-comparisons system "add-into-clause" 1)
        (wait-for-comparisons system "simple-query" 1)
        (is (= (cons {:method          :add-into-clause
                      :dialect         "postgres"
                      :outcome         :shadow-only-error
                      :primary-backend :sqlglot
                      :shadow-backend  :sqlglot-java
                      :sql             "SELECT 1"
                      :args            ["t"]
                      :primary         {:value "SELECT 1"}
                      :shadow          {:error "ParseError", :message (ex-message error)}}
                     (repeat 2 {:method          :referenced-tables
                                :dialect         "postgres"
                                :outcome         :mismatch
                                :primary-backend :sqlglot
                                :shadow-backend  :sqlglot-java
                                :sql             "SELECT * FROM a"
                                :args            []
                                :primary         {:value [[nil nil "a"]]}
                                :shadow          {:value [[nil nil "b"]]}}))
               (sort-by (comp name :method) @records)))))))

(deftest record-failure-answers-with-the-primary-test
  (testing "a record that throws does not change what the caller gets, and the comparison still counts"
    (mt/with-prometheus-system! [_ system]
      (let [parser (shadow-parser (stub-parser (fn [_ _] [[nil nil "a"]]))
                                  (stub-parser (fn [_ _] [[nil nil "b"]]))
                                  :record-difference! (fn [_] (throw (RuntimeException. "app DB is down"))))]
        (is (= [[nil nil "a"]] (protocol/referenced-tables parser "postgres" "sql")))
        (wait-for-comparisons system "referenced-tables" 1)
        (is (== 1 (comparisons system "referenced-tables" "mismatch")))))))

(defn- outcome [value] {:value value})
(defn- thrown [error] {:thrown (protocol/call-failed-ex error)})

(deftest classify-test
  (testing "values"
    (is (= :match (shadow/classify :referenced-tables (outcome [[nil nil "a"]]) (outcome [[nil nil "a"]]))))
    (is (= :mismatch (shadow/classify :referenced-tables (outcome [[nil nil "a"]]) (outcome [])))))
  (testing "errors are compared by type, not message"
    (is (= :match (shadow/classify :simple-query (thrown "ParseError: Expected ]") (thrown "ParseError: Expecting ]"))))
    (is (= :error-type-mismatch (shadow/classify :simple-query (thrown "ParseError: x") (thrown "TokenError: x"))))
    (is (= :primary-only-error (shadow/classify :simple-query (thrown "ParseError: x") (outcome {:is_simple true}))))
    (is (= :shadow-only-error (shadow/classify :simple-query (outcome {:is_simple true}) (thrown "ParseError: x"))))))

(deftest classify-join-steps-refusal-test
  (testing "join-steps: refusals that describe their sources differently are mismatches"
    (let [refused (fn [alias]
                    (outcome {:status "unsupported"
                              :reason "comma-join"
                              :from   {:source "table", :table [nil nil "a"], :alias "a"}
                              :steps  [{:source "table", :table [nil nil "b"], :alias alias, :strategy "cross"}]}))]
      (is (= :match (shadow/classify :join-steps (refused "b") (refused "b"))))
      (is (= :mismatch (shadow/classify :join-steps (refused "b") (refused "c")))))))

(deftest classify-logical-value-test
  (testing "differences callers do not see are not mismatches"
    (testing "field-references: the order of used fields, at every level"
      (let [a {:type "single_column" :column "a"}
            b {:type "single_column" :column "b"}]
        (is (= :match (shadow/classify :field-references
                                       (outcome {:used_fields [a b]
                                                 :returned_fields [{:type "custom_field" :used_fields [a b]}]
                                                 :errors []})
                                       (outcome {:used_fields [b a]
                                                 :returned_fields [{:type "custom_field" :used_fields [b a]}]
                                                 :errors []}))))
        (is (= :mismatch (shadow/classify :field-references
                                          (outcome {:used_fields [] :returned_fields [a b] :errors []})
                                          (outcome {:used_fields [] :returned_fields [b a] :errors []}))))))
    (testing "transpile-sql: layout, but not what is inside literals, quoted names or comments"
      (doseq [[a b] [["SELECT\n  a\nFROM t\nJOIN b\n  ON x" "SELECT\n  a\nFROM t\nJOIN b ON x"]
                     ["WHERE (\n  a = 1\n)" "WHERE (a = 1)"]]]
        (is (= :match (shadow/classify :transpile-sql
                                       (outcome {:status "success" :transpiled_sql a})
                                       (outcome {:status "success" :transpiled_sql b})))))
      (doseq [[a b] [["SELECT a FROM t TABLESAMPLE (1)" "SELECT a FROM t"]
                     ["SELECT 'a  b'" "SELECT 'a b'"]
                     ["SELECT \"a  b\"" "SELECT \"a b\""]
                     ["SELECT 1 /* a  b */" "SELECT 1 /* a b */"]
                     ["SELECT 'it''s  x'" "SELECT 'it''s x'"]]]
        (is (= :mismatch (shadow/classify :transpile-sql
                                          (outcome {:status "success" :transpiled_sql a})
                                          (outcome {:status "success" :transpiled_sql b})))
            a)))
    (testing "transpile-sql: the error message, when both report an error"
      (is (= :match (shadow/classify :transpile-sql
                                     (outcome {:status "error" :reason "parse_error" :error_message "Expected ]"})
                                     (outcome {:status "error" :reason "parse_error" :error_message "Expecting ]"}))))
      (is (= :mismatch (shadow/classify :transpile-sql
                                        (outcome {:status "error" :reason "multiple_statements"})
                                        (outcome {:status "error" :reason "parse_error"})))))
    (testing "single-stmt-of-type: the error message, when both report an error"
      (let [failed (fn [error] {:is_single_stmt? false :allowed_stmt_type? false :reason "unparseable" :error error})]
        (is (= :match (shadow/classify :single-stmt-of-type
                                       (outcome (failed "Invalid expression / Unexpected token. Line 1, Col: 8."))
                                       (outcome (failed "Expected table name but got <Token token_type: ...>")))))
        (is (= :mismatch (shadow/classify :single-stmt-of-type
                                          (outcome (failed "Invalid expression"))
                                          (outcome (dissoc (failed "Invalid expression") :error)))))))
    (testing "field-references: the shape of an error, as the parsers return it"
      (is (= :match (shadow/classify :field-references
                                     (outcome {:used_fields [] :returned_fields [] :errors [[["type" "syntax_error"]]]})
                                     (outcome {:used_fields [] :returned_fields [] :errors [{:type "syntax_error"}]})))))
    (testing "simple-query: the wording of the reason"
      (is (= :match (shadow/classify :simple-query
                                     (outcome {:is_simple false :reason "Contains a Union"})
                                     (outcome {:is_simple false :reason "Contains a UNION"}))))
      (is (= :mismatch (shadow/classify :simple-query (outcome {:is_simple false}) (outcome {:is_simple true})))))))

(deftest sampling-failure-answers-with-the-primary-test
  (mt/with-prometheus-system! [_ _system]
    (let [error  (protocol/call-failed-ex "ParseError: x")
          parser (fn [primary]
                   (shadow-parser (stub-parser primary)
                                  (stub-parser (fn [_ _] []))
                                  :sample? (fn [_] (throw (ex-info "Error parsing Setting" {})))))]
      (is (= [[nil nil "t"]] (protocol/referenced-tables (parser (fn [_ _] [[nil nil "t"]])) "postgres" "sql")))
      (is (identical? error (try (protocol/referenced-tables (parser (fn [_ _] (throw error))) "postgres" "sql")
                                 (catch Exception e e))))
      (drain-comparisons)
      (is (zero? (.getCompletedTaskCount *executor*))))))

(deftest metric-failure-answers-with-the-primary-test
  (testing "a metric that cannot be written does not replace the primary's value or exception"
    (let [error  (protocol/call-failed-ex "ParseError: x")
          parser (fn [primary shadow]
                   (shadow-parser (stub-parser primary) (stub-parser shadow)))]
      (mt/with-dynamic-fn-redefs [analytics/inc!       (fn [& _] (throw (RuntimeException. "error when updating metric")))
                                  analytics/observe!   (fn [& _] (throw (RuntimeException. "error when updating metric")))
                                  analytics/set-gauge! (fn [& _] (throw (RuntimeException. "error when updating metric")))]
        (is (= [] (protocol/referenced-tables (parser (fn [_ _] []) (fn [_ _] [])) "postgres" "sql")))
        (is (identical? error (try (protocol/referenced-tables (parser (fn [_ _] (throw error)) (fn [_ _] []))
                                                               "postgres" "sql")
                                   (catch Exception e e))))
        (let [release (promise)
              stuck   (parser (fn [_ _] []) (fn [_ _] @release []))]
          (try
            ;; past two threads and 64 waiting, so the comparison is dropped
            (dotimes [_ 70]
              (is (= [] (protocol/referenced-tables stuck "postgres" "sql"))))
            (finally
              (deliver release true))))))))

(deftest in-flight-gauge-shows-a-stuck-shadow-test
  (mt/with-prometheus-system! [_ system]
    (let [release (promise)
          started (atom 0)
          parser  (shadow-parser (stub-parser (fn [_ _] []))
                                 (stub-parser (fn [_ _] (swap! started inc) @release [])))]
      (try
        (dotimes [_ 5]
          (protocol/referenced-tables parser "postgres" "sql"))
        (is (== 5 (mt/metric-value system :metabase-sql-parsing/shadow-in-flight {:parser "sqlglot-java"})))
        (testing "both threads take a comparison, rather than one waiting behind the other"
          (wait-until #(<= 2 @started))
          (Thread/sleep 50)
          (is (= 2 @started)))
        (finally
          (deliver release true)))
      (drain-comparisons)
      (is (zero? (mt/metric-value system :metabase-sql-parsing/shadow-in-flight {:parser "sqlglot-java"}))))))

(deftest ^:parallel log-due?-test
  (let [next-logged (atom {})
        due?        #(#'shadow/log-due? next-logged %)]
    (testing "the first difference for a method logs, and a second inside the interval does not"
      (is (= [true false] [(due? :referenced-tables) (due? :referenced-tables)])))
    (testing "each method has its own interval"
      (is (true? (due? :referenced-fields))))
    (testing "once the interval has passed, the method logs again"
      (swap! next-logged assoc :referenced-tables (u/deadline-in 0))
      (is (true? (due? :referenced-tables))))))

(ns ^:mb/driver-tests metabase-enterprise.data-testing.write-runner-test
  "Runs of a subject that modifies existing tables instead of returning rows. A write plan stands in for a card's own
  plan, so the runner's write step is tested apart from any subject type."
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.data-testing.errors :as data-testing.errors]
   [metabase-enterprise.data-testing.executor :as data-testing.executor]
   [metabase-enterprise.data-testing.models.card-test :as data-testing.models.card-test]
   [metabase-enterprise.data-testing.runner :as data-testing.runner]
   [metabase-enterprise.data-testing.subject :as data-testing.subject]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase.app-db.core :as mdb]
   [metabase.driver :as driver]
   [metabase.lib.core :as lib]
   [metabase.query-processor :as qp]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.malli.registry :as mr]
   [toucan2.core :as t2])
  (:import
   (clojure.lang ExceptionInfo)))

(set! *warn-on-reflection* true)

(defn- drivers-that-write
  "The test drivers that run tests and actions."
  []
  (mt/normal-drivers-with-feature :transforms/testing :actions))

(defn- people-rows
  "An input standing in for the people table with two people, 1 and 2, each named `paid`."
  []
  {:table   (data-testing.test-util/table-ref :people)
   :format  :rows
   :columns (data-testing.test-util/id+name)
   :rows    [{"id" 1 "name" "paid"} {"id" 2 "name" "paid"}]})

(defn- write-plan
  "A `::data-testing.subject/subject-plan` that runs `sql` with `params` on the Database with `database-id`."
  [database-id sql params]
  {:database (data-testing.subject/testable-database database-id)
   :compiled {:query sql :params params}
   :native?  true
   :writes?  true})

(defn- do-with-write-plan!
  "Call `f` with a function returning the `:parameters` of each definition `subject-plan` was called with. While `f`
  runs, `subject-plan` returns the write `sql` with `params`, on the Database with `database-id`, for any subject."
  [database-id sql params f]
  (let [asked (atom [])]
    (data-testing.test-util/do-with-writable-connection!
     database-id
     (fn []
       (with-redefs [data-testing.subject/subject-plan (fn [_subject-type _subject definition]
                                                         (swap! asked conj (:parameters definition))
                                                         (write-plan database-id sql params))]
         (f #(deref asked)))))))

(defn- people-card
  "The columns of a card whose query reads the people table. A write plan takes the place of its query."
  []
  {:dataset_query (lib/native-query (mt/metadata-provider)
                                    (str "SELECT id FROM " (data-testing.test-util/qualified :people)))})

(defn- do-with-write-subject!
  "Call `f` with a saved [[people-card]] and a function returning the `:parameters` of each definition `subject-plan`
  was called with. While `f` runs, `subject-plan` returns the write `sql` with `params` on the test database, for any
  subject."
  [sql params f]
  (mt/with-temp [:model/Card card (people-card)]
    (do-with-write-plan! (mt/id) sql params #(f card %))))

(defn- run-write!
  "Run a saved test of the write `sql` with `params`, over `inputs`, checking `expectations`, on the Database with
  `database-id` (by default the test database), started by crowberto."
  ([sql params inputs expectations]
   (run-write! (mt/id) sql params inputs expectations))
  ([database-id sql params inputs expectations]
   (do-with-write-plan!
    database-id sql params
    (fn [_asked]
      (data-testing.test-util/run-card-test! (people-card) inputs expectations)))))

(defn- refund-1
  "The UPDATE of the people table that sets `name` to the first parameter where `id` is the second. Every test passes
  `[\"refunded\" 1]`."
  []
  (str "UPDATE " (data-testing.test-util/qualified :people) " SET name = ? WHERE id = ?"))

(def ^:private refunded-only-1
  "An expectation that reads the people table after the write: 1 is `refunded`, 2 is `paid`, and there are no others."
  {:type :empty
   :name "only person 1 is refunded"
   :sql  "SELECT * FROM %s WHERE (id = 1 AND name <> 'refunded') OR (id = 2 AND name <> 'paid') OR id NOT IN (1, 2)"})

(defn- reading
  "`expectation` with its SQL reading the people table."
  [expectation]
  (update expectation :sql format (data-testing.test-util/qualified :people)))

(defn- run-refusal!
  "The `:error-type` and message of the refusal of a test of the write `sql` with `params` over the people input, or
  nil when it is not refused."
  [sql params]
  (data-testing.test-util/refusal #(run-write! sql params [(people-rows)] [(reading refunded-only-1)])))

(deftest ^:parallel write-plan-is-a-subject-plan-test
  (mt/test-drivers (drivers-that-write)
    (let [plan (write-plan (mt/id) (refund-1) ["refunded" 1])]
      (testing "the plan these tests use in place of a subject's passes the write branch of the subject-plan schema"
        (is (mr/validate ::data-testing.subject/subject-plan plan)))
      (testing "control: the write branch refuses a write plan with an output label, which only a read plan has"
        (is (not (mr/validate ::data-testing.subject/subject-plan (assoc plan :output-label "people"))))))))

(deftest write-runs-on-the-inputs-test
  (mt/test-drivers (drivers-that-write)
    (testing "the write changes the input's rows, and the expectations read them after it"
      (is (=? {:status       :passed
               :expectations [{:name "only person 1 is refunded" :status :passed}]}
              (run-write! (refund-1) ["refunded" 1] [(people-rows)] [(reading refunded-only-1)]))))
    (testing "an expectation that reads the rows as they were before the write fails"
      (is (=? {:status       :failed
               :expectations [{:name "person 1 is paid" :status :failed}]}
              (run-write! (refund-1) ["refunded" 1] [(people-rows)]
                          [(reading {:type :empty :name "person 1 is paid" :sql "SELECT * FROM %s WHERE name <> 'paid'"})]))))
    (testing "the run reports the temp table of each input and no output table"
      (is (= [(data-testing.test-util/qualified :people)]
             (vals (:tables (run-write! (refund-1) ["refunded" 1] [(people-rows)] [(reading refunded-only-1)]))))))))

(deftest writing-test-runs-in-a-worktree-test
  (mt/test-drivers (drivers-that-write)
    (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id} {:branch "test-branch"}]
      (let [recorded? (fn [test-id]
                        (t2/exists? :model/DataTestRun :test_type :card :test_id test-id))
            test-id   (mdb/with-worktree-scope worktree-id
                        (mt/with-temp [:model/Card     {card-id :id} (people-card)
                                       :model/CardTest {test-id :id} {:card_id      card-id
                                                                      :inputs       [(people-rows)]
                                                                      :expectations [(reading refunded-only-1)]}]
                          (do-with-write-plan!
                           (mt/id) (refund-1) ["refunded" 1]
                           (fn [_asked]
                             (testing "a test whose subject writes, saved in a remote-sync worktree, runs there"
                               (is (=? {:status       :passed
                                        :expectations [{:name "only person 1 is refunded" :status :passed}]}
                                       (data-testing.test-util/run-as-admin!
                                        :card
                                        (t2/select-one :model/Card :id card-id)
                                        (t2/select-one :model/CardTest :id test-id)))))
                             (testing "its run is recorded in the worktree"
                               (is (recorded? test-id)))))
                          test-id))]
        (try
          (testing "the main app does not see the run"
            (is (not (recorded? test-id))))
          (finally
            (mdb/with-worktree-scope worktree-id
              (t2/delete! :model/DataTestRun :test_type :card :test_id test-id))))))))

(deftest write-qualifying-columns-by-the-written-table-test
  (let [passed {:status       :passed
                :expectations [{:name "only person 1 is refunded" :status :passed}]}]
    (mt/test-drivers (drivers-that-write)
      (let [{people-schema :schema people-name :name} (data-testing.test-util/table-ref :people)
            people                                    (data-testing.test-util/qualified :people)]
        (testing "a column qualified by the name of the table the statement writes resolves to the input"
          (is (=? passed
                  (run-write! (str "UPDATE " people " SET name = ? WHERE " people-name ".id = ?")
                              ["refunded" 1] [(people-rows)] [(reading refunded-only-1)]))))
        ;; A MySQL table has no schema: there this case would repeat the one above.
        (when-not (str/blank? people-schema)
          (testing "so does one qualified by the schema and the name"
            (is (=? passed
                    (run-write! (str "UPDATE " people " SET name = ? WHERE " people ".id = ?")
                                ["refunded" 1] [(people-rows)] [(reading refunded-only-1)])))))))
    ;; MySQL refuses a subquery that reads the table the statement writes.
    (mt/test-driver :postgres
      (let [people-name (:name (data-testing.test-util/table-ref :people))
            people      (data-testing.test-util/qualified :people)]
        (testing "a subquery that reads the written table by name: its qualifier names the table the subquery reads"
          (is (=? passed
                  (run-write! (str "UPDATE " people " SET name = ? WHERE " people-name ".id = "
                                   "(SELECT min(" people-name ".id) FROM " people ")")
                              ["refunded"] [(people-rows)] [(reading refunded-only-1)]))))))))

(defn- int-rows
  "A rows input standing in for the test-data table `table-key` with `rows`, whose columns, all integers, are the keys
  of the first row."
  [table-key rows]
  (let [[int-type] (data-testing.test-util/cast-types)]
    {:table   (data-testing.test-util/table-ref table-key)
     :format  :rows
     :columns (mapv (fn [column] {:name column :cast_type int-type}) (keys (first rows)))
     :rows    rows}))

(deftest write-with-a-parenthesized-join-test
  ;; The drivers this test has run on.
  (mt/test-drivers (set/intersection (drivers-that-write) #{:postgres :mysql})
    (let [people      (data-testing.test-util/qualified :people)
          orders      (data-testing.test-util/qualified :orders)
          products    (data-testing.test-util/qualified :products)
          people-name (:name (data-testing.test-util/table-ref :people))
          ;; Person 1 has the one order, of the one product.
          inputs      [(people-rows)
                       (int-rows :orders [{"id" 10 "user_id" 1 "product_id" 5}])
                       (int-rows :products [{"id" 5}])]
          passed      {:status       :passed
                       :expectations [{:name "only person 1 is refunded" :status :passed}]}
          ;; The UPDATE that names the joined tables by their own names.
          by-name     (case driver/*driver*
                        :postgres (str "UPDATE " people " SET name = ? FROM (" orders " JOIN " products
                                       " ON products.id = orders.product_id)"
                                       " WHERE " people-name ".id = orders.user_id AND products.id = ?")
                        :mysql    (str "UPDATE " people " JOIN (" orders " JOIN " products
                                       " ON products.id = orders.product_id) ON " people-name ".id = orders.user_id"
                                       " SET " people-name ".name = ? WHERE products.id = ?"))]
      (testing "tables in a parenthesized join, named by their own names, are read from their inputs"
        (is (=? passed
                (run-write! by-name ["refunded" 5] inputs [(reading refunded-only-1)]))))
      (testing "and named by aliases"
        (is (=? passed
                (run-write! (case driver/*driver*
                              :postgres (str "UPDATE " people " SET name = ? FROM (" orders " o JOIN " products
                                             " p ON p.id = o.product_id) WHERE " people-name ".id = o.user_id AND p.id = ?")
                              :mysql    (str "UPDATE " people " JOIN (" orders " o JOIN " products
                                             " p ON p.id = o.product_id) ON " people-name ".id = o.user_id"
                                             " SET " people-name ".name = ? WHERE p.id = ?"))
                            ["refunded" 5] inputs [(reading refunded-only-1)]))))
      (testing "control: an expectation that the write should fail does fail"
        (is (=? {:status :failed}
                (run-write! by-name ["refunded" 5] inputs
                            [(reading {:type :empty :name "nobody is refunded" :sql "SELECT * FROM %s WHERE name = 'refunded'"})]))))
      (when (= :postgres driver/*driver*)
        (testing "a parenthesized join in the USING of a DELETE"
          (is (=? {:status :passed}
                  (run-write! (str "DELETE FROM " people " USING (" orders " JOIN " products
                                   " ON products.id = orders.product_id)"
                                   " WHERE " people-name ".id = orders.user_id AND products.id = ?")
                              [5] inputs
                              [(reading {:type :empty :name "only person 2 is left" :sql "SELECT * FROM %s WHERE id <> 2"})
                               (reading {:type :empty
                                         :name "person 2 is left"
                                         :sql  "SELECT 1 AS missing WHERE NOT EXISTS (SELECT * FROM %s WHERE id = 2)"})]))))))))

(deftest write-with-a-comment-form-the-database-reads-another-way-is-refused-test
  (mt/test-drivers (drivers-that-write)
    (let [people  (data-testing.test-util/qualified :people)
          refused (fn [sql expectation]
                    (data-testing.test-util/refusal #(run-write! sql ["refunded" 1] [(people-rows)] [expectation])
                                                    :form :expectation))]
      (testing "control: a write statement and an expectation with a carriage return before a line feed run"
        (is (nil? (refused (str "UPDATE " people "\r\nSET name = ? WHERE id = ?")
                           (update (reading refunded-only-1) :sql str/replace " WHERE " "\r\nWHERE ")))))
      (testing "a write statement with a carriage return and no line feed after it is refused as the query under test"
        (is (=? {:error-type ::data-testing.errors/ambiguous-comment
                 :form       "lone-carriage-return"
                 :message    #"The SQL of the query under test holds a carriage return .* which tables the SQL names\. .*"}
                (refused (str "UPDATE " people "\rSET name = ? WHERE id = ?") (reading refunded-only-1)))))
      (testing "so is an expectation of a test whose subject writes, which the refusal names"
        (is (=? {:error-type  ::data-testing.errors/ambiguous-comment
                 :form        "lone-carriage-return"
                 :expectation "only person 1 is refunded"
                 :message     #"The SQL of expectation \"only person 1 is refunded\" holds a carriage return .* which tables the SQL names\. .*"}
                (refused (refund-1) (update (reading refunded-only-1) :sql str/replace " WHERE " "\rWHERE ")))))
      (mt/test-driver :mysql
        ;; The orders table has no input. A write that reads it reads the real one, and the SQL that names it is a
        ;; comment to the parser.
        (testing "control: a comment that MySQL reads as a comment too is not refused"
          (is (nil? (refused (str (refund-1) " /* OR id IN (SELECT user_id FROM orders) */") (reading refunded-only-1))))
          (is (nil? (refused (str (refund-1) " -- OR id IN (SELECT user_id FROM orders)\n") (reading refunded-only-1)))))
        (testing "the body of a `/*! ... */` comment, which MySQL runs"
          (is (=? {:error-type ::data-testing.errors/ambiguous-comment
                   :form       "executable-comment"
                   :message    #"The SQL of the query under test holds a comment that opens with .* which tables the SQL names\. .*"}
                  (refused (str (refund-1) " /*! OR id IN (SELECT user_id FROM orders) */") (reading refunded-only-1)))))
        (testing "text after `--` with no space, which MySQL runs"
          (is (=? {:error-type ::data-testing.errors/ambiguous-comment
                   :form       "bare-dash-comment"
                   :message    #"The SQL of the query under test holds `--` with no space after it.* which tables the SQL names\. .*"}
                  (refused (str (refund-1) " --1 + (SELECT max(user_id) FROM orders)\n") (reading refunded-only-1)))))))))

(deftest write-with-a-comment-form-inside-a-string-literal-runs-test
  (mt/test-drivers (drivers-that-write)
    (let [people (data-testing.test-util/qualified :people)
          ;; A test of the UPDATE that names person 1 `literal`, a string literal as SQL. Its first expectation reads
          ;; the new name, and its second finds the changed row, so the run fails only if the write ran.
          run!   (fn [literal]
                   (try
                     (run-write! (str "UPDATE " people " SET name = " literal " WHERE id = ?") [1] [(people-rows)]
                                 [{:type :empty
                                   :name "person 1 has the new name"
                                   :sql  (str "SELECT * FROM " people " WHERE (id = 1 AND name <> " literal ")"
                                              " OR (id = 2 AND name <> 'paid') OR id NOT IN (1, 2)")}
                                  {:type :empty
                                   :name "person 1 keeps the old name"
                                   :sql  (str "SELECT * FROM " people " WHERE id = 1 AND name <> 'paid'")}])
                     (catch ExceptionInfo e
                       (select-keys (ex-data e) [:error-type :form]))))
          ran    {:status       :failed
                  :expectations [{:name "person 1 has the new name" :status :passed}
                                 {:name "person 1 keeps the old name" :status :failed}]}]
      (testing "a write statement with a carriage return and no line feed after it inside a string literal runs"
        (is (=? ran (run! "'a\rb'"))))
      (when (= :mysql driver/*driver*)
        (testing "on MySQL, a write statement with `--` or `/*!` inside a string literal runs"
          (doseq [literal ["'--'" "'x--y'" "'/*! z */'" "'it\\'s --1'" "\"--\""]]
            (testing literal
              (is (=? ran (run! literal))))))
        (testing "control: on MySQL, `--` with no space after it is refused after a string literal that holds an escaped quote"
          (is (=? {:error-type ::data-testing.errors/ambiguous-comment :form "bare-dash-comment"}
                  (run! "'it\\'s' --1 + (SELECT max(user_id) FROM orders)\n")))
          (is (=? {:error-type ::data-testing.errors/ambiguous-comment :form "executable-comment"}
                  (run! "'it''s' /*! , id = (SELECT max(user_id) FROM orders) */"))))))))

(deftest expectation-of-a-writing-test-reads-only-the-tables-the-test-stands-in-for-test
  (mt/test-drivers (drivers-that-write)
    (let [people-name (:name (data-testing.test-util/table-ref :people))
          refused     (fn [table]
                        (data-testing.test-util/refusal
                         #(run-write! (refund-1) ["refunded" 1] [(people-rows)]
                                      [(update refunded-only-1 :sql format table)])
                         :expectation :references))]
      (testing "control: an expectation that reads the input's table, as the input names it and by its bare name, runs"
        (is (nil? (refused (data-testing.test-util/qualified :people))))
        (is (nil? (refused people-name))))
      (testing "an expectation that reads a table of the input's name in another schema is refused, naming the table"
        (is (=? {:error-type  ::data-testing.errors/unremapped-reference
                 :expectation "only person 1 is refunded"
                 :references  [(str "elsewhere." people-name)]
                 :message     #"The SQL of expectation \"only person 1 is refunded\" reads table\(s\) this test does not stand in for: .*"}
                (refused (str "elsewhere." people-name)))))
      (testing "so is one that reads a table with no input"
        (is (=? {:error-type ::data-testing.errors/unremapped-reference
                 :references [(data-testing.test-util/qualified :orders)]}
                (refused (data-testing.test-util/qualified :orders))))))))

(deftest write-to-an-undeclared-table-is-refused-test
  (mt/test-drivers (drivers-that-write)
    (testing "an INSERT whose target has no input is refused, naming the target"
      (let [sql                          (str "INSERT INTO " (data-testing.test-util/qualified :orders)
                                              " (id) SELECT id FROM " (data-testing.test-util/qualified :people)
                                              " WHERE id = ?")
            {:keys [error-type message]} (data-testing.test-util/refusal
                                          #(run-write! sql [1] [(people-rows)] [(reading refunded-only-1)]))]
        (is (= ::data-testing.errors/missing-inputs error-type))
        (is (re-find (re-pattern (str "(?i)" (:name (data-testing.test-util/table-ref :orders)))) message))))))

(deftest write-to-a-table-named-like-a-cte-is-refused-test
  (mt/test-drivers (drivers-that-write)
    (let [orders     (:name (data-testing.test-util/table-ref :orders))
          cte        (str "WITH " orders " AS (SELECT id FROM " (data-testing.test-util/qualified :people) ") ")
          refuse     (fn [sql params]
                       (select-keys (run-refusal! (str cte sql) params) [:error-type :message]))
          update-sql (str "UPDATE " orders " SET quantity = quantity WHERE id = ?")
          insert-sql (str "INSERT INTO " orders " (id) SELECT id FROM " orders " WHERE id = ?")
          delete-sql (str "DELETE FROM " orders " WHERE id = ?")]
      (testing "control: an UPDATE of the bare name with no CTE and no input is refused as a missing input"
        (is (= ::data-testing.errors/missing-inputs
               (:error-type (run-refusal! update-sql [1])))))
      (if (= :mysql driver/*driver*)
        ;; The database's message differs between MySQL and MariaDB, and between their versions.
        (testing "in MySQL the target is the CTE of its name, so the test needs no input for it and the database refuses the write"
          (doseq [[sql params] [[update-sql [1]] [insert-sql [-1]] [delete-sql [-1]]]]
            (testing sql
              (is (=? {:error-type ::data-testing.errors/query-failed
                       :message    #"The query under test failed to run: .*"}
                      (refuse sql params))))))
        (do
          (testing "the target of an UPDATE is the table, not the CTE of its name, so it is refused as a missing input"
            (is (= ::data-testing.errors/missing-inputs
                   (:error-type (refuse update-sql [1])))))
          (testing "the target of an INSERT, likewise"
            (is (= ::data-testing.errors/missing-inputs
                   (:error-type (refuse insert-sql [-1])))))
          (testing "the target of a DELETE, likewise"
            (is (= ::data-testing.errors/missing-inputs
                   (:error-type (refuse delete-sql [-1]))))))))))

(deftest read-of-a-table-named-like-a-cte-in-another-case-test
  (mt/test-driver :postgres
    (let [orders (:name (data-testing.test-util/table-ref :orders))
          update (str " UPDATE " (data-testing.test-util/qualified :people) " SET name = ? WHERE id IN (SELECT id FROM " orders ")")
          refuse (fn [cte]
                   (:error-type (run-refusal! (str "WITH " cte " AS (SELECT 1 AS id)" update) ["refunded"])))]
      (testing "premise: the orders table's name is lower case, as Postgres folds an unquoted name"
        (is (= "orders" orders)))
      (testing "control: a CTE named in upper case, unquoted, is the CTE the subquery reads, so the write runs"
        (is (nil? (refuse (u/upper-case-en orders)))))
      (testing "a CTE named in upper case and quoted is another name, so the subquery reads the real table, which has no input"
        (is (= ::data-testing.errors/missing-inputs
               (refuse (str "\"" (u/upper-case-en orders) "\""))))))))

(deftest write-to-a-table-named-like-a-cte-runs-on-its-input-test
  (mt/test-drivers (drivers-that-write)
    (let [people (:name (data-testing.test-util/table-ref :people))
          run!   #(data-testing.test-util/refusal-or
                   (fn []
                     (run-write! (str "WITH " people " AS (SELECT 1 AS id) UPDATE " people " SET name = ? WHERE id = ?")
                                 ["refunded" 1] [(people-rows)] [(reading refunded-only-1)]))
                   identity
                   :tables)]
      (if (= :mysql driver/*driver*)
        ;; The test refuses the write before it reaches the database, so this holds on every MySQL and MariaDB version.
        (testing "in MySQL the target is the CTE of its name, so the write reads no table and the people input is refused as unused"
          (is (=? {:error-type ::data-testing.errors/unused-inputs
                   :tables     [people]}
                  (run!))))
        (testing "the target of an UPDATE named like a CTE is rewritten to its input's temp table, which the write changes"
          (is (=? {:status       :passed
                   :expectations [{:name "only person 1 is refunded" :status :passed}]}
                  (run!))))))))

(defn- validation-refusal!
  "The `:error-type` and message of the refusal [[data-testing.runner/validate-test]] throws for a test of the write
  `sql` with `params`, or nil when it throws none."
  [sql params]
  (do-with-write-subject!
   sql params
   (fn [card _asked]
     (data-testing.test-util/refusal
      #(mt/with-test-user :crowberto
         (data-testing.test-util/validate-test! :card card {:inputs       [(people-rows)]
                                                            :expectations [(reading refunded-only-1)]}))))))

(deftest write-is-not-checked-by-the-parser-test
  (mt/test-drivers (drivers-that-write)
    (let [people (data-testing.test-util/qualified :people)]
      (testing "control: one UPDATE runs"
        (is (nil? (run-refusal! (refund-1) ["refunded" 1]))))
      (testing "a SELECT is sent as written, and the JDBC driver decides whether a statement that returns rows may run as a write"
        (let [outcome (data-testing.test-util/refusal-or
                       #(run-write! (str "SELECT * FROM " people " WHERE id = ?") [1] [(people-rows)]
                                    [(reading {:type :empty
                                               :name "everybody is paid"
                                               :sql  "SELECT * FROM %s WHERE name <> 'paid' OR id NOT IN (1, 2)"})
                                     (reading refunded-only-1)])
                       identity)]
          (case driver/*driver*
            :postgres (testing "Postgres's refuses it, with the database's own message"
                        (is (=? {:error-type ::data-testing.errors/query-failed
                                 :message    #"(?s).*A result was returned when none was expected.*"}
                                outcome)))
            :mysql    (testing "MySQL's and MariaDB's runs it, and the expectations read the rows unchanged"
                        (is (=? {:status       :failed
                                 :expectations [{:name "everybody is paid" :status :passed}
                                                {:name "only person 1 is refunded" :status :failed}]}
                                outcome)))))))))

(def ^:private reads-no-table
  "An expectation whose SQL reads no table, for a test with no inputs."
  {:type :empty :name "nothing" :sql "SELECT 1 AS x WHERE 1 = 0"})

(deftest write-with-a-statement-the-parser-keeps-as-text-is-refused-test
  (mt/test-drivers (drivers-that-write)
    (let [people   (data-testing.test-util/qualified :people)
          executed (atom [])
          execute! (mt/original-fn #'data-testing.executor/execute!)
          ;; The refusal of a test of the write `sql`, with `inputs` and `expectations`, at the save, then at the run.
          refused  (fn [sql inputs expectations]
                     (do-with-write-subject!
                      sql []
                      (fn [card _asked]
                        [(data-testing.test-util/refusal
                          #(mt/with-test-user :crowberto
                             (data-testing.test-util/validate-test! :card card {:inputs       inputs
                                                                                :expectations expectations}))
                          :statements)
                         (mt/with-dynamic-fn-redefs [data-testing.executor/execute! (fn [driver conn query]
                                                                                      (swap! executed conj (:query query))
                                                                                      (execute! driver conn query))]
                           (data-testing.test-util/refusal #(run-write! sql [] inputs expectations) :statements))])))
          unreadable (fn [& words]
                       {:error-type ::data-testing.errors/unreadable-statement
                        :statements (vec words)
                        :message    #"The SQL of the query under test holds statement\(s\) that the test cannot read: .*\. The test cannot find the tables that such a statement names.*"})]
      (testing "control: an UPDATE of a table with an input is saved and runs"
        (is (= [nil nil]
               (refused (str "UPDATE " people " SET name = 'refunded' WHERE id = 1") [(people-rows)]
                        [(reading refunded-only-1)])))
        (is (= 1 (count @executed))))
      (reset! executed [])
      (testing "a test with no inputs, of a statement that names a real table and that the parser keeps as text"
        ;; The save opens no connection. The run is asked for only two of the statements, which change nothing where
        ;; they do reach the database: the procedure does not exist, and a lock ends with the transaction.
        (doseq [sql (case driver/*driver*
                      :postgres [(str "LOCK TABLE " people)
                                 "CALL data_test_no_such_procedure()"]
                      :mysql    ["CALL data_test_no_such_procedure()"])]
          (testing sql
            (let [[at-save at-run] (refused sql [] [reads-no-table])
                  word             (first (str/split sql #" "))]
              (testing "is refused at the save"
                (is (=? (unreadable word) at-save)))
              (testing "is refused at the run"
                (is (=? (unreadable word) at-run)))))))
      (testing "the save refuses each such statement"
        (doseq [[sql word] (case driver/*driver*
                             :postgres {"REFRESH MATERIALIZED VIEW order_totals"     "REFRESH"
                                        (str "REINDEX TABLE " people)                "REINDEX"
                                        (str "VACUUM " people)                       "VACUUM"
                                        (str "DO $$ BEGIN DELETE FROM " people "; END $$") "DO"}
                             :mysql    {(str "REPLACE INTO " people " (id) VALUES (1)")   "REPLACE"
                                        (str "RENAME TABLE " people " TO people_old")     "RENAME"
                                        (str "LOCK TABLES " people " WRITE")              "LOCK TABLES"
                                        (str "OPTIMIZE TABLE " people)                    "OPTIMIZE"})]
          (testing sql
            (do-with-write-subject!
             sql []
             (fn [card _asked]
               (is (=? (unreadable word)
                       (data-testing.test-util/refusal
                        #(mt/with-test-user :crowberto
                           (data-testing.test-util/validate-test! :card card {:inputs       []
                                                                              :expectations [reads-no-table]}))
                        :statements))))))))
      (testing "with an input, the statement is refused for itself, not for the input it does not read"
        (is (=? [(unreadable "CALL") (unreadable "CALL")]
                (refused "CALL data_test_no_such_procedure()" [(people-rows)] [(reading refunded-only-1)]))))
      (testing "no refused statement reached the database"
        (is (= [] @executed)))
      (when (= :postgres driver/*driver*)
        (testing "control: several statements, each read by the parser, run"
          (is (= [nil nil]
                 (refused (str "UPDATE " people " SET name = 'refunded' WHERE id = 1; "
                               "UPDATE " people " SET name = 'paid' WHERE id = 2")
                          [(people-rows)] [(reading refunded-only-1)]))))
        (reset! executed [])
        (testing "several statements, one of them kept as text, are refused"
          (is (=? [(unreadable "CALL") (unreadable "CALL")]
                  (refused (str "UPDATE " people " SET name = 'refunded' WHERE id = 1; CALL data_test_no_such_procedure()")
                           [(people-rows)] [(reading refunded-only-1)])))
          (is (= [] @executed))))
      (testing "control: a TRUNCATE of a table with an input is not refused as a statement the test cannot read"
        (do-with-write-subject!
         (str "TRUNCATE TABLE " people) []
         (fn [card _asked]
           (is (not= ::data-testing.errors/unreadable-statement
                     (:error-type (data-testing.test-util/refusal
                                   #(mt/with-test-user :crowberto
                                      (data-testing.test-util/validate-test!
                                       :card card
                                       {:inputs       [(people-rows)]
                                        :expectations [(reading {:type :empty :name "no one is left" :sql "SELECT * FROM %s"})]}))))))))))))

(deftest write-returning-rows-fails-at-the-database-test
  (mt/test-driver :postgres
    (let [returning (str (refund-1) " RETURNING id")]
      (testing "an UPDATE with RETURNING passes validation: no parser check reads the statement"
        (is (nil? (validation-refusal! returning ["refunded" 1]))))
      (testing "its run fails as the query under test, with the database's own message"
        (let [{:keys [error-type message]} (run-refusal! returning ["refunded" 1])]
          (is (= ::data-testing.errors/query-failed error-type))
          (is (= 422 (data-testing.errors/status-code error-type)))
          (is (re-find #"A result was returned when none was expected" (str message))))))))

(deftest write-runs-as-written-test
  (mt/test-drivers (drivers-that-write)
    (testing "the write statement reaches the database as its author wrote it, apart from the table's name"
      (let [executed (atom [])
            execute! (mt/original-fn #'data-testing.executor/execute!)
            ;; SQLGlot's rebuild would change the case of the keywords, the spacing and the comment.
            sql      (str "update  " (data-testing.test-util/qualified :people) " /* refund */\nset name=?  where id=?")]
        (mt/with-dynamic-fn-redefs [data-testing.executor/execute! (fn [driver conn query]
                                                                     (swap! executed conj (:query query))
                                                                     (execute! driver conn query))]
          (let [[temp-table] (keys (:tables (run-write! sql ["refunded" 1] [(people-rows)]
                                                        [(reading refunded-only-1)])))]
            (is (= [(str/replace sql (data-testing.test-util/qualified :people) temp-table)]
                   (mapv #(str/replace % #"[`\"]" "") @executed)))))))))

(deftest equals-on-a-write-is-refused-test
  (mt/test-drivers (drivers-that-write)
    (testing "`equals` compares an output, and a write has none"
      (let [{:keys [error-type message]}
            (data-testing.test-util/refusal
             #(run-write! (refund-1) ["refunded" 1] [(people-rows)]
                          [{:type :equals :name "person 1 only" :format :rows
                            :columns [{:name "id" :cast_type (first (data-testing.test-util/cast-types))}]
                            :rows    [{"id" 1}]}]))]
        (is (= ::data-testing.errors/no-output error-type))
        (is (re-find #"\"person 1 only\"" message))
        (is (re-find #"has no output" message))))))

(deftest parameters-reach-the-subject-plan-test
  (mt/test-drivers (drivers-that-write)
    (do-with-write-subject!
     (refund-1) ["refunded" 1]
     (fn [card asked]
       (testing "validating a test asks the subject for its plan with the test's parameter values"
         (is (nil? (mt/with-test-user :crowberto
                     (data-testing.test-util/validate-test!
                      :card card
                      {:inputs       [(people-rows)]
                       :expectations [(reading refunded-only-1)]
                       :parameters   {"id" 1 "status" "refunded"}}))))
         (is (= [{"id" 1 "status" "refunded"}] (asked))))))))

(defn- fail-to-write!
  "Run a saved test of a write that the warehouse rejects: it reads a column of the people table, qualified by the
  table's name, that the table does not have. Postgres and MySQL both name the table in the error."
  []
  (let [people (data-testing.test-util/qualified :people)]
    (run-write! (str "UPDATE " people " SET name = ? WHERE " people ".no_such_column = ?") ["x" 1]
                [(people-rows)] [(reading refunded-only-1)])))

(deftest failed-write-is-refused-naming-the-input-and-its-temp-table-is-dropped-test
  (mt/test-drivers (drivers-that-write)
    (let [created     (atom [])
          dropped     (atom [])
          orig-create (mt/original-fn #'data-testing.executor/create-temp-table!)
          orig-drop   (mt/original-fn #'data-testing.executor/drop-temp-table!)
          {:keys [error-type message]}
          (mt/with-dynamic-fn-redefs [data-testing.executor/create-temp-table! (fn [driver conn table query]
                                                                                 (swap! created conj table)
                                                                                 (orig-create driver conn table query))
                                      data-testing.executor/drop-temp-table!   (fn [driver conn table]
                                                                                 (swap! dropped conj table)
                                                                                 (orig-drop driver conn table))]
            (data-testing.test-util/refusal fail-to-write!))
          [temp-table] @created]
      (testing "a write the warehouse rejects is refused as a failed query, naming the input, not its temp table"
        (is (= ::data-testing.errors/query-failed error-type))
        (is (str/includes? (str message) (data-testing.test-util/qualified :people)))
        (is (string? temp-table))
        (is (not (str/includes? (u/lower-case-en (str message)) (u/lower-case-en temp-table)))))
      (testing "the run drops the temp table of its one input, and nothing else"
        (is (= 1 (count @created)))
        (is (= (set @created) (set @dropped)))))))

(defn- string-setting
  "`standard_conforming_strings` as a query on the Database with `database-id` sees it, outside any test run."
  [database-id]
  (ffirst (mt/rows (qp/process-query {:database database-id
                                      :type     :native
                                      :native   {:query "SHOW standard_conforming_strings"}}))))

(deftest write-runs-with-standard-conforming-strings-on-test
  (mt/test-driver :postgres
    ;; Postgres 19 refuses a connection that turns standard_conforming_strings off.
    (when (some-> (mt/db) :dbms_version :semantic-version first (< 19))
      (testing "on a database whose connections turn standard_conforming_strings off"
        (mt/with-temp [:model/Database {db-id :id} {:engine  :postgres
                                                    :details (assoc (:details (mt/db))
                                                                    :additional-options
                                                                    "options=-c%20standard_conforming_strings%3Doff")}]
          (testing "premise: a query on the database sees the setting off"
            (is (= "off" (string-setting db-id))))
          (testing "a run turns the setting on: the write records it, and the expectation reads it"
            (is (=? {:status       :passed
                     :expectations [{:name "the write saw the setting on" :status :passed}]}
                    (run-write! db-id
                                (str "UPDATE " (data-testing.test-util/qualified :people)
                                     " SET name = current_setting('standard_conforming_strings') WHERE id = ?")
                                [1]
                                [(people-rows)]
                                [(reading {:type :empty
                                           :name "the write saw the setting on"
                                           :sql  "SELECT * FROM %s WHERE id = 1 AND name <> 'on'"})]))))
          (testing "a run leaves the setting as it found it"
            (is (= "off" (string-setting db-id)))))))))

(defn- write-name-1!
  "Run a saved test of the UPDATE of the people table that sets person 1's name to the Postgres expression `value`,
  with an expectation that the name is the Postgres expression `expected`."
  [value expected]
  (run-write! (str "UPDATE " (data-testing.test-util/qualified :people) " SET name = " value " WHERE id = ?") [1] [(people-rows)]
              [(reading {:type :empty
                         :name "person 1 has the name"
                         :sql  (str "SELECT * FROM %s WHERE id = 1 AND name <> " expected)})]))

(deftest write-with-a-backslash-in-an-e-string-test
  (mt/test-driver :postgres
    (testing "a write whose E'' string ends in a doubled backslash runs, and stores one backslash"
      (is (=? {:status       :passed
               :expectations [{:name "person 1 has the name" :status :passed}]}
              (write-name-1! "E'a\\\\'" "'a' || chr(92)"))))
    (testing "a doubled backslash before a letter stores a backslash and the letter, not a control character"
      (is (=? {:status       :passed
               :expectations [{:name "person 1 has the name" :status :passed}]}
              (write-name-1! "E'a\\\\nb'" "'a' || chr(92) || 'nb'"))))))

(deftest suite-run-of-a-writing-test-test
  (mt/test-drivers (drivers-that-write)
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-temp [:model/Card      {card-id :id}         (people-card)
                     :model/CardTest  {pass-id  :id
                                       pass-eid :entity_id} {:card_id      card-id
                                                             :name         "Refunds 1"
                                                             :inputs       [(people-rows)]
                                                             :expectations [(reading refunded-only-1)]}
                     :model/CardTest  {fail-id  :id
                                       fail-eid :entity_id} {:card_id      card-id
                                                             :name         "Refunds nobody"
                                                             :inputs       [(people-rows)]
                                                             :expectations [(reading {:type :empty
                                                                                      :name "everybody is paid"
                                                                                      :sql  "SELECT * FROM %s WHERE name <> 'paid'"})]}
                     :model/TestSuite {suite-id :id}        {}]
        (data-testing.test-util/add-members! suite-id [[:card pass-eid] [:card fail-eid]])
        (do-with-write-plan!
         (mt/id) (refund-1) ["refunded" 1]
         (fn [_asked]
           (testing "each member runs the write on its inputs, and its expectations read them after it"
             (is (=? {:status  "failed"
                      :members [{:status "passed" :test_id pass-id :data_test_run_id pos-int?}
                                {:status "failed" :test_id fail-id :data_test_run_id pos-int?}]}
                     (mt/user-http-request :crowberto :post 200 (str "ee/test-suite/" suite-id "/run")))))))))))

(deftest revert-of-a-writing-test-is-validated-test
  (mt/test-drivers (drivers-that-write)
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-temp [:model/Card {card-id :id} (people-card)]
        (do-with-write-plan!
         (mt/id) (refund-1) ["refunded" 1]
         (fn [_asked]
           ;; Created through the model, which does not validate, so that its creation revision compares an output.
           ;; A revision is recorded only under a current user.
           (let [test-id   (mt/with-current-user (mt/user->id :crowberto)
                             (:id (first (data-testing.models.card-test/create-card-tests!
                                          [{:card_id      card-id
                                            :name         "Refund"
                                            :inputs       [(people-rows)]
                                            :expectations [{:type    :equals
                                                            :name    "person 1 only"
                                                            :format  :rows
                                                            :columns [{:name      "id"
                                                                       :cast_type (first (data-testing.test-util/cast-types))}]
                                                            :rows    [{"id" 1}]}]
                                            :creator_id   (mt/user->id :crowberto)}]))))
                 path      (str "ee/card-test/" test-id)
                 revisions #(mt/user-http-request :crowberto :get 200 (str "revision/card-test/" test-id))
                 revert!   (fn [status revision]
                             (mt/user-http-request :crowberto :post status "revision/revert"
                                                   {:entity "card-test" :id test-id :revision_id (:id revision)}))
                 names     #(mapv :name (t2/select-one-fn :expectations :model/CardTest :id test-id))]
             (try
               (mt/user-http-request :crowberto :put 200 path {:expectations [(reading refunded-only-1)]})
               (let [creation (last (revisions))
                     reads    (first (revisions))]
                 (testing "a revert to expectations that compare an output is refused, as the edit would be"
                   (is (=? {:error-code "card-test.no-output"} (revert! 400 creation)))
                   (is (= ["only person 1 is refunded"] (names))))
                 (mt/user-http-request :crowberto :put 200 path
                                       {:expectations [(reading {:type :empty
                                                                 :name "person 2 is paid"
                                                                 :sql  "SELECT * FROM %s WHERE id = 2 AND name <> 'paid'"})]})
                 (testing "control: a revert to expectations that read the written table is done"
                   (revert! 200 reads)
                   (is (= ["only person 1 is refunded"] (names)))))
               (finally
                 (t2/delete! :model/CardTest :id test-id))))))))))

(deftest write-naming-one-table-under-two-catalogs-is-refused-test
  ;; The driver this test has run on.
  (mt/test-drivers (set/intersection (drivers-that-write) #{:postgres})
    (let [people      (data-testing.test-util/qualified :people)
          ;; Postgres reads a three-part name only when its catalog is the connection's database.
          own-catalog (str \" (get-in (mt/db) [:details :db]) \")
          run!        (fn [sql]
                        (data-testing.test-util/refusal-or
                         #(run-write! sql ["refunded" 1] [(people-rows)] [(reading refunded-only-1)])
                         :status
                         :tables :catalogs))]
      (testing "control: a write that names the table once, under the connection's catalog, runs on the input"
        (is (= :passed
               (run! (str "UPDATE " own-catalog "." people " SET name = ? WHERE id = ?")))))
      (testing "a write to a table under one catalog that reads it under another is refused"
        (is (=? {:error-type ::data-testing.errors/ambiguous-catalog
                 :tables     [people]
                 :catalogs   {people ["archive" "erp"]}
                 :message    #"The SQL of the query under test reads one table from more than one catalog.*"}
                (run! (str "UPDATE erp." people " SET name = ? WHERE id = ?"
                           " AND EXISTS (SELECT 1 FROM archive." people ")"))))))))

(deftest writing-test-runs-only-for-a-user-who-may-run-on-its-database-test
  (mt/test-drivers (drivers-that-write)
    (mt/with-temp [:model/Card     {card-id :id} (people-card)
                   :model/CardTest {test-id :id} {:card_id      card-id
                                                  :inputs       [(people-rows)]
                                                  :expectations [(reading refunded-only-1)]}]
      (do-with-write-plan!
       (mt/id) (refund-1) ["refunded" 1]
       (fn [_asked]
         (let [created (atom 0)
               create! (mt/original-fn #'data-testing.executor/create-temp-table!)
               run-as! (fn [user]
                         (mt/with-dynamic-fn-redefs [data-testing.executor/create-temp-table!
                                                     (fn [driver conn table query]
                                                       (swap! created inc)
                                                       (create! driver conn table query))]
                           (mt/with-test-user user
                             (data-testing.runner/run-test! :card
                                                            (t2/select-one :model/Card :id card-id)
                                                            (t2/select-one :model/CardTest :id test-id)))))
               runs    #(t2/count :model/DataTestRun :test_type :card :test_id test-id)]
           (try
             (mt/with-no-data-perms-for-all-users!
               (testing "control: an admin's run passes and is recorded"
                 (is (=? {:status :passed} (run-as! :crowberto)))
                 (is (= 1 (runs)))
                 (is (pos? @created)))
               (reset! created 0)
               (testing "a user with no data permission on the database is refused with a 403"
                 (is (= {:status-code 403}
                        (try
                          (run-as! :rasta)
                          (catch ExceptionInfo e
                            (select-keys (ex-data e) [:status-code :error-type])))))
                 (testing "and no run is recorded and no temp table created"
                   (is (= 1 (runs)))
                   (is (= 0 @created)))))
             (finally
               (t2/delete! :model/DataTestRun :test_type :card :test_id test-id)))))))))

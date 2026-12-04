(ns ^:mb/driver-tests metabase-enterprise.data-testing.action-runner-test
  "Runs of saved action tests."
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.data-testing.db :as data-testing.db]
   [metabase-enterprise.data-testing.errors :as data-testing.errors]
   [metabase-enterprise.data-testing.runner :as data-testing.runner]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase.driver :as driver]
   [metabase.sql-tools.core :as sql-tools]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- drivers
  "The test drivers that run data tests and actions. Data tests are refused on H2."
  []
  (disj (mt/normal-drivers-with-feature :transforms/testing :actions/custom) :h2))

(def ^:private slugged-parameters
  "The default query action's two parameters, with ids that differ from their slugs, `id` and `name`. `name` is hidden
  and defaults to `Hidden`."
  {:parameters             [{:id "p-id" :slug "id" :type "number" :target [:variable [:template-tag "id"]]}
                            {:id "p-name" :slug "name" :type "text" :required false
                             :target [:variable [:template-tag "name"]]}]
   :visualization_settings {:fields {"p-name" {:id "p-name" :hidden true :defaultValue "Hidden"}}}})

(defn- run-action-test!
  "Run a saved test of the action `action-id` with `parameters`, the categories input, and `expectations`."
  [action-id parameters expectations]
  (mt/with-temp [:model/ActionTest action-test {:action_id    action-id
                                                :parameters   parameters
                                                :inputs       [(data-testing.test-util/categories-input)]
                                                :expectations expectations}]
    (data-testing.test-util/run-as-admin! :action (data-testing.db/action action-id) action-test)))

(defn- refusal!
  "The `:error-type` of the refusal of a run of `action-id` with `parameters`, or nil when it runs."
  [action-id parameters]
  (:error-type (data-testing.test-util/refusal
                #(run-action-test! action-id parameters [(data-testing.test-util/categories-named "Toy" "Food")]))))

(deftest query-action-runs-on-the-inputs-test
  (mt/test-drivers (drivers)
    (data-testing.test-util/with-actions-test-data-and-a-writable-connection
      (mt/with-actions [_                   {:type :model :dataset_query (data-testing.test-util/table-query :categories)}
                        {:keys [action-id]} {}]
        (testing "the action's SQL, with the test's parameter values, changes the input's rows"
          ;; The default query action renames category `id` to `<name> Shop`.
          (is (=? {:status :passed :expectations [{:status :passed}]}
                  (run-action-test! action-id {"id" 1 "name" "Wood"} [(data-testing.test-util/categories-named "Wood Shop" "Food")]))))
        (testing "an expectation that reads the rows as they were before the action fails"
          (is (=? {:status :failed :expectations [{:status :failed}]}
                  (run-action-test! action-id {"id" 1 "name" "Wood"} [(data-testing.test-util/categories-named "Toy" "Food")]))))
        (testing "the real table is not written"
          (is (= [] (data-testing.test-util/renamed-categories "Wood Shop"))))))))

(deftest parameters-are-filled-as-a-run-of-the-action-fills-them-test
  (mt/test-drivers (drivers)
    (data-testing.test-util/with-actions-test-data-and-a-writable-connection
      (mt/with-actions [_                   {:type :model :dataset_query (data-testing.test-util/table-query :categories)}
                        {:keys [action-id]} slugged-parameters]
        (testing "a value keyed by slug reaches the parameter, and the hidden parameter takes its default"
          (is (=? {:status :passed}
                  (run-action-test! action-id {"id" 2} [(data-testing.test-util/categories-named "Toy" "Hidden Shop")]))))
        (testing "a value for the hidden parameter is refused"
          (is (= ::data-testing.errors/invalid-parameters (refusal! action-id {"id" 2 "name" "Wood"}))))
        (testing "a value for no parameter is refused"
          (is (= ::data-testing.errors/invalid-parameters (refusal! action-id {"id" 2 "colour" "red"}))))
        (testing "a required parameter with no value is refused"
          (is (= ::data-testing.errors/uncompilable-subject (refusal! action-id {}))))))))

(deftest only-query-actions-on-databases-with-actions-enabled-are-tested-test
  (mt/test-drivers (drivers)
    (data-testing.test-util/with-actions-test-data-and-a-writable-connection
      (mt/with-actions [_                     {:type :model :dataset_query (data-testing.test-util/table-query :categories)}
                        {query-action :action-id}    {}
                        {implicit-action :action-id} {:type :implicit :kind "row/update"}]
        (testing "control: the query action runs"
          (is (nil? (refusal! query-action {"id" 1 "name" "Wood"}))))
        (testing "an implicit action is refused"
          (is (= ::data-testing.errors/unsupported-action (refusal! implicit-action {"id" 1 "name" "Wood"}))))
        (testing "a query action on a database with actions turned off is refused"
          (mt/with-actions-disabled
            (is (= ::data-testing.errors/actions-disabled (refusal! query-action {"id" 1 "name" "Wood"})))))))))

(defn- run-refusal-of-sql!
  "The refusal of a run of a test of an action whose SQL is `sql`, with the entries of its data under `data-keys`, or
  nil when it runs."
  [sql & data-keys]
  (mt/with-actions [_                   {:type          :model
                                         :dataset_query (data-testing.test-util/table-query :categories)}
                    {:keys [action-id]} (data-testing.test-util/query-action-with-sql sql)]
    (apply data-testing.test-util/refusal
           #(run-action-test! action-id {"id" 1 "name" "Wood"}
                              [(data-testing.test-util/categories-named "Wood Shop" "Food")])
           data-keys)))

;; The comment rule's cases are in the write-runner test. This is the run of an action under the rule on each driver:
;; the action API tests run on Postgres only.
(deftest action-sql-with-a-comment-form-the-database-reads-another-way-is-refused-test
  (mt/test-drivers (drivers)
    (data-testing.test-util/with-actions-test-data-and-a-writable-connection
      (let [refused #(run-refusal-of-sql! (data-testing.test-util/renames-category-sql "categories" %1 %2) :form)]
        (testing "control: an action whose lines end with a carriage return and a line feed runs"
          (is (nil? (refused "\r\n" ""))))
        (testing "an action whose SQL holds a carriage return with no line feed after it is refused as the query under test"
          (is (=? {:error-type ::data-testing.errors/ambiguous-comment
                   :form       "lone-carriage-return"
                   :message    #"The SQL of the query under test holds a carriage return .* which tables the SQL names\. .*"}
                  (refused "\r" ""))))
        (testing "an action whose SQL holds such a carriage return inside a string literal runs"
          (is (nil? (refused "\n" " AND name <> 'a\rb'"))))
        (when (= :mysql driver/*driver*)
          (testing "the body of a `/*! ... */` comment, which MySQL runs"
            (is (=? {:error-type ::data-testing.errors/ambiguous-comment :form "executable-comment"}
                    (refused "\n" " /*! OR id = 2 */")))))))))

(deftest action-sql-with-a-statement-the-parser-keeps-as-text-is-refused-test
  (mt/test-drivers (drivers)
    (data-testing.test-util/with-actions-test-data-and-a-writable-connection
      (testing "control: an action whose SQL is an UPDATE runs"
        (is (nil? (run-refusal-of-sql! (data-testing.test-util/renames-category-sql "categories" "\n" "")))))
      (testing "an action whose SQL is a CALL is refused for the statement, though the test has an input it does not read"
        ;; The procedure does not exist: where the statement reaches the database, the run fails there.
        (is (=? {:error-type ::data-testing.errors/unreadable-statement
                 :statements ["CALL"]}
                (run-refusal-of-sql! "CALL data_test_no_such_procedure({{id}}[[, {{name}}]])" :statements))))
      (testing "an expectation whose SQL is, or holds, a CALL is refused, and the refusal names the expectation"
        (mt/with-actions [_                   {:type          :model
                                               :dataset_query (data-testing.test-util/table-query :categories)}
                          {:keys [action-id]} {}]
          (let [{:keys [sql] :as renamed} (data-testing.test-util/categories-named "Wood Shop" "Food")
                call                      "CALL data_test_no_such_procedure()"]
            (doseq [expectation-sql [call (str sql "; " call)]]
              (testing expectation-sql
                (is (= {:error-type  ::data-testing.errors/unreadable-statement
                        :statements  ["CALL"]
                        :expectation "calls"
                        :message     (data-testing.test-util/unreadable-statement-message "expectation \"calls\"" "CALL")}
                       (data-testing.test-util/refusal
                        #(run-action-test! action-id {"id" 1 "name" "Wood"}
                                           [renamed {:type "empty" :name "calls" :sql expectation-sql}])
                        :statements :expectation)))))))))))

(defn- categories-input-with
  "The categories input with only the columns named `column-names`, its format a keyword as a decoded test has it."
  [& column-names]
  (let [input   (data-testing.test-util/categories-input)
        keep?   (set column-names)]
    (-> input
        (assoc :format :rows)
        (update :columns #(filterv (comp keep? :name) %))
        (update :rows #(mapv (fn [row] (select-keys row column-names)) %)))))

(defn- validation-refusal
  "The refusal of a test of `subject`, a `subject-type`, with `input` and a passing expectation, or nil. The test is
  given as a decoded test has it, with keywords for its formats and types."
  [subject-type subject input parameters]
  (data-testing.test-util/refusal
   ;; Validating checks whether the current user's connection is impersonated, so it needs a current user.
   #(mt/with-test-user :crowberto
      (data-testing.runner/validate-test subject-type subject
                                         (cond-> {:inputs       [input]
                                                  :expectations [(update (data-testing.test-util/categories-named "Toy" "Food")
                                                                         :type keyword)]}
                                           parameters (assoc :parameters parameters))))
   :columns))

(deftest write-columns-are-not-checked-against-inputs-test
  (testing "premise: the SQL parser reports a syntax error for a write, so the input-column check finds no columns that the write reads"
    (doseq [sql ["UPDATE categories SET name = 'x' WHERE id = 1"
                 "INSERT INTO categories (id, name) VALUES (1, 'x')"
                 "DELETE FROM categories WHERE id = 1"]]
      (is (= {:used-fields #{} :returned-fields [] :errors #{{:type :syntax-error}}}
             (sql-tools/field-references :postgres sql))
          sql)))
  (mt/test-drivers (drivers)
    (data-testing.test-util/with-actions-test-data-and-a-writable-connection
      (mt/with-actions [{model-id :id}      {:type :model :dataset_query (data-testing.test-util/table-query :categories)}
                        {:keys [action-id]} {}]
        (let [action     (data-testing.db/action action-id)
              parameters {"id" 1 "name" "Wood"}]
          (testing "control: a card test of the same table refuses an input that lacks a column the card reads"
            (is (=? {:error-type ::data-testing.errors/missing-input-columns
                     :columns    {(data-testing.test-util/qualified :categories) ["name"]}}
                    (validation-refusal :card (data-testing.db/card model-id) (categories-input-with "id") nil))))
          (testing "an action test whose input declares every column the write uses is accepted"
            (is (nil? (validation-refusal :action action (categories-input-with "id" "name") parameters))))
          ;; The default query action is `UPDATE categories SET name = ... WHERE id = {{id}}`.
          (doseq [[what present] [["the column it sets" "id"]
                                  ["the column its WHERE clause reads" "name"]]]
            (testing (str "an action test whose input lacks " what " is not refused when it is saved")
              (is (nil? (validation-refusal :action action (categories-input-with present) parameters))))
            (testing (str "an action test whose input lacks " what " is refused when it runs: the write fails on the temp table")
              (is (=? {:error-type ::data-testing.errors/query-failed}
                      (data-testing.test-util/refusal
                       #(mt/with-temp [:model/ActionTest action-test {:action_id    action-id
                                                                      :parameters   parameters
                                                                      :inputs       [(categories-input-with present)]
                                                                      :expectations [(data-testing.test-util/categories-named "Toy" "Food")]}]
                          (data-testing.test-util/run-as-admin! :action action action-test))))))))))))

(deftest action-tests-on-h2-databases-are-refused-test
  (testing "an action test on an H2 database with actions enabled and a writable connection is refused, when saved and when run"
    (mt/test-driver :h2
      (mt/with-premium-features #{:transforms-testing}
        (data-testing.test-util/with-actions-test-data-and-a-writable-connection
          (mt/with-actions [_                   {:type :model :dataset_query (data-testing.test-util/table-query :categories)}
                            {:keys [action-id]} {}]
            (let [definition {:parameters   {"id" 1 "name" "Wood"}
                              :inputs       [(data-testing.test-util/categories-input)]
                              :expectations [(data-testing.test-util/categories-named "Wood Shop" "Food")]}
                  refusal    (fn [thunk] (data-testing.test-util/refusal (fn [] (mt/with-test-user :crowberto (thunk)))))
                  expected   {:error-type ::data-testing.errors/unsupported-driver
                              :message    "Data tests do not support H2 databases yet."}]
              (mt/with-temp [:model/ActionTest action-test (assoc definition :action_id action-id)]
                (testing "saving an action test"
                  (is (= expected (refusal #(data-testing.runner/validate-test
                                             :action (data-testing.db/action action-id)
                                             (select-keys (t2/select-one :model/ActionTest :id (:id action-test))
                                                          [:parameters :inputs :expectations]))))))
                (testing "running an action test"
                  (is (= expected (refusal #(data-testing.runner/run-test! :action (data-testing.db/action action-id)
                                                                           action-test)))))))))))))

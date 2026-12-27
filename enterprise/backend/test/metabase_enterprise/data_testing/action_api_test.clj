(ns ^:mb/driver-tests metabase-enterprise.data-testing.action-api-test
  "`/api/ee/action-test`."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase-enterprise.data-testing.suite :as data-testing.suite]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase-enterprise.workspaces.core :as ws]
   [metabase-enterprise.workspaces.test-util :as ws.tu]
   [metabase.actions.models :as actions.models]
   [metabase.permissions.core :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.permissions.test-util :as perms.tu]
   [metabase.premium-features.core :as premium-features]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- inputs
  "An input standing in for the categories table with categories 1 `Toy` and 2 `Food`."
  []
  [(data-testing.test-util/categories-input)])

(defn- expectations
  "An expectation that the default query action, with `id` 1 and `name` `Wood`, renamed category 1 only."
  []
  [(data-testing.test-util/categories-named "Wood Shop" "Food")])

(def ^:private parameters
  {"id" 1 "name" "Wood"})

(defn- body
  [action-id]
  {:action_id action-id :name "My test" :parameters parameters :inputs (inputs) :expectations (expectations)})

(defn- do-with-action-and-no-writable-connection!
  "Call `f` with the id of an action of a model in the collection `collection-id` (nil for the root), on a private
  copy of the Postgres test data with actions enabled, so that a run that wrongly commits leaves the shared test data
  alone. `action-fn`, called on the copy, returns what is merged into the default query action, which can make it
  another kind of action. The copy has no writable connection, so a test of the action is refused."
  [collection-id action-fn f]
  (mt/test-driver :postgres
    (mt/with-actions-test-data-and-actions-enabled
      (mt/with-actions [_                   {:type :model :dataset_query (data-testing.test-util/table-query :categories)
                                             :collection_id collection-id}
                        {:keys [action-id]} (action-fn)]
        (f action-id)))))

(defn- do-with-action!
  "[[do-with-action-and-no-writable-connection!]], with a writable connection on the copy, so that a test of the
  action can run. `action-fn` is optional."
  ([collection-id f]
   (do-with-action! collection-id (constantly {}) f))
  ([collection-id action-fn f]
   (do-with-action-and-no-writable-connection!
    collection-id action-fn
    (fn [action-id]
      (data-testing.test-util/do-with-writable-connection! #(f action-id))))))

(deftest premium-feature-test
  (testing "every endpoint refuses an instance without the feature"
    (mt/with-premium-features #{}
      (do-with-action! nil (fn [action-id]
                             (mt/with-temp [:model/ActionTest {test-id :id} {:action_id action-id}]
                               (let [path (str "ee/action-test/" test-id)]
                                 (doseq [request [[:get 402 "ee/action-test"]
                                                  [:post 402 "ee/action-test" (body action-id)]
                                                  [:get 402 path]
                                                  [:put 402 path {:name "t"}]
                                                  [:delete 402 path]
                                                  [:post 402 (str path "/run")]]]
                                   (mt/assert-has-premium-feature-error
                                    "Transforms Testing"
                                    (apply mt/user-http-request :crowberto request))))))))))

(deftest crud-test
  (mt/with-premium-features #{:transforms-testing}
    (do-with-action! nil (fn [action-id]
                           (let [created (mt/user-http-request :crowberto :post 200 "ee/action-test" (assoc (body action-id) :description "abc"))
                                 path    (str "ee/action-test/" (:id created))]
                             (try
                               (testing "POST creates the test, with its parameter values, as the current user"
                                 (is (=? {:id           pos-int?
                                          :entity_id    string?
                                          :action_id    action-id
                                          :creator_id   (mt/user->id :crowberto)
                                          :name         "My test"
                                          :description  "abc"
                                          :parameters   {:id 1 :name "Wood"}
                                          :expectations (expectations)}
                                         created)))
                               (testing "POST of another test of the action with the name is refused with a 400 naming the test"
                                 (is (= {:message    (format "This action already has a test named \"My test\", with id %d." (:id created))
                                         :error-code "action-test.duplicate-name"}
                                        (mt/user-http-request :crowberto :post 400 "ee/action-test" (body action-id)))))
                               (testing "GET returns the test with its newest run"
                                 (is (= (assoc created :last_run nil :database_refusal nil :can_run true)
                                        (mt/user-http-request :crowberto :get 200 path))))
                               (testing "GET / filters by action"
                                 (is (= [(:id created)]
                                        (map :id (mt/user-http-request :crowberto :get 200 "ee/action-test" :action-id action-id))))
                                 (is (= [] (mt/user-http-request :crowberto :get 200 "ee/action-test" :action-id (inc action-id)))))
                               (testing "PUT changes only the given keys"
                                 (is (=? {:name "Renamed" :description "abc" :parameters {:id 1 :name "Wood"}}
                                         (mt/user-http-request :crowberto :put 200 path {:name "Renamed"}))))
                               (testing "DELETE removes the test"
                                 (mt/user-http-request :crowberto :delete 204 path)
                                 (is (not (t2/exists? :model/ActionTest :id (:id created))))
                                 (mt/user-http-request :crowberto :get 404 path))
                               (finally
                                 (t2/delete! :model/ActionTest :id (:id created)))))))))

(deftest put-of-a-name-another-test-of-the-action-has-is-refused-test
  (mt/with-premium-features #{:transforms-testing}
    (do-with-action! nil (fn [action-id]
                           (mt/with-temp [:model/ActionTest {a :id} {:action_id action-id :name "A"}
                                          :model/ActionTest {b :id} {:action_id action-id :name "B"}]
                             (let [path (str "ee/action-test/" b)]
                               (testing "a rename onto the name of another test of the action is refused"
                                 (is (= {:message    (format "This action already has a test named \"A\", with id %d." a)
                                         :error-code "action-test.duplicate-name"}
                                        (mt/user-http-request :crowberto :put 400 path {:name "A"}))))
                               (testing "and the refused request renamed nothing"
                                 (is (= "B" (t2/select-one-fn :name :model/ActionTest :id b))))
                               (testing "control: a rename onto a free name is saved"
                                 (is (=? {:id b :name "C"} (mt/user-http-request :crowberto :put 200 path {:name "C"})))
                                 (is (= "C" (t2/select-one-fn :name :model/ActionTest :id b))))))))))

(deftest write-endpoints-refuse-a-test-that-could-not-run-test
  (mt/with-premium-features #{:transforms-testing}
    (do-with-action! nil (fn [action-id]
                           (mt/with-temp [:model/ActionTest {test-id :id} (dissoc (body action-id) :name)]
                             (testing "POST refuses a test missing an input, under the action-test error prefix"
                               (is (= "action-test.missing-inputs"
                                      (:error-code (mt/user-http-request :crowberto :post 400 "ee/action-test" (assoc (body action-id) :inputs []))))))
                             (testing "POST refuses a value for no parameter of the action"
                               (is (= "action-test.invalid-parameters"
                                      (:error-code (mt/user-http-request :crowberto :post 400 "ee/action-test"
                                                                         (assoc (body action-id) :parameters {"id" 1 "colour" "red"}))))))
                             (testing "POST refuses an `equals` expectation: an action has no output"
                               (is (= "action-test.no-output"
                                      (:error-code (mt/user-http-request :crowberto :post 400 "ee/action-test"
                                                                         (assoc (body action-id) :expectations
                                                                                [{:type "equals" :name "e" :format "rows"
                                                                                  :columns [{:name "id" :cast_type "INTEGER"}]
                                                                                  :rows [{"id" 1}]}]))))))
                             (testing "POST refuses a test of an action on a database with actions turned off"
                               (mt/with-actions-disabled
                                 (is (= "action-test.actions-disabled"
                                        (:error-code (mt/user-http-request :crowberto :post 422 "ee/action-test" (body action-id)))))))
                             (testing "POST refuses a test of an implicit action"
                               (do-with-action! nil (constantly {:type :implicit :kind "row/update"})
                                                (fn [implicit-action-id]
                                                  (is (= "action-test.unsupported-action"
                                                         (:error-code (mt/user-http-request :crowberto :post 422 "ee/action-test"
                                                                                            (body implicit-action-id))))))))
                             (testing "PUT refuses a change that makes the test unrunnable, and keeps the test"
                               (is (= "action-test.invalid-parameters"
                                      (:error-code (mt/user-http-request :crowberto :put 400 (str "ee/action-test/" test-id)
                                                                         {:parameters {"colour" "red"}}))))
                               (is (= {"id" 1 "name" "Wood"} (:parameters (t2/select-one :model/ActionTest :id test-id))))))))))

(deftest run-saved-test-test
  (mt/with-premium-features #{:transforms-testing}
    (do-with-action! nil (fn [action-id]
                           ;; A run counts as the test's run only if it started after the test was created. The with-temp default for
                           ;; `created_at` is the JVM's clock and the run's start time is the app DB's, so the test is dated in the past.
                           (mt/with-temp [:model/ActionTest {test-id :id} (assoc (body action-id) :created_at #t "2025-01-01T00:00:00Z")]
                             (let [path (str "ee/action-test/" test-id)]
                               (try
                                 (testing "a run reports each expectation"
                                   (is (=? {:status       "passed"
                                            :expectations [{:name "1 is Wood Shop and 2 is Food" :status "passed"}]}
                                           (mt/user-http-request :crowberto :post 200 (str path "/run")))))
                                 (testing "the run is the test's newest run, and is in the run history of action tests"
                                   (let [{:keys [last_run]} (mt/user-http-request :crowberto :get 200 path)]
                                     (is (=? {:test_type "action" :test_id test-id :status "passed"} last_run))
                                     (is (= [(:id last_run)]
                                            (map :id (:data (mt/user-http-request :crowberto :get 200 "ee/data-test-run"
                                                                                  :test-type "action" :test-id test-id)))))))
                                 (testing "the real table is not written"
                                   (is (= [] (data-testing.test-util/renamed-categories "Wood Shop"))))
                                 (testing "a run on a database with actions turned off is refused"
                                   (mt/with-actions-disabled
                                     (is (= "action-test.actions-disabled"
                                            (:error-code (mt/user-http-request :crowberto :post 422 (str path "/run")))))))
                                 (finally
                                   (t2/delete! :model/DataTestRun :test_type "action" :test_id test-id)))))))))

(deftest an-action-test-whose-sql-holds-a-comment-form-the-database-reads-another-way-is-refused-test
  (mt/with-premium-features #{:transforms-testing}
    (testing "control: a test of an action whose lines end with a carriage return and a line feed is saved and runs"
      (do-with-action!
       nil #(data-testing.test-util/query-action-with-sql
             (data-testing.test-util/renames-category-sql "categories" "\r\n" ""))
       (fn [action-id]
         (let [{test-id :id} (mt/user-http-request :crowberto :post 200 "ee/action-test" (body action-id))]
           (try
             (is (=? {:status "passed"}
                     (mt/user-http-request :crowberto :post 200 (str "ee/action-test/" test-id "/run"))))
             (finally
               (t2/delete! :model/DataTestRun :test_type "action" :test_id test-id)
               (t2/delete! :model/ActionTest :id test-id)))))))
    (testing "a test of an action whose SQL holds a carriage return with no line feed after it"
      (do-with-action!
       nil #(data-testing.test-util/query-action-with-sql
             (data-testing.test-util/renames-category-sql "categories" "\r" ""))
       (fn [action-id]
         (let [refusal {:error-code "action-test.ambiguous-comment"
                        :form       "lone-carriage-return"
                        :message    #"The SQL of the query under test holds a carriage return .* which tables the SQL names\. .*"}]
           (testing "is refused when it is saved"
             (is (=? refusal (mt/user-http-request :crowberto :post 400 "ee/action-test" (body action-id))))
             (is (not (t2/exists? :model/ActionTest :action_id action-id))))
           ;; The API refuses to save such a test; an import can store one, and the action can change after the save.
           (testing "is refused when it is run"
             (mt/with-temp [:model/ActionTest {test-id :id} (body action-id)]
               (is (=? refusal (mt/user-http-request :crowberto :post 400 (str "ee/action-test/" test-id "/run"))))
               (is (not (t2/exists? :model/DataTestRun :test_type "action" :test_id test-id)))))))))
    (testing "an expectation of an action test with such a carriage return is refused, and the refusal names it"
      (do-with-action!
       nil (fn [action-id]
             (is (=? {:error-code "action-test.ambiguous-comment"
                      :form       "lone-carriage-return"
                      :message    #"The SQL of expectation \"1 is Wood Shop and 2 is Food\" holds a carriage return .* which tables the SQL names\. .*"}
                     (mt/user-http-request :crowberto :post 400 "ee/action-test"
                                           (update-in (body action-id) [:expectations 0 :sql]
                                                      str/replace " WHERE " "\rWHERE ")))))))))

(deftest an-action-test-whose-sql-names-one-table-under-two-catalogs-is-refused-test
  (mt/with-premium-features #{:transforms-testing}
    (testing "control: a test of an action that names the table once, under the connection's catalog, is saved and runs"
      (do-with-action!
       ;; Postgres reads a three-part name only when its catalog is the connection's database.
       nil #(data-testing.test-util/query-action-with-sql
             (data-testing.test-util/renames-category-sql
              (str \" (get-in (mt/db) [:details :db]) \" ".public.categories") "\n" ""))
       (fn [action-id]
         (let [{test-id :id} (mt/user-http-request :crowberto :post 200 "ee/action-test" (body action-id))]
           (try
             (is (=? {:status "passed"}
                     (mt/user-http-request :crowberto :post 200 (str "ee/action-test/" test-id "/run"))))
             (finally
               (t2/delete! :model/DataTestRun :test_type "action" :test_id test-id)
               (t2/delete! :model/ActionTest :id test-id)))))))
    (testing "a test of an action that writes a table under one catalog and reads it under another"
      (do-with-action!
       nil #(data-testing.test-util/query-action-with-sql
             (data-testing.test-util/renames-category-sql
              "erp.public.categories" "\n" " AND EXISTS (SELECT 1 FROM archive.public.categories)"))
       (fn [action-id]
         (let [refusal {:error-code "action-test.ambiguous-catalog"
                        :tables     ["public.categories"]
                        :catalogs   {(keyword "public.categories") ["archive" "erp"]}
                        :message    #"The SQL of the query under test reads one table from more than one catalog.*"}]
           (testing "is refused when it is saved"
             (is (=? refusal (mt/user-http-request :crowberto :post 400 "ee/action-test" (body action-id))))
             (is (not (t2/exists? :model/ActionTest :action_id action-id))))
           ;; The API refuses to save such a test; an import can store one, and the action can change after the save.
           (testing "is refused when it is run"
             (mt/with-temp [:model/ActionTest {test-id :id} (body action-id)]
               (is (=? refusal (mt/user-http-request :crowberto :post 400 (str "ee/action-test/" test-id "/run"))))
               (is (not (t2/exists? :model/DataTestRun :test_type "action" :test_id test-id)))))))))))

(deftest a-test-of-an-action-whose-sql-is-or-holds-a-statement-the-parser-keeps-as-text-is-refused-test
  (mt/with-premium-features #{:transforms-testing}
    (let [;; The procedure does not exist: where the statement reaches the database, the run fails there.
          call    "CALL data_test_no_such_procedure({{id}})"
          refusal {:error-code "action-test.unreadable-statement"
                   :statements ["CALL"]
                   :message    (data-testing.test-util/unreadable-statement-message "the query under test" "CALL")}
          check!  (fn [sql test-body]
                    (do-with-action!
                     nil #(data-testing.test-util/query-action-with-sql sql)
                     (fn [action-id]
                       (testing "is refused when it is saved"
                         (is (=? refusal (mt/user-http-request :crowberto :post 400 "ee/action-test" (test-body action-id))))
                         (is (not (t2/exists? :model/ActionTest :action_id action-id))))
                       ;; The API refuses to save such a test; an import can store one, and the action can change
                       ;; after the save.
                       (testing "is refused when it is run"
                         (mt/with-temp [:model/ActionTest {test-id :id} (test-body action-id)]
                           (is (=? refusal (mt/user-http-request :crowberto :post 400 (str "ee/action-test/" test-id "/run"))))
                           (is (not (t2/exists? :model/DataTestRun :test_type "action" :test_id test-id))))))))]
      (testing "control: a test of an action whose SQL is two UPDATE statements is saved and runs"
        (do-with-action!
         nil #(data-testing.test-util/query-action-with-sql
               (str (data-testing.test-util/renames-category-sql "categories" "\n" "") ";\n"
                    "UPDATE categories SET name = 'Food' WHERE id = 2"))
         (fn [action-id]
           (let [{test-id :id} (mt/user-http-request :crowberto :post 200 "ee/action-test" (body action-id))]
             (try
               (is (=? {:status "passed"}
                       (mt/user-http-request :crowberto :post 200 (str "ee/action-test/" test-id "/run"))))
               (finally
                 (t2/delete! :model/DataTestRun :test_type "action" :test_id test-id)
                 (t2/delete! :model/ActionTest :id test-id)))))))
      (testing "a test with no inputs, of an action whose SQL is a statement the parser keeps as text"
        (check! call (fn [action-id]
                       {:action_id    action-id
                        :name         "My test"
                        :parameters   {"id" 1}
                        :inputs       []
                        :expectations [{:type "empty" :name "nothing" :sql "SELECT 1 AS x WHERE 1 = 0"}]})))
      (testing "a test of an action whose SQL holds such a statement after an UPDATE"
        (check! (str (data-testing.test-util/renames-category-sql "categories" "\n" "") ";\n" call) body))
      (testing "a test of an action whose SQL is an UPDATE, with an expectation whose SQL"
        (do-with-action!
         nil (fn [action-id]
               (let [expectation-call "CALL data_test_no_such_procedure()"
                     refusal          {:error-code "action-test.unreadable-statement"
                                       :statements ["CALL"]
                                       :message    (data-testing.test-util/unreadable-statement-message
                                                    "expectation \"1 is Wood Shop and 2 is Food\"" "CALL")}]
                 (testing "is a SELECT: control, the test is saved and runs"
                   (let [{test-id :id} (mt/user-http-request :crowberto :post 200 "ee/action-test" (body action-id))]
                     (try
                       (is (=? {:status "passed"}
                               (mt/user-http-request :crowberto :post 200 (str "ee/action-test/" test-id "/run"))))
                       (finally
                         (t2/delete! :model/DataTestRun :test_type "action" :test_id test-id)
                         (t2/delete! :model/ActionTest :id test-id)))))
                 (doseq [[form sql-fn] {"is such a statement"                   (constantly expectation-call)
                                        "holds such a statement after a SELECT" #(str % "; " expectation-call)}]
                   (testing form
                     (let [test-body (update-in (body action-id) [:expectations 0 :sql] sql-fn)]
                       (testing "is refused when it is saved, and the refusal names the expectation"
                         (is (=? refusal (mt/user-http-request :crowberto :post 400 "ee/action-test" test-body)))
                         (is (not (t2/exists? :model/ActionTest :action_id action-id))))
                       (testing "is refused when it is run"
                         (mt/with-temp [:model/ActionTest {test-id :id} test-body]
                           (is (=? refusal (mt/user-http-request :crowberto :post 400 (str "ee/action-test/" test-id "/run"))))
                           (is (not (t2/exists? :model/DataTestRun :test_type "action" :test_id test-id)))))))))))))))

(deftest a-test-of-an-action-with-input-sql-that-holds-a-statement-the-parser-keeps-as-text-is-refused-test
  (mt/with-premium-features #{:transforms-testing}
    (do-with-action!
     nil (fn [action-id]
           (let [categories "SELECT 1 AS id, 'Toy' AS name UNION ALL SELECT 2, 'Food'"
                 test-body  (fn [input-sql]
                              (assoc (body action-id)
                                     :inputs [{:table  (data-testing.test-util/table-ref :categories)
                                               :format "sql"
                                               :sql    input-sql}]))
                 calling    (test-body (str categories "; CALL data_test_no_such_procedure()"))
                 refusal    {:error-code "action-test.unreadable-statement"
                             :statements ["CALL"]
                             :message    (data-testing.test-util/unreadable-input-statement-message
                                          (data-testing.test-util/qualified :categories) "CALL")}]
             (testing "control: a test whose input is the rows of a SELECT is saved and runs"
               (let [{test-id :id} (mt/user-http-request :crowberto :post 200 "ee/action-test" (test-body categories))]
                 (try
                   (is (=? {:status "passed"}
                           (mt/user-http-request :crowberto :post 200 (str "ee/action-test/" test-id "/run"))))
                   (finally
                     (t2/delete! :model/DataTestRun :test_type "action" :test_id test-id)
                     (t2/delete! :model/ActionTest :id test-id)))))
             (testing "a test whose input holds such a statement after a SELECT is refused when it is saved, naming the input"
               (is (= refusal (mt/user-http-request :crowberto :post 400 "ee/action-test" calling)))
               (is (not (t2/exists? :model/ActionTest :action_id action-id))))
             (testing "and when it is run"
               (mt/with-temp [:model/ActionTest {test-id :id} calling]
                 (is (= refusal (mt/user-http-request :crowberto :post 400 (str "ee/action-test/" test-id "/run"))))
                 (is (not (t2/exists? :model/DataTestRun :test_type "action" :test_id test-id))))))))))

(deftest an-expectation-of-an-action-test-reads-only-the-tables-the-test-stands-in-for-test
  (mt/with-premium-features #{:transforms-testing}
    (do-with-action!
     nil (fn [action-id]
           (let [reading (fn [table]
                           (assoc-in (body action-id) [:expectations 0 :sql]
                                     (str "SELECT * FROM " table " WHERE id NOT IN (1, 2)")))
                 refusal {:error-code "action-test.unremapped-reference"
                          :message    #"The SQL of expectation \"1 is Wood Shop and 2 is Food\" reads table\(s\) this test does not stand in for: elsewhere\.categories\..*"}]
             (testing "control: a test whose expectation reads the input's table, with its schema and without, is saved"
               (doseq [table [(data-testing.test-util/qualified :categories) "categories"]]
                 (let [{test-id :id} (mt/user-http-request :crowberto :post 200 "ee/action-test" (reading table))]
                   (t2/delete! :model/ActionTest :id test-id))))
             (testing "a test whose expectation reads a table of the input's name in another schema is refused at the save"
               (is (=? refusal (mt/user-http-request :crowberto :post 400 "ee/action-test" (reading "elsewhere.categories")))))
             (testing "and at the run"
               (mt/with-temp [:model/ActionTest {test-id :id} (reading "elsewhere.categories")]
                 (is (=? refusal (mt/user-http-request :crowberto :post 400 (str "ee/action-test/" test-id "/run")))))))))))

(defn- do-in-workspace-mode!
  "Call `thunk` with this instance in workspace mode, the test database in the workspace, and the real categories table
  remapped to a workspace copy, `ws_action_test.categories`, which does not exist: a query that reached it would fail."
  [thunk]
  (let [{:keys [schema name]} (data-testing.test-util/table-ref :categories)]
    (ws.tu/with-workspace-db!
      (mt/id) "ws_action_test"
      (fn []
        (t2/insert! :model/WorkspaceTableRemapping {:database_id     (mt/id)
                                                    :from_db         ""
                                                    :from_schema     schema
                                                    :from_table_name name
                                                    :to_db           ""
                                                    :to_schema       "ws_action_test"
                                                    :to_table_name   name})
        (thunk)))))

(defn- schema-qualified-action
  "The default query action, with its SQL naming the categories table with its schema, which the workspace remapping
  always rewrites."
  []
  (data-testing.test-util/query-action-with-sql
   (data-testing.test-util/renames-category-sql (data-testing.test-util/qualified :categories) "\n" "")))

(deftest ^:synchronized action-tests-run-on-a-workspace-instance-test
  (testing "On a workspace instance, which refuses to run an action, an action test runs on the same terms as anywhere else"
    (mt/with-premium-features #{:transforms-testing}
      (mt/test-driver :postgres
        (do-with-action-and-no-writable-connection!
         nil
         schema-qualified-action
         (fn [action-id]
           (do-in-workspace-mode!
            (fn []
              (testing "premise: the database has no writable connection, which refuses an action test anywhere else"
                (is (nil? (:write_data_details (t2/select-one :model/Database :id (mt/id))))))
              (testing "premise: the instance is in workspace mode, so running the action itself is refused"
                (is (ws/workspace-mode?))
                (is (= "Actions is not supported on a workspace instance."
                       (mt/user-http-request :crowberto :post 400 (str "action/" action-id "/execute")
                                             {:parameters parameters}))))
              (let [created (mt/user-http-request :crowberto :post 200 "ee/action-test" (body action-id))]
                (try
                  (testing "saving the test is not refused"
                    (is (pos-int? (:id created))))
                  (testing "the run passes: the action's SQL ran on the temp table, not on the real table or its workspace copy"
                    (is (=? {:status "passed" :expectations [{:status "passed"}]}
                            (mt/user-http-request :crowberto :post 200 (str "ee/action-test/" (:id created) "/run")))))
                  (finally
                    (t2/delete! :model/DataTestRun :test_type "action" :test_id (:id created))
                    (t2/delete! :model/ActionTest :id (:id created)))))))
           ;; in workspace mode, a query of the table reads its copy
           (testing "the real table is not written"
             (is (= [] (data-testing.test-util/renamed-categories "Wood Shop"))))))))))

(defn- do-with-saved-test-and-no-permissions!
  "Call `f` with the ids of a new collection, of an action in it that [[do-with-action!]] makes with `action-fn`, and of
  a saved test of that action, while non-admins have no collection and no data permissions. Deletes the runs of the
  test afterwards."
  [action-fn f]
  (mt/with-premium-features #{:transforms-testing}
    (mt/with-non-admin-groups-no-root-collection-perms
      (perms.tu/with-no-data-perms-for-all-users!
        (mt/with-temp [:model/Collection {coll-id :id} {}]
          (do-with-action!
           coll-id
           action-fn
           (fn [action-id]
             (mt/with-temp [:model/ActionTest {test-id :id} (assoc (body action-id)
                                                                   :created_at #t "2025-01-01T00:00:00Z")]
               (try
                 (f {:coll-id coll-id :action-id action-id :test-id test-id})
                 (finally
                   (t2/delete! :model/DataTestRun :test_type "action" :test_id test-id)))))))))))

(deftest permissions-test
  (do-with-saved-test-and-no-permissions!
   (constantly {})
   (fn [{:keys [coll-id action-id test-id]}]
     (let [path (str "ee/action-test/" test-id)]
       (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                     :perms/create-queries :query-builder-and-native}
         (testing "no collection access to the action: 403 on get and on run"
           (mt/user-http-request :rasta :get 403 path)
           (mt/user-http-request :rasta :post 403 (str path "/run")))
         (perms/grant-collection-readwrite-permissions! (perms-group/all-users) coll-id)
         (testing "collection access: get and run, but not create, update or delete, since only a superuser changes an action"
           (is (= test-id (:id (mt/user-http-request :rasta :get 200 path))))
           (is (= "passed" (:status (mt/user-http-request :rasta :post 200 (str path "/run")))))
           (mt/user-http-request :rasta :post 403 "ee/action-test" (body action-id))
           (mt/user-http-request :rasta :put 403 path {:name "nope"})
           (mt/user-http-request :rasta :delete 403 path)))
       (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                     :perms/create-queries :query-builder}
         (testing "no native queries on the action's database: get, and 403 on run"
           (mt/user-http-request :rasta :post 403 (str path "/run"))
           (is (= test-id (:id (mt/user-http-request :rasta :get 200 path))))))))))

(deftest a-suite-member-that-is-an-action-test-refused-by-the-run-check-is-forbidden-test
  (do-with-saved-test-and-no-permissions!
   (constantly {})
   (fn [{:keys [coll-id test-id]}]
     (mt/with-premium-features (conj data-testing.test-util/data-analyst-features :writable-connection)
       (mt/with-temp [:model/TestSuite {suite-id :id} {}]
         (data-testing.test-util/add-members! suite-id [[:action (t2/select-one-fn :entity_id :model/ActionTest :id test-id)]])
         (perms/grant-collection-read-permissions! (perms-group/all-users) coll-id)
         (mt/with-data-analyst-role! (mt/user->id :lucky)
           (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                         :perms/create-queries :query-builder-and-native}
             (let [run-path (str "ee/test-suite/" suite-id "/run")
                   runs     #(t2/count :model/DataTestRun :test_type "action" :test_id test-id)
                   asked    (atom 0)]
               (testing "control: the member passes for a user with native queries on the database"
                 (is (=? {:members [{:status "passed"}]}
                         (mt/user-http-request :lucky :post 200 run-path)))
                 (is (= 1 (runs))))
               (mt/with-perm-for-group-and-table! (perms-group/all-users) (mt/id :categories) :perms/view-data :blocked
                 (testing "premise: the user still reads the action test"
                   (is (= test-id (:id (mt/user-http-request :lucky :get 200 (str "ee/action-test/" test-id))))))
                 ;; The suite's own answer is computed before its first member runs. Here it says yes for every
                 ;; member, as it does when a permission changes after it, so only the run's check is left to refuse.
                 (mt/with-dynamic-fn-redefs [data-testing.suite/runnable-answers (fn [ref->test]
                                                                                   (swap! asked inc)
                                                                                   (update-vals ref->test (constantly true)))]
                   (testing "the run's own check refuses the member: it is forbidden, with no error and no run"
                     (is (= [{:test_type      "action"
                              :test_entity_id (t2/select-one-fn :entity_id :model/ActionTest :id test-id)
                              :position       0
                              :test_id        test-id
                              :name           "My test"
                              :status         "forbidden"}]
                            (:members (mt/user-http-request :lucky :post 200 run-path))))
                     (is (= 1 (runs)))
                     (testing "and the suite's own answer was the replaced one"
                       (is (= 1 @asked)))))
                 (testing "an admin reading the history sees the member forbidden, with no error"
                   (is (= [["forbidden" false]]
                          (->> (mt/user-http-request :crowberto :get 200 (str "ee/test-suite/" suite-id "/runs"))
                               :data first :members
                               (map (juxt :status #(contains? % :error))))))))))))))))

(deftest lists-show-only-the-tests-of-readable-actions-test
  (mt/with-premium-features data-testing.test-util/data-analyst-features
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection {coll-id :id}        {}
                     :model/Collection {hidden-coll-id :id} {}]
        (do-with-action!
         coll-id
         (fn [action-id]
           (do-with-action!
            hidden-coll-id
            (fn [hidden-action-id]
              (mt/with-temp [:model/ActionTest  {test-id :id}        {:action_id action-id}
                             :model/ActionTest  {hidden-test-id :id} {:action_id hidden-action-id}
                             :model/DataTestRun {run-id :id}         {:test_type :action :test_id test-id}
                             :model/DataTestRun {hidden-run-id :id}  {:test_type :action :test_id hidden-test-id}]
                (perms/grant-collection-read-permissions! (perms-group/all-users) coll-id)
                (mt/with-data-analyst-role! (mt/user->id :lucky)
                  (testing "the list holds the tests of the actions the user can read, and only those"
                    (let [listed (set (map :id (mt/user-http-request :lucky :get 200 "ee/action-test")))]
                      (is (contains? listed test-id))
                      (is (not (contains? listed hidden-test-id)))))
                  (testing "the list of one action's tests holds them for a readable action and is empty for an unreadable one"
                    (is (= [test-id] (map :id (mt/user-http-request :lucky :get 200 "ee/action-test" :action-id action-id))))
                    (is (= [] (mt/user-http-request :lucky :get 200 "ee/action-test" :action-id hidden-action-id))))
                  (testing "the run history without a test id holds the runs of readable tests, and only those"
                    (let [listed (set (map :id (:data (mt/user-http-request :lucky :get 200 "ee/data-test-run"
                                                                            :test-type "action"))))]
                      (is (contains? listed run-id))
                      (is (not (contains? listed hidden-run-id)))))))))))))))

(defn- action-including-card
  "The default query action, with its SQL also reading the card `card-id` through a card tag."
  [card-id]
  (let [tag (str "#" card-id "-categories")]
    (assoc-in (data-testing.test-util/query-action-with-sql
               (data-testing.test-util/renames-category-sql
                "categories" "\n" (str " AND id IN (SELECT id FROM {{" tag "}} h)")))
              [:dataset_query :native :template-tags tag]
              {:name         tag
               :display-name tag
               :type         :card
               :id           (str (random-uuid))
               :card-id      card-id})))

(defn- can-run?
  [user test-id]
  (mt/with-test-user user
    (:can_run (t2/hydrate (t2/select-one :model/ActionTest :id test-id) :can_run))))

(deftest runs-of-an-action-including-an-unreadable-card-are-refused-test
  (mt/with-temp [:model/Collection {hidden-coll-id :id} {}]
    (do-with-saved-test-and-no-permissions!
     ;; The hidden card reads the private copy of the test data the action runs on, so it is made there.
     #(action-including-card (t2/insert-returning-pk! :model/Card
                                                      {:name          "Hidden"
                                                       :collection_id hidden-coll-id
                                                       :creator_id    (mt/user->id :crowberto)
                                                       :display       :table
                                                       :database_id   (mt/id)
                                                       :dataset_query (mt/native-query {:query "SELECT id FROM categories"})
                                                       :visualization_settings {}}))
     (fn [{:keys [coll-id action-id test-id]}]
       (let [hidden-id (t2/select-one-pk :model/Card :collection_id hidden-coll-id)
             run-path  (str "ee/action-test/" test-id "/run")]
         (perms/grant-collection-read-permissions! (perms-group/all-users) coll-id)
         (try
           ;; With native queries, which a run needs, so the refusal is for the card.
           (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                         :perms/create-queries :query-builder-and-native}
             (testing "premise: the user can read the action, and cannot read the card its SQL includes"
               (is (= action-id (:id (mt/user-http-request :rasta :get 200 (str "action/" action-id)))))
               (mt/user-http-request :rasta :get 403 (str "card/" hidden-id)))
             (testing "a run by that user is refused, and `:can_run` of the test is false for them"
               (is (= "You don't have permissions to do that." (mt/user-http-request :rasta :post run-path)))
               (is (false? (can-run? :rasta test-id))))
             (testing "a test whose parameter values do not fit the action is refused as for any user"
               (t2/update! :model/ActionTest :id test-id {:parameters {"colour" "red"}})
               (is (= "action-test.invalid-parameters"
                      (:error-code (mt/user-http-request :rasta :post 400 run-path))))
               (t2/update! :model/ActionTest :id test-id {:parameters parameters}))
             (perms/grant-collection-read-permissions! (perms-group/all-users) hidden-coll-id)
             (testing "once the included card is readable, `:can_run` is true and the run passes"
               (is (true? (can-run? :rasta test-id)))
               (is (= "passed" (:status (mt/user-http-request :rasta :post 200 run-path))))))
           (finally
             (t2/delete! :model/Card :id hidden-id))))))))

(deftest runs-of-a-test-of-an-implicit-action-are-refused-as-unsupported-test
  ;; The API refuses to save a test of an implicit action; an import can store one.
  (do-with-saved-test-and-no-permissions!
   (constantly {:type :implicit :kind "row/update"})
   (fn [{:keys [coll-id test-id]}]
     (perms/grant-collection-read-permissions! (perms-group/all-users) coll-id)
     (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                   :perms/create-queries :query-builder-and-native}
       (doseq [user [:crowberto :rasta]]
         (testing (str "a run by " user " is refused: only query actions can be tested")
           (is (= "action-test.unsupported-action"
                  (:error-code (mt/user-http-request user :post (str "ee/action-test/" test-id "/run")))))))))))

(deftest deleting-an-action-deletes-its-tests-test
  (mt/with-premium-features #{:transforms-testing}
    (do-with-action! nil (fn [action-id]
                           (let [{test-id :id} (t2/insert-returning-instance! :model/ActionTest (assoc (body action-id)
                                                                                                       :creator_id (mt/user->id :crowberto)))]
                             (mt/with-temp [:model/DataTestRun {run-id :id} {:test_type :action :test_id test-id}]
                               (actions.models/delete-actions! [action-id])
                               (testing "premise: the action's tests are deleted with it"
                                 (is (not (t2/exists? :model/ActionTest :id test-id))))
                               (testing "through the tests' write function, which keeps no run naming the deleted test"
                                 (is (nil? (t2/select-one-fn :test_id :model/DataTestRun :id run-id))))))))))

(deftest tests-of-an-archived-action-are-listed-only-on-request-test
  (mt/with-premium-features #{:transforms-testing}
    (do-with-action!
     nil
     (fn [action-id]
       (mt/with-temp [:model/ActionTest {test-id :id} (body action-id)]
         (let [listed (fn [& params]
                        (into #{} (map :id) (apply mt/user-http-request :crowberto :get 200 "ee/action-test" params)))]
           (testing "control: the test of an action that is not archived is listed"
             (is (contains? (listed) test-id))
             (is (contains? (listed :action-id action-id) test-id)))
           (t2/update! :model/Action :id action-id {:archived true})
           (testing "the list leaves out the test of an archived action, unless asked to include archived subjects"
             (is (not (contains? (listed) test-id)))
             (is (not (contains? (listed :action-id action-id) test-id)))
             (is (contains? (listed :include-archived true) test-id))
             (is (contains? (listed :action-id action-id :include-archived true) test-id)))
           (testing "the test is still readable by id"
             (is (=? {:id test-id} (mt/user-http-request :crowberto :get 200 (str "ee/action-test/" test-id)))))))))))

(deftest an-edit-that-keeps-a-test-on-an-archived-action-is-refused-test
  (mt/with-premium-features #{:transforms-testing}
    (do-with-action!
     nil
     (fn [action-id]
       (mt/with-temp [:model/ActionTest {test-id :id} (body action-id)]
         (let [path      (str "ee/action-test/" test-id)
               test-name #(t2/select-one-fn :name :model/ActionTest :id test-id)]
           (testing "control: a rename of a test of an action that is not archived is done"
             (is (=? {:name "Renamed once"} (mt/user-http-request :crowberto :put 200 path {:name "Renamed once"}))))
           (t2/update! :model/Action :id action-id {:archived true})
           (testing "an edit of only the name is refused, and changes nothing"
             (is (=? {:error-code "action-test.archived-subject"}
                     (mt/user-http-request :crowberto :put 422 path {:name "Renamed twice"})))
             (is (= "Renamed once" (test-name))))
           (testing "an edit of what a run reads is refused"
             (is (=? {:error-code "action-test.archived-subject"}
                     (mt/user-http-request :crowberto :put 422 path {:inputs (inputs)}))))
           (testing "after the action is restored, the rename is done"
             (t2/update! :model/Action :id action-id {:archived false})
             (is (=? {:name "Renamed twice"} (mt/user-http-request :crowberto :put 200 path {:name "Renamed twice"}))))
           (testing "a test of an archived action can be deleted"
             (t2/update! :model/Action :id action-id {:archived true})
             (mt/user-http-request :crowberto :delete 204 path)
             (is (not (t2/exists? :model/ActionTest :id test-id))))))))))

;;; ------------------------------------- The test's login is not the action's login -------------------------------------
;;;
;;; A data test runs on the database's default connection, and an action runs on its writable connection when one is
;;; configured. With none configured the action falls back to the default connection, so the login a test runs on is
;;; one that must be able to write. A test of an action is refused there. A database with a workspace schema is not
;;; refused: see [[action-tests-run-on-a-workspace-instance-test]].

(deftest an-action-test-runs-where-the-action-has-a-writable-connection-test
  (testing "control: with a writable connection configured, a test is saved and its run passes"
    (mt/with-premium-features #{:transforms-testing}
      (do-with-action!
       nil
       (fn [action-id]
         (testing "premise: a writable connection is configured, and the feature is on"
           (is (some? (:write_data_details (t2/select-one :model/Database :id (mt/id)))))
           (is (premium-features/has-feature? :writable-connection)))
         (let [{test-id :id} (mt/user-http-request :crowberto :post 200 "ee/action-test" (body action-id))]
           (try
             (is (=? {:status "passed"}
                     (mt/user-http-request :crowberto :post 200 (str "ee/action-test/" test-id "/run"))))
             (finally
               (t2/delete! :model/DataTestRun :test_type "action" :test_id test-id)
               (t2/delete! :model/ActionTest :id test-id)))))))))

(deftest an-action-test-is-refused-where-the-action-runs-on-the-default-connection-test
  (mt/with-premium-features #{:transforms-testing :writable-connection}
    (do-with-action-and-no-writable-connection!
     nil
     (constantly {})
     (fn [action-id]
       (testing "premise: no writable connection is configured on the database"
         (is (nil? (:write_data_details (t2/select-one :model/Database :id (mt/id))))))
       (testing "saving a test is refused, and nothing is saved"
         (is (=? {:error-code "action-test.shared-write-login"}
                 (mt/user-http-request :crowberto :post 422 "ee/action-test" (body action-id))))
         (is (not (t2/exists? :model/ActionTest :action_id action-id))))
       (testing "a run of a test saved earlier is refused, and no run is recorded"
         (mt/with-temp [:model/ActionTest {test-id :id} (body action-id)]
           (is (=? {:error-code "action-test.shared-write-login"}
                   (mt/user-http-request :crowberto :post 422 (str "ee/action-test/" test-id "/run"))))
           (is (not (t2/exists? :model/DataTestRun :test_type "action" :test_id test-id)))))))))

(deftest an-action-test-is-refused-where-the-default-login-may-change-a-table-test
  (testing "a writable connection does not help when the default login, which a test runs on, may change a table"
    (mt/with-premium-features #{:transforms-testing :writable-connection}
      (do-with-action-and-no-writable-connection!
       nil
       (constantly {})
       (fn [action-id]
         ;; The default login stays the test login, which may change every table.
         (mt/with-temp-vals-in-db :model/Database (mt/id) {:write_data_details (data-testing.test-util/writable-copy
                                                                                (:details (mt/db)))}
           (is (=? {:error-code "action-test.writable-default-login"
                    :message    #"(?s)Action tests on this database require a read-only .*\(insert, update, delete\).*"}
                   (mt/user-http-request :crowberto :post 422 "ee/action-test" (body action-id))))
           (mt/with-temp [:model/ActionTest {test-id :id} (body action-id)]
             (is (=? {:error-code "action-test.writable-default-login"}
                     (mt/user-http-request :crowberto :post 422 (str "ee/action-test/" test-id "/run"))))
             (is (not (t2/exists? :model/DataTestRun :test_type "action" :test_id test-id))))))))))

(deftest an-action-test-is-refused-on-a-router-test
  (mt/with-premium-features #{:transforms-testing :database-routing}
    (do-with-action!
     nil
     (fn [action-id]
       (mt/with-temp [:model/ActionTest     {test-id :id} (body action-id)
                      :model/DatabaseRouter _             {:database_id (mt/id) :user_attribute "db_name"}]
         (is (=? {:error-code "action-test.routing-database"}
                 (mt/user-http-request :crowberto :post 422 "ee/action-test" (body action-id))))
         (is (=? {:error-code "action-test.routing-database"}
                 (mt/user-http-request :crowberto :post 422 (str "ee/action-test/" test-id "/run"))))
         (is (not (t2/exists? :model/DataTestRun :test_type "action" :test_id test-id))))))))

(deftest an-action-test-is-refused-where-the-writable-connection-feature-is-missing-test
  (testing "a writable connection that is saved on the database, on an instance without the feature, is not one the action uses"
    (do-with-action!
     nil
     (fn [action-id]
       (mt/with-premium-features #{:transforms-testing}
         (testing "premise: a writable connection is saved on the database"
           (is (some? (:write_data_details (t2/select-one :model/Database :id (mt/id))))))
         (is (=? {:error-code "action-test.shared-write-login"
                  :message    "Action tests require a writable connection, which your plan does not include."}
                 (mt/user-http-request :crowberto :post 422 "ee/action-test" (body action-id))))
         (is (not (t2/exists? :model/ActionTest :action_id action-id))))))))

;;; ------------------------------------- What the read endpoints say about a run --------------------------------------

(defn- read-answers
  "What the read endpoints, by id and in the list of the action's tests, say about a run of the action test `test-id`,
  and the error code a run of it gets."
  [action-id test-id]
  (let [one    (mt/user-http-request :crowberto :get 200 (str "ee/action-test/" test-id))
        listed (m/find-first #(= test-id (:id %))
                             (mt/user-http-request :crowberto :get 200 "ee/action-test" :action-id action-id))]
    {:can-run  [(:can_run one) (:can_run listed)]
     :refusals [(:error_code (:database_refusal one)) (:error_code (:database_refusal listed))]
     :run      (:error-code (mt/user-http-request :crowberto :post (str "ee/action-test/" test-id "/run")))}))

(defn- refused
  "The [[read-answers]] of an action test whose database refuses every run with `error-type`."
  [error-type]
  (let [code (str "action-test." error-type)]
    {:can-run [false false] :refusals [code code] :run code}))

(deftest the-read-endpoints-give-the-refusal-a-run-of-an-action-test-gets-for-its-database-test
  (mt/with-premium-features #{:transforms-testing}
    (do-with-action!
     nil
     (fn [action-id]
       (mt/with-temp [:model/ActionTest {test-id :id} (body action-id)]
         (mt/with-model-cleanup [:model/DataTestRun]
           (testing "control: with a writable connection and actions turned on, a run can happen and passes"
             (is (= {:can-run [true true] :refusals [nil nil] :run nil} (read-answers action-id test-id)))))
         (testing "with actions turned off"
           (mt/with-actions-disabled
             (is (= (refused "actions-disabled") (read-answers action-id test-id))))))))))

(deftest the-read-endpoints-give-the-refusal-a-run-gives-first-test
  (mt/with-premium-features #{:transforms-testing :writable-connection}
    (do-with-action-and-no-writable-connection!
     nil
     (constantly {})
     (fn [action-id]
       (mt/with-temp [:model/ActionTest {test-id :id} (body action-id)]
         (testing "with no writable connection"
           (is (= (refused "shared-write-login") (read-answers action-id test-id))))
         (testing "with no writable connection and actions turned off, a run is refused first for the actions"
           (mt/with-actions-disabled
             (is (= (refused "actions-disabled") (read-answers action-id test-id))))))))))

(deftest can-run-is-false-for-a-test-of-an-action-that-is-not-a-query-action-test
  ;; The API refuses to save a test of an implicit action; an import can store one.
  (mt/with-premium-features #{:transforms-testing}
    (do-with-action!
     nil
     (constantly {:type :implicit :kind "row/update"})
     (fn [action-id]
       (mt/with-temp [:model/ActionTest {test-id :id} (body action-id)]
         (is (= {:can-run [false false] :refusals [nil nil] :run "action-test.unsupported-action"}
                (read-answers action-id test-id))))))))

(deftest can-run-is-false-for-a-test-of-an-archived-action-test
  (mt/with-premium-features #{:transforms-testing}
    (do-with-action!
     nil
     (fn [action-id]
       (mt/with-temp [:model/ActionTest {test-id :id} (body action-id)]
         (let [path (str "ee/action-test/" test-id)]
           (testing "control: before the action is archived, the test can run"
             (is (true? (:can_run (mt/user-http-request :crowberto :get 200 path)))))
           (t2/update! :model/Action :id action-id {:archived true})
           (is (=? {:can_run false :database_refusal nil}
                   (mt/user-http-request :crowberto :get 200 path)))
           (is (=? {:error-code "action-test.archived-subject"}
                   (mt/user-http-request :crowberto :post 422 (str path "/run"))))))))))

(ns metabase.actions.actions-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.actions.actions-test]}
                                                            metabase.test.data/run-mbql-query {:namespaces [metabase.actions.actions-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [metabase.actions.actions :as actions]
   [metabase.driver :as driver]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :each (fn [thunk] (mt/with-test-user :rasta (thunk))))

(def test-scope {:unknown :model-action})

(defmacro with-actions-test-data-and-actions-permissively-enabled!
  "Combines [[mt/with-actions-test-data-and-actions-enabled]] with full permissions."
  {:style/indent 0}
  [& body]
  `(mt/with-actions-test-data-and-actions-enabled
     (mt/with-test-user :crowberto
       ~@body)))

(mu/defn format-field-name :- :string
  "Format `field-name` appropriately for the current driver (e.g. uppercase it if we're testing against H2)."
  [field-name :- :keyword]
  (name (mt/format-name (name field-name))))

(defn row-input
  "A `:model.row/*` input for `table` of the current test dataset, with the primary key `pk` (e.g. `{:id 1}`) when it is
  given."
  ([table]
   {:database (mt/id)
    :table-id (mt/id table)})
  ([table pk]
   (assoc (row-input table) :pk (update-keys pk format-field-name))))

(defn categories-row-count []
  (first (mt/first-row (mt/run-mbql-query categories {:aggregation [[:count]], :limit 1}))))

(defn- mock-requests
  "Mock requests for testing validation for various actions. Don't use these for happy path tests! It's way too hard to
  wrap your head around them. Use them for validating preconditions and stuff like that."
  []
  [{:action       :model.row/create
    :request-body (assoc (row-input :categories) :create-row {(format-field-name :name) "created_row"})
    :expect-fn    (fn [result]
                    ;; check that we return the entire row
                    (is (malli= [:map {:closed true}
                                 [:created-row [:map {:closed true}
                                                [(format-field-name :id)   ms/PositiveInt]
                                                [(format-field-name :name) ms/NonBlankString]]]]
                                result)))}
   {:action       :model.row/update
    :request-body (assoc (row-input :categories {:id 1})
                         :update-row {(format-field-name :name) "updated_row"})
    :expected     {:rows-updated 1}}
   {:action       :model.row/delete
    :request-body (row-input :categories {:id 1})
    :expected     {:rows-deleted 1}}
   {:action       :model.row/update
    :request-body (assoc (row-input :categories {:id 10})
                         :update-row {(format-field-name :name) "new-category-name"})
    :expected     {:rows-updated 1}}])

(deftest feature-flags-test
  (doseq [{:keys [action request-body]} (mock-requests)]
    (testing action
      (mt/with-temp-vals-in-db :model/Database (mt/id) {:settings {:database-enable-actions false}}
        (mt/with-test-user :crowberto
          (testing "Should return a 400 if Database feature flag is disabled."
            (is (thrown-with-msg?
                 Throwable
                 #"\QActions are not enabled.\E"
                 (actions/perform-action! action request-body)))
            (try
              (actions/perform-action! action request-body)
              (catch Throwable e
                (is (=? {:database-id (mt/id)}
                        (ex-data e)))))))))))

(driver/register! ::feature-flag-test-driver, :parent :h2)

(defmethod driver/database-supports? [::feature-flag-test-driver :actions]
  [_driver _feature _database]
  false)

(deftest actions-feature-test
  (testing "Only allow actions for drivers that support the `:actions` driver feature. (#22557)"
    (mt/with-temp [:model/Database {db-id :id}    {:name     "Birds"
                                                   :engine   ::feature-flag-test-driver
                                                   :settings {}}
                   :model/Table    {table-id :id} {:db_id db-id}]
      (t2/query-one {:update (t2/table-name :model/Database)
                     :set    {:settings (json/encode {:database-enable-actions true})}
                     :where  [:= :id db-id]})
      (is (thrown-with-msg? Exception (re-pattern
                                       (format "%s Database %d \"Birds\" does not support actions."
                                               (u/qualified-name ::feature-flag-test-driver)
                                               db-id))
                            ;; TODO -- not sure what the actual shape of this API is supposed to look like. We'll have to
                            ;; update this test when the PR to support row insertion is in.
                            (actions/perform-action-v2! :table/insert
                                                        test-scope
                                                        [{:database db-id
                                                          :table-id table-id
                                                          :values   {"name" "Toucannery"}}]))))))

;; A driver that can act on only one row at a time.
(driver/register! ::no-bulk-actions, :parent :h2)

(defmethod driver/database-supports? [::no-bulk-actions :actions/bulk]
  [_driver _feature _database]
  false)

(deftest bulk-row-actions-need-actions-bulk-test
  (testing "Without :actions/bulk, a row action acts on one row at a time"
    (driver/with-driver ::no-bulk-actions
      (with-actions-test-data-and-actions-permissively-enabled!
        (let [table-id (mt/id :categories)
              name-col (format-field-name :name)
              input    (fn [new-name]
                         {:database (mt/id)
                          :table-id table-id
                          :row      {name-col new-name}})]
          (testing "two rows are refused before any is written"
            (is (thrown-with-msg? Exception
                                  #"table.row/create can only act on one row at a time for this database, but got 2\."
                                  (actions/perform-action-v2! :table.row/create test-scope [(input "NEW_A")
                                                                                            (input "NEW_B")])))
            (is (= 75 (categories-row-count))))
          (testing "one row is fine"
            (is (=? [{:table-id table-id
                      :op       :created
                      :row      {name-col "NEW_A"}}]
                    (:outputs (actions/perform-action-v2! :table.row/create test-scope [(input "NEW_A")]))))
            (is (= 76 (categories-row-count)))))))))

(deftest implicit-action-audit-trail-test
  (testing "an implicit action records one QueryExecution row holding an action descriptor, not SQL"
    (with-actions-test-data-and-actions-permissively-enabled!
      (let [since (mt/latest-query-execution-id)
            _     (actions/perform-action! :model.row/create
                                           (assoc (row-input :categories)
                                                  :create-row {(format-field-name :name) "audited_row"}))
            rows  (mt/action-executions since)]
        (is (= 1 (count rows)))
        (is (=? {:context     :action-execute
                 :native      false
                 :action_id   nil
                 :result_rows 1
                 :error       nil
                 :database_id (mt/id)}
                (first rows)))
        (testing "the query row holds the internal descriptor"
          (is (=? {:type     "internal"
                   :action   "model.row/create"
                   :database (mt/id)}
                  (t2/select-one-fn :query :model/Query :query_hash (:hash (first rows))))))))))

(deftest implicit-action-audit-hash-test
  (testing "each implicit action and scope has its own hash and Query row, shared by its repeated calls"
    (mt/with-actions-test-data-tables #{"venues" "categories"}
      (with-actions-test-data-and-actions-permissively-enabled!
        (let [audited   (fn [action arg-map scope]
                          (let [since (mt/latest-query-execution-id)]
                            (actions/perform-action! action arg-map :scope scope)
                            (first (mt/action-executions since))))
              create    (fn [category-name scope]
                          (audited :model.row/create
                                   (assoc (row-input :categories) :create-row {(format-field-name :name) category-name})
                                   scope))
              created   (create "first" {:table-id (mt/id :categories)})
              deleted   (audited :model.row/delete (row-input :venues {:id 1}) {:table-id (mt/id :venues)})
              query-row #(t2/select-one-fn :query :model/Query :query_hash (:hash %))]
          (testing "a create on one table and a delete on another"
            (is (not= (seq (:hash created)) (seq (:hash deleted))))
            (is (=? {:action "model.row/create", :scope {:table-id (mt/id :categories)}}
                    (query-row created)))
            (is (=? {:action "model.row/delete", :scope {:table-id (mt/id :venues)}}
                    (query-row deleted))))
          (testing "a second create on the same table, with other values and the scope's keys in another order"
            (is (= (seq (:hash created))
                   (seq (:hash (create "second" {:type :table, :table-id (mt/id :categories)})))))))))))

(ns metabase.app-db.workspace-copy-views-test
  "The usage analytics views of Tables and Fields show the rows that describe the warehouse, and no row of a copy of a
  table in a workspace."
  (:require
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.warehouse-schema.workspace-copy-test-util :refer [link-tables! with-copies-read]]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(defn- link-copy!
  "Give the Table `target` a linked copy in the default worktree that has the columns `column-names`, and return the id
  of the Table row of the copy. Like every copy, it has the schema and the name of its table."
  [target column-names]
  (let [copy-id (mdb/with-copy-rows-scope mdb/default-worktree-id
                  (u/prog1 (t2/insert-returning-pk! :model/Table (select-keys target [:db_id :schema :name :active]))
                    (t2/insert! :model/Field (map-indexed (fn [position column]
                                                            {:table_id          <>
                                                             :name              column
                                                             :base_type         :type/Text
                                                             :database_type     "VARCHAR"
                                                             :database_position position})
                                                          column-names))))]
    (link-tables! target (assoc target :id copy-id))
    copy-id))

(deftest usage-analytics-views-hide-the-rows-of-a-copy-test
  (with-copies-read
    (mt/with-temp [:model/Database {db-id :id}  {}
                   :model/Table    orders       {:db_id db-id, :schema "PUBLIC", :name "ORDERS"}
                   :model/Field    {id :id}     {:table_id (:id orders), :name "ID", :base_type :type/Text}
                   :model/Field    {total :id}  {:table_id (:id orders), :name "TOTAL", :base_type :type/Text}
                   :model/Table    {people :id} {:db_id db-id, :schema "PUBLIC", :name "PEOPLE"}
                   :model/Field    {person :id} {:table_id people, :name "NAME", :base_type :type/Text}]
      (let [copy-id        (link-copy! orders ["ID" "TOTAL" "EXTRA"])
            copy-fields    (mdb/with-all-worktrees-scope
                             (t2/select-pk->fn :name (t2/table-name :model/Field) :table_id copy-id))
            copy-field-ids (set (keys copy-fields))]
        (testing "premise: the copy has a Table row with the names of its table, and Field rows of its own"
          (is (=? {:db_id                     db-id
                   :schema                    "PUBLIC"
                   :name                      "ORDERS"
                   :remapping_worktree_id     mdb/default-worktree-id
                   :remapping_target_table_id (:id orders)}
                  (mdb/with-all-worktrees-scope (t2/select-one (t2/table-name :model/Table) :id copy-id))))
          (is (= ["EXTRA" "ID" "TOTAL"] (sort (vals copy-fields)))))
        (testing "v_tables has one row for each Table of the Database, and none for the copy"
          (is (= [[(:id orders) "ORDERS"]
                  [people "PEOPLE"]]
                 (mapv (juxt :entity_id :name)
                       (t2/query {:select   [:entity_id :name]
                                  :from     [:v_tables]
                                  :where    [:= :database_id db-id]
                                  :order-by [[:entity_id :asc]]})))))
        (testing "v_fields has the Fields of each Table of the Database, and none of the copy"
          (is (= {(:id orders) #{id total}, people #{person}}
                 (-> (group-by :table_id
                               (t2/query {:select [:entity_id :table_id]
                                          :from   [:v_fields]
                                          :where  [:or
                                                   [:in :table_id [(:id orders) people copy-id]]
                                                   [:in :entity_id copy-field-ids]]}))
                     (update-vals #(set (map :entity_id %)))))))))))

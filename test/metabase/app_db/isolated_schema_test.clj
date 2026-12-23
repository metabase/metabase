(ns metabase.app-db.isolated-schema-test
  "Tables whose schema starts with `mb__isolation_`, and their Fields, are left out of every app DB query a model
  compiles, in every worktree scope and in production, except inside [[mdb/with-warehouse-tables]] and in the scope
  of the app DB setup."
  (:require
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.app-db.worktree :as mdb.worktree]
   [metabase.config.core :as config]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(defn do-with-isolated-table!
  "Call `f` with the ids `{:db :plain :nil-schema :look-alike :hidden :hidden-field :plain-field}` of a temporary
  Database with a plain Table, a Table with a NULL schema, a Table whose schema only an unescaped `LIKE` would take for
  the prefix, and a Table in schema `mb__isolation_x`, the plain and the hidden Table with one Field each."
  [f]
  (mt/with-temp [:model/Database {db-id :id}         {}
                 :model/Table    {plain-id :id}      {:db_id db-id :schema "public" :name "orders"}
                 :model/Table    {nil-schema-id :id} {:db_id db-id :schema nil :name "orders"}
                 :model/Table    {look-alike-id :id} {:db_id db-id :schema "mbXXisolationYx" :name "orders"}
                 :model/Field    {plain-field :id}   {:table_id plain-id :name "id"}]
    (mdb/with-warehouse-tables
      (mt/with-temp [:model/Table {hidden-id :id}    {:db_id db-id :schema "mb__isolation_x" :name "public__orders"}
                     :model/Field {hidden-field :id} {:table_id hidden-id :name "id"}]
        (mdb/with-default-worktree-scope
          (f {:db db-id :plain plain-id :nil-schema nil-schema-id :look-alike look-alike-id :hidden hidden-id
              :hidden-field hidden-field :plain-field plain-field}))))))

(defn- table-ids [db-id]
  (t2/select-pks-set :model/Table :db_id db-id))

(defn- field-ids [db-id]
  (t2/select-pks-set :model/Field {:where [:in :table_id (vary-meta {:select [:id] :from [:metabase_table]
                                                                     :where  [:= :db_id db-id]}
                                                                    assoc :allow-subquery true)]}))

(deftest isolated-tables-are-hidden-test
  (do-with-isolated-table!
   (fn [{:keys [db plain nil-schema look-alike hidden hidden-field plain-field]}]
     (let [visible #{plain nil-schema look-alike}]
       (testing "default worktree"
         (is (= visible (table-ids db)))
         (is (nil? (t2/select-one :model/Table :id hidden)))
         (is (= 3 (t2/count :model/Table :db_id db))))
       (testing "every worktree"
         (is (= visible (mdb/with-all-worktrees-scope (table-ids db)))))
       (testing "every worktree in production, which no other filter applies to"
         (with-redefs [config/is-prod? true]
           (mdb/with-all-worktrees-scope
             (is (= visible (table-ids db)))
             (is (nil? (t2/select-one :model/Field :id hidden-field))))))
       (testing "join, subquery, CTE and union"
         (is (= #{plain} (set (map :id (t2/query {:select [:t.id] :from [[:metabase_table :t]]
                                                  :join   [[:metabase_field :f] [:= :f.table_id :t.id]]
                                                  :where  [:= :t.db_id db]})))))
         (is (= #{plain-field} (field-ids db)))
         (is (= visible (set (map :id (t2/query {:with   [[:c (vary-meta {:select [:id] :from [:metabase_table] :where [:= :db_id db]}
                                                                         assoc :allow-subquery true)]]
                                                 :select [:id] :from [:c]})))))
         (is (= visible (set (map :id (t2/query {:union-all [(vary-meta {:select [:id] :from [:metabase_table] :where [:= :db_id db]}
                                                                        assoc :allow-subquery true)
                                                             (vary-meta {:select [:id] :from [:metabase_table] :where [:= :id hidden]}
                                                                        assoc :allow-subquery true)]}))))))
       (testing "a Field of a hidden Table is not found by id or by its Table, in every scope"
         (doseq [[scope-name thunk] {"default" #(%)
                                     "every"   #(mdb/with-all-worktrees-scope (%))}]
           (testing scope-name
             (thunk (fn []
                      (is (nil? (t2/select-one :model/Field :id hidden-field)))
                      (is (empty? (t2/select :model/Field :table_id hidden)))
                      (is (some? (t2/select-one :model/Field :id plain-field)) "control"))))))
       (testing "UPDATE and DELETE leave the hidden rows alone"
         (t2/update! :model/Table :db_id db {:description "changed"})
         (t2/update! :model/Field :id hidden-field {:description "changed"})
         (is (nil? (mdb/with-warehouse-tables (t2/select-one-fn :description :model/Table :id hidden))))
         (is (nil? (mdb/with-warehouse-tables (t2/select-one-fn :description :model/Field :id hidden-field))))
         (t2/delete! :model/Field :id hidden-field)
         (t2/delete! :model/Table :id hidden)
         (is (= hidden (mdb/with-warehouse-tables (t2/select-one-pk :model/Table :id hidden))))
         (is (= hidden-field (mdb/with-warehouse-tables (t2/select-one-pk :model/Field :id hidden-field)))))
       (testing "inside with-warehouse-tables the hidden rows are read and updated"
         (mdb/with-warehouse-tables
           (is (= (conj visible hidden) (table-ids db)))
           (is (= #{plain-field hidden-field} (field-ids db)))
           (is (= mdb/default-worktree-id (mdb/worktree-id)))
           (is (= visible (mdb/with-all-worktrees-scope (table-ids db))) "but not in a scope bound inside it")
           (t2/update! :model/Table :id hidden {:description "synced"})
           (is (= "synced" (t2/select-one-fn :description :model/Table :id hidden))))
         (is (= visible (table-ids db)) "and the same read outside it does not"))
       (testing "the scope of the app DB setup reads every row"
         (mdb/do-with-worktree-scope mdb.worktree/unfiltered-scope
                                     (fn []
                                       (is (nil? (mdb/worktree-id)))
                                       (is (= (conj visible hidden) (table-ids db))))))))))

(deftest isolated-tables-are-hidden-in-other-worktree-test
  (when config/ee-available?
    (do-with-isolated-table!
     (fn [{:keys [db plain nil-schema look-alike hidden hidden-field plain-field]}]
       (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id} {:branch "isolated-schema-test"}]
         (mdb/with-worktree-scope worktree-id
           (testing "a worktree other than the default one reads Tables and Fields through the views, which the hide covers"
             (is (= #{plain nil-schema look-alike} (table-ids db)))
             (is (nil? (t2/select-one :model/Table :id hidden)))
             (is (= #{plain-field} (field-ids db)))
             (is (nil? (t2/select-one :model/Field :id hidden-field))))
           (testing "with-warehouse-tables reads the rows of the default worktree, whatever worktree its caller works in"
             (mdb/with-warehouse-tables
               (is (not (mdb/non-default-worktree?)))
               (is (= #{plain nil-schema look-alike hidden} (table-ids db)))
               (is (= hidden-field (t2/select-one-pk :model/Field :id hidden-field)))))))))))

(deftest usage-analytics-views-leave-out-isolated-tables-test
  (testing "the usage analytics views, which the sandbox does not reach, leave out the hidden Table and its Field"
    (do-with-isolated-table!
     (fn [{:keys [db plain hidden hidden-field plain-field]}]
       (is (= #{plain} (set (map :entity_id (t2/query {:select [:entity_id] :from [:v_tables]
                                                       :where  [:and [:= :database_id db] [:= :schema "public"]]})))))
       (is (= [] (t2/query {:select [:entity_id] :from [:v_tables] :where [:= :entity_id hidden]})))
       (is (= #{plain-field} (set (map :entity_id (t2/query {:select [:entity_id] :from [:v_fields]
                                                             :where  [:in :entity_id [plain-field hidden-field]]})))))))))

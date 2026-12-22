(ns metabase.sync.isolated-schema-sync-test
  "Sync, its notify routes, and the writes that remove a Database's metadata reach the Tables of workspace isolation
  schemas, which every other reader leaves out; the search index still leaves them out."
  (:require
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.driver.util :as driver.u]
   [metabase.search.test-util :as search.tu]
   [metabase.sync.core :as sync]
   [metabase.task.core :as task]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.quick-task :as quick-task]
   [next.jdbc :as next.jdbc]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db :web-server :test-users))

(defn- do-with-isolated-warehouse!
  "Call `(f database-id)` with a Database, inserted by hand, over a fresh in-memory H2 warehouse with a Table
  `PUBLIC.ORDERS` and a Table `mb__isolation_x.public__orders`."
  [f]
  (let [warehouse (mt/random-name)
        details   {:db (str "mem:" warehouse ";DB_CLOSE_DELAY=-1")}
        spec      {:jdbcUrl (str "jdbc:h2:" (:db details))}]
    (next.jdbc/execute! spec ["CREATE TABLE PUBLIC.ORDERS (ID INT PRIMARY KEY, TOTAL INT)"])
    (next.jdbc/execute! spec ["CREATE SCHEMA \"mb__isolation_x\""])
    (next.jdbc/execute! spec ["CREATE TABLE \"mb__isolation_x\".\"public__orders\" (ID INT PRIMARY KEY, TOTAL INT)"])
    (let [db-id (t2/insert-returning-pk! :model/Database {:name warehouse :engine :h2 :details details})]
      (try
        (f db-id)
        (finally
          (when (t2/exists? :model/Database :id db-id)
            (mt/user-http-request :crowberto :delete 204 (format "database/%d" db-id)))
          (next.jdbc/execute! spec ["DROP ALL OBJECTS"]))))))

(defn- hidden-field-names [table-id]
  (mdb/with-warehouse-tables
    (t2/select-fn-set :name :model/Field :table_id table-id :active true)))

(deftest sync-reads-and-writes-isolated-tables-test
  (do-with-isolated-warehouse!
   (fn [db-id]
     (let [database (driver.u/lib-database db-id)
           table    (sync/create-table! database {:schema "mb__isolation_x" :name "public__orders"})]
       (testing "creating the Table of an isolation schema returns it"
         (is (= "mb__isolation_x" (:schema table))))
       (testing "it is hidden outside sync"
         (is (nil? (t2/select-one :model/Table :id (:id table)))))
       (testing "sync of the Table reads it and writes its Fields"
         (sync/sync-table! table)
         (is (= #{"ID" "TOTAL"} (hidden-field-names (:id table))))
         (is (empty? (t2/select :model/Field :table_id (:id table))) "and its Fields are hidden outside sync"))
       (testing "a database sync keeps the hidden Table active"
         (sync/sync-database! db-id {:scan :schema})
         (is (true? (mdb/with-warehouse-tables
                      (t2/select-one-fn :active :model/Table :id (:id table)))))
         (is (= #{"PUBLIC"} (t2/select-fn-set :schema :model/Table :db_id db-id))))))))

(deftest database-sync-lists-isolated-schemas-test
  (do-with-isolated-warehouse!
   (fn [db-id]
     (let [isolated (fn []
                      (mdb/with-warehouse-tables
                        (t2/select [:model/Table :name :active] :db_id db-id :schema "mb__isolation_x")))]
       (testing "a database sync creates a row for a table of an isolation schema that no one here made"
         (sync/sync-database! db-id {:scan :schema})
         (is (= [{:name "public__orders" :active true}] (isolated))))
       (testing "no reader outside sync sees it"
         (is (= ["PUBLIC"] (mt/user-http-request :crowberto :get 200 (format "database/%d/schemas" db-id))))
         (mt/user-http-request :crowberto :get 404 (format "database/%d/schema/mb__isolation_x" db-id)))
       (testing "nor does the list of schemas that the warehouse has"
         (is (= ["PUBLIC"] (mt/user-http-request :crowberto :get 200 (format "database/%d/syncable_schemas" db-id)))))))))

(deftest requested-sync-without-a-scheduler-reads-isolated-tables-test
  (testing "POST /api/database/:id/sync_schema on an instance with no running scheduler"
    (do-with-isolated-warehouse!
     (fn [db-id]
       (let [{table-id :id} (sync/create-table! (driver.u/lib-database db-id)
                                                {:schema "mb__isolation_x" :name "public__orders"})]
         (mt/with-dynamic-fn-redefs [task/schedule-once!     (constantly nil)
                                     quick-task/submit-task! (fn [thunk] (thunk))]
           (mt/user-http-request :crowberto :post 200 (format "database/%d/sync_schema" db-id)))
         (testing "syncs the Table of an isolation schema that already has a row"
           (is (= [{:id table-id :active true}]
                  (mdb/with-warehouse-tables
                    (t2/select [:model/Table :id :active] :db_id db-id :schema "mb__isolation_x"))))
           (is (= #{"ID" "TOTAL"} (hidden-field-names table-id))))
         (testing "and creates the other Tables of the warehouse"
           (is (= #{"ORDERS"} (t2/select-fn-set :name :model/Table :db_id db-id)))))))))

(def ^:private api-headers {:headers {"x-metabase-apikey" "test-api-key"
                                      "content-type"      "application/json"}})

(deftest notify-routes-reach-isolated-tables-test
  (do-with-isolated-warehouse!
   (fn [db-id]
     (let [table (sync/create-table! (driver.u/lib-database db-id) {:schema "mb__isolation_x" :name "public__orders"})]
       (mt/with-temporary-setting-values [api-key "test-api-key"]
         (testing "POST /api/notify/db/:id syncs the hidden Table by id"
           (is (= {:success true}
                  (mt/client :post 200 (format "notify/db/%d" db-id) {:request-options api-headers}
                             {:table_id (:id table) :scan "schema" :synchronous? true})))
           (is (= #{"ID" "TOTAL"} (hidden-field-names (:id table)))))
         (testing "POST /api/notify/db/:id/new-table finds the hidden Table and does not create a second one"
           (is (= "Table 'mb__isolation_x.public__orders' already exists"
                  (mt/client :post 400 (format "notify/db/%d/new-table" db-id) {:request-options api-headers}
                             {:schema_name "mb__isolation_x" :table_name "public__orders"})))))))))

(deftest search-index-leaves-out-isolated-tables-test
  (testing "a Table that sync creates in an isolation schema is not indexed, even when indexing runs on the sync thread"
    (search.tu/with-appdb-search-if-available-without-fallback
      (search.tu/with-sync-search-indexing
        (do-with-isolated-warehouse!
         (fn [db-id]
           (let [hidden  (sync/create-table! (driver.u/lib-database db-id) {:schema "mb__isolation_x" :name "public__orders"})
                 visible (sync/create-table! (driver.u/lib-database db-id) {:schema "PUBLIC" :name "ORDERS"})
                 ids     (fn [] (set (map :id (:data (mt/user-http-request :crowberto :get 200 "search"
                                                                           :q "orders" :models "table")))))]
             (is (contains? (ids) (:id visible)) "control: the visible Table is indexed")
             (is (not (contains? (ids) (:id hidden)))))))))))

(defn- add-hidden-table!
  "Insert, in the sync scope, a Table in an isolation schema of the Database with `db-id`, with a nested Field and full
  FieldValues on its top-level Field, and return `{:table :field :child :field-values}`."
  [db-id]
  (mdb/with-warehouse-tables
    (let [table  (t2/insert-returning-pk! :model/Table {:db_id db-id :schema "mb__isolation_x" :name "nested" :active true})
          field  (t2/insert-returning-pk! :model/Field {:table_id table :name "json" :base_type :type/Text
                                                        :database_type "VARCHAR" :has_field_values "list"})
          child  (t2/insert-returning-pk! :model/Field {:table_id table :parent_id field :name "json.a" :base_type :type/Text
                                                        :database_type "VARCHAR"})
          values (t2/insert-returning-pk! :model/FieldValues {:field_id field :values ["a"] :type :full})]
      {:table table :field field :child child :field-values values})))

(deftest delete-database-removes-isolated-metadata-test
  (testing "DELETE /api/database/:id removes the Tables, Fields and FieldValues of isolation schemas too"
    (mt/with-temp [:model/Database {db-id :id} {}]
      (let [{:keys [table field child field-values]} (add-hidden-table! db-id)]
        (mt/user-http-request :crowberto :delete 204 (format "database/%d" db-id))
        (mdb/with-warehouse-tables
          (is (not (t2/exists? :model/Table :id table)))
          (is (not (t2/exists? :model/Field :id [:in [field child]])))
          (is (not (t2/exists? :model/FieldValues :id field-values))))))))

(deftest discard-values-reaches-isolated-fields-test
  (testing "POST /api/database/:id/discard_values discards the FieldValues of Fields of isolation schemas too"
    (mt/with-temp [:model/Database {db-id :id} {}]
      (let [{:keys [field-values]} (add-hidden-table! db-id)]
        (mt/user-http-request :crowberto :post 200 (format "database/%d/discard_values" db-id))
        (is (not (t2/exists? :model/FieldValues :id field-values)))
        ;; the nested Field blocks the plain delete of the cleanup on MySQL (ON DELETE RESTRICT)
        (mt/user-http-request :crowberto :delete 204 (format "database/%d" db-id))))))

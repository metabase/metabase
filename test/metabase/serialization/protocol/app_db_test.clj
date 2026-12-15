(ns metabase.serialization.protocol.app-db-test
  (:require
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.config.core :as config]
   [metabase.serialization.core :as serialization]
   [metabase.serialization.protocol :as protocol]
   [metabase.serialization.protocol.app-db :as protocol.app-db]
   [metabase.serialization.resolve :as resolve]
   [metabase.serialization.writes :as serialization.writes]
   [metabase.test :as mt]
   [metabase.users.models.user]
   [metabase.util :as u]
   [metabase.warehouse-schema.workspace-copy-test-util :refer [link-tables! with-copies-read]]
   [toucan2.core :as t2]))

(comment metabase.users.models.user/keep-me)

(defn- query-count [thunk]
  (t2/with-call-count [call-count]
    (thunk)
    (call-count)))

(def ^:private store protocol.app-db/store)

(def ^:private create-missing {:create-missing? true})

(deftest entity-ids-test
  (testing "exports the entity ids of existing rows, leaving out missing ones"
    (mt/with-temp [:model/Collection {coll-id :id coll-eid :entity_id} {}]
      (is (= {coll-id coll-eid}
             (resolve/entity-ids store :model/Collection #{coll-id Integer/MAX_VALUE}))))))

(deftest database-refs-test
  (mt/with-temp [:model/Database {db-id :id} {:name "serdes-db"}]
    (is (= {db-id "serdes-db" Integer/MAX_VALUE nil}
           (resolve/database-refs store #{db-id Integer/MAX_VALUE})))))

(deftest table-refs-test
  (mt/with-temp [:model/Database {db-id :id}       {:name "serdes-db"}
                 :model/Table    {table-id :id}    {:db_id db-id :name "users" :schema "public"}
                 :model/Table    {schemaless :id}  {:db_id db-id :name "events" :schema nil}]
    (is (= {table-id   ["serdes-db" "public" "users"]
            schemaless ["serdes-db" nil "events"]}
           (resolve/table-refs store #{table-id schemaless Integer/MAX_VALUE})))))

(deftest field-refs-test
  (testing "exports nested Fields with one query per nesting level, whatever their number"
    (mt/with-temp [:model/Database {db-id :id}    {:name "serdes-db"}
                   :model/Table    {table-id :id} {:db_id db-id :name "events" :schema "public"}
                   :model/Field    {outer-id :id} {:table_id table-id :name "outer"}]
      (mt/with-model-cleanup [:model/Field]
        (let [field-ids (vec (for [i (range 30)]
                               (t2/insert-returning-pk! :model/Field {:table_id      table-id
                                                                      :parent_id     outer-id
                                                                      :name          (str "inner_" i)
                                                                      :base_type     :type/Text
                                                                      :database_type "TEXT"})))
              export    #(resolve/field-refs store (set %))]
          (is (= {outer-id          ["serdes-db" "public" "events" "outer"]
                  (first field-ids) ["serdes-db" "public" "events" "outer" "inner_0"]}
                 (select-keys (export (conj field-ids outer-id Integer/MAX_VALUE))
                              [outer-id (first field-ids) Integer/MAX_VALUE])))
          (is (= (query-count #(export (take 2 field-ids)))
                 (query-count #(export field-ids)))))))))

(deftest entity-pks-test
  (mt/with-temp [:model/Collection {coll-id :id coll-eid :entity_id} {}]
    (testing "imports entity ids and numeric ids, leaving out missing ones"
      (is (= {coll-eid coll-id
              coll-id  coll-id}
             (resolve/entity-pks store :model/Collection #{coll-eid coll-id "aaaaaaaaaaaaaaaaaaaaa"
                                                           Integer/MAX_VALUE}))))))

(deftest user-ids-test
  (testing "finds existing Users and creates inactive ones for the missing emails"
    (mt/with-model-cleanup [:model/User]
      (let [rasta-id (mt/user->id :rasta)
            email    "serdes-new@example.com"
            ids      (resolve/user-ids store #{"rasta@metabase.com" email} create-missing)]
        (is (= rasta-id (get ids "rasta@metabase.com")))
        (is (= [email false]
               (t2/select-one-fn (juxt :email :is_active) [:model/User :email :is_active] :id (get ids email))))))))

(deftest database-and-table-ids-test
  (testing "finds existing Databases and Tables and creates stubs for missing ones"
    (mt/with-model-cleanup [:model/Database :model/Table]
      (mt/with-temp [:model/Database {db-id :id}    {:name "serdes-db"}
                     :model/Table    {table-id :id} {:db_id db-id :name "users" :schema "public"}]
        (let [ids (resolve/table-ids store
                                     #{["serdes-db" "public" "users"]
                                       ["serdes-db" nil "fresh"]
                                       ["serdes-missing-db" "public" "users"]}
                                     create-missing)]
          (is (= table-id (get ids ["serdes-db" "public" "users"])))
          (is (=? {:db_id db-id :schema nil :name "fresh" :active false}
                  (t2/select-one :model/Table :id (get ids ["serdes-db" nil "fresh"]))))
          (is (=? {:name "serdes-missing-db" :is_stub true}
                  (t2/select-one :model/Database
                                 :id (t2/select-one-fn :db_id :model/Table
                                                       :id (get ids ["serdes-missing-db" "public" "users"]))))))))))

(deftest field-ids-test
  (testing "finds existing Fields and creates each missing node of the references once"
    (mt/with-temp [:model/Database {db-id :id}    {:name "serdes-db"}
                   :model/Table    {table-id :id} {:db_id db-id :name "events" :schema "public"}
                   :model/Field    {outer-id :id} {:table_id table-id :name "outer"}]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [refs     [["serdes-db" "public" "events" "outer"]
                        ["serdes-db" "public" "events" "outer" "x"]
                        ["serdes-db" "public" "events" "outer" "y"]
                        ["serdes-db" "public" "events" "fresh" "z"]]
              import   #(resolve/field-ids store (set %) create-missing)
              resolved (import refs)]
          (is (= outer-id (get resolved (first refs))))
          (is (= #{outer-id}
                 (t2/select-fn-set :parent_id :model/Field :id [:in [(get resolved (nth refs 1))
                                                                     (get resolved (nth refs 2))]])))
          (is (= 5 (t2/count :model/Field :table_id table-id)))
          (testing "and resolves them again without creating anything, in as many queries for few references as many"
            (is (= resolved (import refs)))
            (is (= 5 (t2/count :model/Field :table_id table-id)))
            (is (= (query-count #(import (take 2 refs)))
                   (query-count #(import refs))))))))))

(deftest insert-rows-order-test
  (testing "returns the inserted instances in the order of the rows, whatever order the insert returns them in"
    (mt/with-temp [:model/Database {db-id :id}    {:name "serdes-db"}
                   :model/Table    {table-id :id} {:db_id db-id :name "events" :schema "public"}]
      (let [insert-returning-instances! (mt/original-fn #'t2/insert-returning-instances!)
            field-rows                  (mapv (fn [field-name] {:table_id      table-id
                                                                :name          field-name
                                                                :base_type     :type/Text
                                                                :database_type "TEXT"})
                                              ["a" "b" "c"])]
        (mt/with-dynamic-fn-redefs [t2/insert-returning-instances! (fn [model rows]
                                                                     (reverse (insert-returning-instances! model rows)))]
          (let [fields (serialization.writes/insert-matched! :model/Field field-rows)]
            (testing "with generated primary keys"
              (is (= ["a" "b" "c"] (map :name fields))))
            (testing "with the primary keys the rows hold"
              (is (= ["A" "B" "C"]
                     (map :display_name
                          (serialization.writes/insert-matched!
                           :model/FieldUserSettings
                           (mapv (fn [{:keys [id name]}]
                                   {:field_id id :display_name (u/upper-case-en name)})
                                 fields))))))))))))

(deftest select-by-refs-test
  (testing "selects the oldest row of each ref"
    (mt/with-temp [:model/Database {db-id :id}  {:name "serdes-db"}
                   :model/Table    {users :id}  {:db_id db-id :name "users" :schema "public"}
                   :model/Table    {other :id}  {:db_id db-id :name "users" :schema "other"}
                   :model/Table    {events :id} {:db_id db-id :name "events" :schema nil}
                   :model/Field    {outer :id}  {:table_id events :name "outer"}
                   :model/Field    {inner :id}  {:table_id events :parent_id outer :name "inner"}]
      (testing "of Tables, by Database name, schema and name"
        (is (= {["serdes-db" "public" "users"] users
                ["serdes-db" nil "events"]     events}
               (update-vals (protocol/select-by-refs store :model/Table
                                                     #{["serdes-db" "public" "users"] ["serdes-db" nil "events"]
                                                       ["serdes-db" "public" "missing"]}
                                                     [:id])
                            :id)))
        (is (= {["serdes-db" "other" "users"] other}
               (update-vals (protocol/select-by-refs store :model/Table #{["serdes-db" "other" "users"]} [:id])
                            :id))))
      (testing "of nested Fields, one query per nesting level"
        (is (= {["serdes-db" nil "events" "outer"]         outer
                ["serdes-db" nil "events" "outer" "inner"] inner}
               (update-vals (protocol/select-by-refs store :model/Field
                                                     #{["serdes-db" nil "events" "outer"]
                                                       ["serdes-db" nil "events" "outer" "inner"]
                                                       ["serdes-db" nil "events" "inner"]}
                                                     [:id])
                            :id))))
      (testing "of Databases, by name"
        (is (= {"serdes-db" db-id}
               (update-vals (protocol/select-by-refs store :model/Database #{"serdes-db" "missing"} [:id]) :id)))))))

(def ^:private copy-field
  {:name "AMOUNT" :base_type :type/Text :database_type "VARCHAR"})

(deftest default-worktree-reads-stored-tables-and-fields-test
  (testing "in the default worktree, the store reads the stored Tables and Fields, not the copies linked to them"
    (with-copies-read
      (mt/with-temp [:model/Database db         {:name "serdes-db"}
                     :model/Table    orders     {:db_id (:id db) :name "ORDERS" :schema "PUBLIC"}
                     :model/Field    {amount :id} {:table_id (:id orders) :name "AMOUNT" :base_type :type/Integer
                                                   :database_type "INTEGER"}
                     :model/Table    orders-copy {:db_id (:id db) :name "PUBLIC__ORDERS" :schema "WS"}
                     :model/Field    _          (assoc copy-field :table_id (:id orders-copy))
                     :model/Table    new-table  {:db_id (:id db) :name "NEW" :schema "PUBLIC" :active false}
                     :model/Table    new-copy   {:db_id (:id db) :name "PUBLIC__NEW" :schema "WS"}]
        (link-tables! orders orders-copy)
        (link-tables! new-table new-copy)
        (testing "premise: this thread reads the copies"
          (is (=? {:base_type :type/Text :database_type "VARCHAR"} (t2/select-one :model/Field :id amount)))
          (is (true? (t2/select-one-fn :active :model/Table :id (:id new-table))))
          (is (nil? (t2/select-one :model/Table :id (:id new-copy)))))
        (let [stored-field {:base_type :type/Integer :database_type "INTEGER"}
              copy-ref     ["serdes-db" "WS" "PUBLIC__ORDERS" "AMOUNT"]]
          (testing "by primary key"
            (is (=? stored-field (first (protocol/select-by-pks store :model/Field #{amount} nil))))
            (is (false? (:active (first (protocol/select-by-pks store :model/Table #{(:id new-table)} nil))))))
          (testing "by ref"
            (is (=? stored-field
                    (get (protocol/select-by-refs store :model/Field #{["serdes-db" "PUBLIC" "ORDERS" "AMOUNT"]} nil)
                         ["serdes-db" "PUBLIC" "ORDERS" "AMOUNT"])))
            (is (false? (:active (get (protocol/select-by-refs store :model/Table #{["serdes-db" "PUBLIC" "NEW"]} nil)
                                      ["serdes-db" "PUBLIC" "NEW"])))))
          (testing "no row of a copy, which is no stored row that describes the warehouse"
            (is (nil? (get (protocol/select-by-refs store :model/Field #{copy-ref} nil) copy-ref)))
            (is (= [] (protocol/select-by-pks store :model/Table #{(:id new-copy)} nil))))
          (testing "in an export, whose rows are read in the store's transaction"
            (is (=? stored-field (serialization/with-export-transaction
                                   (t2/select-one :model/Field :id amount))))))))))

(deftest other-worktree-reads-stored-fields-test
  (when config/ee-available?
    (testing "in another worktree, the store reads the stored Fields, not the copies linked to them"
      (with-copies-read
        (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id} {:branch "serdes-store-branch"}
                       :model/Database           db                {:name "serdes-db"}
                       :model/Table              orders            {:db_id (:id db) :name "ORDERS" :schema "PUBLIC"}
                       :model/Field              {amount :id}      {:table_id      (:id orders)
                                                                    :name          "AMOUNT"
                                                                    :base_type     :type/Integer
                                                                    :database_type "INTEGER"}
                       :model/Table              orders-copy       {:db_id (:id db) :name "PUBLIC__ORDERS" :schema "WS"}
                       :model/Field              _                 (assoc copy-field :table_id (:id orders-copy))]
          (mdb/with-worktree-scope worktree-id
            (link-tables! orders orders-copy))
          (let [stored-field {:base_type :type/Integer :database_type "INTEGER"}
                types        #(select-keys % [:base_type :database_type])
                store-reads  (fn []
                               {:by-pk     (types (first (protocol/select-by-pks store :model/Field #{amount} nil)))
                                :in-export (types (serialization/with-export-transaction
                                                    (t2/select-one :model/Field :id amount)))})]
            (testing "premise: a thread in the other worktree reads the copy"
              (is (=? {:base_type :type/Text :database_type "VARCHAR"}
                      (mdb/with-worktree-scope worktree-id
                        (t2/select-one :model/Field :id amount)))))
            (testing "control: in the default worktree"
              (is (= {:by-pk stored-field :in-export stored-field}
                     (mdb/with-default-worktree-scope (store-reads)))))
            (testing "in the other worktree"
              (is (= {:by-pk stored-field :in-export stored-field}
                     (mdb/with-worktree-scope worktree-id (store-reads)))))))))))

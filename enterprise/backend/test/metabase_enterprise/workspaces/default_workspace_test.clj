(ns metabase-enterprise.workspaces.default-workspace-test
  "The default worktree of an instance whose transforms require a workspace: it works through a workspace as any other
  worktree does, and nothing writes to a warehouse there without one."
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.workspaces.remapping.core :as ws.remapping]
   [metabase-enterprise.workspaces.worktree-workspace :as worktree-workspace]
   [metabase.app-db.core :as mdb]
   [metabase.driver.connection :as driver.conn]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.util :as driver.u]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.query-processor.middleware.cache :as qp.cache]
   [metabase.sync.analyze :as sync.analyze]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.transforms-base.workspace-hooks :as transforms-base.workspace-hooks]
   [metabase.warehouse-schema.models.field-values :as field-values]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db :test-users))

(use-fixtures :each (fn [thunk] (mt/with-premium-features #{:workspaces :remote-sync :transforms-basic :hosting :writable-connection}
                                  (thunk))))

(def ^:private own-details
  {:host "warehouse.invalid" :port 5432 :dbname "dw" :user "owner" :password "owner-pw"})

(def ^:private url
  (format "ee/remote-sync/worktree/%d/workspace" mdb/default-worktree-id))

(defn- given [database-name]
  {:databases [{:name             database-name
                :engine           "postgres"
                :output_namespace "mb__isolation_main"
                :input_schemas    ["public"]
                :details          {:user "ws_user" :password "ws-pw"}}]})

(defn- do-with-default-workspace!
  "Calls `f` with the id of a Database that the default worktree has a workspace for, on an instance whose transforms
  require one."
  [f]
  (mt/with-temp-env-var-value! [mb-transforms-require-workspace "true"]
    (mt/with-temp [:model/Database {db :id, db-name :name} {:engine :postgres :details own-details}]
      (try
        (mt/user-http-request :crowberto :put 200 url (given db-name))
        (f db)
        (finally
          (worktree-workspace/delete-worktree-workspace! mdb/default-worktree-id))))))

(defn- login-user [db-id]
  (:user (driver.conn/effective-details (driver.u/lib-database db-id))))

(deftest an-ordinary-instance-has-no-default-workspace-test
  (mt/with-temp [:model/Database {db :id, db-name :name} {:engine :postgres :details own-details}]
    (is (= "The default worktree of this instance cannot have a workspace, since its transforms write to the databases themselves."
           (mt/user-http-request :crowberto :put 400 url (given db-name))))
    (is (nil? (transforms-base.workspace-hooks/writable-database-ids)) "runs write to any Database")
    (is (= "owner" (driver.conn/with-write-connection (login-user db))))))

(deftest default-worktree-without-a-workspace-only-reads-test
  (mt/with-temp-env-var-value! [mb-transforms-require-workspace "true"]
    (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
      (mt/with-temp [:model/Database {db :id} {:engine :postgres :details own-details}
                     :model/Transform {transform :id}
                     {:source {:type  :query
                               :query (lib/native-query (lib-be/application-database-metadata-provider db) "SELECT 1")}
                      :target {:type :table :schema "public" :name "t"}}]
        (is (= #{} (transforms-base.workspace-hooks/writable-database-ids)))
        (is (= "owner" (login-user db)) "reads use the Database's own login")
        (is (false? (:can_run (mt/user-http-request :crowberto :get 200 (str "transform/" transform)))))
        (is (= "This worktree has no workspace for the database that the transform writes to, so the transform cannot write there."
               (mt/user-http-request :crowberto :post 400 (format "transform/%d/run" transform))))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"This worktree has no workspace for the database"
                              (driver.conn/with-transform-run-connection
                                (driver.conn/with-transform-connection (login-user db)))))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"only transform runs can write to a database"
                              (driver.conn/with-write-connection (login-user db))))))))

(deftest default-worktree-works-through-its-workspace-test
  (do-with-default-workspace!
   (fn [db]
     (testing "reads and runs use the login of the workspace, in pools of their own"
       (is (= "ws_user" (login-user db)))
       (is (= [db :default mdb/default-worktree-id]
              (let [database (driver.u/lib-database db)]
                (#'sql-jdbc.conn/pool-cache-key database (driver.conn/effective-details database)))))
       (is (= "ws_user" (driver.conn/with-transform-run-connection
                          (driver.conn/with-transform-connection (login-user db)))))
       (is (= #{db} (transforms-base.workspace-hooks/writable-database-ids))))
     (testing "what makes workspaces uses the Database's own login"
       (is (= "owner" (driver.conn/with-admin-connection (login-user db)))))
     (testing "a side worktree does not have the workspace"
       (mt/with-temp [:model/RemoteSyncWorktree {side :id} {:branch "side"}]
         (mdb/with-worktree-scope side
           (is (= "owner" (login-user db)))
           (is (= #{} (transforms-base.workspace-hooks/writable-database-ids)))))))))

(deftest side-worktree-follows-the-remappings-of-the-default-one-test
  (do-with-default-workspace!
   (fn [db]
     (let [orders      {:schema "public" :table "orders"}
           people      {:schema "public" :table "people"}
           main-orders {:schema "mb__isolation_main" :table "public__orders"}
           main-people {:schema "mb__isolation_main" :table "public__people"}
           side-orders {:schema "mb__isolation_side" :table "public__orders"}
           lookups     (fn []
                         {:enabled?   (ws.remapping/enabled-for-db? db)
                          :remappings (ws.remapping/remappings-for-db db)
                          :orders     (ws.remapping/get-mapping db orders)})]
       (ws.remapping/insert-mapping! db orders main-orders)
       (ws.remapping/insert-mapping! db people main-people)
       (mt/with-temp [:model/RemoteSyncWorktree {side :id} {:branch "side"}]
         (mdb/with-worktree-scope side
           (is (= {:enabled? true :remappings {orders main-orders, people main-people} :orders main-orders} (lookups)))
           (testing "its own come first"
             (ws.remapping/insert-mapping! db orders side-orders)
             (is (= {:enabled? true :remappings {orders side-orders, people main-people} :orders side-orders} (lookups))))
           (testing "without its own, it follows those of the default one again, which it cannot delete"
             (is (= 1 (ws.remapping/remove-mapping! db orders)))
             (is (= 0 (ws.remapping/remove-mapping! db orders)))
             (is (= main-orders (:orders (lookups)))))))
       (testing "the default one does not follow those of a side worktree"
         (is (= {orders main-orders, people main-people} (ws.remapping/remappings-for-db db))))))))

(deftest cached-results-are-kept-apart-from-those-of-a-real-table-test
  (let [mp    (mt/metadata-provider)
        query (lib/query mp (lib.metadata/table mp (mt/id :venues)))
        key   #(vec (#'qp.cache/cache-key query))
        own   (key)]
    (mt/with-temp-env-var-value! [mb-transforms-require-workspace "true"]
      (is (not= own (key))))))

(defn- do-with-linked-copy!
  "Calls `f` with the ids of a Database, of a Table that is inactive but for its copy, and of the copy."
  [f]
  (do-with-default-workspace!
   (fn [db]
     (mdb/with-warehouse-tables
       (mt/with-temp [:model/Table {main :id} {:db_id db :schema "public" :name "orders" :active false}
                      :model/Table {copy :id} {:db_id db :schema "mb__isolation_main" :name "public__orders"}
                      :model/Field _ {:table_id main :name "id" :base_type :type/Integer :active false}
                      :model/Field _ {:table_id copy :name "id" :base_type :type/Text}]
         (t2/insert! :model/TableRemapping
                     {:database_id db
                      :from_schema "public" :from_table_name "orders" :from_table_id main
                      :to_schema   "mb__isolation_main" :to_table_name "public__orders" :to_table_id copy})
         (mdb/with-default-worktree-scope
           (f {:db db :main main :copy copy})))))))

(defn- shown [table-id]
  [(t2/select-one-fn :active :model/Table :id table-id)
   (vec (t2/select-fn-vec :base_type :model/Field :table_id table-id :active true))])

(deftest default-worktree-shows-its-copies-test
  (do-with-linked-copy!
   (fn [{:keys [main copy]}]
     (testing "a table that only the copy has: listed under its own id, with the columns of the copy"
       (is (= [true [:type/Text]] (shown main)))
       (is (nil? (first (shown copy))) "the copy itself is not listed"))
     (testing "a side worktree without a copy of its own shows it too"
       (mt/with-temp [:model/RemoteSyncWorktree {side :id} {:branch "side"}]
         (mdb/with-worktree-scope side
           (is (= [true [:type/Text]] (shown main)))
           (is (nil? (first (shown copy))))))))))

(deftest side-worktree-shows-its-own-copy-first-test
  (do-with-linked-copy!
   (fn [{:keys [db main]}]
     (mdb/with-warehouse-tables
       (mt/with-temp [:model/RemoteSyncWorktree {side :id} {:branch "side"}
                      :model/Table {own :id} {:db_id db :schema "mb__isolation_side" :name "public__orders"}
                      :model/Field _ {:table_id own :name "id" :base_type :type/Float}]
         (mdb/with-default-worktree-scope
           (mdb/with-worktree-scope side
             (t2/insert! :model/TableRemapping
                         {:database_id db
                          :from_schema "public" :from_table_name "orders" :from_table_id main
                          :to_schema   "mb__isolation_side" :to_table_name "public__orders" :to_table_id own})
             (is (= [true [:type/Float]] (shown main)))
             (ws.remapping/remove-mapping! db {:schema "public" :table "orders"})
             (is (= [true [:type/Text]] (shown main)) "and that of the default one without it"))
           (is (= [true [:type/Text]] (shown main)) "the default one keeps to its own")))))))

(deftest field-values-of-a-copy-of-the-default-worktree-test
  (testing "a side worktree reads and stores the values of the copy that it shows, once"
    (do-with-linked-copy!
     (fn [{:keys [main copy]}]
       (let [field-of (fn [table-id]
                        (mdb/with-warehouse-tables
                          (t2/select-one-pk :model/Field :table_id table-id)))
             shown    (field-of main)]
         (mt/with-temp [:model/FieldValues _ {:field_id (field-of copy) :values ["copy"]}
                        :model/RemoteSyncWorktree {side :id} {:branch "side"}]
           (doseq [worktree [mdb/default-worktree-id side]]
             (mdb/with-worktree-scope worktree
               (is (= [["copy"]] (t2/select-fn-vec :values :model/FieldValues :field_id shown)))))))))))

(deftest sync-works-with-the-tables-as-stored-test
  (do-with-linked-copy!
   (fn [{:keys [db main copy]}]
     (let [seen (atom nil)
           see! (fn [& _] (reset! seen {:login    (login-user db)
                                        :remapped (ws.remapping/enabled-for-db? db)
                                        :main     (shown main)}))
           as-stored {:login "owner" :remapped false :main [false []]}]
       (testing "a sync, which sees the copies as tables of their own"
         (mt/with-dynamic-fn-redefs [sync.analyze/analyze-db! (fn [& _] (see!))]
           (sync/analyze-db! db))
         (is (= as-stored @seen)))
       (testing "the metadata copy to another instance, which leaves the copies out"
         (mdb/with-stored-tables
           (see!)
           (is (nil? (first (shown copy)))))
         (is (= as-stored @seen)))))))

(defn- copy-metadata!
  "Copies the metadata of the Database named `sender` to the Database with the id `receiver` over the API, as the program
  between two instances does. Both are in one app DB here, so each side gets its own name for the Database."
  [sender receiver]
  (let [post! #(mt/user-http-request :crowberto :post 200 (str "warehouse/metadata/" %1) %2)]
    (loop [rounds 1]
      (let [request        (post! "request" {:database_id receiver})
            response       (post! "changes" (assoc request :database sender))
            {:keys [more]} (post! "apply" {:database_id receiver
                                           :response    (assoc response :database (:database request))})]
        (when more
          (assert (< rounds 20) "the copy does not end")
          (recur (inc rounds)))))))

(deftest metadata-copy-keeps-the-tables-of-the-default-worktrees-runs-test
  (testing "a copy from an instance without the table that a run in the default worktree made"
    (doseq [stored-active? [false true]]
      (testing (str "whose stored row is " (if stored-active? "active" "inactive"))
        (do-with-linked-copy!
         (fn [{:keys [db main]}]
           (mdb/with-stored-tables
             (t2/update! :model/Table :id main {:active stored-active?}))
           (mt/with-temp [:model/Database {sender :name, sender-id :id} {:engine :postgres :initial_sync_status "complete"}
                          :model/Table    {sent :id} {:db_id sender-id :schema "public" :name "customers"}
                          :model/Field    _          {:table_id sent :name "id" :base_type :type/Integer}
                          :model/Table    _          {:db_id db :schema "public" :name "gone"}]
             (let [before (shown main)]
               (is (= [true [:type/Text]] before) "premise: the main app shows the table and its column")
               (copy-metadata! sender db)
               (testing "control: the copy retires a table that the sender lacks, and adds the one it has"
                 (is (= {"gone" false, "customers" true}
                        (t2/select-fn->fn :name :active :model/Table :db_id db :name [:in ["gone" "customers"]]))))
               (testing "leaves the table and its column shown"
                 (is (= before (shown main))))))))))))

(deftest field-values-of-every-table-are-found-test
  (do-with-linked-copy!
   (fn [{:keys [db copy]}]
     (mt/with-temp [:model/FieldValues {values-id :id}
                    {:field_id (mdb/with-warehouse-tables (t2/select-one-pk :model/Field :table_id copy))
                     :values   ["a"]}]
       (is (= [values-id] (field-values/ids-of-database db)))))))

(deftest metadata-edits-reach-the-stored-rows-test
  (testing "sync reads the stored rows, so what a user sets in the main app is written there too"
    (do-with-default-workspace!
     (fn [db]
       (mt/with-temp [:model/Table {table :id} {:db_id db :schema "public" :name "orders"}
                      :model/Field {b :id}     {:table_id table :name "b" :position 0 :database_position 0}
                      :model/Field {a :id}     {:table_id table :name "a" :position 1 :database_position 1}]
         (mt/user-http-request :crowberto :put 200 (str "table/" table) {:data_layer "hidden" :field_order "alphabetical"})
         (mt/user-http-request :crowberto :put 200 (str "field/" a) {:semantic_type "type/Category"})
         (mdb/with-stored-tables
           (is (=? {:data_layer :hidden :field_order :alphabetical} (t2/select-one :model/Table :id table)))
           (is (= {a 0, b 1} (t2/select-pk->fn :position :model/Field :table_id table)))
           (is (= :type/Category (t2/select-one-fn :semantic_type :model/Field :id a)))))))))

(ns ^:mb/driver-tests metabase-enterprise.table-remapping.transforms-test
  "Transforms that run in a remote sync worktree write copies of their targets, which SQL in the worktree reads."
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.remote-sync.models.remote-sync-worktree :as remote-sync-worktree]
   [metabase-enterprise.table-remapping.db :as table-remapping.db]
   [metabase.app-db.core :as mdb]
   [metabase.driver :as driver]
   [metabase.driver.connection :as driver.conn]
   [metabase.driver.sql.util :as sql.u]
   [metabase.driver.util :as driver.u]
   [metabase.indexes.models.table-index :as table-index]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.query-processor.test :as qp]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.sync.core :as sync]
   [metabase.table-remapping.core :as table-remapping]
   [metabase.test :as mt]
   [metabase.transforms-base.util :as transforms-base.u]
   [metabase.transforms.core :as transforms.core]
   [metabase.transforms.execute :as transforms.execute]
   [metabase.transforms.test-dataset :as transforms-dataset]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- do-with-isolated-worktree!
  "Calls `f` with the isolation schema of a temporary worktree, in that worktree, dropping the schema after."
  [f]
  (worktree.tu/with-isolated-worktree [worktree-id]
    (let [schema (t2/select-one-fn :isolation_schema :model/RemoteSyncWorktree :id worktree-id)]
      (try
        (mdb/with-worktree-scope worktree-id
          (f schema))
        (finally
          (driver/execute-raw-queries! driver/*driver*
                                       (driver/connection-spec driver/*driver* (driver.u/lib-database (mt/id)))
                                       [[(format "DROP SCHEMA IF EXISTS %s CASCADE"
                                                 (sql.u/quote-name driver/*driver* :schema schema))]]))))))

(defn- count-query [table]
  (lib/native-query (mt/metadata-provider) (format "SELECT count(*) FROM public.%s" table)))

(defn- count-rows [table]
  (-> (count-query table) qp/process-query mt/rows ffirst long))

(defn- sql-transform [table sql]
  {:name   table
   :source {:type :query, :query (lib/native-query (mt/metadata-provider) sql)}
   :target {:type "table", :database (mt/id), :schema "public", :name table}})

(defn- to-tables []
  (into {}
        (map (juxt :from_table (juxt :to_schema :to_table)))
        (table-remapping.db/copies (mt/id))))

(deftest transforms-write-copies-test
  (mt/test-drivers #{:postgres}
    (mt/dataset transforms-dataset/transforms-test
      (do-with-isolated-worktree!
       (fn [schema]
         (mt/with-temp [:model/Transform first-transform  (sql-transform "wt_first" "SELECT * FROM public.transforms_products")
                        :model/Transform second-transform (sql-transform "wt_second" "SELECT * FROM public.wt_first WHERE id <= 3")]
           (transforms.execute/execute! first-transform {:run-method :manual})
           (transforms.execute/execute! second-transform {:run-method :manual})
           (testing "SQL in the worktree reads the copies, whose tables do not exist in the main app"
             (is (= 16 (count-rows "wt_first")))
             (is (= 3 (count-rows "wt_second")))
             (mdb/with-default-worktree-scope
               (is (thrown? Exception (count-rows "wt_second")))))
           (testing "Table with the columns of the copy is active in the worktree only, also after a sync"
             (sync/sync-database! (mt/id) {:scan :schema})
             (let [table (t2/select-one :model/Table :db_id (mt/id) :name "wt_first")]
               (is (=? {:active true, :schema "public", :data_authority :computed, :initial_sync_status "complete"}
                       table))
               (mdb/with-default-worktree-scope
                 (is (false? (t2/select-one-fn :active :model/Table :id (:id table)))))
               (is (= #{"id" "name" "category" "price" "created_at"}
                      (t2/select-fn-set :name :model/Field :table_id (:id table) :active true)))
               (is (= (:id table) (t2/select-one-fn :target_table_id :model/Transform :id (:id first-transform))))
               (testing "so MBQL can read the copy"
                 (let [mp (mt/metadata-provider)]
                   (is (= 16 (count (mt/rows (qp/process-query (lib/query mp (lib.metadata/table mp (:id table))))))))))))
           (testing "copies are in the isolation schema, which no Table is of"
             (is (=? {"wt_first"  [schema #"[0-9a-f]{32}"]
                      "wt_second" [schema #"[0-9a-f]{32}"]}
                     (to-tables)))
             (is (not (t2/exists? :model/Table :db_id (mt/id) :schema schema))))
           (testing "second run replaces the copy"
             (let [before (to-tables)]
               (transforms.execute/execute! first-transform {:run-method :manual})
               (is (= before (to-tables)))
               (is (= 16 (count-rows "wt_first")))))))))))

(deftest deleting-worktree-drops-its-schema-test
  (mt/test-drivers #{:postgres}
    (mt/dataset transforms-dataset/transforms-test
      (worktree.tu/with-isolated-worktree [worktree-id]
        (let [schema    (t2/select-one-fn :isolation_schema :model/RemoteSyncWorktree :id worktree-id)
              exists?   #(driver/schema-exists? driver/*driver* (mt/id) schema)
              worktree? #(t2/exists? :model/RemoteSyncWorktree :id worktree-id)]
          (mdb/with-worktree-scope worktree-id
            (mt/with-temp [:model/Transform transform (sql-transform "transforms_products"
                                                                     "SELECT * FROM public.transforms_products")]
              (transforms.execute/execute! transform {:run-method :manual})
              (is (exists?))
              (testing "worktree stays when its schema can't be dropped"
                (mt/with-dynamic-fn-redefs [driver.conn/do-with-write-connection (fn [& _] (throw (ex-info "No access" {})))]
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"No access"
                                        (remote-sync-worktree/delete-remote-sync-worktrees! [worktree-id] {:drop-schemas? true}))))
                (is (worktree?)))
              (testing "schema is dropped with the worktree, also by someone who works in it"
                (remote-sync-worktree/delete-remote-sync-worktrees! [worktree-id] {:drop-schemas? true})
                (is (not (exists?)))
                (is (not (worktree?))))))
          (testing "main app table is unchanged"
            (is (= 16 (count-rows "transforms_products")))))))))

(deftest deleting-worktree-without-copies-contacts-no-database-test
  (worktree.tu/with-isolated-worktree [worktree-id]
    (mt/with-dynamic-fn-redefs [driver.conn/do-with-write-connection (fn [& _] (throw (ex-info "No access" {})))]
      (remote-sync-worktree/delete-remote-sync-worktrees! [worktree-id] {:drop-schemas? true})
      (is (not (t2/exists? :model/RemoteSyncWorktree :id worktree-id))))))

(deftest deleting-worktree-without-dropping-keeps-its-schema-test
  (mt/test-drivers #{:postgres}
    (mt/dataset transforms-dataset/transforms-test
      (do-with-isolated-worktree!
       (fn [schema]
         (mt/with-temp [:model/Transform transform (sql-transform "wt_kept" "SELECT 1 AS id")]
           (transforms.execute/execute! transform {:run-method :manual})
           (remote-sync-worktree/delete-remote-sync-worktrees! [(mdb/worktree-id)] {:drop-schemas? false})
           (is (driver/schema-exists? driver/*driver* (mt/id) schema))))))))

(defn- active-field-names [table-id]
  (t2/select-fn-set :name :model/Field :table_id table-id :active true))

(defn- table-question-columns
  "The names of the columns that a question on all of the Table with `table-id` returns."
  [table-id]
  (let [mp (mt/metadata-provider)]
    (into #{} (map :name) (mt/cols (qp/process-query (lib/query mp (lib.metadata/table mp table-id)))))))

(deftest copy-of-existing-table-test
  (mt/test-drivers #{:postgres}
    (mt/dataset transforms-dataset/transforms-test
      (do-with-isolated-worktree!
       (fn [_schema]
         (let [table-id    (mt/id :transforms_products)
               main-fields #(mdb/with-default-worktree-scope
                              (t2/select-fn-set (juxt :name :base_type) :model/Field :table_id table-id :active true))
               before      (main-fields)]
           (mt/with-temp [:model/Transform {id :id} (sql-transform "transforms_products"
                                                                   "SELECT id::text AS id, 1 AS extra FROM public.transforms_products WHERE id <= 5")]
             (let [run! (fn [sql]
                          (t2/update! :model/Transform :id id {:source {:type  :query
                                                                        :query (lib/native-query (mt/metadata-provider) sql)}})
                          (transforms.execute/execute! (t2/select-one :model/Transform :id id) {:run-method :manual}))]
               (transforms.execute/execute! (t2/select-one :model/Transform :id id) {:run-method :manual})
               (is (= 5 (count-rows "transforms_products")))
               (testing "worktree has the columns of the copy, with the new one and without the removed ones"
                 (is (= #{"id" "extra"} (active-field-names table-id) (table-question-columns table-id))))
               (testing "main app table and its Fields are unchanged, also after a sync"
                 (sync/sync-database! (mt/id) {:scan :schema})
                 (is (= before (main-fields)))
                 (mdb/with-default-worktree-scope
                   (is (= 16 (count-rows "transforms_products")))
                   (is (= (into #{} (map first) before) (table-question-columns table-id)))))
               (testing "column that the main app gets later is not one of the copy"
                 (mt/with-model-cleanup [:model/Field]
                   (t2/insert! :model/Field {:table_id table-id, :name "later", :base_type :type/Integer, :database_type "int4"})
                   (is (= #{"id" "extra"} (table-question-columns table-id)))))
               (testing "next run replaces the columns, and the type of one that the main app does not show"
                 (let [extra-type #(t2/select-one-fn :base_type :model/Field :table_id table-id :name "extra")]
                   (is (= :type/Integer (extra-type)))
                   (run! "SELECT 'a'::text AS extra, 2 AS other")
                   (is (= #{"extra" "other"} (active-field-names table-id) (table-question-columns table-id)))
                   (is (= :type/Text (extra-type)))))))))))))

(deftest worktrees-have-columns-of-their-own-copies-test
  (mt/test-drivers #{:postgres}
    (mt/dataset transforms-dataset/transforms-test
      (let [run! (fn [sql]
                   (mt/with-temp [:model/Transform transform (sql-transform "wt_shared" sql)]
                     (transforms.execute/execute! transform {:run-method :manual})
                     (t2/select-one-fn :target_table_id :model/Transform :id (:id transform))))]
        (do-with-isolated-worktree!
         (fn [_schema]
           (let [table-id (run! "SELECT 1 AS id, 2 AS mine")]
             (do-with-isolated-worktree!
              (fn [_schema]
                (is (= table-id (run! "SELECT 1 AS id, 2 AS theirs")))
                (is (= #{"id" "theirs"} (active-field-names table-id) (table-question-columns table-id)))))
             (is (= #{"id" "mine"} (active-field-names table-id) (table-question-columns table-id)))
             (testing "main app shows none until the warehouse has the table"
               (mdb/with-default-worktree-scope
                 (is (= #{} (or (active-field-names table-id) #{})))
                 (let [spec (driver/connection-spec driver/*driver* (driver.u/lib-database (mt/id)))]
                   (try
                     (driver/execute-raw-queries! driver/*driver* spec [["CREATE TABLE public.wt_shared AS SELECT 1 AS id, 2 AS mine"]])
                     (sync/sync-database! (mt/id) {:scan :schema})
                     (is (= #{"id" "mine"} (active-field-names table-id) (table-question-columns table-id)))
                     (finally
                       (driver/execute-raw-queries! driver/*driver* spec [["DROP TABLE IF EXISTS public.wt_shared"]])))))))))))))

(deftest new-column-has-no-field-values-test
  (mt/test-drivers #{:postgres}
    (mt/dataset transforms-dataset/transforms-test
      (do-with-isolated-worktree!
       (fn [_schema]
         (mt/with-temp [:model/Transform transform (sql-transform "transforms_products"
                                                                  "SELECT id, 'a'::text AS extra FROM public.transforms_products")]
           (transforms.execute/execute! transform {:run-method :manual})
           (let [field-id (t2/select-one-pk :model/Field :table_id (mt/id :transforms_products) :name "extra")]
             (is (=? {:values []} (mt/user-http-request :crowberto :get 200 (format "field/%d/values" field-id)
                                                        (worktree.tu/worktree-request-options (mdb/worktree-id))))))))))))

(deftest incremental-transform-test
  (mt/test-drivers #{:postgres}
    (mt/dataset transforms-dataset/transforms-test
      (do-with-isolated-worktree!
       (fn [_schema]
         (let [query (lib/with-template-tags
                       (lib/native-query (mt/metadata-provider) "SELECT * FROM {{source}} AS source")
                       {"source" {:id "source", :name "source", :display-name "Source", :type :table
                                  :table-id (mt/id :transforms_products), :required true}})]
           (mt/with-temp [:model/Transform {id :id} {:name   "wt_incremental"
                                                     :source {:type  :query
                                                              :query query
                                                              :source-incremental-strategy
                                                              {:type "checkpoint"
                                                               :checkpoint-filter-field-id (mt/id :transforms_products :id)}}
                                                     :target {:type "table-incremental"
                                                              :database (mt/id)
                                                              :schema "public"
                                                              :name "wt_incremental"
                                                              :target-incremental-strategy {:type "append"}}
                                                     ;; the checkpoint of the main app's table
                                                     :last_checkpoint_value "10"}]
             (let [run! #(transforms.execute/execute! (t2/select-one :model/Transform :id id) {:run-method :manual})]
               (testing "first run ignores the checkpoint and copies everything"
                 (run!)
                 (is (= 16 (count-rows "wt_incremental"))))
               (testing "next run appends only rows after the checkpoint"
                 (t2/update! :model/Transform :id id {:last_checkpoint_value "14"})
                 (run!)
                 (is (= 18 (count-rows "wt_incremental"))))))))))))

(defn- do-with-dependent-transforms!
  "Calls `f` with the ids of two transforms of the current worktree, the first of which writes `table` and the second of
  which reads it."
  [table f]
  (mt/with-premium-features #{:transforms-basic :remote-sync}
    (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
      (mt/with-temp [:model/Transform {first-id :id}  (sql-transform table "SELECT * FROM generate_series(1, 5) AS id")
                     :model/Transform {second-id :id} (sql-transform "wt_dependent" (str "SELECT * FROM public." table))]
        (f first-id second-id)))))

(deftest run-dag-test
  (mt/test-drivers #{:postgres}
    (mt/dataset transforms-dataset/transforms-test
      (doseq [direction [:upstream :downstream]
              table     ["transforms_products" "wt_new"]]
        (testing (str direction " with the table " table)
          (do-with-isolated-worktree!
           (fn [_schema]
             (do-with-dependent-transforms!
              table
              (fn [first-id second-id]
                (let [seed-id (case direction :upstream second-id :downstream first-id)
                      run-id  (transforms.core/run-dag! seed-id {:direction direction})]
                  (is (= :succeeded (t2/select-one-fn :status :model/TransformDagRun :id run-id)))
                  (testing "both transforms ran, in order, so the second one read the copy of the first"
                    (is (= 5 (count-rows table)))
                    (is (= 5 (count-rows "wt_dependent"))))))))))))))

(deftest run-over-api-test
  (mt/test-drivers #{:postgres}
    (mt/dataset transforms-dataset/transforms-test
      (do-with-isolated-worktree!
       (fn [_schema]
         (do-with-dependent-transforms!
          "transforms_products"
          (fn [first-id _second-id]
            (let [opts             (worktree.tu/worktree-request-options (mdb/worktree-id))
                  {run-id :run_id} (mt/user-http-request :crowberto :post 202 (format "transform/%d/run" first-id) opts)]
              (is (= :succeeded
                     (u/poll {:thunk       #(t2/select-one-fn :status :model/TransformRun :id run-id)
                              :done?       #(not= :started %)
                              :timeout-ms  20000
                              :interval-ms 100})))
              (is (= 5 (count-rows "transforms_products")))))))))))

(deftest merge-copy-is-always-recreated-test
  (let [transform (fn [strategy copy-of]
                    {:source                {:type "python" :body "" :source-tables []}
                     :last_checkpoint_value "1"
                     :target                {:type "table-incremental" :schema "s" :name "t"
                                             :target-incremental-strategy {:type strategy}
                                             :copy-of copy-of}})
        full?     (fn [strategy recorded?]
                    (with-redefs-fn {#'table-index/pending-changes-for-transform? (constantly false)}
                      #(transforms-base.u/full-incremental-run?
                        (transform strategy {:table-id 1 :schema "s" :name "t" :recorded? recorded?}))))]
    (is (true? (full? "append" false)))
    (is (false? (full? "append" true)))
    (is (true? (full? "merge" true)))))

(deftest redirect-target-test
  (let [target {:type "table" :schema "PUBLIC" :name "VENUES"}]
    (testing "main app writes to the target"
      (is (= target (transforms-base.u/redirect-target (mt/id) target))))
    (worktree.tu/with-isolated-worktree [worktree-id]
      (mdb/with-worktree-scope worktree-id
        (testing "target without a schema is a copy of the table in the default schema"
          (is (=? {:schema  #"mb__isolation__[a-z]+"
                   :name    #"[0-9a-f]{32}"
                   :copy-of {:table-id (mt/id :venues) :schema "PUBLIC" :name "VENUES" :recorded? false}}
                  (transforms-base.u/redirect-target (mt/id) (dissoc target :schema)))))
        (testing "database without schemas is refused"
          (mt/with-temp [:model/Database {mysql-id :id} {:engine :mysql}]
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"can't run in a worktree"
                                  (transforms-base.u/redirect-target mysql-id target)))))))
    (worktree.tu/with-worktree [worktree-id]
      (mdb/with-worktree-scope worktree-id
        (testing "worktree without an isolation schema is refused"
          (is (false? (table-remapping/can-run-transforms?)))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"can't run in this worktree"
                                (transforms-base.u/redirect-target (mt/id) target))))))))

(deftest write-connection-in-main-app-test
  (testing "main app writes to any schema, also from a thread that works in no single worktree"
    (is (= ::written (driver.conn/with-isolated-write-connection "public" ::written)))
    (is (= ::written (mdb/with-all-worktrees-scope
                       (driver.conn/with-isolated-write-connection "public" ::written))))))

(deftest write-connection-in-worktree-test
  (worktree.tu/with-worktree [worktree-id]
    (mdb/with-worktree-scope worktree-id
      (testing "worktree created without an isolation schema writes nowhere"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"only be written to in the default worktree"
                              (driver.conn/with-isolated-write-connection "mb__isolation__1" ::written))))))
  (worktree.tu/with-isolated-worktree [worktree-id]
    (mdb/with-worktree-scope worktree-id
      (is (= ::written (driver.conn/with-isolated-write-connection (driver.conn/worktree-isolation-schema)
                         (driver.conn/with-transform-connection ::written))))
      (doseq [write! [#(driver.conn/with-isolated-write-connection "public" ::written)
                      #(driver.conn/with-isolated-write-connection "mb__isolation__other" ::written)
                      #(driver.conn/with-write-connection ::written)
                      #(driver.conn/with-transform-connection ::written)]]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"only be written to in the default worktree" (write!)))))))

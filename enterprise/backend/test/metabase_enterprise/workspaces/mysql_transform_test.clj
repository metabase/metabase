(ns ^:mb/driver-tests metabase-enterprise.workspaces.mysql-transform-test
  "Runs of a transform on MySQL in a workspace, where the copy of the target is in another database than the one of the
  connection."
  (:require
   [clojure.java.io :as io]
   [clojure.java.jdbc :as jdbc]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [metabase-enterprise.transforms-python.base :as transforms-python.base]
   [metabase-enterprise.workspaces.test-util :as workspaces.tu]
   [metabase.driver :as driver]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql.util :as sql.u]
   [metabase.driver.util :as driver.u]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [metabase.transforms-base.util :as transforms-base.u]
   [metabase.transforms.execute :as transforms.execute]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- quoted [& parts]
  (apply sql.u/quote-name :mysql :table parts))

(defn- contents
  "The rows of each table of the MySQL database `db-name`, as `{table-name #{[id v]}}`."
  [spec db-name]
  (into {}
        (map (fn [{:keys [t]}]
               [t (frequencies (map (juxt :id :v) (jdbc/query spec [(str "SELECT id, v FROM " (quoted db-name t))])))]))
        (jdbc/query spec ["SELECT table_name AS t FROM information_schema.tables WHERE table_schema = ?" db-name])))

(defn- once-each
  "What [[contents]] gives for a table that holds each of `rows` once."
  [& rows]
  (zipmap rows (repeat 1)))

(defn- create-table! [spec db-name table-name & rows]
  (jdbc/execute! spec [(format "CREATE TABLE %s (id INT, v VARCHAR(20))" (quoted db-name table-name))])
  (doseq [row rows]
    (jdbc/execute! spec (into [(format "INSERT INTO %s (id, v) VALUES (?, ?)" (quoted db-name table-name))] row))))

(defn- do-with-databases!
  "Create a production database with the table `src`, and an empty one for the copies of a workspace, and call `f` with
  `{:spec, :prod, :iso, :db}`, where `:db` is a synced Database on the production one whose details name it under
  `details-key`. Runs in a workspace that writes to `:iso`, unless `workspace?` is false."
  [{:keys [workspace? details-key] :or {workspace? true, details-key :db}} f]
  (let [suffix  (u/lower-case-en (mt/random-name))
        prod    (str "ws_rerun_prod_" suffix)
        ;; the name of a workspace's database is free, so it can have a dash
        iso     (str "ws-rerun-iso-" suffix)
        details (dissoc (:details (mt/db)) :db :dbname)
        spec    (sql-jdbc.conn/connection-details->spec :mysql (assoc details :db "mysql"))]
    (mt/with-premium-features #{:workspaces :transforms-basic :hosting}
      (try
        (jdbc/execute! spec [(str "CREATE DATABASE " (quoted prod))])
        (jdbc/execute! spec [(str "CREATE DATABASE " (quoted iso))])
        (create-table! spec prod "src" [1 "a"] [2 "b"])
        (mt/with-temp [:model/Database db {:engine :mysql, :details (assoc details details-key prod)}]
          (sync/sync-database! (:id db) {:scan :schema})
          (let [thunk #(f {:spec spec, :prod prod, :iso iso, :db db})]
            (if workspace?
              (workspaces.tu/with-workspace-db! (:id db) iso thunk)
              (thunk))))
        (finally
          (jdbc/execute! spec [(str "DROP DATABASE IF EXISTS " (quoted prod))])
          (jdbc/execute! spec [(str "DROP DATABASE IF EXISTS " (quoted iso))]))))))

(defn- target
  "The target `out` in `db`, with the incremental `strategy`, or none for nil."
  [db strategy]
  (cond-> {:type     (if strategy "table-incremental" "table")
           :database (:id db)
           :schema   nil
           :name     "out"}
    strategy
    (assoc :target-incremental-strategy (cond-> {:type strategy}
                                          (= strategy "merge") (assoc :unique-key [{:name "id"}])))))

(defn- do-with-transform!
  "Call `f` with a function that runs a transform from `src` to `out` with the strategy `strategy`: nil for a `table`
  target, or the type of an incremental one. `indexes` are the indexes requested for the target. The function returns
  `:ok`, or the message of the failure."
  [{:keys [db]} strategy indexes f]
  (let [mp       (lib-be/application-database-metadata-provider (:id db))
        table-id (t2/select-one-pk :model/Table :db_id (:id db) :name "src")
        field-id (t2/select-one-pk :model/Field :table_id table-id :name "id")]
    (mt/with-temp [:model/Transform {transform-id :id}
                   {:name       (mt/random-name)
                    :creator_id (mt/user->id :crowberto)
                    :source     (cond-> {:type  :query
                                         :query (lib/query mp (lib.metadata/table mp table-id))}
                                  strategy
                                  (assoc :source-incremental-strategy {:type                       "checkpoint"
                                                                       :checkpoint-filter-field-id field-id}))
                    :target     (target db strategy)}]
      (doseq [index indexes]
        (t2/insert! :model/TableIndex {:transform_id transform-id, :index_name (:name index), :structured index}))
      (f (fn run! []
           (try
             (transforms.execute/execute! (t2/select-one :model/Transform :id transform-id) {:run-method :manual})
             :ok
             (catch Throwable e
               (ex-message e))))))))

(defn- insert-into-src! [{:keys [spec prod]} & rows]
  (doseq [row rows]
    (jdbc/execute! spec (into [(format "INSERT INTO %s (id, v) VALUES (?, ?)" (quoted prod "src"))] row))))

(deftest table-transform-reruns-in-a-workspace-test
  (mt/test-driver :mysql
    (doseq [details-key [:db :dbname]]
      (testing (format "each run of a table transform replaces the copy, with the details %s" details-key)
        (do-with-databases!
         {:details-key details-key}
         (fn [{:keys [spec prod iso] :as env}]
           (do-with-transform!
            env nil nil
            (fn [run!]
              (is (= :ok (run!)))
              (insert-into-src! env [3 "c"])
              (is (= :ok (run!)) "the second run")
              (is (= {"__out" (once-each [1 "a"] [2 "b"] [3 "c"])} (contents spec iso))
                  "the copy has the rows of the second run, and no temporary table stays")
              (insert-into-src! env [4 "d"])
              (is (= :ok (run!)) "the third run")
              (is (= {"__out" (once-each [1 "a"] [2 "b"] [3 "c"] [4 "d"])} (contents spec iso)))
              (is (= ["src"] (keys (contents spec prod)))
                  "no run makes a table in the production database")))))))))

(deftest incremental-transform-reruns-in-a-workspace-test
  (mt/test-driver :mysql
    (testing "the second run of an append transform adds the new rows to the copy"
      (do-with-databases!
       {}
       (fn [{:keys [spec prod iso] :as env}]
         (do-with-transform!
          env "append" nil
          (fn [run!]
            (is (= :ok (run!)))
            (insert-into-src! env [3 "c"])
            (is (= :ok (run!)) "the second run")
            (is (= {"__out" (once-each [1 "a"] [2 "b"] [3 "c"])} (contents spec iso)))
            (is (= ["src"] (keys (contents spec prod)))))))))
    (testing "the second run of a merge transform replaces the rows of the copy that have the same key"
      (do-with-databases!
       {}
       (fn [{:keys [spec prod iso] :as env}]
         (do-with-transform!
          env "merge" nil
          (fn [run!]
            (is (= :ok (run!)))
            ;; a row of the copy with the key of a new source row
            (jdbc/execute! spec [(format "INSERT INTO %s (id, v) VALUES (3, 'old')" (quoted iso "__out"))])
            (insert-into-src! env [3 "new"])
            (is (= :ok (run!)) "the second run")
            (is (= {"__out" (once-each [1 "a"] [2 "b"] [3 "new"])} (contents spec iso)))
            (is (= ["src"] (keys (contents spec prod)))))))))))

(deftest transform-in-a-workspace-leaves-production-tables-alone-test
  (mt/test-driver :mysql
    (testing "production tables with the name of the target and of its copy are not renamed, dropped or changed"
      (doseq [strategy [nil "append" "merge"]]
        (testing (pr-str strategy)
          (do-with-databases!
           {}
           (fn [{:keys [spec prod iso] :as env}]
             (create-table! spec prod "out" [0 "production"])
             (create-table! spec prod "__out" [1 "production"])
             (do-with-transform!
              env strategy nil
              (fn [run!]
                (is (= :ok (run!)))
                (insert-into-src! env [3 "c"])
                (is (= :ok (run!)) "the second run")
                (is (= {"__out" (once-each [1 "a"] [2 "b"] [3 "c"])} (contents spec iso)))
                (is (= {"out"   (once-each [0 "production"])
                        "__out" (once-each [1 "production"])}
                       (dissoc (contents spec prod) "src"))))))))))))

(deftest failed-run-in-a-workspace-drops-its-temporary-table-test
  (mt/test-driver :mysql
    (testing "a run that fails at the rename keeps the copy of the run before it, and drops the temporary table"
      (do-with-databases!
       {}
       (fn [{:keys [spec iso] :as env}]
         (do-with-transform!
          env nil nil
          (fn [run!]
            (is (= :ok (run!)))
            (insert-into-src! env [3 "c"])
            (mt/with-dynamic-fn-redefs [driver/rename-tables! (fn [& _] (throw (ex-info "rename failed" {})))]
              (is (= "rename failed" (run!))))
            (is (= {"__out" (once-each [1 "a"] [2 "b"])} (contents spec iso))))))))))

(defn- index-tables
  "`[database table]` of each index `index-name` in the databases `db-names`."
  [spec index-name db-names]
  (for [db-name db-names
        {:keys [t]} (jdbc/query spec ["SELECT table_name AS t FROM information_schema.statistics
                                       WHERE table_schema = ? AND index_name = ?" db-name index-name])]
    [db-name t]))

(deftest transform-indexes-are-made-on-the-workspace-copy-test
  (mt/test-driver :mysql
    (testing "the index of a target is made on the copy, not on a production table with the copy's name"
      (do-with-databases!
       {}
       (fn [{:keys [spec prod iso] :as env}]
         (create-table! spec prod "__out" [1 "production"])
         (do-with-transform!
          env nil [{:kind :btree, :name "ws_rerun_idx", :columns [{:name "id"}]}]
          (fn [run!]
            (dotimes [_ 2]
              (is (= :ok (run!)))
              (is (= [[iso "__out"]] (index-tables spec "ws_rerun_idx" [prod iso])))
              (is (= :succeeded (t2/select-one-fn :status :model/TableIndex :index_name "ws_rerun_idx"))
                  "and the run finds it there")))))))))

(deftest planned-target-of-a-workspace-exists-test
  (mt/test-driver :mysql
    (testing "the check that a new transform has no table yet looks for the copy, in the database of the workspace"
      (do-with-databases!
       {}
       (fn [{:keys [spec prod iso db]}]
         (let [exists? #(transforms-base.u/planned-target-table-exists?
                         {:source {:type :query, :query (lib/native-query (lib-be/application-database-metadata-provider (:id db))
                                                                          "SELECT 1")}
                          :target (target db nil)})]
           (create-table! spec prod "__out")
           (is (false? (exists?)))
           (create-table! spec iso "__out")
           (is (true? (exists?)))))))))

(defn- write-python-output!
  "Write `rows` as a run of a Python transform with `target` does with the output of the Python runner, which this does
  not need. An incremental target gets a run after the first one, which writes only the new rows."
  [db-id target & rows]
  (let [db (driver.u/lib-database db-id)]
    (mt/with-temp-file [file "output.jsonl"]
      (spit file (str/join "\n" (map #(json/encode (zipmap [:id :v] %)) rows)))
      (#'transforms-python.base/transfer-file-to-db
       (:engine db) db
       (transforms-base.u/resolve-workspace-target
        {:source                {:type            :python
                                 :body            ""
                                 :source-tables   []
                                 :source-database db-id}
         :full-incremental-run? false
         :target                target})
       {:fields [{:name "id", :base_type "Integer"}
                 {:name "v", :base_type "Text"}]}
       (io/file file)))))

(def ^:private python-strategy->rows
  "The rows after a write of `[1 a] [2 b]` and one of `[2 new] [3 c]`, by the incremental strategy."
  {nil      (once-each [2 "new"] [3 "c"])
   "append" (once-each [1 "a"] [2 "b"] [2 "new"] [3 "c"])
   "merge"  (once-each [1 "a"] [2 "new"] [3 "c"])})

(deftest python-transform-reruns-in-a-workspace-test
  (mt/test-driver :mysql
    (testing "the output of a Python transform goes to the copy at each run"
      (doseq [[strategy expected] python-strategy->rows]
        (testing (pr-str strategy)
          (do-with-databases!
           {}
           (fn [{:keys [spec prod iso db]}]
             (create-table! spec prod "__out" [1 "production"])
             (write-python-output! (:id db) (target db strategy) [1 "a"] [2 "b"])
             (is (= {"__out" (once-each [1 "a"] [2 "b"])} (contents spec iso)))
             (write-python-output! (:id db) (target db strategy) [2 "new"] [3 "c"])
             (is (= {"__out" expected} (contents spec iso)))
             (is (= {"__out" (once-each [1 "production"])} (dissoc (contents spec prod) "src"))))))))))

(deftest python-transform-reruns-without-a-workspace-test
  (mt/test-drivers #{:mysql :postgres}
    (testing "with no workspace, the output of a Python transform goes to the target at each run"
      (doseq [[strategy expected] python-strategy->rows]
        (testing (pr-str strategy)
          (let [schema     (when (= driver/*driver* :postgres) "public")
                table-name (str "ws_rerun_" (u/lower-case-en (mt/random-name)))
                target     (assoc (target (mt/db) strategy) :schema schema, :name table-name)
                spec       (sql-jdbc.conn/db->pooled-connection-spec (driver.u/lib-database (mt/id)))]
            (try
              (write-python-output! (mt/id) target [1 "a"] [2 "b"])
              (write-python-output! (mt/id) target [2 "new"] [3 "c"])
              (is (= expected
                     (frequencies (map (juxt :id :v) (jdbc/query spec [(str "SELECT id, v FROM " table-name)])))))
              (finally
                (driver/drop-table! driver/*driver* (mt/id) (if schema
                                                              (keyword schema table-name)
                                                              (keyword table-name)))))))))))

(deftest transform-reruns-without-a-workspace-test
  (mt/test-driver :mysql
    (testing "with no workspace, the runs write the target in the production database"
      (doseq [strategy [nil "append" "merge"]]
        (testing (pr-str strategy)
          (do-with-databases!
           {:workspace? false}
           (fn [{:keys [spec prod iso] :as env}]
             (do-with-transform!
              env strategy nil
              (fn [run!]
                (is (= :ok (run!)))
                (insert-into-src! env [3 "c"])
                (is (= :ok (run!)) "the second run")
                (insert-into-src! env [4 "d"])
                (is (= :ok (run!)) "the third run")
                (is (= {"out" (once-each [1 "a"] [2 "b"] [3 "c"] [4 "d"])} (dissoc (contents spec prod) "src")))
                (is (= {} (contents spec iso))))))))))))

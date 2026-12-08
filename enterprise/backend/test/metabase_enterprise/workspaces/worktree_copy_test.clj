(ns metabase-enterprise.workspaces.worktree-copy-test
  "The metadata of the tables that a transform run in a remote sync worktree writes into the worktree's own workspace:
  the worktree sees its copy's tables and columns, and no other worktree does."
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [metabase-enterprise.workspaces.core :as ws]
   [metabase-enterprise.workspaces.table-remapping :as ws.table-remapping]
   [metabase.app-db.core :as mdb]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.transforms-base.util :as transforms-base.u]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :test-users))

(defn- exec!
  "Run the SQL `statements` in the H2 warehouse with connection `details`, each on a plain connection of its own, which
  may create the warehouse: the connections of the H2 driver refuse to."
  [details & statements]
  (doseq [statement statements]
    (jdbc/execute! {:classname "org.h2.Driver" :subprotocol "h2" :subname (:db details)}
                   [statement]
                   {:transaction? false})))

(defn- do-with-warehouse!
  "Call `f` with a new Database of an in-memory H2 warehouse in which `statements` ran, and drop the warehouse after."
  [statements f]
  (let [details {:db (str "mem:wtws_copy_" (u/generate-nano-id) ";DB_CLOSE_DELAY=-1")}]
    (apply exec! details statements)
    (try
      (mt/with-temp [:model/Database database {:engine :h2 :details details}]
        (f database))
      (finally
        (exec! details "SHUTDOWN")))))

(defn- own-workspace! [worktree-id database schema]
  (mdb/with-worktree-scope worktree-id
    (ws/set-worktree-workspace! [{:database_id (:id database) :schema schema :details (:details database)}])))

(defn- remap! [worktree-id database schema table-name]
  (mdb/with-worktree-scope worktree-id
    (ws.table-remapping/add-mapping! (:id database)
                                     {:db "" :schema "PUBLIC" :table table-name}
                                     {:db "" :schema schema :table (str "PUBLIC__" table-name)})))

(defn- complete-run!
  "Finish a run, in the worktree with `worktree-id`, of a transform of `database` whose target is `PUBLIC.<table-name>`,
  and return the transform as it is then."
  [worktree-id database table-name]
  (mdb/with-worktree-scope worktree-id
    (let [transform (t2/insert-returning-instance!
                     :model/Transform
                     {:name   (str "copy-" table-name)
                      :source {:type  :query
                               :query (lib/native-query (lib-be/application-database-metadata-provider (:id database))
                                                        "SELECT 1 AS ID")}
                      :target {:type :table :schema "PUBLIC" :name table-name}})]
      (transforms-base.u/complete-execution! transform {:publish-events? false})
      (t2/select-one :model/Transform :id (:id transform)))))

(defn- table-id [database table-name]
  (t2/select-one-pk :model/Table :db_id (:id database) :schema "PUBLIC" :name table-name))

(defn- listed?
  "Whether the worktree with `worktree-id` lists the table `PUBLIC.<table-name>` of `database`."
  [worktree-id database table-name]
  (mdb/with-worktree-scope worktree-id
    (t2/exists? :model/Table :db_id (:id database) :schema "PUBLIC" :name table-name :active true)))

(defn- columns
  "The active columns of the table `PUBLIC.<table-name>` of `database` in the worktree with `worktree-id`, as
  `{name base-type}`."
  [worktree-id database table-name]
  (mdb/with-worktree-scope worktree-id
    (into {} (map (juxt :name :base_type))
          (t2/select :model/Field :table_id (table-id database table-name) :active true))))

(defn- copy-record-counts [worktree-id]
  (mdb/with-all-worktrees-scope
    {:tables (t2/count :model/TableWorkspaceCopy :worktree_id worktree-id)
     :fields (t2/count :model/FieldWorkspaceCopy :worktree_id worktree-id)}))

(deftest copy-metadata-follows-the-worktree-test
  (mt/with-premium-features #{:workspaces :transforms-basic}
    (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
      (do-with-warehouse!
       ["CREATE TABLE PUBLIC.ORDERS (ID INT, TOTAL INT)"
        "CREATE SCHEMA WS_A"
        "CREATE SCHEMA WS_B"
        "CREATE TABLE WS_A.PUBLIC__ORDERS (ID INT, EXTRA VARCHAR(10))"
        "CREATE TABLE WS_A.PUBLIC__NEW_ONE (ID INT)"
        "CREATE TABLE WS_B.PUBLIC__NEW_ONE (ID INT, LABEL VARCHAR(10))"]
       (fn [database]
         (let [b-id (atom nil)]
           (worktree.tu/with-worktree [a-id]
             (worktree.tu/with-worktree [b]
               (reset! b-id b)
               (own-workspace! a-id database "WS_A")
               (own-workspace! b database "WS_B")
               (remap! a-id database "WS_A" "ORDERS")
               (remap! a-id database "WS_A" "NEW_ONE")
               (remap! b database "WS_B" "NEW_ONE")
               (sync/sync-database! (:id database))
               (is (= {"ID" :type/Integer "TOTAL" :type/Integer}
                      (columns mdb/default-worktree-id database "ORDERS")))
               (testing "after a run in a worktree"
                 (complete-run! a-id database "ORDERS")
                 (testing "a column that only the copy has is active in that worktree, and a production column that the copy lacks is not"
                   (is (= {"ID" :type/Integer "EXTRA" :type/Text}
                          (columns a-id database "ORDERS"))))
                 (testing "the default worktree and another worktree see the production columns"
                   (is (= {"ID" :type/Integer "TOTAL" :type/Integer}
                          (columns mdb/default-worktree-id database "ORDERS")))
                   (is (= {"ID" :type/Integer "TOTAL" :type/Integer}
                          (columns b database "ORDERS")))))
               (testing "a table that only the worktree has"
                 (let [transform (complete-run! a-id database "NEW_ONE")]
                   (testing "is listed in that worktree only"
                     (is (listed? a-id database "NEW_ONE"))
                     (is (not (listed? mdb/default-worktree-id database "NEW_ONE")))
                     (is (not (listed? b database "NEW_ONE"))))
                   (testing "is the target table of its transform"
                     (is (= (table-id database "NEW_ONE") (:target_table_id transform))))))
               (testing "two worktrees whose copies have the same new table share one Table row"
                 (complete-run! b database "NEW_ONE")
                 (is (= 1 (t2/count :model/Table :db_id (:id database) :name "NEW_ONE")))
                 (is (= {"ID" :type/Integer} (columns a-id database "NEW_ONE")))
                 (is (= {"ID" :type/Integer "LABEL" :type/Text} (columns b database "NEW_ONE")))
                 (is (= {:tables 2 :fields 3} (copy-record-counts a-id)))
                 (is (= {:tables 1 :fields 2} (copy-record-counts b))))
               (testing "when production gets the table, a sync in the default worktree keeps the ids of its rows"
                 (let [table-id-before (table-id database "NEW_ONE")
                       field-ids-before (mdb/with-default-worktree-scope
                                          (t2/select-fn-set :id :model/Field :table_id table-id-before))]
                   (exec! (:details database) "CREATE TABLE PUBLIC.NEW_ONE (ID INT, LABEL VARCHAR(10))")
                   (sync/sync-database! (:id database))
                   (is (= table-id-before (table-id database "NEW_ONE")))
                   (is (listed? mdb/default-worktree-id database "NEW_ONE"))
                   (is (= field-ids-before (mdb/with-default-worktree-scope
                                             (t2/select-fn-set :id :model/Field :table_id table-id-before))))
                   (is (= {"ID" :type/Integer "LABEL" :type/Text}
                          (columns mdb/default-worktree-id database "NEW_ONE")))))
               (testing "a full sync of the database does not change what a worktree sees"
                 (is (= {"ID" :type/Integer "EXTRA" :type/Text} (columns a-id database "ORDERS")))
                 (is (= {"ID" :type/Integer} (columns a-id database "NEW_ONE")))))
             (testing "deleting a worktree deletes its copy records"
               (is (= {:tables 0 :fields 0} (copy-record-counts @b-id)))
               (is (= {:tables 2 :fields 3} (copy-record-counts a-id)))))))))))

(deftest a-changed-workspace-deletes-the-worktrees-copy-records-test
  (mt/with-premium-features #{:workspaces :transforms-basic}
    (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
      (do-with-warehouse!
       ["CREATE SCHEMA WS_A"
        "CREATE TABLE WS_A.PUBLIC__ORDERS (ID INT, EXTRA VARCHAR(10))"]
       (fn [database]
         (worktree.tu/with-worktree [a-id]
           (let [record! (fn []
                           (own-workspace! a-id database "WS_A")
                           (remap! a-id database "WS_A" "ORDERS")
                           (complete-run! a-id database "ORDERS")
                           (is (= {:tables 1 :fields 2} (copy-record-counts a-id))))]
             (testing "a new output schema deletes the copy records of the database"
               (record!)
               (own-workspace! a-id database "WS_OTHER")
               (is (= {:tables 0 :fields 0} (copy-record-counts a-id))))
             (testing "the same output schema keeps them"
               (record!)
               (own-workspace! a-id database "WS_A")
               (is (= {:tables 1 :fields 2} (copy-record-counts a-id))))
             (testing "a cleared workspace deletes them"
               (mdb/with-worktree-scope a-id
                 (ws/clear-instance-workspace!))
               (is (= {:tables 0 :fields 0} (copy-record-counts a-id)))))))))))

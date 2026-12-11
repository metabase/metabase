(ns metabase-enterprise.workspaces.worktree-metadata-sync-test
  "The copy of a Database's metadata from one Metabase to another, while a remote sync worktree of either has copies of
  its tables in a workspace of its own: the copy takes nothing from a worktree, and a worktree keeps its own columns."
  (:require
   [clojure.test :refer [deftest is testing use-fixtures]]
   [metabase-enterprise.workspaces.worktree-test-util :as ws.worktree.tu]
   [metabase.app-db.core :as mdb]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.transforms-base.util :as transforms-base.u]
   [metabase.warehouse-schema.models.table-workspace-copy :as table-workspace-copy]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :test-users :web-server))

(use-fixtures :each
  (fn [thunk]
    (mt/with-premium-features #{:workspaces :transforms-basic}
      (thunk))))

(defn- copy-metadata!
  "Copy the metadata of the Database `sender` to the Database `receiver`, as the program between two Metabases does,
  with each request in the remote sync worktree with `worktree-id`, and return the number of answers that held
  anything. Both Databases are in one app DB, where they cannot have one name, so the sender gets its own name in the
  request, and the receiver its own in the answer."
  [sender receiver worktree-id]
  (let [post! (fn [route body]
                (mt/user-http-request :crowberto :post 200 (str "warehouse/metadata/" route)
                                      (worktree.tu/worktree-request-options worktree-id) body))]
    (loop [rounds 1, filled 0]
      (let [request                 (post! "request" {:database_id (:id receiver)})
            response                (post! "changes" (assoc request :database (:name sender)))
            {:keys [more progress]} (post! "apply" {:database_id (:id receiver)
                                                    :response    (assoc response :database (:database request))})
            filled                  (cond-> filled (seq (:batches response)) inc)]
        (cond
          (not more)     filled
          (not progress) (throw (ex-info "the copy makes no progress" {:rounds rounds}))
          (> rounds 20)  (throw (ex-info "the copy does not end" {:rounds rounds}))
          :else          (recur (inc rounds) filled))))))

(defn- columns
  "The active columns of the active Tables of `database` in the worktree with `worktree-id`, as
  `{table-name {column-name base-type}}`."
  [worktree-id database]
  (mdb/with-worktree-scope worktree-id
    (into {}
          (map (fn [[table-id table-name]]
                 [table-name (t2/select-fn->fn :name :base_type :model/Field :table_id table-id :active true)]))
          (t2/select-pk->fn :name :model/Table :db_id (:id database) :active true))))

(defn- row-ids
  "The ids of every Table and Field row of `database`, active or not, as `{[table-name] id, [table-name column] id}`."
  [database]
  (into {}
        (mapcat (fn [[table-id table-name]]
                  (into {[table-name] table-id}
                        (map (fn [[column field-id]] [[table-name column] field-id]))
                        (t2/select-fn->fn :name :id :model/Field :table_id table-id))))
        (t2/select-pk->fn :name :model/Table :db_id (:id database))))

(defn- change-warehouse!
  "Run `statements` in the warehouse of `database` and sync it at `timestamp`. A test runs in one transaction, where the
  app DB's time does not move, so the rows get the time here: it is how a sender knows that a Table changed."
  [database timestamp & statements]
  (apply ws.worktree.tu/exec! (:details database) statements)
  (sync/sync-database! (:id database))
  (t2/update! (t2/table-name :model/Field)
              {:table_id [:in (t2/select-pks-vec :model/Table :db_id (:id database))]}
              {:updated_at timestamp}))

(def ^:private output-schema "mb__isolation_ws")

(defn- do-with-sender-and-receiver!
  "Call `f` with a Database of a warehouse with the `statements` that has been synced, a Database of another such
  warehouse that never was, and the id of a worktree, which has a workspace with the output schema
  [[output-schema]] and the `remapped` tables in both."
  [statements remapped f]
  (ws.worktree.tu/do-with-warehouse!
   statements
   (fn [sender]
     (ws.worktree.tu/do-with-warehouse!
      statements
      (fn [receiver]
        (t2/update! :model/Database :id (:id receiver) {:initial_sync_status "incomplete"})
        (worktree.tu/with-worktree [worktree-id]
          (ws.worktree.tu/own-workspaces! worktree-id [sender receiver] output-schema)
          (doseq [database [sender receiver], table-name remapped]
            (ws.worktree.tu/remap! worktree-id database output-schema table-name))
          (sync/sync-database! (:id sender))
          (f sender receiver worktree-id)))))))

(def ^:private statements
  ["CREATE TABLE PUBLIC.ORDERS (ID INT, TOTAL INT)"
   "CREATE SCHEMA \"mb__isolation_ws\""
   ;; the worktree's copies: one of a table with another column, and one of a table that only the worktree has
   "CREATE TABLE \"mb__isolation_ws\".PUBLIC__ORDERS (ID INT, EXTRA VARCHAR(10))"
   "CREATE TABLE \"mb__isolation_ws\".PUBLIC__NEW_ONE (ID INT)"])

(def ^:private production
  {"ORDERS" {"ID" :type/Integer, "TOTAL" :type/Integer}})

(def ^:private copies
  {"ORDERS" {"ID" :type/Integer, "EXTRA" :type/Text}, "NEW_ONE" {"ID" :type/Integer}})

(deftest a-senders-worktree-changes-nothing-that-is-sent-test
  (do-with-sender-and-receiver!
   statements ["ORDERS" "NEW_ONE"]
   (fn [sender receiver worktree-id]
     (copy-metadata! sender receiver mdb/default-worktree-id)
     (is (= production (columns mdb/default-worktree-id receiver)))
     (doseq [table-name ["ORDERS" "NEW_ONE"]]
       (ws.worktree.tu/record-copy! worktree-id sender table-name))
     (mdb/with-worktree-scope worktree-id
       (table-workspace-copy/update-analysis!
        [{:id (get (row-ids sender) ["ORDERS" "ID"]) :fingerprint {:global {:distinct-count 9}}}] nil))
     (is (= copies (columns worktree-id sender)) "premise: the worktree reads its copies")
     (doseq [[where request-worktree-id] {"the default worktree" mdb/default-worktree-id
                                          "the worktree that has the copies" worktree-id}]
       (testing (str "a copy with the requests in " where " finds that nothing differs")
         (is (= 0 (copy-metadata! sender receiver request-worktree-id)))
         (is (= production (columns mdb/default-worktree-id receiver))))))))

(deftest a-receivers-worktree-keeps-its-copies-test
  (do-with-sender-and-receiver!
   statements ["ORDERS" "NEW_ONE"]
   (fn [sender receiver worktree-id]
     (copy-metadata! sender receiver worktree-id)
     (doseq [table-name ["ORDERS" "NEW_ONE"]]
       (ws.worktree.tu/record-copy! worktree-id receiver table-name))
     (let [ids (row-ids receiver)]
       (testing "after runs in the worktree, a copy ends, and changes neither worktree's columns"
         (copy-metadata! sender receiver worktree-id)
         (is (= 0 (copy-metadata! sender receiver worktree-id)) "and the next one finds that nothing differs")
         (is (= production (columns mdb/default-worktree-id receiver)))
         (is (= copies (columns worktree-id receiver))))
       (testing "when the sender gets the column and the table that only the worktree had"
         (change-warehouse! sender #t "2037-01-01T00:00:00Z"
                            "ALTER TABLE PUBLIC.ORDERS ADD COLUMN EXTRA INT"
                            "ALTER TABLE PUBLIC.ORDERS ALTER COLUMN ID BIGINT"
                            "CREATE TABLE PUBLIC.NEW_ONE (ID INT, LABEL INT)")
         (copy-metadata! sender receiver worktree-id)
         (testing "the default worktree has them, with the sender's types"
           (is (= {"ORDERS"  {"ID" :type/BigInteger, "TOTAL" :type/Integer, "EXTRA" :type/Integer}
                   "NEW_ONE" {"ID" :type/Integer, "LABEL" :type/Integer}}
                  (columns mdb/default-worktree-id receiver))))
         (testing "the worktree keeps the columns of its copies"
           (is (= copies (columns worktree-id receiver))))
         (testing "the rows that the worktree's runs made keep their ids"
           (is (= ids (select-keys (row-ids receiver) (keys ids))))))
       (testing "when the sender loses a column and a table that the worktree has copies of"
         (change-warehouse! sender #t "2038-01-01T00:00:00Z"
                            "ALTER TABLE PUBLIC.ORDERS ALTER COLUMN ID INT"
                            "ALTER TABLE PUBLIC.ORDERS DROP COLUMN EXTRA"
                            "DROP TABLE PUBLIC.NEW_ONE")
         (copy-metadata! sender receiver worktree-id)
         (is (= production (columns mdb/default-worktree-id receiver)))
         (is (= copies (columns worktree-id receiver)) "the worktree keeps them"))))))

(defn- transform-marks
  "What the row of the table `table-name` of `database` says of being the output of a transform."
  [database table-name]
  (into {} (t2/select-one [:model/Table :active :data_authority :data_source :is_writable]
                          :db_id (:id database) :name table-name)))

(deftest a-real-table-is-no-transform-output-because-a-worktree-had-one-of-its-name-test
  (do-with-sender-and-receiver!
   statements ["NEW_ONE"]
   (fn [sender receiver worktree-id]
     (let [ordinary {:active true, :data_authority :unconfigured, :data_source nil, :is_writable true}]
       (copy-metadata! sender receiver mdb/default-worktree-id)
       (doseq [database [sender receiver]]
         (ws.worktree.tu/record-copy! worktree-id database "NEW_ONE")
         (ws.worktree.tu/exec! (:details database) "CREATE TABLE PUBLIC.NEW_ONE (ID INT)"))
       (testing "once a sync finds the table"
         (change-warehouse! sender #t "2037-01-01T00:00:00Z")
         (is (= ordinary (transform-marks sender "NEW_ONE"))))
       (testing "once a copy of the metadata brings the table"
         (copy-metadata! sender receiver mdb/default-worktree-id)
         ;; the H2 driver does not list the privileges of every table, so only the receiver's own sync sets `is_writable`
         (is (= (dissoc ordinary :is_writable) (dissoc (transform-marks receiver "NEW_ONE") :is_writable)))
         (sync/sync-database! (:id receiver))
         (is (= ordinary (transform-marks receiver "NEW_ONE"))))))))

(deftest a-transform-of-the-default-worktree-marks-a-table-that-a-worktree-had-first-test
  (do-with-sender-and-receiver!
   statements ["NEW_ONE"]
   (fn [database _receiver worktree-id]
     (ws.worktree.tu/record-copy! worktree-id database "NEW_ONE")
     (ws.worktree.tu/exec! (:details database) "CREATE TABLE PUBLIC.NEW_ONE (ID INT)")
     (transforms-base.u/activate-table-and-mark-computed!
      (lib.metadata/database (lib-be/application-database-metadata-provider (:id database)))
      {:type :table, :schema "PUBLIC", :name "NEW_ONE"})
     (is (= {:active true, :data_authority :computed, :data_source :metabase-transform, :is_writable false}
            (transform-marks database "NEW_ONE"))))))

(deftest a-receiver-reads-its-own-values-with-the-default-worktrees-login-test
  (testing "an answer applied in a worktree whose own login does not work"
    (do-with-sender-and-receiver!
     statements []
     (fn [sender receiver worktree-id]
       (let [details {:db (str "mem:wtws_" (mt/random-name) ";DB_CLOSE_DELAY=-1")}]
         (ws.worktree.tu/exec! details (format "CREATE SCHEMA \"%s\"" output-schema))
         (ws.worktree.tu/own-workspaces! worktree-id [(assoc receiver :details details)] output-schema)
         (ws.worktree.tu/exec! details "SHUTDOWN"))
       (copy-metadata! sender receiver worktree-id)
       (is (= production (columns mdb/default-worktree-id receiver)))
       (is (= "PUBLIC" (t2/select-one-fn :default_schema :model/Database :id (:id receiver))))))))

(deftest user-settings-stay-in-their-worktree-test
  (do-with-sender-and-receiver!
   statements []
   (fn [sender receiver worktree-id]
     (copy-metadata! sender receiver mdb/default-worktree-id)
     (let [total-id       (fn [database] (get (row-ids database) ["ORDERS" "TOTAL"]))
           display-name   (fn [id database]
                            (mdb/with-worktree-scope id
                              (t2/select-one-fn :display_name :model/Field :id (total-id database))))
           rename!        (fn [id database display-name]
                            (mt/user-http-request :crowberto :put 200 (str "field/" (total-id database))
                                                  (worktree.tu/worktree-request-options id)
                                                  {:display_name display-name}))]
       (rename! worktree-id sender "Sender's worktree")
       (rename! worktree-id receiver "Receiver's worktree")
       (testing "a name that a user gave a column in a worktree of the sender is not sent"
         (copy-metadata! sender receiver worktree-id)
         (is (= "Total" (display-name mdb/default-worktree-id receiver))))
       (testing "a name from the sender's default worktree does not replace one of the receiver's worktree"
         (rename! mdb/default-worktree-id sender "Sender")
         (copy-metadata! sender receiver worktree-id)
         (is (= "Sender" (display-name mdb/default-worktree-id receiver)))
         (is (= "Receiver's worktree" (display-name worktree-id receiver))))))))

(ns metabase-enterprise.metabot.doctor.tools.question-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.metabot.doctor.tools.question :as doctor.question]
   [metabase-enterprise.workspaces.worktree-test-util :as ws.worktree.tu]
   [metabase.app-db.core :as mdb]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.metabot.tools.core :as tools.core]
   [metabase.metabot.tools.error :as tools.error]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- run-tool [question-id]
  (mt/with-current-user (mt/user->id :crowberto)
    (:output (tools.core/handle doctor.question/question-status-tool {:question_id question-id} nil))))

(defn- venues-query []
  (let [mp (mt/metadata-provider)]
    (lib/query mp (lib.metadata/table mp (mt/id :venues)))))

(defn- run [card-id started-at error]
  (cond-> {:card_id card-id :context :question :started_at started-at}
    error (assoc :error error)))

(deftest question-status-test
  (let [now (t/offset-date-time)]
    (mt/with-temp [:model/Card           {card-id :id} {:name "Stripe invoices" :dataset_query (venues-query)}
                   :model/QueryExecution _ (run card-id (t/minus now (t/days 2)) nil)
                   :model/QueryExecution _ (run card-id (t/minus now (t/hours 2))
                                                "ERROR: relation \"stripe_data.invoice\" does not exist\n  Position: 15")
                   :model/QueryExecution _ (run card-id (t/minus now (t/hours 1)) "the newest error")
                   :model/TaskHistory    _ {:db_id (mt/id) :task "sync" :status :success
                                            :started_at (t/minus now (t/days 1)) :ended_at (t/minus now (t/days 1))}]
      (let [out   (run-tool card-id)
            lines (str/split-lines out)]
        (testing "the question, its kind and its database"
          (is (= (str "Question: Stripe invoices (id " card-id "), a saved question, built in the query builder")
                 (first lines)))
          (is (= (str "Database: " (:name (mt/db)) " (id " (mt/id) ")") (second lines))))
        (testing "the source table is active in Metabase, and a join can read other tables"
          (is (= (str "Source table: PUBLIC.VENUES (id " (mt/id :venues) "), active in Metabase: the newest "
                      "sync found it in the database. A join can read other tables. Read the question with "
                      "read_resource to see them.")
                 (nth lines 2))))
        (testing "when the newest sync of the database ended"
          (is (re-find #"^Newest successful sync of the database ended: \d{4}-" (nth lines 3))))
        (testing "the runs, newest first, with the error of each failed run on one line"
          (let [newest (str/index-of out "failed: the newest error")
                older  (str/index-of out "failed: ERROR: relation \"stripe_data.invoice\" does not exist Position: 15")
                ok     (str/index-of out ", context question: succeeded")]
            (is (every? some? [newest older ok]))
            (is (< newest older ok))))
        (testing "when the newest successful run started"
          (is (some #(re-find #"^Newest successful run started: \d{4}-" %) lines)))))))

(deftest question-status-run-on-another-database-test
  (mt/with-temp [:model/Database {other-id :id} {:engine :h2 :details {:db "mem:doctor-other"}}]
    (let [status-of   (fn [other-run]
                        (mt/with-temp [:model/Card           {card-id :id} {:name "Question" :dataset_query (venues-query)}
                                       :model/QueryExecution _ (merge (run card-id (t/offset-date-time) "no relation")
                                                                      other-run)
                                       :model/QueryExecution _ (assoc (run card-id
                                                                           (t/minus (t/offset-date-time) (t/hours 1))
                                                                           nil)
                                                                      :database_id (mt/id))]
                          (run-tool card-id)))
          routed-note "ran on a destination database of database routing"
          other-note  "for example because the question was moved to another database"
          sync-note   "Call database_status with the id of the other database"]
      (testing "a run that database routing sent to a destination database says so"
        (let [out (status-of {:database_id other-id :is_db_routed true})]
          (is (str/includes? out (str ", routed to database id " other-id ": failed: no relation")))
          (is (str/includes? out routed-note))
          (is (str/includes? out sync-note))
          (is (not (str/includes? out other-note)))
          (testing "and a run on the question's database names no database"
            (is (re-find #"(?m)^- [^\n]*, context question: succeeded$" out)))))
      (testing "a run on another database that was not routed names the database, with no word of routing"
        (doseq [routed? [false nil]]
          (let [out (status-of {:database_id other-id :is_db_routed routed?})]
            (is (str/includes? out (str ", on database id " other-id ": failed: no relation")))
            (is (str/includes? out other-note))
            (is (str/includes? out sync-note))
            (is (not (str/includes? out "rout"))))))
      (testing "with every run on the question's database, there is no note"
        (let [out (status-of {:database_id (mt/id)})]
          (doseq [note [routed-note other-note sync-note]]
            (is (not (str/includes? out note)))))))))

(deftest question-status-no-runs-test
  (mt/with-temp [:model/Card {card-id :id} {:name "Never run" :dataset_query (venues-query)}]
    (let [out (run-tool card-id)]
      (is (str/includes? out "\n- none stored\n"))
      (is (str/includes? out "Newest successful run started: none stored")))))

(deftest question-status-table-test
  (testing "a table that a sync did not find is not active in Metabase"
    (mt/with-temp [:model/Table {table-id :id} {:db_id (mt/id) :schema "stripe_data" :name "invoice" :active true}
                   :model/Card  {card-id :id}  {:name          "Stripe invoices"
                                                :dataset_query (let [mp (lib-be/application-database-metadata-provider
                                                                         (mt/id))]
                                                                 (lib/query mp (lib.metadata/table mp table-id)))}]
      (t2/update! :model/Table :id table-id {:active false})
      (is (str/includes? (run-tool card-id)
                         (str "Source table: stripe_data.invoice (id " table-id "), not active in Metabase: "
                              "the newest sync did not find it in the database.")))))
  (testing "a SQL question does not record its table"
    (mt/with-temp [:model/Card {card-id :id} {:name "SQL" :dataset_query (mt/native-query {:query "SELECT 1"})}]
      (let [out (run-tool card-id)]
        (is (str/includes? out ", a saved question, written in SQL"))
        (is (str/includes? out "Source table: not recorded for a SQL question.")))))
  (testing "a model in the trash"
    (mt/with-temp [:model/Card {card-id :id} {:name "Old model" :type :model :archived true
                                              :dataset_query (venues-query)}]
      (is (str/starts-with? (run-tool card-id)
                            (str "Question: Old model (id " card-id "), a model, built in the query builder, "
                                 "in the trash"))))))

(deftest question-status-of-a-copied-table-test
  (testing "in a remote sync worktree that has a copy of the table, the tool names the copy, and what the sync found"
    (doseq [[production-ddl found] {nil                                "not active in Metabase: the newest sync did not"
                                    "CREATE TABLE PUBLIC.T (ID INT)" "active in Metabase: the newest sync found it"}]
      (ws.worktree.tu/do-with-warehouse!
       (remove nil? [production-ddl "CREATE SCHEMA WS_A" "CREATE TABLE WS_A.PUBLIC__T (ID INT)"])
       (fn [{db-id :id, :as database}]
         (sync/sync-database! db-id)
         (worktree.tu/with-worktree [worktree-id]
           (ws.worktree.tu/own-workspace! worktree-id database "WS_A")
           (ws.worktree.tu/remap! worktree-id database "WS_A" "T")
           (ws.worktree.tu/record-copy! worktree-id database "T")
           (let [table-id (t2/select-one-pk :model/Table :db_id db-id :name "T")
                 copy     "This worktree reads its own copy of the table"
                 out      (fn [worktree-id]
                            (mdb/with-worktree-scope worktree-id
                              (mt/with-temp [:model/Card {card-id :id}
                                             {:dataset_query (let [mp (lib-be/application-database-metadata-provider
                                                                       db-id)]
                                                               (lib/query mp (lib.metadata/table mp table-id)))}]
                                (run-tool card-id))))]
             (is (str/includes? (out mdb/default-worktree-id) (str ", " found)))
             (is (not (str/includes? (out mdb/default-worktree-id) copy)))
             (is (str/includes? (out worktree-id) (str ", " found)))
             (is (str/includes? (out worktree-id) copy)))))))))

(deftest question-status-unknown-question-test
  (testing "a missing question is the declared not-found tool error"
    (is (=? {:class :recoverable
             :code  :metabase.metabot.tools.recoverable.common/not-found
             :data  {:kind :question :id Integer/MAX_VALUE}}
            (tools.error/classify
             (is (thrown? clojure.lang.ExceptionInfo (run-tool Integer/MAX_VALUE))))))))

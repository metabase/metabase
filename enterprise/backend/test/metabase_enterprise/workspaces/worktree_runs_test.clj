(ns metabase-enterprise.workspaces.worktree-runs-test
  "What follows a transform run in a remote sync worktree with a workspace of its own: its cached results, its
  checkpoint, its place in search, and the app-DB statements that worktrees cost."
  (:require
   [clojure.core.async :as a]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [metabase-enterprise.remote-sync.models.remote-sync-worktree :as remote-sync-worktree]
   [metabase-enterprise.transforms-python.execute :as transforms-python.execute]
   [metabase-enterprise.workspaces.core :as ws]
   [metabase-enterprise.workspaces.models.table-remapping :as table-remapping]
   [metabase-enterprise.workspaces.worktree-test-util :as ws.worktree.tu]
   [metabase.app-db.core :as mdb]
   [metabase.driver.connection :as driver.conn]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.parameters.field-values :as params.field-values]
   [metabase.query-processor.middleware.cache-test :as cache-test]
   [metabase.query-processor.test :as qp]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.search.test-util :as search.tu]
   [metabase.sync.core :as sync]
   [metabase.task.core :as task]
   [metabase.task.test-util :as task.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.transforms-base.interface :as transforms-base.i]
   [metabase.transforms-base.util :as transforms-base.u]
   [metabase.transforms.canceling :as canceling]
   [metabase.transforms.timeout]
   [metabase.util :as u]
   [metabase.workspaces.core :as workspaces]
   [toucan2.core :as t2])
  (:import
   (java.time OffsetDateTime)
   (java.util.concurrent ScheduledExecutorService)
   (metabase.transforms.canceling CancelOldTransformRuns)
   (metabase.transforms.timeout TimeoutTransforms)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :test-users :web-server))

(defn- do-with-copied-orders!
  "Call `f` with a Database whose ORDERS has the ids 1 to 5, the id of a worktree whose copy has 1 to 9, and the id of
  the Table."
  [f]
  (mt/with-premium-features #{:workspaces :transforms-basic :transforms-python}
    (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
      (ws.worktree.tu/do-with-warehouse!
       ["CREATE TABLE PUBLIC.ORDERS AS SELECT X AS ID FROM SYSTEM_RANGE(1, 5)"
        "CREATE SCHEMA WS_A"
        "CREATE TABLE WS_A.PUBLIC__ORDERS AS SELECT X AS ID FROM SYSTEM_RANGE(1, 9)"]
       (fn [database]
         (worktree.tu/with-worktree [worktree-id]
           (ws.worktree.tu/own-workspace! worktree-id database "WS_A")
           (ws.worktree.tu/remap! worktree-id database "WS_A" "ORDERS")
           (sync/sync-database! (:id database))
           (ws.worktree.tu/record-copy! worktree-id database "ORDERS")
           (f database worktree-id (t2/select-one-pk :model/Table :db_id (:id database) :name "ORDERS"))))))))

;;; ------------------------------------------------ Cached results ------------------------------------------------

(deftest cached-results-of-a-copy-test
  (do-with-copied-orders!
   (fn [database worktree-id _table-id]
     (cache-test/with-mock-cache! [save-chan]
       (let [run-query (fn [worktree-id]
                         (mdb/with-worktree-scope worktree-id
                           (#'cache-test/run-query :database (:id database))))]
         (doseq [id [mdb/default-worktree-id worktree-id]]
           (is (= :not-cached (run-query id)))
           (mt/wait-for-result save-chan)
           (is (= :cached (run-query id))))
         (ws.worktree.tu/record-copy! worktree-id database "ORDERS")
         (testing "a result cached before another run in the worktree is not served there"
           (is (= :not-cached (run-query worktree-id)))
           (mt/wait-for-result save-chan)
           (is (= :cached (run-query worktree-id))))
         (testing "the run leaves the cached results of the default worktree"
           (is (= :cached (run-query mdb/default-worktree-id)))))))))

;;; ------------------------------------------------- Checkpoints --------------------------------------------------

(defn- insert-incremental-transform!
  "Insert, in the worktree with `worktree-id`, an incremental transform that reads the Table with `table-id` by its ID."
  [worktree-id database table-id]
  (mdb/with-worktree-scope worktree-id
    (let [mp       (lib-be/application-database-metadata-provider (:id database))
          field-id (t2/select-one-pk :model/Field :table_id table-id :name "ID")]
      (t2/insert-returning-instance!
       :model/Transform
       {:name   (str "incremental-" (u/generate-nano-id))
        :source {:type                        :query
                 :query                       (lib/query mp (lib.metadata/table mp table-id))
                 :source-incremental-strategy {:type                       "checkpoint"
                                               :checkpoint-filter-field-id field-id}}
        :target {:type                        "table-incremental"
                 :schema                      "PUBLIC"
                 :name                        "TOTALS"
                 :target-incremental-strategy {:type "append"}}}))))

(defn- checkpoint [worktree-id transform]
  (mdb/with-worktree-scope worktree-id
    (t2/select-one-fn :last_checkpoint_value :model/Transform :id (:id transform))))

(defn- read-source!
  "What a run of `transform` does with its checkpoint: returns the `[lo hi]` of the range it reads, and stores `hi`."
  [worktree-id transform]
  (mdb/with-worktree-scope worktree-id
    (let [params (transforms-base.u/get-source-range-params (t2/select-one :model/Transform :id (:id transform)))]
      (transforms-base.u/save-watermark! (:id transform) params)
      (mapv #(some-> params % :value long) [:lo :hi]))))

(deftest checkpoints-follow-the-worktree-test
  (do-with-copied-orders!
   (fn [database worktree-id table-id]
     (let [default-transform  (insert-incremental-transform! mdb/default-worktree-id database table-id)
           worktree-transform (insert-incremental-transform! worktree-id database table-id)]
       (mt/with-model-cleanup [:model/Transform]
         (testing "the range of a run in the worktree comes from its copy of the source"
           (is (= [nil 9] (read-source! worktree-id worktree-transform)))
           (is (nil? (checkpoint mdb/default-worktree-id default-transform))))
         (testing "the default worktree reads its own source from its own checkpoint"
           (is (= [nil 5] (read-source! mdb/default-worktree-id default-transform)))
           (is (= "9" (checkpoint worktree-id worktree-transform))))
         (testing "the next run in the worktree starts at its own checkpoint"
           (is (= [9 9] (read-source! worktree-id worktree-transform)))))))))

(deftest a-changed-workspace-forgets-the-checkpoints-test
  (testing "the next run in a new schema has no copy to append to, so it must read its whole source again"
    (doseq [[change leave-schema!] {"another schema"
                                    (fn [database worktree-id]
                                      (ws.worktree.tu/exec! (:details database) "CREATE SCHEMA WS_B")
                                      (ws.worktree.tu/own-workspace! worktree-id database "WS_B"))
                                    "the workspace is deleted"
                                    (fn [_database worktree-id]
                                      (mdb/with-worktree-scope worktree-id
                                        (ws/clear-current-workspace!)))}]
      (testing change
        (do-with-copied-orders!
         (fn [database worktree-id table-id]
           (let [default-transform  (insert-incremental-transform! mdb/default-worktree-id database table-id)
                 worktree-transform (insert-incremental-transform! worktree-id database table-id)]
             (mt/with-model-cleanup [:model/Transform]
               (read-source! mdb/default-worktree-id default-transform)
               (read-source! worktree-id worktree-transform)
               (testing "the same schema again keeps the checkpoint"
                 (ws.worktree.tu/own-workspace! worktree-id database "WS_A")
                 (is (= "9" (checkpoint worktree-id worktree-transform))))
               (leave-schema! database worktree-id)
               (is (nil? (checkpoint worktree-id worktree-transform)))
               (is (= "5" (checkpoint mdb/default-worktree-id default-transform)))))))))))

(deftest a-change-for-one-database-keeps-the-checkpoints-of-another-test
  (do-with-copied-orders!
   (fn [database worktree-id table-id]
     (ws.worktree.tu/do-with-warehouse!
      ["CREATE SCHEMA WS_X" "CREATE SCHEMA WS_Y"]
      (fn [other]
        (let [own!      (fn [schema-of-other]
                          (mdb/with-worktree-scope worktree-id
                            (ws/set-worktree-workspace!
                             [{:database_id (:id database) :schema "WS_A" :details (:details database)}
                              {:database_id (:id other) :schema schema-of-other :details (:details other)}])))
              transform (insert-incremental-transform! worktree-id database table-id)]
          (own! "WS_X")
          (read-source! worktree-id transform)
          (own! "WS_Y")
          (is (= "9" (checkpoint worktree-id transform)))))))))

;;; --------------------------------------------- Cancels and time limits ------------------------------------------

(defn- do-with-transform-run!
  "Call `f` with the id of a Transform that reads `database` and the id of an active run of it, in the worktree with
  `worktree-id`. `run` has the columns of the run that differ from the defaults."
  [worktree-id database run f]
  (mdb/with-worktree-scope worktree-id
    (let [mp (lib-be/application-database-metadata-provider (:id database))]
      (mt/with-temp [:model/Transform    {transform-id :id} {:source {:type  :query
                                                                      :query (lib/native-query mp "SELECT 1 AS ID")}
                                                             :target {:type :table :schema "PUBLIC" :name "TOTALS"}}
                     :model/TransformRun {run-id :id}       (merge {:transform_id transform-id
                                                                    :status       :started
                                                                    :is_active    true
                                                                    :run_method   :manual}
                                                                   run)]
        (f transform-id run-id)))))

(defn- run-status [worktree-id run-id]
  (mdb/with-worktree-scope worktree-id
    (t2/select-one-fn :status :model/TransformRun :id run-id)))

(defn- check-for-cancels!
  "Do once, on this thread, what the background task that looks for requests to cancel a run does every 20 seconds."
  []
  (with-redefs [canceling/scheduler (reify ScheduledExecutorService
                                      (scheduleAtFixedRate [_ check _initial-delay _period _unit]
                                        (.run check)
                                        nil))]
    (mdb/with-default-worktree-scope
      (task/init! ::canceling/CancelRuns))))

(deftest a-request-to-cancel-reaches-the-run-test
  (do-with-copied-orders!
   (fn [database own-id _table-id]
     (doseq [[place worktree-id options] [["the default worktree" mdb/default-worktree-id []]
                                          ["another worktree" own-id [(worktree.tu/worktree-request-options own-id)]]]]
       (testing (str "a run in " place)
         (do-with-transform-run!
          worktree-id database {}
          (fn [transform-id run-id]
            (let [cancel-chan (a/promise-chan)]
              (canceling/chan-start-run! run-id cancel-chan)
              (try
                (mdb/with-default-worktree-scope
                  (apply mt/user-http-request :crowberto :post 204 (format "transform/%d/cancel" transform-id) options))
                (is (= :canceling (run-status worktree-id run-id))
                    "premise: the request is recorded")
                (check-for-cancels!)
                (is (= :cancel! (a/poll! cancel-chan)))
                (is (= :canceled (run-status worktree-id run-id)))
                (finally
                  (canceling/chan-end-run! run-id)))))))))))

(deftest lost-runs-are-ended-test
  (do-with-copied-orders!
   (fn [database own-id _table-id]
     (doseq [[place worktree-id] {"the default worktree" mdb/default-worktree-id, "another worktree" own-id}]
       (testing (str "a run in " place)
         (testing "whose cancel was requested more than two minutes ago is canceled"
           (do-with-transform-run!
            worktree-id database {:status :canceling}
            (fn [_transform-id run-id]
              (t2/insert! :model/TransformRunCancelation {:run_id run-id
                                                          :time   (.minusMinutes (OffsetDateTime/now) 5)})
              (task.tu/execute-job! (CancelOldTransformRuns.))
              (is (= :canceled (run-status worktree-id run-id))))))
         (testing "that began before the time limit of a run is timed out"
           (do-with-transform-run!
            worktree-id database {:start_time (.minusDays (OffsetDateTime/now) 2)}
            (fn [_transform-id run-id]
              (task.tu/execute-job! (TimeoutTransforms.))
              (is (= :timeout (run-status worktree-id run-id)))))))))))

;;; ------------------------------------------------- Python runs --------------------------------------------------

(deftest a-python-run-records-its-copy-test
  (do-with-copied-orders!
   (fn [database worktree-id _table-id]
     (ws.worktree.tu/remap! worktree-id database "WS_A" "FRAMES")
     (let [names-of-fields (fn [worktree-id]
                             (mdb/with-worktree-scope worktree-id
                               (when-let [table-id (t2/select-one-pk :model/Table
                                                                     :db_id (:id database) :name "FRAMES" :active true)]
                                 (t2/select-fn-set :name :model/Field :table_id table-id :active true))))]
       ;; only the Python runner is replaced: it writes the copy
       (with-redefs [transforms-base.i/execute-base!
                     (fn [& _]
                       (ws.worktree.tu/exec! (:details database) "CREATE TABLE WS_A.PUBLIC__FRAMES (NAME VARCHAR(10), AGE INT)")
                       {:status :succeeded})]
         (mdb/with-worktree-scope worktree-id
           (let [transform (t2/insert-returning-instance!
                            :model/Transform
                            {:name   (str "python-" (u/generate-nano-id))
                             :source {:type :python :source-tables [] :source-database (:id database) :body "pass"}
                             :target {:type :table :database (:id database) :schema "PUBLIC" :name "FRAMES"}})]
             (driver.conn/with-transform-run
               (transforms-python.execute/execute-python-transform! transform {:run-method :manual})))))
       (is (= #{"NAME" "AGE"} (names-of-fields worktree-id)))
       (is (nil? (names-of-fields mdb/default-worktree-id)))))))

;;; --------------------------------------------------- Search -----------------------------------------------------

;; the search index is made outside the transaction of the temporary rows, since making a table commits one
(deftest ^:synchronized search-finds-a-table-of-the-worktree-test
  (search.tu/with-appdb-search-and-legacy-search
    (do-with-copied-orders!
     (fn [database worktree-id _table-id]
       (let [table-name (str "ONLY_" (u/upper-case-en (mt/random-name)))
             found      (fn [& args]
                          (->> (apply mt/user-http-request :crowberto :get 200 "search"
                                      (concat args [:q table-name :models "table"]))
                               :data
                               (into #{} (map :table_name))))]
         (ws.worktree.tu/exec! (:details database)
                               (format "CREATE TABLE WS_A.\"PUBLIC__%s\" (ID INT)" table-name))
         (ws.worktree.tu/remap! worktree-id database "WS_A" table-name)
         (ws.worktree.tu/record-copy! worktree-id database table-name)
         (testing "search in the worktree finds a table that only its copy has"
           (is (= #{table-name} (found (worktree.tu/worktree-request-options worktree-id)))))
         (testing "search in the default worktree does not"
           (is (= #{} (found)))))))))

;;; --------------------------------------------- What worktrees cost ----------------------------------------------

(defn- query-statements!
  "The number of app-DB statements that a request for a query of the Table with `table-id` runs in the worktree with
  `worktree-id`. A request is in no transaction, and in one the caches of the workspace and of the Databases with
  remappings do not work, so this hides the test's own."
  [worktree-id database table-id]
  (try
    (mt/with-dynamic-fn-redefs [mdb/in-transaction? (constantly false)]
      (mt/with-current-user (mt/user->id :crowberto)
        (mdb/with-worktree-scope worktree-id
          (ws.worktree.tu/statement-count
           #(workspaces/with-workspace-cache
              (let [mp (lib-be/application-database-metadata-provider (:id database))]
                (qp/process-query (lib/query mp (lib.metadata/table mp table-id)))))))))
    (finally
      ;; it read the rows of the test's transaction
      (table-remapping/invalidate-database-ids!))))

(deftest statements-of-a-query-in-a-worktree-test
  (do-with-copied-orders!
   (fn [database worktree-id table-id]
     (worktree.tu/with-worktree [reader-id]
       (let [in-default (query-statements! mdb/default-worktree-id database table-id)
             in-copies  (query-statements! worktree-id database table-id)]
         (testing "a worktree without a workspace adds the one read that finds none"
           (is (= (inc in-default) (query-statements! reader-id database table-id))))
         (testing "a workspace adds its own read, and before and after compilation two reads of its remappings"
           (is (= (+ in-default 5) in-copies)))
         (testing "the number does not grow with the copies of the worktree"
           (dotimes [i 5]
             (let [table-name (str "MORE_" i)]
               (ws.worktree.tu/exec! (:details database) (format "CREATE TABLE WS_A.PUBLIC__%s (ID INT)" table-name))
               (ws.worktree.tu/remap! worktree-id database "WS_A" table-name)
               (ws.worktree.tu/record-copy! worktree-id database table-name)))
           (is (= in-copies (query-statements! worktree-id database table-id)))))))))

(deftest statements-of-list-values-in-a-worktree-test
  (testing "reading the list values of a copy runs as many statements for four Fields as for one"
    (mt/with-premium-features #{:workspaces}
      (ws.worktree.tu/do-with-warehouse!
       ["CREATE TABLE PUBLIC.ITEMS (A VARCHAR(5), B VARCHAR(5), C VARCHAR(5), D VARCHAR(5))"
        "INSERT INTO PUBLIC.ITEMS VALUES ('p', 'p', 'p', 'p')"
        "CREATE SCHEMA WS_A"
        "CREATE TABLE WS_A.PUBLIC__ITEMS AS SELECT * FROM PUBLIC.ITEMS"]
       (fn [database]
         (worktree.tu/with-worktree [worktree-id]
           (ws.worktree.tu/own-workspace! worktree-id database "WS_A")
           (ws.worktree.tu/remap! worktree-id database "WS_A" "ITEMS")
           (sync/sync-database! (:id database))
           (ws.worktree.tu/record-copy! worktree-id database "ITEMS")
           (mt/with-current-user (mt/user->id :crowberto)
             (mdb/with-worktree-scope worktree-id
               (let [table-id   (t2/select-one-pk :model/Table :db_id (:id database) :name "ITEMS")
                     fields     (t2/select :model/Field :table_id table-id {:order-by [:id]})
                     id->values params.field-values/get-or-create-field-values-by-field-id!
                     statements (fn [fields] (ws.worktree.tu/statement-count #(id->values fields)))]
                 (is (= (repeat 4 ["p"]) (map :values (vals (id->values fields))))
                     "premise: each Field has list values")
                 (is (= (statements (take 1 fields)) (statements fields))))))))))))

(deftest statements-of-creating-a-worktree-do-not-grow-with-the-metadata-test
  (testing "creating and deleting a worktree runs as many statements, whatever the number of Tables and Fields"
    (let [statements (fn []
                       (t2/with-call-count [call-count]
                         (let [{:keys [id]} (remote-sync-worktree/create-remote-sync-worktree!
                                             {:branch (str "cost-" (u/generate-nano-id))})]
                           (remote-sync-worktree/delete-remote-sync-worktrees! [id]))
                         (call-count)))
          _          (statements)
          before     (statements)]
      (mt/with-temp [:model/Database {database-id :id} {}]
        (doseq [table-id (t2/insert-returning-pks! :model/Table (for [i (range 10)]
                                                                  {:db_id database-id :name (str "T" i) :active true}))]
          (t2/insert! :model/Field (for [i (range 5)]
                                     {:table_id table-id :name (str "F" i) :base_type :type/Integer
                                      :database_type "INT"})))
        (is (= before (statements)))))))

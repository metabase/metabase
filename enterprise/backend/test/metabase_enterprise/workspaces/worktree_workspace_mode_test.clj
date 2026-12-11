(ns metabase-enterprise.workspaces.worktree-workspace-mode-test
  "Workspace mode follows the remote sync worktree: a worktree that owns a workspace is in workspace mode, and each
  feature that a workspace refuses is refused there, while the default worktree and a worktree with no workspace of
  its own are not in workspace mode."
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [clojure.walk :as walk]
   [metabase-enterprise.data-testing.runner :as data-testing.runner]
   [metabase-enterprise.workspaces.core :as ws]
   [metabase-enterprise.workspaces.remapping.core :as ws.remapping]
   [metabase-enterprise.workspaces.transform-hooks :as ws.transform-hooks]
   [metabase.app-db.core :as mdb]
   [metabase.driver.sync :as driver.s]
   [metabase.driver.util :as driver.u]
   [metabase.model-persistence.task.persist-refresh :as task.persist-refresh]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.upload.core :as upload]
   [toucan2.core :as t2])
  (:import
   (clojure.lang ExceptionInfo)
   (java.io File)
   (org.quartz JobDataMap JobExecutionContext)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :test-users :web-server))

(defn- guest-details
  "Details that connect to the test Database, an H2 one, as its user GUEST."
  []
  (update (:details (mt/db)) :db #(str (str/replace % #"(?i);(USER|PASSWORD)=[^;]*" "") ";USER=GUEST;PASSWORD=guest")))

(defn- do-with-worktrees!
  "Call `f` with the id of a worktree that owns a workspace for the test Database and the id of a worktree that has
  none, and delete both after."
  [f]
  (mt/with-premium-features #{:workspaces :cache-granular-controls :database-routing :table-data-editing}
    (worktree.tu/with-worktree [owner-id]
      (worktree.tu/with-worktree [other-id]
        (mdb/with-worktree-scope owner-id
          (ws/set-worktree-workspace! [{:database_id (mt/id) :schema "PUBLIC" :details (guest-details)}]))
        (try
          (f owner-id other-id)
          (finally
            (mdb/with-worktree-scope owner-id
              (ws/clear-current-workspace!))))))))

(defn- refused [feature]
  (str feature " is not supported in a workspace."))

(defn- response
  "The status and message of a request by an admin, in the worktree with `worktree-id`."
  [worktree-id method url body]
  (let [{:keys [status body]} (mt/user-http-request-full-response :crowberto method url
                                                                  (worktree.tu/worktree-request-options worktree-id)
                                                                  body)]
    [status (if (map? body) (:message body) body)]))

(def ^:private requests
  "The feature that each request belongs to, and the request: `[feature method url body]`."
  [["Model persistence" :post "persist/enable" {}]
   ["Model persistence" :post "persist/card/999999/persist" {}]
   ["Model persistence" :post "persist/card/999999/refresh" {}]
   ["Model persistence" :post "persist/database/%d/persist" {}]
   ["Database routing" :post "ee/database-routing/destination-database" {:router_database_id 999999 :destinations []}]
   ["Database routing" :put "ee/database-routing/router-database/999999" {:user_attribute "role"}]
   ["Actions" :post "action/execute"
    {:action {:type          "query"
              :name          "update"
              :database_id   ::db-id
              :dataset_query {:database ::db-id
                              :type     "native"
                              :native   {:query "UPDATE VENUES SET NAME = 'x' WHERE 1 = 0"}}}}]
   ["Editing table data" :post "ee/action-v2/execute"
    {:action "data-editing/undo" :scope {:table-id ::venues-id} :input {}}]])

(deftest the-api-refuses-workspace-features-in-a-worktree-that-owns-a-workspace-test
  (do-with-worktrees!
   (fn [owner-id other-id]
     (mt/with-temp-vals-in-db :model/Database (mt/id) {:settings (assoc (:settings (mt/db))
                                                                        :database-enable-table-editing true
                                                                        :database-enable-actions true)}
       ;; the control of `persist/enable` turns model persistence on, which schedules its jobs
       (mt/with-temporary-setting-values [persisted-models-enabled false]
         (mt/with-temp-scheduler!
           (doseq [[feature method url body] requests
                   :let [url  (format url (mt/id))
                         body (walk/postwalk-replace {::db-id (mt/id) ::venues-id (mt/id :venues)} body)]]
             (testing (format "%s %s" method url)
               (testing "is refused in the worktree that owns a workspace"
                 (is (= [400 (refused feature)] (response owner-id method url body))))
               (testing "is not refused as a workspace in a worktree with no workspace of its own"
                 (is (not= (refused feature) (second (response other-id method url body)))))))))))))

(deftest uploads-are-refused-in-a-worktree-that-owns-a-workspace-test
  (do-with-worktrees!
   (fn [owner-id other-id]
     (let [file    (doto (File/createTempFile "upload" ".csv") (.deleteOnExit))
           create! #(upload/create-csv-upload! {:collection-id nil :filename "upload.csv" :file file :db-id 999999})
           append! #(upload/update-csv! {:table-id 999999
                                         :filename "upload.csv"
                                         :file     file
                                         :action   :metabase.upload/append})]
       (testing "the worktree that owns a workspace refuses a CSV upload and an append"
         (mdb/with-worktree-scope owner-id
           (is (thrown-with-msg? ExceptionInfo #"CSV upload is not supported in a workspace" (create!)))
           (is (thrown-with-msg? ExceptionInfo #"CSV upload is not supported in a workspace" (append!)))))
       (testing "a worktree with no workspace goes on to look for the Database and the Table"
         (mdb/with-worktree-scope other-id
           (is (thrown-with-msg? ExceptionInfo #"The uploads database does not exist" (create!)))
           (is (thrown-with-msg? ExceptionInfo #"Not found" (append!)))))))))

(defn- job-context ^JobExecutionContext [job-data]
  (reify JobExecutionContext
    (getMergedJobDataMap [_] (JobDataMap. ^java.util.Map job-data))
    (getTrigger [_] nil)))

(deftest model-persistence-tasks-follow-the-worktree-test
  (do-with-worktrees!
   (fn [owner-id _other-id]
     (let [refresher @#'task.persist-refresh/dispatching-refresher]
       (testing "the refresher refuses to write in the worktree that owns a workspace"
         (mdb/with-worktree-scope owner-id
           (is (thrown-with-msg? ExceptionInfo #"Model persistence is not supported in a workspace"
                                 (task.persist-refresh/refresh! refresher (mt/db) {} {})))
           (is (thrown-with-msg? ExceptionInfo #"Model persistence is not supported in a workspace"
                                 (task.persist-refresh/unpersist! refresher (mt/db) {}))))))
     (let [ran      (atom [])
           run-jobs! (fn []
                       (#'task.persist-refresh/refresh-job-fn! (job-context {"type" "database" "db-id" (mt/id)}))
                       (#'task.persist-refresh/refresh-job-fn! (job-context {"type" "individual" "persisted-id" 1}))
                       (#'task.persist-refresh/prune-job-fn! nil))]
       (mt/with-dynamic-fn-redefs [task.persist-refresh/refresh-tables!     (fn [& _] (swap! ran conj :database))
                                   task.persist-refresh/refresh-individual! (fn [& _] (swap! ran conj :individual))
                                   task.persist-refresh/prune-all-deletable! (fn [_] (swap! ran conj :prune))]
         (testing "the jobs, which run in the default worktree, are not skipped because a worktree owns a workspace"
           (run-jobs!)
           (is (= [:database :individual :prune] @ran)))
         (testing "in the worktree that owns a workspace, they are skipped"
           (reset! ran [])
           (mdb/with-worktree-scope owner-id
             (run-jobs!))
           (is (= [] @ran))))))))

(deftest transform-targets-follow-the-worktree-test
  (do-with-worktrees!
   (fn [owner-id other-id]
     (mt/with-temp [:model/Database {other-db-id :id} {:engine :h2 :details {:db "mem:no-workspace"}}]
       (let [target {:type :table :schema "PUBLIC" :name "ORDERS"}]
         (testing "the worktree that owns a workspace writes to its schema, and refuses a Database with no workspace"
           (mdb/with-worktree-scope owner-id
             (is (= "PUBLIC__ORDERS" (:name (ws.transform-hooks/workspace-transform-target (mt/id) target))))
             (is (thrown-with-msg? ExceptionInfo #"has no output schema"
                                   (ws.transform-hooks/workspace-transform-target other-db-id target)))))
         (testing "a worktree with no workspace writes to the canonical target"
           (mdb/with-worktree-scope other-id
             (is (= target (ws.transform-hooks/workspace-transform-target (mt/id) target)))
             (is (= target (ws.transform-hooks/workspace-transform-target other-db-id target))))))))))

(deftest other-workspace-mode-readers-follow-the-worktree-test
  (do-with-worktrees!
   (fn [owner-id other-id]
     (mt/with-temp [:model/Database {other-db-id :id} {:engine :h2 :details {:db "mem:no-workspace"}}]
       (let [isolated (str "mb__isolation_" (t2/select-one-pk :model/Database :id (mt/id)))
             database (driver.u/lib-database (mt/id))
             other-db (driver.u/lib-database other-db-id)]
         (testing "the worktree that owns a workspace"
           (mdb/with-worktree-scope owner-id
             (testing "looks for remappings of every Database"
               (is (true? (#'ws.remapping/may-have-remappings? other-db-id))))
             (testing "lists isolation schemas"
               (is (true? (driver.s/include-schema? nil nil isolated))))
             (testing "runs a data test that writes on its workspace's login"
               (is (nil? (#'data-testing.runner/check-own-write-connection database))))
             (testing "refuses a data test that writes on the own login of a Database it has no workspace for"
               (is (thrown-with-msg? ExceptionInfo #"needs a writable connection"
                                     (#'data-testing.runner/check-own-write-connection other-db))))))
         (testing "a worktree with no workspace"
           (mdb/with-worktree-scope other-id
             (is (false? (#'ws.remapping/may-have-remappings? other-db-id)))
             (is (false? (driver.s/include-schema? nil nil isolated)))
             (is (thrown-with-msg? ExceptionInfo #"needs a writable connection"
                                   (#'data-testing.runner/check-own-write-connection database))))))))))

(def ^:private used-by-a-workspace "Cannot enable database routing for a database used by a workspace")

(deftest database-routing-and-a-worktree-workspace-exclude-each-other-test
  (do-with-worktrees!
   (fn [owner-id other-id]
     (testing "no worktree makes a router of a Database that a worktree owns a workspace for"
       (try
         ;; a Database with uploads enabled is refused before the workspace check
         (mt/with-temp-vals-in-db :model/Database (mt/id) {:uploads_enabled false}
           (doseq [[worktree-id message] [[mdb/default-worktree-id used-by-a-workspace]
                                          [other-id used-by-a-workspace]
                                          [owner-id (refused "Database routing")]]]
             (testing (str "worktree " worktree-id)
               (is (= [400 message]
                      (response worktree-id :put (format "ee/database-routing/router-database/%d" (mt/id))
                                {:user_attribute "db_name"})))
               (is (not (t2/exists? :model/DatabaseRouter :database_id (mt/id)))))))
         (finally
           (t2/delete! :model/DatabaseRouter :database_id (mt/id)))))
     (mt/with-temp [:model/Database       {router-id :id} {:engine :h2 :details (:details (mt/db))}
                    :model/DatabaseRouter _               {:database_id router-id :user_attribute "db_name"}
                    :model/Database       {dest-id :id}   {:engine             :h2
                                                           :details            (:details (mt/db))
                                                           :router_database_id router-id}]
       (testing "a worktree refuses a workspace on a router or a destination Database"
         (mdb/with-worktree-scope other-id
           (doseq [db-id [router-id dest-id]]
             (testing (str "Database " db-id)
               (is (thrown-with-msg? ExceptionInfo #"database routing"
                                     (ws/set-worktree-workspace! [{:database_id db-id
                                                                   :schema      "PUBLIC"
                                                                   :details     (guest-details)}])))
               (is (nil? (ws/worktree-workspace-details db-id)))))))))))

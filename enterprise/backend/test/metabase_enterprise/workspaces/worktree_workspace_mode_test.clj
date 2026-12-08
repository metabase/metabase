(ns metabase-enterprise.workspaces.worktree-workspace-mode-test
  "Workspace mode follows the remote sync worktree: a worktree that owns a workspace is in workspace mode, and each
  feature that a workspace refuses is refused there, while the default worktree and a worktree with no workspace of
  its own are not in workspace mode."
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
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
   (java.io File)))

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
              (ws/clear-instance-workspace!))))))))

(defn- refused [feature]
  (str feature " is not supported on a workspace instance."))

(defn- response
  "The status and message of a request by an admin, in the worktree with `worktree-id`."
  [worktree-id method url body]
  (let [{:keys [status body]} (mt/user-http-request-full-response :crowberto method url
                                                                  (worktree.tu/worktree-request-options worktree-id)
                                                                  body)]
    [status (if (map? body) (:message body) body)]))

(deftest the-api-refuses-workspace-features-in-a-worktree-that-owns-a-workspace-test
  (do-with-worktrees!
   (fn [owner-id other-id]
     (mt/with-temp-vals-in-db :model/Database (mt/id) {:settings (assoc (:settings (mt/db))
                                                                        :database-enable-table-editing true
                                                                        :database-enable-actions true)}
       (mt/with-temporary-setting-values [persisted-models-enabled false]
         (doseq [[feature method url body]
                 [["Model persistence" :post "persist/enable" {}]
                  ["Model persistence" :post "persist/card/999999/persist" {}]
                  ["Model persistence" :post "persist/card/999999/refresh" {}]
                  ["Model persistence" :post (format "persist/database/%d/persist" (mt/id)) {}]
                  ["Database routing" :post "ee/database-routing/destination-database"
                   {:router_database_id 999999 :destinations []}]
                  ["Database routing" :put "ee/database-routing/router-database/999999" {:user_attribute "role"}]
                  ["Actions" :post "action/execute"
                   {:action {:type          "query"
                             :name          "update"
                             :database_id   (mt/id)
                             :dataset_query {:database (mt/id)
                                             :type     "native"
                                             :native   {:query "UPDATE VENUES SET NAME = 'x' WHERE 1 = 0"}}}}]
                  ["Editing table data" :post "ee/action-v2/execute"
                   {:action "data-editing/undo" :scope {:table-id (mt/id :venues)} :input {}}]]]
           (testing (format "%s %s" method url)
             (testing "is refused in the worktree that owns a workspace"
               (is (= [400 (refused feature)] (response owner-id method url body))))
             (testing "is not refused as a workspace in a worktree with no workspace of its own"
               (is (not= (refused feature) (second (response other-id method url body))))))))))))

(deftest uploads-are-refused-in-a-worktree-that-owns-a-workspace-test
  (do-with-worktrees!
   (fn [owner-id other-id]
     (let [file (doto (File/createTempFile "upload" ".csv") (.deleteOnExit))
           create! #(upload/create-csv-upload! {:collection-id nil :filename "upload.csv" :file file :db-id 999999})
           append! #(upload/update-csv! {:table-id 999999 :filename "upload.csv" :file file :action :metabase.upload/append})]
       (testing "the worktree that owns a workspace refuses a CSV upload and an append"
         (mdb/with-worktree-scope owner-id
           (is (thrown-with-msg? ExceptionInfo #"CSV upload is not supported on a workspace instance" (create!)))
           (is (thrown-with-msg? ExceptionInfo #"CSV upload is not supported on a workspace instance" (append!)))))
       (testing "a worktree with no workspace goes on to look for the Database and the Table"
         (mdb/with-worktree-scope other-id
           (is (thrown-with-msg? ExceptionInfo #"The uploads database does not exist" (create!)))
           (is (thrown-with-msg? ExceptionInfo #"Not found" (append!)))))))))

(deftest model-persistence-tasks-follow-the-worktree-test
  (do-with-worktrees!
   (fn [owner-id _other-id]
     (let [refresher @#'task.persist-refresh/dispatching-refresher]
       (testing "the refresher refuses to write in the worktree that owns a workspace"
         (mdb/with-worktree-scope owner-id
           (is (thrown-with-msg? ExceptionInfo #"Model persistence is not supported on a workspace instance"
                                 (task.persist-refresh/refresh! refresher (mt/db) {} {})))
           (is (thrown-with-msg? ExceptionInfo #"Model persistence is not supported on a workspace instance"
                                 (task.persist-refresh/unpersist! refresher (mt/db) {}))))))
     (let [pruned (atom 0)]
       (with-redefs-fn {#'task.persist-refresh/prune-all-deletable! (fn [_refresher] (swap! pruned inc))}
         (fn []
          (testing "the prune job, which runs in the default worktree, is not skipped because a worktree owns a workspace"
           (#'task.persist-refresh/prune-job-fn! nil)
           (is (= 1 @pruned)))
          (testing "in the worktree that owns a workspace, it is skipped"
           (mdb/with-worktree-scope owner-id
             (#'task.persist-refresh/prune-job-fn! nil))
           (is (= 1 @pruned)))))))))

(deftest transform-targets-follow-the-worktree-test
  (do-with-worktrees!
   (fn [owner-id other-id]
     (mt/with-temp [:model/Database {other-db-id :id} {:engine :h2 :details {:db "mem:no-workspace"}}]
       (let [target {:type :table :schema "PUBLIC" :name "ORDERS"}]
         (testing "the worktree that owns a workspace writes to its schema, and refuses a Database it has no workspace for"
           (mdb/with-worktree-scope owner-id
             (is (= "PUBLIC__ORDERS" (:name (ws.transform-hooks/workspace-transform-target (mt/id) target))))
             (is (thrown-with-msg? ExceptionInfo #"has no workspace schema"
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
             database (driver.u/lib-database (mt/id))]
         (testing "the worktree that owns a workspace"
           (mdb/with-worktree-scope owner-id
             (testing "looks for remappings of every Database"
               (is (true? (#'ws.remapping/may-have-remappings? other-db-id))))
             (testing "lists isolation schemas"
               (is (true? (driver.s/include-schema? nil nil isolated))))
             (testing "runs a data test that writes on the Database's own login"
               (is (nil? (#'data-testing.runner/check-own-write-connection database))))))
         (testing "a worktree with no workspace"
           (mdb/with-worktree-scope other-id
             (is (false? (#'ws.remapping/may-have-remappings? other-db-id)))
             (is (false? (driver.s/include-schema? nil nil isolated)))
             (is (thrown-with-msg? ExceptionInfo #"needs a writable connection"
                                   (#'data-testing.runner/check-own-write-connection database))))))))))

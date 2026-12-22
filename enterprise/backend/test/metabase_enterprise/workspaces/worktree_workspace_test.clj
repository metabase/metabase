(ns metabase-enterprise.workspaces.worktree-workspace-test
  "A remote sync worktree is given a workspace, through `/api/ee/remote-sync/worktree/:id/workspace`."
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.workspaces.manager.config :as ws.config]
   [metabase-enterprise.workspaces.manager.core :as ws]
   [metabase-enterprise.workspaces.models.workspace :as workspace]
   [metabase-enterprise.workspaces.remapping.core :as ws.remapping]
   [metabase-enterprise.workspaces.worktree-workspace :as worktree-workspace]
   [metabase.app-db.core :as mdb]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.transforms-base.util :as transforms-base.u]
   [metabase.transforms.execute :as transforms.execute]
   [metabase.util.json :as json]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db :test-users))

(use-fixtures :each (fn [thunk] (mt/with-premium-features #{:remote-sync :workspaces} (thunk))))

;; Each `with-temp` lists its worktrees last, so that their delete, which takes the workspaces along, comes before the
;; one of the Databases that the workspaces hold on to.

(defn- url [worktree-id]
  (str "ee/remote-sync/worktree/" worktree-id "/workspace"))

(defn- given
  "The body that gives a workspace on the Database named `database-name`, writing to `schema`."
  [database-name schema]
  {:databases [{:name             database-name
                :engine           "postgres"
                :output_namespace schema
                :input_schemas    ["public"]
                :details          {:user (str schema "_user") :password "hunter2"}}]})

(defn- statuses
  "The rows of the workspace of the worktree with `worktree-id`: the output namespace, login and status by Database."
  [worktree-id]
  (into {}
        (map (juxt :database_id #(select-keys % [:output_namespace :database_details :status])))
        (t2/select :model/WorkspaceDatabase
                   :workspace_id [:in ^:allow-subquery {:select [:id] :from [:workspace] :where [:= :worktree_id worktree-id]}])))

(deftest give-read-and-take-away-test
  (mt/with-temp [:model/Database {db :id, db-name :name} {:engine :postgres}
                 :model/RemoteSyncWorktree {worktree :id} {:branch "thread"}]
    (let [expected {:worktree_id worktree
                    :databases   [{:database_id      db
                                   :name             db-name
                                   :engine           "postgres"
                                   :output_namespace "mb__isolation_a"
                                   :input_schemas    ["public"]}]}]
      (testing "a worktree without a workspace"
        (mt/user-http-request :crowberto :get 404 (url worktree)))
      (testing "the response of a give and of a read leaves out the login"
        (is (= expected (mt/user-http-request :crowberto :put 200 (url worktree) (given db-name "mb__isolation_a"))))
        (is (= expected (mt/user-http-request :crowberto :get 200 (url worktree)))))
      (testing "the login is stored"
        (is (= {db {:output_namespace "mb__isolation_a"
                    :database_details {:user "mb__isolation_a_user" :password "hunter2"}
                    :status           :provisioned}}
               (statuses worktree))))
      (testing "it is taken away, and a repeat does nothing"
        (mt/user-http-request :crowberto :delete 204 (url worktree))
        (mt/user-http-request :crowberto :get 404 (url worktree))
        (is (= {} (statuses worktree)))
        (mt/user-http-request :crowberto :delete 204 (url worktree))))))

(deftest refusals-test
  (mt/with-temp [:model/Database {db-name :name} {:engine :postgres}
                 :model/Database _ {:engine :postgres :name "twice"}
                 :model/Database _ {:engine :postgres :name "twice"}
                 :model/RemoteSyncWorktree {worktree :id} {:branch "thread"}]
    (let [body (given db-name "mb__isolation_a")]
      (testing "the default worktree has no workspace"
        (is (= "The default worktree of this instance cannot have a workspace, since its transforms write to the databases themselves."
               (mt/user-http-request :crowberto :put 400 (url mdb/default-worktree-id) body))))
      (testing "no such worktree"
        (mt/user-http-request :crowberto :put 404 (url Integer/MAX_VALUE) body))
      (testing "a Database that this instance does not have, by name or by engine, or has twice"
        (is (= "No database has the name \"nope\" and the engine postgres."
               (mt/user-http-request :crowberto :put 400 (url worktree) (given "nope" "mb__isolation_a"))))
        (mt/user-http-request :crowberto :put 400 (url worktree) (assoc-in body [:databases 0 :engine] "h2"))
        (is (= "Several databases have the name \"twice\" and the engine postgres."
               (mt/user-http-request :crowberto :put 400 (url worktree) (given "twice" "mb__isolation_a")))))
      (testing "only a superuser"
        (mt/user-http-request :rasta :put 403 (url worktree) body)
        (mt/user-http-request :rasta :get 403 (url worktree))
        (mt/user-http-request :rasta :delete 403 (url worktree)))
      (is (= {} (statuses worktree)) "nothing was stored"))))

(defn- remap! [worktree-id db schema]
  (mdb/with-worktree-scope worktree-id
    (ws.remapping/insert-mapping! db {:schema "public" :table "orders"} {:schema schema :table "public__orders"})))

(defn- remapped?
  [worktree-id db]
  (mdb/with-worktree-scope worktree-id
    (ws.remapping/enabled-for-db? db)))

(deftest a-second-give-replaces-the-first-test
  (mt/with-temp [:model/Database {stays :id, stays-name :name} {:engine :postgres}
                 :model/Database {moves :id, moves-name :name} {:engine :postgres}
                 :model/Database {goes :id, goes-name :name}   {:engine :postgres}
                 :model/RemoteSyncWorktree {worktree :id} {:branch "thread"}
                 :model/RemoteSyncWorktree {other :id}    {:branch "other"}]
    (let [give       (fn [& bodies]
                       (mt/user-http-request :crowberto :put 200 (url worktree) {:databases (into [] (mapcat :databases) bodies)}))
          transform  (fn [db]
                       (mdb/with-worktree-scope worktree
                         (t2/insert-returning-pk! :model/Transform
                                                  {:name                  "t"
                                                   :source                {:type :query :query (lib/native-query (lib-be/application-database-metadata-provider db) "SELECT 1")}
                                                   :target                {:type :table :schema "public" :name "orders" :database db}
                                                   :last_checkpoint_value "7"})))
          checkpoint (fn [id]
                       (mdb/with-worktree-scope worktree
                         (t2/select-one-fn :last_checkpoint_value :model/Transform :id id)))]
      (give (given stays-name "mb__isolation_a") (given moves-name "mb__isolation_a") (given goes-name "mb__isolation_a"))
      (doseq [db [stays moves goes]]
        (remap! worktree db "mb__isolation_a"))
      (remap! other goes "mb__isolation_o")
      (let [transforms (mapv transform [stays moves goes])]
        (give (assoc-in (given stays-name "mb__isolation_a") [:databases 0 :details] {:user "new" :password "new"})
              (given moves-name "mb__isolation_b"))
        (testing "the worktree has the new workspace only"
          (is (=? {stays {:output_namespace "mb__isolation_a" :database_details {:user "new" :password "new"}}
                   moves {:output_namespace "mb__isolation_b"}}
                  (statuses worktree)))
          (is (= #{stays moves} (set (keys (statuses worktree))))))
        (testing "it keeps the copies in a schema that stays, and forgets the others"
          (is (= [true false false] (mapv #(remapped? worktree %) [stays moves goes])))
          (is (= ["7" nil nil] (mapv checkpoint transforms))))
        (testing "another worktree keeps its own"
          (is (true? (remapped? other goes))))
        (mt/user-http-request :crowberto :delete 204 (url worktree))
        (testing "nothing is left after the workspace is taken away"
          (is (false? (remapped? worktree stays)))
          (is (nil? (checkpoint (first transforms)))))))))

(defn- to-give
  "What the instance that made the workspace with `workspace-id` answers for a worktree that is to use it."
  [expected-status workspace-id]
  (mt/user-http-request :crowberto :get expected-status (format "ee/workspace-manager/%d/worktree-workspace" workspace-id)))

(deftest the-manager-gives-the-workspace-of-a-worktree-test
  (testing "what the instance that made a workspace answers is accepted as it is"
    ;; a boot would expand the template form and parse the option, and a worktree uses neither
    (mt/with-temp [:model/Database  {db :id} {:engine :postgres :details {:host               "warehouse"
                                                                          :user               "owner"
                                                                          :password           "owner-pw"
                                                                          :additional-options "ssl=true"
                                                                          :tunnel-enabled     true
                                                                          :tunnel-pass        "owner-tunnel-pw"}}
                   :model/Workspace {made :id} {:name "made here" :creator_id (mt/user->id :crowberto)}
                   :model/WorkspaceDatabase _ {:workspace_id     made
                                               :database_id      db
                                               :input_schemas    ["public" "odd,name" "a[[b"]
                                               :output_namespace "mb__isolation_a"
                                               :database_details {:user "a_user" :password "a_pw"}
                                               :status           :provisioned}
                   :model/RemoteSyncWorktree {worktree :id} {:branch "thread"}]
      (let [body (to-give 200 made)]
        (is (not (str/includes? (json/encode body) "owner")) "nothing of the Database's own connection")
        (is (=? {:databases [{:output_namespace "mb__isolation_a" :input_schemas ["public" "odd,name" "a[[b"]}]}
                (mt/user-http-request :crowberto :put 200 (url worktree) body)))
        (is (= {db {:output_namespace "mb__isolation_a"
                    :database_details {:user "a_user" :password "a_pw"}
                    :status           :provisioned}}
               (statuses worktree)))))))

(deftest the-manager-gives-only-a-finished-workspace-test
  (mt/with-temp [:model/Database  {db :id} {:engine :postgres}
                 :model/Workspace {unfinished :id} {:name "unfinished" :creator_id (mt/user->id :crowberto)}
                 :model/WorkspaceDatabase _ {:workspace_id     unfinished
                                             :database_id      db
                                             :input_schemas    ["public"]
                                             :output_namespace "mb__isolation_a"
                                             :database_details {}
                                             :status           :provisioning}
                 :model/Workspace {empty-one :id} {:name "empty" :creator_id (mt/user->id :crowberto)}]
    (to-give 409 unfinished)
    (to-give 422 empty-one)
    (to-give 404 Integer/MAX_VALUE)
    (mt/user-http-request :rasta :get 403 (format "ee/workspace-manager/%d/worktree-workspace" unfinished))))

(deftest the-config-download-is-only-for-a-boot-test
  (mt/with-temp [:model/Database  {db :id} {:engine :postgres}
                 :model/Workspace {made :id} {:name "made here" :creator_id (mt/user->id :crowberto)}
                 :model/WorkspaceDatabase _ {:workspace_id     made
                                             :database_id      db
                                             :input_schemas    ["public"]
                                             :output_namespace "mb__isolation_a"
                                             :database_details {}
                                             :status           :provisioned}]
    (is (= #{:version :config} (set (keys (ws.config/build-workspace-config made)))))))

(deftest the-manager-api-does-not-see-a-given-workspace-test
  (mt/with-temp [:model/Database {db :id, db-name :name} {:engine :postgres}
                 :model/RemoteSyncWorktree {worktree :id} {:branch "thread"}]
    (mt/user-http-request :crowberto :put 200 (url worktree) (given db-name "mb__isolation_a"))
    (let [id      (t2/select-one-pk :model/Workspace :worktree_id worktree)
          manager (str "ee/workspace-manager/" id)
          before  (statuses worktree)]
      (is (not-any? #(= id (:id %)) (ws/list-workspaces)))
      (mt/user-http-request :crowberto :get 404 manager)
      (mt/user-http-request :crowberto :get 404 (str manager "/config"))
      (mt/user-http-request :crowberto :get 404 (str manager "/worktree-workspace"))
      (mt/user-http-request :crowberto :put 404 manager {:name "renamed"})
      (mt/user-http-request :crowberto :post 404 (str manager "/schemas") {:database_id db :add ["public"]})
      (mt/user-http-request :crowberto :post 404 (str manager "/database") {:database_id db})
      (mt/user-http-request :crowberto :delete 404 (format "%s/database/%d" manager db))
      (mt/user-http-request :crowberto :delete 404 manager)
      (mt/user-http-request :crowberto :delete 404 (str manager "?force=true"))
      (is (= before (statuses worktree)))
      (is (not= "renamed" (t2/select-one-fn :name :model/Workspace :id id))))))

(deftest deletes-need-no-warehouse-test
  ;; no warehouse answers at this host, so a delete that called one would fail
  (let [unreachable {:host "warehouse.invalid" :user "owner"}]
    (testing "the delete of the worktree deletes its workspace and its remappings"
      (mt/with-temp [:model/Database {db :id, db-name :name} {:engine :postgres :details unreachable}
                     :model/RemoteSyncWorktree {worktree :id} {:branch "thread"}]
        (mt/user-http-request :crowberto :put 200 (url worktree) (given db-name "mb__isolation_a"))
        (remap! worktree db "mb__isolation_a")
        (t2/delete! :model/RemoteSyncWorktree :id worktree)
        (is (false? (t2/exists? :model/Workspace :worktree_id worktree)))
        (is (false? (t2/exists? :model/WorkspaceDatabase :database_id db)))
        (is (false? (mdb/with-all-worktrees-scope (t2/exists? :model/TableRemapping :database_id db))))))
    (testing "a Database that only a worktree's workspace uses can be deleted"
      (mt/with-temp [:model/Database {db :id, db-name :name} {:engine :postgres :details unreachable}
                     :model/RemoteSyncWorktree {worktree :id} {:branch "thread"}]
        (mt/user-http-request :crowberto :put 200 (url worktree) (given db-name "mb__isolation_a"))
        (mt/user-http-request :crowberto :delete 204 (str "database/" db))
        (is (false? (t2/exists? :model/Database :id db)))
        (is (= {} (statuses worktree)))))))

(deftest overlapping-gives-test
  (testing "two gives for one worktree at the same time both succeed, and the worktree has the workspace of one of them"
    ;; the two calls use a connection each, so the rows they start from must be committed
    (mt/test-helpers-set-global-values!
      (mt/with-temp [:model/Database {db :id, db-name :name} {:engine :postgres}
                     :model/RemoteSyncWorktree {worktree :id} {:branch (mt/random-name)}]
        (let [give!   (fn [schema]
                        (try
                          (worktree-workspace/set-worktree-workspace! worktree nil (:databases (given db-name schema)))
                          :ok
                          (catch Throwable e
                            (ex-message e))))
              create! (mt/original-fn #'workspace/create-worktree-workspace!)
              waits?  (atom true)
              reached (promise)
              release (promise)]
          (testing "control: one after the other"
            (is (= [:ok :ok] (mapv give! ["mb__isolation_a" "mb__isolation_b"])))
            (worktree-workspace/delete-worktree-workspace! worktree))
          (mt/with-dynamic-fn-redefs [workspace/create-worktree-workspace! (fn [& args]
                                                                             (when (compare-and-set! waits? true false)
                                                                               (deliver reached true)
                                                                               (deref release 20000 nil))
                                                                             (apply create! args))]
            (let [slow (future (give! "mb__isolation_a"))]
              (is (true? (deref reached 20000 false)) "premise: the first give is about to insert")
              (let [quick (future (give! "mb__isolation_b"))]
                ;; it ends here, or waits for the first one to end
                (deref quick 2000 nil)
                (deliver release true)
                (is (= [:ok :ok] (mapv #(deref % 20000 :timed-out) [slow quick]))))))
          (is (contains? #{"mb__isolation_a" "mb__isolation_b"}
                         (:output_namespace (get (statuses worktree) db)))))))))

(defn- give-test-database!
  "Give the worktree with `worktree-id` a workspace on the test Database that writes to `schema`, with the Database's
  own login."
  [worktree-id schema]
  (worktree-workspace/set-worktree-workspace! worktree-id nil [{:name             (:name (mt/db))
                                                                :engine           "postgres"
                                                                :output_namespace schema
                                                                :input_schemas    ["public"]
                                                                :details          {}}]))

(defn- run-after-its-write!
  "Run the Transform with `transform-id`, with `f` called once the rows are written and before the run records anything
  about them. The run may be refused."
  [transform-id f]
  (let [record!  (mt/original-fn #'transforms-base.u/record-output-written!)
        written? (atom false)]
    (mt/with-dynamic-fn-redefs [transforms-base.u/record-output-written! (fn [transform]
                                                                           (reset! written? true)
                                                                           (f)
                                                                           (record! transform))]
      (try
        (transforms.execute/execute! (t2/select-one :model/Transform :id transform-id) {:run-method :manual})
        (catch clojure.lang.ExceptionInfo _)))
    (is (true? @written?) "premise: the run wrote its rows")))

(defn- copy-after-two-runs!
  "The ids in the copy in `schema`, the workspace's output schema at the end, after two runs of an incremental transform
  in a worktree whose workspace first writes to `first-schema`. The source has rows 1 to 3 at the first run, and row 4
  comes before the second. `after-write!` is called with the id of the worktree during the first run."
  [first-schema schema after-write!]
  (let [spec   (sql-jdbc.conn/db->pooled-connection-spec (lib.metadata/database (mt/metadata-provider)))
        source "ws_schema_change_src"]
    (try
      (jdbc/execute! spec [(format "CREATE TABLE public.%s (id INT)" source)])
      (jdbc/execute! spec [(format "INSERT INTO public.%s VALUES (1), (2), (3)" source)])
      (mt/with-temp [:model/RemoteSyncWorktree {worktree :id} {:branch (mt/random-name)}]
        (sync/sync-database! (mt/id) {:scan :schema})
        (give-test-database! worktree first-schema)
        (mdb/with-worktree-scope worktree
          (let [mp        (lib-be/application-database-metadata-provider (mt/id))
                table     (t2/select-one-pk :model/Table :db_id (mt/id) :schema "public" :name source)
                column    (t2/select-one-pk :model/Field :table_id table :name "id")
                transform (t2/insert-returning-pk!
                           :model/Transform
                           {:name   "incremental"
                            :source {:type                        :query
                                     :query                       (lib/query mp (lib.metadata/table mp table))
                                     :source-incremental-strategy {:type                       "checkpoint"
                                                                   :checkpoint-filter-field-id column}}
                            :target {:type                        "table-incremental"
                                     :schema                      "public"
                                     :name                        "ws_schema_change"
                                     :target-incremental-strategy {:type "append"}}})]
            (run-after-its-write! transform #(after-write! worktree))
            (jdbc/execute! spec [(format "INSERT INTO public.%s VALUES (4)" source)])
            (transforms.execute/execute! (t2/select-one :model/Transform :id transform) {:run-method :manual})
            (mapv :id (jdbc/query spec [(format "SELECT id FROM %s.public__ws_schema_change ORDER BY id" schema)])))))
      (finally
        (doseq [used-schema (distinct [first-schema schema])]
          (jdbc/execute! spec [(format "DROP SCHEMA IF EXISTS %s CASCADE" used-schema)]))
        (jdbc/execute! spec [(format "DROP TABLE IF EXISTS public.%s" source)])))))

(deftest ^:mb/driver-tests schema-change-during-an-incremental-run-test
  (mt/test-driver :postgres
    (mt/with-premium-features #{:workspaces :transforms-basic :hosting}
      (let [schema-a "mb__isolation_schema_change_a"
            schema-b "mb__isolation_schema_change_b"]
        (testing "control: the workspace stays, and the second run adds the new row to the copy"
          (is (= [1 2 3 4] (copy-after-two-runs! schema-a schema-a (constantly nil)))))
        (testing "the output schema changes during the first run: the second run fills the new copy from the beginning"
          (is (= [1 2 3 4] (copy-after-two-runs! schema-a schema-b #(give-test-database! % schema-b)))))))))

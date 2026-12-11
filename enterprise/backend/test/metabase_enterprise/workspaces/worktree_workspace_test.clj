(ns metabase-enterprise.workspaces.worktree-workspace-test
  "A remote sync worktree that owns a workspace: its own connection details and output schema for a database."
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [metabase-enterprise.advanced-config.file.interface :as advanced-config.file.i]
   [metabase-enterprise.remote-sync.models.remote-sync-worktree :as remote-sync-worktree]
   [metabase-enterprise.workspaces.core :as ws]
   [metabase-enterprise.workspaces.db :as ws.db]
   [metabase-enterprise.workspaces.models.table-remapping :as table-remapping]
   [metabase-enterprise.workspaces.models.workspace-instance-database :as workspace-instance-database]
   [metabase-enterprise.workspaces.remapping-cleanup :as ws.remapping-cleanup]
   [metabase-enterprise.workspaces.remapping.core :as ws.remapping]
   [metabase-enterprise.workspaces.settings :as ws.settings]
   [metabase-enterprise.workspaces.table-remapping :as ws.table-remapping]
   [metabase.app-db.cluster-lock :as cluster-lock]
   [metabase.app-db.core :as mdb]
   [metabase.app-db.encryption :as mdb.encryption]
   [metabase.driver.connection :as driver.conn]
   [metabase.driver.settings :as driver.settings]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.util :as driver.u]
   [metabase.lib.core :as lib]
   [metabase.query-processor.middleware.cache-test :as cache-test]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.transforms-base.interface :as transforms-base.i]
   [metabase.transforms.core :as transforms]
   [metabase.util :as u]
   [metabase.util.encryption-test :as encryption-test]
   [metabase.warehouses.core :as warehouses]
   [metabase.workspaces.core :as workspaces]
   [toucan2.core :as t2])
  (:import
   (clojure.lang ExceptionInfo)
   (com.mchange.v2.c3p0 PoolBackedDataSource)
   (java.sql SQLException)
   (javax.sql DataSource)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :test-users))

(use-fixtures :each
  (fn [thunk]
    (mt/with-premium-features #{:workspaces}
      (try
        (thunk)
        (finally
          (ws/clear-current-workspace!))))))

(defn- details-with-login
  "The whole connection details of the test Database, an H2 one, with `login` as the options of its connection string
  that name the user and the password."
  [login]
  (update (:details (mt/db)) :db #(str (str/replace % #"(?i);(USER|PASSWORD)=[^;]*" "") login)))

(defn- guest-details
  "Details that connect to the test Database as its user GUEST, which the Database's own details do not."
  []
  (details-with-login ";USER=GUEST;PASSWORD=guest"))

(defn- other-guest-details
  "Details that differ from [[guest-details]] and make the same connection."
  []
  (details-with-login ";PASSWORD=guest;USER=GUEST"))

(defn- wrong-password-details []
  (details-with-login ";USER=GUEST;PASSWORD=not-the-password"))

(defn- own-workspace! [worktree-id schema details]
  (mdb/with-worktree-scope worktree-id
    (ws/set-worktree-workspace! [{:database_id (mt/id) :schema schema :details details}])))

(defn- connection-user
  "The warehouse user of a pooled connection to the test Database in the worktree this thread works in."
  []
  (-> (jdbc/query (sql-jdbc.conn/db->pooled-connection-spec (driver.u/lib-database (mt/id)))
                  ["SELECT CURRENT_USER() AS u"])
      first
      :u))

(defn- pool-data-source-name [data-source]
  (.getDataSourceName ^PoolBackedDataSource data-source))

(defn- pool-name
  "The name of the default pool of the test Database with `details`, in the worktree with `worktree-id`, or of the
  Database's own pool for nil."
  [details worktree-id]
  (cond-> (format "db-%d-h2-%s" (mt/id) (:db details))
    worktree-id (str "-worktree-" worktree-id)))

(defn- pool
  "The data source of the pool for the test Database in the worktree this thread works in."
  ^DataSource []
  (:datasource (sql-jdbc.conn/db->pooled-connection-spec (driver.u/lib-database (mt/id)))))

(defn- closed? [^DataSource data-source]
  (try
    (with-open [_conn (.getConnection data-source)]
      false)
    (catch SQLException _
      true)))

(deftest post-current-in-a-worktree-test
  (worktree.tu/with-worktree [worktree-id]
    (let [opts (worktree.tu/worktree-request-options worktree-id)
          body {:databases [{:database_id (mt/id) :schema "mb__isolation_tree" :details (guest-details)}]}]
      (testing "POST in a worktree answers the databases and schemas, without the details"
        (is (= {:databases [{:database_id (mt/id) :schema "mb__isolation_tree"}]}
               (mt/user-http-request :crowberto :post 200 "ee/workspace-instance/current" opts body))))
      (testing "GET in the worktree returns them, without the details"
        (is (= {:data {:databases [{:database_id (mt/id) :schema "mb__isolation_tree"}]}}
               (mt/user-http-request :crowberto :get 200 "ee/workspace-instance/current" opts))))
      (testing "the default worktree is not a workspace"
        (is (= {:data nil}
               (mt/user-http-request :crowberto :get 200 "ee/workspace-instance/current")))
        (is (false? (ws.settings/workspaces-enabled))))
      (testing "another worktree is not a workspace"
        (worktree.tu/with-worktree [other-id]
          (is (= {:data nil}
                 (mt/user-http-request :crowberto :get 200 "ee/workspace-instance/current"
                                       (worktree.tu/worktree-request-options other-id))))))
      (testing "a second POST with no databases leaves the worktree with no workspace"
        (is (= {:databases []}
               (mt/user-http-request :crowberto :post 200 "ee/workspace-instance/current" opts {:databases []})))
        (is (= {:data nil}
               (mt/user-http-request :crowberto :get 200 "ee/workspace-instance/current" opts)))))))

(deftest post-current-details-rules-test
  (testing "POST in a worktree refuses a database without details"
    (worktree.tu/with-worktree [worktree-id]
      (mt/user-http-request :crowberto :post 400 "ee/workspace-instance/current"
                            (worktree.tu/worktree-request-options worktree-id)
                            {:databases [{:database_id (mt/id) :schema "mb__isolation_tree"}]})
      (is (nil? (mdb/with-worktree-scope worktree-id (ws/current-workspace))))))
  (testing "POST in the default worktree refuses details, which it takes from the Database"
    (mt/user-http-request :crowberto :post 400 "ee/workspace-instance/current"
                          {:databases [{:database_id (mt/id) :schema "ws_main" :details (guest-details)}]})
    (is (false? (ws.settings/workspaces-enabled)))))

(deftest post-current-refuses-a-schema-in-use-test
  (worktree.tu/with-worktree [tree-a]
    (worktree.tu/with-worktree [tree-b]
      (own-workspace! tree-a "mb__isolation_a" (guest-details))
      (ws/set-instance-workspace! {(mt/id) "mb__isolation_main"})
      (let [post (fn [worktree-id status databases]
                   (mt/user-http-request :crowberto :post status "ee/workspace-instance/current"
                                         (worktree.tu/worktree-request-options worktree-id)
                                         {:databases databases}))
            one  (fn [schema] [{:database_id (mt/id) :schema schema :details (guest-details)}])]
        (testing "POST in a worktree refuses a schema that another worktree writes to for the database"
          (is (re-find #"schema mb__isolation_a " (post tree-b 400 (one "mb__isolation_a"))))
          (is (re-find #"schema mb__isolation_a " (post tree-b 400 (one " mb__isolation_a ")))))
        (testing "and the schema that the instance's own workspace writes to for the database"
          (is (re-find #"schema mb__isolation_main " (post tree-b 400 (one "mb__isolation_main")))))
        (testing "and leaves the worktree with no workspace"
          (is (nil? (mdb/with-worktree-scope tree-b (ws/current-workspace)))))
        (testing "a worktree keeps its own schema, and another worktree takes a free one"
          (post tree-a 200 (one "mb__isolation_a"))
          (post tree-b 200 (one "mb__isolation_b")))
        (testing "POST refuses a database named twice"
          (post tree-b 400 (into (one "mb__isolation_b") (one "mb__isolation_b_2"))))))))

(deftest post-current-refuses-a-schema-that-is-not-a-workspace-schema-test
  (worktree.tu/with-worktree [worktree-id]
    (let [post (fn [status schema]
                 (mt/user-http-request :crowberto :post status "ee/workspace-instance/current"
                                       (worktree.tu/worktree-request-options worktree-id)
                                       {:databases [{:database_id (mt/id) :schema schema :details (guest-details)}]}))]
      (doseq [schema ["PUBLIC" "ws_tree" "my_mb__isolation_tree"]]
        (testing (str "POST in a worktree refuses the schema " schema ", and names the prefix it needs")
          (is (re-find #"mb__isolation_" (post 400 schema)))))
      (testing "and leaves the worktree with no workspace"
        (is (nil? (mdb/with-worktree-scope worktree-id (ws/current-workspace)))))
      (testing "it accepts a workspace schema, and trims it"
        (is (= {:databases [{:database_id (mt/id) :schema "mb__isolation_tree"}]}
               (post 200 " mb__isolation_tree ")))))))

(deftest post-current-in-a-worktree-refuses-an-unknown-database-test
  (worktree.tu/with-worktree [worktree-id]
    (is (re-find #"Unknown database ids"
                 (str (mt/user-http-request :crowberto :post 400 "ee/workspace-instance/current"
                                            (worktree.tu/worktree-request-options worktree-id)
                                            {:databases [{:database_id Integer/MAX_VALUE
                                                          :schema      "mb__isolation_tree"
                                                          :details     (guest-details)}]}))))))

(deftest post-current-in-a-worktree-is-refused-on-an-instance-that-manages-workspaces-test
  (mt/with-temp [:model/Workspace _ {:name "parent"}]
    (worktree.tu/with-worktree [worktree-id]
      (is (re-find #"manages workspaces"
                   (str (mt/user-http-request :crowberto :post 400 "ee/workspace-instance/current"
                                              (worktree.tu/worktree-request-options worktree-id)
                                              {:databases [{:database_id (mt/id)
                                                            :schema      "mb__isolation_tree"
                                                            :details     (guest-details)}]})))))))

(deftest workspaces-enabled-false-does-not-lock-other-worktrees-test
  (testing "with MB_WORKSPACES_ENABLED=false a worktree can still have a workspace of its own"
    (mt/with-temp-env-var-value! [:mb-workspaces-enabled "false"]
      (worktree.tu/with-worktree [worktree-id]
        (mt/user-http-request :crowberto :post 200 "ee/workspace-instance/current"
                              (worktree.tu/worktree-request-options worktree-id)
                              {:databases [{:database_id (mt/id)
                                            :schema      "mb__isolation_tree"
                                            :details     (guest-details)}]})
        (is (true? (mdb/with-worktree-scope worktree-id (workspaces/workspace-mode?))))
        (is (false? (workspaces/workspace-mode?)))))))

(deftest healthcheck-tests-the-worktrees-own-details-test
  (testing "GET /api/database/:id/healthcheck in a worktree whose own login no longer works"
    (worktree.tu/with-worktree [worktree-id]
      (let [status (fn [connection-type worktree-id]
                     (:status (mt/user-http-request :crowberto :get 200
                                                    (format "database/%d/healthcheck?connection-type=%s"
                                                            (mt/id) connection-type)
                                                    (worktree.tu/worktree-request-options worktree-id))))]
        (own-workspace! worktree-id "ws_tree" (guest-details))
        (is (= "ok" (status "default" worktree-id)))
        (mdb/with-worktree-scope worktree-id
          (t2/update! :model/WorkspaceInstanceDatabase {:database_id (mt/id)} {:details (wrong-password-details)}))
        (testing "reports an error for every connection type"
          (is (= "error" (status "default" worktree-id)))
          (is (= "error" (status "write-data" worktree-id))))
        (testing "and is ok in the default worktree"
          (is (= "ok" (status "default" mdb/default-worktree-id))))))))

(deftest post-current-in-the-default-worktree-refuses-a-schema-in-use-test
  (mt/with-temp [:model/Database {database-id :id} {:engine :h2 :details (:details (mt/db))}]
    (worktree.tu/with-worktree [worktree-id]
      (mdb/with-worktree-scope worktree-id
        (ws/set-worktree-workspace! [{:database_id database-id :schema "ws_a" :details (guest-details)}]))
      (let [post (fn [status schema]
                   (mt/user-http-request :crowberto :post status "ee/workspace-instance/current"
                                         {:databases [{:database_id database-id :schema schema}]}))]
        (testing "POST in the default worktree refuses a schema that a worktree writes to for the database"
          (post 400 "ws_a"))
        (testing "and does not make the instance a workspace"
          (is (nil? (ws/current-workspace))))
        (testing "it accepts a free schema"
          (post 200 "ws_main")
          (is (= {:databases {database-id "ws_main"}} (ws/current-workspace))))))))

(defn- post-current
  "`POST /current` in the worktree with `worktree-id`, to write to `schema` of the test Database."
  [worktree-id status schema]
  (apply mt/user-http-request :crowberto :post status "ee/workspace-instance/current"
         (if (= mdb/default-worktree-id worktree-id)
           [{:databases [{:database_id (mt/id) :schema schema}]}]
           [(worktree.tu/worktree-request-options worktree-id)
            {:databases [{:database_id (mt/id) :schema schema :details (guest-details)}]}])))

(deftest schemas-that-differ-in-case-are-one-schema-test
  (testing "a warehouse can ignore case in the name of a schema, so no two workspaces take names that differ only in it"
    (worktree.tu/with-worktree [tree-a]
      (worktree.tu/with-worktree [tree-b]
        (post-current tree-a 200 "mb__isolation_Tree")
        (is (re-find #"mb__isolation_tREE " (post-current tree-b 400 "mb__isolation_tREE")))
        (post-current mdb/default-worktree-id 400 "MB__isolation_tree")
        (testing "a worktree keeps its own, and a name can have upper-case letters"
          (post-current tree-a 200 "mb__isolation_tree")
          (post-current tree-b 200 "mb__isolation_Other"))))))

(deftest a-schema-name-that-the-warehouse-cuts-is-refused-test
  (testing "PostgreSQL keeps 63 bytes of a name, so two longer names can name one schema"
    (mt/with-temp [:model/Database {database-id :id} {:engine :postgres, :details {}}]
      (let [post (fn [status schema]
                   (mt/user-http-request :crowberto :post status "ee/workspace-instance/current"
                                         {:databases [{:database_id database-id :schema schema}]}))
            name-of (fn [n] (apply str "mb__isolation_" (repeat (- n 14) "x")))]
        (is (re-find #"longer than the 63 bytes" (post 400 (name-of 64))))
        (is (re-find #"longer than the 63 bytes" (post 400 (str (name-of 61) "éx")))
            "the limit counts bytes")
        (is (nil? (ws/current-workspace)))
        (post 200 (name-of 63))
        (testing "PUT /api/database/:id refuses it too"
          (is (re-find #"longer than the 63 bytes"
                       (str (mt/user-http-request :crowberto :put 400 (str "database/" database-id)
                                                  {:settings {:database-workspace-schema (name-of 64)}})))))))
    (testing "in a worktree too"
      (worktree.tu/with-worktree [worktree-id]
        (is (re-find #"longer than the \d+ bytes"
                     (post-current worktree-id 400 (apply str "mb__isolation_" (repeat 300 "x")))))))))

(deftest put-database-refuses-the-schema-of-a-worktree-test
  (mt/with-temp-vals-in-db :model/Database (mt/id) {:settings {}}
    (worktree.tu/with-worktree [worktree-id]
      (post-current worktree-id 200 "mb__isolation_tree")
      (let [put    (fn [status body]
                     (mt/user-http-request :crowberto :put status (str "database/" (mt/id)) body))
            schema (fn [value] {:settings {:database-workspace-schema value}})
            stored #(get-in (t2/select-one :model/Database :id (mt/id)) [:settings :database-workspace-schema])]
        (testing "PUT /api/database/:id refuses the schema that a worktree's workspace writes to, as POST /current does"
          (doseq [value ["mb__isolation_tree" " mb__isolation_tree " "mb__isolation_TREE"]]
            (is (re-find #"Another workspace already writes to schema" (str (put 400 (schema value)))))
            (is (nil? (stored)))))
        (testing "it accepts a free schema, and stores it trimmed"
          (put 200 (schema " mb__isolation_main "))
          (is (= "mb__isolation_main" (stored))))
        (testing "it still drops the schema"
          (put 200 (schema nil))
          (is (nil? (stored))))))))

(deftest config-file-refuses-the-schema-of-a-worktree-test
  (mt/with-premium-features #{:workspaces :config-text-file}
    (mt/with-temp [:model/Database {database-id :id database-name :name} {:engine :h2 :details (:details (mt/db))}]
      (worktree.tu/with-worktree [worktree-id]
        (mdb/with-worktree-scope worktree-id
          (ws/set-worktree-workspace! [{:database_id database-id :schema "ws_tree" :details (guest-details)}]))
        (let [init!  (fn [schema]
                       (advanced-config.file.i/initialize-section!
                        :databases
                        [{:name     database-name
                          :engine   "h2"
                          :details  (:details (mt/db))
                          :settings {:database-workspace-schema schema}}]))
              stored #(get-in (t2/select-one :model/Database :id database-id) [:settings :database-workspace-schema])]
          (binding [driver.settings/*allow-testing-h2-connections* true]
            (testing "the databases section of config.yml refuses the schema that a worktree's workspace writes to"
              (is (thrown-with-msg? ExceptionInfo #"Another workspace already writes to schema" (init! " ws_tree ")))
              (is (nil? (stored))))
            (testing "it takes a free one, and stores it trimmed"
              (init! " ws_main ")
              (is (= "ws_main" (stored))))))))))

(deftest the-schema-of-an-instance-that-is-no-workspace-is-free-test
  (mt/with-temp-vals-in-db :model/Database (mt/id) {:settings {}}
    (worktree.tu/with-worktree [worktree-id]
      (post-current mdb/default-worktree-id 200 "mb__isolation_x")
      (testing "while the instance is a workspace, a worktree cannot take its schema"
        (post-current worktree-id 400 "mb__isolation_x"))
      (mt/user-http-request :crowberto :delete 204 "ee/workspace-instance/current")
      (testing "after DELETE /current, which leaves the setting in place, it can"
        (is (= "mb__isolation_x"
               (get-in (t2/select-one :model/Database :id (mt/id)) [:settings :database-workspace-schema])))
        (post-current worktree-id 200 "mb__isolation_x"))
      (testing "and then nothing makes the instance a workspace again with that schema"
        (doseq [[path turn-on!] {"the setting"  #(mt/user-http-request :crowberto :put 400 "setting/workspaces-enabled"
                                                                       {:value true})
                                 "POST /current" #(post-current mdb/default-worktree-id 400 "mb__isolation_x")
                                 "the removed setting"
                                 #(mt/with-temporary-setting-values
                                    [workspaces-enabled nil
                                     instance-workspace {:databases {(mt/id) {:output {:schema "mb__isolation_x"}}}}]
                                    (is (thrown-with-msg? ExceptionInfo #"Another workspace already writes to schema"
                                                          (ws/translate-instance-workspace-setting!))))}]
          (testing path
            (turn-on!)
            (is (false? (ws.settings/workspaces-enabled))))))
      (testing "a write that leaves the Database's stored schema as it is passes"
        (mt/user-http-request :crowberto :put 200 (str "database/" (mt/id))
                              {:settings {:database-workspace-schema "mb__isolation_x"}}))
      (testing "another schema makes the instance a workspace"
        (post-current mdb/default-worktree-id 200 "mb__isolation_y")
        (is (true? (ws.settings/workspaces-enabled)))))))

(deftest post-current-tests-the-connection-test
  (worktree.tu/with-worktree [worktree-id]
    (let [opts (worktree.tu/worktree-request-options worktree-id)]
      (own-workspace! worktree-id "ws_tree" (guest-details))
      (testing "POST in a worktree refuses details that do not connect, with the driver's reason"
        (is (= "Looks like the Username or Password is incorrect."
               (mt/user-http-request :crowberto :post 400 "ee/workspace-instance/current" opts
                                     {:databases [{:database_id (mt/id)
                                                   :schema      "mb__isolation_other"
                                                   :details     (wrong-password-details)}]}))))
      (testing "and keeps the workspace the worktree had"
        (is (= {:data {:databases [{:database_id (mt/id) :schema "ws_tree"}]}}
               (mt/user-http-request :crowberto :get 200 "ee/workspace-instance/current" opts)))
        (is (= "GUEST" (mdb/with-worktree-scope worktree-id (connection-user))))))))

(deftest delete-current-in-a-worktree-test
  (worktree.tu/with-worktree [worktree-id]
    (own-workspace! worktree-id "ws_tree" (guest-details))
    (ws/set-instance-workspace! {(mt/id) "ws_main"})
    (mt/user-http-request :crowberto :delete 204 "ee/workspace-instance/current"
                          (worktree.tu/worktree-request-options worktree-id))
    (testing "DELETE in a worktree deletes only that worktree's workspace"
      (is (nil? (mdb/with-worktree-scope worktree-id
                  (ws/db-workspace-namespace-of-worktree (mt/id)))))
      (is (true? (ws.settings/workspaces-enabled)))
      (is (= {:schema "ws_main"} (ws/db-workspace-namespace (mt/id)))))))

(deftest namespace-and-mode-follow-the-worktree-test
  (worktree.tu/with-worktree [owner-id]
    (worktree.tu/with-worktree [reader-id]
      (own-workspace! owner-id "ws_tree" (guest-details))
      (testing "the worktree that owns a workspace writes to its own schema, and is in workspace mode"
        (mdb/with-worktree-scope owner-id
          (is (= {:schema "ws_tree"} (ws/db-workspace-namespace (mt/id))))
          (is (= owner-id (workspaces/workspace-worktree-id (mt/id))))
          (is (true? (ws/workspace-mode?)))))
      (testing "the default worktree and a worktree with no workspace use the default worktree's"
        (doseq [worktree-id [mdb/default-worktree-id reader-id]]
          (mdb/with-worktree-scope worktree-id
            (is (nil? (ws/db-workspace-namespace (mt/id))))
            (is (= mdb/default-worktree-id (workspaces/workspace-worktree-id (mt/id))))
            (is (false? (ws/workspace-mode?)))))
        (ws/set-instance-workspace! {(mt/id) "ws_main"})
        (mdb/with-worktree-scope reader-id
          (is (= {:schema "ws_main"} (ws/db-workspace-namespace (mt/id))))
          (is (true? (ws/workspace-mode?))))))))

(defn- effective-details
  "The details of a connection for `database` in the current context, without the keys Metabase adds for itself."
  [database]
  (dissoc (driver.conn/effective-details database)
          ::driver.conn/connection-pool-type ::driver.conn/database-id ::driver.conn/worktree-id))

(deftest effective-details-are-the-worktrees-own-test
  (worktree.tu/with-worktree [owner-id]
    (worktree.tu/with-worktree [reader-id]
      (own-workspace! owner-id "ws_tree" (guest-details))
      (let [own-details   (assoc (:details (mt/db)) :only-the-database-has "this")
            admin-details {:only-the-admin-connection-has "that"}
            database      (assoc (driver.u/lib-database (mt/id))
                                 :details own-details
                                 :admin-details admin-details)]
        (testing "in the worktree that owns a workspace, a connection of any type uses its details and nothing else"
          (mdb/with-worktree-scope owner-id
            (is (= (guest-details) (effective-details database)))
            (driver.conn/with-admin-connection
              (is (= (guest-details) (effective-details database)))
              (is (= :default (::driver.conn/connection-pool-type (driver.conn/effective-details database)))))))
        (testing "elsewhere a connection uses the Database's own details, with those of its connection type"
          (doseq [worktree-id [mdb/default-worktree-id reader-id]]
            (mdb/with-worktree-scope worktree-id
              (is (= own-details (effective-details database)))
              (driver.conn/with-admin-connection
                (is (= (merge own-details admin-details) (effective-details database)))
                (is (= :admin (::driver.conn/connection-pool-type (driver.conn/effective-details database))))))))))))

(defn- with-counted-details-reads
  "Call `thunk` with each read of the worktree's details counted, and with `answers`, a function of the read's
  number (from 1), giving the details each read returns, or the stored details when it returns `::stored`. Returns
  `[result reads]`."
  [answers thunk]
  (let [reads  (atom 0)
        stored (mt/original-fn #'driver.conn/worktree-workspace-details)]
    (mt/with-dynamic-fn-redefs [driver.conn/worktree-workspace-details
                                (fn [database-id]
                                  (let [answer (answers (swap! reads inc))]
                                    (if (= ::stored answer) (stored database-id) answer)))]
      [(thunk) @reads])))

(deftest one-read-of-the-worktrees-details-per-connection-test
  (worktree.tu/with-worktree [owner-id]
    (own-workspace! owner-id "ws_tree" (guest-details))
    (let [database (driver.u/lib-database (mt/id))]
      (testing "a write connection's check and details come from one read of the worktree's details: when the details
                go after the first read, the connection still uses them, not the Database's own details"
        (mdb/with-worktree-scope owner-id
          (driver.conn/with-transform-run
            (driver.conn/with-write-connection
              (is (= [(guest-details) 1]
                     (with-counted-details-reads #(when (= 1 %) (guest-details))
                       (fn [] (effective-details database)))))))))
      (mdb/with-worktree-scope owner-id
        (testing "a new pool of the worktree logs in with the details of the first read, which its key, route and name
                  follow"
          (let [[data-source] (with-counted-details-reads #(when (= 1 %) (guest-details)) pool)]
            (is (= "GUEST" (-> (jdbc/query {:datasource data-source} ["SELECT CURRENT_USER() AS u"]) first :u)))
            (is (identical? data-source (pool)))
            (is (= (pool-name (guest-details) owner-id) (pool-data-source-name data-source)))))
        (testing "a lookup of the worktree's pool reads its details once"
          (is (= 1 (second (with-counted-details-reads (constantly ::stored) pool)))))))))

(deftest each-pool-has-a-name-of-its-own-test
  (worktree.tu/with-worktree [tree-a]
    (worktree.tu/with-worktree [tree-b]
      (own-workspace! tree-a "ws_a" (guest-details))
      (own-workspace! tree-b "ws_b" (guest-details))
      (testing "the pools of two worktrees with the same details, and of the Database, have names of their own, so
                their metrics do not replace each other's"
        (is (= [(pool-name (:details (mt/db)) nil)
                (pool-name (guest-details) tree-a)
                (pool-name (guest-details) tree-b)]
               [(pool-data-source-name (pool))
                (pool-data-source-name (mdb/with-worktree-scope tree-a (pool)))
                (pool-data-source-name (mdb/with-worktree-scope tree-b (pool)))])))
      (testing "a transform pool of a worktree keeps its suffix"
        (is (= (str (format "db-%d-h2-%s-transform" (mt/id) (:db (guest-details))) "-worktree-" tree-a)
               (mdb/with-worktree-scope tree-a
                 (driver.conn/with-transform-run
                   (driver.conn/with-transform-connection
                     (pool-data-source-name (pool)))))))))))

(deftest connections-use-the-worktrees-login-test
  (worktree.tu/with-worktree [owner-id]
    (worktree.tu/with-worktree [reader-id]
      (own-workspace! owner-id "ws_tree" (guest-details))
      (testing "a connection in the worktree that owns a workspace logs in as its user"
        (is (= "GUEST" (mdb/with-worktree-scope owner-id (connection-user)))))
      (testing "a connection elsewhere logs in as the Database's user"
        (doseq [worktree-id [mdb/default-worktree-id reader-id]]
          (is (not= "GUEST" (mdb/with-worktree-scope worktree-id (connection-user)))))))))

(deftest connection-pools-follow-the-worktree-test
  (worktree.tu/with-worktree [tree-a]
    (worktree.tu/with-worktree [tree-b]
      (own-workspace! tree-a "ws_a" (guest-details))
      (own-workspace! tree-b "ws_b" (other-guest-details))
      (let [canonical (pool)
            a         (mdb/with-worktree-scope tree-a (pool))
            b         (mdb/with-worktree-scope tree-b (pool))]
        (testing "each worktree gets a pool of its own, which it keeps"
          (is (not (identical? a b)))
          (is (identical? a (mdb/with-worktree-scope tree-a (pool))))
          (is (not (identical? canonical a))))
        (testing "the Database's own pool stays"
          (is (identical? canonical (pool))))))))

(deftest a-changed-workspace-closes-the-worktrees-pools-test
  (worktree.tu/with-worktree [tree-a]
    (worktree.tu/with-worktree [tree-b]
      (own-workspace! tree-a "ws_a" (guest-details))
      (own-workspace! tree-b "ws_b" (guest-details))
      (let [canonical (pool)
            a         (mdb/with-worktree-scope tree-a (pool))
            b         (mdb/with-worktree-scope tree-b (pool))]
        (testing "two worktrees with the same details do not share a pool"
          (is (not (identical? a b))))
        (testing "a new workspace for a worktree closes its pools, and no other pool"
          (own-workspace! tree-a "ws_a" (other-guest-details))
          (is (closed? a))
          (is (not (closed? b)))
          (is (not (closed? canonical)))
          (is (= "GUEST" (mdb/with-worktree-scope tree-a (connection-user)))))
        (testing "a deleted workspace closes the worktree's pools, and no other pool"
          (let [a (mdb/with-worktree-scope tree-a (pool))]
            (mdb/with-worktree-scope tree-a (ws/clear-current-workspace!))
            (is (closed? a))
            (is (not (closed? b)))
            (is (not (closed? canonical)))
            (is (identical? canonical (mdb/with-worktree-scope tree-a (pool))))))))))

(deftest an-unchanged-workspace-keeps-the-worktrees-pools-test
  (worktree.tu/with-worktree [worktree-id]
    (own-workspace! worktree-id "ws_tree" (guest-details))
    (let [before (mdb/with-worktree-scope worktree-id (pool))]
      (testing "the same workspace again keeps the worktree's pool, and the work on its connections"
        (own-workspace! worktree-id "ws_tree" (guest-details))
        (is (not (closed? before)))
        (is (identical? before (mdb/with-worktree-scope worktree-id (pool)))))
      (testing "other details close it"
        (own-workspace! worktree-id "ws_tree" (other-guest-details))
        (is (closed? before))))))

(deftest deleting-a-worktree-deletes-its-workspace-test
  (mt/with-additional-premium-features #{:remote-sync}
    (let [{worktree-id :id} (remote-sync-worktree/create-remote-sync-worktree! {:branch "ws-delete-test"})]
      (try
        (own-workspace! worktree-id "ws_tree" (guest-details))
        (testing "outside a transaction, so that a cache scope keeps the worktree's details"
          (is (not (mdb/in-transaction?))))
        (workspaces/with-workspace-cache
          (let [worktree-pool (mdb/with-worktree-scope worktree-id
                                (is (= {:schema "ws_tree"} (ws/db-workspace-namespace-of-worktree (mt/id))))
                                (pool))]
            (remote-sync-worktree/delete-remote-sync-worktrees! [worktree-id])
            (is (zero? (mdb/with-all-worktrees-scope (t2/count :model/WorkspaceInstanceDatabase))))
            (testing "the cache scope forgets the deleted worktree's details at once, and its pools close"
              (is (nil? (mdb/with-worktree-scope worktree-id (ws/db-workspace-namespace-of-worktree (mt/id)))))
              (is (closed? worktree-pool)))))
        (finally
          (when (t2/exists? :model/RemoteSyncWorktree :id worktree-id)
            (remote-sync-worktree/delete-remote-sync-worktrees! [worktree-id])))))))

(defn- do-with-committed-worktrees!
  "Call `f` with the ids of two worktrees made outside a transaction, so that a cache scope keeps their workspaces'
  details, as it does outside the tests."
  [f]
  (mt/with-additional-premium-features #{:remote-sync}
    (let [ids (mapv #(:id (remote-sync-worktree/create-remote-sync-worktree! {:branch (str "ws-cache-test-" %)}))
                    [1 2])]
      (try
        (is (not (mdb/in-transaction?)))
        (apply f ids)
        (finally
          (remote-sync-worktree/delete-remote-sync-worktrees! ids))))))

(defn- schemas-after-simultaneous-requests!
  "The output schemas of the test Database in the worktrees `tree-a` and `tree-b`, after two requests at once ask for
  `schema-a` and `schema-b`: the request in `tree-b` runs on a thread of its own while the one in `tree-a` tests its
  connection. The first request goes on after three seconds when the second one waits for it, as for a lock."
  [tree-a schema-a tree-b schema-b]
  (let [request! (fn [worktree-id schema]
                   (try
                     (own-workspace! worktree-id schema (guest-details))
                     (catch ExceptionInfo _)))
        started  (promise)
        ;; made before the redefinition, whose binding it must not inherit
        second!  (future
                   (deref started 20000 nil)
                   (request! tree-b schema-b))
        connect  (mt/original-fn #'warehouses/test-database-connection)]
    (mt/with-dynamic-fn-redefs [warehouses/test-database-connection (fn [& args]
                                                                      (deliver started true)
                                                                      (deref second! 3000 nil)
                                                                      (apply connect args))]
      (request! tree-a schema-a))
    (is (true? (deref started 0 false)) "premise: the first request tested its connection")
    (is (not= ::waiting (deref second! 60000 ::waiting)) "premise: the second request finished")
    (mapv #(mdb/with-worktree-scope % (:schema (ws/db-workspace-namespace-of-worktree (mt/id))))
          [tree-a tree-b])))

(deftest simultaneous-requests-do-not-share-a-schema-test
  (do-with-committed-worktrees!
   (fn [tree-a tree-b]
     (testing "two requests at once for two schemas both succeed"
       (is (= ["ws_a" "ws_b"] (schemas-after-simultaneous-requests! tree-a "ws_a" tree-b "ws_b"))))
     (testing "two requests at once for one schema give it to one worktree"
       (doseq [worktree-id [tree-a tree-b]]
         (mdb/with-worktree-scope worktree-id (ws/clear-current-workspace!)))
       (is (= 1 (count (filter #{"ws_shared"}
                               (schemas-after-simultaneous-requests! tree-a "ws_shared" tree-b "ws_shared")))))))))

(deftest a-request-waits-for-another-that-checked-its-schema-test
  (testing "a request for a schema that another one has checked and not yet stored waits, and is then refused"
    (do-with-committed-worktrees!
     (fn [tree-a tree-b]
       (let [request! (fn [worktree-id]
                        (try
                          (own-workspace! worktree-id "ws_shared" (guest-details))
                          :stored
                          (catch ExceptionInfo e
                            (:status-code (ex-data e)))))
             checked  (promise)
             second!  (future
                        (deref checked 20000 nil)
                        (request! tree-b))
             schemas  (mt/original-fn #'ws.db/output-schemas-of-other-worktrees)]
         (is (= :stored
                (mt/with-dynamic-fn-redefs [ws.db/output-schemas-of-other-worktrees
                                            (fn [& args]
                                              (let [result (apply schemas args)]
                                                (deliver checked true)
                                                (deref second! 2000 nil)
                                                result))]
                  (request! tree-a))))
         (is (= 400 (deref second! 60000 ::waiting))))))))

(deftest runs-of-two-worktrees-do-not-wait-for-each-other-test
  (do-with-committed-worktrees!
   (fn [tree-a tree-b]
     (own-workspace! tree-a "ws_a" (guest-details))
     (own-workspace! tree-b "ws_b" (guest-details))
     (let [record!   (fn [worktree-id thunk]
                       (mdb/with-worktree-scope worktree-id
                         (ws/do-in-unchanged-worktree-workspace (mt/id) (ws/worktree-workspace-id (mt/id)) thunk)))
           in-a      (promise)
           release-a (promise)
           a         (future (record! tree-a (fn []
                                               (deliver in-a true)
                                               (deref release-a 60000 ::timeout))))]
       (try
         (is (true? (deref in-a 20000 ::timeout)) "premise: a run in one worktree holds what it needs to record")
         (testing "while a run in one worktree records what it wrote, a run in another one does too"
           (is (= :recorded (deref (future (record! tree-b (constantly :recorded))) 20000 ::timeout))))
         (testing "but a change of its own workspace waits for it"
           (let [change! (future (mdb/with-worktree-scope tree-a (ws/clear-current-workspace!)) :changed)]
             (is (= ::waiting (deref change! 1000 ::waiting)))
             (deliver release-a :recorded)
             (is (= :recorded (deref a 20000 ::timeout)))
             (is (= :changed (deref change! 20000 ::timeout)))))
         (finally
           (deliver release-a ::stopped)))))))

(deftest a-run-waits-minutes-to-record-what-it-wrote-test
  (testing "the rows of the run are in the warehouse, so it does not give up as soon as a request does"
    (worktree.tu/with-worktree [worktree-id]
      (own-workspace! worktree-id "ws_tree" (guest-details))
      (let [options (atom nil)
            lock!   (mt/original-fn #'cluster-lock/do-with-cluster-lock)]
        (mt/with-dynamic-fn-redefs [cluster-lock/do-with-cluster-lock (fn [opts thunk]
                                                                        (reset! options opts)
                                                                        (lock! opts thunk))]
          (mdb/with-worktree-scope worktree-id
            (ws/do-in-unchanged-worktree-workspace (mt/id) (ws/worktree-workspace-id (mt/id)) (constantly nil))))
        (let [{:keys [timeout-seconds retry-config retry-transient?]} @options]
          (is (<= 300 (* (or timeout-seconds 1) (inc (:max-retries retry-config 4)))))
          (testing "nor when the app DB ends its wait for a row that another transaction holds"
            (is (true? retry-transient?))))))))

(defn- schema-and-reads
  "The output schema of the test Database in the workspace of the worktree with `worktree-id`, and the number of app-DB
  statements its read ran."
  [worktree-id]
  (mdb/with-worktree-scope worktree-id
    (t2/with-call-count [call-count]
      [(get-in (ws/current-workspace) [:databases (mt/id)]) (call-count)])))

(deftest a-request-reads-each-worktrees-details-once-test
  (do-with-committed-worktrees!
   (fn [tree-a tree-b]
     (own-workspace! tree-a "ws_a" (guest-details))
     (own-workspace! tree-b "ws_b" (guest-details))
     (testing "outside a request each lookup reads the details"
       (is (=? ["ws_a" pos-int?] (schema-and-reads tree-a)))
       (is (=? ["ws_a" pos-int?] (schema-and-reads tree-a))))
     (workspaces/with-workspace-cache
       (testing "in a request each worktree reads its own details once"
         (is (=? ["ws_a" pos-int?] (schema-and-reads tree-a)))
         (is (= ["ws_a" 0] (schema-and-reads tree-a)))
         (is (=? ["ws_b" pos-int?] (schema-and-reads tree-b)))
         (is (= ["ws_b" 0] (schema-and-reads tree-b))))
       (testing "a write of a worktree's details in the request drops what the request read"
         (own-workspace! tree-a "ws_a_2" (guest-details))
         (is (=? ["ws_a_2" pos-int?] (schema-and-reads tree-a))))
       (testing "a read that a write overtook keeps nothing"
         (let [read-rows (mt/original-fn #'ws.db/worktree-workspace-databases)]
           (mt/with-dynamic-fn-redefs [ws.db/worktree-workspace-databases
                                       (fn []
                                         (u/prog1 (read-rows)
                                           (workspace-instance-database/drop-cache!)))]
             (is (=? ["ws_b" pos-int?] (schema-and-reads tree-b)))))
         (is (=? ["ws_b" pos-int?] (schema-and-reads tree-b))))
       (testing "a write that another node makes during the request is not seen in it"
         (mdb/with-worktree-scope tree-b
           (t2/update! :model/WorkspaceInstanceDatabase {:database_id (mt/id)} {:output_schema "ws_b_2"}))
         (is (= ["ws_b" 0] (schema-and-reads tree-b)))))
     (testing "the next request, and a lookup outside a request, see that write"
       (is (=? ["ws_b_2" pos-int?] (schema-and-reads tree-b)))
       (workspaces/with-workspace-cache
         (is (=? ["ws_b_2" pos-int?] (schema-and-reads tree-b))))))))

(deftest an-api-request-reads-a-worktrees-details-once-test
  (do-with-committed-worktrees!
   (fn [tree-a _tree-b]
     (own-workspace! tree-a "PUBLIC" (guest-details))
     (let [reads     (atom 0)
           read-rows (mt/original-fn #'ws.db/worktree-workspace-databases)]
       (mt/with-dynamic-fn-redefs [ws.db/worktree-workspace-databases (fn [] (swap! reads inc) (read-rows))]
         (is (=? {:status "completed"}
                 (mt/user-http-request :crowberto :post 202 "dataset" (worktree.tu/worktree-request-options tree-a)
                                       (mt/native-query {:query "SELECT 1"})))))
       (testing "a query, which looks the details up many times, reads them once"
         (is (= 1 @reads)))))))

(deftest a-worktree-sees-another-nodes-first-remapping-at-once-test
  (testing "a worktree with a workspace of its own reads its remappings past this node's cache of the Databases with
            remappings, so a remapping that another node just wrote is used at once"
    (do-with-committed-worktrees!
     (fn [tree _tree-b]
       (own-workspace! tree "ws_tree" (guest-details))
       (table-remapping/invalidate-database-ids!)
       (is (not (contains? (table-remapping/worktrees-with-remappings-by-database) (mt/id)))
           "premise: this node's cache has no remapping for the Database")
       ;; a plain HoneySQL insert skips the model hooks, as another node's insert does
       (mdb/with-worktree-scope tree
         (t2/query-one {:insert-into (t2/table-name :model/TableRemapping)
                        :values      [{:database_id     (mt/id)
                                       :from_db         ""
                                       :from_schema     "PUBLIC"
                                       :from_table_name "VENUES"
                                       :to_db           ""
                                       :to_schema       "ws_tree"
                                       :to_table_name   "PUBLIC__VENUES"
                                       :created_at      [:now]}]}))
       (is (not (contains? (table-remapping/worktrees-with-remappings-by-database) (mt/id)))
           "premise: this node's cache still misses the row")
       (mdb/with-worktree-scope tree
         (is (= {:db "" :schema "ws_tree" :table "PUBLIC__VENUES"}
                (ws.remapping/get-mapping (mt/id) {:db "" :schema "PUBLIC" :table "VENUES"}))))))))

(deftest workspace-writes-run-a-fixed-number-of-statements-test
  (mt/with-temp [:model/Database {db-1 :id} {}
                 :model/Database {db-2 :id} {}
                 :model/Database {db-3 :id} {}]
    (let [rows       (fn [& db-ids] (mapv #(hash-map :database_id % :output_schema "ws" :details {:db "mem:x"}) db-ids))
          statements (fn [thunk] (t2/with-call-count [call-count] (thunk) (call-count)))]
      (worktree.tu/with-worktree [worktree-id]
        (mdb/with-worktree-scope worktree-id
          (let [replace-count (fn [db-ids]
                                (statements #(workspace-instance-database/replace-worktree-workspace-databases!
                                              (apply rows db-ids))))
                counts        (fn [db-ids]
                                (workspace-instance-database/delete-worktree-workspace-databases!)
                                {:new (replace-count db-ids), :same-schemas (replace-count db-ids)})]
            (testing "replacing a worktree's workspace runs as many statements for three Databases as for one"
              (is (= (counts [db-1]) (counts [db-1 db-2 db-3])))))
          (testing "deleting it runs as many statements for three Databases as for one"
            (is (= (statements workspace-instance-database/delete-worktree-workspace-databases!)
                   (do (workspace-instance-database/replace-worktree-workspace-databases! (rows db-1 db-2 db-3))
                       (statements workspace-instance-database/delete-worktree-workspace-databases!)))))))
      (testing "the default worktree has no rows to write"
        (is (thrown-with-msg? ExceptionInfo #"Only a worktree other than the default one"
                              (workspace-instance-database/replace-worktree-workspace-databases! (rows db-1))))
        (is (thrown-with-msg? ExceptionInfo #"Only a worktree other than the default one"
                              (workspace-instance-database/delete-worktree-workspace-databases!)))))))

(deftest a-workspace-that-takes-another-schema-keeps-its-pool-test
  (testing "the pool of a worktree stays open when its workspace takes another schema with the same details"
    (worktree.tu/with-worktree [worktree-id]
      (own-workspace! worktree-id "ws_a" (guest-details))
      (let [before (mdb/with-worktree-scope worktree-id (pool))]
        (own-workspace! worktree-id "ws_b" (guest-details))
        (is (identical? before (mdb/with-worktree-scope worktree-id (pool))))
        (testing "and is replaced when the details change"
          (own-workspace! worktree-id "ws_b" (other-guest-details))
          (is (not (identical? before (mdb/with-worktree-scope worktree-id (pool))))))))))

(deftest a-workspace-keeps-its-number-while-it-keeps-its-schema-test
  (worktree.tu/with-worktree [worktree-id]
    (let [number (fn [schema details]
                   (own-workspace! worktree-id schema details)
                   (mdb/with-worktree-scope worktree-id
                     (ws/worktree-workspace-id (mt/id))))
          first-number (number "ws_a" (guest-details))]
      (testing "the workspace for a Database has one number while its schema stays, whatever its details"
        (is (pos-int? first-number))
        (is (= first-number (number " ws_a " (other-guest-details))))
        (is (= (other-guest-details)
               (mdb/with-worktree-scope worktree-id (driver.conn/worktree-workspace-details (mt/id))))))
      (testing "and another one after it had another schema, or was deleted"
        (let [moved (do (number "ws_b" (guest-details))
                        (number "ws_a" (guest-details)))]
          (is (not= first-number moved))
          (mdb/with-worktree-scope worktree-id (ws/clear-current-workspace!))
          (is (nil? (mdb/with-worktree-scope worktree-id (ws/worktree-workspace-id (mt/id)))))
          (is (not (contains? #{first-number moved} (number "ws_a" (guest-details))))))))))

(deftest key-rotation-encrypts-the-details-again-test
  (mt/with-temp-empty-app-db [_conn :h2]
    (mt/with-additional-premium-features #{:remote-sync}
      (let [details     {:db "mem:rotation" :password "a secret"}
            ;; the key is set before the setup, so that the app DB is not set up under a key of the environment
            worktree-id (encryption-test/with-secret-key "ABCDEFGH12345678"
                          (mdb/setup-db! :create-sample-content? false)
                          (let [database-id (t2/insert-returning-pk! :model/Database
                                                                     {:name "rotation" :engine :h2 :details {}})
                                {:keys [id]} (remote-sync-worktree/create-remote-sync-worktree! {:branch "rotation"})]
                            (mdb/with-worktree-scope id
                              (t2/insert! :model/WorkspaceInstanceDatabase
                                          {:database_id database-id :output_schema "ws_tree" :details details}))
                            (mdb.encryption/encrypt-db (mdb/db-type) (mdb/data-source) "ABCDEFGH12345679")
                            id))]
        (encryption-test/with-secret-key "ABCDEFGH12345679"
          (is (= details
                 (mdb/with-worktree-scope worktree-id
                   (t2/select-one-fn :details :model/WorkspaceInstanceDatabase)))))))))

;;; --------------------------------------------- Remappings of a worktree ---------------------------------------------

(def ^:private orders {:db "" :schema "PUBLIC" :table "ORDERS"})

(defn- copy-in [schema] {:db "" :schema schema :table "PUBLIC__ORDERS"})

(defn- remappings
  "The remappings of the test Database that a read in the worktree with `worktree-id` follows."
  [worktree-id]
  (mdb/with-worktree-scope worktree-id
    (ws.remapping/remappings-for-db (mt/id))))

(defn- add-remapping! [worktree-id schema]
  (mdb/with-worktree-scope worktree-id
    (ws.table-remapping/add-mapping! (mt/id) orders (copy-in schema))))

(defmacro ^:private with-clean-remappings
  "Run `body` with no remappings of the test Database before and after it, in every worktree: a model cleanup works in
  the worktree of its thread only."
  [& body]
  `(try
     (mdb/with-all-worktrees-scope (t2/delete! :model/TableRemapping :database_id (mt/id)))
     ~@body
     (finally
       (mdb/with-all-worktrees-scope (t2/delete! :model/TableRemapping :database_id (mt/id))))))

(deftest remappings-follow-the-worktree-test
  (with-clean-remappings
    (worktree.tu/with-worktree [owner-id]
      (worktree.tu/with-worktree [reader-id]
        (own-workspace! owner-id "ws_tree" (guest-details))
        (ws/set-instance-workspace! {(mt/id) "ws_main"})
        (add-remapping! mdb/default-worktree-id "ws_main")
        (add-remapping! owner-id "ws_tree")
        (testing "the worktree that owns a workspace reads its own remapping"
          (is (= {orders (copy-in "ws_tree")} (remappings owner-id))))
        (testing "the default worktree and a worktree that owns no workspace read the default worktree's"
          (is (= {orders (copy-in "ws_main")} (remappings mdb/default-worktree-id)))
          (is (= {orders (copy-in "ws_main")} (remappings reader-id))))
        (testing "a read in every worktree at once reads the default worktree's"
          (is (= {orders (copy-in "ws_main")}
                 (mdb/with-all-worktrees-scope (ws.remapping/remappings-for-db (mt/id))))))
        (testing "each worktree keeps its own row for the same canonical table"
          (is (= #{[mdb/default-worktree-id "ws_main"] [owner-id "ws_tree"]}
                 (mdb/with-all-worktrees-scope
                   (t2/select-fn-set (juxt :worktree_id :to_schema) [:table_remapping :worktree_id :to_schema]
                                     :database_id (mt/id))))))))))

(deftest a-worktrees-remappings-cost-the-default-worktree-nothing-test
  (with-clean-remappings
    (worktree.tu/with-worktree [owner-id]
      (worktree.tu/with-worktree [reader-id]
        (own-workspace! owner-id "ws_tree" (guest-details))
        (add-remapping! owner-id "ws_tree")
        (mt/with-dynamic-fn-redefs [mdb/in-transaction? (constantly false)]
          (try
            (doseq [worktree-id [mdb/default-worktree-id reader-id]]
              (mdb/with-worktree-scope worktree-id
                (workspaces/with-workspace-cache
                  (table-remapping/invalidate-database-ids!)
                  (is (false? (ws.remapping/enabled-for-db? (mt/id))))
                  (t2/with-call-count [call-count]
                    (is (false? (ws.remapping/enabled-for-db? (mt/id))))
                    (is (= {} (ws.remapping/remappings-for-db (mt/id))))
                    (is (zero? (call-count))
                        "a worktree that reads the production tables does not look for remappings again")))))
            (finally
              (table-remapping/invalidate-database-ids!))))))))

(deftest remappings-by-database-read-every-worktree-test
  (with-clean-remappings
    (worktree.tu/with-worktree [owner-id]
      (own-workspace! owner-id "ws_tree" (guest-details))
      (add-remapping! owner-id "ws_tree")
      (table-remapping/invalidate-database-ids!)
      (testing "the Database is known to have remappings, and in which worktree, wherever the cache is filled"
        (is (= #{owner-id}
               (get (mdb/with-default-worktree-scope (table-remapping/worktrees-with-remappings-by-database)) (mt/id))))))))

(deftest sync-hides-the-copies-of-every-worktree-test
  (with-clean-remappings
    (worktree.tu/with-worktree [owner-id]
      (own-workspace! owner-id "ws_tree" (guest-details))
      (add-remapping! owner-id "ws_tree")
      (testing "sync, which runs in the default worktree, makes no Table of a worktree's copy"
        (is (= #{{:schema "PUBLIC" :name "ORDERS"}}
               (mdb/with-default-worktree-scope
                 (ws.table-remapping/filter-workspace-side-tables
                  #{{:schema "PUBLIC" :name "ORDERS"} {:schema "ws_tree" :name "PUBLIC__ORDERS"}}
                  (mt/id)))))))))

(deftest a-changed-workspace-deletes-the-worktrees-remappings-test
  (with-clean-remappings
    (worktree.tu/with-worktree [owner-id]
      (worktree.tu/with-worktree [other-id]
        (own-workspace! owner-id "ws_tree" (guest-details))
        (own-workspace! other-id "ws_other" (guest-details))
        (add-remapping! mdb/default-worktree-id "ws_main")
        (add-remapping! owner-id "ws_tree")
        (add-remapping! other-id "ws_other")
        (testing "the same schema keeps the worktree's remappings"
          (own-workspace! owner-id "ws_tree" (other-guest-details))
          (is (= {orders (copy-in "ws_tree")} (remappings owner-id))))
        (testing "another schema deletes the worktree's remappings of the database, and no other worktree's"
          (own-workspace! owner-id "ws_tree_2" (guest-details))
          (is (= {} (remappings owner-id)))
          (is (= {orders (copy-in "ws_other")} (remappings other-id)))
          (is (= {orders (copy-in "ws_main")} (remappings mdb/default-worktree-id))))
        (testing "a deleted workspace deletes the worktree's remappings, and no other worktree's"
          (mdb/with-worktree-scope other-id (ws/clear-current-workspace!))
          (is (zero? (mdb/with-worktree-scope other-id (t2/count :model/TableRemapping :database_id (mt/id)))))
          (is (= {orders (copy-in "ws_main")} (remappings mdb/default-worktree-id))))))))

(defn- remapping-rows
  "The remappings of the test Database in every worktree, as `[worktree-id to-schema]`."
  []
  (mdb/with-all-worktrees-scope
    (t2/select-fn-set (juxt :worktree_id :to_schema) [:table_remapping :worktree_id :to_schema]
                      :database_id (mt/id))))

(defn- do-with-instance-and-worktree-remappings!
  "Call `f` with the id of a worktree, with the test Database a workspace of the instance (schema `ws_main`) and of
  that worktree (schema `ws_tree`), each with a remapping of its own."
  [f]
  (with-clean-remappings
    (worktree.tu/with-worktree [worktree-id]
      (own-workspace! worktree-id "ws_tree" (guest-details))
      (ws/set-instance-workspace! {(mt/id) "ws_main"})
      (add-remapping! mdb/default-worktree-id "ws_main")
      (add-remapping! worktree-id "ws_tree")
      (f worktree-id))))

(deftest instance-cleanups-delete-the-default-worktrees-remappings-test
  (testing "a cleanup of the instance's workspace deletes the default worktree's remappings and keeps the worktree's"
    (testing "when workspace mode is turned off"
      (do-with-instance-and-worktree-remappings!
       (fn [worktree-id]
         (mdb/with-worktree-scope worktree-id (ws.settings/workspaces-enabled! false))
         (is (= #{[worktree-id "ws_tree"]} (remapping-rows))))))
    (testing "when an update of the Database, which only the default worktree can make, changes its workspace schema"
      (do-with-instance-and-worktree-remappings!
       (fn [worktree-id]
         (mt/user-http-request :crowberto :put 200 (str "database/" (mt/id))
                               (worktree.tu/worktree-request-options mdb/default-worktree-id)
                               {:settings {:database-workspace-schema "ws_main_2"}})
         (is (= #{[worktree-id "ws_tree"]} (remapping-rows))))))
    (testing "when the instance's workspace gets another schema"
      (do-with-instance-and-worktree-remappings!
       (fn [worktree-id]
         (mdb/with-worktree-scope worktree-id (ws/set-instance-workspace! {(mt/id) "ws_main_2"}))
         (is (= #{[worktree-id "ws_tree"]} (remapping-rows))))))
    (testing "when a workspace database that writes to the schema is deprovisioned"
      (do-with-instance-and-worktree-remappings!
       (fn [worktree-id]
         (mdb/with-worktree-scope worktree-id
           (ws.remapping-cleanup/clear-mappings-for-iso! (mt/db) (mt/id) "ws_main"))
         (is (= #{[worktree-id "ws_tree"]} (remapping-rows))))))))

;;; --------------------------------------------- Cached results --------------------------------------------------

(deftest cached-results-follow-the-worktree-test
  (worktree.tu/with-worktree [owner-id]
    (worktree.tu/with-worktree [reader-id]
      (own-workspace! owner-id "ws_tree" (guest-details))
      (cache-test/with-mock-cache! [save-chan]
        (let [run-query (fn [worktree-id]
                          (mdb/with-worktree-scope worktree-id
                            (#'cache-test/run-query :database (mt/id))))]
          (testing "a result cached in the default worktree is served there and in a worktree that reads through it"
            (is (= :not-cached (run-query mdb/default-worktree-id)))
            (mt/wait-for-result save-chan)
            (is (= :cached (run-query mdb/default-worktree-id)))
            (is (= :cached (run-query reader-id))))
          (testing "it is not served in a worktree that is a workspace of its own for the database"
            (is (= :not-cached (run-query owner-id)))
            (mt/wait-for-result save-chan)
            (is (= :cached (run-query owner-id))))
          (testing "a result cached in such a worktree is not served once the worktree has other details"
            (own-workspace! owner-id "ws_tree" (other-guest-details))
            (is (= :not-cached (run-query owner-id)))))))))

;;; ------------------------------------------------ Transform runs -------------------------------------------------

(deftest transform-connections-need-the-worktrees-own-details-test
  (worktree.tu/with-worktree [owner-id]
    (worktree.tu/with-worktree [reader-id]
      (own-workspace! owner-id "ws_tree" (guest-details))
      (let [database (driver.u/lib-database (mt/id))]
        (testing "in a transform run, the worktree that owns a workspace for the database opens transform connections
                  with its details"
          (mdb/with-worktree-scope owner-id
            (driver.conn/with-transform-run
              (driver.conn/with-transform-connection
                (is (= (guest-details) (effective-details database)))
                (is (= :transform (::driver.conn/connection-pool-type (driver.conn/effective-details database))))
                (is (= "GUEST" (connection-user)))))))
        (testing "outside a transform run it is refused one"
          (mdb/with-worktree-scope owner-id
            (is (thrown-with-msg? ExceptionInfo #"only a transform can write to a database"
                                  (driver.conn/with-transform-connection :written)))))
        (testing "a worktree with no workspace of its own for the database is refused a transform connection to it"
          (mdb/with-worktree-scope reader-id
            (driver.conn/with-transform-run
              (driver.conn/with-transform-connection
                (is (thrown-with-msg? ExceptionInfo #"only a transform can write to a database"
                                      (driver.conn/effective-details database)))))))
        (testing "the default worktree opens transform connections as on master"
          (driver.conn/with-transform-connection
            (is (= (:details (mt/db)) (effective-details database)))))
        (testing "write connections stay refused outside the default worktree, except in a transform run"
          (mdb/with-worktree-scope owner-id
            (is (thrown-with-msg? ExceptionInfo #"only a transform can write to a database"
                                  (driver.conn/with-write-connection :written)))))
        (testing "a transform run writes with the details of the worktree that owns a workspace for the database"
          (mdb/with-worktree-scope owner-id
            (driver.conn/with-transform-run
              (driver.conn/with-write-connection
                (is (= (guest-details) (effective-details database)))
                (is (= "GUEST" (connection-user)))))))
        (testing "a transform run in a worktree with no workspace of its own for the database can not write to it"
          (mdb/with-worktree-scope reader-id
            (driver.conn/with-transform-run
              (driver.conn/with-write-connection
                (is (thrown-with-msg? ExceptionInfo #"only a transform can write to a database"
                                      (driver.conn/effective-details database)))))))))))

(defn- insert-transform!
  "Insert a transform of the test Database in the worktree this thread works in."
  [transform-name]
  (t2/insert-returning-instance! :model/Transform
                                 {:name   transform-name
                                  :source {:type :query :query (lib/native-query (mt/metadata-provider) "SELECT 1 AS X")}
                                  :target {:type :table :schema "PUBLIC" :name "WORKTREE_RUN"}}))

(defn- insert-and-check-can-run!
  "Whether a new transform of the test Database can run in the worktree with `worktree-id`."
  [worktree-id]
  (mdb/with-worktree-scope worktree-id
    (let [transform (insert-transform! (str "can-run-" worktree-id))]
      (mt/with-model-cleanup [:model/Transform]
        (mt/with-current-user (mt/user->id :crowberto)
          (:can_run (t2/hydrate transform :can_run)))))))

(deftest can-run-follows-the-worktrees-workspace-test
  (mt/with-premium-features #{:workspaces :transforms-basic}
    (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
      (worktree.tu/with-worktree [owner-id]
        (worktree.tu/with-worktree [reader-id]
          (own-workspace! owner-id "ws_tree" (guest-details))
          (testing "a transform can run in the default worktree, and in a worktree that owns a workspace for its database"
            (is (true? (insert-and-check-can-run! mdb/default-worktree-id)))
            (is (true? (insert-and-check-can-run! owner-id))))
          (testing "it can not run in a worktree with no workspace of its own for its database"
            (is (false? (insert-and-check-can-run! reader-id)))))))))

(defn- wait-for-run
  "The TransformRun of the transform with `transform-id` in the worktree with `worktree-id`, once it is finished."
  [worktree-id transform-id]
  (let [timer (u/start-timer)]
    (loop []
      (let [run (mdb/with-worktree-scope worktree-id
                  (t2/select-one :model/TransformRun :transform_id transform-id))]
        (cond
          (and run (not (#{:started :running} (keyword (:status run))))) run
          (> (u/since-ms timer) 20000) (throw (ex-info "The run did not finish" {:run run}))
          :else (do (Thread/sleep 100) (recur)))))))

(deftest run-in-a-worktree-test
  (with-clean-remappings
    (mt/with-premium-features #{:workspaces :transforms-basic}
      (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
        (worktree.tu/with-worktree [owner-id]
          (worktree.tu/with-worktree [reader-id]
            (own-workspace! owner-id "ws_tree" (guest-details))
            (let [owner-opts (worktree.tu/worktree-request-options owner-id)
                  transform  (mdb/with-worktree-scope owner-id (insert-transform! "worktree-run"))]
              (mt/with-model-cleanup [:model/Table]
                (with-redefs [transforms-base.i/execute-base! (fn [& _] {:status :succeeded})]
                  (testing "POST /run in the worktree that owns a workspace runs the transform there"
                    (mt/user-http-request :crowberto :post 202 (format "transform/%d/run" (:id transform)) owner-opts)
                    (is (= :succeeded (keyword (:status (wait-for-run owner-id (:id transform))))))
                    (testing "and records the remapping to its copy in that worktree only"
                      (is (= {{:db "" :schema "PUBLIC" :table "WORKTREE_RUN"}
                              {:db "" :schema "ws_tree" :table "PUBLIC__WORKTREE_RUN"}}
                             (remappings owner-id)))
                      (is (= {} (remappings mdb/default-worktree-id)))
                      (is (= {} (remappings reader-id))))
                    (testing "and lists no Table of the target in the default worktree"
                      (is (not (t2/exists? :model/Table :db_id (mt/id) :name "WORKTREE_RUN" :active true)))
                      (is (nil? (mdb/with-worktree-scope owner-id
                                  (t2/select-one-fn :target_table_id :model/Transform :id (:id transform))))))))
                (testing "a DAG run stays refused in a worktree"
                  (mt/user-http-request :crowberto :post 403 (format "transform/%d/run-dag" (:id transform)) owner-opts
                                        {:direction "upstream"}))))))))))

(deftest a-refused-run-does-not-stay-active-test
  (with-clean-remappings
    (mt/with-premium-features #{:workspaces :transforms-basic}
      (worktree.tu/with-worktree [worktree-id]
        (mdb/with-worktree-scope worktree-id
          (let [transform (insert-transform! "refused-run")
                run!      #(transforms/execute! transform {:run-method :manual, :user-id (mt/user->id :crowberto)})
                statuses  (fn []
                            (t2/select-fn-vec (juxt (comp keyword :status) (comp boolean :is_active))
                                              :model/TransformRun
                                              :transform_id (:id transform)
                                              {:order-by [[:id :asc]]}))]
            (with-redefs [transforms-base.i/execute-base! (fn [& _] (throw (ex-info "The query failed" {})))]
              (testing "a run whose query fails in the worktree that owns a workspace does not stay active"
                (own-workspace! worktree-id "ws_tree" (guest-details))
                (is (thrown-with-msg? ExceptionInfo #"The query failed" (run!)))
                (is (= [[:failed false]] (statuses))))
              (testing "a run that starts after the workspace was deleted is refused, and does not stay active"
                (ws/clear-current-workspace!)
                (is (thrown-with-msg? ExceptionInfo #"only a transform can write to a database" (run!)))
                (is (not-any? (fn [[_status active?]] active?) (statuses)))))))))))

(ns metabase-enterprise.workspaces.worktree-run-test
  "What a remote sync worktree with a workspace connects with, and which transforms can run in it."
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.remote-sync.models.remote-sync-worktree :as remote-sync-worktree]
   [metabase-enterprise.test :as met]
   [metabase-enterprise.workspaces.db :as ws.db]
   [metabase-enterprise.workspaces.test-util :as ws.tu]
   [metabase-enterprise.workspaces.worktree-workspace :as worktree-workspace]
   [metabase.app-db.core :as mdb]
   [metabase.driver :as driver]
   [metabase.driver.connection :as driver.conn]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.util :as driver.u]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.query-processor :as qp]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [next.jdbc :as next.jdbc]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db :test-users))

(use-fixtures :each (fn [thunk] (mt/with-premium-features #{:workspaces :transforms-basic :hosting :writable-connection}
                                  (thunk))))

(def ^:private own-details
  {:host "warehouse.invalid" :port 5432 :dbname "dw" :user "owner" :password "owner-pw"
   :use-auth-provider true :auth-provider "aws-iam"})

(def ^:private login
  {:user "ws_user" :password "ws-pw"})

(defn- connects-with
  "The user, the pool type and the pool key of this thread's connections to the Database with `db-id`."
  [db-id]
  (let [database (driver.u/lib-database db-id)
        details  (driver.conn/effective-details database)]
    [(:user details) (::driver.conn/connection-pool-type details) (#'sql-jdbc.conn/pool-cache-key database details)]))

(deftest connections-use-the-workspace-login-test
  (mt/with-temp [:model/Database {db :id} {:engine             :postgres
                                           :details            own-details
                                           :write_data_details {:user "writer" :password "writer-pw"}}]
    (testing "control: the default worktree uses the Database's own logins"
      (is (= ["owner" :default [db :default]] (connects-with db)))
      (is (= ["writer" :write-data [db :write-data]] (driver.conn/with-write-connection (connects-with db)))))
    (ws.tu/with-workspace-db!
      db "mb__isolation_a" login
      (fn []
        (let [worktree (mdb/worktree-id)]
          (testing "a read, in pools of the worktree"
            (is (= ["ws_user" :default [db :default worktree]] (connects-with db))))
          (testing "a run writes with the same login, the Database's writable connection playing no part"
            (is (= ["ws_user" :default [db :default worktree]]
                   (driver.conn/with-transform-run-connection (connects-with db))))
            (is (= ["ws_user" :transform [db :transform worktree]]
                   (driver.conn/with-transform-run-connection
                     (driver.conn/with-transform-connection (connects-with db))))))
          (testing "without the keys that would pick another login"
            (is (not-any? #{:use-auth-provider :auth-provider}
                          (keys (driver.conn/effective-details (driver.u/lib-database db))))))
          (testing "what makes workspaces still connects with the Database's own login"
            (is (= ["owner" :default [db :default]] (driver.conn/with-admin-connection (connects-with db)))))
          (testing "a write outside a run is refused"
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"only transform runs can write to a database"
                                  (driver.conn/with-write-connection (connects-with db))))))))))

(deftest a-login-in-the-additional-options-is-refused-test
  (mt/with-temp [:model/Database {db :id} {:engine  :postgres
                                           :details (assoc own-details :additional-options "ssl=true&user=owner")}]
    (ws.tu/with-workspace-db!
      db "mb__isolation_a" login
      (fn []
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"sets user in its additional JDBC connection options"
                              (connects-with db)))))))

(deftest sql-server-login-options-are-refused-test
  (doseq [[option additional-options] {"user"               "encrypt=false;user=owner"
                                       "integratedSecurity" "encrypt=false;integratedSecurity=true"
                                       "authentication"     "encrypt=false;authentication=ActiveDirectoryIntegrated"}]
    (testing option
      (mt/with-temp [:model/Database {db :id} {:engine  :sqlserver
                                               :details (assoc own-details :additional-options additional-options)}]
        (ws.tu/with-workspace-db!
          db "mb__isolation_a" login
          (fn []
            (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                  (re-pattern (format "sets %s in its additional JDBC connection options" option))
                                  (connects-with db)))))))))

(deftest a-database-outside-the-workspace-is-only-read-test
  (mt/with-temp [:model/Database {in-it :id} {:engine :postgres :details own-details}
                 :model/Database {other :id} {:engine :postgres :details own-details}]
    (ws.tu/with-workspace-db!
      in-it "mb__isolation_a" login
      (fn []
        (is (= ["owner" :default [other :default]] (connects-with other)))
        (driver.conn/with-transform-run-connection
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"This worktree has no workspace for the database"
                                (connects-with other)))
          (testing "a run can still read a source there"
            (is (= ["owner" :default [other :default]]
                   (driver.conn/with-transform-source-connection (connects-with other))))))))))

(defn- transform-of
  "A transform row that reads and writes the Database with `db-id`."
  [db-id]
  {:source {:type :query :query (lib/native-query (lib-be/application-database-metadata-provider db-id) "SELECT 1")}
   :target {:type :table :schema "public" :name "t"}})

(deftest can-run-follows-the-workspace-test
  (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
    (mt/with-temp [:model/Database {in-it :id} {:engine :postgres :details own-details}
                   :model/Database {other :id} {:engine :postgres :details own-details}]
      (ws.tu/with-workspace-db!
        in-it "mb__isolation_a" login
        (fn []
          (mt/with-temp [:model/Transform {runs :id}    (transform-of in-it)
                         :model/Transform {refused :id} (transform-of other)]
            (testing "the list and the item say which transforms run"
              (is (= {runs true, refused false}
                     (into {} (keep #(when (#{runs refused} (:id %)) [(:id %) (:can_run %)]))
                           (mt/user-http-request :crowberto :get 200 "transform"))))
              (is (= [true false]
                     (map #(:can_run (mt/user-http-request :crowberto :get 200 (str "transform/" %))) [runs refused]))))
            (testing "a run of the other is refused with the reason, and none is booked"
              (is (= "This worktree has no workspace for the database that the transform writes to, so the transform cannot write there."
                     (mt/user-http-request :crowberto :post 400 (format "transform/%d/run" refused))))
              (is (not (t2/exists? :model/TransformRun :transform_id refused))))
            (testing "once the workspace is taken away, the first is refused too"
              (worktree-workspace/delete-worktree-workspace! (mdb/worktree-id))
              (is (false? (:can_run (mt/user-http-request :crowberto :get 200 (str "transform/" runs)))))
              (mt/user-http-request :crowberto :post 400 (format "transform/%d/run" runs)))))))))

(deftest nothing-runs-without-the-feature-test
  (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
    (mt/with-temp [:model/Database {db :id} {:engine :postgres :details own-details}]
      (ws.tu/with-workspace-db!
        db "mb__isolation_a" login
        (fn []
          (mt/with-temp [:model/Transform {runs :id} (transform-of db)]
            (testing "control"
              (is (true? (:can_run (mt/user-http-request :crowberto :get 200 (str "transform/" runs))))))
            (testing "without the workspaces feature"
              (mt/with-premium-features #{:remote-sync :transforms-basic :hosting}
                (is (false? (:can_run (mt/user-http-request :crowberto :get 200 (str "transform/" runs)))))))))))))

(deftest taking-a-workspace-away-closes-its-pools-test
  (let [details {:db (str "mem:" (mt/random-name) ";DB_CLOSE_DELAY=-1")}]
    (mt/with-temp [:model/Database {db :id} {:engine :h2 :details details}]
      (let [pool!  #(sql-jdbc.conn/db->pooled-connection-spec (driver.u/lib-database db))
            cached (fn [] (into #{} (filter #(= db (first %))) (keys (#'sql-jdbc.conn/pool-cache-key->connection-pool))))]
        (try
          (pool!)
          (ws.tu/with-workspace-db!
            db "mb__isolation_a"
            (fn []
              (let [worktree (mdb/worktree-id)]
                (pool!)
                (is (= #{[db :default] [db :default worktree]} (cached)))
                (worktree-workspace/delete-worktree-workspace! worktree)
                (testing "the pools of the Database's own login stay open"
                  (is (= #{[db :default]} (cached)))))))
          (finally
            (sql-jdbc.conn/invalidate-pool-for-db! db)
            (is (= #{} (cached)))))))))

(defn- open-pool!
  "Open the pool of this thread's connections to the Database with `db-id`."
  [db-id]
  (sql-jdbc.conn/db->pooled-connection-spec (driver.u/lib-database db-id)))

(defn- open-pools
  "The keys of the open pools of the Database with `db-id`."
  [db-id]
  (into #{} (filter #(= db-id (first %))) (keys (#'sql-jdbc.conn/pool-cache-key->connection-pool))))

(defn- workspace-of
  "What gives a worktree a workspace for `database`, with the login `details`."
  [{database-name :name, :keys [engine]} details]
  [{:name             database-name
    :engine           (name engine)
    :output_namespace "mb__isolation_a"
    :input_schemas    []
    :details          details}])

(deftest pools-close-with-the-login-they-use-test
  (doseq [[event close! left] [["a new workspace in place of the old one"
                                (fn [database worktree]
                                  (worktree-workspace/set-worktree-workspace! worktree nil
                                                                              (workspace-of database login)))
                                #{:own}]
                               ["the deletion of the worktree"
                                (fn [_database worktree]
                                  (remote-sync-worktree/delete-remote-sync-worktrees! [worktree]))
                                #{:own}]
                               ["a change of the Database"
                                (fn [database _worktree]
                                  (driver/notify-database-updated :postgres (driver.u/lib-database (:id database))))
                                #{}]]]
    (testing event
      (mt/with-temp [:model/Database {db :id, :as database} {:engine  :postgres
                                                             :details {:host "warehouse.invalid" :port 5432
                                                                       :dbname "dw" :user "owner"}}]
        (try
          (open-pool! db)
          (ws.tu/with-workspace-db!
            db "mb__isolation_a" login
            (fn []
              (let [worktree (mdb/worktree-id)
                    pools    {:own [db :default], :worktree [db :default worktree]}]
                (open-pool! db)
                (is (= (set (vals pools)) (open-pools db))
                    "both pools are open before")
                (close! database worktree)
                (is (= (into #{} (map pools) left) (open-pools db))))))
          (finally
            (sql-jdbc.conn/invalidate-pool-for-db! db)))))))

(defn- pool-logins!
  "The user that each open pool of the H2 Database with `db-id` is logged in as, by the key of the pool."
  [db-id]
  (into {}
        (for [[cache-key pool] (#'sql-jdbc.conn/pool-cache-key->connection-pool)
              :when (= db-id (first cache-key))]
          [cache-key (:who (next.jdbc/execute-one! (:datasource pool) ["SELECT CURRENT_USER AS \"who\""]))])))

(defn- open-pool-while-the-workspace-changes!
  "Open a pool of the Database with `db-id` in the worktree with `worktree-id`, with `change!` run right after the
  `n`th read of the worktree's workspace. Returns whether there were that many reads."
  [db-id worktree-id n change!]
  (let [read-workspace (mt/original-fn #'ws.db/worktree-workspace-databases)
        reads          (atom 0)]
    (mt/with-dynamic-fn-redefs [ws.db/worktree-workspace-databases
                                (fn [& args]
                                  (let [workspace (apply read-workspace args)]
                                    (when (= n (swap! reads inc))
                                      (change!))
                                    workspace))]
      (mdb/with-worktree-scope worktree-id
        (open-pool! db-id)))
    (<= n @reads)))

(deftest a-workspace-that-changes-while-a-pool-opens-test
  (let [connection-string (str "mem:" (mt/random-name))
        details           (fn [user] {:db (format "%s;USER=%s;PASSWORD=pw" connection-string user)})
        spec              {:jdbcUrl (str "jdbc:h2:" connection-string)}]
    ;; the warehouse lives as long as this connection
    (with-open [conn (next.jdbc/get-connection spec)]
      (doseq [user ["OWNER" "WS_USER"]]
        (next.jdbc/execute! conn [(format "CREATE USER %s PASSWORD 'pw'" user)]))
      (mt/with-temp [:model/Database {db :id, :as database} {:engine :h2 :details (details "OWNER")}
                     :model/RemoteSyncWorktree {worktree :id} {:branch (mt/random-name)}]
        (let [workspace  (workspace-of database (details "WS_USER"))
              give!      #(worktree-workspace/set-worktree-workspace! worktree nil workspace)
              take-away! #(worktree-workspace/delete-worktree-workspace! worktree)
              login-of   {[db :default] "OWNER", [db :default worktree] "WS_USER"}
              ;; the pools with another login than their key says, by the read after which the workspace changed
              misplaced  (fn [before! change!]
                           (into {}
                                 (comp (take-while (fn [n]
                                                     (before!)
                                                     (sql-jdbc.conn/invalidate-pool-for-db! db)
                                                     (open-pool-while-the-workspace-changes! db worktree n change!)))
                                       (keep (fn [n]
                                               (let [wrong (into {}
                                                                 (remove (fn [[k user]] (= user (login-of k))))
                                                                 (pool-logins! db))]
                                                 (when (seq wrong)
                                                   [n wrong])))))
                                 (rest (range))))]
          (try
            (testing "control: when the workspace changes between two requests, each key has the pool of its own login"
              (open-pool! db)
              (give!)
              (mdb/with-worktree-scope worktree (open-pool! db))
              (is (= login-of (pool-logins! db)))
              (take-away!)
              (mdb/with-worktree-scope worktree (open-pool! db))
              (is (= {[db :default] "OWNER"} (pool-logins! db))))
            (testing "a workspace given meanwhile does not put its login in the pool of the default worktree"
              (is (= {} (misplaced take-away! give!))))
            (testing "a workspace taken away meanwhile does not put the Database's login in the pool of the worktree"
              (is (= {} (misplaced give! take-away!))))
            (finally
              (sql-jdbc.conn/invalidate-pool-for-db! db))))))))

(deftest a-worktree-with-a-workspace-for-a-router-does-not-connect-to-its-destinations-test
  (let [connection-string (str "mem:" (mt/random-name))
        details           (fn [user] {:db (format "%s;USER=%s;PASSWORD=pw" connection-string user)})
        spec              {:jdbcUrl (str "jdbc:h2:" connection-string)}]
    ;; the warehouse lives as long as this connection
    (with-open [conn (next.jdbc/get-connection spec)]
      (doseq [user ["OWNER" "DESTINATION" "WS_USER"]]
        (next.jdbc/execute! conn [(format "CREATE USER %s PASSWORD 'pw'" user)]))
      (mt/with-additional-premium-features #{:database-routing}
        (mt/with-temp [:model/Database {router :id} {:engine :h2 :details (details "OWNER")}
                       :model/Database {destination :id} {:engine :h2 :name "destination" :details (details "DESTINATION")
                                                          :router_database_id router}
                       :model/DatabaseRouter _ {:database_id router :user_attribute "slug"}]
          (let [queries-as (fn [attributes]
                             (met/with-user-attributes! :crowberto attributes
                               (mt/with-test-user :crowberto
                                 (try
                                   (ffirst (mt/rows (qp/process-query {:database router
                                                                       :type     :native
                                                                       :native   {:query "SELECT CURRENT_USER"}})))
                                   (catch clojure.lang.ExceptionInfo e
                                     [:refused (ex-message e)])))))]
            (try
              (testing "control: in the default worktree the attribute of an admin selects the destination"
                (is (= "OWNER" (queries-as {})))
                (is (= "DESTINATION" (queries-as {"slug" "destination"}))))
              (ws.tu/with-workspace-db!
                router "mb__isolation_a" (details "WS_USER")
                (fn []
                  (testing "control: without the attribute, a query in the worktree uses the login of the workspace"
                    (is (= "WS_USER" (queries-as {}))))
                  (testing "with the attribute, the query is refused"
                    (is (=? [:refused #"This worktree has a workspace for a database that uses database routing.*"]
                            (queries-as {"slug" "destination"}))))))
              (finally
                (run! sql-jdbc.conn/invalidate-pool-for-db! [router destination])))))))))

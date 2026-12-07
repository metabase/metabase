(ns metabase-enterprise.workspaces.worktree-workspace-postgres-test
  "Two remote sync worktrees that each own a workspace for a PostgreSQL database, each with a login and a schema of its
  own, run the same transform and read their own copies."
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [metabase-enterprise.workspaces.core :as ws]
   [metabase.app-db.core :as mdb]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.query-processor :as qp]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.transforms.core :as transforms.core]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :test-users))

(defn- admin-spec []
  (sql-jdbc.conn/connection-details->spec :postgres (:details (mt/db))))

(defn- create-login!
  "Create a warehouse login that owns `schema` and may read the tables of `public`. Returns the connection details of
  the test Database with that login."
  [login password schema]
  (doseq [sql [(format "CREATE ROLE %s LOGIN PASSWORD '%s'" login password)
               (format "CREATE SCHEMA %s AUTHORIZATION %s" schema login)
               (format "GRANT USAGE ON SCHEMA public TO %s" login)
               (format "GRANT SELECT ON ALL TABLES IN SCHEMA public TO %s" login)]]
    (jdbc/execute! (admin-spec) [sql]))
  (assoc (:details (mt/db)) :user login :password password))

(defn- drop-login! [login schema]
  (doseq [sql [(format "DROP SCHEMA IF EXISTS %s CASCADE" schema)
               (format "DROP OWNED BY %s" login)
               (format "DROP ROLE IF EXISTS %s" login)]]
    (try
      (jdbc/execute! (admin-spec) [sql])
      (catch Exception _))))

(defn- run-transform!
  "Insert a transform that writes `value` to the table `public.<table-name>`, and run it, in the worktree with
  `worktree-id`."
  [worktree-id table-name value]
  (mdb/with-worktree-scope worktree-id
    (let [transform (t2/insert-returning-instance!
                     :model/Transform
                     {:name   (str table-name "-" worktree-id)
                      :source {:type  :query
                               :query (lib/native-query (mt/metadata-provider) (format "SELECT '%s' AS v" value))}
                      :target {:type :table :schema "public" :name table-name}})]
      (mt/with-current-user (mt/user->id :crowberto)
        (transforms.core/execute! transform {:run-method :manual :user-id (mt/user->id :crowberto)}))
      transform)))

(defn- rows-in
  "The rows of `query-fn`'s query, run in the worktree with `worktree-id`."
  [worktree-id query-fn]
  (mdb/with-worktree-scope worktree-id
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/rows (qp/process-query (query-fn))))))

(deftest ^:synchronized two-worktrees-run-the-same-transform-test
  (mt/test-driver :postgres
    (mt/with-premium-features #{:workspaces :transforms-basic}
      (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
        (let [suffix     (format "%08x" (rand-int Integer/MAX_VALUE))
              table-name (str "wtws_run_" suffix)
              logins     {:a {:login (str "wtws_a_" suffix) :schema (str "ws_a_" suffix)}
                          :b {:login (str "wtws_b_" suffix) :schema (str "ws_b_" suffix)}}
              transforms (atom [])]
          (worktree.tu/with-worktree [a-id]
            (worktree.tu/with-worktree [b-id]
              (try
                (doseq [[k worktree-id] {:a a-id :b b-id}
                        :let [{:keys [login schema]} (logins k)
                              details (create-login! login (str (random-uuid)) schema)]]
                  (mdb/with-worktree-scope worktree-id
                    (ws/set-worktree-workspace! [{:database_id (mt/id) :schema schema :details details}])))
                (swap! transforms conj [mdb/default-worktree-id (run-transform! mdb/default-worktree-id table-name "main")])
                (let [table-id (t2/select-one-pk :model/Table :db_id (mt/id) :schema "public" :name table-name :active true)]
                  (testing "the default worktree's run makes the canonical table"
                    (is (pos-int? table-id)))
                  (swap! transforms conj [a-id (run-transform! a-id table-name "a")])
                  (swap! transforms conj [b-id (run-transform! b-id table-name "b")])
                  (testing "each run wrote to its worktree's own schema, with its worktree's login"
                    (doseq [[k value] {:a "a" :b "b"}
                            :let [{:keys [login schema]} (logins k)]]
                      (is (= [{:v value :owner login}]
                             (jdbc/query (admin-spec)
                                         [(format (str "SELECT v, (SELECT tableowner FROM pg_tables WHERE schemaname = '%s') AS owner "
                                                       "FROM %s.public__%s")
                                                  schema schema table-name)])))))
                  (let [mbql   #(let [mp (mt/metadata-provider)] (lib/query mp (lib.metadata/table mp table-id)))
                        native #(mt/native-query {:query (format "SELECT v FROM public.%s" table-name)})]
                    (doseq [[worktree-id expected] {mdb/default-worktree-id "main" a-id "a" b-id "b"}]
                      (testing (format "worktree %d reads its own rows through MBQL and native SQL" worktree-id)
                        (is (= [[expected]] (rows-in worktree-id mbql)))
                        (is (= [[expected]] (rows-in worktree-id native)))))))
                (finally
                  (doseq [[worktree-id transform] @transforms]
                    (mdb/with-worktree-scope worktree-id
                      (t2/delete! :model/TransformRun :transform_id (:id transform))
                      (t2/delete! :model/Transform :id (:id transform))))
                  (doseq [worktree-id [a-id b-id]]
                    (mdb/with-worktree-scope worktree-id
                      (ws/clear-instance-workspace!)))
                  (t2/delete! :model/Table :db_id (mt/id) :name table-name)
                  (try (jdbc/execute! (admin-spec) [(format "DROP TABLE IF EXISTS public.%s" table-name)])
                       (catch Exception _))
                  (doseq [{:keys [login schema]} (vals logins)]
                    (drop-login! login schema)))))))))))
